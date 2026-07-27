/*
 * Copyright 2024-2026 the original author or authors.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package io.agentscope.extensions.channel.openim.tool;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * Declares all admin-api tools as {@link GenericHttpTool} instances. Ported from {@code
 * openim-bot-bridge/internal/agent/tools_admin.go} (the HTTPToolSpec list).
 *
 * <p>Each tool maps to one admin-api endpoint. Tool names/descriptions/schemas are kept in sync
 * with the bridge so the LLM sees identical capabilities.
 */
public final class AdminToolCatalog {

    private AdminToolCatalog() {}

    /** Returns the 18 app-admin tools (user/role/org management, includes hierarchical org tree/move). */
    public static List<GenericHttpTool> appAdminTools(AdminApiClient client) {
        List<GenericHttpTool> tools = new ArrayList<>();
        // ---- User management ----
        tools.add(
                http(
                        client,
                        "create_user",
                        "创建一个新的用户账号。走 chat 注册接口,写入 register/account/attribute/credential 4 张表和 user"
                                + " 表,保证该账号可用手机号+密码登录。若传入 org_id,会自动把用户加入组织;并沿祖先链向上解析默认模型(就近"
                                + " 继承,组织没配就用其上级的,直到根),解析到就自动写 bot_llm_config(此时该用户会变成 NORMAL Bot,"
                                + "单聊他会被 LLM 自动回复)。注意:手机号已注册会返回 409。",
                        "POST",
                        "/api/user/register",
                        false,
                        () ->
                                Map.of(
                                        "type", "object",
                                        "properties",
                                                Map.of(
                                                        "phone_number", str("手机号(必填,用于登录)", true),
                                                        "password", str("密码(必填,用于登录)", true),
                                                        "nickname", str("用户昵称(必填)", true),
                                                        "area_code", str("区号(可选,默认 +86)", false),
                                                        "org_id",
                                                                str(
                                                                        "组织 ID(可选,传了自动加入组织;"
                                                                                + "模型按祖先链就近继承)",
                                                                        false)),
                                        "required",
                                                List.of("phone_number", "password", "nickname"))));
        tools.add(
                http(
                        client,
                        "get_user",
                        "查询单个用户的公开信息(昵称、头像等)。当用户想了解某个账号的信息时使用。",
                        "GET",
                        "/api/user/:uid",
                        true,
                        () ->
                                Map.of(
                                        "type", "object",
                                        "properties", Map.of("uid", str("要查询的用户 ID", true)),
                                        "required", List.of("uid"))));
        tools.add(
                http(
                        client,
                        "list_users",
                        "分页查询用户列表。支持按用户ID或昵称模糊搜索。当用户想查看有哪些用户、或搜索某个用户时使用。",
                        "GET",
                        "/api/users",
                        true,
                        () ->
                                Map.of(
                                        "type",
                                        "object",
                                        "properties",
                                        Map.of(
                                                "page", num("页码,从 1 开始,默认 1", false),
                                                "size", num("每页数量,默认 10", false),
                                                "userID", str("按用户ID模糊搜索(可选)", false),
                                                "nickName", str("按昵称模糊搜索(可选)", false)))));
        tools.add(
                http(
                        client,
                        "delete_user",
                        "删除用户。会清除该用户的 attributes 记录。注意:OpenIM 的 user 表无法删除,记录会残留但不可见。",
                        "DELETE",
                        "/api/user/:uid",
                        false,
                        () ->
                                Map.of(
                                        "type", "object",
                                        "properties", Map.of("uid", str("要删除的用户 ID", true)),
                                        "required", List.of("uid"))));

        // ---- Role / permission management ----
        tools.add(
                http(
                        client,
                        "assign_role",
                        "给某个用户分配角色(在某组织下)。可用的角色有 super_admin(超级管理员)、org_admin(组织管理员)、member(普通成员)。",
                        "POST",
                        "/api/user/:uid/role",
                        false,
                        () ->
                                Map.of(
                                        "type", "object",
                                        "properties",
                                                Map.of(
                                                        "uid", str("要分配角色的用户 ID", true),
                                                        "role_id",
                                                                str(
                                                                        "角色 ID,如 super_admin /"
                                                                            + " org_admin / member",
                                                                        true),
                                                        "org_id",
                                                                str(
                                                                        "组织 ID。全局角色(如 super_admin)填"
                                                                                + " *,或不传默认 *",
                                                                        false)),
                                        "required", List.of("uid", "role_id"))));
        tools.add(
                http(
                        client,
                        "list_roles",
                        "查询系统中的所有角色及其拥有的权限。当用户想了解有哪些角色(如超级管理员、组织管理员)时使用。",
                        "GET",
                        "/api/roles",
                        true,
                        () -> Map.of("type", "object", "properties", Map.of())));
        tools.add(
                http(
                        client,
                        "list_user_roles",
                        "查询某个用户被分配的角色列表。当用户想了解某人有角色、是什么角色时使用。",
                        "GET",
                        "/api/user/:uid/roles",
                        true,
                        () ->
                                Map.of(
                                        "type", "object",
                                        "properties", Map.of("uid", str("要查询的用户 ID", true)),
                                        "required", List.of("uid"))));
        tools.add(
                http(
                        client,
                        "get_user_permissions",
                        "查询某个用户拥有的权限列表。当用户想了解某人能做什么、有哪些权限时使用。",
                        "GET",
                        "/api/user/:uid/permissions",
                        true,
                        () ->
                                Map.of(
                                        "type", "object",
                                        "properties", Map.of("uid", str("要查询的用户 ID", true)),
                                        "required", List.of("uid"))));
        tools.add(
                http(
                        client,
                        "remove_role",
                        "移除某用户在指定组织下的某个角色。当用户要求撤销某人的角色时使用。",
                        "DELETE",
                        "/api/user/:uid/role",
                        false,
                        () ->
                                Map.of(
                                        "type", "object",
                                        "properties",
                                                Map.of(
                                                        "uid", str("用户 ID", true),
                                                        "role_id", str("要移除的角色 ID", true),
                                                        "org_id",
                                                                str(
                                                                        "组织 ID,全局角色填 *,或不传默认 *",
                                                                        false)),
                                        "required", List.of("uid", "role_id"))));

        // ---- Org management ----
        tools.add(
                http(
                        client,
                        "list_orgs",
                        "查询所有组织列表(扁平结构,分页)。当用户想了解系统里有哪些组织、或快速搜索某个组织时使用。"
                                + "如需按层级(树形)查看,用 get_org_tree。",
                        "GET",
                        "/api/orgs",
                        true,
                        () ->
                                Map.of(
                                        "type",
                                        "object",
                                        "properties",
                                        Map.of(
                                                "page", num("页码,从 1 开始,默认 1", false),
                                                "size", num("每页数量,默认 10", false)))));
        tools.add(
                http(
                        client,
                        "get_org_tree",
                        "查询完整组织树(嵌套结构,返回顶层组织及其所有子组织)。当用户想了解组织的层级关系(如 腾讯下有科技部、市场部)"
                                + "时使用。注意:返回的是树形数据,子组织在 children 数组里。改组织层级用 move_org。",
                        "GET",
                        "/api/org/tree",
                        true,
                        () -> Map.of("type", "object", "properties", Map.of())));
        tools.add(
                http(
                        client,
                        "create_org",
                        "创建一个新的组织(支持层级,可挂在某个父组织下成为子部门)。需要提供组织名称。可选设置默认模型(之后新成员加入该组织会沿祖先链就近解析模型并自动写"
                                + " bot_llm_config,变成 NORMAL Bot)。可选传入 parent_id 挂到已有"
                                + "组织下成为其子部门;不传则为顶级组织。",
                        "POST",
                        "/api/org",
                        false,
                        () ->
                                Map.of(
                                        "type", "object",
                                        "properties",
                                                Map.of(
                                                        "name", str("组织名称,如 腾讯 / 科技部", true),
                                                        "display_tag",
                                                                str("前端展示标记,如 @腾讯(可选)", false),
                                                        "default_model_id",
                                                                str(
                                                                        "组织默认模型 ID(可选,引用"
                                                                            + " model_registry.model_id;设了之后该组织及其未配模型的"
                                                                            + " 子组织,新成员加入会按此模型配"
                                                                            + " bot_llm_config)",
                                                                        false),
                                                        "parent_id",
                                                                str(
                                                                        "父组织 ID(可选)。传了则作为该组织的子部门,如"
                                                                            + " 科技部 的 parent_id 填"
                                                                            + " 腾讯 的 ID;不传或空 ="
                                                                            + " 顶级组织",
                                                                        false)),
                                        "required", List.of("name"))));
        tools.add(
                http(
                        client,
                        "update_org",
                        "更新组织基础信息(名称/展示标记/默认模型/状态)。当用户要求修改组织名称、设置组织默认模型或停用组织时使用。"
                                + "注意:不能用来改组织层级(改父级用 move_org)。",
                        "PUT",
                        "/api/org/:id",
                        false,
                        () ->
                                Map.of(
                                        "type", "object",
                                        "properties",
                                                Map.of(
                                                        "id", str("组织 ID", true),
                                                        "name", str("新的组织名称(可选)", false),
                                                        "display_tag", str("新的展示标记(可选)", false),
                                                        "default_model_id",
                                                                str(
                                                                        "新的默认模型 ID(可选,设为"
                                                                            + " model_registry.model_id)",
                                                                        false),
                                                        "status", num("状态:0=正常 1=停用(可选)", false)),
                                        "required", List.of("id"))));
        tools.add(
                http(
                        client,
                        "move_org",
                        "移动组织节点(改变它在层级中的位置)。用于把某个组织/部门挂到另一个组织下,或提升为顶级组织。例如把"
                                + " \"科技部\" 从 \"腾讯\" 下移到 \"阿里\" 下。注意:不能移到自身或自身的子组织下(会形成循环,"
                                + "会返回 400)。",
                        "PUT",
                        "/api/org/:id/move",
                        false,
                        () ->
                                Map.of(
                                        "type", "object",
                                        "properties",
                                                Map.of(
                                                        "id", str("要移动的组织 ID", true),
                                                        "target_parent_id",
                                                                str(
                                                                        "目标父组织"
                                                                            + " ID(可选)。传了则挂到该组织下;不传或空"
                                                                            + " = 提升为顶级组织",
                                                                        false)),
                                        "required", List.of("id"))));
        tools.add(
                http(
                        client,
                        "delete_org",
                        "删除组织(软删除,标记为停用)。当用户要求删除某个组织时使用。注意:组织下有子组织或成员时会被拒绝," + "需先清理(转移/移除子组织和成员)。",
                        "DELETE",
                        "/api/org/:id",
                        false,
                        () ->
                                Map.of(
                                        "type", "object",
                                        "properties", Map.of("id", str("要删除的组织 ID", true)),
                                        "required", List.of("id"))));

        // ---- Org member management ----
        tools.add(
                http(
                        client,
                        "list_org_members",
                        "查询某个组织的成员列表。当用户想了解某个组织里有哪些成员时使用。",
                        "GET",
                        "/api/org/:id/members",
                        true,
                        () ->
                                Map.of(
                                        "type", "object",
                                        "properties",
                                                Map.of(
                                                        "id", str("组织 ID", true),
                                                        "page", num("页码,从 1 开始,默认 1", false),
                                                        "size", num("每页数量,默认 10", false)),
                                        "required", List.of("id"))));
        tools.add(
                http(
                        client,
                        "add_org_members",
                        "批量向组织添加成员。当用户要求把某些用户加入组织、或给组织添加成员时使用。",
                        "POST",
                        "/api/org/:id/members",
                        false,
                        () ->
                                Map.of(
                                        "type", "object",
                                        "properties",
                                                Map.of(
                                                        "id", str("组织 ID", true),
                                                        "user_ids",
                                                                Map.of(
                                                                        "type",
                                                                        "array",
                                                                        "items",
                                                                        Map.of("type", "string"),
                                                                        "description",
                                                                        "要添加的用户 ID 列表"),
                                                        "role",
                                                                num(
                                                                        "成员角色:0=普通成员(默认) 1=管理员",
                                                                        false)),
                                        "required", List.of("id", "user_ids"))));
        tools.add(
                http(
                        client,
                        "update_member_role",
                        "修改组织里某成员的角色(普通成员↔管理员)。当用户要求提升/降级某组织成员时使用。",
                        "PUT",
                        "/api/org/:id/members/:uid",
                        false,
                        () ->
                                Map.of(
                                        "type", "object",
                                        "properties",
                                                Map.of(
                                                        "id", str("组织 ID", true),
                                                        "uid", str("成员的用户 ID", true),
                                                        "role", num("新角色:0=普通成员 1=管理员", true)),
                                        "required", List.of("id", "uid", "role"))));
        tools.add(
                http(
                        client,
                        "remove_org_member",
                        "从组织中移除某个成员。当用户要求把某人移出组织时使用。",
                        "DELETE",
                        "/api/org/:id/members/:uid",
                        false,
                        () ->
                                Map.of(
                                        "type", "object",
                                        "properties",
                                                Map.of(
                                                        "id", str("组织 ID", true),
                                                        "uid", str("要移除的用户 ID", true)),
                                        "required", List.of("id", "uid"))));
        return tools;
    }

