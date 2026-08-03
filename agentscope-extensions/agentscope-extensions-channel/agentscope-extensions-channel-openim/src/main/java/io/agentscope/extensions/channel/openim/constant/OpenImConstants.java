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
package io.agentscope.extensions.channel.openim.constant;

/** OpenIM protocol constants (contentType / sessionType / channelId). */
public final class OpenImConstants {

    private OpenImConstants() {}

    /** {@code type} value used in {@code agentscope.json} and {@code ChannelFactory}. */
    public static final String TYPE = "openim";

    // ---- contentType (open-im-server constant) ----
    /** constant.Text — single-chat text message. */
    public static final int CONTENT_TYPE_TEXT = 101;

    /** constant.File — file message (used for offline model install). */
    public static final int CONTENT_TYPE_FILE = 105;

    /** constant.AtText — group @-mention message. */
    public static final int CONTENT_TYPE_AT_TEXT = 106;

    /** constant.Custom — custom message (interactive cards, JSON payload). */
    public static final int CONTENT_TYPE_CUSTOM = 110;

    // ---- sessionType (open-im-server constant) ----
    /** SingleChatType. */
    public static final int SESSION_TYPE_SINGLE = 1;

    /** ReadGroupChatType. */
    public static final int SESSION_TYPE_GROUP = 3;

    // ---- Redis key prefixes (durable inbox) ----
    public static final String LOCK_KEY_PREFIX = "agentscope:channel:openim:lock:";
    public static final String DONE_KEY_PREFIX = "agentscope:channel:openim:done:";

    /** Stream entry field name holding the JSON-serialized {@code OpenImTask}. */
    public static final String STREAM_FIELD = "task";
}
