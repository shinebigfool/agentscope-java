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
import io.agentscope.extensions.channel.openim.config.OpenImChannelProperties;
import io.agentscope.extensions.channel.openim.tool.AdminApiClient;
import io.agentscope.extensions.channel.openim.constant.AdminApiFields;
import io.agentscope.extensions.channel.openim.webhook.OpenImServerClient;
import io.lettuce.core.api.StatefulRedisConnection;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.time.Duration;
import okhttp3.MediaType;
import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.RequestBody;
import okhttp3.Response;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Orchestrates the offline model installation flow: download .gguf file from OpenIM MinIO → load
 * into Ollama → register into model_registry via admin-api.
 */
public class ModelInstallService {

    private static final Logger log = LoggerFactory.getLogger(ModelInstallService.class);
    private static final MediaType JSON = MediaType.get("application/json; charset=utf-8");

    /** Redis key prefix for pending model install markers. */
    public static final String PENDING_PREFIX = "pending_model_install:";

    /** TTL for pending markers (30 minutes). */
    private static final Duration PENDING_TTL = Duration.ofMinutes(30);

    private final OllamaClient ollamaClient;
    private final OpenImServerClient openimClient;
    private final AdminApiClient adminApiClient;
    private final OpenImChannelProperties props;
    private final StatefulRedisConnection<String, String> redisConn;
    private final OkHttpClient httpClient;
    private final ObjectMapper mapper = new ObjectMapper();

    public ModelInstallService(
            OllamaClient ollamaClient,
            OpenImServerClient openimClient,
            AdminApiClient adminApiClient,
            OpenImChannelProperties props,
            StatefulRedisConnection<String, String> redisConn) {
        this.ollamaClient = ollamaClient;
        this.openimClient = openimClient;
        this.adminApiClient = adminApiClient;
        this.props = props;
        this.redisConn = redisConn;
        this.httpClient =
                new OkHttpClient.Builder()
                        .callTimeout(Duration.ofMinutes(10)) // model files can be large
                        .build();
    }

    /** Sets the pending-install marker for a specific bot+user pair. */
    public void setPendingInstall(String botUserId, String askUserId) {
        String key = PENDING_PREFIX + botUserId + ":" + askUserId;
        redisConn.sync().setex(key, PENDING_TTL.toSeconds(), "1");
        log.info("pending model install marker set: {}", key);
    }

    /**
     * Sets a pending-install marker keyed by the asking user's ID. The InstallModelTool gets this ID
     * from RuntimeContext.getUserId() (which is the sender's ID in DM scope). The webhook checks
     * with the same askUserId (req.sendID).
     */
    public void setPendingInstallByUser(String askUserId) {
        String key = PENDING_PREFIX + "user:" + askUserId;
        redisConn.sync().setex(key, PENDING_TTL.toSeconds(), "1");
        log.info("pending model install marker set (user): {}", key);
    }

    /**
     * Checks and consumes the pending-install marker by askUserId (the file sender's ID).
     */
    public boolean checkAndConsumePending(String botUserId, String askUserId) {
        String key = PENDING_PREFIX + "user:" + askUserId;
        Long deleted = redisConn.sync().del(key);
        return deleted != null && deleted > 0;
    }

    /**
     * Full install flow: download → Ollama load → register.
     *
     * @param filePath OpenIM internal file path (from the 105 message content)
     * @param fileName original file name (e.g. "model.gguf")
     * @param operationId tracing id
     * @return model name (Ollama tag) on success
     */
    public String installModel(
            String filePath, String fileName, String operationId, String contentJson) {
        // ① Derive model name from filename (strip .gguf)
        String modelName =
                fileName.endsWith(".gguf")
                        ? fileName.substring(0, fileName.length() - 5)
                        : fileName;
        modelName = modelName.replaceAll("[^a-zA-Z0-9._-]", "-").toLowerCase();

        // ② Download file (try access_url, then MinIO direct)
        Path localFile = downloadFile(filePath, fileName, operationId, contentJson);

        // ③ Load into Ollama
        ollamaClient.createModel(modelName, localFile.toString());

        // ④ Register to model_registry via admin-api
        registerModel(modelName, fileName);

        log.info("model installed: {} from {}", modelName, fileName);
        return modelName;
    }

