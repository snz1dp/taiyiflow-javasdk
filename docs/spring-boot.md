# Spring Boot 集成

`taiyiflow-spring-boot-starter` 把 TaiyiFlow Java SDK 接入 Spring Boot 应用。它根据 `taiyiflow.*` 配置自动创建并管理两个对象：主动调用形态的 `TaiyiAgent`，以及常驻接活的数字人 `DigitalWorker`。使用它不需要自己调用构建器（Builder），业务代码只管注入 Bean 和声明钩子（Hook）。本文说明启动器装配了什么、每个配置键何时需要设置、启动与关闭的顺序，以及配置不生效时如何排查。会话与工具的用法见 [agent-and-session.md](agent-and-session.md)，数字人的任务执行机制见 [digital-worker.md](digital-worker.md)，容器与网关部署见 [deployment.md](deployment.md)。

## 启动器做了什么

启动器本身不实现任何对话或任务能力，它只做三件事：把配置绑定成对象、调用 SDK 的构建器创建 Bean、把 Bean 的启停接到 Spring 容器的生命周期上。启动器基于 Spring Boot 3.2.x 开发，自动装配模块以可选依赖的方式引入，因此只有应用本身是 Spring Boot 应用时它才生效。

### 三个自动装配类

启动器通过 `META-INF/spring/org.springframework.boot.autoconfigure.AutoConfiguration.imports` 注册三个配置类。

| 配置类 | 生效条件 | 产物 Bean | 销毁方法 |
|--------|---------|-----------|---------|
| `TaiyiFlowAutoConfiguration` | 同时配置了 `taiyiflow.base-url` 与 `taiyiflow.api-key` | `TaiyiAgent` | `shutdown()` |
| `TaiyiFlowBrowserAutoConfiguration` | 已有 `TaiyiAgent` Bean，显式配置了 `taiyiflow.browser.mode`，且类路径上同时有浏览器模块与 Playwright | `BrowserRuntime`，`mode=DISABLED` 时不创建 | `close()` |
| `DigitalWorkerAutoConfiguration` | 类路径上有数字人模块，且 `taiyiflow.worker.enabled=true` | `DigitalWorker`，以及 `DigitalWorkerLifecycle` | `stop()` |

三个配置类都用 `@ConditionalOnMissingBean` 保护自己的产物。应用如果自行声明了同类型的 Bean，启动器就退让，不再创建默认对象。

```mermaid
flowchart TD
    S["应用启动"] --> A{"配置了 base-url 和 api-key？"}
    A -- 否 --> N1["不创建 TaiyiAgent<br/>不报错"]
    A -- 是 --> T["创建 TaiyiAgent<br/>绑定配置、挂载钩子 Bean<br/>注册内置插件"]
    T --> B{"配置了 browser.mode？"}
    B -- 否 --> N2["不创建 BrowserRuntime"]
    B -- 是 --> B2{"类路径有浏览器模块<br/>和 Playwright？"}
    B2 -- 否 --> N2
    B2 -- 是 --> B3{"mode 为 DISABLED？"}
    B3 -- 是 --> N2
    B3 -- 否 --> BR["创建 BrowserRuntime<br/>并注册浏览器工具"]
    T --> W{"worker.enabled 为 true？"}
    A -. 不创建 TaiyiAgent .-> W
    W -- 否 --> N3["不创建数字人"]
    W -- 是 --> DW["创建 DigitalWorker<br/>此时不建立连接"]
    DW --> AS{"worker.auto-start<br/>未配置或为 true？"}
    AS -- 是 --> LC["创建 DigitalWorkerLifecycle<br/>随容器启动连接平台"]
    AS -- 否 --> N4["由应用自行调用 start 和 stop"]
```

图中有一点值得注意：数字人装配不依赖 `TaiyiAgent` Bean 是否创建。数字人内部会按需创建自己的智能体，两套装配相互独立。

### 创建 TaiyiAgent 时发生了什么

`taiyiAgent` Bean 的创建过程按固定顺序进行，其中部分步骤有副作用。

1. 绑定 `taiyiflow.*` 配置，并记录日志 `Auto-configuring TaiyiAgent with flow selection`。
2. 把容器中四类钩子类型的 Bean 按顺序挂到智能体上，详见下文「把业务钩子挂进去」。
3. 创建 `taiyiflow.sandbox-root` 指定的目录。目录不存在时自动创建。
4. 调用 `TaiyiAgent.Builder.build()`。如果没有配置 `flow-id`，这一步会访问平台的 `/config` 接口解析默认 Flow。平台不可达或返回中没有默认 Flow 时，构建失败，应用启动随之失败。
5. 按 `taiyiflow.plugins.*` 注册内置工具，按 `taiyiflow.skills.enabled` 注册技能供应与技能工具。

如果配置了 `collaboration-enabled: true`，构建器会在创建智能体时立刻建立协同 WebSocket 连接。这意味着开启协同后，应用启动阶段就需要平台可达。

### 启动与关闭的顺序

`DigitalWorkerLifecycle` 实现了 Spring 的 `SmartLifecycle` 接口。它使用默认的阶段值，因此在所有 Bean 创建完成之后才开始启动，在容器关闭时最先停止。

```mermaid
sequenceDiagram
    participant C as Spring 容器
    participant A as TaiyiAgent
    participant L as DigitalWorkerLifecycle
    participant W as DigitalWorker
    participant P as 平台

    Note over C,W: 启动阶段
    C->>A: 创建 Bean，注册内置插件
    C->>W: 创建 Bean，只校验必填项
    C->>L: start()
    L->>W: start()
    W->>P: 认证、身份校验、建立协同连接
    W-->>L: 连接就绪
    Note over C,P: 关闭阶段，先停止生命周期组件
    C->>L: stop()
    L->>W: stop()
    W->>W: 断开协同连接，本地脱离在途执行
    W->>W: 等待任务排空，上限为 drain-timeout
    W->>W: 关闭子任务编排器、会话处理器、工具运行时
    Note over C,A: 之后销毁单例 Bean
    C->>A: shutdown()
    A->>A: 关闭全部会话，释放插件与线程
```

