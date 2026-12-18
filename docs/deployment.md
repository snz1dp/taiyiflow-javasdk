# 构建与容器部署

本文说明如何把数字人运行时（`taiyiflow-sdk-worker` 模块）从源码构建成可执行包和容器镜像，如何编写 `worker.yml`，以及经网关接入平台、上线和排查时需要注意什么。它面向第一次部署数字人（Digital Worker）的开发者和运维人员。数字人的工作机制（任务执行、恢复、审批）在 [digital-worker.md](digital-worker.md)，断线恢复与补传发件箱在 [execution-control.md](execution-control.md)，本文不重复，只在涉及部署的地方给出摘要。上线后的日常运维（巡检、重启、升级、故障处置）在 [single-instance-container.md](single-instance-container.md)。

数字人以**单实例容器**形态运行：同一 workerId 只允许一个副本，更新使用 Recreate 策略，进程退出后由容器平台快速拉起。SDK 不实现主备、选举或租约。

## 从源码到上线

```mermaid
flowchart TD
    A["1. 构建：Maven 打出 worker 全量包"] --> B["2. 本地运行：用 worker.yml 启动并确认接通平台"]
    B --> C["3. 配置：按环境填写 worker.yml，令牌经 Secret 注入"]
    C --> D["4. 容器化：构建镜像，挂载卷与业务适配器"]
    D --> E["5. 网关接入：校验调用身份与登录面路径"]
    E --> F["6. 上线核对：逐项过检查清单"]
    F --> G["7. 运行期：观测与排查"]
```

建议按这个顺序走：先在本机把配置调通，再做镜像。配置错误在本机更容易定位，因为可以直接看到启动日志。

## 构建

### Maven 命令

```bash
./mvnw clean compile                          # 编译全部模块
./mvnw test                                   # 运行全部单元测试
./mvnw package                                # 打包全部模块
./mvnw -pl taiyiflow-sdk-worker -am package   # 只打 worker 模块及它依赖的模块
```

仓库自带 Maven Wrapper（`mvnw`），不需要本机安装 Maven。源码基线是 Java 17，但数字人运行时使用了虚拟线程，**运行时需要 Java 21 或更高版本**；容器镜像同样基于 JDK 21。

worker 模块用 maven-shade-plugin 产出一个 classifier 为 `all` 的可执行全量包（fat jar），路径是 `taiyiflow-sdk-worker/target/taiyiflow-sdk-worker-<版本>-all.jar`，主类是 `io.taiyiflow.sdk.worker.DigitalWorkerMain`。

### Make 目标

| 目标 | 行为 |
|------|------|
| `make test` | 执行 `./mvnw -B -ntp test` |
| `make build` | 执行 `./mvnw -B -ntp clean package` |
| `make worker-package` | 只打 worker 模块及其依赖（`-pl taiyiflow-sdk-worker -am clean package`） |
| `make image` | 构建容器镜像。自动探测 docker、podman 或 nerdctl，可用 `DOCKER=/path/to/cli` 指定 |
| `make docker` / `make package` / `make publish` | 委托 `snz1dpctl` 执行，按仓库根 `BUILD.yaml` 的描述发布 linux/amd64 与 linux/arm64 两种平台 |
| `make clean` | 执行 `./mvnw clean` |

`make image` 可覆盖的变量：

| 变量 | 默认值 | 说明 |
|------|--------|------|
| `IMAGE` | `taiyiflow-worker:local` | 产出镜像的标签 |
| `BUILD_IMAGE` | `docker.m.daocloud.io/library/eclipse-temurin:21-jdk` | 构建阶段的基础镜像 |
| `RUNTIME_IMAGE` | `docker.m.daocloud.io/library/eclipse-temurin:21-jre` | 运行阶段的基础镜像 |
| `APT_MIRROR` | `mirrors.tuna.tsinghua.edu.cn` | apt 换源用的主机名，须同时提供 Ubuntu 主仓库与 security 仓库 |
| `PLAYWRIGHT_DOWNLOAD_HOST` | `https://cdn.playwright.dev` | Chromium 下载源，走官方 CDN：`cdn.npmmirror.com` 上缺少 Playwright 1.49.0 无头模式需要的 `chromium-headless-shell`，不要改成它 |
| `NODE_IMAGE` | `docker.m.daocloud.io/library/node:22-bookworm-slim` | 提供 node 22 二进制；境外可改为 `node:22-bookworm-slim` |
| `PIP_INDEX_URL` | `https://pypi.tuna.tsinghua.edu.cn/simple` | pip 安装 `uv` 的包索引；境外可改为 `https://pypi.org/simple` |
| `INSTALL_CHROMIUM` | `true` | 设为 `false` 时不安装 Chromium 与 Playwright 运行时（见下文） |
| `DOCKER_PLATFORM` | 空 | 非空时传给 `--platform`，用于跨架构构建 |

镜像构建默认使用国内镜像源（Chromium 下载除外，见上表），境外构建时用 `--build-arg` 换回官方源。Maven 依赖经 `deploy/maven-settings.xml` 走阿里云镜像，只在镜像构建时引用，不影响本机的 `./mvnw`。

### 镜像构成

镜像由仓库根的 `Dockerfile` 构建，分两个阶段：

- **构建阶段**使用 JDK 镜像。它执行 `./mvnw -B -ntp -s deploy/maven-settings.xml -pl taiyiflow-sdk-worker -am clean install -DskipTests` 打出 worker 全量包，并另行拷出 Playwright 与 Gson 的依赖 jar 供后续使用。注意镜像构建**跳过测试**，测试应在 `make test` 中单独执行。
- **运行阶段**只保留 JRE。镜像以非 root 的系统用户 `taiyiflow` 运行，入口命令是 `java -cp /app/worker.jar:/app/lib/* io.taiyiflow.sdk.worker.DigitalWorkerMain`。

镜像预建了以下目录，并把属主设为 `taiyiflow`：

| 目录 | 用途 |
|------|------|
| `/app/lib` | 业务适配器 JAR，入口命令通过通配符把它加入类路径 |
| `/config` | 配置文件目录。镜像内置一份 `deploy/worker.yml` 的副本到 `/config/worker.yml` |
| `/var/lib/taiyiflow/worker` | 工作区（workspace），对应 `worker.yml` 的 `workspace` |
| `/var/lib/taiyiflow/runtime-state` | 补传发件箱目录，对应 `state-dir` |
| `/var/lib/taiyiflow-credentials` | 持久令牌的加密文件与密钥，对应 `auth.credential-file` 与 `auth.key-file` |
| `/opt/pw-browsers` | 无头浏览器安装目录，仅在安装 Chromium 的镜像变体中有内容 |

镜像还设置了 `TAIYIFLOW_WORKER_CONFIG=/config/worker.yml`、声明了三个持久卷，并把停止信号设为 SIGTERM。

#### 无头浏览器

镜像默认自带与桌面端一致的常用工具：`git`、`node` 22、`python` 3、`rg`、`uv`（含 `uvx`），后台助理在容器里可以直接使用。默认构建参数 `INSTALL_CHROMIUM=true`，镜像同时自带 Chromium，`tools.browser.mode: HEADLESS` 开箱可用。不需要浏览器时，构建时显式去掉以缩小镜像：

```bash
docker build --build-arg INSTALL_CHROMIUM=false -t taiyiflow-worker:slim .
```

安装的 Chromium 版本与 SDK 依赖的 Playwright 1.49.0 匹配。浏览器固定安装在 `PLAYWRIGHT_BROWSERS_PATH=/opt/pw-browsers`，运行期不会联网下载。浏览器进程默认不使用 `--no-sandbox` 参数。

