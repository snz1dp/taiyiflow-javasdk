# 网关联网真机联测令牌手册

> 版本：1.0 | 日期：2026-12-14 | 适用范围：TaiyiFlow Java SDK / Electron / CLI / Python SDK

本手册系统梳理 TaiyiFlow 平台网关联网真机联测时所需的各类令牌、获取方式、用途与最佳实践，供所有 SDK 实现方参考。

---

## 一、令牌体系概览

TaiyiFlow 平台采用**多层令牌体系**，不同场景需要不同令牌组合：

```mermaid
graph TD
    A["用户登录"] --> B["SSO 令牌<br/>（短期会话令牌）"]
    B --> C["REST API 调用"]
    B --> D["WebSocket 建连"]
    
    E["后台服务"] --> F["API Key / JWT<br/>（静态令牌）"]
    F --> C
    F --> D
    
    G["真人账号"] --> H["persistentToken<br/>（持久令牌）"]
    H --> I["换牌流程"]
    I --> B
    
    J["协同主体"] --> K["tyac- 凭证<br/>（主体接入凭证）"]
    K --> L["叠加在基础凭证上"]
    L --> D
    
    style B fill:#e1f5ff
    style F fill:#fff4e1
    style H fill:#ffe1f5
    style K fill:#e1ffe1
```

---

## 二、令牌类型详解

### 2.1 SSO 令牌（accessToken）

**性质**：短期会话令牌，由平台单点登录接口签发

**获取方式**：
1. **直接登录**：用户通过 Web/桌面客户端登录，从浏览器/客户端获取
2. **换牌流程**：使用 persistentToken 经 `/xeai/sso/salt` → `/xeai/sso` 换取

**用途**：
- REST API 调用的 `Authorization: Bearer` 头
- WebSocket 建连的身份凭证
- 所有需要用户身份的操作

**有效期**：短期（具体时长由平台配置决定），过期后需重新换牌或登录

**存储要求**：
- 不得写入普通工作区、日志或配置文件明文
- 运行时内存持有，或加密存储

---

### 2.2 API Key / JWT（静态令牌）

**性质**：长期有效的静态令牌，不会过期轮换

**获取方式**：
- **API Key**：平台管理后台签发，绑定服务账号
- **JWT**：已有签发体系的 service account 自行签发

**用途**：
- 服务账号接入平台
- 后台任务、批处理、自动化脚本
- 不需要真人账号身份的场景

**配置方式**：
```java
// Java SDK
WorkerAuth.apiKey(apiKey)
WorkerAuth.jwt(jwt)
```

**限制**：
- 收到 401 时无法自动刷新，必须更换配置并重启进程
- 默认主体为 `agentbot`（可通过 `collaborationClientType` 覆盖）

---

### 2.3 persistentToken（持久令牌）

**性质**：长期有效的用户凭据，模拟真人账号登录态

**获取方式**：
1. 用户首次登录后，平台签发 persistentToken
2. 或通过管理后台为特定账号签发

**用途**：
- 以某个真人账号身份长期在线
- 重启进程后无需重新登录
- 自动换牌获取新的 SSO 令牌

**换牌流程**：
```
1. 请求 /xeai/sso/salt?persistent_token={token}
   → 返回 {ticket, value}

2. 计算签名：SHA-256(deviceId + value) → Base64

3. 提交换牌：POST /xeai/sso
   form: persistent_token, salt_ticket, sign, alg=SHA-256, device_id
   → 返回 {access_token, persistent_token?}

4. 若响应携带新 persistent_token，自动轮换并写回存储
```

**配置方式**：
```java
// Java SDK
WorkerAuth.persistentToken(persistentToken, deviceId, credentialStore)
```

**存储要求**：
- **必须**使用加密凭证存储（`EncryptedFileCredentialStore`）
- 凭证文件与密钥文件必须位于工作区之外
- 权限设为 0600（POSIX 文件系统）

