# 大模型区分：第二步 — Gateway 路径模型隔离方案

> 目标：`use_gateway=true` 的 bot（super-bot + 秘书）各自使用 agent_config 里配的模型，而非 application.yml 的统一模型。
>
> **状态**：方案设计，待检查
> **前置**：第一步（表结构合并 + dispatch 统一）已完成

---

## 一、现状问题

```
use_gateway=false（单轮）
  → LlmClient.chat(agent_config 的 provider/model/api_key)  ✅ 每个 bot 用自己的模型

use_gateway=true（gateway）
  → 共享 HarnessAgent → application.yml 配的单一 DashScopeChatModel  ❌ 所有 bot 用同一个模型
```

**根因**：`dispatchByConfigViaGateway` 调 `gateway.run()`，Gateway 路由到共享的 HarnessAgent 实例，后者的 Model 在构建时绑死（`BuilderBootstrap` 注入 `b.model(model)`）。HarnessAgent 的 `model` 字段是 `final`，call 级别无法切换。

---

## 二、方案对比

### 方案 A：每个 agent_config 一个 HarnessAgent 实例

**原理**：给每个 `use_gateway=true` 的 agent_config 创建独立的 HarnessAgent，各自绑定自己的 Model。共享 Toolkit + stateStore + filesystem。

```
config-A (secretary, qwen-plus)  → HarnessAgent-A (model=qwen-plus)
config-B (app-admin, qwen-max)   → HarnessAgent-B (model=qwen-max)
config-C (legal-bot, qwen-turbo) → HarnessAgent-C (model=qwen-turbo)
```

**Gateway 路由改造**：`dispatchByConfigViaGateway` 根据 agent_config_id 选择对应的 HarnessAgent，而非走共享实例。

**改动点**：
1. `HarnessGateway` 注册多个 agent（`registerAgent(agentId, agent)` 接口已有）
2. `dispatchByConfigViaGateway` 用 agent_config_id 作为 agentId 路由
3. agent_config 模型字段为空时 fallback 到默认 agent（application.yml 的模型）
4. Model 实例通过 `LlmClient.getOrCreateModel()` 复用（同凭证指纹的 config 共享 Model）

**优点**：
- 最干净——每个 agent 真正独立
- 框架原生支持（Gateway 已有多 agent 路由能力）
- 不需要改 HarnessAgent 框架

**缺点**：
- agent 实例数 = agent_config 数，内存开销（每个 HarnessAgent ~几 MB）
- 需要动态注册/注销 agent（config 增删时）

### 方案 B：共享 agent + onModelCall middleware 切换

**原理**：所有 use_gateway=true 的 bot 共享一个 HarnessAgent，但在 `onModelCall` middleware 里根据 RuntimeContext 的 agent_config_id 动态切换 Model。

```
所有 bot → 共享 HarnessAgent
  ↓ onModelCall middleware
  ↓ 从 RuntimeContext 取 agent_config_id
  ↓ 查 config 的 provider/model/api_key
  ↓ 用 LlmClient.getOrCreateModel() 获取 Model 实例
  ↓ 替换本次 model call 的目标
```

**改动点**：
1. 新建 `DynamicModelMiddleware`（实现 MiddlewareBase.onModelCall）
2. 从 RuntimeContext 取 agent_config_id（需要在 dispatchByConfigViaGateway 时存进去）
3. 用 LlmClient 复用 Model 缓存
4. onModelCall 里替换 model 调用

**优点**：
- 一个实例，省内存
- 复用 LlmClient 的 Model fingerprint 缓存

**缺点**：
- `onModelCall` 的签名是 `Flux<AgentEvent> onModelCall(Agent, RuntimeContext, ModelCallInput, Function)`——它是拦截 model 调用，但能否"替换" model 对象需要确认
- 改动 middleware 链的 model 调用逻辑，可能影响 streaming

### 方案 C：最小改动 — dispatchByConfigViaGateway 直接构建临时 agent

**原理**：不改 Gateway/HarnessAgent 架构，在 `dispatchByConfigViaGateway` 里为每个 config 临时构建一个轻量 agent（或从缓存取），调完即弃。

```
dispatchByConfigViaGateway(task, ac):
  1. 从 ac 取 provider/model/api_key
  2. 用 LlmClient.getOrCreateModel() 获取 Model
  3. 从 agentCache 取或构建临时 HarnessAgent（绑这个 Model）
  4. 调 agent.call(messages)
  5. 返回 reply
```

**改动点**：
1. `dispatchByConfigViaGateway` 不再调 `gateway.run()`，改为自己构建/缓存 agent
2. 用 ConcurrentHashMap 缓存 agent 实例（key = config_id）
3. agent_config 模型为空时用默认模型（当前行为）

**优点**：
- 不改 Gateway/HarnessAgent 框架
- agent 缓存避免重复构建
- config 增删自动反映（缓存 miss 时新建，缓存过期时丢弃）

**缺点**：
- 绕过了 Gateway 的 session 管理（需要自己管 session）
- 多一个 agent 构建路径，和现有的 gateway.run() 不统一

