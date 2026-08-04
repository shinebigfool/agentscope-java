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

import com.fasterxml.jackson.databind.ObjectMapper;
import io.agentscope.core.message.TextBlock;
import io.agentscope.core.message.ToolResultBlock;
import io.agentscope.core.tool.ToolBase;
import io.agentscope.core.tool.ToolCallParam;
import io.agentscope.extensions.channel.openim.OpenImChannel;
import io.agentscope.extensions.channel.openim.webhook.OpenImServerClient;
import io.agentscope.extensions.channel.openim.webhook.OpenImTask;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import reactor.core.publisher.Mono;

/**
 * Sends an interactive card message (confirm/form/select) to the user via OpenIM Custom
 * contentType. The card is purely a UI artifact — when the user submits, the data is sent
 * back as a plain text message into the same conversation, and the LLM continues processing.
 *
 * <p>The card carries {@code send_userid} + {@code receive_userid} so the callback endpoint
 * (admin-api /api/card-interaction) knows which conversation to inject the reply into. The field
 * names follow OpenIM message direction: {@code send_userid} = the user who clicks the card,
 * {@code receive_userid} = the bot that owns the conversation.
 *
 * <p>Three card types:
 *
 * <ul>
 *   <li><b>confirm</b> — buttons (e.g. "确认取消" / "保留")
 *   <li><b>form</b> — input fields with a submit button
 *   <li><b>select</b> — checkbox options with a submit button
 * </ul>
 */
public class SendCardTool extends ToolBase {

    private static final org.slf4j.Logger LOGGER =
            org.slf4j.LoggerFactory.getLogger(SendCardTool.class);
    private static final ObjectMapper mapper = new ObjectMapper();
    private final OpenImServerClient openImClient;
    private static final Logger log = LoggerFactory.getLogger(SendCardTool.class);

    public SendCardTool(OpenImServerClient openImClient) {
        super(
                ToolBase.builder()
                        .name("send_card")
                        .description(
                                "发送交互卡片消息给用户。当需要用户确认、填写表单或选择选项时使用。"
                                        + "用户提交后，提交内容会自动作为消息发回给你，你继续处理。"
                                        + "卡片类型：confirm(确认按钮，如确认取消)、form(表单，如填写用户信息)、"
                                        + "select(多选，如选择完成哪些待办)。"
                                        + "重要：调用此工具后不要再发文字回复，卡片本身就是对用户的回复。")
                        .inputSchema(buildSchema())
                        .readOnly(false)
                        .concurrencySafe(true));
        this.openImClient = openImClient;
    }

    private static Map<String, Object> buildSchema() {
        Map<String, Object> schema = new HashMap<>();
        schema.put("type", "object");
        Map<String, Object> props = new HashMap<>();
        props.put(
                "card_type",
                Map.of(
                        "type", "string",
                        "description", "卡片类型: confirm(确认按钮)/form(表单)/select(选择)",
                        "enum", List.of("confirm", "form", "select")));
        props.put("title", Map.of("type", "string", "description", "卡片标题"));
        props.put("text", Map.of("type", "string", "description", "卡片描述文本"));
        props.put(
                "buttons",
                Map.of(
                        "type", "array",
                        "description", "confirm类型: 按钮列表",
                        "items",
                                Map.of(
                                        "type",
                                        "object",
                                        "properties",
                                        Map.of(
                                                "id",
                                                        Map.of(
                                                                "type",
                                                                "string",
                                                                "description",
                                                                "按钮ID"),
                                                "label",
                                                        Map.of(
                                                                "type",
                                                                "string",
                                                                "description",
                                                                "按钮文字")))));
        props.put(
                "fields",
                Map.of(
                        "type", "array",
                        "description", "form类型: 表单字段",
                        "items",
                                Map.of(
                                        "type",
                                        "object",
                                        "properties",
                                        Map.of(
                                                "id", Map.of("type", "string"),
                                                "label", Map.of("type", "string"),
                                                "type",
                                                        Map.of(
                                                                "type",
                                                                "string",
                                                                "description",
                                                                "text/datetime/number"),
                                                "required", Map.of("type", "boolean")))));
        props.put(
                "options",
                Map.of(
                        "type", "array",
                        "description", "select类型: 选项列表",
                        "items",
                                Map.of(
                                        "type",
                                        "object",
                                        "properties",
                                        Map.of(
                                                "id", Map.of("type", "string"),
                                                "label", Map.of("type", "string")))));
        schema.put("properties", props);
        schema.put("required", List.of("card_type", "title", "text"));
        return schema;
    }

