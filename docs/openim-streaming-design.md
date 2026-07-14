# OpenIM × AgentScope 流式回复方案设计

> **状态**：调研/选型阶段
> **日期**：2026-07-14
> **关联项目**：`open-im-server`、`openim-bot-bridge`、`agentscope-java`
> **目标**：让 OpenIM 里的 agent bot 具备"流式回复"能力，并在历史记录里保持消息整洁

---

## 一、背景与现状

### 1.1 当前架构

```
用户消息 → OpenIM webhook (afterMsgSaveDB)
        → openim-bot-bridge (Go)
        → Redis Stream 异步队列
        → Agent.Chat() (ReAct 循环: LLM ↔ tool, bridge 自己实现)
        → 整条回复 → OpenIM send_msg → 落库 1 条 + WS 在线推送
```

**关键特征**：
- bridge 自己实现 function calling 循环（`internal/agent/agent.go`），直连通义千问等 LLM
- 工具（tool）用 Go 编写，在 bridge 进程内调 OpenIM HTTP API
- 回复是**整条投递**，无流式效果
- OpenIM 消息**不可变**：发出去即独立一条，无 edit/update 接口，只有 `send_msg` / `revoke_msg`

### 1.2 为什么引入 AgentScope

AgentScope Java 2.0 提供了 bridge 自研所缺乏的企业级能力：
- **事件流**：28 种强类型事件（文本增量、工具调用、思考过程、HITL 确认）
- **分层记忆 + 自动压缩**：长对话不爆 prompt
- **自演化技能库 / 子 Agent 编排**
- **流式原生支持**：`dispatchStream()` 返回 `Flux<AgentEvent>`

融入 AgentScope 后，agent 能力由 Java 侧承担，bridge 退化为消息转发层。

### 1.3 流式需求

| 维度 | 诉求 |
|---|---|
| **实时性** | 用户看到 bot "边想边说"，而非等几十秒后一次性蹦出 |
| **历史记录整洁** | 流式过程结束后，库里不应留下一堆碎片消息 |
| **可靠性** | 流式中途断网/进程崩溃，消息状态可恢复 |
| **改造可控** | 不希望大改 OpenIM 核心，风险可控 |

---

## 二、关键技术事实（代码实证）

以下结论均来自对三套源码的核实，是方案选型的依据。

### 2.1 OpenIM webhook 不阻塞主流程

| 回调类型 | 调用方式 | 是否阻塞 OpenIM |
|---|---|---|
| `before*`（发消息前校验） | `SyncPost`（阻塞等响应） | ⚠️ 受 2 worker 限制 |
| `after*`（**bridge 监听的**） | `AsyncPost`（丢进 memamq 内存队列即返回） | ❌ 不阻塞 |

> **来源**：`open-im-server/pkg/common/webhook/http_client.go`（`webhookWorkerCount = 2`、`AsyncPost` 实现）
> **结论**：bridge 监听的 `afterMsgSaveDB` 是 fire-and-forget，agent 处理慢不影响 OpenIM 主流程。bridge 的 Redis Stream 主要价值是**任务持久化**（进程重启不丢）和**水平扩展**，不是规避 webhook 阻塞。

### 2.2 OpenIM 在线推送机制可复用

OpenIM 客户端通过 WebSocket 长连接收消息，server 侧通过 gRPC 推送：

```
client ◀──WebSocket──▶ msggateway
                          ▲
                 gRPC: OnlineBatchPushOneMsg
                          ▲
                   send_msg 流程触发:
                   MsgToMQ → push 模块 → onlinepusher.GetConnsAndOnlinePush
```

> **来源**：`open-im-server/internal/push/onlinepusher.go:67`（`GetConnsAndOnlinePush`）
> **结论**：流式增量可以复用这条 WS 通道推送，无需新建长连接基础设施。

### 2.3 OpenIM 消息 seq 不可变

- **`clientMsgID` 由调用方传入**，server 不重新生成（`send.go:95`）——是"标识同一条消息"的锚点
- **`seq` 在 msgtransfer 消费端分配**，单调递增、不可修改，一条消息一个 seq
- 客户端拉历史靠 `PullMsgBySeqs`，**seq 是消息的唯一身份证**
- send_msg 路径**无 clientMsgID 去重检查**，重复 clientMsgID 会各落各库、各分配 seq

