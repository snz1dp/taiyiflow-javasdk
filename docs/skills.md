# 技能配置与供应

技能（Skill）是一份写给模型看的操作说明。它用 Markdown 写成，包含一个 YAML 文件头和一段正文，可以附带模板等文件。SDK 负责发现技能，并在每轮新执行的首帧把技能内容发送给平台上的智能体，也可以注册 `skill_*` 工具让模型自己查询和维护技能。本文说明技能的写法、多个来源如何合并、缓存如何失效，以及技能没有生效时如何排查。工具的注册与权限见 [plugins.md](plugins.md) 和 [hooks.md](hooks.md)，接入外部工具服务器见 [mcp.md](mcp.md)。

## 技能是什么

### 解决的问题

模型并不知道团队内部的流程与规范。例如「发布说明要按功能、修复、破坏性变更分组」这样的要求，如果只写在某次对话里，换一个会话就丢失了。技能把这类说明保存为文件，由 SDK 在每次对话开始时自动提供给模型。同一份技能可以在多个会话、多个应用之间复用，修改后无需重新部署模型。

技能提供的是**知识**，不是**能力**。它告诉模型「应该怎么做」，模型仍然要通过工具才能真正执行动作。

### 与内置工具、MCP 的关系

| | 技能 | 内置工具 | MCP 工具 |
|---|------|---------|---------|
| 提供给模型的内容 | 一段说明文字和附件声明 | 可调用的工具定义 | 可调用的工具定义 |
| 模型如何使用 | 阅读后按说明组织回答或调用工具 | 直接调用 | 直接调用 |
| 改变了什么 | 模型的行为方式 | 模型能执行的动作 | 模型能执行的动作 |

三者通过首帧请求汇合到同一个智能体。工具定义进入 `available_tools` 与 `client_mcp_servers`，技能进入 `client_skill_packages`。两者彼此独立，技能不会让任何工具出现在工具清单里。

```mermaid
flowchart LR
    subgraph SRC["技能来源"]
        W["workspace<br/>工作区目录"]
        U["user<br/>用户目录"]
        C["compat<br/>兼容目录，只读"]
        B["bundled<br/>类路径资源，只读"]
        P["platform<br/>平台技能"]
    end

    W --> R["SkillRegistry<br/>按来源优先级发现并去重"]
    U --> R
    C --> R
    B --> R
    P --> R
    R --> S["SkillSupplier<br/>过滤、决定全文或摘要"]
    S --> F["首帧字段<br/>client_skill_packages"]
    S --> T["skill_list 与 skill_fetch<br/>可选工具"]
    F --> M["平台智能体"]
    D["工具定义<br/>内置插件与 MCP"] --> A["首帧字段<br/>available_tools"]
    A --> M
```

图中涉及三个对象，职责各不相同。

- `SkillSupplier` 负责发现技能、过滤不可见的技能、决定供应全文还是摘要，并保存供恢复使用的快照。
- `SkillRegistry` 持有多个来源的提供器（`SkillProvider`），按优先级逐个发现，并按技能标识去重。
- `agent.skills()` 返回的 `SkillClient` 负责平台侧的技能上传、内容获取与安装记录，它不参与首帧供应。

技能工具 `SkillTools` 是可选的本地工具，不是首帧供应的前提。

### 默认是关闭的

通过 Spring Boot 启动器或配置化数字人使用 SDK 时，技能供应默认关闭，需要显式开启。编程式使用 `TaiyiAgent` 时，只有调用了构建器的 `skillSupplier(...)` 才会自动供应。

## 上手：编写并供应第一个技能

### 技能包的结构

一个技能是一个目录，目录里必须有 `SKILL.md`。附属文件与 `SKILL.md` 放在同一目录或其子目录下。

```text
skills/
├── release-notes/
│   ├── SKILL.md                 # 必需，说明的正文
│   └── templates/
│       └── weekly.md            # 附属文件，需要在 frontmatter 的 files 中声明
└── incident-response/
    └── SKILL.md
```

### 最小示例

```markdown
---
name: release-notes
slug: release-notes
description: 按团队格式整理发布说明
category: documentation
version: 1.0.0
enabled: true
files:
  - path: templates/weekly.md
    description: 周报模板
prerequisites:
  - Git 提交历史
metadata:
  requires_env: [RELEASE_API_TOKEN]
---

# 发布说明编写规则

1. 按功能、修复和破坏性变更分组。
2. 不虚构提交记录中不存在的功能。
3. 使用 `templates/weekly.md` 的输出结构。
```

