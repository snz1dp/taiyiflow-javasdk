# MCP 接入

模型上下文协议（MCP，Model Context Protocol）是一套让智能体调用外部工具的开放标准。工具提供方按协议实现一个 MCP 服务器，调用方通过 JSON-RPC 请求获取工具列表并调用工具。本文说明 Java SDK 如何作为 MCP 客户端，把 MCP 服务器上的工具接入本地智能体，以及如何管理平台侧登记的 MCP 服务器。需要给模型接入一个现成的工具服务器时阅读本文。工具注册后的权限判定见 [hooks.md](hooks.md)，SDK 内置工具与自定义工具的写法见 [plugins.md](plugins.md)，工具调用在对话流中的位置见 [protocol.md](protocol.md)。

## MCP 是什么

### 三个角色

一次 MCP 调用涉及三个角色。

- **MCP 服务器**提供工具。每个工具有名称、说明和一段描述参数结构的 JSON Schema。
- **MCP 客户端**连接服务器，先完成初始化握手，再请求工具列表，最后按名称调用工具。SDK 中的 `McpToolClient` 与 `StdioMcpClient` 扮演这个角色。
- **平台智能体**决定何时调用哪个工具。它通过对话流发出工具调用事件，SDK 在本地执行并把结果回传。

协议的基础消息是 JSON-RPC 2.0。客户端首先发送 `initialize` 请求并声明协议版本，随后发送 `notifications/initialized` 通知，之后才能发送 `tools/list` 与 `tools/call`。SDK 声明的协议版本是 `2025-03-26`，客户端信息固定为 `taiyiflow-javasdk` 1.0.0。

### 接入后工具如何到达模型

SDK 把每个 MCP 工具注册为 `PluginManager` 中的一个工具处理器，注册名为 `c_{server}_{tool}`。其中 `server` 是接入时给服务器起的短名，`tool` 是 MCP 服务器返回的工具名。例如短名 `weather` 下的工具 `lookup` 注册为 `c_weather_lookup`。

注册之后，MCP 工具与内置工具走同一条路径：权限判定、工具执行钩子、并发控制、取消与结果回传。对话流中的 `client_tool`、`mcp_tool`、`built_in` 三种事件都会触发这条路径，SDK 按事件中的工具名查找已注册的处理器。

### 什么时候用 MCP

| 场景 | 应选方式 | 原因 |
|------|---------|------|
| 操作文件、执行命令、搜索工作区 | 内置工具，见 [plugins.md](plugins.md) | 已带沙盒、白名单与权限分类 |
| 工具逻辑由本应用自己实现 | 自定义工具，见 [plugins.md](plugins.md) | 直接写 Java 方法，无需额外进程 |
| 已有按 MCP 实现的工具服务器，或希望多个应用共享同一套工具 | MCP 接入 | 复用现成实现，工具升级不需要改动应用 |
| 把模型的操作规范写成说明 | 技能，见 [skills.md](skills.md) | 技能提供知识，不提供执行能力 |

MCP 的代价是每次调用多了一跳：工具调用要经过 MCP 服务器，stdio 形态还要多启动一个本地进程。工具逻辑简单且只在本应用使用时，自定义工具更直接。

### 两种传输形态

SDK 支持两种 MCP 传输方式，它们的协议消息相同，区别在于消息走哪里。

| | Streamable HTTP | stdio |
|---|----------------|-------|
| 服务器位置 | 远程，通过 HTTP 访问 | 本机，由 SDK 启动子进程 |
| 消息载体 | HTTP `POST`，响应为 JSON 或服务器推送事件（SSE） | 子进程的标准输入与标准输出，每行一个 JSON-RPC 消息 |
| 对应类 | `McpToolClient` | `StdioMcpManager` 与 `StdioMcpClient` |
| 认证方式 | 附加请求头 | 启动参数与白名单内的环境变量 |
| 适用场景 | 团队共享的远程 MCP 服务，需要集中认证 | 没有网络端点的本地工具，或要求凭证不出本机 |

