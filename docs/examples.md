# 示例程序

`taiyiflow-sdk-examples` 模块包含 13 个可运行示例，覆盖从最小流式对话到多会话并行、工具接管、审批、浏览器、技能供应与协同收任务的常见场景。每个示例都是一个带 `main` 方法的独立类，可以单独运行，也可以作为你自己项目的起点。

## 示例目录怎么组织

所有示例位于同一包 `io.taiyiflow.sdk.examples`，源码路径是 `taiyiflow-sdk-examples/src/main/java/io/taiyiflow/sdk/examples/`。

| 文件 | 性质 | 说明 |
|---|---|---|
| `MinimalExample` | 示例 | 最小流式对话 |
| `MultiSessionExample` | 示例 | 多会话并行 |
| `ToolTakeoverExample` | 示例 | 工具接管与权限钩子 |
| `PauseResumeExample` | 示例 | 暂停与恢复 |
| `RetryRepeatExample` | 示例 | 重试与重放 |
| `LocalApprovalExample` | 示例 | 本地人工审批 |
| `CollaborationExample` | 示例 | 不经 `TaiyiAgent` 的协同收任务 |
| `FlowMetadataExample` | 示例 | 读取 Flow 元数据 |
| `MediaUnderstandingExample` | 示例 | 注册媒体理解工具 |
| `HeadlessBrowserExample` | 示例 | 无头 Chromium 浏览器工具 |
| `RemoteCdpBrowserExample` | 示例 | 远程 CDP 浏览器工具 |
| `SkillSupplyExample` | 示例 | 本地技能发现与显式选择 |
| `ToolSuspendApproval` | 示例 | 工具挂起与外部审批全链路 |
| `ConsoleUserInteractionHandler` | 参考实现 | 把 `ask_user` 接到控制台，不是独立示例 |
| `S7Smoke`、`XdSmoke` | 验收脚本 | 面向真实平台的自动化验收，依赖特定环境，不属于学习示例，本文不做介绍 |

示例模块的 `pom.xml` 同时依赖 `taiyiflow-sdk-core`、`-plugins`、`-browser`、`-collaboration`、`-worker` 以及 `com.microsoft.playwright:playwright`，所以任何一个示例都能访问全部模块的能力。示例之间通过同包的包级静态方法复用代码，例如多个示例调用 `FlowMetadataExample.env(...)` 读取必填环境变量。

## 怎么运行

examples 模块未配置默认 mainClass，需显式指定。通用命令如下，在仓库根目录执行：

```bash
export TAIYIFLOW_BASE_URL=http://localhost:8080
export TAIYIFLOW_API_KEY=your-api-key
export TAIYIFLOW_FLOW_ID=your-flow-id  # 可选；缺省使用服务端默认 Flow

./mvnw -pl taiyiflow-sdk-examples -am compile exec:java \
    -Dexec.mainClass=io.taiyiflow.sdk.examples.<类名>
```

命令各部分的含义：

- `-pl taiyiflow-sdk-examples`：只构建 examples 模块。
- `-am`：连同 examples 依赖的上游模块一起构建，省去先安装 SDK 的步骤。
- `compile exec:java`：先编译，再用 exec-maven-plugin 在同一 JVM 内运行主类。`-Dexec.mainClass` 指定主类，类名前必须带完整包名 `io.taiyiflow.sdk.examples.`。

`TAIYIFLOW_BASE_URL` 和 `TAIYIFLOW_API_KEY` 必填；`TAIYIFLOW_FLOW_ID` 仅用于显式覆盖服务端默认 Flow。下文把这三个变量称为"标准变量"。

如果你想把示例放进自己的项目，只需要 `taiyiflow-sdk-core` 加上该示例用到的模块，并参照 [getting-started.md](getting-started.md) 的依赖说明。

## 我需要……看哪个示例

