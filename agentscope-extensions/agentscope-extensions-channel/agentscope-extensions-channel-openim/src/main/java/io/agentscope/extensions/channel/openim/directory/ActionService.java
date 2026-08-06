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

import io.agentscope.extensions.channel.openim.model.ActionMeta;
import io.agentscope.extensions.channel.openim.tool.AdminApiClient;
import io.agentscope.extensions.channel.openim.tool.AdminApiClient.UserPermissions;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.ConcurrentHashMap;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Resolves a user's available external actions (name + description + example) via admin-api RBAC,
 * with a two-tier in-process cache.
 *
 * <p>Two queries are involved per (A→B) resolution, kept separate on purpose so each layer can be
 * cached and reused independently:
 *
 * <ol>
 *   <li><b>Permission query</b> ({@code GET /api/user/:uid/permissions}): returns A's allowed
 *       action_ids + hasWildcard. This depends on A only, so it is cached at <b>A granularity</b>
 *       — the same A talking to different B's reuses one entry.
 *   <li><b>Metadata + ownership query</b> ({@code GET /api/action/batch}): returns the A∩B
 *       intersection metadata (A's ids ∩ B's ownership). This depends on both A and B, so it is
 *       cached at <b>(A|B) session granularity</b>.
 * </ol>
 *
 * <p>Net effect: when A switches from B1 to B2, layer 1 hits and only layer 2 re-runs. {@code
 * invalidateAll()} should be called when the action table or role assignments change (via
 * ConfigRefreshSubscriber).
 */
public class ActionService {

    private static final Logger log = LoggerFactory.getLogger(ActionService.class);
    private static final Duration TTL = Duration.ofMinutes(5);

    private final AdminApiClient adminClient;

    /** Layer 1: A's permission resolution, keyed by userId. */
    private final ConcurrentHashMap<String, CachedPerms> permsCache = new ConcurrentHashMap<>();

    /** Layer 2: final A∩B metadata, keyed by "userId|recvUserId". */
    private final ConcurrentHashMap<String, CachedActions> actionsCache = new ConcurrentHashMap<>();

    public ActionService(AdminApiClient adminClient) {
        this.adminClient = adminClient;
    }

    /**
     * Returns the user's allowed actions with metadata, filtered by RBAC and enabled status, and
     * further narrowed by the receiver B's ownership (the A∩B intersection).
     *
     * @param userId the caller (= OpenIM askUserId)
     * @param recvUserId the bot/receiver whose ownership filters the set; may be null
     * @return action metadata list (may be empty); never null
     */
    public List<ActionMeta> listAllowedActions(String userId, String recvUserId) {
        String sessionKey = userId + "|" + (recvUserId != null ? recvUserId : "");
        long now = System.currentTimeMillis();

        // L2: session-granular final result.
        CachedActions l2 = actionsCache.get(sessionKey);
        if (l2 != null && now - l2.timestamp < TTL.toMillis()) {
            return l2.actions;
        }

        // L1: A's permission resolution (reused across all B's for this A).
        CachedPerms perms = resolvePerms(userId, now);

        // L2 miss → run the metadata + ownership query.
        List<ActionMeta> actions;
        if (perms.hasWildcard) {
            // Superuser: all actions, narrowed by B's ownership.
            actions = adminClient.listActionsBatch(null, true, recvUserId);
        } else {
            if (perms.actionIds.isEmpty()) {
                actions = List.of();
            } else {
                actions = adminClient.listActionsBatch(perms.actionIds, true, recvUserId);
            }
        }
        actionsCache.put(sessionKey, new CachedActions(actions, now));
        return actions;
    }

    /**
     * Resolves A's permission set with an A-keyed cache. Falls back to an empty/non-wildcard result
     * on error (not cached, so the next call retries).
     */
    private CachedPerms resolvePerms(String userId, long now) {
        CachedPerms hit = permsCache.get(userId);
        if (hit != null && now - hit.timestamp < TTL.toMillis()) {
            return hit;
        }
        try {
            UserPermissions perms = adminClient.getUserPermissions(userId);
            List<String> ids =
                    perms.actions() != null
                            ? perms.actions().stream().filter(a -> !"*".equals(a)).toList()
                            : List.of();
            CachedPerms cached = new CachedPerms(ids, perms.hasWildcard(), now);
            permsCache.put(userId, cached);
            return cached;
        } catch (Exception e) {
            log.warn(
                    "resolvePerms failed (returning empty); user={} err={}",
                    userId,
                    e.getMessage());
            return new CachedPerms(List.of(), false, now);
        }
    }

    /** Clears both cache layers. Called by ConfigRefreshSubscriber on a refresh notification. */
    public void invalidateAll() {
        permsCache.clear();
        actionsCache.clear();
        log.debug("action service caches invalidated (perms + actions)");
    }

    private record CachedPerms(List<String> actionIds, boolean hasWildcard, long timestamp) {}

    private record CachedActions(List<ActionMeta> actions, long timestamp) {}
}
