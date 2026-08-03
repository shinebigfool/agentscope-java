# Agent 接入外部系统方案对比

> 场景：IM 秘书的 agent 需要调用大量外部业务系统接口（CRM/ERP/财务…）。要求：① 接口录入 action 表管理，不硬编码；② 调用前按 用户表/角色表/action表 做 RBAC 权限校验；③ 工具数量增长后不撑爆上下文、信息按权限隔离。
>
> 本文梳理 agentscope 提供的 5 种工具接入方式，对比各自的流程、优缺点，给出推荐方案。
>
> **最后更新**：2026-07-31

---

## 一、先理清两层权限（不要混）

接入外部系统时，有**两层完全不同的权限**，必须分工：

| 权限层 | 判定什么 | 谁负责 | 例子 |
|---|---|---|---|
| **业务权限（你的 RBAC）** | 这个**用户/角色**能不能调这个**业务接口** | 你的系统（查 action 表 + 用户表 + 角色表） | 张三（普通员工）不能调"删除订单" |
| **agent 权限（框架的）** | 这个**agent** 调这个工具要不要**先问用户确认**（HITL） | agentscope PermissionEngine | 秘书要发邮件 → 先问"确认发送给张总？" |

**原则**：框架管 HITL（防误操作），你的系统管 RBAC（防越权）。两者都要做，下面所有方案都按这个分工设计。

---

## 二、5 种接入方式总览

| 方式 | 动态性 | 工具数量对上下文的影响 | RBAC 集成点 | ReAct 连续性 |
|---|---|---|---|---|
| ① 硬编码 @Tool | ❌ 改代码重新部署 | 全塞上下文 | 工具方法内 | ✅ 连续 |
| ② 动态注册/移除（Toolkit API） | 🟡 运行时增删 | 全塞上下文 | 工具方法内 | ✅ 连续 |
| ③ MCP 动态工具 | ✅ 热加/热删 server | 全塞上下文 | MCP server 内 | ✅ 连续 |
| ④ SchemaOnlyTool（外部执行） | 🟡 运行时注册 schema | 全塞上下文 | 执行器内（外部） | ❌ 中断（挂起+续聊）|
| ⑤ 动态工厂（推荐） | ✅ action 表驱动 | **固定 3 个入口工具** | call_action 内 | ✅ 连续 |

---

## 三、各方式的流程详解

### 方式 ①：硬编码 @Tool（最简单，但不灵活）

**机制**：用 `@Tool` 注解把每个业务接口写成一个 Java 方法，编译期固定。

```
开发阶段：
  @Tool(name="query_order") public String queryOrder(...) { 调CRM接口 }
  @Tool(name="send_email")  public String sendEmail(...)  { 调邮件接口 }
  toolkit.registerTool(new MyTools());

agent 运行时：
  LLM 看到所有 @Tool 方法 → 决定调用 → 框架直接执行方法（含你写的接口调用逻辑）
```

**RBAC 怎么加**：在工具方法内加（方法能拿到 RuntimeContext 里的 userId）。
```java
@Tool(name="query_order")
public String queryOrder(RuntimeContext ctx, @ToolParam(...) String orderId) {
    if (!rbacService.canCall(ctx.getUserId(), "query_order")) return "无权限";
    return crmClient.query(orderId);
}
```

| 优点 | 缺点 |
|---|---|
| 最简单，开箱即用 | **加接口要改代码重新部署**（你的痛点） |
| ReAct 连续，框架内执行 | 接口多了上下文爆炸（所有 @Tool 的 schema 都塞进去） |
| RBAC 在方法内自然加 | 信息无隔离（LLM 能看到所有工具 schema） |

**适合**：少量、稳定的内置工具（如秘书自带的日程/待办工具）。不适合大量外部业务接口。

---

### 方式 ②：动态注册/移除（Toolkit API）

**机制**：用 Toolkit 的运行时 API（`registerTool`/`removeTool`/`updateToolGroups`）动态增删工具，不重新部署。

```
管理面（你自建 REST）：
  POST /api/actions → 录入接口到 action 表

工具同步层（action 表变更时触发）：
  读 action 表 → 每个 action 用代码构造 ToolBase → toolkit.registerTool(...)
  （action 表删了 → toolkit.removeTool(name)）

agent 运行时：
  LLM 看到当前已注册的所有工具 → 调用 → 框架执行 ToolBase.callAsync
```

