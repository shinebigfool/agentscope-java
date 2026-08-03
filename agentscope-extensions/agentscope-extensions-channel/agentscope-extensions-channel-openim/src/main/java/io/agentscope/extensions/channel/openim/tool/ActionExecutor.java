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
import io.agentscope.extensions.channel.openim.bot.ActionMeta;
import java.time.Duration;
import java.util.Map;
import okhttp3.MediaType;
import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.RequestBody;
import okhttp3.Response;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Executes an external action: second-pass RBAC check + invokes the real external HTTP endpoint.
 *
 * <p>This is the second layer of the two-layer permission model:
 *
 * <ol>
 *   <li>First layer (RbacActionMiddleware): injects only the user's allowed actions into the system
 *       prompt, so the LLM doesn't attempt unauthorized calls.
 *   <li>Second layer (here, in execute): even if the LLM tries an unauthorized action, the
 *       CheckPermission call rejects it before hitting the external system.
 * </ol>
 *
 * <p>The external HTTP call uses a dedicated OkHttpClient (not the AdminApiClient), because the
 * external endpoints live on arbitrary hosts, not the admin-api server.
 */
public class ActionExecutor {

    private static final Logger log = LoggerFactory.getLogger(ActionExecutor.class);
    private static final MediaType JSON = MediaType.get("application/json; charset=utf-8");

    private final AdminApiClient adminClient; // RBAC check + action metadata lookup
    private final OkHttpClient http; // for calling external endpoints
    private final ObjectMapper mapper = new ObjectMapper();

    public ActionExecutor(AdminApiClient adminClient, Duration timeout) {
        this.adminClient = adminClient;
        this.http =
                new OkHttpClient.Builder()
                        .callTimeout(timeout)
                        .connectTimeout(Duration.ofSeconds(10))
                        .readTimeout(timeout)
                        .writeTimeout(timeout)
                        .build();
    }

    /**
     * Executes an external action for the given user.
     *
     * @param userId the caller's userId (= OpenIM askUserId, from RuntimeContext)
     * @param actionName the action_id, e.g. "query_order"
     * @param inputJson the action parameters as a JSON string (from the LLM)
     * @return the external endpoint's response, or an error JSON string
     */
    public String execute(String userId, String actionName, String inputJson) {
        // ① Second-pass RBAC: resolve user's real org_id (for path 3: org_action).
        // "*" (global) only checks paths 1+2; real org_id also checks path 3 (org_action).
        String orgId = adminClient.getUserOrgId(userId);
        if (!adminClient.checkPermission(userId, orgId, actionName)) {
            log.warn("action permission denied; user={} action={}", userId, actionName);
            return "{\"error\":\"无权限调用此操作：" + escape(actionName) + "\"}";
        }

        // ② Look up the action's endpoint metadata.
        ActionMeta action = adminClient.getAction(actionName);
        if (action == null || !action.enabled()) {
            return "{\"error\":\"操作不存在或已停用：" + escape(actionName) + "\"}";
        }

        // ③ Invoke the real external endpoint.
        try {
            return invokeExternal(action, inputJson);
        } catch (Exception e) {
            log.error(
                    "external action call failed; action={} user={} err={}",
                    actionName,
                    userId,
                    e.getMessage());
            return "{\"error\":\"调用失败：" + escape(e.getMessage()) + "\"}";
        }
    }

    private String invokeExternal(ActionMeta action, String inputJson) throws Exception {
        // Internal admin-api actions (URL starts with "/api/") go through AdminApiClient
        // (which carries the admin token + resolves relative paths + path params).
        // External actions use full URLs (http://...) and go through the dedicated OkHttpClient.
        if (action.url() != null && action.url().startsWith("/api/")) {
            return invokeViaAdminApi(action, inputJson);
        }

        // External actions go through the dedicated OkHttpClient (no admin token).
        Request.Builder rb = new Request.Builder().url(action.url());

        if ("GET".equalsIgnoreCase(action.httpMethod())) {
            // GET: put input fields as query params (best-effort; external API convention varies)
            String url = appendQueryParams(action.url(), inputJson);
            rb = new Request.Builder().url(url).get();
        } else if ("POST".equalsIgnoreCase(action.httpMethod())
                || "PUT".equalsIgnoreCase(action.httpMethod())
                || "DELETE".equalsIgnoreCase(action.httpMethod())) {
            RequestBody body = RequestBody.create(inputJson != null ? inputJson : "{}", JSON);
            rb.method(action.httpMethod().toUpperCase(), body);
        } else {
            rb.get();
        }

        try (Response resp = http.newCall(rb.build()).execute()) {
            String respBody = resp.body() != null ? resp.body().string() : "";
            if (!resp.isSuccessful()) {
                return "{\"error\":\"HTTP "
                        + resp.code()
                        + "\",\"detail\":\""
                        + escape(truncate(respBody, 500))
                        + "\"}";
            }
            return respBody.isEmpty() ? "{}" : respBody;
        }
    }

