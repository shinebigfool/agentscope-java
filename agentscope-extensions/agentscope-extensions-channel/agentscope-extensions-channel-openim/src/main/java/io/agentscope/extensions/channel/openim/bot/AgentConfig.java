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

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonProperty;

/**
 * An agent configuration (persona + model reference), mirroring {@code agent_config} on admin-api
 * (秘书子系统 C2).
 *
 * <p>Referenced by {@link AgentBinding#agentConfigId()}. On a binding hit, {@code dispatchByConfig}
 * looks this up and uses {@link #personaPrompt()} as the system prompt while resolving the model
 * credentials via {@link #llmConfigId()} (which references {@code bot_llm_config.bot_id}).
 *
 * <p>Reserved fields ({@code policy_id}, {@code skill_ids}, {@code cross_conv_access}) are returned
 * by admin-api but not consumed by this round (C3/D will use them); they're tolerated via {@link
 * JsonIgnoreProperties}.
 */
@JsonIgnoreProperties(ignoreUnknown = true)
public record AgentConfig(
        @JsonProperty("config_id") String configId,
        @JsonProperty("name") String name,
        @JsonProperty("persona_prompt") String personaPrompt,
        @JsonProperty("llm_config_id") String llmConfigId,
        @JsonProperty("memory_scope") String memoryScope,
        @JsonProperty("enabled") Boolean enabled,
        @JsonProperty("use_gateway") Boolean useGateway,
        @JsonProperty("created_time") String createdTime,
        @JsonProperty("update_time") String updateTime) {

    /**
     * Whether this config is active. {@code null}/{@code true} = enabled (legacy data without the
     * field defaults to enabled), {@code false} = paused. Matches admin-api semantics.
     */
    public boolean isEnabled() {
        return enabled == null || enabled;
    }

    /**
     * Whether this config should route through the Gateway (stateful, tool-capable) instead of the
     * single-turn {@code BotLlmClient.chat()} path. {@code null}/{@code false} = single-turn,
     * {@code true} = Gateway path with memory + tools. (Record accessor returns the raw Boolean;
     * this helper unwraps it for convenience.)
     */
    public boolean shouldUseGateway() {
        return useGateway != null && useGateway;
    }
}
