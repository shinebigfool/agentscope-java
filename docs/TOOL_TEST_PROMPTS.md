# function calling 工具测试提示词（业务流程版）

> 覆盖当前全部 **28 个 admin tool**,并按**业务数据依赖链**排序:
> 模型 → 组织(配默认模型) → 用户入组织(就近继承默认模型) → 权限 → 成员 → Bot 配置 → 模型池 CRUD。
> 主线是一条连贯的业务故事,逐条复制发给 bot 对话即可跑通;
> 边界场景(移动/循环/带子删除、模糊搜索等)拆到文末**附录**。
>
> 每条标注触发的 tool 名(`【】`内),节奏统一为"**先查 → 改 → 再查验证**"。
>
> - 测试用户:`1821688310`(已分配 super_admin)、`tool_tester`(测试中创建)
> - 测试组织:"测试科技"(@testech)
>
> **架构说明**:bot = 普通用户(level=0) + 有 `bot_llm_config` 记录。
> 给 bot 配了 LLM 配置,它就能自动回复;删了配置就变回普通用户。
>
> **组织层级说明**:组织支持多级层级(如 测试科技 → 科技部 → AI 组)。
> 创建子组织时传 `parent_id`、调整归属用 `move_org`、查层级用 `get_org_tree`。
> 默认模型就近继承:成员加入某组织时,沿祖先链向上找第一个配了 `default_model_id` 的组织。
>
> **环境前置**:`install_model`(离线模型安装)是两轮交互工具,且**仅在配置了 Ollama 的环境才会挂载**
> (参见 `agentscope-builder/.../BuilderConfig.java`)。未配置 Ollama 时该 tool 不存在,
> 请跳过主线「一」并用**附录 C** 的 `create_model(source=offline)` fallback 走通依赖链。

---

## 零、准备:查现状

### 0. 查现有用户 / 组织 / 模型 【list_users / list_orgs / list_models】
```
帮我看看现在系统里有哪些用户(前 10 个)、有哪些组织、有哪些已注册的大模型
```
> 一次摸清起点。记下"测试科技"是否已存在、registry 里已有哪些 model_id。

---

## 一、安装离线模型(两轮交互,需 Ollama)【install_model / list_models / get_model】

> 离线模型安装是**两轮交互**:
> 第 1 轮调 `install_model` → 后端在 Redis 打 pending 标记,bot 回复"请发送 .gguf 文件";
> 第 2 轮你上传 `.gguf` → 后端从 MinIO 下载 → Ollama 加载 → 写入 model_registry(`source=offline`)。
> 装完后它和线上模型一样进 registry,组织才能引用为 `default_model_id`。

### 1. 先查 registry 现状 【list_models】
```
系统里现在有哪些已注册的大模型?
```

### 2. 触发离线模型安装 【install_model】
```
帮我安装一个离线模型,模型名用 my-local-qwen
```
> bot 应调 `install_model` 并回复让你发送一个 `.gguf` 文件。**这是多轮交互的第一轮**。

### 3. 上传 .gguf 文件并等待安装完成
> 在对话里发送一个真实的 `.gguf` 文件(如 `qwen2.5-0.5b-instruct-q4_k_m.gguf`)。
> 后端会:MinIO 下载 → Ollama `create` 加载 → `POST /api/model` 注册(`source=offline`)。
> 等待 bot 回复"安装完成"。

### 4. 验证模型已进入 registry 【list_models / get_model】
```
再查一下系统里有哪些模型,并且查一下 my-local-qwen 的详情
```
> 应看到 `my-local-qwen`,`source=offline`。**这一步是后续组织配默认模型的前提。**

---

## 二、创建组织 + 配置默认模型 【create_org / update_org / get_org_tree / list_orgs】

> 故意分两步:先建组织(**不**配默认模型),再用 `update_org` 补配。
> 这样能同时覆盖 `create_org` 与 `update_org` 两条 `default_model_id` 路径。

### 5. 创建顶级测试组织(暂不配默认模型)【create_org】
```
创建一个组织,名字叫"测试科技",展示标记 @testech
```
> 不传 `parent_id` → 顶级组织。返回里带 org_id。