```mermaid
flowchart LR
    M["平台智能体"] -->|"工具调用事件"| S["SDK<br/>PluginManager"]
    S --> H1["c_weather_lookup<br/>McpToolClient"]
    S --> H2["c_local_probe<br/>StdioMcpManager"]
    H1 -->|"HTTP POST<br/>JSON-RPC"| R["远程 MCP 服务器"]
    H2 -->|"子进程标准输入<br/>每行一个 JSON-RPC"| P["本地 MCP 子进程"]
    R -.->|"JSON 或 SSE 响应"| H1
    P -.->|"标准输出"| H2
    H1 --> S
    H2 --> S
    S -->|"结果回传 REST 接口"| M
```

## 上手

### 接入 Streamable HTTP 服务器

下面的示例接入一个远程 MCP 服务器，并让模型可以看到并调用它的工具。

```java
PluginManager plugins = agent.getPluginManager();

// 第一个参数是 MCP 端点；第二个参数同时作为连接超时与每个请求的超时，没有默认值
// 第三个参数是附加请求头，可省略
McpToolClient weather = new McpToolClient(
    "https://mcp.example.com/mcp",
    Duration.ofSeconds(30),
    Map.of("Authorization", "Bearer " + token));

// 首次调用时完成初始化握手，然后请求工具列表
for (McpToolClient.McpTool tool : weather.listTools()) {
    String registeredName = "c_weather_" + tool.name();        // 注册名固定为 c_{server}_{tool}
    ToolDefinition definition = new ToolDefinition(
        registeredName,
        tool.description() == null ? tool.name() : tool.description(), // 工具定义要求说明非空
        tool.inputSchema());                                        // MCP 返回的参数结构，必须是 JSON 对象
    plugins.register(definition, call ->
        ToolResult.success(call.getId(),
            weather.callTool(tool.name(), call.getArguments())));  // 把模型给出的参数原样转给 MCP 服务器
}
```

示例中有两点需要解释。

- `registerTools("weather", plugins)` 是一个便捷方法，它只注册处理器并返回注册名列表，不注册工具定义。只按名称注册的工具不会进入发给模型的工具清单，因此要让模型调用 MCP 工具，需要像上例那样为每个工具附带 `ToolDefinition`。
- 工具定义的名称必须与处理器名称一致，并且保留 `c_` 前缀。SDK 组装首帧时，`c_` 开头的名称原样进入 `available_tools`，其他名称会被加上 `c_local_` 前缀。名称不一致时，模型调用会找不到处理器。

### 接入 stdio 服务器

stdio 形态会启动本地子进程，因此先要定义安全策略，再描述服务器配置。

```java
// 策略绑定一个工作区目录。命令与环境变量默认全部拒绝，必须逐项放行
StdioMcpPolicy policy = StdioMcpPolicy.builder(workspace)
    .allowCommand("python3")                  // 允许启动的解释器
    .allowEnvironment("MCP_SERVER_TOKEN")     // 允许传给子进程的环境变量名
    .build();

// 第二个参数是单个请求的超时，必须为正数
StdioMcpManager stdio = new StdioMcpManager(policy, Duration.ofSeconds(30));

// 命令、参数与要注入的环境变量。环境变量名必须在策略的白名单内
StdioMcpServerConfig config = StdioMcpServerConfig.of(
    "python3", List.of("-u", "server.py"),
    Map.of("MCP_SERVER_TOKEN", token));

List<String> names = stdio.registerTools("local", config, plugins);   // 注册名形如 c_local_<tool>
```

`registerTools` 同样只注册处理器。要让模型调用这些工具，调用 `stdio.listTools(config)` 取得工具列表，再按上一节的方式为每个工具注册 `ToolDefinition`。

## 参考

### McpToolClient

`McpToolClient` 位于 `io.taiyiflow.sdk.transport.mcp` 包。