| 我需要 | 看这个示例 |
|---|---|
| 跑通第一个流式对话 | `MinimalExample` |
| 同时发起多路对话并各自收到回复 | `MultiSessionExample` |
| 用自己的实现替换某个工具，或禁止智能体执行 shell | `ToolTakeoverExample` |
| 中途暂停一次执行，再从检查点续跑 | `PauseResumeExample` |
| 对同一轮输入重新执行 | `RetryRepeatExample` |
| 写操作前让人工在本地确认 | `LocalApprovalExample` |
| 不使用 `TaiyiAgent`，只被动接收平台派发的任务 | `CollaborationExample` |
| 在发起对话前了解智能体的名称、能力与知识库 | `FlowMetadataExample` |
| 让智能体分析文档、图片、音频或视频 | `MediaUnderstandingExample` |
| 让智能体操作本机启动的 Chromium | `HeadlessBrowserExample` |
| 让智能体操作一个已有的远程浏览器 | `RemoteCdpBrowserExample` |
| 让智能体按本地的技能（SKILL）文件完成任务 | `SkillSupplyExample` |
| 把工具执行挂起，等外部审批系统回填后再继续 | `ToolSuspendApproval` |
| 让智能体在执行过程中向用户提问 | `ConsoleUserInteractionHandler`（参考实现） |

## 示例详解

以下每一节按"解决什么问题、关键代码、运行命令、预期行为"组织。代码片段摘自示例源码，省略了与本节主题无关的部分。

### MinimalExample：最小流式对话

解决的问题：用最少的代码验证连接、凭证与 Flow 都可用。它不注册任何工具，也不挂权限或工具钩子，只观察流式输出与结束事件。

关键代码：

```java
TaiyiAgent agent = createAgent(baseUrl, apiKey, flowId);   // builder → baseUrl / apiKey / flowId

AgentSession session = agent.newSession();
session.onStream(new StreamHook() {
    @Override
    public void onChunk(String sessionId, String chunk) {
        System.out.print(chunk);                            // 正文增量
    }
    @Override
    public void onClose(String sessionId, String reason) {
        System.out.println("\n--- Stream closed: " + reason + " ---");
    }
    @Override
    public void onError(String sessionId, Throwable error) {
        System.err.println("Error: " + error.getMessage()); // 连接或协议错误
    }
});

session.chat("你好，请介绍一下你自己。");   // 立即返回
session.await();                           // 阻塞到本轮结束
agent.shutdown();
```

示例用一个 `env(name)` 辅助方法读取必填变量：变量缺失时打印 `Missing environment variable: <name>` 并以退出码 1 结束。

运行：

```bash
./mvnw -pl taiyiflow-sdk-examples -am compile exec:java \
    -Dexec.mainClass=io.taiyiflow.sdk.examples.MinimalExample
```

预期行为：终端逐字打印智能体的回复，最后输出一行 `--- Stream closed: ... ---`，进程退出。背后的交互过程见 [getting-started.md](getting-started.md)。

### MultiSessionExample：多会话并行

解决的问题：验证一个 `TaiyiAgent` 实例下的多个会话互不干扰。每个会话有独立的 `session_id` 与独立的流连接，一个会话阻塞不影响其他会话。

关键代码：

```java
TaiyiAgent agent = createAgent(baseUrl, apiKey, flowId);  // 内部设置 .maxSessions(10)

CountDownLatch latch = new CountDownLatch(questions.length);   // 3 个问题

for (int i = 0; i < questions.length; i++) {
    final int idx = i;
    AgentSession session = agent.newSession("session-" + i);   // 指定会话 ID
    session.onStream(new StreamHook() {
        @Override
        public void onChunk(String sessionId, String chunk) {
            System.out.print("[Session-" + idx + "] " + chunk);  // 输出带会话前缀
        }
        @Override
        public void onClose(String sessionId, String reason) {
            latch.countDown();                                 // 一个会话结束
        }
        @Override
        public void onError(String sessionId, Throwable error) {
            latch.countDown();                                 // 出错也计数，避免永久等待
        }
    });
    session.chat(questions[i]);                                // 立即返回，三个会话并发执行
}

latch.await();          // 等三个会话全部结束
agent.shutdown();
```

运行：

```bash
./mvnw -pl taiyiflow-sdk-examples -am compile exec:java \
    -Dexec.mainClass=io.taiyiflow.sdk.examples.MultiSessionExample
```

预期行为：先打印三行 `Started session-0/1/2: ...`，随后三路回复交错输出，每段带 `[Session-N]` 前缀，最后打印 `All sessions completed.`。注意默认权限策略与服务端并发配额会限制同时执行的会话数，详见 [agent-and-session.md](agent-and-session.md)。

### ToolTakeoverExample：工具接管与权限钩子

