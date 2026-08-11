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

import io.agentscope.core.model.CachePolicy;
import io.agentscope.core.model.Model;
import io.agentscope.core.model.ModelCreationContext;
import io.agentscope.core.model.ModelRegistry;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Resolves and caches {@link Model} instances from agent-config credentials.
 *
 * <p>Shared by both the single-turn path ({@link LlmClient}) and the gateway path ({@code
 * MiniGateway}). Models are cached per <em>credential fingerprint</em> (provider + endpoint + model
 * + apiKey) so repeated calls with the same credentials reuse the same {@code Model} instance. The
 * cache is cleared wholesale when a config refresh signal arrives (see {@link
 * io.agentscope.extensions.channel.openim.redis.ConfigRefreshSubscriber}).
 *
 * <p>Model resolution delegates to {@link ModelRegistry}, so any provider on the classpath
 * (dashscope / openai / ollama / ...) is supported without code changes here.
 */
public final class ModelResolver {

    /** Cache key -> Model. Keyed by credential fingerprint (provider + endpoint + model + apiKey). */
    private final Map<String, Model> cache = new ConcurrentHashMap<>();

    /**
     * Returns a cached or newly created {@link Model} for the given credentials, using
     * non-streaming HTTP (suitable for single-turn {@code model.stream().blockLast()} paths where
     * some providers return an empty terminal marker under streaming mode).
     *
     * @param creds the model credentials (provider/model/endpoint/apiKey)
     * @return a resolved Model instance (never null; throws if provider/model is blank)
     */
    public Model resolve(ModelCredentials creds) {
        return resolve(creds, false);
    }

    /**
     * Returns a cached or newly created {@link Model} for the given credentials with the specified
     * streaming mode.
     *
     * <p>The {@code stream} flag is part of the cache key, so the same credentials can have two
     * cached instances — one streaming, one non-streaming. This matters because:
     * <ul>
     *   <li>Single-turn path ({@link LlmClient#chat}) uses {@code stream=false}: collects the reply
     *       via {@code model.stream().blockLast()}. Some providers (e.g. Ollama) return an empty
     *       terminal marker under streaming mode, so non-streaming is required (see PR #2415).
     *   <li>Gateway path ({@code MiniGateway} → {@code HarnessAgent}) uses {@code stream=true}:
     *       {@code ReActAgent} calls {@code model.stream(messages, tools, options)} and consumes
     *       the Flux incrementally. Thinking-capable models (e.g. qwen3) also require streaming
     *       when {@code enable_thinking} is on.
     * </ul>
     *
     * @param creds the model credentials (provider/model/endpoint/apiKey)
     * @param stream whether the model should use streaming HTTP requests
     * @return a resolved Model instance (never null; throws if provider/model is blank)
     */
    public Model resolve(ModelCredentials creds, boolean stream) {
        String key = fingerprint(creds) + "|stream=" + stream;
        return cache.computeIfAbsent(key, k -> buildModel(creds, stream));
    }

    /** Drops all cached models. Called when agent configs are refreshed. */
    public void invalidateCache() {
        cache.clear();
    }

    // ------------------------------------------------------------------
    //  Internal — ported verbatim from the former LlmClient private methods
    // ------------------------------------------------------------------

    private static Model buildModel(ModelCredentials creds, boolean stream) {
        String provider = normalizeProvider(creds.provider());
        String modelName = trimToNull(creds.model());
        if (provider == null || modelName == null) {
            throw new IllegalArgumentException(
                    "agent config is missing provider or model; provider="
                            + creds.provider()
                            + " model="
                            + modelName);
        }
        String modelId = provider + ":" + modelName;
        ModelCreationContext ctx =
                ModelCreationContext.builder()
                        .apiKey(trimToNull(creds.apiKey()))
                        .baseUrl(normalizeEndpoint(creds.endpoint(), provider))
                        .stream(stream)
                        .cachePolicy(CachePolicy.ENABLED)
                        .cacheId(modelId + (stream ? ":stream" : ":nostream"))
                        .build();
        return ModelRegistry.resolve(modelId, ctx);
    }

    private static String normalizeEndpoint(String endpoint, String provider) {
        String ep = trimToNull(endpoint);
        if (ep == null) {
            return null;
        }
        if (ep.contains("compatible-mode") && !provider.equals("openai")) {
            return null;
        }
        if ("ollama".equalsIgnoreCase(provider) && ep.endsWith("/v1")) {
            return ep.substring(0, ep.length() - 3);
        }
        return ep;
    }

    private static String normalizeProvider(String raw) {
        if (raw == null) {
            return null;
        }
        String trimmed = raw.trim().toLowerCase();
        return trimmed.isEmpty() ? null : trimmed;
    }

    private static String trimToNull(String value) {
        if (value == null) {
            return null;
        }
        String trimmed = value.trim();
        return trimmed.isEmpty() ? null : trimmed;
    }

    private static String fingerprint(ModelCredentials creds) {
        return creds.provider()
                + "|"
                + creds.endpoint()
                + "|"
                + creds.model()
                + "|"
                + creds.apiKey();
    }
}
