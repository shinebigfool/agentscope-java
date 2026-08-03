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
import io.agentscope.extensions.channel.openim.client.ModelInstallService;
import java.util.Map;
import reactor.core.publisher.Mono;

/**
 * A special tool that sets a "pending model install" marker in Redis, telling the webhook layer to
 * treat the next file message from this user as a model file to install.
 *
 * <p>The LLM calls this tool when the user asks to install an offline model. The tool response
 * tells the LLM to reply "please send the .gguf file". When the user then sends a file message,
 * the webhook detects the pending marker and triggers the install flow.
 *
 * <p>The webhook already restricts file processing to AdminRole.LLM bots only, so the marker is
 * global (not per-bot/per-user). This avoids the need to extract session IDs from ToolCallParam.
 */
public class InstallModelTool extends ToolBase {

    private final ModelInstallService modelInstallService;
    // Optional: for RBAC permission check (P3). null = skip check (backward compatible).
    private final AdminApiClient adminClient;

    public InstallModelTool(ModelInstallService modelInstallService) {
        this(modelInstallService, null);
    }

    public InstallModelTool(ModelInstallService modelInstallService, AdminApiClient adminClient) {
        super(
                ToolBase.builder()
                        .name("install_model")
                        .description(
                                "启动离线模型安装流程。当用户想安装离线大模型（如上传 .gguf 文件）时调用此工具。"
                                        + "调用后系统会等待用户发送 .gguf 模型文件，自动完成下载、加载和注册。")
                        .inputSchema(Map.of("type", "object", "properties", Map.of()))
                        .readOnly(true)
                        .concurrencySafe(true));
        this.modelInstallService = modelInstallService;
        this.adminClient = adminClient;
    }

    @Override
    public Mono<ToolResultBlock> callAsync(ToolCallParam param) {
        String callId =
                param.getToolUseBlock() != null ? param.getToolUseBlock().getId() : getName();

        var ctx = param.getRuntimeContext();
        String askUserId = ctx != null ? ctx.getUserId() : null;

        // RBAC permission check (P3). Only super_admin / org_admin should install models.
        if (adminClient != null && askUserId != null && !askUserId.isBlank()) {
            if (!adminClient.checkPermission(askUserId, "*", "install_model")) {
                return Mono.just(
                        new ToolResultBlock(
                                callId,
                                getName(),
                                TextBlock.builder().text("无权限调用此操作：install_model").build()));
            }
        }

        String resultText;
        if (askUserId != null) {
            modelInstallService.setPendingInstallByUser(askUserId);
            resultText = "已进入模型安装模式。请回复一条消息告诉用户：请发送 .gguf 格式的模型文件。" + "收到文件后系统将自动完成安装。等待时间30分钟。";
        } else {
            resultText = "无法获取会话信息，安装失败。";
        }

        return Mono.just(
                new ToolResultBlock(
                        callId, getName(), TextBlock.builder().text(resultText).build()));
    }
}
