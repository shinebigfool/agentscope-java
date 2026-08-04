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

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import io.agentscope.extensions.channel.openim.constant.OpenImConstants;
import java.io.IOException;
import java.time.Duration;
import java.util.UUID;
import okhttp3.MediaType;
import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.RequestBody;
import okhttp3.Response;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * HTTP client for the OpenIM admin API (token acquisition + message sending).
 *
 * <p>Ported from {@code openim-bot-bridge/internal/openim/client.go}. Key behaviours preserved:
 *
 * <ul>
 *   <li>Admin token is cached in-memory; on a token-related error a refresh + single retry is
 *       performed.
 *   <li>Every request carries the {@code operationID} header (end-to-end tracing).
 *   <li>Group messages set both {@code recvID} and {@code groupID} to the group id (OpenIM binding
 *       requires this for sessionType=3).
 * </ul>
 */
public class OpenImServerClient {

    private static final Logger log = LoggerFactory.getLogger(OpenImServerClient.class);
    private static final MediaType JSON = MediaType.get("application/json; charset=utf-8");

    /** OpenIM errCode values that indicate the cached admin token is stale. */
    private static final int[] TOKEN_ERROR_CODES = {
        70001, 70002, 70003, 70004, 70005, 70006, 70007, 70008, 70009, 70010, 1507
    };

    private final String apiUrl;
    private final String secret;
    private final String adminUserId;
    private final OkHttpClient http;
    private final ObjectMapper mapper = new ObjectMapper();

    // Cached admin token; guarded by this. Refreshed on token-class errors.
    private volatile String adminToken;

    public OpenImServerClient(String apiUrl, String secret, String adminUserId, Duration timeout) {
        this.apiUrl = stripTrailingSlash(apiUrl);
        this.secret = secret;
        this.adminUserId = adminUserId;
        this.http =
                new OkHttpClient.Builder()
                        .callTimeout(timeout)
                        .connectTimeout(Duration.ofSeconds(10))
                        .readTimeout(timeout)
                        .writeTimeout(timeout)
                        .build();
    }

    /**
     * Eagerly fetch and cache the admin token. Call once at startup to validate connectivity.
     *
     * @return the token (also cached for later use)
     */
    public String warmUpToken() {
        return refreshAdminToken();
    }

    /**
     * Sends a text message to a single-chat peer.
     *
     * @param sendId the bot's userID
     * @param senderNickname the bot's display nickname
     * @param recvId the target user's userID
     * @param text the reply text
     * @param operationId end-to-end tracing id (auto-generated when blank)
     */
    public void sendTextMsg(
            String sendId, String senderNickname, String recvId, String text, String operationId) {
        sendTextMsg(sendId, senderNickname, recvId, text, operationId, null);
    }

    /**
     * Sends a text message to a single-chat peer with an extension (ex) field.
     *
     * @param ex the extension JSON string (e.g. {@code {"auto_reply":true}}). Null/empty = no ex.
     */
    public void sendTextMsg(
            String sendId,
            String senderNickname,
            String recvId,
            String text,
            String operationId,
            String ex) {
        sendWithRetry(
                sendId,
                senderNickname,
                recvId,
                "",
                text,
                OpenImConstants.SESSION_TYPE_SINGLE,
                operationId,
                ex);
    }

    /**
     * Sends a text message to a group.
     *
     * @param sendId the bot's userID
     * @param senderNickname the bot's display nickname
     * @param groupId the target group id (used as both recvId and groupId)
     * @param text the reply text
     * @param operationId end-to-end tracing id (auto-generated when blank)
     */
    public void sendTextMsgToGroup(
            String sendId, String senderNickname, String groupId, String text, String operationId) {
        sendWithRetry(
                sendId,
                senderNickname,
                groupId,
                groupId,
                text,
                OpenImConstants.SESSION_TYPE_GROUP,
                operationId,
                null);
    }

    /**
     * Sends a custom (card) message to a single-chat peer. The card JSON is sent as-is in the
     * content field with contentType=Custom(110). OpenIM stores and delivers it verbatim — the
     * client is responsible for rendering.
     *
     * @param sendId the bot's userID
     * @param senderNickname display name
     * @param recvId target user's userID
     * @param cardJson the card payload JSON string (e.g. {"card_type":"confirm",...})
     * @param operationId tracing id
     * @param ex optional extension field (auto_reply marker)
     */
    public void sendCardMsg(
            String sendId,
            String senderNickname,
            String recvId,
            String cardJson,
            String operationId,
            String ex) {
        doWithToken(
                token ->
                        doSendCustom(
                                token,
                                sendId,
                                senderNickname,
                                recvId,
                                "",
                                cardJson,
                                OpenImConstants.SESSION_TYPE_SINGLE,
                                operationId,
                                ex),
                operationId);
    }