这个变体还有一个部署上的注意点：安装 Chromium 时，Dockerfile 会把 Playwright 和 Gson 的 jar 复制到 `/app/lib`。如果你像下文示例那样把业务适配器目录挂载到 `/app/lib`，挂载会遮住镜像里的这些 jar，浏览器能力将因找不到类而无法加载。此时应改为构建一个派生镜像，把适配器复制进 `/app/lib`，而不是挂载。

## 本地运行

```bash
./mvnw -pl taiyiflow-sdk-worker -am package
java -cp 'taiyiflow-sdk-worker/target/*-all.jar:build/adapters/*' \
  io.taiyiflow.sdk.worker.DigitalWorkerMain --config deploy/worker.yml
```

- 类路径用单引号包住，`*` 交给 Java 自己展开。`build/adapters/*` 是放置业务适配器 JAR 的约定位置，目录不存在时 Java 会忽略它。
- `extensions.identity-validator` 是必填项，其实现类必须位于类路径上。仓库里的 `deploy/worker.yml` 写的是占位类名 `your.platform.PlatformWorkerIdentityValidator`，直接用它启动会报 `Unable to load WorkerIdentityValidator`。你需要先实现并放置适配器，再把配置指向真实的类。
- `deploy/worker.yml` 中的 `workspace`、`state-dir` 和凭证路径都是容器内路径（`/var/lib/taiyiflow/...`）。在本机运行时请复制一份配置并改成有写权限的目录。
- 入口类不监听 HTTP 端口。启动是否成功以日志中是否出现 `Collaboration connection ready` 为准。

## 配置

### 配置文件的定位优先级

`DigitalWorkerMain` 按下面的顺序确定配置文件路径，先命中的生效：

| 优先级 | 来源 | 说明 |
|--------|------|------|
| 1 | 命令行参数 `--config <路径>` | 参数个数必须是 2，且第一个是 `--config` |
| 2 | 单个位置参数 `<路径>` | 参数个数必须是 1 |
| 3 | 系统属性 `taiyiflow.worker.config` | 通过 `-Dtaiyiflow.worker.config=<路径>` 传入 |
| 4 | 环境变量 `TAIYIFLOW_WORKER_CONFIG` | 镜像默认设置为 `/config/worker.yml` |
| 5 | 当前目录下的 `worker.yml` | 以上都没有时使用 |

两点需要注意：

- 命令行参数一旦出现，就不再读取系统属性和环境变量。镜像已经设置了环境变量，所以给容器追加参数会覆盖镜像的默认路径。参数个数不符合前两种形式时，进程会报用法错误并退出。
- 配置文件中不直接写令牌。`auth.token-secret` 等以 `-secret` 结尾的键填写的是**环境变量名**，进程启动时通过 `System.getenv` 读取该变量的值。配置文件无法覆盖环境变量的内容。

### 配置文件中的环境变量占位符

除了令牌经 `*-secret` 间接注入外，`worker.yml` 的**任意字符串值**都可以用 `${ENV_VAR}` 或 `${ENV_VAR:默认值}` 占位符从环境变量取值。加载配置时，进程会递归遍历所有字符串标量并展开占位符，再绑定到配置对象。这让同一份配置文件可以跨环境复用，部署相关的值（地址、身份、目录）由编排系统按环境注入。

语法与规则：

| 写法 | 行为 |
|------|------|
| `${ENV_VAR}` | 取环境变量 `ENV_VAR` 的值；变量未定义时**启动失败** |
| `${ENV_VAR:默认值}` | 变量已定义取环境变量值，未定义时用冒号后的默认值 |
| `$${...}` | 转义，输出字面 `${...}`，不做任何查找 |

需要注意：

- **占位符只作用于字符串标量**，不会改变键名、不会作用于注释。展开后的值仍按原类型绑定（路径、枚举、时长等照常解析）。
- **变量未定义且无默认值时启动失败**，错误信息形如 `Missing required environment variable(s) for worker configuration: <变量名>`。错误只报告**变量名**，绝不输出任何值，避免敏感配置经异常信息泄漏。
- **默认值可以嵌套占位符**，例如 `${A:${B}}`。
- 占位符与 `*-secret` 是两套独立机制：`*-secret` 专门给令牌做间接引用（值永远是 `System.getenv` 的结果），占位符则用于其余任意字符串配置。两者可以叠加，但令牌值本身不应写进占位符默认值。

示例（`deploy/worker.yml` 已采用）：

```yaml
base-url: ${TAIYIFLOW_BASE_URL:http://taiyiflow-platform:8080}
identity:
  worker-id: ${TAIYIFLOW_WORKER_ID:backend-worker-1}
workspace: ${TAIYIFLOW_WORKSPACE:/var/lib/taiyiflow/worker}
state-dir: ${TAIYIFLOW_STATE_DIR:/var/lib/taiyiflow/runtime-state}
auth:
  type: API_KEY
  token-secret: TAIYIFLOW_API_KEY   # 令牌仍走 *-secret 间接注入，不用占位符
```

### 同一配置项在多处出现时谁生效

数字人的配置除了 `worker.yml`，还有环境变量、任务载荷和平台侧的 `/config` 接口。它们的优先关系如下：

| 配置项 | 参与方 | 生效规则 |
|--------|--------|----------|
| 令牌与凭证 | `worker.yml` 的 `*-secret` 键、环境变量 | 配置只给出环境变量名，值来自环境变量。`API_KEY`、`JWT` 形态下环境变量缺失或为空时启动失败 |
| 对话首帧默认值 | `worker.yml` 的 `request.*`、任务载荷中的显式字段 | 任务载荷的显式值优先，`request.*` 只是缺省值 |
| 缺少 flow 的任务 | `request.default-flow-id`、任务载荷的 `flow_id`、平台 `/config` | 载荷的 `flow_id` 优先；其次是 `default-flow-id` 的显式值；填 `SERVER_DEFAULT` 时取平台 `/config` 的 `default_flow_id` |
| 新对话并发上限 | `execution.max-session-concurrency`、平台 `/config` 的 `client_max_session_concurrency` | 本地显式值优先；未配置时跟随平台配额 |
| 平台 `/config` 不可用时的新对话并发 | `request.fallback-session-concurrency` | 仅在 `/config` 获取失败时使用 |
| 子任务并行度 | `tools.subtask.max-parallelism`、平台 `/config` 的 `max_parallelism_subtask` | 取两者的较小值，平台配额为 0 时不提供子任务工具 |
| 设备标识 | 顶层 `device-id`、`auth.device-id` | `PERSISTENT_TOKEN` 形态优先使用 `auth.device-id`，未配置时回退到顶层 `device-id` |
| 浏览器登录面路径 | `tools.browser.login-path-patterns`、顶层 `login-path-patterns` | 两者互不影响，各自只作用于浏览器工具和 REST 调用 |

### worker.yml 键树

约定：

- 键名使用短横线命名（kebab-case），与 `WorkerConfig` 的字段一一对应。
- 时长使用 ISO-8601 格式，例如 `PT15S`、`PT40M`。
- 枚举值按源码中的名称书写，例如 `API_KEY`、`CONFIRM`。
- **未知键会导致启动失败**，错误信息形如 `Unknown configuration field: <键名>`。这是一项安全设计，用来防止把令牌误写进配置文件后被静默忽略。

示例文件在仓库的 `deploy/worker.yml`，下文按用途分组说明全部键。标为「必填」的键缺失时进程无法启动。

#### 必填