关闭顺序体现了两个设计取舍。

- **先停数字人，再释放智能体。** 数字人排空任务期间仍可能需要调用工具和访问工作区，所以 `TaiyiAgent.shutdown()` 被安排在数字人停止之后执行。
- **排空前先在本地脱离在途执行。** 单实例容器重启时，平台上的任务不应被取消。`DigitalWorker.stop()` 先把在途执行标记为脱离，再等待正在运行的任务线程结束。排空超过 `drain-timeout` 时 `stop()` 抛出 `Digital worker did not drain before timeout`，Spring 会记录这条错误，但容器关闭流程不会因此中断。`stop()` 是幂等的，生命周期组件与销毁方法各调用一次也不会重复执行。

数字人 `start()` 的详细步骤，以及停机后平台如何对账与恢复，见 [digital-worker.md](digital-worker.md)。

## 接入步骤

### 引入依赖

```xml
<dependency>
    <groupId>io.taiyiflow</groupId>
    <artifactId>taiyiflow-spring-boot-starter</artifactId>
    <version>1.0.0-SNAPSHOT</version>
</dependency>
```

启动器会传递引入核心模块、内置插件模块和数字人模块。浏览器模块是可选依赖，默认不会进入应用的类路径。

SDK 源码基线是 Java 17，虚拟线程运行需要 Java 21 及以上。开发与运行环境要求见 [getting-started.md](getting-started.md)。

### 最小配置

只使用 `TaiyiAgent` 时，两个必填键如下。

```yaml
taiyiflow:
  base-url: http://localhost:8080        # 平台地址，用户通道
  api-key: ${TAIYIFLOW_API_KEY}          # 通过环境变量注入，不要写进代码仓库
```

建议同时指定 Flow。未指定时启动阶段会访问 `/config` 解析默认 Flow，平台暂时不可达会直接导致应用启动失败。

```yaml
taiyiflow:
  base-url: http://localhost:8080
  api-key: ${TAIYIFLOW_API_KEY}
  flow-id: my-agent-flow                 # 绑定一个固定的 Flow
```

### 注入使用

```java
@Service
public class ChatService {

    private final TaiyiAgent agent;

    public ChatService(TaiyiAgent agent) {       // 直接注入自动装配的 Bean
        this.agent = agent;
    }

    public String chat(String message) throws InterruptedException {
        AgentSession session = agent.newSession();
        StringBuilder text = new StringBuilder();
        session.onStream(new StreamHook() {
            @Override public void onChunk(String sessionId, String chunk) {
                text.append(chunk);               // 逐段接收回复正文
            }
        });
        session.chat(message);                    // 发起一轮对话，立即返回
        session.await();                          // 等待本轮执行结束
        return text.toString();
    }
}
```

会话的创建、流式输出、中断与等待在 [agent-and-session.md](agent-and-session.md) 中有完整说明。

### 完整示例配置

下面是一份同时启用 `TaiyiAgent` 与数字人的配置。各键的含义见下一节。

```yaml
taiyiflow:
  base-url: http://localhost:8080
  api-key: ${TAIYIFLOW_API_KEY}
  flow-id: my-agent-flow
  sandbox-root: /tmp/taiyiflow-sandbox
  allowed-shell-commands: [ls, cat, echo]
  plugins:
    shell: true
    files: true
    search: true
  collaboration-enabled: false
  recovery-policy: MANUAL
  permission-timeout: 300s
  worker:
    enabled: true
    auto-start: true
    worker-id: backend-worker-1
    display-name: 后端数字员工
    workspace: /var/lib/taiyiflow/worker
    state-dir: /var/lib/taiyiflow/runtime-state
    concurrency: 3
    approval-channel: PLATFORM
```

## 配置参考：TaiyiAgent

本节的键都以 `taiyiflow` 为前缀。标为必填的键同时是装配条件，缺少任何一个时启动器不会创建 `TaiyiAgent`，也不会报错。

### 连接与身份

| 键 | 默认值 | 含义 | 何时需要设置 |
|----|--------|------|-------------|
| `base-url` | 无，必填 | 平台地址。网关部署时填用户通道，路径以 `/taiyi/composer` 结尾 | 始终设置 |
| `api-key` | 无，必填 | 调用平台所用的 API Key | 始终设置，建议用环境变量占位 |
| `flow-id` | 无 | 智能体绑定的 Flow，可以是 ID 或名称 | 希望启动不依赖平台可达性时设置 |
| `use-default-flow` | `false` | 为 `true` 时在启动时读取平台 `/config` 的 `default_flow_id` 作为 Flow | 平台会调整默认 Flow 且不希望改配置时设置。不能与 `flow-id` 同时设置 |
| `service-base-url` | 从 `base-url` 推导 | 外部审批回填使用的服务通道地址。推导规则是把 `base-url` 尾部的 `/taiyi/composer` 换成 `/taiyi/backend`，其他形态原样复用 | 网关前缀不是默认值，或服务通道在另一个域名时设置。只影响 `externalToolResults()` |
| `auth-base-url` | `<base-url 源站>/xeai` | 持久令牌换发访问令牌时使用的地址 | 身份服务的地址，须写到 `/xeai`（如 `http://gateway/xeai`），SDK 只在其后拼接 `/sso` 等路径；`/xeai` 不在 `base-url` 源站根路径下时设置。只对数字人生效 |
| `login-path-patterns` | 只匹配 `/login` | 网关登录页的路径片段，用于把重定向识别为凭证失效 | 网关登录页不在 `/login` 下时设置。声明后替换默认值。只对数字人生效 |

未配置 `flow-id` 且 `use-default-flow` 为 `false` 时，`build()` 同样会解析服务端默认 Flow。两者的区别只在于语义是否显式。

### 会话与执行

