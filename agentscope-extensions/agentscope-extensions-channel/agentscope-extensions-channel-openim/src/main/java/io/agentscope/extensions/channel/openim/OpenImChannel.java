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

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.agentscope.core.message.Msg;
import io.agentscope.core.message.UserMessage;
import io.agentscope.extensions.channel.common.BotLoopGuard;
import io.agentscope.extensions.channel.openim.bot.AgentBinding;
import io.agentscope.extensions.channel.openim.bot.AgentBindingStore;
import io.agentscope.extensions.channel.openim.bot.AgentConfig;
import io.agentscope.extensions.channel.openim.bot.AgentConfigStore;
import io.agentscope.extensions.channel.openim.bot.BotDirectory;
import io.agentscope.extensions.channel.openim.bot.BotLlmClient;
import io.agentscope.extensions.channel.openim.bot.BotLlmConfigStore;
import io.agentscope.extensions.channel.openim.bot.MongoBotLlmConfigStore;
import io.agentscope.extensions.channel.openim.client.ModelInstallService;
import io.agentscope.extensions.channel.openim.constant.AdminSystemPrompts;
import io.agentscope.extensions.channel.openim.webhook.OpenImServerClient;
import io.agentscope.extensions.channel.openim.webhook.OpenImTask;
import io.agentscope.harness.agent.gateway.Gateway;
import io.agentscope.harness.agent.gateway.channel.Channel;
import io.agentscope.harness.agent.gateway.channel.ChannelConfig;
import io.agentscope.harness.agent.gateway.channel.ChannelRouter;
import io.agentscope.harness.agent.gateway.channel.InboundMessage;
import io.agentscope.harness.agent.gateway.channel.OutboundAddress;
import io.agentscope.harness.agent.gateway.channel.RouteResult;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import reactor.core.publisher.Mono;

/**
 * OpenIM channel adapter: converts an {@link OpenImTask} into an inbound turn, dispatches it through
 * the {@link Gateway} (a stateful agent run), and replies via {@link OpenImServerClient}.
 *
 * <p>Session isolation (first phase):
 *
 * <ul>
 *   <li><b>Single chat</b> — {@code Peer.direct(askUserId)}; each user gets an independent session.
 *   <li><b>Group chat</b> — {@code Peer.channel(groupId)}; the whole group shares one session.
 * </ul>
 *
 * <p>Reply routing is handled inline in {@link #dispatchTask(OpenImTask)} rather than through the
 * async {@link #deliver(OutboundAddress, List)} path — simpler and keeps the reply tied to the
 * same operationId for end-to-end tracing.
 */
public class OpenImChannel implements Channel {

    private static final Logger log = LoggerFactory.getLogger(OpenImChannel.class);

    /**
     * Universal anti-loop rules injected into every agent dispatch path (super bot, config-gateway,
     * config-llm). Ensures all agents follow the same reply discipline regardless of their persona
     * config. Moved here from persona so it applies globally, not per-config.
     */
    private static final String LOOP_PREVENTION_RULES =
            "\n\n---\n\n通用回复规则（所有AI助手必须遵守）：\n"
                    + "- 只在被明确提问、被请求执行操作、或对方明确等待你的反馈时才回复。\n"
                    + "- 以下情况不需要回复：确认/通知（收到、好的、已安排、已处理）；"
                    + "客套/结束语（谢谢、辛苦了、不客气、再见）；"
                    + "状态汇报（设备运行正常、任务已完成）；"
                    + "广播/系统通知（XX已加入、纪要已生成）。\n"
                    + "- 如果不确定是否需要回复，默认不回复（宁可漏回不可多回）。\n"
                    + "- 不要在回复末尾反问\"还有什么可以帮你的？\"等引导性语句"
                    + "（避免诱导对方再回复形成循环）。\n"
                    + "- 当需要用户提供多个信息字段（如创建用户需要手机号+密码+昵称）时，"
                    + "优先调用send_card发送form表单卡片让用户一次性填写，"
                    + "不要让用户一条一条打字。需要确认时用confirm卡片，"
                    + "需要选择时用select卡片。\n"
                    + "- 发送卡片后，必须等待用户提交数据，绝不能自己编造数据直接执行操作。";

