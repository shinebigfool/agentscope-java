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
package io.agentscope.extensions.channel.openim.client;

/**
 * Transport record for model credentials, extracted from
 * {@link io.agentscope.extensions.channel.openim.model.AgentConfig}. Decouples model-resolution
 * logic ({@link ModelResolver}) from the full AgentConfig record. Shared by the single-turn path
 * ({@link LlmClient}) and the gateway path ({@code MiniGateway}).
 *
 * @param provider lowercase provider id, e.g. {@code qwen} / {@code openai} / {@code deepseek} / {@code ollama}
 * @param model the model name, e.g. {@code qwen-plus} / {@code gpt-4o}
 * @param endpoint API base URL (may be null for provider defaults)
 * @param apiKey API key (plaintext; may be null for local providers like ollama)
 */
public record ModelCredentials(String provider, String model, String endpoint, String apiKey) {}