| 键 | 默认值 | 含义 | 何时需要设置 |
|----|--------|------|-------------|
| `connect-timeout` | `10s` | 建立连接的超时 | 网络较慢时调大 |
| `request-timeout` | `30s` | REST 请求超时 | 平台接口响应较慢时调大 |
| `stream-idle-timeout` | `1200s` | 对话流空闲看门狗。`0` 表示关闭空闲检测 | 长时间没有任何事件的场景。见 [agent-and-session.md](agent-and-session.md) |
| `tool-execution-timeout` | 自动推导 | 工具执行期看门狗。自动值是注册工具声明的最长执行时间加 60 秒，且不低于 31 分钟 | 有工具明确需要更长执行时间时设置，低于下限的值会被抬到下限 |
| `max-sessions` | `100` | 可同时存在的会话数上限 | 会话数量超过默认值时调整 |
| `max-session-concurrency` | 跟随服务端 | 新对话的并发上限。显式配置优先于服务端 `/config` 的 `client_max_session_concurrency`，`0` 表示阻止所有新对话 | 需要本地限制新对话数量时设置。重试、恢复、重做不受此限制 |
| `event-queue-capacity` | `1024` | 每个会话接收流事件的队列容量 | 事件消费明显慢于产生时调大 |
| `sse-fallback-enabled` | `true` | WebSocket 不可用时回退到 SSE | 网关不支持 WebSocket 升级时保持开启 |

### 断线恢复

| 键 | 默认值 | 含义 | 何时需要设置 |
|----|--------|------|-------------|
| `recovery-policy` | `MANUAL` | 断线恢复策略。`MANUAL` 由应用显式恢复，`AUTO` 由 SDK 自动尝试附着与续跑 | 希望无人值守时设为 `AUTO` |
| `recovery-min-backoff` | `2s` | 恢复重试的最小间隔 | 自定义退避节奏时设置，须满足大于 0 且不超过最大间隔 |
| `recovery-max-backoff` | `60s` | 恢重试的最大间隔 | 同上 |
| `recovery-max-attempts` | `8` | 恢复的最大尝试次数 | 同上，必须为正数 |
| `auto-restart-on-execution-loss` | `true` | 确认原执行不可恢复后，是否自动用新的运行重新开始 | 状态未知时禁止重放有副作用的请求，此时设为 `false` |

恢复策略的取舍与「状态未知时不重发」的约束见 [execution-control.md](execution-control.md)。

### 权限

| 键 | 默认值 | 含义 | 何时需要设置 |
|----|--------|------|-------------|
| `permission-policy` | `READONLY` | 全局权限档位，可选 `AUTO`、`CONFIRM`、`READONLY` | 需要写文件或执行命令时调整档位 |
| `permission-timeout` | `300s` | 等待审批裁决的时间。`0` 表示永不超时，非零值必须在 10 到 6000 秒之间。超时返回明确的超时结果，不等同于拒绝 | 审批人响应较慢时调大 |
| `permission.rules` | 空列表 | 细粒度规则，每项含 `action`、`tool-name`、`command-prefix`。优先级为 deny、ask、allow。无法识别的 action 按 ask 处理，既没有工具名也没有命令前缀的条目被丢弃 | 需要对个别工具或命令单独放行或拦截时设置 |
| `permission.write-confirmation` | `confirm` | 文件写入工具 `file_edit` 与 `write_file` 是否需要确认，可选 `confirm`、`direct` | 希望文件写入不经确认时设为 `direct` |
| `permission.browser-permission-mode` | `ask` | 浏览器写操作的许可模式，可选 `ask`、`follow_a_plan`、`skip_all_permission_checks`。无法识别的值回落为 `ask` | 使用浏览器工具时按需要设置 |
| `permission.categories` | 空 | 按工具类别覆盖档位，类别为 `shell`、`file`、`browser`、`skill`、`schedule`，取值为 `auto`、`confirm`、`readonly`。无法识别的类别或取值被忽略 | 希望某一类工具比全局更宽或更严时设置 |

细粒度权限只能通过配置层修改，技能内容和模型参数都无法改变它。规则、类别与档位如何共同决定一次工具调用的结果，见 [hooks.md](hooks.md)。

### 协同连接与工作区

| 键 | 默认值 | 含义 | 何时需要设置 |
|----|--------|------|-------------|
| `collaboration-enabled` | `false` | 为 `true` 时创建智能体即建立协同 WebSocket 连接 | 需要模型驱动本地工具时必须开启，原因见 [plugins.md](plugins.md) |
| `sandbox-root` | `/tmp/taiyiflow-sandbox` | 文件工具与搜索工具的沙盒根目录，也是 Shell 工具的工作目录和会话工作区。目录不存在时自动创建 | 生产环境应指向持久化目录 |
| `allowed-shell-commands` | `ls, cat, echo, date, whoami, pwd` | Shell 工具的命令白名单，按命令名精确匹配 | 需要其他命令时追加，并压到最小集合 |

### 内置插件

| 键 | 默认值 | 含义 | 何时需要设置 |
|----|--------|------|-------------|
| `plugins.shell` | `true` | 是否注册 Shell 工具 | 不希望模型执行命令时关闭 |
| `plugins.files` | `true` | 是否注册文件工具 | 不希望模型读写文件时关闭 |
| `plugins.search` | `true` | 是否注册搜索工具 | 不希望模型检索工作区时关闭 |
| `plugins.media` | `false` | 是否注册文档、图片、音频、视频理解工具 | 需要模型理解媒体内容时开启 |
| `plugins.shell-command-timeout` | 插件默认 30 秒 | 内置 Shell 命令的超时 | 有耗时较长的白名单命令时调大 |

启用 Shell 与文件工具时，两者共享同一个工作区审计实例，后台进程产生的文件变更会被归到当前会话。各插件的行为与安全边界见 [plugins.md](plugins.md)。

### 首帧请求默认值

`taiyiflow.request.*` 下的键只作用于新执行的首帧。单次请求显式传入的值始终优先。

