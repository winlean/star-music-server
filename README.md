# Star Music Server

Star Music 后端服务端，包含 Kotlin/Native 服务端模块、API、认证、计费、曲库、存储、通知、运营管理后台（Admin wasm）与部署配置。

- 服务端模块通过 `com.zxhhyj:star-music-protocol` 等版本化制品消费 SDK。
- 构建入口：`./gradlew :server-native:linkReleaseExecutableLinuxX64`
- 管理后台位于 `admin/`，构建入口：`:admin:wasmJsBrowserDistribution`
- 当前仓库已合并原 `star-music-admin`，暂时不负责与客户端的统一发布编排。

许可证见 [LICENSE](LICENSE)。