> **来源**：`open-im-server/internal/msgtransfer/online_history_msg_handler.go`、`internal/rpc/msg/send.go`
> **结论**：无法通过"重复 clientMsgID 复发 send_msg"实现单条消息更新——必须新增接口。

### 2.4 AgentScope 已有的流式与持久化基础设施

| 能力 | 状态 | 位置 |
|---|---|---|
| 流式 dispatch | ✅ 已实现 | `Channel.dispatchStream()` → `Gateway.runStream()` → `ha.streamEvents()` |
| Agent 会话状态恢复 | ✅ `AgentStateStore`（Redis/MySQL/PG） | `DistributedStore` |
| 后台任务唤醒调度 | ✅ `WakeupDispatcher` + `MessageBus` | harness gateway |
| 会话级排队锁 | ✅ `SessionTurnGate`（防并发） | harness gateway |
| **入站任务持久化队列** | ❌ **缺失** | channel 入口是内存直跑 |

> **来源**：`agentscope-harness/.../gateway/Gateway.java`、`WakeupDispatcher.java`、`Channel.java`
> **结论**：AgentScope 的持久化覆盖"agent 跑到一半恢复"，但不覆盖"消息进来还没跑就崩溃恢复"——后者需要自建 inbox。

---

## 三、方案选型

### 3.1 两个独立的决策维度

流式方案 = **传输层**（OpenIM 怎么推流） × **编排层**（谁驱动 agent）。分开决策。

#### 传输层：OpenIM 怎么推送流式内容

| 路线 | 机制 | OpenIM 改造 | 前端体验 |
|---|---|---|---|
| **T1 增量推送** | WS 新增 StreamDelta 帧，真流式 | 极深（ws协议+seq语义+断线续传） | ChatGPT 级单条流式 |
| **T2 分批发送** | 攒批调现有 send_msg 发 N 条 | 无 | 多条消息，碎片感 |

#### 编排层：谁驱动 agent

| 路线 | 机制 | bridge 命运 |
|---|---|---|
| **E1 channel 直连** | OpenIM webhook → AgentScope channel → dispatchStream → 调 OpenIM | bridge 被替代 |
| **E2 bridge 中转** | OpenIM → bridge → 调 AgentScope SSE → bridge 调 OpenIM | bridge 保留 |

### 3.2 四个候选方案对比

| | 方案① T1+E1 | 方案② T2+E1 | 方案③ T2+E2 | 方案④ T1+E2 |
|---|---|---|---|---|
| **名称** | 全链路真流式 | channel 伪流式 | bridge 伪流式 ⭐ | bridge 真流式 |
| **OpenIM 改造** | 极深 | 无 | 无 | 极深 |
| **AgentScope 对接** | 写 channel | 写 channel | bridge 加 SSE 客户端 | bridge 加 SSE 客户端 |
| **前端改造** | 深（流式渲染+重连） | 无 | 无 | 深 |
| **流式体验** | ★★★★★ | ★★★ | ★★★ | ★★★★★ |
| **历史记录** | 干净 | 碎片 | 碎片 | 干净 |
| **可靠性** | 复杂 | 有持久化缺口 | ✅ bridge Redis Stream 兜底 | ✅ bridge 兜底 |
| **工作量** | 数月 | 数周 | 数天 | 数周-数月 |
| **风险** | 高（改 OpenIM 核心） | 中 | 低 | 中-高 |

### 3.3 推荐路线：渐进式演进

```
阶段 0 (现状)                阶段 1 (验证)              阶段 2 (体验)            阶段 3 (终极)
bridge 自研 agent   ──►   方案③ bridge 伪流式  ──►   方案④ bridge 真流式  ──►  方案① 全链路(可选)
                           └ 融入 AgentScope            └ OpenIM 流式接口       └ 多 IM 统一
                             agent 能力, 最小改动         历史记录单行优化          (仅多IM场景)
```

**阶段 1（方案③，强烈推荐起步）**：
- bridge 加 AgentScope SSE 客户端，攒批发 send_msg
- OpenIM 零改造，前端零改造，bridge 改动小（~几天）
- 价值：快速验证 AgentScope agent 能力 + 初步流式感

**阶段 2（方案④，体验优化）**：
- OpenIM 新增流式接口（start/append/end，详见第四节）
- 前端做流式渲染，历史记录保持单条
- bridge 仍保留，可靠性不降级

**阶段 3（方案①，按需）**：
- 仅当需要多 IM（OpenIM + 钉钉 + 飞书 + 网页）统一管理时才考虑
- 写 OpenIM channel adapter，替代 bridge