---

## 三、推荐方案

**方案 A（每个 config 一个 HarnessAgent）**，理由：

1. **框架原生支持** — `HarnessAgent.Builder` + `Gateway.registerAgent` 已经有多 agent 能力
2. **不侵入框架** — 不需要改 ReActAgent / onModelCall 的行为
3. **session 隔离自然** — 每个 agent 有独立的 stateStore slot，session 路由由 Gateway 管
4. **Toolkit 共享** — 多个 HarnessAgent 可以共享同一个 Toolkit（工具定义不重复）

---

## 四、方案 A 详细设计

### 4.1 Model 解析

复用 `LlmClient` 的 `getOrCreateModel(ModelCredentials)` 和 fingerprint 缓存：

```java
// 从 agent_config 取模型凭证
ModelCredentials creds = new ModelCredentials(
    ac.provider(), ac.model(), ac.endpoint(), ac.apiKey());
Model model = llmClient.getOrCreateModel(creds);  // 缓存命中直接返回
```

- 同凭证的 config 共享 Model 实例（fingerprint = provider|endpoint|model|apiKey）
- 凭证为空（provider/model 都空）→ 用 application.yml 的默认模型

### 4.2 Agent 实例缓存

```java
// OpenImChannel 或新类 AgentPool
private final ConcurrentHashMap<String, HarnessAgent> agentPool = new ConcurrentHashMap<>();

HarnessAgent getOrCreateAgent(AgentConfig ac) {
    return agentPool.computeIfAbsent(ac.configId(), id -> {
        // 构建 HarnessAgent，绑 ac 对应的 Model
        // 共享 Toolkit + stateStore + filesystem
        // 注意：middleware 链（SystemPromptInjector 等）也要挂上
    });
}
```

**缓存失效**：ConfigRefreshSubscriber 收到刷新信号时 `agentPool.clear()`（粗粒度，简单）

### 4.3 Gateway 路由

**两种子方案**：

**A-1：走 Gateway（推荐）**

让 Gateway 按 agent_config_id 路由到不同的 agent。需要：
- `InboundMessage.dm()` 的 `preferredAgentId` 传 config_id
- Gateway 的 `resolveAgent()` 优先用 preferredAgentId
- agent 用 config_id 注册到 Gateway

**问题**：HarnessGateway 当前只有一个 main agent（`bindMainAgent`），多 agent 需要用 `registerAgent`。但 session 路由（`resolveOrCreateMainSession`）和 main agent 绑定。需要确认多 agent 路由是否和 session 管理兼容。

**A-2：不走 Gateway，直接调 agent.call()**

绕过 Gateway，`dispatchByConfigViaGateway` 直接从 agentPool 取 agent，调 `agent.call(messages, runtimeContext)`。

**问题**：session 管理（Redis context 持久化、session key 路由）需要自己做，和 Gateway 的 session 管理重复。

### 4.4 推荐 A-2（不走 Gateway，直接调 agent）

**理由**：
1. Gateway 的多 agent session 路由能力未经验证（可能有坑）
2. `dispatchByConfigViaGateway` 已经知道 session key（`(channelId:botUserId, askUserId)`），可以直接构造 RuntimeContext 调 agent.call
3. agent 共享同一个 stateStore（Redis），session 隔离由 stateStore 的 `(userId, sessionId)` key 保证

```java
private String dispatchByConfigViaGateway(OpenImTask task, AgentConfig ac) {
    // 1. 获取或创建 agent（按 config_id 缓存）
    HarnessAgent agent = agentPool.getOrCreateAgent(ac);

    // 2. 构建 RuntimeContext（session 隔离）
    String sessionKey = channelId + ":" + task.getReceiveUserid() + ":" + task.getSendUserid();
    RuntimeContext ctx = RuntimeContext.builder()
            .userId(task.getSendUserid())
            .sessionId(sessionKey)
            .put("gateKey", gateKey)  // 供 SystemPromptInjector 用
            .build();

    // 3. 调 agent
    List<Msg> messages = List.of(new UserMessage(task.getQuestion()));
    Msg reply = agent.call(messages, ctx).block();

    return reply != null ? reply.getTextContent() : null;
}
```

### 4.5 Agent 构建

agentPool 里构建 HarnessAgent 时，需要复制当前主 agent 的配置（Toolkit + stateStore + filesystem + middleware），只改 Model：

```java
HarnessAgent buildAgentForConfig(AgentConfig ac, HarnessAgent template) {
    Model model = resolveModel(ac);  // 从 ac 的 provider/model/api_key 构建，或用默认
    return HarnessAgent.builder()
            .model(model)
            .agentId(ac.configId())     // 用 config_id 作为 agentId
            .name(ac.configId())        // name = agentId（CompactionMiddleware 路径一致）
            .stateStore(template.getStateStore())    // 共享 Redis
            .filesystem(template.getFilesystem())    // 共享 RemoteFilesystem
            .toolkit(template.getToolkit())          // 共享 Toolkit
            .middleware(...)              // 挂 SystemPromptInjector 等
            .build();
}
```

