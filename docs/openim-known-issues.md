# OpenIM Channel 已知问题与优化项

> **最后更新**：2026-07-15
> **关联模块**：`agentscope-extensions-channel-openim`、`agentscope-builder`

---

## 问题 1：Agent 首次响应极慢（~60-90 秒）

### 触发场景

- **agentscope-builder 刚启动后**，收到第一条 super bot 消息（走 HarnessAgent 路径）
- 或距离上次消息超过 30 分钟后的第一条消息
- 表现：用户发消息后，bot 要等 **1-2 分钟** 才回复

### 现象

日志时间线（实际案例）：

```
09:22:18.017  PRE_CALL (agent 开始处理)
09:22:19.937  POST_REASONING (LLM 第 1 轮推理，~2 秒)
09:22:20.039  list_users tool 调用成功（admin-api 返回，~40ms）
09:22:31.049  POST_REASONING (LLM 第 2 轮推理，~11 秒)
09:23:31.554  ★ MEMORY.md consolidated (16405 chars) ← 阻塞 60 秒！
09:23:45.866  POST_CALL (最终回复，又 14 秒)
09:23:45.906  reply sent
```

**总耗时约 88 秒**，其中 LLM 调用约 13 秒（正常），**MemoryConsolidator 阻塞了约 60 秒**。

### 根因

`MemoryMaintenanceMiddleware`（`agentscope-harness/.../middleware/MemoryMaintenanceMiddleware.java`）在 agent 回复**之后**、`gateway.run()` 返回**之前**，同步运行 LLM 记忆整理（consolidation）。

```java
// MemoryMaintenanceMiddleware.java:142
public Flux<AgentEvent> onAgent(...) {
    return next.apply(input)
            .concatWith(                              // ← concatWith = 串行，先跑完 agent 再跑 consolidation
                    Mono.fromRunnable(() -> maybeRunMaintenance(rc))
                            .subscribeOn(Schedulers.boundedElastic())
                            ...);
}
```

- `concatWith` 语义：agent 回复流结束后，**追加** consolidation 的 Mono，两者串行
- `maybeRunMaintenance` 内部用 `DEFAULT_MIN_GAP = 30 分钟` 做冷却（`MemoryMaintenanceMiddleware.java:71`）
- **首次调用时** `lastRunAt` 初始值为 `Instant.EPOCH`（1970 年），`Duration.between(EPOCH, now)` 远超 30 分钟 → **首次必然触发**
- consolidation 调用一次 LLM 把对话历史压缩成 `MEMORY.md`（16405 字符），耗时约 60 秒
- 30 分钟内的后续调用会短路跳过（`maybeRunMaintenance:159`），所以"启动后第一条慢，后面快"

**本质**：这是 AgentScope 的分层记忆设计——用 LLM 把对话历史整理进 `MEMORY.md`，代价是首次/定期阻塞约 60 秒。对 IM bot 场景（回复速度优先）这是个体验问题。

### 推荐方案

**方案 A：关闭 consolidation（推荐，适合 IM 场景）**

不配置 `MemoryConsolidator`，`MemoryMaintenanceMiddleware` 只做文件级维护（日志归档），不调 LLM 压缩。回复速度最快（LLM 调用后立即返回）。

- 改动位置：`BuilderConfig.builderBootstrap()` 里 `configureAllAgents` 的 middleware 配置，或 `HarnessAgent.Builder` 不挂 `MemoryMaintenanceMiddleware`
- 影响：`MEMORY.md` 不会自动更新（agent 长期记忆质量略降），但短期对话记忆（上下文窗口内）不受影响
- 适用：IM bot 场景，回复延迟敏感

**方案 B：改为异步执行（需改框架源码）**

把 `concatWith`（串行）改成 `subscribe`（异步），consolidation 在后台跑，不阻塞 `gateway.run()` 返回。

```java
// 改前：concatWith（串行，阻塞）
return next.apply(input).concatWith(Mono.fromRunnable(...));

// 改后：doOnNext + subscribe（异步，不阻塞）
return next.apply(input).doOnComplete(() -> Mono.fromRunnable(...).subscribe());
```

