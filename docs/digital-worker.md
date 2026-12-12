# 智能体数字人

`DigitalWorker`（`taiyiflow-sdk-worker`）让 Java 进程成为长期在线的数字员工：有身份（workerId/角色/能力）、可被平台调度接活（协同 WS）、可持续工作（暂停/恢复/取消）、可请示汇报（审批/状态回报）、可自愈（断线恢复/结果补传）。

## 最小可用示例

```java
DigitalWorker worker = DigitalWorker.builder()
    .baseUrl(baseUrl)
    .auth(WorkerAuth.apiKey(apiKey))
    .identity(WorkerIdentity.of("worker-1", "后端数字员工"))
    .workspace(Path.of("/var/lib/taiyiflow/worker"))
    .stateDir(Path.of("/var/lib/taiyiflow/runtime-state")) // 独立瞬态补传发件箱（Outbox）持久目录
    .identityValidator(thirdPartyIdentityValidator)        // 必填：第三方身份登记与绑定校验
    .approvalHandler(platformApprovalHandler)              // PLATFORM 审批通道适配器
    .build();
worker.start();
worker.await();   // 常驻；SIGTERM 时 stop()
```

未配置 `.onTask(...)` 时，`remote_task`、`dialogue_subtask` 与定时任务默认路由到对应 flow 的 `AgentSession`：同一 flow + session 串行执行，结果中的 `session_id`、`run_id` 和文本通过平台任务/定时任务 REST 接口回报。自定义 `.onTask(...)` 始终优先。

## 构建器（Builder）配置

### 必填项

| 方法 | 说明 |
|------|------|
| `baseUrl(String)` | 平台地址 |
| `auth(WorkerAuth)` | 认证（见下文） |
| `workspace(Path)` | 工作区目录 |
| `identityValidator(WorkerIdentityValidator)` | **第三方身份校验，硬门槛**；SDK 从不自行登记 workerId |
| `identity(WorkerIdentity)` 或 `workerRegistrar(WorkerRegistrar)` | 二选一：预置身份，或经第三方注册器注册（此时 `displayName` 必填） |

### 可选项与默认值

| 方法 | 默认值 | 说明 |
|------|--------|------|
| `displayName(String)` | — | 注册路径必填 |
| `role(WorkerRole)` | `COLLABORATION_WORKER` | 另有 `PRIMARY_CLI`（持久化 instanceId） |
| `abilities(Ability...)` | 空集 | `Ability.shell()/files()/search()/of(name)`；只声明已实现的能力 |
| `serviceBaseUrl(String)` | 自动推导 | 服务通道地址（worker.yml `service-base-url`），透传给内部 TaiyiAgent 的 `externalToolResults()` 外部回填通道；缺省从 baseUrl 尾段 `/taiyi/composer` → `/taiyi/backend` 推导 |
| `stateDir(Path)` | null → 内存发件箱（Outbox） | 非 null → `FileReportOutbox`，重启后可补传 |
| `outboxLimits(ReportOutbox.Limits)` | 1000 条 / 1MiB / 16MiB / 32 次 | 见 [execution-control.md](execution-control.md) |
| `concurrency(int)` | 3 | 任务并发（同时作为工具运行时的全局/会话并发）；排队容量 128 |
| `recoveryPolicy(RecoveryPolicy)` | `AUTO` | 注意与 TaiyiAgent 默认 MANUAL 不同 |
| `permissionPolicy(PermissionPolicy)` | `CONFIRM` | 三档兼容；写操作进入审批 |
| `permissionSettings(PermissionSettings)` | 按 policy 构造 | 细粒度权限（规则/类别/写确认/浏览器模式），见 [hooks.md](hooks.md)；与审批通道串联生效 |
| `approvalChannel(ApprovalChannel)` | `PLATFORM` | 另有 `LOCAL_CALLBACK` |
| `approvalHandler(PermissionHook)` | null | 权限决策为 ASK 且无处理器（handler）时运行期失败关闭 |
| `approvalAudit(ApprovalAudit)` | null | LOCAL_CALLBACK 通道下运行期强制要求 |
| `onWorker(WorkerHook)` | 空 | 可多次追加 |
| `onTask(WorkerTaskHandler)` | null → 内置会话路由 | 自定义任务处理器 |
| `subtaskMcpResolver(SubtaskMcpResolver)` | null → 返回空配置 | 子任务 MCP 按名解析 |
| `taskReporter(TaskReporter)` | null → `PlatformTaskReporter` | 结果回报器 |
| `clientId(String)` / `deviceId(String)` | 随机 UUID / auth.deviceId() | 连接标识 |
| `connectTimeout(Duration)` | 15s | 连接就绪等待 |
| `drainTimeout(Duration)` | 30s | 停机排空 |
| `requestTimeout(Duration)` | 30s | REST 超时 |
| `enableBuiltinTools(List<String>)` | 关闭 | 注册 Shell/File/Search；Shell 使用精确命令白名单 |
| `enableScheduleTools()` | 关闭 | S-7（D1）：显式 opt-in 平台定时工具 `schedule_list/create/update/delete/toggle/runs`；启用即为每个 flow agent 盖受信协同路由 `ScheduleRoute.worker(clientId, deviceId)`（S-4，绝不落桌面默认）；独立于 `enableBuiltinTools`（REST-only 无需沙盒）；`PRIMARY_CLI` 角色启用在 build() 拒绝（后端不向 primary_cli 派发调度任务） |
| `shellCommandTimeout(Duration)` | 插件默认 30s | 内置 shell 命令超时 |
| `subtaskMaxTasks(int)` | 16 | `run_subtask` 本地单批上限 |
| `subtaskMaxParallelism(int)` | 4 | 本地上限；服务端 `max_parallelism_subtask` 只收紧（0 禁用 `run_subtask` 供应） |
| `subtaskTimeout(Duration)` | 1h | 单个子任务完成超时 |
| `clientType(String)` | `device` | 首帧 `client_type`；服务端按此合并内置技能 |
| `collaborationClientType(String)` | 按认证形态（见下文） | 协同握手自报 `client-type`（与首帧 `client_type` 是两个维度）；tyac- 形态默认 `assistant`（可覆盖 `agentbot`），apiKey/jwt 默认 `agentbot`（可覆盖 `assistant`），persistentToken 固定 `text`（覆盖为 assistant/agentbot 在**建连前**抛 IllegalArgumentException） |
| `principalId(String)` | null → 按形态惰性取默认 | 显式会话归属主体（worker.yml `identity.principal-id`），优先于形态默认；见下文「协同主体身份」 |
| `maxSessionConcurrency(Integer)` | null → 跟随服务端 | 会话并发配额；显式值优先，0 阻止新对话，见 [execution-control.md](execution-control.md) |
| `defaultFlowId(String)` | null（缺失即失败） | 任务 payload 缺 `flow_id` 时的兜底 flow；`SERVER_DEFAULT` 在 start() 解析 `/config default_flow_id`；payload 显式 flow 始终优先 |
| `enableMediaUnderstanding()` | 关闭 | 注册文档、图片、音频和视频理解工具 |
| `skillSupplier(SkillSupplier, List<String>)` | null / 空 | 首帧技能供应与默认全文技能；attach/resume 复用快照 |
| `skillManager(SkillManager)` | null | 与 supplier 同时配置后注册五个技能管理工具 |
| `requestDefaults(RequestDefaults)` | chat/chat、auto-loop 关、image AUTO | 首帧请求默认值；单次请求显式值优先；retry/repeat 复用快照 |
| `instructionDirectories(List<Path>)` | 空（关闭） | 显式目录才供应 `client_instructions`，不扫描 home |
| `agentCustomizer(Consumer<TaiyiAgent>)` | 空操作 | 装配可选模块；浏览器注册由配置化入口按启用状态注入 |

