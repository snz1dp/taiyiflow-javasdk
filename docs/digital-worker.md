# 智能体数字人

`DigitalWorker`（模块 `taiyiflow-sdk-worker`）让一个 Java 进程成为长期在线的「数字员工」。它有身份（workerId、角色、能力清单），能被平台派活，能持续工作（暂停、恢复、取消、超时），能请示汇报（审批、进度与结果回报），也能自愈（断线重连、重启后对账、失败回报补传）。

本文按「概念 → 上手 → 参考 → 机制 → 边界 → 排查」组织。协同协议的帧格式见 [collaboration.md](collaboration.md)，会话级执行控制见 [execution-control.md](execution-control.md)，容器部署与完整配置键树见 [deployment.md](deployment.md)。

## 数字人是什么

### 与主动调用形态 `TaiyiAgent` 的区别

SDK 有两种使用形态，它们的驱动力方向相反：

| 对比项 | `TaiyiAgent`（主动调用） | `DigitalWorker`（数字人） |
|--------|-------------------------|---------------------------|
| 谁发起 | 你的代码调用 `session.chat(...)` | 平台通过协同 WebSocket 派发任务 |
| 生命周期 | 用完即走 | 常驻进程，随容器启停 |
| 身份 | 一个 `TaiyiAgent` 绑定一个 flow | 一个 worker 有 workerId、角色、能力，内部按 flow 缓存多个 `TaiyiAgent` |
| 可靠性 | 由调用方负责 | 内置 taskId 幂等、取消、重启对账、回报补传 |
| 恢复策略默认值 | `MANUAL` | `AUTO` |
| 适合场景 | 服务端集成、批处理、交互式应用 | 无人值守的后台数字员工、接收待办与定时任务 |

数字人内部仍然使用 `TaiyiAgent` 执行对话：每遇到一个新的 flow，就创建并缓存一个 `TaiyiAgent`，工具、技能、权限等能力都挂在它上面。因此 [agent-and-session.md](agent-and-session.md) 里关于会话与工具的说明对数字人同样适用。

### 内部组成

```mermaid
flowchart LR
    subgraph APP["你的应用"]
        SPI["Worker SPI 实现<br/>身份校验、任务处理、Hook 等"]
    end

    subgraph DW["DigitalWorker 进程"]
        AUTH["WorkerAuth<br/>凭证与令牌刷新"]
        STORE["CredentialStore<br/>加密凭证存储"]
        CP["CollaborationPlugin<br/>协同 WebSocket"]
        RT["WorkerRuntime<br/>状态机与任务线程池"]
        TE["TaskExecutor<br/>幂等、取消、回报状态机"]
        RP["PlatformTaskReporter<br/>任务状态回报"]
        AH["AgentSessionTaskHandler<br/>会话任务处理器"]
        AG["TaiyiAgent<br/>每个 flow 一个"]
        APR["WorkerApprovalHook<br/>权限门与审批通道"]
        REC["TaskResultReconciler<br/>task_result 通知对账"]
    end

    subgraph PLATFORM["平台"]
        WS["协同 WS"]
        REST["REST API"]
    end

    SPI -. 实现 .-> DW
    STORE --- AUTH
    AUTH --- CP
    AUTH --- RP
    CP -- "task.dispatch / task.cancel / resume 通知" --> RT
    RT --> TE
    TE --> AH
    AH --> AG
    AG --> APR
    TE --> RP
    CP -- "notification.deliver" --> REC
    CP <--> WS
    RP <--> REST
    AG <--> REST
```

各部分的职责：

| 组成 | 类 | 职责 |
|------|----|------|
| 门面与构建器 | `DigitalWorker` / `DigitalWorker.Builder` | 校验配置、装配组件、提供 `start/pause/resume/drain/stop` 等生命周期方法 |
| 身份认证 | `WorkerAuth` | 持有凭证、换取并刷新会话令牌、提供 401 重试 |
| 协同连接 | `CollaborationPlugin` | 维持协同 WebSocket、去重派发、自动 ack、断线重连、重连后补拉任务与通知 |
| 运行时 | `WorkerRuntime` | 维护 `ONLINE/BUSY/PAUSED/OFFLINE` 状态与任务线程池 |
| 任务执行器 | `TaskExecutor` | taskId 幂等登记、取消、暂停、回报状态机、重启对账 |
| 会话任务处理器 | `AgentSessionTaskHandler` | 把平台任务转成会话对话并等待终态，含断线恢复与检查点续跑 |
| 回报器 | `TaskReporter` / `PlatformTaskReporter` | 向平台回报 running、success、failed、cancelled、timeout |
| 审批 | `WorkerApprovalHook` | 权限门判定与审批通道串联 |
| 通知对账 | `TaskResultReconciler` | 收到 `task_result` 通知后只读核对本地状态 |
| 观察钩子 | `WorkerHook` | 就绪、任务开始与结束、冻结等待、通知、错误等事件回调 |

### 一个任务从派发到终态的时序

下图是 `remote_task`、`todo` 与对话型定时任务的典型路径，对应 `TaskExecutor.executePrepared` 与 `AgentSessionTaskHandler.execute` 的实际流程。

```mermaid
sequenceDiagram
    autonumber
    participant P as 平台
    participant C as CollaborationPlugin
    participant D as DigitalWorker
    participant E as TaskExecutor
    participant H as AgentSessionTaskHandler
    participant S as AgentSession

    P->>C: task.dispatch（WS）
    C->>C: 按 taskId 与 version 去重
    C->>D: onTaskDispatch(task)
    D->>E: prepare(task)：幂等登记，回放待定取消
    E-->>D: 已接受
    D->>D: 提交到任务线程池
    C-->>P: task.ack（WS，接受后自动发送）
    D->>E: executePrepared
    E->>P: REST 回报 running
    alt running 回报失败
        E-->>D: REPORT_UNKNOWN，不执行任务
    end
    E->>H: execute(task, progress)
    H->>S: chat(...)，并注册 TaskControl
    loop 每 200ms 轮询
        H->>S: 读取会话状态
    end
    H-->>E: 结果对象或异常
    alt 正常结束
        E->>P: REST 回报 success
    else 执行异常
        E->>P: REST 回报 failed
    else 取消
        E->>P: REST feedback cancelled，不可用时走 WS task.status
    end
    alt 终态回报失败
        E-->>D: REPORT_UNKNOWN，待连接就绪后补传
    end
    D->>D: WorkerHook.onTaskFinish
```

两个设计要点：

