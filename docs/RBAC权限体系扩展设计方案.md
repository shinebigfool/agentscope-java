# RBAC 权限体系扩展设计方案

> 基于现有 open-im-admin 的 RBAC 三件套（Role/RoleAction/UserRole）扩展，支持企业级权限管理。
> 配套文档：`Agent接入外部系统-动态工厂方案设计.md`（action 表 + call_action 已落地）。
>
> **最后更新**：2026-07-31

---

## 一、现状与局限

### 1.1 现有 RBAC 三件套（保持不动）

```
Role（角色定义）── RoleAction（角色↔action）── UserRole（用户↔org↔角色）
```

- 授权路径：只有"用户→角色→action"一条
- 鉴权方法：`CheckPermission(userID, orgID, action)`，精确匹配 + `"*"` 通配
- action 无作用域（全局字符串，org_id 只过滤角色不过滤 action）

### 1.2 四个局限（本次扩展要解决的）

| 局限 | 影响 | 本次是否解决 |
|---|---|---|
| 无用户白名单 | 无法给单个用户开 action（特权用户） | ✅ 新建 user_action |
| 无部门级 action | 无法"某组织所有成员可执行某 action" | ✅ 新建 org_action |
| ListUserPermissions 忽略 org | 返回跨组织并集，无法按当前组织过滤 | ✅ 加 org 维度 |
| 硬编码工具无权限控制 | 32+ 工具靠 system prompt 软隔离 | ✅ 混合纳管 |

### 1.3 不做的（本次排除）

- ❌ deny（拒绝优先）：只支持 allow，简化决策逻辑
- ❌ 角色继承：角色保持扁平
- ❌ 临时授权/委托/操作审计：留后续

---

## 二、扩展后的权限模型

### 2.1 三条授权路径

```
路径1（现有）：用户 → 角色 → action        （RoleAction + UserRole）
路径2（新增）：用户 → action（白名单）      （UserAction）
路径3（新增）：用户 ∈ 组织 → action          （OrgAction，配合组织树继承）

决策逻辑（只要 allow，任一路径命中即放行）：
  allowed = 路径1命中 OR 路径2命中 OR 路径3命中
```

### 2.2 新增表：UserAction（用户白名单）

```go
// UserAction 用户直接绑定 action（白名单）。
// 用于特权用户：不通过角色，直接给某用户开 action。
// 复制权限也通过这张表实现（批量 insert + source 溯源）。
type UserAction struct {
    UserID     string    `bson:"user_id"     json:"user_id"`
    OrgID      string    `bson:"org_id"      json:"org_id"`      // "*"=全局，否则限定组织
    Action     string    `bson:"action"      json:"action"`      // action_id 或 "*"（通配）
    Source     string    `bson:"source"      json:"source"`      // "manual" / "copied_from:userID" / "copied_from:roleID"
    CreateTime time.Time `bson:"create_time" json:"create_time"`
}
const UserActionTableName = "user_action"
```

**索引**：`(user_id, org_id, action)` 复合唯一（防重复授权）。

**使用场景**：
- 特权用户：给张三直接开 `query_order`，不用建角色
- 复制权限：把李四的所有 action 批量 insert 给王五（`source=copied_from:lisi`）
- 全局通配：给某用户 `action="*"`（等同超级管理员，但独立于角色体系）

### 2.3 新增表：OrgAction（部门/组织级 action）

```go
// OrgAction 组织级 action 绑定。
// 用于部门专属：某组织（含子部门）的所有成员自动获得指定 action。
// 配合 organization.path 做祖先链继承（子部门自动继承上级的 org_action）。
type OrgAction struct {
    OrgID      string    `bson:"org_id"      json:"org_id"`      // 组织 ID
    Action     string    `bson:"action"      json:"action"`      // action_id
    GrantedTo  string    `bson:"granted_to"  json:"granted_to"`  // "members"=所有成员 / "admins"=组织管理员
    CreateTime time.Time `bson:"create_time" json:"create_time"`
}
const OrgActionTableName = "org_action"
```

**索引**：`(org_id, action)` 复合唯一。

**继承机制**：复用 `orgstore.ResolveDefaultModelID`（`org.go:491-529`）的祖先链遍历——查某组织有没有某 action 时，沿 path 向上查所有祖先的 org_action，任一命中即生效。

**使用场景**：
- 部门专属："销售部"的所有成员自动获得 `query_crm_report`
- 组织管理员：org_action 的 `granted_to="admins"` 表示只有该组织的管理员（UserOrg.Role=1）能用

### 2.4 CheckPermission 改造（多源收集）

保持方法签名不变（向后兼容），内部改为三源收集：

