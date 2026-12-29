# Star Music Server

Star Music 后端服务端，包含 Kotlin/Native 服务端模块、API、认证、计费、曲库、存储、通知、运营管理后台（Admin wasm）与部署配置。

- 服务端模块通过 `com.zxhhyj:star-music-protocol` 等版本化制品消费 SDK。
- 构建入口：`./gradlew :server-native:linkReleaseExecutableLinuxX64`
- 管理后台位于 `admin/`，构建入口：`:admin:wasmJsBrowserDistribution`
- 当前仓库已合并原 `star-music-admin`，服务端发布包包含指定版本的 Web 播放器。

## 安全中心

[默认限额、应急操作及多机发布检查](docs/security.md) 涵盖邮件预算、媒体并发和自动保护。升级前确认代理地址、生产密钥及 v14 数据库迁移。

## PostgreSQL 与 SDK 集成测试

推送到 `main`、向 `main` 提交 PR 或手动运行 CI 时，GitHub Actions 会启动独立的 PostgreSQL 16，导入 `docs/db/schema.sql` 并执行 `:server-native:jvmTest`。仓储、管理后台、SDK 和安全策略四组集成测试都必须执行且全部通过。运行摘要显示各组结果，`postgres-test-reports` 包含 HTML 和 JUnit XML 报告，保留 14 天。

`PostgresSdkIntegrationTest` 用两个 SDK 实例访问 Ktor 测试引擎和真实数据库，覆盖注册登录、媒体节点授权、上传、曲库同步、搜索、封面与歌词、Range 读取、下载校验、流量计量、切号隔离、恢复会话、删除与容量回收。另一个用例验证无效音频上传失败后释放预占容量。测试使用仓库内的一秒静音 FLAC、内存收件箱和内存对象存储，不需要云服务凭据或模拟器。此处用 `AudioProbe` 解析文件，Native 端的 TagLib 和设备播放需单独验证。

### 本地运行

使用 JDK 25 和一套**可丢弃的独立空库**。测试会执行迁移、修改套餐、模拟后台清理。请勿连接生产库或共享开发库。以下示例假定已创建数据库 `starmusic_test`，用户 `starmusic` 有建表和安装 `pg_trgm` 扩展的权限。

```bash
export STAR_TEST_DATABASE_URL=postgresql://127.0.0.1:5432/starmusic_test
export STAR_TEST_DATABASE_USER=starmusic
export STAR_TEST_DATABASE_PASSWORD='替换为测试库密码'
PGPASSWORD="$STAR_TEST_DATABASE_PASSWORD" psql -X -v ON_ERROR_STOP=1 \
  -U "$STAR_TEST_DATABASE_USER" -d "$STAR_TEST_DATABASE_URL" -f docs/db/schema.sql
./gradlew :server-native:jvmTest
```

只运行 SDK 联调可追加 `--tests '*PostgresSdkIntegrationTest'`。未设置 `STAR_TEST_DATABASE_URL` 时，本地会跳过数据库测试。报告位于 `server-native/build/reports/tests/jvmTest/index.html`。

SDK 测试还会检查上传票据重复使用、上传完成时切换账号、访问令牌过期后的刷新与重试，以及播放票据失效后重新取票并按字节范围续传。重启用例重新创建 Ktor 测试应用并重连 PostgreSQL，保留密钥和内存对象存储。时钟偏移只作用于单个用例。

## 构建与发布

[备用入口部署与验收](docs/standby.md) 记录了静态文件同步、证书签发、主备切换和回滚步骤。

[CI](.github/workflows/ci.yml) 执行 JVM、PostgreSQL 和 SDK 测试，并构建 Linux 服务端和管理后台。测试不启动浏览器或设备模拟器。

[Release Server](.github/workflows/release.yml) 会重新执行 CI，同时把客户端引用解析为固定提交号。手动发布使用指定的 `client_ref`，标签发布使用客户端 `main`。CI 通过且提交号有效时才按该提交构建 Web 播放器并打包。

### GitHub Actions 生产部署

推送到 `main` 会运行测试和构建。推送正式的 `vX.Y.Z` 或 `server-vX.Y.Z` 标签时，在完整 CI、打包、校验和发布成功后自动部署。带 `-alpha`、`-beta` 或 `-rc` 编号的标签只发布制品。手动运行 **Release Server** 时选择 `main` 和版本号，可指定 Web 客户端引用。

| 手动选项 | 行为 |
| --- | --- |
| 均不选 | 测试并构建制品 |
| 仅勾选 `check_hosts` | 在构建后用实际部署凭据对五台机器做只读检查 |
| 仅勾选 `deploy` | 正式版执行生产部署，不新建 GitHub Release |

构建和部署使用不同的运行器。只有生产任务的最后一步接收部署凭据。仓库 Secrets 包括 `DEPLOY_SSH_KEY_B64`、`DEPLOY_KNOWN_HOSTS`（五台已核验的 SSH 主机公钥行）、`DEPLOY_EDGE_HOST`、`DEPLOY_API_HOST`、`DEPLOY_MEDIA_HOST`、`DEPLOY_DB_HOST`、`DEPLOY_STANDBY_HOST` 和 `STANDBY_API_IP`（API 内网 IPv4）。不要把云主账号密钥或 COS 写入密钥交给 Actions。

正式发布先检查五台主机，等待[上海云备份](docs/backup.md)成功，再迁移数据库并按 API、主入口、媒体机顺序更新服务。API 机的 systemd 配置会加入两个入口访问 API 时的内网源地址以及本机地址。显式环境文件配置优先。主站 Web、后台和公共接口验收通过后，同步备用入口并验证 HTTPS。主站失败时尝试恢复应用与静态文件，数据库迁移不自动回退。备用同步失败时任务报错，保留已验收的主站。日常定时备份由数据库机独立执行，DNS 切换和首次服务器初始化不在发布流程中。

许可证见 [LICENSE](LICENSE)。
