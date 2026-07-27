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
package io.agentscope.extensions.channel.openim.bot;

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
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Single-turn LLM client for normal bots. Resolves the model via the agentscope {@link ModelRegistry}
 * SPI, so any provider on the classpath (dashscope / openai / anthropic / gemini / ollama / ...) is
 * supported without code changes here. The bot's config {@code provider} + {@code model} are joined
 * into a SPI model id ({@code "<provider>:<model>"}); {@code apiKey} / {@code endpoint} flow through
 * {@link ModelCreationContext}. Uses the bot's own model/apiKey/systemPrompt. No memory, no tools.
 *
 * <p>Model instances are cached per <em>credential fingerprint</em> (provider + endpoint + model +
 * key) and invalidated when the {@link BotLlmConfigStore} version bumps (i.e. a refresh detected
 * config changes). The same llm_config referenced by multiple agent bindings shares one cached
 * Model instance.
 *
 * <p>Two entry points share the model-resolution logic:
 *
 * <ul>
 *   <li>{@link #reply(String, String)} — normal-bot path, uses the bot's own {@code system_prompt}.
 *   <li>{@link #chat(MongoBotLlmConfigStore.BotLlmConfig, String, String)} — agent-config path
 *       (dispatchByConfig), takes the system prompt as a parameter (the agent_config persona).
 * </ul>
 */
public class BotLlmClient {

    private static final Logger log = LoggerFactory.getLogger(BotLlmClient.class);

    private final BotLlmConfigStore configStore;

    /** Cache key → Model. Keyed by credential fingerprint (provider + endpoint + model + key). */
    private final Map<String, Model> modelCache = new ConcurrentHashMap<>();

    // Initialized to the store's version at construction time so the first call doesn't
    // unnecessarily clear the (empty) cache. Subsequent bumps are detected naturally.
    private volatile long cachedVersion;

    public BotLlmClient(BotLlmConfigStore configStore) {
        this.configStore = configStore;
        this.cachedVersion = configStore.version();
    }

    /**
     * Calls the bot's configured LLM for a single-turn reply, using the bot's own {@code
     * system_prompt} from its bot_llm_config.
     *
     * @param botId the normal bot's userId
     * @param question the user's text
     * @return the LLM's reply text, or {@code null} if the bot has no config or the call produced
     *     no text
     */
    public String reply(String botId, String question) {
        MongoBotLlmConfigStore.BotLlmConfig cfg = configStore.getConfig(botId).orElse(null);
        if (cfg == null) {
            log.warn("no llm config for normal bot {}; skipping reply", botId);
            return null;
        }
        return chat(cfg, cfg.systemPrompt(), question);
    }

    /**
     * Single-turn LLM reply with an explicit system prompt. Used by {@code dispatchByConfig} to
     * apply an agent_config persona on top of a referenced bot_llm_config's model credentials.
     * Model resolution/caching is shared with {@link #reply(String, String)}.
     *
     * @param cfg the model credentials (provider/model/endpoint/apiKey) — typically looked up via
     *     {@code BotLlmConfigStore.getConfig(agentConfig.llmConfigId())}
     * @param systemPrompt the persona/system prompt (from agent_config); null/empty omits it
     * @param question the user's text
     * @return the LLM's reply text, or {@code null} if the call produced no text
     */
    public String chat(
            MongoBotLlmConfigStore.BotLlmConfig cfg, String systemPrompt, String question) {
        Model model = getOrCreateModel(cfg);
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

    private Model getOrCreateModel(MongoBotLlmConfigStore.BotLlmConfig cfg) {
        invalidateIfStale();
        String key = fingerprint(cfg);
        return modelCache.computeIfAbsent(key, k -> buildModel(cfg));
    }

    /** When the config-store version changes, drop all cached models (configs may have changed). */
    private void invalidateIfStale() {
        long current = configStore.version();
        if (current != cachedVersion) {
            modelCache.clear();
            cachedVersion = current;
        }
    }

    /**
     * Builds the model via {@link ModelRegistry} SPI dispatch.
     *
     * <p>The bot config's {@code provider} + {@code model} are joined into a SPI model id of the form
     * {@code "<provider>:<model>"} (e.g. {@code "dashscope:qwen-turbo"}, {@code "ollama:qwen2.5"}).
     * The first SPI provider whose {@code supports(modelId)} matches is selected, so adding a new
     * provider only requires putting its extension jar on the classpath — no code change here. This
     * includes ollama: the {@code agentscope-extensions-model-ollama} jar provides the SPI provider;
     * there is no ollama-specific branch in this client.
     */
    private static Model buildModel(MongoBotLlmConfigStore.BotLlmConfig cfg) {
        String provider = normalizeProvider(cfg.provider());
        String modelName = trimToNull(cfg.model());
        if (provider == null || modelName == null) {
            throw new IllegalArgumentException(
                    "bot llm config is missing provider or model; provider="
                            + cfg.provider()
                            + " model="
                            + modelName);
        }
        String modelId = provider + ":" + modelName;
        ModelCreationContext ctx =
                ModelCreationContext.builder()
                        .apiKey(trimToNull(cfg.apiKey()))
                        .baseUrl(normalizeEndpoint(cfg, provider))
                        .stream(false)
                        .cachePolicy(CachePolicy.ENABLED)
                        .cacheId(modelId)
                        .build();
        return ModelRegistry.resolve(modelId, ctx);
    }

    /**
     * Picks the endpoint to pass to the provider.
     *
     * <p>The {@code endpoint} field in mongo historically stores the DashScope <em>OpenAI-compatible
     * mode</em> URL ({@code .../compatible-mode/v1}). That URL is only valid for the {@code openai}
     * provider; feeding it to a native SDK (e.g. {@code dashscope}) makes the SDK append its native
     * API path and yields HTTP 404. To stay backward-compatible without requiring a data migration,
     * we drop the endpoint whenever it looks like a compatible-mode URL and the provider is not
     * {@code openai}; the native SDK then falls back to its built-in default base URL.
     *
     * <p>Similarly, ollama endpoints historically carry a trailing {@code /v1} (because ollama bots
     * used to be served by the OpenAI-compatible {@code OpenAIChatModel}, whose path is {@code
     * /v1/chat/completions}). Now that ollama is resolved via the SPI {@code OllamaChatModel}, which
     * hits the native {@code /api/chat}, the trailing {@code /v1} must be stripped — otherwise the
     * client builds {@code .../v1/api/chat} and Ollama returns 404. This lets existing {@code
     * bot_llm_config} records with {@code .../v1} endpoints keep working unchanged.
     */
    private static String normalizeEndpoint(
            MongoBotLlmConfigStore.BotLlmConfig cfg, String provider) {
        String endpoint = trimToNull(cfg.endpoint());
        if (endpoint == null) {
            return null;
        }
        if (endpoint.contains("compatible-mode") && !provider.equals("openai")) {
            // compatible-mode URL is OpenAI-protocol only; let the native SDK use its default.
            return null;
        }
        if ("ollama".equalsIgnoreCase(provider) && endpoint.endsWith("/v1")) {
            // Ollama native API (/api/chat) lives at the root; strip the OpenAI-style /v1 suffix.
            return endpoint.substring(0, endpoint.length() - 3);
        }
        return endpoint;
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

    private static String fingerprint(MongoBotLlmConfigStore.BotLlmConfig cfg) {
        return cfg.provider() + "|" + cfg.endpoint() + "|" + cfg.model() + "|" + cfg.apiKey();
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
