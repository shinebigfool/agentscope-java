/*
 * Copyright 2024-2026 the original author or authors.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *      http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package io.agentscope.builder.web.config;

import io.agentscope.builder.runtime.BuilderBootstrap;
import io.agentscope.builder.runtime.config.ChannelConfigEntry;
import io.agentscope.builder.web.toolbus.ToolEventBus;
import io.agentscope.builder.web.toolbus.ToolNotificationMiddleware;
import io.agentscope.core.model.Model;
import io.agentscope.core.state.AgentStateStore;
import io.agentscope.core.state.InMemoryAgentStateStore;
import io.agentscope.core.state.JsonFileAgentStateStore;
import io.agentscope.core.tool.Toolkit;
import io.agentscope.extensions.channel.openim.OpenImChannelIntegrator;
import io.agentscope.extensions.channel.openim.directory.AgentBindingStore;
import io.agentscope.extensions.channel.openim.directory.AgentConfigStore;
import io.agentscope.extensions.channel.openim.directory.BotDirectory;
import io.agentscope.extensions.channel.openim.client.LlmClient;
import io.agentscope.extensions.channel.openim.client.ModelInstallService;
import io.agentscope.extensions.channel.openim.config.OpenImChannelProperties;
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
import io.agentscope.harness.agent.IsolationScope;
import io.agentscope.harness.agent.filesystem.remote.store.BaseStore;
import io.agentscope.harness.agent.filesystem.spec.LocalFilesystemSpec;
import io.agentscope.harness.agent.filesystem.spec.RemoteFilesystemSpec;
import io.agentscope.harness.agent.gateway.channel.ChannelConfig;
import io.agentscope.harness.agent.gateway.channel.DmScope;
import io.agentscope.harness.agent.gateway.channel.chatui.ChatUiChannel;
import io.agentscope.harness.agent.memory.MemoryConfig;
import io.lettuce.core.RedisClient;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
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
 * Spring Boot configuration for the agentscope-builder web module.
 *
 * <p>Assembles a {@link BuilderBootstrap} from {@code .agentscope/agentscope.json} in the working
 * directory (defaults to {@code builder.workspace}), then registers a {@link ChatUiChannel} with
 * {@link DmScope#PER_PEER} so each authenticated user gets an isolated agent session and namespace.
 *
 * <h2>Property prefix</h2>
 *
 * <p>All config keys live under {@code builder.*}. The legacy {@code claw.*} prefix is honored as
 * a fallback so existing deployments keep working; new properties should use {@code builder.*}.
 *
 * <h2>Filesystem topology</h2>
 *
 * <p>Builder is a multi-tenant distributed deployable, so every {@link
 * io.agentscope.harness.agent.HarnessAgent} (the global main agent and every user-custom agent)
 * runs with a {@link RemoteFilesystemSpec} composite filesystem: the per-pod
 * {@code LocalFilesystem} only carries shared/read-only template content, while the {@code
 * memory/}, {@code MEMORY.md}, {@code sessions/}, {@code tasks/}, {@code skills/} and {@code
 * subagents/} routes are persisted through a {@link BaseStore}-backed {@code RemoteFilesystem}
 * shared across pods. The {@link BaseStore} bean is therefore <em>required</em> — operators must
 * provide one (e.g. SQLite/JDBC/Redis-backed); a missing bean fails context refresh fast with a
 * clear message.
 *
 * <h2>Model wiring (priority order)</h2>
 *
 * <ol>
 *   <li>If a {@link Model} Spring Bean is already present (provided by another
 *       {@code @Configuration}), it is used as-is.
 *   <li>Otherwise, if {@code builder.dashscope.api-key} (or {@code claw.dashscope.api-key}) is set,
 *       a {@link DashScopeChatModel} is created automatically.
 *   <li>If neither is available, the app starts without a model (agent calls will fail until one
 *       is configured).
 * </ol>
 *
 * <p>Note: model wiring uses <em>method-parameter</em> injection in {@code @Bean} methods (not
 * field-level {@code @Autowired}) to avoid a circular-dependency with the {@code Model} bean
 * defined in this same class.
 *
 * <h2>Agent config</h2>
 *
 * <p>If {@code ~/.agentscope/builder/agentscope.json} does not exist, a minimal default agent
 * config is auto-generated so the app starts without manual setup.
 */