### 6. 给组织配置默认模型(引用刚安装的离线模型)【update_org】
```
把"测试科技"的默认模型设为 my-local-qwen
```
> `default_model_id` 引用 registry 里的 model_id。这是后续「就近继承」的源头。

### 7. 验证默认模型已写入 【list_orgs / get_org_tree】
```
查一下"测试科技"现在的默认模型是什么,并看一下组织架构树
```
> 应看到 default_model_id = my-local-qwen。

---

## 三、创建用户并入组织(验证就近继承)【create_user / get_user / get_bot_llm_config】

> 这是依赖链的关键验证点:用户加入配了默认模型的组织 → 自动继承默认模型 → 写入 `bot_llm_config` → 用户变成 normal bot。

### 8. 创建用户并指定组织 【create_user】
```
帮我创建一个用户,昵称"工具测试员",邮箱 tool@test.com,加入到"测试科技"组织
```
> userID 不传时系统自动生成。LLM 应把"测试科技"的 org_id 填到 `org_id` 参数。
> 返回里会带生成的 userID(记为 tool_tester)。

### 9. 验证用户信息 + 默认模型就近继承 【get_user / get_bot_llm_config】
```
查一下刚才创建的那个用户的信息,并查一下他的 LLM 配置
```
> **关键验证**:用户的 `bot_llm_config` 应已自动写入,model 来自"测试科技"的默认模型(my-local-qwen),
> 说明就近继承生效、用户已成为 normal bot。

---

## 四、配置权限 【list_roles / get_user_permissions / assign_role / list_user_roles / remove_role】

### 10. 查角色列表 【list_roles】
```
系统里都有哪些角色?各自有什么权限?
```

### 11. 查测试用户当前的权限(应该还没有)【get_user_permissions】
```
查一下 tool_tester 这个用户现在有什么权限和角色
```

### 12. 分配角色 【assign_role】
```
给 tool_tester 分配普通成员(member)角色
```

### 13. 再查权限(验证分配生效)【get_user_permissions】
```
再查一下 tool_tester 现在有什么权限
```

### 14. 查用户的角色分配列表 【list_user_roles】
```
列出 tool_tester 被分配的所有角色记录
```
> 与 `get_user_permissions` 区别:这个返回原始的角色分配记录(可含多个组织下的角色),
> 后者返回去重+展开后的最终权限。

### 15.(清理时)移除角色 【remove_role】
```
移除 tool_tester 的 member 角色
```

---

## 五、组织成员管理 【list_org_members / add_org_members / update_member_role / remove_org_member】

> 用"测试科技"做测试。bot 也是普通用户,加组织走同一个接口。

### 16. 先查组织成员(应该为空或仅创建者)【list_org_members】
```
查一下测试科技组织里有哪些成员
```

### 17. 添加成员 【add_org_members】
```
把 tool_tester 和 1821688310 加入测试科技组织
```

### 18. 再查成员列表(验证加入)【list_org_members】
```
再查一下测试科技现在有哪些成员
```

### 19. 改成员角色(提升为管理员)【update_member_role】
```
把测试科技里的 tool_tester 提升为管理员
```

### 20. 再查验证角色变化 【list_org_members】
```
再查测试科技的成员,看 tool_tester 的角色是不是管理员
```

### 21.(清理时)移除成员 【remove_org_member】
```
把 tool_tester 从测试科技组织移除
```

---

## 六、Bot LLM 配置(手动覆盖 / 进阶)【set_bot_llm_config / get_bot_llm_config / delete_bot_llm_config】

> 第三阶段用户已通过"就近继承"自动获得配置。本阶段演示**手动**覆盖/删除 bot 配置。

### 22. 设置 bot 配置(手动覆盖)【set_bot_llm_config】
```
给 bot_001 设置配置:用通义千问 qwen3.7-plus,endpoint 是 https://dashscope.aliyuncs.com/compatible-mode/v1,api_key 用 sk-ws-H.EMIDEHH.7ljk.MEUCIQDRbvGROAbn1AV6PFVTVtY3ckVVk7RvWorG6VzjgdWRbAIgNysSz9J6Tn0DVS-wok2G3U6GVlTUQ7XlWRfJOwBj7sk,温度 0.7
```