---

## 四、阶段 2 核心设计：OpenIM 流式消息接口

针对"分批发送导致历史记录碎片"的问题，**新增一组流式消息接口**，让一次流式回复在库里只产生 **1 条记录 + 1 个 seq**。

### 4.1 设计思路：绕开 seq 不可变性

```
新增 ContentType: StreamingText (建议 215, 避开现有 101/106)
新增 3 个 HTTP 接口:
  POST /msg/stream_start    创建流式消息, 分配 1 个 seq, 返回 streamId
  POST /msg/stream_append   用 streamId 追加内容, 不分配 seq, 直接 onlinePush
  POST /msg/stream_end      用 streamId 结束, UPDATE 最终内容
```

**关键**：`stream_append` **不落库、不分配 seq**，只走 WS 推送。只有 `start` 落 1 行、`end` 更新这 1 行。

### 4.2 时序流程

```
agent (AgentScope/bridge)                OpenIM Server                    前端 (WS)
        │                                       │                            │
        │── stream_start(clientMsgID=X) ───────►│ 分配 seq=10                │
        │                                       │ 落库 1 条 {seq:10,         │
        │   ◄────────── return streamId=X ──────│   clientMsgID:X,           │
        │                                       │   content:"",              │
        │                                       │   status:"streaming"}      │
        │                                       │── WS: StreamStart ────────►│ 显示空气泡
        │                                       │                            │ (seq=10)
        │── stream_append(X, "你好") ──────────►│ 不落库, 不分配 seq ★       │
        │                                       │── WS: StreamDelta ────────►│ 追加 "你好"
        │                                       │   {seq:10, delta:"你好"}   │
        │── stream_append(X, "!张三") ─────────►│                            │ 追加 "!张三"
        │                                       │── WS: StreamDelta ────────►│
        │   (agent 继续产出...)                  │                            │
        │                                       │                            │
        │── stream_end(X, fullContent) ────────►│ UPDATE 这条记录:           │
        │                                       │   content=fullContent,     │
        │                                       │   status:"done"            │
        │                                       │── WS: StreamEnd ──────────►│ 用 fullContent
        │                                       │   {seq:10}                 │ 覆盖渲染(最终一致)
```

### 4.3 为什么这样能保持"单行记录"

| 操作 | 是否落库 | 是否分配 seq | WS 推送 |
|---|---|---|---|
| `stream_start` | ✅ INSERT 1 条 | ✅ 分配 1 个 | StreamStart 帧 |
| `stream_append` | ❌ 不落库 | ❌ 不分配 | StreamDelta 帧 |
| `stream_end` | ✅ UPDATE 这条 | ❌ 不分配 | StreamEnd 帧 |

**最终历史记录：仅 1 条**（seq=10）。流式过程的所有增量只在 WS 通道里流，不污染数据库。

### 4.4 复用 OpenIM 已有机制（降低改造成本）

- **seq 只在 start 分配一次** → 不破坏 seq 单调递增 + `PullMsgBySeqs` 拉历史逻辑
- **onlinePush 直接复用**（`onlinepusher.go:67`）→ append 只是把内容包成 StreamDelta 帧推送
- **最终一致性兜底**：即使 append 期间丢帧，`stream_end` 推送完整内容，前端覆盖渲染

### 4.5 边界情况处理

| 场景 | 处理策略 |
|---|---|
| **append 中途 agent 进程崩溃** | `stream_start` 时记录超时时间；定时任务扫描超过 N 分钟未 `stream_end` 的记录，自动 end + 推送错误提示（"回复中断"）。bridge 中转方案下，Redis Stream 保证 agent 跑完才 end，此风险低 |
| **客户端 append 期间断线重连** | 重连后对 seq=10 调 `PullMsgBySeqs` 拉到 `status:"streaming"` → 前端显示"生成中"；若已 `done` 则显示完整内容。**因只有 1 个 seq，无需追"流到第几个 delta"** |
| **客户端离线（无 WS）** | append 的 WS 帧丢失，但 `stream_end` 落库的完整内容会被下次拉历史补全。离线用户看到的是最终结果，体验等同于普通消息 |
| **重复 stream_start（相同 clientMsgID）** | server 侧加幂等：同 clientMsgID 已存在则返回已有 streamId，不重复分配 seq |

### 4.6 改造工作量评估

