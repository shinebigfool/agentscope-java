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
package io.agentscope.extensions.channel.openim.constant;

/**
 * Administrative role of a super bot, derived by exact nickname match. Mirrors {@code
 * openim-bot-bridge/internal/botstore.AdminRole}.
 *
 * <ul>
 *   <li>{@link #APP} — nickname "应用管理员"; account/permission/org management (tools in phase 3)
 *   <li>{@link #LLM} — nickname "大模型管理员"; LLM-config management (tools in phase 3)
 *   <li>{@link #NONE} — nickname unmatched; falls back to APP agent
 * </ul>
 */
public enum AdminRole {
    APP,
    LLM,
    ACCOUNT,
    PERMISSION,
    NONE;

    /** Nickname constants — must match OpenIM init scripts. */
    public static final String NICKNAME_APP_ADMIN = "应用管理员";

    public static final String NICKNAME_LLM_ADMIN = "大模型管理员";

    public static final String NICKNAME_ACCOUNT_ADMIN = "账号管理员";

    public static final String NICKNAME_PERMISSION_ADMIN = "权限管理员";

    /** Derives the admin role from the bot's nickname (exact match). */
    public static AdminRole fromNickname(String nickname) {
        if (NICKNAME_APP_ADMIN.equals(nickname)) {
            return APP;
        }
        if (NICKNAME_LLM_ADMIN.equals(nickname)) {
            return LLM;
        }
        if (NICKNAME_ACCOUNT_ADMIN.equals(nickname)) {
            return ACCOUNT;
        }
        if (NICKNAME_PERMISSION_ADMIN.equals(nickname)) {
            return PERMISSION;
        }
        return NONE;
    }
}
