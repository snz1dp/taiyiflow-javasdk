# 内置工具插件

`taiyiflow-sdk-plugins` 模块为 `TaiyiAgent` 提供本地工具（tool）执行能力：模型通过工具调用读写沙盒内的文件、搜索代码、执行白名单命令、理解媒体内容、查询会话上下文等。它解决的问题是让平台上的智能体能够在你自己的 Java 进程里安全地完成"动手"类工作，而不必把文件或命令执行交给远端。当你需要让模型操作本地工作区，或需要为数字员工（Digital Worker）装配工具时使用本模块。工具的权限审批与钩子链路在 [hooks.md](hooks.md) 中说明，技能（Skill）工具的配置在 [skills.md](skills.md) 中说明，本文只在涉及处给出摘要并链接过去。

## 内置工具一览

下表的"只读"一列对应 `PermissionPolicy.isReadOnly(toolName)`：取值为"是"的工具在默认的 `READONLY` 权限档位下直接放行，取值为"否"的工具会被 `READONLY` 拒绝，需要显式 allow 规则或更高的权限档位，详见 [hooks.md](hooks.md) 的 PermissionPolicy 一节。

| 工具名 | 所属插件 | 只读 | 用途 | 前置条件 |
|--------|----------|------|------|----------|
| `shell`、`bash`、`execute_command`、`shell_exec` | `ShellPlugin` | 否 | 执行一条白名单内的本地命令，四个名字是同一处理器的别名 | 注册 Shell 插件并提供命令白名单 |
| `process_list`、`task_list` | `ShellPlugin` | 是 | 列出当前会话的后台进程 | 同上 |
| `process_output`、`task_output` | `ShellPlugin` | 是 | 增量读取后台进程的输出 | 同上，且持有 `process_handle` |
| `process_stop`、`task_stop` | `ShellPlugin` | 否 | 停止一个后台进程及其子孙进程 | 同上 |
| `process_cleanup`、`task_delete`、`task_cleanup` | `ShellPlugin` | 否 | 清理已结束的后台进程句柄 | 同上 |
| `read_file` | `FilePlugin` | 是 | 读取沙盒内的 UTF-8 文件 | 注册 File 插件并提供沙盒根目录 |
| `write_file` | `FilePlugin` | 否 | 整体写入一个 UTF-8 文件 | 同上 |
| `file_edit` | `FilePlugin` | 否 | 对文件做精确字符串替换 | 同上 |
| `list_files` | `FilePlugin` | 是 | 列出某一目录下一层的条目 | 同上 |
| `search`、`grep` | `SearchPlugin` | 是 | 在沙盒内做文本或正则搜索，两个名字是同一处理器的别名 | 注册 Search 插件并提供沙盒根目录 |
| `glob_files` | `SearchPlugin` | 是 | 按 glob 模式列出沙盒内的文件 | 同上 |
| `search_files` | `SearchPlugin` | 是 | 带过滤、分页和多种输出模式的搜索，参数与桌面端同名工具对齐 | 同上 |
| `document_unstructured` | `MediaUnderstandingPlugin` | 否 | 上传文档到服务端做结构化解析 | 注册媒体插件；服务端 `/config` 声明支持 `document_understanding` 特性，并配置了对应的 Flow |
| `image_understanding` | `MediaUnderstandingPlugin` | 是 | 上传图片到服务端做内容理解 | 同上，特性为 `image_understanding` |
| `audio_understanding` | `MediaUnderstandingPlugin` | 是 | 音频转写与内容分析 | 同上，特性为 `audio_understanding` |
| `video_understanding` | `MediaUnderstandingPlugin` | 是 | 视频画面、语音与整体内容分析 | 同上，特性为 `video_understanding` |
| `skill_list`、`skill_fetch` | `SkillTools` | 是 | 列出可见技能、读取技能正文或附件 | 按 [skills.md](skills.md) 配置技能来源 |
| `skill_create`、`skill_upload`、`skill_delete` | `SkillTools` | 否 | 创建、上传、删除技能 | 同上 |
| `session_context` | `SessionContextPlugin` | 是 | 返回当前会话身份、能力快照与 Flow Metadata | 注册时提供一个 `FlowMetadata` 提供者 |
| `ask_user` | `AskUserPlugin` | 是 | 向用户发起结构化提问 | 注入 `UserInteractionHandler`，否则不会注册 |
| `request_user_action` | `RequestUserActionPlugin` | 否 | 请用户本人完成登录、授权等操作并挂起等待 | 显式开启；平台 `/config` 的 `feature_flags.support_suspend` 为 true |
| `todo_write` | `TodoPlugin` | 否 | 整体替换当前会话的瞬态待办列表 | 注册 Todo 插件 |
| `schedule_list`、`schedule_runs` | `ScheduleTools` | 是 | 查询平台定时任务及其执行记录 | 注册定时工具并提供 `RestClient` |
| `schedule_create`、`schedule_update`、`schedule_delete`、`schedule_toggle` | `ScheduleTools` | 否 | 创建、修改、删除、启停平台定时任务 | 同上；创建和修改还要求提供可信路由 `ScheduleRoute` |
| `taiyiflow-in-chrome__tabs_context`、`…__read_text`、`…__read_console` | `taiyiflow-sdk-browser` | 是 | 读取浏览器标签与页面文本、控制台 | 引入浏览器模块并用 `BrowserToolProvider` 注册 |
| 其余 `taiyiflow-in-chrome__*` 工具 | `taiyiflow-sdk-browser` | 否 | 导航、点击、输入、截图等页面操作 | 同上 |

### 一次工具调用的完整路径

所有工具，不论内置还是自定义，都注册在 `PluginManager` 中，并由 `ToolDispatcher` 统一分发。模型看到的工具清单来自注册时附带的工具定义（`ToolDefinition`），它随对话首帧的 `available_tools` 与 `client_mcp_servers` 字段发给服务端。

```mermaid
flowchart LR
    L["模型决定调用工具"] --> B["后端发出 client_tool 流事件"]
    subgraph SDK["本地 SDK 进程"]
        S["AgentSessionImpl 解析出 ToolCall"]
        T["ToolDispatcher 检查能力快照与请求模式"]
        P["PermissionHook 权限判定"]
        H1["ToolExecutionHook.before"]
        R["ToolRuntime 并发调度与超时"]
        TK["ToolExecutionHook.takeover"]
        PM["PluginManager 按工具名查找处理器"]
        PL["插件处理器执行"]
        H2["ToolExecutionHook.after"]
        RP["ToolResultReporter 回传结果"]
    end
    B --> S --> T --> P --> H1 --> R --> TK
    TK -->|"takeover 返回非空: 使用调用者的结果"| H2
    TK -->|"takeover 返回 null"| PM --> PL --> H2
    H2 --> RP --> B2["后端把结果交还给模型"]
    RP -.->|"REST POST /api/v1/agents/client/call/result"| B2
```

各环节的行为与失败方式：

1. **能力快照与请求模式**。工具名不在当前子任务的能力快照内时返回错误 `Tool is not present in the subtask capability snapshot`；请求模式为 `ask` 或 `plan` 时，写操作名单内的工具返回 `Mutating tools are disabled in <mode> mode`。
2. **权限判定**。`PermissionHook` 返回 DENY 时把原因作为工具错误结果返回；返回 ASK 时等待审批，默认最多等待 300 秒，超时返回"执行确认已超时"的错误文案。
3. **before 钩子**。可以改写工具调用；返回 null 表示取消，错误文案为 `Tool call cancelled by before hook`。
4. **并发调度**。只有 takeover 与插件执行这一段占用调度器的执行配额。默认全局并发 8、每会话并发 2、队列容量 128、单次执行超时 60 秒，可通过 `TaiyiAgent.Builder.toolRuntimeConfig(...)` 调整。队列满时返回 `Tool execution queue is full`，超时时返回 `Tool execution timed out after <毫秒> ms`。
5. **执行**。`PluginManager` 找不到处理器时返回 `No handler for tool: <name>`。处理器抛出的异常被捕获并转换为错误结果，不会向上冒泡。
6. **after 钩子与回传**。after 钩子可以观察或改写结果；最终结果经 REST 接口 `POST /api/v1/agents/client/call/result` 回传，回传失败时进入补偿发件箱，见 [execution-control.md](execution-control.md)。

## 安全默认与注册方式

### 默认不注册任何工具

直接用 `TaiyiAgent.builder(...)` 构建的智能体不注册任何插件，模型因此不会看到任何本地工具，也就无法触发本地执行。这是有意的设计：每一类本地能力都由使用方显式打开，并自行划定沙盒根目录和命令白名单。数字员工（Digital Worker）遵循同一口径，内置工具默认关闭，需调用 `enableBuiltinTools(...)`。

注册只是第一步。默认权限档位为 `READONLY`，上表中"只读"为"否"的工具即使在 `READONLY` 下注册了也会被拒绝执行。要让写类工具生效，需要配置更高的权限档位或显式 allow 规则，详见 [hooks.md](hooks.md)。

Spring Boot 启动器（Starter）是上述规则的例外：它按配置自动注册，`taiyiflow.plugins.shell`、`taiyiflow.plugins.files`、`taiyiflow.plugins.search` 默认均为 `true`，`taiyiflow.plugins.media` 默认为 `false`；沙盒根目录由 `taiyiflow.sandbox-root` 指定，默认 `/tmp/taiyiflow-sandbox`；命令白名单由 `taiyiflow.allowed-shell-commands` 指定，默认 `ls`、`cat`、`echo`、`date`、`whoami`、`pwd`；单条命令超时由 `taiyiflow.plugins.shell-command-timeout` 指定，缺省使用插件默认值 30 秒。整体集成方式见 [spring-boot.md](spring-boot.md)。

