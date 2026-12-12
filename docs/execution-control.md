# 执行控制、断线恢复与结果补传

本文讨论一次执行在「发出请求、收到完整回复」之外可能遇到的情况：执行到一半想停、连接断了不知道服务端还在不在跑、工具算完了结果却没送回去。它解决三类问题。

- **执行过程中的控制**：暂停、取消、中断、重试和重放。它们分别作用于哪一侧、调用后会话停在什么状态、失败时发生什么。
- **断线后的恢复**：连接断开不代表执行停止。SDK 需要先向平台查清原执行的真实状态，再决定是重接、从检查点续跑，还是确认已丢失后重新开始。
- **结果补传**：工具在本地执行，结果必须经 REST 回传给平台。回传失败时结果进入发件箱等待补传，补传只重放结果，不重新执行工具。

这三件事之所以难，根源在于同一点：**执行状态保存在服务端，而客户端看到的只是一条流**。连接正常时，流上的事件足以让客户端跟上执行进度。连接一断，客户端就失去了唯一的观察渠道，此时它无法区分「服务端仍在执行」和「服务端已经停止」，也无法确定断线前最后一个工具结果有没有送达。本文介绍的所有机制，都是围绕「先向平台核实，再决定动作；核实不了就不动」这一原则设计的。

## 何时阅读本文

- 需要在运行中暂停或取消一次执行，或者对失败的轮次重试。
- 服务端重启、网络抖动或本地进程重启后，希望从断点继续而不是重跑。
- 使用工具挂起，等待外部系统回填结果后恢复执行。
- 发现工具已经执行成功，但平台上的记录没有结果。

会话基础、多会话并行与流空闲看门狗在 [agent-and-session.md](agent-and-session.md)，工具权限与挂起声明的写法在 [hooks.md](hooks.md)，数字人任务侧的恢复链路在 [digital-worker.md](digital-worker.md)。本文不重复这些内容。

## 核心概念

**执行轮次（run）**。一次 `chat()`、`retry()` 或 `repeat()` 在服务端对应一个新的执行轮次，由 `run_id` 标识。恢复类操作不创建新轮次。

**检查点（checkpoint）**。服务端在执行过程中的安全点保存的状态快照，由 `checkpoint_id` 与版本号标识。暂停和工具挂起都会在检查点处冻结执行。恢复时从检查点继续，而不是从头重跑。

**会话状态（SessionState）**。客户端对当前执行的本地判断，取值见后文的状态机。它是客户端视角，可能与服务端的真实状态暂时不一致，恢复流程的目的就是消除这种不一致。

**恢复代次（recovery generation）**。每个会话维护一个单调递增的计数。每次发起新的执行或恢复都会使其递增，之前执行产生的迟到事件和迟到工具结果因代次不匹配而被丢弃。

**发件箱（Outbox）**。待补传结果的本地暂存区。工具结果先写入发件箱再发送，发送成功后删除，发送失败则按错误类型等待重试或转入死信。

## 上手：暂停后恢复

```java
TaiyiAgent agent = TaiyiAgent.builder()
        .baseUrl(baseUrl)
        .apiKey(apiKey)
        .flowId(flowId)
        .build();
AgentSession session = agent.newSession();
session.onStream(new StreamHook() {
    @Override
    public void onChunk(String sessionId, String chunk) {
        System.out.print(chunk);
    }
});

session.chat("请分步骤详细说明如何设计一个可靠的分布式任务调度器。");
// ...收到部分输出后调用 pause()，请求服务端在下一个安全点冻结执行
session.pause();

// 自动发现并恢复可续跑的检查点；如果原轮次仍在执行，改用 attach() 重接
session.resume();
if (!session.await(Duration.ofSeconds(120))) {
    throw new IllegalStateException("Resume did not finish in time");
}
agent.shutdown();
```

`pause()` 返回后不要假定会话已经是 `PAUSED`，要检查 `session.getState()`。服务端可能只确认「已受理」，真正的冻结发生在下一个检查点。完整示例见 `PauseResumeExample`。

## 操作参考：控制方法

`AgentSession` 上的控制方法按作用范围分为三类。

| 方法 | 作用范围 | 语义 |
|------|----------|------|
| `pause()` | 服务端 REST | 请求在检查点暂停当前轮次，返回 `AgentLoopControlResult` |
| `cancel()` | 服务端 REST 与本地 | 服务端取消当前轮次，随后关闭本地流资源 |
| `interrupt()` | 仅本地 | 中断本地执行，不调用服务端控制接口 |
| `attach()` | 服务端 | 重接仍在执行的原轮次，不创建新轮次 |
| `resume()` / `resume(checkpoint)` | 服务端 | 通过检查点恢复，不创建新轮次 |
| `retry()` | 新轮次 | 输入已持久化时发送续做提示，否则重发原输入 |
| `repeat()` | 新轮次 | 复用原始输入、参数覆盖、文件与请求类型 |

### pause()

```java
AgentLoopControlResult result = session.pause();   // throws Exception
```

调用后状态先变为 `PAUSING`，然后向服务端发送 `POST /api/v1/run/sessions/{sessionId}/pause`，请求体携带 `run_id`、`request_id` 与 `client_id`。返回结果中的 `status` 决定下一步。

| 服务端返回的 `status` | 会话状态 | 说明 |
|------------------------|----------|------|
| `paused` | 立即变为 `PAUSED` | 服务端已在检查点冻结 |
| `pause_requested` | 保持 `PAUSING` | 请求已受理，冻结将在下一个检查点落地。收到检查点事件或服务端关闭流后转为 `PAUSED` |

`PAUSING` 期间到达的工具调用不会执行，迟到的工具结果也不会回传。这是为了防止服务端已经决定冻结之后，本地还在继续产生副作用。

失败时，`pause()` 抛出异常，会话状态回退到调用前的状态。只有在服务端确认暂停之后，本地在途的工具才会被中止。未完成的工具调用由服务端在暂停检查点标记为取消。

只能在 `CONNECTING`、`STREAMING`、`TOOL_CALLING` 状态下调用，其他状态抛出 `IllegalStateException("Session cannot be paused: ...")`。

### cancel()

```java
AgentLoopControlResult result = session.cancel();   // throws Exception
```

与 `pause()` 不同，`cancel()` 先向本地在途的工具发出取消信号，再调用 `POST /api/v1/run/sessions/{sessionId}/cancel`。服务端确认后会话变为 `CANCELLED`，本地流资源关闭，`await()` 返回，`SessionHook.onInterrupt` 收到原因 `Cancelled by user`。

如果服务端调用抛出异常，会话状态保持不变，异常向上抛出。但本地工具此时已经收到取消信号，它们的迟到结果会被丢弃。遇到这种情况，可以再次调用 `cancel()`，或用 `attach()` 核实服务端状态。

冻结态 `PAUSED` 与 `WAITING` 也可以取消。`DONE`、`ERROR`、`CANCELLED` 与 `IDLE` 不能取消，抛出 `IllegalStateException("Session cannot be cancelled: ...")`。

### interrupt()

```java
session.interrupt();
```

只在本地生效，不通知服务端。会话变为 `INTERRUPTED`，本地流与在途工具被中止，`await()` 返回。服务端的轮次不受影响，可能仍在执行。它适用于调用方确定不再关心这次执行，之后可以通过 `attach()` 重接或 `retry()` 重试。

对 `DONE`、`ERROR`、`CANCELLED` 与冻结态调用 `interrupt()` 不改变会话状态，但本地工具仍会收到取消信号。

### attach()

```java
AgentSession.attach();
```

用 `execution_mode=attach` 重新订阅原轮次的事件流，不创建新轮次。适用于连接断开、但服务端的轮次仍在执行的情况。重接前，SDK 会先把发件箱中到期的客户端工具结果补传一遍。

只能在 `PAUSED`、`WAITING`、`DISCONNECTED`、`ERROR` 状态下调用，且会话必须已知 `run_id`，否则分别抛出 `IllegalStateException("Session cannot be recovered: ...")` 与 `IllegalStateException("No run is available to attach")`。

