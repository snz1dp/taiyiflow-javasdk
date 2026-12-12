# 钩子体系与权限审批

钩子（Hook）是 TaiyiAgent 向业务代码开放的四个扩展点，位于 `io.taiyiflow.sdk.hooks` 包。它们分别介入四个时机：工具调用发起前的权限判定、工具执行前后的改写与接管、流式消息的观察、会话生命周期的观察。不挂任何钩子时，SDK 使用内置默认行为，可以直接跑通「发消息、收流式回复」。

需要在不改 SDK 源码的前提下拦截工具、控制权限或观察运行过程时，就用钩子。本文按「概念、上手、参考、机制、边界、常见问题」组织；内置工具清单见 [plugins.md](plugins.md)，暂停、恢复与工具结果补传见 [execution-control.md](execution-control.md)。

## 钩子解决什么问题

工具调用的处理链条是固定的：鉴权、执行、回传结果。不同业务对这条链条的要求不同，例如禁止执行某些命令、把某个工具换成自己的实现、把流式输出写入审计日志。如果这些差异都做成门面（`TaiyiAgent`）上的参数，构建器会随业务数量无限膨胀，而参数之间还会互相组合。

钩子把「链条上的某个位置」开放成接口，由使用方决定在那里做什么。SDK 只约定三件事：钩子在什么时候被调用、返回值如何被解释、钩子出错时如何处理。这样做有两个取舍。第一，钩子是同步嵌入调用链条的，业务代码不需要额外搭建事件总线。第二，钩子的能力有边界：观察类钩子不能改变执行结果，权限类钩子只能给出放行、拒绝或转人工三种结论。

### 四类钩子与介入时机

| 钩子 | 方法 | 默认行为 | 介入时机 |
|------|------|---------|---------|
| `StreamHook` | `onChunk` / `onEvent` / `onToolCallStatus` / `onError` / `onClose` | 全部为空实现，消息流在内部缓冲 | 收到每个流事件时 |
| `PermissionHook` | `evaluate`，返回 `CompletableFuture<PermissionResult>`；兼容 `onPermission` | 由 `PermissionGate` 按权限档位决策，默认 `READONLY` | 工具调用通过权限判定之前，尚未执行 |
| `ToolExecutionHook` | `before` / `takeover` / `after` | `before` 与 `after` 原样透传，`takeover` 返回 `null` | 权限判定通过之后，工具执行的前、中、后 |
| `SessionHook` | `onStart` / `onFinish` / `onInterrupt` / `onClose` | 全部为空实现 | 会话中每一轮执行开始、结束、被中断，以及会话关闭 |

### 一次工具调用的完整顺序

下图与 `ToolDispatcher.dispatch` 的实现逐一对应。`ToolDispatcher` 位于 `taiyiflow-sdk-core` 的 `core.dispatch` 包，是所有工具调用的唯一入口。

```mermaid
flowchart TD
    A["流事件：client_tool / mcp_tool / built_in"] --> B{"工具在子任务能力快照内？"}
    B -- "否" --> X0["错误结果：Tool is not present in the subtask capability snapshot"]
    B -- "是" --> C{"ask 或 plan 请求模式，且工具是写操作？"}
    C -- "是" --> X1["错误结果：Mutating tools are disabled in ... mode"]
    C -- "否" --> P["逐个调用 PermissionHook.evaluate"]
    P -- "DENY" --> X2["错误结果：钩子给出的 reason，缺省为 Permission denied by hook"]
    P -- "ASK" --> W["等待 session.approve 或 session.deny"]
    W -- "deny" --> X3["错误结果：拒绝原因"]
    W -- "超过 permissionTimeout" --> X4["错误结果：执行确认已超时"]
    W -- "approve" --> P
    P -- "全部 ALLOW" --> B1["逐个调用 ToolExecutionHook.before"]
    H1 -- "返回 null" --> X5["错误结果：Tool call cancelled by before hook"]
    H1 -- "返回 ToolCall" --> Q["向 ToolRuntime 申请执行许可"]
    Q -- "排队失败、超时、取消或运行时已关闭" --> X6["错误结果"]
    Q -- "获得许可" --> T["逐个调用 ToolExecutionHook.takeover"]
    T -- "某个钩子返回非 null" --> R
    T -- "全部返回 null" --> G["内置插件执行：PluginManager.execute"]
    G --> R["释放许可后逐个调用 ToolExecutionHook.after"]
    R --> O["结果经 REST POST /api/v1/agents/client/call/result 回传"]
    O -. "结果带 suspend 声明" .-> S["会话进入 WAITING，等待外部回填"]
```

关于这张图，有三点需要留意。

- 权限判定与 `before` 都发生在申请执行许可之前。等待审批的工具不占用工具运行时的并发名额，但会阻塞该会话的事件循环，详见下文「ASK 审批流程」一节。
- `takeover` 按注册顺序逐个调用，第一个返回非 `null` 结果的钩子生效，后面的钩子不再调用。所有钩子都返回 `null` 时才执行内置插件。
- `after` 在执行许可释放之后运行，可以观察或改写结果，包括带 `suspend` 声明的结果。

## 上手：四类钩子的最小示例

下面的示例共用同一个智能体构建方式。`baseUrl`、`apiKey`、`flowId` 的取值方式见 [getting-started.md](getting-started.md)。

