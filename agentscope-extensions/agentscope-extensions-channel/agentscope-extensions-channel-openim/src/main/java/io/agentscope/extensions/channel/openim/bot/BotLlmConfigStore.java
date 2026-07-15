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

import java.time.Duration;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * In-memory cache of normal-bot LLM configs with periodic full refresh. Ported from {@code
 * openim-bot-bridge/internal/llmconfigstore.MongoStore}.
 *
 * <p>On refresh failure the old cache is retained (self-healing). A version counter bumps on each
 * successful refresh so {@link BotLlmClient} can invalidate its model-instance cache.
 */
public class BotLlmConfigStore {

    private static final Logger log = LoggerFactory.getLogger(BotLlmConfigStore.class);

    private final MongoBotLlmConfigStore mongoStore;
    private volatile Map<String, MongoBotLlmConfigStore.BotLlmConfig> cache = Map.of();
    private volatile long version = 0;

    private final AtomicBoolean running = new AtomicBoolean(false);
    private ScheduledExecutorService scheduler;

    public BotLlmConfigStore(MongoBotLlmConfigStore mongoStore) {
        this.mongoStore = mongoStore;
    }

    /** Returns the LLM config for the given bot, or empty if none. */
    public Optional<MongoBotLlmConfigStore.BotLlmConfig> getConfig(String botId) {
        if (botId == null || botId.isEmpty()) {
            return Optional.empty();
        }
        return Optional.ofNullable(cache.get(botId));
    }

    /** Full refresh from Mongo. On failure the old cache is kept. */
    public void refresh() {
        try {
            Map<String, MongoBotLlmConfigStore.BotLlmConfig> loaded = mongoStore.findAll();
            this.cache = loaded;
            this.version++;
            log.info("bot llm config refreshed: {} entries (version={})", loaded.size(), version);
        } catch (Exception e) {
            log.warn("bot llm config refresh failed, retaining old cache: {}", e.getMessage());
        }
    }

    /** Monotonic version, bumped on each successful refresh. Used for model-cache invalidation. */
    public long version() {
        return version;
    }

    /** Starts periodic refresh. */
    public void startAutoRefresh(Duration interval) {
        if (!running.compareAndSet(false, true)) {
            return;
        }
        scheduler =
                Executors.newSingleThreadScheduledExecutor(
                        r -> {
                            Thread t = new Thread(r, "openim-bot-llm-config-refresh");
                            t.setDaemon(true);
                            return t;
                        });
        scheduler.scheduleAtFixedRate(
                this::refresh, interval.toMillis(), interval.toMillis(), TimeUnit.MILLISECONDS);
        log.info("bot llm config auto-refresh started (interval={}s)", interval.toSeconds());
    }

    public void stop() {
        if (!running.compareAndSet(true, false)) {
            return;
        }
        if (scheduler != null) {
            scheduler.shutdownNow();
        }
    }
}