### resume() 与 resume(checkpoint)

```java
session.resume();                                   // 自动发现检查点

List<ResumableCheckpoint> checkpoints =
        agent.executionControl().listResumable(flowId, sessionId);
session.resume(checkpoints.get(0));                 // 恢复指定检查点
```

两者都通过检查点恢复，请求中携带 `checkpoint_id` 与 `checkpoint_version`，不创建新轮次。

`resume()` 不接收参数。它把会话置为 `RESUMING`，在后台调用 `GET /api/v1/run/checkpoints/resumable` 查询可续跑的检查点，选取与当前 `run_id` 或 `checkpoint_id` 匹配的一项。找不到匹配项时，会话进入 `ERROR`，`StreamHook.onError` 收到 `IllegalStateException("No resumable checkpoint found for run ...")`。

`resume(checkpoint)` 恢复指定的检查点。因为检查点自带完整的轮次身份，它也允许在 `IDLE` 状态的新会话上调用，用于进程重启后的恢复。传入的检查点必须与当前会话和轮次一致，否则抛出 `IllegalArgumentException`，取值为 `Checkpoint id and run id are required`、`Checkpoint belongs to another session` 或 `Checkpoint belongs to another run`。

两种 `resume` 都要求状态为 `PAUSED`、`WAITING`、`DISCONNECTED` 或 `ERROR`，`resume(checkpoint)` 另接受 `IDLE`。

恢复流打开后，60 秒内没有收到首个流事件，SDK 注入 `TimeoutException("Resume stream establishment timed out after 60s")`，按可恢复错误进入断线处理。收到首个事件即解除计时。

### retry() 与 repeat()

```java
session.retry();      // 新轮次
session.await();
session.repeat();     // 新轮次
session.await();
```

两者都创建新的 `run_id`，复用同一个 `session_id`。

`retry()` 的输入取决于上一轮是否已被服务端持久化。已持久化时，SDK 发送续做提示「请继续完成上面的任务」，让模型接着上一轮的上下文继续。未持久化时，重发上一轮的原始输入。是否持久化以流事件是否携带 `event_id` 为准。

`repeat()` 总是重发原始输入，并复用上一轮的参数覆盖、文件、请求类型、工具清单、MCP 服务器与技能包。如果会话处于冻结态，`repeat()` 会先调用 `cancel()` 取消被冻结的轮次。

两者都只能在 `DONE`、`ERROR`、`CANCELLED`、`DISCONNECTED` 状态下调用，`repeat()` 另接受冻结态。其他状态抛出 `IllegalStateException("Session cannot start a new run: ...")`。会话没有上一轮输入时抛出 `IllegalStateException("No previous input is available")`。

完整示例见 `RetryRepeatExample`。

### 可恢复检查点

```java
List<ResumableCheckpoint> checkpoints =
        agent.executionControl().listResumable(flowId, sessionId);   // throws Exception
```

`listResumable` 调用 `GET /api/v1/run/checkpoints/resumable`。等待外部结果的检查点不在这个列表中，查询它们要用 `agent.suspendedToolCalls().listWaiting()`。

`ResumableCheckpoint` 的字段：

| 字段 | 含义 |
|------|------|
| `id` / `version` | 检查点标识与版本，恢复时一并提交 |
| `runId` / `sessionId` / `flowId` | 所属轮次、会话与 Flow |
| `originClientId` / `originDeviceId` | 创建检查点的客户端 |
| `status` | `ready`、`paused`、`waiting` 等 |
| `pauseReason` | `user`、`tool_suspend`、`network` 等 |
| `requiresUserResume` | 为 true 时必须由用户显式恢复，自动恢复不会续跑 |
| `waitingCallIds` / `pendingCallIds` / `uncertainCallIds` | 等待外部结果、尚未回报、结果不确定的工具调用 |
| `lastSubmissionId` / `lastSubmissionHash` | 最近一次批量提交的标识与内容哈希，用于幂等 |
| `resumeStage` / `updatedAt` / `expiresAt` | 恢复阶段与时间信息 |

`hasUncertainSideEffects()` 在 `pendingCallIds` 或 `uncertainCallIds` 非空时返回 true。

### 暂停和取消对在途工具的影响

- 工具执行结束后，SDK 再次检查恢复代次、取消标记与会话状态。代次已变、已请求取消，或会话处于 `PAUSING`、`PAUSED`、`CANCELLED`、`INTERRUPTED` 时，结果被丢弃，既不回传平台也不写入发件箱。
- `WAITING` 是例外。工具挂起冻结时其余在途工具仍然有效，新到和迟到的工具事件照常执行并回传。
- `resume()`、`attach()`、自动恢复和重新启动都会重置取消标记，恢复后的工具调用不受上一轮取消的影响。

## 断线恢复

### 触发条件

以下情况会使会话进入 `DISCONNECTED`。

- 流在服务端正常关闭之前断开，且关闭原因不属于不可恢复错误。
- 流出错，且错误不属于不可恢复错误。
- 流空闲看门狗超时，见 [agent-and-session.md](agent-and-session.md)。
- 重接一个已冻结的轮次时，服务端的运行快照显示轮次停在可续跑的检查点上。此时流会正常关闭，但执行并未结束，所以会话落到 `DISCONNECTED` 而不是 `DONE`。
- 服务端因优雅停机主动冻结执行。

不可恢复的错误不进入 `DISCONNECTED`，而是直接进入 `ERROR`。它们包括：关闭原因以 `Authentication failed`、`Permission, quota`、`Flow not found`、`Invalid WebSocket`、`First frame timeout` 开头；REST 返回 400、401、402、403、404、422；许可证过期。

### 两种恢复策略

```java
TaiyiAgent.builder()
        .recoveryPolicy(RecoveryPolicy.AUTO)                              // 默认 MANUAL
        .recoveryBackoff(Duration.ofSeconds(2), Duration.ofSeconds(60))   // 默认值，要求 0 < min <= max
        .recoveryMaxAttempts(8)                                           // 默认值，要求 > 0
        .autoRestartOnExecutionLoss(true)                                 // 默认值
        .build();
```

| 策略 | 进入 `DISCONNECTED` 后 | 适用场景 |
|------|------------------------|----------|
| `MANUAL`（默认） | `await()` 返回，等待调用者决定 `attach()`、`resume()` 或 `retry()` | 调用方需要审查断线原因，或断线后要改变执行计划 |
| `AUTO` | 后台按退避策略对账并自动选择恢复动作，尝试次数耗尽后进入 `ERROR` | 长时间运行、无人值守的服务，希望尽量不中断 |

数字人的默认策略是 `AUTO`，与 `TaiyiAgent` 的默认值不同，见 [digital-worker.md](digital-worker.md)。

`AUTO` 策略要求该会话没有未持久化的结果上报失败。如果某个工具结果既没能写入发件箱，也没能直接送达平台，SDK 会把该会话标记为不安全，断线后直接进入 `ERROR`，错误为 `IllegalStateException("Automatic recovery is unsafe after an unpersisted tool result report failure")`。原因见结果补传一节。

### 恢复决策

`AUTO` 策略下，每次尝试先做只读探测，再根据探测结果决策。探测包括三项：刷新流协议、查询可续跑检查点、查询会话的执行状态。