```java
TaiyiAgent agent = TaiyiAgent.builder()
        .baseUrl(baseUrl)      // 平台地址
        .apiKey(apiKey)        // 后台 API Key
        .flowId(flowId)        // 不填则使用服务端默认 Flow
        .build();
```

### StreamHook：观察流式输出

`StreamHook` 是纯观察接口，返回值为 `void`，不能改变消息流。

```java
AgentSession session = agent.newSession();
session.onStream(new StreamHook() {
    @Override
    public void onChunk(String sessionId, String chunk) {
        System.out.print(chunk);                       // 增量正文，来自事件的 data.chunk
    }

    @Override
    public void onToolCallStatus(String sessionId, ToolCallStatus status) {
        if (status.isSuspended()) {                    // 工具调用进入挂起（waiting）状态
            System.out.println("工具已挂起: " + status.getCallId());
        }
    }
});
session.chat("你好");
session.await();
agent.shutdown();
```

`onChunk` 只在收到正文片段时触发，`onEvent` 对每个流事件都触发，包括心跳和错误。`onClose` 在当前这条流关闭时触发，无论正常还是异常，它与 `SessionHook.onClose` 的含义不同。

`StreamEvent` 提供 `isMessage()`、`isClientTool()`、`isMcpTool()`、`isBuiltIn()` 等类型判定，以及 `getMessageText()`、`getErrorMessage()` 两个便捷读取方法。挂起相关的判定有 `isToolSuspendCheckpoint()`、`isToolCallStatus()`、`isAgentLoopWaiting()`、`getCheckpointStatus()`、`getPauseReason()`、`getWaitingCallIds()`。事件类型的完整定义见 [protocol.md](protocol.md)。

`onToolCallStatus` 收到的 `ToolCallStatus` 是平台发布的公开快照，包含工具记录状态（waiting、uncertain 或终态）、已剥离 `result_token` 的挂起元数据，以及会签计票 `approval_tally`。这个方法只用于观察。回填结果或投票必须通过 `TaiyiAgent.suspendedToolCalls()` 或 `TaiyiAgent.externalToolResults()` 完成，不要在钩子里自行恢复执行循环。

### ToolExecutionHook：改写、接管与观察工具调用

```java
.onToolExecution(new ToolExecutionHook() {
    @Override
    public ToolCall before(String sessionId, ToolCall toolCall) {
        // 返回新的 ToolCall：后续按改写后的调用执行
        // 返回 null：取消本次执行，工具得到错误结果 "Tool call cancelled by before hook"
        return toolCall;
    }

    @Override
    public ToolResult takeover(String sessionId, ToolCall toolCall) {
        // 返回非 null：直接采用该结果，跳过内置插件
        // 返回 null：交给内置插件执行
        return null;
    }

    @Override
    public ToolResult after(String sessionId, ToolCall toolCall, ToolResult result) {
        // 返回新的 ToolResult：替换结果
        // 返回 null：保留原结果
        return result;
    }
})
```

三个方法的返回值含义不同，这是最容易出错的地方。

| 方法 | 返回原值 | 返回 `null` | 返回其他值 | 抛出异常 |
|------|---------|------------|-----------|---------|
| `before` | 继续执行 | 取消执行，形成错误结果 | 按改写后的调用执行 | 本次调用失败，错误文案以 `Before hook failed:` 开头 |
| `takeover` | 不适用 | 交给下一个钩子或内置插件 | 采用该结果，跳过内置插件 | 本次调用失败，且不再执行 `after` |
| `after` | 保留结果 | 保留结果 | 替换结果 | 只记录错误日志，结果不变 |

接管示例：把模型发出的 `get_weather` 调用替换为本地实现。完整可运行代码见 `ToolTakeoverExample`（[examples.md](examples.md)）。

```java
.onToolExecution(new ToolExecutionHook() {
    @Override
    public ToolResult takeover(String sessionId, ToolCall toolCall) {
        if ("get_weather".equals(toolCall.getName())) {
            ObjectNode weather = mapper.createObjectNode();
            weather.put("city", "Beijing");
            weather.put("temperature", 22);
            return ToolResult.success(toolCall.getId(), weather);   // 接管并返回成功结果
        }
        return null;                                                // 其他工具走内置插件
    }
})
```

`ToolCall` 的字段是 `id`、`name`、`arguments`（`JsonNode`）、`type`，以及上下文 `flowId`、`sessionId`、`runId`、`messageId`。

`ToolResult` 有三个工厂方法：`ToolResult.success(toolCallId, JsonNode)`、`ToolResult.error(toolCallId, String)` 和 `ToolResult.suspend(toolCallId, ToolSuspendPayload)`。第三个用于声明工具挂起，见下文「工具挂起声明」一节。

### PermissionHook：决定工具能否执行

`PermissionHook` 是一个函数式接口，可以直接用 lambda 注册。它必须实现 `onPermission`，返回一个 `CompletableFuture<Decision>`。

```java
.onPermission((sessionId, toolCall) -> {
    PermissionHook.Decision decision = "shell".equals(toolCall.getName())
            ? PermissionHook.Decision.ASK      // 转人工裁决
            : PermissionHook.Decision.ALLOW;   // 直接放行
    return CompletableFuture.completedFuture(decision);
})
.permissionTimeout(Duration.ofSeconds(300))    // ASK 等待与钩子求值的超时时间
```

三种返回值对应三种结果。

