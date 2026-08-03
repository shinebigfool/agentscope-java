# 记忆架构：Redis + MySQL 存储方案

> 本文是企业级多实例部署的存储落地方案：AgentStateStore 用 Redis、BaseStore 用 MySQL，外加按会话分布式锁。
> 配套文档：`记忆架构-机制与流程.md`（记忆的分类与加载/更新/转储机制）。
>
> **最后更新**：2026-07-29

---

## 一、方案总览

```
┌─────────────────────────────────────────────────────────────┐
│  AgentStateStore = RedisAgentStateStore                      │
│  存：短期 context（热数据，每次 call 读写）                   │
│  选 Redis 理由：低延迟，每次 call 1 读 + 1 写                 │
└─────────────────────────────────────────────────────────────┘
                          │
                          │  压缩时搬家（context → 文件）
                          ▼
┌─────────────────────────────────────────────────────────────┐
│  BaseStore = JdbcStore (MySQL)                               │
│  存：workspace 长期记忆文件（冷数据，压缩/周期任务时写）       │
│  ├ MEMORY.md / daily / jsonl（记忆三件套）                   │
│  ├ skills/ / tasks/ / knowledge/                             │
│  └ .agentscope/bus/（inbox，消费即删）                       │
│  选 MySQL 理由：持久、容量大、便宜、可归档                    │
└─────────────────────────────────────────────────────────────┘
                          │
                          │  跨实例并发防护
                          ▼
┌─────────────────────────────────────────────────────────────┐
│  分布式锁（按会话加锁）                                       │
│  key = (botUserId, askUserId) 或 sessionId                   │
│  作用：规避 Redis context 和 MEMORY.md 的 read-modify-write 覆盖 │
└─────────────────────────────────────────────────────────────┘
```

### 为什么是 Redis + MySQL（不是全 Redis 或全 MySQL）

| 维度 | context（Redis） | workspace 文件（MySQL） |
|---|---|---|
| 访问频率 | 每次 call 高频读写 | 压缩/周期任务低频写 |
| 数据量 | 小（压缩后几十 KB/会话） | 大（jsonl 可达 MB） |
| 延迟要求 | 高（用户体验） | 低（后台任务） |
| 持久要求 | 可接受偶尔丢（有 workspace 兜底） | 必须持久（长期记忆） |

- **全 Redis**：延迟最优，但 jsonl 这种大文件占内存贵，且无 TTL 会堆积
- **全 MySQL**：容量最优，但每次 call 读 MEMORY.md 打 DB（~2ms 同机房可接受，跨机房有感）
- **Redis + MySQL**：热数据低延迟 + 冷数据大容量，各取所长

---

## 二、存储结构

### 2.1 Redis（AgentStateStore）的 key 结构

`RedisAgentStateStore` 默认前缀 `agentscope:session:`（`RedisAgentStateStore.java:177`）：

| Redis key | 类型 | 内容 |
|---|---|---|
| `{prefix}{sessionId}:agent_state` | String (JSON) | 完整 AgentState（context + 所有子状态） |
| `{prefix}{sessionId}:agent_state:list` | List | context 的增量 append 版（hash 变化时全量重写） |
| `{prefix}{sessionId}:agent_state:list:_hash` | String | 用于检测是否需要全量重写 |
| `{prefix}{sessionId}:_keys` | Set | 该 session 的所有 state key 索引（exists 判断用） |

**注意**：所有 key **无 TTL**，会话创建后永久存在，除非显式 `delete()`。需要补会话归档机制（见第五节）。

### 2.2 MySQL（BaseStore）的表结构

`JdbcStore`（`agentscope-extensions-mysql/.../store/JdbcStore.java`）自动建表（`initializeSchema(true)`）：

```sql
CREATE TABLE IF NOT EXISTS agent_workspace (
    namespace   VARCHAR(...) NOT NULL,    -- 分层路径元组（per user/session/agent/global）
    key         VARCHAR(...) NOT NULL,    -- 文件相对路径（如 memory/MEMORY.md）
    content     LONGTEXT,                 -- 文件内容（JSON 序列化）
    version     BIGINT,                   -- CAS 版本号
    created_at  DATETIME,
    updated_at  DATETIME,
    PRIMARY KEY (namespace, key)
);
```

**存的是文件内容的 KV**：key = 文件相对路径，value = 文件内容。workspace 的每个文件（MEMORY.md / daily / jsonl / skills / ...）都是一行记录。

