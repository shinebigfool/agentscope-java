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

import io.agentscope.core.message.Msg;
import io.agentscope.core.message.UserMessage;
import io.agentscope.extensions.channel.openim.bot.BotDirectory;
import io.agentscope.extensions.channel.openim.bot.BotLlmClient;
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

    private final String channelId;
    private final ChannelConfig config;
    private final ChannelRouter router;
    private final OpenImServerClient adminClient;
    private final BotLlmClient botLlmClient;
    private final BotDirectory botDirectory;
    private final ModelInstallService modelInstallService;
    private final String defaultBotNickname;

    private volatile Gateway gateway;

    public OpenImChannel(
            String channelId,
            ChannelConfig config,
            OpenImServerClient adminClient,
            BotLlmClient botLlmClient,
            BotDirectory botDirectory,
            ModelInstallService modelInstallService,
            String defaultBotNickname) {
        this.channelId = Objects.requireNonNull(channelId, "channelId");
        this.config = Objects.requireNonNull(config, "config");
        this.router = new ChannelRouter(config.defaultAgentId());
        this.adminClient = Objects.requireNonNull(adminClient, "adminClient");
        this.botLlmClient = botLlmClient; // nullable — super bots don't need it
        this.botDirectory = botDirectory; // for resolving bot nickname on reply
        this.modelInstallService = modelInstallService; // nullable — disabled if no Ollama
        this.defaultBotNickname = defaultBotNickname != null ? defaultBotNickname : "AgentScope";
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
     * Dispatches an OpenIM task end-to-end. Super bots go through the HarnessAgent (stateful);
     * normal bots go through the BotLlmClient (single-turn, no memory). Both paths mark-as-read
     * first, then reply. Called by the inbox consumer's processor.
     */
    public void dispatchTask(OpenImTask task) {
        // Mark the inbound single-chat message as read BEFORE the reply, so the bot's unread
        // badge stays clean and the bot's own reply (which bumps the seq) doesn't lag hasReadSeq.
        if (task.isSingleChat() && task.getSeq() > 0) {
            String convId = genSingleChatConversationId(task.getBotUserId(), task.getAskUserId());
            try {
                adminClient.markConversationAsRead(
                        task.getBotUserId(), convId, task.getSeq(), task.getOperationId());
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
        } else if (task.isSuperBot()) {
            text = dispatchViaGateway(task);
        } else {
            text = dispatchViaLlm(task);
        }

        if (text == null || text.isEmpty()) {
            log.debug("reply empty; task={} bot={}", task.getTaskId(), task.getBotUserId());
            return;
        }
        deliverReply(task, text);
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
                    task.getBotUserId());
            return null;
        }
        log.debug(
                "dispatching normal bot; task={} op={} bot={}",
                task.getTaskId(),
                task.getOperationId(),
                task.getBotUserId());
        return botLlmClient.reply(task.getBotUserId(), task.getQuestion());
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
            com.fasterxml.jackson.databind.JsonNode content =
                    new com.fasterxml.jackson.databind.ObjectMapper().readTree(fileContentJson);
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
                            .getBot(task.getBotUserId())
                            .map(BotDirectory.BotInfo::nickname)
                            .filter(n -> n != null && !n.isEmpty())
                            .orElse(defaultBotNickname);
        }
        if (task.isSingleChat()) {
            adminClient.sendTextMsg(
                    task.getBotUserId(),
                    nickname,
                    task.getAskUserId(),
                    text,
                    task.getOperationId());
        } else {
            adminClient.sendTextMsgToGroup(
                    task.getBotUserId(), nickname, task.getGroupId(), text, task.getOperationId());
        }
        log.info(
                "reply sent; task={} op={} target={}",
                task.getTaskId(),
                task.getOperationId(),
                task.isSingleChat() ? "user:" + task.getAskUserId() : "group:" + task.getGroupId());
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
            String combined = prompt + "\n\n---\n\n用户消息：" + task.getQuestion();
            messages = List.of(new UserMessage(combined));
        } else {
            messages = List.of(new UserMessage(task.getQuestion()));
        }
        if (task.isSingleChat()) {
            return InboundMessage.dm(channelId, task.getAskUserId(), messages);
        }
        return InboundMessage.channel(
                channelId, task.getGroupId(), task.getAskUserId(), null, messages);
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