    /** Returns the 3 LLM-admin tools (bot LLM config management). */
    public static List<GenericHttpTool> llmAdminTools(AdminApiClient client) {
        List<GenericHttpTool> tools = new ArrayList<>();
        tools.add(
                http(
                        client,
                        "get_bot_llm_config",
                        "查询某个 bot 的 LLM 配置(模型/提供商/api_key 等)。api_key 会脱敏返回。当用户想知道某个 bot"
                                + " 用的是什么模型时使用。",
                        "GET",
                        "/api/bot/:id/llm-config",
                        true,
                        () ->
                                Map.of(
                                        "type", "object",
                                        "properties", Map.of("id", str("bot 的 userID", true)),
                                        "required", List.of("id"))));
        tools.add(
                http(
                        client,
                        "set_bot_llm_config",
                        "设置某个 bot 的 LLM 配置(provider/model/endpoint/api_key/system_prompt 等)。需要提供"
                                + " bot 的 userID 和至少一项配置。",
                        "PUT",
                        "/api/bot/:id/llm-config",
                        false,
                        () ->
                                Map.of(
                                        "type", "object",
                                        "properties",
                                                Map.of(
                                                        "id", str("bot 的 userID", true),
                                                        "provider",
                                                                str(
                                                                        "LLM 提供商,如 qwen / openai /"
                                                                                + " deepseek",
                                                                        false),
                                                        "model", str("模型名,如 qwen-turbo", false),
                                                        "endpoint",
                                                                str(
                                                                        "baseURL,如"
                                                                            + " https://dashscope.aliyuncs.com/compatible-mode/v1",
                                                                        false),
                                                        "api_key",
                                                                str("API Key(明文传入,服务端加密存储)", false),
                                                        "system_prompt", str("系统提示词(可选)", false),
                                                        "temperature", num("温度,0-2(可选)", false)),
                                        "required", List.of("id"))));
        tools.add(
                http(
                        client,
                        "delete_bot_llm_config",
                        "删除某个 bot 的 LLM 配置。删除后该 bot 不再自动回复消息(变回普通用户)。当用户要求取消某 bot 的 AI 能力时使用。",
                        "DELETE",
                        "/api/bot/:id/llm-config",
                        false,
                        () ->
                                Map.of(
                                        "type", "object",
                                        "properties", Map.of("id", str("bot 的 userID", true)),
                                        "required", List.of("id"))));
        return tools;
    }

