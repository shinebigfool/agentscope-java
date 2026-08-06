# call_action 工具测试提示词（动态工厂版）

> 自 P3 改造后，所有管理工具不再硬编码注册，而是录入 admin-api 的 action 表（MongoDB），
> 通过统一的 `call_action(action_name, input)` 工具调用。当前系统预置 41 个 action，
> 按功能域分为：用户管理、组织管理、角色权限、Agent 模型配置、模型注册表、秘书日程/待办、定时任务、权限管理。
>
> **架构变更提示**：表结构合并后，原 `bot_llm_config` 表已删除，模型字段并入 `agent_config`。
> 相应地，旧 action `get_bot_llm_config` / `set_bot_llm_config` / `delete_bot_llm_config` 已删除，
> 新增 `get_agent_model` / `update_agent_model`（共 3 个 → 2 个，总 action 数从 42 减为 41）。
>
> 本文档按**业务数据依赖链**排序：查现状 → 用户管理 → 组织管理 → 权限管理 → Bot 配置 → 模型池 → 秘书功能。
> 逐条复制发给 bot 对话即可跑通。
>
> - 测试用户：`8471026362`（super_admin）、`1668689333`（AI张三，member）
> - 测试组织："测试科技"（@testech）、"[DEMO]AI组"
> - 测试前提：im-admin 已启动并完成种子数据初始化（action 表 + 角色绑定自动种子）
>
> **架构说明**：
> - bot 看到的工具列表恒定（call_action + install_model + list_conversations + read_conversation）
> - 可用 action 列表由 RbacActionMiddleware 按用户权限注入到 system prompt
> - LLM 通过 `call_action("action_name", {参数JSON})` 调用具体操作
> - admin-api 内部操作（system_code=admin/permission/secretary）走 AdminApiClient（带 admin token）
> - 外部操作（system_code=crm/email 等）走独立 HTTP
>
> **注意事项**：
> 1. action_name 必须是操作列表里的确切名称，不能编造
> 2. 参数格式参考每个操作的说明和示例
> 3. 测试新场景前清会话（避免旧上下文干扰）
> 4. 模型必须支持 function calling（如 qwen-plus/qwen-turbo，不能用 deepseek-r1）

---

## 零、查现状

### 0. 查系统用户/组织/模型 【list_users / list_orgs / list_models】

用 super_admin 账号发：
```
帮我看看现在系统里有哪些用户（前10个）、有哪些组织、有哪些已注册的大模型
```
> 摸清起点。LLM 会分别调 list_users、list_orgs、list_models。

### 0.1 查自己的权限 【get_user_permissions】

```
帮我查一下我自己的权限列表，我的用户ID是 8471026362
```
> super_admin 应返回 hasWildcard=true（全部权限）。

---

## 一、用户管理

### 1. 查单个用户 【get_user】

```
帮我查一下用户 1668689333 的信息
```
> 返回 AI张三的基础信息（nickname、appMangerLevel 等）。

### 2. 查用户所在组织 【get_user_orgs】

```
帮我查一下 AI张三 在哪个组织
```
> 返回组织列表（org_id + 组织名 + 角色）。

### 3. 创建用户 【create_user】

```
帮我创建一个测试用户，手机号 13900009999，昵称 测试账号，密码 Am@123456
```
> 成功返回 {ok:true}。手机号已存在返回 409。

### 4. 列出用户（分页+搜索）【list_users】

```
帮我搜索一下昵称里包含"测试"的用户
```
> 返回匹配的用户列表。

### 5. 删除用户 【delete_user】（高危，需确认）

```
帮我删除刚才创建的测试用户
```
> LLM 应先确认 → 用户回复"确认" → 执行删除。

---

## 二、组织管理

### 6. 查组织树 【get_org_tree】

```
帮我看看系统里的组织结构树
```
> 返回嵌套树形结构。

### 7. 创建顶级组织 【create_org】

```
帮我创建一个顶级组织，名字叫"新事业部"，标签 @newdiv
```

### 8. 创建子组织 【create_org】

```
帮我在"新事业部"下面创建一个子组织，叫"研发部"
```
> LLM 需要先查到"新事业部"的 org_id，再传 parent_id。

### 9. 更新组织 【update_org】

```
把"研发部"的名字改成"技术部"
```

### 10. 移动组织 【move_org】

```
把"技术部"移动到"测试科技"下面
```

### 11. 列出组织成员 【list_org_members】

```
帮我看一下"测试科技"下面有哪些成员
```

### 12. 添加成员 【add_org_members】

```
把 AI张三 加到"新事业部"，角色是普通成员
```

### 13. 更新成员角色 【update_member_role】

```
把 AI张三 在"新事业部"里设为管理员
```

### 14. 移除成员 【remove_org_member】

```
把 AI张三 从"新事业部"移除
```

### 15. 删除组织 【delete_org】（高危）

```
帮我删除"新事业部"
```
> 注意：有子组织或成员时会失败，需先清理。

---

## 三、角色与权限管理

### 16. 列出角色 【list_roles】