```mermaid
flowchart TD
    A[会话进入 DISCONNECTED] --> B{策略}
    B -- MANUAL --> M[await 返回<br/>由调用方选择 attach / resume / retry]
    B -- AUTO --> C[退避等待后探测<br/>检查点列表与会话执行状态]

    C --> D{探测是否出错}
    D -- 是，且不可恢复 --> E[进入 ERROR]
    D -- 是，可恢复 --> C
    D -- 否 --> F{存在可用检查点<br/>status 为 ready / paused / waiting}

    F -- 是，requiresUserResume --> G[进入 PAUSED<br/>等待用户显式恢复]
    F -- 是，waiting 或含等待/不确定调用 --> H[进入 WAITING<br/>不续跑，等平台唤醒]
    F -- 是，ready --> I[获取检查点租约<br/>RESUMING 续跑]

    F -- 否 --> J{原轮次是否仍在执行}
    J -- 是 --> K[RESUMING<br/>attach 重接原轮次]
    J -- 否 --> L{服务端轮次状态}

    L -- 已完成 --> N[进入 DONE]
    L -- 已取消 --> O[进入 CANCELLED]
    L -- 失败、过期、会话不存在<br/>或检查点已过期 --> P{允许自动重启<br/>且无不确定副作用}
    P -- 是 --> Q[RESTARTING<br/>复用 session_id，换新 run_id 重新开始]
    P -- 否且已关闭自动重启 --> R[进入 ERROR<br/>Server execution is no longer recoverable]
    P -- 否，仍有不确定副作用 --> S[本轮不动作，下一轮再探测]
    S --> C
    K --> T{尝试次数是否耗尽}
    I --> T
    T -- 是 --> U[进入 ERROR<br/>Recovery attempts exhausted]
```

决策的优先级从高到低如下。

1. **检查点恢复**。存在状态为 `ready`、`paused` 或 `waiting` 的检查点时，以检查点为准。需要用户恢复的检查点把会话置为 `PAUSED`；仍在等待外部结果的检查点把会话置为 `WAITING`，不续跑；就绪的检查点直接续跑。
2. **重接**。没有可用检查点，但会话的 `executing_run_id` 等于本地已知的 `run_id`，且轮次仍在执行，此时重接原轮次。
3. **终态对账**。服务端轮次已完成则置为 `DONE`，已取消则置为 `CANCELLED`。
4. **重新开始**。只有确认原执行已丢失时才可能走到这一步，见下一小节。

### 何时允许重新开始

自动重启需要同时满足以下条件，缺一不可。

- 已开启 `autoRestartOnExecutionLoss`。
- 原执行确认丢失：会话在服务端不存在，轮次状态为 `failed`、`error`、`expired`、`producer_lost` 之一，或检查点状态为 `expired`。
- 本轮执行中从未观察到工具调用。只要执行过工具，就可能已经产生副作用，SDK 不会自动重跑。
- 检查点没有等待中、待处理或结果不确定的工具调用。
- 该会话没有被标记为自动恢复不安全。

重新开始时优先复用 `session_id` 并换新的 `run_id`。只有会话在服务端已经不存在时才创建新的会话。重新开始使用上一轮的原始输入，会话状态为 `RESTARTING`。

### 哪些情况禁止重发

以下情况 SDK 不会自动重新执行，而是保持现状、等待人工处理或外部唤醒。

- **本轮执行过工具**。SDK 无法判断工具的副作用是否已经发生，重跑可能造成重复操作。
- **检查点带有待处理或结果不确定的调用**。平台记录这些调用的结果未知，重发会放大副作用。
- **检查点在等待外部结果**。此时应等待外部回填，由平台通知恢复，不能续跑，也不能重放挂起声明。
- **工具结果上报未能持久化**。平台可能缺少某个工具的结果，此时续跑会让模型基于不完整的信息继续。
- **服务端轮次状态未知或平台不可达**。探测失败只消耗一次尝试，不触发重发。

### 退避与重试

每次尝试之间的等待时间按指数增长：第 n 次的基数是 `min × 2^(n-1)`，上限为 `max`，实际等待在基数的一半到基数之间随机取值。默认最小 2 秒、最大 60 秒、最多 8 次尝试。

服务端在冻结事件或 HTTP 503 的 `server_draining` 响应中可能附带 `retry_after` 秒数。SDK 把它作为等待时间的下限使用，不会因此缩短自己的退避，也不会改变尝试次数。

### 检查点租约

同一检查点在同一进程内只能被一次恢复持有。`ResumeLeaseRegistry` 以 `sessionId/checkpointId` 为键做互斥，默认租期 5 分钟。

- 自动恢复、`resume(checkpoint)` 和 `resume()` 三条恢复路径都受租约保护。
- 租约在恢复开始时获取，在整个恢复执行期间持有，在每次收到流事件时续期。会话进入终态、冻结态或 `DISCONNECTED` 时释放。
- 租约被其他恢复持有时，恢复抛出 `IllegalStateException("Resume lease is already held for checkpoint ...")`。
- 只有持有者可以释放租约，过期的租约可以被接管。

租约只在进程内有效。数字人以单实例容器运行，因此进程内互斥足够，见 [single-instance-container.md](single-instance-container.md)。

## 工具挂起与外部回填

工具通过 `ToolResult.suspend(...)` 声明挂起，写法见 [hooks.md](hooks.md)。本节说明挂起之后的机制：平台如何冻结执行，外部结果如何回填，执行如何恢复。

### 冻结

平台收到挂起声明后，创建一个原因为 `tool_suspend` 的检查点，状态为 `waiting`，本轮执行在此冻结。会话进入 `WAITING`。

`WAITING` 与用户暂停的 `PAUSED` 都属于冻结态，`await()` 返回，流关闭，但两者有重要区别。

| 对比项 | `PAUSED`（用户暂停） | `WAITING`（工具挂起） |
|--------|----------------------|------------------------|
| 冻结原因 | 用户调用 `pause()` 或远端发起的暂停 | 工具返回挂起声明 |
| 其他在途工具 | 被取消，迟到结果丢弃 | 继续执行，迟到结果正常回传 |
| 本地工具取消信号 | 触发 | 不触发 |
| 唤醒方式 | 用户调用 `resume()` | 外部结果回填后，平台通知恢复 |
| 是否出现在 `listResumable` | 出现 | 不出现，用 `suspendedToolCalls().listWaiting()` 查询 |

`await()` 在 `WAITING` 下返回后，调用 `chat()` 会被拒绝，因为这一轮执行还没有结束。

### 时序

```mermaid
sequenceDiagram
    participant S as AgentSession
    participant P as 平台
    participant E as 外部系统或审批人

    S->>P: 执行流
    P->>S: 工具调用事件
    Note over S: 本地工具受理后返回 ToolResult.suspend
    S->>P: REST 回传挂起声明
    P-->>S: checkpoint-created（pause_reason=tool_suspend, status=waiting）
    Note over S: 会话进入 WAITING<br/>流关闭，await 返回
    E->>P: 回填结果（三种通道之一）
    Note over P: 全部挂起调用收齐<br/>检查点变为 ready
    alt TaiyiAgent 形态
        E-->>S: 回填响应 ready=true
        S->>S: session.resume()
    else DigitalWorker 形态
        P->>S: 协同连接下发 agent_loop.resume_requested
        S->>S: session.resume(checkpoint)
    end
    S->>P: 恢复流（checkpoint_id 与版本）
    P->>S: 继续执行的事件
    Note over S: 会话离开 WAITING，执行到终态
```

### 回填通道

| 回填方 | 调用方式 | 端点 | 鉴权 |
|--------|----------|------|------|
| 用户或审批人直接回填 | `agent.suspendedToolCalls().submitResults(sessionId, request)` | `POST /api/v1/run/sessions/{sid}/tool-results` | 用户 Bearer |
| 多人会签投票 | `agent.suspendedToolCalls().castDecision(runId, callId, decision, comment, result)` | `POST /api/v1/run/tool-calls/{run}/{call}/decisions` | 用户 Bearer |
| 外部系统 | `agent.externalToolResults().submitWithResultToken(request, token)` 或 `submitAsServiceAccount(request)` | `POST /api/v1/external/agent-loop/tool-results` | `X-Taiyi-Result-Token` 头，或服务账号 Bearer 加网关注入的 `x-app-id` |

外部系统回填的示例：

```java
// 按 correlation_id 定位挂起的调用；submission_id 是幂等键，重试时必须复用同一个值
SubmitRequest request = new SubmitRequest("release-approval-001",
        List.of(SubmitItem.byCorrelationId(correlationId, true, finalResult, null)));
SubmitResult submitted = agent.externalToolResults().submitWithResultToken(request, resultToken);

if (submitted.ready()) {
    session.resume();   // TaiyiAgent 形态：检查点就绪后由调用方恢复
                        // DigitalWorker 形态由平台的恢复通知唤醒，无需手动调用
}
```

