# 快速开始

本篇用五分钟带你跑通第一个程序：从 Java 后台向 TaiyiFlow 平台上的智能体发一条消息，并逐字收到它的流式回复。除了步骤，本篇还解释每一步背后发生了什么，以及第一次运行失败时该查哪里。

## 这个 SDK 解决什么问题

TaiyiFlow 平台上的智能体（Flow）负责"思考"：理解问题、调用模型、决定是否使用工具。Java SDK 让你的 Java 进程成为这个智能体的"手和眼"：发起对话、接收流式输出、在本机执行工具、把结果回传给智能体。

SDK 有两种接入形态，先用下表判断你需要哪一种。

| 对比项 | 主动调用：`TaiyiAgent` | 常驻数字人：`DigitalWorker` |
|---|---|---|
| 谁发起对话 | 你的代码调用 `chat()`，拿到回复后可以立即结束 | 平台派发任务，Java 进程长期在线等待 |
| 进程生命周期 | 随你的应用启停 | 常驻，通常部署为单实例容器 |
| 需要你写什么 | 可选的钩子（Hook）与工具插件 | 身份校验与任务处理两套 SPI |
| 适合的场景 | 业务系统里嵌入智能体能力，例如批量处理、多会话并行、给模型提供本地工具 | 让智能体像一名员工那样接任务、执行、请示审批并回报结果 |

两种形态共用同一套会话、工具与恢复机制。本篇只讲 `TaiyiAgent`，把它跑通之后再读 [digital-worker.md](digital-worker.md)，上手成本会很低。

## 前置条件

| 项 | 要求 | 说明 |
|----|------|------|
| JDK | 编译基线 Java 17；**运行需要 Java 21 或更高** | SDK 的会话读取、事件消费与恢复任务都跑在虚拟线程（Virtual Thread）上，虚拟线程自 Java 21 才正式可用 |
| 构建 | 仓库自带 Maven Wrapper（`./mvnw`） | 不需要在本机安装 Maven |
| 平台 | 可访问的 TaiyiFlow 服务地址 | 形如 `http://localhost:8080`，经网关接入时为 `http://<域名>/taiyi/composer` |
| 凭证 | 有效的 API 密钥（API Key） | 平台签发，`build()` 时不能为空 |
| 智能体标识 | flowId，可选 | 不填时 SDK 在 `build()` 阶段向服务端查询默认 Flow |

验证 JDK 版本：

```bash
java -version    # 输出应为 21 或更高
```

## 引入依赖

SDK 以 Maven 多模块发布，groupId 统一为 `io.taiyiflow`，版本以根 `pom.xml` 为准，当前为 `1.0.0-SNAPSHOT`。你只需要引入用到的模块，其余模块会作为传递依赖自动带入。

### 两种获取方式

方式一，从源码构建并安装到本地仓库：

```bash
git clone git@github.com:snz1dp/taiyiflow-javasdk.git taiyiflow-javasdk
cd taiyiflow-javasdk
./mvnw clean install -DskipTests
```

方式二，在你的 `pom.xml` 中直接声明依赖。当前版本尚未发布到远程仓库，需要先完成方式一，或者由你的组织搭建内部仓库。

### 模块一览

| 模块（artifactId） | 什么时候需要引入 |
|---|---|
| `taiyiflow-sdk-core` | 必选。`TaiyiAgent`、`AgentSession`、四类钩子（Hook）、传输层与协议模型都在这里 |
| `taiyiflow-sdk-plugins` | 希望智能体能在本机执行 Shell、文件、搜索工具时引入；媒体理解、技能、定时、待办、用户交互等工具也在这个模块 |
| `taiyiflow-sdk-browser` | 希望智能体操作浏览器时引入。它对 Playwright 的依赖是 `optional`，不会传递给你，所以必须同时引入 `com.microsoft.playwright:playwright` |
| `taiyiflow-sdk-collaboration` | 需要 `TaiyiAgent` 接收平台反向下发的任务时引入；`core` 已依赖它，一般不必单独声明。它不依赖 `core`，也可以脱离 `TaiyiAgent` 独立使用 |
| `taiyiflow-sdk-worker` | 需要运行数字人 `DigitalWorker` 时引入 |
| `taiyiflow-spring-boot-starter` | 在 Spring Boot 3 项目中希望通过配置文件装配 `TaiyiAgent` 或 `DigitalWorker` 时引入 |

