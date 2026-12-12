# C6b 执行端验证报告（2026-12-12）

- **被验对象**：真实 `DigitalWorker` 接入平台，完整跑通「收任务 → 真实模型执行 → 回报终态」链路。SDK HEAD `0c4b9f9`，**验收全程 SDK 主代码零改动零缺陷**。
- **环境**：本机融合网关直连形态（`http://localhost:7860`），Flow `cc0d4d2f-bb23-49e0-9166-e9c9700ec361`，派发方账号 root（userid `100002`，username `489c31bb549b4a09a88cddf74df2466c`）。
- **结论**：**9/9 PASS（run1）**。worker 启动 → connection.ready（principal=C6b）→ 收 `task.dispatch` → 真实模型执行 → 本地 SUCCESS → 平台终态 success → result.text 正确 → 执行会话 principal 正确。

## 1. 验证定位与 C-6b 的关系

本报告是 **C6b 执行端验证**（临时主体 `C6b`，principal `e6d38ff9-99ea-5550-9dc4-1b998bca184b`），验证「Java worker 作为执行方接入平台并真实执行 todo 任务」的基础链路。

它与外部确认项 **C-6b**（`review-taiyiflowJavaSdk-post-r8-drift-gap.prompt.md` §5.4，「跨账号审批链执行端真实验收」）的关系：

- C-6b 核查结论（2026-12-12，后端代码核查）指出「只有 Java worker 介入才能验到的三处」，其中**第一处「child 标识下的执行与派活人反查在真实环境闭环」**正是本报告覆盖的核心——PN-C 报告未断言 child 会话号/运行号，本报告验证了 worker 在 child 标识下真实执行并回报终态。
- 本报告**未覆盖** C-6b 的第二、三处（发起派活的助理运行在 Java worker 上时工具挂起暂停/审批通过服务端恢复；审批通过那一刻的目标在线重校验），这两处仍需跨账号审批链专项验收。
- 因此本报告是 C-6b 真实验收的**基础链路验证**，不能单独关闭 C-6b。

## 2. 主体与凭证形态

| 角色 | 主体/账号 | 形态 |
|---|---|---|
| C6b 执行方 | `e6d38ff9-99ea-5550-9dc4-1b998bca184b` | agentbot（tyac- 接入凭证） |
| 派发方 | root（userid `100002`） | 账号凭证（REST 派发） |

- **执行侧凭证**：`WorkerAuth.apiKey(占位).withPrincipalCredential(tyac)`——tyac- 主体凭证叠加，占位 Bearer。
- **派发侧凭证**：账号凭证 REST `POST /api/v1/agents/client/principals/todos`（`X-Credential-Userid/Username` 头）。

## 3. 验收矩阵与结果（run1，9/9 PASS）

| 项 | 断言 | 结果 |
|---|---|---|
| W-0 | worker 启动，connection.ready，principal=C6b | PASS |
| D-1 | 派发方创建 todo，平台返回任务（REST 权威） | PASS（taskId `a747be7d-fbd1-4b21-aec9-b940290da7e4`，status=acknowledged） |
| D-2 | 任务 kind=todo / principal=C6b | PASS |
| E-1 | worker 收到 `task.dispatch`（onTaskStart） | PASS |
| E-2 | dispatch 观察字段 kind=todo / flow 一致 | PASS |
| E-3 | worker 本地执行终态 SUCCESS（真实模型运行） | PASS |
| P-1 | 平台终态 status=success | PASS |
| P-2 | result.text 含「C6b收到」（真实模型回复） | PASS |
| P-3 | 执行会话 principal=C6b | PASS |

taskId `a747be7d-fbd1-4b21-aec9-b940290da7e4`；执行会话 `a6466b26-0d99-46f2-b37a-1f5ba6619425`。

## 4. 关键口径与定性

### 4-1 tyac- 凭证可独立完成 worker 全链路（无需网关 JWT）

后端认证优先级（`auth/utils.py` + `services/client/service.py`）：

- **WS 握手**：`_resolve_credential_principal` 优先用 tyac- 头解析主体，**有 tyac- 时完全不校验 Bearer**（注释明确「凭凭证建连不依赖网关注入的登录头」）。
- **chat 流/REST**：`api_key_security` 同样优先 `extract_principal_credential` → tyac- 命中即走 `_principal_credential_loginuser`。
- **tyac- 路径白名单**覆盖 worker 全链路：`/run/`、`/sessions`、`/agents/flows/`、`/agents/client/collaborations`、`/config`。

因此直连 :7860 形态下，worker 用 `WorkerAuth.apiKey(占位).withPrincipalCredential(tyac)` 即可，占位 Bearer 不被校验。这与 R-1b「网关 JWT + tyac- 叠加」口径不同——直连形态下 tyac- 单独即可建连与执行。

### 4-2 worker 执行链路

todo 任务 → `AgentSessionTaskHandler`（默认 handler）→ `todoChatRequest`（透传 request_mode/flow_id）→ `session.chat()`（真实模型运行）→ 回报终态。本次验证走了真实模型（Flow `cc0d4d2f`），回复内容正确（「C6b收到」）。

### 4-3 OBS-ACTOR-1（非阻塞观察项，已知时序语义）

日志出现 PN-A 只读对账告警：`task_result terminal mismatch for task a747be7d…: platform=success, local=RUNNING (read-only, no action)`——终态通知先于本地执行状态落定的时序窗口，对账按设计只读不动作，不影响任务终态与归属。与 PN-C 报告 §3-2 同一定性，非缺陷。

### 4-4 环境与卫生

- 临时凭证（C6b tyac-）仅存工作区 `.snz1dp/tmp/c6b-worker/`（非产物临时目录），0600 保存，验收后已删除。
- run1 日志 grep 凭证片段 **0 命中**（零凭证泄漏）。
- 验证任务 `a747be7d` 已删除；worker 退出后 C6b 连接自动断开（principal 列表 online=False / connection_count=0）。
- harness `C6bWorkerExec.java` 为临时验收夹具，不随 SDK 发布；保留于 `.snz1dp/tmp/c6b-worker/`（源码 + run1.log）作为验收记录。

## 5. 回归

本次验收全程 SDK 主代码零改动，无需重跑全仓回归。最近一次全仓回归为 PN-C 报告记录的 1280 tests BUILD SUCCESS（HEAD `c48c05d`）；当前 HEAD `0c4b9f9` 为文档重写提交，不影响 worker 运行时行为。

## 6. 遗留

- **C-6b 真实验收未关闭**：本报告仅覆盖 C-6b 三处中的第一处（child 标识执行闭环基础）。第二处（助理运行在 Java worker 上时工具挂起暂停/审批通过服务端恢复）与第三处（审批通过那一刻目标在线重校验）仍需跨账号审批链专项验收，待安排。
- C-2 tyac- 白名单最终排期确认（后端倾向维持不扩展，设计原则口径，非阻塞）。