### 23. 再查配置(验证写入,api_key 应脱敏)【get_bot_llm_config】
```
再查一下 bot_001 的 LLM 配置
```

### 24. 删除 bot 配置 【delete_bot_llm_config】
```
删掉 bot_001 的 LLM 配置
```

### 25. 再查配置(应显示未配置)【get_bot_llm_config】
```
再查一下 bot_001 的 LLM 配置
```
> 删除后 bot_001 变回普通用户,configured=false。

---

## 七、模型注册表 CRUD(作为模型池管理)【create_model / get_model / update_model / delete_model】

> 模型池:registry 是 `bot_llm_config` 与组织 `default_model_id` 的可选来源。
> 这里演示注册一个 **online** 模型(与主线「一」的 offline 安装对应)。

### 26. 注册一个测试模型(online)【create_model】
```
注册一个测试模型,model_id 填 test-qwen,name 填 "测试通义",provider 用 dashscope,实际模型名 qwen-plus,endpoint 是 https://dashscope.aliyuncs.com/compatible-mode/v1,api_key 用 sk-test123,source 是 online,status 是 active
```

### 27. 查询单个模型详情(验证注册)【get_model】
```
查一下 model_id 是 test-qwen 的模型详情
```

### 28. 更新模型信息 【update_model】
```
把 test-qwen 模型的描述改成 "测试用,可删",status 改成 inactive
```

### 29. 再查验证修改 【get_model】
```
再查一下 test-qwen 的详情,确认描述和 status 都更新了
```

### 30.(清理时)删除模型 【delete_model】
```
删掉 test-qwen 这个模型
```

---

## 八、一键清理(测完回滚)

> 含主线产生的离线模型记录、online 测试模型、bot 配置、成员/角色/组织、测试用户。

```
帮我清理测试数据:删掉 test-qwen 模型和 my-local-qwen 离线模型,删掉 bot_001 的 LLM 配置,移除 tool_tester 在测试科技的角色和成员关系,删掉"测试科技"组织,移除 tool_tester 的角色,删掉 tool_tester 用户
```

---

# 附录(边界场景,保证 tool 全覆盖)

> 主线为保持业务故事连贯,省略了以下边界 / 异常场景。它们不依赖主线已建的数据(均为自建自删)。

## 附录 A. 组织层级与移动边界 【create_org / move_org / get_org_tree / delete_org】

### A1. 创建子部门(测 parent_id)【create_org】
```
创建一个组织,名字叫"测试科技A",展示标记 @testechA;然后在它下面创建一个子组织,名字叫"科技部A"
```
> LLM 应在子组织的 `create_org` 里把"测试科技A"的 org_id 填到 `parent_id`。
> 如果它先调 `list_orgs` 找 ID 再 `create_org`,也是合理的。

### A2. 查组织树(验证嵌套层级)【get_org_tree】
```
看一下现在的组织架构,要树形的那种
```
> 应返回嵌套结构:测试科技A → [科技部A]。验证 `children` 数组正确嵌套。

### A3. 修改组织信息 【update_org】
```
把"测试科技A"的展示标记改成 @testechA2
```

### A4. 移动子部门(测 move_org)【move_org】
```
把"科技部A"从"测试科技A"下面移出来,提升为顶级组织
```
> LLM 应调 `move_org`,且 `target_parent_id` 不传或空。再 `get_org_tree` 验证。

### A5. 移动节点循环拒绝(测 ErrInvalidMove)【move_org】
```
把"测试科技A"移到"科技部A"下面去
```
> 非法操作(科技部A当前是测试科技A的子孙,移过去会循环)。后端应返回 400,
> LLM 应解释"不能移到自身或子组织下"。

### A6. 删除有子节点的组织(测 ErrHasChildren)【delete_org】
```
删掉名字叫"测试科技A"的组织
```
> 若此时还挂着子节点(科技部A),应被拒绝,提示先清理子组织。

### A7. 正常删除组织 【delete_org】
```
删掉名字叫"科技部A"的组织,再删掉"测试科技A"
```

## 附录 B. 用户进阶 【list_users / delete_user】

### B1. 用搜索验证(模糊匹配)【list_users】
```
搜一下昵称里带"工具"的用户
```

