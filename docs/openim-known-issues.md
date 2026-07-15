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



---

## 问题 2：单线程消费瓶颈（慢请求阻塞后续消息）

### 触发场景

- 多个用户同时给 bot 发消息
- 或同一用户连续发多条消息
- 其中一条消息触发了慢操作（LLM 调用 + tool function call，耗时 10-60 秒）

### 现象

用户 B 发的消息要等用户 A 的消息处理完才开始处理：

```
时间线:
  t0: 用户A 发消息 → consumer 拿到 → 调 LLM + tool(10-60秒)
  t1: 用户B 发消息 → 入 Redis Stream 等待
  --- 用户B 等待 10-60 秒 ---
  t2: 用户A 处理完 → consumer 才拿到用户B 的消息
```

极端情况下（如 MemoryConsolidator 额外阻塞 60 秒，见问题 1），用户 B 可能等待 2 分钟以上。

### 根因

`OpenImInboxConsumer`（`redis/OpenImInboxConsumer.java:75`）使用 `Executors.newSingleThreadScheduledExecutor` 创建**单线程**消费循环。`runLoop()` 串行执行 `pop → process → ack`，一次只处理一条消息。在 `process` 期间（主要是 `gateway.run()` 调 LLM），后续消息全部积压在 Redis Stream 中等待。

### Redis Stream Consumer Group 机制说明

Redis Stream 的 consumer group 天然支持多消费者负载均衡：
- 每条消息只会被一个 consumer 消费（`XREADGROUP ... >` 游标保证不重复）
- 不同 consumer 各自拉取不同消息，自动分流
- 当前 consumer name 用 `consumer-<UUID>`，每个实例唯一

多实例部署时，不同实例的 consumer 从同一个 group 拉取，天然负载均衡，无需额外改动队列层代码。

### 约束：同 session 必须串行

同一用户（同一 session）的消息**必须串行处理**，否则 agent 的对话历史会错乱（msg1 和 msg2 并发执行，回复顺序不确定，记忆上下文混乱）。

- **单实例**：`HarnessGateway` 内部的 `SessionTurnGate`（per-session `Semaphore(1)`）保证了同 session 串行
- **多实例**：本地 `SessionTurnGate` 只管单实例内的线程，跨实例需要分布式锁

### 推荐方案

**方案 A：单实例多线程消费（推荐起步，改动最小）**

把 `OpenImInboxConsumer` 从单线程改成线程池（可配置线程数，默认 4）：

```
Redis Stream
  → N 个 consumer 线程并行 XREADGROUP(不同消息)
  → 不同 session 的消息并行处理
  → 同 session 的消息由 SessionTurnGate 串行(Semaphore 阻塞等待)
```

改动点：
- `OpenImInboxConsumer`：`newSingleThreadScheduledExecutor` → `ThreadPoolExecutor`
- `runLoop`：pop 到消息后提交到线程池，主循环继续 pop（不阻塞）
- 需要限制每个线程 pop 后处理的并发数，避免积压太多 pending
- `SessionTurnGate` 已有，不需要改

风险：
- `SessionTurnGate.acquire()` 是**阻塞式**的——如果线程 A 正在处理用户 1 的消息，线程 B 也拿到用户 1 的另一条消息，B 会阻塞在 `acquire()` 上。极端情况下所有线程都被同一 session 占住
- 缓解：用 `tryAcquire(timeout)` 替代阻塞式 `acquire`，抢不到锁的消息不处理、留 pending 等 reclaim

工作量：约 1 天

**方案 B：多线程 + 非阻塞 session 锁（推荐生产）**

方案 A 基础上，用 Redis 分布式锁替代本地 `SessionTurnGate`，且锁竞争失败的消息回退到 pending：

```
Redis Stream
  → N 个 consumer 线程并行 XREADGROUP
  → 每条消息处理前先抢 session 分布式锁(Redis SetNX)
    → 抢到: 处理 + 回发 + 释放锁 + ACK
    → 没抢到(同 session 有在处理): 不 ACK, 留 pending, 下轮 XAUTOCLAIM 重试
```

优点：线程不阻塞在锁等待上，资源利用率最高。同时为多实例部署做准备。

工作量：约 2 天

**方案 C：多实例部署（终极方案）**

每个 agentscope 实例是独立的 consumer（不同 consumer name），共享同一个 Redis Stream consumer group。Redis Stream 天然负载均衡。

```
Redis Stream (consumer group: openim-channel)
  ├── 实例 1 (consumer: instance-1) → 多线程消费
  ├── 实例 2 (consumer: instance-2) → 多线程消费
  └── 实例 N (consumer: instance-N) → 多线程消费
```

多实例的前提条件：

| 需求 | 当前状态 | 多实例需要 |
|---|---|---|
| consumer name 唯一 | ✅ `consumer-<UUID>` | ✅ 已满足 |
| 消息不重复消费 | ✅ consumer group `>` 游标 | ✅ 已满足 |
| 幂等（防重复处理） | ✅ 双 key lock+done（Redis） | ✅ 已满足 |
| 崩溃恢复 | ✅ XAUTOCLAIM reclaim | ✅ 已满足 |
| **agent 状态共享** | ⚠️ InMemory/JsonFile(本地) | ❌ 需配 Redis/MySQL AgentStateStore |
| **同 session 跨实例串行** | ✅ SessionTurnGate(本地) | ❌ 需分布式 session 锁（方案 B） |

关键缺口：
1. `AgentStateStore` 必须换成分布式的（`agentscope-extensions-redis` 或 `agentscope-extensions-mysql`），否则实例 A 的 agent 记忆实例 B 看不到。配置方式：`application.yml` 引入 `agentscope-extensions-redis` 依赖 + 提供 `DistributedStore` bean
2. 跨实例的同 session 串行需要分布式锁（方案 B 的 Redis SetNX）

工作量：方案 B + AgentStateStore 配置，约 3 天

### 当前状态

**暂不改动**（单线程够用，用户量低）。已记录方案，等有性能压力或多实例需求时实施。建议从方案 A（单实例多线程）起步。

### 相关代码

- `redis/OpenImInboxConsumer.java:75`（`newSingleThreadScheduledExecutor` 单线程瓶颈）
- `redis/RedisStreamInbox.java:92`（`pop` 方法，`XREADGROUP ... >`）
- `agentscope-harness/.../gateway/SessionTurnGate.java`（per-session 串行锁）
- `agentscope-harness/.../HarnessAgent.java:147`（线程安全 Javadoc）
