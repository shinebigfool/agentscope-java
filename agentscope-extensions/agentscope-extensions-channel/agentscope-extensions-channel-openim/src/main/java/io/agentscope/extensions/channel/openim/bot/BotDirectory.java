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

import io.agentscope.extensions.channel.openim.constant.AdminRole;
import io.agentscope.extensions.channel.openim.constant.BotType;
import java.time.Duration;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * In-memory bot directory with periodic full refresh. Ported from {@code
 * openim-bot-bridge/internal/botstore.MongoBotStore}.
 *
 * <p>Maintains a single map of {@code userId → BotInfo}. Super bots (level=2) take precedence over
 * normal bots (a level=2 user that also has a bot_llm_config record stays super). On refresh
 * failure the old cache is retained (self-healing).
 */
public class BotDirectory {

    private static final Logger log = LoggerFactory.getLogger(BotDirectory.class);

    private final MongoBotDirectoryStore mongoStore;
    private final MongoBotLlmConfigStore llmConfigStore;
    private volatile Map<String, BotInfo> cache = new HashMap<>();

    private final AtomicBoolean running = new AtomicBoolean(false);
    private ScheduledExecutorService scheduler;

    public BotDirectory(MongoBotDirectoryStore mongoStore, MongoBotLlmConfigStore llmConfigStore) {
        this.mongoStore = mongoStore;
        this.llmConfigStore = llmConfigStore;
    }

    /** A resolved bot identity. */
    public record BotInfo(String botUserId, String nickname, BotType botType, AdminRole adminRole) {

        public boolean isSuper() {
            return botType == BotType.SUPER;
        }
    }

    /** Returns the bot info for the given userId, or empty if it is not a bot. */
    public Optional<BotInfo> getBot(String userId) {
        if (userId == null || userId.isEmpty()) {
            return Optional.empty();
        }
        return Optional.ofNullable(cache.get(userId));
    }

    /** Convenience: is this userId a known bot? */
    public boolean isBot(String userId) {
        return getBot(userId).isPresent();
    }

    /**
     * Full refresh: reloads super bots and normal bot ids from Mongo, rebuilds the cache. On
     * failure the old cache is kept.
     */
    public void refresh() {
        try {
            Map<String, BotInfo> newCache = new HashMap<>();

            // 1) Super bots (level=2) — take precedence.
            List<MongoBotDirectoryStore.SuperBotRecord> superBots = mongoStore.findSuperBots();
            for (MongoBotDirectoryStore.SuperBotRecord sb : superBots) {
                newCache.put(
                        sb.userId(),
                        new BotInfo(
                                sb.userId(),
                                sb.nickname(),
                                BotType.SUPER,
                                AdminRole.fromNickname(sb.nickname())));
            }
            int superCount = newCache.size();

            // 2) Normal bots (have bot_llm_config) — skip if already super.
            Set<String> normalIds = mongoStore.findNormalBotIds();
            // Look up nicknames from llmConfigStore is not possible (config table has no nickname);
            // normal bots get a null nickname (unused in reply path — botNickname comes from
            // OpenImChannelProperties or could be fetched per-message; left null for now).
            for (String botId : normalIds) {
                newCache.putIfAbsent(
                        botId, new BotInfo(botId, null, BotType.NORMAL, AdminRole.NONE));
            }

            this.cache = newCache;
            log.info(
                    "bot directory refreshed: {} super, {} normal ({} total)",
                    superCount,
                    normalIds.size() - countIntersection(superBots, normalIds),
                    newCache.size());
        } catch (Exception e) {
            log.warn(
                    "bot directory refresh failed, retaining old cache ({} bots): {}",
                    cache.size(),
                    e.getMessage());
        }
    }

    /** Starts periodic refresh. Call once at startup after the initial {@link #refresh()}. */
    public void startAutoRefresh(Duration interval) {
        if (!running.compareAndSet(false, true)) {
            return;
        }
        scheduler =
                Executors.newSingleThreadScheduledExecutor(
                        r -> {
                            Thread t = new Thread(r, "openim-bot-directory-refresh");
                            t.setDaemon(true);
                            return t;
                        });
        scheduler.scheduleAtFixedRate(
                this::refresh, interval.toMillis(), interval.toMillis(), TimeUnit.MILLISECONDS);
        log.info("bot directory auto-refresh started (interval={}s)", interval.toSeconds());
    }

    /** Stops the periodic refresh. */
    public void stop() {
        if (!running.compareAndSet(true, false)) {
            return;
        }
        if (scheduler != null) {
            scheduler.shutdownNow();
        }
    }

    private static int countIntersection(
            List<MongoBotDirectoryStore.SuperBotRecord> superBots, Set<String> normalIds) {
        int n = 0;
        for (MongoBotDirectoryStore.SuperBotRecord sb : superBots) {
            if (normalIds.contains(sb.userId())) {
                n++;
            }
        }
        return n;
    }
}