对应的依赖声明：

```xml
<!-- 核心：TaiyiAgent / AgentSession / Hook / 传输层 -->
<dependency>
    <groupId>io.taiyiflow</groupId>
    <artifactId>taiyiflow-sdk-core</artifactId>
    <version>1.0.0-SNAPSHOT</version>
</dependency>

<!-- 可选：本地工具插件（shell / file / search） -->
<dependency>
    <groupId>io.taiyiflow</groupId>
    <artifactId>taiyiflow-sdk-plugins</artifactId>
    <version>1.0.0-SNAPSHOT</version>
</dependency>

<!-- 可选：Playwright 浏览器工具（HEADLESS / REMOTE_CDP）；Playwright 不传递，需同时直接引入 -->
<dependency>
    <groupId>io.taiyiflow</groupId>
    <artifactId>taiyiflow-sdk-browser</artifactId>
    <version>1.0.0-SNAPSHOT</version>
</dependency>
<dependency>
    <groupId>com.microsoft.playwright</groupId>
    <artifactId>playwright</artifactId>
    <version>1.49.0</version>
</dependency>

<!-- 可选：数字人运行时 -->
<dependency>
    <groupId>io.taiyiflow</groupId>
    <artifactId>taiyiflow-sdk-worker</artifactId>
    <version>1.0.0-SNAPSHOT</version>
</dependency>

<!-- 可选：Spring Boot 3 自动装配 -->
<dependency>
    <groupId>io.taiyiflow</groupId>
    <artifactId>taiyiflow-spring-boot-starter</artifactId>
    <version>1.0.0-SNAPSHOT</version>
</dependency>
```

### 模块依赖关系

```mermaid
flowchart BT
    collaboration["taiyiflow-sdk-collaboration<br/>协同 WS 插件"]
    core["taiyiflow-sdk-core<br/>门面 / 会话 / 钩子 / 传输"]
    plugins["taiyiflow-sdk-plugins<br/>内置工具插件"]
    browser["taiyiflow-sdk-browser<br/>浏览器工具（可选）"]
    worker["taiyiflow-sdk-worker<br/>数字人运行时"]
    starter["taiyiflow-spring-boot-starter<br/>Spring Boot 自动装配"]

    collaboration --> core
    core --> plugins
    core --> browser
    plugins --> browser
    core --> worker
    plugins --> worker
    collaboration --> worker
    core --> starter
    plugins --> starter
    worker --> starter
    worker -.->|optional| browser
    starter -.->|optional| browser
```

读图要点（箭头从"被依赖的模块"指向"依赖它的模块"）：

- `collaboration` 不依赖 `core`，而 `core` 依赖 `collaboration`。这意味着只引入 `core` 就已经具备协同能力，只是默认不启用。
- `plugins`、`worker`、`starter` 都依赖 `core`，所以引入其中任何一个都会带上 `core`。
- `browser` 依赖 `core` 与 `plugins`；`worker` 与 `starter` 对 `browser` 的依赖标记为 `optional`，需要浏览器能力时要自己显式引入。

## 配置凭证

示例程序统一从环境变量读取连接信息：

```bash
export TAIYIFLOW_BASE_URL=http://localhost:8080   # 平台地址
export TAIYIFLOW_API_KEY=your-api-key             # API 密钥（API Key）
export TAIYIFLOW_FLOW_ID=your-flow-id             # 可选；缺省使用服务端默认 Flow
```

三个变量的分工：

