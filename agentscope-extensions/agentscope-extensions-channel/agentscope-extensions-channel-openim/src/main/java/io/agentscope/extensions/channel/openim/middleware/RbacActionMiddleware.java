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
package io.agentscope.extensions.channel.openim.middleware;

import io.agentscope.core.agent.Agent;
import io.agentscope.core.agent.RuntimeContext;
import io.agentscope.core.middleware.MiddlewareBase;
import io.agentscope.extensions.channel.openim.model.ActionMeta;
import io.agentscope.extensions.channel.openim.directory.ActionService;
import java.util.List;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;

/**
 * Injects the current user's allowed external actions into the system prompt (动态工厂方案 B).
 *
 * <p>Hooks {@code onSystemPrompt} (fires once per call). At that point {@code ctx.getUserId()} is
 * already the OpenIM askUserId (set by HarnessGateway from InboundMessage.senderId), so we can
 * safely query RBAC and build the user-specific action list.
 *
 * <p>The injected content is plain text (action name + description + example), not tool schemas.
 * The LLM reads it and calls the single {@code call_action} tool to invoke any listed action. This
 * keeps the toolkit's tool list at a constant 1 (call_action) regardless of how many actions exist.
 *
 * <p>This is the <em>first</em> layer of the two-layer permission model. The second layer is the
 * RBAC check inside {@code ActionExecutor.execute} (defense-in-depth against the LLM attempting an
 * action not in its prompt list).
 */
public class RbacActionMiddleware implements MiddlewareBase {

    private final ActionService actionService;

    public RbacActionMiddleware(ActionService actionService) {
        this.actionService = actionService;
    }

    @Override
    public Mono<String> onSystemPrompt(Agent agent, RuntimeContext ctx, String currentPrompt) {
        String userId = ctx != null ? ctx.getUserId() : null;
        if (userId == null || userId.isBlank()) {
            return Mono.just(currentPrompt);
        }
        // Extract recvUserId (botUserId) from gateKey:
        // "direct:openim-channel:<botUserId>:<askUserId>"
        // or from msgContext stored in RuntimeContext.
        String recvUserId = null;
        String gateKey = ctx.get("gateKey");
        if (gateKey != null) {
            // gateKey format from OpenImChannel: "direct:openim-channel:<botUserId>:<askUserId>"
            // Extract the botUserId (3rd segment after splitting by ":")
            String[] parts = gateKey.split(":");
            if (parts.length >= 3) {
                recvUserId = parts[2];
            }
        }

        final String finalRecvUserId = recvUserId;
        return Mono.fromCallable(() -> actionService.listAllowedActions(userId, finalRecvUserId))
                .subscribeOn(Schedulers.boundedElastic())
                .map(
                        actions -> {
                            if (actions.isEmpty()) {
                                return currentPrompt;
                            }
                            return currentPrompt + buildActionSection(actions);
                        })
                .onErrorResume(
                        e -> {
                            // RBAC query failure must not break the call — keep the original
                            // prompt.
                            return Mono.just(currentPrompt);
                        });
    }

    /** Formats the action list as a plain-text section appended to the system prompt. */
    private String buildActionSection(List<ActionMeta> actions) {
        StringBuilder sb = new StringBuilder("\n\n## 你可以调用以下操作\n");
        sb.append("使用 call_action 工具调用，传入 action_name 和 input（JSON 格式）。\n");
        sb.append("重要：input 必须严格参照各操作的示例格式\n\n");
        for (ActionMeta a : actions) {
            sb.append("### ").append(a.actionId()).append("\n");
            sb.append(a.description());
            if (a.inputExample() != null && !a.inputExample().isBlank()) {
                sb.append("\n示例 input: ").append(a.inputExample());
            }
            sb.append("\n\n");
        }
        sb.append("注意：list_conversations、read_conversation、send_card 是独立工具，直接调用即可，");
        sb.append("不要通过 call_action 调用。\n");
        sb.append("重要：每个操作在收到结果后不要无意义地重复调用。\n");
        sb.append("例外（关键）：高危操作（hitl_pending 为 true）必须重调。流程是：第一次调用会被拦截并要求确认；");
        sb.append("你发卡片让用户确认，用户在卡片上点确认后，你必须用与第一次完全相同的 action_name 和参数");
        sb.append("再次调用 call_action —— 只有这次重调才会真正执行。这是系统设计，不是重复，切勿跳过。\n");
        return sb.toString();
    }
}
