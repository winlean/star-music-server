# Star Music 备用入口

`star-music-edge-2` 在广州运行独立的 Caddy，提供 `music.zxhhyj.com/app/`、`admin.music.zxhhyj.com/` 和 API 转发。两个生产域名平时仍指向主入口。备用机不运行数据库、后台任务或独立的媒体节点。它通过内网连接 API 机的 8081 和 8082 端口。与主站共用的数据库和 API 机必须可用。

## 检查和切换

在腾讯云轻量应用服务器的实例防火墙中检查 HTTP 和 HTTPS 两条入站规则。系统镜像可能仅默认放通 HTTP。网站需要允许目标访客通过 TCP 443 访问，TCP 80 用于跳转和域名验证。不要为此把 API 和媒体后端端口对公网开放。参见[腾讯云防火墙应用案例](https://cloud.tencent.com/document/product/1207/136745)。

在客户端网络执行以下命令，传入已核对的备用公网 IPv4。脚本通过 curl 的 `--resolve` 参数指定目标，仅影响本次检查。它会校验证书、两个域名的 API 健康响应、网页和 JavaScript 资源。

```bash
bash deploy/check-standby.sh "$DEPLOY_STANDBY_HOST"
```

1. 切换前确认最近一次同步成功，内网 API 和媒体健康检查都通过，证书在有效期内。用测试账号确认登录、曲库、播放和拖动进度。主入口还负责媒体节点 m1，故障时应检查其心跳过期后其余媒体节点能否正常接单。
2. 记录原解析和 TTL。选择需要切换的业务域名，将其 A 记录指向备用公网地址。若已有 AAAA、代理或负载均衡，分别确认实际流量路径。管理域名独立处理，保留原有访问限制。媒体节点的独立域名不要改指备用机。
3. 从不同网络检查 HTTPS、登录和播放。监控 API 机负载和拒绝率。主入口恢复并验证后，恢复原解析，等缓存到期再结束观察。DNS 有缓存延迟，切换需要人工执行。
4. 上线应用限流时，确认 API 机上 API 和数据两个进程的 `STAR_TRUSTED_PROXIES` 同时包含主、备入口实际直连地址，保留必要的本机地址。不要信任整个网段。详见[安全中心](security.md)。

## 同步线上版本

从服务端仓库根目录运行。先设置 `DEPLOY_EDGE_HOST`、`DEPLOY_STANDBY_HOST`、`STANDBY_API_IP`、`DEPLOY_SSH_KEY_FILE` 以及包含两台已核对 SSH 主机公钥的 `DEPLOY_KNOWN_HOSTS_FILE`。后端应填写 API 机的内网 IPv4。不要把部署密钥加入仓库。

```bash
bash .cnb/scripts/sync-standby.sh
bash deploy/check-standby.sh "$DEPLOY_STANDBY_HOST"
```

同步脚本校验已发布的 Web 和后台文件，按时间戳建立独立目录，验证配置后才替换 Caddyfile。在新机本地检查失败时自动恢复旧配置。原配置保存在 `/etc/caddy/star-music/<版本>/previous.conf`，静态文件在 `/srv/star-music/<版本>/`。按实际发布频率回收旧版本，保留当前和上一个可回退版本。回滚前先确认原配置引用的目录仍存在。

GitHub Actions 正式发布使用 `DEPLOY_KNOWN_HOSTS` 固定五台服务器的 SSH 主机密钥，在主站验收后执行同步与外网验收。手动发布的 `check_hosts` 选项只检查连通性、配置、备份服务状态与站点健康。

独立使用 CNB 时，发布脚本仅在设置 `DEPLOY_STANDBY_HOST` 时同步备用机，还需 `STANDBY_API_IP` 和包含两台已核对主机公钥行的 `STANDBY_KNOWN_HOSTS`。启用前要确认流水线能登录新机。该步骤在主入口验收通过后执行，备用同步失败会让任务报错，保留已验证的主入口版本。

## 证书维护

备用入口独立向 ACME 服务申请证书。生产私钥始终留在各自的机器上。主入口持有 DNS 解析时，备用入口的 HTTP-01 校验需由主入口配合。日常文件同步不会修改主入口，也不会自动开放验证路径。提前检查备用机两个域名的证书到期时间，进入续期窗口后安排验证并复核新证书的到期时间。

需要初次签发或验证续期时，另外填写已核对的 `STANDBY_PRIVATE_IP`，确认主机可访问该地址的内网 80 端口。此操作必须在主入口仍接收两个域名的 HTTP 和 HTTPS 请求、Caddy 运行配置与磁盘文件一致时执行。

```bash
bash .cnb/scripts/sync-standby.sh --issue
```

脚本只临时转发两个指定域名的 ACME 验证 GET 请求，退出时撤销并比对原配置。另有 5 分钟超时撤销。正常 HTTPS 自检通过只表明当前证书可用。续期后应单独复核有效期。参见 [Let’s Encrypt 的 HTTP-01 验证说明](https://letsencrypt.org/docs/challenge-types/) 和 [Caddy 自动 HTTPS](https://caddyserver.com/docs/automatic-https)。
