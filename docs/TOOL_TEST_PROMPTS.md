# function calling 工具测试提示词

> 覆盖 bridge 当前全部 **19 个 admin tool**,按"**先查 → 改 → 再查验证**"的节奏设计。
> 每条标注触发的 tool 名(`【】`内)。逐条复制发给 bot 对话即可。
>
> - 测试用户:`1821688310`(已分配 super_admin)、`tool_tester`(测试中创建)
> - 测试组织:"测试科技"(@testech)
>
> **架构说明**:bot = 普通用户(level=0) + 有 `bot_llm_config` 记录。
> 给 bot 配了 LLM 配置,它就能自动回复;删了配置就变回普通用户。

---

## 一、用户管理(create_user / get_user / list_users / delete_user)

### 1. 先查现有用户 【list_users】
```
帮我看看现在系统里有哪些用户,列出前 10 个
```

### 2. 创建一个测试用户(不传 ID,自动生成)【create_user】
```
帮我创建一个用户,昵称"工具测试员",邮箱 tool@test.com
```
> userID 不传时系统自动生成。返回里会带生成的 userID。

### 3. 查刚创建的用户 【get_user】
```
查一下刚才创建的那个用户的信息
```

### 4. 用搜索验证(模糊匹配)【list_users】
```
搜一下昵称里带"工具"的用户
```

### 5.(清理时)删除用户 【delete_user】
```
删掉 tool_tester 这个用户
```

---

## 二、权限管理(list_roles / get_user_permissions / assign_role / remove_role)

### 6. 先查角色列表 【list_roles】
```
系统里都有哪些角色?各自有什么权限?
```

### 7. 查测试用户当前的权限(应该还没有)【get_user_permissions】
```
查一下 tool_tester 这个用户现在有什么权限和角色
```

### 8. 分配角色 【assign_role】
```
给 tool_tester 分配普通成员(member)角色
```

### 9. 再查权限(验证分配生效)【get_user_permissions】
```
再查一下 tool_tester 现在有什么权限
```

### 10. 改成组织管理员 【assign_role】
```
把 tool_tester 的角色改成组织管理员
```

### 11. 再查验证 【get_user_permissions】
```
确认一下 tool_tester 现在的角色和权限
```

### 12.(清理时)移除角色 【remove_role】
```
移除 tool_tester 的组织管理员角色
```

---

## 三、组织管理(create_org / list_orgs / update_org / delete_org)

### 13. 先查现有组织 【list_orgs】
```
现在有哪些组织?
```

### 14. 创建测试组织 【create_org】
```
创建一个组织,名字叫"测试科技",展示标记 @testech
```

### 15. 再查组织列表(验证新增)【list_orgs】
```
再看看现在有哪些组织
```

### 16. 修改组织信息 【update_org】
```
把"测试科技"的展示标记改成 @testech2
```

### 17. 再查验证改名 【list_orgs】
```
查一下测试科技现在的展示标记是什么
```

### 18.(清理时)删除组织 【delete_org】
```
删掉名字叫"测试科技"的组织
```

---

## 四、组织成员管理(add_org_members / list_org_members / update_member_role / remove_org_member)

> 用"测试科技"做测试。bot 也是普通用户,加组织走同一个接口。

### 19. 先查组织成员(应该为空)【list_org_members】
```
查一下测试科技组织里有哪些成员
```

### 20. 添加成员 【add_org_members】
```
把 tool_tester 和 1821688310 加入测试科技组织
```

### 21. 再查成员列表(验证加入)【list_org_members】
```
再查一下测试科技现在有哪些成员
```

### 22. 改成员角色(提升为管理员)【update_member_role】
```
把测试科技里的 tool_tester 提升为管理员
```

### 23. 再查验证角色变化 【list_org_members】
```
再查测试科技的成员,看 tool_tester 的角色是不是管理员
```

### 24.(清理时)移除成员 【remove_org_member】
```
把 tool_tester 从测试科技组织移除
```

---

## 五、LLM 配置管理(get_bot_llm_config / set_bot_llm_config / delete_bot_llm_config)

> 每个 bot 一套配置。配了就能自动回复,删了就变回普通用户。

### 25. 先查 bot 配置(可能还没有)【get_bot_llm_config】
```
查一下 bot_001 这个机器人的 LLM 配置
```

### 26. 设置 bot 配置 【set_bot_llm_config】
```
给 bot_001 设置配置:用通义千问 qwen3.7-plus,endpoint 是 https://dashscope.aliyuncs.com/compatible-mode/v1,apiKey 用 sk-ws-H.EMIDEHH.7ljk.MEUCIQDRbvGROAbn1AV6PFVTVtY3ckVVk7RvWorG6VzjgdWRbAIgNysSz9J6Tn0DVS-wok2G3U6GVlTUQ7XlWRfJOwBj7sk,温度 0.7
```

### 27. 再查配置(验证写入,apiKey 应脱敏)【get_bot_llm_config】
```
再查一下 bot_001 的 LLM 配置
```

### 28. 删除 bot 配置 【delete_bot_llm_config】
```
删掉 bot_001 的 LLM 配置
```

### 29. 再查配置(应显示未配置)【get_bot_llm_config】
```
再查一下 bot_001 的 LLM 配置
```

---

## 一键清理(测完回滚)

测完想一次清干净,直接发这段:
```
帮我清理测试数据:移除 tool_tester 在测试科技的角色和成员关系,删掉测试科技组织,移除 tool_tester 的角色,删掉 tool_tester 用户
```

---

## 预期结果速查

| 步骤 | 关键验证点 |
|------|-----------|
| 2 | 不传 userID 也能创建,返回里带自动生成的 userID |
| 3 | 用生成的 userID 能查到 → create 双写生效 |
| 7 | tool_tester 权限为空(还没分配) |
| 9 | 有 member 角色,无管理权限 |
| 11 | 变成 org_admin,有 bot.create 等权限 |
| 15 | 组织列表里出现"测试科技" |
| 17 | 展示标记从 @testech 变成 @testech2 |
| 21 | 成员列表出现 tool_tester 和 1821688310 |
| 23 | tool_tester 的 role 从 0 变成 1(管理员) |
| 27 | bot_001 配置存在,apiKey 显示 `sk-b****a111`(脱敏) |
| 29 | 删除后查询显示 configured=false |

---

## tool 覆盖清单(19 个,全量对照)

| 模块 | tool | 测试步骤 |
|------|------|---------|
| 用户 | create_user | 2 |
| 用户 | get_user | 3 |
| 用户 | list_users | 1, 4 |
| 用户 | delete_user | 5 |
| 权限 | list_roles | 6 |
| 权限 | get_user_permissions | 7, 9, 11 |
| 权限 | assign_role | 8, 10 |
| 权限 | remove_role | 12 |
| 组织 | list_orgs | 13, 15, 17 |
| 组织 | create_org | 14 |
| 组织 | update_org | 16 |
| 组织 | delete_org | 18 |
| 成员 | list_org_members | 19, 21, 23 |
| 成员 | add_org_members | 20 |
| 成员 | update_member_role | 22 |
| 成员 | remove_org_member | 24 |
| LLM | get_bot_llm_config | 25, 27, 29 |
| LLM | set_bot_llm_config | 26 |
| LLM | delete_bot_llm_config | 28 |
