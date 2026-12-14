# 传输协议参考

本文说明 TaiyiFlow Java SDK 与平台之间到底传了什么：有哪几类连接、每类连接的端点与鉴权方式、流式事件的格式、工具结果如何回传、令牌失效时如何处理。它是面向集成与排错的参考，协议常量与 `taiyiflow-sdk-core` 的 `transport/envelope`、`transport/stream`、`transport/rest` 一一对照，修改协议模型时必须同步更新对照单测。如果你要理解会话状态机与恢复行为，看 [agent-and-session.md](agent-and-session.md) 与 [execution-control.md](execution-control.md)；协同通道的连接管理与回调语义看 [collaboration.md](collaboration.md)。本文按「概念 → 字段参考 → 机制 → 鉴权 → 陷阱 → 排查」组织。

## SDK 与平台之间的四类连接

| 连接 | 端点 | 用途 | 发起方 | SDK 类 |
|------|------|------|--------|--------|
| 对话 SSE | `POST /api/v1/run/{flow_id}/stream` | 一次智能体运行，服务器推送事件流 | SDK | `SseStreamClient` |
| 对话 WS | `WS /api/v1/run/{flow_id}/websocket` | 一次智能体运行，双向消息（实际上只在首帧上行） | SDK | `StreamClient` |
| 协同 WS | `WS /api/v1/agents/client/websocket` | 长期在线，接收平台任务、通知与恢复请求并回执 | SDK 建连，平台推送 | `CollaborationPlugin` |
| REST | `/api/v1/...` 下的各接口 | 工具结果回传、会话与记忆管理、执行控制、配额与配置等 | SDK | `RestClient` 及其上的各客户端 |

四类连接使用同一种鉴权方式：`Authorization: Bearer <令牌>`。令牌不在 URL 中传递。

```mermaid
flowchart LR
    subgraph SDK["SDK 进程"]
        SSE["SseStreamClient"]
        WS["StreamClient"]
        COL["CollaborationPlugin"]
        REST["RestClient 与各客户端"]
    end
    SSE -- "POST run/{flow}/stream" --> RUN["对话运行接口"]
    WS -- "WS run/{flow}/websocket" --> RUN
    REST -- "工具结果、会话、执行控制等" --> API["平台 REST 接口"]
    COL -- "WS agents/client/websocket" --> COLAPI["协同接口"]
    COLAPI -- "任务、通知、恢复请求" --> COL
```

### 协议选择

- `StreamProtocol.AUTO`（默认）：读取服务端 `GET /api/v1/config` 的 `stream_protocol` 字段，取值 `sse` 或 `websocket`。读取失败或取值未知时回退到 WebSocket，并记录告警 `Failed to read stream protocol; falling back to WebSocket`。解析结果会缓存，调用 `agent.refreshStreamProtocol()` 可以重新读取。
- `StreamProtocol.SSE` / `StreamProtocol.WEBSOCKET`：在 Builder 中显式指定，不再读取服务端配置。
- `sseFallbackEnabled=true`（默认）：WebSocket 连接在首帧发出之前失败时，改用 SSE 完成本次运行。回退在每个会话中最多发生一次，日志为 `WebSocket connection failed before the initial request; falling back to SSE for session ...`。首帧之后的断开不触发 SSE 回退，而是进入会话的断线恢复流程，见 [execution-control.md](execution-control.md)。

## 对话通道

### WebSocket 首帧

连接建立后，SDK 立即把 `ChatRequest` 序列化为 JSON 作为第一条消息发送。服务端要求首帧在连接后的 10 秒内到达，并且能通过后端 `SimplifiedAPIRequest` 的校验，否则以关闭码 4002 断开。首帧之后服务端不再读取这条连接上的任何消息，因此 WebSocket 在首帧之后实际上是单向的：服务端推送，SDK 接收。

握手只携带请求头，URL 中没有令牌，路径固定为 `/api/v1/run/{flow_id}/websocket`。`flow_id` 可以是 ID 或名称。

#### ChatRequest 字段

序列化时为 null 的字段不会出现在 JSON 中。

