ARG BUILD_IMAGE=docker.m.daocloud.io/library/eclipse-temurin:21-jdk
ARG RUNTIME_IMAGE=docker.m.daocloud.io/library/eclipse-temurin:21-jre

FROM ${BUILD_IMAGE} AS build
WORKDIR /workspace
COPY . .
RUN ./mvnw -B -ntp -pl taiyiflow-sdk-worker -am clean install -DskipTests \
    && ./mvnw -B -ntp -pl taiyiflow-sdk-browser dependency:copy-dependencies \
       -DincludeGroupIds=com.microsoft.playwright,com.google.code.gson -DoutputDirectory=/workspace/browser-libs

FROM ${RUNTIME_IMAGE}
ARG INSTALL_CHROMIUM=false
ENV PLAYWRIGHT_BROWSERS_PATH=/opt/pw-browsers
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
# Liveness probe: GET /health returns 200 when ONLINE/BUSY, 503 when OFFLINE/PAUSED.
# Uses a tiny Java probe class bundled in the fat jar (JRE image has no curl/wget).
# Port 0 (default) disables the endpoint; set TAIYIFLOW_HEALTH_PORT=8080 to enable.
HEALTHCHECK --interval=30s --timeout=5s --start-period=60s --retries=3 \
    CMD java -cp /app/worker.jar io.taiyiflow.sdk.worker.HealthProbe || exit 1
ENTRYPOINT ["java", "-cp", "/app/worker.jar:/app/lib/*", "io.taiyiflow.sdk.worker.DigitalWorkerMain"]