```go
func (s *Store) CheckPermission(ctx, userID, orgID, action) (bool, error) {
    // 路径1（现有）：用户→角色→action
    if allowed, _ := s.checkRoleAction(ctx, userID, orgID, action); allowed {
        return true, nil
    }
    // 路径2（新增）：用户→action 白名单
    if allowed, _ := s.checkUserAction(ctx, userID, orgID, action); allowed {
        return true, nil
    }
    // 路径3（新增）：用户∈组织→action（含祖先链继承）
    if allowed, _ := s.checkOrgAction(ctx, userID, orgID, action); allowed {
        return true, nil
    }
    return false, nil
}
```

**关键**：只要 allow（不做 deny），任一路径命中即返回 true，无需合并/优先级处理。

### 2.5 ListUserPermissions 改造（加 org 维度）

新增一个带 org 维度的方法（保留旧的不带 org 版本兼容）：

```go
// ListUserPermissionsByOrg 返回用户在指定组织下的所有可用 action（三路径合并）。
func (s *Store) ListUserPermissionsByOrg(ctx, userID, orgID) ([]string, error) {
    actionSet := map[string]struct{}{}
    
    // 路径1：角色 action（现有逻辑，带 org 过滤）
    for _, a := range s.collectRoleActions(ctx, userID, orgID) {
        actionSet[a] = struct{}{}
    }
    // 路径2：用户白名单
    for _, a := range s.collectUserActions(ctx, userID, orgID) {
        actionSet[a] = struct{}{}
    }
    // 路径3：组织级 action（含祖先链）
    for _, a := range s.collectOrgActions(ctx, userID, orgID) {
        actionSet[a] = struct{}{}
    }
    
    // 查 action 元数据表，只返回 enabled 的
    result := make([]string, 0, len(actionSet))
    for a := range actionSet {
        if a == "*" { continue }  // 通配符不返回
        result = append(result, a)
    }
    return result, nil
}
```

**bridge 侧适配**：`ActionService.listAllowedActions` 改为调用 `ListUserPermissionsByOrg`（传当前组织 ID），而不是旧的 `ListUserPermissions`。这样注入 prompt 的 action 列表是按当前组织过滤的。

---

## 三、硬编码工具纳管（混合方案）

### 3.1 策略：高频独立 + 长尾收编

| 类别 | 策略 | 工具数 | 理由 |
|---|---|---|---|
| **日程/待办/会话拉取** | 保留独立工具 | 7 | 秘书高频用，LLM 直接调体验好，参数简单 |
| **用户/组织/模型管理** | 收编进 call_action | 19+8 | 管理类低频，收编后上下文工具数大减 |
| **call_action** | 已有 | 1 | 统一入口 |

### 3.2 保留独立的工具（加权限校验）

以下工具保持独立注册（LLM 直接 function calling），但每个工具的执行入口加 checkPermission：

| 工具名 | action_id（纳管用） | sensitivity |
|---|---|---|
| `create_schedule` | `secretary.schedule.create` | low |
| `list_schedules` | `secretary.schedule.list` | low（只读） |
| `create_todo` | `secretary.todo.create` | low |
| `list_todos` | `secretary.todo.list` | low（只读） |
| `complete_todo` | `secretary.todo.complete` | low |
| `create_scheduled_task` | `secretary.task.create` | middle |
| `list_conversations` | `secretary.conversation.list` | low（只读） |
| `read_conversation` | `secretary.conversation.read` | middle（涉及隐私） |

**权限校验加法**：在每个工具的 callAsync（或 @Tool 方法）入口加：
```java
// 以 ConversationPullTool 为例
public Mono<ToolResultBlock> callAsync(ToolCallParam param) {
    String userId = param.getRuntimeContext().getUserId();
    if (!adminClient.checkPermission(userId, "*", "secretary.conversation.read")) {
        return Mono.just(ToolResultBlock.error("无权限"));
    }
    // ... 原有逻辑
}
```

### 3.3 收编进 call_action 的工具

以下工具不再独立注册，改为 action 表记录，LLM 通过 call_action 调用：

| 原工具名 | 新 action_id | system_code | sensitivity |
|---|---|---|---|
| `create_user` | `admin.user.create` | admin | high |
| `get_user` | `admin.user.read` | admin | middle |
| `list_users` | `admin.user.list` | admin | middle |
| `delete_user` | `admin.user.delete` | admin | high |
| `assign_role` | `admin.role.assign` | admin | high |
| `list_roles` | `admin.role.list` | admin | low |
| ... | ... | admin | ... |
| `set_bot_llm_config` | `admin.llm.set_config` | admin | high |
| `create_model` | `admin.model.create` | admin | high |
| ... | ... | ... | ... |

**收编后的效果**：
- 上下文工具数从 32 个降到 ~8 个（7 个独立 + 1 个 call_action）
- 管理类工具的 schema 不在上下文里，靠 RbacActionMiddleware 注入 prompt
- 统一走 call_action 的 RBAC 校验（双层权限）

