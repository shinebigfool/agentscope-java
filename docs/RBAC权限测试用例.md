# RBAC 权限体系测试用例（业务流程版）

> 测试目标：验证三路径权限体系（角色 + 用户白名单 + 部门级 action）的完整链路。
>
> 测试用户：`AI张三`（普通成员，初始无管理权限），与各预置管理员对话触发 action。
>
> 测试思路：
> 1. **基线**：AI张三无权限 → 调管理 action 被拒
> 2. **用户白名单**：给 AI张三 开白名单 → 能调 → 移除 → 又被拒
> 3. **部门级 action**：给 AI张三 所在组织开 action → 能调 → 移除 → 又被拒
> 4. **复制权限**：复制管理员的权限给 AI张三 → 能调
>
> 操作方式：用管理员（如"大模型管理员"）跟 bot 对话，通过 call_action 调权限管理 action 来增减 AI张三 的权限。
>
> **前提**：系统已初始化（setup/init），action 种子数据已自动注入（im-admin 启动时自动）。

---

## 零、准备：确认现状

### 0. 确认 AI张三 当前没有管理权限 【call_action: get_user_permissions】

> 用任意管理员 bot 对话：

```
帮我查一下 AI张三 的用户权限，他的用户ID是多少？
```
> 如果不知道 AI张三 的 userID，先问：
```
帮我查一下系统里的用户列表，找到 AI张三 的 userID
```
> 预期：AI张三 的权限列表为空（或只有秘书基础 action：create_schedule / list_schedules 等 member 默认权限）。
>
> **记下 AI张三 的 userID，后面所有测试都用到它。**

---

## 一、基线测试：AI张三 无权限调管理 action

### 1. AI张三 尝试创建组织（应被拒）【call_action: create_org】

> 切换到 AI张三 跟 bot 对话：

```
帮我创建一个叫"测试部门"的组织
```
> 预期：bot 调 call_action("create_org", ...) → RBAC 校验失败 → 回复"无权限调用此操作：create_org"
> （因为 AI张三 没有 create_org 权限，member 角色不含管理类 action）

### 2. AI张三 尝试列出模型（应被拒）【call_action: list_models】

```
帮我看看系统里有哪些大模型
```
> 预期：同样被拒（list_models 不在 member 的 action 列表里）

---

## 二、用户白名单测试（路径2）

### 3. 管理员给 AI张三 开白名单 【call_action: grant_user_action】

> 切换到管理员 bot（如"大模型管理员"或"账号管理员"）对话：

```
给 AI张三 授权 list_models 权限，他的 userID 是 <AI张三的userID>，组织用全局 *
```
> 预期：bot 调 call_action("grant_user_action", {user_id:"<张三ID>", action:"list_models", org_id:"*"}) → 成功

### 4. AI张三 再试列出模型（应成功）【call_action: list_models】

> 切换回 AI张三 跟 bot 对话：

```
帮我看看系统里有哪些大模型
```
> 预期：这次 RBAC 校验通过（路径2白名单命中）→ 返回模型列表

### 5. 管理员移除 AI张三 的白名单 【call_action: revoke_user_action】

> 切换到管理员 bot：

```
移除 AI张三 的 list_models 权限
```
> 预期：bot 调 call_action("revoke_user_action", {user_id:"<张三ID>", action:"list_models"}) → 成功

### 6. AI张三 再试列出模型（应又被拒）【call_action: list_models】

> 切换回 AI张三：

```
帮我看看系统里有哪些大模型
```
> 预期：白名单已移除 → RBAC 校验失败 → 回复"无权限"

---

## 三、部门级 action 测试（路径3）

### 7. 确认 AI张三 所在的组织

> 用管理员 bot：

```
帮我查一下 AI张三 在哪个组织，我需要他的组织ID
```
> 预期：返回 AI张三 所在的组织信息（org_id）。
>
> **记下 org_id，后面步骤用到。**

### 8. 管理员给该组织开 list_models 【call_action: grant_org_action】

> 管理员 bot：

```
给组织 <org_id> 授权 list_models 权限，授予范围 members
```
> 预期：bot 调 call_action("grant_org_action", {org_id:"<orgID>", action:"list_models", granted_to:"members"}) → 成功