| `Decision` | 结果 |
|-----------|------|
| `ALLOW` | 继续执行 `before` 及后续步骤 |
| `DENY` | 工具得到失败结果，`reason` 回传给模型；没有 `reason` 时文案为 `Permission denied by hook` |
| `ASK` | 进入会话级审批等待，由调用方通过 `session.approve` 或 `session.deny` 裁决 |

分发器实际调用的是 `evaluate` 方法。它的默认实现包装 `onPermission`，并把 `reason` 设为 `null`。需要给模型附上拒绝原因时，覆写 `evaluate`。

```java
public interface PermissionHook {
    enum Decision { ALLOW, DENY, ASK }
    record PermissionResult(Decision decision, String reason) {}   // reason 随 DENY 回传模型

    CompletableFuture<Decision> onPermission(String sessionId, ToolCall toolCall);

    // 默认包装 onPermission（reason=null）；覆写 evaluate 可携带拒绝原因
    default CompletableFuture<PermissionResult> evaluate(String sessionId, ToolCall toolCall) {
        return onPermission(sessionId, toolCall)
            .thenApply(decision -> new PermissionResult(decision, null));
    }
}
```

`reason` 只在 `DENY` 时使用。`ASK` 时携带的 `reason` 不会被分发器读取。

### SessionHook：观察会话生命周期

```java
builder.onLifecycle(new SessionHook() {
    @Override
    public void onStart(String sessionId) {
        System.out.println("一轮执行开始: " + sessionId);
    }

    @Override
    public void onFinish(String sessionId) {
        System.out.println("一轮执行正常完成: " + sessionId);
    }

    @Override
    public void onInterrupt(String sessionId, String reason) {
        System.out.println("执行被中断: " + reason);
    }
});
```

`SessionHook` 的四个方法都返回 `void`，只用于观察。注册方法名是 `onLifecycle`，构建器与会话上都有这个方法。

```java
builder.onLifecycle(new SessionHook() { ... });   // 全局，作用于所有会话
session.onLifecycle(new SessionHook() { ... });   // 仅该会话
```

四个回调的语义如下。

- `onStart`：会话中每一轮执行启动时触发。
- `onFinish`：一轮执行正常完成。会话对象仍然可用，可以继续 `retry`、`repeat` 或发起新对话，它不表示会话销毁。
- `onInterrupt`：会话被中断或取消时触发，`reason` 是中断原因。
- `onClose`：会话真正关闭时触发。触发场景有三种：显式移除、被同 ID 的新会话替换、智能体 `shutdown`。每个会话最多触发一次。通过 `PluginManager.registerSessionHook` 注册的插件回调会同时收到通知。

## 参考：钩子的挂载与组合

### 挂载位置

| 挂载位置 | 作用范围 | 注册方法 |
|---------|---------|---------|
| 构建器 `TaiyiAgent.Builder` | 该智能体下的所有会话 | `onStream`、`onToolExecution`、`onPermission`、`onLifecycle` |
| 会话 `AgentSession` | 仅该会话 | 同名的四个方法 |
| Spring 容器 | 该智能体下的所有会话 | 声明四类钩子的 Bean，由启动器自动挂载，见 [spring-boot.md](spring-boot.md) |

构建器上的四类钩子都是列表，多次调用会按调用顺序追加。会话级钩子只影响该会话。

### 执行顺序

- 同一类钩子先执行全局的，再执行会话级的，两组内部都按注册顺序。Spring Boot 启动器按 `orderedStream()` 的顺序挂载容器中的 Bean。
- 权限钩子链的第一位是固定的：设置了 `permissionHook(PermissionHook)` 时是它，否则是默认的 `PermissionGate`。之后才是 `onPermission` 注册的钩子。
- 权限钩子链上任何一个钩子返回 `DENY`，调用立即以失败结束，后面的钩子不再执行。
- `before` 同样是全部执行，每个钩子收到前一个钩子返回的 `ToolCall`。

### 异常隔离

钩子抛出异常时的影响范围各不相同，下表是 `ToolDispatcher` 与会话实现的实际行为。

| 钩子方法 | 抛出异常时 |
|---------|-----------|
| `PermissionHook.evaluate` | 调用失败，错误文案以 `Permission check failed:` 开头 |
| `ToolExecutionHook.before` | 调用失败，错误文案以 `Before hook failed:` 开头 |
| `ToolExecutionHook.takeover` | 调用失败，错误文案以 `Takeover hook failed:` 开头，不执行 `after` |
| `ToolExecutionHook.after` | 只记录错误日志，工具结果不变 |
| `StreamHook` 的全部方法 | 只记录 WARN 日志，消息流不受影响 |
| `SessionHook` 的全部方法 | 只记录 WARN 日志，会话状态不受影响 |

## 权限判定

权限判定回答一个问题：这次工具调用能否执行。SDK 提供两层做法。第一层是三个内置策略，用一个枚举选择档位。第二层是细粒度的 `PermissionGate`，用规则、工具类别和写确认等配置项描述策略。两层都实现 `PermissionHook`，因此都可以被自定义钩子替换。

### 三种内置策略

`PermissionPolicy` 是一个实现了 `PermissionHook` 的枚举，有三个值：`AUTO`、`CONFIRM`、`READONLY`。通过 `builder.permissionPolicy(...)` 设置，`TaiyiAgent` 的默认值是 `READONLY`。数字人 `DigitalWorker` 的默认值是 `CONFIRM`。

