# Star Music Server

Star Music 后端服务端，包含 Kotlin/Native 服务端模块、API、认证、计费、曲库、存储、通知、运营管理后台（Admin wasm）与部署配置。

- 服务端模块通过 `com.zxhhyj:star-music-protocol` 等版本化制品消费 SDK。
- 构建入口：`./gradlew :server-native:linkReleaseExecutableLinuxX64`
- 管理后台位于 `admin/`，构建入口：`:admin:wasmJsBrowserDistribution`
- 当前仓库已合并原 `star-music-admin`，暂时不负责与客户端的统一发布编排。

## PostgreSQL 与 SDK 集成测试

推送到 `main`、向 `main` 提交 PR 或手动运行 CI 时，GitHub Actions 会启动独立的 PostgreSQL 16，导入 `docs/db/schema.sql` 并执行 `:server-native:jvmTest`。仓储、管理后台和 SDK 三组集成测试都必须执行且全部通过。运行摘要显示各组结果，`postgres-test-reports` 包含 HTML 和 JUnit XML 报告，保留 14 天。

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

### Web 与 Android 模拟器联调服务

客户端 CI 使用 `:server-native:runAndroidUiTestServer`。它通过 Ktor CIO 监听 `127.0.0.1:18081`，与 SDK 测试共用路由、仓储和内存对象存储。该入口仅存在于 JVM 测试类路径。请为每次启动创建独立的 `starmusic_ui_test` 空库，按上面的方法导入表结构，并将 `STAR_TEST_DATABASE_URL` 改为 `postgresql://127.0.0.1:端口/starmusic_ui_test`。

```bash
./gradlew :server-native:runAndroidUiTestServer
```

联调服务创建五个临时账号。其中 `a` 和 `b` 用于双向同步和隔离，`fault` 和 `crash` 分别用于断网恢复和强制关闭浏览器，`limited` 的云空间上限为 1 MiB，供竞争配额测试使用。

服务就绪后 `GET /api/health` 返回成功。Playwright 以 `http://127.0.0.1:18081` 为页面来源加载本地 Web 构建，上传和取流只允许该浏览器来源。Android 使用 `adb reverse tcp:18081 tcp:18081` 连接同一服务。测试结束后停止进程并销毁该临时库。内存中的音频在进程退出后即丢弃。

许可证见 [LICENSE](LICENSE)。