**换牌基址（重要）**：
- `/xeai/sso/salt` 与 `/xeai/sso` 挂在**身份服务的 `/xeai`** 下，不在业务通道 `/taiyi/composer` 之内
- `authBaseUrl` 须写到身份服务的 `/xeai`（如 `http://localhost/xeai`）；SDK 只在其后拼接 `/sso` 等路径，`/xeai` 挂在任意上级目录下都可以写
- 不配置时使用业务 `baseUrl` 源站下的 `/xeai`

---

### 2.4 tyac- 凭证（主体接入凭证）

**性质**：静态主体凭证，以 `tyac-` 前缀开头

**获取方式**：
- **assistant 主体**：owner 本人通过自助端点 `POST /agents/client/principals/{id}/credential/reset` 签发
- **agentbot 主体**：管理员通过管理面 `POST /agent-principals/{id}/credential/reset` 签发

**用途**：
- 以 assistant 或 agentbot 主体身份上线
- 接收平台派发的 todo 任务
- 执行协同任务并回报终态

**传输方式**：
- **不是**独立的第四种认证形态
- 叠加在基础凭证（API Key / JWT / persistentToken）之上
- 放在独立请求头 `X-Taiyi-Principal-Credential`
- 由网关透传，后端优先消费

**配置方式**：
```java
// Java SDK - 叠加在基础凭证上
WorkerAuth.apiKey(apiKey).withPrincipalCredential(principalCredential)
WorkerAuth.jwt(jwt).withPrincipalCredential(principalCredential)
WorkerAuth.persistentToken(token, deviceId, store).withPrincipalCredential(principalCredential)
```

**注入方式**：
- 只能经环境变量或加密密钥存储注入
- **不得**写入 worker.yml 明文
- 配置化入口：`auth.principal-credential-secret` 指定环境变量名

**权限边界**：
- tyac- 凭证只能用于「执行」
- 后端只对它开放执行所需的 REST 白名单（任务记录查询、挂起工具调用查询与结果回填）
- `/agents/client/principals/*` 不在白名单内
- 叠加形态调用 `principals()`、`dispatchTodo()`、`sendNotice()` 会在本地抛出异常

**凭证失效**：
- 收到 `connection.kicked` 且 reason 含「凭证」时
- SDK 触发 `onError("credential", ...)` 并进入 `OFFLINE`
- 不自动重连，需换发新凭证后重启 worker

---

## 三、真机联测令牌准备清单

### 3.1 基础环境准备

| 项目 | 说明 | 获取方式 |
|------|------|----------|
| 网关地址 | 融合网关 origin | 运维提供 |
| 业务通道地址 | 如 `/taiyi/composer` | 运维提供 |
| 服务通道地址 | 如 `/taiyi/backend` | 运维提供 |
| Flow ID | 目标智能体 Flow | 平台管理后台或 `/config` 接口 |

### 3.2 账号凭证准备

#### 方案 A：服务账号（推荐用于自动化测试）

| 令牌 | 用途 | 获取方式 |
|------|------|----------|
| API Key 或 JWT | 基础认证 | 平台管理后台签发 |
| tyac- 凭证（可选） | 以主体身份执行 | 管理面重置签发 |

**优点**：
- 配置简单，无需换牌
- 适合长期运行的自动化测试

**缺点**：
- 无法测试真人账号场景
- 无法测试 persistentToken 换牌流程

#### 方案 B：真人账号（推荐用于完整验收）

| 令牌 | 用途 | 获取方式 |
|------|------|----------|
| persistentToken | 换牌获取 SSO 令牌 | 用户登录后平台签发 |
| deviceId | 换牌签名 | 自定义或从客户端获取 |
| tyac- 凭证（可选） | 以主体身份执行 | 自助端点或管理面重置签发 |

**优点**：
- 可测试完整的换牌流程
- 可测试真人账号场景
- 覆盖更多验收用例

**缺点**：
- 配置较复杂，需要加密存储
- persistentToken 泄露风险高

#### 方案 C：混合模式（推荐用于真实验收）

| 角色 | 凭证形态 | 用途 |
|------|----------|------|
| 派发方 | 账号凭证（API Key / persistentToken） | 创建 todo、发送通知、派发任务 |
| 执行方 | tyac- 叠加凭证 | 接收任务、执行、回报终态 |

