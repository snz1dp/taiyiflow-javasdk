# 智能体与会话

本文介绍 TaiyiFlow Java SDK 的核心对象：`TaiyiAgent`、`AgentSession`、会话状态机、多会话并行与流空闲看门狗。它们解决的问题是：让一个 Java 进程以编程方式驱动平台上的一个智能体（Flow），接收流式回复，在本地执行模型请求的工具，并在连接中断或执行暂停后继续工作。如果你要在自己的服务里嵌入对话与工具执行能力，从本文开始；如果你要的是长期在线、可被平台调度的「数字员工」形态，请直接阅读 [digital-worker.md](digital-worker.md)。本文只讲核心对象的语义和行为，权限审批细节见 [hooks.md](hooks.md)，暂停、断线恢复与结果补传细节见 [execution-control.md](execution-control.md)，协议字段见 [protocol.md](protocol.md)。

## 核心概念

| 概念 | 类型 | 职责 |
|------|------|------|
| `TaiyiAgent` | 门面（Builder 构建） | 绑定平台地址、凭证和**一个** Flow；持有会话管理器、工具注册表、工具运行时和 REST 客户端；一个实例可并发运行多个会话 |
| `AgentSession` | 接口 | 一次会话。拥有独立的 `session_id`、独立的流连接、独立的事件队列和会话级钩子；提供 `chat()`、执行控制、审批裁决、`await()` |
| run（轮次） | 平台侧执行单元 | `chat()` 一次启动一个 run，有独立的 `run_id`。一个会话可以先后运行多个 run，例如 `retry()`、`repeat()` 都会开启新 run |
| `StreamHook` 等四个 Hook | 接口 | 观察与扩展点：流式分片与事件、工具执行前后与接管、权限裁决、会话生命周期 |
| 工具（Tool） | `PluginManager` 中注册的处理器 | 模型通过流内 `client_tool` 等事件请求本地工具，SDK 在本进程执行，再通过 REST 把结果回传平台 |
| `ToolRuntime` | 共享运行时 | 限制工具执行的并发（全局与单会话）、单次工具执行超时，并托管结果补传发件箱 |

```mermaid
flowchart LR
    subgraph app["你的 Java 进程"]
        A["TaiyiAgent<br/>绑定一个 Flow"]
        S1["AgentSession<br/>会话 A"]
        S2["AgentSession<br/>会话 B"]
        H["StreamHook / ToolExecutionHook<br/>PermissionHook / SessionHook"]
        TR["ToolRuntime<br/>并发与超时控制"]
        PM["PluginManager<br/>已注册的本地工具"]
    end
    P["平台服务端"]
    A -->|"newSession()"| S1
    A -->|"newSession()"| S2
    S1 -->|"独立流连接"| P
    S2 -->|"独立流连接"| P
    S1 -.->|"分片与事件"| H
    S2 -.->|"分片与事件"| H
    S1 -->|"工具调用"| TR
    TR --> PM
    PM -->|"工具结果经 REST 回传"| P
```

会话之间互不共享流连接、事件队列和会话级钩子。它们共享的是智能体级配置、工具注册表、工具运行时、REST 客户端，以及可选的工作区根目录。

### 一次 chat() 从发送到结束

`chat()` 是异步的：它在完成校验和首帧组装后立即返回 `this`，之后所有事情都发生在虚拟线程上，结果通过 Hook 推送。

```mermaid
sequenceDiagram
    autonumber
    participant App as 你的代码
    participant S as AgentSession
    participant P as 平台服务端
    participant D as 工具分发链
    App->>S: chat("消息")
    S->>S: 校验状态与并发配额，组装首帧请求
    S-->>App: 立即返回 this，状态 CONNECTING
    S->>P: 建立 WS 或 SSE 流并发送首帧
    P-->>S: message 事件（回复分片）
    S->>App: StreamHook.onChunk(sessionId, chunk)
    alt 模型请求本地工具
        P-->>S: client_tool / mcp_tool / built_in 事件
        S->>S: 状态置为 TOOL_CALLING
        S->>D: 权限检查，然后 before，执行工具，最后 after
        opt 权限裁决为 ASK
            D-->>App: 等待 approve() 或 deny()，最长 permissionTimeout
        end
        D-->>S: ToolResult
        S->>P: 经 REST 回传工具结果
        S->>S: 状态回到 STREAMING
        P-->>S: 基于工具结果继续输出分片
    else 无工具调用
        P-->>S: 持续输出直到结束
    end
    P-->>S: close 事件，服务端关闭流
    S->>App: StreamHook.onClose(sessionId, reason)
    S-->>App: await() 返回，状态 DONE
```

几个要点：

- 回复正文在 `message` 事件的 `data.chunk` 中，SDK 提取后调用 `StreamHook.onChunk`；所有事件（含心跳）也会原样交给 `StreamHook.onEvent`。
- 工具调用结果**不会**通过流回传。首帧之后服务端不再读取 WS，SDK 使用 REST `POST /agents/client/call/result` 回传，字段见 [protocol.md](protocol.md)。回传前结果先落入发件箱持久化，失败时按退避重试，细节见 [execution-control.md](execution-control.md)。
- 服务端正常关闭流后会话进入 `DONE`，`await()` 返回。如果中途进入暂停或工具挂起冻结，`await()` 同样会返回，需要通过 `getState()` 区分。

## 上手：最小可用代码

```java
import io.taiyiflow.sdk.AgentSession;
import io.taiyiflow.sdk.TaiyiAgent;
import io.taiyiflow.sdk.hooks.StreamHook;

TaiyiAgent agent = TaiyiAgent.builder()
        .baseUrl(System.getenv("TAIYIFLOW_BASE_URL"))   // 平台地址，必填
        .apiKey(System.getenv("TAIYIFLOW_API_KEY"))     // API Key，与 accessToken 二选一
        .flowId("my-agent-flow")                        // 可省略，省略时使用服务端默认 Flow
        .build();

AgentSession session = agent.newSession();              // 随机 sessionId
session.onStream(new StreamHook() {
    @Override
    public void onChunk(String sessionId, String chunk) {
        System.out.print(chunk);                        // 增量输出回复分片
    }

    @Override
    public void onError(String sessionId, Throwable error) {
        System.err.println("会话出错: " + error.getMessage());
    }
});

session.chat("你好，请介绍一下你自己");                 // 立即返回，不阻塞
session.await();                                        // 阻塞到本轮结束或冻结
agent.shutdown();                                       // 停止协同连接、会话、插件与线程池
```

补充说明：

- **不挂任何钩子也能运行**。消息分片在内部照常处理，工具调用走默认权限策略 `READONLY`。
- **`TaiyiAgent` 默认不注册任何本地工具**。需要在本机执行 shell、文件、搜索工具时，用 `BuiltinPlugins` 注册，方法见 [getting-started.md](getting-started.md) 与 [plugins.md](plugins.md)。
- **模型驱动本地工具要求协同连接在线**。仅建立对话流而未调用 `enableCollaboration()` 时，平台不会派发工具调用，而是把调用置为等待（`wait_reason="origin_offline"`）。原因与验证方法见下文「常见问题排查」。
- 环境要求与依赖引入方式见 [getting-started.md](getting-started.md)。

