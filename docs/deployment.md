# 构建与单实例容器部署

DigitalWorker 以**单实例容器**形态运行：同一 workerId 只允许一个副本，更新使用 Recreate，进程退出由容器平台快速拉起。完整运维手册见 [单实例容器运维手册](single-instance-container.md)。

## 构建

### Maven

```bash
./mvnw clean compile                          # 编译
./mvnw test                                   # 全部测试
./mvnw package                                # 打包
./mvnw -pl taiyiflow-sdk-worker -am package   # 只打 worker（产出 *-all.jar 全量包（fat jar））
```

worker 模块使用 maven-shade-plugin 产出 classifier 为 `all` 的可执行全量包（fat jar），mainClass 为 `io.taiyiflow.sdk.worker.DigitalWorkerMain`。

### Make 目标

| 目标 | 行为 |
|------|------|
| `make test` | `./mvnw -B -ntp test` |
| `make build` | `./mvnw -B -ntp clean package` |
| `make worker-package` | 只打 worker 模块 |
| `make image` | 构建容器镜像（自动探测 docker/podman/nerdctl，可用 `DOCKER=` 指定） |
| `make docker` / `make package` / `make publish` | 委托 `snz1dpctl`（BUILD.yaml 描述 linux/amd64 与 linux/arm64 发布） |
| `make clean` | `./mvnw clean` |

可覆盖变量：`IMAGE`（默认 `taiyiflow-worker:local`）、`BUILD_IMAGE` / `RUNTIME_IMAGE`（默认 temurin 21-jdk / 21-jre）、`DOCKER_PLATFORM`。

### Dockerfile 要点

- 多阶段构建：build 阶段打包 worker 全量包（fat jar）；runtime 阶段仅 JRE。
- 非 root 系统用户 `taiyiflow` 运行。
- 预建目录：`/app/lib`（业务适配器）、`/config`、`/var/lib/taiyiflow/worker`、`/var/lib/taiyiflow/runtime-state`、`/var/lib/taiyiflow-credentials`。
- `ENV TAIYIFLOW_WORKER_CONFIG=/config/worker.yml`；`STOPSIGNAL SIGTERM`。
- ENTRYPOINT：`java -cp /app/worker.jar:/app/lib/* io.taiyiflow.sdk.worker.DigitalWorkerMain`。
- 默认 `INSTALL_CHROMIUM=false`，保持基础镜像精简；无头浏览器镜像显式执行 `docker build --build-arg INSTALL_CHROMIUM=true ...`，构建阶段按 Playwright 1.49.0 安装匹配 Chromium 与系统依赖。
- `PLAYWRIGHT_BROWSERS_PATH=/opt/pw-browsers` 固定浏览器目录；运行期不静默下载，默认参数不包含 `--no-sandbox`。需要无头浏览器时使用预装镜像，不以启动时联网下载兜底。

## 本地运行

```bash
./mvnw -pl taiyiflow-sdk-worker -am package
java -cp 'taiyiflow-sdk-worker/target/*-all.jar:build/adapters/*' \
  io.taiyiflow.sdk.worker.DigitalWorkerMain --config deploy/worker.yml
```

### 配置定位优先级

1. `--config <worker.yml>`
2. 单个位置参数 `<worker.yml>`
3. 系统属性 `taiyiflow.worker.config`
4. 环境变量 `TAIYIFLOW_WORKER_CONFIG`
5. 默认 `worker.yml`（当前目录）

### 容器运行示例

```bash
docker run -d --name taiyiflow-worker \
  --restart always \
  -e TAIYIFLOW_API_KEY=${TAIYIFLOW_API_KEY} \
  -v taiyiflow-worker-state:/var/lib/taiyiflow/worker \
  -v taiyiflow-worker-runtime-state:/var/lib/taiyiflow/runtime-state \
  -v taiyiflow-worker-credentials:/var/lib/taiyiflow-credentials \
  -v $(pwd)/deploy/worker.yml:/config/worker.yml:ro \
  -v $(pwd)/build/adapters:/app/lib:ro \
  taiyiflow-worker:local
```