`SubmitRequest` 的构造函数是 `SubmitRequest(submissionId, runId, correlationId, items)`，`runId` 与请求级 `correlationId` 可为空。`SubmitItem` 可以按调用标识或关联标识定位，并提供 `success(callId, runId, result)` 与 `failure(callId, runId, error)` 两个快捷方法。`submission_id` 最长 64 个字符。

`SubmitResult` 携带 `checkpointId`、`runId`、`sessionId`、`status`、`changed`、`ready`、`waitingCallIds` 与 `uncertainCallIds`。`ready` 为 true 表示本轮所有挂起与不确定的调用都已落定，平台会驱动恢复。

回填的约束：

- **幂等**。同一个 `submission_id` 提交相同内容时，服务端返回 `changed=false`。同一个标识提交不同内容会被拒绝，返回 409 与错误码 `agent_loop_submit_rejected`。SDK 不会为重试自动生成新的标识。
- **会签**。`ApprovalRule.any()` 是默认规则，任一审批人通过即为终局。另有 `all(rejectMin)` 与 `quorum(min, rejectMin)`。规则不是 `any` 时不能直接回填结果，只能通过投票决定，否则返回 `approval_vote_required`。驳回必须填写 `comment`，最长 2000 个字符。
- **截止时间**。挂起声明的 `deadline` 到期后，服务端自动按失败回填，客户端不需要自己实现超时。
- **安全**。结果令牌是每次挂起一次性使用的密钥，按调用传入，不写入日志、异常与工作区。`externalToolResults()` 的请求发往服务通道地址 `serviceBaseUrl`，凭证来自 `Builder.externalCredential`，未配置时回落到 agent 自身的凭证。未配置凭证时抛出 `IllegalStateException("Gateway JWT credential is not configured")` 或 `IllegalStateException("Service-account credential is not configured")`。配置方式见 [agent-and-session.md](agent-and-session.md)。
- **错误判别**。回填失败抛出 `SuspendedToolCallException(code, httpStatus)`，携带服务端的机器码，例如 `tool_call_not_found`、`result_token_invalid`、`tool_call_forbidden`、`approval_vote_required`、`approval_already_voted`。服务端返回的消息文本被丢弃，以防止敏感值被回显。没有结构化错误码时 `getCode()` 为 null，此时按 HTTP 状态判断。

### 查询挂起的调用

```java
List<SuspendedToolCall> waiting = agent.suspendedToolCalls().listWaiting();
```

`listWaiting()` 调用 `GET /api/v1/run/tool-calls/waiting`，返回当前用户可以处理的挂起调用。也可以用 `listWaiting(limit, offset)` 分页，`limit` 的范围是 1 到 200，默认 50。

`SuspendedToolCall` 记录包含 `runId`、`callId`、`sessionId`、`flowId`、`toolName`、`status`、`correlationId`、`result`、`response`、`suspendedAt`、`deadline`，以及四个供展示用的可空字段。

| 字段 | 含义 |
|------|------|
| `sessionTitle()` | 会话标题 |
| `requesterUserId()` | 发起人标识 |
| `requesterName()` | 发起人显示名 |
| `requesterKind()` | 发起账号的默认主体类型，人类账号为 `desktop`，服务账号为 `agentbot` |

`requesterKind` 是普通字符串，不做枚举约束，调用方需要容忍新的取值。旧版服务端不返回这四个字段，此时它们的值都是 null。

### 恢复后的行为

检查点就绪后，恢复请求只携带检查点标识，不携带挂起调用的结果。这些结果已经通过回填通道送达平台。恢复后的流继续输出模型的事件，会话从 `RESUMING` 回到 `STREAMING`。

挂起声明本身如果回传失败进入发件箱，只做对账不重发。平台记录为 `waiting`、`uncertain` 或终态，都说明声明已被受理。挂起声明也不会进入恢复请求的 `tool_results`。

数字人重启后，可以用 `session.attachWaiting(runId, waitingCallIds)` 采纳一个平台已确认的冻结轮次。它只在 `IDLE` 状态的新会话上有效，不建立流、不重放任何内容，会话直接进入 `WAITING` 等待平台的恢复通知。详见 [digital-worker.md](digital-worker.md)。

### 平台驱动的恢复

除了本地恢复策略，平台还可以通过协同连接下发 `agent_loop.resume_requested` 通知，用于跨实例或进程重启后的恢复。它适用于开启了协同连接的场景。

- `CollaborationPlugin.onResumeRequested(Consumer<ResumeRequest>)` 接收请求。`ResumeRequest` 的 `notificationId`、`checkpointId`、`checkpointVersion` 必填，另有 `sessionId`、`runId`、`flowId`、`resumeStage`、`reason`、`expiresAt` 与原始 `payload`。
- 处理方负责实际恢复，并调用 `sendResumeNotificationAck(notificationId, checkpointId, checkpointVersion, result)` 回执。平台在收到回执之前会持续重投。
- 回执结果：`accepted` 表示恢复流已收到首个事件；`already_running` 表示原执行仍在运行；`ignored_stale`、`ignored_expired`、`ignored_unsupported`、`ignored_stopped` 表示通知因版本陈旧、已过期、不支持或已停止而被忽略。
- 插件自身会处理两种情况：通知已过期时回执 `ignored_expired`，版本低于已知版本时回执 `ignored_stale`。没有注册处理方时回执 `ignored_unsupported`。

数字人已经内置这条链路，回执优先走 REST，失败时回落到协同连接的帧。细节见 [digital-worker.md](digital-worker.md) 与 [collaboration.md](collaboration.md)。

## 结果补传发件箱

### 为什么工具结果走 REST

对话流的首帧发送之后，服务端不再读取连接上的后续消息。因此工具结果不能沿流回传，只能通过 REST 接口 `POST /api/v1/agents/client/call/result` 提交。协议细节见 [protocol.md](protocol.md)。

这带来一个风险：网络中断时，工具在本地已经执行完成，结果却没有送达平台。如果直接丢弃，模型会因为缺少结果而无法继续；如果重新执行工具，又可能重复副作用。发件箱解决的就是这个问题，它保存已经产生的结果，之后只补传结果。

### 两种实现

| 实现 | 持久性 | 用途 |
|------|--------|------|
| `InMemoryReportOutbox` | 进程内存，`TaiyiAgent` 的默认实现 | 进程退出后，未确认的记录会丢失 |
| `FileReportOutbox(stateDir)` | 磁盘 | 重启后可以补传。每条记录一个 JSON 文件，写入时原子替换，文件权限为 0600 |

`FileReportOutbox` 的数据保存在 `stateDir` 下的 `report-outbox` 目录。启动时读取该目录，损坏、超出限额或身份不匹配的文件被移入 `quarantine` 子目录，不参与补传。数字人在配置了 `state-dir` 时使用这个实现，配置方式见 [deployment.md](deployment.md)。

### 记录与限额

发件箱保存两类记录。

- `CLIENT_TOOL_RESULT`：单个工具调用的最终结果。
- `CHECKPOINT_TOOL_RESULTS`：恢复请求首帧中批量提交的工具结果。

两类记录都只包含最终结果，不包含执行计划。默认限额由 `ReportOutbox.Limits.DEFAULT` 定义。

| 限额 | 默认值 |
|------|--------|
| `maxEntries` | 1000 条 |
| `maxEntryBytes` | 1 MiB |
| `maxTotalBytes` | 16 MiB |
| `maxRetries` | 32 次，耗尽后转入死信 |

自定义限额用 `ReportOutbox.Limits.of(maxEntries, maxEntryBytes, maxTotalBytes, maxRetries)`，四项都必须为正数，且单项限额不能超过总限额。数字人通过 `DigitalWorker.Builder.outboxLimits(...)` 设置。

### 写入与发送

每条记录有 `PENDING`、`REPORTING`、`DEAD_LETTER` 三种状态。

