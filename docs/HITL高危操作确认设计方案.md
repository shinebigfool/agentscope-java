# HITL 高危操作确认设计方案

> 核心目标：当 LLM 调用 `sensitivity=high` 的 action（如 delete_user、delete_org）时，系统**强制**暂停执行、发确认卡片给用户，等用户点"确认"后才真正执行。
>
> **最后更新**：2026-08-04

---

## 一、问题背景

### 1.1 当前症状

用户发"删除用户ID：5015991087"，日志显示：

```
13:58:19  call_action(get_user, uid=5015991087)     → 查到张三 ✓
13:58:24  send_card（确认删除卡片）                   → LLM 自己决定发的 ✓
13:58:26  call_action(delete_user, uid=5015991087)  → ❌ 没等用户点卡片就删了
13:58:26  delete_user 权限检查 → allowed:false        → 用户没权限，被 RBAC 拦住
13:58:30  LLM 回复"删除失败，无权限"
```

**两个问题**：

| 问题 | 根因 |
|---|---|
| 发了卡片但 LLM 没等确认就继续执行 | `send_card` 不阻塞 ReAct 循环，LLM 在同一轮里连续调了 `send_card` + `call_action(delete_user)` |
| 高危操作没有被强制拦截 | `sensitivity` 字段是死字段，`ActionExecutor.execute()` 完全不读它；卡片是 LLM"自愿"发的，不是代码强制的 |

### 1.2 为什么 LLM 自愿发卡片不可靠

当前 `send_card` 是一个普通工具，LLM 从 system prompt 的文字规则（"删除前先确认"）学会"应该发卡片"。但 LLM 行为不可控：
- 可能在同一轮里发完卡片后继续往下执行（本次 bug）
- 可能忘记发卡片直接执行
- 可能在不需要确认的低危操作上也发卡片

**HITL 必须是代码强制的，不能依赖 LLM 自律。**

---

## 二、方案选型与约束

### 2.1 为什么不用框架的 PERMISSION_ASKING？

agentscope-core 有完整的 HITL 机制（`PermissionRule(ASK)` → 工具变 `ASKING` 状态 → agent 返回 `PERMISSION_ASKING` → 调用方发卡片 → 带 `ConfirmResult` 恢复）。

**但不适用于本场景**，原因：

框架的权限引擎是**工具级**的——给整个工具配 ASK 规则。而我们的需求是**参数级**的：

```
call_action(action_name=list_users)   → sensitivity=low  → 直接放行
call_action(action_name=delete_user)  → sensitivity=high → 必须 ASK
```

同一个 `call_action` 工具，按 `action_name` 参数区分是否需要确认。框架的 `matchRule` 无法做到这一点：

```java
// ToolBase.java:206 — 默认实现
public boolean matchRule(String ruleContent, Map<String, Object> toolInput) {
    return ruleContent == null;  // ruleContent 非空时默认不匹配，需子类自己实现
}
```

`call_action` 是 `@Tool` 注解的工具（`ReflectiveFunctionTool extends ToolBase`），继承了默认的 `matchRule`。如果给 `call_action` 配 ASK 规则，**所有** action 都会被拦（包括 list_users 这种低危的），不可接受。

**结论：HITL 拦截必须在 `ActionExecutor.execute()` 内部实现**，在拿到 `ActionMeta` 后检查 `sensitivity` 字段。

### 2.2 为什么用 Redis pending 而不是框架的 ConfirmResult？

框架的 HITL 是"同一个 `agent.call()` 内暂停-恢复"的同步语义。但 OpenIM channel 是**消息驱动的异步回合制**：

```
Turn 1: 用户发"删除张三" → LLM 调 call_action(delete_user) → 拦截 → 发卡片 → 本轮结束
        (channel 的 g.run() 返回了，dispatchTask 结束)

Turn 2: 用户点卡片 → inject 消息"用户选择了：确认删除" → 新一轮 dispatchTask
        → LLM 重调 call_action(delete_user) → 这次需要知道"用户已确认"
```

Turn 1 和 Turn 2 是**两个独立的 `dispatchTask` 调用**，之间没有共享的 Java 调用栈。需要一个跨 turn 的状态存储来传递"用户已确认 delete_user"这个事实。Redis 是自然选择（项目已有 Redis 基础设施）。

### 2.3 确认的方案（已选定）

> **ActionExecutor 层拦截 + Redis pending + inputHash 防绕过**

