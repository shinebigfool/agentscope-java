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
import io.agentscope.core.model.CachePolicy;
import io.agentscope.core.model.ChatResponse;
import io.agentscope.core.model.Model;
import io.agentscope.core.model.ModelCreationContext;
import io.agentscope.core.model.ModelRegistry;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

import io.agentscope.extensions.channel.openim.model.AgentBinding;
import io.agentscope.extensions.channel.openim.directory.AgentBindingStore;
import io.agentscope.extensions.channel.openim.model.AgentConfig;
import io.agentscope.extensions.channel.openim.directory.AgentConfigStore;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Single-turn LLM client for normal bots. Resolves the model via the agentscope {@link ModelRegistry}
 * SPI, so any provider on the classpath (dashscope / openai / ollama / ...) is supported without code
 * changes here.
 *
 * <p>2026-08-05 refactor: model credentials are now read from {@link AgentConfig} (merged from the
 * former separate model config). The {@link #reply} method resolves the agent_config via
 * {@link AgentBindingStore} + {@link AgentConfigStore}; {@link #chat} accepts model credentials
 * directly (extracted from AgentConfig by the caller).
 *
 * <p>Model instances are cached per <em>credential fingerprint</em> (provider + endpoint + model +
 * key) and invalidated when the {@link AgentConfigStore} version bumps.
 */
public class LlmClient {

    private static final Logger log = LoggerFactory.getLogger(LlmClient.class);

    private final AgentBindingStore bindingStore;
    private final AgentConfigStore configStore;

    /** Cache key → Model. Keyed by credential fingerprint (provider + endpoint + model + key). */
    private final Map<String, Model> modelCache = new ConcurrentHashMap<>();

    public LlmClient(AgentBindingStore bindingStore, AgentConfigStore configStore) {
        this.bindingStore = bindingStore;
        this.configStore = configStore;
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
        Model model = getOrCreateModel(creds);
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

    private Model getOrCreateModel(ModelCredentials creds) {
        String key = fingerprint(creds);
        return modelCache.computeIfAbsent(key, k -> buildModel(creds));
    }

    /** When the config-store cache is refreshed, drop all cached models. */
    public void invalidateCache() {
        modelCache.clear();
    }

    private static Model buildModel(ModelCredentials creds) {
        String provider = normalizeProvider(creds.provider());
        String modelName = trimToNull(creds.model());
        if (provider == null || modelName == null) {
            throw new IllegalArgumentException(
                    "agent config is missing provider or model; provider="
                            + creds.provider()
                            + " model="
                            + modelName);
        }
        String modelId = provider + ":" + modelName;
        ModelCreationContext ctx =
                ModelCreationContext.builder()
                        .apiKey(trimToNull(creds.apiKey()))
                        .baseUrl(normalizeEndpoint(creds.endpoint(), provider))
                        .stream(false)
                        .cachePolicy(CachePolicy.ENABLED)
                        .cacheId(modelId)
                        .build();
        return ModelRegistry.resolve(modelId, ctx);
    }

    private static String normalizeEndpoint(String endpoint, String provider) {
        String ep = trimToNull(endpoint);
        if (ep == null) {
            return null;
        }
        if (ep.contains("compatible-mode") && !provider.equals("openai")) {
            return null;
        }
        if ("ollama".equalsIgnoreCase(provider) && ep.endsWith("/v1")) {
            return ep.substring(0, ep.length() - 3);
        }
        return ep;
    }

    private static String normalizeProvider(String raw) {
        if (raw == null) {
            return null;
        }
        String trimmed = raw.trim().toLowerCase();
        return trimmed.isEmpty() ? null : trimmed;
    }

    private static String trimToNull(String value) {
        if (value == null) {
            return null;
        }
        String trimmed = value.trim();
        return trimmed.isEmpty() ? null : trimmed;
    }

    private static String fingerprint(ModelCredentials creds) {
        return creds.provider()
                + "|"
                + creds.endpoint()
                + "|"
                + creds.model()
                + "|"
                + creds.apiKey();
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

    /**
     * Transport record for model credentials, extracted from AgentConfig. Decouples BotLlmClient's
     * model-resolution logic from the full AgentConfig record.
     */
    public record ModelCredentials(String provider, String model, String endpoint, String apiKey) {}
}