1. 工具执行完成后，SDK 先把结果写入发件箱，状态为 `PENDING`。写入成功才尝试发送。
2. 发送前状态改为 `REPORTING`。发送成功后记录被删除。
3. 发送失败时按错误类型处理，见下一小节。

写入时的冲突处理：同一个调用标识重复写入相同内容，返回已有记录，结果不变。写入不同的内容，旧记录被转为死信，原因是 `result-conflict`，并抛出 `ReportConflictException("Conflicting final result for outbox entry ...")`。

如果写入发件箱本身失败，例如磁盘已满，SDK 仍然直接发送一次结果。这次发送也失败时，该会话被标记为自动恢复不安全，并产生一条严重告警。

### 失败分类

| 服务端响应 | 处理 | 原因 |
|------------|------|------|
| 400，错误码为 `tool_call_paused` 或 `tool_call_cancelled` | 删除记录，视为已终结 | 轮次已被暂停冻结或取消，服务端不会再接受这个结果 |
| 401、403、408、429、5xx | 退避重试，次数耗尽后转入死信 | 临时性错误 |
| 网络错误、超时 | 退避重试，次数耗尽后转入死信 | 临时性错误 |
| 其余 4xx | 直接转入死信 | 确定性拒绝，重试没有意义 |

重试间隔从 500 毫秒开始，每次翻倍，上限 5 分钟。记录中保存的错误信息只有状态码或错误类别，例如 `http-503`、`timeout`、`network-error`，不包含响应正文。

检查点批量提交使用相同的分类：`tool_call_paused` 与 `tool_call_cancelled` 之外的确定性拒绝转入死信，临时性错误重试。

### ToolResultReporter

```java
ToolResultReporter reporter = new ToolResultReporter(restClient);   // 独立实例：进程内发件箱，3 次重试，500 毫秒初始间隔
reporter.report(toolCall, toolResult);        // 重试预算用尽后抛出 ToolResultReportException
reporter.reportPersisted(toolCall, toolResult);   // 返回 ClientToolResultAdapter.Result，区分已送达、待补传与死信
reporter.flush();                             // 补传到期的记录
reporter.reconcileDeadLetters();              // 对账死信记录
```

会话内部使用的上报器由 `ToolResultReporter(restClient, toolRuntime)` 构造，它与 `ToolRuntime` 共享同一个发件箱。`report()` 是兼容旧接口的写法，它在补传未完成时抛出异常。`reportPersisted()` 返回 `Result`，其中的 `outcome()` 取值为 `REPORTED`、`PENDING` 或 `DEAD_LETTER`，调用方可以据此区分「已送达」与「稍后补传」。

与补传相关的入口还有三个。

- `agent.flushResumeReports()`：重放当前 Flow 中持久化的检查点首帧提交，不执行任何工具。它只为没有活动会话的记录创建会话。死信记录在重放前先对账。
- `ToolRuntime.flushClientResults(restClient)`：补传到期的客户端工具结果，随后对账死信记录。
- 数字人在协同连接就绪后，先补传发件箱与状态未知的回报，再触发重连恢复轮。

### 对账

补传和死信处理之前，SDK 会查询平台上的工具调用记录，以平台记录为准判断结果是否已经送达。

```java
ToolCallRecordClient records = agent.toolCallRecords();
ToolCallRecordClient.Page page = records.list(flowId, sessionId, messageId,
        ToolCallRecordClient.Query.defaults().withRunId(runId).withViaClient(true));
Map<String, ToolCallRecordClient.Record> byCallId =
        records.byCallId(flowId, sessionId, messageId, runId, true);
```

查询端点是 `GET /api/v1/agents/flows/{flow}/sessions/{session}/messages/{message}/tool-calls`。`Query.defaults()` 的 `offset` 为 0，`limit` 为 100，`limit` 的范围是 1 到 1000。`byCallId` 自动翻页并按 `call_id` 建立索引。

`Record` 的状态判断方法：

| 方法 | 对应的服务端状态 | 含义 |
|------|------------------|------|
| `resultReceived()` | `success`、`error` | 平台已收到最终结果 |
| `frozenPaused()` | `client_paused` | 用户暂停冻结 |
| `cancelled()` | `cancelled` | 轮次已取消 |
| `frozenOffline()` | `client_offline` | 离线冻结，迟到的真实结果仍可以补记 |
| `suspendAccepted()` | `waiting`、`uncertain`，或已有终态 | 挂起声明已被受理 |

`PlatformResultReconciler` 根据这些记录，把发件箱中的条目归为三种裁决。

| 裁决 | 条件 | 处理 |
|------|------|------|
| `RECEIVED` | 所有调用在平台上都有 `success` 或 `error` 记录 | 删除本地条目，不重放 |
| `DISCARD_PAUSED` | 所有调用都已收到、暂停冻结或已取消 | 丢弃条目，不重放 |
| `UNKNOWN` | 记录缺失、状态不是终态，或查询失败 | 保留条目，等待人工对账 |

对账遵循两条规则。

- **只分类，不重放**。平台状态未知的条目一律保留，不重新发送。
- **多一层兜底查询**。按消息查不到记录时，改用 `GET /api/v1/run/tool-calls/{run}/{call}` 按轮次和调用查询。轮次取消后，服务端可能把在途记录的 `message_id` 改绑到保留下来的消息上，原来的 `message_id` 就查不到了。兜底查询只在状态为 `success`、`error`、`client_paused`、`cancelled`、`waiting`、`uncertain` 时采用，其余状态仍视为未知。

死信中的客户端结果由 `ToolResultReporter.reconcileDeadLetters()` 按上述口径清理，返回清理的条数。死信中的检查点批量提交在 `flushResumeReports()` 时逐条对账。`reconcileDeadLetters()` 对挂起声明单独处理：`suspendAccepted()` 为 true 时关闭死信，否则保留。

冲突与损坏通过告警通知。数字人侧的告警是 `WorkerHook.onError("report-outbox", ...)`，其中的 `IllegalStateException` 消息以 `Unconfirmed` 开头，列出会话、轮次、调用与检查点。`TaiyiAgent` 侧记录错误日志 `SEVERE tool result report failure`。

## 会话状态机

```mermaid
stateDiagram-v2
    [*] --> IDLE: newSession()
    IDLE --> CONNECTING: chat()、retry()、repeat()
    DONE --> CONNECTING: chat()、retry()、repeat()
    CANCELLED --> CONNECTING: chat()、retry()、repeat()
    INTERRUPTED --> CONNECTING: retry()、repeat()
    ERROR --> CONNECTING: chat()、retry()、repeat()
    CONNECTING --> STREAMING: 流建立成功
    STREAMING --> TOOL_CALLING: 收到工具调用事件
    TOOL_CALLING --> STREAMING: 工具执行完毕并回传结果
    STREAMING --> PAUSING: pause()
    TOOL_CALLING --> PAUSING: pause()
    CONNECTING --> PAUSING: pause()
    PAUSING --> PAUSED: 服务端确认在检查点暂停
    STREAMING --> PAUSED: 收到暂停检查点事件
    TOOL_CALLING --> PAUSED: 收到暂停检查点事件
    STREAMING --> WAITING: 收到工具挂起检查点事件
    TOOL_CALLING --> WAITING: 收到工具挂起检查点事件
    IDLE --> WAITING: attachWaiting()
    PAUSED --> RESUMING: resume()、resume(checkpoint)、attach()
    WAITING --> RESUMING: resume()、resume(checkpoint)、attach()
    IDLE --> RESUMING: resume(checkpoint)
    ERROR --> RESUMING: resume()、resume(checkpoint)、attach()
    DISCONNECTED --> RESUMING: attach()、resume() 或自动恢复
    DISCONNECTED --> RESTARTING: 自动恢复确认执行丢失后重新开始
    RESTARTING --> STREAMING: 新执行流建立成功
    RESUMING --> STREAMING: 恢复流建立成功
    CONNECTING --> DISCONNECTED: 建流失败且可恢复
    STREAMING --> DISCONNECTED: 连接中断且可恢复
    TOOL_CALLING --> DISCONNECTED: 连接中断且可恢复
    RESUMING --> DISCONNECTED: 连接中断且可恢复
    RESTARTING --> DISCONNECTED: 连接中断且可恢复
    DISCONNECTED --> DONE: 对账确认服务端已完成
    DISCONNECTED --> PAUSED: 对账发现需要用户恢复的检查点
    DISCONNECTED --> WAITING: 对账发现等待外部结果的检查点
    DISCONNECTED --> CANCELLED: 对账确认服务端已取消
    STREAMING --> DONE: 服务端正常关闭流
    TOOL_CALLING --> DONE: 服务端正常关闭流，工具已执行完毕
    RESUMING --> DONE: 服务端正常关闭流
    RESTARTING --> DONE: 服务端正常关闭流
    CONNECTING --> ERROR: 不可恢复的错误
    STREAMING --> ERROR: 不可恢复的错误
    RESUMING --> ERROR: 不可恢复的错误
    RESTARTING --> ERROR: 不可恢复的错误
    DISCONNECTED --> ERROR: 恢复失败或尝试次数耗尽
    DISCONNECTED --> INTERRUPTED: interrupt()
    STREAMING --> INTERRUPTED: interrupt()
    CONNECTING --> CANCELLED: cancel()，服务端确认
    STREAMING --> CANCELLED: cancel()，服务端确认
    PAUSED --> CANCELLED: cancel()，服务端确认
    WAITING --> CANCELLED: cancel()，服务端确认
    DISCONNECTED --> CANCELLED: cancel()，服务端确认
    DONE --> [*]
    CANCELLED --> [*]
    INTERRUPTED --> [*]
    ERROR --> [*]
```