```
系统里有哪些角色？
```
> 应返回 super_admin / app_admin / model_admin / permission_admin / member。

### 17. 分配角色 【assign_role】

```
给 AI张三 分配 app_admin 角色，全局生效
```

### 18. 查用户角色 【list_user_roles】

```
帮我查一下 AI张三 的角色
```

### 19. 查用户权限 【get_user_permissions】

```
帮我查一下 AI张三 有哪些可执行的操作
```

### 20. 移除角色 【remove_role】

```
移除 AI张三 的 app_admin 角色
```

---

## 四、用户白名单（路径2）

### 21. 给用户授权 【grant_user_action】

```
给 AI张三 授权 list_models 权限
```
> 写入 user_action 表。返回 {granted:true}。

### 22. 查用户白名单 【list_user_actions】

```
帮我查一下 AI张三 有哪些白名单权限
```

### 23. 验证权限生效

> 切换到 AI张三 对话：
```
帮我看看系统里有哪些大模型
```
> 应成功（白名单命中）。

### 24. 移除白名单 【revoke_user_action】

> 切换回管理员：
```
移除 AI张三 的 list_models 权限
```

### 25. 验证权限已失效

> 切换到 AI张三：
```
帮我看看系统里有哪些大模型
```
> 应被拒绝（无权限）。

---

## 五、组织级 Action（路径3）

### 26. 给组织授权 【grant_org_action】

```
给"[DEMO]AI组"授权 list_models 权限，授予所有成员
```

### 27. 查组织权限 【list_org_actions】

```
帮我查一下"[DEMO]AI组"有哪些 action 权限
```

### 28. 验证组织权限生效

> 切换到 AI张三（必须在该组织里）：
```
帮我看看系统里有哪些大模型
```
> 应成功（路径3：组织级 action 继承）。

### 29. 移除组织权限 【revoke_org_action】

```
移除"[DEMO]AI组"的 list_models 权限
```

### 30. 验证组织权限已失效

> 切换到 AI张三：
```
帮我看看系统里有哪些大模型
```
> 应被拒绝。

---

## 六、复制权限

### 31. 复制管理员权限给 AI张三 【copy_user_actions】

```
把我的权限复制给 AI张三
```
> super_admin 的全部 action 批量写入 AI张三 的白名单。返回 {copied:41}。

### 32. 验证复制生效

> 切换到 AI张三：
```
帮我创建一个组织，叫"张三测试"
```
> 应成功（从管理员复制来的 create_org 权限）。

### 33. 清理复制的数据

```
帮我移除 AI张三 的所有白名单权限
```
> 需要 LLM 先查 list_user_actions，再逐个 revoke（或管理员手动在 MongoDB 清 user_action 表）。

---

## 七、Agent 模型配置

> 表结构合并后，模型字段（provider/model/endpoint/api_key/temperature）已并入 `agent_config`，
> 通过下面的 action 操作。旧的 `get_bot_llm_config` / `set_bot_llm_config` / `delete_bot_llm_config` 已删除。

### 34. 查 Agent 模型配置 【get_agent_model】

```
帮我查一下 bot 1174440022 的模型配置
```
> 大模型管理员调用 `get_agent_model`，返回 provider/model/endpoint（api_key 脱敏）。

### 35. 更新 Agent 模型配置 【update_agent_model】

```
帮我把 bot 1174440022 的模型改成 qwen-plus，provider 用 dashscope，api_key 用 sk-test123
```
> 高危操作，会触发 HITL 确认卡片；更新只改 agent_config 的模型字段，不碰 persona_prompt。

> 注：原 `delete_bot_llm_config` 已删除——合并后不存在独立的"删除模型配置"操作，模型字段与 agent_config 同生命周期。

---

## 八、模型注册表

### 36. 列出模型 【list_models】

```
系统里有哪些已注册的大模型？
```

### 37. 查单个模型 【get_model】

```
帮我查一下 qwen2.5-0.5b 的详情
```

### 38. 创建模型 【create_model】

```
帮我注册一个新模型，model_id 叫 my-test-model，provider 用 dashscope，model_name 用 qwen-turbo，api_key 用 sk-test456
```

### 39. 更新模型 【update_model】

```
把 my-test-model 的名字改成"测试千问"
```

### 40. 删除模型 【delete_model】

```
帮我删除 my-test-model
```

---

## 九、秘书功能（日程/待办/定时任务）

> 这些 action 是 member 角色默认有的，所有用户可用。

### 41. 创建日程 【create_schedule】

```
帮我创建一个明天下午3点的日程，标题是"项目评审"
```

### 42. 列出日程 【list_schedules】

```
我有哪些日程？
```

### 43. 创建待办 【create_todo】

```
帮我建一个待办：整理评审材料
```

### 44. 列出待办 【list_todos】

```
我有哪些待办？
```

### 45. 完成待办 【complete_todo】

```
帮我完成"整理评审材料"这个待办
```
> LLM 需先查 list_todos 拿到 todo_id，再调 complete_todo。

