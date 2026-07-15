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
import io.agentscope.extensions.channel.openim.webhook.OpenImTask;
import io.lettuce.core.Consumer;
import io.lettuce.core.StreamMessage;
import io.lettuce.core.XAutoClaimArgs;
import io.lettuce.core.XGroupCreateArgs;
import io.lettuce.core.XReadArgs;
import io.lettuce.core.XReadArgs.StreamOffset;
import io.lettuce.core.api.StatefulRedisConnection;
import io.lettuce.core.api.sync.RedisStreamCommands;
import io.lettuce.core.models.stream.ClaimedMessages;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Redis Stream backed durable inbox. Ported from {@code openim-bot-bridge/internal/queue/stream.go}.
 *
 * <p>Provides XADD (enqueue), XREADGROUP (pop), XACK, XDEL, and XAUTOCLAIM (reclaim stale). A
 * consumer group is auto-created on first use ({@code $} → only consume new messages).
 */
public class RedisStreamInbox {

    private static final Logger log = LoggerFactory.getLogger(RedisStreamInbox.class);

    private final StatefulRedisConnection<String, String> connection;
    private final String streamKey;
    private final String group;
    private final String consumer;
    private final Consumer<String> consumerIdentity;

    public RedisStreamInbox(
            StatefulRedisConnection<String, String> connection,
            String streamKey,
            String group,
            String consumer) {
        this.connection = connection;
        this.streamKey = streamKey;
        this.group = group;
        this.consumer = consumer;
        this.consumerIdentity = Consumer.from(group, consumer);
    }

    /** Creates the consumer group if absent. Idempotent — BUSYGROUP is logged and ignored. */
    public void ensureGroup() {
        try {
            sync().xgroupCreate(
                            StreamOffset.latest(streamKey),
                            group,
                            XGroupCreateArgs.Builder.mkstream());
            log.info("created consumer group '{}' on stream '{}'", group, streamKey);
        } catch (Exception e) {
            // BUSYGROUP means the group already exists — expected on restart.
            String msg = e.getMessage();
            if (msg != null && msg.contains("BUSYGROUP")) {
                log.debug("consumer group '{}' already exists on '{}'", group, streamKey);
            } else {
                log.warn("xgroupCreate failed (continuing): {}", msg);
            }
        }
    }

    /** Enqueues a task via XADD. Returns the stream entry id. */
    public String enqueue(OpenImTask task) {
        return sync().xadd(streamKey, Map.of(OpenImConstants.STREAM_FIELD, task.toJson()));
    }

    /**
     * Reads one undispatched message via XREADGROUP (blocking up to {@code blockMillis}). Returns
     * {@code null} when no message arrives within the block window.
     */
    public InboxEntry pop(long blockMillis) {
        XReadArgs args = XReadArgs.Builder.count(1).block(Duration.ofMillis(blockMillis));
        List<StreamMessage<String, String>> messages =
                sync().xreadgroup(consumerIdentity, args, StreamOffset.lastConsumed(streamKey));
        if (messages == null || messages.isEmpty()) {
            return null;
        }
        return toEntry(messages.get(0));
    }

    /** Acknowledges a message (removes it from the pending list). */
    public void ack(String entryId) {
        sync().xack(streamKey, group, entryId);
    }

    /** Deletes a message from the stream (reclaims memory after ack). */
    public void delete(String entryId) {
        sync().xdel(streamKey, entryId);
    }

    /**
     * Claims idle pending messages for this consumer (XAUTOCLAIM). Used to recover work abandoned
     * by a crashed peer.
     */
    public List<InboxEntry> claimStale(Duration minIdle, long count) {
        XAutoClaimArgs<String> args =
                XAutoClaimArgs.Builder.xautoclaim(consumerIdentity, minIdle.toMillis(), "0-0")
                        .count(count);
        ClaimedMessages<String, String> claimed = sync().xautoclaim(streamKey, args);
        List<InboxEntry> result = new ArrayList<>();
        if (claimed == null) {
            return result;
        }
        for (StreamMessage<String, String> m : claimed.getMessages()) {
            InboxEntry e = toEntry(m);
            if (e != null) {
                result.add(e);
            }
        }
        return result;
    }

    private InboxEntry toEntry(StreamMessage<String, String> m) {
        String json = m.getBody().get(OpenImConstants.STREAM_FIELD);
        if (json == null) {
            log.warn(
                    "stream entry missing field '{}', skipping: id={}",
                    OpenImConstants.STREAM_FIELD,
                    m.getId());
            return null;
        }
        try {
            OpenImTask task = OpenImTask.fromJson(json);
            return new InboxEntry(m.getId(), task);
        } catch (Exception e) {
            // Poison message: ack + delete so it does not block the pending list.
            log.warn(
                    "deserialize stream entry failed, discarding: id={} err={}",
                    m.getId(),
                    e.getMessage());
            ack(m.getId());
            delete(m.getId());
            return null;
        }
    }

    private RedisStreamCommands<String, String> sync() {
        return connection.sync();
    }

    /** A consumed stream entry: its stream id plus the deserialized task. */
    public record InboxEntry(String entryId, OpenImTask task) {}
}