| 键 | 作用 | 默认值 | 何时需要改 |
|----|------|--------|------------|
| `base-url` | 平台访问地址，用于 REST 调用和协同 WebSocket | 无 | 每个环境都要填写。经网关接入时填网关的业务通道地址 |
| `auth.type` | 认证形态，取值 `API_KEY`、`JWT`、`RS256_PRIVATE_KEY`、`PERSISTENT_TOKEN` 或 `SSO_TICKET` | 无 | 按平台发放的凭证形态选择。`RS256_PRIVATE_KEY` 由 worker 用 RSA 私钥自签网关令牌 |
| `auth.token-secret` | 存放令牌的环境变量名 | 无 | 令牌放在哪个环境变量就填哪个名字 |
| `workspace` | 工作区目录 | 无 | 使用容器内预建目录时不必改 |
| `extensions.identity-validator` | 身份校验器的实现类名 | 无 | 填你实现的 `WorkerIdentityValidator` 类的全限定名 |
| `identity.worker-id` | 数字人身份标识 | 无 | 预置身份时必填；留空则必须配置 `extensions.worker-registrar` |
| `identity.display-name` | 显示名称 | 无 | 走注册器获取身份时必填，预置身份时建议填写 |
| `auth.credential-file` | 持久令牌加密文件的路径 | 无 | 仅 `PERSISTENT_TOKEN` 形态必填 |
| `auth.key-file` | 加密密钥文件的路径 | 无 | 仅 `PERSISTENT_TOKEN` 形态必填。文件不存在时首次保存凭证会自动生成 |

凭证形态的细节见 [digital-worker.md](digital-worker.md) 的「身份与认证」一节。

#### 身份与认证

| 键 | 作用 | 默认值 | 何时需要改 |
|----|------|--------|------------|
| `identity.role` | 角色，取值 `COLLABORATION_WORKER` 或 `PRIMARY_CLI` | `COLLABORATION_WORKER` | 只有作为命令行主端参与协同时才用 `PRIMARY_CLI`。该角色不接收任务派发 |
| `identity.abilities` | 能力清单 | `[]` | 只声明当前任务处理器或扩展已实现的能力，例如 `[shell, files, search]` |
| `identity.device-name` | 握手时上报的设备名称 | 容器主机名 | 需要在平台终端列表里显示固定名称时填写。主机名取不到时回落为 `java-worker`，超过 64 个字符会被截断 |
| `identity.principal-id` | 会话归属的主体 | 按认证形态决定 | 需要把会话固定归属到某个主体时填写。默认情况下，主体凭证和服务账号形态取平台在 `connection.ready` 中确认的值，持久令牌形态不指定 |
| `extensions.worker-registrar` | 注册器的实现类名 | 无 | 不预置 `identity.worker-id`、改由第三方系统登记身份时配置 |
| `auth.device-id` | 持久令牌形态的设备标识 | 顶层 `device-id` | 需要与其他终端区分设备时填写 |
| `auth.principal-credential-secret` | 存放 `tyac-` 主体凭证的环境变量名 | 无 | 使用主体凭证叠加层时配置。凭证本身只能经环境变量注入 |
| `auth.private-key-secret` | 存放 RSA 私钥的环境变量名 | 无 | `auth.type: RS256_PRIVATE_KEY` 时必填；此时 `auth.token-secret` 填应用 token 的环境变量名。私钥接受 PKCS#8 或 PKCS#1 的 PEM，或 PKCS#8 的裸 base64 正文 |
| `auth-base-url` | 持久令牌换牌（用持久令牌换取访问令牌）的基址，须写到身份服务的 `/xeai`（SDK 只在其后拼 `/sso` 等路径） | `<base-url 源站>/xeai` | 使用 `PERSISTENT_TOKEN` 或 `SSO_TICKET` 且 `/xeai` 不在 `base-url` 源站根路径下时填写；`/xeai` 挂在任意上级目录下都可以写。其他形态不换牌，此键无效 |
| `login-path-patterns` | 判定「被重定向到登录页即凭证失效」的路径片段 | `[/login]` | 生产网关的登录页路径不含 `/login` 时必须声明，详见下文「登录面路径配置」 |

#### 连接

| 键 | 作用 | 默认值 | 何时需要改 |
|----|------|--------|------------|
| `service-base-url` | 外部审批结果回填使用的服务通道地址 | 从 `base-url` 推导 | 经网关接入且网关的服务通道不是从 `base-url` 把尾部 `/taiyi/composer` 换成 `/taiyi/backend` 得到时填写。它只影响外部工具结果回填 |
| `execution.connect-timeout` | 启动时等待协同连接收到 `connection.ready` 的时长 | `PT15S` | 网络较慢或平台响应较慢时适当调大 |
| `execution.request-timeout` | REST 请求超时，同时作为 HTTP 连接超时 | `PT30S` | 上传大文件或平台接口较慢时调大 |
| `execution.stream-idle-timeout` | 对话流多久没有数据视为空闲 | `PT1200S` | 模型长时间不输出导致误判断连时调大；设为 `0` 关闭空闲检测 |

#### 行为调优

**任务与恢复**

| 键 | 作用 | 默认值 | 何时需要改 |
|----|------|--------|------------|
| `recovery-policy` | 断线恢复策略，`AUTO` 自动恢复，`MANUAL` 等待显式触发 | `AUTO` | 需要人工控制恢复时机时改为 `MANUAL`。语义见 [execution-control.md](execution-control.md) |
| `execution.concurrency` | 同时执行的任务数上限 | `3` | 按机器资源和任务负载调整，必须大于 0 |
| `execution.drain-timeout` | 停机时等待在途任务结束的时长 | `PT30S` | 容器平台的终止宽限期应大于此值 |
| `execution.tool-execution-timeout` | 工具执行看门狗时长 | 由已注册工具的最大时长加 60 秒推导，且不低于 31 分钟 | 需要更短的看门狗时填写。低于推导下限的值会被抬升到下限 |
| `execution.max-session-concurrency` | 同时执行的新对话数量上限 | 跟随平台 `/config` 的 `client_max_session_concurrency` | 需要在本地限制时填写，`0` 表示阻止新对话 |
| `request.fallback-session-concurrency` | 平台 `/config` 不可用时的新对话并发上限 | `-1`，即不限 | 生产环境建议设为 `3`，与平台默认配额一致 |

**权限与审批**

| 键 | 作用 | 默认值 | 何时需要改 |
|----|------|--------|------------|
| `permission-policy` | 全局权限档位，`AUTO` 自动放行，`CONFIRM` 写操作需确认，`READONLY` 只读 | `CONFIRM` | 只跑只读任务时收紧为 `READONLY` |
| `permission.rules` | 按工具名或命令前缀的细粒度规则 | `[]` | 需要禁用某个工具或命令时添加。多条命中时优先级为 deny、ask、allow。`action` 取 `allow`、`deny` 或 `ask`，非法值按 `ask` 处理；既没有 `tool-name` 也没有 `command-prefix` 的条目会被丢弃 |
| `permission.write-confirmation` | 文件写入工具是否需要写确认，`confirm` 或 `direct` | `confirm` | 允许文件编辑直接写入时改为 `direct` |
| `permission.categories` | 按工具类别覆盖档位，类别有 `shell`、`file`、`browser`、`skill`、`schedule` | `{}` | 需要对某一类工具单独放宽或收紧时填写，取值 `auto`、`confirm`、`readonly`。非法的键或值会被丢弃 |
| `approval.channel` | 审批通道，`PLATFORM` 走平台，`LOCAL_CALLBACK` 走本地回调 | `PLATFORM` | 需要本地审批时改为 `LOCAL_CALLBACK`，并同时配置 `extensions.approval-audit` |