| 字段 | 说明 |
|------|------|
| `input_value` | 用户输入 |
| `session_id` | 会话 ID |
| `tweaks` | 流程参数覆盖（Map<String, JsonNode>） |
| `run_id` / `execution_mode` / `execution_attempt_id` | 执行标识与模式（attach/resume/start） |
| `after_event_id` / `subscription_id` | 重接续传位点 |
| `checkpoint_id` / `checkpoint_version` / `tool_results` / `submission_id` | 检查点恢复与工具结果提交 |
| `message_id` | 消息 ID |
| `files` | 输入文件（服务端路径列表） |
| `request_type` | 请求类型（agent/plan/ask 等） |
| `parent_id` | 父执行轮次（run，子任务） |
| `reasoning` / `internet_search` / `knowledge_scopes` / `knowledge_docs` | 能力开关与知识库范围 |
| `model` | 本轮模型标识（后端 `model_key` 的序列化别名；须在合并后的 `available_model_keys` 范围内） |
| `input_type` / `output_type` | 输入/输出类型；SDK 会话默认 `chat`/`chat` |
| `agent_auto_loop_enabled` / `agent_auto_loop_max_rounds` | 服务端自动循环开关与轮次上限（≥0）；SDK 默认显式下发 `false` |
| `image_generation_enabled` | 图像生成开关；默认 AUTO 不下发，由服务端决定 |
| `group_id` / `relation_sessions` | 会话分组归档（新建会话生效）与关联会话上下文（≤5，SDK 去空、去重并截断到 5 条） |
| `client_instructions` | 项目指令包 `{layers, merged}`；后端直接消费 `merged`；仅显式目录供应，详见 [spring-boot.md](spring-boot.md) |
| `agent_app_id` / `agent_app_owner_id` | AgentApp 归属标识（按名称识别 App 时 owner 必填） |
| `client_context_dir` | 客户端上下文目录标签 |
| `long_term_memory_enabled` / `cross_session_memory_enabled` | 记忆开关；缺省不下发，由服务端默认决定 |
| `requested_skill_names` | 本轮显式选择的技能名称 |
| `client_skill_packages` | 本地/平台技能供应包；含来源、摘要或全文与附件声明，详见 [skills.md](skills.md) |
| `available_tools` / `client_mcp_servers` | 工具清单与客户端 MCP 配置 |
| `client_id` / `device_id` / `client_type` | 客户端标识；`client_type` 默认 `device`，可经 Builder、worker.yml、starter 三层配置，单次请求显式值优先。服务端按 `client_type` 合并默认内置技能（改为 `desktop` 会改变同一 flow 的技能集） |
| `principal_id` / `actor_principal_id` | 会话归属主体与调用者主体的静态默认值，可经 Builder `principalId(...)` / `actorPrincipalId(...)` 提供，单次请求显式值优先 |
| `async` | 非流式运行时由 `FlowRunClient` 写入：`submitAsync` 为 true，同步 `run` 为 false |
| `command_execution_target` / `max_iterations` / `agent_continue_windows` / `agent_inputs` / `master_flow_id` / `output_component` | 后端定义的运行参数。SDK 提供读写方法并在重试、重复与重启时原样复制，但会话流程本身不会为它们赋值，需要时由调用方在请求上显式设置 |

### 服务器推送事件（SSE）

- 端点：`POST /api/v1/run/{flow_id}/stream`，请求体为 `ChatRequest`，请求头带 `Authorization: Bearer` 与 `Accept: text/event-stream`。
- 响应状态码非 2xx 时，SDK 读取最多 64 KiB 的错误正文并抛出 `RestException(statusCode, body)`。
- 响应头 `X-TaiyiFlow-Session-id` 存在且非空时，SDK 用它更新会话 ID。
- 事件格式为标准 SSE：`event:` 行给出事件类型，`data:` 行给出数据，多行 `data` 以换行拼接，空行表示一个事件结束。`data` 的内容是下文的封套对象；没有 `event:` 行时，SDK 直接把 `data` 解析为封套。
- 流结束时以 `Stream ended` 作为关闭原因通知会话。

### 事件封套与 `data.chunk`

服务端推送的每个事件都是一个封套：

```json
{"event": "message", "data": {"chunk": "你好"}}
```

- `event` 是事件类型，共 11 种，见下表。
- `data` 是事件数据。消息正文在 `data.chunk`，不在封套顶层。
- `message` 事件除了携带正文，还用于承载以 `data.name` 命名的控制事件，例如检查点创建、工具状态变化。这类事件没有 `chunk`，需要按 `data.name` 判断。

SDK 把封套解析为 `StreamEvent`，提供 `isXxx()` 类型判定与 `getMessageText()`、`getErrorMessage()`、`getErrorType()` 等读取方法。所有事件都会先交给 `StreamHook.onEvent`，再由会话按类型处理，见 [hooks.md](hooks.md)。

### 事件类型（11 种）