### 三种注册方式

```java
PluginManager pm = agent.getPluginManager();
Path sandbox = Path.of("/data/workspace");

// 方式一：全量注册。Shell 13 个 + File 4 个 + Search 4 个，共 21 个工具。
// Shell 与 File 共享同一个 WorkspaceAudit 实例，文件工具的写入会被后台进程的产物扫描识别为本会话所为。
BuiltinPlugins.registerAll(pm, sandbox, List.of("git", "ls", "python3"));
BuiltinPlugins.registerAll(pm, sandbox, List.of("git"), 120);   // 第四个参数：shell 超时秒数

// 方式二：只读注册。search / grep / glob_files / search_files / read_file / list_files，共 6 个工具。
// 不注册任何能修改文件或执行命令的工具。
BuiltinPlugins.registerReadOnly(pm, sandbox);

// 方式三：单独注册某个插件，自由组合。
ShellPlugin.register(pm, sandbox, List.of("git"));       // 可再追加超时秒数
FilePlugin.register(pm, sandbox);                        // read_file / write_file / file_edit / list_files
FilePlugin.registerReadOnly(pm, sandbox);                // 仅 read_file / list_files
SearchPlugin.register(pm, sandbox);                      // search / grep / glob_files / search_files
```

如何选择：

- 只需要让模型"看"工作区，例如代码问答、资料检索，用只读注册。它与默认的 `READONLY` 权限档位天然匹配，不需要额外的权限配置。
- 需要模型生成或修改文件，但不希望它执行命令，用单独注册：`FilePlugin.register` 加 `SearchPlugin.register`。此时需把权限档位调到 `CONFIRM` 或配置 allow 规则，否则写入会被拒绝。
- 需要模型运行脚本或构建命令，用全量注册，并把命令白名单压到最小。白名单是 Shell 工具唯一的安全边界，见下文 Shell 一节。

注册时插件会把自身登记为可关闭资源（closeable），`agent.shutdown()` 时自动清理；`PluginManager.close()` 也可以单独触发。

### 本地工具执行需要协同连接

注册插件只是让首帧携带工具清单。后端在派发 `client_tool` 事件之前会校验发起本次对话的客户端是否有在线的协同 WebSocket 连接。只建了对话流而没有调用 `TaiyiAgent.builder().enableCollaboration()` 时，工具调用会被置为 `pending` 并带 `wait_reason="origin_offline"` 挂起等待，默认等待 300 秒；SDK 侧的表现是只收到心跳事件直到超时，这不是缺陷。需要模型驱动本地工具时必须开启协同，并且协同连接的 `clientId` 与 `deviceId` 要和对话身份一致，Builder 缺省即复用同一组身份。协同连接的配置见 [agent-and-session.md](agent-and-session.md)。

## Shell 插件：ShellPlugin

### 构造与注册

```java
new ShellPlugin(Path workingDirectory, List<String> allowedCommands);                    // 超时 30 秒
new ShellPlugin(Path workingDirectory, List<String> allowedCommands, long timeoutSeconds);
new ShellPlugin(Path workingDirectory, List<String> allowedCommands, long timeoutSeconds,
                WorkspaceAudit.Limits auditLimits);
new ShellPlugin(Path workingDirectory, List<String> allowedCommands, long timeoutSeconds,
                WorkspaceAudit workspaceAudit);

// 注册入口内部会创建 ShellPlugin，并额外注册会话钩子用于清理后台进程与审计状态
ShellPlugin.register(pm, workDir, allowedCommands);
ShellPlugin.register(pm, workDir, allowedCommands, timeoutSeconds);
ShellPlugin.register(pm, workDir, allowedCommands, timeoutSeconds, workspaceAudit);
```

- `workingDirectory` 为 null 时回退为 SDK 进程的当前目录。
- `allowedCommands` 为 null 或空列表时拒绝一切命令。
- 前台输出最多保留 1,000,000 个字符，超出部分被截断并置 `outputTruncated=true`，进程继续运行到结束。
- 前台超时默认 30 秒，到期后强制结束进程及其全部子孙进程，返回 `timedOut=true`。

### 命令如何被解析

`ShellPlugin` 不经过系统 shell（如 `/bin/sh`）。它用自带的分词器把 `command` 字符串切成参数列表，再直接用 `ProcessBuilder` 启动第一个词元所指的可执行文件。分词规则如下：

- 单引号内的内容原样保留，不处理转义。
- 双引号内的内容保留，反斜杠可以转义字符。
- 引号外的反斜杠转义下一个字符。
- 空白字符分隔参数，引号本身被去掉。
- 引号未闭合或转义悬空时返回错误 `Invalid command: unterminated quote or escape`。

因此下列常见的 shell 写法都不生效，它们会作为普通字符传给被调用的程序：管道、输入输出重定向、命令替换、变量展开、通配符展开、`~` 展开、`&&` 与 `||`、`cd` 等内建命令。需要这些能力时，把多个步骤拆成多次工具调用，或者把逻辑写进脚本后用解释器执行。命令会继承 SDK 进程的全部环境变量，请勿在启动 SDK 的环境中放置不该让命令看到的秘密。

### 参数

`shell`、`bash`、`execute_command`、`shell_exec` 四个工具共用同一份参数定义与同一处理器。下表只列出处理器实际读取、且工具定义中已声明的参数。

| 参数 | 类型 | 必填 | 默认值 | 说明 |
|------|------|------|--------|------|
| `command` | string | 是 | 无 | 可执行文件与参数组成的命令字符串，按上述规则分词。缺失时返回 `Missing 'command' argument` |
| `cwd` | string | 否 | 构造时的工作目录 | 命令的工作目录。相对路径基于工作目录解析，必须位于工作目录内，且必须已经存在并且是目录，否则返回 `Working directory escapes the shell sandbox` 或文件系统原始错误信息 |
| `background` | boolean | 否 | false | 为 true 时转为后台进程，立即返回 `started=true` 与 `process_handle`，详见"后台进程"一节 |
| `scan_workspace` | boolean | 否 | 自动判定 | 是否在命令执行前后对比工作区变更，补报未声明的文件变更。显式传入时以传入值为准；未传入时按"自动扫描判定"决定 |
| `fileOperations` | array | 否 | 空 | 声明式文件操作列表，每个条目含 `type` 与 `path`，可选 `newPath` 与 `is_artifact`。详见"工作区变更审计"一节 |

关于参数名有两点需要知道。第一，处理器同时兼容蛇形命名（snake case）的别名 `scanWorkspace` 与 `file_operations`，但工具定义只声明驼峰命名（camel case）的形式，并且工具定义设置了 `additionalProperties=false`，因此应让模型只传上表中的参数名。第二，SDK 不校验未知参数，传了上表以外的参数会被静默忽略，不会报错也不会生效。特别提醒：`ShellPlugin` 没有逐次调用的 `timeout`、`env`、`stdin`、`rawCommand`、`args`、`taskName` 这些参数，命令超时只能在构造插件或注册时统一设定。

### 命令白名单

白名单的匹配规则是：取分词后的**第一个词元**，与白名单字符串做**精确匹配**。匹配时不做路径归一化，也不取文件名部分。由此可以推出几条实际结论：

- 白名单写 `git`，则 `git status` 可以执行，`/usr/bin/git status` 不能，因为第一个词元是 `/usr/bin/git`。
- 要允许 `./mvnw`，必须把字符串 `./mvnw` 原样写进白名单。
- 白名单只看第一个词元，其后参数不受限。`git` 在白名单内意味着 `git` 的所有子命令都可执行，包括会修改仓库或触发网络访问的子命令。配置时请按"这个程序能做的最危险的事"来评估，而不是按预期用法评估。
- 白名单内容完全由使用方决定，SDK 不内置任何命令，也不对白名单本身做安全审查。更细粒度的拦截由权限层的高危命令守卫负责，见 [hooks.md](hooks.md)。

不在白名单时返回错误 `Command not in whitelist: <command>`，此时进程尚未启动。

### 工作目录不是操作系统级沙盒

`cwd` 参数经过两道校验：先做词法上的规范化并要求位于工作目录之下，再对两者解析真实路径（`toRealPath`，符号链接会被解析）后重复同样的检查。这保证的是"命令在哪个目录下启动"，仅此而已。

它**不能**阻止命令访问工作目录之外的文件。命令以 SDK 进程的操作系统用户身份运行，拥有该用户的全部权限：`cat /etc/hosts` 可以读出系统文件，白名单内的解释器可以执行任意代码。因此文档把 Shell 的工作目录称为沙盒只是沿用参数名，真正的隔离边界是命令白名单与权限层。若需要强隔离，请在容器或低权限账户中运行 SDK，部署方式见 [deployment.md](deployment.md)。

文件路径的严格沙盒由 `FilePlugin` 与 `SearchPlugin` 提供，见对应章节。

### 前台执行的返回值

命令正常结束（不论退出码是否为 0）都返回成功结果，结构如下：

| 字段 | 说明 |
|------|------|
| `output` | 标准输出与标准错误合并后的文本。前台执行时两者合并为一个流 |
| `outputTruncated` | 输出是否因超过 1,000,000 字符被截断 |
| `exitCode` | 进程退出码。非 0 不视为工具错误，需要模型根据退出码自行判断 |
| `file_operations` | 声明与扫描合并后的文件变更列表，仅在有变更时出现 |
| `workspace_audit` | 审计元数据，仅在本命令启用了扫描时出现 |

