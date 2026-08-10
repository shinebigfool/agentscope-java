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
package io.agentscope.extensions.channel.openim.gateway;

import io.agentscope.core.model.Model;
import io.agentscope.core.state.AgentStateStore;
import io.agentscope.core.state.InMemoryAgentStateStore;
import io.agentscope.core.state.JsonFileAgentStateStore;
import io.agentscope.core.tool.Toolkit;
import io.agentscope.extensions.channel.openim.OpenImChannelIntegrator;
import io.agentscope.extensions.channel.openim.client.LlmClient;
import io.agentscope.extensions.channel.openim.client.ModelInstallService;
import io.agentscope.extensions.channel.openim.config.OpenImChannelProperties;
import io.agentscope.extensions.channel.openim.directory.AgentBindingStore;
import io.agentscope.extensions.channel.openim.directory.AgentConfigStore;
import io.agentscope.extensions.channel.openim.directory.BotDirectory;
import io.agentscope.extensions.channel.openim.middleware.SystemPromptInjector;
import io.agentscope.extensions.channel.openim.redis.IdempotencyGuard;
import io.agentscope.extensions.channel.openim.redis.RedisStreamInbox;
import io.agentscope.extensions.channel.openim.tool.AdminApiClient;
import io.agentscope.extensions.channel.openim.tool.CallActionTool;
import io.agentscope.extensions.channel.openim.tool.ConversationPullTool;
import io.agentscope.extensions.channel.openim.tool.InstallModelTool;
import io.agentscope.extensions.channel.openim.tool.SendCardTool;
import io.agentscope.extensions.channel.openim.webhook.OpenImServerClient;
import io.agentscope.extensions.model.dashscope.DashScopeChatModel;
import io.agentscope.extensions.mysql.store.JdbcStore;
import io.agentscope.extensions.redis.state.RedisAgentStateStore;
import io.agentscope.harness.agent.HarnessAgent;
import io.agentscope.harness.agent.IsolationScope;
import io.agentscope.harness.agent.filesystem.remote.store.BaseStore;
import io.agentscope.harness.agent.filesystem.spec.LocalFilesystemSpec;
import io.agentscope.harness.agent.filesystem.spec.RemoteFilesystemSpec;
import io.agentscope.harness.agent.gateway.ChannelManager;
import io.agentscope.harness.agent.memory.MemoryConfig;
import io.lettuce.core.RedisClient;
import java.util.Optional;
import javax.sql.DataSource;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnExpression;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * Standalone bootstrap for the OpenIM channel — the slim counterpart to {@code BuilderConfig} +
 * {@code BuilderBootstrap} in agentscope-builder.
 *
 * <p>Assembles exactly the beans that {@link io.agentscope.extensions.channel.openim.config.OpenImChannelAutoConfiguration}
 * cannot supply itself: the {@link Model}, the JDBC-backed {@link BaseStore}, the (optional)
 * {@link AgentStateStore}, the {@link MiniGateway} with its bound {@link HarnessAgent}, and the
 * {@link OpenImChannelIntegrator} that stitches the gateway to the channel.
 *
 * <p>Everything else — Redis inbox, bot directory, LLM client, admin clients, RBAC action service,
 * HITL, system prompt injector, webhook controller — is auto-configured by
 * {@link io.agentscope.extensions.channel.openim.config.OpenImChannelAutoConfiguration} and simply
 * injected here. The condition chain that gates those beans (admin-api.url -> AdminApiClient ->
 * AgentBindingStore/AgentConfigStore/ActionService -> SystemPromptInjector) is honored unchanged,
 * so behavior matches agentscope-builder when admin-api is configured, and degrades identically
 * when it is not.
 *
 * <p>Property prefix is {@code builder.*}, identical to agentscope-builder, so the same deployment
 * config can be shared between the two launch paths.
 */
@Configuration(proxyBeanMethods = false)
public class MiniBootstrap {

