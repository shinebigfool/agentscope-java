# Agent 接入外部系统：动态工厂方案设计（方案 B）

> 本文档是《Agent接入外部系统方案对比.md》中方案 ⑤ 动态工厂的详细设计。
> 核心目标：agent 通过统一的 call_action 工具调用大量外部业务接口，接入时录 action 表（不写代码），调用前按 RBAC 校验权限，工具列表不随接口数量增长。
>
> **最后更新**：2026-07-31

---

## 一、方案总览

```
┌─────────────────────────────────────────────────────────┐
│ 管理面（自建 REST，复用 im-admin /api/role + 新增 /api/action）│
│   POST /api/action          录入外部接口元数据             │
│   POST /role/:id（现有）     给角色绑定 action（复用现有）   │
│   POST /user/:uid/role（现有）给用户分配角色（复用现有）     │
└─────────────────────────────────────────────────────────┘
                         │
┌─────────────────────────────────────────────────────────┐
│ 数据层（im-admin Mongo）                                 │
│   action 表（新建）：接口元数据（name/desc/url/schema）    │
│   role_action 表（现有）：角色↔action 绑定                │
│   user_role 表（现有）：用户↔角色↔组织                    │
│   role 表（现有）：角色定义                               │
└─────────────────────────────────────────────────────────┘
                         │ agent 每次 call
                         ▼
┌─────────────────────────────────────────────────────────┐
│ RbacActionMiddleware（onSystemPrompt，每次 call 一次）     │
│   ① ctx.getUserId() 拿到当前用户（= OpenIM askUserId）     │
│   ② 查 RBAC：该用户可用哪些 action                        │
│   ③ 把 action 列表（文字）注入 system prompt              │
└─────────────────────────────────────────────────────────┘
                         │
┌─────────────────────────────────────────────────────────┐
│ agent 工具层（toolkit 全局注册，固定不变）                 │
│   call_action：统一执行入口（参数 action_name + input）    │
│     ├─ 二次 RBAC 校验（防越权）                           │
│     ├─ 查 action 表拿接口信息                             │
│     └─ 调真实外部接口                                     │
└─────────────────────────────────────────────────────────┘
```

### 为什么用这个方案（前面几轮讨论的结论）

| 问题 | 本方案怎么解决 |
|---|---|
| 工具多了上下文爆炸 | toolkit 全局只注册 call_action 一个工具，action 列表在 prompt 文字里 |
| 不同用户看到不同工具 | middleware 按用户查 RBAC，注入各自的 action 列表到 prompt |
| 工具隔离的并发串台 | 不动态注册工具到 toolkit，只改 per-call 的 prompt，无共享状态问题 |
| 接口动态接入 | 改 action 表即可，不动 agent 代码 |
| 权限管控 | 复用 im-admin 现有 RBAC（CheckPermission），call_action 内二次校验 |

---

## 二、数据模型设计（跨项目核实）

### 2.1 现有 im-admin 的权限表（复用，不动）

经核实 `open-im-admin/internal/model/model.go`，现有 RBAC 三件套：

```go
// Role 角色定义（model.go:114-121，现有，不改）
type Role struct {
    RoleID     string    `bson:"role_id"     json:"role_id"`     // 如 org_admin、member
    Name       string    `bson:"name"        json:"name"`
    Desc       string    `bson:"desc"        json:"desc"`
    IsSystem   bool      `bson:"is_system"   json:"is_system"`   // 内置不可删
    CreateTime time.Time `bson:"create_time" json:"create_time"`
}

// RoleAction 角色-动作映射（model.go:123-127，现有，不改）
// action 字段存裸字符串，如 "bot.create" / "query_order" / "*"
type RoleAction struct {
    RoleID string `bson:"role_id" json:"role_id"`
    Action string `bson:"action"  json:"action"`
}

// UserRole 用户-角色-组织（model.go:129-134，现有，不改）
type UserRole struct {
    UserID string `bson:"user_id" json:"user_id"`
    OrgID  string `bson:"org_id"  json:"org_id"`  // 全局角色填 "*"
    RoleID string `bson:"role_id" json:"role_id"`
}
```

**现有 RBAC 能力（复用，不改）**：
- `rolestore.CheckPermission(ctx, userID, orgID, action)` — 判断用户是否有某 action 权限（含 `*` 通配）`role.go:254`
- `rolestore.ListUserPermissions(ctx, userID)` — 返回用户所有 action 列表 `role.go:217`
- 9 个 REST API（`/role`、`/user/:uid/role`、`/user/:uid/permissions`、`/check` 等）`handler/role.go:14-27`

