"""Non-interactive Git update for the Windows workbench launcher."""
import os
from pathlib import Path
import subprocess


BRANCH = "m5-web-workbench"
REMOTE = f"refs/remotes/origin/{BRANCH}"
REPO = "bsy24/r1-h10-android-sdk"
ORIGINS = {f"https://github.com/{REPO}", f"git@github.com:{REPO}", f"ssh://git@github.com/{REPO}"}


def update_on_start(root: Path) -> bool:
    """Return True only when the launcher needs to reload updated files."""
    if not (root / ".git").exists():
        return False

    env = dict(os.environ, GIT_TERMINAL_PROMPT="0", GCM_INTERACTIVE="Never",
               GIT_SSH_COMMAND="ssh -o BatchMode=yes -o StrictHostKeyChecking=yes")

    def git(*args):
        # Avoid waiting on pipe handles inherited by a stalled network helper on Windows.
        fetch = args[0] == "fetch"
        result = subprocess.run(
            ["git", *args], cwd=root, env=env, check=True, timeout=12 if fetch else None,
            stdin=subprocess.DEVNULL, stdout=subprocess.DEVNULL if fetch else subprocess.PIPE,
            stderr=subprocess.DEVNULL,
            encoding="utf-8", errors="replace",
        )
        return (result.stdout or "").strip()

    def clean_branch():
        return (git("branch", "--show-current") == BRANCH
                and not git("status", "--porcelain", "--untracked-files=normal"))

    try:
        origin = git("config", "--get", "remote.origin.url").rstrip("/").removesuffix(".git")
        if origin not in ORIGINS:
            print("仓库地址不同，跳过自动更新。", flush=True)
            return False
        if not clean_branch():
            print("分支不同或有本地改动，跳过自动更新。", flush=True)
            return False
        before = git("rev-parse", "HEAD")
        print("正在检查工作台更新…", flush=True)
        git("fetch", "--no-tags", "--no-recurse-submodules", "--no-write-fetch-head",
            "origin", f"refs/heads/{BRANCH}:{REMOTE}")
        latest = git("rev-parse", "--verify", REMOTE)
        if before == latest:
            return False
        # The user may have edited files or switched branches during the fetch.
        if not clean_branch() or git("rev-parse", "HEAD") != before:
            print("本地文件或分支已变化，跳过自动更新。", flush=True)
            return False
        git("merge", "--ff-only", "--no-autostash", "--no-overwrite-ignore", latest)
        if git("rev-parse", "HEAD") == latest:
            print(f"工作台已更新至 {latest[:8]}。", flush=True)
            return True
    except subprocess.TimeoutExpired:
        print("检查更新超时，继续使用本机版本。", flush=True)
    except (OSError, subprocess.CalledProcessError):
        print("无法自动更新，继续使用本机版本。", flush=True)
    return False
