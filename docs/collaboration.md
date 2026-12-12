# 协同插件（CollaborationPlugin / SchedulePlugin）

`taiyiflow-sdk-collaboration` 是零核心（core）依赖的独立模块，提供被动接收平台任务的协同 WebSocket 能力。`DigitalWorker` 构建在其之上；也可以单独使用做轻量无头命令行（CLI）。

## CollaborationPlugin

连接 `{base}/api/v1/agents/client/websocket`，封套格式 `{type, event, payload}`；握手传 client-id/device-id/device-name（N-3：device-name 为主机名，后端截断 64 字符落设备在线记录，定时任务列表返回 target_device_name），收 `connection.ready` 后开始收任务（无 register 首帧）。

### 构造

```java
new CollaborationPlugin(baseUrl, apiKey);                          // 角色 collaboration_worker，clientId 随机
new CollaborationPlugin(baseUrl, apiKey, role);
new CollaborationPlugin(baseUrl, apiKey, role, clientId, deviceId, instanceId);
new CollaborationPlugin(baseUrl, apiKey, role, clientId, deviceId, instanceId, credentialHeaders);
new CollaborationPlugin(baseUrl, accessTokenSupplier, role, clientId, deviceId, instanceId, credentialHeaders);
```

- 角色常量：`ROLE_COLLABORATION_WORKER = "collaboration_worker"`、`ROLE_PRIMARY_CLI = "primary_cli"`；其他角色抛异常。
- `clientId` 与 `deviceId` 至少一个非空；`primary_cli` 必须提供 `instanceId`。
- worker 角色握手附能力声明：`notification.v1, task.remote_task.v1, task.dialogue_subtask.v1, task.todo.v1, coordination.v1, agent_loop.resume.v1`（`task.todo.v1` 为后端 todo 派发门禁能力；`coordination.v1` 前向兼容，后端暂无消费点）。
- 默认节奏：心跳 30s、入站静默超时 90s、重连基础延迟 5s / 上限 60s（指数退避 + 抖动）；`activityTimeouts(...)` 可在 start 前调整。

### 回调注册

```java
plugin.onTask(task -> { ... });                 // Consumer<TaskDispatch>，虚拟线程池执行；成功后自动回执（ack）
plugin.onTaskDispatch(task -> { ...; return true; }); // Predicate，同步调用；返回 false 拒收（不发回执）
// onTask 与 onTaskDispatch 互斥（互相置空）
plugin.onTaskCancel(cancel -> { ... });
plugin.onTaskSnapshot(snapshot -> { ... });     // 平台任务快照（对账）
plugin.onRelease(push -> { ... });              // 版本发布推送
plugin.onConnectionReady(payload -> { ... });
plugin.onKicked(reason -> { ... });             // 被踢下线（自动 stop）

// notification.v1 / agent_loop.resume.v1
plugin.onNotification(payload -> { ... });      // 通知投递；每条自动回执 notification.ack
plugin.onResumeRequested(request -> { ... });   // 平台驱动恢复请求（ResumeRequest），处理方负责实际恢复并回执
plugin.onCheckpointState(payload -> { ... });   // 可选观察：检查点状态推送（跨实例接管时机）
plugin.onOriginAvailable(payload -> { ... });   // 可选观察：原实例可用推送（跨实例接管时机）
```

### 生命周期与回执

```java
plugin.start();
plugin.stop();
plugin.isConnected();
plugin.isRunning();
plugin.sendSessionUpdate(sessionId);

// 任务回执（均有可选 Long expectedVersion 乐观锁重载）
plugin.sendTaskAck(taskId);
plugin.sendTaskResult(taskId, result);
plugin.sendTaskError(taskId, error);
plugin.sendTaskStatus(taskId, status);

// 定时任务回执
plugin.sendScheduleAck(scheduleId, runRecordId);
plugin.sendScheduleStatus(scheduleId, runRecordId, status);
plugin.sendScheduleStatus(scheduleId, runRecordId, status, durationMs);                    // S-13：超时等场景携带耗时
plugin.sendScheduleStatus(scheduleId, runRecordId, status, durationMs, cancelRequestId);   // SC-D：取消终态携带 cancel_request_id
plugin.sendScheduleResult(scheduleId, runRecordId, result);
plugin.sendScheduleError(scheduleId, runRecordId, error);

// 通知与恢复回执
plugin.fetchRecentNotifications(limit, cursor);              // WS 拉取未读通知（unread_only），平台回 notification.recent 并重投
plugin.markNotificationRead(deliveryId);                     // 标记一条投递已读（notification.read 按 delivery_id）
plugin.sendResumeNotificationAck(notificationId, checkpointId,
    checkpointVersion, result);                              // 恢复通知回执，REST 优先、WS 帧兜底；result 见下文

// 定时任务取消（SC-C）
plugin.onScheduleCancel(cancel -> { ... });                  // Consumer<ScheduleCancel>；以 run_record_id 为取消锚点
```

### TaskDispatch 字段