    private static final Logger log = LoggerFactory.getLogger(MiniBootstrap.class);

    @Value("${builder.dashscope.api-key:}")
    private String dashscopeApiKey;

    @Value("${builder.dashscope.model-name:qwen-plus}")
    private String dashscopeModelName;

    @Value("${builder.dashscope.stream:true}")
    private boolean dashscopeStream;

    @Value("${builder.memory.model:}")
    private String memoryModel;

    // -----------------------------------------------------------------
    //  Model — created when an api-key is set AND no other Model bean is
    //  present. Skipped when the key is blank so Optional<Model> injection
    //  sites receive Optional.empty() instead of a failing bean.
    // -----------------------------------------------------------------

    /**
     * Creates a {@link DashScopeChatModel} when {@code builder.dashscope.api-key} is configured and
     * no other {@link Model} bean is present.
     */
    @Bean
    @ConditionalOnMissingBean(Model.class)
    @ConditionalOnExpression("'${builder.dashscope.api-key:}' != ''")
    public Model dashscopeModel() {
        log.info("Building DashScopeChatModel: model={}", dashscopeModelName);
        return DashScopeChatModel.builder()
                .apiKey(dashscopeApiKey)
                .modelName(dashscopeModelName)
                .stream(dashscopeStream)
                .build();
    }

    // -----------------------------------------------------------------
    //  BaseStore — reuses the auto-configured Spring DataSource (HikariCP
    //  via spring-boot-starter-data-jpa). JdbcStore creates its own schema.
    // -----------------------------------------------------------------

    /**
     * Default {@link BaseStore} backed by the Spring-managed {@link DataSource}. The schema is
     * auto-created on startup via {@link JdbcStore.Builder#initializeSchema(boolean)}.
     */
    @Bean
    @ConditionalOnMissingBean(BaseStore.class)
    public BaseStore baseStore(DataSource dataSource) {
        log.info("Wiring JdbcStore-backed BaseStore on the Spring DataSource");
        return JdbcStore.builder(dataSource).initializeSchema(true).build();
    }

    // -----------------------------------------------------------------
    //  AgentStateStore — Redis-backed short-term context (survives restarts).
    //  Only active when builder.memory.redis.address is set; otherwise the
    //  gateway falls back to InMemoryAgentStateStore.
    // -----------------------------------------------------------------

    /**
     * Optional Redis-backed {@link AgentStateStore} for persistent short-term context. Activated
     * only when {@code builder.memory.redis.address} is configured.
     */
    @Bean
    @ConditionalOnMissingBean(AgentStateStore.class)
    @ConditionalOnProperty(prefix = "builder.memory.redis", name = "address")
    public AgentStateStore redisAgentStateStore(
            @Value("${builder.memory.redis.address}") String address,
            @Value("${builder.memory.redis.key-prefix:agentscope:session:}") String keyPrefix) {
        log.info("Wiring RedisAgentStateStore (address={}, keyPrefix={})", address, keyPrefix);
        RedisClient client = RedisClient.create(address);
        return RedisAgentStateStore.builder().lettuceClient(client).keyPrefix(keyPrefix).build();
    }

    // -----------------------------------------------------------------
    //  MiniGateway — assembles the HarnessAgent and binds it. Mirrors
    //  BuilderConfig.builderBootstrap's agent wiring, minus the builder-only
    //  concerns (ToolNotificationMiddleware, agentscope.json, ChatUiChannel).
    // -----------------------------------------------------------------

