# 协同插件（CollaborationPlugin 与 SchedulePlugin）

协同插件让一个 Java 进程作为「终端」长期挂载到平台的一条 WebSocket 长连接上，被动接收平台下发的任务、取消指令、通知与恢复请求，并通过同一条连接回执。它解决的问题是：平台需要能够主动找到你的进程并派活，而不是只能由你的进程发起对话。如果你只是想在自己的服务里发起对话并执行工具，不需要本文；如果你要的是长期在线、可被调度、带幂等与对账的完整「数字员工」，请直接使用数字人运行时（见 [digital-worker.md](digital-worker.md)），它构建在本插件之上。本文按「概念 → 上手 → 参考 → 机制 → 边界 → 排查」组织：只关心帧格式与握手字段时看 [protocol.md](protocol.md)，任务执行与恢复语义看 [execution-control.md](execution-control.md)。

## 协同通道是什么

SDK 与平台之间有两类长连接，它们的方向和用途完全不同：

| | 对话通道 | 协同通道 |
|---|---|---|
| 端点 | SSE `POST /api/v1/run/{flow_id}/stream` 或 WS `/api/v1/run/{flow_id}/websocket` | WS `/api/v1/agents/client/websocket` |
| 谁发起 | 你的进程，每次运行一条连接 | 你的进程建连，但之后由平台持续推送 |
| 传什么 | 一次智能体运行的请求与流式事件 | 任务派发、取消、通知、恢复请求，以及对应的回执 |
| 生命周期 | 随一次运行开始和结束 | 长期在线，断线自动重连 |
| 模块 | `taiyiflow-sdk-core` | `taiyiflow-sdk-collaboration` |

```mermaid
flowchart LR
    subgraph APP["你的 Java 进程"]
        S["AgentSession<br/>对话会话"]
        C["CollaborationPlugin<br/>协同插件"]
    end
    S -- "SSE 或 WS：请求与流式事件" --> RUN["平台 run 接口"]
    C -- "WS 长连接：握手、心跳、回执" --> COL["平台协同接口"]
    COL -- "任务派发 / 取消 / 通知 / 恢复请求" --> C
    S -- "REST：工具结果回传等" --> REST["平台 REST 接口"]
    C -- "REST：恢复回执优先走这里" --> REST
```

协同插件本身不执行任务，也不理解智能体会话。它只负责连接管理和消息分发，收到一条任务后交给注册的回调。因此有两种用法：

- **直接使用协同插件**：只需要接收平台任务并在本地执行一段逻辑，例如无头的命令行式（CLI）进程。你自行注册回调，或配合 worker 模块的 `TaskExecutor` 与 `PlatformTaskReporter` 获得幂等执行与平台回报。
- **使用数字人运行时**：`DigitalWorker` 在协同插件之上装配了任务幂等、并发与取消、重启对账、断线恢复、通知对账、定时任务取消等完整链路。需要「数字员工」语义时不要自己重复实现这些能力。

## 快速上手

协同模块不依赖核心模块，可以单独引入：

```xml
<dependency>
    <groupId>io.taiyiflow</groupId>
    <artifactId>taiyiflow-sdk-collaboration</artifactId>
    <version>1.0.0-SNAPSHOT</version>
</dependency>
```

下面的例子创建一个 `collaboration_worker` 角色的连接，接收任务后交给 `TaskExecutor` 执行。它对应仓库中的 `CollaborationExample`，更多示例见 [examples.md](examples.md)。

```java
WorkerAuth auth = WorkerAuth.apiKey(apiKey);

// 任务执行器：第一个参数是业务处理函数，第二个参数负责向平台回报状态与结果
TaskExecutor executor = new TaskExecutor(
        (task, progress) -> Map.of("summary", "Processed: " + task.inputValue),
        new PlatformTaskReporter(baseUrl, auth, Duration.ofSeconds(30), Map.of()));

// baseUrl 形如 https://平台地址/taiyi/composer；apiKey 放在握手与 REST 的 Authorization 头
CollaborationPlugin collaboration = new CollaborationPlugin(baseUrl, apiKey, "collaboration_worker");

// 任务回调在虚拟线程上执行；taskId 与 input 来自平台派发载荷
collaboration.onTask(task -> {
    System.out.println("[Task Received] id=" + task.taskId + ", input=" + task.inputValue);
    System.out.println("[Task Finished] id=" + task.taskId + ", state=" + executor.execute(task));
});

// 版本发布推送只是观察事件，不需要回执
collaboration.onRelease(release -> {
    System.out.println("[Release Push] version=" + release.version);
});

collaboration.start();   // 建连；收到 connection.ready 后开始接收任务
```

### 与 TaiyiAgent 一起使用

如果进程里已经有 `TaiyiAgent`，可以在构建时启用协同连接：

