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
 * service needs). It does exactly two things:
 *
 * <ol>
 *   <li>Routes every inbound turn by {@link MsgContext#canonicalKey()} to a stable session id, so
 *       each logical conversation keeps its own memory across turns.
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

    private final SessionTurnGate sessionTurnGate = new LocalSessionTurnGate();

    private final AtomicReference<HarnessAgent> mainAgent = new AtomicReference<>();

    /** canonicalKey -> stable session id (deterministic, so restart-safe against a distributed store). */
    private final ConcurrentHashMap<String, String> sessionMap = new ConcurrentHashMap<>();

    @Override
    public void bindMainAgent(HarnessAgent agent) {
        Objects.requireNonNull(agent, "agent");
        mainAgent.set(agent);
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
        RuntimeContext runtimeContext = rtcBuilder.build();

        return withGatedTurn(gateKey, () -> ha.call(messages, runtimeContext));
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
