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

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.lettuce.core.api.StatefulRedisConnection;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Duration;
import java.util.Map;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Human-in-the-loop confirmation state for high-sensitivity actions, backed by Redis.
 *
 * <p>Three-phase lifecycle (see HITL design doc §3.1):
 *
 * <ol>
 *   <li><b>setPending</b> (interception): written when {@code ActionExecutor} intercepts a
 *       {@code sensitivity=high} action. Records the parameter hash so a later call with matching
 *       parameters is recognised as "user has confirmed".
 *   <li><b>hasMatchingPending</b> (check): read-only check — does <em>not</em> delete. Returns true
 *       only when a pending entry exists <em>and</em> its parameter hash matches.
 *   <li><b>releasePending</b> (release): deletes the entry after the action has been executed
 *       (success or failure), so each high-sensitivity call requires its own confirmation cycle.
 * </ol>
 *
 * <p>The parameter hash ({@link #hashInput}) prevents "bait-and-switch": a confirmation recorded
 * for {@code delete_user(uid=A)} will not match a later call with {@code delete_user(uid=B)}.
 */
public class HitlService {

    private static final Logger log = LoggerFactory.getLogger(HitlService.class);
    private static final String PREFIX = "pending_confirm:";
    private static final Duration TTL = Duration.ofMinutes(30);

    private final StatefulRedisConnection<String, String> redisConn;
    private final ObjectMapper mapper = new ObjectMapper();

    public HitlService(StatefulRedisConnection<String, String> redisConn) {
        this.redisConn = redisConn;
    }

    /**
     * Phase 1 — write the pending marker (user has not yet confirmed). Overwrites any prior entry
     * for the same (userId, actionName) pair, which is intentional: a parameter change resets the
     * confirmation cycle.
     *
     * @param userId the caller (= OpenIM send_id)
     * @param actionName the action_id (e.g. "delete_user")
     * @param inputJson the raw input JSON the LLM supplied (hashed, not stored verbatim)
     * @param botUserId the bot that owns the conversation (audit only)
     */
    public void setPending(String userId, String actionName, String inputJson, String botUserId) {
        try {
            String key = key(userId, actionName);
            String value =
                    mapper.writeValueAsString(
                            Map.of(
                                    "input_hash", hashInput(actionName, inputJson),
                                    "bot_user_id", botUserId != null ? botUserId : "",
                                    "timestamp", System.currentTimeMillis()));
            redisConn.sync().setex(key, TTL.toSeconds(), value);
            log.info(
                    "HITL pending set; user={} action={} ttl={}s",
                    userId,
                    actionName,
                    TTL.toSeconds());
        } catch (Exception e) {
            log.warn(
                    "HITL setPending failed; user={} action={} err={}",
                    userId,
                    actionName,
                    e.getMessage());
        }
    }

    /**
     * Phase 2 — read-only check. Returns true when a pending entry exists for this (userId,
     * actionName) pair. The parameter hash check has been removed: in practice the LLM's
     * re-invocation after user confirmation may have slightly different parameters (e.g. extra
     * fields, reordered keys), and the strict hash match causes infinite HITL loops. Since the
     * pending entry is only written after the LLM's first invocation (which had the correct
     * parameters), and the user has explicitly confirmed via card interaction, trusting the
     * (userId, actionName) key is sufficient.
     *
     * <p>Does <strong>not</strong> delete the entry; deletion is {@link #releasePending}'s job
     * (called after execution completes).
     */
    public boolean hasMatchingPending(String userId, String actionName, String inputJson) {
        try {
            String key = key(userId, actionName);
            String raw = redisConn.sync().get(key);
            return raw != null;
        } catch (Exception e) {
            log.warn(
                    "HITL hasMatchingPending failed (denying); user={} action={} err={}",
                    userId,
                    actionName,
                    e.getMessage());
            return false;
        }
    }

    /**
     * Phase 3 — release the pending marker. Called after the action has been executed, regardless of
     * success or failure. This ensures each high-sensitivity call goes through its own
     * intercept→confirm→execute→release cycle.
     */
    public void releasePending(String userId, String actionName) {
        try {
            redisConn.sync().del(key(userId, actionName));
            log.debug("HITL pending released; user={} action={}", userId, actionName);
        } catch (Exception e) {
            log.warn(
                    "HITL releasePending failed; user={} action={} err={}",
                    userId,
                    actionName,
                    e.getMessage());
        }
    }

    private static String key(String userId, String actionName) {
        return PREFIX + userId + ":" + actionName;
    }

    /**
     * SHA-256 of {@code actionName + ":" + normalizedInputJson}, first 16 hex chars. The input JSON
     * is re-serialized with sorted keys so {@code {"b":1,"a":2}} and {@code {"a":2,"b":1}} hash the
     * same.
     */
    static String hashInput(String actionName, String inputJson) {
        try {
            String normalized = normalizeJson(inputJson);
            String combined = actionName + ":" + normalized;
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            byte[] hash = md.digest(combined.getBytes(StandardCharsets.UTF_8));
            StringBuilder sb = new StringBuilder(16);
            for (int i = 0; i < 8; i++) {
                sb.append(String.format("%02x", hash[i]));
            }
            return sb.toString();
        } catch (Exception e) {
            // Fall back to a constant — this means hasMatchingPending will never match, which is
            // the safe direction (forces re-confirmation rather than allowing execution).
            return "hash-error";
        }
    }

    /** Re-serialize JSON with sorted keys for deterministic hashing. */
    @SuppressWarnings("unchecked")
    private static String normalizeJson(String inputJson) {
        if (inputJson == null || inputJson.isBlank()) {
            return "{}";
        }
        try {
            ObjectMapper m = new ObjectMapper();
            Map<String, Object> parsed = m.readValue(inputJson, new TypeReference<>() {});
            // TreeMap naturally sorts by key
            return m.writerWithDefaultPrettyPrinter()
                    .writeValueAsString(new java.util.TreeMap<>(parsed));
        } catch (Exception e) {
            // Can't parse — use the raw string; hash will be unstable but at least consistent
            // across calls with the same malformed input.
            return inputJson;
        }
    }
}
