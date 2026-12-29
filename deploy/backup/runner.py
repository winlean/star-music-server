"""Star Music single-region, upload-only PostgreSQL backup. Run via systemd."""
import base64
from datetime import datetime, timezone
import hashlib
import hmac
import http.client
import os
from pathlib import Path
import re
import secrets
import subprocess
import sys
import time
from urllib.parse import quote

# A single PUT keeps the CAM policy narrow. Bound RAM on the 2 GiB DB host.
MAX_DUMP = 64 * 1024 * 1024
PREFIX = "/postgres/daily/"


def dump_database(database):
    with subprocess.Popen([
        "pg_dump", "--format=custom", "--no-owner", "--no-privileges",
        "--no-password", "--lock-wait-timeout=30s", "--dbname", database,
    ], stdout=subprocess.PIPE) as proc:
        data = proc.stdout.read(MAX_DUMP + 1)
        if len(data) > MAX_DUMP:
            proc.kill()
            raise RuntimeError("compressed dump exceeds the single-process memory budget")
        if proc.wait() or not data.startswith(b"PGDMP"):
            raise RuntimeError("pg_dump failed or returned an invalid archive")
    return data


def validate_archive(data):
    # Read the table of contents and decompress each entry without creating a file.
    toc = subprocess.run(["pg_restore", "--list"], input=data, stdout=subprocess.PIPE,
                         check=True).stdout
    if toc.count(b" TABLE DATA ") < 10:
        raise RuntimeError("expected at least ten Star Music table data entries")
    subprocess.run(["pg_restore", "--file=/dev/null", "--no-owner", "--no-privileges"],
                   input=data, check=True)


def authorization(path, headers, key_id, secret):
    # COS XML API v5. No query string and only unreserved characters in our paths.
    now = int(time.time())
    duration = f"{now - 60};{now + 600}"
    names = sorted(headers)
    canonical = "&".join(name + "=" + quote(headers[name], safe="") for name in names)
    request = f"put\n{path}\n\n{canonical}\n"
    digest = hashlib.sha1(request.encode()).hexdigest()
    signing_key = hmac.new(secret, duration.encode(), hashlib.sha1).hexdigest().encode()
    signature = hmac.new(signing_key, f"sha1\n{duration}\n{digest}\n".encode(),
                         hashlib.sha1).hexdigest()
    return (f"q-sign-algorithm=sha1&q-ak={key_id}&q-sign-time={duration}"
            f"&q-key-time={duration}&q-header-list={';'.join(names)}"
            f"&q-url-param-list=&q-signature={signature}")


def put(bucket, key_id, secret, archive):
    if not re.fullmatch(r"star-music-backup-[0-9]{7,15}", bucket):
        raise ValueError("expected a Star Music backup bucket, including APPID")
    if not archive or not secret or not re.fullmatch("[a-zA-Z0-9_-]+", key_id):
        raise ValueError("empty archive or missing backup credentials")
    host = f"{bucket}.cos.ap-shanghai.myqcloud.com"
    stamp = datetime.now(timezone.utc).strftime("%Y%m%dT%H%M%SZ")
    path = PREFIX + f"starmusic-{stamp}-{secrets.token_hex(8)}.dump"
    # COS verifies Content-MD5 before accepting a PUT. Sign all security headers.
    headers = {
        "host": host, "content-type": "application/octet-stream",
        "content-length": str(len(archive)),
        "content-md5": base64.b64encode(hashlib.md5(archive, usedforsecurity=False).digest()).decode(),
        "x-cos-acl": "private", "x-cos-forbid-overwrite": "true",
        "x-cos-server-side-encryption": "AES256",
    }
    headers["authorization"] = authorization(path, headers, key_id, secret)
    conn = http.client.HTTPSConnection(host, timeout=90)
    try:
        conn.request("PUT", path, body=archive, headers=headers)
        response = conn.getresponse()
        if response.status != 200:
            raise RuntimeError(f"COS PUT failed (HTTP {response.status})")
        if response.getheader("x-cos-server-side-encryption") != "AES256":
            raise RuntimeError("COS did not confirm SSE-COS, inspect " + path)
    finally:
        conn.close()
    print(f"COS PUT OK {path} bytes={len(archive)} sha256={hashlib.sha256(archive).hexdigest()}")


def main():
    creds = Path(os.environ["CREDENTIALS_DIRECTORY"])
    key_id = (creds / "id").read_text().strip()
    secret = (creds / "key").read_bytes().strip()
    archive = dump_database("starmusic")
    validate_archive(archive)
    put(os.environ["BACKUP_BUCKET"], key_id, secret, archive)


if __name__ == "__main__":
    try:
        main()
    except (RuntimeError, ValueError) as exc:
        sys.exit(f"backup failed: {exc}")
    except Exception as exc:
        # Never log request details, credentials, database contents or environment.
        sys.exit(f"backup failed: {type(exc).__name__}")