- **先回报 running 再执行**。平台没有记录到 running 之前，worker 不产生任何副作用。这样即使 running 回报丢失，也不会出现「平台以为没执行、实际已经执行」的悬空状态。
- **断线不是任务终态**。会话进入 `DISCONNECTED` 时处理器只等待恢复，不抛异常，任务不会被误报为 failed。详见[断线时任务为何不算失败](#断线时任务为何不算失败)。

## 快速上手

```java
DigitalWorker worker = DigitalWorker.builder()
    .baseUrl(baseUrl)                                       // 平台地址
    .auth(WorkerAuth.apiKey(apiKey))                        // 后台凭证
    .identity(WorkerIdentity.of("worker-1", "后端数字员工"))  // 预置身份；或改用 workerRegistrar(...)
    .workspace(Path.of("/var/lib/taiyiflow/worker"))        // 工作区，只放临时文件
    .stateDir(Path.of("/var/lib/taiyiflow/runtime-state"))  // 回报补传发件箱（Outbox）目录，重启后可补传
    .identityValidator(thirdPartyIdentityValidator)         // 必填：第三方身份校验
    .approvalHandler(platformApprovalHandler)               // PLATFORM 审批通道的适配器
    .build();
worker.start();
worker.await();   // 阻塞直到 stop()；SIGTERM 时在关闭钩子里调用 stop()
```

未配置 `.onTask(...)` 时，`remote_task`、`dialogue_subtask`、`todo` 与定时任务默认交给会话任务处理器：同一 flow 加同一 session 串行执行，结果中的 `session_id`、`run_id` 和文本通过平台任务接口回报。自定义 `.onTask(...)` 对所有任务类型优先，配置后默认会话路由不再生效。

`start()` 的执行顺序：

1. 解析协同握手自报的 client-type，人类账号形态不允许自报 assistant 或 agentbot，否则立即失败。
2. 认证。`persistentToken` 形态在此完成首次换取会话令牌。
3. 没有预置身份时，调用 `WorkerRegistrar` 注册，再交给 `WorkerIdentityValidator` 校验。校验抛异常即启动失败。
4. `PRIMARY_CLI` 角色在工作区的 `instance_id` 文件加载或创建实例标识。
5. 读取 `/config`，用于定时任务配额、服务端默认 flow 和授权状态。读取失败只告警，不阻塞启动。
6. 建立协同连接，并在 `connectTimeout` 内等待 `connection.ready`。
7. 就绪后先补传发件箱与未知回报，再触发重连恢复轮、恢复接单，并补拉离线期间的通知。
8. 调用 `WorkerHook.onReady`。

任何一步失败都会停止协同插件、置为 `OFFLINE`，触发 `onError("start", ...)` 后抛出异常。

## 身份与认证

### 身份由第三方系统登记

workerId、角色和能力必须由你的身份系统登记，并与认证主体绑定。平台不承担 workerId 登记，SDK 也不会自动注册。启动时 SDK 只做一件事：把身份交给你实现的校验器。

```java
@FunctionalInterface
public interface WorkerIdentityValidator {
    void validate(WorkerIdentity identity, WorkerRole role, Set<Ability> abilities) throws Exception;
}

@FunctionalInterface
public interface WorkerRegistrar {
    WorkerRegistrationResult register(WorkerRegistrationRequest request) throws Exception;
}
```

- `WorkerIdentity.of(workerId, displayName)` 表示预置身份；`WorkerRegistrationRequest(displayName, role, abilities)` 是注册请求。
- `identity(...)` 与 `workerRegistrar(...)` 二选一。走注册路径时 `displayName` 必填，注册器返回 null 视为启动失败。
- 角色取值：`COLLABORATION_WORKER`（默认，接收平台派发）与 `PRIMARY_CLI`（持久化 instanceId，只参与在线状态，不接收调度任务）。
- 能力用 `Ability.shell()`、`Ability.files()`、`Ability.search()` 或 `Ability.of(name)` 声明，只声明已实现的能力。

### 凭证形态

`WorkerAuth` 有以下几种形态，分别对应不同使用场景：

| 形态 | 创建方式 | 适用场景 | 令牌性质 |
|------|----------|----------|----------|
| 后台 API Key | `WorkerAuth.apiKey(key)` | 服务账号接入，最常见 | 静态令牌，不刷新 |
| JWT | `WorkerAuth.jwt(token)` | 已有签发体系的 service account | 静态令牌，不刷新 |
| 私钥自签 | `WorkerAuth.rs256PrivateKey(token, privateKey)` | 智能体机器人部署到后台 | 用 RSA 私钥自签 5 分钟有效的 RS256 令牌，过期前或 401 后重签 |
| 用户持久令牌 | `WorkerAuth.persistentToken(token, deviceId, store)` | 以某个真人账号身份在线 | 用持久令牌换取会话令牌，可刷新 |
| 部署票据 | `WorkerAuth.ssoTicket(ticket, store, deviceId)` | 桌面端导出的部署配置 | 首次启动用一次性票据申请实例自己的持久令牌，之后同上 |

#### 静态令牌

API Key 与 JWT 直接作为 `Authorization: Bearer` 的值使用。它们不会过期轮换，收到 401 就只能更换配置并重启进程。

#### 私钥自签

`rs256PrivateKey` 形态由 worker 自己签发网关令牌，不需要向平台请求令牌。两个参数分别来自 `auth.token-secret` 与 `auth.private-key-secret` 指向的环境变量（或 `auth.secrets-file` 的 `token` 与 `private-key` 键）：

- 第一个参数是应用 token，只作为令牌的 `iss`，不直接发送。
- 第二个参数是 RSA 私钥，接受 PKCS#8 或 PKCS#1 的 PEM、带字面 `\n` 换行的 PEM，或 PKCS#8 的裸 base64 正文。私钥格式无法解析时抛出 `IllegalArgumentException`，消息为 `Invalid private key for rs256_private_key: expected an RSA private key in PEM form`，不包含私钥内容。
- 签出的令牌与网关签发的令牌声明相同（`iss` 为应用 token，`exp` 为 5 分钟后），与网关令牌等效。
- 令牌签一次后复用，剩余不足 60 秒时在使用前重签；收到 401 时重签一次并重试一次，仍然 401 则抛出异常。私钥内容不进入日志与异常消息。

#### 用户持久令牌

`persistentToken` 形态模拟一个用户的登录态。SDK 用持久令牌经平台单点登录接口换取短期会话令牌（accessToken）：

1. 请求 `/xeai/sso/salt`，取得 ticket 与盐值。
2. 用 `deviceId + 盐值` 做 SHA-256 签名，向 `/xeai/sso` 提交持久令牌、ticket 与签名。
3. 响应中的 `access_token` 即会话令牌。若响应同时携带新的 `persistent_token`，SDK 自动轮换并写回 `CredentialStore`。

首次换取发生在 `start()` 的认证阶段。持久令牌或 deviceId 缺失时抛出 `IllegalStateException`。HTTP 400、401、403、410 属于确定性拒绝，SDK 会清空凭据并抛出 `AuthenticationFailureException`；其他失败同样抛出 `AuthenticationFailureException`，但保留凭据以便下次重试。异常文案不包含任何令牌内容。

持久令牌为空时，SDK 会尝试从 `CredentialStore` 加载已保存的凭据，因此重启进程不必重新注入令牌。

#### 部署票据

`ssoTicket` 形态用于桌面端「导出部署配置」或「部署到后台」生成的实例：桌面端只交出一个一次性部署票据（放在 `auth.token-secret` 或 `auth.secrets-file` 的 `token` 里），不交出用户自己的持久令牌。

- 加密凭证存储里已有持久令牌时直接用它换牌，票据不再使用。
- 没有保存的凭证时，首次启动向 `/xeai/sso` 提交 `websso_token` 换取会话令牌，再带 `Authorization: Bearer <会话令牌>` 向 `/xeai/logged/persistent_token` 提交 `device_id`，申请这个实例**自己的**持久令牌并写入存储。持久令牌按（用户，设备标识）唯一，实例使用自己的设备标识，不会使桌面端的登录失效。
- `deviceId` 可传空：取顶层 `device-id`，仍为空则由 SDK 生成并随持久令牌保存。
- 票据自导出起 30 分钟内有效且只能用一次。被拒绝时抛出 `AuthenticationFailureException`，消息为 `部署票据无效或已过期，请在桌面端重新导出部署配置`，已保存的凭据不会被清除，须在桌面端重新导出部署配置。
- 保存下来的持久令牌被平台拒绝（例如连续 30 天未被使用而过期）时，SDK 清除 `credential-file`，消息为 `助理登录凭证已失效，请在桌面端重新导出部署配置`，同样须重新导出。

#### 换牌基址

单点登录接口 `/xeai/sso/salt` 与 `/xeai/sso` 挂在**身份服务 `/xeai`** 下，不在业务通道 `/taiyi/composer` 之下。`persistentToken` 形态下 `authBaseUrl(...)`（worker.yml `auth-base-url`，Spring Boot 配置 `taiyiflow.auth-base-url`）须写到 `/xeai`（如 `http://gateway/xeai`）：SDK 只在该地址后拼接 `/sso`、`/sso/salt`、`/logged/persistent_token`，`/xeai` 挂在任意上级目录下都可以写。不设置时使用业务 `baseUrl` 源站下的 `/xeai`。初次换牌与 401 刷新都走该基址。API Key 与 JWT 形态不换牌，忽略此项。

### 令牌刷新与 REST 调用规则

- 所有长期流式连接在每次建连时读取最新 accessToken，不缓存过期值。
- 401 触发的换牌按「认证代次」合并：同一代次内多个请求同时遇到 401，只执行一次换取，其余请求等待并复用结果。
- **REST 调用令牌口径**：所有 REST 接口都必须携带令牌。apiKey/jwt 形态携带的是静态令牌；persistentToken 形态携带的是用户会话令牌（accessToken），会话令牌失效（401）时**必须用持久化令牌重新换取会话令牌后重试一次**，不得把 401 当作接口不可用而降级到其他通道。
- worker 的全部 REST 调用统一经 `WorkerRestClient`，每个请求最多重试一次。协同插件自发的恢复回执经 `CollaborationPlugin.restPoster` 接入同一通道；`PlatformTaskReporter` 经 `WorkerAuth.executeWithRetry` 执行。
- 换牌后仍然 401 则抛出异常，交给既有的失败补偿链路处理，例如任务进入 `REPORT_UNKNOWN` 等待补传。
- `rs256PrivateKey` 形态在令牌剩余不足 60 秒或收到 401 时重签一次并重试，重试后仍 401 则抛出异常。
- API Key 与 JWT 形态不支持刷新，401 直接抛出。

### 网关登录页形态识别

融合网关对未认证请求按 `Accept` 头协商：`application/json` 返回 401 JSON；HTML 或 `*/*` 返回 200 加登录页，没有 302 和 Location。SDK 的所有 REST 请求固定携带 `Accept: application/json`，主链路因此落在 401 分支。在此之外还有两道防御，它们都把异常响应转成 401 语义的错误：

- **2xx 但正文不是 JSON**：按正文内容判定而不是按 `Content-Type`，覆盖 HTML、text/plain 和无类型的情况；空正文的 2xx（如 204）放行。
- **3xx 重定向且目标指向登录面**：只看 Location 的路径是否命中登录面，覆盖 301、302、303、307、308；304 以及 API 面内的重定向（如后端的斜杠规范化 307）保持原状态码。无 Location 或畸形 Location 也保持原状态码。

登录面路径内置默认只有 `/login`。生产网关若把登录页放在别处（如 `/sso/auth`、`/portal/signin`），必须用 `login-path-patterns` 声明，否则该跳转会以原始 3xx 逃逸，而换牌只认 401，`persistentToken` 形态的 worker 将一直无法换牌。声明片段**替换**默认值而非叠加；未配置或配成空列表则保持内置默认。匹配对象是解析后的 pathname，大小写不敏感，子串匹配。SDK 不跟随重定向，正是靠拿到原始 3xx 才能做出判定。错误文案不回显页面内容、Location 与令牌。

### 加密凭证存储

持久令牌是长期有效的用户凭据，泄露等同于账号被盗，因此它不能进入普通工作区、日志或配置文件明文。`persistentToken` 形态必须提供 `CredentialStore`，SDK 自带文件实现：

```java
new EncryptedFileCredentialStore(credentialFile, keyFile);
new EncryptedFileCredentialStore(credentialFile, keyFile, workspace); // 强制两个文件位于 workspace 之外
```

实现要点：AES-256-GCM 加密，12 字节随机 nonce，128 位认证标签；密钥文件不存在时用 `SecureRandom` 生成 32 字节密钥；写入采用临时文件加原子移动；POSIX 文件系统上权限设为 0600。`clear()` 只删除凭据文件，保留密钥。工作区只保存 instance_id、最小运行标识和临时文件，**不保存权威业务结果、工具结果或长期任务历史**。`state-dir` 同样与工作区、凭证目录分离，只保存有界的瞬态补传发件箱。

## 协同主体身份

### 三类协同主体

平台用「主体（principal）」模型描述一条协同连接的身份。worker 的连接与会话都归属于某个主体：

| 主体 kind | 名称 | 归属 | 要点 |
|-----------|------|------|------|
| `desktop` | 桌面终端主体 | 人类账号 | 按 client_type 区分终端；`persistentToken` 形态的默认归属 |
| `assistant` | 后台数字助理 | owner 本人账号 | 每人一个；汇报对象自动回填为 owner 的 desktop 默认主体；出站按目标 `allow_from`/`deny_from` 名单准入，黑名单优先，名单不可达按拒绝；跨账号投递恒需目标一侧的人审批（`send_todo` 跨账号会挂起本次调用，审批通过后服务端按暂存参数派发并重新校验；notice 名单放行后仍可能返回 403 审批挂起）；凭证由 owner 本人自助签发 |
| `agentbot` | 智能体机器人 | 服务账号 | 按 flow 区分；分「代表人形态」（served_user_id 非空，汇报对象为被服务人）与「独立服务形态」（配部门，汇报对象回落为派活人的 report_to，默认拒绝一切外来联系，需管理员显式配置名单）；凭证仅管理侧可签发 |

主体由平台登记与治理，SDK 不创建也不改写主体。worker 只能通过持有某个主体的接入凭证，以该主体身份上线。

### tyac- 接入凭证叠加

要以 assistant 或 agentbot 身份上线，需要在网关凭证之上叠加该主体的接入凭证。tyac- 凭证不是第四种认证形态，而是叠加在基础凭证之上的静态主体凭证：

```java
WorkerAuth.apiKey(apiKey).withPrincipalCredential(principalCredential); // 必须以 tyac- 开头，否则抛 IllegalArgumentException
WorkerAuth.jwt(jwt).withPrincipalCredential(principalCredential);
```

- **传输**：网关凭证仍放在 `Authorization: Bearer`；tyac- 凭证放在独立请求头 `X-Taiyi-Principal-Credential`，由网关透传、后端优先消费。它绝不进 URL query。
- **底层语义不变**：基础凭证的认证、刷新与 401 换牌行为与未叠加时完全一致。
- **主体由凭证裁决**：后端以凭证决定主体，忽略自报值。SDK 自报的 client-type 只表达语义。
- **注入方式**：凭证只能经环境变量或加密密钥存储注入，**不得写入 worker.yml 明文**。配置化入口用 `auth.principal-credential-secret` 指定环境变量名。
- **凭证失效**：收到 `connection.kicked` 且 reason 含「凭证」时，SDK 触发 `onError("credential", ...)` 并进入 `OFFLINE`，不自动重连。凭证重置属于管理操作，换发新凭证后需重启 worker。

### 哪种操作用哪种凭证

| 操作 | API Key / JWT | persistentToken | 叠加 tyac- |
|------|---------------|-----------------|------------|
| 建立协同连接、接收并执行任务 | 可以，默认主体 `agentbot` | 可以，固定为人类 `desktop` 形态 | 可以，默认主体 `assistant`，可改为 `agentbot` |
| 以 assistant 或 agentbot 自报主体 | 可以 | 不可以，`start()` 抛 `IllegalArgumentException` | 可以 |
| 派发待办、读写通知策略、发送主体通知 | 可以 | 可以 | 不可以，本地直接抛出异常 |
| 发起对话时的会话归属 | 默认注入就绪确认的主体 id | 不注入，保持平台人类默认主体语义 | 默认注入就绪确认的主体 id |

tyac- 凭证只能用于「执行」：后端只对它开放执行所需的 REST 白名单，例如任务记录查询、挂起工具调用查询与结果回填。`/agents/client/principals/*` 不在白名单内，所以叠加形态调用 `principals()`、`dispatchTodo()`、`sendNotice()` 会在本地抛出带指引的异常，不发出任何 HTTP 请求。这是设计原则而非临时限制：授权类动作由账号凭证发起，主体凭证只负责执行。跨账号审批在任何凭证形态下都生效。

### client-type 与会话归属

协同握手的 `client-type` 与对话首帧的 `client_type` 是两个维度。握手 client-type 默认按认证形态决定：tyac- 形态默认 `assistant`（可覆盖为 `agentbot`），apiKey/jwt 默认 `agentbot`（可覆盖为 `assistant`），未叠加 tyac- 的 persistentToken 固定为 `text`，覆盖为 assistant 或 agentbot 会在建连前抛出 `IllegalArgumentException`；叠加 tyac- 后按 `assistant` 握手。后端会拒绝人类账号自报 assistant 或 agentbot，本地提前失败可以避免一次注定失败的连接。

会话归属的主体 id 采用**请求时惰性读取**，因为 `connection.ready` 是异步到达的，启动时快照会让首条消息丢失归属。规则如下：

1. 显式配置的 `principalId(...)`（worker.yml `identity.principal-id`）优先。
2. 否则 tyac-、apiKey、jwt 形态注入 `connection.ready` 确认的主体 id。
3. persistentToken 人类形态不注入。

效果是：tyac- worker 发起的对话归属该 assistant 或 agentbot 主体，而不是网关凭证背后的人类默认主体。`worker.principalId()` 返回就绪确认的主体 id，就绪前为 null。

### todo 任务的接收与执行

持 assistant 或 agentbot 主体的 worker 可以接收并执行平台 `send_todo` 派发的待办任务，其 `task_kind` 为 `todo`。

- **能力声明**：`COLLABORATION_WORKER` 角色的握手能力串固定包含 `task.todo.v1` 与 `coordination.v1`。后端按前者决定是否派发与排队补投。desktop 主体的连接即使声明该能力也无副作用，因为 todo 的目标校验按主体 kind 而不是按能力进行。
- **执行链**：todo 与 `remote_task` 同构，命令包含 `prompt`、`request_mode`、`flow_id`，走同一个会话任务处理器。`request_mode` 显式透传到对话请求，取值为 ask、plan、agent 之一，非法值直接失败；缺失时回落到请求默认值。taskId 幂等、取消、暂停、断线恢复的语义与 `remote_task` 完全一致。
- **执行选项**：派单命令里的 `reasoning`、`thinking_effort`（`low`/`medium`/`high`）、`model`、`internet_search`、`knowledge_scopes`、`knowledge_docs` 原样应用到本次对话请求，非法值被忽略，未下发的键沿用请求默认值。例外是 `model`：以 `custom:` 开头的自定义模型不设置，对话使用默认模型——自定义模型可能需要经派活人的桌面客户端转发请求，后台 worker 没有这条网络通道。SDK 作为发起方派发时（`dispatchTodo`）目前不能指定这些选项，需要时直接调用接口。
- **结果文本**：待办结果里的 `text` 是最后一条 AI 回复（去掉思考内容），前面轮次叙述工具调用的文本不包含在内；没有任何可见回复时回落为完整文本。定时任务的结果不受影响，`text` 仍是完整文本，`summary` 取最后一条回复。
- **跨 flow 守卫**：todo 的 `flow_id` 由平台按目标主体绑定的 flow 解析。worker 绑定了 flow（显式 `defaultFlowId` 或 `SERVER_DEFAULT` 的解析值）且与 payload 不一致时，拒绝执行并回报 failed，不会静默切换 flow。未绑定 flow 时以 payload 为准。
- **子会话标识**：平台为每条 todo 预生成 `child_session_id` 与 `child_run_id`。worker 在这两个标识下执行，服务端据此从本次运行反查派活人，作为工具挂起时的审批人。标识缺失时保持临时新建会话的旧行为。
- **终态通知**：`notify_on_terminal` 由服务端消费，由服务端向来源主体发送 `task_result` 通知。SDK 不自行发通知，只照常回报任务结果。`TaskDispatch.targetPrincipalId` 与 `notifyOnTerminal` 是可空的观察字段，仅供 Hook 观察。
- **调用者身份转发**：当来源主体是 agent 时，SDK 先执行两步只读探针：读取本任务的平台记录并核对来源字段一致，再读取任务列表证明该来源主体曾作为同一账号下的执行方。两步都成立才把来源主体写入对话首帧的 `actor_principal_id`，以保留「谁发起」的审计归属。探针失败、无证据或来源就是本 worker 的会话主体时不注入，执行不因探针而失败。跨账号恒不转发，这是后端的反冒充设计；审计可通过任务记录的 `source_principal_type` 与 `source_principal_id` 追溯。

## Worker SPI

数字人的扩展面分为必须实现与可选实现两类：

| 接口 | 是否必须 | 何时被调用 |
|------|----------|------------|
| `WorkerIdentityValidator` | 必须 | `start()` 时，注册或预置身份之后、建立连接之前；抛异常即启动失败 |
| `WorkerRegistrar` | 没有预置身份时必须 | `start()` 时，身份为空则先调用它注册 |
| `WorkerTaskHandler` | 可选 | 每个被接受的任务；不配置时使用内置会话路由 |
| `TaskProgress` | 由 SDK 提供 | 处理器用它回报运行中进度 |
| `TaskReporter` | 可选 | 执行前回报 running，结束时回报终态；不配置时使用 `PlatformTaskReporter` |
| `ApprovalAudit`（经 `approvalAudit(...)`） | `LOCAL_CALLBACK` 通道必须 | 本地审批决策产生后，写入平台审计；审计完成后决策才返回工具链 |
| `approvalHandler`（类型为 `PermissionHook`） | 权限判定为 ASK 时必须 | 权限门给出 ASK 时调用，必须返回 ALLOW 或 DENY |
| `SubtaskMcpResolver` | 可选 | 收到 `dialogue_subtask` 时，按名称解析当前身份可用的 MCP 配置 |
| `WorkerHook` | 可选，可多次追加 | 就绪、任务开始与结束、冻结等待、通知投递、错误、停止 |

接口定义：

```java
@FunctionalInterface
public interface WorkerTaskHandler {
    // 返回值作为 result_payload 回报平台，可能被原样转发给请求方，只应包含用户可见的业务输出
    Object execute(CollaborationPlugin.TaskDispatch task, TaskProgress progress) throws Exception;
}

@FunctionalInterface
public interface TaskProgress {
    void report(JsonNode progress) throws Exception;
}

public interface TaskReporter {
    default void acknowledged(CollaborationPlugin.TaskDispatch task) throws Exception { ... } // 默认转 running
    void running(CollaborationPlugin.TaskDispatch task, JsonNode progress) throws Exception;
    void success(CollaborationPlugin.TaskDispatch task, Object result) throws Exception;
    void failure(CollaborationPlugin.TaskDispatch task, String error) throws Exception;
    default void cancelled(CollaborationPlugin.TaskDispatch task, String cancelRequestId) throws Exception { ... } // 默认不支持
    default void timeout(CollaborationPlugin.TaskDispatch task, String error, long durationMs) throws Exception { ... } // 默认不支持
}
```

`cancelled` 与 `timeout` 的默认实现抛出 `UnsupportedOperationException`。自定义 `TaskReporter` 时若要支持取消与定时任务超时，必须覆盖它们。

### 最小实现示例

```java
public final class RegistryIdentityValidator implements WorkerIdentityValidator {
    private final WorkerRegistry registry; // 你自己的身份系统客户端

    public RegistryIdentityValidator(WorkerRegistry registry) {
        this.registry = registry;
    }

    @Override
    public void validate(WorkerIdentity identity, WorkerRole role, Set<Ability> abilities) throws Exception {
        // workerId 必须已在第三方系统登记，且声明的角色与能力不超过登记值
        RegisteredWorker registered = registry.find(identity.workerId());
        if (registered == null) {
            throw new SecurityException("workerId is not registered: " + identity.workerId());
        }
        if (!registered.role().equals(role.name())) {
            throw new SecurityException("worker role does not match registration");
        }
        for (Ability ability : abilities) {           // ability.name() 即能力名
            if (!registered.abilities().contains(ability.name())) {
                throw new SecurityException("ability is not registered: " + ability.name());
            }
        }
    }
}
```

配合一个自定义任务处理器：

```java
DigitalWorker worker = DigitalWorker.builder()
    // ...必填配置
    .identityValidator(new RegistryIdentityValidator(registry))
    .onTask((task, progress) -> {
        progress.report(JsonNodeFactory.instance.objectNode().put("stage", "started")); // 运行中进度
        String answer = businessService.handle(task.inputValue);                        // task 中已解析好的输入
        return Map.of("text", answer);   // 作为 result_payload 回报；不要放入推理内容或凭据
    })
    .onWorker(new WorkerHook() {
        @Override
        public void onTaskFinish(CollaborationPlugin.TaskDispatch task, TaskExecutionState state) {
            metrics.count(state.name());  // 只读观察，异常会被隔离
        }
    })
    .build();
```

自定义处理器如果自行累积了原始流式片段，返回前必须剥离 `<think>...</think>` 推理块。内置的会话任务处理器已经做了这件事，自定义处理器需自行负责。

## 配置参考

### 构建器（Builder）

#### 必填项

| 方法 | 说明 |
|------|------|
| `baseUrl(String)` | 平台地址 |
| `auth(WorkerAuth)` | 认证，见[身份与认证](#身份与认证) |
| `workspace(Path)` | 工作区目录 |
| `identityValidator(WorkerIdentityValidator)` | 第三方身份校验，硬性要求；SDK 从不自行登记 workerId |
| `identity(WorkerIdentity)` 或 `workerRegistrar(WorkerRegistrar)` | 二选一：预置身份，或经注册器注册，此时 `displayName` 必填 |

#### 可选项与默认值

| 方法 | 默认值 | 说明 |
|------|--------|------|
| `displayName(String)` | 无 | 注册路径必填 |
| `role(WorkerRole)` | `COLLABORATION_WORKER` | 另有 `PRIMARY_CLI`，持久化 instanceId |
| `abilities(Ability...)` | 空集 | 只声明已实现的能力 |
| `serviceBaseUrl(String)` | 自动推导 | 服务通道地址，供外部工具结果回填使用；缺省把 baseUrl 尾段的 `/taiyi/composer` 换成 `/taiyi/backend` |
| `authBaseUrl(String)` | `<baseUrl 源站>/xeai` | 单点登录换牌基址，须写到身份服务的 `/xeai`；静态令牌形态忽略 |
| `loginPathPatterns(List<String>)` | `/login` | 网关登录面路径片段，声明即替换默认值 |
| `stateDir(Path)` | null，使用内存发件箱 | 非 null 时使用 `FileReportOutbox`，重启后可补传；同时保存会话与来源身份的对应关系（`session-owners.json`），见[工作区指令与会话目录](#工作区指令与会话目录) |
| `outboxLimits(ReportOutbox.Limits)` | 1000 条 / 1MiB / 16MiB / 32 次 | 发件箱容量，见 [execution-control.md](execution-control.md) |
| `concurrency(int)` | 3 | 任务并发，同时作为工具运行时的全局与会话并发；排队容量 128 |
| `recoveryPolicy(RecoveryPolicy)` | `AUTO` | 注意与 `TaiyiAgent` 默认的 `MANUAL` 不同 |
| `permissionPolicy(PermissionPolicy)` | `CONFIRM` | 三档 `AUTO/CONFIRM/READONLY`；`CONFIRM` 下写操作进入审批 |
| `permissionSettings(PermissionSettings)` | 按 policy 构造 | 细粒度权限，优先于 `permissionPolicy`，见 [hooks.md](hooks.md) |
| `approvalChannel(ApprovalChannel)` | `PLATFORM` | 另有 `LOCAL_CALLBACK` |
| `approvalHandler(PermissionHook)` | null | 权限判定为 ASK 而没有处理器时，运行期失败关闭 |
| `approvalAudit(ApprovalAudit)` | null | `LOCAL_CALLBACK` 通道下运行期强制要求 |
| `onWorker(WorkerHook)` | 空 | 可多次追加 |
| `onTask(WorkerTaskHandler)` | 内置会话路由 | 自定义任务处理器 |
| `subtaskMcpResolver(SubtaskMcpResolver)` | 返回空配置 | 子任务 MCP 按名解析 |
| `taskReporter(TaskReporter)` | `PlatformTaskReporter` | 结果回报器 |
| `clientId(String)` / `deviceId(String)` | 随机 UUID / `auth.deviceId()` | 连接标识 |
| `deviceName(String)` | 主机名，截断到 64 字符 | 握手自报的设备名 |
| `connectTimeout(Duration)` | 15s | 等待 `connection.ready` 的上限 |
| `drainTimeout(Duration)` | 30s | 停机排空上限，超时则 `stop()` 抛异常 |
| `requestTimeout(Duration)` | 30s | REST 超时 |
| `streamIdleTimeout(Duration)` | 1200s | 对话流空闲检测，0 表示关闭检测 |
| `toolExecutionTimeout(Duration)` | 不设置 | 工具执行超时 |
| `enableBuiltinTools(List<String>)` | 关闭 | 注册 Shell、File、Search 工具；Shell 使用精确命令白名单 |
| `enableScheduleTools()` | 关闭 | 为每个 flow 注册平台定时工具 `schedule_list/create/update/delete/toggle/runs`；任务路由固定为 worker 自身的协同路由，不落到桌面默认路由；与 `enableBuiltinTools` 独立；`PRIMARY_CLI` 角色启用时在 `build()` 拒绝，因为后端不向 primary_cli 派发调度任务 |
| `enableRequestUserAction()` | 关闭 | 注册请用户本人操作的介入工具，见[介入申请](#介入申请) |
| `shellCommandTimeout(Duration)` | 插件默认 30s | 内置 shell 命令超时 |
| `subtaskMaxTasks(int)` | 16 | `run_subtask` 本地单批上限 |
| `subtaskMaxParallelism(int)` | 4 | 本地上限；服务端 `max_parallelism_subtask` 只能收紧，为 0 时不提供 `run_subtask` |
| `subtaskTimeout(Duration)` | 1h | 单个子任务完成超时 |
| `clientType(String)` | `device` | 对话首帧的 `client_type`，服务端按此合并内置技能 |
| `collaborationClientType(String)` | 按认证形态 | 协同握手自报的 client-type，见[client-type 与会话归属](#client-type-与会话归属) |
| `principalId(String)` | 按形态惰性取默认 | 显式会话归属主体 |
| `maxSessionConcurrency(Integer)` | 跟随服务端 | 会话并发配额，0 阻止新对话，见 [execution-control.md](execution-control.md) |
| `fallbackSessionConcurrency(int)` | -1，不限制 | `/config` 不可用时的会话并发兜底 |
| `defaultFlowId(String)` | null，缺失即失败 | 任务 payload 缺 `flow_id` 时的兜底 flow；`SERVER_DEFAULT` 在 `start()` 时从 `/config` 的 `default_flow_id` 解析；payload 显式 flow 始终优先 |
| `enableMediaUnderstanding()` | 关闭 | 注册文档、图片、音频和视频理解工具 |
| `skillSupplier(SkillSupplier, List<String>)` | 无 | 首帧技能供应与默认全文技能 |
| `skillManager(SkillManager)` | null | 与 supplier 同时配置后注册技能管理工具 |
| `requestDefaults(RequestDefaults)` | chat/chat、auto-loop 关、image AUTO | 首帧请求默认值，单次请求显式值优先 |
| `instructionDirectories(List<Path>)` | 空，关闭 | 只有显式目录才供应 `client_instructions`，不扫描用户目录；主工作区根目录的 `AGENTS.md` 始终最先读取，见[工作区指令与会话目录](#工作区指令与会话目录) |
| `agentCustomizer(Consumer<TaiyiAgent>)` | 空操作 | 装配可选模块；浏览器注册由配置化入口按启用状态注入 |

### worker.yml

除编程式构建器外，还可以用 YAML 配置加容器入口启动。完整键树见 [deployment.md](deployment.md)，下面按用途分组说明。

#### 必填

| 键 | 何时需要设置 |
|----|--------------|
| `base-url` | 始终。平台地址 |
| `workspace` | 始终。工作区目录，只放临时文件 |
| `auth.type` | 始终。`API_KEY`、`JWT`、`RS256_PRIVATE_KEY`、`PERSISTENT_TOKEN` 或 `SSO_TICKET` |
| `auth.token-secret` | 始终。存放令牌的环境变量名，不是令牌本身；改用 `auth.secrets-file` 提供两段凭证时省略 |
| `identity.worker-id` | 预置身份时必填；改用 `extensions.worker-registrar` 注册时可省略 |
| `identity.display-name` | 始终。展示名 |
| `extensions.identity-validator` | 始终。身份校验器的全限定类名；没有自有身份体系时可用内置的 `io.taiyiflow.sdk.worker.ConfiguredIdentityValidator`（配置了 `identity.worker-id` 时 workerId 必须与之一致，未配置则放行） |

#### 认证

| 键 | 何时需要设置 |
|----|--------------|
| `auth.type: PERSISTENT_TOKEN`、`SSO_TICKET` 下的 `auth.device-id`、`auth.credential-file`、`auth.key-file` | 以真人账号身份在线时。两个文件必须位于工作区之外；`SSO_TICKET` 的 `auth.device-id` 可省略 |
| `auth.principal-credential-secret` | 需要 assistant 或 agentbot 主体身份时。值为存放 tyac- 凭证的环境变量名 |
| `auth.private-key-secret` | `auth.type: RS256_PRIVATE_KEY` 时必填。值为存放 RSA 私钥的环境变量名，`auth.token-secret` 此时填写应用 token 的环境变量名 |
| `auth.secrets-file` | 凭证不便于经环境变量注入时。指向部署方提供的明文 JSON 文件，键为 `token`（必填）、`principal-credential`（可选）与 `private-key`（可选）；与 `auth.token-secret`、`auth.principal-credential-secret`、`auth.private-key-secret` 互斥。它不是 `auth.credential-file`——后者是 SDK 维护的加密凭证存储 |
| `auth-base-url` | 使用 `PERSISTENT_TOKEN`、`SSO_TICKET` 且 `/xeai` 不在 `base-url` 源站根路径下时，写到身份服务的 `/xeai` |
| `login-path-patterns` | 网关登录页路径不含 `/login` 时 |
| `identity.principal-id` | 需要显式固定会话归属主体时 |

#### 连接

| 键 | 默认值 | 何时需要设置 |
|----|--------|--------------|
| `service-base-url` | 自动推导 | 网关前缀特殊，无法从 `base-url` 推导时 |
| `execution.connect-timeout` | `PT15S` | 网络较慢导致就绪超时时 |
| `execution.request-timeout` | `PT30S` | REST 响应普遍较慢时 |
| `execution.stream-idle-timeout` | `PT1200S` | 长时间无输出的模型需要更长容忍时；0 关闭检测 |
| `execution.drain-timeout` | `PT30S` | 在途任务较多、停机需要更长排空时间时 |
| `client-id` / `device-id` | 随机 UUID / 认证形态提供 | 需要稳定的连接标识时 |
| `identity.device-name` | 主机名 | 需要自定义终端标签时 |
| `state-dir` | 未设置则用内存发件箱 | 需要重启后补传回报时 |
| `outbox.*` | 1000 / 1MiB / 16MiB / 32 | 回报积压较多时调整 |

#### 行为

| 键 | 默认值 | 何时需要设置 |
|----|--------|--------------|
| `identity.role` | `COLLABORATION_WORKER` | 只需在线状态、不接任务时改为 `PRIMARY_CLI` |
| `identity.abilities` | 空 | 按实际实现声明 |
| `recovery-policy` | `AUTO` | 需要人工介入恢复时改为 `MANUAL` |
| `permission-policy` | `CONFIRM` | 需要全自动或只读时调整 |
| `permission.rules` / `permission.write-confirmation` / `permission.categories` | 空 / confirm / 空 | 需要按工具、命令前缀或类别细化权限时 |
| `approval.channel` | `PLATFORM` | 需要本地异步审批时改为 `LOCAL_CALLBACK`，并同时配置 `extensions.approval-audit` |
| `execution.concurrency` | 3 | 任务吞吐需要调整时 |
| `execution.max-session-concurrency` | 跟随服务端 | 需要本地限制会话并发时 |
| `request.default-flow-id` | 无，缺失即失败 | 派发的任务可能不带 `flow_id` 时 |
| `request.*` 其余键 | chat/chat、auto-loop 关 | 需要统一首帧默认值时 |
| `tools.builtin-tools` / `tools.allowed-shell-commands` | 关闭 / 空 | 需要模型能执行命令或读写文件时 |
| `tools.schedule.enabled` | 关闭 | 需要模型自行管理定时任务时 |
| `tools.request-user-action.enabled` | 关闭 | 需要模型请用户本人完成登录或授权时 |
| `tools.media` | 关闭 | 需要媒体理解工具时 |
| `tools.skills.*` | 关闭 | 需要技能供应时，见 [skills.md](skills.md) |
| `tools.browser.*` | `DISABLED` | 需要浏览器工具时，见 [plugins.md](plugins.md) |
| `extensions.task-handler` / `task-reporter` / `approval-handler` / `hooks` | 无 | 需要替换默认实现或增加观察钩子时 |

`extensions.*` 中的类通过反射加载，必须有公开的无参构造器。

配置文件中未知的键会被拒绝，错误为 `Unknown configuration field: <键名>`。这样设计是为了防止把凭证直接写在配置里却被静默忽略；凭证只能通过 `*-secret` 间接引用环境变量，或经 `auth.secrets-file` 引用独立的凭证文件（文件内容不会回显到错误信息）。

### 配置化启动

```bash
./mvnw -pl taiyiflow-sdk-worker -am package
java -cp 'taiyiflow-sdk-worker/target/*-all.jar:build/adapters/*' \
  io.taiyiflow.sdk.worker.DigitalWorkerMain --config deploy/worker.yml
```

配置路径也可以通过 `TAIYIFLOW_WORKER_CONFIG` 环境变量或 `taiyiflow.worker.config` 系统属性指定，缺省读取当前目录的 `worker.yml`。`DigitalWorkerMain` 会注册关闭钩子，进程收到 SIGTERM 时自动调用 `stop()`。

Spring Boot 下使用 starter 的方式见 [spring-boot.md](spring-boot.md)。

### 实例方法

```java
worker.start();                        // 只能启动一次；stop() 之后不能再启动
worker.pause();                       // 暂停接活，在途任务置为 PAUSED
worker.resume();                      // 恢复接活
worker.drain(Duration.ofSeconds(30)); // 停止接新任务并等待在途任务完成，返回是否在超时内排空
worker.stop();                        // 幂等停机，排空超时则抛 IllegalStateException
worker.await();                       // 阻塞直到 stop()

WorkerState getState();               // ONLINE / BUSY / PAUSED / OFFLINE
int getActiveTaskCount();
TaskExecutionState getTaskState(task);
boolean isConnected();
String getInstanceId();               // 仅 PRIMARY_CLI 角色非 null
String principalId();                 // connection.ready 确认的协同主体 id，就绪前为 null
```

关于暂停与停机有三个容易忽略的行为：

- **显式暂停跨重连保持**。`pause()` 之后即使协同连接重连并重新就绪，也不会自动恢复接单，只有 `resume()` 能解除。
- **`drain()` 内部会置为暂停**。排空完成后需要显式 `resume()` 才会继续接活。
- **`stop()` 只在本地脱离在途执行，不取消平台任务**。处于冻结状态的运行保持在服务端，供重启后的实例收养。用户显式发起的取消仍走平台的 `task.cancel` 通道。

`TaskExecutionState` 的取值为 `QUEUED`、`RUNNING`、`PAUSED`、`SUCCESS`、`FAILED`、`CANCELLED`、`TIMEOUT`、`REPORT_UNKNOWN`。其中 `TIMEOUT` 表示定时任务超出客户端超时预算；`REPORT_UNKNOWN` 表示任务已结束但终态回报尚未确认。

## 任务执行与可靠性

### 执行状态与回报规则

`TaskExecutor` 为每个任务维护一条执行记录，并遵守以下规则：

- **先回报 running 再执行**。running 回报失败时任务进入 `REPORT_UNKNOWN`，不执行，也不会通过重跑来补救。
- **终态回报失败不丢**。success、failed、cancelled、timeout 回报失败时，任务进入 `REPORT_UNKNOWN` 并保留待回报的状态。连接就绪后 `flushUnknownReports()` 只补传回报，不重跑任务。
- **进度回报**。处理器通过 `TaskProgress.report` 回报的进度只更新平台的进度字段，不触发状态流转；任务被取消或不再处于 RUNNING 时进度被忽略。
- **primary 任务例外**。`taskType` 为 `primary` 的任务直接执行处理器，不经过 `TaskExecutor`，也不向平台回报。

回报通道：

- 普通任务经 REST 回报。插件在任务被接受后自动经协同 WS 发送 `task.ack`，平台状态由此从 `dispatched` 变为 `acknowledged`，随后 `TaskExecutor` 回报 running。
- 取消确认优先走 REST 的 feedback 接口 `POST /api/v1/agents/client/collaborations/{taskId}/feedback`，因为 REST 的状态更新接口不接受 cancelled；接口不可用时回落到协同 WS 的 `task.status`。两条通道都不可用时进入 `REPORT_UNKNOWN`。
- 定时任务经协同 WS 的 `task.*` 事件回报，未接入 WS 时回落 REST。

### taskId 幂等

执行记录按 `task:<taskId>` 登记，定时任务按 `schedule:<runRecordId>` 登记。协同插件在收到派发时先按 taskId 与 version 去重，`TaskExecutor` 登记时再按 version 判断：同版本或更低版本的重复下发不会执行第二次；更高版本的任务在旧记录已到终态时可以被接受。注册表容量为 1024，满时淘汰最早的终态记录。

这个两层去重的原因是平台会重投。离线期间未完成的任务、排队中的待办，都会在重连后重新下发，幂等保证它们只执行一次。

### 并发与取消

- **并发**：任务提交到固定大小的线程池，大小为 `concurrency`，排队容量 128。worker 处于暂停、排空中或离线时拒绝新任务，协同插件不回 ack，平台稍后会重新投递状态为 pending 的任务。
- **取消带版本**：取消请求携带 version 与 cancelRequestId。版本比当前任务旧的取消被拒绝；相同的 cancelRequestId 视为重复，直接返回。尚未启动的任务直接撤销；已启动的任务通过 `TaskControl` 取消会话。
- **取消先于派发到达**：取消会进入一个有界的待定取消登记表，任务被接受时立即应用。
- **三处竞态检查**：本地启动入口、running 回报成功后开流之前、执行成功后回报之前。这三处覆盖了登记与回报窗口内到达的取消，保证被取消的任务不会回报 success。
- **暂停与恢复**：`pause()` 对所有 RUNNING 任务调用会话暂停，`resume()` 对所有 PAUSED 任务恢复；被取消的任务不会被恢复。

取消契约的更多细节见 [execution-control.md](execution-control.md)。

### 重启后的对账与收养

每次收到 `connection.ready`（包括重连）时，协同插件会拉取最近的平台任务快照，`TaskExecutor.reconcile` 据此校正本地状态：

| 平台状态 | 本地处理 |
|----------|----------|
| `pending` 且未请求取消 | 不占用执行注册表，由随后的 `task.dispatch` 正常执行 |
| `dispatched`、`acknowledged`、`running` | 只对账，本地记为 `REPORT_UNKNOWN`，不重放 |
| `success`、`failed`、`offline`、`timeout`、`cancelled` | 作为终态校正本地状态，并清掉待回报的记录 |

`pending` 表示平台尚未把任务交给本终端，`tasks.recent` 回放的 `pending` 快照紧跟着就是同一个任务的 `task.dispatch`。若在这一步就登记执行记录，`prepare` 会把随后的派单判成重复的非终态记录而丢弃，`delivery_policy=queue_until_online` 排队补投的任务就永远停在平台 `pending` 上。因此 `pending` 快照只做对账、不占位。

旧版本的快照不会覆盖本地更新的版本。

对于平台侧仍为 `running` 的会话任务，重启后的实例有两种收养方式：

- **冻结中的任务**：只读查询 `GET /run/tool-calls/waiting`，如果命中本会话，就被动采纳为一个等待中的会话。采纳时不开流、不重放挂起声明或回填，也不回报任务状态。之后平台的恢复通知会在这个实例上唤醒它。
- **活跃的任务**：由重连恢复轮探测检查点并续跑，见下一小节。

被收养的会话到达终态后，由当前实例回报结果，`task.finish` 是幂等的，任务不会被重新执行。收养的会话被取消时只在本地脱离，不重复取消平台任务。

### 状态未知时不重放副作用

平台的执行快照只用于校正状态。对于 `dispatched`、`acknowledged`、`running` 这些非终态，SDK 无法判断上一个进程实例是否已经产生过副作用，因此不会重新执行。这类任务保持 `REPORT_UNKNOWN`，由平台侧的运行与检查点来推进，或等待人工处理。本地回填工具结果必须经 `TaiyiAgent.suspendedToolCalls()` 或 `externalToolResults()` 客户端，以在平台留下审计记录；worker 不内置本地审批决策。

### 断线时任务为何不算失败

会话进入 `DISCONNECTED` 只说明传输断了，服务端的运行可能仍在执行。如果把断线当作失败并回报 failed，平台会把任务锁定在失败终态，后续的恢复结果就无法再回报。因此处理器的做法是：

1. 断线期间任务保持 RUNNING，处理器等待恢复，同时保留取消、脱离和控制失效三个出口。
2. 只有确定性的失败才会离开等待并进入失败分支。
3. 放弃恢复时只在本地收尾：中断本地会话，任务以取消结束，绝不向平台发送取消。平台上的运行仍然有效。

### 重连恢复轮

每次连接就绪时，除补传回报外还会触发一轮重连恢复，为每个处于断线状态的会话启动一个独立的恢复驱动器：

- 首轮立即探测，之后按 1、2、5、10、20、30、30、30、30 秒的间隔推进，共 10 轮。
- 每轮续跑前先只读探测可续跑的检查点与会的执行状态。有可用检查点就通过它续跑；检查点状态为等待中则不续跑，等待平台的恢复通知。
- 检查点尚未生成时等待下一轮。后端在断连后约 2 秒的安全点写入检查点，模型请求进行中会更晚。
- 探测或查询失败不消耗轮次，按同样的间隔退避；连续失败次数超过间隔级数才放弃。
- 该恢复与平台的恢复通知同属外部显式触发，在 `MANUAL` 恢复策略下同样生效。

每检查点的租约锁与建流超时见 [execution-control.md](execution-control.md)。

### 平台驱动的恢复

工具挂起后，平台在外部结果回填、检查点就绪时会下发 `agent_loop.resume_requested`。worker 在虚拟线程中处理并回执，回执优先走 REST `POST /api/v1/run/checkpoints/{checkpoint_id}/resume-notification-ack`，失败时走 WS 帧 `agent_loop.resume_notification_ack`。只有回执真正送达后平台才停止重投。处理顺序如下：

1. worker 处于 `PAUSED` 或 `OFFLINE`，回执 `ignored_stopped`。
2. 同一 flow 加 session 已有执行在跑，回执 `already_running`。例外是处于冻结等待的会话，因为恢复通知正是它的唤醒源，会继续走检查点匹配。
3. 查询平台可续跑的检查点，按 `checkpointId` 与 `checkpointVersion` 精确匹配，无匹配则回执 `ignored_stale`。
4. 复用现有会话，或在当前运行标识与检查点不一致时回执 `ignored_stale`，也可以新建会话执行 `resume(checkpoint)`。
5. 收到首个流事件后才回执 `accepted`，以此证明服务端已处理恢复首帧。恢复失败时不回执，由平台重投。

通知投递与 REST 兜底见 [collaboration.md](collaboration.md)。

### 工具挂起冻结

工具声明挂起（SUSPEND）后会话进入 `WAITING`。它不同于用户发起的暂停，见 [execution-control.md](execution-control.md)。worker 侧的语义：

- 任务保持 RUNNING，不回报 success 或 failure，等待平台的恢复通知。
- 冻结期间不调用 `TaskProgress.report`，平台侧看到的是一个普通的长任务。等待事实只通过 `WorkerHook.onTaskWaiting(taskId, waitingCallIds)` 在本地观察，每次冻结通知一次，观察者异常不影响任务。
- 冻结期间其余在途工具不会被取消，迟到的结果正常回传。
- 冻结任务的取消会发起远端取消，服务端在取消检查点把未完成的调用标记为取消，任务以取消结束，绝不回报 success。

### 单实例约束

同一 workerId 只部署一个容器副本，由容器平台负责心跳检测、故障摘除和快速拉起。SDK 不实现主备、选举或隔离协议。原因是多副本之间没有共享的本地状态：执行记录、待定取消表、会话缓存都在进程内存里。两个副本同时在线会各自接受同一个任务，破坏上面所有的幂等与取消保证。

容器重启后的恢复以平台任务、运行与检查点、已接收的结果为权威；状态不明的任务保持 `REPORT_UNKNOWN` 等待人工处理。运维细节见 [single-instance-container.md](single-instance-container.md)。

## 审批

默认审批通道为 `PLATFORM`：写操作进入审批，只读操作直接放行。

权限判定分两层。第一层是 `PermissionGate`，由 `permissionSettings` 或 `permissionPolicy` 构造，规则、类别、写确认与浏览器模式的语义见 [hooks.md](hooks.md)。它给出 ALLOW、DENY 或 ASK：ALLOW 与 DENY 直接生效，DENY 会把原因回传给模型；只有 ASK 才进入第二层，即审批通道。

- **PLATFORM**：配置了 `approvalHandler` 时由它对接真实的审批服务，处理器必须返回 ALLOW 或 DENY，返回 ASK 视为非法。未配置时由 SDK 内置的 `DesktopApprovalForwarder` 转交桌面端审批面板：平台支持挂起（`/api/v1/config` 的 `feature_flags.support_suspend`）时，本次工具调用以挂起结果上报并出现在桌面端审批面板；用户批准后平台续跑，模型重新发起同一个工具调用（工具名与参数相同），Worker 查到该调用已通过就放行一次；驳回或过期后再次发起会重新挂起等待审批；审批仍在等待中则拒绝并提示 `Approval is still pending in the desktop approval panel`。平台不支持挂起时工具调用失败，错误为 `Platform approval is unavailable`。转交桌面端的挂起记录只保存在 Worker 进程内，Worker 重启后会重新发起审批。
- **LOCAL_CALLBACK**：必须同时配置 `approvalAudit`。本地的 ALLOW 或 DENY 要等平台审计写入完成后才返回工具执行链，缺少审计配置时工具调用失败。

```java
@FunctionalInterface
public interface ApprovalAudit {
    CompletableFuture<Void> record(String sessionId, ToolCall toolCall, PermissionHook.Decision decision);
}
```

两个超时值得了解：

- 权限门自身的评估最多等待 30 秒，超时视为权限检查失败。
- 审批处理器的决策最多等待 300 秒，这是 `TaiyiAgent` 的默认权限等待超时，`DigitalWorker` 未开放修改。超时后工具得到一条明确的「确认已超时」错误结果，它不是 DENY，文案会提示模型换一种不需要确认的方案。

`DigitalWorker` 没有公开的 approve 或 deny 方法。会话级的人工裁决属于 `TaiyiAgent` 场景，见 [hooks.md](hooks.md)。

```mermaid
flowchart TD
    T["工具调用"] --> G{"PermissionGate 判定"}
    G -- ALLOW --> RUN["执行工具"]
    G -- DENY --> ERR["返回拒绝原因给模型"]
    G -- ASK --> H{"审批通道"}
    H -- "PLATFORM，已配置 handler" --> PH["approvalHandler 决策"]
    H -- "LOCAL_CALLBACK" --> PH
    PH -- "返回 ASK" --> FAIL["工具调用失败"]
    H -- "PLATFORM，未配置 handler" --> DF["DesktopApprovalForwarder 转交桌面端"]
    DF -- "已批准" --> RUN
    DF -- "等待中" --> ERR
    DF -- "平台不支持挂起" --> FAIL
    DF -- "其余" --> SUSP["挂起，等待桌面端审批"]
    PH -- "超过 300s 未返回" --> TO["返回确认超时，非 DENY"]
    PH -- "ALLOW / DENY" --> AU{"LOCAL_CALLBACK 需要<br/>approvalAudit 写入审计"}
    AU -- 完成 --> RUN
```

## 受控子任务

数字人为默认的智能体会话注册 `run_subtask` 工具，模型可以用它把一部分工作拆成子任务。子任务支持单个 prompt 或 `subtasks` 批量：

| 参数 | 默认 | 说明 |
|------|------|------|
| `subtasks` | 缺省时把参数本身当作单个子任务 | 数组元素为 prompt 字符串或对象 |
| `prompt` | 子任务对象中必填 | 子任务指令 |
| `wait_for_completion` | true | 远端子任务传 false 进入分离模式：创建后立即返回；本地执行始终等待 |
| `serial` | false | true 时并行度强制为 1 |
| `max_parallelism` | 子任务数与本地上限的较小值 | 本地上限默认 4；服务端配额只能收紧 |
| `request_mode` | 继承父级 | 只能保持或从 agent 降到 plan 再到 ask，提权会被拒绝 |
| `flow_id` / `target_client_id` / `target_device_id` | 子项、顶层、父上下文的顺序回退 | 投递目标 |
| `delivery_policy` | `local_default` | 本机任务复用 `TaskExecutor` 的完整可靠性链路 |
| `timeout_seconds` | 300 | 上限默认 3600 秒 |

约束：

- 子任务数量上限默认 16。
- 父运行必须已经持久化。
- `ask` 与 `plan` 模式在 Hook 和接管之前拒绝写工具；未列入 `available_tools` 的工具直接失败。
- 批量结果按输入顺序聚合，单项失败不影响其他结果。

每个子任务先通过 `POST /api/v1/agents/client/collaborations` 创建平台记录再投递。创建响应丢失时，SDK 按父运行、幂等键与 child 标识向平台查询对账，不直接重复创建。父运行被取消或超时时，先调用平台取消并携带 request_id 与 expected_version，再补充本机取消。

```mermaid
flowchart LR
    M["模型调用 run_subtask"] --> O["SubtaskOrchestrator<br/>解析参数与能力快照"]
    O --> C["POST collaborations<br/>创建平台任务"]
    C --> L{"投递策略"}
    L -- 本机 --> TE["TaskExecutor<br/>幂等、取消、回报"]
    L -- 远端 --> W["协同 WS 派发到目标连接"]
    TE --> R["聚合结果返回模型"]
    W --> R
```

**能力快照**。发布子任务时会冻结一份能力快照：工具清单、请求的技能、MCP 服务器名称、模型与推理、搜索、知识库配置。快照不包含 MCP 环境变量、URL 凭证或访问令牌。子任务首帧继承快照中的模型等配置，不传 `execution_mode`。接收端按名称解析当前身份可用的 MCP 配置，并再次按快照中的名称过滤：

```java
DigitalWorker worker = DigitalWorker.builder()
    // ...必填配置
    .subtaskMcpResolver((flowId, serverNames) ->
        mcpRegistry.configsFor(flowId, serverNames)) // 返回 ObjectNode：serverName 对应后端 MCP 配置
    .build();
```

**选择投递目标**。发起方在投递前可以用 `worker.clientDirectory()` 查询目标。`onlineDesktops()` 对应 `GET /agents/client/online-desktops`，返回在线连接列表，调用方必须过滤掉 `can_receive_task` 为 false 的连接（例如语音对话连接）再选择 `target_client_id` 与 `target_device_id`。`clientDirectory().principals()` 对应 `GET /agents/client/principals`，列出当前凭证可见的协同主体。

**分离模式**。`delivery_policy` 不是本机策略且 `wait_for_completion=false` 时，创建平台任务后立即返回带 `detached: true` 的结果，不轮询终态。分离的任务不挂在父执行的取消链上，父运行取消或 SDK 关闭都不会取消它的平台任务。`wait_for_completion` 支持子项覆盖顶层，只有显式的布尔 false 才关闭等待。

**取消契约**。远端等待中的子任务，发起方不得在本地写入终态；服务端受理取消时会幂等跳过，只有本机执行的任务由执行方确认。创建请求进行期间到达的取消，会在创建返回后立即对平台任务补发取消，本地不再启动。等待终态的轮询可以被取消立即打断。详见 [execution-control.md](execution-control.md)。

## 通知与待办

### 接收通知与终态对账

协同插件会把每条 `notification.deliver` 与 `notification.recent` 投递交给 `WorkerHook.onNotification(delivery)`，入参是平台投递的原文，包含 `notification_id`、`delivery_id`、`sender_principal_id`、`intent`、`payload`、`title`、`content` 等字段。注意两点：

- 插件在调用 Hook **之前**已经自动发送 ack。平台在收到 ack 前会持续重投，ack 是幂等的。
- 某个 Hook 抛出异常时，异常通过其他 Hook 的 `onError("notification", ...)` 暴露，不影响其余 Hook、对账和 ack。

连接就绪后，worker 自动调用 `fetchRecentNotifications(50, null)` 补拉离线期间未读的通知。插件按 delivery_id 去重，并沿 `next_cursor` 自动翻页到最新一条。

当通知的 `intent` 为 `task_result` 且 `payload.task_id` 命中本 worker 的执行记录时，`TaskResultReconciler` 执行一次只读对账：

1. 按 task_id 加 status 去重，避免补投造成重复查询。
2. 发起一次 `GET /api/v1/agents/client/collaborations/{task_id}`。查询失败进入 60 秒冷却，期间不重试。
3. 平台终态与本地不一致时只告警并触发 `onError("task-result-reconcile", ...)`。**不取消、不重放、不改写本地执行**，平台状态是权威。
4. 未知的 taskId 不产生任何平台调用。

不配置任何 Hook 时对账仍然工作。

### 派发待办、通知策略与主体通知

持有账号凭证（apiKey、jwt、persistentToken）的 worker 可以向其他主体派发待办、读写主体的通知策略、主动发送主体通知：

```java
// 派发待办：来源主体由后端固定为调用账号的人类默认主体，SDK 不发送来源主体
JsonNode task = worker.dispatchTodo(PrincipalClient.TodoCreate.of("p-target", "整理本周周报"));
// 完整参数：flowId、requestMode、expiresInSeconds（1..86400）、deliveryPolicy、idempotencyKey
worker.dispatchTodo(new PrincipalClient.TodoCreate("p-target", "整理本周周报",
        "flow-1", "agent", 3600, PrincipalClient.DELIVERY_QUEUE_UNTIL_ONLINE, "idem-1"));

// 读写通知策略：channels 取 desktop_ws/voice/inbox；quiet_hours 格式 HH:MM-HH:MM；限频 1..60 条每小时
worker.principals().getNotificationPolicy("p-1");
worker.principals().updateNotificationPolicy("p-1",
        new PrincipalClient.NotificationPolicy(List.of("desktop_ws", "inbox"), "inbox", "23:00-07:00", 30));

// 发送主体通知：sender 由后端从凭证账号解析，SDK 不发送来源主体
JsonNode notice = worker.sendNotice(PrincipalClient.NoticeCreate.of("p-target", "周报已整理完毕"));
// 完整参数：intent（info/reminder/task_result/ask/report）、channel（auto/desktop_ws/voice/inbox）、
//          title、ttlSeconds（1..31536000）、dedupKey、correlationId、deliverWhenOffline
worker.sendNotice(new PrincipalClient.NoticeCreate("p-target", "周报已整理完毕", "report",
        "inbox", "周报提醒", 3600, "notice-week-1", "corr-1", Boolean.TRUE));
```

两种操作的关键区别：

| | `dispatchTodo` | `sendNotice` |
|--|----------------|--------------|
| 平台侧对象 | 协同任务，有生命周期 | 通知，没有任务生命周期 |
| 本地登记 | 把返回的 taskId 记入内存登记表 | 不登记 |
| 终态观察 | 后续的 `task_result` 通知会更新本地缓存，`worker.dispatchedTodoStatus(taskId)` 可只读查询 | 不参与 |
| 成功标志 | 201 加任务记录 | 201 即结束 |

本地登记表只保存在内存中，容量 1000 条，重启后不恢复。平台始终是执行与结果的权威，SDK 不为此发起任何平台写调用。

通知与待办的策略全部由平台裁决，SDK 不叠加本地策略：跨账号审批、免打扰时段、目标频控、`dedupKey` 幂等和通道选择都在服务端完成。`dedupKey` 重复时后端返回既有通知，SDK 如实透传，不做「至多一次」的承诺。

错误语义直接透传后端的 detail，SDK 不自行编造：

| 接口 | 状态码 | 含义 |
|------|--------|------|
| 派发待办 | 409 | 幂等键冲突，同一 key 但内容不同 |
| 派发待办 | 403 | 准入被拒绝：他人拥有的 assistant、联系名单拒绝、需要目标主人审批的跨账号目标、主体已禁用 |
| 派发待办 | 400 | 目标无效、目标从未接入、`fail_if_offline` 下目标离线 |
| 发送通知 | 403 | 跨账号通知需要目标主人确认、联系名单拒绝、主体已禁用 |
| 发送通知 | 400 | 文本为空、intent 或 channel 不支持、ttl 越界、目标频控或创建限频 |
| 发送通知 | 404 | 目标主体不存在 |

经 REST 派发的跨账号待办在需要审批时直接返回 403，不会挂起等待审批；挂起后审批的形态只存在于工具面。

tyac- 叠加形态无法使用上述三个接口，原因见[哪种操作用哪种凭证](#哪种操作用哪种凭证)。

## 定时任务

`taskType` 为 `schedule` 的任务由平台定时调度下发，在会话任务处理器中有几条专属语义：

- **对话模式**。消费 payload 中的 `metadata.reasoning`、`metadata.model` 以及顶层的 `request_mode` 和 `timeout_seconds`。这些字段通过专用的请求构造路径传入，不会被丢弃。
- **命令模式**。`request_mode` 为 `command` 时不经过模型，直接把 prompt 作为命令交给 `ScheduleCommandExecutor`。默认执行器由 `DigitalWorker` 用一个独立的 `ShellPlugin` 实例构建，复用沙盒目录、命令白名单与危险命令守卫。未启用内置工具或没有工作区时，命令任务会明确失败，而不会被静默交给模型。
- **超时预算**。按 `timeout_seconds` 计时，到期只中断本地运行，不取消平台任务，冻结中的运行不被中断。任务随后回报 `status=timeout` 并携带 `duration_ms`。payload 未携带该字段或值非正数时，SDK 不设置客户端预算。
- **结果摘要**。终态结果携带 `text`、`summary` 与 `duration_ms`。summary 取最后一段 assistant 消息，剥离推理块，最多 100 字。`text` 同样剥离推理块，避免平台的终态通知把推理内容原样转发出去。
- **取消**。`schedule_task.cancel` 以 `run_record_id` 为锚点。离线期间的取消在重连后经 `schedule_runs.fetch_recent` 补拉，按 `cancel_request_id` 去重。

平台定时工具（`enableScheduleTools`）与定时任务是两件事：前者让模型能创建和管理平台上的定时计划，后者是平台按计划把任务派给 worker 执行。创建出来的计划会路由回创建它的 worker，因此 `PRIMARY_CLI` 角色不能启用定时工具。

## 其他能力

### 介入申请

数字人始终在后台运行，因此介入的方向是固定的：申请由 worker 发起，回执与审批通知必然发往人的桌面主体。worker 自己的服务账号收件箱不会收到自己的审批通知。

- **请用户本人操作**。`request_user_action` 工具用于请用户完成登录、授权、扫码等只有本人能做的事。它复用工具挂起链路：冻结运行，等待平台审批通知与人工回执，然后恢复。该工具默认关闭，需显式开启：`enableRequestUserAction()`、worker.yml 的 `tools.request-user-action.enabled` 或 starter 的 `taiyiflow.worker.request-user-action`。平台不支持挂起能力时，工具返回降级说明而不挂起。SDK 不会填写或猜测账号、密码与验证码。
- **浏览器登录页探测**。浏览器工具在 `navigate`、`tabs_create`、`click` 之后只读探测是否遇到登录页，命中时在返回文本中追加提示，引导模型调用 `request_user_action`。它不会自动挂起，也不触发任何恢复动作。配置见 [plugins.md](plugins.md)。
- **不提供的能力**。attention 的 REST 上报与结案接口、会话终态的 attention 知会均未实现。任务终态以平台的任务回报为权威，工具挂起的审批通知由平台生成，SDK 不另行创建用户可见的待办。

### 可选工具与技能供应

配置化入口的 `tools.*` 默认全部关闭。技能开启后，worker 为每个 flow 的 `TaiyiAgent` 注入同一个技能供应器，并注册 `skill_list`、`skill_fetch`、`skill_create`、`skill_upload`、`skill_delete` 五个工具。默认的工作区技能目录是 `<workspace>/.snz1dp/skills`，用户目录与兼容目录只有显式配置才会扫描。

技能正文属于不可信的提示内容，不会扩大工具清单、审批、沙盒、网络、环境变量或子任务权限；`requires_env` 只报告缺失的变量名。写技能的工具仍然经过权限 Hook。首帧与恢复只复用技能快照，不把正文写入任务载荷或长期结果。配置化运行时目前只接受 `skills.sync-mode=DISABLED`，不会自动安装远端技能。技能目录、frontmatter 与完整示例见 [skills.md](skills.md)。

浏览器是可选模块，未启用时 `DigitalWorker` 不会链接浏览器类。启用 HEADLESS 或 REMOTE_CDP 后，才由 `DigitalWorkerMain` 创建并注册浏览器工具。浏览器的瞬态状态不进入发件箱，也不作为平台任务恢复的依据。

### 工作区指令与会话目录

- **工作区指令**：配置化入口启动时，如果配置文件（`worker.yml`）所在目录里有 `AGENTS.md`，会把它复制到主工作区根目录（覆盖同名文件）；没有则保持主工作区原样。每次发起对话时，worker 读取主工作区根目录的 `AGENTS.md`，作为客户端指令随请求发送，由平台放入系统提示词。同一目录下的 `CLAUDE.md`、`AGENTS.local.md` 不会被读取；`request.instruction-directories` 配置的目录仍按各自规则加载指令文件，排在主工作区 `AGENTS.md` 之后。
- **会话目录**：任务会话的文件目录位于主工作区之下。来源身份相同（同一用户，或同一智能体主体）的会话共用一个子目录，便于跨会话延续同一批文件；worker 自己发起的任务（定时任务、没有来源身份的任务）固定使用一个专属目录。目录名不包含来源标识。
- **重启后的恢复**：配置 `state-dir` 时，会话与来源身份的对应关系保存在 `<state-dir>/session-owners.json`，worker 重启后恢复的会话仍落在同一来源身份的目录；不配置时该对应关系只在内存中，重启后恢复的会话不再落回原目录。该文件读取失败时按没有记录处理，写入失败只记录告警，不影响任务执行。

### 平台 REST 客户端

`DigitalWorker` 直接提供以下客户端，它们都经过统一的令牌重试：

| 方法 | 用途 |
|------|------|
| `memories()` | 平台记忆接口。全部记忆都在服务端，本地不保存 |
| `files()` | 平台文件接口 |
| `uploadArtifact(flowId, sessionId, path)` | 上传本地产物 |
| `clientDirectory()` | 在线桌面与协同主体目录，用于选择子任务投递目标 |
| `principals()` | 待办派发、通知策略与主体通知，见[通知与待办](#通知与待办) |
| `quotaCredits()` | 发起对话前预检配额与积分，避免耗尽后才发现。预检响应中的 `passed` 或 `pass` 字段是权威 |
| `probes()` | 平台健康探针与版本，供容器做存活与就绪探测。SDK 自身不暴露 HTTP 端口 |

`TaiyiAgent` 上还有 `intentions()`、`agentApps()`、`agentPlugins()` 等只读目录客户端。`DigitalWorker` 没有为它们提供同名方法，需要时可通过 `agentCustomizer` 拿到每个 flow 的 `TaiyiAgent` 实例再调用。

两点说明：

- 4003 是 WebSocket 的关闭码，表示配额超限或入口被拒绝，它不是 HTTP 状态码。
- 协同事件 `release.push` 是发给桌面端的升级推送。数字人收到后不下载、不执行、不回报；容器升级由镜像发布与容器平台负责。

## 观测：WorkerHook

```java
public interface WorkerHook {
    default void onReady(DigitalWorker worker) {}
    default void onTaskStart(CollaborationPlugin.TaskDispatch task) {}
    default void onTaskFinish(CollaborationPlugin.TaskDispatch task, TaskExecutionState state) {}
    default void onTaskWaiting(String taskId, java.util.List<String> waitingCallIds) {} // 工具挂起冻结，本地观察
    default void onNotification(com.fasterxml.jackson.databind.JsonNode delivery) {}     // 通知投递原文
    default void onError(String stage, Throwable error) {}
    default void onStop() {}
}
```

`onError` 的 `stage` 取值：

| stage | 触发时机 |
|-------|----------|
| `start` | 启动过程抛出异常 |
| `task` | 任务执行抛出异常 |
| `report-outbox` | 发件箱补传失败，或有回报始终未确认 |
| `notification` | 某个 Hook 的 `onNotification` 抛出异常，经其他 Hook 报告 |
| `task-result-reconcile` | `task_result` 通知中的平台终态与本地不一致 |
| `credential` | tyac- 凭证被平台判定失效 |
| `license` | 平台授权已到期或尚未生效。这只是预警，不阻塞启动，但后续对话与任务会被拒绝 |

Hook 中的异常会被隔离，只记录告警日志，不影响任务结果。Hook 适合接入日志、指标或追踪系统，但日志中不得包含令牌或完整的业务结果。

## 边界与限制

- 同一 workerId 只能运行一个实例，SDK 不提供多副本协调。
- 身份、主体、审批与结果的权威都在平台或第三方身份系统，SDK 只做执行与回报。
- 状态未知的任务不重放，保持 `REPORT_UNKNOWN` 等待平台推进或人工处理。
- 本地不保存权威结果与长期历史；工作区只有临时文件，`state-dir` 只有有界的补传发件箱与会话目录归属记录，持久令牌只在独立的加密存储中。
- tyac- 凭证只能执行，不能派发待办、修改通知策略或发送通知。
- 跨账号的 todo 调用者身份恒不转发；跨账号的待办与通知需要目标一侧的人审批。
- 数字人没有 approve 或 deny 方法，审批决策必须来自审批处理器或平台。
- 浏览器、技能、内置工具、定时工具、介入申请均默认关闭，需显式启用。
- 知识库的文档导入重试与解析记录查询没有默认封装。这两个接口要求非空的角色列表，而服务账号的角色恒为空，调用必然返回 403，属于预期的失败关闭。

## 常见问题排查

### 启动时报协作连接未就绪

错误信息为 `Collaboration connection was not ready before timeout`。若消息后面带有 `last connection error`，它是连接过程中最后一次错误的脱敏摘要，通常指向凭证问题。排查顺序：

1. 确认 `auth.token-secret` 指向的环境变量存在且非空，缺失时报错为 `Secret is missing or blank`。
2. 网关部署下，确认握手能通过网关的 Bearer 校验。
3. 若使用 `persistentToken`，确认 `auth-base-url` 写到了身份服务的 `/xeai`。
4. 若使用 tyac- 凭证，确认凭证以 `tyac-` 开头且未失效。

### 启动时提示人类账号不能自报主体

错误信息为 `persistentToken auth is a human account and cannot self-report ...`。未叠加 tyac- 的 `persistentToken` 形态代表真人账号，不能以 assistant 或 agentbot 身份上线。在 `persistentToken` 之上叠加 tyac- 接入凭证（`auth.principal-credential-secret` 或 `auth.secrets-file` 的 `principal-credential`）即可按 `assistant` 握手，无需更换基础凭证；仅在不叠加 tyac- 时才须改用 API Key / JWT。

### 连接建立后被踢下线

日志出现 `Kicked from collaboration connection`。收到 `connection.kicked` 后协同插件会停止且不再自动重连，worker 进入 `OFFLINE`。

- 若使用 tyac- 凭证且踢线原因包含「凭证」，会收到 `onError("credential", ...)`，文案为 `Principal credential is no longer valid`。这表示主体凭证已被重置，属于管理操作。换发新凭证并更新环境变量后重启进程。
- 其他踢线原因不会触发 Hook，只能从日志确认。

### 持久令牌失效后一直 401

`persistentToken` 形态的换牌只认 401。如果网关把未认证请求重定向到登录页，SDK 收到的是 3xx。此时检查 `login-path-patterns` 是否覆盖了网关登录页的路径；未覆盖时重定向以原始状态码抛出，不会触发换牌。同时确认 SDK 发出的请求带有 `Accept: application/json`，这是主链路落在 401 分支的前提。

### 任务一直没有回报终态

按以下顺序判断：

1. **任务在等待外部结果**。工具挂起后任务保持 RUNNING，直到平台下发恢复通知。可通过 `WorkerHook.onTaskWaiting` 确认。
2. **连接断开**。断线期间任务保持 RUNNING 并等待恢复，不视为失败。连接恢复后会自动触发恢复轮。
3. **终态回报失败**。任务处于 `REPORT_UNKNOWN`，连接就绪后自动补传。可通过 `onError("report-outbox", ...)` 发现。
4. **任务未被接受**。worker 处于暂停、排空中或离线时，插件日志为 `Worker rejected ... dispatch`，此时不发送 ack，平台会重新投递。
5. **任务缺少 flow**。payload 没有 `flow_id` 且未配置兜底 flow 时，任务立即以 `Agent session task requires flowId` 失败。配置 `defaultFlowId` 或 `request.default-flow-id` 可解决。

### 审批长时间无人处理

- 未配置 `approvalHandler` 时，需要审批的工具调用直接失败，错误为 `Platform approval is unavailable`。
- 处理器已配置但长期不返回时，工具调用在 300 秒后得到确认超时的错误，模型会尝试其他方案，任务本身不会失败。
- 审批通知只会发往人的桌面主体。请确认对应的桌面端已登录并能看到通知。

### 重启后任务没有继续执行

这是设计行为。重启后平台状态为 `running` 的任务不会被重新执行：

- 冻结中的任务在只读探测命中后被收养，等待平台恢复通知。
- 活跃的任务由重连恢复轮通过检查点续跑。
- 其余任务保持 `REPORT_UNKNOWN`。若确认可以重新执行，应由平台重新派发，而不是在本地重放。

### 定时任务以命令模式失败

错误信息为 `schedule command-mode execution is not configured`。命令模式要求启用内置工具并提供工作区与命令白名单，否则命令任务会明确失败。请配置 `tools.builtin-tools: true`、`tools.allowed-shell-commands` 与 `workspace`。

### todo 任务被拒绝执行

错误信息为 `todo task flow_id ... does not match the worker's bound flow`。worker 绑定了 flow，而平台解析出的 todo flow 与之不一致。检查 `defaultFlowId` 或 `request.default-flow-id` 的配置是否与目标主体绑定的 flow 一致。

### tyac- 形态调用主体接口报错

错误信息以 `Principal-credential (tyac-) auth cannot call /agents/client/principals/*` 开头。这是设计原则：授权类操作需要账号凭证。请使用 API Key、JWT 或 persistentToken 形态的 worker 执行派发与通知。

### worker.yml 报未知字段

错误信息为 `Unknown configuration field: <键名>`。配置文件中的未知键会被直接拒绝，目的是防止内联的凭证字段被静默忽略。请核对键名拼写，并确保凭证只通过 `*-secret` 引用环境变量。

### 平台授权到期

`start()` 不会因授权到期而失败，但会触发 `onError("license", ...)`。此后对话与任务执行会被平台拒绝，HTTP 返回 403，WebSocket 以 4003 关闭。请联系平台方核对授权。

### 停机时排空超时

`stop()` 抛出 `Digital worker did not drain before timeout`。`stop()` 会先在本地脱离全部在途执行，再等待任务线程结束；若超过 `drainTimeout` 仍未结束则抛出该异常。可适当增大 `execution.drain-timeout`，或检查是否有任务处理器忽略了中断。