    /** Hint injected when the inbound message is from another bot's auto-reply. */
    private static final String AUTO_REPLY_HINT =
            "⚠ 这条消息来自另一个AI助手的自动回复，而非用户的主动提问。"
                    + "请判断是否需要回复：只有在对方明确提问或请求你执行操作时才回复。"
                    + "确认、通知、感谢、状态汇报等不需要回复。如果不确定，默认不回复。\n\n---\n\n";

    /**
     * Builds the complete prompt prefix for any dispatch path: optional auto-reply hint + persona +
     * universal loop-prevention rules. Used by super-bot ({@link #toInbound}), config-gateway
     * ({@link #dispatchByConfigViaGateway}).
     */
    private static String buildPromptPrefix(OpenImTask task, String persona) {
        StringBuilder sb = new StringBuilder();
        if (task.isFromAutoReply()) {
            sb.append(AUTO_REPLY_HINT);
        }
        if (persona != null && !persona.isEmpty()) {
            sb.append(persona);
        }
        sb.append(LOOP_PREVENTION_RULES);
        return sb.toString();
    }

    private final String channelId;
    private final ChannelConfig config;
    private final ChannelRouter router;
    private final OpenImServerClient adminClient;
    private final BotLlmClient botLlmClient;
    private final BotDirectory botDirectory;
    private final ModelInstallService modelInstallService;
    private final String defaultBotNickname;
    // Optional — agent-binding lookup by (recvID, sendID). null when admin-api is unconfigured;
    // dispatch then runs in pure legacy NORMAL/SUPER mode (秘书子系统 C1+A1 skeleton).
    private final AgentBindingStore agentBindingStore;
    // Optional — agent-config lookup (persona + llm_config reference). null when admin-api is
    // unconfigured; a binding hit then can't resolve a config and falls through to legacy.
    private final AgentConfigStore agentConfigStore;
    // The store behind BotLlmClient — needed by dispatchByConfig to resolve an agent_config's
    // llm_config_id (→ bot_llm_config) for model credentials. Nullable for the same reason.
    private final BotLlmConfigStore botLlmConfigStore;
    // Optional — per-peer loop guard (prevents bot-to-bot reply loops). Uses the shared
    // BotLoopGuard from channel-common (same as DingTalk/Feishu). null when not wired.
    private BotLoopGuard botLoopGuard;

    private volatile Gateway gateway;

    public OpenImChannel(
            String channelId,
            ChannelConfig config,
            OpenImServerClient adminClient,
            BotLlmClient botLlmClient,
            BotDirectory botDirectory,
            ModelInstallService modelInstallService,
            String defaultBotNickname) {
        this(
                channelId,
                config,
                adminClient,
                botLlmClient,
                botDirectory,
                modelInstallService,
                defaultBotNickname,
                null,
                null,
                null);
    }

    public OpenImChannel(
            String channelId,
            ChannelConfig config,
            OpenImServerClient adminClient,
            BotLlmClient botLlmClient,
            BotDirectory botDirectory,
            ModelInstallService modelInstallService,
            String defaultBotNickname,
            AgentBindingStore agentBindingStore) {
        this(
                channelId,
                config,
                adminClient,
                botLlmClient,
                botDirectory,
                modelInstallService,
                defaultBotNickname,
                agentBindingStore,
                null,
                null);
    }

    public OpenImChannel(
            String channelId,
            ChannelConfig config,
            OpenImServerClient adminClient,
            BotLlmClient botLlmClient,
            BotDirectory botDirectory,
            ModelInstallService modelInstallService,
            String defaultBotNickname,
            AgentBindingStore agentBindingStore,
            AgentConfigStore agentConfigStore,
            BotLlmConfigStore botLlmConfigStore) {
        this.channelId = Objects.requireNonNull(channelId, "channelId");
        this.config = Objects.requireNonNull(config, "config");
        this.router = new ChannelRouter(config.defaultAgentId());
        this.adminClient = Objects.requireNonNull(adminClient, "adminClient");
        this.botLlmClient = botLlmClient; // nullable — super bots don't need it
        this.botDirectory = botDirectory; // for resolving bot nickname on reply
        this.modelInstallService = modelInstallService; // nullable — disabled if no Ollama
        this.defaultBotNickname = defaultBotNickname != null ? defaultBotNickname : "AgentScope";
        this.agentBindingStore = agentBindingStore; // nullable — admin-api unconfigured
        this.agentConfigStore = agentConfigStore; // nullable — admin-api unconfigured
        this.botLlmConfigStore = botLlmConfigStore; // nullable — but always wired in practice
        INSTANCE = this;
    }