| 常量 | 值 | 含义 | SDK 会话的处理 |
|------|----|------|----------------|
| `MESSAGE` | `message` | 消息增量，正文在 `data.chunk` | 调用 `StreamHook.onChunk`；`data.name` 命名的控制事件另行处理 |
| `HEARTBEAT` | `heartbeat` | 心跳 | 刷新流空闲计时。事件队列满时优先丢弃心跳 |
| `ERROR` | `error` | 错误，正文在 `data.error` | 记录为终止性错误并调用 `StreamHook.onError`。`data.type` 为 `license_expired` 或 `license_terminal_limit` 时抛出 `LicenseExpiredException`，否则抛出 `Agent error: ...` |
| `CLOSE` | `close` | 服务端声明本次运行结束 | 标记已收到服务端关闭，随后的连接关闭按正常完成处理 |
| `CUSTOM` | `custom` | 自定义事件 | 只交给 `StreamHook.onEvent` |
| `BYTES` | `bytes` | 二进制块 | 只交给 `StreamHook.onEvent` |
| `TOOL_CALL` | `tool_call` | 工具调用的旧形态 | 只交给 `StreamHook.onEvent`，SDK 不执行 |
| `FILE_WRITTEN` | `file_written` | 文件产出 | 只交给 `StreamHook.onEvent` |
| `CLIENT_TOOL` | `client_tool` | 客户端工具调用 | 解析为 `ToolCall`，本地执行后经 REST 回传 |
| `MCP_TOOL` | `mcp_tool` | MCP 工具调用 | 同上 |
| `BUILT_IN` | `built_in` | 内置工具调用 | 同上；缺少名称时默认为 `shell_exec` |

`custom`、`bytes`、`file_written` 与旧形态 `tool_call` 这四种事件，SDK 的会话层没有内置处理，需要时通过 `StreamHook` 自行消费。

#### `message` 事件承载的控制事件

| `data.name` | 判定方法 | 说明 |
|-------------|----------|------|
| `agent_loop_checkpoint_created` | `isCheckpointCreated()`；`isUserPauseCheckpoint()`（requires_user_resume=true 或 pause_reason=user）；`isToolSuspendCheckpoint()`（pause_reason=tool_suspend） | 检查点冻结；data 含 `checkpoint_id/checkpoint_status/pause_reason/requires_user_resume`，随后服务端 close 流。tool_suspend 冻结**不取消**其余在途调用 |
| `agent_loop_network_freeze_requested` | `isNetworkFreezeRequested()` | 服务端实例优雅停机时发起的网络冻结，不含 `error` 字段，运行仍可自动恢复；也兼容 `run_status=network_freezing` 形态 |
| `run_snapshot` | `isRunSnapshot()`、`getRunStatus()`、`getSnapshotCheckpoint()` | attach 时下发的权威运行状态，用于区分「冻结在可恢复检查点」与「真正结束」 |
| `tool_call_status` | `isToolCallStatus()` → `getToolCallStatus()` | 工具记录状态变化（status/wait_reason/公开版 suspend_metadata/approval_tally），映射 `ToolCallStatus`；经 `StreamHook.onToolCallStatus` 观察 |
| `agent_loop_waiting` | `isAgentLoopWaiting()` | resume 尝试命中仍在等待外部结果的检查点；`getWaitingCallIds()/getUncertainCallIds()` 全量替换本地未决集合，随后服务端 close 流 |

这些事件的语义与恢复行为见 [execution-control.md](execution-control.md)。

### WebSocket 关闭码（CloseCodes）

| 常量 | 码 | `CloseCodes.describe` 文案 | SDK 会话的处理 |
|------|----|----------------------------|----------------|
| `NORMAL` | 1000 | `Normal closure` | 已收到 `close` 事件时按正常完成处理，否则进入断线恢复 |
| `SERVICE_RESTART` | 1012 | `Service restart (server draining)` | 服务端优雅停机，可恢复，按断线处理 |
| `INVALID_PATH` | 4000 | `Invalid WebSocket endpoint path` | 终止，不自动恢复 |
| `AUTH_FAILED` | 4001 | `Authentication failed` | 终止，不自动恢复 |
| `INVALID_FIRST_FRAME` | 4002 | `First frame timeout or invalid request` | 终止，不自动恢复 |
| `PERMISSION_DENIED` | 4003 | `Permission, quota, or model key denied` | 终止，不自动恢复 |
| `FLOW_UNAVAILABLE` | 4004 | `Flow not found or unavailable` | 终止，不自动恢复 |
| `SESSION_CONFLICT` | 4009 | `Session execution conflict` | 按断线处理，由恢复流程决定是否重试 |

