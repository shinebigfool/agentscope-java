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
 * Centralized admin-api JSON field names (snake_case).
 *
 * <p>These constants mirror the {@code json} tags on the Go request structs in open-im-admin
 * ({@code internal/handler/*.go} and {@code internal/model/model.go}). Centralizing them here
 * prevents the class of bug where a field rename in the backend breaks a Java client that
 * hardcodes the old field name as a string literal (see the {@code modelId} → {@code model_id}
 * regression in {@code ModelInstallService}).
 *
 * <p>Usage: when constructing a request body for admin-api, always reference these constants
 * instead of writing string literals:
 *
 * <pre>{@code
 * body.put(AdminApiFields.MODEL_ID, modelName);   // ✓
 * body.put("model_id", modelName);                 // ✗ avoid: easy to miss on rename
 * }</pre>
 *
 * <p><b>Scope</b>: only covers fields used by admin-api ({@code /api/*}). OpenIM server fields
 * ({@code sendID}, {@code recvID}, {@code sessionType} etc.) are defined by OpenIM itself and
 * are intentionally NOT here — those stay as camelCase string literals in {@code OpenImServerClient}.
 */
public final class AdminApiFields {

    private AdminApiFields() {}

    // ---- Model registry (POST/PUT /api/model) ----
    public static final String MODEL_ID = "model_id";
    public static final String MODEL_NAME = "model_name";
    public static final String NAME = "name";
    public static final String PROVIDER = "provider";
    public static final String ENDPOINT = "endpoint";
    public static final String API_KEY = "api_key";
    public static final String SOURCE = "source";
    public static final String STATUS = "status";
    public static final String DESCRIPTION = "description";

}