## 实例方法

```java
worker.start();                       // 只能启动一次
worker.pause();  worker.resume();     // 暂停/恢复接活；显式暂停跨重连保持——协同连接
                                      // 重连 ready 不会静默恢复接单，仅 resume() 解除
                                      // （drain 内部同样置暂停，排空后需显式 resume 才再接活）
worker.drain(Duration.ofSeconds(30)); // 停接新任务并等待在途任务完成（冻结中的 WAITING 任务
                                      // 不会自行完成，需先 stop() 脱离或等平台 resume）
worker.stop();                        // 幂等停机：本地脱离全部在途执行（不取消平台任务，
                                      // WAITING/PAUSED run 保持服务端冻结供重启收养）；
                                      // 用户显式取消仍走 task.cancel 通道
worker.await();

WorkerState getState();               // ONLINE / BUSY / PAUSED / OFFLINE
int getActiveTaskCount();
TaskExecutionState getTaskState(task); // QUEUED/RUNNING/WAITING/PAUSED/SUCCESS/FAILED/CANCELLED/TIMEOUT/REPORT_UNKNOWN
                                      // WAITING = 工具挂起冻结（tool_suspend），等平台 resume 唤醒
                                      // TIMEOUT = S-10：schedule 任务超出客户端超时预算，回报 status=timeout
boolean isConnected();
String getInstanceId();               // 仅 PRIMARY_CLI 角色非 null
String principalId();                 // connection.ready 确认的协同主体 id；ready 前为 null（PN-B）

MemoryClient memories();              // 平台记忆 REST
FileClient files();                   // 平台文件 REST
FileClient.UploadedFile uploadArtifact(String flowId, String sessionId, Path file);
ClientDirectoryClient clientDirectory(); // 在线桌面/协同主体目录（发起方形态）
QuotaCreditClient quotaCredits();     // 配额/积分预检
PlatformProbeClient probes();         // 平台健康探针与版本
```

`start()` 流程：认证 → （无预置身份时）经注册器（registrar）注册 → identityValidator 校验 → PRIMARY_CLI 时加载/创建 instanceId（workspace/instance_id）→ 建协同连接 → 等待 `connection.ready`（connectTimeout 内）→ `WorkerHook.onReady`。连接就绪时自动补传发件箱（Outbox）与未知回报。

## 身份与认证

### 身份服务提供接口（SPI，第三方实现）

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

- workerId、角色和能力必须由第三方身份系统登记并绑定认证主体；智能体 Agent 后台不承担 workerId 登记，SDK 也不自动注册。
- `WorkerIdentity.of(workerId, displayName)`；`WorkerRegistrationRequest(displayName, role, abilities)`。
- 校验抛异常即启动失败。

### WorkerAuth

```java
WorkerAuth.apiKey("...");
WorkerAuth.jwt("...");
WorkerAuth.persistentToken(token, deviceId, credentialStore);  // store 必填
```