**典型行示例**：

| namespace | key | 内容 |
|---|---|---|
| `agents/秘书/users/uid-1` | `memory/MEMORY.md` | "用户叫小跳，偏好简洁回复..." |
| `agents/秘书/users/uid-1` | `memory/2026-07-29.md` | 当天抽取的事实账本 |
| `agents/秘书/users/uid-1` | `agents/秘书/sessions/sess-1.jsonl` | 被压缩的原始对话 |
| `agents/秘书/users/uid-1` | `skills/.usage.json` | 技能用量遥测 |

### 2.3 workspace 文件的远程存储机制（RemoteFilesystemSpec）

切到 RedisAgentStateStore 后，workspace **自动**走 RemoteFilesystemSpec（`BuilderConfig.java:237-259` 的判断逻辑）：

```
RemoteFilesystemSpec 构造 CompositeFilesystem:
  默认 backend: LocalFilesystem(workspace)         ← 不在路由表的路径走本地
  共享路由（overlayRoute）:
    ├ memory/        → OverlayFilesystem(Remote[upper], Local[lower,只读])
    ├ MEMORY.md      → 同上
    ├ agents/<id>/sessions/ → 同上
    ├ skills/        → 同上
    ├ knowledge/     → 同上
    └ ...
```

**OverlayFilesystem 读写策略**（强一致）：
- **read**（`OverlayFilesystem.java:162-167`）：upper（Remote）优先，命中则读远程最新；miss 才读 lower（只读本地模板）
- **write**：永远写 upper（RemoteFilesystem → BaseStore）
- **read-through**：每次 read 直接打远程 store，**无本地脏缓存**
- **write-through**：同步写穿远程，无异步刷盘窗口
- **并发写**：`putIfVersion` CAS + edit 最多 5 次重试（防 lost update）

⚠️ 之前担心的"实例A写本地+远程，实例B读本地旧"**在 RemoteFilesystemSpec 下不存在**：本地不缓存用户数据，lower 层是只读脚手架模板。

---

## 三、多实例一致性分析

### 3.1 各数据的并发安全性

| 数据 | 写法 | 跨进程并发安全 | 分布式锁后 |
|---|---|---|---|
| **Redis context** | `SET`（无 CAS） | ❌ read-modify-write 会 lost update | ✅ 锁住不并发 |
| **jsonl**（offload） | syncFromRemote + Msg ID 去重 | 🟡 最终一致（按 ID 合并，不丢但不保证顺序） | ✅ 锁住更安全 |
| **MEMORY.md**（consolidator） | read 全文→LLM 提炼→overwrite | ❌ read-modify-write 覆盖 | ✅ 锁住不并发 |
| **daily**（append） | read-merge-overwrite | 🟡 有 CAS 重试，但 uploadFiles 是 last-write-wins | ✅ 锁住不并发 |

### 3.2 为什么必须加分布式锁

`callSerializationKey`（`ReActAgent.java:502`）只在**单实例内**保证同会话串行。跨实例的 lost update 场景：

```
实例A 收到 uid-1 消息 → 读 Redis state v1
实例B 收到 uid-1 消息 → 读 Redis state v1   ← 读到旧值！
实例A call 结束 → 写回 state v2
实例B call 结束 → 写回 state v2'             ← 覆盖 A，A 的对话丢失
```

分布式锁按会话加锁后，同一会话同一时刻只有一个实例处理，规避此问题。

### 3.3 本场景的已知短板（多数不适用）

| 短板 | 是否适用 | 原因 |
|---|---|---|
| Scheduler 丢任务 | ❌ 不适用 | 本项目走 Mongo + Go 组件，不用 Quartz |
| inbox 文件模拟队列竞态 | ❌ 暂不影响 | 只影响 agent 间异步消息；OpenIM 走独立 Redis Stream（原生原子）；本场景无子 agent |
| MEMORY.md 合并覆盖 | ✅ 需处理 | 分布式锁防住 |

---

## 四、配置实现

### 4.1 加依赖

`agentscope-examples/agents/agentscope-builder/pom.xml`：

```xml
<!-- Redis AgentStateStore + 可选 Redis BaseStore -->
<dependency>
    <groupId>io.agentscope</groupId>
    <artifactId>agentscope-extensions-redis</artifactId>
</dependency>
<!-- MySQL BaseStore（JdbcStore，builder 已有 agentscope-extensions-mysql） -->
<!-- 如果已声明则跳过 -->
```