## TaiyiAgent 构建器（Builder）参考

所有 Builder 方法都返回 `Builder`，可以链式调用。数值类参数在调用 setter 时即校验，不合法会立刻抛 `IllegalArgumentException`；跨字段的约束在 `build()` 时校验，见本节末尾。

### 连接与身份

| 方法 | 默认值 | 说明 | 何时需要设置 |
|------|--------|------|--------------|
| `baseUrl(String)` | 必填 | 平台地址（用户通道），非空非 blank | 总是 |
| `serviceBaseUrl(String)` | 自动推导 | 服务通道地址，仅用于 `externalToolResults()` 的外部审批回填。缺省从 `baseUrl` 推导：尾段为 `/taiyi/composer` 时替换为 `/taiyi/backend`，其他地址原样复用；直连后端时两通道同址 | 网关前缀不是默认值，或服务通道部署在另一个域名时 |
| `apiKey(String)` | 必填（与 `accessToken` 二选一） | 静态 API 密钥 | 使用固定密钥时 |
| `accessToken(Supplier<String>)` | 无 | 动态令牌供应器，每次请求读取最新值 | 令牌会轮换，或需要由外部刷新时 |
| `externalCredential(Supplier<String>)` | 回退到 `accessToken` 或 `apiKey` | 外部回填专用凭证（网关 JWT 或服务账号 Bearer），仅 `externalToolResults()` 的服务账号通道使用。网关部署下，用户通道的 SSO 令牌无法通过服务通道鉴权 | 通过网关部署并需要外部回填时 |
| `flowId(String)` | 服务端默认 Flow | 可选。未设置或为 blank 时，`build()` 自动读取 `/api/v1/config` 的 `default_flow_id` | 要指定具体 Flow 时 |
| `useServerDefaultFlow()` | 关闭 | 显式声明使用服务端默认 Flow。省略 `flowId` 时无需调用；与显式 `flowId` 互斥 | 希望在代码中明确表达「用默认 Flow」时 |
| `clientId(String)` | `~/.taiyiflow/client-id` 持久化标识 | 客户端标识。首次构建时若文件不存在会生成 UUID 并写入该文件 | 多实例共用主机目录，或需要与平台登记的客户端标识对应时 |
| `deviceId(String)` | 回退 `collaborationDeviceId` | 设备标识 | 平台按设备区分客户端时 |
| `connectTimeout(Duration)` | 10s | 连接超时。当前仅通过 `getConnectTimeout()` 暴露；核心模块的 WS 与 SSE 客户端连接超时固定为 10 秒，REST 客户端的连接超时使用 `requestTimeout` | 暂不需要 |
| `requestTimeout(Duration)` | 30s | REST 请求超时，同时作为 REST 客户端的连接超时 | 网络较慢或上传较大文件时 |
| `credentialHeaders(Map<String,String>)` | 空 | 附加到每个请求的凭证头（Builder 会做防御性拷贝） | 网关要求额外请求头时 |

### 会话与流

| 方法 | 默认值 | 说明 | 何时需要设置 |
|------|--------|------|--------------|
| `maxSessions(int)` | 100 | 会话注册表容量。达到上限后 `newSession()` 抛异常；已创建但尚未启动的会话也占用名额 | 需要同时持有更多会话时 |
| `maxSessionConcurrency(Integer)` | null，跟随服务端 | 执行中会话的并发配额。显式值优先于 `/config` 的 `client_max_session_concurrency`；`0` 阻止一切新对话。只约束 `chat()`，不约束恢复类操作 | 需要在客户端本地限制并行执行数时，详见 [execution-control.md](execution-control.md) |
| `fallbackSessionConcurrency(int)` | -1（不限） | `/config` 拉取失败时使用的并发配额；必须不小于 -1 | 生产环境建议显式设为与服务端一致的值 |
| `clientType(String)` | `device` | 首帧的 `client_type`，不能为空白。服务端按此值合并内置技能，因此改成其他值（如 `desktop`）会改变同一个 Flow 提供的技能集合；单次请求的显式值优先 | 需要与桌面端或其他客户端的技能集合对齐时 |
| `requestDefaults(RequestDefaults)` | `input_type`/`output_type` 为 `chat`，auto-loop 关闭，图片生成 `AUTO` | 首帧请求默认值。单次请求的显式值优先；`retry()` 与 `repeat()` 复用上一轮的参数快照 | 需要为所有请求统一设置模型、知识库范围、记忆开关等字段时 |
| `principalId(String)` / `actorPrincipalId(String)` | 无 | 首帧 `principal_id` 与 `actor_principal_id` 的静态默认值；单次请求的显式值优先 | 会话归属主体固定已知时 |
| `principalIdSupplier(Supplier<String>)` | 无 | `principal_id` 的惰性供应器。仅在请求和 `RequestDefaults` 都未提供时，于每次组装请求时读取 | 主体标识要等异步就绪后才能确定时，数字人运行时使用它 |
| `instructionDirectories(List<Path>)` | 空（关闭） | 只有显式给出目录才会供应 `client_instructions`，SDK 不扫描用户主目录 | 需要向模型注入客户端指令文件时 |
| `eventQueueCapacity(int)` | 1024 | 每个会话的事件队列容量，必须大于 0。队列满时优先丢弃心跳事件，非心跳事件会阻塞接收 | 事件消费线程长期阻塞且事件量很大时 |
| `streamProtocol(StreamProtocol)` | `AUTO` | `AUTO`、`SSE` 或 `WEBSOCKET`。`AUTO` 读取服务端 `/api/v1/config` 的 `stream_protocol`，读取失败或值未知时回退 WebSocket | 网关只放行某一种协议时 |
| `sseFallbackEnabled(boolean)` | true | WebSocket 在发送首帧之前连接失败时，是否回退到 SSE | 需要严格禁止协议回退时设为 `false` |
| `streamIdleTimeout(Duration)` | 1200s | 流空闲看门狗超时，必须不小于 0；`Duration.ZERO` 禁用空闲检测 | 见下文「流空闲看门狗」 |
| `toolExecutionTimeout(Duration)` | 自动推导 | 有工具执行时的看门狗超时，必须为正。缺省值为「已注册工具声明的最大执行时长 + 60s」且不低于 31 分钟；显式值只有大于该推导值时才生效，否则被抬升到推导值 | 注册了执行时间很长的工具时 |
| `flowAdapter(FlowAdapter)` | 无 | 发送前定制 `ChatRequest` 的函数式接口，入参为 `void customize(ChatRequest request)` | 需要在每次请求上做统一的最后修改时 |

`RequestDefaults` 的语义要点：