`taskId, taskKind, taskType, version, flowId, inputValue, sessionId, childSessionId, childRunId, sourceSessionId, sourceRunId, sourceMessageId, scheduleId, runRecordId, requestMode, instanceId, targetPrincipalId, notifyOnTerminal, payload`。

`dialogue_subtask` 且带 `childSessionId` 时会用它覆盖 `sessionId`。`targetPrincipalId/notifyOnTerminal` 为 PN-D todos 派发的只读观察字段。

### 处理的服务端事件

| 事件 | 行为 |
|------|------|
| `connection.ready` | worker 角色并列拉取 `tasks.fetch_recent` 与 `schedule_runs.fetch_recent`（均为 limit=20 **偏移量分页**：请求带 offset，响应带 offset/limit/total，翻页直到 offset+limit ≥ total 或页空）补拉离线期间记录 |
| `task.dispatch` | 按 version 去重，回调成功后自动回执（ack） |
| `task.cancel` | 触发 onTaskCancel |
| `primary_task.dispatch` | primary 任务下发 |
| `schedule_task.dispatch` | 按 `schedule:<runRecordId>` 去重 |
| `schedule_task.cancel` | SC-C：以 `run_record_id` 为取消锚点（D1），转发 onScheduleCancel（`ScheduleCancel`：scheduleId/runRecordId/cancelRequestId/cancelRequestedAt/payload）；无 run_record_id 丢弃并告警 |
| `tasks.recent` | 近期任务快照（偏移量分页消费） |
| `schedule_runs.recent` | SC-B2-SDK：schedule 离线取消补投快照；按 `cancel_request_id` 幂等去重，跳过无 cancel 字段/无 run_record_id 的记录，无 total 时启发式续拉 |
| `connection.kicked` | stop + onKicked 回调 |
| `release.push` | onRelease 回调 |
| `notification.deliver` | onNotification 回调 + 自动 `notification.ack`（按 delivery_id） |
| `notification.recent` | 未读通知快照（请求带 `unread_only=true`），逐条重投（同样自动 ack）；响应 `next_cursor` 非空且相对本次请求游标前进时自动续拉下一页（平台按最旧优先分页，不续拉会漏掉最新投递；游标停滞即停止；单次补投最多串接 20 页，超限停止并告警，此时最新的未读投递不会被重放） |
| `notification.read_sync` | N-4（D2=B）：多端已读同步广播，Java worker 不消费（无 snooze/已读同步 UX 需求）；首次 INFO、后续 DEBUG 去重日志，不静默丢弃 |
| `agent_loop.resume_requested` | onResumeRequested 回调（ResumeRequest） |
| `agent_loop.checkpoint_state` | onCheckpointState 回调 |
| `agent_loop.origin_available` | onOriginAvailable 回调 |
| `connection.ping/pong` | 心跳 |

**显式排除**：CLI 隧道事件族 `agent_loop.persistence_activate` / `agent_loop.persistence_active` / `agent_loop.event` 属 Electron 主进程渲染层隧道协议，worker 角色不声明也不处理（收到即忽略），避免"声明而不处理"的中间态。每种事件首次出现时记录含 role/clientId/deviceId 的 INFO，后续记 DEBUG，不记录事件载荷。

**notification.v1 边界声明（N-4，D2=B）**：Java worker 声明 `notification.v1` 能力但不实现 `reminder_action`（提醒 snooze/dismiss 发送）与 `notification.read_sync`（多端已读同步消费）——数字人形态无提醒 snooze 交互需求。`notification.read_sync` 入站时以去重日志观察（首次 INFO、后续 DEBUG），不静默丢弃；`reminder_action` 无发送入口。若将来多端已读同步成为数字人需求（如 worker 需知道通知已被人类读过再停止催办），再升级实现。

## notification.v1 与恢复通知语义

