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
package io.agentscope.extensions.channel.openim.gateway;

import io.agentscope.core.agent.RuntimeContext;
import io.agentscope.core.message.Msg;
import io.agentscope.core.model.Model;
import io.agentscope.extensions.channel.openim.client.LlmClient;
import io.agentscope.extensions.channel.openim.client.ModelResolver;
import io.agentscope.extensions.channel.openim.directory.AgentConfigStore;
import io.agentscope.extensions.channel.openim.model.AgentConfig;
import io.agentscope.harness.agent.HarnessAgent;
import io.agentscope.harness.agent.gateway.Gateway;
import io.agentscope.harness.agent.gateway.LocalSessionTurnGate;
import io.agentscope.harness.agent.gateway.MsgContext;
import io.agentscope.harness.agent.gateway.SessionIdUtils;
import io.agentscope.harness.agent.gateway.SessionTurnGate;
import io.agentscope.harness.agent.gateway.TurnBusyException;
import io.agentscope.harness.agent.gateway.TurnLease;
import io.agentscope.harness.agent.gateway.channel.OutboundAddress;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Supplier;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;

/**
 * Minimal {@link Gateway} for the standalone OpenIM channel launch path.
 *
 * <p>This is a slimmed-down alternative to {@code HarnessGateway} (which additionally carries
 * subagent routing, wakeup dispatch, and a message bus — none of which the standalone webhook
 * service needs). It does exactly three things:
 *
 * <ol>
 *   <li>Routes every inbound turn by {@link MsgContext#canonicalKey()} to a stable session id, so
 *       each logical conversation keeps its own memory across turns.
 *   <li>Resolves a per-call model override from the agent config (when {@code agentConfigId} is
 *       present in {@link MsgContext#extra()} and an {@link AgentConfigStore} + {@link
 *       ModelResolver} are wired), so different bots can use different models through the same
 *       shared {@link HarnessAgent} — without building one agent per model.
 *   <li>Serializes concurrent turns per session via {@link SessionTurnGate}, so two webhook
 *       deliveries for the same peer never race the same {@link HarnessAgent} turn.
 * </ol>
 *
 * <p>Session ids are derived deterministically from the gate key
 * ({@code "gw-" + SessionIdUtils.deterministicHash(gateKey)}), so a process restart resolves the
 * same peer to the same session id — preserving {@link io.agentscope.core.state.AgentStateStore}
 * continuity when a distributed store is configured.
 *
 * <p>Wired by {@link MiniBootstrap#miniGateway}; the resulting gateway is handed to
 * {@link io.agentscope.extensions.channel.openim.OpenImChannelIntegrator}.
 */
public final class MiniGateway implements Gateway {

    private static final Logger log = LoggerFactory.getLogger(MiniGateway.class);

    /** Key under which a per-call {@link Model} override is stashed in {@link RuntimeContext}. */
    static final String MODEL_OVERRIDE_KEY = "modelOverride";

    /** Key in {@link MsgContext#extra()} carrying the agent-config id (set by OpenImChannel). */
    static final String AGENT_CONFIG_ID_KEY = "agentConfigId";

    private final SessionTurnGate sessionTurnGate = new LocalSessionTurnGate();

    private final AtomicReference<HarnessAgent> mainAgent = new AtomicReference<>();

    /** canonicalKey -> stable session id (deterministic, so restart-safe against a distributed store). */
    private final ConcurrentHashMap<String, String> sessionMap = new ConcurrentHashMap<>();

    /** Optional: resolves agent-config id -> AgentConfig for per-call model override. null = no override. */
    private volatile AgentConfigStore agentConfigStore;

    /** Optional: builds/caches Model instances from credentials. null = no override. */
    private volatile ModelResolver modelResolver;

    @Override
    public void bindMainAgent(HarnessAgent agent) {
        Objects.requireNonNull(agent, "agent");
        mainAgent.set(agent);
    }

    /**
     * Wires the {@link AgentConfigStore} used to resolve per-call model credentials. When null (or
     * when {@link #setModelResolver} is null), the gateway falls back to the agent's default model.
     */
    public void setAgentConfigStore(AgentConfigStore agentConfigStore) {
        this.agentConfigStore = agentConfigStore;
    }

