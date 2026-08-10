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

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;

/**
 * Standalone entry point for the OpenIM channel webhook service.
 *
 * <p>Launches a Spring Boot WebFlux application that runs the OpenIM channel in isolation from
 * agentscope-builder: a {@link io.agentscope.extensions.channel.openim.gateway.MiniGateway}
 * dispatches inbound webhook turns to a single {@link io.agentscope.harness.agent.HarnessAgent},
 * and {@link io.agentscope.extensions.channel.openim.gateway.MiniBootstrap} wires the model,
 * BaseStore, AgentStateStore, and the channel integrator.
 *
 * <p>The bulk of the channel infrastructure (Redis inbox, bot directory, LLM client, admin
 * clients, RBAC, HITL, webhook controller) is auto-configured by
 * {@link io.agentscope.extensions.channel.openim.config.OpenImChannelAutoConfiguration}, which is
 * registered via {@code META-INF/spring/.../AutoConfiguration.imports} and picked up by Spring
 * Boot's auto-configuration mechanism independently of component scanning.
 *
 * <p>The bulk of the channel infrastructure (Redis inbox, bot directory, LLM client, admin
 * clients, RBAC, HITL, webhook controller) is auto-configured by
 * {@link io.agentscope.extensions.channel.openim.config.OpenImChannelAutoConfiguration}, which is
 * registered via {@code META-INF/spring/.../AutoConfiguration.imports} and picked up by Spring
 * Boot's auto-configuration mechanism independently of component scanning.
 *
 * <h2>Why {@code scanBasePackages} is scoped to {@code gateway}</h2>
 *
 * <p>The default scan base (this class's package) would sweep every sub-package, including
 * {@code webhook/}, whose {@link io.agentscope.extensions.channel.openim.webhook.OpenImWebhookController}
 * carries {@code @RestController}. That controller is <em>also</em> registered as a {@code @Bean}
 * by {@link io.agentscope.extensions.channel.openim.config.OpenImChannelAutoConfiguration}; letting
 * component scanning register it a second time triggers an {@code Ambiguous mapping} exception.
 *
 * <p>Scoping the scan to {@code gateway/} picks up
 * {@link io.agentscope.extensions.channel.openim.gateway.MiniBootstrap} (the only hand-written
 * {@code @Configuration}) while leaving the controller to its single auto-config {@code @Bean}.
 * This mirrors how agentscope-builder consumes this module — it scans
 * {@code io.agentscope.builder}, never the channel package.
 *
 * <p>Note: the controller cannot simply drop {@code @RestController}, because WebFlux's
 * {@code RequestMappingHandlerMapping.isHandler()} requires a type-level {@code @Controller} to
 * recognize {@code @PostMapping} routes — so the annotation is mandatory, and the scan scope is
 * the cleanest place to prevent the double registration.
 */
@SpringBootApplication(scanBasePackages = "io.agentscope.extensions.channel.openim.gateway")
public class WebhookApp {
    public static void main(String[] args) {
        SpringApplication.run(WebhookApp.class, args);
    }
}
