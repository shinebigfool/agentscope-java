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
 * An agent configuration (persona + model credentials), mirroring {@code agent_config} on admin-api.
 *
 * <p>2026-08-05 refactor: model credentials (provider/model/endpoint/api_key/temperature) from
 * the former {@code bot_llm_config} table have been merged into this record. The old {@code
 * llm_config_id} indirect reference and {@code system_prompt} field are removed — {@code
 * persona_prompt} is the single persona field used in both modes:
 * <ul>
 *   <li>{@code use_gateway=false} (single-turn): {@code BotLlmClient.chat()} uses it as system msg.
 *   <li>{@code use_gateway=true} (agent): prepended to user message.
 * </ul>
 *
 * <p>Reserved fields ({@code policy_id}, {@code skill_ids}, {@code cross_conv_access}) are
 * returned by admin-api but not consumed by this round; tolerated via {@link
 * JsonIgnoreProperties}.
 */
@JsonIgnoreProperties(ignoreUnknown = true)
public record AgentConfig(
        @JsonProperty("config_id") String configId,
        @JsonProperty("name") String name,
        @JsonProperty("persona_prompt") String personaPrompt,
        @JsonProperty("memory_scope") String memoryScope,
        @JsonProperty("enabled") Boolean enabled,
        @JsonProperty("use_gateway") Boolean useGateway,
        // Model credentials (merged from bot_llm_config):
        @JsonProperty("provider") String provider,
        @JsonProperty("model") String model,
        @JsonProperty("endpoint") String endpoint,
        @JsonProperty("api_key") String apiKey,
        @JsonProperty("temperature") double temperature,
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
     * {@code true} = Gateway path with memory + tools.
     */
    public boolean shouldUseGateway() {
        return useGateway != null && useGateway;
    }

    /**
     * Whether this config has model credentials configured (provider + model + apiKey all non-blank).
     */
    public boolean hasModelConfig() {
        return provider != null && !provider.isBlank() && model != null && !model.isBlank();
    }
}