```java
TaiyiAgent agent = TaiyiAgent.builder()
        .baseUrl(baseUrl)
        .apiKey(apiKey)
        .flowId(flowId)
        .enableCollaboration()              // build 时立即创建并 start 协同连接
        .collaborationClientId("cli-1")     // 可选：不填则沿用对话通道的 clientId
        .collaborationDeviceId("dev-1")     // 可选：不填则沿用对话通道的 deviceId
        .build();

// TaiyiAgent 只负责创建与启动连接，不会自动挂任务回调，业务侧自行注册：
agent.getCollaborationPlugin().onTask(task -> {
    // 处理平台下发任务...
});

agent.shutdown();   // 自动停止协同连接
```

未调用 `enableCollaboration()` 时不会建立任何被动长连接，`getCollaborationPlugin()` 返回 null。

## 参考

### 构造函数与角色

```java
new CollaborationPlugin(baseUrl, apiKey);                                     // 角色 collaboration_worker，clientId 随机
new CollaborationPlugin(baseUrl, apiKey, role);
new CollaborationPlugin(baseUrl, apiKey, role, clientId, deviceId, instanceId);
new CollaborationPlugin(baseUrl, apiKey, role, clientId, deviceId, instanceId, credentialHeaders);
new CollaborationPlugin(baseUrl, accessTokenSupplier, role, clientId, deviceId, instanceId, credentialHeaders);
```

- 角色常量：`ROLE_COLLABORATION_WORKER = "collaboration_worker"`、`ROLE_PRIMARY_CLI = "primary_cli"`；传入其他角色抛 `IllegalArgumentException("Unsupported collaboration role: ...")`。
- `clientId` 与 `deviceId` 至少一个非空，否则抛 `IllegalArgumentException("clientId or deviceId is required")`。
- `primary_cli` 角色必须提供 `instanceId`，否则抛 `IllegalArgumentException("instanceId is required for primary_cli")`。
- `credentialHeaders` 是随握手和 REST 附带的额外请求头，例如网关身份头 `X-Credential-*` 或主体凭证头。其中显式提供的 `Authorization` 优先于 SDK 自动拼接的 Bearer。
- 最后一个构造函数接受 `Supplier<String>`，每次建连时读取最新令牌，适合会话令牌会过期的部署。

### 连接参数

| 方法 | 默认值 | 说明 |
|------|--------|------|
| `clientType(String)` | `text` | 握手自报的客户端类型，常量 `CLIENT_TYPE_TEXT`、`CLIENT_TYPE_AGENTBOT`、`CLIENT_TYPE_ASSISTANT`。必须在 `start()` 前设置 |
| `deviceName(String)` | 不发送 | 握手自报的设备名，平台截断到 64 字符并写入设备在线记录，定时任务列表以 `target_device_name` 返回 |
| `activityTimeouts(Duration heartbeatInterval, Duration inboundSilenceTimeout)` | 心跳 30 秒，入站静默超时 90 秒 | 入站静默超时必须大于心跳间隔；必须在 `start()` 前设置 |
| `restPoster(RestPoster)` | 不接入 | 为恢复回执提供 REST 通道，见「恢复通知」一节 |
| `principalId()` | null | 平台在 `connection.ready` 中确认的主体 id，就绪前为 null |

`clientType` 的取值与凭证形态有关：人类账号必须保持 `text`，自报 `assistant` 或 `agentbot` 会被后端以 `credential_required` 拒绝；apiKey/jwt 形态在后端解析为服务账号 `agentbot`；叠加主体凭证时以凭证为准。数字人运行时会按认证形态自动选择默认值，详见 [digital-worker.md](digital-worker.md)。

### 回调注册

所有注册方法都返回插件自身，可以链式调用。

```java
plugin.onTask(task -> { ... });                     // Consumer<TaskDispatch>：任务在虚拟线程池执行
plugin.onTaskDispatch(task -> { ...; return true; }); // Predicate<TaskDispatch>：同步调用，返回 false 表示拒收
// onTask 与 onTaskDispatch 互斥，后注册的会清空先注册的

plugin.onTaskCancel(cancel -> { ... });             // Consumer<TaskCancel>：任务取消
plugin.onScheduleCancel(cancel -> { ... });         // Consumer<ScheduleCancel>：定时任务取消
plugin.onTaskSnapshot(snapshot -> { ... });         // Consumer<JsonNode>：平台任务快照，用于对账
plugin.onRelease(push -> { ... });                  // Consumer<ReleasePush>：版本发布推送
plugin.onConnectionReady(payload -> { ... });       // Consumer<JsonNode>：连接就绪
plugin.onKicked(reason -> { ... });                 // Consumer<String>：被平台踢下线
plugin.onConnectionError(summary -> { ... });       // Consumer<String>：建连失败摘要（OBS-XD-2，本地握手/建连阶段）
plugin.onRuntimeConnectionError(error -> { ... });  // Consumer<RuntimeConnectionError>：平台推送的运行时连接错误（connection.error）

plugin.onNotification(payload -> { ... });          // Consumer<JsonNode>：通知投递
plugin.onResumeRequested(request -> { ... });       // Consumer<ResumeRequest>：平台驱动的恢复请求
plugin.onCheckpointState(payload -> { ... });       // Consumer<JsonNode>：检查点状态推送，可选观察
plugin.onOriginAvailable(payload -> { ... });       // Consumer<JsonNode>：原实例可用推送，可选观察
```

