# R5 真实平台容器化验收报告 — TaiyiFlow Java Agent SDK

- 验收日期：2026-11-29
- 验收形态：DigitalWorker 容器化（Podman，单实例），经融合网关对接真实平台
- 验收镜像：`taiyiflow-worker:r5`（基础变体）、`taiyiflow-worker:r5-chromium`（Chromium 变体）
- 适配器：`r5.acceptance.EchoTaskHandler`（仅回显派发身份，无业务副作用）
- 结论：**CT-1 ~ CT-8 全部通过；发现并修复 5 个真实缺陷；87 项单测全过无回归**

---

## 一、验收项结果

| 编号 | 验收项 | 结果 | 证据 |
|------|--------|------|------|
| CT-1 | 镜像构建（基础 + Chromium 变体） | ✅ | 两镜像均 `Successfully tagged`；Chromium 变体 2.71 GB |
| CT-2 | 非 root 运行 | ✅ | 运行容器 `uid=999(taiyiflow) gid=999` |
| CT-3 | 容器启动 + 协同连接就绪 | ✅ | `Collaboration connection ready` + `[R5-HOOK] onReady` |
| CT-4 | 身份校验三负例（无 validator / 无 auth / 错误 workerId） | ✅ | 三负例均按预期拒绝启动 |
| CT-5 | 默认关闭矩阵（协同/浏览器/定时默认不启用） | ✅ | 默认配置不建立被动长连接 |
| CT-6 | 真实任务派发 → 执行 → 结果回报闭环 | ✅ | task `91d8d8f2` `status=success v6`，`result={"echo":"R5-ACCEPTANCE-OK",...}` |
| CT-7 | 断线恢复 / 重启对账（单实例幂等） | ✅ | 重启后 ready 恢复；终态任务不重放；新任务 `619e3438` success |
| CT-8 | 凭证隔离 / 日志脱敏 | ✅ | token 不入日志（0 匹配）/ 不入 workspace 卷；credentials 独立卷 |
| D2 | Chromium 变体 headless 浏览器能力 | ✅ | `PROBE_RESULT=R5-BROWSER-OK version=131.0.6778.33` |

---

## 二、发现并修复的真实缺陷（5 个）

### D-WS：协同 WS 经网关须带 Authorization Bearer 头
- 现象：协同 WS 握手 403，`connection.ready` 无法达成。
- 根因：网关对 WS 升级请求不认 `__TOKEN__` query 参数，身份取自 `X-Credential-*` 头（由 Bearer 令牌解析注入）。
- 修复：`CollaborationPlugin.connect()` 动态添加 `Authorization: Bearer <accessToken>` 头。
- 验证：WS 握手 101，`connection.ready` 达成。

### D-URL：base-url 须为网关前缀
- 现象：REST `/config` 404。
- 根因：SDK REST 路径自带 `/api/v1` 前缀（如 `/api/v1/config`、`/api/v1/agents/client/collaborations`），base-url 误配为 `http://host:7860/api/v1` 导致路径重复 `/api/v1/api/v1/...`。
- 修复：worker.yml `base-url: http://host.containers.internal/taiyi/composer`（不含 `/api/v1` 与 `:7860`）。
- 验证：容器内 `/config` 返回 200。

### D-STATE：任务状态机对齐（核心缺陷）
- 现象：任务派发后 worker 回报 `REST error 409`，任务 failed。
- 根因：平台状态机 `dispatched → acknowledged → running → success`，带 `expected_version` 时严格校验流转：
  1. `CollaborationPlugin.handleTaskDispatch` 在 `submitTask` 成功后**已自动发送 WS `task.ack`**，平台据此置 `acknowledged`；
  2. 原 `TaskExecutor` 直接 REST 报 `running`（dispatched→running 非法），或重复报 acknowledged（acknowledged→acknowledged 非法）→ 409；
  3. `progress.report` 重复 `running`（running→running 非法）→ 409。
- 修复：
  - `TaskExecutor` 仅 REST 报 `running`（acknowledged→running 合法），不再报 acknowledged；
  - `PlatformTaskReporter.running(task, progress)` 带 progress 时走**仅 status_payload**（不带 status）的进度回报；
  - `CollaborationTaskClient` 新增 `acknowledged()` / `progress()` 方法备用。
