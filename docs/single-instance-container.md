# 数字人单实例容器运维手册

本手册面向负责运行数字人（Digital Worker）容器的运维人员，说明为什么同一 workerId 只能运行一个副本、容器平台的心跳检测与快速拉起如何配合、重启后 SDK 如何对账、如何优雅停机，以及部署前确认、日常巡检、重启与升级、故障处置的具体做法。构建镜像、编写 `worker.yml` 和接入网关请看 [deployment.md](deployment.md)，本文直接沿用那里的镜像、配置键和启动命令。数字人的任务执行机制、凭证形态和恢复语义的完整说明在 [digital-worker.md](digital-worker.md)，本文只讲与容器运维有关的部分。

## 为什么同一 workerId 只能运行一个副本

数字人被设计为单实例进程，原因有三点：

- **平台按 workerId 路由任务。** 平台把任务派发给当前在线的那个数字人连接。如果同一 workerId 有两个副本同时在线，两个进程都可能收到同一个任务并各自执行，从而重复产生副作用。
- **SDK 不做多实例协调。** 进程内的任务登记表、会话、恢复驱动器都保存在内存里。SDK 没有实现主备、选举、租约或隔离（fencing）协议，无法判断哪个副本是当前有效实例。
- **恢复以平台为权威。** 重启后的对账依赖平台保存的任务状态、执行轮次和检查点，以及平台提供的幂等结果查询。这套机制只保证「一个实例重启后接续」，不保证「多个实例同时运行时不冲突」。

因此部署时需要做到：

- 副本数固定为 1，更新策略使用 `Recreate`。不要使用滚动更新，否则会出现新旧副本并存。
- 容器平台负责进程的存活检测、故障摘除和快速拉起。平台的协同在线状态（presence）心跳用于判断数字人是否在线。
- 工作区（workspace）使用持久卷，但只保存实例标识、最小运行标识和临时文件。任务、执行轮次与检查点、结果、记忆、产物和审批记录都以平台为权威。
- `state-dir` 使用独立的持久卷 `/var/lib/taiyiflow/runtime-state`，只保存待补传的工具结果和检查点。补传不会重新执行工具。未配置 `state-dir` 时使用非持久的内存发件箱，不适合需要重启补传的容器部署。
- 凭证通过容器 Secret 注入环境变量。持久令牌的加密文件与密钥放在独立的 `/var/lib/taiyiflow-credentials` 卷，不得放入工作区、`state-dir` 或镜像。

## 心跳检测与快速拉起的分工

数字人进程默认不监听 HTTP 端口。在线状态以两个信号为准：SDK 收到协同连接的 `connection.ready`，以及平台侧的在线状态。存活的保障由 SDK 和容器平台分担：

| 场景 | SDK 的行为 | 容器平台需要做的事 |
|------|------------|--------------------|
| 网络抖动，协同连接断开 | 自动重连。间隔从 2.5 到 5 秒开始逐次增加，最长 60 秒 | 不需要干预 |
| 连接长时间没有入站数据 | SDK 每 30 秒发送一次心跳。超过 90 秒没有收到任何数据时，判定连接失效并重连 | 不需要干预 |
| 启动失败，例如配置错误或凭证缺失 | 抛出异常，进程以非零码退出 | 检测到进程退出后立即拉起 |
| 被平台踢下线 | 停止运行且不再重连，进程正常退出 | 检测到进程退出后立即拉起 |
| 进程崩溃或宿主机故障 | 无 | 检测到进程退出后立即拉起 |

被踢下线时进程的退出码是 0，因此重启策略必须是 `always`。`on-failure` 只在非零退出码时重启，会让容器在被踢下线后一直处于停止状态。

### 可选的本地 liveness 端点

`worker.yml` 的 `health-check:` 段可以启用本地 HTTP 探针端点。启用后，SDK 在协同连接收到 `connection.ready` 之后绑定配置端口，`GET /health` 返回 JSON 状态：`ONLINE`/`BUSY` 返回 200，`OFFLINE`/`PAUSED` 返回 503。端口为 0 或缺失时禁用。

容器镜像内置 `HealthProbe` 探针类，`Dockerfile` 的 `HEALTHCHECK` 指令通过它探测端点，无需 curl 或 wget。启用时设置 `TAIYIFLOW_HEALTH_PORT=8080`（或其他端口），容器平台可配置 HTTP 探针指向该端口。

