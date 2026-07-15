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

import io.agentscope.extensions.channel.openim.redis.RedisStreamInbox.InboxEntry;
import io.agentscope.extensions.channel.openim.webhook.OpenImTask;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Polls the durable inbox, applies the idempotency/lock dance, and dispatches each task through a
 * {@link TaskProcessor}. Ported from {@code openim-bot-bridge/internal/queue/consumer.go}.
 *
 * <p>Per-task state machine (mirrors the bridge):
 *
 * <ol>
 *   <li>{@code isDone} → ACK + DEL (drop a late duplicate)
 *   <li>{@code acquireLock} fails → leave in pending (re-checked next reclaim)
 *   <li>acquired → start watchdog → process → on success markDone + release + ack + del; on failure
 *       release only (stays pending for reclaim)
 *   <li>permanent failure (exception/panic-equivalent) → ack + del to avoid poison messages
 * </ol>
 *
 * Stale pending entries are reclaimed periodically via XAUTOCLAIM so a crashed consumer's work is
 * picked up.
 */
public class OpenImInboxConsumer {

    private static final Logger log = LoggerFactory.getLogger(OpenImInboxConsumer.class);

    private final RedisStreamInbox inbox;
    private final IdempotencyGuard idempotency;
    private final TaskProcessor processor;
    private final Duration staleAfter;

    private final AtomicBoolean running = new AtomicBoolean(false);
    private ScheduledExecutorService executor;

    public OpenImInboxConsumer(
            RedisStreamInbox inbox,
            IdempotencyGuard idempotency,
            TaskProcessor processor,
            Duration staleAfter) {
        this.inbox = inbox;
        this.idempotency = idempotency;
        this.processor = processor;
        this.staleAfter = staleAfter;
    }

    /** Starts the consumer loop on a background thread. Idempotent. */
    public void start() {
        if (!running.compareAndSet(false, true)) {
            return;
        }
        executor =
                Executors.newSingleThreadScheduledExecutor(
                        r -> {
                            Thread t = new Thread(r, "openim-inbox-consumer");
                            t.setDaemon(true);
                            return t;
                        });
        executor.submit(this::runLoop);
        log.info("openim inbox consumer started");
    }