### 4.2 配置 AgentStateStore（Redis）

在某个 `@Configuration` 类（如 BuilderConfig 或独立的 MemoryConfig）：

```java
import io.agentscope.extensions.redis.state.RedisAgentStateStore;
import redis.clients.jedis.JedisPooled;

@Bean
public AgentStateStore agentStateStore() {
    JedisPooled jedis = new JedisPooled("redis://localhost:6379");
    return RedisAgentStateStore.builder()
            .jedisClient(jedis)
            .keyPrefix("builder:session:")   // 可选，默认 agentscope:session:
            .build();
}
```

注入后 `BuilderConfig.builderBootstrap`（行 205 的 `Optional<AgentStateStore> sessionOpt`）会自动采用，并且：
- `isLocalStateStore` 返回 false → workspace 自动走 `RemoteFilesystemSpec`（行 256）
- 因为不是 local store，自动启用分布式文件系统模式

### 4.3 确认 BaseStore（MySQL，builder 默认已有）

builder 默认提供 JdbcStore bean（`BuilderConfig.java:175-180`）：

```java
@Bean
@ConditionalOnMissingBean(BaseStore.class)
public BaseStore baseStore(DataSource dataSource) {
    return JdbcStore.builder(dataSource).initializeSchema(true).build();
}
```

**无需额外配置**。只要 DataSource 指向 MySQL（而非默认 H2），workspace 文件就落 MySQL。

`application.yml` 配 DataSource（示例）：

```yaml
spring:
  datasource:
    url: jdbc:mysql://localhost:3306/agentscope?useSSL=false&serverTimezone=UTC
    username: root
    password: xxx
    driver-class-name: com.mysql.cj.jdbc.Driver
```

### 4.4 分布式锁（待实现）

按会话加锁，key 用组合 key 对齐会话隔离：

```java
// 伪代码：在 dispatchTask 入口或 Gateway.run 外面包一层
String lockKey = "lock:session:" + botUserId + ":" + askUserId;
// 获取锁（Redis SET NX PX，带 token 防误删）
// ... 执行 dispatchTask ...
// 释放锁（Lua 脚本校验 token）
```

锁的要点：
- **粒度**：按 `(botUserId, askUserId)` 或 sessionId，不同会话不争锁
- **只包 call**：锁住整个 dispatchTask，但不额外加重（call 本身就是串行的）
- **超时释放**：防实例宕机导致死锁（TTL 30s，call 通常几秒内完成）
- **token 防误删**：释放时校验持有者 token，避免锁过期后被别人误释放

---

## 五、容量管理与运维

### 5.1 Redis 容量（最大风险点）

**问题**：RedisAgentStateStore 的所有 key **无 TTL**，会话创建后永久存在。冷会话的 key 永远占内存。

**容量估算**（Compaction 开启，单会话稳态 ~30KB）：

| 规模 | 会话数 | Redis 占用 |
|---|---|---|
| 中小企业 | 1万用户 × 5会话 = 5万 | ~1.5 GB |
| 大企业 | 10万用户 × 5会话 = 50万 | ~15 GB |

容量本身 Redis 扛得住，真正的痛点是**僵尸会话堆积 + listSessionIds 扫描变慢**。

**应对：补会话归档机制（SessionJanitor）**：
- 定时任务扫 `listSessionIds(userId)`
- 对 N 天（如 30 天）不活跃的会话：调 `stateStore.delete(userId, sessionId)` 清 Redis key
- 会话的原始对话和长期记忆**已在 workspace（MySQL）**，删 Redis 不丢历史
- 用户回来时，agent 从空 context 开始，但能通过 memory_search/session_search 找回历史

> 注意：当前 `RedisClientAdapter` 接口没有 expire 方法（grep 确认），想给 key 加 TTL 需改 adapter。归档脚本（主动 delete）是更简单的起步方案。

### 5.2 MySQL 容量

workspace 文件随会话增长，但有天然上界：
- **MEMORY.md**：MemoryConsolidator 裁剪到 4000 token（~几 KB）
- **daily**：append-only 会涨，但 MemoryMaintenanceMiddleware 90 天后移到 archive
- **jsonl**：压缩后才产生，每会话一个，append-only 按 Msg ID 去重