| 键 | 默认值 | 含义 | 何时需要设置 |
|----|--------|------|-------------|
| `request.request-type` | 不下发 | 请求模式，例如 `agent`、`ask`、`plan` | 需要固定为非默认模式时设置 |
| `request.input-type` | `chat` | 输入类型 | 平台要求其他输入类型时设置 |
| `request.output-type` | `chat` | 输出类型 | 平台要求其他输出类型时设置 |
| `request.model` | 不下发 | 模型名称，必须在平台合并后的可用模型范围内 | 需要固定模型时设置 |
| `request.reasoning` | 不下发 | 是否开启推理模式 | 需要固定开关时设置 |
| `request.internet-search` | 不下发 | 是否开启联网搜索 | 需要固定开关时设置 |
| `request.knowledge-scopes` | 空 | 知识库范围 ID 列表 | 需要限定知识库范围时设置 |
| `request.knowledge-docs` | 空 | 知识文档 ID 列表 | 需要限定知识文档时设置 |
| `request.auto-loop-enabled` | `false` | 是否开启自动循环 | 需要多轮自动执行时开启 |
| `request.auto-loop-max-rounds` | 不下发 | 自动循环的最大轮数，必须大于或等于 0 | 开启自动循环时建议设置 |
| `request.image-generation` | `AUTO` | 图片生成开关。`AUTO` 表示不下发，由服务端决定；也可填 `ON` 或 `OFF` | 需要显式开关时设置 |
| `request.group-id` | 不下发 | 新建会话归入的会话分组 | 需要自动归档到分组时设置 |
| `request.relation-sessions` | 空 | 关联会话 ID 列表，最多 5 个，条目不能为空白 | 需要关联历史会话时设置 |
| `request.agent-app-id` | 不下发 | 智能体应用 ID | 通过智能体应用调用时设置 |
| `request.agent-app-owner-id` | 不下发 | 智能体应用的归属者 ID | 同上 |
| `request.client-context-dir` | 不下发 | 客户端上下文目录标签 | 平台要求携带时设置 |
| `request.long-term-memory-enabled` | 不下发 | 是否开启长期记忆，缺省由服务端决定 | 需要显式开关时设置 |
| `request.cross-session-memory-enabled` | 不下发 | 是否开启跨会话记忆 | 需要显式开关时设置 |
| `request.client-type` | `device` | 首帧的 `client_type`，服务端按它合并内置技能 | 需要以其他客户端类型接入时设置，留空时使用默认值 |
| `request.fallback-session-concurrency` | `-1`，不限制 | 服务端 `/config` 不可用时的新对话并发上限，必须大于或等于 -1 | 生产环境建议显式设为 3 |

这些默认值只进入新执行的首帧。附着（attach）与续跑（resume）不会重发它们，重试与重做会复用上一次执行的请求快照。

`output_language` 在服务端没有消费点，SDK 不提供对应的键。确需透传时可以通过请求的 `tweaks` 字段。

### 指令文件

| 键 | 默认值 | 含义 | 何时需要设置 |
|----|--------|------|-------------|
| `instructions.directories` | 空 | 显式声明的目录。SDK 只在这些目录内查找 `CLAUDE.md`、`AGENTS.md`、`.github/copilot-instructions.md` 及对应的 `.local.md` 变体，并供应为首帧的 `client_instructions` | 希望模型遵循项目约定时设置 |

默认关闭，SDK 不会扫描用户目录。`.local.md` 变体的优先级为 25，项目级文件为 20。单个文件上限 256KB，总量上限 1MB，超限时跳过或截断。首帧只包含相对配置目录的路径，不包含本机绝对路径。

### 技能

| 键 | 默认值 | 含义 | 何时需要设置 |
|----|--------|------|-------------|
| `skills.enabled` | `false` | 开启本地技能发现、首帧供应，并注册 `skill_*` 技能工具 | 需要向模型提供技能时开启 |
| `skills.platform-enabled` | `false` | 是否从平台发现技能并获取正文 | 技能存放在平台时开启 |
| `skills.workspace-dir` | `<sandbox-root>/.snz1dp/skills` | 工作区技能目录，技能工具可以在此创建与删除 | 技能放在其他目录时设置 |
| `skills.user-dir` | 不扫描 | 用户级技能目录，可写 | 需要用户级技能时显式设置 |
| `skills.compat-dir` | 不扫描 | 兼容既有技能的目录，只读 | 需要复用已有技能目录时显式设置 |
| `skills.default-names` | 空 | 默认供应全文的技能名，其余可见技能只供应摘要 | 某些技能必须完整提供时设置 |
| `skills.bundled-resources` | 空 | 随应用打包的 `SKILL.md` 的类路径资源路径。每项是具体文件，不是目录 | 技能打进应用包时设置 |
| `skills.tolerate-platform-failure` | `true` | 平台发现失败时保留其他来源并记录诊断 | 希望平台失败导致整体失败时设为 `false` |

技能包的写法、来源优先级与缓存见 [skills.md](skills.md)。

### 浏览器

`taiyiflow.browser.*` 只有在应用另行引入 `io.taiyiflow:taiyiflow-sdk-browser` 与 `com.microsoft.playwright:playwright:1.49.0` 后才会生效。`HEADLESS` 模式还需要预先安装与之匹配的 Chromium。

