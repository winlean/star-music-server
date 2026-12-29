#!/usr/bin/env bash
# Refresh a pre-provisioned Star Music standby from the live release.
# Requires the verified host key file, a project deploy identity and Caddy.
set -euo pipefail
umask 077
cd "$(dirname "$0")/../.."
primary=${DEPLOY_EDGE_HOST:?}
standby=${DEPLOY_STANDBY_HOST:?}
backend=${STANDBY_API_IP:?}
[[ $primary != "$standby" && $primary =~ ^[0-9.]+$ && $standby =~ ^[0-9.]+$ ]]
[[ $backend =~ ^10\.[0-9]{1,3}\.[0-9]{1,3}\.[0-9]{1,3}$ ]]
opts=(-i "${DEPLOY_SSH_KEY_FILE:?}" -o BatchMode=yes -o IdentitiesOnly=yes -o ForwardAgent=no
      -o StrictHostKeyChecking=yes -o UserKnownHostsFile="${DEPLOY_KNOWN_HOSTS_FILE:?}"
      -o ConnectTimeout=12 -o ServerAliveInterval=15 -o ServerAliveCountMax=4)
# Command arguments are intentionally expanded here, only after validation.
# shellcheck disable=SC2029
on_primary() { ssh "${opts[@]}" "root@$primary" "$@"; }
# shellcheck disable=SC2029
on_standby() { ssh "${opts[@]}" "root@$standby" "$@"; }
release=$(date -u +%Y%m%dT%H%M%SZ)
stage="/srv/star-music/$release"
config="/etc/caddy/star-music/$release"

on_standby "set -eu; test \"\$(hostname -s)\" = star-music-edge-2; test -x /usr/bin/caddy
    curl -fsS -m 5 http://$backend:8081/api/health | grep -q '\"status\":\"ok\"'
    curl -fsS -m 5 -o /dev/null http://$backend:8082/api/v1/media/health
    install -d -m 755 /srv/star-music
    install -d -m 750 -g caddy /etc/caddy/star-music
    mkdir -m 700 $stage $config"
digest='find web admin -type f -print0 | LC_ALL=C sort -z | xargs -0 sha256sum | sha256sum'
# shellcheck disable=SC2016
on_primary 'cd /srv && test -s web/index.html && test -s admin/index.html &&
    test -z "$(find web admin \( ! -type d ! -type f -o -name "*.key" -o -name "*.pem" -o -name ".env*" \) -print -quit)"'
if [[ ${1:-} == --issue-initial ]]; then
    on_standby "mv /srv/star-music/initial/web /srv/star-music/initial/admin $stage/"
else
    on_primary 'tar -C /srv -cf - web admin' | on_standby "tar -C $stage --no-same-owner -xf -"
fi
expected=$(on_primary "set -eo pipefail; cd /srv; $digest")
actual=$(on_standby "set -eo pipefail; cd $stage; $digest")
[[ -n "$actual" && $actual == "$expected" ]] || { echo 'Inconsistent release' >&2; exit 1; }

sed -e "s/{\$STAR_STANDBY_API}/$backend:8081/g" -e "s/{\$STAR_STANDBY_DATA}/$backend:8082/g" \
    deploy/Caddyfile.standby | on_standby "cat > $config/Caddyfile"
# The primary currently receives both hostnames. For a new certificate only,
# route the two sites' HTTP-01 challenges (after HTTP -> HTTPS) to Caddy on
# the standby. No production private key or ACME account is shared.
if [[ ${1:-} == --issue-initial || ${1:-} == --issue ]]; then
    dest=${STANDBY_PRIVATE_IP:?}
    [[ $dest =~ ^10\.[0-9]{1,3}\.[0-9]{1,3}\.[0-9]{1,3}$ ]]
    on_standby "ip -o -4 addr show scope global | grep -F ' $dest/' >/dev/null"
    proof="sm-proof-$release"
    remove_validation() {
        local result=$?
        trap - EXIT
        on_primary "PROOF=$proof bash -s" <<'CLEANUP'
set -euo pipefail
api=http://127.0.0.1:2019
code=$(curl --max-time 15 -sS -X DELETE -o /dev/null -w '%{http_code}' "$api/id/$PROOF")
[[ $code == 200 || $code == 204 || $code == 404 ]]
systemctl stop "$PROOF.timer" || true
caddy adapt --config /etc/caddy/Caddyfile 2>/dev/null | python3 -c '
import json,sys,urllib.request
expected=json.load(sys.stdin)
with urllib.request.urlopen("http://127.0.0.1:2019/config/",timeout=5) as res:
    if json.load(res)!=expected: sys.exit("Live config changed. Verify primary.")
print("Original primary configuration verified.")'
CLEANUP
        exit "$result"
    }
    on_primary "PROOF=$proof DEST=$dest bash -s" <<'VALIDATION'
set -euo pipefail
api=http://127.0.0.1:2019
caddy adapt --config /etc/caddy/Caddyfile 2>/dev/null | python3 -c '
import json,sys,urllib.request
expected=json.load(sys.stdin)
with urllib.request.urlopen("http://127.0.0.1:2019/config/",timeout=5) as res:
    if json.load(res)!=expected: sys.exit("Live config differs from disk")'
# Remove only the temporary route, even if the deploy runner disconnects.
systemd-run --quiet --collect --unit="$PROOF" --on-active=5m --timer-property=AccuracySec=1s \
    /usr/bin/curl --max-time 15 -fsS -X DELETE "$api/id/$PROOF"
python3 - <<'ROUTE' | curl --max-time 15 -fsS -H 'Content-Type: application/json' -X PUT --data-binary @- "$api/config/apps/http/servers/srv0/routes/0"
import json,os
print(json.dumps({
    "@id":os.environ["PROOF"], "terminal":True,
    "match":[{"host":["music.zxhhyj.com","admin.music.zxhhyj.com"],
              "method":["GET"],
              "path_regexp":{"pattern":r"^/\.well-known/acme-challenge/[a-zA-Z0-9_-]{22,128}$"}}],
    "handle":[{"handler":"reverse_proxy","upstreams":[{"dial":os.environ["DEST"]+":80"}]}]
}))
ROUTE
VALIDATION
    trap remove_validation EXIT
fi
on_standby "RELEASE=$release bash -s" < deploy/activate-standby.sh