## worker.yml 完整键树

键名短横线命名（kebab-case）；Duration 用 ISO-8601（如 `PT15S`）；枚举按名称精确匹配；**未知键会导致绑定失败**。示例文件：[worker.yml](/worker.yml)（仓库内位于 `deploy/worker.yml`）。

```yaml
base-url: http://taiyiflow-platform:8080     # 必填（用户通道）
# service-base-url: http://gateway/taiyi/backend  # 可选；外部审批回填的服务通道地址（网关 JWT 路由）
                                              # 缺省从 base-url 推导（尾段 /taiyi/composer → /taiyi/backend）；
                                              # 非网关地址原样复用；仅影响 externalToolResults()
# auth-base-url: http://gateway               # 可选；persistentToken 换牌基址（D-AUTH-BASE）。
                                              # 网关的 /xeai 路由挂在网关根路径而非业务通道下，
                                              # 网关部署 + PERSISTENT_TOKEN 时须配置为网关 origin；
                                              # 缺省用 base-url 换牌（直连部署零变化）；apiKey/jwt 不换牌，忽略此键
# login-path-patterns:                        # 可选；判定「重定向到登录页 = 凭证失效」的路径片段。
#   - /sso/auth                               # 内置默认仅 /login（本机网关形态）；生产网关登录页
#   - /portal/signin                          # 不含 /login 时必须声明，否则跳转会以裸 3xx 逃逸、
                                              # persistentToken 不换牌（N-2）。声明即替换默认值；
                                              # 缺省/空列表保持默认。与 tools.browser 同名键互不影响。
                                              # 常见网关形态与取样方法见下文「登录面路径配置」
auth:                                         # 必填
  type: API_KEY                               # API_KEY | JWT | PERSISTENT_TOKEN
  token-secret: TAIYIFLOW_API_KEY             # 环境变量名（不是令牌本身！）
  # principal-credential-secret: TAIYIFLOW_PRINCIPAL_CREDENTIAL  # 可选；tyac- 主体凭证的环境变量名
                                              # （不是凭证本身！叠加层，见 digital-worker.md「协同主体身份」）
  # PERSISTENT_TOKEN 时：
  # device-id: backend-device-1               # 缺省回退顶层 device-id
  # credential-file: /var/lib/taiyiflow-credentials/credentials.json  # 必填
  # key-file: /var/lib/taiyiflow-credentials/encryption.key           # 必填
identity:                                     # 必填
  worker-id: backend-worker-1                 # 非空白 → 预置身份；否则需 extensions.worker-registrar
  display-name: Backend Digital Worker        # 注册路径必填
  role: COLLABORATION_WORKER                  # COLLABORATION_WORKER | PRIMARY_CLI
  abilities: []                               # 只声明已实现的能力，如 [shell, files, search]
  # principal-id: ""                          # 可选；显式会话归属主体，缺省按认证形态惰性取 ready 确认值
workspace: /var/lib/taiyiflow/worker          # 必填
state-dir: /var/lib/taiyiflow/runtime-state   # 可选；缺省 → 内存发件箱（Outbox，重启丢失未确认记录）
client-id: ""                                 # 可选；缺省随机 UUID
device-id: ""                                 # 可选；缺省 auth.deviceId()
recovery-policy: AUTO                         # MANUAL | AUTO（默认 AUTO）
permission-policy: CONFIRM                    # AUTO | CONFIRM | READONLY（默认 CONFIRM）
permission:                                   # 细粒度权限；仅配置层可改，技能正文/模型参数不得反向修改
  rules: []                                   # 工具名/命令前缀规则；优先级 deny > ask > allow
  #   - action: deny                          # 非法 action 归一为 ask；无选择器条目丢弃
  #     command-prefix: rm
  #   - action: ask
  #     tool-name: schedule_delete
  write-confirmation: confirm                 # confirm | direct（file_edit / write_file 写确认）
  categories: {}                              # 类别档位覆盖：shell | file | browser | skill | schedule
  #   shell: auto                             # 取值 auto | confirm | readonly（非法键/值丢弃）
  #   file: readonly
approval:
  channel: PLATFORM                           # PLATFORM | LOCAL_CALLBACK（默认 PLATFORM）
execution:
  concurrency: 3                              # 默认 3，必须 > 0
  connect-timeout: PT15S                      # 默认 15s
  drain-timeout: PT30S                        # 默认 30s
  request-timeout: PT30S                      # 默认 30s
  stream-idle-timeout: PT1200S                # 默认 1200s；0 禁用空闲检测
  # tool-execution-timeout: PT40M             # 可选；低于推导下限会被抬升（注册工具最大时长+60s，且不低于 31min）
  # max-session-concurrency: 3                # 可选；缺省跟随服务端 /config client_max_session_concurrency（0 阻止新对话）；配置失败回落见 request.fallback-session-concurrency
outbox:
  max-entries: 1000                           # 默认 1000
  max-entry-bytes: 1048576                    # 默认 1MiB
  max-total-bytes: 16777216                   # 默认 16MiB
  max-retries: 32                             # 默认 32
request:                                      # 首帧请求默认值；单次请求显式值优先
  input-type: chat                            # 默认 chat
  output-type: chat                           # 默认 chat
  fallback-session-concurrency: 3             # /config 失败回落；SDK 缺省 -1 不限，生产建议 3
  # default-flow-id: <flow-uuid>              # 任务 payload 缺 flow_id 时的兜底 flow；SERVER_DEFAULT 在启动时解析 /config default_flow_id；缺省不兜底（缺失即失败）；payload 显式 flow 始终优先
  # client-type: device                       # 首帧 client_type，默认 device；服务端按此合并内置技能
  # model: qwen-max                           # 须在平台 available_model_keys 范围内
  # reasoning: true
  # internet-search: true
  # knowledge-scopes: []                      # 知识库范围 ID 列表
  # knowledge-docs: []                        # 知识文档 ID 列表
  auto-loop-enabled: false                    # 默认 false（显式下发）
  # auto-loop-max-rounds: 6                   # >= 0
  image-generation: AUTO                      # AUTO | "ON" | "OFF"（ON/OFF 需加引号）
  # group-id: <session-group-uuid>
  relation-sessions: []                       # 最多 5 个
  # agent-app-id: <app-id>
  # agent-app-owner-id: <owner-uuid>
  # client-context-dir: <context-label>
  # long-term-memory-enabled: true            # 缺省不下发，由服务端默认决定（仅填补缺省，不覆盖显式值）
  # cross-session-memory-enabled: false
  instruction-directories: []                 # 显式目录才供应 client_instructions；默认关闭
tools:
  builtin-tools: false                        # Shell/File/Search 默认不注册
  allowed-shell-commands: []                  # builtin-tools=true 时仍需精确白名单
  # schedule:
  #   enabled: false                          # S-7（D1）：平台定时工具显式 opt-in；启用即盖受信协同路由（S-4）；PRIMARY_CLI 启用启动即拒绝
  # request-user-action:
  #   enabled: false                          # AT-A（AT-D6）：介入申请工具显式 opt-in；执行按 support_suspend 门控降级；任何角色可启用
  # shell:
  #   command-timeout: PT30S                  # 内置 shell 命令超时（插件默认 30s）
  # subtask:
  #   timeout: PT1H                           # 单个子任务完成超时
  #   max-parallelism: 4                      # 本地上限；服务端 max_parallelism_subtask 只收紧（0 禁用 run_subtask 供应）
  #   max-tasks: 16                           # 本地单批上限
  media: false                                # 文档/图片/音频/视频理解
  skills:
    enabled: false
    platform-enabled: false
    # workspace-dir: /var/lib/taiyiflow/skills # 缺省 <workspace>/.snz1dp/skills
    # user-dir: /var/lib/taiyiflow/user-skills # 仅显式配置才扫描
    # compat-dir: /var/lib/taiyiflow/compat-skills
    default-names: []
    bundled-resources: []                         # classpath 中具体的 SKILL.md 资源路径
    tolerate-platform-failure: true                # 默认 true；平台发现失败时保留其他来源
    sync-mode: DISABLED                       # 配置化运行时当前仅支持 DISABLED
  browser:
    mode: DISABLED                            # DISABLED | HEADLESS | REMOTE_CDP
    permission-mode: ask                      # ask | follow_a_plan | skip_all_permission_checks；独立于全局档位，非法值回落 ask
    # executable-path: /opt/pw-browsers/chromium-1148/chrome-linux/chrome
    launch-arguments: []
    action-timeout: PT15S
    max-pages-per-session: 10
    max-read-text-characters: 30000
    max-console-messages: 200
    max-screenshot-bytes: 1048576
    execute-js-enabled: false
    allowed-hosts: []
    allowed-cidrs: []
    # remote-endpoint-secret: TAIYIFLOW_CDP_ENDPOINT       # Secret 名称，不是 URL
    # remote-authorization-secret: TAIYIFLOW_CDP_AUTHORIZATION
    login-gate-detection: true                  # AT-B：navigate/tabs_create/click 后只读登录页探测，命中追加系统提示引导 request_user_action
    login-path-patterns: []                     # 可选；声明登录路径片段（pathname+hash 匹配），声明后关闭兜底启发式（防 /login-records 误伤）
    # sso-login-url: https://sso.example.com/login  # 可选；缺省惰性读 /config xeai_sso_login_url（服务器相对路径按 base-url 解析）
extensions:
  identity-validator: your.platform.PlatformWorkerIdentityValidator  # 必填类名
  # worker-registrar: your.platform.PlatformWorkerRegistrar          # 可选
  # task-handler: your.platform.BusinessTaskHandler                  # 可选
  # task-reporter: your.platform.PlatformTaskReporter                # 可选
  # approval-handler: your.platform.PlatformApprovalHandler          # 可选（PermissionHook）
  # approval-audit: your.platform.PlatformApprovalAudit              # 可选（LOCAL_CALLBACK 必需）
  # hooks: [your.platform.MetricsWorkerHook]                         # 可选列表
```