### 2.2 关键问题：现有 RoleAction 表够不够

经核实，现有 `RoleAction.Action` 存的是**裸字符串**（如 `"bot.create"`），**没有 action 的元数据主表**。它只是一张绑定关系表，不知道 "query_order" 这个 action 长什么样、怎么调用。

用户要接外部接口，需要知道每个接口的：调用地址、HTTP 方法、参数 schema、所属系统。这些元数据现有表承载不了。

### 2.3 新建 action 主表（唯一需要新增的）

```go
// Action 外部接口注册表（新建，配合现有 RoleAction 做 RBAC）
// action_id 同时是 role_action.action 的值（外键关联）
type Action struct {
    ActionID     string    `bson:"action_id"      json:"action_id"`      // 主键，如 query_order（= role_action.action 的值）
    Name         string    `bson:"name"           json:"name"`           // 显示名（给 LLM 看），如"查询订单"
    Description  string    `bson:"description"    json:"description"`    // 给 LLM 的描述（search 时 LLM 靠它判断该不该调）
    SystemCode   string    `bson:"system_code"    json:"system_code"`    // 所属外部系统，如 crm / erp / email
    HttpMethod   string    `bson:"http_method"    json:"http_method"`    // GET / POST
    Url          string    `bson:"url"            json:"url"`            // 真实接口地址
    InputSchema  string    `bson:"input_schema"   json:"input_schema"`   // 参数 JSON schema（给 LLM 的参数说明）
    InputExample string    `bson:"input_example"  json:"input_example"`  // 调用示例（帮 LLM 理解参数格式）
    Sensitivity  string    `bson:"sensitivity"    json:"sensitivity"`    // low / middle / high（决定是否需要 HITL 确认）
    Enabled      *bool     `bson:"enabled"        json:"enabled"`        // nil/true=启用
    CreatedTime  time.Time `bson:"created_time"   json:"created_time"`
    UpdateTime   time.Time `bson:"update_time"    json:"update_time"`
}
const ActionTableName = "action"
```

### 2.4 改动清单（最小化）

| 改动 | 说明 |
|---|---|
| **新建** Action struct + 表名常量 | model.go 追加 |
| **新建** actionstore | 参考 agentstore 模式，CRUD + ListByActions（按 action_id 列表批量查元数据） |
| **新建** action handler + 路由 | `POST /api/action`、`GET /api/action/:id`、`PUT`、`DELETE`、`GET /api/actions` |
| **新建** mongo 集合 + 索引 | Collections 加 Action 字段；EnsureIndexes 加 action_id 唯一 + system_code 索引 |
| RoleAction 表 | **不动**（继续做绑定关系） |
| Role 表 | **不动** |
| UserRole 表 | **不动** |
| CheckPermission | **不动**（直接复用，action 字符串就是 action_id） |

### 2.5 数据流（复用 + 新建后）

```
Action（新，接口元数据）
  │ action_id（如 query_order）
  │
  ├──→ RoleAction（现有，绑定）─── role_id ───→ Role（现有，角色定义）
  │                                          ↑
  │                                    UserRole（现有，user+org+role）
  │                                          ↓
  └──→ call_action 执行时：CheckPermission(userID, orgID, "query_order")（现有，不用改）
```

**关键**：action 字符串在新表是主键（元数据），在 RoleAction 是外键（绑定）。CheckPermission 不用改，因为它本来就是字符串精确匹配。

---

## 三、action 列表的注入时机

### 3.1 为什么用 onSystemPrompt

经核实完整的 RuntimeContext 传递链路：

```
OpenImTask.askUserId（发送方）
  → OpenImChannel.dispatchByConfigViaGateway（OpenImChannel.java:442）
    → InboundMessage.dm(channelId:botUserId, askUserId, messages)
      → ChannelRouter.resolveRoute（ChannelRouter.java:110）：userId = senderId = askUserId
        → HarnessGateway.run（HarnessGateway.java:177）：RuntimeContext.userId = askUserId
          → ReActAgent.seedSystemMsg（ReActAgent.java:544）
            → applySystemPromptMiddlewares → onSystemPrompt(ctx)  ← 此时 ctx.getUserId() = askUserId
```