    /**
     * Assembles the {@link MiniGateway} with its bound {@link HarnessAgent}.
     *
     * <p>Model is injected as a method parameter (not field {@code @Autowired}) to avoid a
     * circular dependency with {@link #dashscopeModel()} in this same class — same approach as
     * {@code BuilderConfig.builderBootstrap}.
     *
     * @param modelOpt the {@link Model} to use; required — a standalone service fails fast when no
     *     model is configured (set {@code builder.dashscope.api-key})
     * @param baseStore the shared {@link BaseStore} backing every agent's {@code RemoteFilesystem}
     * @param sessionOpt optional distributed {@link AgentStateStore}; when absent, an
     *     {@link InMemoryAgentStateStore} is used and {@link LocalFilesystemSpec} is selected
     * @param systemPromptInjector persona + RBAC action injector; {@code null} when admin-api is
     *     unconfigured (Builder.middleware ignores null — no explicit guard needed)
     * @param callActionTool dynamic action factory tool; {@code null} when admin-api is unconfigured
     * @param openImServerClient OpenIM API client; {@code null} when not auto-configured
     * @param modelInstallService ollama model installer; {@code null} when ollama is unconfigured
     * @param adminApiClient admin-api client; {@code null} when admin-api is unconfigured
     */
    @Bean
    public MiniGateway miniGateway(
            Optional<Model> modelOpt,
            BaseStore baseStore,
            Optional<AgentStateStore> sessionOpt,
            @Autowired(required = false) SystemPromptInjector systemPromptInjector,
            @Autowired(required = false) CallActionTool callActionTool,
            @Autowired(required = false) OpenImServerClient openImServerClient,
            @Autowired(required = false) ModelInstallService modelInstallService,
            @Autowired(required = false) AdminApiClient adminApiClient,
            @Autowired(required = false) AgentConfigStore agentConfigStore,
            @Autowired(required = false) LlmClient llmClient) {
        Model model =
                modelOpt.orElseThrow(
                        () ->
                                new IllegalStateException(
                                        "No Model configured. Set builder.dashscope.api-key in"
                                                + " application.yml or provide a Model bean."));

        AgentStateStore stateStore = sessionOpt.orElseGet(InMemoryAgentStateStore::new);
        if (sessionOpt.isEmpty()) {
            log.warn(
                    "No distributed AgentStateStore bean configured; using InMemoryAgentStateStore."
                        + " Context will be lost on restart. Set builder.memory.redis.address for"
                        + " persistence.");
        }

        // RemoteFilesystemSpec requires a distributed AgentStateStore; when the effective store is
        // local (InMemory/JsonFile), use LocalFilesystemSpec so the harness won't reject the
        // topology at build time.
        boolean localStore = isLocalStateStore(stateStore);
        log.info(
                "Effective AgentStateStore is {} ({}); using {}FilesystemSpec.",
                stateStore.getClass().getSimpleName(),
                localStore ? "local" : "distributed",
                localStore ? "Local" : "Remote");

        HarnessAgent.Builder builder =
                HarnessAgent.builder()
                        .model(model)
                        .agentId("default")
                        .name("default") // name = agentId (CompactionMiddleware path consistency)
                        .stateStore(stateStore)
                        // Persona + RBAC action injection. HarnessAgent.Builder.middleware ignores
                        // null, so no explicit null-guard is required here.
                        .middleware(systemPromptInjector);

        // Memory operations (flush + consolidation) use a lightweight model to avoid consuming the
        // main model's quota. Blank = use the main model.
        if (memoryModel != null && !memoryModel.isBlank()) {
            builder.memory(MemoryConfig.builder().model(memoryModel).build());
            log.info("Memory operations using model: {}", memoryModel);
        }

        if (localStore) {
            builder.filesystem(new LocalFilesystemSpec().isolationScope(IsolationScope.USER));
        } else {
            builder.filesystem(
                    new RemoteFilesystemSpec(baseStore)
                            .isolationScope(IsolationScope.USER)
                            .addSharedPrefix("activity/"));
        }

        // Register tools on the shared agent toolkit. Admin/management actions are seeded into the
        // action table and invoked through call_action (dynamic factory); this keeps the toolkit
        // small (saves context tokens). See BuilderConfig.builderBootstrap for the same wiring.
        if (adminApiClient != null) {
            Toolkit tk = new Toolkit();

            // install_model: special flow (not an admin-api action), only when ollama is
            // configured.
            if (modelInstallService != null) {
                tk.registerAgentTool(new InstallModelTool(modelInstallService, adminApiClient));
            }
            // Conversation pull tools for the secretary agent (cross-conversation read). These stay
            // as direct tools because they use OpenImServerClient (not admin-api) and are
            // high-frequency for the secretary.
            if (openImServerClient != null) {
                tk.registerAgentTool(
                        new ConversationPullTool(openImServerClient, true, adminApiClient));
                tk.registerAgentTool(
                        new ConversationPullTool(openImServerClient, false, adminApiClient));
                // send_card: interactive cards (confirm/form/select).
                tk.registerAgentTool(new SendCardTool(openImServerClient));
            }
            // call_action: single entry point for all external + admin actions.
            if (callActionTool != null) {
                tk.registerTool(callActionTool);
            }
            builder.toolkit(tk);
            int toolCount =
                    (modelInstallService != null ? 1 : 0)
                            + (openImServerClient != null ? 2 : 0)
                            + (callActionTool != null ? 1 : 0);
            log.info("registered {} tools on harness agent (dynamic factory)", toolCount);
        }

        HarnessAgent agent = builder.build();

        MiniGateway gateway = new MiniGateway();
        gateway.bindMainAgent(agent);
        // Wire per-call model override: when an agentConfigId is present in the MsgContext (set by
        // OpenImChannel for use_gateway bots), MiniGateway resolves the config's model credentials
        // and stashes a cached Model in RuntimeContext, overriding the agent's default model.
        // Shares the same ModelResolver as LlmClient so single-turn and gateway paths reuse one cache.
        gateway.setAgentConfigStore(agentConfigStore);
        if (llmClient != null) {
            gateway.setModelResolver(llmClient.modelResolver());
        }
        log.info("MiniGateway initialized with HarnessAgent agentId=default");
        return gateway;
    }

