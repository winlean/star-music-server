import base64
import hashlib
import json
from pathlib import Path
import sys
from unittest import TestCase, main, mock

DEPLOY = Path(__file__).resolve().parents[1]
sys.path.insert(0, str(DEPLOY / "backup"))
import runner


class BackupTest(TestCase):
    bucket = "star-music-backup-1234567890"

    def test_cos_signature_against_openssl_fixture(self):
        headers = {
            "content-md5": "mQ/fVh815F3k6TAUm8m0eg==", "x-cos-forbid-overwrite": "true",
            "x-cos-acl": "private", "x-cos-server-side-encryption": "AES256",
            "host": self.bucket + ".cos.ap-shanghai.myqcloud.com",
        }
        with mock.patch.object(runner.time, "time", return_value=1750000060):
            value = runner.authorization("/postgres/daily/t1.dump", headers,
                                         "DUMMY", b"fixture-not-a-real-credential")
        self.assertTrue(value.endswith("q-signature=df7e568ac802e7328ff441bfc0245bca8c0ee5e1"))

    def test_policy_scope_and_required_headers(self):
        policy = json.loads((DEPLOY / "cos-backup-writer.template.json").read_text()
                            .replace("YOUR_APPID", "1234567890"))
        rule, = policy["statement"]
        self.assertEqual(rule["action"], ["name/cos:PutObject"])
        self.assertEqual(rule["effect"], "allow")
        self.assertEqual(rule["resource"], [
            f"qcs::cos:ap-shanghai:uid/1234567890:{self.bucket}/postgres/daily/*"
        ])
        with mock.patch.object(runner.http.client, "HTTPSConnection") as https:
            conn = https.return_value
            conn.getresponse.return_value.status = 200
            conn.getresponse.return_value.getheader.return_value = "AES256"
            with mock.patch("builtins.print"):
                runner.put(self.bucket, "test", b"unused", b"fake archive")
            https.assert_called_once_with(self.bucket + ".cos.ap-shanghai.myqcloud.com", timeout=90)
            conn.request.assert_called_once()
            method, path = conn.request.call_args.args
            self.assertEqual(method, "PUT")
            self.assertRegex(path, r"^/postgres/daily/starmusic-\d{8}T\d{6}Z-[a-f0-9]{16}\.dump$")
            hdr = conn.request.call_args.kwargs["headers"]
            for name, value in rule["condition"]["string_equal"].items():
                self.assertEqual(hdr[name.removeprefix("cos:")], value)
            self.assertEqual(hdr["x-cos-server-side-encryption"], "AES256")
            self.assertEqual(hdr["content-md5"],
                             base64.b64encode(hashlib.md5(b"fake archive").digest()).decode())
            self.assertIn("x-cos-acl;x-cos-forbid-overwrite;x-cos-server-side-encryption",
                          hdr["authorization"])
            conn.close.assert_called_once()

    def test_rejects_wrong_target_and_empty_input(self):
        with mock.patch.object(runner.http.client, "HTTPSConnection") as https:
            for target, body in [("star-music-files-space-1234567890", b"x"),
                                 (self.bucket + ".evil", b"x"), (self.bucket, b"")]:
                with self.assertRaises(ValueError):
                    runner.put(target, "test", b"unused", body)
            https.assert_not_called()

    def test_rejects_conflicts_redirects_auth_errors_and_missing_sse(self):
        with mock.patch.object(runner.http.client, "HTTPSConnection") as https:
            conn = https.return_value
            for code in (301, 403, 409, 500, 200):
                conn.getresponse.return_value.status = code
                conn.getresponse.return_value.getheader.return_value = None
                with self.assertRaises(RuntimeError):
                    runner.put(self.bucket, "test", b"unused", b"dummy")
            self.assertEqual(conn.request.call_count, 5)
            self.assertEqual(conn.close.call_count, 5)

    def test_failed_or_oversize_dump(self):
        with mock.patch.object(runner.subprocess, "Popen") as popen, mock.patch.object(runner, "MAX_DUMP", 8):
            proc = popen.return_value.__enter__.return_value
            for contents, code in [(b"PGDMP", 1), (b"", 0), (b"PGDMP1234", 0)]:
                proc.stdout.read.return_value = contents
                proc.wait.return_value = code
                with self.assertRaises(RuntimeError):
                    runner.dump_database("template1")
            proc.kill.assert_called_once()

    def test_rejects_small_or_truncated_archive(self):
        with mock.patch.object(runner.subprocess, "run") as run:
            run.return_value.stdout = b" TABLE DATA " * 9
            with self.assertRaisesRegex(RuntimeError, "at least ten"):
                runner.validate_archive(b"fixture")
            run.side_effect = [mock.Mock(stdout=b" TABLE DATA " * 10),
                               runner.subprocess.CalledProcessError(1, "pg_restore")]
            with self.assertRaises(runner.subprocess.CalledProcessError):
                runner.validate_archive(b"truncated")


if __name__ == "__main__":
    main()
