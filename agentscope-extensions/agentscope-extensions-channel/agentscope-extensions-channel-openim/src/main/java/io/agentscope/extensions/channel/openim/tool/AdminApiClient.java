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
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.io.IOException;
import java.time.Duration;
import java.util.*;

import io.agentscope.extensions.channel.openim.bot.ActionMeta;
import okhttp3.MediaType;
import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.RequestBody;
import okhttp3.Response;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * HTTP client for the openim-admin API (port 18081). Ported from {@code
 * openim-bot-bridge/internal/agent/admin_client.go}.
 *
 * <p>Auth: {@code token: <adminToken>} header (admin-api's own AdminAuth middleware). Response:
 * {@code {errCode, errMsg, errDlt, data}} — the {@code data} field is returned to the caller.
 */
public class AdminApiClient {

    private static final Logger log = LoggerFactory.getLogger(AdminApiClient.class);
    private static final MediaType JSON = MediaType.get("application/json; charset=utf-8");

    private final String baseUrl;
    private final String adminToken;
    private final OkHttpClient http;
    private final ObjectMapper mapper = new ObjectMapper();

    public AdminApiClient(String baseUrl, String adminToken, Duration timeout) {
        this.baseUrl = stripTrailingSlash(baseUrl);
        this.adminToken = adminToken;
        this.http =
                new OkHttpClient.Builder()
                        .callTimeout(timeout)
                        .connectTimeout(Duration.ofSeconds(10))
                        .readTimeout(timeout)
                        .writeTimeout(timeout)
                        .build();
    }

    /**
     * Executes an admin-api call.
     *
     * @param method GET / POST / PUT / DELETE
     * @param path path starting with {@code /api/}, e.g. {@code /api/user/register}
     * @param query query parameters for GET/DELETE (nullable)
     * @param body request body for POST/PUT (nullable)
     * @param operationId tracing id
     * @return the {@code data} field of the response as a JSON string
     */
    public String call(
            String method,
            String path,
            Map<String, Object> query,
            Object body,
            String operationId) {
        String url = baseUrl + path;
        if (query != null && !query.isEmpty()) {
            StringBuilder qs = new StringBuilder("?");
            boolean first = true;
            for (Map.Entry<String, Object> e : query.entrySet()) {
                if (e.getValue() == null) {
                    continue;
                }
                if (!first) {
                    qs.append('&');
                }
                qs.append(e.getKey()).append('=').append(e.getValue());
                first = false;
            }
            if (!first) {
                url += qs;
            }
        }

        Request.Builder rb =
                new Request.Builder()
                        .url(url)
                        .header("token", adminToken)
                        .header("operationID", ensureOperationId(operationId));
        String bodyJson = null;
        if (body != null) {
            bodyJson = toJson(body);
            rb.header("Content-Type", "application/json");
            rb.method(method.toUpperCase(), RequestBody.create(bodyJson, JSON));
        } else if ("POST".equalsIgnoreCase(method) || "PUT".equalsIgnoreCase(method)) {
            rb.header("Content-Type", "application/json");
            rb.method(method.toUpperCase(), RequestBody.create("{}", JSON));
        } else {
            rb.method(method.toUpperCase(), null);
        }
        log.info("admin-api request: {} {} body={}", method, url, bodyJson);

        try (Response resp = http.newCall(rb.build()).execute()) {
            String respBody = resp.body() != null ? resp.body().string() : "";
            log.info(
                    "admin-api response: {} {} status={} body={}",
                    method,
                    url,
                    resp.code(),
                    truncate(respBody, 200));
            JsonNode node;
            try {
                node = mapper.readTree(respBody);
            } catch (IOException e) {
                throw new AdminApiException(
                        "decode admin-api response failed: "
                                + e.getMessage()
                                + ", body="
                                + truncate(respBody, 300));
            }
            int errCode = node.path("errCode").asInt(0);
            if (errCode != 0) {
                String errMsg = node.path("errMsg").asText("");
                throw new AdminApiException(
                        "admin-api error: code=" + errCode + " msg=" + errMsg + " path=" + path);
            }
            JsonNode data = node.get("data");
            return data != null ? data.toString() : "null";
        } catch (IOException e) {
            throw new AdminApiException(
                    "admin-api http call failed: " + e.getMessage() + " path=" + path);
        }
    }

    private String toJson(Object body) {
        if (body instanceof String s) {
            return s;
        }
        try {
            return mapper.writeValueAsString(body);
        } catch (Exception e) {
            ObjectNode fallback = mapper.createObjectNode();
            fallback.put("error", "serialize failed: " + e.getMessage());
            return fallback.toString();
        }
    }

    private static String ensureOperationId(String preferred) {
        if (preferred != null && !preferred.isEmpty()) {
            return preferred;
        }
        return "admin-tool-" + UUID.randomUUID();
    }

    private static String stripTrailingSlash(String url) {
        if (url == null || url.isEmpty()) {
            return url;
        }
        return url.endsWith("/") ? url.substring(0, url.length() - 1) : url;
    }

    private static String truncate(String s, int n) {
        return s == null ? "null" : (s.length() <= n ? s : s.substring(0, n) + "...");
    }

    // ------------------------------------------------------------------
    //  Convenience methods for the dynamic-action factory (方案 B)
    // ------------------------------------------------------------------

    /**
     * Checks whether a user has permission for an action via admin-api {@code GET /api/check}.
     *
     * @param userId the caller's userId
     * @param orgId the org scope ("*" for global)
     * @param action the action_id, e.g. "query_order"
     * @return true if allowed (admin-api returns {@code {allowed:true}})
     */
    public boolean checkPermission(String userId, String orgId, String action) {
        try {
            String data =
                    call(
                            "GET",
                            "/api/check",
                            Map.of("user_id", userId, "org_id", orgId, "action", action),
                            null,
                            null);
            JsonNode node = mapper.readTree(data);
            return node.path("allowed").asBoolean(false);
        } catch (Exception e) {
            log.warn(
                    "checkPermission failed (denying); user={} action={} err={}",
                    userId,
                    action,
                    e.getMessage());
            return false; // fail-closed: deny on error
        }
    }

    /**
     * Fetches a single action's metadata via {@code GET /api/action/:id}.
     *
     * @return the action metadata, or null if not found / disabled
     */
    public ActionMeta getAction(String actionId) {
        try {
            String data = call("GET", "/api/action/" + actionId, null, null, null);
            return mapper.readValue(
                    data, ActionMeta.class);
        } catch (Exception e) {
            log.warn("getAction failed; action={} err={}", actionId, e.getMessage());
            return null;
        }
    }

    /**
     * Batch-fetches action metadata via {@code GET /api/action/batch?ids=a,b,c}.
     *
     * @param actionIds the action_id list (from ListUserPermissions)
     * @param enabledOnly if true, admin-api only returns enabled actions
     * @return list of action metadata (may be empty)
     */
    public List<ActionMeta> listActionsBatch(
            List<String> actionIds, boolean enabledOnly) {
        try {
            // actionIds=null means "all actions" (for superuser wildcard). Otherwise filter by ids.
            Map<String, Object> query = new HashMap<>();
            if (actionIds != null && !actionIds.isEmpty()) {
                query.put("ids", String.join(",", actionIds));
            }
            query.put("enabled_only", String.valueOf(enabledOnly));
            String data = call("GET", "/api/action/batch", query, null, null);
            JsonNode node = mapper.readTree(data);
            JsonNode list = node.path("list");
            if (!list.isArray()) {
                return List.of();
            }
            List<io.agentscope.extensions.channel.openim.bot.ActionMeta> result =
                    new ArrayList<>();
            for (JsonNode item : list) {
                result.add(
                        mapper.treeToValue(
                                item,
                                io.agentscope.extensions.channel.openim.bot.ActionMeta.class));
            }
            return result;
        } catch (Exception e) {
            log.warn("listActionsBatch failed; count={} err={}", actionIds.size(), e.getMessage());
            return List.of();
        }
    }

    /**
     * Lists a user's allowed action_ids via {@code GET /api/user/:uid/permissions} (existing RBAC
     * API). Returns the raw action_id strings (may include "*" wildcard for superusers).
     */
    public List<String> listUserPermissions(String userId) {
        return listUserPermissions(userId, null);
    }

    /**
     * Lists a user's allowed action_ids, optionally filtered by org. When {@code orgId} is
     * non-null, admin-api uses {@code ListUserPermissionsByOrg} (三路径合并: 角色 + 白名单).
     *
     * @param userId the caller's userId
     * @param orgId optional org scope ("*" = global); null = legacy cross-org union
     */
    public List<String> listUserPermissions(String userId, String orgId) {
        try {
            Map<String, Object> query = null;
            if (orgId != null) {
                query = Map.of("org_id", orgId);
            }
            String data = call("GET", "/api/user/" + userId + "/permissions", query, null, null);
            JsonNode node = mapper.readTree(data);
            JsonNode actions = node.path("actions");
            if (!actions.isArray()) {
                return List.of();
            }
            List<String> result = new ArrayList<>();
            for (JsonNode a : actions) {
                result.add(a.asText());
            }
            return result;
        } catch (Exception e) {
            log.warn(
                    "listUserPermissions failed; user={} org={} err={}",
                    userId,
                    orgId,
                    e.getMessage());
            return List.of();
        }
    }

    /**
     * Gets the user's first org_id via {@code GET /api/user/:uid/orgs}. Returns the first org_id
     * found, or "*" if the user is not in any org (fallback to global).
     */
    public String getUserOrgId(String userId) {
        try {
            String data = call("GET", "/api/user/" + userId + "/orgs", null, null, null);
            JsonNode node = mapper.readTree(data);
            JsonNode list = node.path("list");
            if (list.isArray() && list.size() > 0) {
                String orgId = list.get(0).path("org_id").asText("");
                if (!orgId.isEmpty()) {
                    return orgId;
                }
            }
        } catch (Exception e) {
            log.warn("getUserOrgId failed; user={} err={}", userId, e.getMessage());
        }
        return "*"; // fallback to global
    }

    /**
     * Checks if the user has wildcard "*" permission (superuser) via {@code GET
     * /api/user/:uid/permissions}. Returns the {@code hasWildcard} field from the response.
     */
    public boolean hasWildcard(String userId, String orgId) {
        try {
            Map<String, Object> query = null;
            if (orgId != null) {
                query = Map.of("org_id", orgId);
            }
            String data = call("GET", "/api/user/" + userId + "/permissions", query, null, null);
            JsonNode node = mapper.readTree(data);
            return node.path("hasWildcard").asBoolean(false);
        } catch (Exception e) {
            log.warn("hasWildcard failed; user={} err={}", userId, e.getMessage());
            return false;
        }
    }

    /** Raised when an admin-api call fails (non-zero errCode or HTTP/parse error). */
    public static class AdminApiException extends RuntimeException {
        public AdminApiException(String message) {
            super(message);
        }
    }
}
