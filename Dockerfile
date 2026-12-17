# 默认使用国内镜像源；境外构建或走内部仓库时用 --build-arg 覆盖，例如：
#   --build-arg BUILD_IMAGE=eclipse-temurin:21-jdk --build-arg RUNTIME_IMAGE=eclipse-temurin:21-jre \
#   --build-arg NODE_IMAGE=node:22-bookworm-slim --build-arg PIP_INDEX_URL=https://pypi.org/simple \
#   --build-arg APT_MIRROR=archive.ubuntu.com
# Chromium comes from the official CDN: the npmmirror copy lacks chromium-headless-shell
# for Playwright 1.49.0, which headless mode needs.
# Maven 依赖的镜像源在 deploy/maven-settings.xml。
# 镜像自带与桌面端一致的运行时：Chromium、git、node 22、python 3、rg、uv。
# 不需要浏览器时加 --build-arg INSTALL_CHROMIUM=false。
ARG BUILD_IMAGE=docker.m.daocloud.io/library/eclipse-temurin:21-jdk
ARG RUNTIME_IMAGE=docker.m.daocloud.io/library/eclipse-temurin:21-jre
ARG NODE_IMAGE=docker.m.daocloud.io/library/node:22-bookworm-slim
ARG APT_MIRROR=mirrors.tuna.tsinghua.edu.cn
ARG PIP_INDEX_URL=https://pypi.tuna.tsinghua.edu.cn/simple
ARG PLAYWRIGHT_DOWNLOAD_HOST=https://cdn.playwright.dev

FROM ${NODE_IMAGE} AS node

FROM ${BUILD_IMAGE} AS build
WORKDIR /workspace
COPY . .
RUN ./mvnw -B -ntp -s deploy/maven-settings.xml -pl taiyiflow-sdk-worker -am clean install -DskipTests \
    && ./mvnw -B -ntp -s deploy/maven-settings.xml -pl taiyiflow-sdk-browser dependency:copy-dependencies \
       -DincludeGroupIds=com.microsoft.playwright,com.google.code.gson -DoutputDirectory=/workspace/browser-libs

FROM ${RUNTIME_IMAGE}
ARG APT_MIRROR
ARG PIP_INDEX_URL
ARG PLAYWRIGHT_DOWNLOAD_HOST
ARG INSTALL_CHROMIUM=true
ENV PLAYWRIGHT_BROWSERS_PATH=/opt/pw-browsers \
    PLAYWRIGHT_DOWNLOAD_HOST=${PLAYWRIGHT_DOWNLOAD_HOST}

# 安装桌面端同款运行时与 curl（healthcheck 调试用）
# 源文件是 sources.list 或 DEB822 格式的 *.sources，两种都只替换主机名
# pip 在新版本会拒绝改动系统包，这个环境变量只对本次安装放行；旧版 pip 不认识它，会忽略
RUN find /etc/apt -type f \( -name 'sources.list' -o -name '*.sources' \) \
        -exec sed -i "s|archive\.ubuntu\.com|${APT_MIRROR}|g; s|security\.ubuntu\.com|${APT_MIRROR}|g" {} + \
    && apt-get update && apt-get install -y --no-install-recommends \
        curl git python3 python3-pip ripgrep libstdc++6 libatomic1 \
    && rm -rf /var/lib/apt/lists/* \
    && PIP_BREAK_SYSTEM_PACKAGES=1 python3 -m pip install --no-cache-dir --disable-pip-version-check \
        -i "${PIP_INDEX_URL}" uv
# node 22 取自官方 node 镜像的 /usr/local；libstdc++6、libatomic1 是这个二进制的运行依赖
COPY --from=node /usr/local/ /usr/local/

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