### 3.4 种子数据初始化

系统启动时（admin-api 的 `SeedBuiltinRoles` 附近），把硬编码工具的 action 记录 seed 进 action 表：

```go
// 新增：种子内置 action（幂等，SetOnInsert）
var builtinActions = []model.Action{
    {ActionID: "admin.user.create", Name: "创建用户", SystemCode: "admin", Sensitivity: "high", ...},
    {ActionID: "admin.user.read", Name: "查询用户", SystemCode: "admin", Sensitivity: "middle", ...},
    {ActionID: "secretary.schedule.create", Name: "创建日程", SystemCode: "secretary", Sensitivity: "low", ...},
    // ... 完整清单见 3.2/3.3 的表格
}

func SeedBuiltinActions(ctx, c) {
    for _, a := range builtinActions {
        a.IsSystem = true
        c.Action.InsertOne(ctx, bson.M{"$setOnInsert": a}, options.SetUpsert(true))
    }
}
```

同时把内置角色（super_admin/org_admin/member）的 action 绑定更新为新的分层命名：
```go
// super_admin: ["*"]
// org_admin: ["admin.user.*", "admin.org.*", "admin.llm.*", "admin.model.*"]  // 管理类
// member: ["secretary.schedule.*", "secretary.todo.*", "secretary.conversation.list"]  // 秘书基础
```

### 3.5 纳管后的工具列表变化

```
纳管前（当前）：
  toolkit 有 32 个工具 + call_action = 33 个
  每次请求 33 个 schema 塞上下文

纳管后（混合方案）：
  toolkit 有 7 个独立工具 + call_action = 8 个
  管理/模型/LLM 工具走 call_action（prompt 注入）
  每次请求 8 个 schema + prompt 里的 action 列表
```

---

## 四、完整的鉴权流程（扩展后）

```
LLM 调用某 action（不管是独立工具还是 call_action）
    ↓
权限校验（三层路径，只要 allow）
    ├─ 路径1：用户→角色→action    CheckPermission 现有逻辑
    ├─ 路径2：用户→白名单→action  查 user_action 表
    └─ 路径3：用户∈组织→action    查 org_action（含祖先链继承）
    ↓
任一命中 → 放行执行
全部未命中 → 拒绝
```

### 各种场景的鉴权示例

```
场景1：张三是"销售"角色（有 query_order）
  → 路径1命中 → 放行

场景2：李四不是任何角色，但管理员给他开了白名单 query_order
  → 路径2命中 → 放行

场景3：王五在"市场部"，市场部的 org_action 有 export_report
  → 路径3命中（组织继承）→ 放行

场景4：赵六复制了张三的权限（batch insert user_action）
  → 路径2命中 → 放行

场景5：新员工小明，没角色没白名单不在任何 org_action 部门
  → 三路径全未命中 → 拒绝
```

---

## 五、数据库改动清单

### 5.1 新建表（2 张）

| 表 | 用途 | 索引 |
|---|---|---|
| `user_action` | 用户白名单 | `(user_id, org_id, action)` 复合唯一 |
| `org_action` | 部门级 action | `(org_id, action)` 复合唯一 |

### 5.2 现有表改动（最小化）

| 表 | 改动 |
|---|---|
| Role/RoleAction/UserRole | **不动** |
| Action | **不动**（已有 sensitivity/system_code 够用） |
| Collections（mongo.go） | 加 UserAction/OrgAction 两个 Collection 字段 |
| EnsureIndexes | 加两张新表的索引 |

### 5.3 种子数据

| 数据 | 时机 |
|---|---|
| 内置 action（admin.*/secretary.*） | 启动时 SeedBuiltinActions（幂等） |
| 内置角色 action 绑定更新 | 启动时更新 super_admin/org_admin/member 的 actions |

---

## 六、API 改动清单（im-admin 侧）

### 6.1 新增 API

| 方法 | 路径 | 说明 |
|---|---|---|
| POST | `/api/user/:uid/action` | 给用户授权 action（白名单） |
| GET | `/api/user/:uid/actions` | 查用户白名单 |
| DELETE | `/api/user/:uid/action` | 移除用户白名单 |
| POST | `/api/user/:uid/actions:copy` | 复制权限（从源用户/角色批量） |
| POST | `/api/org/:id/action` | 给组织授权 action |
| GET | `/api/org/:id/actions` | 查组织 action |
| DELETE | `/api/org/:id/action` | 移除组织 action |

### 6.2 改造现有 API

| API | 改动 |
|---|---|
| `GET /api/check` | CheckPermission 内部改三源（签名不变） |
| `GET /api/user/:uid/permissions` | 新增可选 `?org_id=` 参数，有则走 ListUserPermissionsByOrg |
| `GET /api/action/batch` | 不变（bridge 侧 ActionService 改为传 org_id 查权限） |

