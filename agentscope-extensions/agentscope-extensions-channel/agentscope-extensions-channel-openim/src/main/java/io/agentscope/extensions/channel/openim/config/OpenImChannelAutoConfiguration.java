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
package io.agentscope.extensions.channel.openim.config;

import com.mongodb.client.MongoClient;
import com.mongodb.client.MongoClients;
import io.agentscope.extensions.channel.openim.bot.ActionService;
import io.agentscope.extensions.channel.openim.bot.AgentBindingStore;
import io.agentscope.extensions.channel.openim.bot.AgentConfigStore;
import io.agentscope.extensions.channel.openim.bot.BotDirectory;
import io.agentscope.extensions.channel.openim.bot.BotLlmClient;
import io.agentscope.extensions.channel.openim.bot.BotLlmConfigStore;
import io.agentscope.extensions.channel.openim.bot.MongoBotDirectoryStore;
import io.agentscope.extensions.channel.openim.bot.MongoBotLlmConfigStore;
import io.agentscope.extensions.channel.openim.client.ModelInstallService;
import io.agentscope.extensions.channel.openim.client.OllamaClient;
import io.agentscope.extensions.channel.openim.middleware.RbacActionMiddleware;
import io.agentscope.extensions.channel.openim.redis.ConfigRefreshSubscriber;
import io.agentscope.extensions.channel.openim.redis.IdempotencyGuard;
import io.agentscope.extensions.channel.openim.redis.RedisStreamInbox;
import io.agentscope.extensions.channel.openim.tool.ActionExecutor;
import io.agentscope.extensions.channel.openim.tool.AdminApiClient;
import io.agentscope.extensions.channel.openim.tool.CallActionTool;
import io.agentscope.extensions.channel.openim.tool.HitlService;
import io.agentscope.extensions.channel.openim.webhook.OpenImServerClient;
import io.agentscope.extensions.channel.openim.webhook.OpenImWebhookController;
import io.lettuce.core.RedisClient;
import io.lettuce.core.api.StatefulRedisConnection;
import java.time.Duration;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.autoconfigure.condition.ConditionalOnBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * Auto-configures the OpenIM channel infrastructure when {@code
 * builder.channel.openim.enabled=true}: Redis connection, durable inbox, idempotency guard, OpenIM
 * admin client, MongoDB-backed bot directory + LLM config store, and the normal-bot LLM client.
 *
 * <p>The {@link io.agentscope.extensions.channel.openim.OpenImChannel} itself (which needs a {@link
 * io.agentscope.harness.agent.gateway.Gateway}) is wired by the host application via {@link
 * io.agentscope.extensions.channel.openim.OpenImChannelIntegrator}.
 */
@Configuration(proxyBeanMethods = false)
@EnableConfigurationProperties(OpenImChannelProperties.class)
@ConditionalOnProperty(prefix = "builder.channel.openim", name = "enabled", havingValue = "true")
public class OpenImChannelAutoConfiguration {

    private static final Logger log = LoggerFactory.getLogger(OpenImChannelAutoConfiguration.class);

    /**
     * Lettuce RedisClient (shared by the normal connection and the Pub/Sub connection).
     */
    @Bean(destroyMethod = "shutdown")
    public RedisClient openimRedisClient(OpenImChannelProperties props) {
        return RedisClient.create(props.getRedis().getAddress());
    }

    /**
     * Shared Lettuce connection for Stream inbox + idempotency (thread-safe).
     */
    @Bean(destroyMethod = "close")
    public StatefulRedisConnection<String, String> openimRedisConnection(RedisClient redisClient) {
        return redisClient.connect();
    }

    @Bean
    public RedisStreamInbox openimRedisStreamInbox(
            StatefulRedisConnection<String, String> conn, OpenImChannelProperties props) {
        OpenImChannelProperties.Redis rc = props.getRedis();
        String consumer = rc.getConsumerName();
        if (consumer == null || consumer.isEmpty()) {
            consumer = "consumer-" + UUID.randomUUID().toString().substring(0, 8);
        }
        RedisStreamInbox inbox =
                new RedisStreamInbox(conn, rc.getStreamKey(), rc.getConsumerGroup(), consumer);
        inbox.ensureGroup();
        return inbox;
    }

    @Bean
    public IdempotencyGuard openimIdempotencyGuard(
            StatefulRedisConnection<String, String> conn, OpenImChannelProperties props) {
        OpenImChannelProperties.Redis rc = props.getRedis();
        return new IdempotencyGuard(
                conn,
                Duration.ofSeconds(rc.getLockTtlSeconds()),
                Duration.ofHours(rc.getDoneTtlHours()));
    }