权限规则只能来自配置文件，技能正文和模型参数不能修改它。

**结果补传发件箱**

| 键 | 作用 | 默认值 | 何时需要改 |
|----|------|--------|------------|
| `state-dir` | 发件箱的持久目录，同时保存会话与来源身份的对应关系（`session-owners.json`） | 未配置时使用内存发件箱 | 容器部署必须配置。内存发件箱在重启后会丢失未确认的补传记录；未配置时重启后恢复的会话也不再落回原目录 |
| `outbox.max-entries` | 发件箱最多保存的记录数 | `1000` | 长时间离线导致记录被丢弃时调大 |
| `outbox.max-entry-bytes` | 单条记录的最大字节数 | `1048576`，即 1MiB | 工具结果超过 1MiB 时调大 |
| `outbox.max-total-bytes` | 发件箱的总字节数上限 | `16777216`，即 16MiB | 同上 |
| `outbox.max-retries` | 单条记录的最大补传次数 | `32` | 同上 |

发件箱的工作方式见 [execution-control.md](execution-control.md)。

**对话首帧默认值（`request.*`）**

这些键是对话首帧请求的缺省值，单次任务载荷里的显式值优先。

| 键 | 作用 | 默认值 | 何时需要改 |
|----|------|--------|------------|
| `request.input-type` | 输入类型 | `chat` | 平台要求其他输入类型时 |
| `request.output-type` | 输出类型 | `chat` | 平台要求其他输出类型时 |
| `request.request-type` | 首帧的请求类型字段 | 不发送，由服务端决定 | 平台要求指定请求类型时 |
| `request.default-flow-id` | 任务载荷缺少 `flow_id` 时使用的 Flow | 不兜底，缺失即失败 | 填 Flow 的 UUID，或填 `SERVER_DEFAULT` 在启动时解析平台 `/config` 的默认 Flow。`SERVER_DEFAULT` 解析失败时任务同样失败，不会猜测 |
| `request.client-type` | 首帧的客户端类型 | `device` | 服务端按此值合并内置技能，需要区分终端类型时填写 |
| `request.model` | 模型 | 不发送，由服务端决定 | 必须在平台可用模型列表内 |
| `request.reasoning` | 是否开启推理 | 不发送 | 需要固定开启或关闭时填写 |
| `request.internet-search` | 是否开启联网搜索 | 不发送 | 同上 |
| `request.knowledge-scopes` | 知识库范围 ID 列表 | `[]` | 需要限定知识库范围时 |
| `request.knowledge-docs` | 知识文档 ID 列表 | `[]` | 需要限定知识文档时 |
| `request.auto-loop-enabled` | 是否开启自动循环 | `false`，显式下发 | 需要自动循环时改为 `true` |
| `request.auto-loop-max-rounds` | 自动循环的最大轮数 | 不发送 | 开启自动循环时建议填写，必须不小于 0 |
| `request.image-generation` | 图片生成开关，取值 `AUTO`、`ON`、`OFF` | `AUTO` | 需要固定开关时填写。YAML 1.1 会把不带引号的 `ON`、`OFF` 解析为布尔值，必须写成 `"ON"`、`"OFF"` |
| `request.group-id` | 会话分组 ID | 不发送 | 需要归入某个会话分组时 |
| `request.relation-sessions` | 关联会话列表 | `[]` | 最多 5 个 |
| `request.agent-app-id` | 智能体应用 ID | 不发送 | 以某个应用的身份对话时 |
| `request.agent-app-owner-id` | 智能体应用的所有者 ID | 不发送 | 同上 |
| `request.client-context-dir` | 客户端上下文标签 | 不发送 | 平台要求携带上下文标签时 |
| `request.long-term-memory-enabled` | 是否开启长期记忆 | 不发送，由服务端决定 | 需要固定开启或关闭时填写 |
| `request.cross-session-memory-enabled` | 是否开启跨会话记忆 | 不发送，由服务端决定 | 同上 |
| `request.instruction-directories` | 提供客户端指令的目录列表 | `[]` | 需要供应客户端指令时填写。只扫描显式给出的目录；主工作区根目录的 `AGENTS.md` 不依赖此键，始终最先读取 |
| `AGENTS.md`（与 `worker.yml` 同目录，非配置键） | 机器人的工作区指令 | 无 | 配置化入口启动时把它复制到主工作区根目录，每次对话随请求发送，详见 [digital-worker.md](digital-worker.md) 的「工作区指令与会话目录」 |

**工具、技能与浏览器（`tools.*`）**

内置工具、媒体理解、技能供应和浏览器默认全部关闭，只启用当前数字人实际使用的能力，并同步调整 `identity.abilities` 和权限策略。