- 通知投递自动回执 `notification.ack`；已读走 `notification.read`（delivery_id）或 REST 兜底。
- **DigitalWorker 通知装配（PN-A）**：所有 `notification.deliver` / `notification.recent` 投递经 `WorkerHook.onNotification(delivery)` 可观察（平台 payload 原文，含 `sender_kind/sender_display_name/intent/payload/title/content` 等）；`connection.ready` 后自动 `fetchRecentNotifications(50, null)` 补拉离线期间未读投递（`unread_only=true`；插件按 delivery_id 去重，并沿 `next_cursor` 自动翻页到最新一条）。Hook 抛错走 `onError("notification", …)`，不影响其余 Hook、对账与 ack。
- **task_result 只读对账（PN-A，D2=B）**：`intent=task_result` 且 `payload.task_id` 命中本 worker 执行注册表时，发起且仅发起一次 `GET /api/v1/agents/client/collaborations/{task_id}`（按 task_id+status 去重，失败短冷却 60s）；平台终态与本地不一致仅告警 + `onError("task-result-reconcile", …)` 观察，**不取消、不重放、不改写本地执行**；taskId 命中本 worker 派发登记（PN-D `dispatchTodo`）时以通知 payload 为平台终态权威只更新本地终态缓存（`dispatchedTodoStatus` 观察，零平台调用）；其余未知 taskId 零平台调用。
- **REST 兜底**：`agent.notifications()`（NotificationClient）提供 `recent([limit])`（`GET /api/v1/client/notifications/recent?limit=`，limit 1–100 默认 100）与 `markRead(notificationId)`（`POST /api/v1/client/notifications/{notification_id}/read`），WS 不可用时对账补拉。后端权威路由为 `api/v1/client_notification.py`（prefix `/client/notifications`），与 Electron 同径。
- `ResumeRequest` 字段：`notificationId, checkpointId, checkpointVersion, sessionId, runId, flowId, resumeStage, reason, expiresAt, payload`（前三项必填）。
- 恢复回执**通道为 REST 优先**：`POST /api/v1/run/checkpoints/{checkpoint_id}/resume-notification-ack`（body `notification_id/checkpoint_version` 与可选 `client_id/device_id`，与后端 WS 校验同源，不依赖协同 WS 在线；请求携带 `Authorization: Bearer` 令牌——DigitalWorker 经 `restPoster(...)` 接入 worker 的 REST 客户端，用户会话令牌 401 时先用持久化令牌重新换取再重试；未接入时插件仅用当前 accessToken 发送一次）；REST 非 2xx 或异常时回落 WS 帧 `agent_loop.resume_notification_ack`（携带 `notification_id/checkpoint_id/checkpoint_version`）。**仅当任一通道确认送达后才本地抑制该通知的重投**，两通道都失败时平台下次重投仍会到达处理链（原实现 WS 掉线时本地已标记已回执，检查点被搁置到重启）。后端对 REST 与 WS 均不消费 result，result 仅 WS 回落帧携带，语义与 Electron 一致：
  - `accepted`：仅在恢复后**收到首个流事件**时回执；
  - `already_running`：原执行仍在运行；
  - `ignored_stale` / `ignored_expired` / `ignored_unsupported` / `ignored_stopped`：检查点过期/版本陈旧/不支持/已停止时忽略。
- DigitalWorker 内置完整处理链路，见 [digital-worker.md](digital-worker.md)；执行控制语义见 [execution-control.md](execution-control.md)。

## 与 TaiyiAgent 的集成

```java
TaiyiAgent agent = TaiyiAgent.builder()
    .baseUrl(baseUrl)
    .apiKey(apiKey)
    .flowId(flowId)
    .enableCollaboration()              // Builder 方法：build 时立即创建并 start 协同连接
    .collaborationClientId("cli-1")
    .collaborationDeviceId("dev-1")
    .build();

// TaiyiAgent 只负责创建与启动，不自动挂任务回调——业务侧自行注册：
agent.getCollaborationPlugin().onTask(task -> {
    // 处理平台下发任务...
});

agent.shutdown();   // 自动停止协同连接
```

未启用协同时 `getCollaborationPlugin()` 返回 null。

## SchedulePlugin

本地定时执行辅助插件，依赖一个已存在的 CollaborationPlugin 连接用于回报：

```java
SchedulePlugin scheduler = new SchedulePlugin(agent.getCollaborationPlugin());

scheduler.schedule("task-1", () -> doWork(), 0, 60_000);   // 固定频率；异常 → sendTaskError
scheduler.scheduleOnce("task-2", () -> doOnce(), 5_000);   // 成功 → sendTaskResult(taskId, "completed")
scheduler.cancel("task-1");
scheduler.shutdown();
```

内部为 2 线程 ScheduledExecutorService；`scheduleOnce` 完成后自动移除。平台侧定时任务的创建/管理用 `agent.schedules()`（ScheduleClient），触发后经协同连接下发到本插件。

### 平台定时任务的取消与补投（SC 系列）

- **取消下发**：平台经 `schedule_task.cancel` 事件下发取消（锚点 `run_record_id`，D1 定案），`onScheduleCancel` 注册消费；DigitalWorker 已接线 `TaskExecutor.scheduleCancel`——命中运行中执行则中断并回报 `cancelled` 终态，未命中进入 pendingCancels 待派发回放（取消早于派发也能命中）。
- **离线补投**：`connection.ready` 后 worker 角色并列发送 `schedule_runs.fetch_recent`（offset/limit），响应 `schedule_runs.recent` 只补投取消字段已持久化且未终态的记录；端侧按 `cancel_request_id` 幂等去重，无 cancel 字段的记录跳过。
- **终态回报**：`sendScheduleStatus` 重载支持 `durationMs`（S-13，timeout 场景）与 `cancelRequestId`（SC-D，cancelled 终态）；封套 `task.status` 可选携带 `duration_ms`/`cancel_request_id`，后端与 REST report 同口径消费。

## 独立使用（无 TaiyiAgent）

collaboration 模块不依赖核心（core）模块，可单独引入：

```xml
<dependency>
    <groupId>io.taiyiflow</groupId>
    <artifactId>taiyiflow-sdk-collaboration</artifactId>
    <version>1.0.0-SNAPSHOT</version>
</dependency>
```

配合 worker 模块的 `TaskExecutor` + `PlatformTaskReporter` 可获得幂等执行与平台回报能力，完整示例见 `CollaborationExample`（[examples.md](examples.md)）。