- `knowledgeScopes` 与 `knowledgeDocs` 支持三层入口：Builder、数字人的 `worker.yml` `request.knowledge-*`、Spring Boot starter 的 `taiyiflow.request.knowledge-*`。
- `longTermMemoryEnabled` 与 `crossSessionMemoryEnabled` 只填补缺省值。未设置时不下发字段，由服务端默认决定；显式值原样下发。
- `output_language` 在服务端没有消费点，SDK 不提供该字段。如需透传，可通过 `tweaks`。

### 工具运行时与工作区

| 方法 | 默认值 | 说明 | 何时需要设置 |
|------|--------|------|--------------|
| `toolRuntimeConfig(ToolRuntime.Config)` | 全局并发 8、单会话并发 2、队列容量 128、单工具超时 60s | 配置由 SDK 自建并负责关闭的工具运行时。所有数值必须为正，没有无界回退值。与 `toolRuntime(...)` 互斥 | 工具数量多或执行时间长，需要调整并发与超时时 |
| `toolRuntime(ToolRuntime)` | SDK 自建 | 注入共享运行时。注入后 `agent.shutdown()` 不负责关闭它；与 `toolRuntimeConfig` 互斥 | 多个智能体或数字人需要共享同一个运行时与发件箱时 |
| `restClient(RestClient)` | SDK 自建 | 高级传输注入 | 需要让所有 REST 调用经过自定义鉴权重试时 |
| `workspace(Path)` | 未配置 | 会话工作区根目录。配置后，`workspaceFor(flowId, sessionId)` 为每个会话创建确定性的隔离子目录 | 使用文件、搜索等需要沙盒目录的内置工具时 |

每次新发起对话时，SDK 都会以 `tweaks.taiyiflow_environment` 随首帧发送「客户端环境」（操作系统、CPU 架构、会话工作目录——未配置 `workspace` 时为 `(未设置)`、`执行目标: client`，以及进程内探测一次的 PATH 上的 node、python3、rg、uv 版本），格式与桌面端一致；`clientKind(String)`（`assistant` / `agentbot` / `text`）给出时追加 `客户端类型` 一行，数字人 Worker 按凭证形态自动传入（主体凭证为 `assistant`，人类账号为 `text`，其余为 `agentbot`，可用 `collaboration_client_type` 覆盖）。调用方自带的同名键会被覆盖，`attach()`/`resume()` 不发送。
| `skillSupplier(SkillSupplier, List<String>)` | 无 | 技能供应器与默认全文技能名单，见 [skills.md](skills.md) | 需要向模型供应本地技能时 |

```java
TaiyiAgent agent = TaiyiAgent.builder()
        .baseUrl("http://localhost:8080")
        .apiKey("your-api-key")
        .toolRuntimeConfig(ToolRuntime.Config.builder()
                .globalConcurrency(16)                        // 所有会话合计最多 16 个工具并发执行
                .perSessionConcurrency(4)                     // 单个会话最多 4 个工具并发执行
                .queueCapacity(256)                           // 等待执行许可的工具调用队列长度
                .executionTimeout(Duration.ofSeconds(120))    // 单个工具的最长执行时间
                .build())
        .build();
```

### 权限

| 方法 | 默认值 | 说明 | 何时需要设置 |
|------|--------|------|--------------|
| `permissionPolicy(PermissionPolicy)` | `READONLY` | `AUTO`、`CONFIRM`、`READONLY` 三档策略，见 [hooks.md](hooks.md) | 默认只读策略拒绝了需要执行的工具时 |
| `permissionSettings(PermissionSettings)` | 按 `permissionPolicy` 构造 | 细粒度权限：规则、类别档位、写确认、浏览器模式。配置后替代裸档位，成为默认的 `PermissionGate` | 需要按工具逐条配置时，见 [hooks.md](hooks.md) |
| `permissionHook(PermissionHook)` | 无 | 策略级审批钩子。未挂载时会话回落到 `PermissionGate` | 需要自定义裁决逻辑时 |
| `permissionTimeout(Duration)` | 300s | `ASK` 审批的等待时长。`Duration.ZERO` 表示永不超时；其他有效值为 10 到 6000 秒。超时返回明确的 timeout 结果，不等同于 `DENY` | 审批方响应慢或需要永不超时时 |

### 断线恢复

| 方法 | 默认值 | 说明 | 何时需要设置 |
|------|--------|------|--------------|
| `recoveryPolicy(RecoveryPolicy)` | `MANUAL` | `MANUAL` 断线后由调用者决定下一步；`AUTO` 由 SDK 自动对账并恢复 | 长时间无人值守的进程应使用 `AUTO` |
| `recoveryBackoff(Duration min, Duration max)` | 2s / 60s | 恢复退避区间，要求 0 < min ≤ max | 平台重启时间较长时调大 |
| `recoveryMaxAttempts(int)` | 8 | 自动恢复的最大尝试次数，必须大于 0 | 同上 |
| `autoRestartOnExecutionLoss(boolean)` | true | 确认原执行已丢失后，是否允许自动启动新执行 | 工具调用有副作用、不允许重放时设为 `false` |

恢复的判定顺序、检查点租约与自动启动的前提条件见 [execution-control.md](execution-control.md)。

### 协同连接（可选）

| 方法 | 默认值 | 说明 | 何时需要设置 |
|------|--------|------|--------------|
| `enableCollaboration()` | 关闭 | `build()` 时立即创建并启动协同 WebSocket，角色为 `collaboration_worker`。需要模型驱动本地工具时必须开启 | 需要本地工具执行或接收平台调度时 |
| `collaborationClientId(String)` | 与 `clientId` 相同 | 协同连接的客户端标识 | 对话身份与协同身份需要不同时 |
| `collaborationDeviceId(String)` | 与 `deviceId` 相同 | 协同连接的设备标识 | 同上 |
| `collaborationInstanceId(String)` | 无 | `primary_cli` 角色必填的实例标识 | 以该角色接入时 |

协同连接的客户端与设备标识默认与对话流一致，平台据此判断工具调用的发起端是否在线。启用后可通过 `agent.getCollaborationPlugin()` 获取插件并注册任务回调，`shutdown()` 时自动停止。详见 [collaboration.md](collaboration.md)。

### 全局钩子

`onStream(StreamHook)`、`onToolExecution(ToolExecutionHook)`、`onPermission(PermissionHook)`、`onLifecycle(SessionHook)` 均可多次调用，对之后创建的所有会话生效。`AgentSession` 上的同名方法只作用于单个会话。两类钩子同时存在时都会被调用。

### build() 的校验与副作用

`build()` 违反以下约束时抛出 `IllegalArgumentException`：

