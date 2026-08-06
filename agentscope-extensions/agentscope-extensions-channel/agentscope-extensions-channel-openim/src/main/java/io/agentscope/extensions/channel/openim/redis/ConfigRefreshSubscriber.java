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
package io.agentscope.extensions.channel.openim.redis;

import io.agentscope.extensions.channel.openim.bot.ActionService;
import io.agentscope.extensions.channel.openim.bot.AgentBindingStore;
import io.agentscope.extensions.channel.openim.bot.AgentConfigStore;
import io.agentscope.extensions.channel.openim.bot.BotDirectory;
import io.agentscope.extensions.channel.openim.bot.BotLlmClient;
import io.lettuce.core.RedisClient;
import io.lettuce.core.pubsub.RedisPubSubAdapter;
import io.lettuce.core.pubsub.StatefulRedisPubSubConnection;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Subscribes to the {@code openim:bridge:config-refresh} Redis Pub/Sub channel and refreshes the
 * {@link BotDirectory} when admin-api publishes a notification (after a agent_config or user
 * change).
 *
 * <p>This provides instant config propagation (sub-second), complementing the 5-minute polling
 * fallback that {@link BotDirectory} already runs. When {@link BotLlmClient} is present, its model
 * cache is also invalidated.
 *
 * <p>Channel name matches {@code openim-admin/internal/config.RefreshChan} and bridge's {@code
 * RefreshChan} — all three services must use the same value.
 */
public class ConfigRefreshSubscriber {

    private static final Logger log = LoggerFactory.getLogger(ConfigRefreshSubscriber.class);

    /** Pub/Sub channel — must match admin-api and bridge. */
    public static final String REFRESH_CHANNEL = "openim:bridge:config-refresh";

    private final RedisClient redisClient;
    private final BotDirectory botDirectory;
    // Optional — BotLlmClient model cache invalidation (replaces former BotLlmConfigStore.refresh).
    private BotLlmClient botLlmClient;
    // Optional — only present when admin-api is configured (AgentBindingStore is conditional).
    private AgentBindingStore agentBindingStore;
    // Optional — same condition as agentBindingStore (AgentConfigStore is conditional).
    private AgentConfigStore agentConfigStore;
    // Optional — same condition (ActionService is conditional). Invalidates the action RBAC cache.
    private ActionService actionService;

    private volatile StatefulRedisPubSubConnection<String, String> pubSubConn;

    public ConfigRefreshSubscriber(RedisClient redisClient, BotDirectory botDirectory) {
        this.redisClient = redisClient;
        this.botDirectory = botDirectory;
    }

    /** Optionally attaches the BotLlmClient so its model cache is invalidated on refresh. */
    public void setBotLlmClient(BotLlmClient botLlmClient) {
        this.botLlmClient = botLlmClient;
    }

    /**
     * Optionally attaches the agent-binding store so its cache is also invalidated on a refresh
     * signal. Called by the auto-config only when {@link AgentBindingStore} exists (admin-api
     * configured); otherwise binding lookup isn't enabled and this is never called.
     */
    public void setAgentBindingStore(AgentBindingStore agentBindingStore) {
        this.agentBindingStore = agentBindingStore;
    }

    /** Optionally attaches the action service so its RBAC cache is invalidated on refresh. */
    public void setActionService(ActionService actionService) {
        this.actionService = actionService;
    }

    /**
     * Optionally attaches the agent-config store so its cache is also invalidated on a refresh
     * signal. Same conditional as {@link #setAgentBindingStore}.
     */
    public void setAgentConfigStore(AgentConfigStore agentConfigStore) {
        this.agentConfigStore = agentConfigStore;
    }

    /** Starts listening on the refresh channel. Idempotent. */
    public void start() {
        pubSubConn = redisClient.connectPubSub();
        pubSubConn.addListener(
                new RedisPubSubAdapter<>() {
                    @Override
                    public void message(String channel, String message) {
                        if (REFRESH_CHANNEL.equals(channel)) {
                            log.info(
                                    "config refresh signal received; refreshing bot directory + llm"
                                            + " config");
                            refreshAll();
                        }
                    }
                });
        pubSubConn.sync().subscribe(REFRESH_CHANNEL);
        log.info("config refresh subscriber started on channel '{}'", REFRESH_CHANNEL);
    }

    /** Stops listening. Idempotent. */
    public void stop() {
        if (pubSubConn != null) {
            pubSubConn.close();
            pubSubConn = null;
        }
    }

    /** Refreshes all attached stores; a failure in one does not block the others. */
    private void refreshAll() {
        try {
            botDirectory.refresh();
        } catch (Exception e) {
            log.warn("bot directory refresh failed (pub/sub): {}", e.getMessage());
        }
        if (botLlmClient != null) {
            try {
                botLlmClient.invalidateCache();
            } catch (Exception e) {
                log.warn("bot llm client cache invalidate failed (pub/sub): {}", e.getMessage());
            }
        }
        if (agentBindingStore != null) {
            try {
                agentBindingStore.invalidateAll();
            } catch (Exception e) {
                log.warn("agent binding cache invalidate failed (pub/sub): {}", e.getMessage());
            }
        }
        if (agentConfigStore != null) {
            try {
                agentConfigStore.invalidateAll();
            } catch (Exception e) {
                log.warn("agent config cache invalidate failed (pub/sub): {}", e.getMessage());
            }
        }
        if (actionService != null) {
            try {
                actionService.invalidateAll();
            } catch (Exception e) {
                log.warn("action service cache invalidate failed (pub/sub): {}", e.getMessage());
            }
        }
    }
}