- 验证：CT-6 闭环 `status=success`，`result=R5-ACCEPTANCE-OK`。

### D2-lib：Chromium 变体运行时缺 Playwright jar
- 现象：容器内浏览器能力 `ClassNotFoundException: com.microsoft.playwright.Playwright`。
- 根因：Dockerfile 安装 Chromium 后 `rm -rf /tmp/browser-libs`，运行时镜像 `/app/lib` 无 playwright jar（worker fat jar 不含 optional 的 browser 依赖）。
- 修复：`INSTALL_CHROMIUM=true` 时 `cp /tmp/browser-libs/*.jar /app/lib/` 后再清理。

### D2-gson：copy-dependencies 漏 gson 传递依赖
- 现象：`NoClassDefFoundError: com/google/gson/JsonElement`。
- 根因：`dependency:copy-dependencies -DincludeGroupIds=com.microsoft.playwright` 漏掉 playwright 的传递依赖 `com.google.code.gson:gson`。
- 修复：`-DincludeGroupIds=com.microsoft.playwright,com.google.code.gson`。
- 验证：headless Chromium 启动 + 渲染 + 取文本成功（`R5-BROWSER-OK`，131.0.6778.33）。

---

## 三、关键平台行为事实（验收中确认）

1. **派发投递策略**：`delivery_policy=local_default` 不主动推送（等本地客户端拉取）；`fail_if_offline` 立即派发（在线则 client_websocket，离线则标 offline）；`queue_until_online` 离线排队。
2. **连接匹配**：`_find_local_connection` 按 `(owner_user_id, target_client_id)` + `matches_target(device_id)` 定位；`target_device_id` 须与 worker 连接 `device-id` 完全一致，否则降级 redis 跨实例投递。
3. **身份来源**：后端身份取自网关注入的 `X-Credential-Userid` / `X-Credential-Username` 头（`get_websocket_loginuser`），非 Bearer 令牌本身。
4. **乐观锁**：带 `expected_version` 时 `task.version != expected_version` 抛 409；终态结果不可覆盖；不带 status 仅更新 status_payload 跳过流转校验。

---

## 四、回归验证

- `./mvnw test -pl taiyiflow-sdk-core,taiyiflow-sdk-collaboration,taiyiflow-sdk-worker`：**87 项全过（TEST=0）**。
- 同步更新 `PlatformTaskReporterTest`：进度回报断言改为「不带 status、仅 status_payload」，mock `apply` 兼容无 status  body。

---

## 五、变更文件清单

| 文件 | 变更 |
|------|------|
| `taiyiflow-sdk-collaboration/.../CollaborationPlugin.java` | D-WS：connect() 动态 Bearer 头 |
| `taiyiflow-sdk-core/.../transport/rest/CollaborationTaskClient.java` | D-STATE：新增 acknowledged()/progress() |
| `taiyiflow-sdk-worker/.../TaskReporter.java` | D-STATE：acknowledged 默认方法 |
| `taiyiflow-sdk-worker/.../PlatformTaskReporter.java` | D-STATE：running 带 progress 走进度回报 |
| `taiyiflow-sdk-worker/.../TaskExecutor.java` | D-STATE：仅报 running（WS 已自动 ack） |
| `taiyiflow-sdk-worker/.../PlatformTaskReporterTest.java` | 回归测试适配 |
| `Dockerfile` | D2-lib + D2-gson：保留 playwright+gson jar 到 /app/lib |

---

## 六、遗留与后续

- 本次为单实例容器验收；多实例协调/选举不在 SDK 范围（由容器平台心跳与故障接管负责）。
- Chromium 变体探针使用 `setExecutablePath` 指向已装 Chromium，避免 `Playwright.create()` 触发额外浏览器下载；产品 `BrowserRuntime` 经 `PLAYWRIGHT_BROWSERS_PATH=/opt/pw-browsers` 复用已装浏览器。
- 跨 SDK 安全对齐提案（H1/M2）仍待决策（D1/D2/D3），与本次 R5 验收独立。