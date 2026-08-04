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
package io.agentscope.extensions.channel.openim.webhook;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonProperty;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.agentscope.extensions.channel.openim.bot.BotDirectory;
import io.agentscope.extensions.channel.openim.client.ModelInstallService;
import io.agentscope.extensions.channel.openim.constant.AdminRole;
import io.agentscope.extensions.channel.openim.constant.OpenImConstants;
import io.agentscope.extensions.channel.openim.redis.RedisStreamInbox;
import java.util.Map;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

/**
 * Receives OpenIM webhooks and enqueues tasks into the durable inbox. Ported from
 * {@code openim-bot-bridge/internal/handler/webhook.go}.
 *
 * <p><b>Core principle — ACK first, process later.</b> OpenIM pushes the webhook into its own
 * memamq and does not block on our response, but we still ACK immediately and let the Redis
 * Stream inbox carry the slow work (agent call + reply). This keeps the HTTP handler non-blocking
 * and makes tasks survive a crash.
 *
 * <p>Two endpoints (matching OpenIM {@code webhooks.yml} callbackCommand values):
 *
 * <ul>
 *   <li>{@code POST /callbackAfterMsgSaveDBCommand} — single-chat text (contentType=101)
 *   <li>{@code POST /callbackAfterSendGroupMsgCommand} — group @-mention (contentType=106)
 * </ul>
 */
@RestController
public class OpenImWebhookController {

    private static final Logger log = LoggerFactory.getLogger(OpenImWebhookController.class);

    private final ObjectMapper mapper = new ObjectMapper();
    private final RedisStreamInbox inbox;
    private final BotDirectory botDirectory;
    private final ModelInstallService modelInstallService;

    public OpenImWebhookController(
            RedisStreamInbox inbox,
            BotDirectory botDirectory,
            ModelInstallService modelInstallService) {
        this.inbox = inbox;
        this.botDirectory = botDirectory;
        this.modelInstallService = modelInstallService;
    }

    /**
     * Inject endpoint for card interaction callbacks. admin-api calls this directly when a user
     * submits a card — bypassing open-im entirely (no extra message in the chat). The task is
     * enqueued into the Redis Stream just like a webhook-triggered task, so the bot processes it
     * normally and replies via deliverReply.
     *
     * <p>This avoids the "extra message bubble" problem: the user's form submission data goes
     * straight to the agent without creating an IM message.
     */
    @PostMapping("/injectMessage")
    public Map<String, Object> handleInject(@RequestBody InjectReq req) {
        try {
            BotDirectory.BotInfo bot = botDirectory.getBot(req.receiveUserid).orElse(null);
            if (bot == null) {
                log.warn("inject: unknown bot {}", req.receiveUserid);
                return ack();
            }
            String operationId = "inject-" + System.currentTimeMillis();
            OpenImTask task =
                    OpenImTask.single(
                            "inject-" + operationId,
                            operationId,
                            req.receiveUserid,
                            req.sendUserid,
                            req.userNickname != null ? req.userNickname : req.sendUserid,
                            req.text,
                            0, // seq=0: skip mark-read (no real open-im message)
                            bot.botType(),
                            bot.adminRole(),
                            false); // not from auto-reply
            enqueue(task, operationId, "inject-" + operationId);
            log.info(
                    "inject task enqueued; recv={} send={} text={}",
                    req.receiveUserid,
                    req.sendUserid,
                    req.text.length() > 80 ? req.text.substring(0, 80) + "..." : req.text);
            return ack();
        } catch (Exception e) {
            log.error("inject failed", e);
            return ack();
        }
    }

    /**
     * Request body for /injectMessage.
     *
     * <p>Field names follow the OpenIM message direction (anchored to {@code send_id}/{@code
     * recv_id}):
     *
     * <ul>
     *   <li>{@code send_userid} = OpenIM {@code send_id} = the user who clicks the card (formerly
     *       {@code userId})
     *   <li>{@code receive_userid} = OpenIM {@code recv_id} = the bot that owns the conversation
     *       (formerly {@code botUserId})
     * </ul>
     */
    public static class InjectReq {
        @JsonProperty("send_userid")
        public String sendUserid;

