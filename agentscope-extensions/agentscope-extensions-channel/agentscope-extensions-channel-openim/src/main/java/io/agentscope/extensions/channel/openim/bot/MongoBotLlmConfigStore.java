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

import com.mongodb.client.MongoClient;
import com.mongodb.client.MongoCollection;
import com.mongodb.client.MongoDatabase;
import java.util.LinkedHashMap;
import java.util.Map;
import org.bson.Document;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Reads the {@code bot_llm_config} collection to load every normal bot's LLM configuration. Ported
 * from {@code openim-bot-bridge/internal/llmconfigstore}.
 *
 * <p>The API key is stored in plaintext (matching the current bridge/admin-api state; an
 * encryption hook is reserved for future use).
 */
public class MongoBotLlmConfigStore {

    private static final Logger log = LoggerFactory.getLogger(MongoBotLlmConfigStore.class);

    private static final String COLL = "bot_llm_config";
    private static final String FIELD_BOT_ID = "bot_id";
    private static final String FIELD_PROVIDER = "provider";
    private static final String FIELD_MODEL = "model";
    private static final String FIELD_ENDPOINT = "endpoint";
    private static final String FIELD_API_KEY = "api_key_enc";
    private static final String FIELD_SYSTEM_PROMPT = "system_prompt";
    private static final String FIELD_TEMPERATURE = "temperature";

    private final MongoClient mongoClient;
    private final String databaseName;

    public MongoBotLlmConfigStore(MongoClient mongoClient, String databaseName) {
        this.mongoClient = mongoClient;
        this.databaseName = databaseName;
    }

    /** Loads all bot LLM configs keyed by botId. */
    public Map<String, BotLlmConfig> findAll() {
        MongoDatabase db = mongoClient.getDatabase(databaseName);
        MongoCollection<Document> coll = db.getCollection(COLL);
        Map<String, BotLlmConfig> result = new LinkedHashMap<>();
        for (Document doc : coll.find()) {
            String botId = doc.getString(FIELD_BOT_ID);
            if (botId == null || botId.isEmpty()) {
                continue;
            }
            BotLlmConfig cfg =
                    new BotLlmConfig(
                            botId,
                            doc.getString(FIELD_PROVIDER),
                            doc.getString(FIELD_MODEL),
                            doc.getString(FIELD_ENDPOINT),
                            doc.getString(FIELD_API_KEY),
                            doc.getString(FIELD_SYSTEM_PROMPT),
                            readTemperature(doc));
            result.put(botId, cfg);
        }
        return result;
    }

    /** A normal bot's LLM configuration. Mirrors bridge {@code BotLLMConfig}. */
    public record BotLlmConfig(
            String botId,
            String provider,
            String model,
            String endpoint,
            String apiKey,
            String systemPrompt,
            double temperature) {}

    /**
     * Reads the {@code temperature} field tolerantly. Mongo may store it as int32 (e.g. Go's zero
     * value 0), int64, or double depending on who wrote it. {@link Document#getDouble} throws
     * ClassCastException on non-double BSON types, so we read by Object and convert.
     */
    private static double readTemperature(Document doc) {
        Object val = doc.get(FIELD_TEMPERATURE);
        if (val == null) {
            return 0.0;
        }
        if (val instanceof Number n) {
            return n.doubleValue();
        }
        return 0.0;
    }
}