解决的问题：智能体请求调用某个工具时，由你的代码直接给出结果，而不是执行内置插件；同时对另一类工具直接拒绝。

关键代码：

```java
.onToolExecution(new ToolExecutionHook() {
    @Override
    public ToolResult takeover(String sessionId, ToolCall toolCall) {
        if ("get_weather".equals(toolCall.getName())) {
            // 返回非空 ToolResult 即接管：SDK 不再查找内置处理器
            ObjectNode weather = mapper.createObjectNode();
            weather.put("city", "Beijing");
            weather.put("temperature", 22);
            return ToolResult.success(toolCall.getId(), weather);
        }
        return null; // 其他工具走内置插件
    }
})
.onPermission((sessionId, toolCall) -> CompletableFuture.completedFuture(
        "shell".equals(toolCall.getName()) || "bash".equals(toolCall.getName())
            ? Decision.DENY : Decision.ALLOW))
```

`Decision` 是 `PermissionHook` 的嵌套枚举，示例通过 `import io.taiyiflow.sdk.hooks.PermissionHook;` 后以 `Decision.DENY` 引用。两个钩子都注册在 Builder 上，属于全局钩子，对该实例的所有会话生效。

运行：

```bash
./mvnw -pl taiyiflow-sdk-examples -am compile exec:java \
    -Dexec.mainClass=io.taiyiflow.sdk.examples.ToolTakeoverExample
```

预期行为：示例发送"北京今天天气怎么样？"。如果智能体决定调用 `get_weather`，终端先打印 `[Takeover] get_weather called with: {...}`，随后回复中引用模拟的天气数据；如果智能体请求 shell 类工具，打印 `[Permission] Denied shell command` 并以拒绝结果返回给模型。能否触发工具调用取决于 Flow 的配置，模型不调用工具时只会收到纯文本回复。

详细机制见 [hooks.md](hooks.md)。

### PauseResumeExample：暂停与恢复

解决的问题：在一轮执行尚未结束时请求服务端暂停，随后从服务端保存的检查点续跑。这演示了暂停是在服务端落检查点，而不是本地挂起线程。

关键代码：

```java
CountDownLatch firstChunk = new CountDownLatch(1);
AgentSession session = agent.newSession();
session.onStream(new StreamHook() {
    @Override
    public void onChunk(String sessionId, String chunk) {
        System.out.print(chunk);
        firstChunk.countDown();                 // 收到第一个增量
    }
});

session.chat("请分步骤详细说明如何设计一个可靠的分布式任务调度器。");
if (!firstChunk.await(30, TimeUnit.SECONDS)) {
    throw new IllegalStateException("No response arrived before pause");
}
session.pause();                                // 请求服务端暂停
System.out.println("\n--- Paused, discovering a resumable checkpoint ---");

session.resume();                               // 发现并恢复可续跑的检查点
if (!session.await(Duration.ofSeconds(120))) {
    throw new IllegalStateException("Resume did not finish in time");
}
```

运行：

```bash
./mvnw -pl taiyiflow-sdk-examples -am compile exec:java \
    -Dexec.mainClass=io.taiyiflow.sdk.examples.PauseResumeExample
```

预期行为：打印一段回复后出现 `--- Paused, discovering a resumable checkpoint ---`，随后继续打印剩余内容，最后输出 `--- Resumed and completed ---`。如果 30 秒内没有任何输出或 120 秒内未完成，示例抛出 `IllegalStateException`。

### RetryRepeatExample：重试与重放

解决的问题：对同一轮输入再执行一次。`retry()` 与 `repeat()` 都会开启新的运行（run），区别在于前者以续写提示词延续会话，后者按原输入模板重新开始。

关键代码：

```java
session.chat("请总结 Java 虚拟线程的三个使用注意事项。");
session.await();

System.out.println("\n--- Retry ---");
session.retry();        // 新 run，续写提示
session.await();

System.out.println("\n--- Repeat original input ---");
session.repeat();       // 新 run，重放原输入
session.await();
```

运行：

```bash
./mvnw -pl taiyiflow-sdk-examples -am compile exec:java \
    -Dexec.mainClass=io.taiyiflow.sdk.examples.RetryRepeatExample
```

预期行为：终端依次输出三段回复，段间以 `--- Retry ---` 与 `--- Repeat original input ---` 分隔。