### 生命周期与回执方法

```java
plugin.start();
plugin.stop();
plugin.isConnected();      // 收到 connection.ready 后为 true
plugin.isRunning();        // start 后为 true，stop 后为 false
plugin.sendSessionUpdate(sessionId);

// 任务回执：每个方法都有带 Long expectedVersion 的重载，用于乐观锁
plugin.sendTaskAck(taskId);
plugin.sendTaskResult(taskId, result);
plugin.sendTaskError(taskId, error);
plugin.sendTaskStatus(taskId, status);
plugin.sendTaskStatus(taskId, status, expectedVersion, statusPayload);   // statusPayload 为可选附加载荷

// 定时任务回执
plugin.sendScheduleAck(scheduleId, runRecordId);
plugin.sendScheduleStatus(scheduleId, runRecordId, status);
plugin.sendScheduleStatus(scheduleId, runRecordId, status, durationMs);                    // 超时等场景携带耗时
plugin.sendScheduleStatus(scheduleId, runRecordId, status, durationMs, cancelRequestId);   // 取消终态携带取消请求 id
plugin.sendScheduleResult(scheduleId, runRecordId, result);
plugin.sendScheduleError(scheduleId, runRecordId, error);

// 通知与恢复回执
plugin.fetchRecentNotifications(limit, cursor);           // 拉取未读通知，limit 范围 1..100
plugin.markNotificationRead(deliveryId);                  // 按 delivery_id 标记一条投递已读
plugin.sendResumeNotificationAck(notificationId, checkpointId, checkpointVersion, result);
```

`stop()` 是终态操作：调用后 `start()` 不再生效。`sendTaskStatus` 的四参数重载在连接尚未建立时抛 `IllegalStateException("Collaboration WS not connected; task.status undeliverable")`，目的是让调用方进入补传路径而不是静默丢弃。其余回执方法在未连接时不抛异常，帧会被丢弃，只有 `sendResumeNotificationAck` 返回是否送达。

### TaskDispatch 字段

`taskId, taskKind, taskType, version, flowId, inputValue, sessionId, childSessionId, childRunId, sourceSessionId, sourceRunId, sourceMessageId, scheduleId, runRecordId, requestMode, files, instanceId, targetPrincipalId, notifyOnTerminal, sourcePrincipalType, sourcePrincipalId, payload`。

- `flowId`、`inputValue`、`sessionId`、`requestMode` 等字段优先取自载荷的 `command_payload` 对象，其次取自 `command` 对象，最后取自顶层。
- `dialogue_subtask` 且带 `childSessionId` 时，`sessionId` 会被替换为 `childSessionId`。
- `files` 是派发携带的附件路径列表，没有附件时为 null。
- `targetPrincipalId` 与 `notifyOnTerminal` 是待办派发的只读观察字段，不参与执行决策。
- `sourcePrincipalType` 取值 `user`、`agent` 或 `system`。只有 `agent` 形态的 `sourcePrincipalId` 是真实主体 id；`user` 形态下它是裸用户 id，不能当作主体 id 转发。
- `payload` 保留平台原始载荷。

`TaskCancel` 字段：`taskId, taskKind, version, sourcePrincipalType, correlationId, cancelRequestId, cancelRequestedAt, payload`。

`ScheduleCancel` 字段：`scheduleId, runRecordId, cancelRequestId, cancelRequestedAt, payload`。

`ResumeRequest` 字段：`notificationId, checkpointId, checkpointVersion, sessionId, runId, flowId, resumeStage, reason, expiresAt, payload`，其中前三项必填。

### 处理的服务端事件

| 事件 | 行为 |
|------|------|
| `connection.ready` | 标记已连接，重置重连计数；worker 角色并列拉取 `tasks.fetch_recent` 与 `schedule_runs.fetch_recent`（均为 limit=20 的偏移量分页）补拉离线期间记录；回调 `onConnectionReady` |
| `task.dispatch` | 按 version 去重，提交成功后自动回执 `task.ack` |
| `task.cancel` | 触发 `onTaskCancel` |
| `primary_task.dispatch` | `primary_cli` 角色的任务下发，不做版本去重，也不自动回执 |
| `schedule_task.dispatch` | 按 `schedule:<runRecordId>` 去重，提交成功后回执 `task.ack` |
| `schedule_task.cancel` | 以 `run_record_id` 为取消锚点，转发 `onScheduleCancel`；没有 `run_record_id` 的帧丢弃并告警 |
| `tasks.recent` | 离线期间的任务快照，按偏移量分页消费，见「补投与去重」 |
| `schedule_runs.recent` | 定时任务的离线取消补投快照，按 `cancel_request_id` 去重 |
| `connection.kicked` | 停止插件并回调 `onKicked`，不再重连 |
| `connection.error` | 平台在已建立的协同连接上推送的运行时错误（`error_code` 为 `invalid_envelope` / `permission_denied` / `task_state_conflict`，`message` 为人类可读原因）；记录 WARN 日志并回调 `onRuntimeConnectionError`，不停止连接、不重连。与 `onConnectionError`（OBS-XD-2，覆盖本地握手/建连失败）互补 |
| `release.push` | 回调 `onRelease` |
| `notification.deliver` | 回调 `onNotification`，并自动回执 `notification.ack` |
| `notification.recent` | 未读通知快照，逐条重投并自动回执，见「通知的历史补投」 |
| `notification.read_sync` | 多端已读同步广播，Java 端只记录日志，不消费 |
| `agent_loop.resume_requested` | 回调 `onResumeRequested`，见「恢复通知」 |
| `agent_loop.checkpoint_state` | 记录检查点版本并回调 `onCheckpointState` |
| `agent_loop.origin_available` | 回调 `onOriginAvailable` |
| `connection.ping` / `connection.pong` | 平台 ping 时回 `connection.pong`；收到 pong 只记日志 |