| 方法 | 说明 |
|------|------|
| `McpToolClient(String serverUrl, Duration timeout)` | 创建客户端，不带附加请求头 |
| `McpToolClient(String serverUrl, Duration timeout, Map<String, String> headers)` | 创建客户端，每次请求附带 `headers` 中的请求头 |
| `List<McpTool> listTools()` | 返回工具列表，首次调用前完成初始化 |
| `JsonNode callTool(String toolName, JsonNode arguments)` | 调用工具，`arguments` 为 `null` 时发送空对象 |
| `List<String> registerTools(String serverName, PluginManager pluginManager)` | 为每个工具注册处理器，返回注册名列表 |
| `String getSessionId()` | 返回服务器最近下发的会话标识，尚未收到时为 `null` |

约束与默认值如下。

- `timeout` 没有默认值。它同时用作 TCP 连接超时与单个 HTTP 请求的超时。
- `serverName` 为 `null` 或空白时抛出 `IllegalArgumentException`，消息为 `serverName is required`。
- `McpTool` 是记录类型，包含 `name`、`description`、`inputSchema` 三个字段。工具缺少 `name` 时解析抛出异常，缺少 `description` 时该字段为 `null`。
- 客户端固定使用 HTTP/1.1，避免与只支持 HTTP/1.1 的网关协商升级失败。
- 每个请求携带 `Content-Type: application/json` 与 `Accept: application/json, text/event-stream`，并携带附加请求头。

### StdioMcpManager 与 StdioMcpClient

`StdioMcpManager` 管理多个 stdio 子进程，并按配置复用进程。

| 方法 | 说明 |
|------|------|
| `StdioMcpManager(StdioMcpPolicy policy, Duration requestTimeout)` | 创建管理器。`requestTimeout` 必须为正数，否则抛出 `IllegalArgumentException` |
| `List<McpTool> listTools(StdioMcpServerConfig config)` | 启动或复用对应子进程，返回工具列表 |
| `JsonNode callTool(StdioMcpServerConfig config, String toolName, JsonNode arguments, Cancellation cancellation)` | 调用工具，`cancellation` 可为 `null` |
| `List<String> registerTools(String serverName, StdioMcpServerConfig config, PluginManager pluginManager)` | 为每个工具注册处理器，并把管理器登记为 `PluginManager` 的可关闭资源 |
| `void close()` | 关闭全部子进程。管理器实现了 `AutoCloseable` |

注册的处理器的类型是 `ContextualToolHandler`，执行时可以拿到会话上下文与取消信号。

### StdioMcpServerConfig 的三种创建方式

```java
// 1. 直接构造
StdioMcpServerConfig.of(command, args, env);
StdioMcpServerConfig.of(command, args, env, cwd);   // cwd 位于工作区内，可以是相对路径

// 2. 解析字符串
StdioMcpServerConfig.parse("stdio://python3 -u server.py");
StdioMcpServerConfig.parse("data:application/json;base64,...");

// 3. 解析后端返回的 JSON 配置
StdioMcpServerConfig.fromJson(jsonNode);
```

**直接构造。** `command` 为空白时抛出 `IllegalArgumentException`。`args` 与 `env` 为 `null` 时按空处理。`cwd` 可以是相对路径，相对路径按策略的工作区目录解析。

**解析字符串。** 只接受两种前缀，其他输入抛出 `IllegalArgumentException`，消息为 `Stdio MCP configuration must use stdio:// or data:`。

- `stdio://` 后面是一条命令行。SDK 只按 Unicode 空白拆分，不经过系统 shell，也不解释引号与转义。因此参数中不能包含空格。
- `data:` 后面是 JSON 配置。元数据部分含有 `base64` 时按 Base64 解码，否则按百分号编码解码。解码得到的 JSON 与下文的字段规则相同。

**解析 JSON。** 配置必须是 JSON 对象，字段如下。

| 字段 | 说明 |
|------|------|
| `command` | 启动命令，最高优先级 |
| `args` | 参数列表，必须是数组，每项按文本读取 |
| `env` | 环境变量，必须是对象，每项按文本读取 |
| `cwd` | 工作目录 |
| `server_url`、`url`、`stdio` | 没有 `command` 时的回退字段，依次检查，取第一个非空值交给字符串解析 |

字段优先级是 `command` 最高。缺少 `command` 时，SDK 依次查找 `server_url`、`url`、`stdio`，并把同一对象中的 `env` 作为环境变量传给解析结果。四个字段都没有时抛出 `IllegalArgumentException`，消息为 `Stdio MCP command is required`。