**示例**：
- 派发方：root 账号 API Key
- 执行方：agentbot tyac- 凭证 + 占位 Bearer

### 3.3 凭证存储最佳实践

```bash
# 1. 创建专用凭证目录（工作区之外）
mkdir -p /var/lib/taiyiflow/credentials
chmod 700 /var/lib/taiyiflow/credentials

# 2. 环境变量注入（推荐）
export TAIYIFLOW_API_KEY="your-api-key"
export TAIYIFLOW_PRINCIPAL_CREDENTIAL="tyac-xxxxx"

# 3. 或使用加密文件存储
# credential-file: /var/lib/taiyiflow/credentials/worker.cred
# key-file: /var/lib/taiyiflow/credentials/worker.key
```

**worker.yml 配置示例**：
```yaml
auth:
  type: API_KEY
  token-secret: TAIYIFLOW_API_KEY  # 环境变量名，不是令牌本身
  principal-credential-secret: TAIYIFLOW_PRINCIPAL_CREDENTIAL

# 网关部署 + persistentToken 形态必须配置
auth-base-url: http://localhost/xeai  # 身份服务地址，须带 /xeai
```

---

## 四、常见联测场景与令牌组合

### 4.1 基础连通性测试

**目标**：验证 worker 能成功上线并接收任务

**令牌组合**：
- API Key（服务账号）
- 或 persistentToken + deviceId（真人账号）

**验证点**：
- `connection.ready` 事件到达
- `principal_id` 与预期主体一致
- 平台在线状态显示 worker 在线

### 4.2 任务执行测试

**目标**：验证 worker 能接收并执行 todo 任务

**令牌组合**：
- 执行方：tyac- 叠加凭证
- 派发方：账号凭证（API Key / persistentToken）

**验证点**：
- 派发方成功创建 todo（REST 201）
- 执行方收到 `task.dispatch`
- 执行方回报终态（success / failed）
- 平台任务状态与执行方一致

### 4.3 跨账号审批测试

**目标**：验证跨账号 send_todo 的审批流程

**令牌组合**：
- 源 worker：assistant tyac- 凭证（账号 A）
- 目标 worker：agentbot tyac- 凭证（账号 B）
- 审批人：账号 B 的账号凭证

**验证点**：
- 源 worker 发起 send_todo 后挂起（SUSPEND）
- 审批人收到审批请求
- 审批通过后目标 worker 收到任务
- 源 worker 恢复并回报终态

### 4.4 通知投递测试

**目标**：验证主体通知的投递与对账

**令牌组合**：
- 发送方：账号凭证（REST-only）
- 接收方：tyac- 叠加凭证（WS 观察）

**验证点**：
- 发送方调用 `sendNotice` 成功（REST 201）
- 接收方 WS 收到 `notification.deliver`
- payload 原文透传正确
- 平台 REST recent 接口可查询

### 4.5 凭证重置踢线测试

**目标**：验证凭证重置后的踢线与恢复流程

**令牌组合**：
- 初始：tyac- v1 凭证
- 重置后：tyac- v2 凭证

**验证点**：
- 重置后收到 `connection.kicked`（reason 含「凭证」）
- SDK 触发 `onError("credential", ...)` 并进入 OFFLINE
- 不自动重连（20s 观察窗零重连）
- 旧凭证重启 fail-fast
- 新凭证重启恢复上线

---

## 五、故障排查指南

### 5.1 常见问题与令牌关系

| 现象 | 可能原因 | 令牌检查点 |
|------|----------|------------|
| 401 未授权 | 令牌过期或无效 | 检查 SSO 令牌是否过期、API Key 是否正确 |
| 403 禁止访问 | 权限不足 | 检查 tyac- 凭证是否在白名单内、主体权限配置 |
| connection.error | 凭证被拒绝 | 检查 tyac- 凭证是否被重置、主体是否存在 |
| 换牌失败 | persistentToken 无效 | 检查 persistentToken 是否过期、deviceId 是否匹配 |
| 派发超时 | owner 不匹配 | 检查 worker 连接 owner 与任务创建者是否一致 |