| 条件 | 异常消息 |
|------|----------|
| `baseUrl` 为 null 或空白 | `baseUrl is required` |
| `apiKey` 与 `accessToken` 都未设置 | `apiKey or accessToken is required` |
| 同时设置了 `flowId` 与 `useServerDefaultFlow()` | `flowId and useServerDefaultFlow are mutually exclusive` |
| 需要读取服务端默认 Flow 但 `/config` 请求失败或没有默认值 | `Unable to resolve the server default flow`，原始异常作为 cause |
| 同时设置了 `toolRuntime` 与 `toolRuntimeConfig` | `toolRuntime and toolRuntimeConfig are mutually exclusive` |
| 注入的 `toolRuntime` 已关闭 | `toolRuntime is closed` |

`build()` 不只是内存操作，它可能产生三处外部影响：

- 省略 `flowId` 时会发起一次 `/api/v1/config` 请求。
- 未指定 `clientId` 且 `~/.taiyiflow/client-id` 不存在时，会在该路径写入新生成的标识；写入失败抛 `IllegalStateException`。
- 调用了 `enableCollaboration()` 时，会立即建立协同 WebSocket 连接。

## TaiyiAgent 实例方法

```java
// 会话
AgentSession newSession();                   // 随机 UUID 作为 sessionId
AgentSession newSession(String sessionId);   // 指定 sessionId，重复注册抛 IllegalStateException
void shutdown();                             // 停协同 → 中断会话 → 关插件 → 关线程池 → 关闭自有的 ToolRuntime

// REST 能力面。除 executionControl() 返回共享实例外，其余方法每次调用都返回新的客户端实例
SessionClient sessions();                    // 会话与消息的增删改查
SkillClient skills();                        // 技能上传与安装管理
MemoryClient memories();                     // 长期记忆
ScheduleClient schedules();                  // 定时任务
ConfigClient config();                       // 服务端配置，含默认 Flow 与媒体理解配置
FileClient files();                          // 会话文件上传与下载
FlowRunClient flowRuns();                    // 非流式同步、异步运行，任务轮询与取消
FlowMetadata getFlowMetadata();              // Flow Metadata，进程内缓存
FlowMetadata refreshFlowMetadata();          // 强制刷新 Flow Metadata
McpClient mcpServers();                      // 服务端 MCP 注册管理
CollaborationTaskClient collaborationTasks();// 协同任务生命周期上报
ExecutionController executionControl();      // run 级暂停、取消与检查点查询（共享实例）
SuspendedToolCallClient suspendedToolCalls();// 挂起调用的查询、回填与会签投票（用户通道）
ExternalToolResultClient externalToolResults(); // 外部系统回填，走 serviceBaseUrl
ToolCallRecordClient toolCallRecords();      // 平台工具调用记录对账
NotificationClient notifications();          // 通知的拉取与标记已读（REST 兜底）
ModelsClient models();                       // Flow 可用模型列表
SessionGroupClient sessionGroups();          // 会话分组增删改查
IntentionClient intentions();                // run 与 message 的意图记录补查，404 返回 null
ClientDirectoryClient clientDirectory();     // 在线桌面与协同主体目录
QuotaCreditClient quotaCredits();            // 配额与积分预检
PlatformProbeClient probes();                // 平台健康检查与版本探测
AgentAppClient agentApps();                  // 智能体应用只读目录
AgentPluginClient agentPlugins();            // 智能体插件只读目录

// 运行时组件
PluginManager getPluginManager();            // 工具注册表
ToolRuntime getToolRuntime();
SessionManager getSessionManager();
Path getWorkspace();                         // 未配置时为 null
Path workspaceFor(String flowId, String sessionId);
SkillSupplier getSkillSupplier();            // 未配置时为 null
List<String> getDefaultSkillNames();
CollaborationPlugin getCollaborationPlugin();// 未启用协同时为 null

// 流协议
StreamProtocol resolveStreamProtocol();      // AUTO 时读取并缓存服务端配置
StreamProtocol refreshStreamProtocol();      // 重新读取服务端配置

// 补传本 Flow 持久化但尚未确认的检查点首帧提交，不执行任何工具
void flushResumeReports();
```

`getFlowMetadata()` 请求 `GET /api/v1/run/{flow}/metadata`，返回名称、能力特性（features）、知识库信息和未建模的扩展字段。首次成功后缓存，请求失败不缓存，异常直接抛出；`refreshFlowMetadata()` 强制重新请求。元数据只用于能力判断，例如决定是否向模型供应依赖某特性的工具，它不会自动开启本地工具，也不会提升权限。

### 非流式运行

不需要流式回复时，可以用 `flowRuns()` 调用非流式接口 `POST /api/v1/run/{flow}`：

```java
ChatRequest request = new ChatRequest("生成摘要", "flow-run-session");   // 参数为输入文本与 sessionId
try (FlowRunClient runs = agent.flowRuns()) {
    FlowRunClient.RunResult synchronous = runs.run(agent.getFlowId(), request);   // 同步返回完整结果

    FlowRunClient.Task submitted = runs.submitAsync(agent.getFlowId(), request);  // 异步提交，返回 taskId
    FlowRunClient.Task finished = runs.await(submitted.taskId(),
            FlowRunClient.PollOptions.defaults(Duration.ofMinutes(5)), null);     // 轮询直到终态或总超时
}
```

- 同步调用如果意外收到 HTTP 202，会抛 `IllegalStateException`。
- 异步提交只接受 HTTP 202 和有效的 `task_id`。网络失败、状态码不是 202 或缺少 `task_id` 时抛 `SubmissionUnknownException`，表示提交结果未知，调用方不得盲目重发。
- `await()` 的第三个参数是一个返回 `boolean` 的取消信号，返回 `true` 时 SDK 请求取消任务。总超时时抛 `FlowRunTimeoutException`，并尽力请求取消；取消是否生效以平台任务状态为准。

## AgentSession 参考

### 对话

```java
AgentSession chat(String message);
AgentSession chat(String message, Map<String, JsonNode> tweaks);
AgentSession chat(String message, List<String> inputFiles);   // FileClient 上传后返回的服务端路径
AgentSession chat(String message, Map<String, JsonNode> tweaks, List<String> inputFiles);
AgentSession chat(ChatRequest request);                       // 高级协议请求，可指定 request_type、tweaks 等
```

所有重载都返回 `this`，支持 `session.onStream(hook).chat("...")` 这样的链式写法。传入 `ChatRequest` 时，SDK 会把它的 `session_id` 覆盖为当前会话的标识，并应用智能体级的 `requestDefaults` 与 `flowAdapter`。

`chat()` 同步阶段只做校验和首帧组装，可能抛出以下运行时异常：

| 异常 | 原因 |
|------|------|
| `IllegalStateException("Session is already active: <状态>")` | 当前状态不是 `IDLE`、`DONE` 或 `CANCELLED`。例如上一轮处于 `PAUSED`、`WAITING`、`DISCONNECTED`、`ERROR` 或 `INTERRUPTED` |
| `IllegalStateException("Maximum concurrent executing sessions reached: N")` | 执行中会话数达到并发配额 |
| `IllegalArgumentException("Chat request input is required")` | 请求对象或 `input_value` 为 null |
| `IllegalStateException("Unable to prepare first-frame tool definitions for flow ...")` | 组装工具清单或技能包时失败，原始异常作为 cause |
| `IllegalStateException("Session is closed")` | 会话已被 `shutdown()` 关闭 |

