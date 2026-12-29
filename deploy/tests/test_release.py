"""Release gates and ordering. No network access or real credentials."""
import os
from pathlib import Path
import subprocess
import tempfile
from unittest import TestCase

ROOT = Path(__file__).resolve().parents[2]


class ReleasePlanTest(TestCase):
    def mode(self, ref, version="", deploy=False, check=False):
        env = dict(PATH=os.environ["PATH"], GITHUB_REF=ref, REQUESTED_VERSION=version,
                   GITHUB_EVENT_NAME="workflow_dispatch" if version else "push",
                   REQUEST_DEPLOY=str(deploy).lower(), CHECK_HOSTS=str(check).lower())
        result = subprocess.run(["bash", ".cnb/scripts/release-plan.sh"], cwd=ROOT,
                                env=env, text=True, capture_output=True)
        if result.returncode:
            self.assertFalse(result.stdout)
            return None
        return dict(line.split("=", 1) for line in result.stdout.splitlines())["mode"]

    def test_tags(self):
        for tag in ["v0.1.5", "server-v0.1.5"]:
            self.assertEqual(self.mode("refs/tags/" + tag), "deploy")
            for suffix in ("-rc01", "-alpha1", "-beta2"):
                self.assertEqual(self.mode("refs/tags/" + tag + suffix), "build")
        self.assertIsNone(self.mode("refs/heads/main"))
        self.assertIsNone(self.mode("refs/tags/vbad"))

    def test_manual(self):
        main = "refs/heads/main"
        self.assertEqual(self.mode(main, "0.1.5"), "build")
        self.assertEqual(self.mode(main, "0.1.5", deploy=True), "deploy")
        self.assertEqual(self.mode(main, "0.1.5-rc01", deploy=True), "build")
        self.assertEqual(self.mode(main, "0.1.5-rc01", check=True), "check")
        self.assertIsNone(self.mode(main, "0.1.5", deploy=True, check=True))
        self.assertIsNone(self.mode(main, "0.1.5\nmode=deploy"))
        self.assertIsNone(self.mode("refs/heads/other", "0.1.5", deploy=True))


class DeploymentTest(TestCase):
    def setUp(self):
        temp = tempfile.TemporaryDirectory()
        self.addCleanup(temp.cleanup)
        self.dir = Path(temp.name)
        self.log = self.dir / "log"
        for path in ["star-music-server-0.1.5-linux-x64.kexe", "web/index.html", "admin/index.html"]:
            dest = self.dir / path
            dest.parent.mkdir(exist_ok=True)
            dest.write_text("fixture")
        self.env = dict(PATH=str(self.dir) + ":" + os.environ["PATH"], GITHUB_ACTIONS="true",
                        LOG=str(self.log), RELEASE_VERSION="0.1.5", RELEASE_ASSETS=str(self.dir),
                        DEPLOY_SSH_KEY_B64="dGVzdA==", DEPLOY_KNOWN_HOSTS="test-only",
                        DEPLOY_DB_HOST="db", DEPLOY_EDGE_HOST="edge", DEPLOY_API_HOST="api",
                        DEPLOY_MEDIA_HOST="media", DEPLOY_STANDBY_HOST="192.0.2.5",
                        STANDBY_API_IP="10.0.0.2")
        self.stub("ssh-keygen", "exit 0")
        self.stub("scp", 'echo scp >> "$LOG"; exit 42')
        self.stub("ssh", r"""
case "$*" in
    *'route get'*) [[ "$*" == *root@edge* ]] && echo 'src 10.0.0.1' || echo 'src 10.0.0.5' ;;
    *'bash -s -- '*) echo check >> "$LOG"; cat >/dev/null ;;
    *'bash -s')
        input=$(cat)
        if [[ "$input" == *'systemctl start star-music-backup.service'* ]]; then
            echo backup >> "$LOG"; exit 19
        fi
        [[ "$input" == *'Public API, Web and Admin'* ]] || exit 31
        echo health >> "$LOG" ;;
    *) exit 32 ;;
esac
""")
        self.stub("curl", r"""
case "$*" in
    *'api/health'*) echo '{"status":"ok"}' ;;
    *'content_type'*) echo 'text/javascript' ;;
    *) echo '<html><script src="app-wasm.js"></script><script src="admin.js"></script></html>' ;;
esac
""")

    def stub(self, name, body):
        p = self.dir / name
        p.write_text("#!/usr/bin/env bash\n" + body + "\n")
        p.chmod(0o700)

    def invoke(self, *args):
        return subprocess.run(["bash", ".cnb/scripts/deploy-release.sh", *args],
                              cwd=ROOT, env=self.env, text=True, capture_output=True,
                              stdin=subprocess.DEVNULL, timeout=20)

    def test_check_does_not_start_backup_or_upload(self):
        r = self.invoke("--check")
        self.assertEqual(r.returncode, 0, r.stderr)
        self.assertEqual(self.log.read_text().splitlines(), ["check"] * 5 + ["health"])

    def test_failed_backup_prevents_staging_and_migration(self):
        r = self.invoke()
        self.assertEqual(r.returncode, 19, r.stderr)
        self.assertEqual(self.log.read_text().splitlines(), ["check"] * 5 + ["backup"])

    def test_missing_pins_or_standby_stop_before_ssh(self):
        for key in ["DEPLOY_KNOWN_HOSTS", "DEPLOY_STANDBY_HOST", "STANDBY_API_IP"]:
            original = self.env.pop(key)
            self.assertNotEqual(self.invoke().returncode, 0)
            self.assertFalse(self.log.exists())
            self.env[key] = original
