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
import com.fasterxml.jackson.databind.ObjectMapper;
import io.agentscope.extensions.channel.openim.constant.AdminRole;
import io.agentscope.extensions.channel.openim.constant.BotType;
import io.agentscope.extensions.channel.openim.constant.OpenImConstants;
import java.util.UUID;

/**
 * A durable task enqueued from an OpenIM webhook and consumed by the inbox consumer.
 *
 * <p>Fields mirror {@code openim-bot-bridge/internal/queue/queue.go Task}, preserving the
 * idempotency key ({@link #serverMsgId}) and end-to-end tracing id ({@link #operationId}).
 */
@JsonIgnoreProperties(ignoreUnknown = true)
public class OpenImTask {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    /** This task's unique id (for log tracing). */
    private String taskId;

    /** OpenIM server message id — the idempotency key (stable across webhook retries). */
    private String serverMsgId;

    /** OpenIM end-to-end tracing id (auto-filled when missing from webhook). */
    private String operationId;

    /** The bot's userID (used as sendID when replying). */
    private String receiveUserid;

    /** The asking user's userID (recvID for single chat). */
    private String sendUserid;

    /** The asking user's nickname (logging only). */
    private String askNickname;

    /** The user's text question. */
    private String question;

    /** OpenIM message seq (mark-as-read, currently unused in v1). */
    private long seq;

    /** 1 = single chat, 3 = group chat. */
    private int sessionType;

    /** For group chat: the group id. For single chat: "". */
    private String groupId;

    /** Bot classification — SUPER (HarnessAgent) or NORMAL (dynamic LLM). */
    private BotType botType;

    /** Admin role for super bots (APP/LLM/NONE). Meaningful only when botType=SUPER. */
    private AdminRole adminRole;

    /** True when this message was sent by a bot auto-reply (detected via ex field). */
    private boolean fromAutoReply;

    /** Set to true when a tool (e.g. SendCardTool) has already sent a card this turn.
     *  Checked by dispatchTask to skip the text reply. */
    private boolean cardSent;

    /** Enqueue epoch millis (backlog monitoring). */
    private long enqueueAt;

    public OpenImTask() {}

    public static OpenImTask single(
            String serverMsgId,
            String operationId,
            String receiveUserid,
            String sendUserid,
            String askNickname,
            String question,
            long seq,
            BotType botType,
            AdminRole adminRole,
            boolean fromAutoReply) {
        OpenImTask t = new OpenImTask();
        t.taskId = UUID.randomUUID().toString();
        t.serverMsgId = serverMsgId;
        t.operationId = operationId;
        t.receiveUserid = receiveUserid;
        t.sendUserid = sendUserid;
        t.askNickname = askNickname;
        t.question = question;
        t.seq = seq;
        t.sessionType = OpenImConstants.SESSION_TYPE_SINGLE;
        t.groupId = "";
        t.botType = botType;
        t.adminRole = adminRole;
        t.fromAutoReply = fromAutoReply;
        t.enqueueAt = System.currentTimeMillis();
        return t;
    }

    public static OpenImTask group(
            String serverMsgId,
            String operationId,
            String receiveUserid,
            String sendUserid,
            String askNickname,
            String question,
            long seq,
            String groupId,
            BotType botType,
            AdminRole adminRole) {
        OpenImTask t = new OpenImTask();
        t.taskId = UUID.randomUUID().toString();
        t.serverMsgId = serverMsgId;
        t.operationId = operationId;
        t.receiveUserid = receiveUserid;
        t.sendUserid = sendUserid;
        t.askNickname = askNickname;
        t.question = question;
        t.seq = seq;
        t.sessionType = OpenImConstants.SESSION_TYPE_GROUP;
        t.groupId = groupId;
        t.botType = botType;
        t.adminRole = adminRole;
        t.enqueueAt = System.currentTimeMillis();
        return t;
    }

    public String toJson() {
        try {
            return MAPPER.writeValueAsString(this);
        } catch (Exception e) {
            throw new IllegalStateException("serialize OpenImTask failed", e);
        }
    }

    public static OpenImTask fromJson(String json) {
        try {
            return MAPPER.readValue(json, OpenImTask.class);
        } catch (Exception e) {
            String causeMsg = e.getCause() != null ? " cause=" + e.getCause().getMessage() : "";
            throw new IllegalStateException(
                    "deserialize OpenImTask failed: "
                            + e.getClass().getSimpleName()
                            + ": "
                            + e.getMessage()
                            + causeMsg
                            + " json="
                            + truncate(json, 200),
                    e);
        }
    }

    private static String truncate(String s, int n) {
        return s == null ? "null" : (s.length() <= n ? s : s.substring(0, n) + "...");
    }

    public boolean isSingleChat() {
        return sessionType == OpenImConstants.SESSION_TYPE_SINGLE;
    }

    public String getTaskId() {
        return taskId;
    }

    public void setTaskId(String taskId) {
        this.taskId = taskId;
    }

    public String getServerMsgId() {
        return serverMsgId;
    }

    public void setServerMsgId(String serverMsgId) {
        this.serverMsgId = serverMsgId;
    }

    public String getOperationId() {
        return operationId;
    }

    public void setOperationId(String operationId) {
        this.operationId = operationId;
    }

    public String getReceiveUserid() {
        return receiveUserid;
    }

    public void setReceiveUserid(String receiveUserid) {
        this.receiveUserid = receiveUserid;
    }

    public String getSendUserid() {
        return sendUserid;
    }

    public void setSendUserid(String sendUserid) {
        this.sendUserid = sendUserid;
    }

    public String getAskNickname() {
        return askNickname;
    }

    public void setAskNickname(String askNickname) {
        this.askNickname = askNickname;
    }

    public String getQuestion() {
        return question;
    }

    public void setQuestion(String question) {
        this.question = question;
    }

    public long getSeq() {
        return seq;
    }

    public void setSeq(long seq) {
        this.seq = seq;
    }

    public int getSessionType() {
        return sessionType;
    }

    public void setSessionType(int sessionType) {
        this.sessionType = sessionType;
    }

    public String getGroupId() {
        return groupId;
    }

    public void setGroupId(String groupId) {
        this.groupId = groupId;
    }

    public long getEnqueueAt() {
        return enqueueAt;
    }

    public void setEnqueueAt(long enqueueAt) {
        this.enqueueAt = enqueueAt;
    }

    public BotType getBotType() {
        return botType;
    }

    public void setBotType(BotType botType) {
        this.botType = botType;
    }

    public AdminRole getAdminRole() {
        return adminRole;
    }

    public void setAdminRole(AdminRole adminRole) {
        this.adminRole = adminRole;
    }

    /** True if this task targets a super bot (level=2, HarnessAgent path). */
    public boolean isSuperBot() {
        return botType == BotType.SUPER;
    }

    /** True if the inbound message was sent by a bot auto-reply (detected via ex field). */
    public boolean isFromAutoReply() {
        return fromAutoReply;
    }

    public void setFromAutoReply(boolean fromAutoReply) {
        this.fromAutoReply = fromAutoReply;
    }

    public boolean isCardSent() {
        return cardSent;
    }

    public void setCardSent(boolean cardSent) {
        this.cardSent = cardSent;
    }
}