下表是未设置 `permissionSettings` 时的行为。此时 SDK 以档位构造一个默认的 `PermissionGate`。

| 策略 | 适用场景 | 行为 | 风险 |
|------|---------|------|------|
| `READONLY` | 只需要查询和阅读的任务；默认档位 | 只读白名单内的工具放行，其余一律 `DENY` | MCP 工具、自定义注册的工具和 `run_subtask` 都会被拒绝，需要显式放行 |
| `CONFIRM` | 需要写文件或执行命令，但希望有人把关 | 写名单内的工具返回 `ASK`，其余放行 | 审批人成为吞吐瓶颈；等待超时会让调用失败 |
| `AUTO` | 无人值守、信任度高的任务 | 除下述两处例外，一律放行 | 高危命令由守卫拦截，其余命令不经人工确认；浏览器写操作按浏览器模式决定 |

`AUTO` 档有两处例外，它们不受档位控制。

- 文件写入工具 `file_edit` 和 `write_file` 由 `writeConfirmation` 决定，默认值是 `CONFIRM`，结果为 `ASK`。要全自动写入，需要把它设为 `DIRECT`。
- 浏览器与计算机类工具中的写操作由 `browserPermissionMode` 决定，默认值是 `ASK`。

配置值可以写成不区分大小写的字符串，`PermissionPolicy.fromKey` 接受 `auto`、`confirm`、`readonly`，无法识别时返回 `null`。

### 写操作的判定规则

`PermissionPolicy.isMutating(toolName)` 判断一个工具是否属于写操作。它是一份黑名单：在名单里的是写操作，不在名单里的按只读处理。

- Shell 与进程：`shell`、`bash`、`execute_command`、`shell_exec`、`process_stop`、`process_cleanup`、`task_stop`、`task_delete`、`task_cleanup`。
- 文件与本地状态：`write_file`、`file_edit`、`todo_write`、`document_unstructured`。
- 定时任务：`schedule_create`、`schedule_update`、`schedule_delete`、`schedule_toggle`。
- 技能：`skill_create`、`skill_upload`、`skill_delete`。
- 子任务与人工介入：`run_subtask`、`request_user_action`。
- 浏览器工具（`taiyiflow-in-chrome__` 前缀）：除 `tabs_context`、`read_text`、`read_console` 外全部视为写操作。
- 计算机工具（`taiyiflow-computer__` 前缀）：除 `displays_context`、`windows_context`、`screenshot` 外全部视为写操作。

写操作判定用于两处：`CONFIRM` 档决定是否返回 `ASK`，以及 `ask` 和 `plan` 请求模式下直接拒绝写操作工具。

### READONLY 的只读白名单

`READONLY` 档不使用上面的黑名单，而使用一份独立的白名单 `PermissionPolicy.isReadOnly(toolName)`。不在白名单里的工具一律拒绝，这种做法称为 fail-closed。

白名单包含以下内置只读工具：

`read_file`、`glob_files`、`search_files`、`list_files`、`search`、`grep`、`task_list`、`task_output`、`process_list`、`process_output`、`ask_user`、`skill_list`、`skill_fetch`、`image_understanding`、`audio_understanding`、`video_understanding`、`schedule_list`、`schedule_runs`、`session_context`。

浏览器与计算机工具沿用上面的只读后缀名单。

以下工具不在白名单内，在 `READONLY` 档会被 `DENY`。

- MCP 工具（`c_*`）。
- 通过 `PluginManager` 自定义注册的工具。
- 桌面端专属工具：`terminal_capture`、`terminal_read`、`get_sso_token`。
- `run_subtask` 与 `request_user_action`。

如果存量部署依赖这些工具，有两种办法。一是改用 `CONFIRM` 或 `AUTO` 档。二是在 `PermissionGate` 中添加显式 `allow` 规则，白名单的拒绝发生在规则匹配之后，因此显式 `allow` 规则可以豁免。

### 细粒度权限：PermissionGate

`PermissionGate` 位于 `io.taiyiflow.sdk.core.security` 包。它是默认的权限决策器，移植自 Electron 桌面端的审批逻辑。通过 `PermissionSettings` 配置，配置来源有三种：`builder.permissionSettings(PermissionSettings)`（`TaiyiAgent` 与 `DigitalWorker` 都有这个方法）、`worker.yml` 的 `permission` 块、Spring Boot 的 `taiyiflow.permission.*` 与 `taiyiflow.worker.permission.*` 配置。

`PermissionSettings` 是不可变对象，只能来自配置层。技能正文、模型参数和工具结果都无法修改权限规则。

| 配置项 | 取值 | 默认值 | 语义 |
|--------|------|--------|------|
| `policy` | `AUTO` / `CONFIRM` / `READONLY` | `READONLY` | 全局档位 |
| `rules` | 每条规则包含 action、工具名或命令前缀 | 空列表 | 显式规则，见下文 |
| `writeConfirmation` | `CONFIRM` / `DIRECT` | `CONFIRM` | 控制 `file_edit` 与 `write_file`：`CONFIRM` 返回 `ASK`，`DIRECT` 返回 `ALLOW`。deny 规则仍然优先 |
| `browserPermissionMode` | `ASK` / `FOLLOW_A_PLAN` / `SKIP_ALL_PERMISSION_CHECKS` | `ASK` | 浏览器与计算机类写操作的审批模式，独立于全局档位 |
| `categoryPolicies` | 键为 `shell`、`file`、`browser`、`skill`、`schedule`，值为三种档位 | 空 | 按工具类别覆盖全局档位 |