### 46. 创建定时任务 【create_scheduled_task】

```
帮我设一个明天早上8点半的提醒，内容是"起床准备评审"
```

---

## 十、会话拉取（独立工具，不走 call_action）

### 47. 查会话列表 【list_conversations】

```
帮我看看我最近有哪些会话？有谁找过我？
```

### 48. 读会话消息 【read_conversation】

```
帮我看看张三跟我说了什么
```
> LLM 先调 list_conversations 找到张三的 conversationID，再调 read_conversation 读消息。

---

## 附录 A：边界场景

### A1. 模型安装（两轮交互，需配 Ollama）

```
帮我安装一个离线模型
```
> LLM 调 install_model → 提示用户发送 .gguf 文件 → 上传后自动安装。
> **仅配置了 Ollama 时可用**，且只有 super_admin / app_admin 有权限。

### A2. 权限不足场景

> 用 AI张三（无管理权限）尝试：
```
帮我删除一个用户
```
> AI张三 的 action 列表里没有 delete_user → LLM 应直接告知无权限（不尝试调用）。

### A3. 无效 action 名

```
帮我执行 query_user_info 操作
```
> query_user_info 不是真实 action → call_action 返回 "操作不存在" → LLM 应建议正确的 action 名。

### A4. 参数格式错误

```
帮我创建组织，名字是空字符串
```
> create_org 的 name 参数为空 → admin-api 返回参数错误 → LLM 应提示用户填写正确的名称。

---

## 附录 B：curl 直测（绕过 LLM）

> 如果想直接验证 API 不经过 LLM：

### B1. 查权限

```bash
curl "http://localhost:18081/api/check?user_id=1668689333&org_id=*&action=list_models" \
  -H "token: <admin-token>"
```

### B2. 加白名单

```bash
curl -X POST "http://localhost:18081/api/user/1668689333/action" \
  -H "token: <admin>" -H "Content-Type: application/json" \
  -d '{"action":"list_models"}'
```

### B3. 加组织 action

```bash
curl -X POST "http://localhost:18081/api/org/<orgID>/action" \
  -H "token: <admin>" -H "Content-Type: application/json" \
  -d '{"action":"list_models","granted_to":"members"}'
```

### B4. 复制权限

```bash
curl -X POST "http://localhost:18081/api/user/1668689333/actions:copy" \
  -H "token: <admin>" -H "Content-Type: application/json" \
  -d '{"source_user_id":"8471026362"}'
```

### B5. 按 org 查权限（三路径合并）

```bash
curl "http://localhost:18081/api/user/1668689333/permissions?org_id=<orgID>" \
  -H "token: <admin>"
```

### B6. 查 action 表全部

```bash
curl "http://localhost:18081/api/action/batch?enabled_only=true" \
  -H "token: <admin>"
```

---

## 附录 C：action 完整清单（41 个）

### admin 域（27 个）

| action_id | 描述 | 敏感度 |
|---|---|---|
| create_user | 创建用户 | high |
| get_user | 查询用户 | middle |
| get_user_orgs | 查用户组织 | low |
| list_users | 列出用户 | middle |
| delete_user | 删除用户 | high |
| assign_role | 分配角色 | high |
| list_roles | 列出角色 | low |
| list_user_roles | 查用户角色 | low |
| get_user_permissions | 查用户权限 | low |
| remove_role | 移除角色 | high |
| list_orgs | 列出组织 | low |
| get_org_tree | 组织树 | low |
| create_org | 创建组织 | high |
| update_org | 更新组织 | high |
| move_org | 移动组织 | high |
| delete_org | 删除组织 | high |
| list_org_members | 列出成员 | middle |
| add_org_members | 添加成员 | high |
| update_member_role | 更新成员角色 | high |
| remove_org_member | 移除成员 | high |
| get_agent_model | 查Agent模型配置 | middle |
| update_agent_model | 更新Agent模型配置 | high |
| list_models | 列出模型 | low |
| get_model | 查模型 | low |
| create_model | 创建模型 | high |
| update_model | 更新模型 | high |
| delete_model | 删除模型 | high |

### secretary 域（6 个）

| action_id | 描述 | 敏感度 |
|---|---|---|
| create_schedule | 创建日程 | low |
| list_schedules | 列出日程 | low |
| create_todo | 创建待办 | low |
| list_todos | 列出待办 | low |
| complete_todo | 完成待办 | low |
| create_scheduled_task | 创建定时任务 | middle |

### permission 域（7 个）

| action_id | 描述 | 敏感度 |
|---|---|---|
| grant_user_action | 授予用户权限 | high |
| list_user_actions | 查用户白名单 | low |
| revoke_user_action | 移除用户权限 | high |
| copy_user_actions | 复制用户权限 | high |
| grant_org_action | 授予组织权限 | high |
| list_org_actions | 查组织权限 | low |
| revoke_org_action | 移除组织权限 | high |

### 特殊（1 个，独立工具不走 call_action）

| action_id | 描述 | 敏感度 |
|---|---|---|
| install_model | 离线模型安装 | high |
