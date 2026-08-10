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
package io.agentscope.extensions.channel.openim.client;

import io.agentscope.core.message.ContentBlock;
import io.agentscope.core.message.Msg;
import io.agentscope.core.message.SystemMessage;
import io.agentscope.core.message.TextBlock;
import io.agentscope.core.message.UserMessage;
import io.agentscope.core.model.ChatResponse;
import io.agentscope.core.model.Model;
import io.agentscope.extensions.channel.openim.directory.AgentBindingStore;
import io.agentscope.extensions.channel.openim.directory.AgentConfigStore;
import io.agentscope.extensions.channel.openim.model.AgentBinding;
import io.agentscope.extensions.channel.openim.model.AgentConfig;
import java.util.ArrayList;
import java.util.List;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Single-turn LLM client for normal bots. Resolves the model via the shared {@link ModelResolver}
 * (which in turn delegates to the agentscope {@link io.agentscope.core.model.ModelRegistry} SPI),
 * so any provider on the classpath (dashscope / openai / ollama / ...) is supported without code
 * changes here.
 *
 * <p>2026-08-05 refactor: model credentials are now read from {@link AgentConfig} (merged from the
 * former separate model config). The {@link #reply} method resolves the agent_config via
 * {@link AgentBindingStore} + {@link AgentConfigStore}; {@link #chat} accepts model credentials
 * directly (extracted from AgentConfig by the caller).
 *
 * <p>2026-08-10 refactor: model caching/resolution logic extracted into {@link ModelResolver},
 * shared with the gateway path ({@code MiniGateway}) so that both single-turn and gateway paths
 * reuse the same cached {@code Model} instances for identical credentials.
 */
public class LlmClient {

    private static final Logger log = LoggerFactory.getLogger(LlmClient.class);

    private final AgentBindingStore bindingStore;
    private final AgentConfigStore configStore;
    private final ModelResolver modelResolver;

    public LlmClient(AgentBindingStore bindingStore, AgentConfigStore configStore) {
        this(bindingStore, configStore, new ModelResolver());
    }

    /** Package-private constructor for sharing an existing {@link ModelResolver} (e.g. with MiniGateway). */
    LlmClient(AgentBindingStore bindingStore, AgentConfigStore configStore, ModelResolver modelResolver) {
        this.bindingStore = bindingStore;
        this.configStore = configStore;
        this.modelResolver = modelResolver;
    }

    /** Returns the shared {@link ModelResolver} so callers (e.g. MiniBootstrap) can inject it elsewhere. */
    public ModelResolver modelResolver() {
        return modelResolver;
    }

    /**
     * Calls the bot's configured LLM for a single-turn reply, using the agent_config's {@code
     * persona_prompt} (single-turn mode).
     *
     * @param botUserId the normal bot's userId
     * @param question the user's text
     * @return the LLM's reply text, or {@code null} if no config or the call produced no text
     */
    public String reply(String botUserId, String question) {
        AgentConfig ac = resolveAgentConfig(botUserId);
        if (ac == null || !ac.hasModelConfig()) {
            log.warn(
                    "no agent config with model credentials for normal bot {}; skipping reply",
                    botUserId);
            return null;
        }
        return chat(fromAgentConfig(ac), ac.personaPrompt(), question);
    }

    /**
     * Single-turn LLM reply with explicit model credentials and system prompt. Used by {@code
     * dispatchByConfig} to apply an agent_config persona on top of the config's own model credentials.
     *
     * @param creds the model credentials (provider/model/endpoint/apiKey) — extracted from AgentConfig
     * @param systemPrompt the persona prompt; null/empty omits it
     * @param question the user's text
     * @return the LLM's reply text, or {@code null} if the call produced no text
     */
    public String chat(ModelCredentials creds, String systemPrompt, String question) {
        Model model = modelResolver.resolve(creds);
        List<Msg> messages = new ArrayList<>(2);
        if (systemPrompt != null && !systemPrompt.isEmpty()) {
            messages.add(new SystemMessage(systemPrompt));
        }
        messages.add(new UserMessage(question));
        ChatResponse resp = model.stream(messages, null, null).blockLast();
        if (resp == null || resp.getContent() == null) {
            return null;
        }
        return extractText(resp.getContent());
    }

    /** Resolve agent_config for a bot user_id via binding (recv=user_id, send=*). */
    private AgentConfig resolveAgentConfig(String botUserId) {
        if (bindingStore == null || configStore == null) {
            return null;
        }
        AgentBinding binding = bindingStore.resolve(botUserId, "*");
        if (binding == null) {
            return null;
        }
        return configStore.getConfig(binding.agentConfigId());
    }

    /** Extract model credentials from an AgentConfig into the transport record. */
    public static ModelCredentials fromAgentConfig(AgentConfig ac) {
        return new ModelCredentials(ac.provider(), ac.model(), ac.endpoint(), ac.apiKey());
    }

    /** When the config-store cache is refreshed, drop all cached models. */
    public void invalidateCache() {
        modelResolver.invalidateCache();
    }

    private static String extractText(List<ContentBlock> content) {
        StringBuilder sb = new StringBuilder();
        for (ContentBlock b : content) {
            if (b instanceof TextBlock tb) {
                sb.append(tb.getText());
            }
        }
        return sb.toString();
    }
}
