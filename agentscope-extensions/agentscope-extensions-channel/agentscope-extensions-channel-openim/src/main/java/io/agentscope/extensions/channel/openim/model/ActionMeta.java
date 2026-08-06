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

/**
 * Metadata of an external action (接口元数据), mirroring {@code action} on admin-api (动态工厂方案).
 *
 * <p>Returned by {@code GET /api/action/:id} or the batch endpoint {@code GET
 * /api/action/batch?ids=...}. The bridge uses this to:
 *
 * <ul>
 *   <li>know how to invoke the external endpoint (url + httpMethod)
 *   <li>inject the action list (name + description + inputExample) into the system prompt
 * </ul>
 */
@JsonIgnoreProperties(ignoreUnknown = true)
public record ActionMeta(
        @JsonProperty("action_id") String actionId,
        @JsonProperty("name") String name,
        @JsonProperty("description") String description,
        @JsonProperty("system_code") String systemCode,
        @JsonProperty("http_method") String httpMethod,
        @JsonProperty("url") String url,
        @JsonProperty("input_schema") String inputSchema,
        @JsonProperty("input_example") String inputExample,
        @JsonProperty("sensitivity") String sensitivity,
        @JsonProperty("enabled") Boolean enabled) {

    public boolean isEnabled() {
        return enabled == null || enabled;
    }
}