    /**
     * Marks a single-chat conversation as read on behalf of the bot, so the bot's unread badge
     * stays clean. Ported from {@code openim-bot-bridge} {@code MarkConversationAsRead}.
     *
     * <p>Call this <em>before</em> dispatching the agent run, otherwise the bot's own reply bumps
     * the seq and the hasReadSeq would lag behind.
     *
     * @param userId the bot's userID (whose conversation is marked read)
     * @param conversationId the single-chat conversation id ({@code "si_" + sorted(userIds)})
     * @param hasReadSeq the seq of the inbound message to mark read
     * @param operationId end-to-end tracing id (auto-generated when blank)
     */
    public void markConversationAsRead(
            String userId, String conversationId, long hasReadSeq, String operationId) {
        doWithToken(
                token -> {
                    ObjectNode body = mapper.createObjectNode();
                    body.put("conversationID", conversationId);
                    body.put("userID", userId);
                    body.put("hasReadSeq", hasReadSeq);
                    post(apiUrl + "/msg/mark_conversation_as_read", body, token, operationId);
                },
                operationId);
    }

    // ------------------------------------------------------------------
    // PULL APIs — cross-conversation read for secretary agent (D1)
    // ------------------------------------------------------------------

    /**
     * Gets a user token for the given userId, using the admin token for authentication. This is
     * needed because OpenIM conversation/message APIs require a user-scoped token (not the admin
     * token), as they resolve the caller identity from the token.
     *
     * @param userId the target user
     * @param operationId tracing id
     * @return the user token string, or null on failure
     */
    public String getUserTokenForPull(String userId, String operationId) {
        String opId = ensureOperationId(operationId, "openim-user-token");
        final String[] tokenHolder = new String[1];
        doWithToken(
                adminToken -> {
                    ObjectNode body = mapper.createObjectNode();
                    body.put("userID", userId);
                    body.put("secret", secret);
                    body.put("platform", 1);
                    JsonNode resp = post(apiUrl + "/auth/get_user_token", body, adminToken, opId);
                    if (resp != null && resp.get("errCode").asInt() == 0) {
                        tokenHolder[0] = resp.get("data").get("token").asText();
                    }
                },
                opId);
        return tokenHolder[0];
    }

    /**
     * Lists a user's conversations (cross-conversation access for the secretary). Uses a user token
     * (not admin token) because OpenIM conversation APIs resolve caller identity from the token.
     *
     * @param userId the user whose conversations to list
     * @param operationId tracing id
     * @return JSON response from OpenIM {@code /conversation/get_sorted_conversation_list}
     */
    public JsonNode listConversations(String userId, String operationId) {
        String opId = ensureOperationId(operationId, "openim-list-conv");
        // Get user token (conversation API needs user-scoped auth, not admin)
        String userToken = getUserTokenForPull(userId, opId);
        if (userToken == null) {
            log.warn("listConversations: failed to get user token for userId={}", userId);
            return mapper.createObjectNode()
                    .put("errCode", -1)
                    .put("errMsg", "无法获取用户token，可能用户不存在");
        }
        log.info("listConversations: got user token for userId={}", userId);
        ObjectNode body = mapper.createObjectNode();
        body.put("userID", userId);
        body.put(
                "pagination", mapper.createObjectNode().put("pageNumber", 1).put("showNumber", 20));
        JsonNode resp =
                post(apiUrl + "/conversation/get_sorted_conversation_list", body, userToken, opId);
        log.info(
                "listConversations: userId={} errCode={} conversationTotal={}",
                userId,
                resp != null ? resp.path("errCode").asInt(-99) : -99,
                resp != null ? resp.path("data").path("conversationTotal").asInt(-1) : -1);
        return resp;
    }