| 键 | 默认值 | 含义 | 何时需要设置 |
|----|--------|------|-------------|
| `browser.mode` | `DISABLED` | 浏览器运行模式，可选 `DISABLED`、`HEADLESS`、`REMOTE_CDP`。必须显式配置，装配条件才会成立 | 需要浏览器工具时设置 |
| `browser.executable-path` | 无 | `HEADLESS` 模式使用的 Chromium 可执行文件路径 | Chromium 不在默认位置时设置 |
| `browser.launch-arguments` | 空 | `HEADLESS` 模式的启动参数 | 需要额外启动参数时设置 |
| `browser.action-timeout` | `15s` | 单个浏览器动作的超时 | 页面加载较慢时调大 |
| `browser.max-pages-per-session` | `10` | 每个会话可打开的页面数上限 | 按需要调整 |
| `browser.max-read-text-characters` | `30000` | 读取页面文本的字符上限 | 按需要调整 |
| `browser.max-console-messages` | `200` | 保留的控制台消息条数上限 | 按需要调整 |
| `browser.max-screenshot-bytes` | `1048576` | 单张截图的字节上限 | 按需要调整 |
| `browser.execute-js-enabled` | `false` | 是否允许执行页面脚本 | 仅在可信页面需要时开启 |
| `browser.allowed-hosts` | 空 | 允许访问的主机名白名单 | 始终按业务需要填写 |
| `browser.allowed-cidrs` | 空 | 允许访问的网段白名单 | 需要按网段放行时填写 |
| `browser.remote-endpoint` | 无 | `REMOTE_CDP` 模式的远端调试端点 | 使用远程浏览器时设置，建议用环境变量占位 |
| `browser.remote-headers` | 空 | 连接远端端点时附带的请求头 | 远端需要认证时设置，建议用环境变量占位 |
| `browser.login-gate-detection` | `true` | 导航、新建标签页、点击之后只读探测是否落在登录页，命中时引导模型发起介入申请 | 不需要探测时关闭 |
| `browser.login-path-patterns` | 空 | 登录页路径片段。声明后关闭默认的启发式判断 | 默认判断把业务页面误判为登录页时设置 |
| `browser.sso-login-url` | 惰性读取 `/config` | 登录入口地址 | 平台配置中没有该地址时设置 |

`HEADLESS` 与 `REMOTE_CDP` 只能二选一。`allowed-hosts` 与 `allowed-cidrs` 是访问边界，不能用宽泛的公网规则代替业务白名单。远端端点与认证头的实际值不应出现在配置元数据和日志中。浏览器工具的行为见 [plugins.md](plugins.md)。

## 配置参考：数字人

本节的键都以 `taiyiflow.worker` 为前缀。数字人的任务执行、身份认证与审批机制在 [digital-worker.md](digital-worker.md) 中说明，这里只列出启动器读取的键。

### 身份与连接

| 键 | 默认值 | 含义 | 何时需要设置 |
|----|--------|------|-------------|
| `worker.enabled` | `false` | 装配开关 | 需要数字人时设为 `true` |
| `worker.auto-start` | `true` | 是否随容器启动连接平台 | 测试或需要自行控制启停时设为 `false` |
| `worker.worker-id` | 无 | 预置的数字人身份 | 身份已由第三方登记时设置。留空则必须提供 `WorkerRegistrar` Bean |
| `worker.display-name` | 无 | 显示名称 | 通过注册器获取身份时必填 |
| `worker.role` | `COLLABORATION_WORKER` | 角色，可选 `COLLABORATION_WORKER`、`PRIMARY_CLI` | 按平台要求设置 |
| `worker.abilities` | 空 | 能力清单，例如 `shell`、`files`、`search` | 平台按能力调度任务时设置 |
| `worker.client-id` | 启动时随机 UUID | 协同连接的客户端标识 | 需要稳定的连接标识时设置 |
| `worker.device-id` | 由认证形态提供 | 协同连接的设备标识 | 需要与其他终端区分时设置 |
| `worker.workspace` | `/var/lib/taiyiflow/worker` | 工作区目录 | 生产环境应指向持久化目录 |
| `worker.state-dir` | 无，使用内存发件箱 | 运行状态目录，非空白时启用文件发件箱 | 重启后需要补传未送达的结果回报时设置 |

`client-id` 与 `device-id` 的缺省值只在「不配置」时生效。写成空字符串会被当作确定的值传给运行时，请勿这样配置。

### 并发与超时

| 键 | 默认值 | 含义 | 何时需要设置 |
|----|--------|------|-------------|
| `worker.concurrency` | `3` | 同时执行的任务数上限，必须为正数 | 按机器资源调整 |
| `worker.connect-timeout` | `15s` | 等待协同连接就绪的上限，必须为正数 | 网络较慢时调大 |
| `worker.drain-timeout` | `30s` | 停机时等待任务排空的上限，必须为正数 | 任务单次执行较长时调大 |
| `worker.stream-idle-timeout` | `1200s` | 对话流空闲看门狗，`0` 表示关闭检测 | 同 `stream-idle-timeout` |
| `worker.tool-execution-timeout` | 自动推导 | 工具执行期看门狗，规则同 `tool-execution-timeout` | 同顶层键 |
| `worker.max-session-concurrency` | 跟随服务端 | 新对话并发上限，规则同顶层键 | 同顶层键 |
| `worker.shell-command-timeout` | 插件默认 30 秒 | 内置 Shell 命令超时 | 启用内置工具且有耗时命令时设置 |
| `worker.subtask-max-tasks` | `16` | `run_subtask` 本地单批上限，必须大于或等于 1 | 按需要调整 |
| `worker.subtask-max-parallelism` | `4` | 本地子任务并行上限。服务端的 `max_parallelism_subtask` 只能收紧，为 0 时不提供 `run_subtask` | 按需要调整 |
| `worker.subtask-timeout` | `1h` | 单个子任务的完成超时，必须为正数 | 按需要调整 |

### 工具开关

数字人的可选工具默认全部关闭，每一项都需要显式开启。

| 键 | 默认值 | 含义 | 何时需要设置 |
|----|--------|------|-------------|
| `worker.builtin-tools` | `false` | 注册 Shell、文件、搜索工具 | 任务需要操作工作区时开启 |
| `worker.allowed-shell-commands` | 空 | 内置 Shell 工具的命令白名单。即使开启了内置工具，白名单为空时所有命令都会被拒绝 | 开启内置工具时必须填写 |
| `worker.schedule-tools` | `false` | 注册平台定时任务工具。任务路由固定为数字人自身的协同路由。`PRIMARY_CLI` 角色开启时启动失败，因为后端不向该角色派发调度任务 | 需要管理定时任务时开启 |
| `worker.request-user-action` | `false` | 注册请用户本人操作的介入申请工具。任何角色都可以开启，执行时按服务端是否支持挂起降级 | 需要模型请求用户介入时开启 |

