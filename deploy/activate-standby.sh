#!/usr/bin/env bash
# Runs on the standby via sync-standby.sh. One atomic config replacement
# selects both static directories and the routing rules.
set -euo pipefail
umask 077
[[ $(hostname -s) == star-music-edge-2 && ${RELEASE:?} =~ ^[0-9]{8}T[0-9]{6}Z$ ]]
exec 8>/run/star-music-standby.lock
flock -n 8
config="/etc/caddy/star-music/$RELEASE"
assets="/srv/star-music/$RELEASE"
live=/etc/caddy/Caddyfile
test -s "$assets/web/index.html"
test -s "$assets/admin/index.html"
chown root:caddy "$config"
chmod 0750 "$config"
chmod -R u=rwX,go=rX "$assets"
sed -i "s|/star-music/current/|/star-music/$RELEASE/|g" "$config/Caddyfile"
caddy fmt --overwrite "$config/Caddyfile"
chown root:caddy "$config/Caddyfile"
chmod 0640 "$config/Caddyfile"
runuser -u caddy -- caddy validate --config "$config/Caddyfile" --adapter caddyfile
active=0
if systemctl is-active --quiet caddy; then
    active=1
    grep -q '^# Backup for the two production sites' "$live" || { echo 'Refusing to replace another active site' >&2; exit 1; }
fi
cp -p "$live" "$config/previous.conf"
replace_config() {
    install -m 0640 -o root -g caddy "$1" "$live.next-$RELEASE"
    mv -fT "$live.next-$RELEASE" "$live"
}
recover() {
    local rc=$?
    trap - EXIT
    if ((rc)); then
        echo 'Standby check failed. Restoring previous configuration.' >&2
        replace_config "$config/previous.conf"
        if ((active)); then
            systemctl reload-or-restart caddy
        else
            systemctl stop caddy
        fi
    fi
    exit "$rc"
}
trap recover EXIT
replace_config "$config/Caddyfile"
systemctl reload-or-restart caddy
# On first boot Caddy obtains its own certificates asynchronously.
for site in music.zxhhyj.com admin.music.zxhhyj.com; do
    ready=false
    for _ in {1..45}; do
        if curl --noproxy '*' -fsS --max-time 4 --resolve "$site:443:127.0.0.1" \
            "https://$site/api/health" -o /dev/null 2>/dev/null; then
            ready=true
            break
        fi
        sleep 2
    done
    [[ $ready == true ]] || { echo "Timed out waiting for $site" >&2; exit 1; }
done
local_get() {
    curl --noproxy '*' --retry 2 --retry-connrefused --max-time 10 -fsS \
        --resolve "$1:443:127.0.0.1" "https://$1$2"
}
for site in music.zxhhyj.com admin.music.zxhhyj.com; do
    health=$(local_get "$site" /api/health)
    [[ "$health" == *'"status":"ok"'* ]]
done
local_get music.zxhhyj.com /app/ | cmp - "$assets/web/index.html"
local_get admin.music.zxhhyj.com / | cmp - "$assets/admin/index.html"
systemctl enable caddy
systemctl is-active --quiet caddy
trap - EXIT
printf 'Standby release %s active and verified on loopback.\n' "$RELEASE"