### 9. AI张三 再试列出模型（应成功）【call_action: list_models】

> 切换回 AI张三：

```
帮我看看系统里有哪些大模型
```
> 预期：路径3命中（组织级 action 继承）→ 返回模型列表

### 10. 管理员移除组织 action 【call_action: revoke_org_action】

> 管理员 bot：

```
移除组织 <org_id> 的 list_models 权限
```
> 预期：移除成功

### 11. AI张三 再试（应又被拒）【call_action: list_models】

```
帮我看看系统里有哪些大模型
```
> 预期：组织 action 已移除 → 又无权限

---

## 四、复制权限测试

### 12. 查管理员的权限（作为复制源）【call_action: get_user_permissions】

> 管理员 bot：

```
帮我查一下我自己的权限列表
```
> 预期：管理员有较多 action（管理类 + 权限管理类）。

### 13. 把管理员权限复制给 AI张三 【call_action: copy_user_actions】

> 管理员 bot：

```
把我的权限复制给 AI张三
```
> 预期：bot 调 call_action("copy_user_actions", {source_user_id:"<管理员ID>"}) → 批量写入 AI张三 的白名单 → 返回复制的 action 数量

### 14. AI张三 尝试创建组织（应成功）【call_action: create_org】

> 切换回 AI张三：

```
帮我创建一个叫"测试部门"的组织
```
> 预期：AI张三 现在有 create_org 权限（从管理员复制来的）→ 创建成功

### 15. 查 AI张三 的白名单确认 【call_action: list_user_actions】

> 管理员 bot：

```
帮我查一下 AI张三 现在有哪些白名单权限
```
> 预期：看到从管理员复制来的一批 action，source 字段为 "copied_from:<管理员ID>"

---

## 五、多路径叠加测试

### 16. 同时开白名单 + 组织 action（都应有效）

> 管理员 bot：
```
给 AI张三 开白名单 create_org，同时给他的组织也开 create_org
```

> AI张三：
```
帮我创建一个叫"叠加测试"的组织
```
> 预期：两条路径都命中，创建成功

### 17. 移除白名单但保留组织 action（组织继承仍有效）

> 管理员 bot：
```
移除 AI张三 的 create_org 白名单，但不要动组织的
```

> AI张三：
```
帮我创建一个叫"继承测试"的组织
```
> 预期：白名单已移除，但路径3（组织继承）仍命中 → 创建成功

---

## 六、秘书基础功能测试（member 默认权限）

### 18. AI张三 使用日程功能（member 角色自带）【call_action: create_schedule】

> AI张三：
```
帮我创建一个明天下午3点的日程，标题是"项目评审"
```
> 预期：create_schedule 在 member 角色的 action 列表里 → 成功

### 19. AI张三 使用待办功能 【call_action: create_todo】

```
帮我建一个待办：整理评审材料
```
> 预期：create_todo 在 member → 成功

### 20. AI张三 尝试用管理功能（应被拒）【call_action: delete_user】

```
帮我删除一个用户
```
> 预期：delete_user 不在 member → 无权限

---

## 附录：API 级直接测试（不通过 LLM）

> 如果想绕过 LLM 直接测 RBAC 鉴权，用 curl：

### A. 直接调 CheckPermission

```bash
# 查 AI张三 有没有 list_models 权限
curl "http://localhost:18081/api/check?user_id=<张三ID>&org_id=*&action=list_models" \
  -H "token: <admin-token>"
# 预期：{"errCode":0,"data":{"allowed":false}}
```

### B. 加白名单

```bash
curl -X POST "http://localhost:18081/api/user/<张三ID>/action" \
  -H "token: <admin-token>" -H "Content-Type: application/json" \
  -d '{"action":"list_models","org_id":"*"}'
# 再查 → allowed: true
```

### C. 加组织 action

```bash
curl -X POST "http://localhost:18081/api/org/<orgID>/action" \
  -H "token: <admin-token>" -H "Content-Type: application/json" \
  -d '{"action":"list_models","granted_to":"members"}'
```

### D. 按组织查权限

```bash
curl "http://localhost:18081/api/user/<张三ID>/permissions?org_id=<orgID>" \
  -H "token: <admin-token>"
# 预期：返回三路径合并后的 action 列表
```