- 改动位置：`agentscope-harness` 的 `MemoryMaintenanceMiddleware.java`（上游框架源码）
- 风险：agentscope 是上游框架，改了不好维护（升级时要重新 patch）
- 收益：保留 consolidation 能力，同时不阻塞回复

**方案 C：不改动（接受首次慢）**

- 首次 ~60 秒慢，但 30 分钟内后续调用快（consolidation 被跳过）
- 适合能接受冷启动延迟的场景

### 当前状态

**暂不改动**（用户确认先记录，不动记忆整理）。首次响应慢是已知行为，30 分钟内重复调用不受影响。

### 相关代码

- `agentscope-harness/src/main/java/io/agentscope/harness/agent/middleware/MemoryMaintenanceMiddleware.java:142`（`concatWith` 阻塞点）
- `agentscope-harness/src/main/java/io/agentscope/harness/agent/middleware/MemoryMaintenanceMiddleware.java:71`（`DEFAULT_MIN_GAP = 30min`）
- `agentscope-harness/src/main/java/io/agentscope/harness/agent/memory/MemoryConsolidator.java`（LLM 压缩逻辑）

---

## 问题 2：已读标记"不生效"（会话数据污染）

### 触发场景

- bot 收到单聊消息后，调 `mark_conversation_as_read` 标记已读
- 日志显示标记成功（`marked read; conv=... seq=...`），OpenIM server 也返回 `errCode=0`
- 但客户端的已读状态没有更新

### 现象

OpenIM server 日志（`as_read.go:162`）：
```
MarkConversationAsRead  hasReadSeq: 504, req.HasReadSeq: 39
```

**bot 的当前 hasReadSeq 是 504，但请求只标记到 39**。

### 根因

OpenIM 的 `MarkConversationAsRead`（`as_read.go:179`）逻辑：
```go
if req.HasReadSeq > hasReadSeq {   // 39 > 504? → false
    // 不执行 SetHasReadSeq，直接跳过
}
```

当 `req.HasReadSeq < 当前 hasReadSeq` 时，OpenIM 认为是"过时标记"，直接跳过不更新。

**数据证据**（MongoDB `seq_user` 集合）：
```
会话 si_2915978542_9608618823:
  消息实际 seq: 1 ~ 40  (msg 文档只有 40 条)
  max_seq:      51       (seq 分配器当前值)
  read_seq:     504      ← ★ 远超 max_seq！
```

**根因是历史测试数据残留**：之前测试时这个会话有过大量消息（seq 推到了 500+），bot 的 `read_seq` 跟着推到了 504。后来消息记录被清理了（msg 文档只保留最近 100 条），但 `seq_user.read_seq` **没有被重置**——它还停在历史最高值 504。

正常情况下 `read_seq` 永远 ≤ `max_seq`，两者同步推进。删除消息时如果只删 `msg` 文档不重置 `seq_user.read_seq`，就会产生这种不一致。

**这不是 channel 的 bug**——代码逻辑和 bridge 完全一致（都用 `task.Seq` 标记）。

### 验证方法

用一个**全新的会话**（两个从没互发过消息的用户）测试，seq 从 1 开始正常递增，hasReadSeq 不会异常，标记已读会正常生效。

### 推荐方案

- **当前不动**：代码逻辑正确，问题是测试环境污染。清理测试数据或用新会话验证即可。
- **如果想彻底避免**：标记已读前先查会话的 maxSeq，标记到 maxSeq 而非 webhook seq。但多一次 API 调用，且 bot 场景下"已读"状态意义不大（用户不需要看 bot 的已读未读）。

### 当前状态

**已排查清楚，非代码 bug**。测试环境污染导致 hasReadSeq 异常偏高。

---

## 问题 3：调试日志级别（INFO 偏多）

### 现象

`AdminApiClient` 和 `GenericHttpTool` 当前用 `log.info` 打印每次 admin-api 请求/响应，正常运行时日志量较大。

### 推荐

调试完成后把以下日志改回 `log.debug`：
- `AdminApiClient.call()`：`admin-api request: METHOD URL body=...` / `admin-api response: status=... body=...`
- `GenericHttpTool.callAsync()`：`tool NAME called; METHOD path body=... → N chars`

### 当前状态

**保留 INFO**（调试阶段，方便排查）。联调完成后改回 debug。