### StdioMcpPolicy 的配置项

策略通过 `StdioMcpPolicy.builder(workspace)` 创建。`workspace` 是工作区目录，不能为 `null`。

| Builder 方法 | 默认值 | 说明 |
|---------------|--------|------|
| `allowCommand(String)` | 空，全部拒绝 | 命令白名单，按命令名精确匹配，可多次调用 |
| `allowEnvironment(String...)` | 空，全部拒绝 | 显式环境变量白名单。配置的 `env` 中出现不在白名单内的变量名时校验失败 |
| `trustServerConfig()` | 未开启 | 配置来自可信来源（如平台自己的服务定义）时开启，命令与环境变量免白名单；参数上限与工作目录检查仍然生效 |
| `inheritedEnvironment(Set<String>)` | `HOME, LOGNAME, PATH, SHELL, TERM, USER` | 从当前进程继承的环境变量名，可进一步收敛 |
| `maxServers(int)` | `16` | 同时存在的子进程数上限，必须为正数 |
| `maxArguments(int)` | `64` | 参数个数上限，必须为正数 |
| `maxArgumentChars(int)` | `16,384` | 单个参数的字符数上限，必须为正数 |
| `maxFrameChars(int)` | `1,048,576` 个字符 | 单行协议消息的字符数上限，必须为正数 |
| `outputTailChars(int)` | `65,536` | 进程输出尾部保留的字符数，必须为正数 |
| `maxLifetime(Duration)` | `30` 分钟 | 子进程的最长存活时间，必须为正数 |
| `stopTimeout(Duration)` | `2` 秒 | 关闭进程时等待其退出的时间，不能为负数，允许为 0 |

上面的数值限制在调用 Builder 方法时立即检查，不满足时抛出 `IllegalArgumentException`。

策略在每次启动子进程前执行 `validate(config)`，校验顺序与失败消息如下。

| 校验项 | 失败时的消息 |
|--------|-------------|
| 命令在白名单内（开启 `trustServerConfig()` 时跳过） | `Stdio MCP command is not allowed` |
| 参数个数与长度不超限 | `Stdio MCP argument limits exceeded` |
| 配置的环境变量名都在白名单内（开启 `trustServerConfig()` 时跳过） | `Stdio MCP environment variable is not allowed: <变量名>` |
| 工作目录可访问、是目录，且真实路径位于工作区内 | `Stdio MCP cwd escapes its workspace` 或 `Stdio MCP cwd is not accessible` |

工作目录的解析规则是：配置了 `cwd` 时使用它，否则使用策略的工作区目录。相对路径按工作区目录解析。校验使用 `toRealPath()` 取真实路径，因此符号链接指向工作区外部时同样被拒绝。

### 服务端 MCP 注册管理

`agent.mcpServers()` 返回 `McpClient`，用于管理登记在平台上的 MCP 服务器。它与前文的本机接入相互独立：`McpClient` 只负责平台记录的增删改查，不会在本地建立到 MCP 服务器的连接。

| 方法 | HTTP 请求 | 说明 |
|------|-----------|------|
| `list(flowId, clientType)` | `GET /api/v1/agents/mcp/servers` | 查询参数为 `flow_id` 与 `client_type` |
| `create(configJson)` | `POST /api/v1/agents/mcp/servers` | 登记一个服务器 |
| `update(serverId, configJson)` | `POST /api/v1/agents/mcp/servers/{id}` | 更新配置 |
| `setEnabled(serverId, enabled)` | `POST /api/v1/agents/mcp/servers/{id}/status` | 表单字段 `enabled` 取 `true` 或 `false` |
| `delete(serverId)` | `DELETE /api/v1/agents/mcp/servers/{id}` | 删除记录 |

数字人的受控子任务通过 `SubtaskMcpResolver` 按名称解析当前身份可用的 MCP 配置，见 [digital-worker.md](digital-worker.md)。

## 机制与深度

### Streamable HTTP 的调用时序