    @Bean
    public OpenImServerClient openimAdminClient(OpenImChannelProperties props) {
        OpenImServerClient client =
                new OpenImServerClient(
                        props.getApiUrl(),
                        props.getSecret(),
                        props.getAdminUserId(),
                        Duration.ofSeconds(props.getHttpTimeoutSeconds()));
        client.warmUpToken();
        log.info("openim admin token acquired (cached); adminUser={}", props.getAdminUserId());
        return client;
    }

    /**
     * Admin-API client for super-bot tools. Only created when {@code admin-api.url} is configured;
     * otherwise null (super bots run without tools).
     */
    @Bean
    @ConditionalOnProperty(prefix = "builder.channel.openim.admin-api", name = "url")
    public AdminApiClient openimAdminApiClient(OpenImChannelProperties props) {
        OpenImChannelProperties.AdminApi cfg = props.getAdminApi();
        AdminApiClient client =
                new AdminApiClient(cfg.getUrl(), cfg.getToken(), Duration.ofSeconds(30));
        log.info("admin-api client ready; url={}", cfg.getUrl());
        return client;
    }

    // ------------------------------------------------------------------
    //  MongoDB + bot directory (multi-bot support)
    // ------------------------------------------------------------------

    @Bean(destroyMethod = "close")
    public MongoClient openimMongoClient(OpenImChannelProperties props) {
        return MongoClients.create(props.getMongo().getUri());
    }

    @Bean
    public MongoBotDirectoryStore openimMongoBotDirectoryStore(
            MongoClient mongoClient, OpenImChannelProperties props) {
        return new MongoBotDirectoryStore(mongoClient, props.getMongo().getDatabase());
    }

    @Bean
    public MongoBotLlmConfigStore openimMongoBotLlmConfigStore(
            MongoClient mongoClient, OpenImChannelProperties props) {
        return new MongoBotLlmConfigStore(mongoClient, props.getMongo().getDatabase());
    }

    /**
     * The bot directory: loads super bots (level=2) and normal bot ids (bot_llm_config) into memory,
     * refreshed periodically.
     */
    @Bean(destroyMethod = "stop")
    public BotDirectory openimBotDirectory(
            MongoBotDirectoryStore dirStore,
            MongoBotLlmConfigStore llmStore,
            OpenImChannelProperties props) {
        BotDirectory directory = new BotDirectory(dirStore, llmStore);
        directory.refresh();
        Duration interval = Duration.ofMinutes(props.getMongo().getBotRefreshIntervalMinutes());
        directory.startAutoRefresh(interval);
        log.info("bot directory initialized; refreshInterval={}m", interval.toMinutes());
        return directory;
    }

    /**
     * The normal-bot LLM config store, refreshed periodically.
     */
    @Bean(destroyMethod = "stop")
    public BotLlmConfigStore openimBotLlmConfigStore(
            MongoBotLlmConfigStore mongoStore, OpenImChannelProperties props) {
        BotLlmConfigStore store = new BotLlmConfigStore(mongoStore);
        store.refresh();
        Duration interval = Duration.ofMinutes(props.getMongo().getBotRefreshIntervalMinutes());
        store.startAutoRefresh(interval);
        log.info("bot llm config store initialized; refreshInterval={}m", interval.toMinutes());
        return store;
    }

    /**
     * Single-turn LLM client for normal bots (uses their own model/endpoint/key).
     */
    @Bean
    public BotLlmClient openimBotLlmClient(BotLlmConfigStore configStore) {
        return new BotLlmClient(configStore);
    }

    /**
     * Agent-binding resolver for the {@code (recvID, sendID)} composite key (秘书子系统 C1+A1). Only
     * created when admin-api is configured — otherwise {@code OpenImChannel} runs without binding
     * lookup (pure legacy NORMAL/SUPER dispatch), same as before this feature.
     */
    @Bean
    @ConditionalOnBean(AdminApiClient.class)
    public AgentBindingStore openimAgentBindingStore(AdminApiClient adminApiClient) {
        log.info("agent binding store ready (admin-api backed, cached in-process)");
        return new AgentBindingStore(adminApiClient);
    }

    /**
     * Agent-config lookup (persona + llm_config reference) for {@code dispatchByConfig} (秘书子系统
     * C2+A3). Only created when admin-api is configured; otherwise binding hits fall through to
     * legacy dispatch.
     */
    @Bean
    @ConditionalOnBean(AdminApiClient.class)
    public AgentConfigStore openimAgentConfigStore(AdminApiClient adminApiClient) {
        log.info("agent config store ready (admin-api backed, cached in-process)");
        return new AgentConfigStore(adminApiClient);
    }

    // ------------------------------------------------------------------
    //  Dynamic action factory (方案 B: call_action + RBAC middleware)
    // ------------------------------------------------------------------

    /**
     * Action metadata + RBAC resolver for the dynamic factory (cached in-process).
     */
    @Bean
    @ConditionalOnBean(AdminApiClient.class)
    public ActionService openimActionService(AdminApiClient adminApiClient) {
        log.info("action service ready (admin-api backed, cached in-process)");
        return new ActionService(adminApiClient);
    }

