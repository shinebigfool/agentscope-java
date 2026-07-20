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
package io.agentscope.extensions.channel.openim.config;

import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * Configuration properties for the OpenIM channel, bound from {@code agentscope.channel.openim.*}.
 *
 * <p>Example YAML:
 *
 * <pre>{@code
 * agentscope:
 *   channel:
 *     openim:
 *       enabled: true
 *       api-url: http://localhost:10002
 *       secret: openIM123
 *       admin-user-id: imAdmin
 *       bot-user-id: bot_001
 *       bot-nickname: AI助手
 *       redis:
 *         address: redis://localhost:6379
 *         stream-key: agentscope:channel:openim:inbox
 *         consumer-group: openim-channel
 * }</pre>
 */
@ConfigurationProperties(prefix = "builder.channel.openim")
public class OpenImChannelProperties {

    /** Master switch. The auto-configuration backs off unless this is {@code true}. */
    private boolean enabled = false;

    /** OpenIM chat API base URL, e.g. {@code http://localhost:10002}. */
    private String apiUrl = "http://localhost:10002";

    /**
     * OpenIM shared secret (plain text, same as {@code shared.yml -> Secret}). Used by
     * {@code /auth/get_admin_token} to authenticate as a machine account.
     */
    private String secret;

    /**
     * Admin userID used to obtain the global admin token. MUST be listed in {@code shared.yml ->
     * IMAdminUser.UserIDs}. The token is shared across all bots.
     */
    private String adminUserId;

    /**
     * Default sender nickname for reply messages when the bot's own nickname is unknown (e.g.
     * normal bots whose nickname isn't in the bot_llm_config table). Super bots use their nickname
     * from the user table; this is only a fallback.
     */
    private String defaultBotNickname = "AgentScope";

    /** HTTP timeout for OpenIM API calls (seconds). */
    private int httpTimeoutSeconds = 30;

    /** Admin-API connection (for super-bot tools: user/role/org/llm-config management). */
    private AdminApi adminApi = new AdminApi();

    /** Ollama connection for offline model management (create/list/delete models). */
    private Ollama ollama = new Ollama();

    /** Redis-backed durable inbox (Stream + idempotency keys). */
    private Redis redis = new Redis();

    /** MongoDB connection for the bot directory (reads user + bot_llm_config collections). */
    private Mongo mongo = new Mongo();

    /** Default agent id bound to this channel (resolved by ChannelRouter). */
    private String defaultAgentId;

    public boolean isEnabled() {
        return enabled;
    }

    public void setEnabled(boolean enabled) {
        this.enabled = enabled;
    }

    public String getApiUrl() {
        return apiUrl;
    }

    public void setApiUrl(String apiUrl) {
        this.apiUrl = apiUrl;
    }

    public String getSecret() {
        return secret;
    }

    public void setSecret(String secret) {
        this.secret = secret;
    }

    public String getAdminUserId() {
        return adminUserId;
    }

    public void setAdminUserId(String adminUserId) {
        this.adminUserId = adminUserId;
    }

    public String getDefaultBotNickname() {
        return defaultBotNickname;
    }

    public void setDefaultBotNickname(String defaultBotNickname) {
        this.defaultBotNickname = defaultBotNickname;
    }

    public AdminApi getAdminApi() {
        return adminApi;
    }

    public void setAdminApi(AdminApi adminApi) {
        this.adminApi = adminApi;
    }

    public Ollama getOllama() {
        return ollama;
    }

    public void setOllama(Ollama ollama) {
        this.ollama = ollama;
    }

    public int getHttpTimeoutSeconds() {
        return httpTimeoutSeconds;
    }

    public void setHttpTimeoutSeconds(int httpTimeoutSeconds) {
        this.httpTimeoutSeconds = httpTimeoutSeconds;
    }

    public Redis getRedis() {
        return redis;
    }

    public void setRedis(Redis redis) {
        this.redis = redis;
    }

    public Mongo getMongo() {
        return mongo;
    }

    public void setMongo(Mongo mongo) {
        this.mongo = mongo;
    }

    public String getDefaultAgentId() {
        return defaultAgentId;
    }

    public void setDefaultAgentId(String defaultAgentId) {
        this.defaultAgentId = defaultAgentId;
    }

    /** Redis Stream + idempotency configuration. */
    public static class Redis {

        /** Lettuce URI, e.g. {@code redis://localhost:6379} or {@code redis://:pwd@host:6379}. */
        private String address = "redis://localhost:6379";

        /** Redis Stream key for the durable inbox. */
        private String streamKey = "agentscope:channel:openim:inbox";

        /** Consumer group name (shared by all replicas for load balancing). */
        private String consumerGroup = "openim-channel";