| 键 | 作用 | 默认值 | 何时需要改 |
|----|------|--------|------------|
| `tools.builtin-tools` | 是否注册内置的 Shell、File、Search 工具 | `false` | 需要内置工具时改为 `true` |
| `tools.allowed-shell-commands` | 允许执行的 Shell 命令白名单 | `[]` | 启用内置工具后必须填写。命令的第一个词必须精确命中白名单，否则返回 `Command not in whitelist` |
| `tools.shell.command-timeout` | 内置 Shell 命令的超时 | `PT30S` | 命令耗时较长时调大 |
| `tools.media` | 是否启用文档、图片、音频、视频理解 | `false` | 任务需要理解媒体内容时改为 `true` |
| `tools.schedule.enabled` | 是否提供平台定时工具 | `false` | 数字人需要创建或管理定时任务时改为 `true`。启用后工具固定使用本数字人的协同路由；`PRIMARY_CLI` 角色启用会导致启动失败 |
| `tools.request-user-action.enabled` | 是否提供申请人工介入的工具 | `false` | 数字人需要主动请求人工处理时改为 `true`，任何角色都可启用。执行时以平台是否支持挂起为准 |
| `tools.subtask.timeout` | 单个子任务的完成超时 | `PT1H` | 子任务耗时较长时调大 |
| `tools.subtask.max-parallelism` | 子任务并行度的本地上限 | `4` | 平台配额只能收紧此值，为 0 时不提供子任务工具 |
| `tools.subtask.max-tasks` | 单批子任务数量的本地上限 | `16` | 需要一次发起更多子任务时调大 |
| `tools.skills.enabled` | 是否启用技能供应 | `false` | 任务需要使用技能时改为 `true` |
| `tools.skills.platform-enabled` | 是否从平台发现技能 | `false` | 需要平台技能时改为 `true` |
| `tools.skills.workspace-dir` | 工作区技能目录 | `<workspace>/.snz1dp/skills` | 技能放在其他目录时填写 |
| `tools.skills.user-dir` | 用户级技能目录 | 不扫描 | 需要用户级技能时显式填写 |
| `tools.skills.compat-dir` | 兼容技能目录 | 不扫描 | 需要兼容目录时显式填写 |
| `tools.skills.default-names` | 默认加载的技能名 | `[]` | 需要默认加载某些技能时填写 |
| `tools.skills.bundled-resources` | 随包发布的技能资源路径，即类路径中的 `SKILL.md` 路径 | `[]` | 技能打包进适配器时填写 |
| `tools.skills.tolerate-platform-failure` | 平台技能发现失败时是否保留其他来源 | `true` | 需要在平台失败时整体失败才改为 `false` |
| `tools.skills.sync-mode` | 技能同步模式 | `DISABLED` | 配置化运行时当前只支持 `DISABLED`，填其他值启动失败 |
| `tools.browser.mode` | 浏览器模式，`DISABLED`、`HEADLESS` 或 `REMOTE_CDP` | `DISABLED` | 需要浏览器时选择一种。`HEADLESS` 使用镜像预装的 Chromium，`REMOTE_CDP` 连接外部浏览器，两者互斥 |
| `tools.browser.permission-mode` | 浏览器工具的审批模式，取值 `ask`、`follow_a_plan`、`skip_all_permission_checks` | `ask` | 独立于全局档位；非法值回落为 `ask` |
| `tools.browser.executable-path` | Chromium 可执行文件路径 | 由 Playwright 按安装目录定位 | 使用非默认位置的浏览器时填写 |
| `tools.browser.launch-arguments` | 浏览器启动参数 | `[]` | 需要额外启动参数时填写。默认参数不包含 `--no-sandbox` |
| `tools.browser.action-timeout` | 单个浏览器动作的超时 | `PT15S` | 取值范围 1 毫秒到 2 分钟 |
| `tools.browser.max-pages-per-session` | 每个会话最多的页面数 | `10` | 取值范围 1 到 50 |
| `tools.browser.max-read-text-characters` | 读取页面文本的最大字符数 | `8000` | 取值范围 1 到 100000 |
| `tools.browser.max-console-messages` | 保留的控制台消息上限 | `200` | 取值范围 1 到 200 |
| `tools.browser.max-screenshot-bytes` | 截图的最大字节数 | `10485760`，即 10MiB | 取值范围 1KiB 到 20MiB |
| `tools.browser.execute-js-enabled` | 是否允许执行页面脚本 | `false` | 需要执行脚本时改为 `true` |
| `tools.browser.allowed-hosts` | 允许访问的主机白名单 | `[]` | 启用浏览器后必须填写精确的主机名 |
| `tools.browser.allowed-cidrs` | 允许访问的网段白名单 | `[]` | 需要放行内网网段时填写 |
| `tools.browser.remote-endpoint-secret` | 存放远程 CDP 端点地址的环境变量名 | 无 | `REMOTE_CDP` 模式必填。填的是 Secret 名称，不是地址本身 |
| `tools.browser.remote-authorization-secret` | 存放远程浏览器 `Authorization` 头的环境变量名 | 无 | 远程浏览器需要鉴权时填写 |
| `tools.browser.login-gate-detection` | 页面操作后是否探测登录页 | `true` | 不需要登录页探测时关闭。命中后会追加系统提示，引导模型申请人工介入 |
| `tools.browser.login-path-patterns` | 浏览器探测登录页时使用的路径片段 | `[]`，使用内置启发式判断 | 登录页路径容易被误判时声明。声明后关闭启发式判断，匹配范围是路径和 hash |
| `tools.browser.sso-login-url` | 登录页地址 | 惰性读取平台 `/config` 的 `xeai_sso_login_url` | 平台未配置该字段时填写完整地址，或相对于 `base-url` 的路径 |

浏览器白名单为空不等于允许访问公网。浏览器崩溃、断连或超时后只报告状态，不会自动重放点击、输入、导航、上传或脚本执行，也不会接管已有用户的标签页或关闭外部浏览器。

**业务扩展类**

| 键 | 作用 | 默认值 | 何时需要改 |
|----|------|--------|------------|
| `extensions.task-handler` | 任务处理器的实现类名 | 无 | 数字人需要执行自定义任务类型时配置。未配置时只有会话类任务能执行 |
| `extensions.approval-handler` | 审批钩子的实现类名，类型为 `PermissionHook` | 无 | 需要自定义审批决策时配置 |
| `extensions.approval-audit` | 审批审计记录器的实现类名 | 无 | `approval.channel` 为 `LOCAL_CALLBACK` 时必填 |

#### 可观测

| 键 | 作用 | 默认值 | 何时需要改 |
|----|------|--------|------------|
| `extensions.hooks` | 观察钩子 `WorkerHook` 的实现类名列表 | `[]` | 需要接入日志、指标或追踪时配置 |
| `extensions.task-reporter` | 任务回报器的实现类名 | 使用内置的平台回报器 | 需要自定义任务状态与结果的回报方式时配置 |

#### 健康检查

| 键 | 作用 | 默认值 | 何时需要改 |
|----|------|--------|------------|
| `health-check.port` | 本地 liveness 端点端口；0 或缺失时禁用 | `0`（禁用） | 容器平台需要 HTTP 探针时设置为具体端口（如 `8080`） |
| `health-check.host` | 绑定地址 | `127.0.0.1` | 需要跨容器访问探针时改为 `0.0.0.0` |

启用后，SDK 在协同连接收到 `connection.ready` 之后绑定该端口。`GET /health` 返回 JSON：`{"status":"ok","state":"ONLINE","activeTasks":0}`（200）或 `{"status":"unavailable","state":"OFFLINE","activeTasks":0}`（503）。容器镜像内置 `HealthProbe` 探针类，`Dockerfile` 的 `HEALTHCHECK` 通过它探测，无需 curl 或 wget。环境变量 `TAIYIFLOW_HEALTH_PORT` 和 `TAIYIFLOW_HEALTH_HOST` 可覆盖配置。

### extensions 加载机制

所有扩展类都通过**当前类路径反射加载**，并要求类有 public 的无参构造函数。SDK 不使用 ServiceLoader，也不做依赖注入。

- 业务适配器 JAR 放在 `/app/lib`，由入口命令中的 `/app/lib/*` 纳入类路径。本地运行时放在类路径里指定的任意目录。
- `identity-validator` 必填，其他键为空白时不加载。类型不匹配或加载失败时抛出 `Unable to load <类型名>: <类名>`。
- 密钥只配置环境变量名，真实令牌通过环境变量或容器 Secret 注入。
- 各扩展接口的说明见 [digital-worker.md](digital-worker.md) 的「身份服务提供接口」与「数字人服务提供接口」两节。

### 目录与数据的边界

- 工作区只保存实例标识、最小运行标识、随 `worker.yml` 下发的 `AGENTS.md` 和临时文件；`state-dir` 只保存待补传的工具结果、检查点与会话目录归属记录（`session-owners.json`）；凭证加密文件与密钥放在独立的凭证卷。三者不能混放，凭证不得进入工作区、`state-dir` 或镜像。
- 技能目录与上述三个目录分开管理。首帧只发送逻辑相对目录和技能内容，不发送本机绝对路径。

## 容器化

```bash
# 使用默认参数构建镜像，等同于 make image
docker build -t taiyiflow-worker:local .
```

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

- `--restart always` 让容器平台在进程退出后立即拉起，这是单实例部署的前提。编排系统还需设置副本数为 1、更新策略为 Recreate。不要使用 `on-failure`，原因见下文「凭证反复失效」。
- `-e TAIYIFLOW_API_KEY=...` 的变量名必须与 `auth.token-secret` 一致。生产环境应由编排系统的 Secret 引用注入，不要把令牌写进命令历史或 `worker.yml`。
- 三个命名卷分别对应工作区、发件箱和凭证。镜像已把这些目录的属主设为 `taiyiflow`。如果改用宿主机目录绑定挂载，需要保证目录对容器内的 `taiyiflow` 用户可写。
- `worker.yml` 以只读方式挂载到镜像默认的配置路径。
- `build/adapters` 以只读方式挂载为适配器目录。使用安装了 Chromium 的镜像变体时不要这样挂载，原因见前文。

