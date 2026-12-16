---
layout: home

hero:
  name: "太乙智启 Java SDK"
  text: "让 Java 后台拥有智能体能力"
  tagline: 几行代码驱动平台智能体多会话并行执行，或让 Java 进程成为常驻接活、请示、回报的数字员工
  actions:
    - theme: brand
      text: 快速开始
      link: /getting-started
    - theme: alt
      text: 智能体与会话
      link: /agent-and-session
    - theme: alt
      text: 智能体数字人
      link: /digital-worker

features:
  - icon: 🤖
    title: 双形态运行时
    details: TaiyiAgent 作为调用者主动驱动平台智能体；DigitalWorker 常驻协同连接接收平台下发任务，一个 SDK 覆盖两种接入形态。
  - icon: ⚡
    title: 多会话并行
    details: 基于 Java 21 虚拟线程，一个 TaiyiAgent 实例管理多个并发 AgentSession，会话间隔离、可各自暂停、恢复与中断。
  - icon: 🪝
    title: 钩子（Hook）扩展体系
    details: 流式输出、工具接管、权限审批、会话生命周期四类钩子（Hook），业务定制不侵入 SDK；不挂钩子即走内置默认行为。
  - icon: 🔧
    title: 内置工具与 MCP
    details: Shell、文件、搜索基础入口共 21 个工具，另有媒体理解、技能、定时、交互与浏览器可选工具，并支持 Streamable HTTP 与 stdio 两种 MCP 形态。
  - icon: 🛡️
    title: 安全可控
    details: READONLY / CONFIRM / AUTO 三级权限策略，工具沙盒与命令白名单，ASK 审批闭环，敏感操作尽在掌控。
  - icon: 🚀
    title: 生产级可靠性
    details: 断线自动重接（attach）/ 检查点（checkpoint）恢复，结果补传发件箱（Outbox）只补传不重跑，单实例容器部署，Spring Boot 启动器（Starter）自动装配。
  - icon: ⏸️
    title: 工具挂起与外部审批
    details: 工具声明 SUSPEND 后会话冻结为 WAITING，外部系统按结果令牌或审批人会签回填，平台驱动恢复；worker 任务保持在线、重启对账收养，全程幂等不重放。
---

## 两种接入形态

这个 SDK 把平台上的智能体（Flow）带到 Java 后台，有两种接入方式。先确定你需要哪一种，再决定读哪些文档。

| | 主动调用：`TaiyiAgent` | 常驻数字人：`DigitalWorker` |
|---|---|---|
| 谁发起 | 你的代码发起，调用后拿到回复就结束 | 平台发起，Java 进程长期在线等待派活 |
| 进程生命周期 | 随你的应用，用完即可关闭 | 常驻，需要部署为单实例容器并接入心跳 |
| 典型场景 | 业务系统里嵌入智能体能力，例如批量处理、多会话并行、给模型提供本地工具 | 让智能体像一名员工那样接任务、执行、请示审批并回报结果 |
| 身份 | API Key、JWT 或用户会话令牌 | 在上述凭证之上增加 workerId 与能力声明 |
| 需要你实现 | 可选的 Hook 与工具插件 | 身份校验与任务处理的 SPI（见数字人文档） |
| 从这里开始 | [快速开始](getting-started.md)、[智能体与会话](agent-and-session.md) | [智能体数字人](digital-worker.md)、[构建与容器部署](deployment.md) |

两种形态共用同一套会话、工具与恢复机制，理解其中一种后，另一种的上手成本很低。

## 我想……该看哪一篇

| 我的需求 | 文档 |
|---|---|
| 五分钟跑通第一个程序 | [快速开始](getting-started.md) |
| 找一个接近我场景的可运行示例 | [示例程序](examples.md) |
| 了解会话、多会话并行、断线后发生了什么 | [智能体与会话](agent-and-session.md) |
| 在工具执行前后插入自己的逻辑，或者控制哪些操作需要审批 | [钩子（Hook）体系与权限审批](hooks.md) |
| 知道内置工具能做什么、沙盒与命令白名单如何限制它们 | [内置工具插件](plugins.md) |
| 给模型提供可复用的操作说明（技能） | [技能配置与供应](skills.md) |
| 接入 MCP 服务器的工具 | [MCP 接入](mcp.md) |
| 暂停、取消、重试一次执行，或处理断线与结果补传 | [执行控制与恢复](execution-control.md) |
| 把 Java 进程做成常驻的数字员工 | [智能体数字人](digital-worker.md) |
| 不使用数字人运行时，只接收平台下发的任务与通知 | [协同插件](collaboration.md) |
| 在 Spring Boot 项目中使用 | [Spring Boot 集成](spring-boot.md) |
| 构建、容器化、接入网关并上线 | [构建与容器部署](deployment.md) |
| 让数字人以 assistant 或 agentbot 主体上线，含签发接入凭证 | [assistant / agentbot 主体部署](assistant-agentbot-deployment.md) |
| 日常运维一个已上线的数字人容器 | [单实例容器运维手册](single-instance-container.md) |
| 查协议字段、事件类型与关闭码 | [传输协议参考](protocol.md)