### SchedulePlugin：本地定时执行

`SchedulePlugin` 是进程内的定时器，与平台上的定时任务无关。它依赖一条已存在的协同连接，用于在任务出错或完成时回报。

```java
SchedulePlugin scheduler = new SchedulePlugin(agent.getCollaborationPlugin());

scheduler.schedule("task-1", () -> doWork(), 0, 60_000);   // 固定频率；异常时 sendTaskError
scheduler.scheduleOnce("task-2", () -> doOnce(), 5_000);   // 单次延迟；成功时 sendTaskResult(taskId, "completed")
scheduler.cancel("task-1");
scheduler.shutdown();
```

内部是一个 2 线程的 `ScheduledExecutorService`；`scheduleOnce` 的任务完成后自动移除。平台上定时任务的创建、修改与启停请使用 `agent.schedules()` 返回的 `ScheduleClient`；平台定时任务到点后，会以 `schedule_task.dispatch` 事件经协同连接下发到本进程。

## 机制与深度

### 连接生命周期

```mermaid
sequenceDiagram
    participant P as 协同插件
    participant S as 平台协同接口
    participant H as 你的回调
    P->>S: WS 握手（Bearer 头 + client-id/device-id/connection-role 等 query）
    S-->>P: connection.ready（含 principal_id）
    P->>S: session.update（仅当已设置 sessionId）
    P->>S: tasks.fetch_recent（offset=0, limit=20）
    P->>S: schedule_runs.fetch_recent（offset=0, limit=20）
    S-->>P: tasks.recent / schedule_runs.recent（逐页）
    loop 运行期间
        P->>S: connection.ping（每 30 秒）
        S-->>P: connection.pong
        S-->>P: task.dispatch / notification.deliver 等
        P->>H: 回调
        P->>S: task.ack / notification.ack 等回执
    end
    alt 连接断开、服务端重启（1012）或入站静默超时
        P->>S: 按指数退避重连，重新走握手与补投
    else 收到 connection.kicked
        P->>H: onKicked(reason)，插件停止，不再重连
    end
```

**握手。** 插件用 HTTP/1.1 发起 WebSocket 升级请求。`baseUrl` 的 `http://` 或 `https://` 会被替换为 `ws://` 或 `wss://`，路径固定为 `/api/v1/agents/client/websocket`。握手通过 `Authorization: Bearer` 头携带令牌，不在 URL 中携带；`credentialHeaders` 中的附加头（例如主体凭证头）随握手一起发送。每次重连都重新读取令牌，不缓存过期值。完整字段见 [protocol.md](protocol.md)。

**就绪。** TCP 连接建立后插件并不认为自己在在线，`isConnected()` 仍为 false。只有收到 `connection.ready` 才置为已连接、把重连计数归零，并记录平台确认的主体 id。就绪后插件先补发 `session.update`（如果之前调用过 `sendSessionUpdate`），再拉取离线期间的任务与定时任务取消记录。`onConnectionReady` 回调在虚拟线程上执行，不阻塞接收线程，因此可以在回调里做较重的恢复工作。数字人运行时就在这里刷新报告发件箱、恢复断线会话并补拉未读通知。

**心跳与静默检测。** 插件每 30 秒检查一次。若 90 秒内没有收到任何入站帧，日志记录 `Collaboration WS inbound silence exceeded 90000 ms`，插件主动中断连接并进入重连。这条规则用于识别「连接还在但对端已不工作」的半开状态。平台发来 `connection.ping` 时插件回复 `connection.pong`。

**重连。** 连接失败、服务端关闭或静默超时都会触发重连，延迟从 5 秒起按指数增长，上限 60 秒，并在上限的一半到上限之间随机取值以避免同时重连。收到 `connection.ready` 后重连计数归零，下一次断开又从 5 秒开始。服务端在优雅停机时会以关闭码 1012「service restart」断开协同连接，这属于可恢复事件。