- apiKey/jwt：静态令牌，不支持刷新。
- persistentToken：经平台单点登录（SSO，salt + SHA-256 签名）换发 accessToken；响应携带新 persistent_token 时自动轮换并写入 store；HTTP 400/401/403/410 为确定性拒绝，清空凭据。
- **换牌基址（D-AUTH-BASE）**：SSO 换牌端点 `/xeai/sso/salt`、`/xeai/sso` 在网关部署下挂在**网关根路径**（`/xeai` 路由），不在业务通道 `/taiyi/composer` 下（与 Electron `服务器根地址 + /xeai`、CLI `backend_base_url + auth_api_prefix` 口径一致）。网关部署 + persistentToken 形态须显式配置 `authBaseUrl(...)`（worker.yml `auth-base-url` / starter `taiyiflow.auth-base-url`）为网关 origin；缺省在业务 baseUrl 上换牌（直连部署零变化）。初次换牌与 401 刷新均走该基址；apiKey/jwt 静态形态不换牌，忽略此配置。
- 所有长期流式连接读取最新 accessToken；401 换牌按认证代次合并（同代只交换一次），每个操作最多重试一次。
- **REST 调用令牌口径**：所有 REST 接口都必须携带令牌。apiKey/jwt 形态携带的是静态令牌；persistentToken 形态携带的是用户会话令牌（accessToken），会话令牌失效（401，含网关登录页形态判定）时**必须用持久化令牌重新换取会话令牌后重试一次**，不得把 401 当作接口不可用而降级到其他通道。worker 的全部 REST 调用统一经 `WorkerRestClient`，包括协同插件自发的恢复回执（经 `CollaborationPlugin.restPoster` 接入）；`PlatformTaskReporter` 经 `WorkerAuth.executeWithRetry`。换牌后仍 401 则抛出，由既有的失败补偿链路处理。
- **网关登录页形态识别（XD-B2，方向 A）**：融合网关对未认证请求按 `Accept` 头协商——`application/json` 返回 401 JSON（走上述换牌路径）；HTML/`*/*` 返回 **200 登录页直出**（无 302、无 Location）。SDK 所有 REST 请求固定携带 `Accept: application/json`，主链路天然落在 401 分支；防御性兜底（口径补强 2026-12-11，XD 计划 §7.6）：认证 JSON 调用上 **2xx 返回非 JSON 正文** 与 **3xx 重定向** 均判定为凭证失效，转 **401 语义错误**（文案脱敏，不回显页面内容、Location 与令牌），persistentToken 形态照常换牌重试一次，apiKey/jwt 形态 fail-fast 不重试。判定要点：①非 JSON 按**正文**判定而非 `Content-Type`——正文非合法 JSON 文档即异常（覆盖 HTML、text/plain、无类型），避免标错类型误伤合法 JSON；空体 2xx（如 204）放行。②重定向**按 Location 目标判别**，不是「见 3xx 就判失效」：仅当目标解析后指向登录面（如 `/login/index.html`）才判凭证失效，覆盖 301/302/303/307/308（304 不算）。登录面路径**可配置**——内置默认片段只有 `/login`（本机网关取证形态），生产网关若把登录页放在别处（如 `/sso/auth`、`/portal/signin`），必须用 `login-path-patterns` 声明，否则该跳转会以裸 3xx 逃逸、persistentToken 永不换牌（N-2 复发）。声明片段**替换**默认值而非叠加（与 `tools.browser.login-path-patterns` 同口径，便于收紧避免误判）；未配置或配成空列表则保持内置默认，不会静默关闭凭证检测。匹配对象是解析后的 pathname，大小写不敏感、子串匹配，相对与绝对 Location 均可识别。**后端对有效凭证也会发 307 斜杠规范化重定向**（`/client/principals/` → `/client/principals`、`/download/x.txt` → `/download/x.txt/`），这类 API 面内重定向、以及无 Location / 畸形 Location，一律保持原状态码，不改写、不换牌。SDK 不跟随重定向（HttpClient 默认 `NEVER`），正是靠拿到原始 3xx 才能判定——否则登录跳转会以裸 3xx 逃逸，而换牌只认 401，persistentToken worker 将卡死（N-2）。其余非 2xx 响应保持原状态码不被改写。③脱敏覆盖 Location：真实网关的登录跳转 Location 携带 `token=` 查询参数，错误文案不回显 Location、页面内容与令牌。

### 加密凭证存储

持久令牌只能放独立加密 `CredentialStore`，不能写入普通 workspace：

```java
new EncryptedFileCredentialStore(credentialFile, keyFile);
new EncryptedFileCredentialStore(credentialFile, keyFile, workspace); // 强制两文件位于 workspace 之外
```

AES-256-GCM 加密、密钥不存在时 SecureRandom 生成、原子写入、POSIX 0600；`clear()` 只删凭据文件不删密钥。

## 协同主体身份（PN-B）

### 概念：三类协同主体

平台侧（后端 `agent_principal` 模型）把协同连接的身份归为三类**主体（principal）**，worker 的连接与会话归属都落到具体主体上：

| 主体 kind | 名称 | 归属 | 要点 |
|-----------|------|------|------|
| `desktop` | 桌面终端主体 | 人类账号 | 按 client_type 区分终端；persistentToken 形态的默认归属 |
| `assistant` | 后台数字助理（个人数字助理） | owner 本人账号 | **每人一个**；汇报对象自动回填为 owner 的 desktop 默认主体；出站按目标 `allow_from`/`deny_from` 名单准入（黑名单优先，名单不可达按拒绝）；**跨账号投递恒需目标一侧人审批**（send_todo 跨账号挂起本次调用，审批通过后服务端按暂存参数派发并重新校验；notice 名单放行后仍可能 403 审批挂起）——后端 `40b1ad32e1` 起为名单准入+恒需审批语义，原「跨 owner 一律拒绝」硬约束已移除；凭证由 owner 本人自助签发 |
| `agentbot` | 智能体机器人 | 服务账号 | **按 flow 区分**；两种形态二选一——**代表人形态**（served_user_id 非空，汇报对象=被服务人）/ **独立服务形态**（配部门，汇报对象=派活人回落 report_to，默认拒绝一切外来联系，需管理员显式配名单）；凭证仅管理侧可签发 |

主体由平台登记与治理，SDK 不创建、不改写主体；worker 只能通过持有对应主体的接入凭证（tyac-）以该主体身份上线。

### tyac- 接入凭证叠加（双凭证层）

tyac- 凭证**不是第四种认证形态**，而是叠加在网关凭证之上的静态主体凭证：

```java
WorkerAuth.apiKey(apiKey).withPrincipalCredential(principalCredential); // tyac- 前缀，否则抛异常
WorkerAuth.jwt(jwt).withPrincipalCredential(principalCredential);
```

- **传输**：网关凭证保持 `Authorization: Bearer`；tyac- 走独立头 `X-Taiyi-Principal-Credential`（网关透传，后端优先消费、豁免网关身份头压制；**绝不进 URL query**）。底层形态的认证/刷新/401 换牌语义完全不变。
- **注入约束（D1=A）**：凭证只能经环境变量或加密密钥存储注入，**不得写入 worker.yml 明文**。配置化入口用 `auth.principal-credential-secret` 指定环境变量名（与 `token-secret` 同款间接引用）。
- **主体裁决**：后端以凭证裁决主体、忽略自报值；SDK 自报 client-type 仅表达语义（见 Builder 表 `collaborationClientType`）。
- **凭证失效**：tyac- 形态收到 `connection.kicked` 且 reason 含「凭证」时走 `onError("credential", …)` 并 offline，**不自动重连**（凭证重置是管理操作，重连风暴无意义）；换发新凭证后重启 worker。

### principalId 与会话归属

- `worker.principalId()` 返回 `connection.ready` 确认的主体 id（ready 前为 null）。
- 会话归属采用**请求时惰性读取**（ready 是异步的，避免首条消息早于 ready 时归属丢失）：显式 `principalId(...)`（worker.yml `identity.principal-id`）优先；否则 tyac-/apiKey/jwt 形态默认注入 ready 确认的主体 id，persistentToken 人类形态**不注入**（保持平台人类默认主体语义）。
- 效果：tyac- worker 发起的 chat 会话 `principal_id` 归属该 assistant/agentbot 主体，而非网关凭证的人类默认主体（真实验收 R-2c/R-2d）。