    /**
     * Pulls recent messages from a conversation by seq range. Uses a user token for the same reason
     * as {@link #listConversations}.
     *
     * @param userId the user whose conversation to read
     * @param conversationId the conversation to pull from (e.g. "si_userA_userB")
     * @param operationId tracing id
     * @return JSON response containing message list
     */
    public JsonNode pullConversationMessages(
            String userId, String conversationId, String operationId) {
        String opId = ensureOperationId(operationId, "openim-pull-msg");
        String userToken = getUserTokenForPull(userId, opId);
        if (userToken == null) {
            return mapper.createObjectNode()
                    .put("errCode", -1)
                    .put("errMsg", "无法获取用户token，可能用户不存在");
        }
        // Step 1: get max seq for this conversation
        ObjectNode seqBody = mapper.createObjectNode();
        seqBody.put("userID", userId);
        JsonNode seqResp =
                post(
                        apiUrl + "/msg/get_conversations_has_read_and_max_seq",
                        seqBody,
                        userToken,
                        opId);
        // OpenIM returns seq info under data.seqs (NOT data.msgRange)
        JsonNode seqMap =
                seqResp != null && seqResp.has("data") ? seqResp.get("data").get("seqs") : null;
        if (seqMap == null || !seqMap.has(conversationId)) {
            return mapper.createObjectNode()
                    .put("errCode", 0)
                    .set("data", mapper.createArrayNode());
        }
        long maxSeq = seqMap.get(conversationId).get("maxSeq").asLong();
        long beginSeq = Math.max(1, maxSeq - 50);
        // Step 2: pull messages using seqRanges format (NOT beginSeq/endSeq)
        ObjectNode pullBody = mapper.createObjectNode();
        pullBody.put("userID", userId);
        // seqRanges is an array of {conversationID, begin, end, num}
        ArrayNode seqRanges = pullBody.putArray("seqRanges");
        ObjectNode range = seqRanges.addObject();
        range.put("conversationID", conversationId);
        range.put("begin", beginSeq);
        range.put("end", maxSeq);
        range.put("num", (int) Math.min(50, maxSeq - beginSeq + 1));
        return post(apiUrl + "/msg/pull_msg_by_seq", pullBody, userToken, opId);
    }

    // ------------------------------------------------------------------
    //  Internals
    // ------------------------------------------------------------------

    /** Returns the cached admin token for external callers (e.g. ModelInstallService). */
    public String getAdminTokenForExternalUse() {
        return getAdminTokenCached();
    }

    /** Returns the cached token, fetching on first use. */
    private String getAdminTokenCached() {
        String token = adminToken;
        if (token != null && !token.isEmpty()) {
            return token;
        }
        synchronized (this) {
            if (adminToken == null || adminToken.isEmpty()) {
                adminToken = fetchAdminToken();
            }
            return adminToken;
        }
    }

    private String refreshAdminToken() {
        synchronized (this) {
            adminToken = fetchAdminToken();
            return adminToken;
        }
    }

    /**
     * Calls {@code POST /auth/get_admin_token} with the shared secret. This endpoint is
     * whitelisted (no token header) and uses plain-text secret matching.
     */
    private String fetchAdminToken() {
        ObjectNode body = mapper.createObjectNode();
        body.put("secret", secret);
        body.put("userID", adminUserId);

        String opId = ensureOperationId(null, "openim-token");
        JsonNode resp = post(apiUrl + "/auth/get_admin_token", body, null, opId);
        // errCode != 0 is surfaced as OpenImApiException by post()
        return resp.get("data").get("token").asText();
    }

    /**
     * Sends a message, refreshing the token once if the call fails with a token-class error.
     *
     * @param recvId single-chat → user id; group-chat → group id
     * @param groupId single-chat → ""; group-chat → group id
     */
    private void sendWithRetry(
            String sendId,
            String senderNickname,
            String recvId,
            String groupId,
            String text,
            int sessionType,
            String operationId,
            String ex) {
        String opId = ensureOperationId(operationId, "openim-send");
        doWithToken(
                token ->
                        doSend(
                                token,
                                sendId,
                                senderNickname,
                                recvId,
                                groupId,
                                text,
                                sessionType,
                                opId,
                                ex),
                opId);
    }

    /**
     * Runs an API call with the cached admin token; on a token-class error, refreshes once and
     * retries. Shared by {@link #sendWithRetry} and {@link #markConversationAsRead}.
     */
    private void doWithToken(TokenAction action, String operationId) {
        String token = getAdminTokenCached();
        try {
            action.run(token);
        } catch (OpenImApiException e) {
            if (e.isTokenError()) {
                log.warn("admin token invalid, refreshing; errCode={}", e.errCode);
                String newToken = refreshAdminToken();
                action.run(newToken);
            } else {
                throw e;
            }
        }
    }

    /** A single OpenIM API call parameterized by the bearer token. */
    @FunctionalInterface
    private interface TokenAction {
        void run(String token);
    }

