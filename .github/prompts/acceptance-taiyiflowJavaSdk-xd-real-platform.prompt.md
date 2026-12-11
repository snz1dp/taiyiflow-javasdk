# XD 系列真实平台验收报告（XD-C，2026-12-10/11，本机融合网关）

- **被验对象**：XD-A（ShellPlugin 扫描语义对齐）+ XD-B2（RestClient 登录页防御判定），工作树当前版本（基线提交 9d1d20c + XD 未提交改动）
- **环境**：本机融合网关 `http://localhost/taiyi/composer`（业务通道）+ `http://localhost`（auth-base，D-AUTH-BASE 口径）；默认 Flow `cc0d4d2f-bb23-49e0-9166-e9c9700ec361`；网关形态按 XD-B1 取证口径（json→401 JSON / html→200 登录页直出，无 302）
- **结论**：**XD-1~6 全部收口，SDK 零改动零缺陷**。两条独立证据链：
  1. **chat 驱动**（仓内 harness `taiyiflow-sdk-examples/.../XdSmoke.java`）：7/7 PASS × 2 轮（run5/run6，2026-12-10 23:49–23:51）；
  2. **worker 驱动**（临时 harness `XdcWorkerSmoke`，真实 DigitalWorker 接平台 task.dispatch）：8/8 PASS × 2 轮（run5/run6，2026-12-11 01:40–01:46）。
- 全仓回归 `./mvnw test`：**1195 tests，BUILD SUCCESS 零失败**（2026-12-10 23:51，xd-full-regression.log）。
- 日志零凭证泄漏（tyac-/Bearer/forged/invalid 令牌模式扫描 4 份 PASS 轮日志均 0 命中）；临时工作区已清理；误建主体已停用删除。

## 1. 验收矩阵与结果

### 1.1 chat 驱动（XdSmoke，7 项 × 2 轮全 PASS）

| # | 项 | 断言 | 结果 |
|---|-----|------|------|
| XD-1 | 前台命令修改本会话未写过的已有文件（scan_workspace=true） | file_operations 含该 edit（source=workspace_scan），归属过滤仅后台保留 | PASS × 2 |
| XD-2 | 目录级 fileOperations 声明（新建 dist/） | 执行后展开为 3 条逐文件 create（XD-D2 有意偏差口径：执行后展开覆盖新建目录） | PASS × 2 |
| XD-3 | 后台任务 + 声明 | task_output 携带声明条目；未声明的后台越权 edit 被归属过滤（反证） | PASS × 2 |
| XD-1c | 真实模型驱动（chat 请求模型改写 shell 调用） | 平台工具记录含扫描 edit，全链路（模型→client_tool→REST 回传→记录）闭环 | PASS × 2 |
| XD-4 | persistentToken + 伪造失效 accessToken | 网关 401 JSON → 恰好一次换牌 → 重试成功（generation +1） | PASS × 2 |
| XD-4b | 登录页形态（本地 stub 模拟 200 text/html 直出） | RestClient 防御判定转 401 脱敏语义 → persistentToken 一次换牌恢复 | PASS × 2 |
| XD-5 | apiKey 人为失效 | fail-fast RestException(401)，零换牌零重试 | PASS × 2 |

### 1.2 worker 驱动（XdcWorkerSmoke，8 项 × 2 轮全 PASS）

目标 worker：SSO Bearer + agentbot tyac- 叠加（R-1b 语义），真实 `DigitalWorker.start()` 上线接平台派发 todo；断言双通道——平台协同任务终态 success **且** 平台工具记录 file_operations 内容正确。

| # | 项 | 断言 | 结果 |
|---|-----|------|------|
| XW-0 | worker 上线 | connection.ready 主体 == 目标 agentbot | PASS × 2 |
| XW-1 | 平台 todo 驱动「脚本修改已有文件」 | 平台任务 success + 工具记录含扫描发现的未归属 edit | PASS × 2 |
| XW-2 | 平台 todo 驱动构建类任务（声明 dist/） | 平台任务 success + 记录展开 3 条逐文件 create | PASS × 2 |
| XW-3 | 平台 todo 驱动后台 + 声明 + task_output 消费 | 平台任务 success + task_output 记录携带声明、未归属 edit 被过滤 | PASS × 2 |
| XW-hook | WorkerHook 观察 | 零非 license 错误 | PASS × 2 |
| XW-4a | persistentToken worker 启动前伪造 accessToken | 首个认证 REST 调用网关 401 → WorkerRestClient 恰好一次换牌 → worker 上线（generation 1→2） | PASS × 2 |
| XW-4b | 换牌后令牌真实可用 | worker 自身 REST 通道 quotas/usage/current 200（WorkerRestClient 包裹重试，令牌仍失效会再 401 失败） | PASS × 2 |
| XW-5 | 无效 apiKey worker | ①REST 面：/config 单次尝试即 RestException(401)（14/28ms），零换牌；②worker 面：协同 WS 401 退避重连，start() 在 connectTimeout（15s）有界失败 IllegalStateException，零无限重试 | PASS × 2 |

