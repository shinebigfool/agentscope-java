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
package io.agentscope.extensions.channel.openim.model;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonProperty;
import io.agentscope.extensions.channel.openim.directory.AgentBindingStore;

/**
 * A (recvID, sendID) → agent-config binding, mirroring {@code agent_binding} on admin-api
 * (秘书子系统 C1).
 *
 * <p>The composite key maps directly to the OpenIM webhook fields:
 *
 * <ul>
 *   <li>{@code recvId} = {@code botUserId} (the message receiver / the bot or agent)
 *   <li>{@code sendId} = {@code askUserId} (the message sender); {@code "*"} means all senders.
 * </ul>
 *
 * <p>{@link AgentBindingStore#resolve(String, String)} does the exact-match-then-wildcard fallback;
 * this record is just the deserialized shape of admin-api's {@code
 * GET /api/agent-binding/resolve} response.
 */
@JsonIgnoreProperties(ignoreUnknown = true)
public record AgentBinding(
        @JsonProperty("binding_id") String bindingId,
        @JsonProperty("recv_id") String recvId,
        @JsonProperty("send_id") String sendId,
        @JsonProperty("agent_config_id") String agentConfigId,
        @JsonProperty("memory_scope") String memoryScope,
        @JsonProperty("enabled") Boolean enabled,
        @JsonProperty("created_time") String createdTime,
        @JsonProperty("update_time") String updateTime) {

    /**
     * Whether this binding is active. {@code null}/{@code true} = enabled (legacy data without the
     * field defaults to enabled), {@code false} = paused. Matches admin-api semantics.
     */
    public boolean isEnabled() {
        return enabled == null || enabled;
    }
}