图中省略了部分 `cancel()` 与 `interrupt()` 的转移：除 `IDLE`、`DONE`、`ERROR`、`CANCELLED` 之外的状态都可以经 `cancel()` 进入 `CANCELLED`，前提是服务端确认取消；除 `IDLE` 和四个终态之外的状态都可以经 `interrupt()` 进入 `INTERRUPTED`，对冻结态调用 `interrupt()` 不改变状态。

### 各状态下的可用操作

| 状态 | 进入方式 | 可调用的方法 | 会被拒绝的方法 |
|------|----------|--------------|----------------|
| `IDLE` | `newSession()` 之后 | `chat()`、`resume(checkpoint)`、`attachWaiting()` | `pause()`、`cancel()`、`attach()`、`resume()`、`retry()`、`repeat()` |
| `CONNECTING` | 新执行已受理，正在建流 | `pause()`、`cancel()`、`interrupt()` | `chat()`、恢复类操作、`retry()`、`repeat()` |
| `STREAMING` | 流已建立，正在接收事件 | `pause()`、`cancel()`、`interrupt()` | 同上 |
| `TOOL_CALLING` | 工具正在本地执行 | 同 `STREAMING` | 同上 |
| `PAUSING` | `pause()` 已受理，等待检查点落地 | `cancel()`、`interrupt()` | `chat()`、再次 `pause()`、恢复类操作 |
| `PAUSED` | 服务端在检查点确认暂停 | `resume()`、`resume(checkpoint)`、`attach()`、`cancel()`、`repeat()` | `chat()`、`retry()`、`pause()` |
| `WAITING` | 工具挂起，等待外部回填 | 同 `PAUSED` | 同 `PAUSED` |
| `RESUMING` | 正在建立恢复流 | `cancel()`、`interrupt()` | `chat()`、`pause()` |
| `RESTARTING` | 确认执行丢失后正在重新开始 | `cancel()`、`interrupt()` | `chat()`、`pause()` |
| `DISCONNECTED` | 连接中断，服务端状态待核实 | `attach()`、`resume()`、`resume(checkpoint)`、`cancel()`、`retry()`、`repeat()`、`interrupt()` | `chat()`、`pause()` |
| `DONE` | 服务端正常结束，或对账确认完成 | `chat()`、`retry()`、`repeat()` | 其他方法 |
| `CANCELLED` | 服务端确认取消 | `chat()`、`retry()`、`repeat()` | 其他方法 |
| `INTERRUPTED` | 本地中断 | `chat()`、`retry()`、`repeat()` | `pause()`、`cancel()`、恢复类操作 |
| `ERROR` | 不可恢复的错误，或恢复失败 | `chat()`、`retry()`、`repeat()`、`attach()`、`resume()`、`resume(checkpoint)` | `pause()`、`cancel()` |

对 `INTERRUPTED` 的说明：`chat()` 允许，是因为状态检查只拒绝 `IDLE`、`DONE`、`CANCELLED` 之外的活动状态。

`await()` 在以下状态返回：`DONE`、`CANCELLED`、`INTERRUPTED`、`ERROR`，冻结态 `PAUSED` 与 `WAITING`，以及 `MANUAL` 策略下的 `DISCONNECTED`。它返回不代表执行完成，返回后应检查 `getState()`。

`isActive()` 在 `CONNECTING`、`STREAMING`、`TOOL_CALLING`、`PAUSING`、`RESUMING`、`DISCONNECTED`、`RESTARTING` 下返回 true。冻结态与 `RESTARTING` 不在其中。

## 并发配额与配额回退

### 会话并发配额

配额限制的是同时处于执行中的会话数。

- **配额来源**。`TaiyiAgent.Builder.maxSessionConcurrency(int)` 显式配置优先，值须大于等于 0。未配置时跟随服务端 `/config` 的 `client_max_session_concurrency`，其缺省值为 3。`/config` 拉取失败时使用 `fallbackSessionConcurrency(int)`，缺省值 -1 表示不限，值须大于等于 -1。生产环境建议显式配置为 3。`agent.getMaxSessionConcurrency()` 返回生效的值。
- **计数范围**。只有 `chat()` 发起新执行时计数。状态为 `CONNECTING`、`STREAMING`、`TOOL_CALLING`、`PAUSING`、`PAUSED`、`WAITING`、`RESUMING`、`RESTARTING` 的会话算执行中，`DISCONNECTED` 不算。
- **超限行为**。达到上限时 `chat()` 抛出 `IllegalStateException("Maximum concurrent executing sessions reached: N")`。配置为 0 时阻止一切新对话。`resume()`、`attach()`、`retry()`、`repeat()` 与自动恢复不受配额限制。
- **同工作区占用**。同一个 agent 的多个会话共享工作区并行执行时，SDK 记录一条警告日志 `Workspace ... is concurrently used by ...`，提示文件可能互相覆盖，不阻断执行。自动续跑与检查点恢复不产生这条警告。

### auto-loop 轮次回退

请求显式开启 auto-loop 且未指定轮次时，轮次上限回落到服务端 `/config` 的 `agent_auto_loop_max_rounds`。显式指定的轮次或显式关闭始终优先。SDK 默认在请求中显式下发 `agent_auto_loop_enabled=false`，可以通过 `RequestDefaults` 修改。

### 子任务并行度

数字人的本地 `subtaskMaxParallelism` 默认为 4。它与服务端 `/config` 的 `max_parallelism_subtask` 取较小值。服务端没有配置时使用本地值，服务端配置为 0 时不提供 `run_subtask` 工具。`max_input_tokens` 以服务端为权威，SDK 只提供访问器，不下发。子任务的整体说明见 [digital-worker.md](digital-worker.md)。

## 任务侧的取消与超时

本节是数字人与受控子任务的契约摘要，背景见 [digital-worker.md](digital-worker.md)。

**子任务与平台任务的取消**。