两者的差异与适用场景见 [execution-control.md](execution-control.md)。

### LocalApprovalExample：本地人工审批

解决的问题：把权限策略设为 `CONFIRM`，让写操作工具在执行前停下来等人裁决，裁决来自本地标准输入。

关键代码：

```java
// Builder 部分
.permissionPolicy(PermissionPolicy.CONFIRM)     // 写操作返回 ASK
.permissionTimeout(Duration.ofMinutes(5))       // 最多等 5 分钟

// 监听客户端工具（client tool）事件，拿到待审批的调用 ID
session.onStream(new StreamHook() {
    @Override
    public void onEvent(String sessionId, StreamEvent event) {
        if (event.isClientTool()) {
            toolCallId.set(event.getData().required("function").required("id").asText());
            approvalRequested.countDown();
        }
    }
});

session.chat("请使用客户端文件工具在工作目录写入 approval-demo.txt，内容为 approved。");
if (!approvalRequested.await(60, TimeUnit.SECONDS)) {
    throw new IllegalStateException("No local approval request arrived");
}
String decision = new BufferedReader(new InputStreamReader(System.in)).readLine();
// "deny" 走 deny，其余输入走 approve；返回 false 说明该请求已不再待决
boolean completed = "deny".equalsIgnoreCase(decision)
        ? session.deny(toolCallId, "Denied by local operator")
        : session.approve(toolCallId);
```

运行：

```bash
./mvnw -pl taiyiflow-sdk-examples -am compile exec:java \
    -Dexec.mainClass=io.taiyiflow.sdk.examples.LocalApprovalExample
```

预期行为：终端打印 `Approval requested: {...}` 后出现提示 `Type approve or deny: `。输入 `approve` 则工具执行、回复继续；输入 `deny` 则工具以拒绝结果返回给模型。5 分钟内未裁决时等待超时，工具调用失败。

### CollaborationExample：不经 TaiyiAgent 的协同收任务

解决的问题：只想要"接收平台派发的任务并回报结果"，不需要发起对话。这个示例不创建 `TaiyiAgent`，而是直接组装协同插件、任务执行器与平台回报器。

关键代码：

```java
WorkerAuth auth = WorkerAuth.apiKey(apiKey);

TaskExecutor executor = new TaskExecutor(
        (task, progress) -> Map.of("summary", "Processed: " + task.inputValue),   // 任务处理逻辑
        new PlatformTaskReporter(baseUrl, auth, Duration.ofSeconds(30), Map.of())); // 向平台回报

CollaborationPlugin collaboration = new CollaborationPlugin(baseUrl, apiKey, "collaboration_worker");
collaboration.onTask(task -> {
    System.out.println("[Task Received] id=" + task.taskId + ", input=" + task.inputValue);
    System.out.println("[Task Finished] id=" + task.taskId + ", state=" + executor.execute(task));
});
collaboration.onRelease(release -> System.out.println("[Release Push] version=" + release.version));

collaboration.start();                    // 建立协同 WebSocket，开始收任务
Thread.currentThread().join();            // 主线程常驻
```

运行：

```bash
export TAIYIFLOW_BASE_URL=http://localhost:8080
export TAIYIFLOW_API_KEY=your-api-key
# 不需要 TAIYIFLOW_FLOW_ID

./mvnw -pl taiyiflow-sdk-examples -am compile exec:java \
    -Dexec.mainClass=io.taiyiflow.sdk.examples.CollaborationExample
```

预期行为：启动后打印 `Collaboration agent started. Waiting for tasks... (Ctrl+C to stop)`。当平台向该客户端派发任务时，依次打印 `[Task Received]` 与 `[Task Finished]`，任务处理结果经 `PlatformTaskReporter` 回报平台。

如果你需要的是完整的数字人运行时（含身份、幂等、恢复与对账），请直接使用 `DigitalWorker`，见 [digital-worker.md](digital-worker.md)。协同插件本身的说明见 [collaboration.md](collaboration.md)。

### FlowMetadataExample：读取 Flow 元数据

解决的问题：在发起对话之前了解智能体的名称、所有者、能力特性与关联的知识库。这些信息用于能力判断，不会自动开启本地工具或提升权限。

关键代码：