```
阶段1（拦截）                         阶段2（确认执行）
LLM 调 call_action(delete_user)       用户点卡片 → inject "确认删除"
  ↓                                     ↓
ActionExecutor.execute()              新一轮 → LLM 重调 call_action(delete_user)
  ├─ RBAC 权限检查 ✓                    ↓
  ├─ 查 ActionMeta                    ActionExecutor.execute()
  ├─ sensitivity=high?                ├─ RBAC 权限检查 ✓
  │   └─ Redis 有 pending 匹配?        ├─ 查 ActionMeta
  │       ├─ NO → 写 pending           ├─ sensitivity=high?
  │       │     发确认卡片              │   └─ Redis 有 pending 匹配?
  │       │     返回"等待确认"           │       └─ YES → 消费 pending
  │       │     task.setCardSent(true)  │              跳过拦截，真正执行 ✓
  │       │     (本轮结束)              │
  │       └─ YES → (不该发生,见下文)    └─ 返回执行结果
  └─ sensitivity≠high → 直接执行
```

---

## 三、详细设计

### 3.1 新建 HitlService（Redis pending 状态管理）

复用 `ModelInstallService` 的 Redis 连接模式（`StatefulRedisConnection<String, String>`）。

**Redis key 结构**：
```
pending_confirm:{userId}:{actionName}
```
- `userId` = OpenIM send_id = 发起操作的用户
- `actionName` = action_id（如 `delete_user`）

**Redis value**：
```json
{
  "input_hash": "a1b2c3d4e5f6a7b8",
  "bot_user_id": "1747177094",
  "timestamp": 1722854312000
}
```

**pending 信号的生命周期（三阶段）**：

```
阶段1（拦截）:  hasMatchingPending → false → 写 pending → 返回 hitl_pending
阶段2（执行）:  hasMatchingPending → true  → 不动 pending → 执行 action
阶段3（完成）:  执行成功 → DEL pending（释放信号，防止重复执行）
                执行失败 → DEL pending（用户需重新走确认流程）
```

**关键原则：检查（阶段2）时不删，执行完（阶段3）才删**。如果"检查时就删"，执行失败后用户白确认了，pending 没了，需要重新走一遍拦截+确认。

**核心方法**：

```java
public class HitlService {
    private static final String PREFIX = "pending_confirm:";
    private static final Duration TTL = Duration.ofMinutes(30);

    private final StatefulRedisConnection<String, String> redisConn;
    private final ObjectMapper mapper = new ObjectMapper();

    /**
     * 阶段1：写入 pending 信号（用户尚未确认）。
     * 注意：不会覆盖已存在的 pending —— 如果已有 pending 且 hash 匹配（说明已经拦过一次了，
     * LLM 在重复调用），不做任何操作（由 hasMatchingPending 返回 true 放行）。
     * 如果已有 pending 但 hash 不匹配（参数变了），覆盖为新参数（旧确认失效）。
     */
    public void setPending(String userId, String actionName, String inputJson, String botUserId) {
        String key = PREFIX + userId + ":" + actionName;
        String value = mapper.writeValueAsString(Map.of(
            "input_hash", hashInput(actionName, inputJson),
            "bot_user_id", botUserId,
            "timestamp", System.currentTimeMillis()
        ));
        redisConn.sync().setex(key, TTL.toSeconds(), value);
    }

    /**
     * 阶段2：检查 pending 是否存在且 hash 匹配。
     * ★ 只读检查，不删除 pending！删除由 releasePending 在执行完成后负责。
     * @return true 如果 pending 存在且 inputHash 匹配（已拦过+参数一致，可执行）
     *         false 如果 pending 不存在或 hash 不匹配（需要拦截）
     */
    public boolean hasMatchingPending(String userId, String actionName, String inputJson) {
        String key = PREFIX + userId + ":" + actionName;
        String raw = redisConn.sync().get(key);
        if (raw == null) return false;
        PendingEntry entry = mapper.readValue(raw, PendingEntry.class);
        return entry.inputHash.equals(hashInput(actionName, inputJson));
    }

    /**
     * 阶段3：释放 pending 信号。在 action 执行完成后调用（无论成功还是失败）。
     * 释放后，再次调用同一 action 会重新触发拦截+确认流程。
     */
    public void releasePending(String userId, String actionName) {
        String key = PREFIX + userId + ":" + actionName;
        redisConn.sync().del(key);
    }

    /** SHA-256(actionName + 规范化inputJson) 前16位hex */
    private static String hashInput(String actionName, String inputJson) {
        String normalized = normalizeJson(inputJson);
        String combined = actionName + ":" + normalized;
        return SHA256.hashToString(combined).substring(0, 16);
    }
}
```