### 配置示例（worker.yml）

```yaml
auth:
  type: API_KEY
  token-secret: TAIYIFLOW_API_KEY               # 网关凭证的环境变量名
  principal-credential-secret: TAIYIFLOW_PRINCIPAL_CREDENTIAL  # tyac- 凭证的环境变量名（可选）
identity:
  worker-id: backend-worker-1
  display-name: Backend Digital Worker
  # principal-id: ""                            # 可选；显式会话归属主体，缺省按形态惰性取 ready 确认值
```

### todo 任务接收执行（PN-C）

持 assistant/agentbot 主体的 worker 可接收并执行平台 `send_todo` 派发的待办任务（`task_kind=todo`）：

- **能力声明**：协同握手能力串无条件包含 `task.todo.v1`（后端派发门禁与排队补投均按此过滤）与 `coordination.v1`（前向兼容）。desktop 主体连接声明该能力无副作用——todo 目标校验按主体 kind 而非能力。
- **执行链**：todo 与 remote_task 同构（command 含 `prompt/request_mode/flow_id`），走同一 `AgentSessionTaskHandler` 执行链；`request_mode` 显式透传到 ChatRequest（ask/plan/agent，非法值 fail-fast；缺失时回落 RequestDefaults）。taskId 幂等、取消、暂停、断连恢复语义与 remote_task 完全一致。
- **跨 flow 守卫**：todo 的 `flow_id` 由平台按目标主体绑定 flow 解析。worker 有绑定 flow（显式 `defaultFlowId` 或 SERVER_DEFAULT 解析值）且 payload flow 不一致时，**拒绝执行并回报 failed**（明确错误消息），不静默换 flow；未绑定 flow 时 payload 保持权威。
- **子会话 / 运行标识**：平台为每条 todo 预生成 `child_session_id` / `child_run_id`（负载顶层）。worker 在这两个标识下执行（会话 id 与首帧 `run_id` 原样使用），服务端据此从机器人的运行反查派活人，作为该运行内工具调用挂起时的审批人。标识缺失（旧服务端）时保持临时新建会话、由服务端生成运行标识的旧行为。
- **终态通知**：`notify_on_terminal` 由服务端消费（向来源主体发 task_result 通知），SDK 不自行发通知，仅照常回报任务结果。`TaskDispatch.targetPrincipalId`/`notifyOnTerminal` 为可空观察字段，仅供 Hook 观察，不参与执行决策。
- **调用者身份转发（actor_principal_id，2026-12-12 真实验收收口）**：agent 主体派发的 todo 在目标 worker 执行时，SDK 经两步只读同账号探针（GET 本任务记录一致性核对 → GET 任务列表执行方归属证明，零写调用）确认来源主体属于本 worker 账号后，把来源主体声明为 chat 首帧 `actor_principal_id`，保留「谁发起」的审计归属；探针失败/无证据/来源即本 worker 会话主体时**不注入**（后端回落会话主体归属），绝不因探针失败使任务失败。跨账号恒不转发（C-5 反冒充设计终态）。注意：后端 `send_todo` 的 `source_principal_type` 缺省恒为 `agent`——人类桌面 web chat 的来源是 desktop 默认主体的真实 ID，转发与否由探针证据决定，不由来源形态字段决定。

### todos 派发、通知策略与主体通知（PN-D / PN-D2）

账号凭证形态（apiKey/jwt/persistentToken）的 worker 可向其他主体派发待办、读写主体通知策略、主动发送主体通知：

```java
// 派发待办：来源主体由后端固定为调用账号的人类默认主体，SDK 不发送来源主体
JsonNode task = worker.dispatchTodo(PrincipalClient.TodoCreate.of("p-target", "整理本周周报"));
// 完整形态：flowId/requestMode/expiresInSeconds(1..86400)/deliveryPolicy/idempotencyKey
worker.dispatchTodo(new PrincipalClient.TodoCreate("p-target", "整理本周周报",
        "flow-1", "agent", 3600, PrincipalClient.DELIVERY_QUEUE_UNTIL_ONLINE, "idem-1"));

// 通知策略读写（channels: desktop_ws/voice/inbox；quiet_hours HH:MM-HH:MM；限频 1..60/小时）
worker.principals().getNotificationPolicy("p-1");
worker.principals().updateNotificationPolicy("p-1",
        new PrincipalClient.NotificationPolicy(List.of("desktop_ws", "inbox"), "inbox", "23:00-07:00", 30));

// 主动发送主体通知（PN-D2，C-1 已收口）：sender 由后端从凭证账号解析，SDK 不发送来源主体
JsonNode notice = worker.sendNotice(PrincipalClient.NoticeCreate.of("p-target", "周报已整理完毕"));
// 完整形态：intent(info/reminder/task_result/ask/report)/channel(auto/desktop_ws/voice/inbox)/
//          title/ttlSeconds(1..31536000)/dedupKey/correlationId/deliverWhenOffline
worker.sendNotice(new PrincipalClient.NoticeCreate("p-target", "周报已整理完毕", "report",
        "inbox", "周报提醒", 3600, "notice-week-1", "corr-1", Boolean.TRUE));
```