超时的情况不同：结果里带有截至超时时刻的 `output`、`outputTruncated` 与 `timedOut=true`，整体作为错误结果返回，错误文案为 `Command timed out after <秒数>s`。注意把 shell 超时设为 60 秒以上时，还要同步调大工具调度器的单次执行超时（默认 60 秒），否则工具调用会先被调度器以 `Tool execution timed out after …` 终止。

### 递归 grep 默认排除目录

当命令是 `grep` 且带 `-r`、`-R`、`--recursive` 或 `--dereference-recursive` 时，SDK 会在参数最前面自动追加一组 `--exclude-dir=<目录>`，跳过与 `search_files` 相同的默认排除目录（清单见 `FileSearchSkipDirs.DEFAULT`，包括 node_modules、.git、dist、build 等）。这样做的原因是依赖与构建目录动辄包含十万量级的文件，一次递归 grep 可能耗尽时间预算，而模型几乎不会需要其中的结果。

规则细节：

- 判断命令名时取词元的文件名部分并转为小写，`/usr/bin/grep` 同样会被识别。
- 调用方已经显式传入 `--exclude-dir` 或 `--no-exclude-dir` 时不再追加，由调用方完全控制。
- `--` 之后的词元不参与判断。
- 非递归的 grep 与其他命令不受影响。
- 追加发生在白名单校验之后，不影响白名单匹配。

排除目录清单中有少量带通配符的条目（如 `*.egg-info`），它们只在 shell grep 的 `--exclude-dir` 中生效，按目录名精确比较的搜索工具不会命中它们。

### 工作区变更审计：scan_workspace 与 fileOperations

命令的输出只能告诉模型命令"说了什么"，不能告诉它命令"写了什么"。工作区审计就是为了回答后者：命令结束后，模型需要知道哪些文件被创建、修改或删除，才能继续处理这些产物。审计有两条互补的通道。

**声明通道（`fileOperations`）**。由模型在调用时声明本次命令将涉及的文件，适用于路径事先已知的情况。每个条目的字段如下。

| 字段 | 必填 | 说明 |
|------|------|------|
| `type` | 是 | 取值 `read`、`create`、`edit`、`delete`、`rename` 之一 |
| `path` | 是 | 目标路径，相对工作目录解析，不得逃逸工作目录，也不得指向符号链接。不满足的条目被静默忽略 |
| `newPath` | 否 | 仅 `rename` 使用，规则同 `path`。也接受别名 `new_path` |
| `is_artifact` | 否 | 默认 true。设为 false 表示该文件是临时脚本或中间文件，不出现在结果的变更列表中 |

`type` 或 `path` 不是非空白字符串的条目整条忽略。

**扫描通道（`scan_workspace`）**。命令执行前后各做一次有界的工作区元数据扫描，对比差异得到 create、edit、delete。它覆盖模型没有声明到的文件，例如脚本内部生成的输出。未显式传入 `scan_workspace` 时的自动判定规则是：

- 解释器命令自动扫描，包括 python、python3、node、deno、bun、bash、sh、zsh。
- 构建命令在参数中含 run、build、install、test、generate、compile、package 之一时自动扫描，包括 npm、yarn、pnpm、mvn、mvnw、gradle、gradlew、cargo、go、make。
- 其他命令不扫描，例如 `ls`、`cat`、`grep`、`git status`。

判定时取第一个词元的文件名部分并转为小写，因此 `./gradlew build` 也能被识别。

**目录声明**。`create` 与 `edit` 类型的声明可以填目录：路径以 `/` 结尾，或者当前已是一个目录。SDK 在命令执行**之后**遍历该目录，把声明展开为逐文件的条目，每个文件按本会话是否写过它判定为 `edit` 或 `create`，并继承目录声明的 `is_artifact`。每个目录最多展开 1000 个文件，超出时记降级原因 `DIRECTORY_OPS_TRUNCATED`。`rename`、`delete`、`read` 类型的声明不展开。在执行后展开是为了覆盖命令新建的目录；执行前已存在但被命令删除的文件由扫描通道的 delete 兜底。桌面端在执行前展开，这是两端之间一处有意的差异。

**两条通道的合并**。结果中的 `file_operations` 列表先放入带 `is_artifact=true` 的声明条目，再放入扫描发现的变更，路径与类型相同的条目只保留声明的那一条。扫描得到的条目带有 `source: "workspace_scan"` 字段以及可用的 `size`、`mtime`、`sha256`。`workspace_audit` 节点包含 `enabled`、`complete`、`degradation_reasons`、`scanned_entries`、`scan_changes`、`declared_operations` 与 `note`，其中 `complete=false` 表示本次扫描不完整，不能把结果当作完整的变更集。扫描的覆盖范围、预算与误报漏报边界见下文"工作区审计"一章。

### 后台进程

耗时较长或需要持续运行的命令应以后台方式启动：传入 `background=true`。SDK 启动进程后立即返回，输出被持续收集到环形缓冲区，模型之后用工具增量读取。

```mermaid
sequenceDiagram
    autonumber
    participant M as 模型
    participant S as ShellPlugin
    participant R as 后台进程注册表
    participant P as 被启动的进程
    M->>S: shell(command, background=true, fileOperations)
    S->>S: 白名单校验、解析工作目录、记录声明
    S->>P: 启动进程，标准输出与标准错误分开
    S->>R: 登记句柄 proc_<UUID>
    S-->>M: started=true 与 process_handle
    loop 进程运行期间
        M->>S: process_output(handle, stdout_offset)
        S-->>M: 进程状态与新增输出，此时不带 file_operations
    end
    P-->>R: 进程退出
    R->>R: 对比启动前基线，得到文件变更
    M->>S: process_output(handle)
    S->>S: 首次读取时整理声明并缓存
    S-->>M: file_operations 与 workspace_audit
```

后台工具如下。

| 工具 | 参数 | 行为 |
|------|------|------|
| `process_list` | 无 | 仅列出当前会话的进程 |
| `process_output` | `process_handle`，别名 `handle`，必填；`stdout_offset` 默认 0；`stderr_offset` 默认 0 | 按流增量返回 `{data, next_offset, dropped_chars, offset_reset}` |
| `process_stop` | `process_handle` 必填 | 停止进程树，返回 `stop_requested=true` |
| `process_cleanup` | `process_handle` 可选 | 不指定时清理本会话全部已结束的进程并返回 `removed` 数量；指定句柄但进程仍在运行则返回错误 `Process is still running` |

兼容别名 `task_list`、`task_output`、`task_stop`、`task_delete`、`task_cleanup` 分别复用上面四个处理器，方便按桌面端工具名生成参数的模型直接调用。它们操作的都是本地 SDK 进程，与平台任务（task）无关。

行为与限制：

- 句柄 `proc_<UUID>` 是 SDK 私有标识，只属于当前插件实例与当前会话，不是平台 taskId，也不是操作系统 PID。
- 最多 64 个后台进程。满员时先驱逐最旧的已结束进程，仍然满员则拒绝启动，错误文案为 `Background process registry is full`。
- 标准输出与标准错误各自保留 65,536 个字符的尾部。读取偏移落在已被丢弃的区间时返回 `offset_reset=true`，此时 `data` 从仍保留的最早位置开始。
- 停止时先对子孙进程逆序发送普通终止信号，优雅等待 2 秒，仍未退出的再强制结束。
- 跨会话、未知或 SDK 重启前的旧句柄返回错误 `Unknown or lost process handle`，结果体为 `status=lost, error=unknown_or_lost`。SDK 不会按旧 PID 去结束进程，也不会重启原命令。
- 会话被取消或 agent 停止时会清理该会话的后台进程；会话暂停与恢复不会终止它们，一个运行结束后的会话在真正关闭之前仍可读取其后台进程的输出。
- 进程表只存在于内存中，不写入结果补传发件箱。
- 进程状态取值为 `running`、`stopping`、`stopped`、`exited`。
- 进程信息字段为 `process_handle, status, command[], cwd, session_id, run_id?, task_id?, created_at, ended_at?, exit_code`。

后台进程与工作区审计的配合有两点需要知道。第一，后台任务启动时的 `fileOperations` 声明同样生效，进程结束后读取输出时会合并声明条目并报告 `declared_operations`；进程运行期间的读取不附带 `file_operations`。第二，产物只在进程结束后的**首次**读取时整理一次并缓存，之后的读取返回同一份清单，同一个文件不会先被报告为 `create` 之后又变成 `edit`。

## 搜索插件：SearchPlugin

```java
new SearchPlugin(Path sandboxRoot);
SearchPlugin.register(pm, sandboxRoot);   // 注册 search / grep / glob_files / search_files
```

四个搜索工具都是只读工具，搜索范围都限制在沙盒根目录内。

### 四个工具的区别

| | `search`、`grep` | `glob_files` | `search_files` |
|---|---|---|---|
| 用途 | 简单的文本或正则搜索 | 按模式列出文件名 | 带过滤、分页与多种输出模式的搜索 |
| 是否读取文件内容 | 是 | 否 | 是 |
| 参数风格 | `regex` | `pattern`、`path` | 与桌面端同名工具一致，如 `isRegexp`、`includePatterns` |
| 文件过滤 | 无 | 无 | `glob`、`includePatterns`、`excludePatterns` |
| 是否跳过默认排除目录 | 是，且无法关闭 | **否**，会遍历全部目录 | 是，可用 `includeExcludedDirs` 关闭 |
| 是否跳过二进制与隐藏文件 | 否 | 否 | 是，可用 `includeHidden` 放开隐藏项 |
| 结果上限 | 100 条匹配 | 1000 个文件 | 200 条，可分页 |