    /**
     * Downloads a file. Tries multiple strategies: 1. content has direct URL 2. OpenIM
     * /object/access_url 3. MinIO direct URL
     */
    private Path downloadFile(
            String filePath, String fileName, String operationId, String contentJson) {
        try {
            Path modelDir = Paths.get(props.getOllama().getModelDir());
            Files.createDirectories(modelDir);
            Path localFile = modelDir.resolve(fileName);

            JsonNode contentNode = mapper.readTree(contentJson);
            String downloadUrl = "";

            // Strategy 1: content has a direct URL field
            downloadUrl = contentNode.path("sourceUrl").asText("");
            if (downloadUrl.isEmpty()) {
                downloadUrl = contentNode.path("url").asText("");
            }

            // Strategy 2: try OpenIM /object/access_url
            if (downloadUrl.isEmpty() && !filePath.isEmpty()) {
                try {
                    ObjectNode reqBody = mapper.createObjectNode();
                    reqBody.put("name", filePath);
                    String apiUrl = props.getApiUrl() + "/object/access_url";
                    Request req =
                            new Request.Builder()
                                    .url(apiUrl)
                                    .header("Content-Type", JSON.toString())
                                    .header("token", getAdminToken())
                                    .header("operationID", operationId)
                                    .post(RequestBody.create(reqBody.toString(), JSON))
                                    .build();
                    try (Response resp = httpClient.newCall(req).execute()) {
                        String body = resp.body() != null ? resp.body().string() : "{}";
                        JsonNode node = mapper.readTree(body);
                        downloadUrl = node.path("data").path("url").asText("");
                    }
                } catch (Exception e) {
                    log.warn("access_url failed, trying MinIO direct: {}", e.getMessage());
                }
            }

            // Strategy 3: MinIO direct URL (externalAddress/bucket/filePath)
            if (downloadUrl.isEmpty() && !filePath.isEmpty()) {
                downloadUrl = "http://localhost:10005/openim/" + filePath;
                log.info("trying MinIO direct URL: {}", downloadUrl);
            }

            if (downloadUrl.isEmpty()) {
                throw new RuntimeException(
                        "cannot find download URL. content=" + truncate(contentJson, 200));
            }

            log.info("downloading {} from {}", fileName, downloadUrl);
            Request downloadReq = new Request.Builder().url(downloadUrl).get().build();
            try (Response resp = httpClient.newCall(downloadReq).execute()) {
                if (!resp.isSuccessful()) {
                    throw new RuntimeException("download failed: HTTP " + resp.code());
                }
                Files.write(localFile, resp.body().bytes());
            }

            log.info(
                    "downloaded {} ({} bytes) to {}",
                    fileName,
                    localFile.toFile().length(),
                    localFile);
            return localFile;
        } catch (Exception e) {
            throw new RuntimeException("download file failed: " + e.getMessage(), e);
        }
    }

    /** Registers the model in model_registry via admin-api POST /api/model. */
    private void registerModel(String modelName, String originalFileName) {
        ObjectNode body = mapper.createObjectNode();
        body.put(AdminApiFields.MODEL_ID, modelName);
        body.put(AdminApiFields.NAME, originalFileName);
        body.put(AdminApiFields.PROVIDER, "ollama");
        body.put(AdminApiFields.MODEL_NAME, modelName);
        body.put(AdminApiFields.ENDPOINT, props.getOllama().getDefaultEndpoint());
        body.put(AdminApiFields.API_KEY, "ollama");
        body.put(AdminApiFields.SOURCE, "offline");
        body.put(AdminApiFields.STATUS, "active");
        body.put(AdminApiFields.DESCRIPTION, "Installed from file: " + originalFileName);

        adminApiClient.call("POST", "/api/model", null, body.toString(), "model-install");
        log.info("model registered in model_registry: {}", modelName);
    }

    private String getAdminToken() {
        return openimClient.getAdminTokenForExternalUse();
    }

    private static String truncate(String s, int n) {
        if (s == null) {
            return "null";
        }
        return s.length() <= n ? s : s.substring(0, n) + "...";
    }
}