    // ------------------------------------------------------------------
    //  Model Registry tools (大模型注册表管理)
    // ------------------------------------------------------------------

    /** Returns the 5 model-registry tools (list/get/create/update/delete models). */
    public static List<GenericHttpTool> modelRegistryTools(AdminApiClient client) {
        List<GenericHttpTool> tools = new ArrayList<>();
        tools.add(
                http(
                        client,
                        "list_models",
                        "查询系统中的所有已注册大模型（包括线上模型和离线模型）。当用户想了解系统里有哪些可用模型时使用。",
                        "GET",
                        "/api/models",
                        true,
                        () ->
                                Map.of(
                                        "type",
                                        "object",
                                        "properties",
                                        Map.of(
                                                "page", num("页码，从 1 开始，默认 1", false),
                                                "size", num("每页数量，默认 10", false)))));
        tools.add(
                http(
                        client,
                        "get_model",
                        "查询单个大模型的详细信息（提供商、模型名、Endpoint、来源等）。当用户想了解某个具体模型的配置时使用。",
                        "GET",
                        "/api/model/:id",
                        true,
                        () ->
                                Map.of(
                                        "type", "object",
                                        "properties", Map.of("id", str("模型 ID", true)),
                                        "required", List.of("id"))));
        tools.add(
                http(
                        client,
                        "create_model",
                        "在大模型注册表中创建一条新的模型记录。用于注册线上模型（如百炼/OpenAI）或手动注册离线模型。provider 可填"
                            + " ollama/dashscope/openai/deepseek；source 可填 online/offline；status 可填"
                            + " active/inactive。",
                        "POST",
                        "/api/model",
                        false,
                        () ->
                                Map.of(
                                        "type", "object",
                                        "properties",
                                                Map.of(
                                                        "model_id",
                                                                str(
                                                                        "模型 ID（唯一标识，如"
                                                                            + " qwen-plus-prod）",
                                                                        true),
                                                        "name", str("显示名（如 通义千问Plus生产环境）", true),
                                                        "provider",
                                                                str(
                                                                        "提供商：ollama / dashscope /"
                                                                            + " openai / deepseek",
                                                                        false),
                                                        "model_name",
                                                                str(
                                                                        "实际模型名（API 调用时的 model 参数，如"
                                                                                + " qwen-plus）",
                                                                        false),
                                                        "endpoint",
                                                                str(
                                                                        "API 地址（如"
                                                                            + " https://dashscope.aliyuncs.com/compatible-mode/v1）",
                                                                        false),
                                                        "api_key",
                                                                str(
                                                                        "API Key（Ollama 填 ollama）",
                                                                        false),
                                                        "source",
                                                                str(
                                                                        "来源：online（线上API）/"
                                                                            + " offline（离线Ollama）",
                                                                        false),
                                                        "status",
                                                                str("状态：active / inactive", false),
                                                        "description", str("描述", false)),
                                        "required", List.of("model_id", "name"))));
        tools.add(
                http(
                        client,
                        "update_model",
                        "更新大模型注册表中的模型信息。只需传入要更新的字段。",
                        "PUT",
                        "/api/model/:id",
                        false,
                        () ->
                                Map.of(
                                        "type", "object",
                                        "properties",
                                                Map.of(
                                                        "id", str("模型 ID", true),
                                                        "name", str("新的显示名", false),
                                                        "provider", str("新的提供商", false),
                                                        "model_name", str("新的模型名", false),
                                                        "endpoint", str("新的 API 地址", false),
                                                        "api_key", str("新的 API Key", false),
                                                        "source", str("新的来源", false),
                                                        "status", str("新的状态", false),
                                                        "description", str("新的描述", false)),
                                        "required", List.of("id"))));
        tools.add(
                http(
                        client,
                        "delete_model",
                        "从大模型注册表中删除一条模型记录。删除后该模型不再可用（已绑定的 bot 需要重新配置）。",
                        "DELETE",
                        "/api/model/:id",
                        false,
                        () ->
                                Map.of(
                                        "type", "object",
                                        "properties", Map.of("id", str("要删除的模型 ID", true)),
                                        "required", List.of("id"))));
        return tools;
    }