```java
FlowMetadata metadata = agent.getFlowMetadata();     // GET /api/v1/run/{flowIdOrName}/metadata
System.out.println("Flow: " + metadata.getName() + " (" + metadata.getId() + ")");
System.out.println("Owner: " + metadata.getOwnerAppId());
System.out.println("Features: " + metadata.getFeatures());
System.out.println("Knowledges: " + metadata.getKnowledges().stream().map(FlowMetadata.Knowledge::name).toList());
```

`getFlowMetadata()` 在首次调用时请求服务端并缓存结果；需要刷新时调用 `agent.refreshFlowMetadata()`。

运行：

```bash
./mvnw -pl taiyiflow-sdk-examples -am compile exec:java \
    -Dexec.mainClass=io.taiyiflow.sdk.examples.FlowMetadataExample
```

预期行为：打印四行，分别是 Flow 名称与 ID、所有者应用 ID、特性列表、知识库名称列表。这个示例不发起对话，适合用来验证凭证对目标 Flow 是否可见。

### MediaUnderstandingExample：媒体理解工具

解决的问题：让智能体分析文档、图片、音频或视频。媒体工具默认不注册，示例显式注册后，由服务端智能体按任务选择调用哪一个。

关键代码：

```java
BuiltinPlugins.registerMedia(agent.getPluginManager(), agent.getRestClient());
// 注册 document_unstructured / image_understanding / audio_understanding / video_understanding

session.chat("请使用媒体理解工具分析这个文件：" + FlowMetadataExample.env("TAIYIFLOW_MEDIA_PATH"));
if (!session.await(Duration.ofMinutes(3))) throw new IllegalStateException("Media understanding timed out");
```

运行：

```bash
export TAIYIFLOW_MEDIA_PATH=/path/to/your/file
./mvnw -pl taiyiflow-sdk-examples -am compile exec:java \
    -Dexec.mainClass=io.taiyiflow.sdk.examples.MediaUnderstandingExample
```

环境变量：标准变量加 `TAIYIFLOW_MEDIA_PATH`，指向待分析文件。

预期行为：终端打印文件分析结果；超过 3 分钟未完成时抛出 `IllegalStateException("Media understanding timed out")`。路径必须是当前进程可访问，且符合沙盒与权限策略。其中 `document_unstructured` 属于写操作名单，在默认的 `READONLY` 策略下会被拒绝，需要提升权限档位或添加 allow 规则。

### HeadlessBrowserExample：无头 Chromium 浏览器工具

解决的问题：让智能体在 SDK 自己启动的无头 Chromium 中新建页面并读取内容。示例同时演示了主机白名单：只允许访问一个主机。

关键代码：

```java
BrowserToolProvider.register(agent.getPluginManager(), agent.getRestClient(), BrowserSettings.builder()
        .mode(BrowserSettings.Mode.HEADLESS)                 // SDK 启动并管理 Chromium
        .allowedHosts(Set.of(allowedHost))                   // 只放行这个主机
        .build());

session.chat("新建页面，读取标题和正文摘要，不要提交表单。目标：https://" + ...);
if (!session.await(Duration.ofMinutes(2))) throw new IllegalStateException("Browser example timed out");
```

运行：

```bash
export TAIYIFLOW_BROWSER_HOST=example.com
./mvnw -pl taiyiflow-sdk-examples -am compile exec:java \
    -Dexec.mainClass=io.taiyiflow.sdk.examples.HeadlessBrowserExample
```

环境变量：标准变量加 `TAIYIFLOW_BROWSER_HOST`，值为不带协议的主机名。

预期行为：智能体调用 `taiyiflow-in-chrome__tabs_create` 一类的工具打开页面，再调用 `taiyiflow-in-chrome__read_text` 读取内容，终端打印摘要。无头模式需要已安装且与 Playwright 1.49.0 匹配的 Chromium。

### RemoteCdpBrowserExample：远程 CDP 浏览器工具

解决的问题：连接一个已经在运行的浏览器（通过 Chrome DevTools Protocol 端点），只操作本会话新建的页面，不碰用户已有的标签。

关键代码：

```java
BrowserSettings.Builder settings = BrowserSettings.builder().mode(BrowserSettings.Mode.REMOTE_CDP)
        .remoteEndpoint(endpoint)                            // CDP 端点，例如 ws://127.0.0.1:9222
        .allowedHosts(Set.of(allowedHost));
if (authorization != null && !authorization.isBlank()) {
    settings.remoteHeader("Authorization", authorization);   // 远程端点需要鉴权时附加请求头
}
BrowserToolProvider.register(agent.getPluginManager(), agent.getRestClient(), settings.build());
```

