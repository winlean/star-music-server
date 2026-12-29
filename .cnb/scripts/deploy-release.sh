#!/usr/bin/env bash
#
# 把一次 tag 发布产物部署到现有服务器（Rocky Linux + systemd + Caddy）。
#
# 拓扑（主机地址通过 DEPLOY_*_HOST 环境变量注入）：
#   - edge : star-music-api / star-music-data + Web/Admin 静态 + Caddy
#   - api  : star-music-api / star-music-data / star-music-worker
#   - media: star-music-data
#   - db   : PostgreSQL（部署前运行 star-music-backup.service，备份至上海 COS）
#
# 部署顺序：
#   1. 确认数据库云备份成功，再上传新二进制到所有应用节点
#   2. 在 api 节点用 staging 二进制执行 ROLE=migrate
#   3. 逐台替换二进制，只重启原本 active 的 systemd 单元，做本机健康检查
#   4. 原子替换 edge 上的 /srv/web、/srv/admin
#   5. 检查公网 api / web / admin 入口
#   任何一步失败都尽量回滚二进制和静态目录（数据库迁移不回滚）。
#
# 依赖环境变量：
#   DEPLOY_SSH_KEY_B64 或 DEPLOY_SSH_KEY_FILE：root SSH 私钥
#   RELEASE_VERSION（流水线里可由 CNB_BRANCH 推导，去掉开头的 v）
set -Eeuo pipefail

log() { printf '\n==> %s\n' "$*" >&2; }

case "${1:-}" in
    "") check_only=false ;;
    --check) check_only=true ;;
    *) echo "Usage: $0 [--check]" >&2; exit 2 ;;
esac

version="${RELEASE_VERSION:-${CNB_BRANCH:-}}"
version="${version#server-v}"
version="${version#v}"
[[ $version =~ ^[0-9]+\.[0-9]+\.[0-9]+(-(alpha|beta|rc)[0-9]+)?$ ]] || { echo "Invalid release version" >&2; exit 1; }

binary="server-native/build/bin/linuxX64/releaseExecutable/star-music-server.kexe"
web_dir="app-wasm/build/dist/wasmJs/productionExecutable"
admin_dir="admin/build/dist/wasmJs/productionExecutable"
if [[ -n ${RELEASE_ASSETS:-} ]]; then
    binary="$RELEASE_ASSETS/star-music-server-$version-linux-x64.kexe"
    web_dir="$RELEASE_ASSETS/web"
    admin_dir="$RELEASE_ASSETS/admin"
fi
[[ -s "$binary" ]] || { echo "Missing server binary: $binary" >&2; exit 1; }
[[ -s "$web_dir/index.html" ]] || { echo "Missing Web distribution: $web_dir" >&2; exit 1; }
[[ -s "$admin_dir/index.html" ]] || { echo "Missing admin distribution: $admin_dir" >&2; exit 1; }

edge_host="${DEPLOY_EDGE_HOST:?DEPLOY_EDGE_HOST is required}"
api_host="${DEPLOY_API_HOST:?DEPLOY_API_HOST is required}"
media_host="${DEPLOY_MEDIA_HOST:?DEPLOY_MEDIA_HOST is required}"
db_host="${DEPLOY_DB_HOST:?DEPLOY_DB_HOST is required}"

standby_host=${DEPLOY_STANDBY_HOST:-}
backend=${STANDBY_API_IP:-}
if [[ ${GITHUB_ACTIONS:-} == true ]]; then
    : "${standby_host:?Missing standby host}" "${DEPLOY_KNOWN_HOSTS:?Missing trusted host keys}"
fi
hosts=("$db_host" "$api_host" "$edge_host" "$media_host")
if [[ -n $standby_host ]]; then
    [[ $backend =~ ^10\.[0-9]{1,3}\.[0-9]{1,3}\.[0-9]{1,3}$ ]] || { echo "Invalid private upstream" >&2; exit 1; }
    hosts+=("$standby_host")
else
    backend=