    /**
     * Wires the {@link ModelResolver} used to build/cache per-call model overrides. When null, the
     * gateway falls back to the agent's default model.
     */
    public void setModelResolver(ModelResolver modelResolver) {
        this.modelResolver = modelResolver;
    }

    @Override
    public Mono<Msg> run(MsgContext context, List<Msg> messages) {
        return run(context, messages, null);
    }

    @Override
    public Mono<Msg> run(MsgContext context, List<Msg> messages, OutboundAddress outboundAddress) {
        MsgContext ctx = context != null ? context : MsgContext.defaultContext();
        String gateKey = ctx.canonicalKey();

        HarnessAgent ha = mainAgent.get();
        if (ha == null) {
            return Mono.error(
                    new IllegalStateException(
                            "MiniGateway.bindMainAgent must be called before run(...)"));
        }

        String sessionId =
                sessionMap.computeIfAbsent(
                        gateKey, k -> "gw-" + SessionIdUtils.deterministicHash(k));

        RuntimeContext.Builder rtcBuilder =
                RuntimeContext.builder()
                        .sessionId(sessionId)
                        .put("msgContext", ctx)
                        .put("gateKey", gateKey)
                        .put("outboundAddress", outboundAddress);
        if (ctx.userId() != null && !ctx.userId().isBlank()) {
            rtcBuilder.userId(ctx.userId());
        }

        // Per-call model override: when the upstream (OpenImChannel.dispatchByConfigViaGateway)
        // attached an agentConfigId, resolve the config and build/cache a Model from its credentials.
        // This lets different bots use different models through the same shared HarnessAgent.
        Model override = resolveModelOverride(ctx);
        if (override != null) {
            rtcBuilder.put(MODEL_OVERRIDE_KEY, override);
        }

        RuntimeContext runtimeContext = rtcBuilder.build();

        return withGatedTurn(gateKey, () -> ha.call(messages, runtimeContext));
    }

    private Model resolveModelOverride(MsgContext ctx) {
        if (agentConfigStore == null || modelResolver == null) {
            return null;
        }
        String configId = ctx.extra().get(AGENT_CONFIG_ID_KEY);
        if (configId == null || configId.isBlank()) {
            return null;
        }
        AgentConfig ac = agentConfigStore.getConfig(configId);
        if (ac == null || !ac.hasModelConfig()) {
            return null;
        }
        try {
            // stream=true: gateway path (HarnessAgent) consumes the model via model.stream() and
            // requires streaming — thinking-capable models (e.g. qwen3) also mandate streaming
            // when enable_thinking is on. The single-turn path (LlmClient) uses stream=false
            // separately (see ModelResolver.resolve(creds)).
            Model resolved = modelResolver.resolve(LlmClient.fromAgentConfig(ac), true);
            log.info(
                    "model override for configId={}: provider={} model={}",
                    configId,
                    ac.provider(),
                    ac.model());
            return resolved;
        } catch (Exception e) {
            log.warn(
                    "failed to resolve model override for configId={}: {}; using default model",
                    configId,
                    e.getMessage());
            return null;
        }
    }

    /**
     * Acquires {@code gateKey}'s turn lock for the duration of {@code turn}, releasing it on
     * completion or cancellation. Mirrors {@code HarnessGateway.withGatedTurn} so per-session
     * serialization semantics are identical to the harness gateway.
     */
    private Mono<Msg> withGatedTurn(String gateKey, Supplier<Mono<Msg>> turn) {
        AtomicReference<TurnLease> leaseRef = new AtomicReference<>();
        return Mono.defer(
                        () -> {
                            try {
                                leaseRef.set(sessionTurnGate.acquire(gateKey));
                            } catch (TurnBusyException e) {
                                log.debug(
                                        "Skipping turn for {}: gate busy ({})",
                                        gateKey,
                                        e.getMessage());
                                return Mono.empty();
                            } catch (InterruptedException e) {
                                Thread.currentThread().interrupt();
                                return Mono.error(new IllegalStateException(e));
                            }
                            return turn.get();
                        })
                .doFinally(
                        sig -> {
                            TurnLease lease = leaseRef.get();
                            if (lease != null) {
                                lease.close();
                            }
                        })
                .subscribeOn(Schedulers.boundedElastic());
    }
}