**被踢。** 收到 `connection.kicked` 时，插件读取载荷中的 `reason`（缺省为 `Kicked by platform`），记录日志 `Kicked from collaboration connection: {reason}`，调用 `stop()`，再回调 `onKicked`。被踢不是网络故障，所以不重连。数字人运行时叠加了主体凭证时，若 reason 包含「凭证」二字，会额外触发 `onError("credential", ...)`，提示更换凭证后重启进程。

**运行时连接错误。** 平台在已建立的协同连接上推送 `connection.error` 时，插件读取载荷中的 `error_code`（`invalid_envelope` / `permission_denied` / `task_state_conflict`）与 `message`（人类可读原因），记录 WARN 日志 `Collaboration connection error from platform: error_code=..., message=...`，再回调 `onRuntimeConnectionError` 投递一个 `RuntimeConnectionError`（含 `errorCode`/`message`/`messageId`/`correlationId`）。该事件不停止连接、不触发重连，仅用于运行时诊断。它与 `onConnectionError`（OBS-XD-2）互补：后者覆盖本地握手/建连阶段的失败（如 HTTP 401/403），前者覆盖连接建立后平台推送的业务错误。未注册回调时事件只记日志即丢弃；回调抛出的异常被吞掉，不影响接收循环。

**发送。** 所有出站帧在内部串行化，业务线程与心跳线程同时发送不会冲突。发送失败只记录 `Failed to send collaboration message`，不向调用方抛异常。

### 角色、能力与身份

插件支持两种角色，差别集中在握手与就绪后的动作：

| | `collaboration_worker` | `primary_cli` |
|---|---|---|
| 出站封套的 `type` | `collaboration` | `primary_cli` |
| 握手是否携带 `capabilities` | 是 | 否 |
| 是否必须提供 `instanceId` | 否 | 是 |
| 就绪后是否补拉任务与取消记录 | 是 | 否 |
| 接收的任务事件 | `task.dispatch`、`schedule_task.dispatch` | `primary_task.dispatch` |
| 自动回执 | 提交成功后回 `task.ack` | 不自动回执 |

worker 角色握手声明的能力串固定为：

```
notification.v1, task.remote_task.v1, task.dialogue_subtask.v1, task.todo.v1, coordination.v1, agent_loop.resume.v1
```

每个能力的含义：

- `notification.v1`：接收通知投递并回执。
- `task.remote_task.v1`：接收普通远程任务。
- `task.dialogue_subtask.v1`：接收对话子任务，执行时使用派发给出的子会话。
- `task.todo.v1`：接收待办任务。后端以此能力作为待办派发与排队补投的门禁。
- `coordination.v1`：为与桌面端协议保持一致而声明，后端目前没有消费点。
- `agent_loop.resume.v1`：接收平台驱动的恢复请求。

能力串对所有客户端类型无条件声明。待办任务实际能否派到某条连接，由后端按连接所属主体的类型裁决，而不是按能力串。

事件的分发逻辑对两种角色是同一套代码，实际会收到哪些事件取决于平台按角色投递的内容。`primary_cli` 角色主要用于桌面端主进程形态，Java 服务端一般使用 `collaboration_worker`。

### 回调与回执

#### 任务

| 回调 | 何时调用 | SDK 期望实现方做什么 |
|------|----------|----------------------|
| `onTask(Consumer<TaskDispatch>)` | 收到 `task.dispatch`、`schedule_task.dispatch`、`primary_task.dispatch`，或 `tasks.recent` 中状态为 pending 且未被请求取消的记录 | 在虚拟线程上执行任务。返回类型为 void，执行结果需要实现方自行调用 `sendTaskResult`、`sendTaskError` 或 `sendTaskStatus` 回报 |
| `onTaskDispatch(Predicate<TaskDispatch>)` | 同上，与 `onTask` 互斥 | 在接收线程上同步返回 true 表示接收，插件随后发送 `task.ack`；返回 false 或抛出运行时异常表示拒收，不发送回执，平台会再次投递。回调应尽快返回，不要在其中执行任务 |
| `onTaskCancel(Consumer<TaskCancel>)` | 收到 `task.cancel` | 停止对应任务并回报取消终态。没有注册回调时插件记录告警并忽略 |
| `onTaskSnapshot(Consumer<JsonNode>)` | `tasks.recent` 返回的每一条记录 | 用平台快照对账本地状态。数字人运行时在这里收养重启前处于运行中的任务 |

自动回执的 `task.ack` 表示「本端已接收」，不代表任务执行完成。它在该任务提交到执行线程之后立即发出。只有 `source_principal_type` 存在且不是 `user` 时，回执才携带 `expected_version`，值为派发时的 `version`。

#### 定时任务