    @Override
    public Mono<ToolResultBlock> callAsync(ToolCallParam param) {
        String callId =
                param.getToolUseBlock() != null ? param.getToolUseBlock().getId() : getName();

        var ctx = param.getRuntimeContext();
        String recvUserId = ctx != null ? ctx.getUserId() : null;
        if (recvUserId == null || recvUserId.isEmpty()) {
            return Mono.just(resultBlock(callId, "错误：无法确定目标用户ID。"));
        }

        // bot_user_id: from the current task (set by OpenImChannel.dispatchTask).
        OpenImTask task = OpenImChannel.currentTask();
        String botUserId = task != null ? task.getReceiveUserid() : "";
        LOGGER.info("send_card: botUserId={} recvUserId={}", botUserId, recvUserId);
        if (botUserId.isEmpty()) {
            return Mono.just(resultBlock(callId, "错误：无法确定AI助手ID。"));
        }

        Map<String, Object> input = new HashMap<>(param.getInput());
        String cardType = (String) input.get("card_type");
        String title = (String) input.getOrDefault("title", "");
        String text = (String) input.getOrDefault("text", "");

        // Build card JSON — no action/data, just UI structure + conversation routing info.
        // Field names follow OpenIM message direction (send_id/recv_id): the card carries
        // send_userid (= the user who will click the card) and receive_userid (= the bot that
        // owns the conversation), so the front-end can submit them directly to
        // /api/card-interaction
        // without renaming.
        Map<String, Object> card = new HashMap<>();
        card.put("card_type", cardType);
        card.put("card_id", UUID.randomUUID().toString().replace("-", "").substring(0, 16));
        card.put("send_userid", recvUserId);
        card.put("receive_userid", botUserId);
        card.put("title", title);
        card.put("text", text);

        switch (cardType) {
            case "confirm" -> {
                Object buttons = input.get("buttons");
                if (buttons == null) {
                    return Mono.just(resultBlock(callId, "错误：confirm类型需要buttons参数。"));
                }
                card.put("buttons", buttons);
            }
            case "form" -> {
                Object fields = input.get("fields");
                if (fields == null) {
                    return Mono.just(resultBlock(callId, "错误：form类型需要fields参数。"));
                }
                card.put("fields", fields);
            }
            case "select" -> {
                Object options = input.get("options");
                if (options == null) {
                    return Mono.just(resultBlock(callId, "错误：select类型需要options参数。"));
                }
                card.put("options", options);
                card.put("multi", input.getOrDefault("multi", true));
            }
            default -> {
                return Mono.just(resultBlock(callId, "错误：不支持的卡片类型：" + cardType));
            }
        }

        try {
            String cardJson = mapper.writeValueAsString(card);
            String opId = "card-" + System.currentTimeMillis();
            // Resolve bot nickname from BotDirectory (same as deliverReply does).
            String botNickname = botUserId;
            if (task != null) {
                var bd = io.agentscope.extensions.channel.openim.OpenImChannel.getBotDirectory();
                if (bd != null) {
                    botNickname =
                            bd.getBot(botUserId)
                                    .map(
                                            io.agentscope.extensions.channel.openim.bot.BotDirectory
                                                            .BotInfo
                                                    ::nickname)
                                    .filter(n -> n != null && !n.isEmpty())
                                    .orElse(botUserId);
                }
            }
            openImClient.sendCardMsg(botUserId, botNickname, recvUserId, cardJson, opId, null);
            // Mark on the task so dispatchTask knows to skip the text reply.
            if (task != null) {
                task.setCardSent(true);
            }
            return Mono.just(
                    resultBlock(
                            callId, "卡片已发送给用户（" + cardType + "：" + title + "）。等待用户交互后你将收到提交内容。"));
        } catch (Exception e) {
            return Mono.just(resultBlock(callId, "发送卡片失败：" + e.getMessage()));
        }
    }

    private ToolResultBlock resultBlock(String callId, String text) {
        return new ToolResultBlock(callId, getName(), TextBlock.builder().text(text).build());
    }
}