### 恢复与审批

| 键 | 默认值 | 含义 | 何时需要设置 |
|----|--------|------|-------------|
| `worker.recovery-policy` | `AUTO` | 断线恢复策略。数字人默认自动恢复 | 有特殊要求时才改为 `MANUAL` |
| `worker.permission-policy` | `CONFIRM` | 权限档位 | 按任务的风险程度调整 |
| `worker.permission.*` | 与顶层 `permission` 同结构 | 细粒度权限，字段为 `rules`、`write-confirmation`、`browser-permission-mode`、`categories` | 含义同顶层键 |
| `worker.approval-channel` | `PLATFORM` | 审批通道。`PLATFORM` 由审批处理器对接平台，`LOCAL_CALLBACK` 由本地回调决策并把结果写入平台审计 | 使用本地决策时设为 `LOCAL_CALLBACK` |

### 首帧默认值与指令文件

`worker.request` 与 `worker.instructions` 复用顶层的两个分组，但各字段独立绑定，不会继承顶层配置。

| 键 | 默认值 | 含义 | 何时需要设置 |
|----|--------|------|-------------|
| `worker.request.fallback-session-concurrency` | `-1`，不限制 | 服务端配额不可用时的并发上限 | 生产环境建议显式设为 3 |
| `worker.request.default-flow-id` | 回落 `flow-id` | 任务载荷缺少 `flow_id` 时使用的兜底 Flow | 平台派发的任务可能不带 Flow 时设置 |
| `worker.request.client-type` | `device` | 首帧的 `client_type` | 需要以其他客户端类型接入时设置 |
| `worker.request.model` | 不下发 | 默认模型 | 需要固定模型时设置 |
| `worker.request.knowledge-scopes` | 空 | 知识库范围 ID 列表 | 同顶层键 |
| `worker.request.knowledge-docs` | 空 | 知识文档 ID 列表 | 同顶层键 |
| `worker.request.auto-loop-enabled` | `false` | 是否开启自动循环 | 需要多轮自动执行时开启 |
| `worker.instructions.directories` | 空 | 指令文件目录，语义同顶层键 | 希望模型遵循项目约定时设置 |

`worker.request` 与顶层 `request` 使用同一个属性类，因此也接受顶层分组的其余键，例如 `reasoning`、`group-id`。`default-flow-id` 只在 `worker.request` 下生效，写在顶层 `taiyiflow.request` 下没有作用。

兜底 Flow 的解析优先级为 `worker.request.default-flow-id`，其次顶层的 `flow-id`，再次顶层的 `use-default-flow`，最后是不兜底。任务载荷显式携带的 `flow_id` 始终优先，兜底只补缺失，不改写平台派发的内容。`/config` 不可用或缺少默认 Flow 时，缺少 Flow 的任务立即失败。

### 数字人不读取的顶层键

数字人在内部按需创建自己的智能体，不经过启动器的 `taiyiAgent` Bean。因此下面这些顶层键对数字人没有作用，配置后不会报错，但也不会生效。

- `plugins.*`、`skills.*`、`browser.*`，以及顶层的 `sandbox-root` 与 `allowed-shell-commands`。数字人使用 `worker` 前缀下的对应开关。
- `permission-timeout`、`collaboration-enabled`、`max-sessions`、`event-queue-capacity`、`sse-fallback-enabled`。
- `recovery-min-backoff`、`recovery-max-backoff`、`recovery-max-attempts`、`auto-restart-on-execution-loss`。数字人只读取 `worker.recovery-policy`。

数字人使用数字人模块提供的默认值。需要这些能力时，请改用 `DigitalWorker.Builder` 自行构建数字人 Bean，启动器检测到已有的 Bean 后会退让。

## 把业务钩子挂进去

### 挂载机制

启动器创建 `TaiyiAgent` 时，会向容器索取四类钩子类型的全部 Bean，并按 Spring 的排序规则逐个挂为全局钩子。全局钩子作用于该智能体下的所有会话。

| 钩子类型 | 挂载方法 | 介入时机 |
|---------|---------|---------|
| `StreamHook` | `onStream` | 收到流式正文、事件、工具状态、错误或关闭时 |
| `ToolExecutionHook` | `onToolExecution` | 工具执行之前、之后，或直接接管执行 |
| `PermissionHook` | `onPermission` | 判定工具调用能否执行 |
| `SessionHook` | `onLifecycle` | 会话开始、完成、中断、关闭时 |

挂载顺序由 `orderedStream()` 决定。同一类型的多个 Bean 按 `@Order` 注解或 `Ordered` 接口给出的顺序排列，未标注顺序时顺序不确定。需要固定顺序时请显式标注。

```mermaid
flowchart LR
    B1["StreamHook Bean"] --> A["TaiyiAgent<br/>全局钩子列表"]
    B2["ToolExecutionHook Bean"] --> A
    B3["PermissionHook Bean"] --> A
    B4["SessionHook Bean"] --> A
    A --> S1["会话一"]
    A --> S2["会话二"]
    A --> S3["会话三"]
```

这种机制有三个边界。

- 钩子 Bean 只作用于启动器创建的 `TaiyiAgent`。数字人内部的智能体不会挂载它们，数字人的观察与扩展请使用 `WorkerHook`。
- 权限钩子链的第一位是默认的权限闸门（`PermissionGate`），之后才是容器中的 `PermissionHook` Bean。默认的 `READONLY` 档位下，被闸门拒绝的调用不会到达自定义钩子。
- 类型必须是四个钩子接口之一。实现类需要作为 Spring Bean 注册，例如加 `@Component` 或在配置类中声明 `@Bean`。

钩子的组合顺序、异常隔离与权限判定规则见 [hooks.md](hooks.md)。