@Configuration
public class BuilderConfig {

    private static final Logger log = LoggerFactory.getLogger(BuilderConfig.class);

    @Value("${builder.dashscope.api-key:${claw.dashscope.api-key:}}")
    private String dashscopeApiKey;

    @Value("${builder.dashscope.model-name:${claw.dashscope.model-name:qwen-max}}")
    private String dashscopeModelName;

    @Value("${builder.dashscope.stream:${claw.dashscope.stream:true}}")
    private boolean dashscopeStream;

    @Value("${builder.agent.sys-prompt:${claw.agent.sys-prompt:You are a helpful assistant.}}")
    private String agentSysPrompt;

    @Value("${builder.agent.name:${claw.agent.name:builder-agent}}")
    private String agentName;

    @Value("${builder.workspace:${claw.workspace:}}")
    private String workspaceDir;

    @Value("${builder.memory.model:}")
    private String memoryModel;

    // -----------------------------------------------------------------
    //  Model bean — only created when an api-key is set AND no other
    //  Model bean is already present in the context. The conditional
    //  expression treats both `builder.*` and `claw.*` (legacy) as
    //  triggers, and skips the bean when both are blank so that
    //  Optional<Model> injection sites receive Optional.empty().
    // -----------------------------------------------------------------

    /**
     * Creates a {@link DashScopeChatModel} bean when {@code builder.dashscope.api-key} (or the
     * legacy {@code claw.dashscope.api-key}) is configured and no other {@link Model} bean is
     * present. Skipped entirely when both properties are blank so that {@code Optional<Model>}
     * injection sites receive {@code Optional.empty()} instead of a null-valued bean.
     */
    @Bean
    @ConditionalOnMissingBean(Model.class)
    @ConditionalOnExpression("'${builder.dashscope.api-key:${claw.dashscope.api-key:}}' != ''")
    public Model dashscopeModel() {
        log.info("Building DashScopeChatModel: model={}", dashscopeModelName);
        return DashScopeChatModel.builder()
                .apiKey(dashscopeApiKey)
                .modelName(dashscopeModelName)
                .stream(dashscopeStream)
                .build();
    }

    // -----------------------------------------------------------------
    //  Default BaseStore — reuses the auto-configured Spring DataSource
    //  (embedded H2 by default; MySQL/PostgreSQL via the `jdbc` profile)
    //  so the app boots out-of-box on a fresh checkout while still
    //  letting operators override with a Redis/SqliteBaseStore/etc. bean.
    // -----------------------------------------------------------------

    /**
     * Default {@link BaseStore} backed by the Spring-managed {@link DataSource}. The schema is
     * auto-created on startup via {@link JdbcStore.Builder#initializeSchema(boolean)}, which is safe
     * across MySQL/PostgreSQL/H2/SQLite. Operators can override by declaring their own
     * {@link BaseStore} bean (Redis, SQLite, etc.).
     */
    @Bean
    @ConditionalOnMissingBean(BaseStore.class)
    public BaseStore baseStore(DataSource dataSource) {
        log.info("Wiring default JdbcStore-backed BaseStore on the Spring DataSource");
        return JdbcStore.builder(dataSource).initializeSchema(true).build();
    }

    // -----------------------------------------------------------------
    //  AgentStateStore — Redis-backed short-term context (survives restarts).
    //  Only active when builder.memory.redis.address is set; otherwise the
    //  bootstrap falls back to InMemoryAgentStateStore (dev convenience, but
    //  context is lost on restart). Reuses Lettuce via lettuce-core (already
    //  on the classpath for the OpenIM channel's Stream inbox), so no extra
    //  Redis client dependency is needed.
    // -----------------------------------------------------------------