仓库根的 `BUILD.yaml` 给出了同一份部署描述：镜像名 `snz1.cn/taiyiflow/javasdk-worker`，环境变量 `TZ=Asia/Shanghai` 和 `TAIYIFLOW_WORKER_CONFIG=/config/worker.yml`，以及上述三个持久卷。`make docker`、`make package`、`make publish` 会读取它。

### 运行约束

- **单副本**：同一 workerId 只运行一个容器副本，编排使用 Recreate 而不是滚动更新。SDK 不做主备、选举或隔离（fencing）。
- **本地 liveness 端点（可选）**：`worker.yml` 的 `health-check:` 段启用后，SDK 在协同连接收到 `connection.ready` 之后绑定配置端口，`GET /health` 返回 JSON 状态（`ONLINE`/`BUSY` 返回 200，`OFFLINE`/`PAUSED` 返回 503）。端口为 0 或缺失时禁用。容器镜像内置 `HealthProbe` 探针类，`Dockerfile` 的 `HEALTHCHECK` 指令通过它探测端点，无需 curl 或 wget。启用时设置 `TAIYIFLOW_HEALTH_PORT=8080`（或其他端口），容器平台可配置 HTTP 探针指向该端口。未启用时，存活检测仍由容器平台的进程级检测负责。
- **停机**：收到 SIGTERM 后，SDK 关闭协同连接、本地脱离全部在途执行、按 `drain-timeout` 排空，最后释放资源。流程详见 [single-instance-container.md](single-instance-container.md)。
- **重启对账**：SDK 先重建连接，再分页拉取近期任务，只有状态为 `pending` 且未请求取消的任务会被自动执行。平台侧仍在运行且带有等待中工具调用的任务会被被动收养，等待平台恢复通知，绝不重新执行。

## 网关接入

### 调用身份

数字人经 Dashserv 网关接入平台时，**SDK 的认证统一走 `Authorization: Bearer` 请求头**，REST 调用和 WebSocket 握手一致。WebSocket 握手不再通过 URL 查询参数传递令牌，网关的认证组件只识别 Bearer 请求头。

`X-Credential-Username`、`X-Credential-Userid`、`X-User-Scope` 和 `X-App-Id` 由网关注入，后端从这些请求头解析身份。部署需要满足以下条件：

- **`X-App-Id` 必须是已在 Dashserv 注册的调用身份，并且映射到已启用的应用。** 调用身份即 Dashserv 中消费者（Consumer）的用户名，它不再直接等于应用代码。后端通过网关管理接口查询该调用身份，要求它存在、已启用且关联了应用代码，再以应用代码作为服务账号名做四级校验：本地用户有效、XEAI 功能节点启用、存在启用的应用、XEAI 用户启用。任何一项失败都返回 401，提示为「服务账号或关联应用无效」。
- **XEAI 侧禁用同样导致 401。** XEAI 是远程统一身份认证用户中心，应用在其中注册为功能节点。即使网关的调用身份正常，应用在 XEAI 中被禁用后，服务账号路径也会被拒绝。
- **停用调用身份最迟 60 秒生效。** 后端对调用身份的校验结果缓存 60 秒，包括校验失败的缓存。访问网关管理接口的超时是 5 秒。
- **网关管理接口不可达时不会返回 401。** 错误会向上传播，SDK 把它当作普通的连接或请求失败，按退避策略重试。
- **服务账号的角色列表固定为空。** 要求非空角色的接口，例如知识库的导入和解析记录接口，对服务账号必然返回 403。这是预期的安全行为，详见 [digital-worker.md](digital-worker.md) 的「生态 REST 配套」一节。

后端网关侧的配置使用 `TAIYIFLOW_` 环境变量前缀：

| 配置键 | 默认值 | 作用 |
|--------|--------|------|
| `gateway_dashserv_api_url` | `http://localhost:9088/gateway/dashboard/api/admin` | 网关管理接口的地址前缀。未配置时服务账号解析直接返回 401 |
| `gateway_dashserv_access_algorithm` | `RS256` | 访问网关管理接口所用 JWT 的签名算法 |
| `gateway_dashserv_token` | 空 | 访问令牌，作为 JWT 的签发者。只配置令牌时以 Bearer 方式直接传递 |
| `gateway_dashserv_private_key` | 空 | RSA 私钥，支持 PEM、单行转义和裸 base64 格式。与令牌同时配置时签发 RS256 JWT |
| `gateway_dashserv_token_expires` | `600` | 令牌有效期，单位为秒 |

直连平台（不经网关）但后端要求凭证请求头的场景，可以在 `TaiyiAgent.Builder` 上通过 `credentialHeaders(Map)` 随请求附带上述请求头。数字人形态以网关注入为准，SDK 不会自行伪造身份。网关路由的注册与部署细节参见后端仓库的部署文档 `doc/deploy/智能体开发底座安装部署说明.md` 第 8 节。

### 登录面路径配置（login-path-patterns）

#### 要解决的问题

网关在凭证失效时通常不返回 401，而是返回 3xx 并跳转到登录页。SDK 需要把这种情况识别为「凭证失效」，才能触发换牌重试。识别的办法是检查跳转目标：**只有跳转目标的路径命中已知的登录面片段，才算凭证失效。**

SDK 内置的登录面片段只有 `/login`，它对应本地融合网关的形态。如果生产网关把登录页放在不含 `/login` 的路径上，例如 `/sso/auth`，跳转就不会被识别为凭证失效，而是以原始的 3xx 响应逃逸出来。换牌重试只认 401，于是持久令牌永远不会被重新换取，数字人会一直失败。

还有一种不同的形态：网关直接返回 200 和一个 HTML 登录页。SDK 会把「2xx 但响应体不是 JSON」的情况改写为 401，换牌照常触发。这种形态不依赖本节的配置。

#### 适用范围

本配置主要服务于 `auth.type: PERSISTENT_TOKEN`，因为只有这种形态会在凭证失效后换牌重试。`API_KEY` 和 `JWT` 形态不换牌，本配置只影响错误的呈现方式：命中时报 401「网关重定向至登录页」，否则报原始的 3xx。它不影响成败。直连部署没有网关登录页，保持默认即可。

#### 匹配规则

配置的是路径片段，不是正则表达式。

| 规则 | 说明 |
|------|------|
| 子串匹配 | `/sso` 会命中 `/sso/auth`、`/sso/login.jsp` 和 `/gateway/sso/entry` |
| 只匹配路径部分 | 查询参数和片段不参与匹配，`?redirect=/login` 不会造成误判 |
| 大小写不敏感 | 片段和路径都转为小写后比较，`/SSO/Auth` 与 `/sso/auth` 等价 |
| 相对和绝对的跳转地址都能识别 | 先按 `base-url` 解析跳转地址再取路径，`../login` 和 `https://gw/sso/auth` 都可以 |
| 声明即替换默认值 | 不是叠加。声明之后 `/login` 不再自动命中，需要保留就要一并列出 |
| 缺省、空列表或全为空白时使用默认值 | 配置成空值不会关闭凭证失效检测 |
| 识别的状态码 | 301、302、303、307、308。304、没有跳转地址或地址格式错误的响应都不判定为凭证失效 |
| 自动去除首尾空白 | `- " /sso/auth "` 等价于 `- /sso/auth` |

#### 常见网关形态示例

下表是按常见单点登录产品的惯例给出的**候选片段，SDK 没有在真实网关上逐一验证过**。除 `/login` 外都没有实测依据。上线前请按下一节的方法取样核对，不要直接照抄。