### 3.2 改 ActionExecutor.execute（核心拦截逻辑）

**设计原则：拦截交给代码（可靠），发卡片交给 LLM（灵活）。**

`ActionExecutor` 只做两件事：① 写 pending 信号 ② 返回特殊文本告诉 LLM"需要确认"。**不替 LLM 发卡片、不替 LLM 决定卡片类型**。

在现有 ② 拿到 `ActionMeta` 后、③ 执行前，插入 sensitivity 检查：

```java
public String execute(String userId, String actionName, String inputJson) {
    // ① Second-pass RBAC（已有，不动）
    String orgId = adminClient.getUserOrgId(userId);
    if (!adminClient.checkPermission(userId, orgId, actionName)) {
        return "{\"error\":\"无权限调用此操作：" + escape(actionName) + "\"}";
    }

    // ② 查 action 元数据（已有，不动）
    ActionMeta action = adminClient.getAction(actionName);
    if (action == null || !action.enabled()) {
        return "{\"error\":\"操作不存在或已停用：" + escape(actionName) + "\"}";
    }

    // ★ 新增 ②.5 HITL 拦截：sensitivity=high 时，必须有匹配的 pending 才能执行
    boolean needHitl = "high".equalsIgnoreCase(action.sensitivity());
    if (needHitl && !hitlService.hasMatchingPending(userId, actionName, inputJson)) {
        // 无 pending（首次调用）或 hash 不匹配（参数变了）→ 写 pending + 拦截
        hitlService.setPending(userId, actionName, inputJson, botUserId);
        return "{\"hitl_pending\":true,\"action\":\"" + escape(actionName) + "\","
             + "\"message\":\"此操作为高危操作，需要用户确认后才能执行。"
             + "请立即用 send_card 工具发送一张确认卡片给用户，"
             + "然后等待用户通过卡片确认。不要重复调用此操作。\"}";
    }

    // ③ 执行（已有，需小改：执行后释放 pending）
    try {
        String result = invokeExternal(action, inputJson);
        // ★ 阶段3：执行完成（无论成功失败），释放 pending 信号
        if (needHitl) {
            hitlService.releasePending(userId, actionName);
        }
        return result;
    } catch (Exception e) {
        // 执行异常也要释放 pending（用户需重新确认）
        if (needHitl) {
            hitlService.releasePending(userId, actionName);
        }
        log.error("external action call failed; action={} user={} err={}",
                actionName, userId, e.getMessage());
        return "{\"error\":\"调用失败：" + escape(e.getMessage()) + "\"}";
    }
}
```

**为什么执行后必须释放 pending（阶段3）**：

如果不释放，pending 会一直留在 Redis（直到 TTL 30 分钟过期）。这期间 LLM 如果再次调同一 action（参数一致），`hasMatchingPending` 返回 true → 直接执行，**用户只确认了一次，却执行了多次**。释放后，每次高危操作都要走完整的"拦截→确认→执行→释放"流程。

**返回的是 JSON**（和其他 action 返回格式一致），LLM 解析后能看到 `hitl_pending: true`。文本里的指令引导 LLM 去调 `send_card`——但**发什么类型（confirm/form/select）、卡片内容怎么写，全由 LLM 根据 action 的 description 和 input 参数自己决定**。

### 3.3 为什么不把 sendConfirmCard 写在代码里

最初方案是在 `ActionExecutor` 里直接调 `SendCardTool.sendConfirmCard()` 发固定格式的 confirm 卡片。这有两个问题：

1. **卡片类型不该代码拍脑袋**：`delete_user` 可能需要 confirm（确认/取消），但 `create_user` 可能需要 form（让用户确认/补充参数），`assign_role` 可能需要 select（选角色）。写死成 confirm 是不对的。
2. **卡片内容需要 LLM 理解力**：确认文案应该是自然语言（"即将删除用户张三，此操作不可逆"），让 LLM 根据 action 描述和参数生成比代码拼字符串更合理。

所以方案改为：**ActionExecutor 只拦住执行（返回 hitl_pending），由 LLM 调 send_card 发卡片**。LLM 擅长生成自然语言卡片内容，代码擅长做不可绕过的拦截。