    private void doSend(
            String token,
            String sendId,
            String senderNickname,
            String recvId,
            String groupId,
            String text,
            int sessionType,
            String operationId,
            String ex) {
        ObjectNode content = mapper.createObjectNode();
        content.put("content", text);

        ObjectNode body = mapper.createObjectNode();
        body.put("sendID", sendId);
        body.put("recvID", recvId);
        body.put("groupID", groupId);
        body.put("senderPlatformID", 1);
        body.put("senderNickname", senderNickname);
        body.put("sessionType", sessionType);
        body.put("contentType", OpenImConstants.CONTENT_TYPE_TEXT);
        body.set("content", content);
        body.put("sendTime", System.currentTimeMillis());
        // Extension field: marks this as a bot auto-reply (for loop prevention on the receiver).
        if (ex != null && !ex.isEmpty()) {
            body.put("ex", ex);
        }

        post(apiUrl + "/msg/send_msg", body, token, operationId);
    }

    /** Sends a custom (card) message — contentType=110. open-im requires content to be
     * CustomElem format: {"data":"<card JSON string>","description":"..."}. */
    private void doSendCustom(
            String token,
            String sendId,
            String senderNickname,
            String recvId,
            String groupId,
            String cardJson,
            int sessionType,
            String operationId,
            String ex) {
        ObjectNode body = mapper.createObjectNode();
        body.put("sendID", sendId);
        body.put("recvID", recvId);
        body.put("groupID", groupId);
        body.put("senderPlatformID", 1);
        body.put("senderNickname", senderNickname);
        body.put("sessionType", sessionType);
        body.put("contentType", OpenImConstants.CONTENT_TYPE_CUSTOM);
        // open-im CustomElem requires {"data":"<string>"} — the card JSON goes inside data as a
        // string.
        ObjectNode customElem = mapper.createObjectNode();
        customElem.put("data", cardJson);
        customElem.put("description", "interactive_card");
        body.set("content", customElem);
        body.put("sendTime", System.currentTimeMillis());
        if (ex != null && !ex.isEmpty()) {
            body.put("ex", ex);
        }
        post(apiUrl + "/msg/send_msg", body, token, operationId);
    }

    /**
     * POSTs a JSON body and returns the parsed response node. Throws {@link OpenImApiException}
     * when {@code errCode != 0}.
     */
    private JsonNode post(String url, JsonNode body, String token, String operationId) {
        Request.Builder rb =
                new Request.Builder()
                        .url(url)
                        .header("Content-Type", "application/json")
                        .header("operationID", operationId);
        if (token != null && !token.isEmpty()) {
            rb.header("token", token);
        }
        Request request = rb.post(RequestBody.create(body.toString(), JSON)).build();

        try (Response response = http.newCall(request).execute()) {
            String respBody = response.body() != null ? response.body().string() : "";
            JsonNode node;
            try {
                node = mapper.readTree(respBody);
            } catch (IOException e) {
                throw new OpenImApiException(
                        "decode response failed: "
                                + e.getMessage()
                                + ", body="
                                + truncate(respBody, 300),
                        -1,
                        false);
            }
            int errCode = node.path("errCode").asInt(0);
            if (errCode != 0) {
                String errMsg = node.path("errMsg").asText("");
                throw new OpenImApiException(
                        "openim api error: code="
                                + errCode
                                + " msg="
                                + errMsg
                                + " opId="
                                + operationId,
                        errCode,
                        isTokenError(errCode));
            }
            return node;
        } catch (IOException e) {
            throw new OpenImApiException("openim http call failed: " + e.getMessage(), -1, false);
        }
    }

    private static boolean isTokenError(int code) {
        for (int c : TOKEN_ERROR_CODES) {
            if (c == code) {
                return true;
            }
        }
        return false;
    }

    private static String ensureOperationId(String preferred, String prefix) {
        if (preferred != null && !preferred.isEmpty()) {
            return preferred;
        }
        return prefix + "-" + UUID.randomUUID();
    }

    private static String stripTrailingSlash(String url) {
        if (url == null || url.isEmpty()) {
            return url;
        }
        return url.endsWith("/") ? url.substring(0, url.length() - 1) : url;
    }

    private static String truncate(String s, int n) {
        return s.length() <= n ? s : s.substring(0, n) + "...";
    }

    /** Raised when an OpenIM API call fails. Carries errCode and a token-error flag. */
    public static class OpenImApiException extends RuntimeException {
        final int errCode;
        private final boolean tokenError;

        OpenImApiException(String message, int errCode, boolean tokenError) {
            super(message);
            this.errCode = errCode;
            this.tokenError = tokenError;
        }

        public boolean isTokenError() {
            return tokenError;
        }
    }
}