运行：

```bash
export TAIYIFLOW_CDP_ENDPOINT=ws://127.0.0.1:9222
export TAIYIFLOW_BROWSER_HOST=example.com
export TAIYIFLOW_CDP_AUTHORIZATION="Bearer ..."   # 可选

./mvnw -pl taiyiflow-sdk-examples -am compile exec:java \
    -Dexec.mainClass=io.taiyiflow.sdk.examples.RemoteCdpBrowserExample
```

环境变量：标准变量加 `TAIYIFLOW_CDP_ENDPOINT` 与 `TAIYIFLOW_BROWSER_HOST`，可选 `TAIYIFLOW_CDP_AUTHORIZATION`。

预期行为：智能体在远程浏览器里新建页面、读取内容，终端打印结果。

两个浏览器示例的共同约束：只允许访问 `TAIYIFLOW_BROWSER_HOST` 指定的主机，默认禁止 JavaScript 执行。远程模式不枚举、不接管已有用户标签，也不关闭外部浏览器。两种模式都不会在崩溃、断连或超时后自动重放有副作用操作。详见 [plugins.md](plugins.md) 的浏览器工具一节。

### SkillSupplyExample：本地技能发现与显式选择

解决的问题：把本地目录里的技能（SKILL）文件提供给智能体，并在发起会话时显式指定要使用哪一个。

关键代码：

```java
// 技能供应商：只从本地目录读取，不请求平台
SkillSupplier supplier = new SkillSupplier(SkillRegistry.builder()
        .directory(skillDirectory, SkillSource.WORKSPACE)     // 目录下每个子目录含 SKILL.md
        .build(), SkillSupplyPolicy.localOnly());

TaiyiAgent agent = TaiyiAgent.builder().baseUrl(baseUrl).apiKey(apiKey).flowId(flowId)
        .skillSupplier(supplier, List.of())                   // 第二个参数是默认技能名列表
        .build();

// 发现：列出选中技能包里的技能
SkillQuery query = new SkillQuery(agent.getFlowId(), "skill-example", "agent", "example", Set.of());
SkillSelection selection = new SkillSelection(List.of(selected), List.of(), true, null);
supplier.supply(query, selection).packages().forEach(...);

// 取回：按名读取完整正文，相当于 skill_fetch
SkillDefinition fetched = supplier.fetch(query, selection, selected);

// 发起会话时显式选择技能
ChatRequest request = new ChatRequest("请按选中技能处理当前请求。", "skill-example");
request.setRequestedSkillNames(List.of(selected));
session.chat(request);
```

运行：

```bash
export TAIYIFLOW_SKILL_DIR=/path/to/skills      # 包含 <skill>/SKILL.md 的目录
export TAIYIFLOW_SKILL_NAME=demo                # 要使用的技能名
./mvnw -pl taiyiflow-sdk-examples -am compile exec:java \
    -Dexec.mainClass=io.taiyiflow.sdk.examples.SkillSupplyExample
```

环境变量：标准变量加 `TAIYIFLOW_SKILL_DIR` 与 `TAIYIFLOW_SKILL_NAME`。

预期行为：先打印每个技能的 `slug`、来源与是否仅摘要，再打印 `skill_fetch loaded N characters`，随后打印智能体按技能处理请求的回复。`TAIYIFLOW_SKILL_DIR` 指向包含 `<skill>/SKILL.md` 的目录；找不到指定技能时抛出 `IllegalStateException("Selected skill is unavailable")`。首帧不包含本机绝对路径；技能正文不扩大工具或权限范围。完整配置说明见 [skills.md](skills.md)。

### ToolSuspendApproval：工具挂起与外部审批

解决的问题：某个工具的结果不能由本机立刻给出，必须等外部系统（例如审批平台）决定。示例让工具调用进入挂起状态，会话冻结为 `WAITING`，外部系统回填结果后再恢复执行。

关键代码：