### 3.4 为什么这个方案可靠（不会回到"LLM 自愿发卡片不可靠"的老问题）

关键区别在于**执行权的归属**：

| | 原始状态（无 HITL） | 本方案（拦截 + LLM 发卡片） |
|---|---|---|
| 谁决定要不要确认 | LLM 自愿（不可靠） | **代码强制**（sensitivity=high 必拦，LLM 无法跳过） |
| 谁决定卡片长什么样 | LLM | LLM（保持灵活） |
| **LLM 能不能跳过确认直接执行** | **能**（bug 根因） | **不能**（无 pending 时 ActionExecutor 必拦，反复返回 hitl_pending） |
| LLM 不调 send_card 会怎样 | 操作执行了（危险） | 操作不会执行（pending 没被消费），用户看不到确认卡片，LLM 反复被拦 |

**执行权始终在代码手里**（必须消费 pending 才能执行）。LLM 唯一的自由是"发不发卡片、发什么卡片"——这部分交给 LLM 是合理的。

### 3.5 LLM 不调 send_card 的兜底

如果 LLM 收到 `hitl_pending: true` 后不调 send_card（而是直接文字回复或做别的），会导致用户收不到确认卡片、操作卡住。两种兜底：

1. **system prompt 约束**（主要）：在 prompt 里明确"收到 hitl_pending 时必须调 send_card"（见 3.6）
2. **超时自动清除**（兜底）：pending TTL 30 分钟后自动失效，不会永久卡住。用户重新发消息触发新一轮时，LLM 会从头处理

最坏情况是"LLM 不发卡片 + 操作没执行"，用户知道自己的操作没成功，可以重试。这比"LLM 不经确认就执行了高危操作"安全得多。

### 3.6 改 system prompt（约束 LLM 行为）

在 `AdminSystemPrompts.java` 的通用规则中加一条：

```
N. 当 call_action 返回 hitl_pending 为 true 时，表示此操作需要用户确认。
   你必须立即用 send_card 工具发送一张确认卡片给用户（根据操作类型选择
   confirm/form/select），然后结束本轮。不要重复调用该操作。
   用户通过卡片确认后，会自动重新执行该操作。
```

同时把各 prompt 里原有的"涉及删除/移除等不可逆操作前,先向用户确认"改成更精确的表述：

```
N. 当 call_action 返回 hitl_pending 为 true 时，系统已判定此操作需要用户确认。
   请按上述规则处理（发 send_card 确认卡片）。
   你不需要自己判断哪些操作需要确认——系统会通过 hitl_pending 告诉你。
```

### 3.7 ActionExecutor 如何拿到 botUserId

当前 `ActionExecutor.execute()` 只有 `userId` 参数。写 pending 需要 `botUserId`（记录哪个 bot 触发的，审计用）。

**方案**：复用 `OpenImChannel.currentTask()` 这个已有的 volatile 单例模式（inbox consumer 是单线程的，安全），`SendCardTool` 已经在用这个模式：

```java
public String execute(String userId, String actionName, String inputJson) {
    OpenImTask task = OpenImChannel.currentTask();
    String botUserId = task != null ? task.getReceiveUserid() : null;
    // ...
}
```

### 3.8 完整时序图

