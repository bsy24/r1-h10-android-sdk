"""Exercise the startup update against a local Git remote, without GitHub or BLE."""
from io import BytesIO
import os
from pathlib import Path
import shutil
import subprocess
import sys
import tempfile
import unittest
from unittest.mock import patch

import local_ble_server as server
import workbench_update as updater


ROOT = Path(__file__).resolve().parents[1]


def git(folder, *args):
    subprocess.run(["git", "-c", "user.name=Test", "-c", "user.email=test@example.org",
                    "-c", "commit.gpgsign=false", *args], cwd=folder, check=True,
                   stdout=subprocess.DEVNULL)


@unittest.skipUnless(shutil.which("git"), "Git required")
class StartupUpdate(unittest.TestCase):
    def setUp(self):
        tmp = tempfile.TemporaryDirectory(prefix="workbench update ")
        self.addCleanup(tmp.cleanup)
        self.source, self.pc = Path(tmp.name) / "origin", Path(tmp.name) / "pc"
        self.source.mkdir()
        self.enterContext(patch.object(os, "environ", dict(os.environ, GIT_ALLOW_PROTOCOL="file")))
        self.enterContext(patch.object(updater, "ORIGINS", {str(self.source)}))
        git(self.source, "init", "-b", updater.BRANCH)
        shutil.copy(ROOT / ".gitignore", self.source)
        self.publish("one")
        git(self.source, "clone", str(self.source), str(self.pc))
        # Use the same path spelling across Windows Git installations.
        git(self.pc, "remote", "set-url", "origin", str(self.source))
        self.publish("two")

    def publish(self, version):
        (self.source / "version").write_text(version)
        git(self.source, "add", ".")
        git(self.source, "commit", "-m", version)

    def test_fast_forward_only_once_preserves_local_settings(self):
        settings = self.pc / "local_team.json"
        settings.write_text("private")
        self.assertTrue(updater.update_on_start(self.pc))
        self.assertEqual((self.pc / "version").read_text(), "two")
        self.assertEqual(settings.read_text(), "private")
        self.assertFalse(updater.update_on_start(self.pc))

    def test_never_replaces_edits_or_merges_diverged_history(self):
        (self.pc / "version").write_text("mine")
        self.assertFalse(updater.update_on_start(self.pc))
        git(self.pc, "add", "version")
        self.assertFalse(updater.update_on_start(self.pc))
        git(self.pc, "commit", "-m", "local")
        self.assertFalse(updater.update_on_start(self.pc))
        self.assertEqual((self.pc / "version").read_text(), "mine")
        self.assertFalse((self.pc / ".git/MERGE_HEAD").exists())

    def test_wrong_branch_and_offline(self):
        git(self.pc, "switch", "-c", "development")
        self.assertFalse(updater.update_on_start(self.pc))
        git(self.pc, "switch", updater.BRANCH)
        with patch.dict(os.environ, GIT_ALLOW_PROTOCOL="none"):
            self.assertFalse(updater.update_on_start(self.pc))
        self.assertEqual((self.pc / "version").read_text(), "one")

    def test_fetch_timeout_stops_before_merge(self):
        run = subprocess.run

        def stalled(cmd, **kwargs):
            if cmd[1] == "fetch":
                self.assertEqual(kwargs["timeout"], 12)
                self.assertEqual(kwargs["env"]["GIT_TERMINAL_PROMPT"], "0")
                raise subprocess.TimeoutExpired(cmd, kwargs["timeout"])
            return run(cmd, **kwargs)

        with patch.object(subprocess, "run", side_effect=stalled) as calls:
            self.assertFalse(updater.update_on_start(self.pc))
        self.assertEqual(calls.call_args.args[0][1], "fetch")
        self.assertEqual((self.pc / "version").read_text(), "one")

    @unittest.skipUnless(sys.platform == "win32", "Windows batch launcher")
    def test_launcher_reloads_even_when_git_replaces_the_batch_file(self):
        for name in ("start_local_manager.bat", "workbench_update.py"):
            shutil.copy(ROOT / name, self.source)
        (self.source / "prepare_python.bat").write_text(f'@set "PY={sys.executable}"\n@exit /b 0\n')
        app = self.source / "local_ble_server.py"
        app.write_text(
            "from pathlib import Path\nimport sys, workbench_update as updater\n"
            "updater.ORIGINS = {str(Path.cwd().parent / 'origin')}\n"
            "assert '--update-on-start' in sys.argv\n"
            "sys.exit(10 if updater.update_on_start(Path.cwd()) else 1)\n"
        )
        self.publish("old launcher")
        git(self.pc, "pull", "--ff-only", "origin", updater.BRANCH)
        bat = self.source / "start_local_manager.bat"
        bat.write_text(bat.read_text().replace("@echo off", "@echo off\necho new launcher"))
        app.write_text("import sys\nassert '--update-on-start' not in sys.argv\nprint('new app')\n")
        self.publish("new launcher")
        result = subprocess.run(
            ["cmd.exe", "/d", "/c", "start_local_manager.bat"], cwd=self.pc, timeout=20,
            stdin=subprocess.DEVNULL, stdout=subprocess.PIPE, stderr=subprocess.STDOUT,
        )
        self.assertEqual(result.returncode, 0, result.stdout)
        self.assertEqual(result.stdout.count(b"new launcher"), 1, result.stdout)
        self.assertEqual(result.stdout.count(b"new app"), 1, result.stdout)


class ServerStartup(unittest.TestCase):
    def setUp(self):
        self.enterContext(patch.object(sys, "argv", ["local_ble_server.py", "--update-on-start"]))
        self.http = self.enterContext(patch.object(server, "ThreadingHTTPServer"))
        self.update = self.enterContext(patch.object(updater, "update_on_start", return_value=True))

    def test_existing_server_skips_update(self):
        self.http.side_effect = OSError()
        with patch.object(server, "urlopen", return_value=BytesIO(b'{"workbench":1}')):
            server.main()
        self.update.assert_not_called()

    def test_updated_server_reloads_before_opening_ble_or_cloud(self):
        with self.assertRaises(SystemExit) as caught:
            server.main()
        self.assertEqual(caught.exception.code, 10)
        self.http.return_value.server_close.assert_called_once()
