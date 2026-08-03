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

import io.agentscope.extensions.channel.openim.tool.AdminApiClient;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.ConcurrentHashMap;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Resolves a user's available external actions (name + description + example) via admin-api RBAC,
 * with a short-TTL in-process cache.
 *
 * <p>Flow: {@code listUserPermissions(userId)} → action_id list → {@code listActionsBatch(ids)}
 * → action metadata. The metadata is what gets injected into the system prompt by {@code
 * RbacActionMiddleware}.
 *
 * <p>Caching: admin-api is queried at most once per 5 minutes per user. {@code invalidateAll()}
 * should be called when the action table or role assignments change (via ConfigRefreshSubscriber).
 */
public class ActionService {

    private static final Logger log = LoggerFactory.getLogger(ActionService.class);
    private static final Duration TTL = Duration.ofMinutes(5);

    private final AdminApiClient adminClient;
    private final ConcurrentHashMap<String, CachedActions> cache = new ConcurrentHashMap<>();

    public ActionService(AdminApiClient adminClient) {
        this.adminClient = adminClient;
    }

    /**
     * Returns the user's allowed actions with metadata, filtered by RBAC and enabled status.
     *
     * @param userId the caller (= OpenIM askUserId)
     * @return action metadata list (may be empty); never null
     */
    public List<ActionMeta> listAllowedActions(String userId) {
        long now = System.currentTimeMillis();
        CachedActions hit = cache.get(userId);
        if (hit != null && now - hit.timestamp < TTL.toMillis()) {
            return hit.actions;
        }
        try {
            // ① Resolve user's real org_id for RBAC (path 3: org_action needs real org).
            String orgId = adminClient.getUserOrgId(userId);
            List<String> actionIds = adminClient.listUserPermissions(userId, orgId);

            // Check if user has wildcard "*" (superuser).
            boolean hasWildcard = adminClient.hasWildcard(userId, orgId);

            // Filter out wildcard "*" — it's a superuser marker, not a real action.
            if (actionIds != null) {
                actionIds = actionIds.stream().filter(a -> !"*".equals(a)).toList();
            } else {
                actionIds = List.of();
            }

            // ② Fetch action metadata.
            List<ActionMeta> actions;
            if (hasWildcard) {
                // Superuser: return all enabled actions (not filtered by specific action_ids).
                actions = adminClient.listActionsBatch(null, true);
            } else {
                if (actionIds.isEmpty()) {
                    List<ActionMeta> empty = List.of();
                    cache.put(userId, new CachedActions(empty, now));
                    return empty;
                }
                // Normal user: fetch metadata only for their allowed action_ids.
                actions = adminClient.listActionsBatch(actionIds, true);
            }
            cache.put(userId, new CachedActions(actions, now));
            return actions;
        } catch (Exception e) {
            log.warn(
                    "listAllowedActions failed (returning empty); user={} err={}",
                    userId,
                    e.getMessage());
            // On error, don't cache so the next call retries.
            return List.of();
        }
    }

    /** Clears the cache. Called by ConfigRefreshSubscriber on a refresh notification. */
    public void invalidateAll() {
        cache.clear();
        log.debug("action service cache invalidated");
    }

    private record CachedActions(List<ActionMeta> actions, long timestamp) {}
}