```
用户               OpenIM          Channel/Consumer          ActionExecutor        Redis        LLM
 │                   │                    │                       │                 │             │
 │ "删除用户5015991087"│                    │                       │                 │             │
 │──────────────────>│                    │                       │                 │             │
 │                   │  webhook           │                       │                 │             │
 │                   │───────────────────>|                       │                 │             │
 │                   │                    │ dispatchTask          │                 │             │
 │                   │                    │ gateway.run() ────────────────────────────────────────>|
 │                   │                    │                       │                 │   reasoning  │
 │                   │                    │                       │                 │<──────┐      │
 │                   │                    │                       │ call_action(get_user)     │
 │                   │                    │                       │<──────────────────────────|
 │                   │                    │                       │ RBAC✓ sensitivity=low      │
 │                   │                    │                       │ 直接执行 get_user          │
 │                   │                    │                       │──────────────────────────>|
 │                   │                    │                       │                 │   reasoning  │
 │                   │                    │                       │ call_action(delete_user)   │
 │                   │                    │                       │<──────────────────────────|
 │                   │                    │                       │ RBAC✓                       │
 │                   │                    │                       │ sensitivity=high           │
 │                   │                    │                       │ hasMatchingPending? ──GET─>│ false
 │                   │                    │                       │──setPending(写信号)──────>│
 │                   │                    │                       │ return hitl_pending        │
 │                   │                    │                       │──────────────────────────>|
 │                   │                    │                       │                 │  reasoning  │
 │                   │                    │                       │                 │<──────┐     │
 │                   │                    │                       │ send_card(确认删除)        │
 │                   │                    │                       │<──────────────────────────|
 │                   │                    │                       │ (send_card 执行,发卡片)    │
 │                   │  确认卡片           │                       │                             │
 │<──────────────────│<──────────────────|<──────────────────────|                             │
 │                   │                    │                       │                 │  结束本轮    │
 │                   │                    │ task.cardSent=true    │                 │             │
 │                   │                    │ (跳过文字回复)         │                 │             │
 │                   │                    │                       │                 │             │
 │ 点击"确认删除"     │                    │                       │                 │             │
 │──────────────────>|                    │                       │                 │             │
 │                   │ card-interaction   │                       │                 │             │
 │                   │ (im-admin)         │                       │                 │             │
 │                   │ inject "确认删除"   │                       │                 │             │
 │                   │───────────────────>|                       │                 │             │
 │                   │                    │ dispatchTask          │                 │             │
 │                   │                    │ gateway.run() ────────────────────────────────────────>|
 │                   │                    │                       │                 │   reasoning  │
 │                   │                    │                       │                 │<──────┐      │
 │                   │                    │                       │ call_action(delete_user)   │
 │                   │                    │                       │<──────────────────────────|
 │                   │                    │                       │ RBAC✓                       │
 │                   │                    │                       │ sensitivity=high           │
 │                   │                    │                       │ hasMatchingPending? ──GET─>│ true ✓
 │                   │                    │                       │ (检查不删!)                 │
 │                   │                    │                       │ 真正执行 delete_user        │
 │                   │                    │                       │──DEL(释放信号)───────────>│
 │                   │                    │                       │──────────────────────────>|
 │                   │                    │                       │                 │  返回结果    │
 │                   │  "删除成功"         │                       │                 │             │
 │<──────────────────│<──────────────────|                        │                 │             │
```

**注意时序图中的关键步骤**：
- **阶段1（拦截）**：`hasMatchingPending → false` → `setPending`（写信号）→ 返回 hitl_pending
- **阶段2（执行）**：`hasMatchingPending → true` → **不删** → 直接执行
- **阶段3（释放）**：执行完成 → `releasePending`（DEL 信号）→ 防止重复执行

---

## 四、边界情况处理

| 场景 | 处理方式 |
|---|---|
| **用户超时未点卡片** | pending TTL 30 分钟后 Redis 自动清除。用户超时后点卡片 → inject → LLM 重调 action → 无 pending → 再次拦截返回 hitl_pending → LLM 再发卡片（重新确认） |
| **用户点"取消"** | inject 文本是 `"用户选择了：取消"`。LLM 看到后不重调 action，直接回复"已取消"。pending 自然过期 |
| **用户确认后改了参数** | inputHash 不匹配 → 再次拦截，返回 hitl_pending → LLM 再发卡片重新确认。例如确认了 `delete_user(uid=A)`，LLM 重调 `delete_user(uid=B)` → hash 不同 → 拦截 |
| **InMemoryAgentStateStore 重启** | agent 对话状态丢失，但 pending 在 Redis。重启后用户点卡片 → inject → LLM 不知道之前在等确认（对话历史没了）→ 可能直接回复或重新理解。可接受的降级 |
| **并发** | inbox consumer 单线程，同一 userId 的消息串行处理。pending 写入和消费都在同一个处理流里，无并发问题 |
| **sensitivity=middle** | 不拦截，仅日志记录。middle 留给后续增强（如"记录但不阻塞"） |
| **⚠️ LLM 用文字而非卡片确认（已知局限）** | **本方案无法区分"卡片确认"和"文字确认"**。详见下方 4.1 的专门说明 |

### 4.1 已知局限：文字确认也能触发执行

**问题描述**：本方案的 pending 在 `ActionExecutor` 拦截时就写入，不区分确认来源。如果 LLM 收到 `hitl_pending` 后不调 `send_card` 发卡片，而是发文字"确认删除吗？"，用户回复"确认" → LLM 重调 `delete_user`（参数一致）→ Redis 有 pending + hash 匹配 → **消费 pending → 执行**。