使用 `PermissionSettings.builder()` 时要注意：`policy` 的缺省值是 `READONLY`。显式传入 `permissionSettings` 后，`permissionPolicy(...)` 设置的档位不再生效，以 `PermissionSettings` 中的 `policy` 为准。

#### 规则的写法与优先级

```java
PermissionRule.of("deny", "shell", "rm ")      // 禁止 shell 工具执行以 rm 开头的命令
PermissionRule.of("allow", "read_file", null)  // 放行 read_file 工具
PermissionRule.of("ask", null, "git ")         // shell 命令以 git 开头时转人工确认
```

- `action` 取 `allow`、`deny`、`ask`，不区分大小写。无法识别的值按 `ask` 处理。
- `toolName` 与 `commandPrefix` 至少填一个，两者都为空的规则会被丢弃。两者都填时，必须同时命中才算匹配。
- 工具名与命令前缀在比较前会转为小写并去掉首尾空白。
- 多条规则同时命中时，优先级是 `deny` 最高，其次 `ask`，最后 `allow`。
- 命令前缀的匹配对象是 `ShellCommandAnalysis` 解析出的每个候选命令，因此经过一层包装的命令也能被规则命中。

配置示例：

```java
.permissionSettings(PermissionSettings.builder()
    .policy(PermissionPolicy.CONFIRM)                        // 全局档位
    .addRule(PermissionRule.of("deny", "shell", "rm "))      // 禁止删除命令
    .addRule(PermissionRule.of("allow", "read_file", null))  // 放行读文件
    .writeConfirmation(WriteConfirmation.CONFIRM)            // 写文件需要确认
    .browserPermissionMode(BrowserPermissionMode.ASK)        // 浏览器写操作需要确认
    .categoryPolicy(ToolCategory.SHELL, PermissionPolicy.CONFIRM)  // Shell 类单独设档位
    .build())
```

#### 决策顺序

以下顺序与 `PermissionGate.decide` 一致，前面的步骤一旦得出结论就不再继续。

浏览器与计算机类工具走独立的分支：

1. 规则命中 `deny`，返回 `DENY`。
2. 规则命中 `ASK`，返回 `ASK`。
3. 工具属于只读后缀名单，返回 `ALLOW`。
4. `browser` 类别或全局档位是 `READONLY`，返回 `DENY`。
5. 规则命中 `allow`，返回 `ALLOW`。
6. 按浏览器模式决定：`SKIP_ALL_PERMISSION_CHECKS` 返回 `ALLOW`；`FOLLOW_A_PLAN` 在档位为 `CONFIRM` 时返回 `ASK`，否则返回 `ALLOW`；`ASK` 返回 `ASK`。

其他工具按下面的顺序判断：

1. 计算生效档位：工具所属类别有覆盖配置时用类别档位，否则用全局档位。
2. 生效档位是 `READONLY`、工具不在只读白名单内，并且是写操作，返回 `DENY`。
3. 工具是 `file_edit` 或 `write_file`：规则命中 `deny` 返回 `DENY`；`writeConfirmation` 为 `DIRECT` 返回 `ALLOW`；否则返回 `ASK`。
4. 规则命中 `deny`，返回 `DENY`。
5. 规则命中 `ASK`，返回 `ASK`。
6. 命令无法完全解析：生效档位是 `AUTO` 时交给高危守卫，其余档位返回 `ASK`，并附带解析失败的原因。
7. 规则命中 `allow`，返回 `ALLOW`。这一步先于下一步的白名单拒绝，所以显式 `allow` 规则是 `READONLY` 档的豁免通道。
8. 生效档位是 `READONLY`，返回 `DENY`。
9. 生效档位是 `AUTO`：命令命中高危守卫时返回 `DENY`，否则返回 `ALLOW`。
10. 工具不是写操作，返回 `ALLOW`。
11. 返回 `ASK`。

显式 `allow` 规则只跳过第 8 步的白名单拒绝，不等于直接放行。例如在 `READONLY` 档为 `shell` 添加 `allow` 规则后，它会在第 10 步因属于写操作而返回 `ASK`。

#### 高危命令守卫

高危命令守卫 `DangerousCommandGuard` 只在生效档位为 `AUTO` 时参与判断，命中时直接 `DENY`。在 `CONFIRM` 档下，所有写操作命令本来就返回 `ASK`，由审批人判断。守卫覆盖的命令包括：

- 关机、重启与批量杀进程：`shutdown`、`reboot`、`killall`、`sudo`、`halt`、`poweroff`、`mkfs*`。
- 磁盘与文件系统破坏：`dd of=/dev/`。
- 删除根目录、家目录，或删除路径中含有未展开变量的命令。
- Fork 炸弹与反向 Shell。
- 敏感文件的读写、下载后落盘。
- `eval`、`env -S` 嵌套执行，以及多层 `shell -c` 包装。
- 间接执行：`find` 与 `gfind` 的 `-exec`、`-execdir`、`-ok`、`-okdir`、`-delete`。
- 通过 `git -c` 或 `git --config-env` 注入可执行配置项，例如 `alias.*`、`core.pager`、`core.editor`、`core.sshcommand`、`core.fsmonitor`、`credential.helper`、`diff.external`、`filter.*`。

#### 与 Electron 桌面端的差异

