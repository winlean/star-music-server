#!/usr/bin/env bash
# 在 DB 机上调用已配置的云端备份。oneshot 执行完成才返回，失败时停止迁移。
set -euo pipefail
exec systemctl start star-music-backup.service
