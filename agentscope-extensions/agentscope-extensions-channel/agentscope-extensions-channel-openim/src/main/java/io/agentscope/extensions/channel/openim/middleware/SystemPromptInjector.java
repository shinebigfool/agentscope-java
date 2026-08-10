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
import io.agentscope.extensions.channel.openim.directory.ActionService;
import io.agentscope.extensions.channel.openim.directory.AgentBindingStore;
import io.agentscope.extensions.channel.openim.directory.AgentConfigStore;
import io.agentscope.extensions.channel.openim.model.ActionMeta;
import io.agentscope.extensions.channel.openim.model.AgentBinding;
import io.agentscope.extensions.channel.openim.model.AgentConfig;
import java.util.List;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;

/**
 * Injects persona + universal rules + user info + action list into the system prompt.
 *
 * <p>All injected content goes into the system prompt (via {@code onSystemPrompt}), NOT into the
 * conversation context. This means it is not stored in Redis and does not inflate the context
 * window on each turn — a significant saving for multi-turn conversations.
 *
 * <p>Four things are injected per call:
 * <ol>
 *   <li><b>Persona</b> — from {@code agent_config.persona_prompt}, resolved via agent_binding for
 *       the bot that received the message.
 *   <li><b>Universal rules</b> — loop prevention, card usage, HITL flow (static, shared by all).
 *   <li><b>User info</b> — the current user's ID (for tools that need owner_user_id).
 *   <li><b>Action list</b> — the user's allowed actions with descriptions + examples (RBAC filtered).
 * </ol>
 *
 * <p>The bot's userId is extracted from the gateKey stored in RuntimeContext. The gateKey format
 * for OpenIM DM is {@code "direct:openim-channel:<botUserId>:<askUserId>"}.
 */
public class SystemPromptInjector implements MiddlewareBase {

    private static final Logger log = LoggerFactory.getLogger(SystemPromptInjector.class);

    private final ActionService actionService;
    private final AgentBindingStore bindingStore;
    private final AgentConfigStore configStore;

    /** Universal rules shared by all bots. Kept concise to minimize token overhead. */
    private static final String UNIVERSAL_RULES =
            "\n\n---\n\n通用规则：\n"
                    + "- 闲聊时直接回复，不调工具。\n"
                    + "- 需要用户提供多个字段时用 send_card 发 form 表单。"
                    + "需要确认时用 confirm 卡片。发卡片后等待用户提交，绝不编造数据。\n"
                    + "- 高危操作流程：① 先调 call_action → ② 返回 hitl_pending 时发确认卡片 → "
                    + "③ 用户确认后用相同参数重调 call_action。"
                    + "系统不会自动执行，重调是唯一让操作执行的方式。\n"
                    + "- 不在回复末尾反问引导性语句（避免诱导循环）。"
                    + "收到确认/通知/感谢等不需要回复。";

    public SystemPromptInjector(
            ActionService actionService,
            AgentBindingStore bindingStore,
            AgentConfigStore configStore) {
        this.actionService = actionService;
        this.bindingStore = bindingStore;
        this.configStore = configStore;
    }

    @Override
    public Mono<String> onSystemPrompt(Agent agent, RuntimeContext ctx, String currentPrompt) {
        String userId = ctx != null ? ctx.getUserId() : null;
        if (userId == null || userId.isBlank()) {
            return Mono.just(currentPrompt);
        }

        // Extract botUserId from gateKey. The gateKey (canonicalKey) format for OpenIM DM is:
        // "openim:<botUserId>|r:<askUserId>|x:agentId=main"
        // channel = "openim:" + botUserId, so botUserId is between "openim:" and "|".
        String botUserId = null;
        String gateKey = ctx.get("gateKey");
        if (gateKey != null) {
            int pipeIdx = gateKey.indexOf("|");
            String channelPart = pipeIdx > 0 ? gateKey.substring(0, pipeIdx) : gateKey;
            // channelPart = "openim:<botUserId>"
            int colonIdx = channelPart.indexOf(":");
            if (colonIdx >= 0 && colonIdx < channelPart.length() - 1) {
                botUserId = channelPart.substring(colonIdx + 1);
            }
        }

        final String finalBotUserId = botUserId;
        return Mono.fromCallable(() -> actionService.listAllowedActions(userId, finalBotUserId))
                .subscribeOn(Schedulers.boundedElastic())
                .map(
                        actions -> {
                            StringBuilder sb = new StringBuilder(currentPrompt);

                            // ① Persona (from agent_config via binding)
                            String persona = resolvePersona(finalBotUserId);
                            if (persona != null && !persona.isBlank()) {
                                sb.append("\n\n").append(persona);
                            }

                            // ② Universal rules
                            sb.append(UNIVERSAL_RULES);

                            // ③ User info
                            sb.append("\n\n当前用户ID：").append(userId);

                            // ④ Action list (RBAC filtered)
                            if (!actions.isEmpty()) {
                                sb.append(buildActionSection(actions));
                            }

                            return sb.toString();
                        })
                .onErrorResume(e -> Mono.just(currentPrompt));
    }

    /** Resolve persona_prompt for the bot via agent_binding → agent_config (cached). */
    private String resolvePersona(String botUserId) {
        if (bindingStore == null || configStore == null || botUserId == null) {
            return null;
        }
        try {
            AgentBinding binding = bindingStore.resolve(botUserId, "*");
            if (binding == null) {
                return null;
            }
            AgentConfig ac = configStore.getConfig(binding.agentConfigId());
            return ac != null ? ac.personaPrompt() : null;
        } catch (Exception e) {
            log.debug("resolvePersona failed for bot={}: {}", botUserId, e.getMessage());
            return null;
        }
    }

    /** Formats the action list as a plain-text section. */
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
        sb.append("注意：list_conversations、read_conversation、send_card 是独立工具，");
        sb.append("直接调用即可，不要通过 call_action 调用。\n");
        sb.append("重要：你只能调用上面列出的操作。不在列表里的操作你没有权限，");
        sb.append("不要尝试调用，直接告知用户需要什么权限。\n");
        sb.append("重要：每个操作在收到结果后不要无意义地重复调用。\n");
        sb.append("例外：高危操作（hitl_pending 为 true）必须重调。");
        return sb.toString();
    }
}
