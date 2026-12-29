#!/usr/bin/env bash
# Send only these requests to the standby. Do not edit DNS, /etc/hosts, or
# disable certificate verification. No account or user media is needed.
set -euo pipefail
ip=${1:?Pass the standby public IPv4 address}
[[ $ip =~ ^[0-9]+\.[0-9]+\.[0-9]+\.[0-9]+$ ]]
get_standby() {
    curl --noproxy '*' --connect-timeout 6 --max-time 20 --retry 1 --retry-connrefused \
        --resolve "$1:443:$ip" -fsS "https://$1$2"
}
for site in music.zxhhyj.com admin.music.zxhhyj.com; do
    health=$(get_standby "$site" /api/health)
    [[ $health == *'"status":"ok"'* ]]
    echo "$site HTTPS and API OK"
    landing=/
    script=admin.js
    if [[ $site == music.zxhhyj.com ]]; then
        landing=/app/
        script=app-wasm.js
    fi
    html=$(get_standby "$site" "$landing")
    [[ $html == *'<html'* && $html == *'<script'* && $html == *"$script"* ]]
    type=$(curl --noproxy '*' --connect-timeout 6 --max-time 20 --resolve "$site:443:$ip" \
        -fsS -o /dev/null -w '%{content_type}' "https://$site$landing$script")
    [[ $type == *javascript* ]]
    echo "$site$landing HTML and JavaScript OK"
done
