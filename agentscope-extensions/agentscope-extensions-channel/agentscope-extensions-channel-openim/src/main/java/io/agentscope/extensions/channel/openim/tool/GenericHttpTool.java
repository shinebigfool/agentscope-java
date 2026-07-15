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
package io.agentscope.extensions.channel.openim.tool;

import io.agentscope.core.message.TextBlock;
import io.agentscope.core.message.ToolResultBlock;
import io.agentscope.core.tool.ToolBase;
import io.agentscope.core.tool.ToolCallParam;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import reactor.core.publisher.Mono;

/**
 * A declarative HTTP tool backed by {@link AdminApiClient}. Each instance maps to one admin-api
 * endpoint: a name, description, HTTP method, path template (with {@code :param} placeholders), and
 * a raw JSON-Schema input schema. At call time the LLM-supplied input map is used to fill path
 * placeholders and form the query/body, then the admin-api response is returned as the tool result.
 *
 * <p>Ported from {@code openim-bot-bridge/internal/agent/tools_http.go} (GenericHTTPTool).
 */
public class GenericHttpTool extends ToolBase {

    private static final Logger log = LoggerFactory.getLogger(GenericHttpTool.class);

    private static final Pattern PATH_PARAM = Pattern.compile(":([a-zA-Z_][a-zA-Z0-9_]*)");

    private final String httpMethod;
    private final String pathTemplate;
    private final List<String> pathParams;
    private final AdminApiClient client;

    /**
     * Creates a new HTTP tool.
     *
     * @param name tool name shown to the LLM
     * @param description tool description shown to the LLM
     * @param httpMethod GET / POST / PUT / DELETE
     * @param pathTemplate path with {@code :param} placeholders, e.g. {@code /api/user/:uid}
     * @param inputSchema raw JSON-Schema map (the {@code parameters} field of the tool schema)
     * @param readOnly whether this tool is read-only (no side effects)
     * @param client the admin-api client
     */
    public GenericHttpTool(
            String name,
            String description,
            String httpMethod,
            String pathTemplate,
            Map<String, Object> inputSchema,
            boolean readOnly,
            AdminApiClient client) {
        super(
                ToolBase.builder()
                        .name(name)
                        .description(description)
                        .inputSchema(inputSchema)
                        .readOnly(readOnly)
                        .concurrencySafe(true));
        this.httpMethod = httpMethod.toUpperCase();
        this.pathTemplate = pathTemplate;
        this.pathParams = extractPathParams(pathTemplate);
        this.client = client;
    }

    @Override
    public Mono<ToolResultBlock> callAsync(ToolCallParam param) {
        Map<String, Object> input = new HashMap<>(param.getInput());
        String operationId = extractOperationId(param);
        String callId =
                param.getToolUseBlock() != null ? param.getToolUseBlock().getId() : getName();

        // 1) Fill path params (:uid → input["uid"]) and remove them from the remaining input.
        String resolvedPath = resolvePath(input);
        Map<String, Object> remaining = new LinkedHashMap<>(input);
        for (String pp : pathParams) {
            remaining.remove(pp);
        }

        // 2) Split remaining into query (GET/DELETE) vs body (POST/PUT).
        Map<String, Object> query = null;
        Object body = null;
        if ("GET".equals(httpMethod) || "DELETE".equals(httpMethod)) {
            query = remaining;
        } else {
            body = remaining;
        }

        try {
            String data = client.call(httpMethod, resolvedPath, query, body, operationId);
            log.info(
                    "tool {} called; {} {} body={} → {} chars",
                    getName(),
                    httpMethod,
                    resolvedPath,
                    body,
                    data.length());
            return Mono.just(
                    new ToolResultBlock(callId, getName(), TextBlock.builder().text(data).build()));
        } catch (Exception e) {
            // Return the error to the LLM so it can react (e.g. tell the user it failed).
            log.warn("tool {} failed; path={} err={}", getName(), resolvedPath, e.getMessage());
            String errJson = "{\"error\":\"" + escape(e.getMessage()) + "\"}";
            return Mono.just(
                    new ToolResultBlock(
                            callId, getName(), TextBlock.builder().text(errJson).build()));
        }
    }

    /** Fills {@code :param} placeholders from the input map. */
    private String resolvePath(Map<String, Object> input) {
        Matcher m = PATH_PARAM.matcher(pathTemplate);
        StringBuilder sb = new StringBuilder();
        while (m.find()) {
            String key = m.group(1);
            Object val = input.get(key);
            m.appendReplacement(sb, Matcher.quoteReplacement(val != null ? val.toString() : ""));
        }
        m.appendTail(sb);
        return sb.toString();
    }

    /** Extracts {@code :param} names from the path template. */
    private static List<String> extractPathParams(String pathTemplate) {
        java.util.List<String> params = new java.util.ArrayList<>();
        Matcher m = PATH_PARAM.matcher(pathTemplate);
        while (m.find()) {
            params.add(m.group(1));
        }
        return params;
    }

    private static String extractOperationId(ToolCallParam param) {
        // Best-effort: no direct access; the client generates a fallback.
        return null;
    }

    private static String escape(String s) {
        if (s == null) {
            return "";
        }
        return s.replace("\\", "\\\\").replace("\"", "\\\"").replace("\n", "\\n");
    }
}