| 回调或方法 | 何时使用 | 说明 |
|-------------|----------|------|
| `sendScheduleAck(scheduleId, runRecordId)` | 收到 `schedule_task.dispatch` 并提交成功后由插件自动调用 | 回执封套为 `task.ack` |
| `sendScheduleStatus(...)` | 运行中、超时、取消等状态 | 封套为 `task.status`，可附带 `duration_ms` 与 `cancel_request_id` |
| `sendScheduleResult(scheduleId, runRecordId, result)` | 执行成功 | 封套为 `task.result` |
| `sendScheduleError(scheduleId, runRecordId, error)` | 执行失败 | 封套为 `task.error` |
| `onScheduleCancel(Consumer<ScheduleCancel>)` | 收到 `schedule_task.cancel` 或 `schedule_runs.recent` 中的取消记录 | 以 `runRecordId` 定位执行，中断并回报 `cancelled` 终态 |

定时任务的回执与普通任务共用 `task.*` 事件名，通过载荷中的 `task_type: "schedule"`、`schedule_id` 与 `run_record_id` 区分。因为后端校验要求 `task.status` 必须带 `task_id`，SDK 用 `run_record_id` 作为该字段的占位值。`duration_ms` 只在大于 0 时发送，`cancel_request_id` 只在非空时发送。

#### 通知

| 回调或方法 | 何时调用 | 说明 |
|-------------|----------|------|
| `onNotification(Consumer<JsonNode>)` | 收到 `notification.deliver`，或 `notification.recent` 重投的每一条未读通知 | 观察平台载荷原文。回执由插件自动完成，实现方不需要调用任何方法 |
| `fetchRecentNotifications(limit, cursor)` | 需要主动拉取未读通知时 | 发送 `notification.fetch_recent`，平台以 `notification.recent` 响应并重投 |
| `markNotificationRead(deliveryId)` | 需要标记已读时 | 发送 `notification.read`，必须带 `delivery_id` |

同一个 `delivery_id` 只会到达 `onNotification` 一次，重复投递在插件内部去重。回调抛出的异常被记录为 `Notification handler failed for delivery ...`，不影响回执。

#### 恢复

| 回调或方法 | 何时调用 | SDK 期望实现方做什么 |
|-------------|----------|----------------------|
| `onResumeRequested(Consumer<ResumeRequest>)` | 收到 `agent_loop.resume_requested`，且未回执、未过期、版本不陈旧 | 从指定检查点恢复执行，在恢复后的流收到首个事件时调用 `sendResumeNotificationAck(..., "accepted")` |
| `sendResumeNotificationAck(notificationId, checkpointId, checkpointVersion, result)` | 恢复请求处理完成 | 见下文「恢复通知」 |
| `onCheckpointState(Consumer<JsonNode>)` | 收到 `agent_loop.checkpoint_state` | 可选观察，用于判断跨实例接管的时机 |
| `onOriginAvailable(Consumer<JsonNode>)` | 收到 `agent_loop.origin_available` | 可选观察，同上 |

### 补投与去重

协同通道基于「至少一次」投递，平台允许重复发送，端侧负责去重。插件内置了以下规则：

- **任务按版本去重。** 同一 `task_id` 已记录版本时，新派发的版本为 0 或不高于已记录版本，会被忽略。版本更高则更新记录并继续处理。
- **定时任务按运行记录去重。** 键为 `schedule:<run_record_id>`，同一运行记录只派发一次。
- **任务快照分页。** `tasks.fetch_recent` 请求带 `offset` 与 `limit=20`，响应带 `tasks/offset/limit/total`。插件按 `offset + 本页条数` 继续翻页，直到达到 `total` 或页为空。响应缺少 `total` 时，以「本页条数等于 limit」作为还有下一页的判断。
- **快照只重放未开始的工作。** `tasks.recent` 中只有状态为 `pending` 且没有 `cancel_requested_at` 的记录会进入任务回调，其余只交给 `onTaskSnapshot`。
- **定时任务取消补投。** `schedule_runs.fetch_recent` 同样按偏移量分页。响应 `schedule_runs.recent` 只包含取消请求已持久化且尚未到终态的记录，每项字段与 `schedule_task.cancel` 的载荷一致。插件按 `cancel_request_id` 去重，跳过没有 `run_record_id` 或没有 `cancel_request_id` 的记录。
- **已知限制。** 翻页期间如果某条记录变为终态，本轮可能漏掉一条，下次重连会从 offset=0 重新补上。

去重集合是有界的：通知投递、定时任务取消与恢复回执的记录各保留最近 1000 条。

### 通知的历史补投

进程离线期间平台产生的通知不会丢失。补投有两条路径：

1. **连接就绪后的主动拉取。** 调用 `fetchRecentNotifications(limit, null)` 发送 `notification.fetch_recent`，请求固定带 `unread_only=true` 和 `unacked_only=true`，即只补投尚未回执的通知。回执与已读是两个独立状态：数字人处理完通知后只回执、不标记已读，因此只按已读过虑会让已处理的通知在每次重连时被重复补投，积压超过 20 页时最新的通知反而取不到。不支持 `unacked_only` 的旧版后端会忽略该字段，退回只按已读过虑。`limit` 取值范围 1 到 100，超出抛 `IllegalArgumentException("limit must be within 1..100")`。数字人运行时在每次 `connection.ready` 后自动以 `limit=50` 拉取一次。
2. **平台推送。** 平台在投递通知时发送 `notification.deliver`，在收到拉取请求后发送 `notification.recent`。