        @JsonProperty("receive_userid")
        public String receiveUserid;

        public String userNickname;
        public String text;
    }

    @PostMapping("/callbackAfterMsgSaveDBCommand")
    public Map<String, Object> handleSingleChatCallback(@RequestBody CallbackMsgReq req) {
        try {
            // Multi-bot: check if recvID is a known bot (super or normal).
            BotDirectory.BotInfo bot = botDirectory.getBot(req.recvID).orElse(null);
            if (bot == null) {
                return ack();
            }

            if (req.contentType == OpenImConstants.CONTENT_TYPE_TEXT) {
                // Text message — normal flow
                String text = parseTextContent(req.content);
                if (text == null) {
                    log.warn("parse content failed; msgId={}", req.clientMsgID);
                    return ack();
                }
                String operationId = resolveOperationId(req);
                // Detect auto-reply: if ex contains auto_reply:true, the sender is a bot.
                boolean fromAutoReply = req.ex != null && req.ex.contains("\"auto_reply\":true");
                OpenImTask task =
                        OpenImTask.single(
                                req.serverMsgID,
                                operationId,
                                bot.botUserId(),
                                req.sendID,
                                req.senderNickname,
                                text,
                                req.seq,
                                bot.botType(),
                                bot.adminRole(),
                                fromAutoReply);
                enqueue(task, operationId, req.serverMsgID);
            } else if (req.contentType == OpenImConstants.CONTENT_TYPE_FILE) {
                // File message — check if there's a pending model install marker
                // The marker is set by the agent itself (via the install_model tool), not by
                // keyword matching in the webhook. This ensures only the LLM admin bot can
                // trigger installs, and only when it explicitly decides to.
                if (modelInstallService != null
                        && bot.adminRole() == AdminRole.LLM
                        && modelInstallService.checkAndConsumePending(
                                bot.botUserId(), req.sendID)) {
                    log.info(
                            "file message with pending install marker; bot={} user={} msgId={}",
                            bot.botUserId(),
                            req.sendID,
                            req.serverMsgID);
                    // Enqueue a special task for model installation
                    String operationId = resolveOperationId(req);
                    OpenImTask task =
                            OpenImTask.single(
                                    req.serverMsgID,
                                    operationId,
                                    bot.botUserId(),
                                    req.sendID,
                                    req.senderNickname,
                                    "__INSTALL_MODEL__:" + req.content,
                                    req.seq,
                                    bot.botType(),
                                    bot.adminRole(),
                                    false);
                    enqueue(task, operationId, req.serverMsgID);
                }
                // No pending marker — just ACK (normal file message, not for us)
            }
        } catch (Exception e) {
            log.error(
                    "single-chat webhook handling failed; msgId={} err={}",
                    req.clientMsgID,
                    e.getMessage(),
                    e);
        }
        // Always ACK — never make OpenIM retry.
        return ack();
    }

    @PostMapping("/callbackAfterSendGroupMsgCommand")
    public Map<String, Object> handleGroupMsgCallback(@RequestBody CallbackMsgReq req) {
        try {
            if (req.contentType != OpenImConstants.CONTENT_TYPE_AT_TEXT) {
                return ack();
            }
            AtTextContent atc = parseAtTextContent(req.content);
            if (atc == null) {
                return ack();
            }
            // Multi-bot: find the first @-ed user that is a known bot.
            BotDirectory.BotInfo bot = null;
            for (String uid : atc.atUserList) {
                BotDirectory.BotInfo candidate = botDirectory.getBot(uid).orElse(null);
                if (candidate != null) {
                    bot = candidate;
                    break;
                }
            }
            if (bot == null) {
                // Nobody @-ed a bot; ACK and drop.
                return ack();
            }
            String operationId = resolveOperationId(req);
            OpenImTask task =
                    OpenImTask.group(
                            req.serverMsgID,
                            operationId,
                            bot.botUserId(),
                            req.sendID,
                            req.senderNickname,
                            atc.text,
                            req.seq,
                            req.groupID,
                            bot.botType(),
                            bot.adminRole());
            enqueue(task, operationId, req.serverMsgID);
        } catch (Exception e) {
            log.error(
                    "group webhook handling failed; msgId={} err={}",
                    req.clientMsgID,
                    e.getMessage(),
                    e);
        }
        return ack();
    }