`McpToolClient` 不保存长连接。每个 JSON-RPC 消息是一次独立的 HTTP `POST`，服务器通过响应头 `Mcp-Session-Id` 关联多次请求。

```mermaid
sequenceDiagram
    participant A as 应用或工具处理器
    participant C as McpToolClient
    participant S as MCP 服务器

    A->>C: listTools() 或 callTool(...)
    C->>C: 已初始化则跳过握手
    C->>S: POST initialize
    S-->>C: result 与响应头 Mcp-Session-Id
    C->>C: 记录会话标识
    C->>S: POST notifications/initialized
    S-->>C: 2xx，无消息体
    C->>S: POST tools/list 或 tools/call，携带 Mcp-Session-Id
    S-->>C: JSON 或 SSE 响应
    C->>C: 按请求 id 匹配响应
    C-->>A: 工具列表或调用结果
```

几个设计选择值得说明。

- **懒初始化。** 构造客户端时不访问网络。首次调用 `listTools()` 或 `callTool()` 时才发送 `initialize` 与 `notifications/initialized`，成功后置位初始化标志。之后的调用直接发送业务请求。
- **方法级串行。** `listTools()` 与 `callTool()` 都是 `synchronized` 方法。同一个客户端实例上的请求排队执行，请求 id 单调递增。
- **响应格式兼容。** 响应的 `Content-Type` 含有 `text/event-stream` 时，SDK 逐行查找 `data:` 开头的行，解析 JSON 并匹配请求 id，取最后一条匹配的消息。没有匹配项时抛出 `McpException`，消息为 `MCP SSE response has no matching JSON-RPC id`。响应为普通 JSON 时直接解析，id 不一致则抛出 `MCP response id does not match request`。
- **会话标识只跟踪，不创建。** 服务器在任一响应中返回 `Mcp-Session-Id` 时，客户端记录并在后续请求中带回。客户端不主动生成会话标识。

### stdio 的进程生命周期

stdio 形态把每个 MCP 服务器实现为一个子进程。SDK 向其标准输入写入 JSON-RPC 消息，每条消息占一行，并从标准输出按行读取响应。

```mermaid
sequenceDiagram
    participant A as 应用或工具处理器
    participant M as StdioMcpManager
    participant P as StdioMcpClient
    participant O as 子进程

    A->>M: listTools(config) 或 callTool(config, ...)
    M->>M: 策略校验并计算配置的缓存键
    alt 缓存中没有存活实例
        M->>P: 创建客户端
        P->>O: 启动子进程，清空环境后注入白名单变量
        P->>P: 登记最长存活时间的定时任务
    end
    M->>P: 转发请求
    P->>O: 写入 initialize
    O-->>P: 一行 JSON-RPC 响应
    P->>O: 写入 notifications/initialized
    P->>O: 写入 tools/list 或 tools/call
    O-->>P: 一行 JSON-RPC 响应
    P-->>M: 结果
    M-->>A: 结果
```

生命周期中的关键规则如下。

- **按配置复用进程。** 管理器把配置规范化为 `command`、`args`、按名称排序的 `env` 与 `cwd` 四项，计算 SHA-256 得到缓存键。缓存键相同的请求共用一个子进程。两个相同配置的首次请求并发到达时，只启动一个进程。
- **进程终止后自动清理。** 进程退出、协议帧非法或实例被关闭时，管理器从缓存中移除该实例。下一次调用会重新启动进程并重新握手。
- **最长存活时间。** 子进程启动后开始计时，到达 `maxLifetime` 时被关闭。这是一项防泄漏措施，避免长期闲置的进程一直占用资源。到达时限时仍在执行的请求会收到关闭错误。
- **数量上限。** 存活实例数达到 `maxServers` 时，创建新实例抛出 `IllegalStateException`，消息为 `Stdio MCP server limit exceeded`。复用已有实例，或替换同一缓存键下已关闭的实例，不受此限制。

### stdio 的环境变量与优先级

子进程的环境变量不继承父进程的全部内容。`ProcessBuilder` 的环境先被清空，再按下面的顺序填充。

