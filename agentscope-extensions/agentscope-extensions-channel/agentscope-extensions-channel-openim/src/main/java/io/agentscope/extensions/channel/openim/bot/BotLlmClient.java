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
import io.agentscope.core.model.ChatResponse;
import io.agentscope.extensions.model.openai.OpenAIChatModel;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Single-turn LLM client for normal bots. Uses {@link OpenAIChatModel} (OpenAI-compatible) to call
 * the bot's configured endpoint with the bot's own model/apiKey/systemPrompt. No memory, no tools.
 *
 * <p>Model instances are cached per bot and invalidated when the {@link BotLlmConfigStore} version
 * bumps (i.e. a refresh detected config changes).
 */
public class BotLlmClient {

    private static final Logger log = LoggerFactory.getLogger(BotLlmClient.class);

    private final BotLlmConfigStore configStore;

    /** Cache key → OpenAIChatModel. Keyed by config fingerprint (botId + endpoint + model + key). */
    private final Map<String, OpenAIChatModel> modelCache = new ConcurrentHashMap<>();

    // Initialized to the store's version at construction time so the first call doesn't
    // unnecessarily clear the (empty) cache. Subsequent bumps are detected naturally.
    private volatile long cachedVersion;

    public BotLlmClient(BotLlmConfigStore configStore) {
        this.configStore = configStore;
        this.cachedVersion = configStore.version();
    }

    /**
     * Calls the bot's configured LLM for a single-turn reply.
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
        OpenAIChatModel model = getOrCreateModel(botId, cfg);
        List<Msg> messages = new ArrayList<>(2);
        if (cfg.systemPrompt() != null && !cfg.systemPrompt().isEmpty()) {
            messages.add(new SystemMessage(cfg.systemPrompt()));
        }
        messages.add(new UserMessage(question));
        ChatResponse resp = model.stream(messages, null, null).blockLast();
        if (resp == null || resp.getContent() == null) {
            return null;
        }
        return extractText(resp.getContent());
    }

    private OpenAIChatModel getOrCreateModel(
            String botId, MongoBotLlmConfigStore.BotLlmConfig cfg) {
        invalidateIfStale();
        String key = fingerprint(botId, cfg);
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

    private static OpenAIChatModel buildModel(MongoBotLlmConfigStore.BotLlmConfig cfg) {
        return OpenAIChatModel.builder()
                .apiKey(cfg.apiKey())
                .modelName(cfg.model())
                .baseUrl(cfg.endpoint())
                .stream(false) // single-turn, non-streaming
                .build();
    }

    private static String fingerprint(String botId, MongoBotLlmConfigStore.BotLlmConfig cfg) {
        return botId + "|" + cfg.endpoint() + "|" + cfg.model() + "|" + cfg.apiKey();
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