```java
// 1. 接管工具并声明挂起
.onToolExecution(new ToolExecutionHook() {
    @Override
    public ToolResult takeover(String sessionId, ToolCall toolCall) {
        if (!TOOL_NAME.equals(toolCall.getName())) {
            return null;                                 // 其他工具正常执行
        }
        String correlationId = "approval-" + UUID.randomUUID();
        String resultToken = UUID.randomUUID().toString().replace("-", "");
        return ToolResult.suspend(toolCall.getId(), suspendPayload(correlationId, resultToken));
    }
})

// 2. 挂起声明：3 名审批人会签，至少 2 票赞成、1 票反对即否决，服务端截止 30 分钟
SuspendMetadata.create()
        .correlationId(correlationId)
        .resultToken(resultToken)
        .approvers("approver-a", "approver-b", "approver-c")
        .approval(ApprovalRule.quorum(2, 1))
        .put("reason", "production-release");
return metadata.toPayload("等待外部审批系统回填最终结果", OffsetDateTime.now().plusMinutes(30));

// 3. 会话进入 WAITING 后，模拟外部系统回填最终结果
session.await();
if (session.getState() != SessionState.WAITING) {
    throw new IllegalStateException("Expected WAITING after suspend, got " + session.getState());
}
SubmitRequest request = new SubmitRequest("release-approval-" + UUID.randomUUID(),
        List.of(SubmitItem.byCorrelationId(CORRELATION_ID.get(), true, finalResult, null)));
SubmitResult submitted = agent.externalToolResults()
        .submitWithResultToken(request, RESULT_TOKEN.get());   // result_token 一次性

// 4. 回填就绪后恢复
if (submitted.ready()) {
    session.resume();
    session.await(Duration.ofMinutes(3));
}
```

示例还提供两个参考方法：`approveByVote` 演示会签模式下的投票通道，`pendingApprovals` 演示发现当前用户可处理的待办。

运行：

```bash
export TAIYIFLOW_EXTERNAL_JWT=<网关 JWT>              # 经网关部署时必填
export TAIYIFLOW_SERVICE_BASE_URL=<服务通道地址>       # 可选

./mvnw -pl taiyiflow-sdk-examples -am compile exec:java \
    -Dexec.mainClass=io.taiyiflow.sdk.examples.ToolSuspendApproval
```

环境变量：标准变量；网关部署另需 `TAIYIFLOW_EXTERNAL_JWT`（网关 JWT），可选 `TAIYIFLOW_SERVICE_BASE_URL`。

预期行为：打印一段回复后出现 `--- Suspended: session is WAITING for the external result ---`，随后 `--- External result submitted: status=... ready=true ---`，恢复后继续输出并以 `--- Resumed and completed: DONE ---` 结束。前提是对应 Flow 会调用 `request_external_approval` 这个工具。

网关部署注意：外部回填走服务通道 JWT 路由（`/taiyi/backend`），composer SSO 令牌无法通过。请设置 `TAIYIFLOW_EXTERNAL_JWT` 为网关 JWT，示例通过 `Builder.externalCredential` 接入，它只被 `externalToolResults()` 使用。`TAIYIFLOW_SERVICE_BASE_URL` 可显式覆盖服务通道地址；缺省时从 `TAIYIFLOW_BASE_URL` 推导，把尾段的 `/taiyi/composer` 替换为 `/taiyi/backend`。直连后端的开发形态可以不设这两项，此时回退为使用智能体自身的凭证。result_token 全程不写入日志。

### ConsoleUserInteractionHandler：把 ask_user 接到控制台（参考实现）

这是一个辅助类，没有 `main` 方法，不能单独运行。它实现 `UserInteractionHandler`，把 `ask_user` 工具的提问打印到标准输出，并从标准输入读取回答。

接入方式：

```java
BuiltinPlugins.registerAskUser(agent.getPluginManager(), new ConsoleUserInteractionHandler());
```

行为：有选项时打印 `Options: a / b / c`；单选提示 `Answer: `，多选提示 `Answers (comma-separated): `，多选答案用逗号分隔。工具调用被取消或读到输入流末尾时，返回 `cancelled=true` 的响应。

该类仅为最小接入参考。生产环境应实现 `UserInteractionHandler` 连接业务 UI、工单或其他可信交互通道。未显式注册时 `ask_user` 不可用，详见 [hooks.md](hooks.md)。

## 数字人配置化启动