`CloseCodes.describe(code)` 返回上表文案，未知码返回 `Unknown close code: <码>`。`isError(code)` 判定码值 ≥ 4000；1012 不算错误。SDK 在收到关闭帧时把描述文案与服务端给出的 reason 拼接后交给会话：以 `Authentication failed`、`Permission, quota`、`Flow not found`、`Invalid WebSocket`、`First frame timeout` 开头的关闭原因被视为不可恢复，其余进入断线恢复。关闭原因中若包含授权文案「产品服务授权已到期，请联系厂商购买授权」或「产品服务授权尚未生效，请核对授权开始时间」，会话抛出 `LicenseExpiredException`。

4003 是 WebSocket 关闭码，不是 HTTP 状态码。对话通道没有 HTTP 状态可用，平台因此把权限、配额与模型密钥的拒绝放在关闭码里。

## 工具调用的完整往返

模型决定调用一个由客户端执行的工具时，平台不会自己执行，而是在流中下发一个工具调用事件，等待 SDK 执行后通过 REST 回传结果，再继续生成。

```mermaid
sequenceDiagram
    participant S as AgentSession
    participant P as 平台对话接口
    participant D as ToolDispatcher
    participant R as 平台 REST 接口
    S->>P: 首帧 ChatRequest
    P-->>S: event=client_tool / mcp_tool / built_in
    S->>D: 权限检查、before 钩子、插件执行、after 钩子
    D-->>S: ToolResult
    S->>S: 结果先写入发件箱
    S->>R: POST /api/v1/agents/client/call/result
    R-->>S: 2xx，或带错误码的 4xx/5xx
    P-->>S: 后续 message 事件与 close
```

**解析。** `ClientToolCallParser.parse` 把事件解析为 `ToolCall`：

- 工具信息取自 `data.function`，不存在时取自 `data.command`；两者都缺失时抛出 `IllegalArgumentException("Tool event is missing function or command")`。
- `id`、`name`、`arguments` 来自上述对象；`built_in` 事件缺少名称时默认为 `shell_exec`，其他类型默认为 `unknown`。
- `flow_id` 取自 `data.flow_id`，缺省为当前会话的 flow。
- `session_id`、`run_id`、`message_id` 取自 `data.context`。

**回传。** 端点为 `POST /api/v1/agents/client/call/result`，载荷字段：

| 字段 | 说明 |
|------|------|
| `flow_id` / `session_id` / `message_id` / `run_id` / `call_id` | 定位这次调用，取自解析结果，缺失时为 null |
| `success` | 布尔值 |
| `result` | 工具输出，JSON 值，缺失时为 null |
| `error_message` | 失败原因 |
| `suspend` | 可选，挂起声明，见下文 |

**挂起声明。** 当工具需要等待外部结果（人工审批、第三方回调）时，`ToolResult.suspend(...)` 携带 `ToolSuspendPayload`，字段为 `result`、`response`、`deadline`，只有非空字段会被发送。`suspend` 存在时 SDK 省略 `success`、`result` 与 `error_message`，平台也会忽略这三项。`result` 内的元数据键由平台归一化：`correlation_id`（≤128）、`result_token`（平台只保存 sha256）、`approvers`（≤64）、`approval`（any/all/quorum）、`notify`、`deadline`。`result_token` 是回调密钥，SDK 的 `toString` 与日志不会输出它。

**回传失败时的行为。** 结果先写入发件箱再发送，因此进程重启后仍可补传。

- HTTP 401、403、408、429 与 5xx 视为可重试，按指数退避重发，单次调用的重试预算用完后保留在发件箱中。
- HTTP 400 且错误码为 `tool_call_paused` 或 `tool_call_cancelled` 时，说明平台已作废这次调用，直接丢弃，不再重发。
- 其他错误进入死信状态，重启后用平台工具调用记录对账，见 [execution-control.md](execution-control.md)。
- 回传未成功时 `ToolResultReporter.report` 抛出 `ToolResultReportException`，文案为 `Failed to report tool result for call <call_id>`。

工具执行的权限与钩子细节见 [hooks.md](hooks.md)。

### 挂起相关 REST

| 端点 | 客户端 | 说明 |
|------|--------|------|
| `GET /api/v1/run/tool-calls/waiting?limit&offset` | `SuspendedToolCallClient.listWaiting` | 当前用户可处理的挂起调用（limit 1–200，含会签 tally） |
| `GET /api/v1/run/tool-calls/{run}/{call}` | `SuspendedToolCallClient.get` | 调用详情；无权 403 `tool_call_forbidden`；亦作对账的 run/call 键兜底查询 |
| `POST /api/v1/run/sessions/{sid}/tool-results` | `SuspendedToolCallClient.submitResults` | 用户通道回填；`submission_id` 幂等（≤64），items 按 call_id/correlation_id 二选一 |
| `POST /api/v1/run/tool-calls/{run}/{call}/decisions` | `SuspendedToolCallClient.castDecision` | 会签投票（approve/reject，驳回必填 comment ≤2000）；非 any 模式禁止直接回填 |
| `POST /api/v1/external/agent-loop/tool-results` | `ExternalToolResultClient` | 外部系统回填，请求体与用户通道一致；鉴权二选一：`X-Taiyi-Result-Token` 头（比对 sha256，不发 Authorization）或服务账号 Bearer + 网关 x-app-id。**经网关时走服务通道地址 serviceBaseUrl（JWT 路由）** |

