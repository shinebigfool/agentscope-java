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
package io.agentscope.extensions.channel.openim;

import com.mongodb.client.MongoClient;
import com.mongodb.client.MongoCollection;
import com.mongodb.client.MongoDatabase;
import com.mongodb.client.model.Filters;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import org.bson.Document;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Reads the OpenIM MongoDB to identify bots. Ported from {@code
 * openim-bot-bridge/internal/botstore} (the {@code Refresh} query logic).
 *
 * <p>Two categories:
 *
 * <ul>
 *   <li><b>Super bots</b>: {@code user} collection where {@code app_manger_level=2} (NOT 4 —
 *       OpenIM refuses tokens for level&gt;=3).
 *   <li><b>Normal bot ids</b>: {@code bot_llm_config} collection where {@code enabled != false}.
 * </ul>
 */
public class MongoBotDirectoryStore {

    private static final Logger log = LoggerFactory.getLogger(MongoBotDirectoryStore.class);

    /** Super-bot level. See {@link BotType} javadoc for why 2 not 4. */
    public static final int SUPER_BOT_LEVEL = 2;

    private static final String COLL_USER = "user";
    private static final String COLL_BOT_LLM_CONFIG = "bot_llm_config";
    private static final String FIELD_USER_ID = "user_id";
    private static final String FIELD_NICKNAME = "nickname";
    private static final String FIELD_APP_MANGER_LEVEL = "app_manger_level";
    private static final String FIELD_BOT_ID = "bot_id";
    private static final String FIELD_ENABLED = "enabled";

    private final MongoClient mongoClient;
    private final String databaseName;

    public MongoBotDirectoryStore(MongoClient mongoClient, String databaseName) {
        this.mongoClient = mongoClient;
        this.databaseName = databaseName;
    }

    /** Returns all super bots (level=2): userId + nickname. */
    public List<SuperBotRecord> findSuperBots() {
        MongoDatabase db = mongoClient.getDatabase(databaseName);
        MongoCollection<Document> coll = db.getCollection(COLL_USER);
        List<SuperBotRecord> result = new ArrayList<>();
        for (Document doc : coll.find(Filters.eq(FIELD_APP_MANGER_LEVEL, SUPER_BOT_LEVEL))) {
            String userId = doc.getString(FIELD_USER_ID);
            String nickname = doc.getString(FIELD_NICKNAME);
            if (userId != null && !userId.isEmpty()) {
                result.add(new SuperBotRecord(userId, nickname));
            }
        }
        return result;
    }

    /** Returns the bot_ids of all normal bots (bot_llm_config with enabled != false). */
    public Set<String> findNormalBotIds() {
        MongoDatabase db = mongoClient.getDatabase(databaseName);
        MongoCollection<Document> coll = db.getCollection(COLL_BOT_LLM_CONFIG);
        Set<String> result = new HashSet<>();
        // enabled != false matches true / null / missing; only explicit false is excluded.
        for (Document doc : coll.find(Filters.ne(FIELD_ENABLED, false))) {
            String botId = doc.getString(FIELD_BOT_ID);
            if (botId != null && !botId.isEmpty()) {
                result.add(botId);
            }
        }
        return result;
    }

    /** A super-bot record: userId + nickname (for AdminRole derivation). */
    public record SuperBotRecord(String userId, String nickname) {}
}
