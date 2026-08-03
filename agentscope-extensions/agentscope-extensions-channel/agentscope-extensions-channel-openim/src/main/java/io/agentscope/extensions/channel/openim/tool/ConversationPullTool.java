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
package io.agentscope.extensions.channel.openim.tool;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.agentscope.core.message.TextBlock;
import io.agentscope.core.message.ToolResultBlock;
import io.agentscope.core.tool.ToolBase;
import io.agentscope.core.tool.ToolCallParam;
import io.agentscope.extensions.channel.openim.webhook.OpenImServerClient;
import java.util.HashMap;
import java.util.Map;
import reactor.core.publisher.Mono;

/**
 * Cross-conversation PULL tools for the secretary agent (D1). These let the secretary read a user's
 * conversations and messages across all their chats — not just the current (secretary) conversation
 * — so it can summarize, extract schedules/todos, and provide proactive digests.
 *
 * <p>Two tools:
 *
 * <ul>
 *   <li><b>list_conversations</b> — lists the user's recent conversations (counterparty name,
 *       latest message preview, unread count).
 *   <li><b>read_conversation</b> — pulls recent messages from a specific conversation (by
 *       conversationID), letting the secretary analyze their content.
 * </ul>
 *
 * <p>The {@code user_id} parameter is resolved from the runtime context (the user who is chatting
 * with the secretary). The LLM does not need to know it — but can override for cross-user lookups.
 */
public class ConversationPullTool extends ToolBase {

    private static final ObjectMapper mapper = new ObjectMapper();

    private final OpenImServerClient openImClient;
    private final boolean listMode; // true = list_conversations, false = read_conversation
    // Optional: for RBAC permission check (P3). null = skip check (backward compatible).
    private final AdminApiClient adminClient;

    public ConversationPullTool(OpenImServerClient openImClient, boolean listMode) {
        this(openImClient, listMode, null);
    }

    public ConversationPullTool(
            OpenImServerClient openImClient, boolean listMode, AdminApiClient adminClient) {
        super(
                ToolBase.builder()
                        .name(listMode ? "list_conversations" : "read_conversation")
                        .description(
                                listMode
                                        ? "查看用户的所有会话列表（包括和其他人的单聊、群聊），返回每个会话的对方"
                                                + "昵称、最新消息预览、未读数。当用户问'我有什么消息/有谁找过我'"
                                                + "时调用。秘书也可以定时调此工具做主动汇总。"
                                        : "读取用户某个会话的近期消息内容（最多50条）。传入 conversationID"
                                                + "（可从 list_conversations 获取）。"
                                                + "秘书通过此工具读取用户和其他人的对话，从中提取日程、待办等"
                                                + "信息。当用户问'张三跟我说了什么'或秘书做汇总时调用。")
                        .inputSchema(
                                listMode
                                        ? Map.of(
                                                "type",
                                                "object",
                                                "properties",
                                                Map.of(
                                                        "user_id",
                                                        str(
                                                                "要查看会话列表的用户ID" + "（默认当前用户，可不填）",
                                                                false)))
                                        : Map.of(
                                                "type",
                                                "object",
                                                "properties",
                                                Map.of(
                                                        "user_id",
                                                                str("用户ID（默认当前用户，" + "可不填）", false),
                                                        "conversation_id",
                                                                str(
                                                                        "会话ID（格式如 si_userA_userB，可从"
                                                                            + " list_conversations"
                                                                            + " 获取）",
                                                                        true)),
                                                "required",
                                                java.util.List.of("conversation_id")))
                        .readOnly(true)
                        .concurrencySafe(true));
        this.openImClient = openImClient;
        this.listMode = listMode;
        this.adminClient = adminClient;
    }

    @Override
    public Mono<ToolResultBlock> callAsync(ToolCallParam param) {
        String callId =
                param.getToolUseBlock() != null ? param.getToolUseBlock().getId() : getName();

        // Resolve user_id: from input, or from runtime context (the user chatting with secretary)
        var ctx = param.getRuntimeContext();
        String runtimeUserId = ctx != null ? ctx.getUserId() : null;

        Map<String, Object> input = new HashMap<>(param.getInput());
        String userId = (String) input.getOrDefault("user_id", runtimeUserId);
        org.slf4j.LoggerFactory.getLogger(ConversationPullTool.class.getName())
                .info(
                        "{} called; input_user_id={} runtime_user_id={}",
                        getName(),
                        input.get("user_id"),
                        runtimeUserId);
        if (userId == null || userId.isEmpty()) {
            return Mono.just(resultBlock(callId, "错误：无法确定用户ID。请在参数中指定 user_id。"));
        }

        // RBAC permission check: must check the CALLER (runtimeUserId = secretary/user who
        // initiated the chat), NOT the target userId (whose conversations are being read).
        // Without this fix, the check validates the target user's permissions instead of the
        // caller's — defeating the purpose of the permission gate.
        if (adminClient != null && runtimeUserId != null) {
            String callerOrgId = adminClient.getUserOrgId(runtimeUserId);
            if (!adminClient.checkPermission(runtimeUserId, callerOrgId, getName())) {
                return Mono.just(resultBlock(callId, "无权限调用此操作：" + getName()));
            }
        }

        String opId = "pull-" + getName() + "-" + System.currentTimeMillis();

        try {
            if (listMode) {
                JsonNode resp = openImClient.listConversations(userId, opId);
                return Mono.just(resultBlock(callId, formatConversationList(resp)));
            } else {
                String conversationId = (String) input.get("conversation_id");
                if (conversationId == null || conversationId.isEmpty()) {
                    return Mono.just(resultBlock(callId, "错误：conversation_id 参数必填。"));
                }
                JsonNode resp = openImClient.pullConversationMessages(userId, conversationId, opId);
                return Mono.just(resultBlock(callId, formatMessages(resp, conversationId)));
            }
        } catch (Exception e) {
            return Mono.just(resultBlock(callId, "读取会话数据失败: " + e.getMessage()));
        }
    }