### extensions 加载机制

所有扩展类通过**当前类路径（classpath）反射 + public 无参构造**实例化（无 SPI/ServiceLoader、无 Spring 注入）：

- 业务适配器 JAR 挂载到 `/app/lib`，由 ENTRYPOINT 的 `-cp /app/worker.jar:/app/lib/*` 纳入类路径。
- `identity-validator` 必填；其余键非空白才加载；类型不匹配或加载失败抛 `Unable to load <Type>: <className>`。
- 密钥只配置环境变量名称（`token-secret`），真实令牌经环境变量/密钥（Secret）注入。

### 工具、技能与浏览器边界

- 内置工具、媒体理解、技能供应和浏览器均默认关闭；只启用当前 worker 实际使用的能力，并同步收敛 `identity.abilities` 与审批策略。
- 技能目录与 workspace/state/credentials 分离管理；首帧只发送逻辑相对目录和技能内容，不发送本机绝对路径。技能快照不写 command_payload 或长期结果库。
- HEADLESS 使用构建期预装的 Chromium；REMOTE_CDP 的 endpoint/Authorization 分别通过 `remote-endpoint-secret` / `remote-authorization-secret` 指向 Secret 名称。两种模式互斥。
- 浏览器白名单为空不等于开放公网；上线前必须配置精确主机和必要 CIDR。崩溃、断连、超时后只报告状态，不自动重放 click/type/navigate/upload/JS，也不接管已有用户标签或关闭外部 Chrome。