- `TAIYIFLOW_BASE_URL` 是平台地址。SDK 在其后拼接 `/api/v1/...` 路径，所以只填到域名或网关前缀即可。
- `TAIYIFLOW_API_KEY` 是凭证。SDK 在每个 REST 请求和 WebSocket 握手上以 `Authorization: Bearer` 头发送它。
- `TAIYIFLOW_FLOW_ID` 指定要对话的智能体。不设置时，SDK 在 `build()` 阶段请求 `GET /api/v1/config`，读取其中的 `default_flow_id`。

凭证不要写进代码或提交到仓库。示例程序的做法是在启动前由部署环境注入。

## 五分钟最小示例

下面是一个完整可编译的程序。它与仓库中的 `MinimalExample` 等价。

```java
import io.taiyiflow.sdk.AgentSession;
import io.taiyiflow.sdk.TaiyiAgent;
import io.taiyiflow.sdk.hooks.StreamHook;

public class Demo {
    public static void main(String[] args) throws Exception {
        // 1. 构建智能体实例。一个 TaiyiAgent 绑定一个 Flow。
        //    flowId 为 null 时，build() 会向服务端查询默认 Flow。
        TaiyiAgent agent = TaiyiAgent.builder()
                .baseUrl(System.getenv("TAIYIFLOW_BASE_URL"))  // 必填，为空抛出 "baseUrl is required"
                .apiKey(System.getenv("TAIYIFLOW_API_KEY"))    // 必填，缺失抛出 "apiKey or accessToken is required"
                .flowId(System.getenv("TAIYIFLOW_FLOW_ID"))    // 可选
                .build();

        // 2. 创建会话。每个会话有独立的 session_id 和独立的流连接。
        AgentSession session = agent.newSession();

        // 3. 挂载 StreamHook 接收流式事件。只需覆写关心的回调，其余有默认空实现。
        session.onStream(new StreamHook() {
            @Override
            public void onChunk(String sessionId, String chunk) {
                // 正文在 data.chunk 字段；SDK 已把它取出，这里直接打印即可。
                System.out.print(chunk);
            }

            @Override
            public void onClose(String sessionId, String reason) {
                // 服务端关闭流时触发。reason 是可读的关闭原因。
                System.out.println("\n--- Stream closed: " + reason + " ---");
            }

            @Override
            public void onError(String sessionId, Throwable error) {
                // 连接失败、协议错误等异常走这里。
                System.err.println("Error: " + error.getMessage());
            }
        });

        // 4. 发送消息。chat() 立即返回，不阻塞；回复通过上面的 onChunk 增量推送。
        session.chat("你好，请介绍一下你自己。");

        // 5. 阻塞等待本轮执行结束，然后释放线程池与连接。
        session.await();
        agent.shutdown();
    }
}
```

逐行说明关键点：

- `TaiyiAgent.builder()...build()`：`build()` 会校验参数、解析默认 Flow、创建虚拟线程执行器与 会话管理器（`SessionManager`）。这一步不建立到平台的流连接，只可能发起一次 REST 请求读取默认 Flow。
- `agent.newSession()`：返回 `AgentSession` 接口的实现。此时会话状态是 `IDLE`，尚未连接服务端。
- `session.onStream(...)`：注册会话级钩子。回调在 SDK 的虚拟线程上执行，不要在里面做长时间阻塞操作。
- `session.chat(message)`：返回 `this`，支持链式调用。它把会话状态置为 `CONNECTING`，在虚拟线程上打开流连接并发送首帧。
- `session.await()`：阻塞调用线程，直到本轮执行进入终态（完成、失败、中断）或被冻结（暂停、等待外部结果）。
- `agent.shutdown()`：关闭所有会话、插件与线程池。不调用它，进程会因虚拟线程执行器未关闭而无法退出。

不挂任何钩子也能运行：消息流在内部缓冲，工具调用走默认权限策略。

### 第一次运行时发生了什么