    private void enqueue(OpenImTask task, String operationId, String serverMsgId) {
        try {
            inbox.enqueue(task);
            log.info(
                    "task enqueued; task={} op={} bot={} asker={} serverMsgId={}",
                    task.getTaskId(),
                    operationId,
                    task.getReceiveUserid(),
                    task.getSendUserid(),
                    serverMsgId);
        } catch (Exception e) {
            // Enqueue failure is serious (task lost), but we still ACK to avoid log spam from
            // retries.
            log.error(
                    "enqueue failed; task={} op={} err={}",
                    task.getTaskId(),
                    operationId,
                    e.getMessage(),
                    e);
        }
    }

    /** Single-chat content is a nested JSON: {@code {"content":"..."}}. */
    private String parseTextContent(String content) {
        try {
            JsonNode node = mapper.readTree(content);
            return node.path("content").asText(null);
        } catch (Exception e) {
            return null;
        }
    }

    /** Group @-message content: {@code {"text":"@bot ...","atUserList":["bot_001"]}}. */
    private AtTextContent parseAtTextContent(String content) {
        try {
            JsonNode node = mapper.readTree(content);
            String text = node.path("text").asText(null);
            java.util.List<String> atUsers = new java.util.ArrayList<>();
            JsonNode list = node.path("atUserList");
            if (list.isArray()) {
                list.forEach(n -> atUsers.add(n.asText()));
            }
            return new AtTextContent(text, atUsers);
        } catch (Exception e) {
            return null;
        }
    }

    /** Falls back to a synthetic id when OpenIM did not supply one (should not normally happen). */
    private String resolveOperationId(CallbackMsgReq req) {
        if (req.operationID != null && !req.operationID.isEmpty()) {
            return req.operationID;
        }
        String fallback =
                req.serverMsgID != null && !req.serverMsgID.isEmpty()
                        ? req.serverMsgID
                        : req.clientMsgID;
        if (fallback == null || fallback.isEmpty()) {
            fallback = UUID.randomUUID().toString();
        }
        return "openim-fallback-" + fallback;
    }

    private static Map<String, Object> ack() {
        // OpenIM CommonCallbackResp: errCode 0 = success.
        return Map.of("errCode", 0, "errMsg", "", "errDlt", "");
    }

    /** OpenIM webhook payload (afterMsgSaveDB / afterSendGroupMsg). */
    @JsonIgnoreProperties(ignoreUnknown = true)
    public static class CallbackMsgReq {
        /** Sender userID (the asking user). */
        public String sendID;

        /** Receiver userID — for single chat, this is the bot. */
        public String recvID;

        /** Group id (group chat only). */
        public String groupID;

        /** e.g. "callbackAfterMsgSaveDBCommand". */
        public String callbackCommand;

        public String serverMsgID;
        public String clientMsgID;
        public String operationID;
        public int senderPlatformID;
        public String senderNickname;

        /** 1 = single, 3 = group. */
        public int sessionType;

        /** 101 = text, 106 = @-mention. */
        public int contentType;

        /** JSON string — text: {@code {"content":"..."}}; @: {@code {"text":"..","atUserList":[...]}}. */
        public String content;

        public long seq;

        /** Extension field (JSON string). Used for auto_reply detection. */
        public String ex;
    }

    private record AtTextContent(String text, java.util.List<String> atUserList) {}
}