`SKILL.md` 必须以 YAML 文件头（frontmatter）开头，并且正文不能为空。文件头必须包含 `name`，长度不超过 200 个字符。没有 `slug` 时回退为 `name`。

### 供应给智能体

下面的示例供应两个本地目录和一个类路径资源，并把 `team-guide` 设为默认全文技能。

```java
Path workspaceSkills = Path.of("/var/lib/taiyiflow/skills");
Path userSkills = Path.of("/var/lib/taiyiflow/user-skills");

SkillSupplier supplier = new SkillSupplier(
    SkillRegistry.builder()
        .directory(workspaceSkills, SkillSource.WORKSPACE)            // 工作区技能，可写
        .directory(userSkills, SkillSource.USER)                      // 用户级技能，可写
        .bundled(getClass().getClassLoader(), List.of("skills/team-guide/SKILL.md"))   // 随应用打包的技能
        .build(),
    SkillSupplyPolicy.localOnly());                                   // 只供应本地技能

TaiyiAgent agent = TaiyiAgent.builder()
    .baseUrl(baseUrl)
    .apiKey(apiKey)
    .flowId(flowId)
    .skillSupplier(supplier, List.of("team-guide"))                   // 第二个参数是默认全文技能
    .build();

ChatRequest request = new ChatRequest("按事故响应技能处理这个问题", sessionId);
request.setRequestedSkillNames(List.of("incident-response"));         // 本轮显式选择的技能，供应全文
session.chat(request);
```

构建器的 `skillSupplier(SkillSupplier supplier, List<String> defaultSkillNames)` 接收供应器和默认全文技能名。没有调用它时，`agent.getSkillSupplier()` 为 `null`，首帧不会出现技能包。

本轮显式选择的技能通过 `ChatRequest.setRequestedSkillNames` 设置，进入首帧的 `requested_skill_names`。

### 注册技能工具

引入 `taiyiflow-sdk-plugins` 后，可以额外注册五个技能工具，让模型在对话中查询或维护技能。

```java
SkillManager manager = new SkillManager(workspaceSkills, userSkills, agent.skills());
BuiltinPlugins.registerSkills(agent.getPluginManager(), supplier, manager, List.of("team-guide"));
```

`SkillManager` 的三个参数依次是工作区技能目录、用户级技能目录和平台客户端。只使用首帧供应时不需要注册这些工具。反过来，只注册工具而不配置供应器，也不会自动生成 `client_skill_packages`。

## 参考

### 文件头字段

| 字段 | 说明 |
|------|------|
| `name` | 必填，技能名称，最长 200 个字符 |
| `slug` | 技能的稳定标识，缺省回退为 `name`。查询时可按 name、slug 或相对目录匹配 |
| `description` | 技能描述，最长 4000 个字符 |
| `homepage` | 主页地址 |
| `category` | 分类 |
| `version` | 版本号。平台技能的缓存键包含它 |
| `enabled` | 默认 `true`。为 `false` 的技能对模型不可见 |
| `prerequisites` | 前置条件说明，最多 32 项，每项最长 1000 个字符 |
| `files` | 允许 `skill_fetch` 读取的附属文件。每项可以是一个路径字符串，也可以是含 `path`、`source`、`description` 的对象 |
| `metadata.requires_env` | 需要的环境变量名数组。`skill_list` 只报告缺失的变量名，不读取变量值 |
| `metadata.request_type` 与 `metadata.request_types` | 限制技能适用的请求模式，可以是一个值或一组值 |
| `metadata.tool_category` | 覆盖顶层的 `category`，用于按工具可用性过滤 |

`metadata.tool_category` 有两种取值会被过滤。

- `browser` 或 `chrome` 分类的技能，在工具清单中没有浏览器工具（`taiyiflow-in-chrome__*`）时不供应。
- `whiteboard` 分类的技能，在没有非入口的白板工具时不供应。入口工具 `whiteboard_open` 不计入，这对应桌面端只在白板打开时才供应白板技能的行为。

### 文件路径与扫描限制

附属文件的路径只能是安全的相对路径。下面的写法都会被拒绝：绝对路径、带盘符的路径、包含父目录跳转的路径、含隐藏目录的路径、层级超过 8 层的路径。单个路径最长 500 个字符，描述最长 1000 个字符，每个技能最多声明 32 个文件。

文件系统扫描遵循以下规则。