首帧中的 `available_tools` 在 `chat()` 时根据工具注册表生成：请求未显式指定时，SDK 取所有已登记工具定义，再按 Flow Metadata 的特性要求、请求模式和权限策略过滤。因此本地工具必须在 `chat()` 之前注册。

### 执行控制

| 方法 | 语义 | 允许的起始状态 |
|------|------|----------------|
| `pause()` | 请求服务端暂停当前轮次（REST 控制接口），返回 `AgentLoopControlResult` | `CONNECTING`、`STREAMING`、`TOOL_CALLING` |
| `cancel()` | 服务端取消当前轮次，并关闭本地流资源 | 除 `IDLE`、`DONE`、`INTERRUPTED`、`ERROR` 外的所有状态 |
| `attach()` | 重接仍在执行的原轮次，不启动新执行 | 冻结态、`DISCONNECTED`、`ERROR`，且已知 `run_id` |
| `resume()` | 自动发现并恢复当前可续跑的检查点 | 同 `attach()` |
| `resume(ResumableCheckpoint)` | 恢复指定检查点。租约被占用时抛 `IllegalStateException`；建流后 60 秒内没有收到首个事件，按可恢复错误处理 | 冻结态、`DISCONNECTED`、`ERROR`、`IDLE` |
| `retry()` | 开启新轮次：服务端已持久化则发送续做提示，否则重发原输入 | `DONE`、`ERROR`、`CANCELLED`、`DISCONNECTED` |
| `repeat()` | 开启新轮次：复用上一轮的输入、参数覆盖、文件和请求类型。处于冻结态时先取消原轮次 | `retry()` 的全部状态，外加冻结态 |
| `interrupt()` | 仅在本地中断，不调用服务端控制接口。在终态和冻结态下调用无效 | 任意状态 |

不在允许范围内的调用抛 `IllegalStateException`。`retry()` 与 `repeat()` 还要求存在上一轮输入，否则抛出 `IllegalStateException("No previous input is available")`。各操作的完整语义见 [execution-control.md](execution-control.md)。

### 审批裁决

`PermissionHook` 返回 `ASK` 后，对应的工具调用进入会话级审批等待：

```java
boolean accepted = session.approve(toolCallId);           // 同意执行
boolean rejected = session.deny(toolCallId, "not allowed"); // 拒绝，理由会回传给模型
```

`toolCallId` 可从 `PermissionHook.onPermission` 收到的 `ToolCall` 或 `StreamHook.onToolCallStatus` 中获取。重复回执或未知的 `toolCallId` 返回 `false`。等待超过 `permissionTimeout`（默认 300 秒）时，工具得到一个明确的超时失败结果，它不等同于拒绝，提示模型换一种方案，并回传平台。

### 状态与等待

```java
String getSessionId();
boolean isActive();                // CONNECTING、STREAMING、TOOL_CALLING、PAUSING、RESUMING、DISCONNECTED、RESTARTING 下为 true
SessionState getState();           // 当前状态，见下文状态机
RunContext getRunContext();        // 当前轮次上下文：getRunId()、getCheckpointId()、getLastInputValue() 等

void await() throws InterruptedException;
boolean await(Duration timeout) throws InterruptedException;   // 超时返回 false
```

`isActive()` 在 `CONNECTING`、`STREAMING`、`TOOL_CALLING`、`PAUSING`、`RESUMING`、`DISCONNECTED`、`RESTARTING` 下为 `true`。

## 会话状态机

```mermaid
stateDiagram-v2
    [*] --> IDLE: newSession()
    IDLE --> CONNECTING: chat()、retry()、repeat()
    DONE --> CONNECTING: chat()、retry()、repeat()
    CANCELLED --> CONNECTING: chat()、retry()、repeat()
    CONNECTING --> STREAMING: 流建立成功
    STREAMING --> TOOL_CALLING: 收到工具调用事件
    TOOL_CALLING --> STREAMING: 工具执行完毕并回传结果
    STREAMING --> PAUSING: pause()
    TOOL_CALLING --> PAUSING: pause()
    PAUSING --> PAUSED: 服务端在检查点确认暂停
    STREAMING --> PAUSED: 收到暂停检查点事件
    STREAMING --> WAITING: 收到工具挂起检查点事件
    TOOL_CALLING --> WAITING: 收到工具挂起检查点事件
    IDLE --> WAITING: attachWaiting()
    PAUSED --> RESUMING: resume()、attach()
    WAITING --> RESUMING: resume(checkpoint)
    IDLE --> RESUMING: resume(checkpoint)
    DISCONNECTED --> RESUMING: resume()、attach() 或自动恢复
    DISCONNECTED --> RESTARTING: 自动恢复确认执行丢失
    RESTARTING --> STREAMING: 新执行流建立
    RESUMING --> STREAMING: 恢复流建立
    CONNECTING --> DISCONNECTED: 建流失败且可恢复
    STREAMING --> DISCONNECTED: 连接中断且可恢复
    TOOL_CALLING --> DISCONNECTED: 连接中断且可恢复
    RESUMING --> DISCONNECTED: 连接中断且可恢复
    STREAMING --> DONE: 服务端正常关闭流
    RESUMING --> DONE: 服务端正常关闭流
    DISCONNECTED --> DONE: 对账确认服务端已完成
    DISCONNECTED --> PAUSED: 对账发现需用户恢复的检查点
    DISCONNECTED --> WAITING: 对账发现等待外部结果的检查点
    CONNECTING --> ERROR: 不可恢复错误
    STREAMING --> ERROR: 不可恢复错误
    RESUMING --> ERROR: 不可恢复错误
    DISCONNECTED --> ERROR: 恢复失败或尝试次数耗尽
```

图中省略了两类转移：任意非终态、非冻结态都可以经 `interrupt()` 进入 `INTERRUPTED`；除 `IDLE` 和三个终态外都可以经 `cancel()` 进入 `CANCELLED`，前提是服务端确认取消。`agent.shutdown()` 会对所有未关闭的会话执行本地中断。

各状态的含义与可用操作如下。「冻结态」指 `PAUSED` 和 `WAITING`，两者的共同点是 `await()` 返回、流已关闭、会话仍占用执行并发名额。