## 运行约束与恢复语义

- **单副本**：同一 workerId 只运行一个容器副本；编排用 Recreate 禁滚动；SDK 不做主备/选举/隔离（fencing）。
- **无 HTTP 端口**：不伪造健康端点；就绪以协同 `connection.ready` 与平台在线状态（presence）为准，存活/摘除/拉起由容器平台负责。
- **停机**：SIGTERM → 停机钩子（shutdown hook）停接新任务 → **本地脱离（detach）全部在途执行**（不取消平台任务；冻结中的 WAITING/PAUSED run 保持服务端冻结，避免排空死锁）→ 按 drain-timeout 排空 → 关协同连接。用户显式取消仍走 task.cancel 通道。
- **重启对账**：先重建连接再分页 `tasks.fetch_recent`；仅明确 pending 且未取消的任务自动执行；dispatched/acknowledged/running 与结果未知任务不重放。平台快照为 running 的 agent-session 任务另经 `GET /run/tool-calls/waiting` 只读探查，命中则被动收养为 WAITING 会话等平台 resume 通知（不重放挂起声明或回填）；收养会话被平台驱动到终态后由本实例回报结果（幂等、绝不重执行）。
- **目录隔离**：工作区（workspace）只放 instance_id、最小运行标识与临时文件；state-dir 只放瞬态补传发件箱（Outbox）；凭证加密文件与密钥放独立 credentials 卷，禁入 workspace/runtime-state/镜像。
- 跨容器恢复依赖平台权威关联/共享状态/幂等查询（P-RECOVERY、P-RESULT、P-APPROVAL 后端能力）；能力不足时保持 `REPORT_UNKNOWN` 人工对账，不自动启动新执行。