### B2. 删除用户 【delete_user】
```
删掉 tool_tester 这个用户
```
> 注:若 tool_tester 已在主线步骤使用,清理时统一在「八」处理;此处仅验证 delete_user 行为。

## 附录 C. install_model 无 Ollama 时的 fallback

> 若环境未配置 Ollama,`install_model` 不会挂载。要继续走通"组织引用默认模型 → 用户就近继承"的依赖链,
> 可用 `create_model` 直接注册一个 `source=offline` 的记录代替:

```
注册一个离线模型记录,model_id 填 my-local-qwen,name 填 "本地通义",provider 用 ollama,实际模型名 qwen2.5:0.5b,endpoint 是 http://localhost:11434,source 是 offline,status 是 active
```
> 注册后回到主线「二」步骤 6,把组织默认模型设为 my-local-qwen 即可。
> 区别:这只是登记一条记录,**不会**真正把模型加载进 Ollama;`install_model` 才会真实加载。

---

# 预期结果速查

| 步骤 | 关键验证点 |
|------|-----------|
| 1 | 模型列表为后续提供基线 |
| 2 | `install_model` 触发,bot 回复"请发送 .gguf 文件"(Redis pending 已置) |
| 4 | my-local-qwen 出现在 registry,`source=offline` |
| 5 | 组织列表出现"测试科技",返回 org_id |
| 6 | `update_org` 后 default_model_id = my-local-qwen |
| 7 | 组织详情/树显示默认模型已写入 |
| 8 | 不传 userID 也能创建,返回带自动生成的 userID;用户归入测试科技 |
| 9 | **就近继承生效**:tool_tester 的 bot_llm_config 自动写入,model=组织默认模型,用户成 normal bot |
| 11 | tool_tester 权限为空(还没分配) |
| 13 | 有 member 角色,无管理权限 |
| 14 | 返回 tool_tester 的角色分配原始记录(含 org_id/role_id) |
| 18 | 成员列表出现 tool_tester 和 1821688310 |
| 20 | tool_tester 的 role 从 0 变成 1(管理员) |
| 23 | bot_001 配置存在,api_key 显示脱敏 |
| 25 | 删除后查询显示 configured=false |
| 27 | 创建成功,返回 modelID=test-qwen |
| 29 | description 和 status 已更新 |
| A2 | 返回嵌套树:测试科技A children 含科技部A |
| A4 | move_org 后科技部A变顶级(level=1,path=空) |
| A5 | 后端返回 400,LLM 解释"不能移到自身或子组织下" |
| A6 | 若测试科技A还有子节点,应被拒(ErrHasChildren) |

---

# tool 覆盖清单(28 个,全量对照)

| 模块 | tool | 测试步骤 |
|------|------|---------|
| 用户 | create_user | 8 |
| 用户 | get_user | 9 |
| 用户 | list_users | 0、B1 |
| 用户 | delete_user | B2、八 |
| 权限 | list_roles | 10 |
| 权限 | get_user_permissions | 11、13 |
| 权限 | list_user_roles | 14 |
| 权限 | assign_role | 12 |
| 权限 | remove_role | 15、八 |
| 组织 | list_orgs | 0、7 |
| 组织 | get_org_tree | 7、A2 |
| 组织 | create_org | 5、A1(顶级+子部门,parent_id) |
| 组织 | update_org | 6、A3 |
| 组织 | move_org | A4、A5 |
| 组织 | delete_org | A6、A7、八 |
| 成员 | list_org_members | 16、18、20 |
| 成员 | add_org_members | 17 |
| 成员 | update_member_role | 19 |
| 成员 | remove_org_member | 21、八 |
| LLM | get_bot_llm_config | 9、23、25 |
| LLM | set_bot_llm_config | 22 |
| LLM | delete_bot_llm_config | 24、八 |
| 模型注册表 | list_models | 0、1、4 |
| 模型注册表 | get_model | 4、27、29 |
| 模型注册表 | create_model | 26、附录C |
| 模型注册表 | update_model | 28 |
| 模型注册表 | delete_model | 30、八 |
| **离线安装** | **install_model** | **2-3** |