| 状态 | 如何进入 | 此状态下可用 | 此状态下会被拒绝 |
|------|----------|--------------|------------------|
| `IDLE` | `newSession()` 之后，尚未执行任何操作 | `chat()`、`resume(checkpoint)`、`attachWaiting()` | `pause()`、`cancel()`、`attach()`、`resume()`、`retry()`、`repeat()` |
| `CONNECTING` | `chat()`、`retry()`、`repeat()` 已受理，正在建流 | `pause()`、`cancel()`、`interrupt()` | `chat()` 及其他恢复操作 |
| `STREAMING` | 流建立成功，正在接收消息分片与事件 | `pause()`、`cancel()`、`interrupt()` | 同上 |
| `TOOL_CALLING` | 收到工具调用事件，工具正在本地执行 | 同 `STREAMING`。工具执行结束后自动回到 `STREAMING` | 同上 |
| `PAUSING` | 调用了 `pause()`，服务端已受理但暂停尚未在检查点落地。此状态下到达的工具调用会被丢弃，迟到结果不回传 | `cancel()`、`interrupt()` | `chat()`、再次 `pause()`、恢复操作 |
| `PAUSED` | 服务端在检查点确认了暂停。未完成的工具调用已被服务端标记为取消，本地工具收到取消信号 | `resume()`、`resume(checkpoint)`、`attach()`、`cancel()`、`repeat()` | `chat()`、`retry()`、`pause()`；`interrupt()` 无效 |
| `WAITING` | 工具返回挂起声明后，服务端在检查点冻结执行，等待外部回填结果。与 `PAUSED` 不同，其余在途工具不被取消，迟到结果仍会回传 | 同 `PAUSED` | 同 `PAUSED` |
| `RESUMING` | 发起了 `resume()`、`attach()` 或自动恢复，正在建立恢复流。60 秒内没有收到首个事件时，按可恢复错误进入断线处理 | `cancel()`、`interrupt()` | `chat()`、`pause()` |
| `RESTARTING` | 自动恢复确认原执行已丢失，且允许自动重启，正在发起新的执行 | `cancel()`、`interrupt()` | `chat()`、`pause()` |
| `DISCONNECTED` | 连接中断，但服务端的执行可能仍在继续。`MANUAL` 策略下 `await()` 返回并等待调用者处理；`AUTO` 策略下在后台退避对账 | `attach()`、`resume()`、`resume(checkpoint)`、`cancel()`、`retry()`、`repeat()`、`interrupt()` | `chat()`、`pause()` |
| `DONE` | 服务端正常关闭流，或对账确认服务端已完成 | `chat()`、`retry()`、`repeat()` | 其他操作 |
| `CANCELLED` | 服务端确认取消 | `chat()`、`retry()`、`repeat()` | 其他操作 |
| `INTERRUPTED` | 调用了 `interrupt()` 或 `agent.shutdown()`，仅在本地生效 | `retry()`、`repeat()` | `chat()`、恢复操作 |
| `ERROR` | 遇到不可恢复错误，或自动恢复失败、次数耗尽 | `retry()`、`repeat()`、`attach()`、`resume()`、`resume(checkpoint)` | `chat()`、`pause()`、`cancel()` |

补充三点：

- **`await()` 返回不等于执行完成**。它在 `DONE`、`CANCELLED`、`INTERRUPTED`、`ERROR`，以及冻结态 `PAUSED`、`WAITING` 和 `MANUAL` 策略下的 `DISCONNECTED` 都会返回。返回后应检查 `getState()`。
- **`WAITING` 的唤醒方是平台**。外部结果回填后，平台把检查点置为就绪并发送恢复通知，由数字人运行时或调用方调用 `resume(checkpoint)` 继续。`PAUSED` 则需要用户显式调用 `resume()`。
- **不可恢复的错误直接进入 `ERROR`**，不进入 `DISCONNECTED`。包括关闭原因为 `Authentication failed`、`Permission, quota`、`Flow not found`、`Invalid WebSocket`、`First frame timeout` 的连接关闭，HTTP 400、401、402、403、404、422 的 REST 错误，以及许可证过期错误。

`attachWaiting(runId, waitingCallIds)` 供数字人重启后对账使用：仅在 `IDLE` 状态的新会话上有效，不建立流、不重放任何内容，会话直接进入 `WAITING` 等待平台的恢复通知。工具挂起的完整闭环见 [execution-control.md](execution-control.md)，可运行示例为 `ToolSuspendApproval`，见 [examples.md](examples.md)。

## 多会话并行

### 隔离边界

一个 `TaiyiAgent` 可以同时运行多个 `AgentSession`。每个会话独立拥有：

- **会话标识**：`newSession()` 生成随机 UUID，`newSession(String)` 由调用方指定。重复的 `sessionId` 抛 `IllegalStateException("Session ID is already registered: ...")`。
- **流连接**：每个会话各自建立一条 WS 或 SSE 连接，连接失败互不影响。
- **事件队列与分发线程**：事件按会话排队并顺序处理，一个会话的事件消费不会阻塞另一个会话。
- **会话级钩子**：`session.onStream(...)` 等方法注册的钩子只接收该会话的事件。
- **执行控制**：`pause()`、`cancel()`、`interrupt()` 只作用于调用的那个会话。

会话之间共享的是：智能体级配置与全局钩子、`PluginManager` 中的工具处理器、`ToolRuntime` 的并发许可，以及 `RestClient`。因此一个耗时很长的工具会占用运行时许可，间接拖慢其他会话的工具执行。

### 并发配额

SDK 有两层互不相同的限制：

| 限制 | 配置项 | 含义 |
|------|--------|------|
| 会话数量 | `maxSessions(int)`，默认 100 | 会话注册表的容量，由 `newSession()` 检查。进入 `DONE`、`ERROR`、`CANCELLED`、`INTERRUPTED` 的会话会从注册表移除，不再占用名额；已创建未启动的会话和冻结、断线的会话仍占用名额 |
| 执行中会话数 | `maxSessionConcurrency(Integer)`，默认跟随服务端 `/config` 的 `client_max_session_concurrency` | 同一时间处于执行或冻结状态的会话数上限，由 `chat()` 检查。`resume()`、`attach()`、`retry()`、`repeat()` 和自动恢复不受此限制 |

执行中会话数默认值取自服务端；`/config` 不可达时使用 `fallbackSessionConcurrency`，默认 -1 表示不限。同一智能体的多个会话如果配置了 `workspace`，会共享同一个工作区根目录。SDK 在检测到并行执行时记录一条警告日志，提示文件可能互相覆盖，但不会阻止执行。

### 虚拟线程要求

会话的流读取、事件消费和恢复任务都运行在虚拟线程（Virtual Thread）上：`TaiyiAgent` 构造时通过 `Executors.newVirtualThreadPerTaskExecutor()` 创建线程池，`shutdown()` 时关闭。因此**构建 `TaiyiAgent` 需要 Java 21 或更高版本的运行时**，尽管 SDK 的编译基线是 Java 17。

选择虚拟线程的原因是会话的生命周期由大量阻塞式 I/O 组成：等待流数据、等待审批、执行工具、等待 REST 响应。在平台线程上，每个会话需要占用两到三个线程，会话数量受线程数限制；虚拟线程在阻塞时不占用载体线程，成百上千个会话可以共存。`await()` 会阻塞调用它的线程，在普通平台线程上调用即可。