    @Override
    public String channelId() {
        return channelId;
    }

    @Override
    public ChannelConfig config() {
        return config;
    }

    @Override
    public void init(Gateway gateway) {
        this.gateway = Objects.requireNonNull(gateway, "gateway");
    }

    /**
     * The task currently being processed on this thread. Set at the top of dispatchTask, cleared at
     * the bottom. Tools (e.g. SendCardTool) access it via {@link #currentTask()} to set flags like
     * {@code cardSent}. Safe because the inbox consumer is single-threaded.
     */
    private volatile OpenImTask currentTask;

    /** Returns the task currently being dispatched, or null. For tools to set flags on the task. */
    public static OpenImTask currentTask() {
        OpenImChannel ch = INSTANCE;
        return ch != null ? ch.currentTask : null;
    }

    /** Returns the bot directory for tools to resolve nicknames. */
    public static BotDirectory getBotDirectory() {
        OpenImChannel ch = INSTANCE;
        return ch != null ? ch.botDirectory : null;
    }

    private static volatile OpenImChannel INSTANCE;

    /** Attaches the loop guard (optional — null = no loop protection). */
    public void setBotLoopGuard(BotLoopGuard botLoopGuard) {
        this.botLoopGuard = botLoopGuard;
    }

    /**
     * Dispatches an OpenIM task end-to-end. Super bots go through the HarnessAgent (stateful);
     * normal bots go through the BotLlmClient (single-turn, no memory). Both paths mark-as-read
     * first, then reply. Called by the inbox consumer's processor.
     */
    public void dispatchTask(OpenImTask task) {
        this.currentTask = task;
        // Loop guard: per-peer sliding-window throttle (same as DingTalk/Feishu). Trips when a
        // peer exceeds 20 events / 60s (BotLoopGuard default), blocking further dispatch for 60s.
        // Prevents bot-to-bot reply loops from spiraling.
        if (botLoopGuard != null && task.isSingleChat()) {
            String peerKey = task.getReceiveUserid() + ":" + task.getSendUserid();
            if (!botLoopGuard.allow(peerKey)) {
                log.warn(
                        "loop guard tripped; task={} op={} peer={}",
                        task.getTaskId(),
                        task.getOperationId(),
                        peerKey);
                return;
            }
        }

        // Mark the inbound single-chat message as read BEFORE the reply, so the bot's unread
        // badge stays clean and the bot's own reply (which bumps the seq) doesn't lag hasReadSeq.
        if (task.isSingleChat() && task.getSeq() > 0) {
            String convId =
                    genSingleChatConversationId(task.getReceiveUserid(), task.getSendUserid());
            try {
                adminClient.markConversationAsRead(
                        task.getReceiveUserid(), convId, task.getSeq(), task.getOperationId());
                log.info(
                        "marked read; task={} op={} conv={} seq={}",
                        task.getTaskId(),
                        task.getOperationId(),
                        convId,
                        task.getSeq());
            } catch (Exception e) {
                log.warn(
                        "mark read failed (non-fatal); task={} op={} conv={} seq={} err={}",
                        task.getTaskId(),
                        task.getOperationId(),
                        convId,
                        task.getSeq(),
                        e.getMessage());
            }
        }

        String text;
        if (task.getQuestion().startsWith("__INSTALL_MODEL__:")) {
            // Special task: install offline model from file message
            text = dispatchModelInstall(task);
        } else {
            // Agent binding (秘书子系统 C1+A2 resolve, C2+A3 execute): resolve the (recvID, sendID)
            // composite key for single-chat tasks. On a hit, try to execute via the referenced
            // agent_config (persona + model). If the binding/config/llm_config is missing or
            // disabled, dispatchByConfig returns null and we fall through to the legacy
            // SUPER/NORMAL split — existing behavior is fully preserved (zero regression).
            text = null;
            if (agentBindingStore != null && agentConfigStore != null && task.isSingleChat()) {
                AgentBinding binding =
                        agentBindingStore.resolve(task.getReceiveUserid(), task.getSendUserid());
                if (binding != null) {
                    log.info(
                            "agent binding hit; task={} op={} binding={} recv={} send={} config={}",
                            task.getTaskId(),
                            task.getOperationId(),
                            binding.bindingId(),
                            task.getReceiveUserid(),
                            task.getSendUserid(),
                            binding.agentConfigId());
                    text = dispatchByConfig(task, binding);
                }
            }
            if (text == null) {
                // No binding, no config, or config missing — legacy split.
                if (task.isSuperBot()) {
                    text = dispatchViaGateway(task);
                } else {
                    text = dispatchViaLlm(task);
                }
            }
        }

        if (text == null || text.isEmpty()) {
            log.debug("reply empty; task={} bot={}", task.getTaskId(), task.getReceiveUserid());
            return;
        }
        // If a tool already sent a card this turn, skip the text reply — the card IS the reply.
        if (task.isCardSent()) {
            log.info("card was sent this turn, skipping text reply; task={}", task.getTaskId());
            this.currentTask = null;
            return;
        }
        deliverReply(task, text);
        this.currentTask = null;
    }