这意味着一个"是"字就能触发高危操作，绕过了卡片。

**为什么不修**：彻底修需要让卡片回调携带不可伪造的 nonce/确认码，涉及三处改动（send_card schema 加字段 + card-interaction 透传 + ActionExecutor 解析）。当前阶段选择接受这个局限，理由：
1. 实际触发概率低——system prompt 明确要求"收到 hitl_pending 必须用 send_card 发卡片"
2. 即使触发，参数必须和拦截时完全一致（inputHash 匹配），不能换目标
3. 比现状好得多——现状是 LLM 不经任何确认就直接执行

**缓解措施**：
- system prompt 强约束：`"收到 hitl_pending 时必须用 send_card 发卡片，不能用文字询问用户确认"`
- 实测观察：如果发现 LLM 经常用文字而非卡片确认，再上 nonce 方案

**升级路径（如果将来要修）**：
1. `ActionExecutor` 拦截时生成 nonce（随机 UUID），写入 pending + 返回给 LLM
2. `send_card` schema 加 `nonce` 字段，LLM 调用时必须传入
3. 卡片 JSON 里带 nonce → 前端 card-interaction 回调透传 nonce → inject 消息携带 nonce
4. `ActionExecutor` 执行时除了 inputHash 匹配，还要验证 nonce
5. 文字"确认"没有 nonce → 永远无法触发执行

---

## 五、涉及改动清单

### 5.1 新增文件

| 文件 | 说明 |
|---|---|
| `HitlService.java` | Redis pending 状态管理（setPending / checkAndConsumePending / hashInput） |

### 5.2 修改文件

| 文件 | 改动 |
|---|---|
| `ActionExecutor.java` | `execute()` 加 sensitivity=high 拦截逻辑（写 pending + 返回 hitl_pending）；新增依赖 `HitlService` |
| `AdminSystemPrompts.java` | 加规则："call_action 返回 hitl_pending 时，用 send_card 发确认卡片" |
| `BuilderConfig.java`（或 `OpenImChannelAutoConfiguration`） | 注入 `HitlService` 到 `ActionExecutor` |

### 5.3 不改的部分（明确排除）

- ❌ **不改框架代码**：`ReActAgent`、`PermissionEngine`、`PermissionRule`、`PermissionContextState`
- ❌ **不配 PermissionContextState**：因为 `call_action` 的 `matchRule` 无法按 `action_name` 参数区分
- ❌ **不改 SendCardTool**：不在代码里直接调发卡片，卡片类型和内容由 LLM 通过工具调用决定
- ❌ **不改 channel 主流程**：`dispatchTask` / `dispatchViaGateway` / `dispatchByConfigViaGateway`（`cardSent` 机制由 LLM 调 send_card 时自然触发，不需要额外处理）
- ❌ **不改 inject 路径**：inject 文本已携带确认信息（"用户选择了：确认删除"）
- ❌ **不改 im-admin**：card-interaction 已能把卡片提交转成 inject 消息
- ❌ **不处理 PERMISSION_ASKING**：不走框架权限引擎

---

## 六、为什么这样设计（FAQ）

### Q1: 为什么不直接给 call_action 配 ASK 权限规则？

框架的 `PermissionRule` 是按工具名匹配的。`call_action` 是唯一入口工具，给它配 ASK 意味着**所有 action 都被拦**（list_users、get_user 也要确认），体验不可接受。`ToolBase.matchRule` 默认实现无法按工具的输入参数（`action_name`）做细粒度匹配。

### Q2: 为什么不在 channel 层（dispatchTask）做拦截？

channel 层拿到的是 gateway 的最终返回 Msg，此时 LLM 已经完成了一整轮 reasoning + acting。如果 LLM 在一轮里调了 get_user + send_card + delete_user，channel 层无法在 delete_user 调用时介入。必须在工具执行层（ActionExecutor）拦截。

### Q3: 为什么用 inputHash？直接用 actionName 不行吗？

防止"确认了 A 操作，执行 B 操作"。例如用户确认了 `delete_user(uid=张三)`，但 LLM 因幻觉重新调 `delete_user(uid=李四)`。inputHash 确保确认的参数和执行的参数一致。

### Q4: 为什么 pending 在执行后才删除（而不是检查时就删）？

