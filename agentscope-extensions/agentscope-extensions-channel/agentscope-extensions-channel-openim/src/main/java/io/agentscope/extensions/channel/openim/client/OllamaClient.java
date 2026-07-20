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

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import okhttp3.MediaType;
import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.RequestBody;
import okhttp3.Response;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * HTTP client for the Ollama API. Supports creating models from GGUF files, listing installed
 * models, and deleting models.
 *
 * <p>Ollama exposes a native API at {@code http://host:11434/api/*} (not OpenAI-compatible). This
 * client uses the native API for model management; the OpenAI-compatible endpoint
 * ({@code /v1/chat/completions}) is used separately by {@code BotLlmClient} for inference.
 */
public class OllamaClient {

    private static final Logger log = LoggerFactory.getLogger(OllamaClient.class);
    private static final MediaType JSON = MediaType.get("application/json; charset=utf-8");

    private final String baseUrl;
    private final OkHttpClient http;
    private final ObjectMapper mapper = new ObjectMapper();

    public OllamaClient(String baseUrl, Duration timeout) {
        this.baseUrl = stripTrailingSlash(baseUrl);
        this.http =
                new OkHttpClient.Builder()
                        .callTimeout(timeout)
                        .connectTimeout(Duration.ofSeconds(10))
                        .readTimeout(timeout)
                        .writeTimeout(timeout)
                        .build();
    }

    /**
     * Creates a model in Ollama from a local GGUF file.
     *
     * @param modelName the model tag to create (e.g. "my-custom-model")
     * @param filePath absolute path to the .gguf file accessible by the Ollama process
     */
    public void createModel(String modelName, String filePath) {
        // Use Modelfile approach (more reliable than /api/create for GGUF files)
        try {
            Path modelfile = Files.createTempFile("Modelfile", "");
            Files.writeString(modelfile, "FROM " + filePath.replace('\\', '/'));

            ProcessBuilder pb =
                    new ProcessBuilder("ollama", "create", modelName, "-f", modelfile.toString());
            pb.redirectErrorStream(true);
            Process proc = pb.start();
            String output = new String(proc.getInputStream().readAllBytes());
            int exitCode = proc.waitFor();
            Files.deleteIfExists(modelfile);

            if (exitCode != 0) {
                throw new OllamaException(
                        "Ollama create model failed (exit " + exitCode + "): " + output);
            }
            log.info("Ollama model created: {} from {}", modelName, filePath);
        } catch (OllamaException e) {
            throw e;
        } catch (Exception e) {
            throw new OllamaException("Ollama create model error: " + e.getMessage(), e);
        }
    }

    /** Lists all installed models in Ollama. */
    public List<String> listModels() {
        Request request = new Request.Builder().url(baseUrl + "/api/tags").get().build();
        try (Response resp = http.newCall(request).execute()) {
            if (!resp.isSuccessful()) {
                throw new OllamaException("Ollama list models failed: HTTP " + resp.code());
            }
            String respBody = resp.body() != null ? resp.body().string() : "{}";
            JsonNode root = mapper.readTree(respBody);
            List<String> models = new ArrayList<>();
            JsonNode modelsNode = root.path("models");
            if (modelsNode.isArray()) {
                for (JsonNode m : modelsNode) {
                    models.add(m.path("name").asText());
                }
            }
            return models;
        } catch (IOException e) {
            throw new OllamaException("Ollama list models error: " + e.getMessage(), e);
        }
    }

    /** Deletes a model from Ollama. */
    public void deleteModel(String modelName) {
        ObjectNode body = mapper.createObjectNode();
        body.put("name", modelName);
        Request request =
                new Request.Builder()
                        .url(baseUrl + "/api/delete")
                        .delete(RequestBody.create(body.toString(), JSON))
                        .build();
        try (Response resp = http.newCall(request).execute()) {
            if (!resp.isSuccessful() && resp.code() != 404) {
                throw new OllamaException(
                        "Ollama delete model failed: HTTP " + resp.code() + " model=" + modelName);
            }
            log.info("Ollama model deleted: {}", modelName);
        } catch (IOException e) {
            throw new OllamaException("Ollama delete model error: " + e.getMessage(), e);
        }
    }

    /** Checks if Ollama is reachable. */
    public boolean isAlive() {
        Request request = new Request.Builder().url(baseUrl + "/api/tags").get().build();
        try (Response resp = http.newCall(request).execute()) {
            return resp.isSuccessful();
        } catch (IOException e) {
            return false;
        }
    }

    private static String stripTrailingSlash(String url) {
        if (url == null || url.isEmpty()) {
            return url;
        }
        return url.endsWith("/") ? url.substring(0, url.length() - 1) : url;
    }

    /** Raised when an Ollama API call fails. */
    public static class OllamaException extends RuntimeException {
        public OllamaException(String message) {
            super(message);
        }

        public OllamaException(String message, Throwable cause) {
            super(message, cause);
        }
    }
}
