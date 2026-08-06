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
import com.mongodb.client.model.Aggregates;
import com.mongodb.client.model.Filters;
import io.agentscope.extensions.channel.openim.constant.AdminRole;
import io.agentscope.extensions.channel.openim.constant.BotType;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import org.bson.Document;
import org.bson.conversions.Bson;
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
 *   <li><b>Normal bot ids</b>: {@code agent_binding} collection where {@code enabled != false}
 *       (2026-08-05 refactor: was bot_llm_config, now merged into agent_config).
 * </ul>
 */
public class MongoBotDirectoryStore {

    private static final Logger log = LoggerFactory.getLogger(MongoBotDirectoryStore.class);

    /** Super-bot level. See BotType javadoc for why 2 not 4. */
    public static final int SUPER_BOT_LEVEL = 2;

    private static final String COLL_USER = "user";
    private static final String COLL_AGENT_BINDING = "agent_binding";
    private static final String FIELD_USER_ID = "user_id";
    private static final String FIELD_NICKNAME = "nickname";
    private static final String FIELD_APP_MANGER_LEVEL = "app_manger_level";
    private static final String FIELD_RECV_ID = "recv_id";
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

    /**
     * Returns the bot_ids of all normal bots (agent_binding with enabled != false). 2026-08-05
     * refactor: was bot_llm_config, now reads agent_binding (recv_id = bot userId).
     */
    public List<BotDirectory.BotInfo> findNormalBots() {
        MongoDatabase db = mongoClient.getDatabase(databaseName);
        MongoCollection<Document> coll = db.getCollection(COLL_AGENT_BINDING);
        Bson matchStage = Aggregates.match(Filters.ne(FIELD_ENABLED, false));
        Bson lookupStage =
                Aggregates.lookup(
                        COLL_USER,
                        FIELD_RECV_ID, // agent_binding 中的关联字段
                        FIELD_USER_ID, // user 表中的关联字段
                        "joined_user");
        Bson projectStage =
                new Document(
                        "$project",
                        new Document()
                                .append(FIELD_RECV_ID, 1)
                                .append(
                                        FIELD_NICKNAME,
                                        new Document(
                                                "$arrayElemAt",
                                                Arrays.asList("$joined_user.nickname", 0))));
        List<Bson> pipeline = Arrays.asList(matchStage, lookupStage, projectStage);
        List<BotDirectory.BotInfo> result = new ArrayList<>();
        for (Document doc : coll.aggregate(pipeline)) {
            String botId = doc.getString(FIELD_RECV_ID);
            String nickname = doc.getString(FIELD_NICKNAME);
            result.add(new BotDirectory.BotInfo(botId, nickname, BotType.NORMAL, AdminRole.NONE));
        }

        return result;
    }

    /** A super-bot record: userId + nickname (for AdminRole derivation). */
    public record SuperBotRecord(String userId, String nickname) {}
}