- 用 `search` 或 `grep` 做快速的文本定位；两者完全相同。
- 用 `glob_files` 按文件名找文件。它不应用默认排除目录，因此在包含 node_modules 等目录的大型工作区里可能很慢。
- 用 `search_files` 做需要精确控制范围的搜索。它的参数与桌面端（Electron）的 `search_files` 保持一致，供同一个 Flow 下按桌面端工具定义生成参数的模型直接调用；它与 `search` 走相同的权限链。

### search 与 grep

| 参数 | 类型 | 必填 | 默认值 | 说明 |
|------|------|------|--------|------|
| `pattern` | string | 是 | 无 | 搜索模式 |
| `regex` | boolean | 否 | false | false 时按字面量匹配，true 时编译为正则表达式 |
| `path` | string | 否 | `.` | 搜索根目录，必须位于沙盒内且已经存在 |

返回 `{matches:[{file, line, content}], totalMatches, truncated}`。`file` 是相对沙盒根目录的路径，`line` 从 1 开始，`content` 是去掉首尾空白后的整行。匹配恒为大小写敏感，没有关闭开关。最多返回 100 条，达到即停止，并置 `truncated=true`。

遍历规则：只处理常规文件，不跟随符号链接；跳过默认排除目录；不可读的文件静默跳过，这包括无法按 UTF-8 解码的文件。`path` 不在沙盒内时返回 `Path escapes sandbox`。

### glob_files

| 参数 | 类型 | 必填 | 默认值 | 说明 |
|------|------|------|--------|------|
| `pattern` | string | 否 | `**/*` | glob 模式，针对相对搜索根的路径匹配。空白或超过 1000 个字符时返回 `A bounded glob pattern is required` |
| `path` | string | 否 | `.` | 搜索根目录，必须位于沙盒内 |

返回 `{files, count, truncated}`，最多 1000 个文件，按路径排序，路径相对沙盒根目录。只列出常规文件，不跟随符号链接。

`glob_files` 使用 JDK 自带的路径匹配器（`PathMatcher`，语法 `glob:`），而 `search_files` 的 `glob` 参数使用 SDK 自己的翻译规则，两者对 `*` 与 `**` 的处理不完全相同，迁移模式时请分别验证。

### search_files

| 参数 | 类型 | 必填 | 默认值 | 说明 |
|------|------|------|--------|------|
| `pattern` | string | 是 | 无 | 文本或正则 |
| `path` | string | 否 | `.` | 搜索根目录，必须位于沙盒内，也可以直接指向单个文件 |
| `glob` | string | 否 | 无 | 文件 glob 过滤，例如 `**/*.js` |
| `includePatterns` | string[] | 否 | 空 | 仅搜索命中其中任一模式的文件 |
| `excludePatterns` | string[] | 否 | 空 | 命中其中任一模式的文件被跳过 |
| `caseSensitive` | boolean | 否 | true | 与桌面端一致，默认区分大小写。`search` 与 `grep` 没有此参数，恒为区分大小写 |
| `isRegexp` | boolean | 否 | false | false 时按字面量匹配 |
| `includeHidden` | boolean | 否 | false | 是否搜索以 `.` 开头的文件与目录 |
| `includeExcludedDirs` | boolean | 否 | false | 是否搜索默认排除目录 |
| `outputMode` | string | 否 | `content` | 取值 `content`、`files_with_matches`、`count`，其他取值按 `content` 处理 |
| `offset` | integer | 否 | 0 | 分页偏移，仅 `content` 模式生效，负数按 0 处理 |
| `maxResults` | integer | 否 | 200 | 上限 200，超出时收紧为 200，小于等于 0 时回落为 200 |

返回值中 `engine` 恒为 `java`，`root` 是相对沙盒根目录的搜索根标签，沙盒根本身记为 `.`。所有路径都是相对路径，不暴露主机的绝对路径。

- `content` 模式：`{matches:[{path, relative_path, line, text}], count, total_matches, offset, has_more, root, engine, output_mode}`。`path` 相对沙盒根目录，`relative_path` 相对搜索根，`text` 去掉行尾空白，`has_more` 等于 `count >= maxResults`。
- `files_with_matches` 模式：`{files:[{relative_path, count}], count, total_matches, ...}`，`files` 按路径排序，`count` 是文件数。
- `count` 模式：`{count, matches:[], total_matches, ...}`，此时会扫描全部候选文件。

`total_matches` 是**扫描停止之前**的匹配数，与桌面端一致。`content` 与 `files_with_matches` 模式在结果窗口填满后即停止扫描，所以它不是穷尽的总数；只有 `count` 模式给出全量计数。

### 默认排除目录及其原因

搜索类工具与递归 grep 共用一份默认排除目录清单，定义在 `FileSearchSkipDirs.DEFAULT`，按**目录名**精确比较，作用于任意层级。清单按类别大致如下，完整内容以该常量为准：

- 版本控制：`.git`、`.svn`、`.hg`
- 依赖与包管理：`node_modules`、`vendor`、`bower_components`、`.pnpm-store`、`venv`、`.venv`、`env`、`__pypackages__`、`Pods`、`.gradle`、`.m2`、`.cocoapods`、`.pub-cache`
- 构建输出：`dist`、`build`、`out`、`target`、`bin`、`obj`、`.next`、`.nuxt`、`.output`、`.turbo`、`.quasar`、`.angular`、`.svelte-kit`、`.astro`
- 缓存与临时：`.cache`、`__pycache__`、`.parcel-cache`、`.pytest_cache`、`.mypy_cache`、`.ruff_cache`、`.tox`、`.nox`、`tmp`、`temp`、`.tmp`、`coverage`、`.nyc_output`、`htmlcov`、`.docker`、`.terraform`、`.serverless`、`.dart_tool`、`.gotestcache`、`.tap`
- 开发工具：`.idea`、`.vscode`、`.vs`、`.eclipse`、`.settings`
- SDK 自身：`.snz1dp`

排除这些目录的原因是它们体积大、内容多为生成物，搜索它们既慢又几乎不会给出有用的结果。两点细节：

- 排除只针对搜索根**之下**的目录。搜索根本身即使名字在清单内也照常搜索，所以把 `path` 设为 `node_modules/某个包` 可以直接搜索该包。
- `.git` 既是排除目录又是隐藏目录。要在 `search_files` 中搜索它，需要同时设置 `includeExcludedDirs=true` 与 `includeHidden=true`。

`search` 与 `grep` 没有关闭排除的参数。需要搜索排除目录时，用 `search_files` 并设置 `includeExcludedDirs=true`，或者改用 `glob_files`。

### 模式匹配语义

`search_files` 有三组模式参数，它们的语义对齐 ripgrep 的 `-g` 选项。

**glob 的翻译规则**。`glob`、`includePatterns`、`excludePatterns` 都按下列规则翻译为正则表达式，并要求与相对搜索根的路径**完整匹配**：