    /**
     * Optional Redis-backed {@link AgentStateStore} for persistent short-term context. Activated
     * only when {@code builder.memory.redis.address} is configured. When absent, the bootstrap uses
     * {@link InMemoryAgentStateStore} and logs a warning.
     *
     * @param address Redis URI, e.g. {@code redis://:pwd@host:port} or {@code redis://host:port}
     * @param keyPrefix Redis key prefix; defaults to {@code agentscope:session:}
     */
    @Bean
    @ConditionalOnMissingBean(AgentStateStore.class)
    @ConditionalOnProperty(prefix = "builder.memory.redis", name = "address")
    public AgentStateStore redisAgentStateStore(
            @Value("${builder.memory.redis.address}") String address,
            @Value("${builder.memory.redis.key-prefix:agentscope:session:}") String keyPrefix) {
        log.info(
                "Wiring RedisAgentStateStore (address={}, keyPrefix={}) for persistent context",
                address,
                keyPrefix);
        RedisClient client = RedisClient.create(address);
        return RedisAgentStateStore.builder().lettuceClient(client).keyPrefix(keyPrefix).build();
    }

    // -----------------------------------------------------------------
    //  Core bootstrap — model injected as method parameter (no field
    //  @Autowired) to avoid circular dependency with dashscopeModel() above.
    // -----------------------------------------------------------------