应对：
- 定期清理超期 daily（MemoryMaintenanceMiddleware 已做，180 天清 session 日志）
- 大规模归档时可把 jsonl 从 MySQL 迁到对象存储（OSS/COS BaseStore）

### 5.3 CompactionMiddleware 必须开启

**前提**：Redis 不被撑爆的关键是 Compaction 把单会话压在几十 KB。HarnessAgent 默认装 CompactionMiddleware，**不要 disableCompaction(true)**。

---

## 六、性能特征

### 6.1 单次 call 的存储开销

| 阶段 | 操作 | 耗时（同机房） |
|---|---|---|
| call 开始 | Redis GET（context） | ~0.5ms |
| call 开始 | MySQL 查询（MEMORY.md，单行主键） | ~2ms |
| call 内 reasoning/acting | 全走 stateCache 内存 | 0 |
| call 结束 | Redis SAVE（context，异步） | ~0.5ms（不阻塞） |
| 压缩时（偶发） | MySQL 写 daily + jsonl | ~5-10ms |

**相对 LLM 调用（500~3000ms），存储开销可忽略**（<1%）。

### 6.2 跨机房注意

如果 builder 和 MySQL 跨机房，MEMORY.md 读取延迟可能 10~50ms。应对：
- BaseStore 也用 Redis（MEMORY.md 读取 ~0.5ms，但 jsonl 占内存）
- 或给 MEMORY.md 加本地短 TTL 缓存（需改 WorkspaceContextMiddleware，框架当前没有）

---

## 七、故障恢复与降级

| 故障 | 影响 | 恢复 |
|---|---|---|
| 单实例宕机 | 该实例在途 call 丢失（stateCache 未写回的部分） | 其他实例从 Redis 接管，分布式锁 TTL 到期自动释放 |
| Redis 宕机 | context 不可读写，新 call 失败 | Redis 恢复后自动恢复；workspace（MySQL）的长期记忆不丢 |
| MySQL 宕机 | workspace 文件不可读写，MEMORY.md 注入失败 | Redis 的 context 仍在，agent 可降级运行（无长期记忆） |
| Redis + MySQL 同时宕机 | 全部记忆不可用 | 需从备份恢复 |

**关键**：Redis 和 MySQL 互为某种程度的兜底——Redis 挂了长期记忆还在 MySQL，MySQL 挂了短期 context 还在 Redis。但两者都挂则需备份。

---

## 八、落地清单（优先级）

### P0（不做会出事）

1. ✅ AgentStateStore 配 Redis（`RedisAgentStateStore` @Bean）
2. ✅ BaseStore 配 MySQL（builder 默认 JdbcStore，配 DataSource）
3. ✅ 确认 CompactionMiddleware 开启（HarnessAgent 默认开，别 disable）
4. ✅ 分布式锁按会话加（待实现）

### P1（中期补）

5. SessionJanitor 定期归档冷会话（Redis 容量管理）
6. Redis 高可用（主从/集群，避免单点）

### P2（高负载优化）

7. BaseStore 切 Redis（降低 MEMORY.md 读取延迟，跨机房场景）
8. 会话粘性路由（降低锁竞争）
9. jsonl 迁对象存储（MySQL 容量优化）

---

## 附录：关键代码位置

| 配置点 | 代码位置 |
|---|---|
| AgentStateStore 注入点 | `BuilderConfig.java:205, 224` |
| Local/Remote spec 判断 | `BuilderConfig.java:237-259`（`isLocalStateStore`） |
| BaseStore 默认 bean | `BuilderConfig.java:175-180` |
| RedisAgentStateStore | `agentscope-extensions-redis/.../state/RedisAgentStateStore.java:177` |
| JdbcStore | `agentscope-extensions-mysql/.../store/JdbcStore.java` |
| RemoteFilesystemSpec | `agentscope-harness/.../filesystem/spec/RemoteFilesystemSpec.java:194` |
| RemoteFilesystem（read-through/write-through/CAS） | `agentscope-harness/.../filesystem/remote/RemoteFilesystem.java` |
| OverlayFilesystem（upper Remote / lower 只读 Local） | `agentscope-harness/.../filesystem/OverlayFilesystem.java:162` |
| CompactionMiddleware 默认装配 | `HarnessAgent.java`（Builder 内） |
| 串行化 key（单实例内） | `ReActAgent.java:502` |