**关键约束**：
- `b.name(ac.configId())` — CompactionMiddleware 用 `agent.getName()` 拼 jsonl 路径，必须和 RemoteFilesystemSpec 的 agentId 一致
- `b.agentId(ac.configId())` — stateStore 和 filesystem 的 namespace 隔离用 agentId
- Middleware 链要和主 agent 一致（SystemPromptInjector + MemoryMiddleware + CompactionMiddleware）

### 4.6 默认模型 Fallback

agent_config 的 provider/model 为空时（super-bot 的 config 没填模型）：

```java
Model resolveModel(AgentConfig ac) {
    if (!ac.hasModelConfig()) {
        return defaultModel;  // application.yml 的 DashScopeChatModel
    }
    return llmClient.getOrCreateModel(LlmClient.fromAgentConfig(ac));
}
```

---

## 五、改动清单

### Java 侧

| 文件 | 改动 |
|---|---|
| `OpenImChannel.java` | `dispatchByConfigViaGateway` 改为从 agentPool 取 agent + 直接调 `agent.call()` |
| 新建 `AgentPool.java` | 管理 HarnessAgent 缓存（key=config_id），构建/失效 |
| `LlmClient.java` | `getOrCreateModel()` 从 private 改 public |
| `ConfigRefreshSubscriber.java` | agentPool.clear()（配置变更时失效） |

### 不改的部分

| 文件 | 原因 |
|---|---|
| `HarnessAgent.java` | 不改框架 |
| `HarnessGateway.java` | gateway 路径不再用于 dispatchByConfigViaGateway |
| `BuilderConfig.java` | 主 agent 的构建不变，agentPool 自行管理子 agent |
| `admin-api` | 不改（agent_config 已有模型字段） |

---

## 六、风险与注意点

| 风险 | 说明 | 应对 |
|---|---|---|
| agent 实例内存 | 每个 HarnessAgent ~几 MB，100 个 config = 几百 MB | agentPool 用软引用或 LRU 限制大小 |
| Middleware 链一致性 | agentPool 构建的 agent 必须挂和主 agent 相同的 middleware | 在 buildAgentForConfig 里复制 middleware 列表 |
| CompactionMiddleware 路径 | `agent.getName()` 拼 jsonl 路径，必须和 RemoteFilesystemSpec 一致 | `b.name(ac.configId())` |
| stateStore session 隔离 | 多个 agent 共享同一个 stateStore，session key 不能冲突 | key = (userId, sessionId)，userId=askUserId，sessionId 含 botUserId |
| Memory 操作模型 | agentPool 构建的 agent 的 memory 操作用哪个模型？ | 构建时传 `MemoryConfig.model(qwen-flash)` |
| agent 失效时机 | config 改了模型但 agentPool 还是旧的 | ConfigRefreshSubscriber 清缓存 |

---

## 七、实施顺序

1. `LlmClient.getOrCreateModel()` 改 public
2. 新建 `AgentPool`（HarnessAgent 缓存 + 构建 + 失效）
3. 改 `dispatchByConfigViaGateway`（从 agentPool 取 agent + 调 `agent.call()`）
4. `ConfigRefreshSubscriber` 加 agentPool.clear()
5. 编译 + 端到端验证：
   - 秘书（use_gateway=true）用自己的模型回复
   - 应用管理员（use_gateway=true，模型为空）用默认模型回复
   - 单轮 bot（use_gateway=false）用自己的模型回复（已有）
   - 切换 agent_config 的模型后，新消息用新模型（agentPool 失效后重建）

---

## 附录：当前 dispatchByConfigViaGateway 的调用链

```
dispatchTask
  → agentBindingStore.resolve(recv, send)
  → agentConfigStore.getConfig(binding.configId)
  → if use_gateway:
      dispatchByConfigViaGateway(task, ac)
        → InboundMessage.dm(channelId:botUserId, askUserId, messages)
        → router.resolveRoute(config, inbound)
        → gateway.run(route.context(), inbound.messages(), ...)
          → HarnessGateway.run()
            → resolveOrCreateMainSession(gateKey, agent, userId)
            → agent.call(messages, runtimeContext)  ← 这里用的是共享 agent
              → ReActAgent reasoning/acting loop
              → SystemPromptInjector.onSystemPrompt()  ← 注入人设 + action 列表
              → Tool execution (call_action / send_card)
        → reply.getTextContent()
```

改造后：
```
dispatchTask
  → agentBindingStore.resolve(recv, send)
  → agentConfigStore.getConfig(binding.configId)
  → if use_gateway:
      dispatchByConfigViaGateway(task, ac)
        → agentPool.getOrCreateAgent(ac)  ← 按 config 取/建 agent（绑 ac 的模型）
        → RuntimeContext.builder().userId(askUserId).sessionId(...).build()
        → agent.call(messages, runtimeContext)  ← 直接调，不走 Gateway
          → ReActAgent reasoning/acting loop
          → SystemPromptInjector.onSystemPrompt()
          → Tool execution
        → reply.getTextContent()
```