    /** Stops the consumer loop. Idempotent. */
    public void stop() {
        if (!running.compareAndSet(true, false)) {
            return;
        }
        if (executor != null) {
            executor.shutdownNow();
            try {
                executor.awaitTermination(5, TimeUnit.SECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }
        log.info("openim inbox consumer stopped");
    }

    private void runLoop() {
        // Reclaim once at startup: recover a crashed previous run.
        reclaimStale();
        long lastReclaim = System.currentTimeMillis();

        while (running.get()) {
            InboxEntry entry;
            try {
                // Block up to 5s waiting for a new message.
                entry = inbox.pop(5000L);
            } catch (Exception e) {
                log.warn("pop error from inbox: {}", e.getMessage());
                sleepQuietly(1000);
                continue;
            }
            if (entry != null) {
                process(entry);
            }
            // Periodic reclaim to recover crashed peers / stuck messages.
            if (System.currentTimeMillis() - lastReclaim > staleAfter.toMillis()) {
                reclaimStale();
                lastReclaim = System.currentTimeMillis();
            }
        }
    }

    /** Processes a single entry through the full state machine. */
    void process(InboxEntry entry) {
        OpenImTask task = entry.task();
        String serverMsgId = task.getServerMsgId();
        IdempotencyGuard.AcquireResult lock = null;
        try {
            // 1) Already done? Drop the late duplicate.
            if (idempotency.isDone(serverMsgId)) {
                log.info(
                        "task already done, acking duplicate; task={} op={}",
                        task.getTaskId(),
                        task.getOperationId());
                safeAckAndDelete(entry);
                return;
            }
            // 2) Acquire the processing lock; if held, leave pending for reclaim.
            lock = idempotency.acquireLock(serverMsgId);
            if (!lock.acquired()) {
                log.debug("lock held elsewhere, leaving pending; task={}", task.getTaskId());
                return;
            }
            // 3) Watchdog renews the lock while the processor runs.
            Watchdog watchdog = new Watchdog(serverMsgId, lock.token());
            watchdog.start();

            try {
                processor.process(task);
            } finally {
                watchdog.stop();
            }

            // 4) Success: mark done → release lock → ack + del.
            //    Order matters: done before ack so a crash between them is still idempotent.
            idempotency.markDone(serverMsgId);
            idempotency.releaseLock(serverMsgId, lock.token());
            safeAckAndDelete(entry);
            log.info("task completed; task={} op={}", task.getTaskId(), task.getOperationId());
        } catch (PermanentFailureException e) {
            // Poison message: ack + delete to avoid infinite retry.
            log.error(
                    "task permanently failed, discarding; task={} err={}",
                    task.getTaskId(),
                    e.getMessage(),
                    e);
            safeAckAndDelete(entry);
        } catch (Exception e) {
            // Transient failure: leave in pending for reclaim; release lock with the correct token
            // so a reclaiming peer does not have to wait the full TTL (matches bridge behavior).
            log.warn(
                    "task failed (will retry via reclaim); task={} err={}",
                    task.getTaskId(),
                    e.getMessage(),
                    e);
            try {
                if (lock != null) {
                    idempotency.releaseLock(serverMsgId, lock.token());
                }
            } catch (Exception ignored) {
                // best-effort
            }
        }
    }

    private void reclaimStale() {
        try {
            List<InboxEntry> stale = inbox.claimStale(staleAfter, 100);
            if (!stale.isEmpty()) {
                log.warn("reclaimed {} stale messages from pending list", stale.size());
                for (InboxEntry e : stale) {
                    process(e);
                }
            }
        } catch (Exception e) {
            log.warn("reclaim stale failed: {}", e.getMessage());
        }
    }

    private void safeAckAndDelete(InboxEntry entry) {
        try {
            inbox.ack(entry.entryId());
        } catch (Exception e) {
            log.warn("ack failed (entry={}): {}", entry.entryId(), e.getMessage());
        }
        try {
            inbox.delete(entry.entryId());
        } catch (Exception e) {
            log.warn("delete failed (entry={}): {}", entry.entryId(), e.getMessage());
        }
    }

    private static void sleepQuietly(long millis) {
        try {
            Thread.sleep(millis);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    /** Processes one task; throwing means the consumer should retry or discard. */
    @FunctionalInterface
    public interface TaskProcessor {
        void process(OpenImTask task) throws Exception;
    }

    /** Throw to signal a non-retryable failure (the entry is acked + deleted). */
    public static class PermanentFailureException extends RuntimeException {
        public PermanentFailureException(String message, Throwable cause) {
            super(message, cause);
        }
    }

    /** Background lock renewer. Stops by cancelling its scheduled task. */
    private final class Watchdog {
        private final String serverMsgId;
        private final String token;
        private volatile ScheduledExecutorService sched;

        Watchdog(String serverMsgId, String token) {
            this.serverMsgId = serverMsgId;
            this.token = token;
        }

        void start() {
            if (token == null) {
                return; // no lock held (empty serverMsgId back-compat)
            }
            Duration interval = idempotency.watchdogInterval();
            sched =
                    Executors.newSingleThreadScheduledExecutor(
                            r -> {
                                Thread t = new Thread(r, "openim-watchdog");
                                t.setDaemon(true);
                                return t;
                            });
            sched.scheduleAtFixedRate(
                    () -> {
                        try {
                            if (!idempotency.renewLock(serverMsgId, token)) {
                                log.warn(
                                        "watchdog failed to renew lock (token mismatch); task may"
                                                + " be reclaimed");
                                sched.shutdownNow();
                            }
                        } catch (Exception e) {
                            log.warn("watchdog renew error: {}", e.getMessage());
                        }
                    },
                    interval.toMillis(),
                    interval.toMillis(),
                    TimeUnit.MILLISECONDS);
        }

        void stop() {
            if (sched != null) {
                sched.shutdownNow();
            }
        }
    }
}
