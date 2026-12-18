"""Upload verified capture ZIPs to the private motion_collection library."""
import hashlib
from datetime import date
from workbench_settings import sport_name
import os
import re
from pathlib import Path
import sqlite3
from urllib.parse import urlsplit

import requests

ORIGIN = "https://cloud.tsinghua.edu.cn"
LIBRARY = "motion_collection"
# Pin sync and ZIP uploads to the same library across account changes.
TEAM_FILE = Path(__file__).resolve().with_name("local_team.json")


def pinned_id():
    import json
    if TEAM_FILE.exists():
        return json.loads(TEAM_FILE.read_text(encoding="utf8"))["library"]
    return os.environ.get("M5_LIBRARY_ID", "").strip()


class CloudUnavailable(RuntimeError):
    """Network, login or service failure. Retrying never replaces a remote file."""


def login():
    token = os.getenv("RINGFITNESS_SEAFILE_TOKEN", "").strip()
    if token:
        return token
    try:
        ini = Path.home() / "ccnet" / "seafile.ini"
        db = Path(ini.read_text(encoding="utf-8-sig").strip()) / "accounts.db"
        conn = sqlite3.connect(db.resolve().as_uri() + "?mode=ro", uri=True)
        try:
            rows = conn.execute("SELECT token FROM Accounts WHERE RTRIM(url, '/') = ?", (ORIGIN,)).fetchall()
        finally:
            conn.close()
        if len(rows) == 1 and rows[0][0]:
            return rows[0][0].strip()
    except (OSError, sqlite3.Error):
        pass
    raise CloudUnavailable("请登录清华云盘客户端")


def digest(file):
    return hashlib.file_digest(file, "sha256").digest()


class Cloud:
    def __init__(self):
        self.headers = {"Authorization": "Token " + login(), "Accept": "application/json",
                        "User-Agent": "Mozilla/5.0 (Windows NT 10.0; Win64; x64) Capsule/1.0"}
        self.root = ORIGIN + "/api2/repos/"
        target = pinned_id()
        matches = [r for r in self.api("") if r.get("type") in ("repo", "srepo", "grepo")
                   and r["name"] == LIBRARY and (not target or r["id"] == target)]
        if len(matches) != 1 or matches[0].get("permission") != "rw":
            raise CloudUnavailable("请检查 motion_collection 资料库及写入权限")
        self.library = matches[0]["id"]
        if not re.fullmatch(r"[0-9a-fA-F-]{36}", self.library):
            raise ValueError("资料库 ID 无效")
        self.root += self.library + "/"

    def request(self, url, method="GET", **kwargs):
        # Never forward the account token or archive to another host.
        if urlsplit(url).scheme != "https" or urlsplit(url).netloc != urlsplit(ORIGIN).netloc:
            raise ValueError("云盘地址异常")
        try:
            res = requests.request(method, url, allow_redirects=False, timeout=kwargs.pop("timeout", (12, 120)),
                                   headers=self.headers, **kwargs)
            if not 200 <= res.status_code < 300:
                res.close()
                problem = CloudUnavailable if res.status_code in (401, 403, 408, 429) or res.status_code >= 500 else RuntimeError
                raise problem(f"清华云盘请求失败（{res.status_code}）")
            return res
        except requests.RequestException:
            raise CloudUnavailable("无法连接清华云盘") from None

    def api(self, path, **params):
        with self.request(self.root + path, params=params) as res:
            return res.json()

    def ensure_dir(self, parent, name):
        path = parent.rstrip("/") + "/" + name
        def exists():
            return any(item["name"] == name and item["type"] == "dir"
                       for item in self.api("dir/", p=parent))
        if not exists():
            try:
                self.request(self.root + "dir/", "POST", params={"p": path},
                             data={"operation": "mkdir"}).close()
            except RuntimeError:
                if not exists():
                    raise
        return path

    def directory(self, sport, day):
        if date.fromisoformat(day).isoformat() != day:
            raise ValueError("日期无效")
        return self.ensure_dir(self.ensure_dir("/", sport_name(sport)), day)

    def upload(self, path, sport, day, progress, expected_sha=None):
        directory = self.directory(sport, day)
        remote = directory + "/" + path.name
        found = any(e["name"] == path.name for e in self.api("dir/", p=directory))
        if not found:
            link = self.api("upload-link/", p=directory)
            with path.open("rb") as file, self.request(
                link, "POST", params={"ret-json": 1}, data={"parent_dir": directory, "replace": "0"},
                files={"file": (path.name, file, "application/zip")}
            ) as res:
                if res.json()[0]["name"] != path.name:
                    raise RuntimeError("云盘文件名冲突")
        progress("校验云端文件")
        self.verify(path, remote, expected_sha)
        return LIBRARY + remote

    def verify(self, path, remote, expected_sha=None):
        link = self.api("file/", p=remote)
        with path.open("rb") as file, self.request(link, stream=True) as res:
            check = hashlib.sha256()
            for block in res.iter_content(256 * 1024):
                check.update(block)
            if digest(file) != check.digest() or (expected_sha is not None and check.hexdigest() != expected_sha):
                raise RuntimeError("云盘同名文件校验不符，已保留本地副本")