把上面的代码跑起来后，SDK 与平台之间依次发生以下交互：

```mermaid
sequenceDiagram
    autonumber
    participant App as 你的程序
    participant Agent as TaiyiAgent
    participant Session as AgentSession
    participant Platform as TaiyiFlow 平台

    App->>Agent: TaiyiAgent.builder().build()
    alt 未指定 flowId
        Agent->>Platform: GET /api/v1/config
        Platform-->>Agent: default_flow_id / stream_protocol
    end
    Note over Agent: 创建虚拟线程执行器与 SessionManager

    App->>Agent: newSession()
    Agent-->>App: AgentSession（状态 IDLE）

    App->>Session: onStream(StreamHook)
    App->>Session: chat("你好")
    Session->>Session: 状态 CONNECTING
    Session->>Platform: GET /api/v1/config（读取 stream_protocol）
    Platform-->>Session: websocket 或 sse

    alt 协议为 websocket（默认）
        Session->>Platform: WS 握手 /api/v1/run/{flow}/websocket，携带 Bearer 头
        Session->>Platform: 发送首帧（input_value / session_id / run_id / available_tools 等）
    else 协议为 sse
        Session->>Platform: POST /api/v1/run/{flow}/stream，携带 Bearer 头
    end
    Session->>Session: 状态 STREAMING

    loop 流式回复
        Platform-->>Session: message 事件（正文在 data.chunk）
        Session-->>App: StreamHook.onChunk(sessionId, chunk)
        Platform-->>Session: heartbeat 事件（保活，不触发 onChunk）
    end

    Platform-->>Session: close 事件，随后关闭连接
    Session->>Session: 状态 DONE
    Session-->>App: StreamHook.onClose(sessionId, reason)
    Session-->>App: await() 返回
    App->>Agent: shutdown()
```

几个值得知道的机制：

- **协议由服务端决定**。`StreamProtocol` 默认值是 `AUTO`，SDK 通过 `GET /api/v1/config` 的 `stream_protocol` 字段选择 WebSocket 或 SSE；读取失败时回退到 WebSocket。你也可以用 `builder.streamProtocol(...)` 固定协议。
- **WebSocket 失败有兜底**。如果 WebSocket 在首帧发出前就连接失败，SDK 会记录一条 `falling back to SSE` 警告并改用 SSE 重试。这个行为由 `sseFallbackEnabled` 控制，默认开启。
- **首帧承载工具清单**。首帧不仅包含消息，还包含本会话可用的工具定义。智能体据此决定是否调用你本机的工具。`TaiyiAgent` 默认不注册任何本地工具，所以首帧里的 `available_tools` 为空，智能体只用平台侧的能力回答。
- **事件类型有 11 种**。`message` 触发 `onChunk`；`client_tool`、`mcp_tool`、`built_in` 表示智能体请求调用工具；`error` 与 `close` 表示异常与结束。完整列表见 [protocol.md](protocol.md)。
- **流空闲有看门狗**。默认 1200 秒内没有收到任何事件，会话会以 `Stream idle watchdog timed out` 进入错误处理。可用 `builder.streamIdleTimeout(...)` 调整，设为 0 表示关闭。
- **客户端标识自动生成**。未显式指定 `clientId` 时，SDK 在 `~/.taiyiflow/client-id` 生成并持久化一个客户端标识，后续运行复用它。

### 运行仓库里的示例

仓库的 `taiyiflow-sdk-examples` 模块包含与上面等价的 `MinimalExample`。在仓库根目录执行：

```bash
./mvnw -pl taiyiflow-sdk-examples -am compile exec:java \
    -Dexec.mainClass=io.taiyiflow.sdk.examples.MinimalExample
```

> 注意：examples 模块未配置默认 mainClass，必须通过 `-Dexec.mainClass` 指定示例类。

全部 13 个示例的说明见 [examples.md](examples.md)。

## 注册本地工具插件