    /**
     * Schedule and Todo tools (秘书子系统 C5). These let the secretary agent manage schedules and
     * todos for the user it's chatting with. The {@code owner_user_id} is passed by the LLM based
     * on the conversation context (the secretary knows who it's talking to).
     */
    public static List<GenericHttpTool> scheduleTodoTools(AdminApiClient client) {
        List<GenericHttpTool> tools = new ArrayList<>();
        // ---- Schedule ----
        tools.add(
                http(
                        client,
                        "create_schedule",
                        "为用户创建一条日程(会议/行程/约会)。秘书帮用户安排日程时调用。",
                        "POST",
                        "/api/schedule",
                        false,
                        () ->
                                Map.of(
                                        "type", "object",
                                        "properties",
                                                Map.of(
                                                        "owner_user_id",
                                                                str(
                                                                        "日程所属用户的ID(当前聊天用户的userID)",
                                                                        true),
                                                        "title", str("日程标题(如:项目评审会议)", true),
                                                        "start_time",
                                                                str(
                                                                        "开始时间,RFC3339格式(如:2026-07-24T15:00:00+08:00)",
                                                                        true),
                                                        "end_time",
                                                                str("结束时间,RFC3339格式(可选)", false),
                                                        "location", str("地点(如:会议室A)(可选)", false)),
                                        "required",
                                                List.of("owner_user_id", "title", "start_time"))));
        tools.add(
                http(
                        client,
                        "list_schedules",
                        "查询用户的日程列表。用户问'我有什么安排/日程/会议'时调用。",
                        "GET",
                        "/api/schedule",
                        true,
                        () ->
                                Map.of(
                                        "type", "object",
                                        "properties",
                                                Map.of(
                                                        "owner_user_id", str("要查询的用户ID", true),
                                                        "from", str("起始时间RFC3339(可选,默认不限制)", false),
                                                        "to", str("结束时间RFC3339(可选,默认不限制)", false)),
                                        "required", List.of("owner_user_id"))));
        // ---- Todo ----
        tools.add(
                http(
                        client,
                        "create_todo",
                        "为用户创建一条待办事项。秘书帮用户记下要做的事时调用。",
                        "POST",
                        "/api/todo",
                        false,
                        () ->
                                Map.of(
                                        "type", "object",
                                        "properties",
                                                Map.of(
                                                        "owner_user_id", str("待办所属用户的ID", true),
                                                        "content", str("待办内容(如:发送Q3预算表)", true)),
                                        "required", List.of("owner_user_id", "content"))));
        tools.add(
                http(
                        client,
                        "list_todos",
                        "查询用户的待办列表。用户问'我有什么待办/要做什么'时调用。",
                        "GET",
                        "/api/todo",
                        true,
                        () ->
                                Map.of(
                                        "type", "object",
                                        "properties",
                                                Map.of(
                                                        "owner_user_id", str("要查询的用户ID", true),
                                                        "status",
                                                                str(
                                                                        "状态过滤:pending(待办)/done(已完成),默认pending",
                                                                        false)),
                                        "required", List.of("owner_user_id"))));
        tools.add(
                http(
                        client,
                        "complete_todo",
                        "标记一条待办为已完成。用户说'完成了xxx'/'做完了xxx'时调用。",
                        "PUT",
                        "/api/todo/:id/complete",
                        false,
                        () ->
                                Map.of(
                                        "type", "object",
                                        "properties", Map.of("id", str("待办ID", true)),
                                        "required", List.of("id"))));
        return tools;
    }