### 5.2 日志审查要点

```bash
# 检查凭证泄漏（必须零命中）
grep -r "tyac-\|Bearer\|persistentToken" /var/log/taiyiflow/

# 检查认证失败
grep -i "authentication\|401\|403" /var/log/taiyiflow/worker.log

# 检查换牌流程
grep -i "sso\|salt\|exchange" /var/log/taiyiflow/worker.log
```

### 5.3 调试工具

| 工具 | 用途 |
|------|------|
| `curl -v` | 手动测试 REST 接口，观察请求/响应头 |
| `wscat` | 手动测试 WebSocket 连接 |
| 平台管理面 | 查看主体状态、在线连接、任务记录 |
| SDK 日志 | 观察认证、换牌、任务执行流程 |

---

## 六、安全最佳实践

### 6.1 令牌存储

- ✅ **推荐**：环境变量注入、加密凭证存储
- ❌ **禁止**：worker.yml 明文、代码硬编码、日志输出

### 6.2 令牌轮换

- **API Key / JWT**：定期轮换（建议 90 天）
- **persistentToken**：平台自动轮换（换牌时）
- **tyac- 凭证**：凭证重置时自动失效，需重新签发

### 6.3 最小权限原则

- 执行方只需 tyac- 凭证，不需账号凭证
- 派发方只需账号凭证，不需 tyac- 凭证
- 避免一个 worker 同时持有多种凭证

### 6.4 审计与监控

- 记录所有令牌签发与重置操作
- 监控异常认证失败（可能是凭证泄漏）
- 定期审查主体权限配置

---

## 七、各 SDK 实现差异

### 7.1 Java SDK

- 凭证形态：`WorkerAuth.apiKey()` / `.jwt()` / `.persistentToken()`
- 主体叠加：`.withPrincipalCredential()`
- 换牌基址：`.authBaseUrl()`
- 加密存储：`EncryptedFileCredentialStore`

### 7.2 Electron SDK

- 凭证形态：配置文件中指定 `auth.type`
- 换牌基址：`服务器根地址 + xeaiApiUrl`（默认 `/xeai`）
- 主体叠加：配置 `principalCredential`

### 7.3 CLI

- 凭证形态：命令行参数或配置文件
- 换牌基址：`backend_base_url + auth_api_prefix`（默认 `/xeai`）
- 主体叠加：配置或环境变量

### 7.4 Python SDK

- 凭证形态：`TaiyiAgent(api_key=...)` 或 `TaiyiAgent(jwt=...)`
- 主体叠加：`with_principal_credential()`
- 换牌基址：构造参数 `auth_base_url`

---

## 八、附录

### 8.1 令牌前缀速查

| 前缀 | 类型 | 说明 |
|------|------|------|
| `tyac-` | 主体接入凭证 | assistant / agentbot 主体 |
| 无固定前缀 | API Key / JWT | 服务账号静态令牌 |
| 无固定前缀 | persistentToken | 真人账号持久令牌 |
| 无固定前缀 | accessToken | SSO 会话令牌 |

### 8.2 相关接口速查

| 接口 | 用途 | 所需令牌 |
|------|------|----------|
| `POST /xeai/sso/salt` | 获取换牌盐值 | persistentToken（query） |
| `POST /xeai/sso` | 换牌获取 accessToken | persistentToken + salt_ticket + sign |
| `POST /agents/client/principals/todos` | 创建 todo 任务 | 账号凭证 |
| `POST /agent-principals/{id}/credential/reset` | 重置主体凭证 | 管理员账号凭证 |
| `GET /agents/client/principals` | 列出可见主体 | 账号凭证 |
| `POST /agents/client/call/result` | 回填工具调用结果 | tyac- 凭证（白名单内） |

### 8.3 参考资料

- Java SDK 文档：`docs/digital-worker.md`
- 协议规范：`docs/protocol.md`
- 部署指南：`docs/deployment.md`
- 验收报告：`.github/prompts/acceptance-*.prompt.md`

---

**文档维护**：本文档随平台演进持续更新，如有疑问请联系平台团队。

**最后更新**：2026-12-14