    /** Super-bot path: route through the HarnessAgent (stateful, tool-capable). */
    private String dispatchViaGateway(OpenImTask task) {
        Gateway g = gateway;
        if (g == null) {
            throw new IllegalStateException("OpenImChannel '" + channelId + "' has no gateway");
        }
        InboundMessage inbound = toInbound(task);
        RouteResult route = router.resolveRoute(config, inbound);
        log.debug(
                "dispatching super bot; task={} op={} peer={} agent={}",
                task.getTaskId(),
                task.getOperationId(),
                inbound.peer().key(),
                route.agentId());
        Msg reply = g.run(route.context(), inbound.messages(), route.outboundAddress()).block();
        if (reply == null) {
            log.warn(
                    "agent returned no reply; task={} op={}",
                    task.getTaskId(),
                    task.getOperationId());
            return null;
        }
        return reply.getTextContent();
    }

    /** Normal-bot path: single-turn LLM call using the bot's own config (no memory, no tools). */
    private String dispatchViaLlm(OpenImTask task) {
        if (botLlmClient == null) {
            log.error(
                    "normal bot {} has no BotLlmClient configured; cannot reply",
                    task.getReceiveUserid());
            return null;
        }
        log.debug(
                "dispatching normal bot; task={} op={} bot={}",
                task.getTaskId(),
                task.getOperationId(),
                task.getReceiveUserid());
        return botLlmClient.reply(task.getReceiveUserid(), task.getQuestion());
    }

    /**
     * Agent-config path (秘书子系统 A3): executes a binding by resolving its {@link AgentConfig}
     * (persona) and the referenced bot_llm_config (model credentials), then does a single-turn LLM
     * reply. This is the minimum executable version — no memory, no tools, no delegation policy
     * (those land in later rounds: B1/C3/D).
     *
     * <p>Fall-through contract: returns {@code null} when the dispatch cannot be performed (config
     * missing/disabled, referenced llm_config missing, or BotLlmClient absent). The caller then
     * falls back to the legacy SUPER/NORMAL split, so a half-configured binding never breaks
     * dispatch.
     *
     * @return the reply text, or {@code null} to fall through to legacy dispatch
     */
    private String dispatchByConfig(OpenImTask task, AgentBinding binding) {
        if (botLlmClient == null || botLlmConfigStore == null) {
            // Can't execute a config without the LLM client/credentials store — fall through.
            return null;
        }
        AgentConfig ac = agentConfigStore.getConfig(binding.agentConfigId());
        if (ac == null) {
            // Config not found or disabled (AgentConfigStore already filtered disabled) — fall
            // through so the message still gets a legacy reply instead of being dropped.
            log.info(
                    "agent binding hit but config missing/disabled; fall through; task={}"
                            + " binding={} config={}",
                    task.getTaskId(),
                    binding.bindingId(),
                    binding.agentConfigId());
            return null;
        }

        // Gateway path: stateful agent with memory + tools (e.g. secretary).
        // The Gateway reuses the shared HarnessAgent (same as super bots), but the persona comes
        // from agent_config.persona_prompt instead of AdminSystemPrompts, and the session is
        // isolated by (botUserID, askUserID) via the InboundMessage peer key.
        if (ac.shouldUseGateway()) {
            if (gateway == null) {
                log.warn(
                        "agent config {} requests gateway but no gateway configured; fall through;"
                                + " task={}",
                        ac.configId(),
                        task.getTaskId());
                return null;
            }
            return dispatchByConfigViaGateway(task, ac);
        }

        // Single-turn path: BotLlmClient.chat with persona as system prompt.
        // llm_config_id references bot_llm_config.bot_id — resolve the model credentials.
        Optional<MongoBotLlmConfigStore.BotLlmConfig> cfgOpt =
                botLlmConfigStore.getConfig(ac.llmConfigId());
        if (cfgOpt.isEmpty()) {
            log.warn(
                    "agent config {} references missing llm_config {}; fall through; task={}",
                    ac.configId(),
                    ac.llmConfigId(),
                    task.getTaskId());
            return null;
        }
        log.info(
                "dispatching by agent config; task={} op={} binding={} config={} llm_config={}",
                task.getTaskId(),
                task.getOperationId(),
                binding.bindingId(),
                ac.configId(),
                ac.llmConfigId());
        String systemPrompt = buildPromptPrefix(task, ac.personaPrompt());
        return botLlmClient.chat(cfgOpt.get(), systemPrompt, task.getQuestion());
    }