    /**
     * HITL confirmation state (Redis-backed). Created only when a Redis connection is available;
     * absent → {@link ActionExecutor} runs without HITL (high-sensitivity actions execute without
     * confirmation, same as pre-HITL behaviour).
     */
    @Bean
    @ConditionalOnBean({AdminApiClient.class, StatefulRedisConnection.class})
    public HitlService openimHitlService(StatefulRedisConnection<String, String> redisConn) {
        log.info(
                "hitl service ready (Redis-backed, sensitivity=high actions require confirmation)");
        return new HitlService(redisConn);
    }

    /**
     * Executes external actions: second-pass RBAC + HITL confirmation + invokes the real HTTP
     * endpoint. When a {@link HitlService} bean exists (Redis available), high-sensitivity actions
     * are intercepted for user confirmation; otherwise they execute directly.
     */
    @Bean
    @ConditionalOnBean(AdminApiClient.class)
    public ActionExecutor openimActionExecutor(
            AdminApiClient adminApiClient, @Autowired(required = false) HitlService hitlService) {
        return new ActionExecutor(adminApiClient, Duration.ofSeconds(30), hitlService);
    }

    /**
     * The single global tool the LLM uses to call any external action.
     */
    @Bean
    @ConditionalOnBean(ActionExecutor.class)
    public CallActionTool openimCallActionTool(ActionExecutor executor) {
        log.info("call_action tool ready (dynamic factory)");
        return new CallActionTool(executor);
    }

    /**
     * Injects the user's allowed action list into the system prompt (first permission layer). Only
     * created when admin-api is configured; absent → no action list in prompt.
     */
    @Bean
    @ConditionalOnBean(ActionService.class)
    public RbacActionMiddleware openimRbacActionMiddleware(ActionService actionService) {
        log.info("rbac action middleware ready (onSystemPrompt injection)");
        return new RbacActionMiddleware(actionService);
    }

    /**
     * Subscribes to the {@code openim:bridge:config-refresh} Pub/Sub channel so that bot directory
     * + llm config changes made via admin-api are picked up instantly (sub-second), instead of
     * waiting up to 5 minutes for the polling fallback. When {@link AgentBindingStore} / {@link
     * AgentConfigStore} are present (admin-api configured), their caches are invalidated on the same
     * signal.
     */
    @Bean(destroyMethod = "stop")
    public ConfigRefreshSubscriber openimConfigRefreshSubscriber(
            RedisClient redisClient,
            BotDirectory botDirectory,
            BotLlmConfigStore llmConfigStore,
            @Autowired(required = false) AgentBindingStore agentBindingStore,
            @Autowired(required = false) AgentConfigStore agentConfigStore,
            @Autowired(required = false) ActionService actionService) {
        ConfigRefreshSubscriber subscriber =
                new ConfigRefreshSubscriber(redisClient, botDirectory, llmConfigStore);
        if (agentBindingStore != null) {
            subscriber.setAgentBindingStore(agentBindingStore);
        }
        if (agentConfigStore != null) {
            subscriber.setAgentConfigStore(agentConfigStore);
        }
        if (actionService != null) {
            subscriber.setActionService(actionService);
        }
        subscriber.start();
        log.info(
                "config refresh subscriber started on channel '{}' (bindingCache={} "
                        + "configCache={})",
                ConfigRefreshSubscriber.REFRESH_CHANNEL,
                agentBindingStore != null,
                agentConfigStore != null);
        return subscriber;
    }

    /**
     * Registers the webhook {@link io.agentscope.extensions.channel.openim.webhook.OpenImWebhookController} as a bean so WebFlux's handler mapping
     * picks up its {@code @PostMapping} routes.
     */
    @Bean
    @ConditionalOnProperty(prefix = "builder.channel.openim.ollama", name = "url")
    public OllamaClient openimOllamaClient(OpenImChannelProperties props) {
        OllamaClient client = new OllamaClient(props.getOllama().getUrl(), Duration.ofSeconds(60));
        log.info("ollama client ready; url={}", props.getOllama().getUrl());
        return client;
    }

    @Bean
    @ConditionalOnBean(OllamaClient.class)
    public ModelInstallService openimModelInstallService(
            OllamaClient ollamaClient,
            OpenImServerClient openimClient,
            AdminApiClient adminApiClient,
            OpenImChannelProperties props,
            StatefulRedisConnection<String, String> redisConn) {
        return new ModelInstallService(
                ollamaClient, openimClient, adminApiClient, props, redisConn);
    }

    @Bean
    public OpenImWebhookController openimWebhookController(
            RedisStreamInbox inbox,
            BotDirectory botDirectory,
            @Autowired(required = false) ModelInstallService modelInstallService) {
        return new OpenImWebhookController(inbox, botDirectory, modelInstallService);
    }
}