## 经 Dashserv 网关接入的身份要求

DigitalWorker 经 Dashserv 网关接入平台时，**SDK 侧认证统一走 `Authorization: Bearer` 头**（REST 与 WS 握手一致；WS 不再携带 `__TOKEN__` query，网关 ssoauth 对 WS 握手只认 Bearer 头）；`X-Credential-Username`、`X-Credential-Userid`、`X-User-Scope`、`X-App-Id` 由网关注入，后端身份实际取自这些头。部署须满足：

- **`X-App-Id` 必须是已注册的 Dashserv consumer（调用身份 code，即 Consumer.username），且映射到启用应用**——它不再直接等于应用代码。后端经 `GET {gateway_dashserv_api_url}/consumers/{code}` 校验 consumer 存在、`enabled=true`、`app_code` 非空，再以 `app_code` 作服务账号名四级校验（本地用户有效、XEAI 功能节点启用、存在启用应用、XEAI 用户启用）；任一失败返回 **401「服务账号或关联应用无效」**。
- **XEAI 侧禁用即 401**：XEAI 是远程统一身份认证用户中心，应用在其中注册为功能节点；即使网关 consumer 正常，XEAI 禁用应用后服务账号路径同样拒绝。
- consumer 校验结果缓存 60s（含负缓存）：**停用 consumer 最迟 60s 生效**；网关管理接口请求超时 5s。网关不可达或返回异常信封时错误向上传播（非 401），SDK 按普通连接/请求失败退避重试。
- 服务账号角色列表恒为空：要求非空角色的端点（如知识库 import/parse-record）对服务账号必然 403，属预期 fail-closed，见 [digital-worker.md](digital-worker.md) 生态 REST 配套。

后端网关侧配置（`TAIYIFLOW_` 环境变量前缀，源码 `services/settings/base.py`）：

| 配置键 | 默认值 | 作用 |
|--------|--------|------|
| `gateway_dashserv_api_url` | `http://localhost:9088/gateway/dashboard/api/admin` | 网关管理接口 URL 前缀；未配置则服务账号解析直接 401 |
| `gateway_dashserv_access_algorithm` | `RS256` | 访问网关的 JWT 签名算法 |
| `gateway_dashserv_token` | 空 | 访问令牌（作 JWT 的 `iss`；仅 token 时以 Bearer 直传） |
| `gateway_dashserv_private_key` | 空 | RSA 私钥（PEM/单行转义/裸 base64；与 token 齐备时签 RS256 JWT） |
| `gateway_dashserv_token_expires` | `600` | 令牌有效期（秒） |