防止"确认了但执行失败"导致用户白确认。三阶段设计：
1. **拦截时写**（setPending）：记录"已被拦截，等待确认"
2. **执行前检查**（hasMatchingPending）：只读 GET，**不删**——如果检查时就删了，执行失败后 pending 没了，用户要重新走一遍确认
3. **执行后释放**（releasePending）：无论成功还是异常都 DEL——防止用户确认一次却被执行多次

如果只做"检查时消费（DEL）"会丢失"执行失败可重试"的能力；如果"执行后不释放"会导致"确认一次执行多次"的安全问题。三阶段是最严谨的。

### Q5: 为什么 TTL 是 30 分钟？

用户可能被各种事情打断（开会、接电话、思考一会儿）。30 分钟覆盖大部分"被打断"场景，几乎不会出现"回来发现过期了要重来"的情况。TTL 长短在安全上没有区别——pending 只记录"拦过+参数"，不是授权凭证，残留了也不会让错误参数通过（hash 不匹配会重新拦截）。单个 Redis key 只占几十字节，30 分钟的内存占用可忽略。后续可做成配置项。

### Q6: LLM 能不能绕过 HITL？

**换参数绕过**：不能。inputHash 校验确保用户确认的参数和执行的参数必须完全一致。

**跳过确认直接执行**：不能。sensitivity=high 且无 pending 时 ActionExecutor 必拦，LLM 无法跳过。

**用文字代替卡片确认**（已知局限）：**能**。如果 LLM 不调 send_card 发卡片，而是文字问"确认删除吗？"，用户回"是" → LLM 重调 → pending 匹配 → 执行。本方案无法区分卡片确认和文字确认（详见 4.1）。这是接受的局限，比现状（LLM 完全不确认就执行）好得多。

### Q7: 和现有的 send_card 工具冲突吗？

不冲突。本方案**不在代码里发卡片**（修正后的方案）。`send_card` 只有一种触发方式——LLM 调用。HITL 拦截只是返回 `hitl_pending: true` 文本，由 LLM 自己决定调 `send_card` 发什么类型的卡片。不存在"代码发一张 + LLM 发一张"的连发问题。

### Q8: 为什么 pending key 不带 botUserId？

`pending_confirm:{userId}:{actionName}` 只按 userId 维度。因为同一个用户给不同 bot 发高危操作的概率极低，且 key 冲突时（用户给 botA 和 botB 各发一次 delete_user）后写的 pending 会覆盖先写的——这意味着先发的卡片确认时会匹配到后写的参数 hash，inputHash 不匹配会再次拦截。这是安全的（宁可多确认一次，也不让错误参数通过）。如果后续发现需要 bot 维度隔离，key 加上 botUserId 即可。

---

## 七、本方案覆盖范围与后续规划

### 7.1 本轮覆盖的（call_action 业务 action）

本方案只覆盖 `call_action` 工具——即 MongoDB `action` 表里那 42 个业务接口（delete_user、delete_org、create_schedule 等）。这些 action 的 `sensitivity` 字段已经定义好（high/middle/low），`ActionExecutor.execute()` 是统一的执行入口，拦截逻辑集中在一处。

### 7.2 本轮不覆盖的（框架级工具，下一轮处理）

agent 上除了 `call_action`，还注册了一批框架级工具。其中部分高危工具**完全裸奔**（无 RBAC、无 HITL）。下面是完整清单和风险分级：

#### OpenIM channel 自定义工具

| 工具 | 作用 | 现有保护 | 风险 | 后续处理 |
|---|---|---|---|---|
| `install_model` | 上传 .gguf 安装离线模型到 Ollama | RBAC（checkPermission install_model） | 高 | 下一轮加 HITL（sensitivity=high 同款逻辑，或纳入 call_action 统一管理） |
| `send_card` | 发交互卡片 | 无 | 低 | 不需要（纯 UI 工具，不执行业务） |
| `list_conversations` | 读取其他会话历史 | RBAC（checkPermission） | 中（读敏感数据） | 不需要 HITL（只读），保留 RBAC 即可 |
| `read_conversation` | 读取单个会话内容 | RBAC（checkPermission） | 中（读敏感数据） | 同上 |

#### harness 框架工具（自动注册，约 20 个）