**结论**：onSystemPrompt 被调用时，`ctx.getUserId()` 已经是当前用户的 askUserId，可以安全用来查 RBAC。

### 3.2 onSystemPrompt vs onReasoning

| 维度 | onSystemPrompt（推荐） | onReasoning |
|---|---|---|
| 触发频率 | **一次 call 一次** | 每轮 ReAct 都跑 |
| ctx.getUserId() | ✅ 可用（askUserId） | ✅ 可用 |
| 适合本场景 | ✅ action 列表单次 call 内稳定，不需要每轮重算 | ❌ 会重复查 RBAC、重复注入 |
| 改 prompt 方式 | 直接 `return Mono.just(prompt + 追加)`（管道式，简单） | 要改 ReasoningInput（洋葱式，更重） |

**推荐 onSystemPrompt**：一次 call 查一次 RBAC、注入一次，避免每轮重复。

### 3.3 RbacActionMiddleware 完整实现

```java
package io.agentscope.extensions.channel.openim.middleware;

import io.agentscope.core.agent.Agent;
import io.agentscope.core.agent.RuntimeContext;
import io.agentscope.core.middleware.MiddlewareBase;
import java.util.List;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;

/**
 * 按当前用户 RBAC 注入可用 action 列表到 system prompt。
 *
 * <p>挂在 onSystemPrompt（一次 call 一次），ctx.getUserId() 此时已是 OpenIM askUserId
 * （由 HarnessGateway 从 InboundMessage.senderId 注入）。
 *
 * <p>注入的是 action 列表的文字描述（name + description + example），不是工具 schema。
 * LLM 看到列表后，通过统一的 call_action 工具调用具体 action。
 */
public class RbacActionMiddleware implements MiddlewareBase {

    private final ActionService actionService;  // 查 action 表 + RBAC 的服务

    public RbacActionMiddleware(ActionService actionService) {
        this.actionService = actionService;
    }

    @Override
    public Mono<String> onSystemPrompt(Agent agent, RuntimeContext ctx, String currentPrompt) {
        String userId = ctx != null ? ctx.getUserId() : null;
        if (userId == null || userId.isBlank()) {
            return Mono.just(currentPrompt);  // 防御：没 userId 不注入
        }

        // 查 RBAC（阻塞 IO 放 boundedElastic）
        return Mono.fromCallable(() -> actionService.listAllowedActionsWithMeta(userId))
                .subscribeOn(Schedulers.boundedElastic())
                .map(actions -> {
                    if (actions == null || actions.isEmpty()) {
                        return currentPrompt;
                    }
                    return currentPrompt + buildActionSection(actions);
                })
                .onErrorResume(e -> {
                    // RBAC 查询失败不阻断 call，保留原 prompt
                    return Mono.just(currentPrompt);
                });
    }

    /** 把 action 列表格式化成 system prompt 文字段落。 */
    private String buildActionSection(List<ActionMeta> actions) {
        StringBuilder sb = new StringBuilder("\n\n## 你可以调用以下操作\n");
        sb.append("使用 call_action 工具调用，传入 action_name 和 input（JSON）。\n\n");
        for (ActionMeta a : actions) {
            sb.append("- ").append(a.actionId)
              .append("：").append(a.description);
            if (a.inputExample != null && !a.inputExample.isEmpty()) {
                sb.append("。示例：").append(a.inputExample);
            }
            sb.append("\n");
        }
        return sb.toString();
    }
}
```

### 3.4 ActionService（查 action 表 + RBAC）

```java
public class ActionService {
    private final AdminApiClient adminClient;  // 复用现有，连 im-admin
    private final Cache<String, List<ActionMeta>> cache;  // 缓存 userId → actions

    /** 查用户可用的 action 列表（含元数据），受 RBAC 过滤。 */
    public List<ActionMeta> listAllowedActionsWithMeta(String userId) {
        return cache.get(userId, id -> {
            // ① 查用户的所有权限 action（复用现有 /api/user/:uid/permissions）
            //    返回 ["query_order", "send_email", ...]
            List<String> actionIds = adminClient.listUserPermissions(userId);

            // ② 批量查 action 元数据（新增的 /api/actions?ids=query_order,send_email）
            //    返回 [{actionId, description, inputExample, ...}]
            return adminClient.listActionsMeta(actionIds);
        });
    }
}
```

**缓存要点**：onSystemPrompt 一次 call 一次，但多用户并发时仍会频繁查。用 Caffeine 缓存（TTL 5 分钟），action 表变更时通过 notifyBridgeRefresh 清缓存。