未启用时，存活探针请使用进程级检测，不要配置成访问容器端口的 HTTP 探针，那一定会失败。

## 优雅停机

容器平台向进程发送 SIGTERM 后，SDK 按以下顺序停机：

1. **关闭协同连接。** 此后不再接收新的任务派发。
2. **本地脱离全部在途执行。** 脱离只是释放本地的执行资源，不会取消平台上的任务，也不会向平台回报任何终态。本地把这些任务标记为「回报未知」，重启后再依据平台状态对账。处于等待或暂停状态的执行轮次会继续保持服务端冻结，供重启后的实例收养。如果此时等待它们自行结束，停机永远不会完成。
3. **排空。** 等待剩余在途任务结束，最长等待 `execution.drain-timeout`。超时会记录一条警告 `Digital worker shutdown failed`，然后继续后面的收尾步骤。
4. **收尾。** 标记离线、关闭子任务编排器、关闭会话、关闭工具运行时，最后通知观察钩子的 `onStop`。随后进程退出。

```mermaid
sequenceDiagram
    participant P as 容器平台
    participant M as DigitalWorkerMain
    participant W as DigitalWorker
    participant C as 协同连接
    participant T as 平台

    P->>M: 发送 SIGTERM
    M->>W: 运行停机钩子，调用 stop()
    W->>C: 关闭协同连接
    W->>W: 本地脱离全部在途执行（不取消平台任务）
    loop 直到没有在途任务或超过 drain-timeout
        W->>W: 等待在途任务结束
    end
    W->>W: 标记离线，关闭会话与工具运行时
    W-->>M: stop() 返回，进程退出
    P->>P: 检测到进程退出
    P->>M: 拉起新容器
    M->>C: 建立协同连接
    C-->>M: connection.ready
    M->>T: 对账（见下一节）
```

两点说明：

- 排空超时后进程仍会退出，未被确认的结果由重启后的对账处理。
- 用户在平台上显式取消任务走的是独立的取消通道，不受停机流程影响。

容器的终止宽限期应当大于 `execution.drain-timeout`，并为收尾步骤留出余量。宽限期到期后容器平台会强制终止进程，此时停机钩子可能没有执行完，但对账机制同样会处理遗留状态。

## 重启后的对账

新进程启动并收到 `connection.ready` 后，依次处理任务、检查点和结果三部分。

```mermaid
sequenceDiagram
    participant W as 新启动的数字人
    participant C as 协同连接
    participant T as 平台

    W->>C: 建立连接
    C-->>W: connection.ready
    W->>T: 补传发件箱中未确认的结果（不重新执行工具）
    W->>T: 分页拉取近期任务，每页 20 条
    loop 每一条任务快照
        W->>W: 按平台状态更新本地登记
    end
    W->>T: 执行状态为 pending 且未请求取消的任务
    W->>T: 对仍在运行的任务只读查询等待中的工具调用
    alt 存在等待中的工具调用
        W->>W: 被动收养为等待状态的会话
        T-->>W: 恢复通知
        W->>T: 继续执行并回报终态
    else 没有
        W->>W: 保持回报未知，等待人工核对
    end
```

**任务。** SDK 通过协同连接分页拉取近期任务，每页 20 条，并用每条任务快照更新本地的任务登记。处理规则如下：

| 平台上的任务状态 | SDK 的处理 |
|------------------|------------|
| `pending`，且没有取消请求 | 自动执行 |
| `dispatched`、`acknowledged`、`running` | 不重新执行，本地记为「回报未知」 |
| `success`、`failed`、`offline`、`timeout`、`cancelled` | 视为已结束，不再处理 |

只有明确尚未开始的任务才会被执行。已经派发或正在运行的任务结果未知，重新执行可能重复产生副作用，所以 SDK 保持「回报未知」并等待人工核对。

**检查点。** 对于平台上仍在运行的会话类任务，SDK 会另外做一次只读查询，列出该会话等待中的工具调用。如果存在，SDK 把它被动收养为等待状态的会话，等平台发出恢复通知后继续执行，最终结果由当前实例回报。收养过程不会重放挂起声明，也不会回填结果。查询失败时任务保持「回报未知」，留待下一轮处理。

**结果。** 连接就绪时，SDK 先补传发件箱中尚未确认的工具结果和检查点，再补传本地已经产生但未能送达平台的终态回报。补传只是重发已有记录，不会重新执行工具。