`PermissionGate` 的判定逻辑移植自 Electron 桌面端，以下是 Java SDK 有意做出的差异，Java 一侧都取更严格的做法。

- 没有未分类工具的兜底分支，统一按 `PermissionPolicy.isMutating` 判定。
- 高危命令守卫始终生效。Java 的 Shell 工具始终运行在沙盒目录与命令白名单之内，没有 Electron 中关闭沙盒后的豁免。
- 不移植 `skill_fetch` 的审查策略。Java 的技能供应有自己的安全边界，见 [skills.md](skills.md)。
- `READONLY` 档对浏览器写操作直接 `DENY`，Electron 是转人工确认。

Electron 桌面端可以调用操作系统级沙盒，例如 macOS 的 `sandbox-exec`。Java SDK 不提供这一层，只有沙盒目录、命令白名单和高危守卫。容器隔离由部署方负责，见 [deployment.md](deployment.md)。

### 自定义审批钩子

自定义 `PermissionHook` 适合规则无法用配置表达的场景，例如按用户、时段或业务单据状态决定是否放行。

```java
TaiyiAgent.builder()
    .permissionHook((sessionId, toolCall) -> {              // 替换默认的 PermissionGate
        boolean afterHours = LocalTime.now().isAfter(LocalTime.of(20, 0));
        PermissionHook.Decision decision = afterHours && "write_file".equals(toolCall.getName())
                ? PermissionHook.Decision.DENY
                : PermissionHook.Decision.ALLOW;
        return CompletableFuture.completedFuture(decision);
    })
    .permissionTimeout(Duration.ofSeconds(300))
    .build();
```

`permissionHook` 与 `onPermission` 的区别在于位置。`permissionHook` 设置的钩子取代 `PermissionGate`，位于权限钩子链的第一位，此前由 `permissionPolicy` 和 `permissionSettings` 配置的档位与规则都不再生效。`onPermission` 注册的钩子排在链的第一位之后，与默认的 `PermissionGate` 一起工作。

## ASK 审批流程

权限判定得出 `ASK` 后，这次工具调用进入会话级的审批等待，由调用方裁决。

```java
boolean accepted = session.approve(toolCallId);
boolean rejected = session.deny(toolCallId, "not allowed");
```

### 时序

```mermaid
sequenceDiagram
    participant S as 服务端流
    participant L as 会话事件循环
    participant H as PermissionHook
    participant K as 会话内审批表
    participant U as 调用方代码
    S->>L: client_tool 事件
    L->>H: evaluate(sessionId, toolCall)
    H-->>L: PermissionResult(ASK)
    L->>K: 按 toolCallId 登记并等待，上限为 permissionTimeout
    Note over L,K: 事件循环在此阻塞，不占用工具执行许可
    U->>K: session.approve(toolCallId) 或 session.deny(toolCallId, reason)
    alt approve
        K-->>L: ALLOW
        L->>L: 继续执行 before、takeover 或内置插件、after
        L-->>S: REST 回传执行结果
    else deny
        K-->>L: DENY 与拒绝原因
        L-->>S: REST 回传失败结果
    else 等待超过 permissionTimeout
        K-->>L: 超时
        L-->>S: REST 回传「执行确认已超时」
    end
```

### 裁决方式

- **批准**：`session.approve(toolCallId)` 返回 `true`，工具继续执行。
- **拒绝**：`session.deny(toolCallId, reason)` 返回 `true`，工具得到失败结果，`reason` 回传模型。`reason` 为空时文案是 `Permission denied by user`。
- **重复或未知的回执**：`toolCallId` 已经裁决、已经超时，或者不属于当前会话时，两个方法都返回 `false`。

### 超时

审批等待的上限是 `permissionTimeout`，默认 300 秒。构建器对这个值有两个约束：传 `Duration.ZERO` 表示永不超时；其他值必须在 10 到 6000 秒之间，否则抛出 `IllegalArgumentException`。

同一个超时也约束自定义 `PermissionHook` 返回的 `CompletableFuture`。钩子的 Future 在超时时间内没有完成，按超时处理。

超时的结果与拒绝不同。超时返回一个明确的超时错误，文案包含工具名和等待时长，提示模型改用不需要确认的方案，或等用户在线时重试。它不表示权限被拒绝。排队中的失效审批项会随超时清除。

### 多个待审批并存

审批登记表按会话隔离，每个会话有一张，表内以 `toolCallId` 为键。由此得到三条行为。

- 不同会话可以同时各有一个待审批的调用，各会话的 `approve` 与 `deny` 互不影响。
- 同一个会话内，工具调用在事件循环中依次处理。一个调用等待审批时，该会话后续的流事件会排队，因此同一会话通常只有一个待审批的调用。
- 如果会话注册了多个权限钩子，且不止一个钩子返回 `ASK`，每次 `ASK` 都需要单独裁决一次。前一次批准后，后一个钩子的 `ASK` 会重新登记。

会话中断、取消、暂停或恢复失败时，该会话所有待审批的调用都会以拒绝结束。拒绝原因有三种文案：`Session execution was interrupted` 用于中断、取消和本地发起的暂停，`Execution requires user resume` 用于远端发起的暂停，`Session execution failed` 用于恢复失败。

### 审批结果的保存范围

未确认的工具结果只保存在进程内存中。重新接入（attach）原执行之前会补偿重报，恢复（resume）时随检查点一起提交，不写入本地的权威结果库。审批与恢复的关系见 [execution-control.md](execution-control.md)。