- `*` 匹配一段路径内除 `/` 以外的任意字符。
- `?` 匹配除 `/` 以外的单个字符。
- `**/` 匹配零层或多层目录，因此 `**/*.js` 也能匹配搜索根目录下的 `a.js`。
- 不以 `/` 结尾的 `**` 匹配任意字符。
- `{a,b}` 展开为多选一，支持嵌套。
- `[0-9]` 是字符区间，`[!a]` 是取反的字符集合；未闭合的 `[` 按字面量处理。
- `.`、`\`、`+`、`(`、`)`、`^`、`$`、`|`、`]` 一律按字面量处理。桌面端对这些字符不做转义，这是两端的一处差异，Java 侧更严格。

**不含 `/` 的模式按文件名匹配**。`includePatterns: ["*.java"]` 匹配任意层级的 Java 文件；`excludePatterns: ["*_test.go"]` 跳过任意层级以此为名的文件。

**含 `/` 的模式按完整路径匹配**。`includePatterns: ["src/main/**"]` 只匹配搜索根下 `src/main` 之内的文件。

**排除模式还会命中上级目录**。不含 `/` 的排除模式同时匹配路径中的任意一层目录，所以 `excludePatterns: ["generated"]` 会跳过 `a/generated/x.js`。

**过滤的叠加顺序**。先看 `glob`，再看 `includePatterns`，最后看 `excludePatterns`，任一步不通过即跳过该文件。

### 其他遍历规则

- 二进制文件被跳过，判定依据是扩展名集合（常见的图片、音视频、压缩包、可执行文件、Office 文档、字体、字节码等）加上文件头 512 字节内是否出现 NUL 字节。
- 隐藏文件与隐藏目录默认跳过，`includeHidden=true` 时放开。`includeExcludedDirs` 只影响排除目录，隐藏目录仍由 `includeHidden` 控制。
- 不跟随符号链接。
- 不可读或无法按 UTF-8 解码的文件静默跳过。
- **不解析 `.gitignore`**。桌面端在无 ripgrep 时的回退实现会解析它，Java 侧以默认排除目录加显式的 `excludePatterns` 覆盖这一需求。

## 文件插件：FilePlugin

```java
new FilePlugin(Path sandboxRoot);
```

| 工具 | 参数 | 返回 |
|------|------|------|
| `read_file` | `path`，必填 | `{path, content, size, sha256}`。严格按 UTF-8 解码，含非法字节时返回错误 |
| `write_file` | `path`、`content`，必填 | `{path, written, size, sha256_after}`。自动创建缺失的父目录 |
| `file_edit` | 见下表 | 成功时 `status=applied` 并附带变更统计；冲突时返回错误 `PATCH_CONFLICT/<reason>` |
| `list_files` | `path`，默认 `.` | `{path, files:[{name, directory, size}]}`，只列一层 |

所有路径都相对沙盒根目录解析，也接受位于沙盒内的绝对路径。`list_files` 不做任何过滤，隐藏文件与排除目录照常列出；`size` 对目录恒为 0。

### file_edit 的参数

| 参数 | 类型 | 必填 | 默认值 | 说明 |
|------|------|------|--------|------|
| `path` | string | 是 | 无 | 目标文件必须已经存在 |
| `old_string` | string | 是 | 无 | 被替换的原文，不得为空串 |
| `new_string` | string | 是 | 无 | 替换后的文本，可为空串，表示删除 |
| `expected_sha256_before` | string | 否 | 无 | 乐观并发校验，与文件当前哈希比较，忽略大小写 |
| `dry_run` | boolean | 否 | false | 只预演不落盘，返回值与真实执行相同且带 `dry_run=true` |
| `replace_all` | boolean | 否 | false | 替换全部匹配。多处匹配时必须显式设为 true |

成功时返回 `status=applied`，以及 `path`、`dry_run`、`occurrences`、`replacements`、`replace_all`、`bytes_before`、`bytes_after`、`sha256_before`、`sha256_after`、`changed`。当 `old_string` 与 `new_string` 相同时 `changed=false`，此时不写文件。

### PATCH_CONFLICT 冲突协议

`file_edit` 采用"精确匹配加乐观并发"的策略：只有当 `old_string` 在文件中恰好出现一次，或者显式要求替换全部时才会写入；写入前还会确认文件内容仍是读取时的内容。任何一种不满足都返回错误 `PATCH_CONFLICT/<reason>: <detail>`，文件保持不变，模型可以根据诊断信息重新读取文件后再次尝试。

| reason | 触发条件 |
|--------|----------|
| `STALE_CONTENT` | 传入的 `expected_sha256_before` 与当前内容哈希不符；或者提交前复核时发现文件内容已变化 |
| `MATCH_NOT_FOUND` | `old_string` 在当前内容中未出现 |
| `AMBIGUOUS_MATCH` | `old_string` 出现多次且未设置 `replace_all=true` |

```mermaid
sequenceDiagram
    autonumber
    participant M as 模型
    participant D as ToolDispatcher
    participant F as FilePlugin
    participant FS as 文件系统
    M->>D: file_edit(path, old_string, new_string)
    D->>D: 权限判定、before 钩子、并发调度
    D->>F: execute(context, toolCall)
    F->>F: 沙盒校验，目标不得是符号链接
    F->>F: 按目标路径加锁
    F->>FS: 读取当前内容
    F->>F: 计算 sha256_before
    alt expected_sha256_before 与当前哈希不符
        F-->>D: 错误 PATCH_CONFLICT/STALE_CONTENT
    else old_string 未命中
        F-->>D: 错误 PATCH_CONFLICT/MATCH_NOT_FOUND
    else 命中多处且未设置 replace_all
        F-->>D: 错误 PATCH_CONFLICT/AMBIGUOUS_MATCH
    else 校验通过
        F->>F: dry_run 为 true 时跳过写入
        F->>FS: 在同一目录写入临时文件并刷盘
        F->>F: 复核目标文件哈希仍等于 sha256_before
        alt 文件在复核前被其他进程修改
            F->>FS: 删除临时文件
            F-->>D: 错误 PATCH_CONFLICT/STALE_CONTENT
        else 内容未变
            F->>FS: 原子替换目标文件
            F-->>D: status=applied 与变更统计
        end
    end
    D->>D: after 钩子
    D-->>M: 回传结果