fi
[[ $(printf '%s\n' "${hosts[@]}" | sort -u | wc -l) -eq ${#hosts[@]} ]] || { echo "Duplicate node address" >&2; exit 1; }

tmp="$(mktemp -d)"
trap 'rm -rf "$tmp"' EXIT
umask 077

key="$tmp/deploy_key"
if [[ -n "${DEPLOY_SSH_KEY_B64:-}" ]]; then
    printf '%s' "$DEPLOY_SSH_KEY_B64" | base64 -d > "$key"
elif [[ -n "${DEPLOY_SSH_KEY_FILE:-}" ]]; then
    cp "$DEPLOY_SSH_KEY_FILE" "$key"
else
    echo "DEPLOY_SSH_KEY_B64 or DEPLOY_SSH_KEY_FILE is required" >&2
    exit 1
fi
chmod 600 "$key"

known_hosts="$tmp/known_hosts"
if [[ -n ${DEPLOY_KNOWN_HOSTS:-} ]]; then
    printf '%s\n' "$DEPLOY_KNOWN_HOSTS" > "$known_hosts"
    for host in "${hosts[@]}"; do
        ssh-keygen -F "$host" -f "$known_hosts" >/dev/null || { echo "Missing SSH pin" >&2; exit 1; }
    done
    strict=yes
else
    # Legacy CNB deployments without the GitHub host pin set.
    : > "$known_hosts"
    strict=accept-new
fi
unset DEPLOY_SSH_KEY_B64 DEPLOY_KNOWN_HOSTS
ssh_opts=(-i "$key" -o IdentitiesOnly=yes -o IdentityAgent=none -o BatchMode=yes \
    -o ForwardAgent=no -o StrictHostKeyChecking="$strict" \
    -o UserKnownHostsFile="$known_hosts" -o ConnectTimeout=15 \
    -o ServerAliveInterval=15 -o ServerAliveCountMax=4)

ssh_do() {
    local host="$1"
    shift
    ssh "${ssh_opts[@]}" "root@$host" "$@"
}

scp_do() {
    local src="$1" host="$2" dst="$3"
    scp -q "${ssh_opts[@]}" "$src" "root@$host:$dst"
}

check_node() {
    log "Checking $1"
    ssh_do "$2" "bash -s -- $1 '$backend'" < deploy/check-node.sh
}

check_node db "$db_host"
check_node api "$api_host"
check_node edge "$edge_host"
check_node media "$media_host"
proxies=
if [[ -n $standby_host ]]; then
    check_node standby "$standby_host"
    # Determine the exact source addresses used to reach this API node.
    route_address() {
        local source
        source=$(ssh_do "$1" "ip -4 route get '$backend'" | awk '{for(i=1;i<NF;i++) if($i=="src") print $(i+1)}')
        [[ $source =~ ^10\.[0-9]{1,3}\.[0-9]{1,3}\.[0-9]{1,3}$ ]] || return 1
        printf '%s' "$source"
    }
    primary_ip=$(route_address "$edge_host")
    standby_ip=$(route_address "$standby_host")
    [[ $primary_ip != "$standby_ip" && $primary_ip != "$backend" && $standby_ip != "$backend" ]]
    proxies="127.0.0.1,::1,$backend,$primary_ip,$standby_ip"
fi

verify_primary() {
    ssh_do "$edge_host" 'bash -s' <<'HEALTH'
set -euo pipefail
api="$(curl -fsS --max-time 10 https://music.zxhhyj.com/api/health)"
[[ "$api" == *'"status":"ok"'* ]] || { echo "Unexpected API health" >&2; exit 1; }
curl -fsS --max-time 10 -o /dev/null https://music.zxhhyj.com/app/
curl -fsS --max-time 10 -o /dev/null https://admin.music.zxhhyj.com/
echo "Public API, Web and Admin are reachable"
HEALTH
}

if [[ $check_only == true ]]; then
    verify_primary
    if [[ -n $standby_host ]]; then bash deploy/check-standby.sh "$standby_host"; fi
    log "Read-only preflight passed. No backup, migration, restarts or file changes."
    exit 0
fi
# Only the deploy path below may change a server.
ts="$(date -u +%Y%m%dT%H%M%SZ)"
log "Deploying Star Music ${version} on ${ts}"

log "Backing up PostgreSQL to COS before staging"
ssh_do "$db_host" 'bash -s' < deploy/backup.sh

rollback() {
    local rc=$?
    set +eE
    trap - ERR
    printf '\n!! Deployment failed (exit %s); attempting rollback...\n' "$rc" >&2

    # 恢复静态目录（若已替换）。
    ssh_do "$edge_host" "TS='$ts' bash -s" <<'REMOTE' || true
set +e
ts="$TS"
for name in web admin; do
    if [[ -d "/srv/$name.rollback-$ts" ]]; then
        rm -rf "/srv/$name"
        mv "/srv/$name.rollback-$ts" "/srv/$name" && echo "Restored /srv/$name"
    fi
    rm -rf "/srv/$name.next"
done
REMOTE

    # 恢复原配置和二进制，并重启部署前处于 active 的单元。
    for host in "$media_host" "$edge_host" "$api_host"; do
        ssh_do "$host" "TS='$ts' bash -s" <<'REMOTE' || true
set +e
ts="$TS"
backup="/opt/star-music/bin/star-music-server.rollback-$ts"
rm -f /opt/star-music/bin/star-music-server.stage
if [[ -x "$backup" && -s "$backup.units" ]]; then
    for unit in star-music-api star-music-data; do
        proxy="/etc/systemd/system/$unit.service.d/50-star-proxies.conf"
        if [[ -e "$backup.$unit.previous" ]]; then
            install -m 0644 "$backup.$unit.previous" "$proxy"
        elif [[ -e "$backup.$unit.absent" ]]; then
            rm -f "$proxy"
        fi
    done
    systemctl daemon-reload
    install -m 0755 "$backup" /opt/star-music/bin/star-music-server || exit 1
    while IFS= read -r unit; do
        systemctl restart "$unit" || echo "Failed to restore $unit" >&2
    done < "$backup.units"
    echo "Restored application binary"
fi
REMOTE
    done

    printf 'Rollback finished; database migrations are not rolled back by design.\n' >&2
    exit "$rc"
}
trap rollback ERR

stage_binary() {
    local host="$1"
    scp_do "$binary" "$host" "/opt/star-music/bin/star-music-server.stage"
    local local_sha remote_sha
    local_sha="$(sha256sum "$binary" | awk '{print $1}')"
    remote_sha="$(ssh_do "$host" 'sha256sum /opt/star-music/bin/star-music-server.stage' | awk '{print $1}')"
    [[ "$local_sha" == "$remote_sha" ]] || {
        printf 'Binary checksum mismatch on %s\n' "$host" >&2
        return 1
    }
    ssh_do "$host" 'chmod 0755 /opt/star-music/bin/star-music-server.stage'
    printf 'Staged binary on %s\n' "$host"
}

log "Staging binary on application nodes"
stage_binary "$api_host"
stage_binary "$edge_host"
stage_binary "$media_host"

log "Running database migration on ${api_host}"
ssh_do "$api_host" "TS='$ts' bash -s" <<'REMOTE'
set -euo pipefail
systemd-run --wait --pipe --quiet --collect \
    --unit="star-music-migrate-${TS}" \
    -p EnvironmentFile=/etc/star-music/env \
    -p Environment=ROLE=migrate \
    /opt/star-music/bin/star-music-server.stage
REMOTE

# 逐台替换并重启。每台机器只重启部署前 active 的单元，避免无意启动 m1 的 worker。
apply_host() {
    local host="$1"
    log "Applying binary and restarting active services on ${host}"
    local trusted=
    if [[ $host == "$api_host" ]]; then trusted=$proxies; fi
    ssh_do "$host" "TS='$ts' TRUSTED='$trusted' bash -s" <<'REMOTE'
set -euo pipefail
ts="$TS"
current=/opt/star-music/bin/star-music-server
staged=/opt/star-music/bin/star-music-server.stage
[[ -x "$staged" ]] || { echo "Staging binary missing on $(hostname)" >&2; exit 1; }
backup="$current.rollback-$ts"
cp -a "$current" "$backup"
for unit in star-music-api star-music-data star-music-worker; do
    if systemctl is-active --quiet "$unit"; then printf '%s\n' "$unit"; fi
done > "$backup.units"
test -s "$backup.units"
# The API node receives requests from both edges and its own Caddy.
# Explicit settings in the existing EnvironmentFiles still take precedence.
if [[ -n $TRUSTED ]]; then
    for unit in star-music-api star-music-data; do
        dir="/etc/systemd/system/$unit.service.d"
        install -d -m 0755 "$dir"
        proxy="$dir/50-star-proxies.conf"
        if [[ -e $proxy ]]; then
            cp -p "$proxy" "$backup.$unit.previous"
        else
            touch "$backup.$unit.absent"
        fi
        printf '[Service]\nEnvironment=STAR_TRUSTED_PROXIES=%s\n' "$TRUSTED" > "$proxy.new"
        mv -f "$proxy.new" "$proxy"
    done
    systemctl daemon-reload
fi
install -m 0755 "$staged" "$current"
rm -f "$staged"

env_value() {
    awk -F= -v key="$2" '$1 == key { print substr($0, index($0, "=") + 1); exit }' "$1"
}

health_url() {
    local file="$1" port="$2" path="$3"
    local host
    host="$(env_value "$file" STAR_HOST)"
    if [[ -z "$host" ]]; then host="$(env_value /etc/star-music/env STAR_HOST)"; fi
    printf 'http://%s:%s%s' "${host:-127.0.0.1}" "$port" "$path"
}

restart_unit() {
    local unit="$1" url="$2"
    if ! grep -Fxq "$unit" "$backup.units"; then
        echo "Skipping inactive unit $unit"
        return 0
    fi
    systemctl restart "$unit"
    if [[ -z "$url" ]]; then
        sleep 2
        systemctl is-active --quiet "$unit"
        return 0
    fi
    # systemd 的 Restart=always 会在端口释放后自动重启；给足重试窗口。
    for _ in $(seq 1 90); do
        if curl -fsS --max-time 3 "$url" >/dev/null 2>&1; then
            echo "$unit is healthy"
            return 0
        fi
        sleep 1
    done
    echo "Health check failed for $unit" >&2
    echo "See the server journal for $unit." >&2
    return 1
}

restart_unit star-music-api "$(health_url /etc/star-music/env 8081 /api/health)"
restart_unit star-music-data "$(health_url /etc/star-music/env.data 8082 /api/v1/media/health)"
restart_unit star-music-worker ""
REMOTE
}

# 先 api 节点再 edge、media；Caddy 会在重启窗口内把流量转到另一台。
apply_host "$api_host"
apply_host "$edge_host"
apply_host "$media_host"

stage_static() {
    local name="$1" dir="$2"
    log "Staging ${name} static files on ${edge_host}"
    tar -C "$dir" -cf - . | ssh "${ssh_opts[@]}" "root@$edge_host" \
        "rm -rf /srv/$name.next && mkdir -p /srv/$name.next && tar -C /srv/$name.next -xf -"
}

log "Deploying Web and Admin static files"
stage_static web "$web_dir"
stage_static admin "$admin_dir"
ssh_do "$edge_host" "TS='$ts' bash -s" <<'REMOTE'
set -euo pipefail
ts="$TS"
for name in web admin; do
    [[ -s "/srv/$name.next/index.html" ]] || { echo "Missing /srv/$name.next/index.html" >&2; exit 1; }
    if [[ -e "/srv/$name" ]]; then
        mv "/srv/$name" "/srv/$name.rollback-$ts"
    fi
    mv "/srv/$name.next" "/srv/$name"
    if [[ -d "/srv/$name.rollback-$ts" ]]; then
        chown -R --reference="/srv/$name.rollback-$ts" "/srv/$name"
    fi
    chmod -R a+rX "/srv/$name"
    echo "Activated /srv/$name"
done
REMOTE

log "Verifying public entry points"
verify_primary

# The primary rollout has passed its public checks. A standby sync failure
# should fail the job without rolling a healthy production release back.
trap - ERR
if [[ -n "${DEPLOY_STANDBY_HOST:-}" ]]; then
    log "Synchronizing standby static files and Caddy routes"
    if [[ $strict != yes ]]; then
        printf '%s\n' "${STANDBY_KNOWN_HOSTS:?Verified primary and standby SSH host keys are required}" > "$known_hosts"
    fi
    DEPLOY_KNOWN_HOSTS_FILE="$known_hosts" DEPLOY_SSH_KEY_FILE="$key" \
        bash .cnb/scripts/sync-standby.sh
    bash deploy/check-standby.sh "$DEPLOY_STANDBY_HOST"
fi
log "Deployment of ${version} completed"
