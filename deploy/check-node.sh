#!/usr/bin/env bash
# Runs over pinned SSH. Only read role and readiness information.
set -euo pipefail
role=${1:?}
check_active() {
    for unit in "$@"; do
        systemctl is-active --quiet "$unit" || { echo "Inactive service: $unit" >&2; exit 1; }
    done
}
case "$role" in
    db)
        check_active star-music-backup.timer
        systemctl is-enabled --quiet star-music-backup.timer
        test "$(systemctl show -p Result --value star-music-backup.service)" = success
        test -s /etc/star-music-backup/bucket.env
        test -s /etc/star-music-backup/id
        test -s /etc/star-music-backup/key
        runuser -u postgres -- pg_isready -q -d starmusic
        exit 0 ;;
    standby)
        [[ $(hostname -s) == star-music-edge-2 ]]
        check_active caddy
        test -x /usr/bin/caddy
        [[ ${2:?} =~ ^10\.[0-9]{1,3}\.[0-9]{1,3}\.[0-9]{1,3}$ ]]
        health=$(curl -fsS --max-time 8 "http://$2:8081/api/health")
        [[ $health == *'"status":"ok"'* ]]
        curl -fsS --max-time 8 "http://$2:8082/api/v1/media/health" -o /dev/null
        exit 0 ;;
    api) check_active star-music-api star-music-data star-music-worker ;;
    edge)
        check_active star-music-api star-music-data caddy
        test -s /srv/web/index.html && test -s /srv/admin/index.html || exit 1 ;;
    media) check_active star-music-data ;;
    *) exit 1 ;;
esac
test -x /opt/star-music/bin/star-music-server
# env.data overrides selected entries from env. Never print configuration values.
python3 - "$role" "${2:-}" <<'PY'
import sys
from pathlib import Path
role, backend = sys.argv[1:]
env = {}
for filename in ("env", "env.data"):
    for line in Path("/etc/star-music", filename).read_text().splitlines():
        if "=" in line and not line.startswith("#"):
            key, value = line.split("=", 1)
            env[key] = value.strip().strip("\"'")
    if filename == "env" and role == "media":
        continue
    signing = env.get("PLAY_SIGN_SECRET", "")
    if min(len(signing), len(env.get("ACCESS_TOKEN_SECRET", signing))) < 32:
        sys.exit("Signing configuration does not meet production requirements")
    if any(env.get(name) == "true" for name in ("STAR_DEVELOPMENT", "HUAWEI_IAP_ALLOW_UNTRUSTED_ROOT")):
        sys.exit("Development settings are enabled")
    if role == "api" and backend and env.get("STAR_HOST") != backend:
        sys.exit("Unexpected API bind address")
PY