```

冲突时除了错误文案，结果体还带有诊断信息：

| 字段 | 说明 |
|------|------|
| `code` | 恒为 `PATCH_CONFLICT` |
| `reason` | 上表三种原因之一 |
| `status` | 原因的小写形式 |
| `path` | 目标路径 |
| `sha256_before` | 文件当前内容的哈希，可直接用作下一次调用的 `expected_sha256_before` |
| `expected_sha256_before` | 调用方传入的期望哈希，仅在传入时出现 |
| `changed` | 恒为 false |
| `occurrences` | `old_string` 在当前内容中的出现次数 |
| `replacements` | 恒为 0 |
| `dry_run` | 本次调用是否为预演 |
| `exact_match_required` | 恒为 true，提示模型必须提供精确的原文 |
| `preview_before` | 去掉首尾空白后的 `old_string` 预览，超过 160 个字符时截断为 157 个字符加省略号 |

**换行符自适应**。如果 `old_string` 在文件中找不到精确匹配，SDK 会尝试换行符归一化：先把 `old_string` 中的 CRLF 统一为 LF 再匹配，仍不命中再把其中的 LF 转为 CRLF 去匹配 CRLF 文件。`new_string` 按同一方向转换。通过归一化命中时，成功结果带有 `normalized_old_string_match=true`。因此模型用 LF 写出的 `old_string` 也能编辑 CRLF 文件。

**典型的重试过程**。模型收到 `MATCH_NOT_FOUND` 后应重新 `read_file` 获取最新内容；收到 `AMBIGUOUS_MATCH` 后应在 `old_string` 中加入更多上下文使其唯一，或确认意图后设置 `replace_all=true`；收到 `STALE_CONTENT` 后应重新读取文件，并以新的 `sha256` 作为 `expected_sha256_before` 重试。`read_file` 返回的 `sha256` 与 `write_file`、`file_edit` 返回的 `sha256_after` 都可以直接用于这一校验。

### 路径沙盒与符号链接

所有文件工具先做一次词法校验：把路径解析到沙盒根目录之下并规范化，若包含 `..` 等导致逃逸则返回 `Path escapes sandbox`。之后再做一次真实路径校验：解析符号链接后的真实路径必须仍位于沙盒根目录的真实路径之下。这样，沙盒内一个指向沙盒外的符号链接无法被用来读写外部文件。

各操作的差异如下：

- **读取与列目录**（`read_file`、`list_files`）：目标必须是沙盒内已存在的路径。沙盒内指向沙盒内部的符号链接可以被跟随。目标不存在时返回 `File not found` 或读取失败。
- **写入与编辑**（`write_file`、`file_edit`）：目标本身**不能是符号链接**，否则返回 `Symbolic link writes are not allowed`。目标所在的各级父目录可以是符号链接，只要它们解析后仍在沙盒内。写入前会找到目标最近的已存在的祖先目录并对它做真实路径校验，找不到则返回 `Path has no existing sandbox ancestor`。

符号链接校验的意义在于防止 TOCTOU 式的逃逸：仅校验路径字符串时，攻击者可以先把一个目录做成指向沙盒内的链接，通过校验后再改为指向外部。

### 原子写

`write_file` 与 `file_edit` 的落盘过程相同，目的是保证任一时刻读到的目标文件要么是完整的新内容，要么是完整的旧内容，不会出现写了一半的状态。

1. 在目标文件所在的同一目录创建私有临时文件，文件名形如 `.taiyiflow-*.tmp`，权限为 `rw-------`。放在同一目录是为了保证后续的移动可以在同一文件系统内原子完成。
2. 把新内容写入临时文件并调用 fsync，确保数据落盘。
3. 若本次写入带有期望哈希（`file_edit` 的提交复核），此时重新读取目标文件计算哈希，不一致则中止。
4. 若目标文件已存在，把它的权限位复制到临时文件，保持原有的可执行等属性。非 POSIX 文件系统上跳过这一步。
5. 再次校验目标所在目录的真实路径未变，且临时文件仍位于目标目录内，防止写入期间目录被替换。
6. 用原子移动（`ATOMIC_MOVE`，同时覆盖已存在的目标）把临时文件替换为目标文件。
7. 上述任一步失败时删除临时文件。若文件系统不支持原子移动，返回错误 `Atomic same-directory move is not supported`，目标文件不会被修改。

### 并发控制

同一进程内的写操作按目标路径加锁，`write_file` 与 `file_edit` 对同一文件的并发调用被串行化。锁只在进程内有效，不能阻止其他进程或同一工作区内的其他 SDK 实例修改文件；跨进程的并发由 `file_edit` 的哈希复核兜底。同一 agent 的多个会话共享同一工作区根目录并行执行时，新发起对话会记录一条非阻断的 WARN 日志，提示并行执行可能互相覆盖文件；它不阻断发起，也没有协议层面的变更，自动续跑与检查点恢复不经过此路径，不会重复提示。

## 工作区审计：WorkspaceAudit

`WorkspaceAudit` 是一个有界的、纯内存的工作区**元数据基线**，供 Shell 插件做命令前后的差异对比，从而"尽力而为"地发现命令写出的文件。它只记录文件的大小与修改时间，**不是事务日志，不提供回滚**，也不保存文件内容。

```java
new WorkspaceAudit(Path root);                 // 使用默认预算 Limits.defaults()
new WorkspaceAudit(Path root, Limits limits);
```

默认预算为 `Limits(maxDepth=12, maxEntries=20000, maxScanMillis=250, maxHashes=256, maxHashBytes=16MiB)`。各字段必须为非负数。

### 扫描覆盖范围

一次扫描从审计根目录出发做深度优先遍历，记录每个常规文件的大小与修改时间。

**覆盖的目录**：根目录下除下列忽略目录之外的所有层级。

**不覆盖的目录**：`.git`、`.hg`、`.svn`、`node_modules`、`dist`、`build`、`out`、`target`、`third_party`、`__pycache__`、`.venv`、`venv`、`.cache`、`.snz1dp`、`coverage`、`.idea`、`.vscode`、`.next`、`.nuxt`、`.gradle`、`state`、`state-dir`、`.state`、`.taiyiflow`、`credentials`、`.credentials`、`credential-store`、`.credential-store`、`secrets`、`.secrets`。排除 `state`、`credentials`、`secrets` 等目录是为了避免审计元数据触及凭证存放位置。

**不覆盖的文件**：符号链接、非常规文件、原子写留下的 `.taiyiflow-*.tmp` 临时文件，以及深度超过 12 层的文件。

这份忽略清单与搜索工具的默认排除目录清单是两份不同的清单，范围并不一致。例如 `vendor`、`bin`、`tmp` 会被搜索跳过但仍在审计范围内；`state`、`credentials`、`secrets` 会被审计忽略但搜索并不排除。需要确切行为时以上述两个清单为准，它们分别定义在 `WorkspaceAudit` 与 `FileSearchSkipDirs` 中。

### 预算与降级

扫描受四个预算约束，任一超出即判定为"降级"，记录原因码并放弃本次变更对比：

| 原因码 | 触发条件 |
|--------|----------|
| `MAX_DEPTH_EXCEEDED` | 目录深度超过 12 层 |
| `MAX_ENTRIES_EXCEEDED` | 文件数量超过 20000 |
| `TIME_BUDGET_EXCEEDED` | 单次扫描超过 250 毫秒 |
| `SCAN_CONFLICT` | 扫描过程中文件或目录正在被修改，例如两次读取之间大小或修改时间发生变化，或文件在遍历时消失 |
| `SCAN_IO_ERROR` | 读取属性等操作失败，或审计根目录不存在 |
| `DIRECTORY_OPS_TRUNCATED` | 目录声明展开的文件数超过 1000。它由 Shell 插件产生，不代表扫描本身不完整 |

降级时的行为是**宁可少报，不可误报完整**：结果标记 `complete=false` 并列出原因，变更列表为空，SDK 绝不把一次部分扫描的结果当作完整的变更集。

有两点会影响实际使用。第一，同一会话与同一次运行共用一份基线，基线一旦降级就会被缓存，这次运行中后续的命令不再重新扫描，其结果同样标记为不完整，直到会话结束清理状态。第二，扫描前后的差异只对大小或修改时间发生变化的文件计算哈希，且最多计算 256 个、单个文件不超过 16 MiB；超出部分的变更仍然报告，只是不带 `sha256` 字段。

### 差异对比与去重

对比当前扫描与上一次的基线，得到三类变更：基线中没有的路径记为 `create`，元数据发生变化的记为 `edit`，当前扫描中消失的记为 `delete`。随后：

- 被声明过的路径从扫描结果中排除，由声明通道报告，避免同一个文件被报告两次。
- 每条变更按"类型、路径、大小、修改时间、哈希"生成指纹，同一运行中已报告过的指纹不再重复报告，之后内容再次变化时会生成新的指纹并再次报告。
- 对比完成后，当前扫描成为新的基线。因此每条命令报告的都是"相对上一条命令"的增量变化。

### 误报与漏报的边界

审计是启发式的产物发现手段，以下边界是由设计决定的，不是缺陷。

**可能误报的情况**：

- 其他进程或同一工作区内的其他会话修改了文件。前台命令的扫描不做归属过滤，这些修改会被当作本次命令的变更报告出来。
- 仅修改时间变化而内容未变，例如 `touch`。判定依据是大小与修改时间，内容相同的修改也会被记为 `edit`。
- 重命名表现为一个 `delete` 加一个 `create`，扫描通道不会把两者关联为重命名。

**可能漏报的情况**：

- 位于忽略目录、超过深度限制、符号链接或非普通文件上的变更。
- 扫描降级时的全部变更。
- 大小与修改时间均未改变的修改。
- 后台进程修改了**本会话从未写过也从未声明过**的已有文件。后台进程退出后的补扫保留归属过滤：扫描发现的 `edit` 只有在该路径存在本会话的写入快照时才补报，`create` 与 `delete` 不受影响。这一过滤是为了排除外部进程的改动，代价是后台脚本改写既有文件时可能不被报告。解决办法是让模型在启动后台任务时用 `fileOperations` 声明要修改的文件，声明本身就是一种快照。

**写入快照的来源**。以下操作会在审计中登记"本会话写过该路径"：Shell 工具的 `fileOperations` 声明（在命令执行前登记），以及 `write_file` 与 `file_edit` 的成功写入且非预演。要让文件工具的写入也被识别，Shell 与 File 必须共享同一个 `WorkspaceAudit` 实例，`BuiltinPlugins.registerAll` 与 Spring Boot 启动器默认就是这样装配的。快照按会话分桶，每个会话最多保留 10000 条，超出后淘汰最早的；会话结束时通过 `clearSession(sessionId)` 自动清理；也可以显式调用它，或调用 `clear(null, null)` 清除全部内存状态。

**前台与后台的归属过滤差异**。前台命令不做归属过滤，脚本修改一个本会话从未写过的已有文件也会被报告为 `edit`，这与桌面端的行为一致；后台进程保留过滤。两者采取不同口径是因为后台任务运行时间长，期间外部进程改动工作区的情况更常见。

## 媒体理解：MediaUnderstandingPlugin

```java
BuiltinPlugins.registerMedia(agent.getPluginManager(), agent.getRestClient());
```

| 工具 | 能力 | 执行方式 |
|------|------|----------|
| `document_unstructured` | 文档结构化，支持 PDF、Office 及服务端允许的音视频文档输入 | 同步非流式运行 |
| `image_understanding` | 图片内容理解 | 异步任务提交、轮询与取消 |
| `audio_understanding` | 音频转写与内容分析 | 异步任务提交、轮询与取消 |
| `video_understanding` | 视频画面、语音及整体内容分析 | 异步任务提交、轮询与取消 |

输入使用 `path` 或 `paths`，可附 `input`、`input_type` 和 `working_directory`，`document_unstructured` 另有 `output_type`。文件从会话 workspace 解析并上传，媒体类型同时受 SDK 的扩展名集合与服务端 `/config` 的限制约束；图片不能走文档工具，会返回提示改用 `image_understanding` 的错误。平台必须配置对应的理解 Flow，否则工具不会出现在给模型的工具清单中。提交后或理解结果未知时，返回保留本地上传信息的安全错误，不自动重放。

## 技能工具：SkillTools

`BuiltinPlugins.registerSkills(pm, skillSupplier, skillManager, allowedRequestModes)` 注册 `skill_list`、`skill_fetch`、`skill_create`、`skill_upload`、`skill_delete`。其中 `skill_list` 与 `skill_fetch` 为只读，其余三个会修改本地或平台上的技能，属于写操作。完整的技能来源配置、权限要求与示例见 [技能配置与供应](skills.md)。

## 会话上下文与用户交互

```java
BuiltinPlugins.registerSessionContext(agent.getPluginManager(), agent::getFlowMetadata);
BuiltinPlugins.registerAskUser(agent.getPluginManager(), userInteractionHandler);
BuiltinPlugins.registerTodo(agent.getPluginManager());
```

- `session_context`：无参数，返回当前 flow、session、run、task、message 标识，请求模式，能力快照，允许工具列表，以及 Flow Metadata（含 features 与 knowledges）。
- `ask_user`：通过业务实现的 `UserInteractionHandler` 向用户发起结构化问题。`questions` 数组中每项包含必填的 `id`、`prompt`，可选的 `options` 与 `multi_select`；可附 `images` 与 `timeout_seconds`。未注入 handler 时记录一条 WARN 日志且不注册该工具，因此它不属于开箱即用的能力。示例中的 `ConsoleUserInteractionHandler` 提供了控制台参考实现，生产环境可替换为接入自有可信交互渠道的实现。
- `todo_write`：用 `items` 整体替换当前会话的瞬态待办列表，每项包含 `title`（必填，1 到 500 个字符）、`status`（`not_started`、`in_progress`、`completed`，默认 `not_started`）与 `notes`。最多 100 项，只存于进程内存，在会话真正关闭或 agent 停止时清理，不作为平台的长期任务历史。

### request_user_action：请用户本人操作

```java
BuiltinPlugins.registerRequestUserAction(agent.getPluginManager(), agent::getSupportSuspend);
```

有些事只有用户本人能做，例如登录、授权、扫码、输入验证码。`request_user_action` 用于把这类事项交给用户本人：工具声明挂起（`ToolResult.suspend`，附带 `SuspendMetadata.attention("login", url)`），复用平台已有的挂起链路，即平台冻结会话、审批通知发往用户的桌面助理、用户回执后恢复执行。SDK 不填写、不猜测账号密码与验证码，也不自动重试。

| 参数 | 必填 | 说明 |
|------|------|------|
| `title` | 是 | 待办标题，不超过 40 个字符 |
| `reason` | 是 | 需要用户本人操作的原因 |
| `url` | 否 | 用户需要操作的页面地址，仅限 http 或 https |
| `timeout_seconds` | 否 | 最长等待秒数，范围 1 到 86400，缺省 1800 |

执行时按服务端 `/config` 的 `feature_flags.support_suspend` 判定平台是否支持挂起。未开启或配置尚未解析时，工具返回降级提示的错误文案且不挂起，因为一个平台无法恢复的冻结会话是不能接受的。

数字员工侧此项能力默认关闭，需显式开启：Builder 的 `enableRequestUserAction()`、`worker.yml` 的 `tools.request-user-action.enabled: true`，或启动器的 `taiyiflow.worker.request-user-action=true`。任何 worker 角色都可以启用，不需要协同路由。介入事项在各形态下的边界见 [数字人运行时](digital-worker.md)。

## 平台定时工具：ScheduleTools

```java
BuiltinPlugins.registerSchedules(agent.getPluginManager(), agent.getRestClient());
```

注册 `schedule_list`、`schedule_create`、`schedule_update`、`schedule_delete`、`schedule_toggle`、`schedule_runs`，用于管理平台上的定时任务。它不是本地协同插件 `SchedulePlugin` 的调度器，后者见 [collaboration.md](collaboration.md)。调度类型支持 once、interval、cron，interval 最少 60 秒，cron 使用五段表达式。创建、更新、删除、启停属于写操作，仍需通过权限审批。

**可信路由**。平台对缺少 `client_type` 的调度默认派发到用户的桌面端。因此创建与更新必须带上执行客户端的身份路由，否则在本地被拒绝，错误文案以 `Schedule create/update requires a trusted route` 开头，而不会静默地落到桌面端默认值。带路由的注册方式：

```java
// client_type 为 cli，clientId 与 deviceId 来自协同连接的身份
BuiltinPlugins.registerSchedules(agent.getPluginManager(), agent.getRestClient(),
        ScheduleRoute.worker(clientId, deviceId));