直连（无网关）且后端要求凭证头的场景，`TaiyiAgent.Builder.credentialHeaders(Map)` 可随请求附带上述头；DigitalWorker 形态以网关注入为准，不在 SDK 内伪造身份。网关路由注册与部署细节参见后端 `doc/deploy/智能体开发底座安装部署说明.md` §8 与 `plan-gatewayDashservCallerIdentity.prompt.md`。

## 登录面路径配置（login-path-patterns）

**主要为 `auth.type: PERSISTENT_TOKEN` 而设**——只有它会因凭证失效而换牌重试，配错会导致 worker 卡死。apiKey/jwt 不换牌，本键仅影响错误的呈现（登录跳转报 401 而非裸 3xx），不影响成败；直连部署（无网关登录页）保持缺省即可。

### 为什么必须配对

网关在凭证失效时通常不返回 401，而是 **3xx 跳转到登录页**。SDK 据此判定「凭证失效 → 换牌重试」，但**只有跳转目标的 pathname 命中登录面片段才算**。内置默认只有 `/login`（本机融合网关的取证形态）。若生产网关把登录页放在不含 `/login` 的路径上，跳转会以**裸 3xx 逃逸**，`executeWithRetry` 只认 401 → persistentToken 永不换牌 → worker 卡死（缺陷 N-2）。

### 匹配语义（照此写片段，不要写正则）

| 规则 | 说明 |
|------|------|
| 子串匹配，非正则 | `/sso` 会命中 `/sso/auth`、`/sso/login.jsp`、`/gateway/sso/entry` |
| 只看 pathname | query 与 fragment **不参与**匹配，`?redirect=/login` 不会误判 |
| 大小写不敏感 | 片段与路径均转小写；`/SSO/Auth` 与 `/sso/auth` 等价 |
| 相对/绝对 Location 均可 | 先按 `base-url` 解析再取 path，`../login` 与 `https://gw/sso/auth` 都能识别 |
| 声明即**替换**默认值 | 不是叠加。声明后 `/login` 不再自动命中，需要就一并列出 |
| 缺省/空列表/全空白 → 默认 | 配错成空值不会静默关闭凭证检测 |
| 生效状态码 | 301/302/303/307/308；304 与无 Location、畸形 Location 一律不判失效 |
| 前后空白自动 trim | `- " /sso/auth "` 等价于 `- /sso/auth` |

### 常见网关形态示例

> ⚠️ 下表是**按常见 SSO 产品惯例给出的候选片段，不是本 SDK 已实测的路径**。除 `/login` 外均未在真实网关取证（本机网关登录页含 `/login`，无法覆盖其他形态）。**上线前务必按下节取样核对**，不要直接照抄。

```yaml
# ① 统一 SSO / CAS 风格（登录入口在 /sso 或 /cas 下）
login-path-patterns:
  - /sso
  - /cas/login          # 已含 login，列出仅为显式可读

# ② 门户 / 工作台风格（signin、passport、account 等命名）
login-path-patterns:
  - /portal/signin
  - /passport
  - /account/signin

# ③ OAuth2 / OIDC 授权端点（失效时跳授权页而非登录页）
login-path-patterns:
  - /oauth2/authorize
  - /oauth/authorize
  - /connect/authorize

# ④ 企业 IdP 前置（Keycloak / ADFS / 自建认证中心）
login-path-patterns:
  - /realms             # Keycloak: /realms/{realm}/protocol/openid-connect/auth
  - /adfs/ls            # ADFS WS-Federation 登录端点
  - /auth/realms

# ⑤ 混合形态：既要覆盖生产登录面，又保留内置默认
login-path-patterns:
  - /login              # 声明会替换默认值，需要保留就显式写回
  - /sso/auth
  - /portal/signin
```

Spring Boot 侧等价写法（逗号分隔）：

```properties
taiyiflow.login-path-patterns=/login,/sso/auth,/portal/signin
```

编程式装配：`DigitalWorker.builder().loginPathPatterns(List.of("/login", "/sso/auth"))`。