    /**
     * Assembles the {@link BuilderBootstrap}, loading agent config from {@code agentscope.json} and
     * starting the {@link ChatUiChannel} for per-user isolated sessions.
     *
     * <p>Every agent built by the bootstrap is wired with a {@link RemoteFilesystemSpec} (per-user
     * isolation scope) backed by the shared {@link BaseStore}, so memory/sessions/tasks/skills/
     * subagents files persist across pods.
     *
     * @param modelOpt the {@link Model} to use, or empty if none is configured
     * @param toolEventBus the shared tool-event bus for real-time SSE streaming of tool calls
     * @param baseStore the shared {@link BaseStore} that backs every agent's {@code
     *     RemoteFilesystem} routes; <em>required</em> — operators must provide a bean.
     */
    @Bean
    public BuilderBootstrap builderBootstrap(
            Optional<Model> modelOpt,
            ToolEventBus toolEventBus,
            BaseStore baseStore,
            Optional<AgentStateStore> sessionOpt,
            @Autowired(required = false) AdminApiClient adminApiClient,
            @Autowired(required = false) ModelInstallService modelInstallService,
            @Autowired(required = false) OpenImServerClient openImServerClient,
            @Autowired(required = false) CallActionTool callActionTool,
            @Autowired(required = false) SystemPromptInjector systemPromptInjector)
            throws IOException {
        Path cwd = resolveCwd();
        ensureAgentscopeConfig();

        BuilderBootstrap.Builder builder = BuilderBootstrap.builder().cwd(cwd);

        if (modelOpt.isPresent()) {
            builder.model(modelOpt.get());
        } else {
            log.warn(
                    "No model configured. Set builder.dashscope.api-key in application.yml or"
                            + " provide a Model bean. Agent calls will fail until a model is"
                            + " available.");
        }

        AgentStateStore stateStore = sessionOpt.orElseGet(InMemoryAgentStateStore::new);
        if (sessionOpt.isEmpty()) {
            log.warn(
                    "No distributed AgentStateStore bean configured ({}); using"
                            + " InMemoryAgentStateStore. For multi-replica deployments, provide"
                            + " a distributed AgentStateStore bean"
                            + " (e.g. from agentscope-extensions-redis).",
                    AgentStateStore.class.getName());
        }

        // RemoteFilesystemSpec requires a distributed AgentStateStore; when the effective store is
        // local (InMemory/JsonFile), use LocalFilesystemSpec instead so the harness won't reject
        // the topology at build time.
        boolean localStore = isLocalStateStore(stateStore);
        if (localStore) {
            log.info(
                    "Effective AgentStateStore is local ({}); using LocalFilesystemSpec.",
                    stateStore.getClass().getSimpleName());
        } else {
            log.info(
                    "Effective AgentStateStore is distributed ({}); using RemoteFilesystemSpec.",
                    stateStore.getClass().getSimpleName());
        }

        builder.configureAllAgents(
                b -> {
                    b.middleware(new ToolNotificationMiddleware(toolEventBus));
                    // RBAC action injection: adds the user's allowed actions to the system prompt.
                    if (systemPromptInjector != null) {
                        b.middleware(systemPromptInjector);
                    }
                    b.stateStore(stateStore);
                    // Memory operations (flush + consolidation) use a lightweight model to avoid
                    // consuming the main model's quota and reduce latency. Configurable via
                    // builder.memory.model; blank = use the main model.
                    if (memoryModel != null && !memoryModel.isBlank()) {
                        b.memory(MemoryConfig.builder().model(memoryModel).build());
                        log.info("Memory operations using model: {}", memoryModel);
                    }
                    if (localStore) {
                        b.filesystem(new LocalFilesystemSpec().isolationScope(IsolationScope.USER));
                    } else {
                        b.filesystem(
                                new RemoteFilesystemSpec(baseStore)
                                        .isolationScope(IsolationScope.USER)
                                        .addSharedPrefix("activity/"));
                    }
                    // Register tools on the shared agent toolkit.
                    // P3: admin/management tools (user/org/model/llm/schedule/todo) are no longer
                    // registered as individual GenericHttpTools — they are seeded into the action
                    // table and invoked through call_action (dynamic factory). This reduces the
                    // toolkit from 33 tools to ~4, saving significant context tokens.
                    if (adminApiClient != null) {
                        Toolkit tk = new Toolkit();

                        // Register install_model tool if Ollama is configured (special flow,
                        // not an admin-api action — keeps its own tool)
                        if (modelInstallService != null) {
                            tk.registerAgentTool(
                                    new InstallModelTool(modelInstallService, adminApiClient));
                        }
                        // Register conversation PULL tools for secretary agent (cross-conversation
                        // read: list_conversations + read_conversation). These stay as direct
                        // tools because they use OpenImServerClient (not admin-api) and are
                        // high-frequency for the secretary.
                        if (openImServerClient != null) {
                            tk.registerAgentTool(
                                    new ConversationPullTool(
                                            openImServerClient, true, adminApiClient));
                            tk.registerAgentTool(
                                    new ConversationPullTool(
                                            openImServerClient, false, adminApiClient));
                            // Register send_card tool (interactive cards: confirm/form/select)
                            tk.registerAgentTool(new SendCardTool(openImServerClient));
                        }
                        // Register call_action tool (dynamic factory): single entry point for
                        // all external + admin actions. The LLM calls call_action(action_name,
                        // input); SystemPromptInjector injects persona + rules + action list into the
                        // prompt. Admin actions (system_code="admin") go through AdminApiClient
                        // (with token); external actions go through dedicated HTTP.
                        if (callActionTool != null) {
                            tk.registerTool(callActionTool);
                        }
                        b.toolkit(tk);
                        int toolCount =
                                (modelInstallService != null ? 1 : 0)
                                        + (openImServerClient != null ? 2 : 0)
                                        + (callActionTool != null ? 1 : 0);
                        log.info(
                                "registered {} tools on harness agent (dynamic factory)",
                                toolCount);
                    }
                });

        BuilderBootstrap bootstrap = builder.build();

        // Build the chatui channel using the file-config's bindings & dmScope (if any),
        // so admin-edited bindings in agentscope.json are honored. Falls back to PER_PEER
        // when no chatui entry exists.
        ChannelConfigEntry ce =
                bootstrap.loadedConfig().getChannels() != null
                        ? bootstrap.loadedConfig().getChannels().get(ChatUiChannel.CHANNEL_ID)
                        : null;
        ChannelConfig chatuiCfg =
                ce != null
                        ? ce.toChannelConfig(ChatUiChannel.CHANNEL_ID)
                        : ChannelConfig.builder(ChatUiChannel.CHANNEL_ID)
                                .dmScope(DmScope.PER_PEER)
                                .build();
        ChatUiChannel webChannel = ChatUiChannel.create(chatuiCfg);
        bootstrap.start(webChannel);

        log.info(
                "BuilderBootstrap initialized: cwd={}, chatui dmScope={}, bindings={}",
                cwd,
                chatuiCfg.dmScope(),
                chatuiCfg.bindings().size());
        return bootstrap;
    }

    @Bean
    public io.agentscope.builder.web.identity.IdentityLinkStore identityLinkStore(
            BuilderBootstrap bootstrap) {
        Path agentscopeDir = bootstrap.cwd().resolve(".agentscope");
        return new io.agentscope.builder.web.identity.IdentityLinkStore(agentscopeDir);
    }

