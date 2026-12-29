# Star Music 数据库单桶异地备份

广州数据库机每天北京时间 03:10 导出一次 PostgreSQL 的 `starmusic` 库。备份通过 HTTPS 上传到上海 COS 的 `postgres/daily/`，保留 30 天。对象名中的时间使用 UTC。COS 使用 SSE-COS 托管加密，恢复时不需要额外的密码。具备对象下载权限的身份可以拿到解密后的归档，必须保护管理员账号与恢复权限。

## 重新部署

1. 上海 COS 备份桶设为私有读写，开启 SSE-COS，关闭版本控制。仅为 `postgres/daily/` 设置当前版本创建 30 天后过期删除，确认该前缀下没有其他用途的文件。版本控制开启时禁止覆盖请求头无效。
2. 创建仅编程访问的普通 CAM 子用户。将 `deploy/cos-backup-writer.template.json` 中两处 `YOUR_APPID` 换成实际数字，保留 [CAM 资源格式](https://cloud.tencent.com/document/product/598/10606) 中的 `uid/`。只关联这条自定义策略，不添加用户组、COS 全读写或管理权限。备份身份不能列出、下载、删除或覆盖备份。
3. 数据库机需要本机 PostgreSQL 客户端、Python 3.9 以上及支持加密凭据的 systemd。将 `deploy/backup/` 的四个文件以 root 所有、其他用户不可写的方式放入 `/opt/star-music-backup/`。目录可遍历、脚本可执行，其他文件可读。
4. 首次配置可在数据库机可信终端运行 `sudo /opt/star-music-backup/configure.sh star-music-backup-实际APPID`，只在隐藏提示内输入备份专用密钥。自动化部署可预置仅 root 可访问的 `/etc/star-music-backup-pending/`，目录中 `id` 和 `key` 是分别以同名标识封装的 systemd 主机加密凭据，`bucket` 保存完整桶名。此时在上述命令后加 `--use-prepared`。不要把密钥放在命令行、仓库、聊天或日志中。
5. 首次上传成功后才启用定时器。确认成功后再发布使用新脚本的版本。已配置的机器无需重跑初始化。主机丢失时可重新签发备份子账号密钥，旧备份仍可用独立的授权身份读取。

## 验收与监控

- `sudo systemctl list-timers --all star-music-backup.timer` 检查下次运行时间。正常情况下 timer 为 active，单次任务成功退出后 service 为 inactive。
- `sudo journalctl -u star-music-backup.service -n 30 --no-pager` 查看上传回执中的对象名、字节数和 SHA-256。任务失败会记录在 journal，目前没有外部消息通知。
- `sudo systemctl start star-music-backup.service` 手工运行一次。GitHub Actions 的发布脚本在修改应用节点和迁移前也会调用该任务，失败时停止发布，不回退到本地备份。旧版创建的磁盘备份不会自动迁移或删除。
- 归档为 PostgreSQL 自带压缩的 custom 格式。导出和归档解析使用内存，服务禁用交换及核心转储。COS 会校验 Content-MD5，脚本会核对上传成功与 AES256 加密回执。压缩归档超过 64 MiB 时任务会失败，需在接近上限前调整。
- 只备份单个数据库，不含集群角色、服务器配置、COS 音乐文件或 WAL。只做每日备份时，正常情况下最多可能损失两次备份间的约 24 小时数据。

## 云端恢复演练

使用独立授权的只读身份，为单个备份对象签发短时读取授权。通过 HTTPS 在隔离的云主机上读取对象，核对 SSE-COS、大小与上传时记录的 SHA-256。签名和归档都不得进入日志。无需手工解密，不在个人电脑或服务器磁盘保存归档。

隔离环境里使用同一或更新版本的 PostgreSQL 客户端。将临时实例放在独立的内存文件系统，禁止外部连接、交换与核心转储。先创建空的演练库，显式指定其 socket 目录和端口，严禁使用生产库。示例命令从标准输入接收已验证的归档字节。

```bash
pg_restore -h "${REHEARSAL_SOCKET:?}" -p "${REHEARSAL_PORT:?}" -U postgres \
    --no-owner --no-privileges --exit-on-error --single-transaction -d restore_check
```

核对表数量和关键业务数据，再停掉临时实例并清理内存目录。恢复演练应定期重复。

参考 [腾讯云 CAM 子用户](https://cloud.tencent.com/document/product/598/13674)、[COS PUT](https://cloud.tencent.com/document/product/436/7749)、[COS 生命周期](https://cloud.tencent.com/document/product/436/17031)、[PostgreSQL 归档恢复](https://www.postgresql.org/docs/16/app-pgrestore.html)。