### 数字人的审批

`DigitalWorker` 没有公开的 `approve` 与 `deny` 方法。它用 `approvalHandler`、`ApprovalChannel` 和 `ApprovalAudit` 三个组件处理审批，默认通过平台通道完成。详见 [digital-worker.md](digital-worker.md)。

从标准输入读取 approve 或 deny 的完整示例见 `LocalApprovalExample`（[examples.md](examples.md)）。

## 工具挂起声明（ToolResult.suspend）

工具挂起（Suspend）解决的是另一类问题。普通审批发生在工具执行之前，由本进程内持有 `AgentSession` 的调用方裁决，结论只有执行或不执行。工具挂起发生在工具已经受理之后，由平台之外的系统回填最终结果，结论可以是任意内容。

`takeover` 或插件的 `ToolHandler` 返回 `ToolResult.suspend(...)`，表示向平台声明：工具已受理，等待外部系统或审批人回填最终结果。

```java
SuspendMetadata metadata = SuspendMetadata.create()
        .correlationId("approval-" + UUID.randomUUID())   // 关联键，不超过 128 字符，外部系统按它回填
        .resultToken(oneTimeSecret)                        // 一次性回填密钥，平台只保存其 sha256
        .approvers("approver-a", "approver-b")             // 审批人，不超过 64 人
        .approval(ApprovalRule.quorum(2, 1))               // 会签规则：any()、all(rejectMin) 或 quorum(min, rejectMin)
        .put("reason", "production-release");              // 业务字段，保留的元数据键不能用 put 覆盖
return ToolResult.suspend(toolCall.getId(),
        metadata.toPayload("等待外部审批系统回填最终结果", OffsetDateTime.now().plusMinutes(30)));
```

挂起声明与普通审批的区别如下。

| 对比项 | 普通审批（`ASK`） | 工具挂起（`ToolResult.suspend`） |
|--------|------------------|-------------------------------|
| 发生时机 | 工具执行之前 | 工具已受理，尚未得到最终结果 |
| 裁决方 | 持有会话的调用方，在本进程内 | 平台外的用户、审批人或外部系统 |
| 结论 | 执行或不执行 | 任意的结果内容 |
| 裁决入口 | `session.approve` / `session.deny` | `suspendedToolCalls()` 或 `externalToolResults()` |
| 超时 | `permissionTimeout`，由 SDK 计时 | `deadline`，由服务端计时 |
| 超时后的结果 | 超时错误 | 按失败自动回填 |

回传给平台的挂起载荷只包含 `suspend` 字段，`success`、`result` 和 `error` 会被省略。`SuspendMetadata` 与 `ToolSuspendPayload` 的 `toString` 不会输出 `result_token`。

### 会话进入 WAITING 后会发生什么

平台收到挂起声明后冻结本轮执行的检查点，原因是 `tool_suspend`，状态为 `waiting`。会话随之进入 `WAITING` 状态。

- `StreamHook.onClose` 被调用，原因是 `Waiting for external tool results`。`SessionHook.onFinish` 不会被调用，因为这一轮执行还没有结束。
- `session.await()` 返回。此时调用 `session.chat(...)` 会被拒绝。
- 与用户暂停不同，其余正在执行的工具不会被取消。迟到的工具结果仍然会回传平台。
- 等待中的检查点不会出现在可恢复检查点列表里。查询挂起的调用要用 `agent.suspendedToolCalls().listWaiting()`。

### 如何回填与恢复

回填有三个通道，按回填方的身份选择。

| 回填方 | 用法 |
|--------|------|
| 当前登录用户 | `agent.suspendedToolCalls().submitResults(sessionId, request)` |
| 会签的审批人 | `agent.suspendedToolCalls().castDecision(runId, callId, "approve" 或 "reject", comment, result)` |
| 外部系统 | `agent.externalToolResults().submitWithResultToken(request, resultToken)` 或 `submitAsServiceAccount(request)` |

- 会签模式不是 `any` 时，不能直接回填结果，服务端返回 409，错误码为 `approval_vote_required`。审批人必须通过 `castDecision` 投票。
- `deadline` 到期后，服务端自动按失败回填，客户端不需要自己实现超时。
- 全部挂起的调用都收到结果后，检查点变为 ready。`TaiyiAgent` 形态下，调用 `session.resume()` 恢复执行。`DigitalWorker` 由平台通过协同连接下发恢复通知，自动处理。
- 挂起声明一旦被平台记录为 waiting、uncertain 或终态，就视为已受理。声明回传失败进入补传队列后，只做对账，不重发。挂起声明也不会出现在恢复请求的 `tool_results` 中。

回填请求的写法、幂等约束和错误码见 [execution-control.md](execution-control.md)，可运行示例见 `ToolSuspendApproval`（[examples.md](examples.md)）。

## ask_user 不是默认的钩子能力

`ask_user` 工具向用户提出结构化问题并等待回答。它由独立的服务提供接口 `UserInteractionHandler` 提供，四个钩子都不隐含这个能力。

使用时必须显式注册，并传入处理器的实现：

```java
BuiltinPlugins.registerAskUser(agent.getPluginManager(), handler);
```