    @Bean
    public ChatUiChannel chatUiChannel(BuilderBootstrap bootstrap) {
        return (ChatUiChannel)
                bootstrap
                        .channelManager()
                        .getChannel(ChatUiChannel.CHANNEL_ID)
                        .orElseThrow(
                                () ->
                                        new IllegalStateException(
                                                "ChatUiChannel not registered in ChannelManager"));
    }

    /**
     * Integrates the OpenIM channel (when {@code agentscope.channel.openim.enabled=true}) into the
     * builder's gateway. The auto-configuration provides the admin client + Redis Stream inbox +
     * idempotency beans; this method supplies the gateway (which lives inside BuilderBootstrap) and
     * starts the durable consumer.
     */
    @Bean
    @ConditionalOnProperty(
            prefix = "builder.channel.openim",
            name = "enabled",
            havingValue = "true")
    public OpenImChannelIntegrator openimChannelIntegrator(
            BuilderBootstrap bootstrap,
            OpenImChannelProperties props,
            OpenImServerClient adminClient,
            LlmClient llmClient,
            BotDirectory botDirectory,
            @Autowired(required = false) ModelInstallService modelInstallService,
            @Autowired(required = false) AgentBindingStore agentBindingStore,
            @Autowired(required = false) AgentConfigStore agentConfigStore,
            RedisStreamInbox inbox,
            IdempotencyGuard idempotency) {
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
        integrator.integrate(bootstrap.gateway(), bootstrap.channelManager());
        return integrator;
    }

    // -----------------------------------------------------------------
    //  Internal helpers
    // -----------------------------------------------------------------

    /**
     * Returns {@code true} when the given store is a local, in-process implementation that cannot
     * be shared across pods, i.e. {@link InMemoryAgentStateStore} or {@link JsonFileAgentStateStore}.
     * When this returns {@code true}, the harness must use {@link LocalFilesystemSpec} instead of
     * {@link RemoteFilesystemSpec}.
     */
    private static boolean isLocalStateStore(AgentStateStore store) {
        return store instanceof InMemoryAgentStateStore || store instanceof JsonFileAgentStateStore;
    }

    private Path resolveCwd() {
        if (workspaceDir != null && !workspaceDir.isBlank()) {
            return Paths.get(workspaceDir).toAbsolutePath().normalize();
        }
        return Paths.get(System.getProperty("user.dir")).toAbsolutePath().normalize();
    }

    /**
     * Auto-generates a minimal {@code ~/.agentscope/builder/agentscope.json} if it doesn't exist,
     * so the app can start without manual setup. The generated config defines a single
     * {@code default} agent using the configured system prompt and lets the bootstrap fall through
     * to {@link BuilderBootstrap#DEFAULT_WORKSPACE_ROOT} for the workspace location.
     *
     * <p>The workspace root is the read-only shared layer of the composite filesystem (template
     * content, default {@code AGENTS.md} / {@code skills/} / {@code subagents/} / {@code knowledge/}
     * shipped on disk). User-writable routes are persisted through the {@link BaseStore}.
     */
    private void ensureAgentscopeConfig() throws IOException {
        Path configFile = BuilderBootstrap.DEFAULT_CONFIG_PATH;
        Path workspaceRoot = BuilderBootstrap.DEFAULT_WORKSPACE_ROOT;

        if (Files.exists(configFile)) {
            return;
        }

        Files.createDirectories(configFile.getParent());
        Files.createDirectories(workspaceRoot);

        String agentsJson =
                """
                {
                  "main": "default",
                  "agents": {
                    "default": {
                      "name": "%s",
                      "sysPrompt": "%s"
                    }
                  }
                }
                """
                        .formatted(
                                agentName.replace("\"", "\\\""),
                                agentSysPrompt.replace("\"", "\\\"").replace("\n", "\\n"));

        Files.writeString(configFile, agentsJson);
        log.info("Auto-generated agent config at {}", configFile);

        io.agentscope.builder.web.scaffold.WorkspaceScaffolder.scaffold(
                workspaceRoot, agentName, agentSysPrompt);
    }
}