| 改造项 | 工作量 | 说明 |
|---|---|---|
| OpenIM 新增 3 个 API + contentType | 中 | 仿 `send_msg`，但 append 不走 MsgToMQ/seq 分配 |
| onlinePush 推送 StreamDelta 帧 | 小 | 复用现有推送通道，MsgData 包新结构 |
| msggateway WS 协议扩展 | 中 | 新增 StreamStart/Delta/End 帧类型 |
| 落库逻辑 | 小 | start 时 insert，end 时 update（MongoDB `$set`） |
| **前端 SDK + 渲染层** | **大（主要成本）** | 流式追加渲染、断线重连、end 覆盖 |
| AgentScope/bridge 对接 | 小 | 调 start/append/end 三个 HTTP |

---

## 五、阶段 1 落地细节：bridge 伪流式（方案③）

作为起步方案，bridge 退化为"AgentScope SSE 客户端 + 攒批发 OpenIM"。

### 5.1 数据流

```
OpenIM webhook → bridge → Redis Stream → consumer
                                      → 调 AgentScope /v1/chat/completions (stream:true, SSE)
                                      → 攒批 (50字 / 500ms / 遇标点)
                                      → OpenIM send_msg (每批一条)
```

### 5.2 bridge 改造点

```go
// 改造前: bridge/internal/handler/webhook.go
reply, err := h.appAgent.Chat(ctx, askID, question, systemPrompt)  // 整条
h.openim.SendTextMsg(bot, user, reply)

// 改造后: 调 AgentScope SSE 流式接口 + 攒批
stream := h.agentscope.StreamChat(ctx, systemPrompt, question)  // 新增 SSE 客户端
buf := NewStreamBuffer(maxBytes: 50, flushInterval: 500ms)
for delta := range stream.Deltas() {
    buf.Append(delta)
    if buf.ShouldFlush() {
        h.openim.SendTextMsg(bot, user, buf.Flush())  // 攒批发
    }
}
if buf.HasRemaining() {
    h.openim.SendTextMsg(bot, user, buf.Flush())
}
```

### 5.3 可删除的 bridge 代码

融入 AgentScope 后，bridge 的这些 Go 代码可整体删除（agent 能力转移给 Java）：
- `internal/agent/`（ReAct 循环、tool 注册、tool 实现）
- `internal/llm/`（LLM 客户端、function calling 解析）

**保留**：`internal/handler`（webhook 入队）、`internal/queue`（Redis Stream 消费）、`internal/openim`（回发）、`internal/botstore`（bot 名单）。

### 5.4 普通渐进迁移策略

> 普通 bot（每 bot 自带 LLM 配置）当前直连 LLM，可不迁移；仅超级管理员 bot 先走 AgentScope，验证稳定后再逐步推广。

---

## 六、编排层决策：为什么推荐 bridge 中转（E2）而非 channel 直连（E1）

### 6.1 核心结论

> **Channel 不是"更好的 bridge"，而是"多 IM 统一网关"。单 OpenIM 场景下，它的价值兑现不了。**

### 6.2 channel 方案的隐藏成本

若用 AgentScope channel 直连（E1），为补持久化需在 channel 入口插入 Redis inbox，则：
- bridge 的 webhook 解析、Redis Stream、幂等、回发逻辑**全部用 Java 重写一遍**
- `Channel.dispatch()` 被自建 consumer 绕过，退化成纯 webhook adapter
- **最终结构 ≈ bridge 结构**（同构），付出重写成本却换不回架构升级

### 6.3 何时才值得上 channel（方案①）

仅当**同时**满足：
1. 要接入多个 IM（OpenIM + 钉钉 + 飞书 + 网页 ChatUI），追求统一管理
2. 能接受重写 OpenIM adapter 的工作量
3. bot 跑得快或可接受丢边缘消息（channel 内存直跑无持久化）

### 6.4 对比表

| 维度 | bridge 中转 (E2) | channel 直连 (E1) |
|---|---|---|
| Go 代码复用 | ✅ 全保留 | ❌ Java 重写 |
| 持久化可靠性 | ✅ Redis Stream 现成 | ⚠️ 需自建 inbox |
| 进程数 | 2（bridge + AgentScope） | 1（AgentScope） |
| 多 IM 统一 | ❌ | ✅ |
| 流式能力 | ✅（SSE 客户端） | ✅（dispatchStream） |
| 阶段 1 落地成本 | 低 | 中-高 |