- 取消通过 `POST /api/v1/agents/client/collaborations/{taskId}/cancel` 发起，请求体携带 `request_id`，可选 `expected_version`。
- 远程等待中的子任务，发起方不能在本地写入终态。服务端受理取消时会幂等跳过，本地写入会造成状态错乱。只有本地执行的任务才由执行方确认终态。
- 执行方收到取消后，以 `cancelled` 状态向平台确认。确认优先走 REST：`POST /api/v1/agents/client/collaborations/{taskId}/feedback`，`event` 为 `status`，字段包括 `status=cancelled`、执行终端的 `client_id` 与 `device_id`、`status_payload.cancel_request_id` 与 `expected_version`。服务端 REST 的 PATCH 接口不接受 `cancelled` 状态，提交会被 422 拒绝。
- 反馈接口不可用，或受理后平台快照没有变为 `cancelled` 时，回落到协同连接的 `task.status` 事件。返回 401 时视为会话令牌失效，先用持久化令牌换取新令牌再重试一次，不回落到协同连接。
- 两条通道都不可用时抛出异常，回报进入状态未知，连接就绪后由 `flushUnknownReports()` 补传。平台快照已经是 `cancelled` 且 `cancel_request_id` 一致时不再重发。
- **三处竞态检查**。本地启动入口先检查取消登记；`running` 回报成功后、开流之前再检查一次；执行成功后、回报 `success` 之前最后检查一次。取消登记有容量上限，版本更旧的取消请求被丢弃。
- **创建窗口**。创建子任务的请求进行期间到达的取消，在创建返回后立即对平台任务补发取消，本地不再启动执行。
- **轮询可中断**。等待终态的轮询在取消时立即被唤醒，结果记为 `cancelled`。
- **分离模式**。`wait_for_completion=false` 的远端子任务创建后立即返回 `detached: true`，不加入父执行的取消链。父执行取消或 SDK 关闭都不会取消它的平台任务。本地任务始终等待终态。
- **流准备窗口**。会话级任务在注册回调时同步重放待定的取消。`chat()` 之前没有可远程取消的轮次时只设置标记，运行循环以 200 毫秒的有界等待轮询该标记。

**定时任务**。

- **超时**。按 `timeout_seconds` 设置客户端预算，缺省 300 秒。到期只中断本地轮次，不取消平台任务，终态由超时回报决定。冻结态的轮次不被中断。随后抛出 `TaskTimeoutException`，任务以 `status=timeout` 回报并携带 `duration_ms`，本地状态记为 `TIMEOUT`。
- **取消下发**。平台通过协同连接的 `schedule_task.cancel` 事件下发取消，以 `run_record_id` 为锚点。命中运行中的执行时中断并回报 `cancelled`，未命中时进入待定取消登记，等待派发时重放。
- **离线补投**。连接就绪后，SDK 发送 `schedule_runs.fetch_recent` 拉取最近的记录。只有取消字段已持久化且未到终态的记录会被补投，按 `cancel_request_id` 去重。
- **终态回报**。`success`、`failed`、`cancelled`、`timeout` 四种终态通过协同连接的 `task.status`、`task.result`、`task.error` 事件回报，没有接线时回退到 REST。封套可以携带 `duration_ms` 与 `cancel_request_id`。服务端校验连接归属，并对重复的终态幂等丢弃。

## 边界与限制

- **恢复不等于重跑**。`attach()` 和 `resume()` 延续原轮次，不重复已完成的步骤。只有 `retry()`、`repeat()` 与自动重启创建新轮次。
- **自动重启的条件很严格**。执行过工具、存在结果不确定的调用、工具结果上报未持久化，任一条件成立都不会自动重新开始。
- **本地中断不通知服务端**。`interrupt()` 之后，服务端的轮次可能仍在执行并产生输出。
- **检查点租约只在进程内有效**。多实例部署需要额外的跨实例协调，本 SDK 不提供，要求数字人以单实例容器运行。
- **内存发件箱不跨进程**。`TaiyiAgent` 默认使用内存发件箱，进程退出后未补传的结果会丢失。需要跨重启补传时，通过 `toolRuntime(config, new FileReportOutbox(stateDir), alertHandler)` 注入磁盘实现。
- **发件箱只保存最终结果**。它不保存执行计划，不能用来恢复工具的执行过程。
- **死信不会自动重发**。死信记录在对账后只有两种结果：平台已有确定性记录时被清理，否则保留等待人工处理。
- **挂起的检查点不在可恢复列表中**。`listResumable` 不返回等待外部结果的检查点，`resume()` 遇到它们时不会续跑。
- **等待中的挂起调用不能被恢复操作跳过**。只能通过回填结果或等待 `deadline` 到期来结束等待。
- **并发配额只约束新对话**。恢复类操作不受配额限制，因此恢复中的会话数可能超过配置的上限。
- **虚拟线程需要 Java 21 以上**。SDK 在 JDK 25 上验证过工具调度器没有载体线程 pinned 的问题。在 JDK 21 到 23 上部署时，建议使用系统属性 `-Djdk.tracePinnedThreads=full` 复跑 `ToolExecutionSchedulerVirtualThreadBenchmarkTest` 确认。

## 常见问题排查

### chat() 抛出 Session is already active

**现象**：`IllegalStateException("Session is already active: PAUSED")`，状态也可能是 `WAITING`、`DISCONNECTED` 或其他执行中状态。

**原因**：上一轮执行没有结束。冻结态和断线态在 SDK 看来仍然是未完成的轮次。

**处理**：先检查 `session.getState()` 与 `session.getRunContext().getRunId()`。`PAUSED` 用 `resume()` 继续，或用 `cancel()` 结束后再对话。`WAITING` 等待外部回填，或用 `cancel()` 结束。`DISCONNECTED` 先恢复，或调用 `retry()`。如果不需要上一轮的结果，可以新建一个会话。

### pause() 或 cancel() 抛出 Session cannot be paused / cancelled

**现象**：`IllegalStateException("Session cannot be paused: RESUMING")` 或 `IllegalStateException("Session cannot be cancelled: DONE")`。

**原因**：当前状态不允许该操作。`pause()` 只接受 `CONNECTING`、`STREAMING`、`TOOL_CALLING`，`cancel()` 不接受 `IDLE` 与四个终态。

**处理**：对照上文的状态表确认当前状态。恢复流建立过程中不能暂停，可以等待恢复完成，或直接取消。

### pause() 之后会话一直是 PAUSING

**现象**：`pause()` 正常返回，`getStatus()` 为 `pause_requested`，但一段时间内 `getState()` 仍是 `PAUSING`。

**原因**：服务端受理了请求，但轮次还没有到达写入检查点的安全点。

**处理**：继续等待。检查点事件到达或服务端关闭流之后，会话会转为 `PAUSED`，`await()` 随之返回。如果长时间不变化，可以用 `agent.sessions().get(flowId, sessionId)` 查询服务端的 `run_status`。期间不要调用 `resume()`，它会被拒绝。

### cancel() 抛出异常，但工具已经停止

**现象**：`cancel()` 抛出 REST 异常，会话状态没有变成 `CANCELLED`，本地工具却收到了取消信号。

**原因**：`cancel()` 先在本地发出取消信号，再调用服务端。服务端调用失败时状态保持不变。

**处理**：稍后再次调用 `cancel()`。也可以用 `attach()` 核实服务端状态，或查询会话的 `run_status`。

### resume() 抛出 No resumable checkpoint found

**现象**：`resume()` 调用后，会话进入 `ERROR`，`StreamHook.onError` 收到 `IllegalStateException("No resumable checkpoint found for run ...")`。

**原因**：可恢复检查点列表中没有与当前轮次匹配的检查点。常见的情况有：断线后服务端还没有写入检查点，通常在断连约 2 秒后的安全点写入，模型请求进行中会更晚；检查点在等待外部结果，这类检查点不在列表中；会话实际上没有可续跑的检查点。

**处理**：稍等后重新调用。会话已是 `ERROR` 时，`resume()` 仍可调用。检查点在等待外部结果时，用 `suspendedToolCalls().listWaiting()` 查看挂起的调用并回填。需要人工选择检查点时，用 `listResumable` 查询后调用 `resume(checkpoint)`。

### resume() 抛出 No run is available to resume

**现象**：`IllegalStateException("No run is available to resume")`。

**原因**：会话不知道当前的 `run_id`，例如进程重启后新建的会话。