### 示例

```java
TaiyiAgent agent = TaiyiAgent.builder()
        .baseUrl(System.getenv("TAIYIFLOW_BASE_URL"))
        .apiKey(System.getenv("TAIYIFLOW_API_KEY"))
        .maxSessions(10)                      // 最多登记 10 个会话
        .build();

List<AgentSession> sessions = new ArrayList<>();
for (int i = 0; i < 3; i++) {
    AgentSession session = agent.newSession("session-" + i);   // 每个会话独立标识
    session.onStream(new StreamHook() {
        @Override
        public void onChunk(String sessionId, String chunk) {
            System.out.print("[" + sessionId + "] " + chunk);  // 按 sessionId 区分来源
        }
    });
    session.chat("任务 " + i);               // 立即返回，三个会话并行执行
    sessions.add(session);
}
for (AgentSession session : sessions) {
    session.await();                         // 逐个等待结束；interrupt() 可单独中断任一会话
}
agent.shutdown();
```

完整示例见 `MultiSessionExample`，说明见 [examples.md](examples.md)。

## 流空闲看门狗

### 解决的问题

对话流是长连接。当服务端实例异常、网络设备静默断开或代理超时丢包时，客户端可能既收不到数据，也收不到关闭事件，连接会一直挂着。`await()` 永远不返回，调用方无法判断是模型仍在思考还是连接已经失效。看门狗为这种情况提供兜底：一段时间内没有任何流活动，就把当前执行当作中断处理，进入已有的断线恢复流程。

### 计时规则

看门狗在每次开始执行时启动，以下两类时长之一生效：

- **没有工具在执行时**使用 `streamIdleTimeout`，默认 **1200 秒**。`Duration.ZERO` 禁用空闲检测。
- **有工具在执行时**使用 `toolExecutionTimeout`。缺省值自动推导，等于已注册工具声明的最大执行时长加 60 秒，且不低于 **31 分钟**。显式设置的值只有大于推导值时才生效，否则被抬升到推导值。

工具的最大执行时长在注册时通过 `PluginManager.register(name, handler, maxExecutionTime)` 声明，并且在**创建会话时**读取。因此需要让推导值包含某个工具时，应先注册工具再调用 `newSession()`。

以下事件会重置计时：收到任意流事件（包括心跳）、工具开始执行、工具执行结束。

### 超时后的行为

看门狗只在会话处于活动状态时触发，`PAUSED` 和 `WAITING` 下已停止计时。超时后：

1. SDK 向会话事件队列注入 `TimeoutException("Stream idle watchdog timed out")`，处理方式与普通流错误相同。
2. 调用 `StreamHook.onError`，会话进入 `DISCONNECTED`。
3. 之后由恢复策略决定：`MANUAL` 下 `await()` 返回，由调用方选择 `attach()`、`resume()` 或 `retry()`；`AUTO` 下进入后台退避对账，平台上的原执行如果仍在进行，会重接而不是重发。

因此看门狗不会直接把执行判为失败，它只是把「不知道是否还在运行」转变为「连接已断开，可按恢复流程处理」。

### 配置入口

| 使用形态 | 配置项 | 默认值 |
|----------|--------|--------|
| `TaiyiAgent.Builder` | `streamIdleTimeout(Duration)` | 1200 秒 |
| `DigitalWorker.Builder` | `streamIdleTimeout(Duration)` | 1200 秒 |
| `worker.yml` | `execution.stream-idle-timeout` | `PT1200S` |
| Spring Boot starter | `stream-idle-timeout` | `1200s` |

后两种配置的写法见 [deployment.md](deployment.md) 与 [spring-boot.md](spring-boot.md)。

单个工具的执行超时由 `ToolRuntime.Config.executionTimeout` 控制，默认 60 秒，它与看门狗相互独立。

## REST 能力面速览

上文的 REST 客户端都基于 `RestClient`，请求携带 `Authorization: Bearer` 头。除表中注明外，方法声明 `throws Exception`，返回 `JsonNode`。

| 客户端 | 主要方法 |
|--------|---------|
| `SessionClient` | `createSessionId()`、`list(flowId, offset, limit)`、`get`、`rename`、`delete`、`deleteAll`、`messages`、`deleteMessages` |
| `MemoryClient` | `list(filters)`、`create`、`get`、`forget`、`restore` |
| `FileClient` | `upload(flowId, sessionId, Path[, remotePath])` 返回 `UploadedFile(flowId, filePath)`、`uploadAll(flowId, sessionId, files, limits)`、`download` 返回 `byte[]` |
| `SkillClient` | `list`、`getContent`、`upload`、`uploadArchive`、`delete`、`reportInstallation`、`installations`、`uninstall` |
| `McpClient` | `list(flowId, clientType)`、`create`、`update`、`delete`、`setEnabled` |
| `ScheduleClient` | `list`、`create`、`get`、`update`、`delete`、`enable`、`disable`、`runs`、`getRun`、`report`、`cancelRun` |
| `CollaborationTaskClient` | `create`、`get`、`cancel`、`list`、`acknowledged`、`progress`、`running`、`success`、`failure`、`cancelled`、`feedback`。多数方法支持 `expectedVersion` 乐观锁 |
| `ConfigClient` | `get()` 返回原始配置、`getServiceConfig()` 返回解析后的 `ServiceConfig` |
| `ExecutionController` | `pause(sessionId, runId)`、`cancel(sessionId, runId)`、`listResumable(flowId, sessionId)`。`listResumable` 只返回状态为 `paused` 或 `ready` 的检查点，等待外部结果的 `waiting` 检查点不在其中 |
| `SuspendedToolCallClient` | `listWaiting([limit, offset])`、`get(runId, callId)`、`submitResults(sessionId, SubmitRequest)`、`castDecision(runId, callId, decision, comment, result)`（会签投票） |
| `ExternalToolResultClient` | `submitWithResultToken(SubmitRequest, resultToken)` 使用 `X-Taiyi-Result-Token` 头、`submitAsServiceAccount(SubmitRequest)` 使用 `externalCredential` 的 Bearer。请求发往 `serviceBaseUrl` |
| `ToolCallRecordClient` | `list(flowId, sessionId, messageId, Query)` 返回 `Page`、`byCallId(flowId, sessionId, messageId, runId, viaClient)` 返回以 `call_id` 为键的 `Record` 映射。`Record` 提供 `resultReceived`、`frozenPaused`、`frozenOffline`、`cancelled`、`suspendAccepted` 等判定方法 |
| `NotificationClient` | `recent([limit])`，`limit` 范围 1 到 100，默认 100；`markRead(notificationId)` |
| `ModelsClient` | `list(flowId[, clientType])` |
| `SessionGroupClient` | `list(flowId[, clientId, keyword, orderBy, offset, limit])`、`create`、`get`、`update`、`delete`、`moveSessions` |
| `IntentionClient` | `forRun(flowId, runId)`、`forMessage(flowId, messageId)`，无记录时返回 null |
| `ClientDirectoryClient` | `onlineDesktops()`、`principals()` |
| `QuotaCreditClient` | `currentUsage()`、`checkQuota`、`balance`、`checkCredits` |
| `PlatformProbeClient` | `health()`、`healthCheck()`、`version()` |
| `AgentAppClient` / `AgentPluginClient` | `list(...)` 只读目录 |

