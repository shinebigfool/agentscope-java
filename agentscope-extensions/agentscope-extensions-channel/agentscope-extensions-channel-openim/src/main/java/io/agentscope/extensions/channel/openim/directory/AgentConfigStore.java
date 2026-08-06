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
package io.agentscope.extensions.channel.openim.directory;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.agentscope.extensions.channel.openim.model.AgentConfig;
import io.agentscope.extensions.channel.openim.tool.AdminApiClient;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Looks up an {@link AgentConfig} by id, with an in-process cache backed by admin-api (秘书子系统
 * C2).
 *
 * <p>Mirrors {@link AgentBindingStore}: same cache + negative-cache + best-effort-failure pattern,
 * invalidated by {@code ConfigRefreshSubscriber} via {@link #invalidateAll()}. The only structural
 * difference is the query — admin-api's {@code GET /api/agent-config/:id} returns the config object
 * directly in {@code data} (no {@code configured} wrapper like binding resolve), and a 404 (config
 * not found) surfaces as an {@link AdminApiClient.AdminApiException} rather than a structured flag.
 *
 * <p>A {@code null} AdminApiClient (admin-api not configured) disables lookup entirely; callers
 * should treat this store as optional and skip config lookup when absent.
 */
public class AgentConfigStore {

    private static final Logger log = LoggerFactory.getLogger(AgentConfigStore.class);

    /** admin-api config lookup path. */
    private static final String CONFIG_PATH_PREFIX = "/api/agent-config/";

    private final AdminApiClient adminClient;
    private final ObjectMapper mapper = new ObjectMapper();

    /**
     * Cache keyed by {@code configId}. Value is the config, or a sentinel for "resolved to nothing"
     * so we don't re-hit admin-api for known-missing configs.
     */
    private final Map<String, AgentConfig> cache = new ConcurrentHashMap<>();

    /** Sentinel cached for "looked up but not found / disabled" (negative cache). */
    private static final AgentConfig UNBOUND_SENTINEL =
            new AgentConfig(
                    "__unbound__", "", "", "", Boolean.FALSE, null, "", "", "", "", 0.0, "", "");

    public AgentConfigStore(AdminApiClient adminClient) {
        this.adminClient = adminClient;
    }

    /**
     * Looks up the config for {@code configId}.
     *
     * @return the config (only if enabled), or {@code null} if not found / disabled. Returns {@code
     *     null} (no exception) if admin-api is unreachable — config lookup is best-effort and must
     *     not break message dispatch.
     */
    public AgentConfig getConfig(String configId) {
        if (adminClient == null) {
            return null;
        }
        if (configId == null || configId.isEmpty()) {
            return null;
        }
        AgentConfig cached = cache.get(configId);
        if (cached != null) {
            return cached == UNBOUND_SENTINEL ? null : cached;
        }
        try {
            AgentConfig resolved = lookupFromAdmin(configId);
            if (resolved != null) {
                cache.put(configId, resolved);
            } else {
                cache.put(configId, UNBOUND_SENTINEL);
            }
            return resolved;
        } catch (Exception e) {
            // Best-effort: a lookup failure must not break dispatch. Treat as missing and do NOT
            // cache (so the next message retries instead of sticking on the error).
            log.warn(
                    "agent config lookup failed (treating as missing); config={} err={}",
                    configId,
                    e.getMessage());
            return null;
        }
    }

    /** Clears the cache. Called by {@code ConfigRefreshSubscriber} on a refresh notification. */
    public void invalidateAll() {
        cache.clear();
        log.debug("agent config cache invalidated");
    }

    /**
     * Calls admin-api and decodes the config. Throws on any admin-api/parse error — including a 404
     * (admin-api returns errCode=40401 with an {@link AdminApiClient.AdminApiException}). The caller
     * ({@link #getConfig}) treats an exception as a non-cacheable failure. Returns {@code null} for
     * a disabled config (present but not usable for dispatch).
     */
    private AgentConfig lookupFromAdmin(String configId) throws Exception {
        String data = adminClient.call("GET", CONFIG_PATH_PREFIX + configId, null, null, null);
        AgentConfig cfg = mapper.readValue(data, AgentConfig.class);
        // Only enabled configs count as hits; a disabled one behaves as unbound for dispatch.
        return cfg.isEnabled() ? cfg : null;
    }
}
