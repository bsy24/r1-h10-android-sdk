"""Cross-network settings sync. Only a verified BLE readback can enqueue a binding."""
from copy import deepcopy
from datetime import datetime, timezone
import json
import re
import secrets
from threading import Event, RLock, Thread

from motion_cloud import Cloud, TEAM_FILE
from workbench_settings import validate_settings

DIRECTORY = "/_workbench"
LIMIT = 1024 * 1024
STALE = "其他电脑已修改设置，请重新打开设置后再保存"


def binding(board, config):
    if not re.fullmatch("[A-F0-9]{12}", board) or not isinstance(config, dict):
        raise ValueError("设备绑定格式错误")
    revision = config.get("revision")
    ring = config.get("ring_id")
    polar = config.get("polar_id")
    if (type(revision) is not int or not 0 <= revision < 0xffffffff
            or not isinstance(ring, str) or len(ring.encode()) > 32 or ring != ring.strip()
            or re.search(r"[\x00-\x1f\x7f]", ring)
            or not isinstance(polar, str) or not re.fullmatch(r"(?:[0-9A-Fa-f]{8})?", polar)):
        raise ValueError("配对信息无效")
    return dict(revision=revision, ring_id=ring, polar_id=polar.upper())


def validated(data):
    if not isinstance(data, dict) or data.get("format") != 1:
        raise ValueError("工作台版本不兼容")
    revision = data.get("revision")
    if not isinstance(revision, str) or not re.fullmatch("[0-9a-f]{32}", revision):
        raise ValueError("工作台版本号无效")
    roster = validate_settings(data["roster"], data["sports"])
    pairs = {k: binding(k, v) for k, v in data["pairings"].items()}
    history = []
    for event in data["history"]:
        board, when = event["board"], event["at"]
        datetime.fromisoformat(when)
        history.append(dict(board=board, at=when, config=binding(board, event["config"])))
    if {e["board"]: e["config"] for e in history} != pairs:
        raise ValueError("绑定记录与当前配置不符")
    return dict(format=1, revision=revision, roster=roster, sports=data["sports"],
                pairings=pairs, history=history, saved_at=data["saved_at"])


def filename(n):
    return f"config-{n:012d}.json"


class Store:
    def __init__(self, cloud):
        self.cloud = cloud
        self.library = cloud.library

    def latest(self):
        items = self.cloud.api("dir/", p=DIRECTORY)
        return max((int(item["name"][7:19]) for item in items if item["type"] == "file"
                    and re.fullmatch(r"config-\d{12}\.json", item["name"])), default=0)

    def read(self, n):
        link = self.cloud.api("file/", p=DIRECTORY + "/" + filename(n))
        with self.cloud.request(link, stream=True, timeout=(5, 12)) as res:
            raw = bytearray()
            for block in res.iter_content(16384):
                raw.extend(block)
                if len(raw) > LIMIT:
                    raise ValueError("工作台设置超出大小限制")
        return validated(json.loads(raw))

    def append(self, n, state):
        # Seafile's no-replace upload returns a renamed file to a concurrent
        # loser. Only the canonical name can become a committed revision.
        name = filename(n)
        raw = json.dumps(validated(state), ensure_ascii=False, sort_keys=True).encode()
        if len(raw) > LIMIT:
            raise ValueError("工作台设置超出大小限制")
        link = self.cloud.api("upload-link/", p=DIRECTORY)
        with self.cloud.request(link, "POST", params={"ret-json": "1"},
                                data={"parent_dir": DIRECTORY, "replace": "0"},
                                files={"file": (name, raw, "application/json")}, timeout=(5, 15)) as response:
            if response.json()[0]["name"] != name:
                return False
        return self.read(n) == state


def timestamp():
    return datetime.now(timezone.utc).isoformat(timespec="milliseconds")


def initialize(cloud, settings, pairings):
    """Explicit first-time setup. Never replace an existing team's settings."""
    store = Store(cloud)
    now = timestamp()
    history = [dict(board=k, at=now, config=v) for k,v in pairings.items()]
    data = validated(dict(format=1, revision=secrets.token_hex(16), saved_at=now, history=history,
                          roster=settings["roster"], sports=settings["sports"], pairings=pairings))
    cloud.ensure_dir("/", "_workbench")
    if store.latest() or not store.append(1, data):
        raise ValueError("已有共享工作台，请直接启动，不要重复初始化")
    return data