### StreamHook：观察流式输出

```java
@Component
public class LoggingStreamHook implements StreamHook {

    private static final Logger log = LoggerFactory.getLogger(LoggingStreamHook.class);

    @Override
    public void onChunk(String sessionId, String chunk) {
        log.debug("[{}] {}", sessionId, chunk);        // 逐段记录回复正文
    }

    @Override
    public void onError(String sessionId, Throwable error) {
        log.warn("[{}] stream error", sessionId, error);
    }
}
```

### ToolExecutionHook：改写或观察工具调用

```java
@Component
public class AuditingToolHook implements ToolExecutionHook {

    private final AuditLog auditLog;                 // 业务侧的审计记录组件

    public AuditingToolHook(AuditLog auditLog) {
        this.auditLog = auditLog;                    // 钩子本身是 Spring Bean，可以注入其他 Bean
    }

    @Override
    public ToolCall before(String sessionId, ToolCall toolCall) {
        // 返回新的 ToolCall 可以改写参数，返回原对象表示不改写
        return toolCall;
    }

    @Override
    public ToolResult after(String sessionId, ToolCall toolCall, ToolResult result) {
        auditLog.record(sessionId, toolCall.getName(), result.isSuccess());   // 记录每次工具执行的结果
        return result;                                                     // 返回原结果表示不修改
    }
}
```

`takeover` 返回非空结果即表示接管，插件本身不再执行。

### PermissionHook：补充权限判定

```java
@Component
public class BusinessPermissionHook implements PermissionHook {

    @Override
    public CompletableFuture<Decision> onPermission(String sessionId, ToolCall toolCall) {
        if ("shell".equals(toolCall.getName())) {
            return CompletableFuture.completedFuture(Decision.ALLOW);      // 这里只是示例，放行前请评估风险
        }
        return CompletableFuture.completedFuture(Decision.ALLOW);
    }
}
```

自定义权限钩子适合表达与业务相关的规则，例如按会话来源决定是否放行。它排在默认闸门之后，因此不能让已被闸门拒绝的调用重新通过。需要放行时，应通过 `permission.rules` 添加 allow 规则或调整档位。

### SessionHook：观察会话生命周期

```java
@Component
public class SessionTracker implements SessionHook {

    private final SessionRegistry tracker;           // 业务侧的会话登记表

    public SessionTracker(SessionRegistry tracker) {
        this.tracker = tracker;
    }

    @Override
    public void onStart(String sessionId) {
        tracker.active(sessionId);                 // 会话开始一轮执行
    }

    @Override
    public void onFinish(String sessionId) {
        tracker.finished(sessionId);               // 一轮执行正常完成
    }

    @Override
    public void onClose(String sessionId) {
        tracker.remove(sessionId);                 // 会话真正关闭
    }
}
```

### WorkerHook：观察数字人

`WorkerHook` 不是上述四类钩子，它只用于数字人。容器中所有 `WorkerHook` Bean 都会按顺序追加到数字人上。

```java
@Component
public class WorkerMonitor implements WorkerHook {

    @Override
    public void onReady(DigitalWorker worker) {
        log.info("Digital worker is online");      // 协同连接就绪，开始接收任务
    }

    @Override
    public void onError(String stage, Throwable error) {
        log.error("Worker error at stage {}", stage, error);   // stage 标识出错阶段
    }

    @Override
    public void onStop() {
        log.info("Digital worker stopped");
    }
}
```

## 必须与可选的 Bean

### TaiyiAgent

创建 `TaiyiAgent` 不要求应用提供任何 Bean。四类钩子 Bean 全部可选。应用如果需要完全掌控智能体的构建，可以自己声明 `TaiyiAgent` Bean，启动器随即停止创建默认对象，`taiyiflow.*` 中与智能体相关的配置也不再应用。

### DigitalWorker

创建 `DigitalWorker` 时，启动器按下表向容器索取 Bean。

| Bean 类型 | 必须性 | 未提供时的行为 |
|-----------|--------|--------------|
| `WorkerIdentityValidator` | 必须 | 启动失败，错误为 `Third-party identityValidator is required; SDK never self-registers a workerId` |
| `WorkerAuth` | 可选 | 用 `taiyiflow.api-key` 构造 API Key 认证 |
| `WorkerRegistrar` | `worker.worker-id` 为空时必须 | 启动失败，错误为 `identity or workerRegistrar is required` |
| `WorkerTaskHandler` | 可选 | 使用内置的智能体会话任务路由 |
| `TaskReporter` | 可选 | 使用默认的平台回报器 |
| `PermissionHook`，Bean 名必须是 `workerApprovalHandler` | 可选 | 不配置时需要审批的工具调用转交桌面端审批面板；平台不支持挂起时工具调用失败，错误为 `Platform approval is unavailable` |
| `ApprovalAudit` | 审批通道为 `LOCAL_CALLBACK` 时必须 | 本地决策发生时工具调用失败，错误为 `Local approval decisions require a platform approvalAudit` |
| `WorkerHook` | 可选 | 无观察回调 |

身份校验由第三方系统负责，SDK 不登记数字人身份。下面的示例把校验对接到外部的身份系统。

```java
@Bean
public WorkerIdentityValidator identityValidator(IamClient iamClient) {
    return (identity, role, abilities) -> {
        // 核对 workerId 与认证主体的绑定关系，不通过时抛出异常，启动随之失败
        if (!iamClient.isBound(identity.workerId())) {
            throw new IllegalStateException("workerId not bound: " + identity.workerId());
        }
    };
}
```

审批处理器必须命名为 `workerApprovalHandler`。启动器用这个名称限定查找范围，避免把业务用的 `PermissionHook` Bean 误当作审批处理器。

```java
@Bean("workerApprovalHandler")
public PermissionHook workerApprovalHandler(ApprovalService approvalService) {
    return (sessionId, toolCall) -> approvalService.decide(sessionId, toolCall);   // 只需返回 ALLOW 或 DENY
}
```

