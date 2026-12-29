"""Exercise the metadata script and keep the build independent of any runtime environment."""
import os
from pathlib import Path
import subprocess
import unittest

ROOT = Path(__file__).resolve().parents[2]


class ReleaseTests(unittest.TestCase):
    def plan(self, ref="", version=None):
        env = dict(PATH=os.environ["PATH"], GITHUB_REF=ref, GITHUB_EVENT_NAME="push")
        if version is not None:
            env.update(GITHUB_EVENT_NAME="workflow_dispatch", REQUESTED_VERSION=version)
        result = subprocess.run(["bash", ".github/scripts/release-plan.sh"], cwd=ROOT,
                                env=env, text=True, capture_output=True)
        if result.returncode:
            self.assertFalse(result.stdout)
            return None
        return dict(line.split("=", 1) for line in result.stdout.splitlines())

    def test_tag_and_manual_version(self):
        for prefix in ("v", "server-v"):
            for suffix in ("", "-rc01", "-beta2", "-alpha1"):
                v = "0.1.5" + suffix
                expected = dict(version=v, prerelease="true" if suffix else "false")
                self.assertEqual(self.plan("refs/tags/" + prefix + v), expected)
                self.assertEqual(self.plan(version=v), expected)

    def test_invalid_versions(self):
        self.assertIsNone(self.plan("refs/heads/main"))
        for version in ("", "01.1.0", "bad", "0.1.2-rc00", "0.1.5\nname=1", "v0.1.5"):
            self.assertIsNone(self.plan("refs/tags/server-v" + version))
        self.assertIsNone(self.plan(version="0.1.5\nname=1"))

    def test_workflows_only_build_test_and_publish(self):
        for path in (ROOT / ".github/workflows").glob("*.yml"):
            text = path.read_text().lower()
            for fragment in ("secrets.", "secrets[", "self-hosted", "repository_dispatch",
                             "workflow_dispatches", "check_hosts", "ssh ", "scp ", "--clobber"):
                self.assertNotIn(fragment, text, path)
