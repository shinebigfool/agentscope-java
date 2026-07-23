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
package io.agentscope.extensions.channel.openim.bot;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.agentscope.extensions.channel.openim.tool.AdminApiClient;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Resolves the agent binding for a {@code (recvID, sendID)} composite key, with an in-process cache
 * backed by admin-api (秘书子系统 C1 + A1).
 *
 * <p>This is the bridge-side counterpart of {@code agentstore.Resolve}: the wildcard fallback
 * ({@code (recv_id, "*")} after an exact-miss) is performed on admin-api, so each resolve is a
 * single round-trip when the cache misses. The cache is invalidated by {@link #invalidateAll()},
 * which {@code ConfigRefreshSubscriber} calls when admin-api publishes a config-refresh notification
 * — so binding changes (create/enable/disable/delete) propagate in sub-second, same as
 * {@link BotDirectory}/{@code BotLlmConfigStore}.
 *
 * <p>A {@code null} AdminApiClient (admin-api not configured) disables resolution entirely; callers
 * should treat this store as optional and skip binding lookup when absent.
 */
public class AgentBindingStore {

    private static final Logger log = LoggerFactory.getLogger(AgentBindingStore.class);

    /** admin-api resolve path; admin-api does the exact→wildcard fallback internally. */
    private static final String RESOLVE_PATH = "/api/agent-binding/resolve";

    private static final String WILDCARD = "*";

    private final AdminApiClient adminClient;
    private final ObjectMapper mapper = new ObjectMapper();

    /**
     * Cache keyed by {@code "recvId|sendId"}. Value is the binding, or a sentinel for "resolved to
     * nothing" so we don't re-hit admin-api for known-unbound keys.
     */
    private final Map<String, AgentBinding> cache = new ConcurrentHashMap<>();

    /** Sentinel cached for "resolved but no binding" (negative cache, avoids hot-looping admin-api). */
    private static final AgentBinding UNBOUND_SENTINEL =
            new AgentBinding("__unbound__", "", "", "", "", Boolean.FALSE, "", "");

    public AgentBindingStore(AdminApiClient adminClient) {
        this.adminClient = adminClient;
    }

    /**
     * Resolves the binding for {@code (recvID, sendID)}.
     *
     * @return the binding, or {@code null} if this key is not bound to any agent (bridge should fall
     *     back to legacy NORMAL/SUPER dispatch). Returns {@code null} (no exception) if admin-api is
     *     unreachable — binding lookup is best-effort and must not break message dispatch.
     */
    public AgentBinding resolve(String recvId, String sendId) {
        if (adminClient == null) {
            return null;
        }
        if (recvId == null || recvId.isEmpty() || sendId == null || sendId.isEmpty()) {
            return null;
        }
        String key = cacheKey(recvId, sendId);
        AgentBinding cached = cache.get(key);
        if (cached != null) {
            return cached == UNBOUND_SENTINEL ? null : cached;
        }
        try {
            AgentBinding resolved = resolveFromAdmin(recvId, sendId);
            // Cache the outcome (both positive hits and definite-unbound). Only admin-api failures
            // below skip caching, so a transient error is retried on the next message.
            if (resolved != null) {
                cache.put(key, resolved);
            } else {
                cache.put(key, UNBOUND_SENTINEL);
            }
            return resolved;
        } catch (Exception e) {
            // Best-effort: a resolve failure must not break message dispatch. Treat as unbound and
            // do NOT cache (so the next message retries instead of sticking on the error).
            log.warn(
                    "agent binding resolve failed (treating as unbound); recv={} send={} err={}",
                    recvId,
                    sendId,
                    e.getMessage());
            return null;
        }
    }

    /** Clears the cache. Called by {@code ConfigRefreshSubscriber} on a refresh notification. */
    public void invalidateAll() {
        cache.clear();
        log.debug("agent binding cache invalidated");
    }

    /**
     * Calls admin-api and decodes the binding. Throws on any admin-api/parse error — the caller
     * ({@link #resolve}) treats an exception as a non-cacheable failure. Returns {@code null} for a
     * definite "not bound" ({@code configured:false}, disabled, or missing binding node).
     */
    private AgentBinding resolveFromAdmin(String recvId, String sendId) throws Exception {
        String data =
                adminClient.call(
                        "GET",
                        RESOLVE_PATH,
                        Map.of("recv_id", recvId, "send_id", sendId),
                        null,
                        null);
        JsonNode root = mapper.readTree(data);
        if (!root.path("configured").asBoolean(false)) {
            return null;
        }
        JsonNode node = root.path("binding");
        if (node.isMissingNode() || node.isNull()) {
            return null;
        }
        AgentBinding b = mapper.treeToValue(node, AgentBinding.class);
        // Only enabled bindings count as hits; a disabled one behaves as unbound for dispatch.
        return b.isEnabled() ? b : null;
    }

    private static String cacheKey(String recvId, String sendId) {
        return recvId + "|" + sendId;
    }
}
