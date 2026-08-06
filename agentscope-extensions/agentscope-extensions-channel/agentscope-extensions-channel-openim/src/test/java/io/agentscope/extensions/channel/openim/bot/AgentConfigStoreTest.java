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
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import io.agentscope.extensions.channel.openim.directory.AgentConfigStore;
import io.agentscope.extensions.channel.openim.model.AgentConfig;
import io.agentscope.extensions.channel.openim.tool.AdminApiClient;
import org.junit.jupiter.api.Test;

/**
 * Unit tests for {@link AgentConfigStore}. Mirrors {@code AgentBindingStoreTest}: cache
 * hit/miss/negative-cache, enabled-flag semantics, and best-effort (no-throw) failure. Uses a
 * mocked {@link AdminApiClient}; note config lookup puts the id in the path (not query) and a 404 is
 * an {@link AdminApiClient.AdminApiException} (not a structured flag like binding resolve).
 */
class AgentConfigStoreTest {

    /** admin-api returns an enabled config object directly in data. */
    private static final String ENABLED_CONFIG =
            "{\"config_id\":\"cfg1\",\"name\":\"法务专家\",\"persona_prompt\":\"你是法务\","
                    + "\"llm_config_id\":\"bot_legal\",\"memory_scope\":\"conversation\","
                    + "\"enabled\":true}";

    /** A disabled config should behave as missing for dispatch (not a usable hit). */
    private static final String DISABLED_CONFIG =
            "{\"config_id\":\"cfg2\",\"name\":\"停用的\",\"persona_prompt\":\"\",\"llm_config_id\":"
                    + "\"bot_x\",\"memory_scope\":\"conversation\",\"enabled\":false}";

    @Test
    void nullAdminClient_returnsNullWithoutCall() {
        AgentConfigStore store = new AgentConfigStore(null);
        assertNull(store.getConfig("cfg1"));
    }

    @Test
    void blankId_returnsNullWithoutCall() {
        AdminApiClient client = mock(AdminApiClient.class);
        AgentConfigStore store = new AgentConfigStore(client);
        assertNull(store.getConfig(null));
        assertNull(store.getConfig(""));
        verify(client, never()).call(anyString(), anyString(), any(), any(), any());
    }

    @Test
    void missThenHit_cachesPositiveResult() {
        AdminApiClient client = mock(AdminApiClient.class);
        when(client.call(eq("GET"), eq("/api/agent-config/cfg1"), isNull(), isNull(), isNull()))
                .thenReturn(ENABLED_CONFIG);
        AgentConfigStore store = new AgentConfigStore(client);

        AgentConfig first = store.getConfig("cfg1");
        AgentConfig second = store.getConfig("cfg1");

        assertEquals("cfg1", first.configId());
        assertEquals("法务专家", first.name());

        assertEquals(first, second); // same cached instance
        verify(client, times(1)).call(anyString(), anyString(), any(), any(), any());
    }

    /**
     * A disabled config is treated as missing (so dispatch falls back to legacy) and negative-cached
     * — repeated lookups must NOT re-hit admin-api.
     */
    @Test
    void disabledConfig_treatedAsMissingAndNegativeCached() {
        AdminApiClient client = mock(AdminApiClient.class);
        when(client.call(eq("GET"), eq("/api/agent-config/cfg2"), isNull(), isNull(), isNull()))
                .thenReturn(DISABLED_CONFIG);
        AgentConfigStore store = new AgentConfigStore(client);

        assertNull(store.getConfig("cfg2")); // disabled → null
        assertNull(store.getConfig("cfg2")); // served from negative cache
        verify(client, times(1)).call(anyString(), anyString(), any(), any(), any());
    }

    /**
     * A 404 (config not found) surfaces as an AdminApiException. It must not break dispatch and must
     * not be cached, so the next message retries.
     */
    @Test
    void adminApiFailure_treatedAsMissingButNotCached() {
        AdminApiClient client = mock(AdminApiClient.class);
        when(client.call(eq("GET"), eq("/api/agent-config/missing"), isNull(), isNull(), isNull()))
                .thenThrow(new AdminApiClient.AdminApiException("not found"));
        AgentConfigStore store = new AgentConfigStore(client);

        assertNull(store.getConfig("missing")); // no throw, returns null
        assertNull(store.getConfig("missing")); // not cached → retries
        verify(client, times(2)).call(anyString(), anyString(), any(), any(), any());
    }

    /** invalidateAll clears both positive and negative cache. */
    @Test
    void invalidateAll_clearsCacheSoNextLookupRefetches() {
        AdminApiClient client = mock(AdminApiClient.class);
        when(client.call(eq("GET"), eq("/api/agent-config/cfg1"), isNull(), isNull(), isNull()))
                .thenReturn(ENABLED_CONFIG);
        AgentConfigStore store = new AgentConfigStore(client);

        store.getConfig("cfg1"); // populates positive cache
        store.invalidateAll();
        store.getConfig("cfg1"); // refetch after invalidation

        verify(client, times(2)).call(anyString(), anyString(), any(), any(), any());
    }

    /** Different ids resolve independently. */
    @Test
    void differentIds_resolveIndependently() {
        AdminApiClient client = mock(AdminApiClient.class);
        when(client.call(eq("GET"), eq("/api/agent-config/cfg1"), isNull(), isNull(), isNull()))
                .thenReturn(ENABLED_CONFIG);
        when(client.call(eq("GET"), eq("/api/agent-config/cfg2"), isNull(), isNull(), isNull()))
                .thenReturn(DISABLED_CONFIG);
        AgentConfigStore store = new AgentConfigStore(client);

        AgentConfig a = store.getConfig("cfg1");
        AgentConfig b = store.getConfig("cfg2");

        assertEquals("cfg1", a.configId());
        assertNull(b); // cfg2 disabled → treated as missing
        verify(client).call(eq("GET"), eq("/api/agent-config/cfg1"), isNull(), isNull(), isNull());
        verify(client).call(eq("GET"), eq("/api/agent-config/cfg2"), isNull(), isNull(), isNull());
    }
}