    /**
     * Scheduled task tool. Lets the secretary create one-off timed tasks (e.g. "每天5点提醒我写周报"
     * → create a custom task with trigger_time). The admin-api scheduler scans and executes them.
     */
    public static List<GenericHttpTool> scheduledTaskTools(AdminApiClient client) {
        List<GenericHttpTool> tools = new ArrayList<>();
        tools.add(
                http(
                        client,
                        "create_scheduled_task",
                        "创建一条定时任务。当用户要求定时提醒（如每天下午5点提醒我写周报、明天上午9点提醒我开会）时调用。" + "系统会在指定时间自动给用户发送消息。",
                        "POST",
                        "/api/scheduled-task",
                        false,
                        () -> {
                            java.util.Map<String, Object> props = new java.util.HashMap<>();
                            props.put("user_id", str("要提醒的用户ID", true));
                            props.put("task_type", str("任务类型custom", true));
                            props.put(
                                    "trigger_time",
                                    str("触发时间RFC3339如2026-07-25T17:00:00+08:00", true));
                            props.put("payload", str("提醒内容如写周报", false));
                            java.util.Map<String, Object> schema = new java.util.HashMap<>();
                            schema.put("type", "object");
                            schema.put("properties", props);
                            schema.put(
                                    "required",
                                    java.util.List.of("user_id", "task_type", "trigger_time"));
                            return schema;
                        }));
        return tools;
    }