- **派发登记与终态观察**：`dispatchTodo` 将返回的 taskId 记入内存派发登记（约束 10：仅最小执行状态，不落权威结果、重启不恢复）。后续 `task_result` 通知按 PN-A 对账 b 档更新本地终态缓存，`worker.dispatchedTodoStatus(taskId)` 只读观察；平台仍是执行与结果权威，零平台写调用。
- **通知无任务生命周期**：`sendNotice` 返回 201 即结束，**不登记本地派发状态、不参与 task_result 对账**（与 `dispatchTodo` 的关键区别）。跨账号审批、免打扰时段、目标频控（`max_notice_per_hour`）、`dedupKey` 幂等、通道选择全部由后端通知服务裁决，SDK 零本地策略叠加；`dedupKey` 重复时后端返回既有通知（同 notification_id），SDK 如实透传不做 at-most-once 承诺。
- **REST 通知面无 payload 字段（R-8 实证）**：后端 `ClientNoticeCreate` 不含 payload，`sendNotice(intent=task_result)` 发出的通知 `payload={}`，**不会触发 PN-A 对账 b 档**（b 档以 `payload.task_id` 为入口）。携带结构化 payload 的通知只有 S-14 调度 notice 与后端内部任务终态通知两条通道；如需经 REST 面发送携带 payload 的通知，需后端扩展 `ClientNoticeCreate`（2026-12-12 确认不扩展：终态对账以后端内部终态通知为准）。
- **通知错误语义**：403=跨账号审批未过（「跨账号通知需要目标主人确认」）/联系名单拒绝/主体已禁用；400=文本为空、intent/channel 不支持、ttl 越界、目标频控或创建限频；404=目标主体不存在。异常透传后端 detail，不自行编造。
- **错误语义**：409=幂等键冲突（同 key 不同内容）、403=派发准入拒绝（assistant 仅 owner 本人可派/跨账号审批）、400=目标无效/从未接入/`fail_if_offline` 离线；异常透传后端 detail，不自行编造。
- **tyac- 凭证边界（C-2）**：`/agents/client/principals/*` 不在后端 tyac- REST 白名单，tyac- 叠加形态调用 `principals()`/`dispatchTodo()`/`sendNotice()` 在本地直接抛出带指引的异常（零 HTTP 请求），不绕过、不换通道。后端已确认此为**设计原则而非临时限制**（授权动作由账号凭证发起，主体凭证只做执行），跨账号审批在任何形态下都生效。

### 边界（当前版本）

- tyac- 形态的 todos/policy/notices 可用性：后端倾向维持不扩展（C-2），文档按「设计口径」标注；首期真实验收用账号凭证形态（R-4）。
- 跨账号 agentbot 派发 todo：`actor_principal_id` 恒不转发（C-5 已定案为后端反冒充设计约束），审计经协同任务记录 `source_principal_type`/`source_principal_id` 追溯，执行会话消息级归属回落执行方主体。

## 任务执行与可靠性

### 数字人服务提供接口（Worker SPI）

```java
@FunctionalInterface
public interface WorkerTaskHandler {
    Object execute(CollaborationPlugin.TaskDispatch task, TaskProgress progress) throws Exception;
}

@FunctionalInterface
public interface TaskProgress { void report(JsonNode progress) throws Exception; }

public interface TaskReporter {
    void running(TaskDispatch task, JsonNode progress) throws Exception;
    void success(TaskDispatch task, Object result) throws Exception;
    void failure(TaskDispatch task, String error) throws Exception;
    default void cancelled(TaskDispatch task, String cancelRequestId) throws Exception { ... }
}
```

### TaskExecutor 可靠性语义

- **执行中状态前置回报**：先成功回报执行中（running）才执行任务，避免平台未接收状态时产生副作用；running 回报失败进入 `REPORT_UNKNOWN`，不执行任务，也不通过重跑补救。
- **幂等**：按 `task:<taskId>`（定时任务 `schedule:<runRecordId>`）去重；同版本重复下发不重复执行；注册表容量 1024，满时淘汰最旧终态记录。
- **终态回报**：success/failed/cancelled 回报失败进入 `REPORT_UNKNOWN`；连接就绪后 `flushUnknownReports()` 只补传回报，不重跑任务。cancelled 确认为 REST 反馈优先（`POST /api/v1/agents/client/collaborations/{taskId}/feedback`）、协同 WS `task.status` 兜底，详见 [execution-control.md](execution-control.md)。
- **对账**：重连后通过 `tasks.fetch_recent` 偏移量分页补拉（offset/limit/total），并经 `schedule_runs.fetch_recent` 补拉 schedule 离线取消（按 `cancel_request_id` 幂等）。只有平台明确为 `pending` 且未取消的任务会自动执行；`dispatched/acknowledged/running` 只对账不重放；平台终态用于校正本地状态；旧版本快照不会覆盖新版本。
- **取消**：携带版本与 cancelRequestId，旧版本取消拒绝、同请求幂等；未启动的任务直接撤销，已启动的任务经控制接口取消。取消早于任务注册时进入 **pending-cancel 登记**（有界 LRU），任务被接受时立即应用；配合**竞态三查**——本地启动入口、running 回报成功后开流前、执行成功后 success 回报前——覆盖注册与回报窗口内到达的取消（对照 Electron `_cancelRequests` 契约，详见 [execution-control.md](execution-control.md)）。
- `taskType == "primary"` 的任务直接执行处理器（handler），不经 TaskExecutor、无平台回报。

### 默认会话任务处理器

`AgentSessionTaskHandler` 按 flowId 缓存 `TaiyiAgent`，同 flow + session 串行；`dialogue_subtask` 校验 requestMode 与父子 run 关联，应用能力快照后执行，返回 `{session_id, run_id, text}`。

**默认 flow 兜底**：任务 payload 缺 `flow_id` 时，若配置了 `defaultFlowId(...)`（worker.yml `request.default-flow-id`），用兜底值补齐后执行，并写回任务对象使会话键、检查点与平台回报共用同一 flow 标识；`SERVER_DEFAULT` 哨兵在 start() 从 `/config default_flow_id` 解析（与 `TaiyiAgent` 无显式 flowId 时同源），`/config` 不可用或缺字段时保持缺失即失败，不猜测。payload 显式 `flow_id` 始终优先——兜底只补缺失，绝不改写平台派发。未配置兜底时维持原 fail-fast（`Agent session task requires flowId`）。

会话级任务控制（TaskControl）在注册回调时同步重放待定取消；chat 前无 run 可远程取消时仅置取消标记即可阻止启动，运行循环以 200ms 有界 await 轮询标记，准备窗口内到达的取消不会丢失。

### 平台驱动恢复（agent_loop.resume.v1）

DigitalWorker 订阅协同 WS 的 `agent_loop.resume_requested`，在虚拟线程中处理并回执（REST `POST /api/v1/run/checkpoints/{checkpoint_id}/resume-notification-ack` 优先，WS 帧 `agent_loop.resume_notification_ack` 兜底；回执真正送达后才抑制平台重投）：

1. worker 处于 PAUSED/OFFLINE → 回执 `ignored_stopped`；
2. 同 flow + session 已有执行在跑 → 回执 `already_running`（**WAITING 例外**：tool_suspend 冻结虽属执行中，但平台 resume 通知正是其唤醒源，继续走检查点匹配恢复）；
3. 查询平台可续跑检查点，按 `checkpointId + checkpointVersion` 精确匹配；无匹配 → 回执 `ignored_stale`；
4. 复用现有会话（当前 runId 与检查点不一致时回执 `ignored_stale`）或新建会话执行 `resume(checkpoint)`；
5. **仅在收到首个流事件后**回执 `accepted`（证明服务端已处理恢复首帧）；恢复失败不回执，由平台重投。