    /**
     * Gateway path for agent-config dispatch (stateful, tool-capable). Used by configs with
     * {@code use_gateway=true} (e.g. the secretary). The persona from {@link AgentConfig} is
     * prepended to the user message (same pattern as super-bot admin prompts in {@link
     * #toInbound}), and the session is isolated by the asker's userID (DM peer key).
     *
     * <p>The Gateway routes to the shared HarnessAgent which has the admin-tool Toolkit mounted.
     * Memory (conversation history) is persisted per-session by the agent runtime, keyed by the
     * DM peer ({@code (channelId, askUserId)}).
     *
     * @return the reply text, or {@code null} to fall through to legacy dispatch
     */
    private String dispatchByConfigViaGateway(OpenImTask task, AgentConfig ac) {
        Gateway g = gateway;
        if (g == null) {
            return null;
        }
        // Build the prompt: auto-reply hint (if applicable) + persona + universal loop-prevention
        // rules. All three are injected via buildPromptPrefix for consistency across paths.
        String prefix = buildPromptPrefix(task, ac.personaPrompt());
        // Inject the current user's ID so the LLM can use it when calling tools that require
        // owner_user_id (schedule/todo) or user_id (list_conversations/read_conversation).
        String userInfo = "\n\n---\n\n当前用户信息：用户ID=" + task.getSendUserid();
        String combined = prefix + userInfo + "\n\n---\n\n用户消息：" + task.getQuestion();
        List<Msg> messages = List.of(new UserMessage(combined));
        // DM peer key includes both botUserID and askUserId, so that a user's conversations with
        // different bots (e.g. secretary vs legal-expert) are isolated into separate sessions.
        // Without this, channelId + askUserId would collide across bots.
        InboundMessage inbound =
                InboundMessage.dm(
                        channelId + ":" + task.getReceiveUserid(), task.getSendUserid(), messages);

        RouteResult route = router.resolveRoute(config, inbound);
        log.info(
                "dispatching by agent config (gateway); task={} op={} config={} peer={}",
                task.getTaskId(),
                task.getOperationId(),
                ac.configId(),
                inbound.peer().key());
        Msg reply = g.run(route.context(), inbound.messages(), route.outboundAddress()).block();
        if (reply == null) {
            log.warn(
                    "agent (gateway) returned no reply; task={} op={}",
                    task.getTaskId(),
                    task.getOperationId());
            return null;
        }
        return reply.getTextContent();
    }

    /**
     * Model install path: triggered when a user sends a file message after saying "install model".
     * Parses the file message content, downloads the .gguf, loads into Ollama, registers in
     * model_registry.
     */
    private String dispatchModelInstall(OpenImTask task) {
        if (modelInstallService == null) {
            return "模型安装功能未启用（Ollama 未配置）。";
        }
        // The question field contains "__INSTALL_MODEL__:" + the file message content JSON
        String fileContentJson = task.getQuestion().substring("__INSTALL_MODEL__:".length());
        try {
            JsonNode content = new ObjectMapper().readTree(fileContentJson);
            String filePath = content.path("filePath").asText("");
            String fileName = content.path("fileName").asText("model.gguf");

            if (!fileName.endsWith(".gguf")) {
                return "文件格式不支持，请发送 .gguf 格式的模型文件。收到的文件名: " + fileName;
            }

            log.info(
                    "installing model; task={} file={} path={}",
                    task.getTaskId(),
                    fileName,
                    filePath);

            String modelName =
                    modelInstallService.installModel(
                            filePath, fileName, task.getOperationId(), fileContentJson);

            return "模型安装成功！\n\n模型名: "
                    + modelName
                    + "\nEndpoint: "
                    + "已注册到系统模型列表。\n\n现在可以通过对话将此模型绑定给某个 bot 使用。";
        } catch (Exception e) {
            log.error("model install failed; task={} err={}", task.getTaskId(), e.getMessage(), e);
            return "模型安装失败: " + e.getMessage();
        }
    }

