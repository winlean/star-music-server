# Star Music Server

Star Music 后端服务端，包含 Kotlin/Native 服务端模块、API、认证、计费、曲库、存储、通知与部署配置。

- 服务端模块通过 `com.zxhhyj:star-music-protocol` 等版本化制品消费 SDK。
- 构建入口：`./gradlew :server-native:linkReleaseExecutableLinuxX64`
- 当前仓库从旧的 `star-music` 大仓库拆出，暂时不负责与客户端/Admin 的统一发布编排。

许可证见 [LICENSE](LICENSE)。