默认情况下智能体无法操作你的本机。如果希望它读写文件、执行命令或搜索代码，需要引入 `taiyiflow-sdk-plugins` 并注册工具：

```java
import io.taiyiflow.sdk.plugins.BuiltinPlugins;
import java.nio.file.Path;
import java.util.List;

// 全量注册：shell（含后台进程及别名）+ file + search，共 21 个工具
BuiltinPlugins.registerAll(
        agent.getPluginManager(),
        Path.of("/tmp/taiyiflow-sandbox"),   // 沙盒根目录
        List.of("ls", "cat", "echo"));       // shell 命令白名单

// 或只读注册：search / grep / glob_files / search_files / read_file / list_files，共 6 个工具
BuiltinPlugins.registerReadOnly(agent.getPluginManager(), Path.of("/tmp/taiyiflow-sandbox"));
```

注册发生在 `build()` 之后、`chat()` 之前。工具定义随首帧发给服务端，智能体看到清单后才会决定调用。

安全默认：

- shell 白名单按**分词后第一个词元（token）精确匹配**，命令不经系统 shell 解析；白名单为空则拒绝一切命令。
- 文件与搜索工具的路径被限制在沙盒根目录内，含符号链接逃逸校验。
- 默认权限策略 `PermissionPolicy.READONLY`：只读工具放行，写操作工具（shell、write_file、file_edit 等）直接拒绝。需要执行写操作时改用 `CONFIRM`（进入审批）或 `AUTO`（全放行），详见 [hooks.md](hooks.md)。

这意味着即使调用了 `registerAll`，在默认策略下智能体也只能使用 21 个工具中的只读部分。写操作需要你显式提升权限档位。

### `ask_user` 的交付边界

`ask_user` 需要业务显式实现并注入 `UserInteractionHandler`，再调用 `BuiltinPlugins.registerAskUser(agent.getPluginManager(), handler)`；缺省或传入 `null` 时不注册并记录 WARN，不属于开箱能力，也不会生成模拟答复。examples 的 `ConsoleUserInteractionHandler` 是控制台参考实现；生产环境可将其替换为回调到业务 UI、工单或其他可信交互通道的实现。

## 常用 Builder 参数

| 参数 | 默认值 | 说明 |
|---|---|---|
| `baseUrl(String)` | 无，必填 | 平台地址，为空抛出 `baseUrl is required` |
| `apiKey(String)` | 无，必填 | 静态凭证；缺失抛出 `apiKey or accessToken is required` |
| `accessToken(Supplier<String>)` | 无 | 动态凭证，每次请求时读取，适合会过期的令牌 |
| `flowId(String)` | 无 | 指定智能体；不填则使用服务端默认 Flow |
| `useServerDefaultFlow()` | 未开启 | 与 `flowId` 互斥，同时设置抛出 `flowId and useServerDefaultFlow are mutually exclusive` |
| `clientId(String)` | 自动生成 | 客户端标识，缺省从 `~/.taiyiflow/client-id` 读取或创建 |
| `deviceId(String)` | 无 | 设备标识 |
| `maxSessions(int)` | 100 | 单个 `TaiyiAgent` 可同时持有的会话数上限 |
| `maxSessionConcurrency(Integer)` | 服务端配额 | 同时**执行中**的会话数上限；默认读取服务端 `/config` 的 `client_max_session_concurrency` |
| `streamProtocol(StreamProtocol)` | `AUTO` | 固定为 `WEBSOCKET` 或 `SSE`，或交给服务端决定 |
| `sseFallbackEnabled(boolean)` | `true` | WebSocket 首帧前连接失败时是否回退到 SSE |
| `connectTimeout(Duration)` | 10 秒 | 建立连接的超时 |
| `requestTimeout(Duration)` | 30 秒 | 单次 REST 请求的超时 |
| `streamIdleTimeout(Duration)` | 1200 秒 | 流空闲看门狗，0 表示关闭 |
| `permissionPolicy(PermissionPolicy)` | `READONLY` | 权限档位：`READONLY`、`CONFIRM`、`AUTO` |
| `permissionTimeout(Duration)` | 300 秒 | `CONFIRM` 档下等待审批的时长，取值范围 0 或 10 到 6000 秒 |
| `recoveryPolicy(RecoveryPolicy)` | `MANUAL` | 断线后的恢复策略；`AUTO` 会自动尝试续跑 |
| `onStream` / `onToolExecution` / `onPermission` / `onLifecycle` | 空 | 全局钩子，对该实例的所有会话生效 |
| `enableCollaboration()` | 未开启 | 启动协同 WebSocket，接收平台反向下发的任务 |