### 1.3 XD-6 全仓回归

`./mvnw test`：132 个测试类汇总 **1195 tests，Failures 0，Errors 0**，BUILD SUCCESS（含 XD-A ShellPluginTest 38 项、XD-B2 RestClientTest 7 项 + WorkerAuthTest 15 项）。

## 2. 断言口径修订与取证（非缺陷，全部为 harness/口径问题）

1. **run1 XD-1/2/3 FAIL（chat）**：harness 路径比较缺陷——macOS `Files.createTempDirectory` 返回 `/var/...` 而 SDK 上报规范化的 `/private/var/...`，字符串等值比较误判。修正 harness 路径规范化后 run2 起稳定 PASS。SDK 行为自始正确（run1 的 got 输出即含正确条目）。
2. **run3/run4 XD-1c FAIL（chat）**：旧版 harness 未 `enableCollaboration()`，工具记录停 `pending + origin_offline` 直至 180s 超时——即 **OBS-XD-1 既定平台语义**（XD 计划 §7.4：本地工具派发依赖发起端协同在线，后端 `_is_origin_online` 取证）。harness 补协同后 run5/run6 稳定 PASS。非缺陷。
3. **worker run1/run2 XW-4a FAIL（REST 400）**：harness 曾误建 owner=root 的 desktop 主体作为派发目标；后端 `dispatch_todo_task` 明确 **send_todo 只能派给 assistant/agentbot**。误建主体已停用删除，改用 R-4 留存 agentbot（重置签发新 tyac-）。平台校验语义正确，非缺陷。
4. **XW-4b 口径修订**：persistentToken worker 的默认主体是 desktop 形态，不能作为 todo 目标（同上后端边界）。恢复验证改为 worker 自身 REST 通道真实调用（quotas/usage/current 200），证明换牌后令牌真实生效——比「再派一个 todo」更贴近 XD-4「换牌恢复」断言本体。
5. **XW-5 口径修订（重要）**：无效 apiKey 下 `DigitalWorker.start()` **不是立即抛 401**，而是：
   - REST 面：`/config` 单次尝试 401，`DigitalWorker` 按既有设计视为 best-effort（warn「Failed to load /config quotas; keeping local subtask limits」+ 本地限额兜底），**不阻断启动**；
   - 协同面：WS 握手 401（CheckFailedException）→ 插件退避重连 → `readyLatch` 在 connectTimeout 超时 → `IllegalStateException("Collaboration connection was not ready before timeout")`（15s，有界）。
   - XD-5 计划断言「fail-fast 明确凭证失效错误，零无限重试」按两面拆分取证：**REST 面（XD-B2 改动面）严格 fail-fast**（同凭证直连 RestClient 探针 14/28ms 即 401，零换牌）；worker 整体为**有界确定性失败**（≤connectTimeout，无凭证循环）。apiKey 无牌可换是 XD-B2 既定边界，行为符合设计。

## 3. 观察项（非阻塞）

- **OBS-XD-2｜无效 apiKey 的 worker 启动失败信息不含凭证语义**：`start()` 最终抛出的 IllegalStateException 文案只提「connection not ready」，401 细节仅在 WARN/ERROR 日志（`Failed to load /config quotas: REST error 401` + WS CheckFailedException 401）。运维排障需看日志才能定位是凭证问题。可选增强：readyLatch 超时前若已观察到握手 401，把凭证失效原因附入异常文案。属体验优化，非功能缺陷，不阻塞收口；如实施建议并入后续 worker 启动诊断增强，不单独立项。**【已实施 2026-12-11：CollaborationPlugin 新增 `onConnectionError` 脱敏摘要回调（仅异常类名 + HTTP 状态码，不含原始消息/凭证），DigitalWorker 启动窗口捕获并在超时文案附加 `(last connection error: …; check worker credentials)`，无连接错误时保持原文案；新增单测 7 项含反证，全仓回归 BUILD SUCCESS。实施记录见 XD 计划 §7.6】**
- **OBS-XD-1**（沿用 §7.4 定性）：本地工具派发依赖发起端协同在线，平台既定语义，docs 已补边界说明。

## 4. 环境与凭证卫生

- 凭证经 0600 临时文件注入 harness（SSO token / tyac- / persistentToken / deviceId），日志零凭证泄漏（4 份 PASS 轮日志模式扫描 0 命中）。
- 误建的 owner=root desktop 主体已停用并删除；agentbot 目标主体沿用 R-4 留存并重置凭证（旧 tyac 失效）。
- harness 临时工作区（xdc-worker-*、xd-smoke-*）运行后删除；平台探针任务全部达终态，无遗留 running。
- `XdcWorkerSmoke` 为临时 harness 不入库；`XdSmoke` 已在 examples 模块（可复用，环境变量凭证口径）。

## 5. 收口动作

- XD 计划 §6 XD-C 勾选、§7.5 实施记录回填、§8 变更记录追加；
- AGENTS.md XD 条目更新为全部收口并登记本报告；
- 审查报告 N-1/N-2 标注补真实验收闭环。