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

    /** Returns the 16 app-admin tools (user/role/org management). */
    public static List<GenericHttpTool> appAdminTools(AdminApiClient client) {
        List<GenericHttpTool> tools = new ArrayList<>();
        // ---- User management ----
        tools.add(
                http(
                        client,
                        "create_user",
                        "创建一个新的用户账号。注册时会同时写入 user 表和 attributes 表。userID 可不传(系统自动生成),一般只需提供昵称即可。",
                        "POST",
                        "/api/user/register",
                        false,
                        () ->
                                Map.of(
                                        "type", "object",
                                        "properties",
                                                Map.of(
                                                        "userID", str("用户 ID(可选,不传则系统自动生成)", false),
                                                        "nickname", str("用户昵称", true),
                                                        "phone", str("手机号(可选)", false),
                                                        "email", str("邮箱(可选)", false)),
                                        "required", List.of("nickname"))));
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
                        "查询所有组织列表。当用户想了解系统里有哪些组织时使用。",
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
                        "create_org",
                        "创建一个新的组织。需要提供组织名称。",
                        "POST",
                        "/api/org",
                        false,
                        () ->
                                Map.of(
                                        "type", "object",
                                        "properties",
                                                Map.of(
                                                        "name", str("组织名称,如 腾讯", true),
                                                        "display_tag",
                                                                str("前端展示标记,如 @腾讯(可选)", false)),
                                        "required", List.of("name"))));
        tools.add(
                http(
                        client,
                        "update_org",
                        "更新组织信息(名称/展示标记/状态)。当用户要求修改组织名称或停用组织时使用。",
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
                                                        "status", num("状态:0=正常 1=停用(可选)", false)),
                                        "required", List.of("id"))));
        tools.add(
                http(
                        client,
                        "delete_org",
                        "删除组织(软删除,标记为停用)。当用户要求删除某个组织时使用。",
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
                        "查询某个 bot 的 LLM 配置(模型/提供商/apiKey 等)。apiKey 会脱敏返回。当用户想知道某个 bot 用的是什么模型时使用。",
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
                        "设置某个 bot 的 LLM 配置(provider/model/endpoint/apiKey/systemPrompt 等)。需要提供 bot"
                                + " 的 userID 和至少一项配置。",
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
                                                        "apiKey",
                                                                str("API Key(明文传入,服务端加密存储)", false),
                                                        "systemPrompt", str("系统提示词(可选)", false),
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

    /** Returns all 19 admin tools (app-admin + llm-admin). */
    public static List<GenericHttpTool> allAdminTools(AdminApiClient client) {
        List<GenericHttpTool> all = new ArrayList<>();
        all.addAll(appAdminTools(client));
        all.addAll(llmAdminTools(client));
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