`notification.recent` 的处理规则：

- 平台按最旧优先分页返回。插件逐条交给 `onNotification`，并只为尚未确认的记录回执 `notification.ack`。
- 响应中的 `next_cursor` 非空且不等于本次请求的游标时，插件自动请求下一页。游标没有前进即停止，避免死循环。
- 单次补投最多消费 20 页。超过时插件记录告警 `Notification replay stopped after 20 pages; the newest unread deliveries were not replayed` 并停止。此时最新的未读通知没有被重放，需要再次调用 `fetchRecentNotifications` 才能取到。

平台会不断重投未确认的通知，直到收到回执。回执是幂等的，重复发送没有副作用。

REST 通道提供兜底：`agent.notifications()` 返回的 `NotificationClient` 提供 `recent([limit])`（`GET /api/v1/client/notifications/recent?limit=`，limit 范围 1 到 100，默认 100）与 `markRead(notificationId)`（`POST /api/v1/client/notifications/{notification_id}/read`）。注意 REST 的已读接口按 `notification_id` 标记，协同通道的 `markNotificationRead` 按 `delivery_id` 标记。

### 恢复通知

当服务端实例在执行中途停机时，平台会把该次执行冻结在一个检查点上，之后通过协同连接下发 `agent_loop.resume_requested`，要求某个在线终端恢复执行。

插件在调用回调前先做三项检查，任何一项不通过都会自动回执并跳过回调：

| 检查 | 回执结果 |
|------|----------|
| 该 `notification_id` 已经回执过 | 不做任何处理 |
| `expires_at` 已过期 | `ignored_expired` |
| 检查点版本低于已记录的版本 | `ignored_stale` |
| 载荷缺少必填字段 | 忽略并记录告警，不回执 |
| 没有注册 `onResumeRequested` | `ignored_unsupported` |

平台会对同一个 `notification_id` 反复重投，直到收到回执。因此去重以「是否已回执」为依据：回调因临时故障抛出异常时，插件只记录 `Resume request handler failed for checkpoint ...`，不发送回执，让平台的下次重投能够再次到达回调。

回执通过 `sendResumeNotificationAck` 发送，通道顺序如下：

1. **REST 优先。** `POST /api/v1/run/checkpoints/{checkpoint_id}/resume-notification-ack`，请求体为 `notification_id`、`checkpoint_version` 与可选的 `client_id`、`device_id`。这条路径不依赖协同连接在线。接入 `restPoster` 时请求经由数字人运行时的 REST 客户端发出，用户会话令牌遇到 401 会先用持久化令牌重新换取再重试；未接入时插件用当前令牌发送一次。
2. **WS 兜底。** REST 返回非 2xx 或抛出异常时，改发帧 `agent_loop.resume_notification_ack`，携带 `notification_id`、`checkpoint_id`、`checkpoint_version` 与可选的 `result`。
3. **送达确认。** 只有任一通道确认送达后，插件才在本地抑制该通知的重投。两个通道都失败时方法返回 false，平台下次重投仍会到达回调。

`result` 的取值：

- `accepted`：恢复后的流已收到首个事件，恢复真正开始。
- `already_running`：原执行仍在运行，无需再次恢复。
- `ignored_stale`、`ignored_expired`、`ignored_unsupported`：分别在版本陈旧、已过期、不支持时忽略。

后端不消费 `result`，它只在 WS 兜底帧中携带。数字人运行时已经实现了完整的恢复处理链路，见 [digital-worker.md](digital-worker.md)；执行控制的整体语义见 [execution-control.md](execution-control.md)。

### 通知中的任务终态对账

数字人运行时在收到 `intent=task_result` 的通知后，会用它对账本地任务状态。这一过程只读：

- `payload.task_id` 属于本进程执行过的任务时，发起一次 `GET /api/v1/agents/client/collaborations/{task_id}` 查询平台记录。按 `task_id + status` 去重，查询失败后对该任务冷却 60 秒。
- 平台终态与本地不一致时只记录告警并触发 `onError("task-result-reconcile", ...)`，不取消、不重放、不改写本地执行。
- `task_id` 属于本进程派发的待办时，以通知载荷为权威更新本地终态缓存，通过 `dispatchedTodoStatus` 观察，不调用平台接口。
- 其他未知 `task_id` 不产生任何平台调用。

## 边界与限制