**RBAC 怎么加**：在 ToolBase.callAsync 里加。
```java
// 你动态构造的 ToolBase（每个 action 一个实例）
public class ActionTool extends ToolBase {
    public Mono<ToolResultBlock> callAsync(ToolCallParam param) {
        String userId = param.getRuntimeContext().getUserId();
        if (!rbacService.canCall(userId, this.getName())) {
            return Mono.just(ToolResultBlock.error("无权限"));
        }
        Action action = actionStore.getByName(this.getName());
        String result = httpClient.invoke(action.getUrl(), action.getMethod(), param.getInput());
        return Mono.just(ToolResultBlock.success(result));
    }
}
```

| 优点 | 缺点 |
|---|---|
| 运行时增删，不用重新部署 | **工具多了上下文仍爆炸**（注册几个，LLM 就看到几个 schema） |
| ReAct 连续 | 每个 action 要构造一个 ToolBase 实例（N 个 action = N 个对象） |
| RBAC 在 callAsync 里自然加 | 信息隔离仍靠分组，治标不治本 |
| 可分组（按系统分），按需激活 | 分组激活要预判会话用哪个系统 |

**适合**：接口数量中等（< 20个）、Java 同进程实现的工具。接口上百后仍有上下文问题。

---

### 方式 ③：MCP 动态工具（跨系统/跨语言）

**机制**：每个业务系统做成独立的 MCP server（HTTP 服务），agent 运行时自动拉取它的工具列表，热加/热删。

```
部署阶段：
  CRM系统 → 做成 MCP server（暴露 query_order / create_order 等工具）
  邮件系统 → 做成 MCP server

agent 运行时接入：
  toolkit.registerMcpClient(crmMcpServer)   → 自动拉取 CRM 的所有工具并注册
  toolkit.removeMcpClient("crm")            → CRM 所有工具自动清理

agent 运行时：
  LLM 看到所有已接入 MCP server 的工具 → 调用 → 框架转发给 MCP server 执行
```

**RBAC 怎么加**：在 MCP server 内部实现（每个 server 自己管自己的权限）。
```java
// CRM MCP server 内部
public ToolResult queryOrder(Map<String,Object> input, String userId) {
    if (!crmRbac.canCall(userId, "query_order")) return error("无权限");
    return queryDb(input);
}
```

| 优点 | 缺点 |
|---|---|
| **动态性最高**（热加/热删 server，工具自动同步） | 工具多了上下文仍爆炸 |
| 跨语言/跨系统（每个系统独立部署） | RBAC 分散到各 MCP server，**难做统一的 action 表+角色表权限** |
| 工具 schema 由 server 声明，agent 不用维护 | 要把每个业务系统改造成 MCP server（工作量大） |
| ReAct 连续 | 接口元数据不在你的 action 表里（在各自 MCP server 里） |

**适合**：业务系统已经是独立服务、跨语言团队、能改造。不适合"接口统一录 action 表 + 统一 RBAC"的场景。

---

### 方式 ④：SchemaOnlyTool（只声明，外部执行）

**机制**：只给框架工具的 schema（让 LLM 能"看到"并"提议调用"），框架不执行，调用时挂起，由你的系统接管执行。

```
工具同步层（action 表 → schema）：
  读 action 表 → 每个 action 注册成 SchemaOnlyTool（只有 schema，无执行体）
  toolkit.registerSchema(schema)

agent 运行时（关键：会中断）：
  LLM 调用 query_order
    ↓
  SchemaOnlyTool.callAsync → 抛 ToolSuspendException（永远抛）
    ↓
  框架捕获 → agent.call() 返回"挂起消息"（GenerateReason.TOOL_SUSPENDED）
    ↓ ★ agent call 在这里中断了
  你的代码拿到挂起消息 → 执行真实接口（含 RBAC）→ 构造结果消息
    ↓
  再调一次 agent.call(results) 续聊 → LLM 基于结果继续
```

**RBAC 怎么加**：在你的外部执行器里加（因为执行权完全在你手里）。

| 优点 | 缺点 |
|---|---|
| 执行权完全在你手里，RBAC 自然嵌入 | **ReAct 中断**（挂起+续聊，多工具场景链路碎） |
| 接口 schema 存 action 表，动态注册 | 工具多了上下文爆炸（和 ①②③ 一样） |
| 不用实现 ToolBase 执行体 | 续聊逻辑要自己写（框架没提供专用 API） |
| | 单轮单工具还行，连续多工具体验差 |