    /** Formats the conversation list response into a concise text for the LLM. */
    private String formatConversationList(JsonNode resp) {
        if (resp == null || resp.get("errCode").asInt() != 0) {
            return "查询会话列表失败: " + (resp != null ? resp.get("errMsg").asText() : "无响应");
        }
        // OpenIM response: data.conversationElems[] (NOT data[] directly)
        // Each elem: { conversationID, unreadCount, msgInfo: { senderName, contentType, content,
        // sessionType } }
        JsonNode dataNode = resp.get("data");
        if (dataNode == null) {
            return "用户当前没有任何会话。";
        }
        JsonNode elems = dataNode.get("conversationElems");
        if (elems == null || !elems.isArray() || elems.isEmpty()) {
            return "用户当前没有任何会话。";
        }
        StringBuilder sb = new StringBuilder("用户最近会话列表：\n");
        for (JsonNode elem : elems) {
            String convId = elem.path("conversationID").asText("");
            int unread = elem.path("unreadCount").asInt(0);
            JsonNode msgInfo = elem.path("msgInfo");
            String senderName = msgInfo.path("senderName").asText("未知");
            int sessionType = msgInfo.path("sessionType").asInt(0);
            int contentType = msgInfo.path("contentType").asInt(0);
            String content = msgInfo.path("content").asText("");
            // content is a JSON string like {"content":"明天上午10点开会"}
            if (content.startsWith("{")) {
                try {
                    JsonNode contentNode = mapper.readTree(content);
                    content =
                            contentNode
                                    .path("content")
                                    .asText(contentNode.path("text").asText(content));
                } catch (Exception ignored) {
                }
            }
            if (content.length() > 80) content = content.substring(0, 80) + "...";
            String type = sessionType == 1 ? "单聊" : sessionType == 3 ? "群聊" : "其他";
            sb.append(
                    String.format(
                            "- [%s] %s（%s）%s%s\n",
                            convId,
                            senderName,
                            type,
                            content.isEmpty() ? "" : "：" + content,
                            unread > 0 ? " [未读" + unread + "]" : ""));
        }
        return sb.toString();
    }

    /** Formats pulled messages into a readable transcript for the LLM. */
    private String formatMessages(JsonNode resp, String conversationId) {
        if (resp == null || resp.get("errCode").asInt() != 0) {
            return "读取会话消息失败: " + (resp != null ? resp.get("errMsg").asText() : "无响应");
        }
        // OpenIM response: data.msgs.{conversationID}.Msgs[]
        JsonNode dataNode = resp.get("data");
        if (dataNode == null || !dataNode.has("msgs")) {
            return "会话 " + conversationId + " 没有近期消息。";
        }
        JsonNode convMsgs = dataNode.get("msgs").get(conversationId);
        if (convMsgs == null) {
            return "会话 " + conversationId + " 没有近期消息。";
        }
        JsonNode msgList = convMsgs.get("Msgs");
        if (msgList == null || !msgList.isArray() || msgList.isEmpty()) {
            return "会话 " + conversationId + " 没有近期消息。";
        }
        StringBuilder sb = new StringBuilder("会话 ").append(conversationId).append(" 近期消息：\n");
        for (JsonNode msg : msgList) {
            String nickname = msg.path("senderNickname").asText(msg.path("sendID").asText("未知"));
            int contentType = msg.path("contentType").asInt(0);
            // OpenIM encodes content as base64. Decode it, then parse inner JSON.
            String rawContent = msg.path("content").asText("");
            String text = decodeContent(rawContent);
            if (contentType != 101) {
                text = "[非文本消息 type=" + contentType + "]";
            }
            if (text.length() > 200) text = text.substring(0, 200) + "...";
            sb.append(String.format("%s: %s\n", nickname, text));
        }
        return sb.toString();
    }

    /** Decodes OpenIM content: base64 → JSON string → extract "content" field. */
    private static String decodeContent(String raw) {
        if (raw == null || raw.isEmpty()) return "";
        // Try base64 decode first (OpenIM v3 stores content as base64)
        try {
            byte[] decoded = java.util.Base64.getDecoder().decode(raw);
            String jsonStr = new String(decoded, java.nio.charset.StandardCharsets.UTF_8);
            // Parse inner JSON: {"content":"实际消息"}
            JsonNode node = mapper.readTree(jsonStr);
            return node.path("content").asText(node.path("text").asText(jsonStr));
        } catch (Exception e) {
            // Not base64 — try as raw JSON
            try {
                JsonNode node = mapper.readTree(raw);
                return node.path("content").asText(node.path("text").asText(raw));
            } catch (Exception ignored) {
                return raw;
            }
        }
    }

    private ToolResultBlock resultBlock(String callId, String text) {
        return new ToolResultBlock(callId, getName(), TextBlock.builder().text(text).build());
    }

    private static Map<String, Object> str(String desc, boolean required) {
        Map<String, Object> m = new HashMap<>();
        m.put("type", "string");
        m.put("description", desc);
        return m;
    }
}