    /** Returns all admin tools (app-admin + llm-admin + model-registry + schedule-todo + scheduled-task). */
    public static List<GenericHttpTool> allAdminTools(AdminApiClient client) {
        List<GenericHttpTool> all = new ArrayList<>();
        all.addAll(appAdminTools(client));
        all.addAll(llmAdminTools(client));
        all.addAll(modelRegistryTools(client));
        all.addAll(scheduleTodoTools(client));
        all.addAll(scheduledTaskTools(client));
        return all;
    }

    // ------------------------------------------------------------------
    //  Helpers
    // ------------------------------------------------------------------

    /** Builds a GenericHttpTool, resolving the schema supplier lazily. */
    private static GenericHttpTool http(
            AdminApiClient client,
            String name,
            String description,
            String method,
            String path,
            boolean readOnly,
            SchemaSupplier schemaSupplier) {
        return new GenericHttpTool(
                name, description, method, path, schemaSupplier.get(), readOnly, client);
    }

    @FunctionalInterface
    private interface SchemaSupplier {
        Map<String, Object> get();
    }

    /** String property helper. */
    private static Map<String, Object> str(String description, boolean required) {
        return Map.of("type", "string", "description", description);
    }

    /** Number/integer property helper. */
    private static Map<String, Object> num(String description, boolean required) {
        return Map.of("type", "integer", "description", description);
    }
}