| 工具 | 作用 | 现有保护 | 风险 | 后续处理 |
|---|---|---|---|---|
| `execute` | 执行 shell 命令 | **无** | **极高** | **下一轮必须加 HITL**——LLM 可直接执行 `rm -rf` 等危险命令 |
| `write_file` | 写文件 | **无** | 高 | 下一轮加 HITL |
| `edit_file` | 编辑文件 | **无** | 高 | 下一轮加 HITL |
| `outbound_send` | 主动给其他用户发消息 | **无** | 高 | 下一轮加 HITL——LLM 可冒充 bot 给任意用户发消息 |
| `sessions_spawn` | 创建子 agent 会话 | **无** | 高 | 下一轮加 HITL |
| `memory_save` | 写长期记忆（MEMORY.md） | 无 | 中 | 暂不处理（影响有限，且写入受 workspace 约束） |
| `load_skill_through_path` | 运行时加载 skill | 无 | 中 | 暂不处理 |
| `read_file` / `list_files` / `grep_files` / `glob_files` | 只读文件操作 | 无 | 低 | 不需要 |
| `task_list` / `task_output` / `task_cancel` / `wait_async_results` | 异步任务管理 | 无 | 低 | 不需要 |
| `sessions_list` / `sessions_history` / `sessions_pending_completions` / `sessions_send` | 会话管理 | 无 | 低-中 | 暂不处理 |
| `memory_search` / `memory_get` | 读记忆 | 无 | 低 | 不需要 |
| `session_search` / `session_list` / `session_history` | 读会话 | 无 | 低 | 不需要 |

### 7.3 下一轮（框架工具 HITL）的技术路线预判

框架工具（如 `execute`、`write_file`）和 `call_action` 不同——它们是**工具级**的风险，不是**参数级**的。整个 `execute` 工具就是高危的，不存在"有的 shell 命令安全有的危险"这种区分（当然可以进一步按命令内容区分，但第一版按工具级处理就够了）。

这意味着下一轮**可以走框架的 PERMISSION_ASKING 机制**（本方案不用的那个），因为：

```java
// 框架权限引擎对工具级 ASK 是原生支持的
PermissionContextState.builder()
    .addAskRule("execute", new PermissionRule("execute", null, PermissionBehavior.ASK, "hitl"))
    .addAskRule("write_file", new PermissionRule("write_file", null, PermissionBehavior.ASK, "hitl"))
    .addAskRule("outbound_send", new PermissionRule("outbound_send", null, PermissionBehavior.ASK, "hitl"))
    .build();
```

`ruleContent=null` 表示"匹配该工具的所有调用"——这正是工具级 ASK 需要的。

但需要额外解决两个问题（下一轮的文档会详细展开）：

1. **PermissionContextState 怎么注入到 agent**：当前 `BuilderConfig` 没有配 `permissionContext`。需要建一个带 ASK 规则的 `PermissionContextState` 并通过 `.permissionContext()` 设到 agent builder 上。
2. **channel 怎么处理 PERMISSION_ASKING 返回**：当 agent 因 ASK 规则返回 `PERMISSION_ASKING` 时，channel 的 `dispatchViaGateway` / `dispatchByConfigViaGateway` 当前只取 `reply.getTextContent()`，不检查 `getGenerateReason()`。需要加一个分支：检测到 `PERMISSION_ASKING` → 发卡片 → 标记 cardSent → 本轮结束。inject 回来时带 `ConfirmResult` → agent 自动恢复。

### 7.4 两层 HITL 的关系

```
┌─────────────────────────────────────────────────────────────────┐
│ 第一层：call_action 的业务 action HITL（本方案，本轮实施）        │
│   拦截点：ActionExecutor.execute()                               │
│   判定依据：action.sensitivity == "high"                         │
│   状态存储：Redis pending_confirm:{userId}:{actionName}          │
│   适用场景：delete_user / delete_org / create_user 等业务操作     │
├─────────────────────────────────────────────────────────────────┤
│ 第二层：框架工具 HITL（下一轮，本文档不实施）                     │
│   拦截点：框架 PermissionEngine → PERMISSION_ASKING              │
│   判定依据：PermissionRule(ASK) 按工具名匹配                     │
│   状态存储：框架 AgentState（ASKING 工具调用状态持久化）          │
│   适用场景：execute / write_file / outbound_send 等框架工具       │
└─────────────────────────────────────────────────────────────────┘
```

两层独立运作，互不干扰：
- 调 `call_action(delete_user)` → 走第一层（ActionExecutor 拦截）
- 调 `execute("rm -rf /tmp")` → 走第二层（框架 PERMISSION_ASKING）
- 不会重叠（`call_action` 不在框架 ASK 规则里，`execute` 不经过 `ActionExecutor`）