---

## 四、call_action 工具设计（动态工厂核心）

### 4.1 为什么不动态注册工具

前面讨论确认：动态注册到 toolkit 会导致并发权限串台（toolkit 是 agent 实例共享的）。call_action 是**全局注册一次、无状态、对所有用户一致**的工具，隔离靠"prompt 列表 + 二次 RBAC"两层保证。

### 4.2 CallActionTool 实现

```java
package io.agentscope.extensions.channel.openim.tool;

import io.agentscope.core.agent.RuntimeContext;
import io.agentscope.core.tool.Tool;
import io.agentscope.core.tool.ToolParam;

/**
 * 统一的外部操作调用入口。
 * LLM 通过此工具调用所有外部接口，action_name 由 system prompt 里的列表告知。
 */
public class CallActionTool {

    private final ActionExecutor executor;  // 执行器：RBAC 校验 + 调真实接口

    @Tool(
            name = "call_action",
            description = "调用一个外部系统操作。action_name 和参数格式见系统提示中的可用操作列表。")
    public String callAction(
            RuntimeContext ctx,
            @ToolParam(name = "action_name", description = "要调用的操作名，如 query_order")
                    String actionName,
            @ToolParam(name = "input", description = "操作参数，JSON 格式字符串")
                    String inputJson) {

        String userId = ctx.getUserId();
        return executor.execute(userId, actionName, inputJson);
    }
}
```

### 4.3 ActionExecutor（执行 + RBAC）

```java
public class ActionExecutor {
    private final AdminApiClient adminClient;    // 查 RBAC + action 表
    private final HttpClient httpClient;         // 调真实接口

    public String execute(String userId, String actionName, String inputJson) {
        // ① 二次 RBAC 校验（防 LLM 越权调用，即使 prompt 没列它也可能瞎调）
        boolean allowed = adminClient.checkPermission(userId, "*", actionName);
        if (!allowed) {
            return "{\"error\":\"无权限调用此操作：" + actionName + "\"}";
        }

        // ② 查 action 表拿接口信息
        ActionMeta action = adminClient.getAction(actionName);
        if (action == null || !action.enabled) {
            return "{\"error\":\"操作不存在或已停用：" + actionName + "\"}";
        }

        // ③ 调真实外部接口
        try {
            return httpClient.invoke(action.url, action.httpMethod, inputJson);
        } catch (Exception e) {
            return "{\"error\":\"调用失败：" + e.getMessage() + "\"}";
        }
    }
}
```

**两层权限的关键**：
- **第一层**（middleware 注入 prompt）：让 LLM 只"看到"它有权调的 action（防止它尝试没权限的，浪费 ReAct 轮次）
- **第二层**（call_action 内校验）：即使 LLM 瞎调了没权限的，执行时也会被拒（防越权）

---

## 五、LLM 工作流（完整时序）

```
用户："帮我查下张总的订单"
  │
  ▼ call 开始
  │
  ① RbacActionMiddleware.onSystemPrompt
     ctx.getUserId() = "user_zhangsan"
     查 RBAC → 张三可用：[query_order, send_email]
     注入 prompt："## 你可以调用以下操作\n- query_order：查询订单...\n- send_email：发邮件..."
  │
  ② LLM reasoning（看到的工具列表只有 call_action 一个）
     LLM 看到 prompt 里的 action 列表 + 用户消息
     LLM 决定：调用 call_action("query_order", {"customer":"张总"})
  │
  ③ CallActionTool.callAction 执行
     ├─ 二次 RBAC：CheckPermission("user_zhangsan", "*", "query_order") → true
     ├─ 查 action 表：query_order → url=http://crm/api/orders, method=POST
     ├─ 调真实接口：POST http://crm/api/orders {"customer":"张总"}
     └─ 返回：{"orderId":"12345","amount":"5000"}
  │
  ④ LLM 第二轮 reasoning（拿到工具结果）
     基于结果回复用户："张总的订单号是 12345，金额 5000 元。"
  │
  ▼ call 结束
```

### 不同用户的隔离效果

```
张三（普通员工）：
  prompt 注入：[query_order, send_email]    ← 只有查询和发邮件
  LLM 只会调这两个 action

李四（管理员）：
  prompt 注入：[query_order, delete_order, send_email, export_report, manage_users]
  LLM 能调这五个 action（包括删除/导出/管理）

即使李四的 prompt 泄露给 LLM 调 delete_order，
call_action 内 CheckPermission 也会按调用者的 userId 二次校验。
```

