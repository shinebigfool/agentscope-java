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
 *   <li><b>Normal bot ids</b>: {@code bot_llm_config} collection where {@code enabled != false}.
 * </ul>
 */
public class MongoBotDirectoryStore {

    private static final Logger log = LoggerFactory.getLogger(MongoBotDirectoryStore.class);

    /** Super-bot level. See BotType javadoc for why 2 not 4. */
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
    public List<BotDirectory.BotInfo> findNormalBots() {
        MongoDatabase db = mongoClient.getDatabase(databaseName);
        MongoCollection<Document> coll = db.getCollection(COLL_BOT_LLM_CONFIG);
        Bson matchStage = Aggregates.match(Filters.ne(FIELD_ENABLED, false));
        Bson lookupStage =
                Aggregates.lookup(
                        COLL_USER, // 要关联的表名
                        FIELD_BOT_ID, // COLL_BOT_LLM_CONFIG 表中的关联字段
                        FIELD_USER_ID, // COLL_USER 表中的关联字段
                        "joined_user" // 联表结果存放的临时数组名
                        );
        Bson projectStage =
                new Document(
                        "$project",
                        new Document()
                                // 保留原本的 bot_id (1表示保留)
                                .append(FIELD_BOT_ID, 1)
                                // 从联表出来的临时数组中，取第一个元素的 nickname 字段
                                .append(
                                        FIELD_NICKNAME,
                                        new Document(
                                                "$arrayElemAt",
                                                Arrays.asList("$joined_user.nickname", 0))));
        List<Bson> pipeline = Arrays.asList(matchStage, lookupStage, projectStage);
        List<BotDirectory.BotInfo> result = new ArrayList<>();
        for (Document doc : coll.aggregate(pipeline)) {
            String botId = doc.getString(FIELD_BOT_ID);
            String nickname = doc.getString(FIELD_NICKNAME);
            result.add(new BotDirectory.BotInfo(botId, nickname, BotType.NORMAL, AdminRole.NONE));
        }

        return result;
    }

    /** A super-bot record: userId + nickname (for AdminRole derivation). */
    public record SuperBotRecord(String userId, String nickname) {}
}