```yaml
# 形态一：统一单点登录或 CAS，登录入口在 /sso 或 /cas 下
login-path-patterns:
  - /sso
  - /cas/login          # 已包含 login，列出只是为了显式可读

# 形态二：门户或工作台，使用 signin、passport、account 等命名
login-path-patterns:
  - /portal/signin
  - /passport
  - /account/signin

# 形态三：OAuth2 或 OIDC 授权端点，失效时跳到授权页而不是登录页
login-path-patterns:
  - /oauth2/authorize
  - /oauth/authorize
  - /connect/authorize

# 形态四：企业身份提供方前置，例如 Keycloak、ADFS 或自建认证中心
login-path-patterns:
  - /realms             # Keycloak 的地址形如 /realms/{realm}/protocol/openid-connect/auth
  - /adfs/ls            # ADFS 的登录端点
  - /auth/realms

# 形态五：既要覆盖生产登录面，又要保留内置默认值
login-path-patterns:
  - /login              # 声明会替换默认值，需要保留就显式写回
  - /sso/auth
  - /portal/signin
```

Spring Boot 集成使用同一个配置项，写法是以逗号分隔的属性：

```properties
taiyiflow.login-path-patterns=/login,/sso/auth,/portal/signin
```

编程式装配的写法是 `DigitalWorker.builder().loginPathPatterns(List.of("/login", "/sso/auth"))`。

#### 上线前取样核对

取样分两步。第一步确认网关在凭证失效时的行为，并取出真实的跳转地址。用一个故意失效的令牌请求业务接口：

```bash
curl -sS -o /dev/null -D - \
  -H 'Authorization: Bearer invalid-token-for-probe' \
  -H 'Accept: */*' \
  'http://<gateway>/taiyi/composer/api/v1/agents/client/principals' \
  | grep -iE '^(HTTP/|location:)'
```

探针使用主体列表接口，它是一个只读的 GET 接口，账号凭证可以访问。不要用任务接口做探针，因为任务的补投走协同 WebSocket，没有对应的 GET 接口。

根据返回结果处理：

- 返回 **401**：网关使用标准语义，不需要配置本项。
- 返回 **3xx 和 `Location`**：取 `Location` 中问号之前的路径，从中选一段稳定的前缀作为片段。例如 `Location: /sso/auth?service=...` 对应 `/sso/auth`，或者更宽的 `/sso`。
- 返回 **200 且正文是 HTML 登录页**：SDK 会自动识别，不需要配置本项。

第二步确认不会误判。后端对有效凭证的请求也会返回 **307 重定向**，用于统一地址末尾的斜杠。所声明的片段不能命中这类重定向，否则正常调用会被改写成 401，触发不必要的换牌。用有效凭证请求一个末尾带斜杠的地址：

```bash
curl -sS -o /dev/null -D - \
  -H "Authorization: Bearer ${TAIYIFLOW_ACCESS_TOKEN}" \
  'http://<gateway>/taiyi/composer/api/v1/agents/client/principals/' \
  | grep -iE '^(HTTP/|location:)'
```

返回的 `Location` 应该仍在接口路径内。为避免命中它，不要使用过宽的片段：

| 不建议的片段 | 原因 |
|--------------|------|
| `/` 或空串 | 会命中所有路径，所有重定向都被判定为凭证失效 |
| `/api`、`/agents`、`/taiyi` | 与业务路径前缀重叠，会误判正常的 307 重定向 |
| 单个字母，例如 `/a` | 子串匹配下很容易命中业务路径 |

片段宁窄勿宽。优先使用 `/sso/auth` 这类包含两段路径的片段，只有确认网关的登录页统一挂在某个前缀下时，才使用 `/sso` 这类单段片段。

#### 排查线索

持久令牌形态的数字人反复失败，但**日志中没有换牌记录**，异常里出现原始的 302、301、303、307 或 308 状态码，基本可以确定是登录面漏判。按上一节第一步取样，补上片段即可，不需要改代码。

如果异常的状态码是 401，说明凭证失效已经被正确识别。此时问题出在换牌链路本身，应检查 `auth-base-url` 是否写到了身份服务的 `/xeai`，以及持久令牌本身是否已经失效。

## 上线前检查清单

**配置**

- [ ] `worker.yml` 中没有未知的键。可以用一个故意写错的键启动一次，确认进程报 `Unknown configuration field` 并退出。
- [ ] `base-url`、`service-base-url`、`auth-base-url` 与部署形态一致。使用持久令牌或部署票据时，`auth-base-url` 写到身份服务的 `/xeai`。
- [ ] 令牌和凭证没有写在 `worker.yml` 里，配置中只有环境变量名。
- [ ] 环境变量的名字与 `auth.token-secret` 等配置一致，并且已经通过 Secret 注入。
- [ ] `worker.yml` 中使用了 `${ENV_VAR}` / `${ENV_VAR:默认值}` 占位符的配置项，对应的环境变量已按环境注入；无默认值的占位符在变量缺失时会导致启动失败，需确认编排系统已提供该变量。
- [ ] 使用持久令牌时，`auth.credential-file` 和 `auth.key-file` 指向凭证卷内的两个不同文件。
- [ ] `extensions.identity-validator` 指向真实实现的类，适配器 JAR 已在类路径上。
- [ ] `identity.abilities` 只声明已经实现的能力。

**安全**

- [ ] `tools.*` 只启用了需要的能力，`tools.browser.allowed-hosts` 和 `tools.allowed-cidrs` 已填写精确的值。
- [ ] `permission-policy`、`permission.*` 和 `approval.channel` 符合安全要求。

**容器**

- [ ] 副本数为 1，更新策略为 Recreate，重启策略为进程退出后立即拉起。
- [ ] 终止宽限期大于 `execution.drain-timeout`。
- [ ] `state-dir` 已配置并挂载了持久卷；工作区、发件箱和凭证使用三个独立的卷。
- [ ] 容器探针没有配置成访问容器的 HTTP 端口。
- [ ] 使用无头浏览器时，镜像没有按 `INSTALL_CHROMIUM=false` 构建，且没有把适配器目录挂载到 `/app/lib`。

**网关**

- [ ] 调用身份已在 Dashserv 注册、已启用，并映射到已启用的应用。
- [ ] 使用持久令牌时，已按「上线前取样核对」验证过登录面片段。
- [ ] 使用主体凭证时，凭证以 `tyac-` 开头。

**验证**

- [ ] 启动日志出现 `Collaboration connection ready`。
- [ ] 从平台派发一个测试任务，数字人执行并回报了结果。
- [ ] `WorkerHook` 已接入日志或指标系统，日志中不包含令牌和完整的业务结果。

## 观测与排查

### 观测

通过 `WorkerHook` 接入日志、指标或追踪系统，在 `worker.yml` 的 `extensions.hooks` 中配置实现类。可用的回调如下：

| 回调 | 触发时机 |
|------|----------|
| `onReady` | 协同连接就绪 |
| `onTaskStart` | 任务开始执行 |
| `onTaskWaiting` | 任务因工具挂起进入等待状态，每个任务通知一次。这只是本地观察，不向平台上报进度 |
| `onTaskFinish` | 任务结束 |
| `onNotification` | 收到平台通知的投递 |
| `onError` | 出错。第一个参数是阶段名，例如 `start`、`task`、`report-outbox`、`credential`、`license`、`task-result-reconcile` |
| `onStop` | 数字人停止 |

建议至少记录 workerId、taskId、执行状态、回报未知数量和重连失败次数。日志中不得出现令牌或完整的业务结果。回调的详细说明见 [digital-worker.md](digital-worker.md) 的「观测」一节。