    // -----------------------------------------------------------------
    //  OpenImChannelIntegrator — stitches the gateway to the channel and
    //  starts the durable inbox consumer. Mirrors BuilderConfig's
    //  openimChannelIntegrator bean, substituting MiniGateway for the
    //  builder's internal gateway.
    // -----------------------------------------------------------------

    /**
     * Integrates the OpenIM channel (when {@code builder.channel.openim.enabled=true}) into the
     * {@link MiniGateway}. The auto-configuration supplies the admin client, Redis Stream inbox,
     * idempotency, bot directory, and LLM client beans; this method supplies the gateway and
     * starts the durable consumer.
     */
    @Bean
    @ConditionalOnProperty(
            prefix = "builder.channel.openim",
            name = "enabled",
            havingValue = "true")
    public OpenImChannelIntegrator openimChannelIntegrator(
            MiniGateway miniGateway,
            OpenImChannelProperties props,
            OpenImServerClient adminClient,
            LlmClient llmClient,
            BotDirectory botDirectory,
            @Autowired(required = false) ModelInstallService modelInstallService,
            RedisStreamInbox inbox,
            IdempotencyGuard idempotency,
            @Autowired(required = false) AgentBindingStore agentBindingStore,
            @Autowired(required = false) AgentConfigStore agentConfigStore) {
        OpenImChannelIntegrator integrator =
                new OpenImChannelIntegrator(
                        props,
                        adminClient,
                        llmClient,
                        botDirectory,
                        modelInstallService,
                        inbox,
                        idempotency,
                        agentBindingStore,
                        agentConfigStore);
        integrator.integrate(miniGateway, new ChannelManager());
        return integrator;
    }

    // -----------------------------------------------------------------
    //  Internal helpers
    // -----------------------------------------------------------------

    private static boolean isLocalStateStore(AgentStateStore store) {
        return store instanceof InMemoryAgentStateStore || store instanceof JsonFileAgentStateStore;
    }
}
