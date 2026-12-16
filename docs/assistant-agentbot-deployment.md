# assistant / agentbot 主体部署指南

本文说明如何把一个 Java 数字人（`DigitalWorker`）以**后台数字助理（assistant）**或**智能体机器人（agentbot）**主体的身份部署上线，包括主体准备、**接入凭证（`tyac-`）的签发**、worker 配置、上线验证，以及凭证轮换与排障。

如果你只需要以人类账号或服务账号身份在线、不需要主体身份，请直接看 [digital-worker.md](digital-worker.md) 的「身份与认证」和 [deployment.md](deployment.md)，本文不重复。

## 两种主体怎么选

| | `assistant` 后台数字助理 | `agentbot` 智能体机器人 |
|---|---|---|
| 归属 | owner 本人账号，每人一个 | 服务账号，按 flow 区分 |
| 主体 id | 由账号确定性生成 | 由账号加 flow 确定性生成 |
| 谁签发凭证 | **owner 本人**经自助端点签发 | **管理员**经管理面签发 |
| 谁能派发 todo | 仅 owner 本人 | 同账号来源，或名单允许的跨账号来源 |
| 跨账号派发 | 恒需目标账号的人审批（挂起本次调用） | 需目标配置审批规则，否则直接拒绝 |
| 汇报对象 | 自动回填为 owner 的桌面默认主体 | 代表人形态为被服务人；独立服务形态回落派活人或部门负责人 |
| 默认联系策略 | 允许 owner 与自身 | 代表人形态同 owner 放行；独立服务形态**默认拒绝一切外来联系** |
| 典型场景 | 每个人自己的数字助理，跟着人的账号走 | 团队共享的机器人，代表某个人或某个部门干活 |

主体由平台登记与治理，**SDK 不创建也不改写主体**。worker 只能通过持有某个主体的接入凭证，以该主体身份上线。

## 部署总流程

```mermaid
flowchart TD
    A["1. 确认功能开关已开启"] --> B["2. 准备主体：查出或创建 principal id"]
    B --> C["3. 签发 tyac- 接入凭证，明文只返回一次"]
    C --> D["4. 凭证经环境变量注入 worker"]
    D --> E["5. 启动 worker，等待 connection.ready"]
    E --> F["6. 核对 principalId 与平台在线归属"]
    F --> G["7. 从账号侧派发 todo 验证全链路"]
```

顺序不能颠倒：**主体必须先存在，凭证才能签发；worker 必须先上线一次，平台才允许向它派发 todo**（目标主体从未接入过时，派发会被拒绝）。