通知投递与 REST 兜底（`NotificationClient`）见 [collaboration.md](collaboration.md)。

### 工具挂起冻结（WAITING）与任务回报

工具声明 SUSPEND 后会话进入 WAITING（区别于用户 PAUSED，见 [execution-control.md](execution-control.md)）。worker 侧语义：

- **任务保持 RUNNING**：不回报 success/failure，等待平台在外部结果回填、检查点 ready 后下发 resume 通知恢复执行；冻结期间其余在途工具不被取消，迟到结果正常回传。
- **零平台进度（D4 定案）**：WAITING 期间不调用 `TaskProgress.report`，平台侧展示与普通长任务无异；等待事实仅经 `WorkerHook.onTaskWaiting(taskId, waitingCallIds)` 本地观察（每次冻结通知一次，观察者异常不影响任务执行）。
- **取消**：冻结任务的 cancel 会发起远端 cancel（服务端在取消检查点标记未完成调用），任务以取消结束，绝不回报 success。
- **重启对账**：对平台快照为 `running` 的 agent-session 任务，只读探查 `GET /run/tool-calls/waiting`；命中本会话则被动采纳为 WAITING 会话（`AgentSession.attachWaiting`，不开流、不重放挂起声明或回填、**收养时不回报任务状态**），等待平台 resume 通知在本实例恢复；探查失败仅告警留待下轮。收养会话被平台驱动到终态后由本实例回报结果（`task.finish` 幂等，绝不重执行）；收养会话被取消时只本地脱离，不重复取消平台任务。本地回填必须走 `TaiyiAgent.suspendedToolCalls()` / `externalToolResults()` 客户端形成平台审计，worker 不内置本地审批决策。

### 介入事项（attention）边界（AT 系列）

SDK 恒后台运行，介入申请与回执/通知的方向是形态不变量：**申请由 worker 发起，回执与审批通知必然发往人的桌面助理（desktop 主体）**，worker 自身服务账号收件箱不会收到自己的审批通知（后端 `approval_targets_for` 全分支落人类 desktop 主体）。当前跟随范围（D1=B，仅申请类）：

- **`request_user_action` 工具（AT-A）**：请用户本人完成登录/授权/扫码等只有本人能做的事，声明挂起完全复用 TS 挂起链路（冻结→平台审批通知→人工回执→恢复），attention 元数据 `{kind:"login",url}` 随 result 透传；`feature_flags.support_suspend != true` 时返回降级文案不挂起。**显式 opt-in 默认关**（`DigitalWorker.Builder.enableRequestUserAction()` / worker.yml `tools.request-user-action.enabled` / starter `taiyiflow.worker.request-user-action`）。不填写、不猜测账号密码验证码。
- **浏览器登录页只读探测（AT-B）**：`navigate`/`tabs_create`/`click` 后探测登录门，命中在返回文本追加系统提示引导模型调用 `request_user_action`；不自动挂起、不触发恢复动作，配置面见 [plugins.md](plugins.md)。
- **不跟随（知会类）**：attention REST 上报/结案面（A-1，tyac- 白名单不含且 headless 无前台门控语义）与会话终态 attention 知会（A-4）不实现；任务终态以平台 `task.*` 回报为权威，工具挂起审批通知由平台生成，SDK 不另造用户可见待办。

### 重连恢复轮

协同 WS 每次收到 `connection.ready`（含断线重连）时，DigitalWorker **先补传发件箱（flushReports），再触发重连恢复轮**：`AgentSessionTaskHandler.recoverDisconnectedSessions` 单飞防重入，为每个 DISCONNECTED 会话启动**独立阶梯驱动器**（S-12，镜像 Electron `_recoverScheduleRun`）：首轮立即探测，随后按 1/2/5/10/20/30×4 秒阶梯推进，共 10 轮；每轮续跑前先只读探测（`listResumable` 检查点 + 会话执行状态）——可用检查点即 `resume(checkpoint)` 续跑（waiting 检查点不重放，等平台 resume 通知唤醒）；检查点未落（后端断连后 ~2s 安全点写入）则等下一阶梯；探测/查询失败不计轮（同阶梯退避，连续失败超阶梯长度才放弃）。放弃仅本地收尾（interrupt → INTERRUPTED，execute() 回报 cancelled），**绝不向平台发 cancel**——平台 run 可能仍在执行且保持权威（约束 8）；确定性服务端终态由 core AUTO 恢复路径对账，MANUAL 下阶梯持续探测直到检查点出现或轮次用尽，绝不发明假终态。重连与平台 resume 通知同属显式外部触发，MANUAL 恢复策略下同样生效。per-checkpoint 租约锁与 60s 建流超时见 [execution-control.md](execution-control.md)。

### 定时任务执行语义（S 系列）

`taskType == "schedule"` 的任务在 `AgentSessionTaskHandler` 中的专属语义：

- **metadata 消费（S-8）**：对话型 schedule 任务消费 `metadata.reasoning/model` 与顶层 `request_mode`、`timeout_seconds`（`chat(String)` 会丢弃这些字段，故走专用 `scheduleChatRequest`）。
- **command 模式（S-9）**：`request_mode == "command"` 的任务不经模型，经 `ScheduleCommandExecutor` SPI 执行；默认执行器由 `DigitalWorker` 用独立 `ShellPlugin` 实例构建（复用沙盒目录 + 命令白名单 + 危险命令守卫，D3 定案）；未启用内置工具或无 workspace 时保持默认拒绝执行器——command 任务显式失败而非静默到达模型。
- **超时预算（S-10）**：按 `timeout_seconds`（缺省 300s）计时；到期仅中断**本地** run（绝不 cancel 平台任务，冻结中的 run 不中断），抛 `TaskTimeoutException` → TaskExecutor 回报 `status=timeout`（携带 `duration_ms`）。
- **结果摘要与耗时（S-11/S-13）**：终态 result 携带 `text/summary/duration_ms`——summary 取**末段** assistant 消息、剥离 think 推理块、≤100 字（`StreamEvent.isSplitAssistantMessage` 协议层分段；无分段事件时回落全文）；D-RESULT-THINK 修复后 run() 与收养终态两处统一剥离，防 task_result 通知外泄推理。
- **取消（SC 系列）**：`schedule_task.cancel` 以 `run_record_id` 为锚点，接线 `TaskExecutor.scheduleCancel`；离线取消经 `schedule_runs.recent` 补投消费，按 `cancel_request_id` 幂等。终态回报走协同 WS `task.*` 事件（`PlatformTaskReporter` WS 优先 + 未接线回退 REST），详见 [collaboration.md](collaboration.md)。