class Team:
    def __init__(self, path=TEAM_FILE, store=None):
        self.path = path
        self.store = store
        self.lock = RLock()
        self.network = RLock()
        self.wake = Event()
        self.state, self.pending = None, []
        self.seq = 0
        self.error = "正在连接云盘"
        self.library = None
        if path.exists():
            data = json.loads(path.read_text("utf8"))
            self.library = data["library"]
            self.seq = data["seq"]
            self.state = validated(data["state"])
            self.pending = data["pending"]

    def persist(self):
        data = dict(library=self.library, seq=self.seq, state=self.state, pending=self.pending)
        tmp = self.path.with_suffix(".json.tmp")
        tmp.write_text(json.dumps(data, ensure_ascii=False, indent=2), "utf8")
        tmp.replace(self.path)

    def snapshot(self, history=False):
        with self.lock:
            if not self.state:
                return None
            result = deepcopy(self.state) if history else {k:v for k,v in self.state.items() if k != "history"}
            result["pairings"] = result["pairings"].copy()
            for board, config in self.pending:
                current = result["pairings"].get(board)
                if not current or config["revision"] > current["revision"]:
                    result["pairings"][board] = config
            result["sync"] = dict(sequence=self.seq, pending=len(self.pending), error=self.error)
            return result

    def remember(self, board, config):
        config = binding(board, config)
        with self.lock:
            if self.state is None or self.snapshot()["pairings"].get(board) == config:
                return
            self.pending.append([board, config])
            self.persist()
            self.wake.set()

    def accept(self, n, state):
        with self.lock:
            state = validated(state)
            if self.state:
                old = self.state["history"]
                if state["history"][:len(old)] != old:
                    raise ValueError("绑定历史不连续，保留本地副本")
            self.seq, self.state = n, state
            self.library = self.store.library
            self.persist()

    def pull(self):
        if self.store is None:
            cloud = Cloud()
            if not self.state and not any(e["type"] == "dir" and e["name"] == "_workbench"
                                          for e in cloud.api("dir/", p="/")):
                raise ValueError("资料库未初始化工作台")
            self.store = Store(cloud)
        if self.library and self.store.library != self.library:
            raise ValueError("云盘资料库已变化，暂停同步")
        n = self.store.latest()
        if not n or n < self.seq:
            raise ValueError("云端配置缺失，保留本地副本")
        if n != self.seq:
            self.accept(n, self.store.read(n))

    def sync(self, settings=None):
        # No network call holds the local lock or runs on the BLE event loop.
        with self.network:
            self.pull()
            if settings is not None:
                if settings.get("revision") != self.state["revision"]:
                    raise ValueError(STALE)
                roster = validate_settings(settings.get("roster"), settings.get("sports"))
                removed = set(self.state["roster"]["numbers"]) - set(roster["numbers"])
                roster["excluded"] = sorted(set(roster["excluded"]) | removed)
                changed = dict(self.state, roster=roster, sports=settings["sports"],
                               revision=secrets.token_hex(16), saved_at=timestamp())
                if not self.store.append(self.seq + 1, changed):
                    self.pull()
                    raise ValueError(STALE)
                self.accept(self.seq + 1, changed)
            # Keep distinct changes in separate versions, even after an outage.
            conflicts = []
            while self.pending:
                board, config = self.pending[0]
                previous = self.state["pairings"].get(board)
                if previous and previous["revision"] >= config["revision"]:
                    if previous != config:
                        conflicts.append(board)
                else:
                    pairs = {**self.state["pairings"], board: config}
                    now = timestamp()
                    event = dict(board=board, at=now, config=config)
                    changed = dict(self.state, pairings=pairs, saved_at=now,
                                   history=[*self.state["history"], event])
                    if not self.store.append(self.seq + 1, changed):
                        self.wake.set()
                        break
                    self.accept(self.seq + 1, changed)
                with self.lock:
                    self.pending.pop(0)
                    self.persist()
            self.error = "配对版本冲突，请重读 " + "、".join(conflicts) if conflicts else ""
            return self.snapshot()

    def run(self):
        while True:
            try:
                self.sync()
            except Exception as exc:
                self.error = str(exc)[:120] if isinstance(exc, (RuntimeError, ValueError)) else "云盘连接失败"
                with self.network:
                    self.store = None
            self.wake.wait(15 if self.error else 6)
            self.wake.clear()

    def start(self):
        Thread(target=self.run, name="workbench-sync", daemon=True).start()
