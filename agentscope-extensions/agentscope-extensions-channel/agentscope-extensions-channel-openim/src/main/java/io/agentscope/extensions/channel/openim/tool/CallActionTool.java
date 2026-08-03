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

import io.agentscope.core.agent.RuntimeContext;
import io.agentscope.core.tool.Tool;
import io.agentscope.core.tool.ToolParam;

/**
 * The single entry point for the LLM to call any external action (动态工厂方案 B).
 *
 * <p>Instead of registering one tool per external endpoint (which would bloat the context and
 * require dynamic registration per-user — a concurrency hazard on the shared toolkit), this tool is
 * registered <em>once</em> globally and acts as a proxy:
 *
 * <ol>
 *   <li>The {@code RbacActionMiddleware} injects the caller's allowed action list (name +
 *       description + example) into the system prompt, so the LLM knows what actions exist and how
 *       to call them.
 *   <li>The LLM calls {@code call_action(action_name, input)}.
 *   <li>{@link ActionExecutor#execute} does a second-pass RBAC check and invokes the real external
 *       endpoint.
 * </ol>
 *
 * <p>This tool is stateless and identical for all users; isolation is achieved by the two-layer
 * permission model (prompt injection + RBAC check in execute).
 */
public class CallActionTool {

    private final ActionExecutor executor;

    public CallActionTool(ActionExecutor executor) {
        this.executor = executor;
    }

    @Tool(
            name = "call_action",
            description =
                    "调用一个系统操作。重要：action_name 必须是系统提示\"你可以调用以下操作\"列表中"
                            + "列出的确切名称，不能自己编造或使用同义词。如果不确定名称，请先查看该列表。"
                            + "input 参数格式也必须严格按照列表中每个操作的说明和示例传入。")
    public String callAction(
            RuntimeContext ctx,
            @ToolParam(
                            name = "action_name",
                            description =
                                    "要调用的操作名。必须与系统提示操作列表中的名称完全一致（如"
                                        + " list_users、get_user、create_org、get_user_permissions），"
                                        + "不能自己编造名称。")
                    String actionName,
            @ToolParam(
                            name = "input",
                            description = "操作的输入参数，JSON 格式字符串。参数名和格式必须按照操作列表中" + "每个操作的参数说明传入。")
                    String inputJson) {

        String userId = ctx != null ? ctx.getUserId() : null;
        if (userId == null || userId.isBlank()) {
            return "{\"error\":\"无法确定当前用户，拒绝调用\"}";
        }
        return executor.execute(userId, actionName, inputJson);
    }
}