## 边界与限制

- **启动依赖平台可达。** 未配置 `flow-id` 时，创建 `TaiyiAgent` 需要访问 `/config`。开启协同或启用数字人自动启动后，启动阶段同样需要连接平台。平台不可达会直接导致应用启动失败，这是有意的快速失败设计。
- **启动阶段不校验凭证。** 创建 `TaiyiAgent` 时只解析 Flow，不验证 API Key 是否有效。凭证错误要到第一次对话时才会暴露。
- **数字人与智能体是两套独立装配。** 顶层配置与四类钩子 Bean 只作用于 `TaiyiAgent`。数字人只读取 `taiyiflow.worker.*` 以及少数几个顶层键，即 `base-url`、`api-key`、`service-base-url`、`auth-base-url`、`login-path-patterns`、`request-timeout`、`flow-id` 与 `use-default-flow`。
- **数字人的 REST 超时取顶层配置。** `worker` 前缀下没有 `request-timeout` 与 `service-base-url`，两者分别取顶层的 `request-timeout` 与 `service-base-url`。
- **浏览器装配需要三个条件同时成立。** 显式配置 `browser.mode`、类路径上有浏览器模块、类路径上有 Playwright。缺少任何一项时浏览器配置被静默忽略。
- **默认档位会拒绝写操作。** `TaiyiAgent` 默认为 `READONLY`，数字人默认为 `CONFIRM`。启用写入或命令类工具后，必须同时调整档位或添加规则。
- **Hook 不作用于数字人。** 见上文「挂载机制」。
- **技能只提供提示内容。** 技能不会扩大工具清单、审批、沙盒或网络权限。`skill_create`、`skill_upload`、`skill_delete` 属于写操作，仍受权限判定约束。

## 常见问题排查

### 注入不到 TaiyiAgent

现象是应用启动正常，但注入 `TaiyiAgent` 报找不到 Bean。

原因是启动器的装配条件要求 `taiyiflow.base-url` 与 `taiyiflow.api-key` 同时存在。缺少任何一个时整个装配被跳过，且不产生任何错误。检查两个键是否都配置，并注意环境变量占位是否解析成功。

### 启动时报无法解析服务端默认 Flow

错误信息为 `Unable to resolve the server default flow`。

原因是未配置 `flow-id`，启动器在创建智能体时访问 `/config` 解析默认 Flow，但平台不可达或返回中没有 `default_flow_id`。处理方式有两种：显式配置 `flow-id`，或检查平台地址与网络连通性。

### 启动时报 flowId 与 useServerDefaultFlow 互斥

错误信息为 `flowId and useServerDefaultFlow are mutually exclusive`。

原因是同时配置了 `flow-id` 与 `use-default-flow: true`。两者只保留一个。

### 启动时报缺少身份校验器

错误信息以 `Third-party identityValidator is required` 开头。

原因是启用了数字人但没有提供 `WorkerIdentityValidator` Bean。SDK 不自行登记数字人身份，校验必须由使用方实现。

### 启动时报缺少身份或注册器

错误信息为 `identity or workerRegistrar is required`。

原因是 `worker.worker-id` 为空，且容器中没有 `WorkerRegistrar` Bean。两者提供其一。使用注册器时 `worker.display-name` 也必须配置。

### 启动时报定时工具与角色冲突

错误信息以 `enableScheduleTools() requires a COLLABORATION_WORKER role` 开头。

原因是角色为 `PRIMARY_CLI` 的数字人开启了 `worker.schedule-tools`。后端不向该角色派发调度任务，因此 SDK 在构建时直接拒绝。关闭该开关或更换角色。

### 启动时报协同连接未就绪

错误信息为 `Collaboration connection was not ready before timeout`，消息后半段可能带有最后一次连接错误的脱敏摘要。

这表示数字人启用了自动启动，但在 `worker.connect-timeout` 内没有收到连接就绪。排查顺序与凭证处理见 [digital-worker.md](digital-worker.md) 的「启动时报协作连接未就绪」。

### 浏览器配置没有生效

现象是配置了 `taiyiflow.browser.*`，但模型看不到浏览器工具。

按顺序检查三点。第一，`browser.mode` 必须显式配置，装配条件只在该键存在时成立。第二，类路径上必须同时有 `taiyiflow-sdk-browser` 与 Playwright。第三，`mode` 不能是 `DISABLED`。

### 钩子 Bean 没有被调用

按顺序检查以下原因。

- 钩子作用于 `TaiyiAgent` 的会话。通过数字人执行的任务不会触发这些钩子，请改用 `WorkerHook`。
- 自定义的 `PermissionHook` 排在默认权限闸门之后。默认档位下被闸门拒绝的调用不会到达自定义钩子。
- 应用自己声明了 `TaiyiAgent` Bean。此时启动器退让，不再挂载任何钩子 Bean。
- Bean 类型不是四个钩子接口之一，或者该类型没有被注册为 Spring Bean。

### 配置了 worker 下的某些键却没有效果

`taiyiflow.worker` 前缀下不接受 `plugins`、`skills`、`browser` 等分组。它们不属于数字人的属性类，Spring 默认忽略未知字段，因此不会报错。数字人的可选工具只能通过 `worker.builtin-tools`、`worker.schedule-tools`、`worker.request-user-action` 开启，更细的能力请通过自行构建 `DigitalWorker` Bean 接入。

### 数字人的连接标识为空

现象是协同连接握手异常，日志中的客户端标识为空。

原因是把 `worker.client-id` 或 `worker.device-id` 配置成了空字符串。空字符串会被当作确定的值传入运行时。不需要固定标识时请删除这两个键。

### 停机时报告排空超时

错误信息为 `Digital worker did not drain before timeout`。

原因是任务线程在 `worker.drain-timeout` 内没有结束。可以适当调大该值，或检查任务处理器是否忽略了中断。这条错误不会阻止容器继续关闭，排空逻辑与平台侧的对账见 [digital-worker.md](digital-worker.md)。
