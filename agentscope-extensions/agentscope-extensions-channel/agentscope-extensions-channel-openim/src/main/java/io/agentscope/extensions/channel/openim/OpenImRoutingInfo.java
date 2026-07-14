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

/**
 * Carries the OpenIM-specific reply routing info (session type, recv/group ids, operation id)
 * alongside an inbound turn, so {@link OpenImChannel} knows how to deliver the agent's reply.
 *
 * <p>This is held in a per-task map keyed by {@code taskId} and consulted after the agent run
 * completes — because {@link io.agentscope.harness.agent.gateway.channel.OutboundAddress} only
 * carries a generic encoded {@code to} field that does not distinguish single vs. group chat.
 */
public record OpenImRoutingInfo(
        int sessionType, String recvId, String groupId, String botUserId, String operationId) {

    public boolean isGroupChat() {
        return sessionType == OpenImConstants.SESSION_TYPE_GROUP;
    }
}