        /** Per-instance consumer name. Defaults to a random UUID suffix at runtime. */
        private String consumerName;

        /** TTL of the processing lock (seconds). Renewed by a watchdog at TTL/3. */
        private long lockTtlSeconds = 30;

        /** TTL of the done marker (hours). Prevents reprocessing of a completed message. */
        private long doneTtlHours = 24;

        /**
         * Idle time after which a pending (unacked) entry is considered stale and reclaimed by
         * {@code XAUTOCLAIM} (minutes).
         */
        private long staleAfterMinutes = 5;

        public String getAddress() {
            return address;
        }

        public void setAddress(String address) {
            this.address = address;
        }

        public String getStreamKey() {
            return streamKey;
        }

        public void setStreamKey(String streamKey) {
            this.streamKey = streamKey;
        }

        public String getConsumerGroup() {
            return consumerGroup;
        }

        public void setConsumerGroup(String consumerGroup) {
            this.consumerGroup = consumerGroup;
        }

        public String getConsumerName() {
            return consumerName;
        }

        public void setConsumerName(String consumerName) {
            this.consumerName = consumerName;
        }

        public long getLockTtlSeconds() {
            return lockTtlSeconds;
        }

        public void setLockTtlSeconds(long lockTtlSeconds) {
            this.lockTtlSeconds = lockTtlSeconds;
        }

        public long getDoneTtlHours() {
            return doneTtlHours;
        }

        public void setDoneTtlHours(long doneTtlHours) {
            this.doneTtlHours = doneTtlHours;
        }

        public long getStaleAfterMinutes() {
            return staleAfterMinutes;
        }

        public void setStaleAfterMinutes(long staleAfterMinutes) {
            this.staleAfterMinutes = staleAfterMinutes;
        }
    }

    // ------------------------------------------------------------------
    //  AdminApi config (super-bot tools)
    // ------------------------------------------------------------------

    /** Admin-API connection for super-bot tools. */
    public static class AdminApi {

        /** Admin-API base URL, e.g. {@code http://localhost:18081}. Leave blank to disable tools. */
        private String url = "";

        /** Admin-API auth token (sent as {@code token} header). */
        private String token = "";

        /** Whether super-bot tools are enabled. Auto-disabled when url is blank. */
        public boolean isEnabled() {
            return url != null && !url.isBlank();
        }

        public String getUrl() {
            return url;
        }

        public void setUrl(String url) {
            this.url = url;
        }

        public String getToken() {
            return token;
        }

        public void setToken(String token) {
            this.token = token;
        }
    }

    // ------------------------------------------------------------------
    //  Ollama config (offline model management)
    // ------------------------------------------------------------------

    /** Ollama connection for offline model management. */
    public static class Ollama {

        /** Ollama API base URL, e.g. {@code http://localhost:11434}. Leave blank to disable. */
        private String url = "";

        /** Directory where downloaded .gguf model files are stored (must be readable by Ollama). */
        private String modelDir = System.getProperty("user.home") + "/.agentscope/models";

        /** Default endpoint for registered offline models (usually the Ollama OpenAI-compatible URL). */
        private String defaultEndpoint = "http://localhost:11434/v1";

        /** Whether offline model management is enabled. */
        public boolean isEnabled() {
            return url != null && !url.isBlank();
        }

        public String getUrl() {
            return url;
        }

        public void setUrl(String url) {
            this.url = url;
        }

        public String getModelDir() {
            return modelDir;
        }

        public void setModelDir(String modelDir) {
            this.modelDir = modelDir;
        }

        public String getDefaultEndpoint() {
            return defaultEndpoint;
        }

        public void setDefaultEndpoint(String defaultEndpoint) {
            this.defaultEndpoint = defaultEndpoint;
        }
    }

    /** MongoDB connection for reading the bot directory (user + bot_llm_config collections). */
    public static class Mongo {

        /** Connection URI, e.g. {@code mongodb://openIM:openIM123@localhost:37017/openim_v3}. */
        private String uri = "mongodb://localhost:27017/openim_v3";

        /** Database name (defaults to OpenIM's {@code openim_v3}). */
        private String database = "openim_v3";

        /** Bot directory refresh interval (minutes). */
        private long botRefreshIntervalMinutes = 5;

        public String getUri() {
            return uri;
        }

        public void setUri(String uri) {
            this.uri = uri;
        }

        public String getDatabase() {
            return database;
        }

        public void setDatabase(String database) {
            this.database = database;
        }

        public long getBotRefreshIntervalMinutes() {
            return botRefreshIntervalMinutes;
        }

        public void setBotRefreshIntervalMinutes(long botRefreshIntervalMinutes) {
            this.botRefreshIntervalMinutes = botRefreshIntervalMinutes;
        }
    }
}