---

## 七、风险与注意事项

| 风险 | 影响 | 缓解 |
|---|---|---|
| AgentScope chat-completions 接口在 agent 配 tool 时内部自闭环执行，不返回中间 tool_calls | bridge 无法"只推理一轮"，必须等 agent 跑完 | 符合预期（就是要最终结果），但意味着 bridge 拿不到中间 tool 调用事件做"工具进度提示"。除非用 SSE 流式（`dispatchStream` 吐 28 种事件含 ToolCallStart） |
| OpenIM 工具需用 Java 重写注册到 AgentScope Toolkit | bridge 的 Go tool 作废 | tool 本质是 HTTP 调用，Java 用 OkHttp 重写成本低（每个 ~30 行）。或用 MCP 协议让 Go tool 不重写 |
| 流式 append 不落库，进程崩溃导致消息卡 "streaming" | 历史记录残留僵尸流 | 定时任务超时清理（start 后 N 分钟无 end 自动 end） |
| OpenIM ws 协议扩展影响核心稳定性 | 全站消息收发受影响 | 流式帧与普通帧隔离，新 contentType 不影响现有逻辑；灰度发布 |
| API Key 泄露（builder 示例曾写死在 application.yml） | 百炼额度被盗刷 | 用环境变量 `DASHSCOPE_API_KEY`，勿提交 git；已泄露的 Key 立即轮换 |

---

## 八、术语表

| 术语 | 含义 |
|---|---|
| **bridge** | `openim-bot-bridge`，Go 编写的 OpenIM bot 中转服务 |
| **AgentScope** | `agentscope-java`，阿里巴巴开源的企业级 Java agent 框架 |
| **channel** | AgentScope 的 IM 网关抽象，现支持钉钉/飞书/企微/GitHub/GitLab |
| **dispatch / dispatchStream** | Channel 接口的两个核心方法，前者阻塞返回最终回复，后者返回流式事件 |
| **seq** | OpenIM 消息序列号，单调递增、不可变，客户端拉历史的依据 |
| **clientMsgID** | 调用方传入的消息标识，用于客户端去重 |
| **onlinePush** | OpenIM 通过 WebSocket 向在线客户端实时推送消息的机制 |
| **HITL** | Human-In-The-Loop，人机协作（工具审批、参数确认） |
| **T1 / T2 / E1 / E2** | 传输层路线（T）/ 编排层路线（E）的编号，见第三节 |

---

## 九、参考代码位置

### OpenIM
- `pkg/common/webhook/http_client.go` — webhook `SyncPost`/`AsyncPost`，`webhookWorkerCount=2`
- `internal/rpc/msg/callback.go:104,139` — `after*` 回调用 `AsyncPost`（不阻塞）
- `internal/rpc/msg/send.go:95,197` — send_msg 流程，clientMsgID 透传
- `internal/push/onlinepusher.go:67` — `GetConnsAndOnlinePush`（WS 推送通道）
- `internal/api/router.go:257,260` — `send_msg` / `revoke_msg` 路由
- `internal/msgtransfer/online_history_msg_handler.go` — seq 分配 + 落库

### openim-bot-bridge
- `internal/agent/agent.go` — ReAct 循环（MaxToolRounds=5）
- `internal/agent/tools.go` — ToolRegistry
- `internal/handler/webhook.go` — webhook 入口 + processor
- `internal/queue/` — Redis Stream 消费者
- `internal/llm/openai_compatible.go` — LLM 客户端

### AgentScope Java
- `agentscope-harness/.../gateway/Channel.java` — Channel 接口（dispatch/dispatchStream）
- `agentscope-harness/.../gateway/Gateway.java` — run/runStream
- `agentscope-harness/.../gateway/HarnessGateway.java:192,222` — runStream 实现
- `agentscope-harness/.../gateway/WakeupDispatcher.java` — 唤醒调度
- `agentscope-harness/.../gateway/SessionTurnGate.java` — 会话排队锁
- `agentscope-harness/.../DistributedStore.java` — 分布式持久化抽象
- `agentscope-extensions-channel-dingtalk/.../DingTalkChannel.java` — channel 实现范例
- `agentscope-spring-boot-starters/agentscope-chat-completions-web-starter/.../ChatCompletionsController.java` — OpenAI 兼容 SSE 接口
- `agentscope-extensions-model-dashscope/.../DashScopeModelProvider.java` — 百炼模型 SPI