第 3–4 步可以合并：桌面端协同设置的助理凭证区块可以直接**导出部署配置**，得到一份含两段凭证（一次性部署票据 + tyac- 接入凭证）的 `taiyiflow-worker.yml` 与配套的 `taiyiflow-worker.secrets.json`，无需手工签发再注入环境变量，见下文[配置文件启动](#配置文件启动)。

## 前置条件

- 后端已开启协同主体功能开关 `TAIYIFLOW_FEATURE_AGENT_PRINCIPALS=true`。未开启时所有主体端点返回 403，detail 为「协同主体功能未开启」，响应头带错误码 `agent_principals_disabled`。
- 已有可用的**账号凭证**用于调用管理面或自助端点。两种调用形态：
  - **直连后端**：请求头 `X-Credential-Userid` 与 `X-Credential-Username`。
  - **经融合网关**：`Authorization: Bearer <会话令牌>`，身份由网关注入 `X-Credential-*`。
- 目标 flow 存在，且你已知道它的 flow id（agentbot 主体按 flow 区分）。
- 运行时为 Java 21 或更高（数字人使用虚拟线程）。构建方式见 [deployment.md](deployment.md)。

下文 curl 中的 `{API}` 代表 `{origin}/api/v1`（直连）或 `{网关业务通道}/api/v1`（经网关，例如 `http://localhost/taiyi/composer/api/v1`）。

## 第一步：准备主体

### 查出已有主体

先用账号凭证列出可见主体，确认目标主体是否已存在：

```bash
# 自助端点：返回我的桌面、我的助理，以及名单允许我联系的 agentbot（停用的不返回）
curl -sS -H "X-Credential-Userid: 100002" -H "X-Credential-Username: zhangsan" \
  "{API}/agents/client/principals"

# 管理面：可按 kind / owner / flow / 状态筛选，需要管理角色
curl -sS -H "X-Credential-Userid: 100000" -H "X-Credential-Username: root" \
  "{API}/agent-principals?kind=agentbot&status=active"
```

响应形如 `{"data": [...], "total": n}`，每个主体含 `id`、`kind`、`owner_user_id`、`flow_id`、`status`、`credential_status`（`issued` / `hint` / `issued_by` / `issued_at`）与 `online_summary`。

> 自助列表**不带**连接明细。判断某个主体当前是否在线，以管理面 `GET /agent-principals/{id}` 的 `online_summary` 为准。

### 主体 id 可以本地预计算

平台的主体 id 是确定性的 UUID v5，输入为 `agent-principal:<kind>:<账号>:<后缀>`，命名空间取 URL 命名空间：

| kind | 后缀 | 示例输入 | 结果 |
|---|---|---|---|
| `assistant` | 空 | `agent-principal:assistant:100000:` | `8f6125ac-f493-5d87-87a3-11d51a98c54b` |
| `agentbot` | flow id（无 flow 时为空） | `agent-principal:agentbot:100002:cc0d4d2f-bb23-49e0-9166-e9c9700ec361` | `e6d38ff9-99ea-5550-9dc4-1b998bca184b` |

```bash
python3 - <<'PY'
from uuid import NAMESPACE_URL, uuid5
def principal_id(kind, user, suffix=""):
    return str(uuid5(NAMESPACE_URL, f"agent-principal:{kind}:{user}:{suffix}"))
print(principal_id("assistant", "100000"))
print(principal_id("agentbot", "100002", "cc0d4d2f-bb23-49e0-9166-e9c9700ec361"))
PY
```

这意味着**部署前就能知道 worker 会归属哪个主体**，不必先查列表。平台数据始终是权威，预计算值用于核对，不一致时以平台返回的 `id` 为准。

### 创建主体

assistant 主体在部分后端链路中会被惰性创建，但部署时应通过管理面**显式创建**，避免依赖隐式行为。管理面创建需要角色 `taiyicomposer_agent_principal_manager` 与 `taiyicomposer_agent_principal_manager_add`。

**创建 assistant**（每人一个，不需要 flow、不接受服务对象与部门）：

```bash
curl -sS -X POST "{API}/agent-principals" \
  -H "Content-Type: application/json" \
  -H "X-Credential-Userid: 100000" -H "X-Credential-Username: root" \
  -d '{
    "kind": "assistant",
    "owner_user_id": "100000",
    "display_name": "张三的数字助理"
  }'
```

**创建 agentbot**（服务对象与所属部门**二选一**，恰好一个）：

```bash
# 代表人形态：served_user_id 非空，汇报对象为被服务人
curl -sS -X POST "{API}/agent-principals" \
  -H "Content-Type: application/json" \
  -H "X-Credential-Userid: 100000" -H "X-Credential-Username: root" \
  -d '{
    "kind": "agentbot",
    "owner_user_id": "100002",
    "served_user_id": "100002",
    "flow_id": "cc0d4d2f-bb23-49e0-9166-e9c9700ec361",
    "display_name": "周报机器人",
    "reachability": { "channels": ["desktop_ws", "inbox"], "preferred_channel": "auto", "max_notice_per_hour": 60 }
  }'

# 独立服务形态：改用 department_id，默认拒绝一切外来联系，需另行配置联系名单
#   "department_id": "dept-01", "department_path": "/研发中心"
```

创建时的约束：

| 情况 | 结果 |
|---|---|
| 相同类型、账号与 flow 的主体已存在 | 409「相同类型、账号和应用的主体已存在」 |
| agentbot 同时传或都不传 `served_user_id` 与 `department_id` | 400「智能体机器人须在服务对象与所属部门中二选一」 |
| 非 agentbot 传 `served_user_id` / `flow_id` / `department_id` | 400 |
| 非 desktop 传 `client_type` | 400 |
| `owner_user_id` 与 `principal_user_id` 不一致 | 400 |
| `status` 不是 `active` / `disabled` | 400 |
| `max_notice_per_hour` 不是 1–60 的整数 | 400 |
| `channels` 含 `desktop_ws` / `voice` / `inbox` 之外的值 | 400 |

删除主体前必须先停用：先把 `status` 更新为 `disabled`，再调 `DELETE /agent-principals/{id}`，否则 409。

## 第二步：签发接入凭证（tyac-）

### 端点矩阵

两类主体走**不同**的签发通道，这是后端的设计约束，不是配置问题：

| 操作 | assistant | agentbot |
|---|---|---|
| 首次签发 | 自助 `POST /agents/client/principals/{id}/credential` | 管理面 `POST /agent-principals/{id}/credential` |
| 重置 | 自助 `POST /agents/client/principals/{id}/credential/reset` | 管理面 `POST /agent-principals/{id}/credential/reset` |
| 查询状态 | 自助 `GET /agents/client/principals/{id}/credential` | 管理面 `GET /agent-principals/{id}` 的 `credential_status` |
| 所需身份 | owner 本人账号凭证，**不需要角色** | 管理角色 `taiyicomposer_agent_principal_manager` 加 `..._modify` |

三条硬性规则：

- **assistant 的凭证只能由 owner 本人签发。** 自助端点校验 `owner_user_id` 等于调用者且 `kind=assistant`；不是自己的助理一律按 404「协同主体不存在」处理。
- **agentbot 的凭证只能由管理侧签发。** 用自助端点签 agentbot 会返回 400「仅后台数字助理的接入凭证由本人签发」；用管理面首次签发接口签 assistant 会返回 400「仅智能体机器人主体可由管理侧签发接入凭证」。
- **管理面的重置接口可以代管两类主体。** owner 丢失账号凭证时，管理员可代为重置 assistant 凭证。

### 签发 assistant 凭证

```bash
# owner 本人调用，id 用第一步查到或预计算的主体 id
curl -sS -X POST "{API}/agents/client/principals/8f6125ac-f493-5d87-87a3-11d51a98c54b/credential" \
  -H "X-Credential-Userid: 100000" -H "X-Credential-Username: root" \
  -H "Content-Type: application/json" -d '{}'
```

### 签发 agentbot 凭证

```bash
# 管理员调用
curl -sS -X POST "{API}/agent-principals/e6d38ff9-99ea-5550-9dc4-1b998bca184b/credential" \
  -H "X-Credential-Userid: 100000" -H "X-Credential-Username: root" \
  -H "Content-Type: application/json" -d '{}'
```

### 响应与明文

两个端点返回同一结构：

```json
{
  "principal_id": "e6d38ff9-99ea-5550-9dc4-1b998bca184b",
  "token": "tyac-<64 位随机十六进制，仅此一次返回>",
  "issued_by": "100000",
  "issued_at": "2026-12-16T00:06:15+08:00"
}
```

- **明文 `token` 只在签发或重置时返回这一次。** 平台只保存它的 SHA-256 哈希，之后任何查询都只能看到掩码提示（`credential_status.hint`，前 12 个字符）。丢失明文只能重置，不能找回。
- 格式固定为 `tyac-` 前缀加 64 位随机十六进制，全长 69 字符。SDK 侧会校验前缀，不符直接抛 `IllegalArgumentException`，且异常文案不含凭证内容。
- 签发与重置都会写入审计事件（`agent_principal.credential_issued` / `agent_principal.credential_reset`），记录操作人与掩码提示。
- 建议签发后立即落盘到工作区之外的凭证目录，权限 0600：

```bash
umask 077
printf '%s' "$TOKEN" > /var/lib/taiyiflow-credentials/principal.cred
```

### 查询凭证状态

```bash
# assistant：owner 本人
curl -sS -H "X-Credential-Userid: 100000" -H "X-Credential-Username: root" \
  "{API}/agents/client/principals/8f6125ac-f493-5d87-87a3-11d51a98c54b/credential"
# → {"principal_id":"...","issued":true,"hint":"tyac-5c83def","issued_by":"100000","issued_at":"..."}
```

`issued` 为 `false` 说明尚未签发；`hint` 可用来确认手里拿的是哪一版凭证。

### 签发常见错误

| 状态码 | detail | 原因 |
|---|---|---|
| 400 | 仅后台数字助理的接入凭证由本人签发 | 用自助端点签 agentbot |
| 400 | 仅智能体机器人主体可由管理侧签发接入凭证 | 用管理面首次签发接口签 assistant |
| 400 | 仅 Agent 主体持有接入凭证 | 对 desktop 主体签发或重置 |
| 403 | 权限不允许 | 管理面调用者缺少 `taiyicomposer_agent_principal_manager` 或 `..._modify` 角色 |
| 403 | 协同主体功能未开启 | 后端未打开 `TAIYIFLOW_FEATURE_AGENT_PRINCIPALS` |
| 404 | 协同主体不存在 / 主体不存在 | id 错误，或自助端点调用者不是该助理的 owner |
| 409 | 已签发过接入凭证，请使用重置（自助）<br>该主体已签发过接入凭证，请使用重置（管理面） | 首次签发接口只能签一次，改用重置端点 |

## 第三步：部署 worker

### 基础凭证从哪来

tyac- 凭证**不是**独立的认证形态，而是叠加在基础凭证之上的主体凭证。基础凭证不由本 SDK 签发，需从平台侧获取：

| 基础凭证形态 | 怎么来 | 适合 |
|---|---|---|
| `API_KEY` / `JWT` | 平台运维在网关侧注册调用身份（Dashserv Consumer）并映射到应用后发放；SDK 侧填 `WorkerAuth.apiKey(...)` 或 `WorkerAuth.jwt(...)` | 常驻的数字人容器，无需换牌，收到 401 无法自动刷新 |
| `PERSISTENT_TOKEN` | 真人账号首次登录后由平台签发，或由管理后台为指定账号签发；配合 `deviceId` 走 `/xeai/sso/salt` → `/xeai/sso` 换发短期会话令牌 | 需要以真人账号身份长期在线，重启无需重新登录 |
| `SSO_TICKET` | 桌面端「导出部署配置」或「部署到后台」时用当前登录会话换取的**一次性部署票据**；Worker 首次启动用它换取会话令牌，并申请这个实例自己的持久令牌保存下来 | 桌面端导出的部署配置（见[部署票据：`SSO_TICKET`](#部署票据sso_ticket)） |

三点必须注意：

- **使用 `PERSISTENT_TOKEN` 或 `SSO_TICKET` 时，`auth-base-url` 要写到身份服务的 `/xeai`**（例如 `http://localhost/xeai`）。SDK 只在该地址后拼接 `/sso/salt`、`/sso`、`/logged/persistent_token`，`/xeai` 挂在任意上级目录下都可以写；不配置时使用 `base-url` 源站下的 `/xeai`，而不在业务通道 `/taiyi/composer` 之内。配错会导致换牌 404。
- **`persistentToken` 与 tyac- 接入凭证可以叠加。** 未叠加 tyac- 的 `persistentToken` 是真人账号形态，后端会拒绝人类账号自报 assistant 或 agentbot，SDK 也在建连前抛 `IllegalArgumentException`；叠加 tyac- 后按 `assistant` 握手，`human_account` 判定让位于主体声明。以主体身份上线时三种基础凭证任选其一，再叠加 tyac-。
- **`persistentToken` 与 `device-id` 成对，且必须是签发时绑定的**，不能事后更换，否则换牌签名校验失败。`SSO_TICKET` 不受此限：它的 `device-id` 可省略，由 SDK 生成并随申请到的持久令牌一起保存。

各类基础凭证的完整形态、换牌流程与存储要求见 [gateway-authentication-handbook.md](gateway-authentication-handbook.md)。

叠加后的传输方式：基础凭证走 `Authorization: Bearer`，tyac- 凭证走**独立请求头** `X-Taiyi-Principal-Credential`，由网关透传、后端优先消费。它绝不进 URL query。

### 编程式构建

```java
// assistant 主体：tyac- 形态的握手 client-type 默认就是 assistant，无需显式设置
DigitalWorker assistant = DigitalWorker.builder()
    .baseUrl(baseUrl)
    .auth(WorkerAuth.apiKey(apiKey).withPrincipalCredential(principalCredential))
    .identity(WorkerIdentity.of("assistant-worker-1", "张三的数字助理"))
    .workspace(Path.of("/var/lib/taiyiflow/worker"))
    .stateDir(Path.of("/var/lib/taiyiflow/runtime-state"))
    .identityValidator(identityValidator)      // 必填：第三方身份校验
    .defaultFlowId(flowId)                     // 与主体绑定的 flow 保持一致
    .build();

// agentbot 主体：握手 client-type 显式声明为 agentbot
DigitalWorker bot = DigitalWorker.builder()
    .baseUrl(baseUrl)
    .auth(WorkerAuth.apiKey(apiKey).withPrincipalCredential(principalCredential))
    .identity(WorkerIdentity.of("agentbot-worker-1", "周报机器人"))
    .workspace(Path.of("/var/lib/taiyiflow/worker"))
    .identityValidator(identityValidator)
    .collaborationClientType("agentbot")
    .defaultFlowId(flowId)
    .build();
```

要点：

- `withPrincipalCredential(...)` 可叠加在 `apiKey` / `jwt` / `persistentToken` 任意一种之上，底层凭证的认证与 401 换牌语义完全不变。
- **主体归属由凭证裁决，不由自报值决定。** 后端凭 tyac- 建连时，强制把连接的 client_type 改写为主体自身的 kind。所以即便自报与实际不符，也不会改变归属，只影响语义。
- 会话归属自动注入就绪确认的主体 id，`worker.principalId()` 返回该值（就绪前为 null）。显式配置 `principalId(...)` 时以配置优先。
- 未叠加 tyac- 的 `persistentToken` 是真人账号形态，**不允许**自报 assistant 或 agentbot，SDK 会在建连前抛 `IllegalArgumentException`。叠加 tyac- 后按 `assistant` 握手，不再受此限制。

### 配置文件启动

```yaml
base-url: http://gateway/taiyi/composer
auth:
  type: API_KEY
  token-secret: TAIYIFLOW_API_KEY                      # 环境变量名，不是令牌本身
  principal-credential-secret: TAIYIFLOW_PRINCIPAL_CREDENTIAL
identity:
  worker-id: agentbot-worker-1
  display-name: 周报机器人
  role: COLLABORATION_WORKER
  abilities: []
workspace: /var/lib/taiyiflow/worker
state-dir: /var/lib/taiyiflow/runtime-state
request:
  default-flow-id: cc0d4d2f-bb23-49e0-9166-e9c9700ec361
extensions:
  identity-validator: your.platform.PlatformWorkerIdentityValidator
```

```bash
export TAIYIFLOW_API_KEY='...'
export TAIYIFLOW_PRINCIPAL_CREDENTIAL='tyac-...'   # 由容器 Secret 注入

java -cp 'taiyiflow-sdk-worker/target/*-all.jar:build/adapters/*' \
  io.taiyiflow.sdk.worker.DigitalWorkerMain --config deploy/worker.yml
```

三条配置纪律：

- 凭证**不得写入 `worker.yml` 明文**。配置文件里写 `*-secret` 的是**环境变量名**；也可以用 `auth.secrets-file` 引用一个独立的明文凭证文件（两者互斥，见下文）。未知键会直接导致启动失败（`Unknown configuration field`），这正是为了防止内联的凭证被静默忽略。
- 配置化入口没有 `collaboration-client-type` 键，握手 client-type 按认证形态取默认（tyac- 形态为 `assistant`）。需要精确自报时用编程式 Builder；不影响归属。
- 容器部署为单副本、`--restart always`、Recreate 更新策略。同一 workerId 只运行一个实例，详见 [single-instance-container.md](single-instance-container.md)。

YAML 里的键名一律 kebab-case，枚举值（`auth.type`、`identity.role` 等）一律**大写**。配置化入口同样支持 `PERSISTENT_TOKEN` 叠加 tyac-：

```yaml
base-url: https://gateway.example.com/taiyi/backend
# auth-base-url 须写到身份服务的 /xeai；/xeai 挂在任意上级目录下均可
auth-base-url: https://gateway.example.com/xeai
auth:
  type: PERSISTENT_TOKEN
  token-secret: TAIYIFLOW_INITIAL_PERSISTENT_TOKEN        # 持久令牌所在的环境变量名
  device-id: 0123456789abcdef0123456789abcdef             # 必须是签发持久令牌时绑定的 device-id
  credential-file: /var/lib/taiyiflow-credentials/credentials.enc
  key-file: /var/lib/taiyiflow-credentials/credentials.key
  principal-credential-secret: TAIYIFLOW_PRINCIPAL_CREDENTIAL
identity:
  worker-id: 3f2a9c1e-1111-4222-8333-444455556666        # 与主体 id 一致
  display-name: "研发助理"
  role: COLLABORATION_WORKER
workspace: /var/lib/taiyiflow/worker
state-dir: /var/lib/taiyiflow/runtime-state
extensions:
  identity-validator: your.platform.PlatformWorkerIdentityValidator
```

```bash
export TAIYIFLOW_INITIAL_PERSISTENT_TOKEN='...'
export TAIYIFLOW_PRINCIPAL_CREDENTIAL='tyac-...'
```

`credential-file` 与 `key-file` 是 SDK 自己维护的**加密**凭证存储（换牌后轮换的持久令牌写回这里），必须位于工作区之外，与上面两个明文环境变量不是一回事。

#### 凭证文件引用：`auth.secrets-file`

不便于注入环境变量时（例如桌面端导出的部署配置），可以用 `auth.secrets-file` 指向一个部署方提供的**明文** JSON 文件，两段凭证都放在里面：

| 文件内容的键 | 含义 | 与之互斥的配置键 |
|---|---|---|
| `token` | 基础凭证明文（`PERSISTENT_TOKEN` 时为持久令牌，`SSO_TICKET` 时为一次性部署票据）。**必填** | `auth.token-secret` |
| `principal-credential` | tyac- 接入凭证明文。可选，仍须以 `tyac-` 开头 | `auth.principal-credential-secret` |

```yaml
auth:
  type: PERSISTENT_TOKEN
  secrets-file: /etc/taiyiflow/taiyiflow-worker.secrets.json   # 支持 ${VAR} 占位符
```

```json
{"token": "<持久令牌>", "principal-credential": "tyac-..."}
```

规则：

- `auth.secrets-file` 与 `auth.token-secret`、`auth.principal-credential-secret` **不能同时出现**，否则启动失败。
- 文件不存在、不可读、不是合法 JSON 或缺少 `token` 键时启动失败；报错只含字段名与文件路径，**绝不回显文件内容**。文件内容不做 `${VAR}` 展开。
- 凭证文件与 `worker.yml` 放在同一目录一起保管，权限收紧到运行账号可读（如 0600）；它不同于 `auth.credential-file`——后者是 SDK 维护的加密凭证存储，前者是部署方提供的明文凭证。
- 容器部署等能注入环境变量的场景，仍推荐 `*-secret` 方式。

#### 部署票据：`SSO_TICKET`

桌面端导出的部署配置使用 `SSO_TICKET`：桌面端只交出一个一次性部署票据，不交出用户自己的持久令牌。

```yaml
auth:
  type: SSO_TICKET
  secrets-file: /config/taiyiflow-worker.secrets.json
  credential-file: /var/lib/taiyiflow-credentials/credentials.enc
  key-file: /var/lib/taiyiflow-credentials/credentials.key
```

```json
{"token": "<一次性部署票据>", "principal-credential": "tyac-..."}
```

- **票据自导出起 30 分钟内有效且只能用一次**，请在 30 分钟内启动。票据无效、已用过或已过期时启动失败，报 `部署票据无效或已过期，请在桌面端重新导出部署配置`；在桌面端重新导出即可（重新导出会重置接入凭证）。
- 首次启动用票据换取会话令牌，再为这个实例申请它**自己的**持久令牌，写入 `credential-file`；之后启动直接用保存的持久令牌，票据不再使用。持久令牌按（用户，设备标识）唯一，实例使用自己的设备标识，不会使桌面端的登录失效。
- `auth.device-id` 可省略：留空时取顶层的 `device-id`，仍为空则由 SDK 生成。
- `credential-file` 与 `key-file` 须放在持久卷上；否则实例重建后保存的持久令牌丢失，只能重新导出部署配置。保存的持久令牌连续 30 天未被使用也会过期，同样须重新导出：此时实例保存的持久令牌被平台拒绝，SDK 清除 `credential-file`，消息为 `助理登录凭证已失效，请在桌面端重新导出部署配置 (HTTP <状态码>)`。

#### 内置身份校验器 `ConfiguredIdentityValidator`

`extensions.identity-validator` 是必填项。没有自有身份体系、只需要把 workerId 固定为配置值的部署，可以直接使用 SDK 内置的实现：

```yaml
extensions:
  identity-validator: io.taiyiflow.sdk.worker.ConfiguredIdentityValidator
```

语义是一个下限：配置了 `identity.worker-id` 时，身份的 workerId 与它不一致即拒绝启动；未配置则放行。它不替代使用方自己的身份治理——需要对接本地身份体系的部署，仍然配置自己的实现。

## 第四步：上线验证

### 核对主体归属

启动日志出现 `Collaboration connection ready` 后确认三件事：

```java
worker.principalId();   // 应等于第一步确定的主体 id
worker.isConnected();   // true
```

```bash
# 平台侧在线归属（管理面为权威）
curl -sS -H "X-Credential-Userid: 100000" -H "X-Credential-Username: root" \
  "{API}/agent-principals/e6d38ff9-99ea-5550-9dc4-1b998bca184b"
# online_summary.online 应为 true，connections 中含本 worker 的 client-id
```

`principalId` 与预期不符时，先确认凭证是否用错主体签发（对比 `credential_status.hint`），再确认是否显式配置了 `identity.principal-id` 覆盖了默认值。

### 派发 todo 验证全链路

**派发侧必须用账号凭证，不能用 tyac- 凭证**（见下一节权限边界）。用 owner 本人的账号凭证向目标主体派发：

```bash
curl -sS -X POST "{API}/agents/client/principals/todos" \
  -H "Content-Type: application/json" \
  -H "X-Credential-Userid: 100002" -H "X-Credential-Username: zhangsan" \
  -d '{
    "target_principal_id": "e6d38ff9-99ea-5550-9dc4-1b998bca184b",
    "prompt": "整理本周周报",
    "flow_id": "cc0d4d2f-bb23-49e0-9166-e9c9700ec361",
    "request_mode": "ask",
    "delivery_policy": "queue_until_online"
  }'
```

验收要点：

- 平台创建任务返回 201；worker 收到 `task.dispatch`，`TaskDispatch.kind` 为 `todo`。
- 本地执行到终态，平台任务状态与本地一致，`result.text` 有真实回复。
- worker 执行会话的 `principal_id` 等于目标主体，而不是派发人的桌面默认主体。
- `request_mode` 显式透传到对话请求；worker 绑定了 flow 而 payload 的 flow 与之不一致时，任务会被拒绝并回报 failed，**不会静默切换 flow**。

**目标主体从未接入过时，派发会被直接拒绝**（400「该主体尚未接入」）。所以必须先让 worker 上线一次，平台回写了 `last_connected_at` 之后才能派发。

### 由 worker 自己发起跨账号派发

如果需要 assistant worker 在执行过程中自己调用 `send_todo` 向其他账号的主体派活（走挂起审批链路），必须额外打开两处：

- **首帧 `client_type` 设为 `web`。** 服务端内置的 `send_todo` 等客户端任务工具只在 `client_type` 为 `web` 或 `dialogue` 时注入；默认的 `device` 下模型看不到这些工具。
- **握手 client-type 必须是 `assistant`。** 只有 assistant 主体的跨账号派发有审批通道，会挂起本次调用等待目标账号的人审批；非 assistant 主体跨账号没有审批通道，会被直接拒绝。

```java
DigitalWorker.builder()
    // ... 其余配置
    .collaborationClientType("assistant")
    .clientType("web")          // 对话首帧，触发内置 send_todo 注入
    .build();
```

审批通过后，平台按挂起时暂存的参数重新校验并下发目标，同时向源 worker 发恢复通知；目标离线且策略为 `fail_if_offline` 时，入口直接拒绝，不产生孤儿任务。

## 权限边界：tyac- 只能用于执行

tyac- 凭证只被后端放行执行协同任务所需的路径（相对 `/api/v1`）：

| 类型 | 路径 |
|---|---|
| 放行前缀 | `/run/`、`/sessions`、`/agents/flows/`、`/agents/upload/`、`/agents/download/`、`/agents/client/call/`、`/agents/client/collaborations` |
| 放行精确匹配 | `/config` |
| 显式拒绝 | `/run/tool-calls/`（审批投票）、以 `/tool-results` 结尾（挂起结果回填） |

其余路径一律 403，detail 为「接入凭证仅可用于执行协同任务，无权调用该接口」。

因此叠加 tyac- 的 worker 调用 `principals()`、`dispatchTodo()`、`sendNotice()` 会在**本地直接抛出带指引的异常，不发出任何 HTTP 请求**。这是设计原则而非临时限制：授权类动作由账号凭证发起，主体凭证只负责执行。跨账号审批在任何凭证形态下都生效。

需要同时具备两种能力时，跑两个进程：一个持账号凭证负责派发与通知，一个持 tyac- 凭证负责执行。

## 凭证轮换与失效

### 重置语义

重置是**破坏性操作**：后端先向该主体的全部连接下发 `connection.kicked`（reason 为「接入凭证已重置」）并关闭连接，**再**覆盖凭证哈希。旧进程收到踢线时旧凭证已查不到，任何重连都会被拒绝。

SDK 收到踢线且原因含「凭证」时，触发 `onError("credential", ...)` 并进入 `OFFLINE`，**不再自动重连**。

### 换发流程

1. 用上表对应的重置端点签发新凭证，明文落盘。
2. 更新环境变量或容器 Secret 中的 `TAIYIFLOW_PRINCIPAL_CREDENTIAL`。
3. 重启 worker。旧凭证重启会在 `connectTimeout` 内 fail-fast，抛出 `Collaboration connection was not ready before timeout`。

```bash
# assistant：owner 本人重置
curl -sS -X POST "{API}/agents/client/principals/{assistant_id}/credential/reset" \
  -H "X-Credential-Userid: 100000" -H "X-Credential-Username: root" -d '{}'

# agentbot（或代管 assistant）：管理员重置
curl -sS -X POST "{API}/agent-principals/{principal_id}/credential/reset" \
  -H "X-Credential-Userid: 100000" -H "X-Credential-Username: root" -d '{}'
```

### 停用主体

主体 `status` 置为 `disabled` 后，tyac- 凭证在 REST 与 WebSocket 两侧都会被拒绝（403「协同主体已禁用」/ 建连报错「协同主体已禁用」）。这是回收权限的常规手段，不需要重置凭证。

### 轮换纪律

- 建议纳入定期轮换（参考周期 90 天），并记录每次签发与重置。
- 任何一次重置都会使该主体**所有**现存凭证失效，包括其他环境与历史验收留存的文件。批量重置前先盘点使用方。
- 排查问题时不要把完整凭证贴进日志、工单或聊天记录；用 `hint`（前 12 字符）对照即可。

## 排障

| 现象 | 最可能的原因 | 排查动作 |
|---|---|---|
| 启动报 `Collaboration connection was not ready before timeout` | 凭证无效、已重置，或主体被停用 | 看日志中最后一次连接错误摘要；核对 `credential_status.hint` 与环境变量是否一致；确认主体 `status=active` |
| 日志 `Kicked from collaboration connection` 且原因含「凭证」 | 凭证被重置 | 按换发流程重新签发并重启 |
| 建连被拒，提示必须携带接入凭证 | 没带 tyac- 凭证却自报 assistant / agentbot | 检查 `auth.principal-credential-secret` 指向的环境变量是否注入 |
| 启动即抛 `principal credential must start with the tyac- prefix` | 环境变量里放的不是主体凭证 | 确认没有把基础凭证误填进主体凭证变量 |
| 启动抛 `persistentToken auth is a human account and cannot self-report` | 仅持久令牌且未叠加 tyac- 时出现：真人账号形态自报主体 | 先检查 `auth.principal-credential-secret` 指向的环境变量是否已注入（或 `auth.secrets-file` 是否含 `principal-credential`），叠加 tyac- 后按 `assistant` 握手；不需要主体身份时改用 `apiKey` 或 `jwt` |
| 派发 todo 返回 400「该主体尚未接入」 | 目标主体从未上线过 | 先启动 worker 让平台回写 `last_connected_at`，再派发 |
| 派发返回 403 | 名单拒绝、他人拥有的 assistant、或跨账号需审批 | 核对目标 `contact_policy`；经 REST 派发的跨账号待办需要审批时直接 403，挂起形态只存在于工具面 |
| 任务被拒，提示 flow 不匹配 | worker 绑定的 flow 与平台解析的 todo flow 不一致 | 核对 `request.default-flow-id` 与主体绑定的 `flow_id` |
| tyac- 形态调用主体接口报 `cannot call /agents/client/principals/*` | 设计如此，授权类操作需账号凭证 | 改由持账号凭证的进程执行派发与通知 |
| 模型看不到 `send_todo` 工具 | 首帧 `client_type` 不是 `web` / `dialogue` | 设置 `Builder.clientType("web")` 或 `request.client-type: web` |
| 签发返回 409 | 该主体已签发过凭证 | 改用重置端点 |
| 所有主体端点 403「协同主体功能未开启」 | 后端功能开关未打开 | 设置 `TAIYIFLOW_FEATURE_AGENT_PRINCIPALS=true` |
| 审批长时间无人处理 | 审批通知只发往人的桌面主体 | 确认对应桌面端已登录；未配置 `approvalHandler` 时需要审批的工具调用直接失败 |

排查时注意两条后端语义：

- **建连是「先接受再拒绝」。** WebSocket 握手成功后才在应用层校验凭证，所以凭证无效表现为 ready 超时，而不是握手阶段的 403。
- **日志里不应出现凭证明文。** SDK 的异常文案与错误摘要默认脱敏。若日志中出现 `tyac-` 完整值，说明凭证经由业务代码或配置被泄漏，需立即重置。

## 上线检查清单

**主体与凭证**

- [ ] 后端已开启 `TAIYIFLOW_FEATURE_AGENT_PRINCIPALS`。
- [ ] 主体已存在且 `status=active`，`kind` 与预期一致。
- [ ] 凭证由正确的通道签发（assistant 走 owner 自助、agentbot 走管理面），明文已落盘到工作区之外且权限 0600。
- [ ] `credential_status.hint` 与注入环境变量的凭证一致。

**配置**

- [ ] `worker.yml` 中没有任何令牌明文，只有 `*-secret` 环境变量名或 `auth.secrets-file` 引用；凭证文件与 `worker.yml` 同目录一起保管，权限 0600。
- [ ] 基础凭证与 tyac- 凭证分别注入，没有互相填错。
- [ ] `request.default-flow-id` 与主体绑定的 flow 一致。
- [ ] `extensions.identity-validator` 指向真实实现（或内置的 `ConfiguredIdentityValidator`），适配器 JAR 已在类路径上。
- [ ] 需要 worker 自行发起跨账号派发时，`clientType` 已设为 `web`。

**容器**

- [ ] 副本数为 1，更新策略 Recreate，重启策略 `always`（被踢下线时退出码为 0）。
- [ ] 工作区、发件箱与凭证使用三个独立卷，凭证不进入工作区、`state-dir` 或镜像。
- [ ] 终止宽限期大于 `execution.drain-timeout`。

**验证**

- [ ] 启动日志出现 `Collaboration connection ready`。
- [ ] `worker.principalId()` 等于预期主体 id，管理面 `online_summary.online` 为 true。
- [ ] 从账号侧派发一个 todo，任务执行到终态且平台状态一致。
- [ ] 执行会话的 `principal_id` 是目标主体，而非派发人的桌面默认主体。
- [ ] 日志中零凭证泄漏。

## 相关文档

- [智能体数字人](digital-worker.md)：worker 的身份、凭证形态、任务执行与恢复机制
- [构建与容器部署](deployment.md)：镜像构建、`worker.yml` 键树、网关接入
- [单实例容器运维手册](single-instance-container.md)：日常巡检、重启升级、故障处置
- [网关联网真机联测令牌手册](gateway-authentication-handbook.md)：完整令牌体系与各 SDK 差异
- [协同插件](collaboration.md)：不启用数字人运行时、只接收任务与通知的轻量形态
