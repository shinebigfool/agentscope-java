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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import io.agentscope.extensions.channel.openim.directory.AgentBindingStore;
import io.agentscope.extensions.channel.openim.model.AgentBinding;
import io.agentscope.extensions.channel.openim.tool.AdminApiClient;
import java.util.Map;
import org.junit.jupiter.api.Test;

/**
 * Unit tests for {@link AgentBindingStore}. Covers cache hit/miss/negative-cache, the configured-flag
 * and enabled-flag semantics, and the best-effort (no-throw) failure path. Uses a mocked {@link
 * AdminApiClient} so no real HTTP/Mongo is needed.
 */
class AgentBindingStoreTest {

    /** admin-api returns an enabled binding nested under {configured:true, binding:{...}}. */
    private static final String ENABLED_BINDING =
            "{\"configured\":true,\"binding\":{\"binding_id\":\"b1\",\"recv_id\":\"bot1\","
                    + "\"send_id\":\"userA\",\"agent_config_id\":\"cfg1\",\"memory_scope\":"
                    + "\"conversation\",\"enabled\":true}}";

    /** admin-api response when the key is not bound. */
    private static final String NOT_CONFIGURED = "{\"configured\":false}";

    /** Disabled bindings should behave as unbound for dispatch (not a usable hit). */
    private static final String DISABLED_BINDING =
            "{\"configured\":true,\"binding\":{\"binding_id\":\"b2\",\"recv_id\":\"bot1\","
                    + "\"send_id\":\"userA\",\"agent_config_id\":\"cfg2\",\"memory_scope\":"
                    + "\"conversation\",\"enabled\":false}}";

    @Test
    void nullAdminClient_returnsNullWithoutCall() {
        AgentBindingStore store = new AgentBindingStore(null);
        assertNull(store.resolve("bot1", "userA"));
    }

    @Test
    void blankInputs_returnNullWithoutCall() {
        AdminApiClient client = mock(AdminApiClient.class);
        AgentBindingStore store = new AgentBindingStore(client);
        assertNull(store.resolve(null, "userA"));
        assertNull(store.resolve("bot1", null));
        assertNull(store.resolve("", "userA"));
        assertNull(store.resolve("bot1", ""));
        verify(client, never()).call(anyString(), anyString(), any(), any(), any());
    }

    @Test
    void missThenHit_cachesPositiveResult() {
        AdminApiClient client = mock(AdminApiClient.class);
        when(client.call(eq("GET"), eq("/api/agent-binding/resolve"), any(), any(), any()))
                .thenReturn(ENABLED_BINDING);
        AgentBindingStore store = new AgentBindingStore(client);

        AgentBinding first = store.resolve("bot1", "userA");
        AgentBinding second = store.resolve("bot1", "userA");

        assertEquals("b1", first.bindingId());
        assertEquals(first, second); // same cached instance
        verify(client, times(1)).call(anyString(), anyString(), any(), any(), any());
    }

    /** A known-unbound key is negative-cached: repeated resolves must NOT re-hit admin-api. */
    @Test
    void unboundKey_negativeCachedDoesNotRefetch() {
        AdminApiClient client = mock(AdminApiClient.class);
        when(client.call(eq("GET"), eq("/api/agent-binding/resolve"), any(), any(), any()))
                .thenReturn(NOT_CONFIGURED);
        AgentBindingStore store = new AgentBindingStore(client);

        assertNull(store.resolve("bot1", "userA"));
        assertNull(store.resolve("bot1", "userA")); // served from negative cache
        verify(client, times(1)).call(anyString(), anyString(), any(), any(), any());
    }

    /** A disabled binding is treated as unbound (so dispatch falls back to legacy). */
    @Test
    void disabledBinding_treatedAsUnboundAndNegativeCached() {
        AdminApiClient client = mock(AdminApiClient.class);
        when(client.call(eq("GET"), eq("/api/agent-binding/resolve"), any(), any(), any()))
                .thenReturn(DISABLED_BINDING);
        AgentBindingStore store = new AgentBindingStore(client);

        assertNull(store.resolve("bot1", "userA"));
        verify(client, times(1)).call(anyString(), anyString(), any(), any(), any());
    }

    /**
     * A resolve failure (admin-api throws) must not break dispatch and must not be negative-cached,
     * so the next message retries instead of sticking on the error.
     */
    @Test
    void adminApiFailure_treatedAsUnboundButNotCached() {
        AdminApiClient client = mock(AdminApiClient.class);
        when(client.call(eq("GET"), eq("/api/agent-binding/resolve"), any(), any(), any()))
                .thenThrow(new AdminApiClient.AdminApiException("boom"));
        AgentBindingStore store = new AgentBindingStore(client);

        assertNull(store.resolve("bot1", "userA")); // no throw, returns null
        assertNull(store.resolve("bot1", "userA")); // not cached → retries
        verify(client, times(2)).call(anyString(), anyString(), any(), any(), any());
    }

    /** invalidateAll clears both positive and negative cache. */
    @Test
    void invalidateAll_clearsCacheSoNextResolveRefetches() {
        AdminApiClient client = mock(AdminApiClient.class);
        when(client.call(eq("GET"), eq("/api/agent-binding/resolve"), any(), any(), any()))
                .thenReturn(NOT_CONFIGURED);
        AgentBindingStore store = new AgentBindingStore(client);

        store.resolve("bot1", "userA"); // populates negative cache
        store.invalidateAll();
        store.resolve("bot1", "userA"); // refetch after invalidation

        verify(client, times(2)).call(anyString(), anyString(), any(), any(), any());
    }

    /** Different keys resolve independently — each key is fetched once, with its own query params. */
    @Test
    void differentKeys_resolveIndependently() {
        AdminApiClient client = mock(AdminApiClient.class);
        when(client.call(eq("GET"), eq("/api/agent-binding/resolve"), any(), any(), any()))
                .thenReturn(ENABLED_BINDING);
        AgentBindingStore store = new AgentBindingStore(client);

        store.resolve("bot1", "userA");
        store.resolve("bot1", "userB"); // different sendID → cache miss

        // Each key fetched exactly once, with its own send_id in the query map.
        verify(client)
                .call(
                        eq("GET"),
                        eq("/api/agent-binding/resolve"),
                        argThat((Map<String, Object> q) -> "userA".equals(q.get("send_id"))),
                        any(),
                        any());
        verify(client)
                .call(
                        eq("GET"),
                        eq("/api/agent-binding/resolve"),
                        argThat((Map<String, Object> q) -> "userB".equals(q.get("send_id"))),
                        any(),
                        any());
    }
}