### 6.3 复制权限 API 详细设计

```
POST /api/user/:target_uid/actions:copy
Body: {"source_user_id": "lisi"}  或  {"source_role_id": "sales"}

逻辑：
  ① 查源（用户/角色）的所有 action
  ② 批量 insert 到 target_uid 的 user_action（source=copied_from:xxx）
  ③ 幂等：已存在的跳过
```

---

## 七、bridge 侧改动（agentscope）

### 7.1 ActionService 改造

```java
// 当前（不带 org）：
public List<ActionMeta> listAllowedActions(String userId) {
    List<String> actionIds = adminClient.listUserPermissions(userId);
    ...
}

// 改造后（带 org）：
public List<ActionMeta> listAllowedActions(String userId, String orgId) {
    List<String> actionIds = adminClient.listUserPermissionsByOrg(userId, orgId);
    ...
}
```

**orgId 从哪来**：RuntimeContext 里目前只有 userId（askUserId），需要扩展 channel 层把当前组织 ID 也传进来。或者在 middleware 里从 user_org 表查用户当前组织。

### 7.2 独立工具加权限校验

给保留独立的 7 个工具（日程/待办/会话拉取）的执行入口加 checkPermission。改动模式：
```java
// 每个工具的 callAsync 或 @Tool 方法开头加：
if (!adminClient.checkPermission(userId, "*", "secretary.schedule.create")) {
    return "无权限";
}
```

### 7.3 RbacActionMiddleware 增强

prompt 注入的 action 列表改为按 org 过滤（通过 ListUserPermissionsByOrg），同时注入的不只是外部 action，也包括收编进 call_action 的管理类 action。

---

## 八、分阶段实施计划

### P1：用户白名单（最小可用扩展）
1. 新建 `user_action` 表 + store + handler API
2. CheckPermission 改造（加路径2）
3. ListUserPermissionsByOrg 新方法
4. 复制权限 API
5. bridge ActionService 改为带 org 查询

### P2：部门级 action
6. 新建 `org_action` 表 + store + handler API
7. CheckPermission 加路径3（含祖先链继承）
8. 组织 action 管理 API

### P3：硬编码工具纳管
9. action 表种子数据（32 个硬编码工具的 action 记录）
10. 长尾工具（19+8 个）从独立注册改为 action 表记录
11. 高频工具（7 个）加 checkPermission 校验
12. 内置角色 action 绑定更新

### P4：种子数据同步
13. SeedBuiltinActions 实现（幂等种子）
14. 种子数据与代码硬编码工具的同步校验

---

## 附录：action_id 完整命名清单（纳管用）

### 保留独立 + 加权限校验（7 个）

| action_id | 原工具名 | sensitivity |
|---|---|---|
| secretary.schedule.create | create_schedule | low |
| secretary.schedule.list | list_schedules | low（只读） |
| secretary.todo.create | create_todo | low |
| secretary.todo.list | list_todos | low（只读） |
| secretary.todo.complete | complete_todo | low |
| secretary.task.create | create_scheduled_task | middle |
| secretary.conversation.list | list_conversations | low（只读） |
| secretary.conversation.read | read_conversation | middle（隐私） |

### 收编进 call_action（27 个）

| action_id | 原工具名 | system_code | sensitivity |
|---|---|---|---|
| admin.user.create | create_user | admin | high |
| admin.user.read | get_user | admin | middle |
| admin.user.list | list_users | admin | middle |
| admin.user.delete | delete_user | admin | high |
| admin.role.assign | assign_role | admin | high |
| admin.role.list | list_roles | admin | low |
| admin.role.list_user_roles | list_user_roles | admin | low |
| admin.role.list_permissions | get_user_permissions | admin | low |
| admin.role.remove | remove_role | admin | high |
| admin.org.list | list_orgs | admin | low |
| admin.org.tree | get_org_tree | admin | low |
| admin.org.create | create_org | admin | high |
| admin.org.update | update_org | admin | high |
| admin.org.move | move_org | admin | high |
| admin.org.delete | delete_org | admin | high |
| admin.org.list_members | list_org_members | admin | middle |
| admin.org.add_members | add_org_members | admin | high |
| admin.org.update_member_role | update_member_role | admin | high |
| admin.org.remove_member | remove_org_member | admin | high |
| admin.llm.get_config | get_bot_llm_config | admin | middle |
| admin.llm.set_config | set_bot_llm_config | admin | high |
| admin.llm.delete_config | delete_bot_llm_config | admin | high |
| admin.model.list | list_models | admin | low |
| admin.model.get | get_model | admin | low |
| admin.model.create | create_model | admin | high |
| admin.model.update | update_model | admin | high |
| admin.model.delete | delete_model | admin | high |
| admin.model.install | install_model | admin | high |