回填响应 `SubmitResult`：`checkpoint_id/run_id/session_id/status/changed/ready/waiting_call_ids/uncertain_call_ids`；投票响应 `DecisionResult`：`decision/outcome(pending|approved|rejected)/tally/changed/ready`。错误统一 `{code,message}` → `SuspendedToolCallException(code, httpStatus)`（message 文本丢弃防敏感回显）。详见 [execution-control.md](execution-control.md)。

## 协同通道

协同通道是一条长期在线的 WebSocket，帧格式与握手字段如下；连接管理、回调与回执语义见 [collaboration.md](collaboration.md)。

- 端点：`/api/v1/agents/client/websocket`。
- 握手 header：`Authorization: Bearer <accessToken>`。网关的认证模块只识别 Bearer 头，令牌放在 URL query 中不会被接受。
- 握手 query：

| 参数 | 取值 | 说明 |
|------|------|------|
| `client-id` | 构造时传入 | 与 `device-id` 至少一个非空 |
| `device-id` | 构造时传入 | |
| `connection-role` | `collaboration_worker` 或 `primary_cli` | 决定平台投递的事件类型 |
| `device-type` | 固定 `java` | |
| `client-type` | 默认 `text`，可为 `agentbot`、`assistant` | 客户端类型的自报值，最终主体由后端按凭证裁决 |
| `instance-id` | 可选 | `primary_cli` 角色必填 |
| `device-name` | 可选 | 设备名，后端截断到 64 字符 |
| `capabilities` | 仅 worker 角色 | `notification.v1,task.remote_task.v1,task.dialogue_subtask.v1,task.todo.v1,coordination.v1,agent_loop.resume.v1` |

- 没有 register 首帧。连接建立后等待平台发来 `connection.ready`，其载荷包含 `instance_id`、`client_id`、`device_id`、`session_id`、`connection_role`、`client_instance_id`、`principal_id`、`capabilities`。
- 帧格式为封套 `{type, event, payload}`。入站帧的 `type` 由平台填写；出站帧的 `type` 在 worker 角色下为 `collaboration`，在 `primary_cli` 角色下为 `primary_cli`。
- 定时任务事件族：
  - 下发：`schedule_task.dispatch` 与 `schedule_task.cancel`，以 `run_record_id` 为锚点，取消时携带 `cancel_request_id`。
  - 补投：`schedule_runs.fetch_recent`（请求 offset/limit）→ `schedule_runs.recent`（runs/offset/limit/total，只含取消字段已持久化且未终态的记录）。
  - 回报：复用 `task.status`、`task.result`、`task.error` 封套，载荷带 `task_type: "schedule"`、`schedule_id`、`run_record_id`，可选 `duration_ms` 与 `cancel_request_id`。
- 任务快照：`tasks.fetch_recent` 与 `tasks.recent` 同为偏移量分页（offset/limit/total）。

## 鉴权与令牌

### 两种令牌形态

| 形态 | 来源 | 用法 |
|------|------|------|
| 静态令牌 | API Key 或 JWT | 直接作为 Bearer 令牌使用，不刷新。401 表示令牌无效 |
| 用户会话令牌 | 持久化令牌（persistentToken）加 deviceId 换取 | 换取结果 `access_token` 作为 Bearer 令牌使用，过期后用持久化令牌重新换取 |

用户会话令牌的换取流程在数字人运行时的 `WorkerAuth` 中实现：先请求 `GET /xeai/sso/salt?persistent_token=...` 取得盐值票据，再以 `POST /xeai/sso` 提交持久化令牌、票据、由 deviceId 与盐值计算的 SHA-256 签名，得到 `access_token`。持久化令牌只用于换取会话令牌，不会出现在业务接口的请求中。换取地址、加密存储与配置方式见 [digital-worker.md](digital-worker.md)。

### 各连接如何携带令牌