### 上线前取样核对（两步）

**第一步：取真实 Location。** 用一个**故意失效**的 Bearer 打业务接口，看网关跳到哪里：

```bash
curl -sS -o /dev/null -D - \
  -H 'Authorization: Bearer invalid-token-for-probe' \
  -H 'Accept: */*' \
  'http://<gateway>/taiyi/composer/api/v1/agents/client/principals' \
  | grep -iE '^(HTTP/|location:)'
```

> 探针用主体列表 GET（`ClientDirectoryClient.principals()`，只读、账号凭证可访问）。注意 `tasks` 不是 REST GET 端点——协同任务补投走 WS `tasks.fetch_recent`，别拿它当探针。

- 返回 **401** → 网关走标准语义，本节无需配置。
- 返回 **3xx + Location** → 取其 **path 部分**（去掉 `?` 之后），从中挑一段稳定前缀作片段。例如 `Location: /sso/auth?service=...&token=...` → 配 `/sso/auth`（或更宽的 `/sso`）。
- 返回 **200 且正文是 HTML 登录页** → 这是**另一种形态**（XD-B1）：SDK 已独立识别「2xx 但响应体非 JSON」并改写为 401，换牌照常触发，**不依赖本键**。此时 `login-path-patterns` 配了也不参与判定，无需配置。

**第二步：验证不会误判。** 用**有效凭证**打一个带尾斜杠的 API 路径，确认正常重定向没被当成登录跳转：

```bash
curl -sS -o /dev/null -D - \
  -H "Authorization: Bearer ${TAIYIFLOW_ACCESS_TOKEN}" \
  'http://<gateway>/taiyi/composer/api/v1/agents/client/principals/' \
  | grep -iE '^(HTTP/|location:)'
```

后端对有效凭证也会发 **307 斜杠规范化重定向**，Location 仍在 API 面内。所声明的片段**不得命中该 Location**，否则正常调用会被改写成 401 并触发无谓换牌（历史缺陷 D-XD302-CANON）。据此避免过宽片段：

| 不建议 | 原因 |
|--------|------|
| `/` 或空串 | 命中一切路径，所有重定向都判失效 |
| `/api`、`/agents`、`/taiyi` | 与业务路径前缀重叠，必然误判正常 307 |
| 单个字母如 `/a` | 子串匹配下极易命中业务路径 |

片段宁窄勿宽：优先 `/sso/auth` 这类两段路径，只有确认网关登录面统一挂在某前缀下时才用 `/sso` 这类单段。

### 排查线索

persistentToken worker 反复失败但**日志无换牌记录**、异常里出现裸 `RestException(302)`（或 301/303/307/308），基本就是登录面漏判——按上面第一步取样后补配片段即可，无需改代码。

反之，若异常状态码是 **401 且 detail 不含登录页正文**，说明失效已被正确识别（无论来自 3xx 判别还是 200 非 JSON 判别），此时问题在换牌链路本身（`auth-base-url` 是否指向网关 origin、persistentToken 是否已失效），不是本键。相关设计与验收见 [digital-worker.md](digital-worker.md) 认证章节与 XD 计划 §7.7.2。

## 观测

经 `WorkerHook` 六回调（onReady/onTaskStart/onTaskWaiting/onTaskFinish/onError/onStop）接日志、指标或追踪；建议记录 workerId、taskId、执行状态、回报未知数、重连失败次数；日志不得含令牌或完整业务结果。`onTaskWaiting(taskId, waitingCallIds)` 在任务因工具挂起进入 WAITING 冻结时通知一次（本地观察，零平台进度），详见 [digital-worker.md](digital-worker.md)。

容器探针如需核对平台依赖，可经 `worker.probes()` 调平台 `GET /health`（存活）与 `GET /api/health_check`（storage/chat/db 分项就绪），两者免鉴权；`GET /api/v1/version` 需登录。这是对外部依赖的探测，SDK 自身仍不暴露 HTTP 健康端口。