完整的 DigitalWorker 容器入口示例不在 examples 模块，而是 worker 模块的 `DigitalWorkerMain` 加 `worker.yml`（仓库内位于 `deploy/worker.yml`）：

```bash
./mvnw -pl taiyiflow-sdk-worker -am package
java -cp 'taiyiflow-sdk-worker/target/*-all.jar:build/adapters/*' \
  io.taiyiflow.sdk.worker.DigitalWorkerMain --config deploy/worker.yml
```

配置项与部署步骤见 [deployment.md](deployment.md)，数字人本身的概念见 [digital-worker.md](digital-worker.md)。

## 常见问题

| 现象 | 原因 | 处理 |
|---|---|---|
| `Missing environment variable: TAIYIFLOW_BASE_URL` | 没有设置必填变量 | 按各示例"运行"一节导出环境变量；`MinimalExample` 与 `FlowMetadataExample` 用此文案报错并退出 |
| `IllegalArgumentException: Missing environment variable: ...` | 同上，`FlowMetadataExample.env(...)` 被其他示例复用时的报错形式 | 同上 |
| `IllegalArgumentException: apiKey or accessToken is required` | `TAIYIFLOW_API_KEY` 为空字符串，被当作"未设置凭证" | 环境变量不能是空串；检查是否写了 `export TAIYIFLOW_API_KEY=` 却没有填值 |
| `IllegalArgumentException: baseUrl is required` | `TAIYIFLOW_BASE_URL` 为空字符串 | 同上 |
| `IllegalArgumentException: Unable to resolve the server default flow` | 未设置 `TAIYIFLOW_FLOW_ID`，且读取服务端默认 Flow 失败 | 设置 `TAIYIFLOW_FLOW_ID`，或检查平台地址与凭证 |
| 执行 `exec:java` 报 `Could not find or load main class` | `-Dexec.mainClass` 写错，或漏了包名 | 主类必须是 `io.taiyiflow.sdk.examples.<类名>` 的完整形式 |
| 执行 `exec:java` 报找不到 `exec-maven-plugin` 或解析依赖失败 | 仓库从未构建过，本地仓库缺少 SDK 模块 | 确认命令带了 `-am`；或先执行 `./mvnw clean install -DskipTests` |
| 编译报 `Unsupported class file major version` 或 `release version 21 not supported` | 编译使用的 JDK 低于要求 | 用 JDK 21 或更高版本运行 `./mvnw` |
| 浏览器示例报找不到 Chromium 或 Playwright 版本不匹配 | 本机没有与 Playwright 1.49.0 匹配的浏览器 | 安装对应版本的 Chromium；或改用 `RemoteCdpBrowserExample` 连接已有浏览器 |
| `MediaUnderstandingExample` 中工具被拒绝，结果含 `只读模式禁止执行该工具 (document_unstructured)` | 默认 `READONLY` 策略拒绝写操作 | 在 Builder 上设置 `permissionPolicy(PermissionPolicy.CONFIRM)` 或 `AUTO`，详见 [hooks.md](hooks.md) |
| `LocalApprovalExample` 一直停在 `Type approve or deny:` | 终端没有交互输入，或运行环境不支持标准输入 | 在交互式终端运行；或改用自己的 `PermissionHook` 对接审批系统 |
| `CollaborationExample` 启动后没有收到任务 | 平台侧没有向该客户端派发任务 | 该示例只被动接收，需要在平台上向对应的客户端派发任务；完整形态请使用 `DigitalWorker` |
| `SkillSupplyExample` 报 `Selected skill is unavailable` | `TAIYIFLOW_SKILL_NAME` 与目录下的技能名不一致 | 检查 `TAIYIFLOW_SKILL_DIR/<skill>/SKILL.md` 是否存在，且 front matter 里的 `name` 与变量一致 |
| `ToolSuspendApproval` 回填时报 401 或 403 | 经网关部署但没有设置 `TAIYIFLOW_EXTERNAL_JWT`，智能体自身凭证过不了服务通道 | 设置网关 JWT；并确认 `TAIYIFLOW_SERVICE_BASE_URL` 指向 `/taiyi/backend` |
| 示例打印完回复后进程不退出 | 异常路径下没有执行 `agent.shutdown()` | 多数示例已用 `try/finally` 包裹；自己改写时确保 `shutdown()` 在 `finally` 中 |