- **REST**：`RestClient` 在每次请求时调用 `accessToken` 供应器取最新令牌，放入 `Authorization: Bearer`，随后附加 `credentialHeaders`。所有请求固定带 `Accept: application/json`。`getUnauthenticated` 保留为通用匿名 GET 能力（不带凭证头、不触发换牌），但健康探针等接口经取证均需登录态（网关拦截匿名访问为 302/401），SDK 已改为鉴权调用。
- **对话 WS 与协同 WS**：先附加 `credentialHeaders`，再添加 Bearer 头；如果 `credentialHeaders` 中已经包含 `Authorization`，则以它为准。每次建连都重新读取令牌，重连不缓存过期值。
- **外部回填**：`ExternalToolResultClient` 走独立的服务通道地址 `serviceBaseUrl`，使用 Builder 的 `externalCredential` 或 `X-Taiyi-Result-Token`，详见 [execution-control.md](execution-control.md)。
- **网关身份头**：经网关部署时，后端的实际身份取自网关注入的 `X-Credential-*` 头。直连后端的部署需要通过 `credentialHeaders` 自行提供这些头。

网关把同一后端暴露为两条入口路由：用户通道 `/taiyi/composer/api` 与服务通道 `/taiyi/backend/api`。`ServiceEndpoints.resolveServiceBaseUrl` 在未显式配置服务通道地址时，把基址末尾的 `/taiyi/composer` 替换为 `/taiyi/backend`；其他形式的基址原样复用。

### 401 的处理规则

所有 REST 接口都必须携带令牌。会话令牌失效时，规则如下：

1. REST 调用返回 401 时，必须用持久化令牌重新换取会话令牌，然后重试一次。不得把 401 当作接口不可用而降级到其他通道。
2. 每个操作最多重试一次。重试后仍然 401 则抛出异常，交给调用方的失败补偿逻辑处理。
3. 多个请求同时遇到 401 时，按「认证代次」合并：同一代次内只执行一次换取，其余请求复用这次换取的结果。
4. 静态令牌形态不支持换取，401 直接抛出。
5. 持久化令牌被确定性拒绝（HTTP 400、401、403、410）时，SDK 清空已保存的凭据并抛出 `AuthenticationFailureException`。其他失败同样抛出该异常，但保留凭据以便下次重试。异常文案不含令牌内容。

这条规则由 `WorkerAuth.executeWithRetry` 实现，数字人运行时的全部 REST 调用都经由 `WorkerRestClient` 走这条路径。`TaiyiAgent` 门面的 `RestClient` 不包含换取逻辑，需要自动换取时请使用数字人运行时，或在 `accessToken` 供应器中自行刷新。

网关对未认证请求的响应形态并不固定，`RestClient` 把以下两种情况统一转换为 401 语义，使换取规则同样生效：

- 3xx 重定向且 Location 的路径命中登录面。登录面默认只匹配 `/login` 片段，可通过 `login-path-patterns` 替换。后端在 API 面内的重定向（例如补全尾部斜杠的 307）保持原状态码。
- 2xx 但正文不是 JSON，即网关直接返回了登录页。空正文的 2xx 不受影响。

这两种情况的错误文案为「凭证已失效（网关重定向至登录页）」或「凭证已失效（网关返回登录页）」，不带页面内容或令牌。

## REST 参考

除特别说明外，以下接口都使用 `Authorization: Bearer` 鉴权。

### 执行控制

| 端点 | 说明 |
|------|------|
| `POST /api/v1/run/sessions/{sessionId}/pause` | 暂停 run |
| `POST /api/v1/run/sessions/{sessionId}/cancel` | 取消 run |
| `GET /api/v1/run/checkpoints/resumable` | 查询可恢复检查点（flow_id/session_id 查询参数；**只返回 paused/ready**，waiting 检查点不在其中） |

### 各类客户端

