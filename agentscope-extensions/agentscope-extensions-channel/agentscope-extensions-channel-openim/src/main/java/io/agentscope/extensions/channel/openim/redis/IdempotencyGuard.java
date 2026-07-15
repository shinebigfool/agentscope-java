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
package io.agentscope.extensions.channel.openim.redis;

import io.agentscope.extensions.channel.openim.constant.OpenImConstants;
import io.lettuce.core.ScriptOutputType;
import io.lettuce.core.api.StatefulRedisConnection;
import java.security.SecureRandom;
import java.time.Duration;
import java.util.HexFormat;

/**
 * Cross-process idempotency + processing lock for inbound OpenIM messages. Ported from
 * {@code openim-bot-bridge/internal/queue/idempotency.go}.
 *
 * <p>Two Redis keys per message (keyed by serverMsgId):
 *
 * <ul>
 *   <li><b>lock</b> ({@code ...:lock:<id>}): SetNX with a random token, TTL = lockTtl. A watchdog
 *       renews it at TTL/3. Prevents two consumers from processing the same message concurrently.
 *   <li><b>done</b> ({@code ...:done:<id>}): long-lived marker (TTL = doneTtl). Prevents a retried
 *       webhook from re-processing a message that was already handled.
 * </ul>
 *
 * <p>Release/renew use Lua to verify token ownership (avoid deleting/renewing another consumer's
 * lock).
 */
public class IdempotencyGuard {

    private static final SecureRandom RNG = new SecureRandom();

    /** Lua: release lock only if the token matches. */
    private static final String LUA_RELEASE =
            "if redis.call('get', KEYS[1]) == ARGV[1] then return redis.call('del', KEYS[1]) else"
                    + " return 0 end";

    /** Lua: renew lock TTL only if the token matches. */
    private static final String LUA_RENEW =
            "if redis.call('get', KEYS[1]) == ARGV[1] then return redis.call('expire', KEYS[1],"
                    + " ARGV[2]) else return 0 end";

    private final StatefulRedisConnection<String, String> connection;
    private final Duration lockTtl;
    private final Duration doneTtl;
    private final String lockPrefix;
    private final String donePrefix;

    public IdempotencyGuard(
            StatefulRedisConnection<String, String> connection,
            Duration lockTtl,
            Duration doneTtl) {
        this(
                connection,
                lockTtl,
                doneTtl,
                OpenImConstants.LOCK_KEY_PREFIX,
                OpenImConstants.DONE_KEY_PREFIX);
    }

    IdempotencyGuard(
            StatefulRedisConnection<String, String> connection,
            Duration lockTtl,
            Duration doneTtl,
            String lockPrefix,
            String donePrefix) {
        this.connection = connection;
        this.lockTtl = lockTtl;
        this.doneTtl = doneTtl;
        this.lockPrefix = lockPrefix;
        this.donePrefix = donePrefix;
    }

    /** Returns {@code true} when a done marker exists (message already handled). */
    public boolean isDone(String serverMsgId) {
        if (serverMsgId == null || serverMsgId.isEmpty()) {
            return false;
        }
        Long n = connection.sync().exists(donePrefix + serverMsgId);
        return n != null && n > 0;
    }

    /**
     * Attempts to acquire the processing lock.
     *
     * @return {@code [token, true]} on success; {@code [null, false]} when another consumer holds
     *     the lock. An empty serverMsgId always succeeds (back-compat) with a {@code null} token.
     */
    public AcquireResult acquireLock(String serverMsgId) {
        if (serverMsgId == null || serverMsgId.isEmpty()) {
            return new AcquireResult(null, true);
        }
        String token = randomToken();
        String key = lockPrefix + serverMsgId;
        String ok =
                connection.sync().set(key, token, io.lettuce.core.SetArgs.Builder.nx().ex(lockTtl));
        boolean acquired = "OK".equals(ok);
        return new AcquireResult(acquired ? token : null, acquired);
    }

    /** Releases the lock only if the caller still owns it (token matches). */
    public void releaseLock(String serverMsgId, String token) {
        if (serverMsgId == null || serverMsgId.isEmpty() || token == null || token.isEmpty()) {
            return;
        }
        connection
                .sync()
                .eval(
                        LUA_RELEASE,
                        ScriptOutputType.INTEGER,
                        new String[] {lockPrefix + serverMsgId},
                        token);
    }

    /** Renews the lock TTL only if the caller still owns it. Returns {@code true} if renewed. */
    public boolean renewLock(String serverMsgId, String token) {
        if (serverMsgId == null || serverMsgId.isEmpty() || token == null || token.isEmpty()) {
            return false;
        }
        Long n =
                connection
                        .sync()
                        .eval(
                                LUA_RENEW,
                                ScriptOutputType.INTEGER,
                                new String[] {lockPrefix + serverMsgId},
                                token,
                                String.valueOf(lockTtl.toSeconds()));
        return n != null && n > 0;
    }

    /** Marks the message as done (long-lived). */
    public void markDone(String serverMsgId) {
        if (serverMsgId == null || serverMsgId.isEmpty()) {
            return;
        }
        connection
                .sync()
                .set(donePrefix + serverMsgId, "1", io.lettuce.core.SetArgs.Builder.ex(doneTtl));
    }

    public Duration watchdogInterval() {
        // Renew at TTL/3, matching the bridge implementation.
        return lockTtl.dividedBy(3);
    }

    private static String randomToken() {
        byte[] bytes = new byte[16];
        RNG.nextBytes(bytes);
        return HexFormat.of().formatHex(bytes);
    }

    /** Result of {@link #acquireLock(String)}. */
    public record AcquireResult(String token, boolean acquired) {}
}