**处理**：用 `listResumable` 找到检查点后调用 `resume(checkpoint)`，它允许在 `IDLE` 状态的新会话上调用。

### resume() 抛出 Session cannot be recovered

**现象**：`IllegalStateException("Session cannot be recovered: STREAMING")`。

**原因**：会话正在执行，不是可恢复的状态。

**处理**：执行中的会话不需要恢复。需要停止时调用 `pause()` 或 `cancel()`。

### 恢复时抛出 Resume lease is already held

**现象**：`IllegalStateException("Resume lease is already held for checkpoint ...")`。

**原因**：同一进程内已有一次恢复持有该检查点的租约，例如自动恢复与手动 `resume(checkpoint)` 同时发生。

**处理**：不要重复发起恢复。等待正在进行的恢复结束，它在终态、冻结态或断线时释放租约。确需重新恢复时，确认前一次恢复已经不再运行。

### 恢复时抛出 Checkpoint tool result requires reconciliation

**现象**：`IllegalStateException("Checkpoint tool result requires reconciliation: ...")`。

**原因**：发件箱中该检查点的批量提交记录与当前要提交的内容冲突，或者同一检查点存在多条提交记录。SDK 无法判断应该采用哪一份。

**处理**：用 `agent.toolCallRecords()` 查询平台上这些调用的记录，按对账一节的规则判断结果是否已经送达。平台已有终态记录时可以删除本地记录，否则需要人工确认后再处理。不要直接清空发件箱。

### 断线后直接进入 ERROR，提示 Automatic recovery is unsafe

**现象**：`IllegalStateException("Automatic recovery is unsafe after an unpersisted tool result report failure")`，日志中有 `SEVERE tool result report failure`。

**原因**：某个工具结果写入发件箱失败，随后的直接发送也失败了。平台可能缺少这个结果。

**处理**：用 `agent.toolCallRecords()` 核对平台是否已收到该调用的结果。没有收到时，用 `ToolResultReporter.reportPayload` 手动补交结果。确认后用 `retry()` 发起新轮次。使用内存发件箱时，考虑换成 `FileReportOutbox`。

### 恢复失败，提示 Recovery attempts exhausted

**现象**：会话进入 `ERROR`，错误为 `IllegalStateException("Recovery attempts exhausted")`，它的原因字段中带有最后一次探测的错误。

**原因**：`AUTO` 策略下尝试次数用完，每次探测都失败，或服务端轮次的状态一直不允许恢复。

**处理**：查看原因字段。探测失败通常是平台不可达，恢复连通后调用 `resume()` 或 `attach()`。状态不允许恢复时，用 `agent.sessions().get(flowId, sessionId)` 查看 `run_status`，再决定续跑、重试还是放弃。

### 恢复失败，提示 Server execution is no longer recoverable

**现象**：`IllegalStateException("Server execution is no longer recoverable")`。

**原因**：原执行已丢失，但 `autoRestartOnExecutionLoss` 被关闭，或者不满足自动重启的条件。

**处理**：确认可以接受重跑后调用 `retry()`。上一轮执行过工具时，先确认这些工具的副作用是否可以重复。

### 恢复流提示 Resume stream establishment timed out

**现象**：`StreamHook.onError` 收到 `TimeoutException("Resume stream establishment timed out after 60s")`，会话进入 `DISCONNECTED`。

**原因**：恢复流打开后 60 秒内没有收到任何事件。

**处理**：`AUTO` 策略会按退避重新尝试。`MANUAL` 策略下稍后重新调用 `resume()`。持续出现时检查服务端是否正常响应恢复请求。

### chat() 抛出 Maximum concurrent executing sessions reached

**现象**：`IllegalStateException("Maximum concurrent executing sessions reached: N")`。

**原因**：执行中的会话数达到了并发配额。

**处理**：等待其他会话结束，或取消不再需要的会话。冻结态的会话也占用名额。需要提高上限时配置 `maxSessionConcurrency`。如果 N 是 0 以外的值且没有显式配置，它来自服务端的 `/config`。

### retry() 抛出 No previous input is available

**现象**：`IllegalStateException("No previous input is available")`。

**原因**：会话还没有执行过任何一轮，没有可以重试的输入。

**处理**：改用 `chat()` 发起新对话。

### 工具执行成功，但抛出 Failed to report tool result

**现象**：`StreamHook.onError` 收到 `ToolResultReportException`，消息为 `Failed to report tool result for call ...`。

**原因**：结果上报的重试预算用完，结果仍然没有送达。结果已保存在发件箱中，状态为 `PENDING`。

**处理**：结果会在下一次补传时重发。触发补传的时机包括下一次 `attach()`、调用 `ToolRuntime.flushClientResults(restClient)`，以及数字人的协同连接就绪。也可以用 `reporter.flush()` 手动触发。持续失败时检查服务端的 `call/result` 接口。

### 日志中出现 SEVERE tool result report failure

**现象**：`TaiyiAgent` 的错误日志 `SEVERE tool result report failure`，或数字人的 `WorkerHook.onError("report-outbox", ...)`，消息以 `Unconfirmed` 开头。

**原因**：工具结果既没能写入发件箱，也没能直接送达平台。

**处理**：按上文「Automatic recovery is unsafe」一条核对平台记录。同时检查发件箱所在目录是否可写、容量是否超出限额。数字人侧 `state-dir` 无法写入时，启动会报 `Unable to initialize the worker report outbox`。

### 回填结果时抛出 SuspendedToolCallException

**现象**：`SuspendedToolCallException`，用 `getCode()` 与 `getHttpStatus()` 判断。

**原因与处理**：

| 错误码 | 含义 | 处理 |
|--------|------|------|
| `approval_vote_required` | 会签规则不是 `any`，不能直接回填 | 改用 `castDecision` 投票 |
| `approval_already_voted` | 该审批人已经投过票 | 不需要重复投票，查询当前结果 |
| `result_token_invalid` | 结果令牌不正确或已使用 | 使用挂起时声明的一次性令牌 |
| `tool_call_forbidden` | 当前身份无权处理这个调用 | 使用有权限的用户凭证 |
| `tool_call_not_found` | 调用不存在或不处于等待状态 | 用 `listWaiting()` 确认调用的当前状态 |
| `agent_loop_submit_rejected` | 同一个 `submission_id` 提交了不同的内容 | 重试时复用原来的标识与内容；需要提交不同内容时使用新的标识 |
| `run_id_mismatch` | 一次提交中的条目属于不同的轮次 | 按轮次拆分提交 |

没有错误码时，按 HTTP 状态判断。401 通常是凭证问题，403 通常是权限问题。

### 回填后执行没有恢复

**现象**：回填请求成功，`SubmitResult.ready` 为 false，或会话一直是 `WAITING`。

**原因**：本轮还有其他挂起或不确定的调用没有落定。`waitingCallIds` 与 `uncertainCallIds` 列出了它们。

**处理**：为剩下的调用回填结果。`uncertainCallIds` 中的调用需要人工确认其实际结果。

### 外部回填提示 Gateway JWT credential is not configured

**现象**：`IllegalStateException("Gateway JWT credential is not configured")` 或 `IllegalStateException("Service-account credential is not configured")`。

**原因**：`externalToolResults()` 没有可用的凭证。它使用 `Builder.externalCredential`，未配置时回落到 agent 自身的凭证，两者都没有时抛出异常。

**处理**：为外部回填配置凭证，并确认 `serviceBaseUrl` 指向服务通道地址。配置方式见 [agent-and-session.md](agent-and-session.md)。

### 重启后任务没有继续执行

**现象**：数字人重启后，平台任务的状态仍是运行中，本地没有继续执行。

**原因**：本地进程重启后不知道上一个实例执行到了哪里。SDK 不会重新执行状态未知的任务。

**处理**：重连恢复轮会探测可续跑的检查点并续跑。会话处于工具挂起的冻结状态时，需要等待外部回填和平台的恢复通知。两者都没有发生时，需要人工核对平台的任务与检查点状态。详见 [digital-worker.md](digital-worker.md)。