    /**
     * Invokes an internal admin-api action via AdminApiClient (carries admin token). The action's
     * url field is a relative path (e.g. "/api/user/:uid"); path params (:uid etc.) are resolved
     * from the input JSON.
     */
    @SuppressWarnings("unchecked")
    private String invokeViaAdminApi(ActionMeta action, String inputJson) throws Exception {
        Map<String, Object> input = parseJsonToMap(inputJson);
        // Resolve path params (:uid → input["uid"]) and build the final path
        String resolvedPath = resolveAdminPath(action.url(), input);
        // Remaining params (not consumed by path) become query or body
        Map<String, Object> remaining = new java.util.LinkedHashMap<>(input);
        // Remove path-consumed keys (case-insensitive: :uid matches uid/userID/Uid)
        Map<String, Object> caseInsensitiveInput =
                new java.util.TreeMap<>(String.CASE_INSENSITIVE_ORDER);
        caseInsensitiveInput.putAll(input);
        for (String param : extractPathParams(action.url())) {
            // Remove from remaining by case-insensitive match
            remaining.keySet().removeIf(k -> k.equalsIgnoreCase(param));
        }

        String method = action.httpMethod() != null ? action.httpMethod().toUpperCase() : "GET";
        Map<String, Object> query = null;
        Object body = null;
        if ("GET".equals(method) || "DELETE".equals(method)) {
            query = remaining;
        } else {
            body = remaining;
        }

        return adminClient.call(method, resolvedPath, query, body, null);
    }

    /** Parses a JSON string into a Map; returns empty map on failure. */
    private Map<String, Object> parseJsonToMap(String json) {
        if (json == null || json.isBlank()) return Map.of();
        try {
            return mapper.readValue(json, Map.class);
        } catch (Exception e) {
            return Map.of();
        }
    }

    /** Resolves :param placeholders in an admin-api path template. Case-insensitive key match. */
    private String resolveAdminPath(String template, Map<String, Object> input) {
        if (template == null || !template.contains(":")) return template;
        String result = template;
        // Build a case-insensitive lookup from the input map
        Map<String, Object> caseInsensitive =
                new java.util.TreeMap<>(String.CASE_INSENSITIVE_ORDER);
        caseInsensitive.putAll(input);
        for (String param : extractPathParams(template)) {
            Object val = caseInsensitive.get(param);
            if (val != null) {
                result = result.replace(":" + param, String.valueOf(val));
            }
        }
        return result;
    }

    /** Extracts :param names from a path template (e.g. "/api/user/:uid" → ["uid"]). */
    private java.util.List<String> extractPathParams(String template) {
        if (template == null || !template.contains(":")) return java.util.List.of();
        java.util.List<String> params = new java.util.ArrayList<>();
        java.util.regex.Matcher m =
                java.util.regex.Pattern.compile(":([a-zA-Z_][a-zA-Z0-9_]*)").matcher(template);
        while (m.find()) {
            params.add(m.group(1));
        }
        return params;
    }

    /** Best-effort: spread a flat JSON object into query params for GET requests. */
    @SuppressWarnings("unchecked")
    private String appendQueryParams(String baseUrl, String inputJson) {
        if (inputJson == null || inputJson.isBlank()) {
            return baseUrl;
        }
        try {
            JsonNode node = mapper.readTree(inputJson);
            if (!node.isObject()) {
                return baseUrl;
            }
            StringBuilder sb = new StringBuilder(baseUrl);
            sb.append(baseUrl.contains("?") ? "&" : "?");
            boolean first = true;
            var fields = node.fields();
            while (fields.hasNext()) {
                var entry = fields.next();
                if (!first) {
                    sb.append('&');
                }
                sb.append(entry.getKey()).append('=').append(entry.getValue().asText(""));
                first = false;
            }
            return sb.toString();
        } catch (Exception e) {
            return baseUrl; // can't parse → just call baseUrl without params
        }
    }

    private static String escape(String s) {
        if (s == null) {
            return "";
        }
        return s.replace("\\", "\\\\").replace("\"", "\\\"");
    }

    private static String truncate(String s, int n) {
        return s == null ? "" : (s.length() <= n ? s : s.substring(0, n) + "...");
    }
}