此外，SDK 还会拉取离线期间错过的最近通知，首批 50 条，必要时按页续拉，用于补投通知并对任务终态做只读核对。

**边界。** 容器快速拉起不等于任务一定不丢不重。跨进程恢复依赖平台提供任务与执行轮次、检查点之间的权威关联、跨实例的共享状态和幂等的结果查询。平台能力不足时，SDK 保持「回报未知」并交由人工对账，不会自动开始新的执行。

## 运维手册

### 部署前确认

- [ ] 已实现身份校验适配器 `WorkerIdentityValidator`，对接你们的身份与访问管理（IAM）系统、worker 注册中心或其他权威身份系统。适配器不能是空实现。workerId 以及认证主体、角色、能力的绑定由该第三方系统登记和治理，智能体平台不承担 workerId 的登记。
- [ ] 按需实现了任务处理器 `WorkerTaskHandler`、审批钩子 `PermissionHook`、审批审计 `ApprovalAudit` 和观察钩子 `WorkerHook`。
- [ ] 业务适配器及其依赖已打包，放入 `/app/lib`，并在 `worker.yml` 的 `extensions` 中配置了类名。
- [ ] 副本数为 1，更新策略为 `Recreate`，重启策略为 `always`。
- [ ] 终止宽限期大于 `execution.drain-timeout`。
- [ ] 已挂载工作区、`state-dir` 和凭证三个独立的持久卷，`worker.yml` 中配置了 `state-dir`。
- [ ] 令牌由 Secret 引用注入，没有写入命令历史或 `worker.yml`。
- [ ] 容器探针：启用 `health-check` 时配置 HTTP 探针指向该端口；未启用时使用进程级检测。

构建和启动的命令如下，逐项说明见 [deployment.md](deployment.md)：

```bash
# 构建镜像
docker build -t taiyiflow-worker:local .

# 启动容器
docker run --rm \
  -e TAIYIFLOW_API_KEY \
  -v taiyiflow-worker-state:/var/lib/taiyiflow/worker \
  -v taiyiflow-worker-runtime-state:/var/lib/taiyiflow/runtime-state \
  -v taiyiflow-worker-credentials:/var/lib/taiyiflow-credentials \
  -v "$PWD/deploy/worker.yml:/config/worker.yml:ro" \
  -v "$PWD/build/adapters:/app/lib:ro" \
  taiyiflow-worker:local
```

本地直接运行时执行：

```bash
./mvnw -pl taiyiflow-sdk-worker -am package
java -cp 'taiyiflow-sdk-worker/target/*-all.jar:build/adapters/*' \
  io.taiyiflow.sdk.worker.DigitalWorkerMain --config deploy/worker.yml
```

`TAIYIFLOW_API_KEY` 等令牌在进程启动时从环境变量读取。更新 Secret 之后必须重启容器才会生效。`worker.yml` 同样只在启动时读取一次，修改配置后也需要重启。

### 日常巡检

建议每天检查以下几项：

| 检查项 | 正常表现 | 异常时的处理 |
|--------|----------|--------------|
| 容器重启次数 | 保持稳定 | 次数持续增长说明进程反复退出，查看首次失败的日志，按「故障处置」处理 |
| 启动日志 | 含有 `Collaboration connection ready` | 没有这一行说明连接未就绪，见「故障处置」 |
| 平台在线状态 | 数字人在线 | 离线时先确认容器在运行，再检查网络和凭证 |
| 任务 | 没有长期停留在 `running` 或 `pending` 的任务 | 长期停留的任务需要人工核对，SDK 不会自动重跑 |
| 发件箱卷的磁盘占用 | 稳定 | 持续增长说明补传持续失败，检查网络和平台接口 |
| 指标 | 活动任务数、回报未知数、重连失败次数在正常范围内 | 回报未知数增加时需要人工核对平台上的任务记录 |

日志中需要重点关注的关键字：