- 递归扫描，最大深度 8 层，每个目录最多遍历 2000 个条目。
- 跳过隐藏目录、`node_modules` 目录和符号链接。`SKILL.md` 本身是符号链接时也跳过。
- 每个目录最多发现 100 个技能，单个 `SKILL.md` 最大 1,000,000 字节，所有文件合计最大 4,000,000 字节，正文最大 200,000 字符。
- 解析失败的技能被跳过，并在诊断信息中记为 `<来源>: invalid skill at <相对目录>`。

可以通过 `SkillRegistry.builder().limits(SkillLimits)` 为之后添加的提供器替换这组限额。`SkillLimits` 在构造时只检查各项为正数（`maxFilesPerSkill` 允许为 0），否则抛出 `IllegalArgumentException`；放宽限额在代码层面可行，但技能包仍受下文校验上限的约束。这些限额按提供器分别计算。

### 创建与删除的命名规则

通过 `skill_create` 创建技能时，目录名、`slug` 与文件头的 `name` 必须完全一致。`slug` 只能包含小写字母、数字和连字符，例如 `release-notes`，最长 64 个字符。技能只能在工作区或用户级目录中创建。

### 来源与优先级

| 来源 | 枚举值 | 配置方式 | 可写性 |
|------|--------|---------|--------|
| 工作区 | `SkillSource.WORKSPACE` | `workspace-dir`，或 `.directory(path, WORKSPACE)` | 可创建、上传、删除 |
| 用户级 | `SkillSource.USER` | `user-dir`，或 `.directory(path, USER)` | 可创建、上传、删除 |
| 兼容目录 | `SkillSource.COMPAT` | `compat-dir`，或 `.directory(path, COMPAT)` | 只读 |
| 随应用打包 | `SkillSource.BUNDLED` | `bundled-resources`，或 `.bundled(classLoader, resources)` | 只读 |
| 平台 | `SkillSource.PLATFORM` | `platform-enabled=true`，或 `.platform(skillClient)` | 通过平台客户端管理 |

发现顺序为工作区、用户级、兼容目录、随应用打包、平台。规范化后的 `slug` 相同的技能只保留最先发现的那个，因此高优先级来源会覆盖低优先级来源。`slug` 的比较不区分大小写，并忽略首尾空白。标识不同的技能会合并供应。

`bundled-resources` 中的每一项是类路径中一个具体的 `SKILL.md` 资源路径，不是目录。以 `/` 开头或包含 `..` 的资源路径会被忽略。

Spring Boot 启动器的工作区技能目录默认是 `<sandbox-root>/.snz1dp/skills`，配置化数字人默认是 `<workspace>/.snz1dp/skills`。用户级目录与兼容目录只有显式配置才会扫描。

### 全文与摘要

每个技能在首帧中以全文或摘要的形式出现。

- 命中默认全文技能或本轮显式选择技能的技能，供应正文全文。
- 随应用打包的技能始终供应全文。
- 其余可见技能只供应摘要。没有摘要时取正文第一个段落生成，最多 120 个字符，仍为空时回退为描述。

摘要生成时会跳过标题、代码块和分隔线，取第一个非空段落。因此把技能的核心目的写在正文第一段，可以让摘要更有信息量。

如果请求中已经显式设置了 `client_skill_packages`，SDK 不再自动供应，但仍会对技能包执行校验。

### 供应策略

`SkillSupplyPolicy` 由三个布尔值组成：是否开启本地供应、是否开启平台供应、是否容忍平台发现失败。

| 策略 | 本地供应 | 平台供应 | 平台发现失败时 |
|------|---------|---------|--------------|
| `SkillSupplyPolicy.defaults()` | 开启 | 开启 | 容忍，保留其他来源 |
| `SkillSupplyPolicy.localOnly()` | 开启 | 关闭 | 不适用 |
| `SkillSupplyPolicy.disabled()` | 关闭 | 关闭 | 不适用 |
| `new SkillSupplyPolicy(true, true, false)` | 开启 | 开启 | 抛出 `IllegalStateException` |

不能在关闭本地供应的同时单独开启平台供应，构造时会抛出 `IllegalArgumentException`。

容忍平台失败时，平台发现失败不影响其他来源，诊断信息中记为 `platform: discovery unavailable`。不容忍时抛出 `IllegalStateException`，错误为 `Unable to discover platform skills`。诊断信息保存在供应结果 `SkillSupplySnapshot.diagnostics()` 中，SDK 不会把它写入日志。

平台技能的全文加载失败时，首帧供应回退为摘要。`skill_fetch` 必须取得正文，因此返回失败。

### 技能工具