- **插件不执行任务。** 它只负责连接、分发与回执。幂等、并发、取消、重启对账等能力需要自行实现，或使用数字人运行时。
- **通知能力是部分实现。** Java 端声明 `notification.v1`，接收投递并回执，但不实现提醒的推迟与忽略操作，也不消费多端已读同步。`notification.read_sync` 到达时记录日志（首次 INFO，之后 DEBUG），不静默丢弃。
- **不处理桌面端隧道事件。** `agent_loop.persistence_activate`、`agent_loop.persistence_active`、`agent_loop.event` 属于桌面端主进程与渲染层之间的协议，Java 端不声明也不处理，收到即忽略并记录日志。每种事件首次出现时记录一条包含角色与客户端标识的 INFO，之后为 DEBUG，日志不含事件载荷。
- **主体凭证只用于执行。** 使用叠加了 `tyac-` 主体凭证的数字人运行时时，可以建立协同连接、接收并执行任务、查询任务记录、回填挂起工具结果。派发待办、发送主体通知、读写通知策略不在主体凭证的 REST 白名单内，调用会在本地抛出 `IllegalStateException`，不发出任何请求。详见 [digital-worker.md](digital-worker.md)。
- **`stop()` 不可逆。** 需要重新连接时创建新的插件实例。
- **回执不保证送达。** 协同通道上的回执方法在连接断开时不会抛异常，只有 `sendResumeNotificationAck` 返回是否送达。需要可靠回报时使用 `PlatformTaskReporter`，它把未送达的报告保留到重连之后补传。
- **通知补投有页数上限。** 单次最多 20 页，超过后最新的未读通知需要再次拉取。
- **`SchedulePlugin` 是进程内定时器。** 进程重启后需要重新注册，它不与平台定时任务同步。

## 常见问题排查

| 现象 | 原因 | 处理 |
|------|------|------|
| 日志出现 `No task handler registered, ignoring task dispatch` | 收到任务派发时没有注册 `onTask` 或 `onTaskDispatch` | 在 `start()` 之前注册任务回调 |
| 日志出现 `Ignoring duplicate task dispatch` | 平台重复投递了同一版本的任务，属于正常的端侧去重 | 无需处理。若同一条任务需要再次执行，平台会以更高版本派发 |
| 日志出现 `Worker rejected ... dispatch` | `onTaskDispatch` 返回 false 或抛出异常 | 检查回调逻辑。未回执的任务会被平台再次投递 |
| 日志出现 `No schedule cancel handler registered, ignoring schedule_runs.recent` | 没有注册 `onScheduleCancel`，离线期间的定时任务取消没有被消费 | 注册 `onScheduleCancel`。取消请求保存在平台，下次重连会重新补投 |
| 日志出现 `Ignoring schedule_task.cancel without run_record_id` | 取消帧缺少取消锚点 | 检查平台版本是否与 SDK 匹配 |
| 日志出现 `Collaboration WS inbound silence exceeded 90000 ms` 后连接重建 | 90 秒内没有收到任何入站帧，判定为半开连接 | 属于自动恢复。若频繁出现，检查代理或负载均衡器的空闲超时设置 |
| `onConnectionError` 收到形如 `CheckFailedException (HTTP 401)` 的摘要 | 握手被拒绝，常见于令牌无效、人类账号自报了 `assistant` 或 `agentbot`、缺少主体凭证 | 摘要只包含异常类名和 HTTP 状态码，不含凭证。核对令牌与 `clientType` 配置 |
| `onKicked` 被调用且不再重连 | 平台主动断开，例如同一终端被新连接取代或凭证被重置 | 读取 reason。数字人运行时在 reason 含「凭证」时触发 `onError("credential", ...)`，更换凭证后重启进程 |
| 数字人启动报 `Collaboration connection was not ready before timeout` | 在连接超时前没有收到 `connection.ready` | 查看异常信息中的 `last connection error`，按上一条排查 |
| 通知处理函数没有被调用，但平台显示已投递 | 没有注册 `onNotification`，或该 `delivery_id` 之前已经投递过 | 注册回调。已确认的通知不会再次投递，可用 `agent.notifications().recent(...)` 查询 |
| 日志出现 `Notification replay stopped after 20 pages` | 未读通知超过单次补投上限 | 再次调用 `fetchRecentNotifications`，或通过 REST 的 `recent` 接口分页读取 |
| 调用 `fetchRecentNotifications` 抛 `limit must be within 1..100` | `limit` 超出范围 | 调整参数 |
| 调用 `clientType` 或 `activityTimeouts` 抛 `... must be configured before start` | 在 `start()` 之后修改连接参数 | 在 `start()` 之前设置 |
| 调用 `activityTimeouts` 抛 `Inbound silence timeout must be greater than heartbeat interval` | 入站静默超时小于或等于心跳间隔 | 保证静默超时大于心跳间隔，默认分别为 90 秒与 30 秒 |
| 调用 `sendTaskStatus` 抛 `Collaboration WS not connected; task.status undeliverable` | 连接尚未建立，状态回报无法送达 | 把该状态保留到重连后补发，数字人运行时已内置这一处理 |
| 恢复请求重复到达 `onResumeRequested` | 上一次处理没有调用 `sendResumeNotificationAck`，或两个回执通道都失败 | 检查回调是否在恢复流就绪后回执。方法返回 false 表示未送达，平台会重投 |