### 单实例约束

同一 workerId 只部署一个容器副本，由容器平台负责心跳检测、故障摘除和快速拉起。SDK 不实现主备、选举或隔离（fencing）协议。容器重启后的跨进程恢复以平台任务、执行轮次/检查点（run/checkpoint）和已接收结果为权威；状态不明保持 `REPORT_UNKNOWN` 等待人工处理。

## 审批

默认 `ApprovalChannel.PLATFORM`：写操作进入审批，只读直接放行。

权限决策先经 `PermissionGate`（由 `permissionSettings`/`permissionPolicy` 构造，规则/类别/写确认/浏览器模式语义见 [hooks.md](hooks.md)）：ALLOW/DENY 直接生效（DENY 携带 reason 回传模型），**仅 ASK 才进入审批通道**：

- **PLATFORM**：需要显式 `approvalHandler`（PermissionHook）对接真实审批服务；未配置时需要审批的工具失败关闭。处理器必须返回 ALLOW 或 DENY（不允许 ASK 作为终局）。
- **LOCAL_CALLBACK**：必须同时配置 `approvalAudit`；本地 ALLOW/DENY 只有在平台审计完成后才返回工具执行链。
- 审批等待超时（默认 300s）返回显式 timeout 结果（≠DENY），提示模型换方案。

```java
@FunctionalInterface
public interface ApprovalAudit {
    CompletableFuture<Void> record(String sessionId, ToolCall toolCall, PermissionHook.Decision decision);
}
```

> DigitalWorker 没有 approve/deny 公开方法；会话级人工裁决（approve/deny）属于 TaiyiAgent 场景，见 [hooks.md](hooks.md)。

## 受控子任务（run_subtask）

DigitalWorker 为默认智能体会话注册 `run_subtask` 工具，支持单 prompt 和 `subtasks` 批量：

| 参数 | 默认 | 说明 |
|------|------|------|
| `subtasks` | 缺省时把 arguments 本身当单个子任务 | 数组元素为 prompt 字符串或对象 |
| `prompt` | 必填（子任务对象） | 子任务指令 |
| `wait_for_completion` | true | 远端子任务传 false 进入分离式（detached）：创建后立即返回；本地执行恒等待 |
| `serial` | false | true 时并行度强制 1 |
| `max_parallelism` | min(子任务数, 本地上限) | 本地上限默认 4（`subtaskMaxParallelism`）；服务端 `max_parallelism_subtask` 只收紧（0 禁用本工具供应） |
| `request_mode` | 继承父级 | 只能保持或降级 agent → plan → ask，提权拒绝 |
| `flow_id` / `target_client_id` / `target_device_id` | 子项 → 顶层 → 父上下文/本机 | 投递目标 |
| `delivery_policy` | `local_default` | 本机任务复用 TaskExecutor 的完整可靠性链路 |
| `timeout_seconds` | 300 | 上限默认 3600（`subtaskTimeout` 1h） |

约束：子任务数上限默认 16（`subtaskMaxTasks`）；父执行轮次（run）必须已持久化；`ask`/`plan` 模式在钩子（Hook）和接管（takeover）前拒绝写工具；未列入 `available_tools` 的工具直接失败；批量结果按输入索引聚合，单项失败不抹掉其他结果。

每个子任务先通过 `POST /api/v1/agents/client/collaborations` 创建平台记录再投递；创建响应丢失时按父 run、幂等键和 child 标识查询平台对账，不直接重复创建。父运行取消或超时先调用平台取消（携带 request_id 与 expected_version），再补充本机取消。

发起方投递前可用 `worker.clientDirectory()` 查询目标：`onlineDesktops()`（`GET /agents/client/online-desktops`，返回 `{online, connections[]}`）列出在线连接，**须过滤 `can_receive_task == false` 的连接**（如 dialogue 语音连接）再选择 `target_client_id`/`target_device_id`；`principals()`（`GET /agents/client/principals`）列出当前凭证可见的协同主体。

取消契约（与 Electron 一致，详见 [execution-control.md](execution-control.md)）：远程等待中的子任务**禁止发起方本地 PATCH 终态**（服务端受理取消时幂等跳过，仅本地执行的任务由执行方 PATCH 确认）；创建 REST 窗口内到达的取消在创建返回后立即对平台任务补发取消、本地不再启动；等待终态的轮询可被取消立即中断，不等轮询间隔耗尽。

分离式（detached）子任务（与 Electron 对齐）：`delivery_policy` 非本机（如 `remote`）且 `wait_for_completion=false` 时，创建平台任务后立即返回带 `detached: true`、平台当前状态与 child/source 标识的结果，不轮询终态；创建响应丢失仍走平台对账。detached 任务不挂入父执行取消链，父取消或 SDK 关闭不会取消其平台任务，后续由平台执行与对账。`wait_for_completion` 支持子项覆盖顶层（仅显式布尔 false 关闭等待）；本机任务无论该参数如何都等待终态。批量统计中 detached 视为已受理成功。

发布时冻结能力快照：工具、请求的技能、MCP 服务器名称、模型（model）及推理/搜索/知识库（reasoning/search/knowledge）配置；快照不包含 MCP 环境变量、URL 凭证或访问令牌。子任务首帧继承快照中的 model 等配置，恒不传 `execution_mode`。接收端按名称通过服务提供接口（SPI）获取当前身份可用的 MCP 配置并再次过滤：

```java
DigitalWorker worker = DigitalWorker.builder()
    // ...必填配置
    .subtaskMcpResolver((flowId, serverNames) ->
        mcpRegistry.configsFor(flowId, serverNames)) // 返回 ObjectNode：serverName -> 后端 MCP 配置
    .build();
```

## 生态 REST 配套

门面另提供一组薄 REST 客户端（`TaiyiAgent` 同名方法均可用）：