---

## 六、管理面 API 设计（im-admin 侧）

### 6.1 新增的 action 管理 API

| 方法 | 路径 | 说明 |
|---|---|---|
| POST | `/api/action` | 录入外部接口 |
| GET | `/api/action/:id` | 查单个 action 元数据 |
| PUT | `/api/action/:id` | 更新接口信息 |
| DELETE | `/api/action/:id` | 删除接口 |
| GET | `/api/actions` | 列表（支持 ?system_code= 过滤） |
| GET | `/api/actions/batch?ids=a,b,c` | 批量查元数据（给 ActionService 用） |

### 6.2 复用的现有 RBAC API（不动）

| 方法 | 路径 | 说明 |
|---|---|---|
| GET | `/api/user/:uid/permissions` | 查用户的所有 action（ListUserPermissions） |
| GET | `/api/check?user_id=&action=` | 判断用户是否有某 action 权限（CheckPermission） |
| POST | `/api/role` + POST `/api/user/:uid/role` | 创建角色 + 分配角色（现有） |

### 6.3 给角色绑定 action 的流程

```
管理员录入接口：
  POST /api/action  {action_id:"query_order", system_code:"crm", url:"...", ...}

管理员创建角色：
  POST /api/role  {role_id:"sales", actions:["query_order","send_email"]}

管理员给用户分配角色：
  POST /api/user/zhangsan/role  {role_id:"sales", org_id:"*"}

→ 张三现在能调 query_order 和 send_email
```

---

## 七、与现有架构的集成点

| 已有组件 | 在本方案的角色 |
|---|---|
| im-admin 的 role/role_action/user_role 表 + CheckPermission | 直接复用，做 RBAC 校验 |
| AdminApiClient（channel-openim 现有） | 扩展：加 listUserPermissions / checkPermission / getAction / listActionsMeta |
| agent_binding / agent_config（前面做的） | config 决定哪个 agent 配哪些工具组；call_action 是所有 agent 共享的 |
| dispatchByConfig | 命中 binding 后的 agent 自然带上 RbacActionMiddleware |
| notifyBridgeRefresh | action 表/角色变更后通知 agent 清 ActionService 缓存 |
| ConfigRefreshSubscriber | 收到 refresh 时清 action 缓存 |

---

## 八、分阶段实施

### P0：最小可用（先跑通链路）
1. im-admin 新建 action 表 + CRUD API
2. channel-openim 新增 CallActionTool + ActionExecutor（先硬编码几个 action 测试）
3. 新增 RbacActionMiddleware（先不查 RBAC，注入全部 enabled action）
4. 端到端验证：录入 action → 秘书能调到

### P1：RBAC 权限隔离
5. ActionService 接入 ListUserPermissions（复用现有）
6. middleware 按用户过滤 action 列表
7. call_action 内接入 CheckPermission 二次校验
8. 加缓存（Caffeine + notifyBridgeRefresh 清缓存）

### P2：管理面完善
9. action 管理页面（录入/编辑/启停）
10. 角色-action 绑定管理（复用现有 role 管理）
11. action 的 sensitivity 字段 → 接 PermissionEngine 的 HITL（高敏感操作问用户）

---

## 附录：关键代码位置索引

**im-admin 侧**：
- 现有权限表：`internal/model/model.go:114-148`（Role/RoleAction/UserRole）
- 现有 RBAC 查询：`internal/store/rolestore/role.go:254`（CheckPermission）、`:217`（ListUserPermissions）
- 现有权限 API：`internal/handler/role.go:14-27`
- 新增 action 表：`internal/model/model.go`（追加 Action struct）
- 新增 action store：`internal/store/actionstore/`（参考 agentstore 模式）

**agentscope 侧**：
- RuntimeContext.userId 链路：`OpenImChannel.java:442` → `ChannelRouter.java:110` → `HarnessGateway.java:177`
- onSystemPrompt 触发：`ReActAgent.java:544`（seedSystemMsg）→ `:563`（applySystemPromptMiddlewares）
- MiddlewareBase 接口：`agentscope-core/.../middleware/MiddlewareBase.java`
- 参考实现：`WorkspaceContextMiddleware.java:121`（onSystemPrompt 改 prompt 的范式）
- call_action 注册：`toolkit.registerTool(new CallActionTool(executor))`