**适合**：少量外部工具、偶尔调用、执行逻辑在另一套系统。**不适合秘书场景的连续多工具调用**。

---

### 方式 ⑤：动态工厂（推荐 ★）

**机制**：**不注册具体的 action 工具**，只注册几个"系统入口工具"。LLM 通过入口工具"发现→调用"，具体能用什么由 RBAC 动态控制。

```
agent 启动时：不注册任何 action 工具，只注册几个"系统入口工具"
  ├─ list_available_systems   → 列出当前用户有权限的系统（查 action 表 + RBAC）
  ├─ search_actions           → 在某系统内搜可用 action
  └─ call_action              → 调用具体 action（参数：action_name + input）

LLM 工作流：
  ① 用户："帮我查下张总的订单"
  ② LLM 调 list_available_systems → 得知能用 CRM 系统（HR/财务没权限，看不到）
  ③ LLM 调 search_actions("CRM", "订单") → 得知有 query_order_by_customer
     （delete_order 没权限，不在返回里）
  ④ LLM 调 call_action("query_order_by_customer", {customer:张总})
     → 执行器：RBAC 校验 + 查 action 表 + 调真实接口 + 返回结果
  ⑤ LLM 基于结果回复用户
```

**RBAC 怎么加**：在 call_action 内加（统一入口，一处管控）。
```java
@Tool(name="call_action", description="调用一个外部系统操作")
public String callAction(
        RuntimeContext ctx,
        @ToolParam(name="action_name") String actionName,
        @ToolParam(name="input") String inputJson) {
    String userId = ctx.getUserId();
    if (!rbacService.canCall(userId, actionName)) {
        return "{\"error\":\"无权限调用此操作\"}";
    }
    Action action = actionStore.getByName(actionName);
    return httpClient.invoke(action.getUrl(), action.getMethod(), inputJson);
}
```

**权限隔离效果**：
```
张三（普通员工）跟秘书对话：
  list_available_systems → ["CRM（只读）"]           ← HR/财务系统没权限，不返回
  search_actions("CRM","订单") → ["query_order"]     ← delete_order 没权限，不返回
  call_action("query_order",...) → RBAC 通过 → 执行

李四（管理员）跟同一个秘书对话：
  list_available_systems → ["CRM","HR","财务"]        ← 全有权限
  search_actions("CRM","订单") → ["query_order","delete_order","export_report"]
```
**隔离是数据层面的**（list/search 的返回值受 RBAC 控制），不是 schema 层面。LLM 看到的工具始终是 3 个，但能"发现"的操作因人而异。

| 优点 | 缺点 |
|---|---|
| **上下文工具数固定为 3 个**（不管接多少系统） | LLM 要多调 1-2 次（list/search）才能调到目标 action |
| **信息天然隔离**（list/search 返回值受 RBAC 控制） | 依赖 LLM 正确使用 list→search→call 的流程（prompt 要引导） |
| **RBAC 一处管控**（call_action 内） | action 的参数 schema 不在 LLM 上下文里（LLM 靠 search 的描述猜参数） |
| ReAct 连续，框架内执行 | |
| 接口增删只改 action 表，不动 agent 代码 | |

**适合**：接口数量大、要统一 RBAC、要信息隔离的企业平台场景。**这正是你的场景**。

---

## 四、综合对比表

| 维度 | ① 硬编码 | ② 动态注册 | ③ MCP | ④ SchemaOnly | ⑤ 动态工厂 ★ |
|---|---|---|---|---|---|
| **动态接入**（不改代码） | ❌ | 🟡 运行时增删 | ✅ 热加/热删 server | 🟡 注册 schema | ✅ 改 action 表 |
| **接口元数据存哪** | 代码里 | action 表→ToolBase | MCP server 各自 | action 表→schema | **action 表** |
| **上下文工具数** | N 个（随接口增长） | N 个 | N 个 | N 个 | **3 个（固定）** |
| **token 开销** | 高 | 高 | 高 | 高 | **低** |
| **信息隔离** | ❌ 全暴露 | 🟡 靠分组 | 🟡 靠分组 | ❌ 全暴露 | **✅ RBAC 控制 list/search** |
| **RBAC 集成** | 方法内 | callAsync 内 | server 内（分散） | 执行器（外部） | **call_action 内（统一）** |
| **ReAct 连续性** | ✅ | ✅ | ✅ | ❌ 中断 | ✅ |
| **适合接口数量** | < 10 | < 20 | 任意（但分散） | < 10 | **任意** |