| 客户端 | 基址 | 能力 |
|--------|------|------|
| `SessionClient` | `/api/v1/agents/flows/{flowId}/sessions` | 会话 CRUD、消息查询/删除 |
| `MemoryClient` | `/api/v1/agents/memories` | 记忆 list/create/get/forget/restore |
| `FileClient` | 会话文件接口 | upload（multipart 表单上传）/ download |
| `SkillClient` | `/api/v1/agents/skills` | 技能上传/内容/安装管理 |
| `McpClient` | `/api/v1/agents/mcp/servers` | 服务端 MCP 注册管理 |
| `ScheduleClient` | `/api/v1/agents/client/schedules` | 定时任务 CRUD、启停、执行记录与回报 |
| `CollaborationTaskClient` | `/api/v1/agents/client/collaborations` | 协同任务创建/查询/取消/running/success/failure/cancelled（expected_version 乐观锁） |
| `PrincipalClient` | `/api/v1/agents/client/principals` | 待办派发、主体通知发送、通知策略读写；叠加主体凭证的形态不能调用 |
| `ConfigClient` | `/api/v1/config` | 流协议、默认 Flow、媒体理解 Flow 与上传限制 |
| `FlowMetadataClient` | `/api/v1/run/{flow}/metadata` | Flow 名称、能力特性、知识库与扩展字段 |
| `FlowRunClient` | `/api/v1/run/{flow}`、`/api/v1/run/tasks/{taskId}` | 非流式同步/异步运行、任务轮询、等待与取消 |
| `NotificationClient` | `/api/v1/client/notifications` | `GET .../recent?limit=`（1–100，默认 100）、`POST .../{notification_id}/read`（通知 REST 兜底；后端 `client_notification.py`，与 Electron 同径） |
| `ToolCallRecordClient` | `/api/v1/agents/flows/{flow}/sessions/{session}/messages/{message}/tool-calls` | 平台工具调用记录查询（run_id/tool_type/via_client/order_by/offset/limit），补传对账权威来源 |
| `ModelsClient` | `/api/v1/agents/flows/{flowId}/models` | Flow 可用模型列表（可带 client_type） |
| `SessionGroupClient` | `/api/v1/agents/session-groups` | 会话分组 list/create/get/update（`POST {group}/update`）/delete |
| `IntentionClient` | `/api/v1/agents/flows/{flow}/runs/{run}/intention`、`.../messages/{msg}/intention` | 意图记录查询；404 返回 null（无记录），403 抛出 |
| `ClientDirectoryClient` | `/api/v1/agents/client/online-desktops`、`/api/v1/agents/client/principals` | 在线桌面（派发前过滤 `can_receive_task=false`）与主体目录 |
| `QuotaCreditClient` | `/api/v1/quotas/*`、`/api/v1/credits/*` | 配额用量/预检、积分余额/预检 |
| `PlatformProbeClient` | `/health`、`/api/health_check`、`/api/v1/version` | 平台依赖探针与版本信息（均需登录态，网关拦截匿名访问） |
| `AgentAppClient` / `AgentPluginClient` | `/api/v1/agents/agent-apps`、`/api/v1/agents/plugins` | AgentApp 与插件目录只读查询 |

### 非流式运行

非流式运行在 `ChatRequest` 上附加 `async` 字段：同步 `run(...)` 直接返回 `RunResult`，若服务端意外返回 HTTP 202 则抛出 `IllegalStateException("Synchronous run unexpectedly returned an asynchronous task")`；`submitAsync(...)` 仅接受 HTTP 202 与有效 taskId，随后通过 `GET /api/v1/run/tasks/{taskId}` 轮询，或 `POST /api/v1/run/tasks/{taskId}/cancel` 请求取消。提交结果未知时抛 `SubmissionUnknownException`，不能按失败直接重发。

### `/api/v1/config` 的字段

当前使用的字段包括：`stream_protocol`、`default_flow_id`、`doc_unstructured_flow_id`、`image_flow_id`、`audio_flow_id`、`video_flow_id`、`doc_exts`、`max_file_size_upload`（MiB）和 `once_max_file_count`。未显式配置业务 flowId 时，`default_flow_id` 必填；各媒体 Flow 字段在对应理解能力启用时必填。缺失时明确报错，不使用猜测值。

配额与能力键（缺失/非法值容忍，不报错）：`client_max_session_concurrency`（会话并发配额，缺省 3，显式 0 保留）、`max_parallelism_subtask`（子任务并行度，服务端只收紧本地上限，0 禁用 `run_subtask` 供应）、`agent_auto_loop_max_rounds`（auto-loop 开启且未显式指定轮次时回落此值）、`max_input_tokens`（服务端权威，SDK 仅提供访问器不下发）、`ontology`（非布尔容忍为 false）。FlowMetadata features 的 `graph_search`/`ontology` 同样解析容忍；对应 `p_graph_*`/`p_ontology_*` 内置工具为服务端执行，不新增客户端义务。未知键一律忽略。

## 常见陷阱

