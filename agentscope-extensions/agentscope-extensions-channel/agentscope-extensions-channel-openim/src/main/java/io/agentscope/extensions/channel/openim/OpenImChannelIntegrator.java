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
package io.agentscope.extensions.channel.openim;

import io.agentscope.extensions.channel.common.BotLoopGuard;
import io.agentscope.extensions.channel.openim.bot.AgentBindingStore;
import io.agentscope.extensions.channel.openim.bot.AgentConfigStore;
import io.agentscope.extensions.channel.openim.bot.BotDirectory;
import io.agentscope.extensions.channel.openim.bot.BotLlmClient;
import io.agentscope.extensions.channel.openim.bot.BotLlmConfigStore;
import io.agentscope.extensions.channel.openim.client.ModelInstallService;
import io.agentscope.extensions.channel.openim.config.OpenImChannelProperties;
import io.agentscope.extensions.channel.openim.constant.OpenImConstants;
import io.agentscope.extensions.channel.openim.redis.IdempotencyGuard;
import io.agentscope.extensions.channel.openim.redis.OpenImInboxConsumer;
import io.agentscope.extensions.channel.openim.redis.RedisStreamInbox;
import io.agentscope.extensions.channel.openim.webhook.OpenImServerClient;
import io.agentscope.harness.agent.gateway.ChannelManager;
import io.agentscope.harness.agent.gateway.Gateway;
import io.agentscope.harness.agent.gateway.channel.ChannelConfig;
import io.agentscope.harness.agent.gateway.channel.DmScope;
import java.time.Duration;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Helper that host applications call to wire the {@link OpenImChannel} into their gateway.
 *
 * <p>Gateway construction is application-specific (BuilderApp keeps it inside {@code
 * BuilderBootstrap}, standalone apps may use {@code GatewayBootstrap}). This class encapsulates the
 * channel creation + gateway init + consumer startup so each host app only needs one call:
 *
 * <pre>{@code
 * // In a @Bean method that has the gateway available:
 * OpenImChannelIntegrator integrator = new OpenImChannelIntegrator(props, adminClient, inbox, idempotency);
 * OpenImChannel channel = integrator.integrate(gateway, channelManager);
 * // channel is now registered, initialized, and the inbox consumer is running.
 * }</pre>
 */
public class OpenImChannelIntegrator {

    private static final Logger log = LoggerFactory.getLogger(OpenImChannelIntegrator.class);

    private final OpenImChannelProperties props;
    private final OpenImServerClient adminClient;
    private final BotLlmClient botLlmClient;
    private final BotDirectory botDirectory;
    private final ModelInstallService modelInstallService;
    private final RedisStreamInbox inbox;
    private final IdempotencyGuard idempotency;
    // Optional — only set when admin-api is configured (enables (recvID,sendID) binding lookup).
    private final AgentBindingStore agentBindingStore;
    // Optional — agent-config lookup (persona + llm_config reference). null when admin-api is
    // unconfigured; a binding hit then can't resolve a config and falls through to legacy.
    private final AgentConfigStore agentConfigStore;
    // Needed by dispatchByConfig to resolve an agent_config's llm_config_id for model credentials.
    // In practice always wired (BotLlmClient depends on it), but kept nullable for symmetry.
    private final BotLlmConfigStore botLlmConfigStore;
    private OpenImInboxConsumer consumer;

    public OpenImChannelIntegrator(
            OpenImChannelProperties props,
            OpenImServerClient adminClient,
            BotLlmClient botLlmClient,
            BotDirectory botDirectory,
            ModelInstallService modelInstallService,
            RedisStreamInbox inbox,
            IdempotencyGuard idempotency) {
        this(
                props,
                adminClient,
                botLlmClient,
                botDirectory,
                modelInstallService,
                inbox,
                idempotency,
                null,
                null,
                null);
    }

    public OpenImChannelIntegrator(
            OpenImChannelProperties props,
            OpenImServerClient adminClient,
            BotLlmClient botLlmClient,
            BotDirectory botDirectory,
            ModelInstallService modelInstallService,
            RedisStreamInbox inbox,
            IdempotencyGuard idempotency,
            AgentBindingStore agentBindingStore) {
        this(
                props,
                adminClient,
                botLlmClient,
                botDirectory,
                modelInstallService,
                inbox,
                idempotency,
                agentBindingStore,
                null,
                null);
    }

    public OpenImChannelIntegrator(
            OpenImChannelProperties props,
            OpenImServerClient adminClient,
            BotLlmClient botLlmClient,
            BotDirectory botDirectory,
            ModelInstallService modelInstallService,
            RedisStreamInbox inbox,
            IdempotencyGuard idempotency,
            AgentBindingStore agentBindingStore,
            AgentConfigStore agentConfigStore,
            BotLlmConfigStore botLlmConfigStore) {
        this.props = props;
        this.adminClient = adminClient;
        this.botLlmClient = botLlmClient;
        this.botDirectory = botDirectory;
        this.modelInstallService = modelInstallService;
        this.inbox = inbox;
        this.idempotency = idempotency;
        this.agentBindingStore = agentBindingStore;
        this.agentConfigStore = agentConfigStore;
        this.botLlmConfigStore = botLlmConfigStore;
    }

    /**
     * Creates the OpenIM channel, injects the gateway, optionally registers it on the channel
     * manager, and starts the durable inbox consumer.
     *
     * @param gateway the host application's gateway
     * @param channelManager optional; when non-null the channel is registered on it
     * @return the created (and started) channel
     */
    public OpenImChannel integrate(Gateway gateway, ChannelManager channelManager) {
        ChannelConfig config =
                ChannelConfig.builder(OpenImConstants.TYPE)
                        .defaultAgentId(props.getDefaultAgentId())
                        .dmScope(DmScope.PER_PEER)
                        .build();
        OpenImChannel channel =
                new OpenImChannel(
                        OpenImConstants.TYPE,
                        config,
                        adminClient,
                        botLlmClient,
                        botDirectory,
                        modelInstallService,
                        props.getDefaultBotNickname(),
                        agentBindingStore,
                        agentConfigStore,
                        botLlmConfigStore);
        channel.init(gateway);
        // Per-peer loop guard (same BotLoopGuard used by DingTalk/Feishu). Prevents bot-to-bot
        // reply loops via sliding-window throttle (default: 20 events / 60s, then 60s cooldown).
        channel.setBotLoopGuard(new BotLoopGuard());

        if (channelManager != null) {
            channelManager.register(channel);
        }

        // Start the inbox consumer bound to the channel's dispatchTask.
        consumer =
                new OpenImInboxConsumer(
                        inbox,
                        idempotency,
                        channel::dispatchTask,
                        Duration.ofMinutes(props.getRedis().getStaleAfterMinutes()));
        consumer.start();

        log.info("OpenIM channel integrated; apiUrl={} consumerStarted=true", props.getApiUrl());
        return channel;
    }

    /** Stops the inbox consumer. Call on application shutdown. */
    public void stop() {
        if (consumer != null) {
            consumer.stop();
        }
    }
}