---

## 五、推荐方案：⑤ 动态工厂 + 分层设计

针对你的场景（大量外部接口、统一 RBAC、信息隔离），推荐**方式 ⑤ 动态工厂**为主，配合分层：

```
┌─────────────────────────────────────────────────────────┐
│ 管理面（你自建 REST）                                    │
│   POST /api/actions          录入外部接口到 action 表    │
│   POST /api/roles/:id/actions  给角色授权接口            │
└─────────────────────────────────────────────────────────┘
                         │
┌─────────────────────────────────────────────────────────┐
│ 数据层（admin-api Mongo）                                │
│   action 表：name/url/method/schema/sensitivity/enabled  │
│   role_action 表：角色↔action 权限矩阵                    │
│   user_role 表：用户↔角色（复用现有）                     │
└─────────────────────────────────────────────────────────┘
                         │
┌─────────────────────────────────────────────────────────┐
│ agent 工具层（固定 3 个入口工具）                         │
│   list_available_systems  → 查 RBAC 返回可用系统          │
│   search_actions          → 查 RBAC 返回可用 action       │
│   call_action             → RBAC 校验 + 调真实接口        │
└─────────────────────────────────────────────────────────┘
                         │
┌─────────────────────────────────────────────────────────┐
│ agent 运行时（双层权限）                                  │
│   LLM 调 call_action                                      │
│     ↓ ① 框架权限（PermissionEngine）：敏感操作 ASK 问用户 │
│     ↓ ② 业务权限（call_action 内 RBAC）：查 user→role→action│
│     ↓ ③ 执行：查 action 表 url → 调真实接口               │
└─────────────────────────────────────────────────────────┘
```

### 内置工具用 ①、外部接口用 ⑤（混合策略）

不必所有工具都用一种方式。实践中推荐混合：

| 工具类型 | 用哪种 | 例子 |
|---|---|---|
| 秘书内置能力 | ① 硬编码 @Tool | read_schedule / create_todo / send_im_msg（秘书自带的） |
| 外部业务系统 | ⑤ 动态工厂 | CRM/ERP/财务的几十上百个接口 |

内置的少量稳定工具用 @Tool（简单直接），外部的大量接口用动态工厂（可扩展可隔离）。

### 可选增强：少量高频接口用 ② 直注册

如果有几个**高频且所有用户都能用**的接口（如"查询天气""翻译"），可以单独用方式 ② 直接注册成 ToolBase，让 LLM 一步调到（不用走 list→search→call）。其余长尾接口走动态工厂。

---

## 六、action 表设计建议（配套）

```go
// Action —— 外部接口元数据
type Action struct {
    ActionID    string `bson:"action_id"`      // 主键
    Name        string `bson:"name"`           // 工具名（LLM 调用时用），如 query_order
    Description string `bson:"description"`    // 给 LLM 的描述（search 时给 LLM 看）
    SystemCode  string `bson:"system_code"`    // 所属系统，如 crm / erp / finance
    HttpMethod  string `bson:"http_method"`    // GET/POST
    Url         string `bson:"url"`            // 真实接口地址
    InputSchema string `bson:"input_schema"`   // 参数 JSON schema（给 LLM 的参数说明）
    Example     string `bson:"example"`        // 调用示例（帮 LLM 理解参数）
    Sensitivity string `bson:"sensitivity"`    // low/middle/high（决定框架 HITL）
    Enabled     *bool  `bson:"enabled"`
}

// RoleAction —— 角色↔接口权限（复用现有 role 体系扩展）
type RoleAction struct {
    RoleID   string `bson:"role_id"`
    ActionID string `bson:"action_id"`
}
```

**关键**：`description` 和 `example` 质量决定 LLM 能否正确调用（search 靠它判断该不该调、call 靠它知道传什么参数）。录入接口时这两个字段要写清楚。

---

## 七、待深入的方向

1. **动态工厂的 prompt 设计**：怎么引导 LLM 正确走 list→search→call 流程（避免 LLM 瞎猜 action_name）
2. **call_action 的 RBAC 怎么和现有 role/role_action 表关联**（查询性能、缓存）
3. **action 表的录入和管理面 REST 设计**
4. **工具同步的热更新**（action 表变更后怎么通知 agent，复用 notifyBridgeRefresh）