| 工具 | 参数 | 职责 | 权限判定 |
|------|------|------|---------|
| `skill_list` | 无 | 列出当前会话可见的技能、来源、摘要与缺失的环境变量名 | 只读 |
| `skill_fetch` | `name`，可选 `file` | 获取可见技能的正文，或读取文件头 `files` 中已声明的附件 | 只读 |
| `skill_create` | `slug`、`content`，可选 `scope` | 在工作区或用户级目录创建本地技能，`scope` 取值为 `workspace` 或 `user`，缺省为 `workspace` | 写操作 |
| `skill_upload` | `name` | 校验并打包可写的本地技能，上传到平台 | 写操作 |
| `skill_delete` | `name` | 删除可写的本地技能，或按平台技能 ID 删除平台技能 | 写操作 |

兼容目录与随应用打包的技能不能修改或上传。五个工具都经过统一的权限钩子、工具执行钩子、并发与取消链。默认的 `READONLY` 档位会拒绝三个写工具。

### 上传到平台

`SkillManager.upload(SkillDefinition)` 把技能打包为 ZIP 并调用 `SkillClient.uploadArchive`。接口是 `POST /api/v1/agents/skills/upload`，以多部分表单提交，字段如下。

| 字段 | 内容 |
|------|------|
| `name` | 技能的 `slug` |
| `display_name` | 技能的 `name` |
| `package_file` | ZIP 文件，文件名为 `<slug>.zip`，类型为 `application/zip` |

ZIP 中只包含 `SKILL.md` 和文件头 `files` 中声明的文件，每个条目以 `<slug>/` 为前缀。压缩包最多 64 个条目，单个条目最大 1,000,000 字节，合计最大 4,000,000 字节。未声明的文件不会被上传。

平台侧的其余接口也在 `SkillClient` 中。

| 方法 | 接口 | 用途 |
|------|------|------|
| `list(context)` | `GET /api/v1/agents/skills` | 发现平台技能 |
| `getContent(skillId, context)` | `GET /api/v1/agents/skills/{id}` | 获取技能正文 |
| `upload(skill)` | `POST /api/v1/agents/skills/upload` | 以 JSON 形式上传 |
| `uploadArchive(...)` | `POST /api/v1/agents/skills/upload` | 以 ZIP 形式上传 |
| `delete(skillId)` | `DELETE /api/v1/agents/skills/{id}` | 删除平台技能 |
| `reportInstallation(installation)` | `POST /api/v1/agents/skills/installations` | 上报安装记录 |
| `installations(filters)` | `GET /api/v1/agents/skills/installations` | 查询安装记录 |
| `uninstall(recordId)` | `POST /api/v1/agents/skills/installations/{id}/uninstall` | 卸载 |

### 在 Spring Boot 中启用

```yaml
taiyiflow:
  skills:
    enabled: true                                   # 开启本地技能供应，并注册技能工具
    platform-enabled: false                         # 是否从平台发现技能
    workspace-dir: /var/lib/taiyiflow/skills        # 工作区技能目录
    user-dir: /var/lib/taiyiflow/user-skills        # 用户级技能目录，不配置则不扫描
    default-names: [team-guide]                     # 默认供应全文的技能
    bundled-resources: [skills/team-guide/SKILL.md] # 随应用打包的技能
    tolerate-platform-failure: true                 # 平台发现失败时保留其他来源
```

配置化数字人使用 `tools.skills` 下的同名键，另有 `sync-mode`。运行时当前只接受 `DISABLED`，填其他值会在启动时失败，运行时不会自动安装远端技能。完整配置树见 [deployment.md](deployment.md)。

## 机制与深度

### 一次供应的过程

供应发生在每轮新执行准备首帧的时候。

```mermaid
sequenceDiagram
    participant S as AgentSession
    participant Sup as SkillSupplier
    participant Reg as SkillRegistry
    participant L as 本地来源
    participant P as 平台来源
    participant T as 平台接口

    S->>Sup: supply(query, selection)
    Sup->>Reg: discover(...)
    Reg->>L: 按优先级扫描目录与类路径
    L-->>Reg: 技能定义，含正文
    Reg->>P: discover(query)
    P->>T: GET /agents/skills
    T-->>P: 技能列表
    P-->>Reg: 技能定义，正文为空
    Reg-->>Sup: 去重后的技能与诊断信息
    Sup->>Sup: 过滤不可见的技能
    loop 每个需要全文的平台技能
        Sup->>P: load(skill)
        P->>P: 查缓存，未命中时请求正文
        P-->>Sup: 技能正文
    end
    Sup-->>S: 技能包、请求的技能名、诊断信息
    S->>S: 写入首帧并校验技能包
```

