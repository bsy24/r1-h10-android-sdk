"""Validated local settings. The original read-only enrollment file is a seed."""
import json
import re
import secrets
from pathlib import Path
from threading import RLock

ROOT = Path(__file__).resolve().parent
SETTINGS = ROOT / "local_workbench.json"
SEED = ROOT / "local_m5_roster.json"
DEFAULT_SPORTS = ["射箭", "跑步", "步行", "骑行", "羽毛球", "篮球", "力量训练", "未知"]
LOCK = RLock()


def sport_name(value):
    if (not isinstance(value, str) or not 1 <= len(value) <= 40 or value != value.strip()
            or value.casefold() == "_workbench" or value.startswith(".") or value.endswith(".")
            or re.search(r'[\x00-\x1f\x7f/\\:*?"<>|#%]', value)
            or re.fullmatch(r"(?i)(con|prn|aux|nul|com[1-9]|lpt[1-9])(\..*)?", value)):
        raise ValueError("运动名称限 1–40 字，不能包含路径或特殊字符")
    return value


def validate_settings(roster, sports):
    if not isinstance(roster, dict) or not isinstance(roster.get("numbers"), dict):
        raise ValueError("设备清单格式无效")
    numbers = roster["numbers"]
    if any(not re.fullmatch("[A-F0-9]{12}", key) for key in numbers):
        raise ValueError("M5 编号应为 12 位十六进制字符")
    if any(type(n) is not int or not 1 <= n <= 9999 for n in numbers.values()):
        raise ValueError("设备序号应为 1–9999 的整数")
    if len(set(numbers.values())) != len(numbers):
        raise ValueError("设备序号重复")
    if not isinstance(sports, list) or not sports:
        raise ValueError("请至少保留一种运动")
    if len({sport_name(s).casefold() for s in sports}) != len(sports):
        raise ValueError("运动名称重复")
    excluded = roster.get("excluded", [])
    if not isinstance(excluded, list) or any(not isinstance(x, str) for x in excluded):
        raise ValueError("移除清单无效")
    return {"numbers": numbers, "excluded": sorted(set(excluded) - set(numbers))}


def load_settings():
    with LOCK:
        if SETTINGS.exists():
            data = json.loads(SETTINGS.read_text(encoding="utf-8"))
        else:
            roster = json.loads(SEED.read_text(encoding="utf-8-sig")) if SEED.exists() else {"numbers": {}}
            data = {"roster": roster, "sports": DEFAULT_SPORTS.copy(), "revision": "initial"}
        data["roster"] = validate_settings(data["roster"], data["sports"])
        return data


def save_settings(body):
    with LOCK:
        current = load_settings()
        if body.get("revision") != current["revision"]:
            raise ValueError("设置已在其他页面修改，请重新打开设置")
        sports = body.get("sports")
        roster = validate_settings(body.get("roster"), sports)
        removed = set(current["roster"]["numbers"]) - set(roster["numbers"])
        roster["excluded"] = sorted(set(roster["excluded"]) | removed)
        data = {"roster": roster, "sports": sports, "revision": secrets.token_hex(8)}
        tmp = SETTINGS.with_suffix(".json.tmp")
        tmp.write_text(json.dumps(data, ensure_ascii=False, indent=2), encoding="utf-8")
        tmp.replace(SETTINGS)
        return data