完整列表与每个参数的边界见 [agent-and-session.md](agent-and-session.md)。

## 下一步去哪

- 多会话并行、Builder 全量配置：[agent-and-session.md](agent-and-session.md)
- 工具接管与审批：[hooks.md](hooks.md)
- 内置工具清单、沙盒与命令白名单：[plugins.md](plugins.md)
- 技能目录、供应与显式选择：[skills.md](skills.md)
- 暂停、重试、断线恢复：[execution-control.md](execution-control.md)
- 让 Java 进程成为常驻数字员工：[digital-worker.md](digital-worker.md)
- Spring Boot 集成：[spring-boot.md](spring-boot.md)
- 协议字段与事件类型：[protocol.md](protocol.md)

## 第一次运行失败怎么排查

下表按"你看到的现象"组织。异常文案取自源码，可以在日志或 `onError` 回调中按原文搜索。

| 现象 | 原因 | 处理 |
|---|---|---|
| `IllegalArgumentException: baseUrl is required` | `baseUrl` 为 null 或空白 | 设置 `TAIYIFLOW_BASE_URL`，并确认它传到了 `builder.baseUrl(...)` |
| `IllegalArgumentException: apiKey or accessToken is required` | 既没有调用 `apiKey(...)` 也没有调用 `accessToken(...)` | 设置 `TAIYIFLOW_API_KEY`；或改用 `accessToken(Supplier)` 提供动态令牌 |
| `IllegalArgumentException: Unable to resolve the server default flow` | 未指定 `flowId`，且 `GET /api/v1/config` 请求失败或响应里没有 `default_flow_id` | 检查平台地址与网络；或显式设置 `TAIYIFLOW_FLOW_ID`。异常的 cause 里有底层错误，例如 `REST error 401` |
| `IllegalArgumentException: flowId and useServerDefaultFlow are mutually exclusive` | 同时设置了 `flowId` 和 `useServerDefaultFlow()` | 二者只保留一个 |
| `IllegalArgumentException: Permission timeout must be 0 or between 10 and 6000 seconds` | `permissionTimeout` 超出允许范围 | 调整为 0，或 10 到 6000 秒之间的值 |
| `IllegalArgumentException: maxSessionConcurrency must be >= 0` | 并发上限传了负数 | 传 0 或正数；`null` 表示交给服务端配额 |
| 启动时报 `Unsupported class file major version` 一类错误 | 编译或运行使用的 JDK 低于 SDK 要求 | SDK 以 Java 17 编译，但运行时使用虚拟线程。编译用 JDK 17 或更高，运行用 JDK 21 或更高 |
| `onError` 收到 `java.net.ConnectException`，日志有 `Connection refused` | 平台地址不可达，或端口写错 | 用 `curl <TAIYIFLOW_BASE_URL>/api/v1/config` 验证地址；经网关时确认包含 `/taiyi/composer` 前缀 |
| `onError` 收到 `REST error 401`，或 close 原因为 `Authentication failed` | 凭证缺失、过期或格式不对 | 重新获取 API Key；确认发送的是 `Bearer` 头且没有多余空白 |
| `onError` 收到 `REST error 403`，或 close 原因为 `Permission, quota, or model key denied` | 凭证有效但没有访问该 Flow 的权限，或配额已用尽 | 在平台侧核对凭证权限与配额 |
| close 原因为 `Flow not found or unavailable` | flowId 不存在，或该 Flow 已下线 | 核对 `TAIYIFLOW_FLOW_ID`；不设置则以服务端默认 Flow 为准 |
| close 原因为 `First frame timeout or invalid request` | WebSocket 建连后 10 秒内没有发出合法首帧，通常是本地准备首帧时出错 | 查看 SDK 日志中 `Unable to prepare first-frame tool definitions` 一类的异常及其 cause |
| close 原因为 `Invalid WebSocket endpoint path` | 平台地址后拼接的路径不正确，常见于多写或少写了网关前缀 | `TAIYIFLOW_BASE_URL` 只填到域名或网关前缀，SDK 自己追加 `/api/v1/run/{flow}/websocket` |
| 日志出现 `falling back to SSE for session` | WebSocket 在首帧前连接失败，SDK 自动改用 SSE | 这是一条警告而非错误。如果之后正常收到回复，说明网关不支持 WebSocket 升级；可以用 `builder.streamProtocol(StreamProtocol.SSE)` 固定协议，避免每次先失败一次 |
| 日志出现 `WebSocket connection failed` 且随后 `onError` | SSE 回退也已关闭或同样失败 | 检查网关是否同时拦截了 WebSocket 与 `POST /api/v1/run/{flow}/stream` |
| 长时间没有输出，最后 `onError` 收到 `Stream idle watchdog timed out` | 1200 秒内没有收到任何流事件 | 检查平台侧执行是否卡住；长时间静默的模型可适当调大 `streamIdleTimeout` |
| `onError` 收到 `Agent error: ...` | 服务端通过 `error` 事件报告了执行错误，冒号后是服务端给出的原因 | 根据服务端原因处理，常见的是模型配置缺失或上游调用失败 |
| `onError` 收到 `LicenseExpiredException` | 平台许可证已过期或尚未生效 | 联系平台管理员续期；这类错误不会自动恢复 |
| `IllegalStateException: Session is already active: STREAMING` | 在上一轮尚未结束时再次调用 `chat()` | 先 `await()` 等待结束，或为并行的对话分别创建会话 |
| `IllegalStateException: Maximum number of sessions reached: 100` | 同一 `TaiyiAgent` 持有的会话数超过 `maxSessions` | 复用会话，或通过 `builder.maxSessions(...)` 调大上限 |
| `IllegalStateException: Maximum concurrent executing sessions reached: N` | 同时执行的会话数超过服务端配额或 `maxSessionConcurrency` | 等待其他会话完成后再发起，或与平台管理员确认配额 |
| `IllegalStateException: No handler for tool: <name>` 出现在工具结果里 | 首帧声明了工具，但本地没有注册对应的处理器 | 确认在 `chat()` 之前完成了 `BuiltinPlugins.registerXxx(...)` |
| 工具结果为 `只读模式禁止执行该工具 (<name>)` 或 `只读模式仅允许白名单内的只读工具 (<name>)，可通过显式 allow 规则豁免` | 工具属于写操作或不在只读白名单内，而当前策略是 `READONLY` | 改用 `permissionPolicy(CONFIRM)` 或 `AUTO`，或通过 `permissionSettings(...)` 为该工具添加 allow 规则，详见 [hooks.md](hooks.md) |
| 智能体不调用本机工具 | 没有注册工具，或注册了但被权限策略拒绝 | 确认调用了 `registerAll` 或 `registerReadOnly`；查看工具结果里的拒绝原因 |
| 程序打印完回复后不退出 | 没有调用 `agent.shutdown()`，虚拟线程执行器仍在运行 | 在 `finally` 块中调用 `agent.shutdown()` |

排查的一般顺序：先看 `onError` 或 `onClose` 给出的原因；再按原因对照上表；最后在 SDK 日志中搜索 `Session <sessionId>` 前缀的行，那里记录了会话从建连到结束的每一步。