- **正文在 `data.chunk`，不在顶层。** 读取 `data` 本身或封套顶层都取不到文本。`message` 事件也可能没有 `chunk`，而是以 `data.name` 承载控制事件，业务代码应先判断类型再取正文。
- **首帧之后 WebSocket 不再被服务端读取。** 在对话 WS 上发送工具结果不会生效，必须走 REST `POST /api/v1/agents/client/call/result`。
- **首帧有 10 秒限制。** SDK 在连接打开后立即发送首帧，调用方不需要计时。超时或首帧校验失败时服务端以 4002 关闭。
- **令牌只放在请求头。** 对话 WS 与协同 WS 的握手都不在 URL 中携带令牌，放在 query 中会被网关拒绝。
- **只支持 HTTP/1.1。** 后端不接受 h2c 升级，SDK 的所有 HTTP 客户端都固定使用 HTTP/1.1。
- **SSE 回退只发生在首帧之前。** 运行中途断开时走的是会话恢复，不是 SSE 回退。
- **`tool_call` 事件不会被 SDK 执行。** 它是旧形态，SDK 只执行 `client_tool`、`mcp_tool`、`built_in` 三种事件。
- **4003 不是 HTTP 状态码。** 它是对话 WS 的关闭码，表示权限、配额或模型密钥被拒绝。
- **`client_type` 会改变技能集。** 服务端按 `client_type` 合并默认内置技能，默认值 `device`，改为 `desktop` 会得到不同的技能集。

## 常见问题排查

| 现象 | 原因 | 处理 |
|------|------|------|
| 会话以关闭原因 `Authentication failed` 失败 | WS 握手的 Bearer 令牌无效或缺失，关闭码 4001 | 核对令牌；确认令牌放在请求头而不是 URL |
| 会话以关闭原因 `First frame timeout or invalid request` 失败 | 首帧未通过后端校验，关闭码 4002。常见于请求字段名或类型不符合 `SimplifiedAPIRequest`；后端对 `client_type=dialogue` 也以此码拒绝 | 对照 ChatRequest 字段表检查请求；外部请求的 `client_type` 使用 `device`、`desktop`、`web` 或 `cli` |
| 会话以关闭原因 `Invalid WebSocket endpoint path` 失败 | 端点路径不正确，关闭码 4000 | 确认基址与 flow 标识拼接后的路径为 `/api/v1/run/{flow_id}/websocket` |
| 会话以关闭原因 `Permission, quota, or model key denied` 失败 | 权限、配额或模型密钥被拒绝，关闭码 4003 | 调用 `quotaCredits()` 做配额与积分预检；核对模型标识 |
| 会话以关闭原因 `Flow not found or unavailable` 失败 | flow 不存在或不可用，关闭码 4004 | 核对 flowId；未配置时确认 `/api/v1/config` 的 `default_flow_id` |
| 会话以关闭原因 `Session execution conflict` 失败 | 同一会话有冲突的执行，关闭码 4009 | 避免同一会话并发运行，或等待前一次执行结束 |
| 日志出现 `Service restart (server draining)` | 服务端优雅停机，关闭码 1012 | 可恢复，不需要处理；会话与协同连接会自动重连 |
| 抛出 `LicenseExpiredException`，文案为「产品服务授权已到期，请联系厂商购买授权」或「产品服务授权尚未生效，请核对授权开始时间」 | 平台授权到期或未生效，来自 `error` 事件的 `data.type`、HTTP 403 的错误详情或 WS 关闭原因 | 联系厂商核对授权 |
| `StreamHook.onError` 收到 `Agent error: ...` | 服务端发送了 `error` 事件，`data.error` 为错误文本 | 根据 `data.error` 与 `data.type` 定位；该错误被视为终止性错误 |
| `StreamHook.onError` 收到 `Failed to parse event: ...` | 服务端事件不是合法的封套 JSON | 检查中间是否有代理改写了响应；异常文案包含原始报文 |
| 日志出现 `WebSocket connection failed before the initial request; falling back to SSE for session ...` | WS 建连失败，SDK 改用 SSE | 属于自动回退。若 WS 持续失败，检查网关是否支持 WebSocket 升级 |
| SSE 流以 `Stream ended` 结束但正文不完整 | 服务端提前结束了响应体 | 按断线恢复处理，见 [execution-control.md](execution-control.md) |
| REST 抛出 `REST error 401`，详情为「凭证已失效（网关返回登录页）」或「凭证已失效（网关重定向至登录页）」 | 网关把未认证请求转发到了登录页 | 数字人运行时会自动换取令牌重试。若登录页路径不含 `/login`，需要配置 `login-path-patterns` |
| `ToolResultReportException`，文案为 `Failed to report tool result for call ...` | 工具结果回传未成功，结果已保留在发件箱 | 查看后续的补传与对账日志；HTTP 400 的 `tool_call_paused`、`tool_call_cancelled` 属于正常丢弃 |
| `submitAsync` 抛出 `SubmissionUnknownException` | 提交请求没有得到明确的 202 响应 | 不要直接重发，先用任务查询接口确认是否已创建 |
| 日志出现 `Received unexpected binary frame` | 对话 WS 收到二进制帧，协议只定义了文本帧 | 检查服务端版本是否与 SDK 匹配 |