过程分为四步。

1. **发现。** `SkillRegistry` 按优先级逐个调用提供器的 `discover`。某个提供器抛出异常时，平台来源按容忍策略处理，其他来源记一条诊断后继续。
2. **去重。** 相同标识的技能只保留最先发现的那个。
3. **过滤。** 下面的条件任一成立时，技能不可见。
   - `enabled` 为 `false`。
   - 平台技能的风险等级为 `elevated`。
   - `metadata.request_type` 或 `request_types` 与本轮请求模式不一致。
   - 技能分类依赖当前没有的工具。
   - 请求限定了允许的技能范围，而该技能不在范围内。
4. **装配。** 决定每个技能供应全文还是摘要，把技能按来源分组为技能包。包名为 `taiyiflow-<来源>`，例如 `taiyiflow-workspace`。只有随应用打包的来源带有「内置」标记。

向平台发现技能时，SDK 固定发送 `allow_elevated_risk=false`。高风险的平台技能不会进入结果。

### 技能包的校验

首帧发送前，SDK 校验技能包。下面的情况会抛出异常，对话无法开始。

| 校验项 | 上限或要求 |
|--------|-----------|
| 技能包数量 | 最多 50 个 |
| 技能总数 | 最多 100 个 |
| 正文、摘要与描述的字符总数 | 最多 4,000,000 |
| 每个技能声明的文件数 | 最多 32 个 |
| 路径 | 技能目录、相对目录和文件路径必须是相对路径，最深 8 层 |
| 包结构 | 包名不能为空，至少包含一个技能，不携带本机根目录 |

校验失败时错误被包装为 `Unable to prepare first-frame tool definitions for flow <flow>`，原始原因在异常链中。

### 恢复时如何处理技能

首帧准备完成后，本轮使用的技能包与请求的技能名被保存为运行上下文中的快照。之后的附着、续跑、重试与重做都复用这份快照，不重新扫描目录，也不重新请求平台。这样设计有两个原因：恢复时技能目录可能已经变化，重新扫描会让同一轮执行前后使用不同的说明；平台暂时不可达时，恢复也不应因为技能而失败。

技能包只进入首帧协议和受控子任务的能力快照，不写入任务载荷、结果发件箱或长期结果库。

### 平台技能的缓存

平台技能分两步获取。发现阶段返回技能列表，列表中只有摘要。正文在需要全文时才请求。正文请求的结果会被缓存。

| 项目 | 取值 |
|------|------|
| 缓存位置 | `PlatformSkillProvider` 实例的内存，不持久化 |
| 缓存键 | 主体标识、Flow ID、会话 ID、技能 ID、技能版本 |
| 有效期 | 5 分钟 |
| 容量 | 64 项，超出时淘汰最早写入的项 |
| 并发加载 | 相同缓存键的并发请求只发送一次 |

缓存键的五项中任何一项变化都会得到一个新的缓存项，相当于自然失效。因此下面这些情况会导致重新请求正文。

- 距离写入超过 5 分钟。
- 平台技能的 `version` 字段发生变化。
- 换了会话或 Flow。
- 缓存项被淘汰，或进程重启。

技能列表本身不缓存，每次供应都会请求平台。

缓存键中的主体标识值得注意。SDK 默认用 `flowId + sessionId` 合成一个隔离键，并不是调用方在平台上的真实主体 ID。会话本身已经按账号隔离，因此不存在跨身份混用的风险。自定义 `SkillProvider` 时可以传入真实主体 ID，让它参与缓存键。

### 安全约束

技能正文属于不可信的提示内容。模型会阅读它，但它不会改变任何权限边界。

- 技能不会扩大工具清单、审批要求、沙盒范围、网络访问、环境变量或子任务权限。
- `requires_env` 只比对变量名是否存在，不读取变量值，也不把值发送给模型。
- 首帧只发送逻辑上的相对目录和技能内容，不发送本机绝对路径。
- 附件必须先在文件头 `files` 中声明，`skill_fetch` 才能读取。读取时还会核对真实路径仍在技能目录内，文件不是符号链接，大小不超过 1,000,000 字节。
- 文件头的 YAML 结构最多 1000 个节点、16 层嵌套，过深的结构直接拒绝，防止畸形输入消耗资源。
- `skill_create`、`skill_upload`、`skill_delete` 属于写操作，在默认权限档位下被拒绝，仍受权限钩子约束。
- 通过 `SkillManager.installArchive` 安装压缩包时，会拒绝符号链接与设备文件、重复条目、隐藏条目、不允许的扩展名，以及压缩比超过 200 倍的条目。压缩包必须恰好包含一个 `SKILL.md`。