// 第四个参数是来源主体（principal）的标识，用于通知类调度；缺省由后端解析默认主体
new ScheduleRoute("cli", clientId, deviceId, principalId);
```

**数字员工装配**。数字员工默认**不**注册定时工具，因为自建定时任务是有副作用的能力，与协同插件采用同一保守口径。显式开启方式有三种：Builder 的 `enableScheduleTools()`、`worker.yml` 的 `tools.schedule.enabled: true`，或启动器的 `taiyiflow.worker.schedule-tools=true`。启用后，worker 会自动为每个 Flow 的 agent 设置 `ScheduleRoute.worker(clientId, deviceId)`，无需手工注册。该开关独立于 `enableBuiltinTools`，因为仅通过 REST 管理调度不需要 shell 沙盒。`PRIMARY_CLI` 角色启用此项会在构建或启动时被拒绝，原因是后端只向协同 worker 连接派发调度任务，在主客户端角色上创建的调度无法派回到本进程。

**通知与播报类调度**。`schedule_create` 与 `schedule_update` 支持 `action_kind=notice` 或 `voice_broadcast`，并配合 `notice_payload`。这类任务由**服务端**的主体通知路由消费，不会派发到客户端执行：

- `notice_payload` 必须包含 `text`；可选 `target_principal_id`（缺省发回来源主体）、`title`、`channel`（auto、desktop_ws、voice、inbox）、`intent`（info、reminder、task_result、ask、report）、`ttl_seconds`（范围 1 到 31536000，缺省 86400）、`deliver_when_offline`（缺省 true）、`dedup_key`。未知的键会被丢弃，不会被静默持久化。
- `prompt` 缺省时回填为通知文本，以满足后端对 prompt 列的非空约束；`voice_broadcast` 强制使用 voice 通道。
- `principal_id` 只来自可信的 `ScheduleRoute`，不能通过工具参数伪造。更新时切换 `action_kind` 会按已保存的任务进行校验并归一化 `notice_payload`。

## 浏览器工具：taiyiflow-sdk-browser

浏览器是独立的可选模块，默认 `DISABLED`。引入依赖后通过 `BrowserToolProvider` 注册：

```java
BrowserSettings settings = BrowserSettings.builder()
    .mode(BrowserSettings.Mode.HEADLESS)
    .executablePath(Path.of("/opt/pw-browsers/chromium/chrome"))
    .allowedHosts(Set.of("docs.example.com"))
    .executeJsEnabled(false)
    .build();
BrowserRuntime browser = BrowserToolProvider.register(
    agent.getPluginManager(), agent.getRestClient(), settings);
```

工具统一使用 `taiyiflow-in-chrome__` 前缀，共 17 个可用动作与 1 个显式不支持声明：

- 标签与导航：`tabs_context`、`tabs_create`、`navigate`、`set_view_size`、`wait_for`。
- 页面操作：`click`、`type`、`hover`、`scroll`、`select_option`、`press_key`。
- 读取与诊断：`get_element_info`、`get_element_ref`、`read_text`、`read_console`、`screenshot`。
- 独立开关：`execute_js`，默认关闭。
- `set_browser_type`：已注册，但恒定返回明确的"不支持，仅支持 Chromium"错误结果，并提示模型不要重试。这样做的目的是替代笼统的 `No handler for tool`。Java SDK 不做浏览器类型切换。

在权限层面，只有 `tabs_context`、`read_text`、`read_console` 被视为只读，其余浏览器工具在默认的 `READONLY` 档位下会被拒绝。

**参数别名兼容**。以下别名仅做参数名映射，不放宽 URL、网络与 `execute_js` 的安全策略，规范名优先：`type` 的 `append` 对应 `clear`，两者取值相反；`press_enter` 对应 `submit`；`select_option` 的 `text` 对应 `label`；`read_text` 的 `max_chars` 对应 `max_characters`；`screenshot` 的 `input_value` 对应 `input`，用于理解提示词。`screenshot` 会**显式拒绝**自定义的 `path` 参数，返回错误并提示改用返回值中的路径；截图固定保存到会话 workspace 的 `.snz1dp/browser/` 目录，不会被静默忽略。

**运行形态**。HEADLESS 模式使用 Playwright 自带的 Chromium；REMOTE_CDP 模式连接指定的端点，不枚举或接管用户已有的标签，也不关闭外部的浏览器。所有页面操作在单一驱动线程上串行执行，每个会话只能访问自己创建的标签。导航与网络访问受 `allowedHosts` 与 `allowedCidrs` 约束；远程端点、请求头与查询串中的令牌在日志与异常中脱敏。截图写入会话 workspace；`understand=true` 时复用平台的图片理解能力，理解失败时仍然保留截图路径。崩溃、断连、超时或取消之后，不会自动重放 click、type、navigate、upload、JS 等有副作用的操作。完整的配置项见 [Spring Boot 集成](spring-boot.md)、[构建与容器部署](deployment.md) 与仓库中的两个浏览器示例。

**登录页只读探测**。`navigate`、`tabs_create`、`click` 三个工具在成功返回前会只读地检查当前页面的 URL，判断是否落在登录页上。命中时在返回文本的末尾追加一段系统提示，引导模型调用 `request_user_action` 请用户本人登录。探测本身不挂起会话、不触发恢复动作，也不填写或猜测账号密码；读取类工具不做探测。判定顺序如下，与桌面端一致：

1. URL 带有一次性的 `ticket` 参数时视为单点登录流程本身，跳过判定。此规则恒生效。
2. 若配置了 `loginPathPatterns`，按路径名与 hash 片段匹配，命中即为登录页。此时**关闭**兜底启发式，避免类似 `/login-records` 的业务路径被误判。
3. URL 与单点登录页同源且路径相同，即为登录页。单点登录地址优先取显式配置的 `ssoLoginUrl`，服务器相对路径按 REST 基址解析；未配置时惰性读取服务端 `/config` 的 `xeai_sso_login_url`，读取失败后 30 秒内不再重试。
4. 以上都不命中时使用兜底启发式：路径名转为小写后包含 `/login`、`/signin` 或 `/logout`。

探测过程中出现异常一律按未命中处理，不影响工具的主结果。相关配置都在 `BrowserSettings.Builder` 上：

```java
BrowserSettings.builder().mode(BrowserSettings.Mode.HEADLESS)
    .loginGateDetection(true)                      // 默认 true，浏览器启用即生效，可显式关闭
    .loginPathPatterns(List.of("/sso/auth"))       // 可选；声明后关闭兜底启发式
    .ssoLoginUrl("https://sso.example.com/login")  // 可选；缺省尝试读取 /config 的 xeai_sso_login_url
    .build();
```

桌面端插件面板特有的会话过期错误页与基于 DOM 的登录探测不在此模块中提供，因为 Java SDK 没有插件面板这一配置面。

## 自定义工具

实现 `PluginManager.ToolHandler` 并注册即可。需要取消信号或会话上下文时，实现 `PluginManager.ContextualToolHandler`，它的 `execute` 方法会收到 `ToolExecutionContext`。

```java
ObjectMapper mapper = new ObjectMapper();

// 工具定义决定模型看到的名称、说明与参数结构；最后一个可变参数列出必填参数名
ToolDefinition definition = ToolDefinitions.tool("my_tool", "Echo the input text back to the caller",
        "{\"input\":{\"type\":\"string\"}}", "input");
agent.getPluginManager().register(definition, toolCall -> {
    ObjectNode result = mapper.createObjectNode();
    result.put("echo", toolCall.getArguments().path("input").asText());   // 读取模型传入的参数
    return ToolResult.success(toolCall.getId(), result);                  // 用调用 id 关联结果
});