端点与字段明细见 [protocol.md](protocol.md)。

## 文件上传与带文件对话

```java
FileClient.UploadedFile uploaded = agent.files()
        .upload(agent.getFlowId(), session.getSessionId(), Path.of("report.pdf"));  // 上传到当前会话
session.chat("请总结这份报告", List.of(uploaded.filePath()));   // 以服务端路径引用该文件
session.await();
```

上传的文件归属于「Flow + 会话」。传入 `chat()` 的 `inputFiles` 必须是 `FileClient` 返回的服务端路径，不能是本地路径。每次上传前 SDK 都会校验文件必须是普通的非符号链接文件，且不能为空；使用 `uploadAll(flowId, sessionId, files, limits)` 并传入服务端配置时，还会检查单次上传的文件数量上限和单文件大小上限。

## 边界与限制

- **一个 `TaiyiAgent` 只对应一个 Flow**。需要操作多个 Flow 时，为每个 Flow 构建一个实例；`workspaceFor` 和各 REST 客户端虽然接受 `flowId` 参数，但会话本身只与构建时的 Flow 通信。
- **`chat()` 返回不代表连接成功**。连接和鉴权错误在异步阶段发生，通过 `StreamHook.onError` 报告。
- **工具结果只能经 REST 回传**。首帧之后服务端不再读取 WS，SDK 不会通过流回传结果。
- **钩子中的异常不会中断会话**。Hook 方法抛出的异常会被捕获并记录为警告，之后的钩子照常执行。Hook 在事件消费线程上被调用，在其中长时间阻塞会延迟该会话后续事件的处理。
- **本地工具的执行依赖协同连接**。未调用 `enableCollaboration()` 时，模型对本地工具的调用会被平台置为等待，不会派发到本进程。
- **`DISCONNECTED` 状态不确定服务端是否仍在执行**。此时不要直接重新 `chat()`，它会抛出异常；应按恢复流程处理，避免重复执行。

## 常见问题排查

### 回复卡住不结束

先看 `session.getState()`，再按状态判断：

| 状态 | 可能原因 | 处理 |
|------|----------|------|
| `PAUSED` | 调用方或平台侧暂停了执行 | `await()` 已经返回；确认后调用 `resume()` |
| `WAITING` | 某个工具声明了挂起，等待外部回填结果 | 由外部系统回填结果，平台随后通知恢复；见 [execution-control.md](execution-control.md) |
| `TOOL_CALLING` 持续不变 | 工具正在等待本地审批，或工具本身执行很慢 | 检查是否有待审批的调用并调用 `approve()` 或 `deny()`；审批默认 300 秒超时。单工具默认 60 秒超时 |
| `STREAMING`，只收到心跳 | 模型请求了本地工具，但协同连接未建立，平台未派发 | 调用 `enableCollaboration()` 后重建智能体；可通过 `agent.toolCallRecords()` 查看调用记录的等待原因 |
| `STREAMING`，长时间无任何事件 | 连接可能已静默失效 | 等待看门狗触发（默认 1200 秒），或调用 `interrupt()` 后用 `retry()` 重试；确认网络稳定后可调小 `streamIdleTimeout` |
| `DISCONNECTED` | 连接已断开，`MANUAL` 策略下等待人工处理 | 见下文「断线后如何恢复」 |

另外，新建会话在调用 `chat()` 之前调用 `await()` 会立即返回，这是正常行为。

### 工具调用没有执行

按以下顺序排查：

1. **工具是否在 `chat()` 之前注册**。首帧的 `available_tools` 在 `chat()` 时生成，之后注册的工具不会出现在已发送的请求中。
2. **工具是否登记了工具定义**。自动供应的工具清单只包含通过 `register(ToolDefinition, ToolHandler)` 登记了工具定义的工具；内置插件经 `BuiltinPlugins` 注册时会同时登记定义。只用 `register(String, ToolHandler)` 登记名称和处理器的工具不会进入这份清单。
3. **权限策略是否允许**。默认的 `READONLY` 策略下，写操作类工具和不在只读白名单内的工具不会提供给模型；`CONFIRM` 策略下写操作会进入审批等待。
4. **请求模式是否为 `ask` 或 `plan`**。这两种模式下写操作类工具被禁用，调用会直接返回错误结果。
5. **协同连接是否在线**。未启用协同时，调用记录会停在等待状态，等待原因为 `origin_offline`。
6. **查看返回给模型的结果**。工具名没有对应处理器时，结果为 `No handler for tool: <名称>`；权限拒绝时结果包含拒绝理由。这些结果可以通过 `ToolExecutionHook.after` 观察。

### chat() 抛出 IllegalStateException

- `Session is already active: <状态>`：上一轮尚未结束。`PAUSED` 和 `WAITING` 下应调用 `resume()` 或 `repeat()`；`DISCONNECTED` 下走恢复流程；`ERROR`、`INTERRUPTED` 下可以调用 `retry()` 或 `repeat()`，或者新建会话。
- `Maximum concurrent executing sessions reached: N`：执行中的会话数达到配额。等待其他会话结束，或调整 `maxSessionConcurrency`。
- `Maximum number of sessions reached: N`：会话注册表已满，由 `newSession()` 抛出。调整 `maxSessions`。
- `Session is closed`：智能体已 `shutdown()`，需要重新构建。

### 断线后如何恢复

1. 可恢复的断线使会话进入 `DISCONNECTED`，`StreamHook.onError` 或 `onClose` 会被调用。不可恢复的错误直接进入 `ERROR`，原因见上文的不可恢复错误列表。
2. `MANUAL` 策略是 `TaiyiAgent` 的默认值。此时 `await()` 返回，由调用方选择：原执行可能仍在进行时用 `attach()` 重接；存在可续跑检查点时用 `resume()`，或用 `executionControl().listResumable(...)` 查询后调用 `resume(checkpoint)`；确认无需继续原执行时用 `retry()`。
3. `AUTO` 策略下 SDK 自动完成上述判断：先尝试重接，再尝试检查点恢复，只有在确认原执行已丢失且没有未确定的工具副作用时才自动启动新执行。自动恢复最多尝试 `recoveryMaxAttempts` 次，失败后会话进入 `ERROR`。
4. 同一检查点在进程内受租约保护，一个会话正在恢复时，另一个会话恢复同一检查点会抛出 `IllegalStateException`。

完整的恢复判定顺序、检查点租约和结果补传机制见 [execution-control.md](execution-control.md)。
