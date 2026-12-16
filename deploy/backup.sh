# 备份：pg_dump → COS，保留 30 天
#
# 为什么不用 WAL 归档：起步阶段每天一次全量足够，RPO 24h 可接受；
# 等有了真实付费用户再上 pgBackRest / WAL-G 做 PITR。
#
# 依赖：coscli（腾讯云 COS 命令行）已配置好凭证
# 用法：放进 crontab，例如 03:10 执行
#   10 3 * * * /opt/starmusic/backup.sh >> /var/log/starmusic-backup.log 2>&1
set -eu

: "${DATABASE_URL:?DATABASE_URL required}"
: "${COS_BUCKET:?COS_BUCKET required}"

STAMP="$(date -u +%Y-%m-%dT%H%M)"
TMP="/tmp/starmusic-${STAMP}.sql.gz"
REMOTE="cos://${COS_BUCKET}/backup/${STAMP}.sql.gz"

echo "[$(date -u +%FT%TZ)] dumping to ${TMP}"
pg_dump --no-owner --no-privileges "${DATABASE_URL}" | gzip -9 > "${TMP}"

# 校验：能列出表头才算成功，避免把截断文件传上去
gzip -t "${TMP}"
TABLES=$(zcat "${TMP}" | grep -c '^CREATE TABLE' || true)
if [ "${TABLES}" -lt 10 ]; then
  echo "ERROR: dump looks truncated (${TABLES} tables)" >&2
  exit 1
fi

echo "[$(date -u +%FT%TZ)] uploading ${REMOTE} (${TABLES} tables)"
coscli cp "${TMP}" "${REMOTE}"

# 本地只留两天，COS 上按生命周期保留 30 天
find /tmp -maxdepth 1 -name 'starmusic-*.sql.gz' -mtime +2 -delete

echo "[$(date -u +%FT%TZ)] done"
