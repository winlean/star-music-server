#!/usr/bin/env bash
# Initial setup on the database host. Only the write-only COS identity is needed.
set +x
set -euo pipefail
umask 077
ulimit -c 0
base=/opt/star-music-backup
dest=/etc/star-music-backup
pending=/etc/star-music-backup-pending
bucket="${1:-}"
mode="${2:-interactive}"
[[ $EUID == 0 ]] || { echo "请使用数据库机的管理员身份。" >&2; exit 1; }
[[ $bucket =~ ^star-music-backup-[0-9]{7,15}$ ]] || { echo "需要包含 APPID 的上海备份桶名。" >&2; exit 1; }
exec 9>/run/star-music-backup-setup.lock
flock -n 9 || exit 1
if [[ -e "$dest" ]] || systemctl is-enabled --quiet star-music-backup.timer 2>/dev/null; then
    echo "配置已存在，未覆盖。" >&2
    exit 1
fi
for cmd in systemd-creds pg_dump pg_restore; do command -v "$cmd" >/dev/null; done
systemd-analyze verify "$base/star-music-backup.service" "$base/star-music-backup.timer"
echo "目标桶 $bucket，目录 postgres/daily/，SSE-COS，首次上传成功后每天北京时间 03:10 运行。"
case "$mode" in
    --use-prepared)
        [[ -s "$pending/id" && -s "$pending/key" && $(<"$pending/bucket") == "$bucket" ]] || {
            echo "预置凭据不完整或目标桶不一致，停止配置。" >&2
            exit 1
        } ;;
    interactive)
        [[ -t 0 && -t 1 && ! -e "$pending" ]] || { echo "需要交互终端且不能已有预置凭据。" >&2; exit 1; }
        IFS= read -rs -p "备份专用子用户 SecretId: " access_id; echo
        IFS= read -rs -p "备份专用子用户 SecretKey: " access_key; echo
        [[ $access_id =~ ^[a-zA-Z0-9_-]{10,128}$ && $access_key =~ ^[[:graph:]]{16,128}$ ]] || exit 1
        read -r -p "开始首次备份？[y/N] " ok
        [[ $ok == y || $ok == Y ]] || exit 1 ;;
    *) echo "未知配置模式。" >&2; exit 1 ;;
esac
temp=$(mktemp -d /etc/star-music-backup-init.XXXXXXXX)
cleanup() {
    if [[ -d "$temp" ]]; then
        rm -f -- "$temp/id" "$temp/key" "$temp/bucket.env"
        rmdir "$temp"
    fi
}
trap cleanup EXIT
if [[ $mode == --use-prepared ]]; then
    install -m 0600 "$pending/id" "$pending/key" "$temp/"
else
    printf '%s' "$access_id" | systemd-creds encrypt --with-key=host - "$temp/id"
    printf '%s' "$access_key" | systemd-creds encrypt --with-key=host - "$temp/key"
    unset access_id access_key
fi
printf 'BACKUP_BUCKET=%s\n' "$bucket" >"$temp/bucket.env"
install -m 0644 "$base/star-music-backup.service" "$base/star-music-backup.timer" /etc/systemd/system/
systemctl daemon-reload
mv -T "$temp" "$dest"
if ! systemctl start star-music-backup.service; then
    mv -T "$dest" "$temp"
    echo "首次备份失败，未启用定时任务。修正错误后可重试。" >&2
    exit 1
fi
systemctl enable --now star-music-backup.timer
if [[ $mode == --use-prepared ]]; then
    rm -f -- "$pending/id" "$pending/key" "$pending/bucket"
    rmdir "$pending"
fi
systemctl list-timers --all star-music-backup.timer --no-pager