如果需要核对平台的依赖是否正常，可以通过 `worker.probes()` 调用平台的探活接口：`GET /health` 检查存活，`GET /api/health_check` 检查存储、对话和数据库各项是否就绪，`GET /api/v1/version` 返回版本信息；三者均需登录态（网关对匿名访问返回 302/401）。这些接口探测的是平台，SDK 自身不提供 HTTP 健康端口。

SDK 自身提供可选的本地 liveness 端点（`worker.yml` 的 `health-check:` 段），用于容器平台的 HTTP 探针。启用后，SDK 在协同连接收到 `connection.ready` 之后绑定配置端口，`GET /health` 返回 JSON 状态：`ONLINE`/`BUSY` 返回 200，`OFFLINE`/`PAUSED` 返回 503。端口为 0 或缺失时禁用。详见下文「运行约束」一节。

### 常见部署问题排查

**镜像起不来，容器反复重启**

进程启动失败时会抛出异常并以非零码退出，容器平台随即拉起，于是形成重启循环。先看第一次失败时的日志，按下表对号入座：

| 日志中的关键字 | 原因 | 处理 |
|----------------|------|------|
| `Unknown configuration field: <键名>` | `worker.yml` 中有未知键，通常是拼写错误或使用了不存在的键 | 按本文的键树修正 |
| `extensions.identity-validator is required` | 没有配置身份校验器 | 填写 `extensions.identity-validator` |
| `Unable to load WorkerIdentityValidator: <类名>` | 类不在类路径上、没有 public 无参构造函数，或类型不匹配；也可能是配置里仍是占位类名 | 把适配器 JAR 放入 `/app/lib` 或本地类路径，并把配置指向真实的类 |
| `Secret is missing or blank: <变量名>` | `*-secret` 指向的环境变量不存在或为空 | 通过 Secret 注入对应的变量 |
| `auth.credential-file and auth.key-file are required for persistent tokens` | 持久令牌形态缺少两个必填路径 | 补上配置 |
| `Collaboration connection was not ready before timeout` | 在 `connect-timeout` 内没有收到 `connection.ready`。括号里会附带最后一次连接错误的摘要，可以据此判断是地址错误还是凭证被拒 | 核对 `base-url` 和凭证，详见下文「连不上网关」 |
| `Unable to initialize the worker report outbox` | `state-dir` 指向的目录无法写入 | 检查 `state-dir` 的挂载和属主 |
| `Persistent credential exchange failed` | 持久令牌换取访问令牌失败 | 检查 `auth-base-url` 和持久令牌 |
| `Only skills.sync-mode=DISABLED is supported by the runtime` | `tools.skills.sync-mode` 填了其他值 | 改为 `DISABLED` |

**健康检查失败**

SDK 不监听 HTTP 端口，把存活或就绪探针配置成访问容器端口一定会失败。请把存活检测改为进程级检测，由容器平台在进程退出时拉起。就绪状态以平台上的在线状态为准。

**连不上网关**

- 日志出现 `Collaboration WS connection failed`，或者启动时提示连接未在超时前就绪。先用 `curl` 直接请求 `base-url` 下的 `/health`，确认网络可达、地址正确。平台后端只支持 HTTP/1.1，SDK 的 REST 调用已固定使用 HTTP/1.1。
- 返回 401 且提示「服务账号或关联应用无效」，说明 `X-App-Id` 对应的调用身份未注册、未启用或未映射到启用的应用。
- 返回 403，并且调用的是需要角色的接口，属于预期行为，见前文「调用身份」。
- 网络中断时 SDK 会自动重连，重连间隔从 2.5 到 5 秒开始，逐次增加，最长不超过 60 秒。只有进程退出才需要容器平台拉起。

**凭证反复失效**

- 异常中出现原始的 3xx 状态码，且没有换牌记录：登录面漏判，按「登录面路径配置」补配片段。
- 异常是 401：凭证失效已被识别，问题在换牌链路。检查 `auth-base-url` 是否写到了身份服务的 `/xeai`，以及持久令牌是否已经失效。SDK 在一次 401 后只换牌并重试一次。
- 日志出现 `Kicked from collaboration connection`：平台主动断开了连接。SDK 收到后会停止且不再重连，进程正常退出，由容器平台重新拉起。因为退出码是 0，重启策略必须是 `always`，`on-failure` 不会触发重启。如果日志中同时出现 `Principal credential is no longer valid`，说明 `tyac-` 主体凭证已被重置，需要替换 Secret 后重启；单纯重启无法解决。

**任务没有执行**

- 重启后，平台上的任务状态是 `pending` 才会被自动执行。状态为 `dispatched`、`acknowledged` 或 `running` 的任务不会被重新执行，这是为了防止重复产生副作用。此时需要人工核对平台的任务记录。
- 日志出现 `Worker rejected` 或 `Failed to submit`，说明任务派发到达时数字人没有接收，例如尚未就绪、已暂停或已停止。
- 任务缺少 `flow_id` 且没有配置 `request.default-flow-id`，任务会直接失败。

## Maven 发布

SDK 以 `io.taiyiflow` groupId 发布，支持两个目标仓库：公司 Nexus 私仓与 Maven Central 公仓。

### 发布到公司私仓（默认）

父 pom 的 `distributionManagement` 指向公司 Nexus：

- releases：`https://snz1.cn/nexus/repository/maven-releases/`
- snapshots：`https://snz1.cn/nexus/repository/maven-snapshots/`

**关键约束：server id 必须与 `~/.m2/settings.xml` 中 `<server>` 的 id 一致。** 本机 settings.xml 仅有 id 为 `snz1` 的凭证（用户名 neeker，密码经 `settings-security.xml` 的 master 加密存储），因此父 pom 的 releases 与 snapshots 仓库 id 均复用 `snz1`。若 id 不匹配，Maven 不会携带凭证，deploy 会返回 401 Unauthorized。凭证绝不写入 pom 或版本库。

发布命令（跳过测试）：

```bash
./mvnw clean deploy -DskipTests
# 或
make maven-deploy
```

验证发布结果（从私仓拉取任一模块）：

```bash
./mvnw dependency:get \
  -Dartifact=io.taiyiflow:taiyiflow-sdk-core:1.0.0-SNAPSHOT \
  -DremoteRepositories=snz1::::https://snz1.cn/nexus/repository/maven-snapshots/ \
  -Dtransitive=false
```

### 发布到 Maven Central 公仓

Central 发布通过 `central-release` profile 提供，**默认不激活**，不影响日常 `package`、`test` 与私仓 deploy。启用前必须满足以下外部前置条件：

1. 本机已安装 `gpg` 且存在可签名私钥（Central 强制要求构件签名）。
2. `~/.m2/settings.xml` 配置 id 为 `central` 的 server，凭证为 Sonatype（central.sonatype.com）账号。
3. groupId `io.taiyiflow` 已在 central.sonatype.com 完成域名或组织验证。

满足后执行：

```bash
./mvnw clean deploy -P central-release -DskipTests
# 或
make maven-deploy-central
```

该 profile 会附加 `maven-source-plugin`（源码 jar）、`maven-javadoc-plugin`（文档 jar，doclint 关闭）、`maven-gpg-plugin`（verify 阶段签名）与 `central-publishing-maven-plugin`（Central Portal 上传，autoPublish）。它不改变 `distributionManagement`，推送 Central 由 central-publishing 插件接管。

### 版本号约定

- 当前版本 `1.0.0-SNAPSHOT`，发布快照走 snapshots 仓库。
- 发正式版需将父 pom 及所有子模块 version 改为 `1.0.0`（去掉 `-SNAPSHOT`），deploy 自动路由到 releases 仓库；Central 发布同样要求非 SNAPSHOT 版本。