1. 继承变量。对 `inheritedEnvironment` 中的每个名称，读取当前进程的同名环境变量，存在时写入。
2. 显式变量。写入配置的 `env` 中名称位于 `allowEnvironment` 白名单内的变量。

两个来源出现同名变量时，显式变量覆盖继承变量。配置中出现不在白名单内的变量名不会静默丢弃，而是在启动前的策略校验中直接失败。这样设计的目的是让配置错误尽早暴露，而不是让子进程在缺少凭证的情况下运行。

敏感环境变量只存在于配置对象与子进程内存中。配置的 `toString()` 只输出参数个数与变量个数，不输出值。SDK 不把环境变量写入运行状态目录、能力快照或日志。

### 超时、取消与失败时的行为

两种形态对失败的处理有一致之处，也有差异。

| 情形 | Streamable HTTP | stdio |
|------|-----------------|-------|
| 请求超时 | 抛出 `java.net.http.HttpTimeoutException` | 抛出 `McpException`，消息为 `MCP <method> timed out` |
| 服务器返回错误 | HTTP 状态码大于等于 400 时抛出 `MCP HTTP error <状态码>`；JSON-RPC 含 `error` 时抛出 `MCP <method> failed: <message>` | 抛出 `McpException`，消息为 `MCP request failed: <message>` |
| 响应缺少 `result` | `MCP <method> response has no result` | `MCP response has no result` |
| 工具调用被取消 | 不响应取消信号，请求继续等待直到返回或超时 | 等待被中断，抛出 `McpException`，消息为 `MCP <method> was cancelled` |
| 工具调用的最终结果 | 处理器抛出的异常由 `PluginManager` 捕获，转为失败的 `ToolResult` | `McpException` 在处理器内转为失败的 `ToolResult`，其他异常由 `PluginManager` 捕获并转为失败的 `ToolResult` |

补充说明三点。

- stdio 形态的注册处理器是 `ContextualToolHandler`。会话取消时，取消信号传递给正在等待的请求，该请求的等待立即结束，待处理请求表随之清理。
- 两种形态都不会自动重试 `tools/call`。工具可能有副作用，重放请求可能造成重复操作。失败的结果返回给平台，由平台智能体决定下一步。
- Streamable HTTP 客户端在初始化成功后不再重新握手。服务器使会话失效并返回 404 时，客户端抛出 `MCP HTTP error 404`，需要重建 `McpToolClient`。

## 边界与限制

- `registerTools` 只注册处理器。要让模型看到并调用 MCP 工具，必须另外注册 `ToolDefinition`，名称与处理器一致并保留 `c_` 前缀。
- 默认的 `READONLY` 权限档位采用只读白名单，`c_` 开头的 MCP 工具不在白名单内，既不会出现在工具清单中，也会在权限判定时被拒绝。使用 MCP 工具前需要调整档位或添加放行规则，见 [hooks.md](hooks.md)。
- Streamable HTTP 只实现了工具相关的三个方法，不支持服务端主动推送的通知，不发送关闭会话的 `DELETE` 请求，也不处理 `tools/list` 的分页。工具列表一次读取完毕。
- Streamable HTTP 不响应取消。工具调用会阻塞到服务器返回或超时，超时时间由构造时传入的 `timeout` 决定。
- Streamable HTTP 的附加请求头适用于简单场景。令牌需要定期刷新时，应重建客户端，或在调用前通过新的实例发起请求。
- stdio 形态的 `stdio://` 字符串不支持带空格的参数，也不支持引号。参数复杂时使用 `of(...)` 直接构造或 `fromJson(...)`。
- stdio 形态的标准输出只接受每行一个 JSON-RPC 消息。标准输出中混入日志会触发协议帧错误，子进程随后被关闭。标准错误输出被读取后丢弃，不写入日志。
- stdio 子进程默认只能访问白名单内的命令与环境变量。这缩小了子进程被滥用的影响范围，但不是操作系统级的沙箱，子进程仍以当前账号的权限运行。开启 `trustServerConfig()` 后这两项白名单不再生效，只应在配置来自可信来源时使用。
- MCP 工具的参数结构来自服务器。SDK 原样转发给模型，不校验也不改写。
- `McpClient` 管理的是平台记录，不会在本地建立连接，也不影响已经注册的本地处理器。