处理器缺失或为 `null` 时，SDK 记录一条 WARN 日志，并且不注册 `ask_user`。这不代表用户交互能力已经可用。示例模块中的 `ConsoleUserInteractionHandler` 演示了控制台接入方式，业务系统可以替换为自己的界面或工单系统。

## 边界与限制

- **观察类钩子不能改变执行结果。** `StreamHook` 与 `SessionHook` 的方法都返回 `void`。`StreamHook.onToolCallStatus` 只用于观察，回填与投票必须走平台客户端。
- **权限钩子只有三种结论。** 自定义 `PermissionHook` 只能返回 `ALLOW`、`DENY` 或 `ASK`。需要任意内容的最终结果时，使用工具挂起。
- **审批等待只在进程内存中。** `ASK` 的等待状态不持久化，进程重启后无法找回。需要跨进程等待的审批，使用工具挂起，由平台保存状态。
- **审批等待会阻塞会话的事件循环。** 等待期间该会话的后续事件会排队。需要并行处理多个工具调用时，使用多个会话。
- **`READONLY` 档会拒绝所有未知的工具。** 新接入的 MCP 工具或自定义工具在默认档位下不可用，需要调整档位或添加规则。
- **高危命令守卫只在 `AUTO` 档生效。** `CONFIRM` 档下由审批人判断命令是否安全。
- **钩子只对注册它的范围生效。** 构建器上注册的钩子对该智能体的所有会话生效，会话上注册的钩子只对该会话生效。

## 常见问题排查

### 工具总是被拒绝

先看工具收到的错误文案，它指出了拒绝的来源。

| 错误文案 | 原因 | 处理办法 |
|---------|------|---------|
| `只读模式仅允许白名单内的只读工具 (...)` | 当前档位是 `READONLY`，工具不在只读白名单内，且不是写操作 | 改用 `CONFIRM` 或 `AUTO` 档，或添加 `allow` 规则 |
| `只读模式禁止执行该工具 (...)` | 当前档位是 `READONLY`，工具是写操作 | 改用 `CONFIRM` 或 `AUTO` 档 |
| `Tool ... 命中权限规则 (deny)` 或 `命令 "..." 命中权限规则 (deny)` | 命中了一条 `deny` 规则 | 检查 `rules` 配置 |
| `Permission denied by hook` | 某个自定义 `PermissionHook` 返回了 `DENY`，且没有给出原因 | 覆写 `evaluate` 并提供 `reason` |
| `Permission denied by user` | 审批人调用了 `session.deny`，且没有给出原因 | 正常业务结果，无需处理 |
| `Mutating tools are disabled in ask mode` 或 `... in plan mode` | 请求模式是 `ask` 或 `plan`，工具是写操作 | 更换请求模式，或改用只读工具 |
| `Tool is not present in the subtask capability snapshot` | 调用发生在受控子任务中，工具不在该子任务的能力清单内 | 调整子任务的能力清单，见 [digital-worker.md](digital-worker.md) |

### 设置了档位却没有生效

依次检查以下三项。

1. 是否同时设置了 `permissionSettings`。显式设置后，档位以 `PermissionSettings.policy` 为准，`permissionPolicy(...)` 被忽略。`PermissionSettings.builder()` 的 `policy` 缺省值是 `READONLY`。
2. 是否设置了 `permissionHook`。它会取代默认的 `PermissionGate`，档位、规则、写确认和浏览器模式都不再参与判断。
3. 策略是否只对 `AUTO` 档有效。例如希望文件写入不经确认，在 `AUTO` 档下仍需把 `writeConfirmation` 设为 `DIRECT`。

### 钩子没有被调用

- **钩子注册在别的会话上。** 会话级钩子只对该会话生效。检查注册时使用的是构建器还是另一个会话对象。
- **`takeover` 返回了 `null`。** 返回 `null` 表示不接管，工具会继续交给内置插件。
- **工具名不一致。** `takeover` 与 `onPermission` 中按 `toolCall.getName()` 判断时，名称必须与流事件中的名称完全一致。MCP 工具的名称以 `c_` 开头。
- **希望观察插件的生命周期。** 通过 `PluginManager.registerSessionHook` 注册的回调只会收到 `onFinish` 与 `onClose`，不会收到 `onStart` 与 `onInterrupt`。

### approve 或 deny 返回 false

`false` 表示这个 `toolCallId` 在当前会话中没有等待中的审批。可能的原因有三种：已经被裁决过，已经超时，或者该调用属于另一个会话。审批登记表按会话隔离，需要用发起调用的那个会话对象来裁决。

### 自定义权限钩子返回 ASK 后，附带的 reason 没有出现

`PermissionResult.reason` 只在 `DENY` 时回传模型。`ASK` 时由审批人通过 `session.deny` 给出拒绝原因。

### 多个钩子的执行顺序与异常

- 同类钩子先全局后会话，各自按注册顺序。
- 权限钩子链上任何一个 `DENY` 都会立即结束调用。
- `before` 或 `takeover` 抛出异常会让本次调用失败。`after`、`StreamHook` 与 `SessionHook` 抛出异常只记录日志，不影响执行。各方法的具体表现见上文「异常隔离」。

### 审批等待期间会话没有反应

等待审批期间，该会话的事件循环处于阻塞状态，后续的流事件会排队。这是设计行为，目的是让审批在占用工具执行名额之前完成。等待时间超过 `permissionTimeout` 后，调用以超时错误结束，事件循环继续处理后续事件。需要同时处理多个工具调用时，使用多个会话。