| 客户端 | 端点 | 用途与语义 |
|--------|------|-----------|
| `intentions()` | `GET /agents/flows/{flow}/runs/{run}/intention`、`.../messages/{message}/intention` | 流关闭后兜底补查意图记录（`relation_questions` 等）；无记录（404）返回 null，403 等其余错误照常抛出 |
| `quotaCredits()` | `GET /quotas/usage/current`、`POST /quotas/check`、`GET /credits/balance`、`POST /credits/check` | 发起对话前预检配额/积分，避免耗尽后才发现。**4003 是 WS 关闭码**（quota_session_exceeded/入口拒绝类），不是 HTTP 状态码；预检响应 `passed`/`pass` 为权威 |
| `probes()` | `GET /health`、`GET /api/health_check`（均免鉴权、无 `/api/v1` 前缀）、`GET /api/v1/version`（需登录） | 容器对外部依赖（平台）的存活/就绪探测与版本核对；SDK 自身仍不暴露 HTTP 端口 |
| `agentApps()` / `agentPlugins()` | `GET /agents/agent-apps`、`GET /agents/plugins` | 只读目录查询（installed_only/offset/limit、terminal_type 等过滤）；安装/卸载/启停属桌面生命周期操作，容器不提供 |

`release.push` 协同事件为**桌面升级推送**（download_url/delivery_id/version/force_update 等，Electron 转主进程更新器）。容器形态**收而不报**：事件进入未处理分支仅记 debug 日志，不下载、不执行、不回报；容器升级由镜像发布与容器平台负责。

知识库运维端点（`POST /knowledge/documents/{id}/import` 重试、`GET /knowledge/documents/{id}/parse-record` 解析记录）仅当数字人承担知识运维职责时按需经 `RestClient` 调用，SDK 不默认封装：两者要求非空角色列表，**服务账号角色恒为空、必然 403（fail-closed 属预期）**，且依赖服务端 Milvus 启用。

## 观测：WorkerHook 钩子

```java
public interface WorkerHook {
    default void onReady(DigitalWorker worker) {}
    default void onTaskStart(CollaborationPlugin.TaskDispatch task) {}
    default void onTaskFinish(CollaborationPlugin.TaskDispatch task, TaskExecutionState state) {}
    default void onTaskWaiting(String taskId, java.util.List<String> waitingCallIds) {} // tool_suspend 冻结，本地观察
    default void onNotification(com.fasterxml.jackson.databind.JsonNode delivery) {} // PN-A：通知投递原文观察
    default void onError(String stage, Throwable error) {}   // stage: start / task / report-outbox / notification / task-result-reconcile / credential / license
    default void onStop() {}
}
```

钩子（Hook）异常被隔离（仅告警日志），不影响任务结果。可接日志、指标或追踪系统；日志不得包含令牌或完整业务结果。

### 通知接收与 task_result 只读对账（PN-A）

- 所有 `notification.deliver` / `notification.recent` 投递经 `onNotification(delivery)` 观察，入参为平台投递 payload 原文（`notification_id/delivery_id/sender_principal_id/sender_kind/sender_display_name/intent/payload/title/content/...`）；ack 由插件在 Hook 之前自动发出，Hook 抛错走 `onError("notification", …)`，不影响其余 Hook 与对账。
- `connection.ready` 后自动 `fetchRecentNotifications(50, null)` 补拉离线期间未读投递（`unread_only=true`；插件按 delivery_id 去重，并沿 `next_cursor` 自动翻页到最新一条）。
- `intent=task_result` 且 `payload.task_id` 命中本 worker 执行注册表时，发起且仅发起一次只读 `GET /api/v1/agents/client/collaborations/{task_id}`（按 task_id+status 去重；GET 失败进入 60s 短冷却，不重试风暴、不影响 ack）。平台终态与本地不一致仅告警 + `onError("task-result-reconcile", …)`，**不取消、不重放、不改写本地执行**（约束 8）；未知 taskId 零平台调用。零 Hook 默认配置下对账仍工作。

## 记忆、产物与工作区（workspace）边界

- `worker.memories()` / `worker.files()` 使用平台 REST，统一支持 401 换牌重试。
- 本地产物经 `worker.uploadArtifact(flowId, sessionId, path)` 上传。
- 工作区（workspace）只保存 instance_id、最小运行标识和临时文件，**不保存权威业务结果、工具结果或长期任务历史**。
- `state-dir` 与工作区、凭证目录分离，仅保存有界的瞬态补传发件箱（Outbox）。

## 可选工具与 SKILL 供应

配置化入口的 `tools.*` 默认全部关闭。技能开启后，worker 为每个 flow 的 TaiyiAgent 注入同一个供应器，并注册 `skill_list/skill_fetch/skill_create/skill_upload/skill_delete`；默认工作区技能目录为 `<workspace>/.snz1dp/skills`，user/compat 目录只有显式配置才扫描。平台技能默认关闭，缓存按认证主体、flow、session、技能与版本隔离。

技能正文属于不可信提示内容，不会扩大工具清单、审批、沙盒、网络、环境变量或子任务权限；`requires_env` 只报告缺失变量名。写技能工具仍经过 PermissionHook，首帧和恢复只复用技能快照，不把正文写入 command_payload 或长期结果库。配置化运行时当前只接受 `skills.sync-mode=DISABLED`，不会自动安装远端技能。技能目录、frontmatter、来源覆盖、显式选择和完整 Java 示例见[技能配置与供应](skills.md)。

浏览器是 optional 模块，未启用时 `DigitalWorker` 不链接浏览器类；启用 HEADLESS/REMOTE_CDP 后才由 `DigitalWorkerMain` 创建注册器。浏览器瞬态状态不进入 Outbox，也不作为平台任务恢复依据。完整键树与容器要求见 [deployment.md](deployment.md)。

## 配置化启动（worker.yml）

除编程式构建器（Builder）外，可用 YAML 配置 + 容器入口启动，完整键树见 [deployment.md](deployment.md)：

```bash
./mvnw -pl taiyiflow-sdk-worker -am package
java -cp 'taiyiflow-sdk-worker/target/*-all.jar:build/adapters/*' \
  io.taiyiflow.sdk.worker.DigitalWorkerMain --config deploy/worker.yml
```

配置路径也可通过 `TAIYIFLOW_WORKER_CONFIG` 环境变量或 `taiyiflow.worker.config` 系统属性指定。

底层协同插件的任务幂等执行与平台回报示例见 `CollaborationExample`。