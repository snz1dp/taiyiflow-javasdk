# 默认使用国内镜像源；境外构建或走内部仓库时用 --build-arg 覆盖，例如：
#   --build-arg BUILD_IMAGE=eclipse-temurin:21-jdk --build-arg RUNTIME_IMAGE=eclipse-temurin:21-jre \
#   --build-arg APT_MIRROR=archive.ubuntu.com --build-arg PLAYWRIGHT_DOWNLOAD_HOST=https://playwright.azureedge.net
# Maven 依赖的镜像源在 deploy/maven-settings.xml。
ARG BUILD_IMAGE=docker.m.daocloud.io/library/eclipse-temurin:21-jdk
ARG RUNTIME_IMAGE=docker.m.daocloud.io/library/eclipse-temurin:21-jre
ARG APT_MIRROR=mirrors.tuna.tsinghua.edu.cn
ARG PLAYWRIGHT_DOWNLOAD_HOST=https://cdn.npmmirror.com/binaries/playwright

FROM ${BUILD_IMAGE} AS build
WORKDIR /workspace
COPY . .
RUN ./mvnw -B -ntp -s deploy/maven-settings.xml -pl taiyiflow-sdk-worker -am clean install -DskipTests \
    && ./mvnw -B -ntp -s deploy/maven-settings.xml -pl taiyiflow-sdk-browser dependency:copy-dependencies \
       -DincludeGroupIds=com.microsoft.playwright,com.google.code.gson -DoutputDirectory=/workspace/browser-libs

FROM ${RUNTIME_IMAGE}
ARG APT_MIRROR
ARG PLAYWRIGHT_DOWNLOAD_HOST
ARG INSTALL_CHROMIUM=false
ENV PLAYWRIGHT_BROWSERS_PATH=/opt/pw-browsers \
    PLAYWRIGHT_DOWNLOAD_HOST=${PLAYWRIGHT_DOWNLOAD_HOST}

# 安装 curl（healthcheck 调试用）
# 源文件是 sources.list 或 DEB822 格式的 *.sources，两种都只替换主机名
RUN find /etc/apt -type f \( -name 'sources.list' -o -name '*.sources' \) \
        -exec sed -i "s|archive\.ubuntu\.com|${APT_MIRROR}|g; s|security\.ubuntu\.com|${APT_MIRROR}|g" {} + \
    && apt-get update && apt-get install -y --no-install-recommends curl \
    && rm -rf /var/lib/apt/lists/*

COPY --from=build /workspace/browser-libs /tmp/browser-libs
# R5 缺陷修复（D2）：Chromium 变体安装浏览器后必须保留 Playwright 运行时 jar 到 /app/lib，
# 否则 ENTRYPOINT 的 /app/lib/* 类路径缺少 com.microsoft.playwright，浏览器能力无法加载。
# 非 Chromium 变体不保留（worker fat jar 不含 optional 的 browser 依赖，按需挂载）。
RUN if [ "$INSTALL_CHROMIUM" = "true" ]; then \
      java -cp '/tmp/browser-libs/*' com.microsoft.playwright.CLI install --with-deps chromium; \
    fi
RUN groupadd --system taiyiflow \
    && useradd --system --gid taiyiflow --home-dir /app taiyiflow \
    && mkdir -p /app/lib /config /opt/pw-browsers /var/lib/taiyiflow/worker /var/lib/taiyiflow/runtime-state /var/lib/taiyiflow-credentials \
    && if [ "$INSTALL_CHROMIUM" = "true" ]; then cp /tmp/browser-libs/*.jar /app/lib/; fi \
    && rm -rf /tmp/browser-libs \
    && chown -R taiyiflow:taiyiflow /app /opt/pw-browsers /var/lib/taiyiflow /var/lib/taiyiflow-credentials
COPY --from=build /workspace/taiyiflow-sdk-worker/target/*-all.jar /app/worker.jar
COPY deploy/worker.yml /config/worker.yml
USER taiyiflow
ENV TAIYIFLOW_WORKER_CONFIG=/config/worker.yml
VOLUME ["/var/lib/taiyiflow/worker", "/var/lib/taiyiflow/runtime-state", "/var/lib/taiyiflow-credentials"]
STOPSIGNAL SIGTERM
ENTRYPOINT ["java", "-cp", "/app/worker.jar:/app/lib/*", "io.taiyiflow.sdk.worker.DigitalWorkerMain"]