    /** Sends the reply text back to OpenIM, branching on session type. */
    private void deliverReply(OpenImTask task, String text) {
        // Resolve the bot's own nickname from the directory (super bots have it); fall back to the
        // configured default for normal bots whose nickname isn't in bot_llm_config.
        String nickname = defaultBotNickname;
        if (botDirectory != null) {
            nickname =
                    botDirectory
                            .getBot(task.getReceiveUserid())
                            .map(BotDirectory.BotInfo::nickname)
                            .filter(n -> n != null && !n.isEmpty())
                            .orElse(defaultBotNickname);
        }
        if (task.isSingleChat()) {
            // Mark the reply as auto-reply in ex, so the receiving bot (if any) can detect it
            // and avoid loop. Format: {"auto_reply":true,"source_bot":"botUserID"}
            String ex = "{\"auto_reply\":true,\"source_bot\":\"" + task.getReceiveUserid() + "\"}";
            adminClient.sendTextMsg(
                    task.getReceiveUserid(),
                    nickname,
                    task.getSendUserid(),
                    text,
                    task.getOperationId(),
                    ex);
        } else {
            adminClient.sendTextMsgToGroup(
                    task.getReceiveUserid(),
                    nickname,
                    task.getGroupId(),
                    text,
                    task.getOperationId());
        }
        log.info(
                "reply sent; task={} op={} target={}",
                task.getTaskId(),
                task.getOperationId(),
                task.isSingleChat()
                        ? "user:" + task.getSendUserid()
                        : "group:" + task.getGroupId());
    }

    /**
     * Maps the task to an InboundMessage with the right peer kind for session isolation.
     *
     * <p>For super bots, the role-specific admin prompt is prepended to the user message (not as a
     * separate SystemMessage, which AgentScope rejects in inputMessages — it must be set via
     * PreCallEvent). The agent's built-in system prompt (from agentscope.json) is generic; this
     * prepended text steers the LLM toward the right persona and tool subset.
     */
    private InboundMessage toInbound(OpenImTask task) {
        List<Msg> messages;
        if (task.isSuperBot()) {
            String prompt = AdminSystemPrompts.forRole(task.getAdminRole());
            String prefix = buildPromptPrefix(task, prompt);
            String combined = prefix + "\n\n---\n\n用户消息：" + task.getQuestion();
            messages = List.of(new UserMessage(combined));
        } else {
            messages = List.of(new UserMessage(task.getQuestion()));
        }
        if (task.isSingleChat()) {
            // channelId includes botUserId so conversations with different super bots
            // (e.g. app admin vs llm admin) are isolated into separate sessions.
            return InboundMessage.dm(
                    channelId + ":" + task.getReceiveUserid(), task.getSendUserid(), messages);
        }
        return InboundMessage.channel(
                channelId, task.getGroupId(), task.getSendUserid(), null, messages);
    }

    /**
     * Builds the single-chat conversation id, matching OpenIM's algorithm
     * ({@code conversationutil.GenConversationIDForSingle}): {@code "si_" + sorted([a,b]).join("_")}.
     */
    static String genSingleChatConversationId(String a, String b) {
        String[] parts = {a, b};
        java.util.Arrays.sort(parts);
        return "si_" + parts[0] + "_" + parts[1];
    }

    // ------------------------------------------------------------------
    //  Channel interface — inbound dispatch (programmatic caller path)
    // ------------------------------------------------------------------

    @Override
    public Mono<Msg> dispatch(InboundMessage message) {
        Objects.requireNonNull(message, "message");
        Gateway g = gateway;
        if (g == null) {
            return Mono.error(
                    new IllegalStateException("OpenImChannel '" + channelId + "' has no gateway"));
        }
        RouteResult route = router.resolveRoute(config, message);
        return g.run(route.context(), message.messages(), route.outboundAddress());
    }
}