| 关键字 | 含义 |
|--------|------|
| `Collaboration WS connection failed` | 协同连接建立失败，SDK 会自动重连 |
| `Collaboration WS inbound silence exceeded` | 连接长时间没有收到数据，SDK 会重连 |
| `Kicked from collaboration connection` | 被平台踢下线，进程即将退出并由容器平台拉起 |
| `Digital worker shutdown failed` | 停机时排空超时，仍有任务未在 `drain-timeout` 内结束 |
| `Unconfirmed` | 发件箱中有未能确认送达的结果，已通知观察钩子 |
| `Waiting-task reconciliation stays pending` | 重启后的等待任务对账没有完成，留待下一轮 |
| `平台授权已到期或尚未生效` | 平台授权异常，启动不受影响，但对话和任务执行会被拒绝，请联系平台方核对授权 |

### 重启与升级步骤

配置变更、Secret 轮换和镜像升级都通过同一套流程完成，区别只在镜像是新的还是旧的。

1. **准备。** 需要升级时先构建并打好新的镜像标签。需要修改配置时先更新 `worker.yml` 或 Secret。
2. **预检。** 在测试环境用相同的配置启动新镜像，确认日志中出现 `Collaboration connection ready`，并派发一个测试任务验证执行和回报。
3. **选择时机。** 尽量在没有任务执行的时候操作。可以通过观察钩子记录的活动任务数，或者平台上的任务列表来判断。
4. **执行。** 使用 `Recreate` 方式更新：先终止旧容器，等它完全退出后再启动新容器。不要先启动新副本。使用 `docker run` 部署时，对应的操作是先 `docker stop`，再删除旧容器并用新镜像启动。
5. **验证。** 确认新容器的日志中出现 `Collaboration connection ready`，平台上的在线状态恢复为在线。检查重启前处于运行中的任务：带有等待中工具调用的任务应被收养并继续，其他任务保持原状态，等待人工核对。
6. **回滚。** 出现问题时用旧镜像标签按同样的步骤重新部署。配置变更引起的回滚需要同时恢复旧配置。

由于停机会脱离在途执行，频繁重启会让更多任务进入「回报未知」状态。请把重启安排在任务空闲的时段。

### 故障处置

| 现象 | 可能原因 | 处理 |
|------|----------|------|
| 容器反复重启，日志提示配置或凭证错误 | `worker.yml` 有未知键、缺少必填项、环境变量未注入、适配器类无法加载 | 按 [deployment.md](deployment.md) 的「常见部署问题排查」中的日志对照表处理 |
| 容器反复重启，日志提示连接未在超时前就绪 | `base-url` 错误、网络不通或凭证被网关拒绝 | 用 `curl` 请求 `base-url` 下的 `/health`，核对地址、网络和凭证 |
| 容器停止后没有被拉起 | 重启策略是 `on-failure`，而被踢下线时退出码为 0 | 把重启策略改为 `always` |
| 数字人离线但容器在运行 | 正在重连，或网络不通 | 观察重连日志。网络恢复后 SDK 会自动重连，不需要重启 |
| 日志提示被踢下线，并伴随 `Principal credential is no longer valid` | `tyac-` 主体凭证已被平台重置 | 替换 Secret 后重启容器。只重启无法解决 |
| 任务长期停留在 `running`，没有继续执行 | 重启时该任务没有等待中的工具调用，无法被收养；或平台不具备跨实例恢复所需的关联信息 | 人工核对平台上的任务记录和结果，决定是否重新派发 |
| 任务长期停留在 `pending` | 数字人未在线，或派发到达时尚未就绪 | 数字人就绪后会自动拉取并执行，无需人工干预。仍不执行时检查日志中的 `Worker rejected` |
| 停机耗时很长，或日志出现排空超时 | 在途任务较多，或有任务无法在 `drain-timeout` 内结束 | 适当调大 `execution.drain-timeout` 和容器的终止宽限期，或避开任务高峰重启 |
| 任务执行被拒绝，日志提示平台授权异常 | 平台授权到期或未生效 | 联系平台方核对授权 |

遇到状态不明的任务时，不要通过重新派发来「试探」。先在平台上核对任务记录和已有结果，确认没有产生副作用后再决定是否重跑。

### 观测

通过 `WorkerHook` 的回调接入日志、指标或追踪系统，可用的回调是 `onReady`、`onTaskStart`、`onTaskWaiting`、`onTaskFinish`、`onNotification`、`onError` 和 `onStop`。钩子中的异常会被隔离，不会改变任务的执行结果。

建议至少记录 workerId、taskId、执行状态、回报未知的数量和重连失败的次数。不要在日志中记录令牌或完整的业务结果。回调的详细说明见 [digital-worker.md](digital-worker.md)。
