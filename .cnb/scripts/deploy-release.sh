#!/usr/bin/env bash
#
# 把一次 tag 发布产物部署到现有服务器（Rocky Linux + systemd + Caddy）。
#
# 拓扑（主机地址通过 DEPLOY_*_HOST 环境变量注入）：
#   - edge : star-music-api / star-music-data + Web/Admin 静态 + Caddy
#   - api  : star-music-api / star-music-data / star-music-worker
#   - media: star-music-data
#   - db   : PostgreSQL（部署前 pg_dump 备份）
#
# 部署顺序：
#   1. 上传新二进制到所有应用节点（先不替换运行中的二进制）
#   2. 备份数据库，并在 api 节点用 staging 二进制执行 ROLE=migrate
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

version="${RELEASE_VERSION:-${CNB_BRANCH:-}}"
version="${version#server-v}"
version="${version#v}"
[[ -n "$version" ]] || { echo "RELEASE_VERSION is required" >&2; exit 1; }

binary="server-native/build/bin/linuxX64/releaseExecutable/star-music-server.kexe"
web_dir="app-wasm/build/dist/wasmJs/productionExecutable"
admin_dir="admin/build/dist/wasmJs/productionExecutable"
[[ -s "$binary" ]] || { echo "Missing server binary: $binary" >&2; exit 1; }
[[ -s "$web_dir/index.html" ]] || { echo "Missing Web distribution: $web_dir" >&2; exit 1; }
[[ -s "$admin_dir/index.html" ]] || { echo "Missing admin distribution: $admin_dir" >&2; exit 1; }

edge_host="${DEPLOY_EDGE_HOST:?DEPLOY_EDGE_HOST is required}"
api_host="${DEPLOY_API_HOST:?DEPLOY_API_HOST is required}"
media_host="${DEPLOY_MEDIA_HOST:?DEPLOY_MEDIA_HOST is required}"
db_host="${DEPLOY_DB_HOST:?DEPLOY_DB_HOST is required}"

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
: > "$known_hosts"
ssh_opts=(-i "$key" -o IdentitiesOnly=yes -o StrictHostKeyChecking=accept-new \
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

# 5 分钟内允许一次部署只有一个时间戳，回滚时用它找回备份。
ts="$(date -u +%Y%m%dT%H%M%SZ)"
log "Deploying Star Music ${version} on ${ts}"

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

    # 恢复二进制并重启仍旧 active 的单元。
    for host in "$media_host" "$edge_host" "$api_host"; do
        ssh_do "$host" "TS='$ts' bash -s" <<'REMOTE' || true
set +e
ts="$TS"
backup="/opt/star-music/bin/star-music-server.rollback-$ts"
rm -f /opt/star-music/bin/star-music-server.stage
if [[ -x "$backup" ]]; then
    install -m 0755 "$backup" /opt/star-music/bin/star-music-server
    for unit in star-music-api star-music-data star-music-worker; do
        if systemctl is-active --quiet "$unit"; then
            systemctl restart "$unit"
        fi
    done
    echo "Restored binary on $(hostname)"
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

log "Backing up PostgreSQL on ${db_host}"
ssh_do "$db_host" "TS='$ts' bash -s" <<'REMOTE'
set -euo pipefail
install -d -m 700 /var/backups/star-music
out="/var/backups/star-music/starmusic-${TS}.dump"
runuser -u postgres -- pg_dump -Fc starmusic > "$out"
chmod 600 "$out"
ls -lh "$out"
REMOTE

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
    ssh_do "$host" "TS='$ts' bash -s" <<'REMOTE'
set -euo pipefail
ts="$TS"
current=/opt/star-music/bin/star-music-server
staged=/opt/star-music/bin/star-music-server.stage
[[ -x "$staged" ]] || { echo "Staging binary missing on $(hostname)" >&2; exit 1; }
cp -a "$current" "$current.rollback-$ts"
install -m 0755 "$staged" "$current"
rm -f "$staged"

env_value() {
    awk -F= -v key="$2" '$1 == key { print substr($0, index($0, "=") + 1); exit }' "$1"
}

health_url() {
    local file="$1" port="$2" path="$3"
    local host
    host="$(env_value "$file" STAR_HOST)"
    printf 'http://%s:%s%s' "${host:-127.0.0.1}" "$port" "$path"
}

restart_unit() {
    local unit="$1" url="$2"
    if ! systemctl is-active --quiet "$unit"; then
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
            echo "$unit is healthy at $url"
            return 0
        fi
        sleep 1
    done
    echo "Health check failed for $unit ($url)" >&2
    journalctl -u "$unit" -n 40 --no-pager >&2 || true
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
ssh_do "$edge_host" 'bash -s' <<'REMOTE'
set -euo pipefail
api="$(curl -fsS --max-time 10 https://music.zxhhyj.com/api/health)"
[[ "$api" == *'"status":"ok"'* ]] || { echo "Unexpected API health: $api" >&2; exit 1; }
curl -fsS --max-time 10 -o /dev/null https://music.zxhhyj.com/app/
curl -fsS --max-time 10 -o /dev/null https://admin.music.zxhhyj.com/
echo "Public API, Web and Admin are reachable"
REMOTE

log "Deployment of ${version} completed"
