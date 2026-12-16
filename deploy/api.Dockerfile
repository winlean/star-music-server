# 运行时镜像。构建前需要先在 Linux 上产出 Native 二进制：
#   ./gradlew :server-native:linkReleaseExecutableLinuxX64
# 产物：server-native/build/bin/linuxX64/releaseExecutable/star-music-server.kexe
#
# 为什么不在镜像里编译：Kotlin/Native 需要 konan 工具链（约 1.5GB）和 Rust（sqlx4k），
# 放进镜像会让构建变成 15 分钟起步。让 CI 编译、镜像只装二进制。
FROM debian:bookworm-slim

RUN apt-get update \
 && apt-get install -y --no-install-recommends ca-certificates curl libstdc++6 zlib1g tzdata \
 && rm -rf /var/lib/apt/lists/*

RUN useradd --system --uid 10001 --create-home app
WORKDIR /app

COPY server-native/build/bin/linuxX64/releaseExecutable/star-music-server.kexe /app/server
RUN chmod 0555 /app/server

USER app
EXPOSE 8081

HEALTHCHECK --interval=30s --timeout=3s --start-period=10s --retries=3 \
  CMD curl -fsS http://127.0.0.1:8081/api/health || exit 1

ENTRYPOINT ["/app/server"]