## 常见问题排查

### 模型看不到 MCP 工具

现象是对话中模型从不调用 MCP 工具。

原因一：只调用了 `registerTools`，没有注册 `ToolDefinition`。只按名称注册的工具不进入首帧的工具清单。按「上手」一节的示例为每个工具注册定义。

原因二：默认权限档位为 `READONLY`。该档位只向模型提供只读白名单内的工具，`c_` 开头的工具被过滤。调整档位或添加放行规则。

原因三：工具的 `inputSchema` 不是 JSON 对象，或 `description` 缺失。`ToolDefinition` 的构造要求说明非空、参数结构为 JSON 对象，否则抛出 `IllegalArgumentException`，消息为 `Tool name, description and object input_schema are required`。为缺失的说明提供回退文本。

### 调用返回 `No handler for tool: <名称>`

现象是工具结果为失败，消息为 `No handler for tool: ...`。

原因是事件中的工具名与注册的处理器名不一致。处理器的注册名是 `c_{server}_{tool}`。检查工具定义的名称是否与此完全一致，以及 `serverName` 是否与注册时相同。

### 调用返回 `serverName is required`

原因是调用 `registerTools` 时第一个参数为 `null` 或空白。传入非空的服务器短名。

### 调用返回 `MCP HTTP error 401` 或 `MCP HTTP error 403`

原因是远程服务器拒绝了请求。检查构造 `McpToolClient` 时附加的 `Authorization` 等请求头。令牌过期后需要用新的令牌重建客户端。

### 调用返回 `MCP HTTP error 404`

原因多为服务器已使会话失效。客户端在初始化后不会重新握手，会继续携带旧的 `Mcp-Session-Id`。重建 `McpToolClient` 即可重新初始化。

### 调用返回 `MCP ... timed out` 或抛出 `HttpTimeoutException`

原因是服务器在超时时间内没有返回。stdio 形态下，检查子进程是否正常启动并输出协议消息。Streamable HTTP 形态下，检查网络与服务器负载，必要时调大构造时传入的超时。

stdio 形态下初始化阶段超时，错误消息形如 `MCP initialize timed out`，同时子进程被关闭。常见原因是 `command` 启动的程序不是 MCP 服务器，或启动参数有误。

### 启动 stdio 子进程前抛出 `Stdio MCP command is not allowed`

原因是配置的命令不在策略的命令白名单内。白名单默认为空，需要通过 `allowCommand(...)` 显式放行。

### 启动 stdio 子进程前抛出 `Stdio MCP environment variable is not allowed: <变量名>`

原因是配置的 `env` 中有变量名不在白名单内。通过 `allowEnvironment(...)` 放行该名称，或从配置中删除该变量。

### 启动 stdio 子进程前抛出 `Stdio MCP cwd escapes its workspace`

原因是配置的 `cwd` 解析后的真实路径不在策略的工作区目录内，或者它不是目录。符号链接指向工作区外部时同样触发。把工作目录移到工作区内，或扩大策略的工作区目录。

### 抛出 `Stdio MCP server limit exceeded`

原因是存活的子进程数达到了 `maxServers`。检查是否为大量不同配置创建了实例。相同配置共用一个进程，把配置合并为相同内容可以减少进程数，也可以调大 `maxServers`。

### 工具调用中途失败，消息为 `MCP stdio process exited` 或 `MCP stdout contained an invalid protocol frame`

原因一是子进程自行退出。检查服务器程序的依赖是否齐全，环境变量是否满足启动要求。

原因二是子进程向标准输出写入了非 JSON-RPC 的内容，例如调试日志。让服务器把日志写到标准错误输出。协议帧超过 `maxFrameChars` 时也会触发关闭。

这两种情况下，下一次调用会重新启动子进程，不需要应用干预。

### 工具调用失败，消息为 `MCP stdio instance was closed`

原因是子进程到达了最长存活时间 `maxLifetime`，默认 30 分钟。到达时限时正在执行的请求会收到这条消息。长时间运行的服务器可以把 `maxLifetime` 调大。