// 工具持有需要释放的资源时登记为 closeable，agent 停止时自动关闭
agent.getPluginManager().registerCloseable(myResource);
```

`PluginManager` 的其他方法：带工具定义的 `register(ToolDefinition, ToolHandler)`，可追加单工具最长执行时间的重载 `register(..., Duration maxExecutionTime)`，以及 `unregister(name)`、`hasHandler(name)`、`getDefinition(name)`、`getDefinitions()`、`execute(toolCall)`、`execute(context, toolCall)`、`close()`。

只按名称注册（`register(String, ToolHandler)`）的工具没有工具定义，因此**不会出现在发给模型的工具清单里**，只适合由业务代码通过 `PluginManager.execute` 直接调用。要让模型调用自定义工具，必须像上例那样附带工具定义。定义中的 `properties` 是一段 JSON 对象，SDK 会自动补上 `type: object` 与 `additionalProperties: false`。

自定义工具同样经过"权限判定、before、takeover、执行、after"的完整链路。权限方面需要注意：默认的 `READONLY` 档位采用只读白名单，自定义工具名不在白名单内，会被直接拒绝，需要显式 allow 规则才能放行；在 `CONFIRM` 档位下，不在写操作名单内的工具名按只读处理，不会触发审批，需要审批时请自行在 `PermissionHook` 中判定。详见 [hooks.md](hooks.md)。

## 边界与限制

- Shell 插件的工作目录**不是操作系统级的文件系统沙盒**，命令能访问运行账号可访问的任何资源。请按最小权限配置命令白名单，必要时在容器或低权限账户中运行。
- Shell 命令不经系统 shell，管道、重定向、变量与通配符展开、内建命令均不可用。
- 严格的路径隔离由 `FilePlugin` 与 `SearchPlugin` 的沙盒校验提供，写入时额外拒绝符号链接目标。
- 工作区审计是有界的元数据对比，可能漏报也可能误报，不提供回滚。
- 文件工具只支持 UTF-8 文本，二进制文件需要通过 Shell 工具处理。
- 本地工具执行要求协同连接在线。
- 默认权限档位为 `READONLY`，所有写类工具都会被拒绝，放开前请评估白名单与沙盒范围。

## 常见问题排查

**模型调用 shell 返回 `Command not in whitelist: ...`**

白名单对分词后的第一个词元做精确匹配。检查模型实际发出的 `command` 的第一个词元是否与白名单中的某一项逐字符相同。常见情况：白名单写的是 `git`，模型发出的是 `/usr/bin/git` 或 `./git`；白名单写的是 `python`，模型发出的是 `python3`。另外确认白名单是通过 `registerAll` 的第三个参数或 `ShellPlugin.register` 的第三个参数传入的，传 null 或空列表等于拒绝一切命令。

**返回 `Invalid command: unterminated quote or escape`**

`command` 字符串中有未闭合的引号，或末尾有悬空的反斜杠。分词器不经过 shell，不会替模型补全引号。让模型把命令改写为引号成对的形式。

**命令里的管道、重定向或 `&&` 没有效果**

这是预期行为。这些符号会作为普通参数传给第一个程序。把复合命令拆成多次工具调用，或者把逻辑写入脚本后用白名单内的解释器执行。

**设置了 `timeout`、`env`、`stdin` 等参数但没有生效**

`ShellPlugin` 不读取这些参数，传入后会被静默忽略。命令超时只能在构造 `ShellPlugin` 或调用 `register` 时统一设定；环境变量继承自 SDK 进程；标准输入没有注入途径。同样，`cwd` 之外的路径类参数也不存在。

**`cwd` 报 `Working directory escapes the shell sandbox`，但路径看起来在工作目录内**

这个错误有三种来源：`cwd` 经规范化后不在工作目录之下；`cwd` 是一个指向工作目录之外的符号链接，校验会解析真实路径；`cwd` 指向的目录不存在或不是目录。请确认目录已提前创建。

**前台命令超过 30 秒后被终止**

这是插件的默认超时。可以在构造或注册时传入更长的秒数。超过 60 秒时还需通过 `TaiyiAgent.Builder.toolRuntimeConfig(...)` 调大工具调度器的单次执行超时。长时间运行的命令更适合改为 `background=true` 启动，再用 `process_output` 读取输出。

**文件工具返回 `Path escapes sandbox`**

请求的路径解析后落在了沙盒根目录之外，常见原因是路径中包含 `..`，或者沙盒内的符号链接指向了沙盒外部。注意 Shell 工具不受此限制，它的命令可以访问任意路径。

**`write_file` 或 `file_edit` 返回 `Symbolic link writes are not allowed`**

目标文件本身是一个符号链接。文件工具不允许通过符号链接写入。请让模型使用真实的文件路径，或者先用 Shell 工具处理该链接。

**`file_edit` 返回 `PATCH_CONFLICT`**

按 `reason` 处理：`MATCH_NOT_FOUND` 表示 `old_string` 与文件当前内容不一致，重新 `read_file` 后再试；`AMBIGUOUS_MATCH` 表示 `old_string` 出现了多次，补充上下文使其唯一，或确认后设置 `replace_all=true`；`STALE_CONTENT` 表示传入的 `expected_sha256_before` 与当前内容不符，或文件在提交前被修改，重新读取后以新的哈希重试。诊断体中的 `preview_before` 可用于核对模型实际传了什么。

**`file_edit` 找不到明明存在的文本**

可能原因有三个：文件使用 CRLF 换行而 `old_string` 使用 LF，SDK 会自动尝试换行符归一化，但 `new_string` 也会随之转换；`old_string` 中的空白字符与文件不一致，编辑要求精确匹配；文件不是合法的 UTF-8，此时会返回读取失败而不是冲突。

**搜索不到 node_modules、dist、.git 等目录里的文件**

这是默认排除目录在起作用。`search` 与 `grep` 无法关闭排除；`search_files` 可以设置 `includeExcludedDirs=true`，搜索 `.git` 等隐藏目录还需同时设置 `includeHidden=true`；`glob_files` 本身不做目录排除。也可以把 `path` 直接设为排除目录内部，搜索根本身不受排除规则影响。递归的 shell `grep -r` 同样会自动追加排除目录，需要搜索时显式传入自己的 `--exclude-dir` 或 `--no-exclude-dir`。

**搜索结果被截断**

`search` 与 `grep` 最多返回 100 条匹配；`search_files` 每次最多 200 条，可用 `offset` 翻页，或改用 `count` 模式获取全量计数；`glob_files` 最多返回 1000 个文件。缩小 `path` 范围或增加过滤条件通常比翻页更有效。

**`search_files` 的 `total_matches` 比实际少**

`total_matches` 是扫描停止前的计数，`content` 与 `files_with_matches` 模式在结果窗口填满后即停止扫描。需要准确总数时使用 `count` 模式。

**搜索不到某个文本文件，且没有任何报错**

搜索工具会静默跳过无法按 UTF-8 解码的文件。`search_files` 还会跳过二进制扩展名的文件、文件头 512 字节内含 NUL 字节的文件，以及默认情况下的隐藏文件和隐藏目录。此外搜索工具不解析 `.gitignore`，被忽略的文件只要不在默认排除目录内就会被搜索到。

**`glob_files` 的结果与 `search_files` 的 `glob` 过滤不一致**

两者的模式翻译实现不同。`glob_files` 使用 JDK 的 `PathMatcher`，`search_files` 使用 SDK 自己的规则，例如后者把 `.`、`(`、`)` 等字符一律视为字面量。请分别验证模式。

**shell 结果里没有 `file_operations`，或 `workspace_audit.complete` 为 false**

没有 `file_operations` 说明既没有带 `is_artifact=true` 的声明，扫描也没有发现变更。`complete=false` 时查看 `degradation_reasons`：工作区文件超过 20000 个、目录深度超过 12 层、扫描超过 250 毫秒，或扫描期间有文件正在被修改，都会导致降级，且同一次运行中后续命令也不再扫描。大型工作区请依赖 `fileOperations` 声明来报告产物。另外确认命令属于自动扫描的范围，否则需要显式传入 `scan_workspace=true`。

**命令生成的文件没有被报告**

依次检查：文件是否位于审计忽略目录之内；命令是否触发了自动扫描；是否为后台任务且修改的是本会话从未写过的已有文件。最可靠的做法是让模型在调用时通过 `fileOperations` 声明输出文件或输出目录，输出到目录时以 `/` 结尾声明目录路径。

**`process_output` 返回 `Unknown or lost process handle`**

句柄不属于当前会话，或者 SDK 进程已经重启。后台进程表只存在于内存中，重启后无法恢复，需要重新启动命令。

**`process_output` 返回的内容开头不完整，且 `offset_reset=true`**

该流的输出超过了 65,536 个字符的保留上限，较早的部分已被丢弃。请从 `next_offset` 继续读取，或把输出重定向到文件后用 `read_file` 读取。

**注册了工具，但模型调用后一直只有心跳，最终超时**

后端在派发本地工具调用前要求发起对话的客户端有在线的协同连接。请确认调用了 `TaiyiAgent.builder().enableCollaboration()`，且协同连接的身份与对话身份一致。

**注册了写类工具，但调用被拒绝**

默认权限档位为 `READONLY`，只放行只读白名单内的工具。请调整权限档位或配置显式 allow 规则，见 [hooks.md](hooks.md)。

**工具返回 `Tool execution timed out after 60000 ms`**

这是工具调度器的单次执行超时，默认 60 秒，对所有工具生效。它独立于 Shell 插件自身的命令超时。可以通过 `TaiyiAgent.Builder.toolRuntimeConfig(...)` 调整。