## 边界与限制

- 技能供应默认关闭。启动器与配置化数字人需要显式开启，编程式使用需要调用 `skillSupplier(...)`。
- 技能只影响模型的判断，不提供执行能力。需要执行动作时必须配合工具。
- 高风险的平台技能始终不可见，当前没有放开它的配置入口。
- 平台技能的列表不缓存。技能数量多且平台响应慢时，每轮新执行都会多一次列表请求。
- 供应诊断不会写入日志。需要排查发现失败时，应通过 `SkillSupplier.supply(...)` 的返回值读取 `diagnostics()`。
- 本地目录的扫描限额按提供器分别计算。目录结构超出深度或条目上限时，超出部分的技能不会被发现，也不会报错。
- 配置化数字人不会自动安装远端技能，`sync-mode` 只接受 `DISABLED`。

## 常见问题排查

### 模型没有看到技能

按顺序检查以下原因。

- 技能供应没有开启。确认调用了 `skillSupplier(...)`，或配置中 `skills.enabled` 为 `true`。
- 技能文件名不是 `SKILL.md`。文件名比较不区分大小写，但必须同名。
- 技能目录位于隐藏目录、`node_modules` 或符号链接之下，这些位置会被跳过。
- 技能所在目录没有配置为来源。用户级目录与兼容目录必须显式配置才会扫描。
- 技能的 `slug` 与更高优先级来源的技能相同，被覆盖。

### 技能只有摘要，没有正文

只有三类技能供应全文：默认全文技能、本轮显式选择的技能、随应用打包的技能。其余技能只供应摘要。需要全文时，把技能名加入 `default-names` 或构建器的第二个参数，或在请求中设置 `requestedSkillNames`。

模型可以用 `skill_fetch` 按需获取其他技能的正文，前提是注册了技能工具。

### 技能被判定为不可见

下面的设置会让技能对模型不可见。

- `enabled: false`。
- `metadata.request_type` 与当前请求模式不一致。请求模式只认 `ask` 与 `plan`，其他值一律按 `agent` 处理。
- 分类为 `browser`、`chrome` 或 `whiteboard`，而当前工具清单中没有对应工具。
- 平台技能的风险等级为 `elevated`。

### 本地技能解析失败

SDK 不会为解析失败的技能输出日志，需要通过诊断信息确认。常见原因如下。

- 文件没有以 `---` 开头，或文件头不是 YAML 对象。
- 缺少 `name`，或 `name` 超过 200 个字符。
- 正文为空，或正文超过 200,000 个字符。
- `files` 中出现绝对路径、父目录跳转或隐藏目录。
- `prerequisites` 超过 32 项。

### 对话开始时报技能包校验失败

错误信息以 `Unable to prepare first-frame tool definitions for flow` 开头。

原因是技能包超出了校验上限，例如技能总数超过 100 个，或字符总量超过 4,000,000。减少同一轮供应的技能数量，或通过 `default-names` 控制全文技能的范围。

### 平台技能发现失败

开启平台供应后，平台不可达时的表现取决于策略。

- 容忍失败时，其他来源的技能照常供应，诊断信息中出现 `platform: discovery unavailable`。
- 不容忍时，对话开始前抛出 `IllegalStateException`，错误为 `Unable to discover platform skills`。

检查 `platform-enabled` 是否为 `true`、平台地址是否可达，以及 API Key 是否有权限访问技能接口。

### 技能的写操作被拒绝

`skill_create`、`skill_upload`、`skill_delete` 是写操作。默认的 `READONLY` 档位会拒绝它们，需要调整档位或添加 allow 规则，详见 [hooks.md](hooks.md)。此外，兼容目录与随应用打包的技能是只读的，对它们调用写操作会返回 `This skill source is read-only` 或 `Only mutable local skills can be uploaded`。

### 平台技能内容没有更新

平台技能的正文缓存 5 分钟。修改平台技能后，如果没有更新 `version` 字段，最长需要等待 5 分钟才会重新获取。更新 `version` 可以让新内容立即生效。

## 示例程序

可运行的完整示例是 `SkillSupplyExample`，它从一个本地目录发现技能、按名称取回正文，并发起一轮显式选择技能的对话。运行方式见 [examples.md](examples.md)。
