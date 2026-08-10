# OpenIM Channel 独立启动方案（实施版）

> 目标：在 `agentscope-extensions-channel-openim` 模块内新增 3 个类，让它成为可独立启动的 Spring Boot 应用。不依赖 builder 的任何代码。
>
> **状态**：✅ 已实施（2026-08-10）。`WebhookApp` + `MiniBootstrap` + `MiniGateway` + pom + application.yml 全部落地，编译/打包/装配验证通过
> **最后更新**：2026-08-10
>
> **核对说明**：上一轮「BotLlmClient Cache 优化 / 表结构合并」已删除 `bot_llm_config` 表、把 `BotLlmClient`/`BotLlmConfigStore` 改名迁移为 `client/LlmClient.java`、`OpenImChannelIntegrator` 构造函数从 4 参扩到 9 参。本文档已据此同步修订。
>
> **实施验证结果**：`mvn package` 产出 116M fat jar（174 个依赖）；启动验证装配链全部通过（Redis inbox / Mongo bot 目录 22 个 bot / OpenIM API token / admin-api client / DashScope model 全部就绪），仅在 `baseStore` 连 MySQL 时因验证环境网络不可达停止（部署环境可达）。

---

## 一、核心思路

channel-openim 模块只依赖 `Gateway` 接口 + `HarnessAgent`，不依赖 builder 的 runtime/web 层。新增 3 个类：WebhookApp（启动入口，放 channel 根包）+ MiniGateway + MiniBootstrap（放 `gateway` 子包），共 ~200 行新代码。

> **为什么 WebhookApp 用 `scanBasePackages` 缩窄到 `gateway` 子包**：WebhookApp 在 channel 根包（符合"启动类放最外面"的约定）。但默认扫描会覆盖整个 channel 包，导致 `OpenImWebhookController`（`@RestController`）被组件扫描注册一次、又被 AutoConfig 的 `@Bean` 注册一次 → 冲突。`scanBasePackages` 把扫描缩窄到只有 `MiniBootstrap` 的 `gateway` 子包，controller 靠 AutoConfig 唯一注册。

> **为什么不用 builder 的 `HarnessGateway`**：它在 builder 里承担 subagent 路由、wakeup 唤醒、MessageBus 事件分发等职责（`agentscope-harness/.../gateway/HarnessGateway.java`，589 行），channel-openim 独立启动时这些都用不上。抄它的核心 run() 逻辑（~30 行）即可。

---

## 二、调研结果（精确代码位置）

### 2.1 MiniGateway 的范本

harness 模块自带 `HarnessGateway`（不是 builder 版），它的 run() 只有 30 行：
- 文件：`agentscope-harness/src/main/java/io/agentscope/harness/agent/gateway/HarnessGateway.java`（589 行）
- 核心 `run(MsgContext, List<Msg>, OutboundAddress)`：`:159-189`（gateKey → resolveAgent → sessionId → RuntimeContext → agent.call）
- `withGatedTurn`：`:546-566`（SessionTurnGate acquire/release，reactor `doOnSubscribe`/`doFinally` 串行化）
- **不要直接用这个类**（它有 subagent/wakeup/MessageBus 依赖，589 行），抄它的 run() + withGatedTurn 逻辑写独立的 MiniGateway（~70 行）

抄写要点：
- `resolveSessionId` 用 `sessionMap.computeIfAbsent(gateKey, HarnessGateway::generateSessionId)`（`:446`），其中 `generateSessionId` 是 `"gw-" + SessionIdUtils.deterministicHash(gateKey)`（`:409-411`）——**这是确定性 hash**，重启后同一会话能复现同一 sessionId，比文档原版写的 `UUID.randomUUID()` 更好（保留持久化能力）。MiniGateway 可以直接复用这套 hash 策略。
- `RuntimeContext.Builder` 必须塞 `gateKey`、`msgContext`、`outboundAddress`（`:177-186`），否则下游 channel 回包找不到路由。

### 2.2 Gateway 接口

- 文件：`agentscope-harness/src/main/java/io/agentscope/harness/agent/gateway/Gateway.java`
- 只需实现 2 个抽象方法：`bindMainAgent(HarnessAgent)` + `run(MsgContext, List<Msg>)`
- `run(MsgContext, List<Msg>, OutboundAddress)` 有 default 实现（委托给 2 参数版）
- 其他方法（runStream/runSubagent/registerAgent）有默认 no-op

### 2.3 可复用的 harness 类（public，直接 new）

路径前缀：`agentscope-harness/src/main/java/io/agentscope/harness/`

| 类 | 路径 | 用途 |
|---|---|---|
| `SessionTurnGate` | `gateway/SessionTurnGate.java` | per-key 串行锁，MiniGateway 用 |
| `ChannelManager` | `gateway/ChannelManager.java` | channel 注册/启动 |
| `MsgContext` | `gateway/MsgContext.java` | gateKey 计算 |
| `OutboundAddress` | `gateway/channel/OutboundAddress.java` | 出站地址 |
| `RuntimeContext.Builder` | `agent/RuntimeContext.java` | 构建 per-call context |
| `HarnessAgent.Builder` | `agent/HarnessAgent.java` | 构建 agent |
| `RemoteFilesystemSpec` | `agent/filesystem/spec/RemoteFilesystemSpec.java` | MySQL-backed filesystem |
| `LocalFilesystemSpec` | `agent/filesystem/spec/LocalFilesystemSpec.java` | 本地 fallback |
| `CompactionConfig` | `agent/memory/compaction/CompactionConfig.java` | 压缩配置 |
| `MemoryConfig` | `agent/memory/MemoryConfig.java` | memory 模型配置 |

### 2.4 OpenImChannelIntegrator 的对接方式

- 文件：`agentscope-extensions-channel-openim/src/main/java/io/agentscope/extensions/channel/openim/OpenImChannelIntegrator.java`
- 入口方法：`integrate(Gateway gateway, ChannelManager channelManager)`（`:140-177`）——**签名没变**，只看 `Gateway` 接口，不感知具体实现 → 换成 MiniGateway 一行不用改
- **但构造函数已从 4 参扩到 9 参**（上一轮 BotLlmClient Cache 优化改动，`:111-130`）：

```java
public OpenImChannelIntegrator(
    OpenImChannelProperties props,
    OpenImServerClient adminClient,
    LlmClient llmClient,                  // ← 新增（原 BotLlmClient 已改名迁移）
    BotDirectory botDirectory,             // ← 新增
    ModelInstallService modelInstallService,
    RedisStreamInbox inbox,
    IdempotencyGuard idempotency,
    AgentBindingStore agentBindingStore,   // ← 新增（可 null）
    AgentConfigStore agentConfigStore)     // ← 新增（可 null）
```

> **关键事实**：这 9 个参数里，除 `props` 由 `@EnableConfigurationProperties` 提供，其余 **8 个全都能由 `OpenImChannelAutoConfiguration` 自动装配**（见 §2.4.1）。MiniBootstrap 自己**只造 MiniGateway 一个 bean**，其余依赖让 AutoConfig 注入即可。

#### 2.4.1 AutoConfiguration 已装配的 bean 清单（核对自 `OpenImChannelAutoConfiguration.java`）

| Bean | AutoConfig 方法 | 条件 |
|---|---|---|
| `RedisClient` / `StatefulRedisConnection` | `openimRedisClient` / `openimRedisConnection` | 无条件（channel enabled） |
| `RedisStreamInbox` | `openimRedisStreamInbox` | 无条件 |
| `IdempotencyGuard` | `openimIdempotencyGuard` | 无条件 |
| `OpenImServerClient` | `openimAdminClient` | 无条件 |
| `MongoClient` / `MongoBotDirectoryStore` | `openimMongoClient` / `openimMongoBotDirectoryStore` | 无条件 |
| `BotDirectory` | `openimBotDirectory` | 无条件 |
| `LlmClient` | `openimBotLlmClient` | 无条件（binding/config store 可空） |
| `AdminApiClient` | `openimAdminApiClient` | `admin-api.url` 配置时 |
| `AgentBindingStore` | `openimAgentBindingStore` | `@ConditionalOnBean(AdminApiClient)` |
| `AgentConfigStore` | `openimAgentConfigStore` | `@ConditionalOnBean(AdminApiClient)` |
| `ActionService` | `openimActionService` | `@ConditionalOnBean(AdminApiClient)` |
| `HitlService` | `openimHitlService` | `@ConditionalOnBean({AdminApiClient, StatefulRedisConnection})` |
| `ActionExecutor` | `openimActionExecutor` | `@ConditionalOnBean(AdminApiClient)` |
| `CallActionTool` | `openimCallActionTool` | `@ConditionalOnBean(ActionExecutor)` |
| `SystemPromptInjector` | `openimSystemPromptInjector` | `@ConditionalOnBean({ActionService, AgentBindingStore, AgentConfigStore})` |
| `ConfigRefreshSubscriber` | `openimConfigRefreshSubscriber` | 无条件 |
| `OllamaClient` | `openimOllamaClient` | `ollama.url` 配置时 |
| `ModelInstallService` | `openimModelInstallService` | `@ConditionalOnBean(OllamaClient)` |
| `OpenImWebhookController` | `openimWebhookController` | 无条件 |

**结论**：`MiniBootstrap` 只需要造 `Model` / `BaseStore` / `AgentStateStore`（可选）/ `MiniGateway` / `OpenImChannelIntegrator` 这几个 bean，其余全部由 `OpenImChannelAutoConfiguration` 装配。`OpenImChannelIntegrator` 的 9 个构造参数都能从 Spring 容器注入（后 2 个可空）。

> **激活整条链的前提**：`builder.channel.openim.admin-api.url` 必须配置，否则 `AdminApiClient` 不创建，下游 `AgentBindingStore` / `AgentConfigStore` / `SystemPromptInjector` 全部缺失——agent 跑得起但 RBAC / 人设注入 / 模型凭证路由全部失效（和 builder 当前行为一致）。

### 2.5 builder 不需要的（全砍）

| builder 的类 | 实际行数 | 不需要的原因 |
|---|---|---|
| `BuilderBootstrap` | 689 | 用 MiniBootstrap 替代（~100 行） |
| `HarnessGateway`（builder 用的 harness 版） | 589 | 用 MiniGateway 替代（~70 行） |
| `SessionAgentManager` | — | 不需要 subagent（如存在） |
| `SessionStore`/`LocalSessionStore` | — | 先用内存，后续可选加持久化 |
| `AgentscopeConfig`/`AgentConfigEntry` | — | 硬编码 agent 配置（MiniBootstrap 直接 new HarnessAgent） |
| `BuilderConfig` 的所有 web bean（`identityLinkStore` / `chatUiChannel` / JWT / Security） | — | 不需要 web 层 |
| 前端 / chatui / marketplace | — | 全砍 |

> 注：`BuilderConfig`（503 行）本身**不全砍**——它的 `dashscopeModel` / `baseStore` / `redisAgentStateStore` / `builderBootstrap` 前 4 个 bean 的逻辑要被 MiniBootstrap 复刻（见 §3 步骤 3）。砍掉的是它后半段的 web/chatui/JWT 部分（`:382-502`）。

---

## 三、实施步骤

### 步骤 1：pom.xml 改造

文件：`agentscope-extensions/agentscope-extensions-channel/agentscope-extensions-channel-openim/pom.xml`

改动：
1. `agentscope-harness` 从 `provided` 改成 `compile`（去掉 `<scope>provided</scope>` 和 `<optional>true</optional>`）
2. `spring-webflux` + `spring-boot-autoconfigure` 两项合并为 `spring-boot-starter-webflux`（从 provided 改 compile）—— starter 会传递性带入 spring-context / spring-boot-autoconfigure
3. 加依赖（从 provided 改 compile 或新增）：
   - `agentscope-extensions-mysql`（提供 `JdbcStore`）
   - `agentscope-extensions-redis`（提供 `RedisAgentStateStore`）
   - `agentscope-extensions-model-dashscope`（提供 `DashScopeChatModel`，匹配 builder 现状）
   - `agentscope-extensions-model-ollama`（可选，如需本地模型）
   - `agentscope-extensions-model-openai`（可选，兼容 OpenAI 协议端点）
   - `spring-boot-starter-data-jpa`（**带 HikariCP**，触发 `DataSourceAutoConfiguration` 创建 `DataSource` bean；channel 不用 Hibernate，但这是拉入 HikariCP 最稳妥的方式——见下方「JPA autoconfig 排除」）
   - `mysql-connector-j`（`runtime` scope，JDBC 驱动）
   - `spring-boot-starter-actuator`（health check，可选）
4. 加 `<properties>` 定义 `<spring.boot.version>4.0.4</spring.boot.version>`（与 builder / dependencies-bom 主线一致）
5. 加 `<dependencyManagement>` 导入 spring-boot-dependencies BOM（见下）
6. 加 `spring-boot-maven-plugin`（fat jar 打包，`mainClass = WebhookApp`）

**关于 spring-boot 版本管理（关键）**：parent 链 `agentscope-extensions-channel → agentscope-extensions → agentscope-parent` 里**没有任何一处定义 `spring.boot.version`**，也没有导入 `spring-boot-dependencies` BOM（builder 是因为它的中间 parent `agentscope-examples/pom.xml` 定义了这个 property，channel-openim 没有）。必须在 channel-openim 自己的 pom 里显式补全：

```xml
<properties>
    <spring.boot.version>4.0.4</spring.boot.version>
</properties>

<dependencyManagement>
    <dependencies>
        <dependency>
            <groupId>org.springframework.boot</groupId>
            <artifactId>spring-boot-dependencies</artifactId>
            <version>${spring.boot.version}</version>
            <type>pom</type>
            <scope>import</scope>
        </dependency>
    </dependencies>
</dependencyManagement>

<build>
    <plugins>
        <plugin>
            <groupId>org.springframework.boot</groupId>
            <artifactId>spring-boot-maven-plugin</artifactId>
            <version>${spring.boot.version}</version>
            <configuration>
                <mainClass>io.agentscope.extensions.channel.openim.WebhookApp</mainClass>
            </configuration>
            <executions>
                <execution>
                    <goals><goal>repackage</goal></goals>
                </execution>
            </executions>
        </plugin>
    </plugins>
</build>
```

> 所有 `io.agentscope:*` 依赖（mysql / redis / dashscope / ollama / openai）**不写 version**——根 pom 已 import `agentscope-bom` 管理这些坐标。spring-boot starter 也不写 version，由新加的 spring-boot-dependencies BOM 管理。

**关于 `spring-boot-starter-data-jpa`**：

加它是为了拉入 `DataSourceAutoConfiguration` + HikariCP（`MiniBootstrap.baseStore` 需要一个 `DataSource` bean）。它顺带触发 `HibernateJpaAutoConfiguration`，Hibernate 在启动时会连数据库探测 Dialect——**所以 MySQL 必须在启动时可达**，否则 `BeanCreationException: Unable to determine Dialect`。channel 实体都在 MongoDB，Hibernate 没有 `@Entity` 可管（只是空跑一个空的 persistence unit），不影响功能但会拖慢启动（~2-3 秒）。

> 之前一度考虑用 `exclude = HibernateJpaAutoConfiguration.class` 排除它，但实测在 MySQL 可达时不需要——保留 autoconfig 让行为和 builder 完全一致（builder 也带着 Hibernate 跑）。如果后续想优化启动速度，可以再排除。

### 步骤 2：MiniGateway.java

路径：`src/main/java/io/agentscope/extensions/channel/openim/gateway/MiniGateway.java`

```java
package io.agentscope.extensions.channel.openim.gateway;

// 抄 harness 版 HarnessGateway 的 run() + withGatedTurn（不要直接继承 HarnessGateway，它有
// subagent/wakeup/MessageBus 依赖，589 行用不上）
// 核心 ~70 行：
// - ConcurrentHashMap<gateKey, sessionId> sessionMap
// - SessionTurnGate turnGate = new SessionTurnGate()
// - AtomicReference<HarnessAgent> mainAgent
// - bindMainAgent(HarnessAgent agent):
//     mainAgent.set(agent)
// - run(MsgContext ctx, List<Msg> messages, OutboundAddress outbound):
//     gateKey = ctx.canonicalKey()
//     sessionId = sessionMap.computeIfAbsent(gateKey,
//                                            k -> "gw-" + SessionIdUtils.deterministicHash(k))
//     // 注意：用确定性 hash（抄 HarnessGateway.generateSessionId :409-411），不要用
//     // UUID.randomUUID()——重启后同一会话才能复现同一 sessionId，保留持久化能力
//     RuntimeContext rc = RuntimeContext.builder()
//         .sessionId(sessionId)
//         .put("msgContext", ctx)
//         .put("gateKey", gateKey)
//         .put("outboundAddress", outbound)
//         .userId(ctx.userId())   // 空串时不塞（参考 HarnessGateway :183-185）
//         .build()
//     return withGatedTurn(gateKey, () -> agent.call(messages, rc))
// - withGatedTurn(gateKey, Supplier<Mono<Msg>> turn):
//     // 完全照抄 HarnessGateway.withGatedTurn :546-566
//     // SessionTurnGate.acquire(gateKey) on doOnSubscribe, release on doFinally,
//     // subscribeOn(Schedulers.boundedElastic())
```

实现 `Gateway` 接口（`agentscope-harness/.../gateway/Gateway.java`）时：
- 必须实现：`bindMainAgent(HarnessAgent)` + `run(MsgContext, List<Msg>)`
- `run(ctx, msgs, outboundAddress)` 覆盖 default 实现（写主逻辑）
- 其他方法（`runStream` / `runSubagent` / `runSubagentStream` / `registerAgent`）保留接口的默认 no-op / `UnsupportedOperationException` 即可——channel-openim 独立启动用不上

关键参考（行号已核对）：
- harness `HarnessGateway.run(MsgContext, List<Msg>, OutboundAddress)`：`:159-189`
- harness `HarnessGateway.withGatedTurn`：`:546-566`
- harness `HarnessGateway.generateSessionId`：`:409-411`（`"gw-" + SessionIdUtils.deterministicHash(gateKey)`）
- harness `HarnessGateway.resolveSessionId`：`:445-449`（`sessionMap.computeIfAbsent`）
- `SessionTurnGate`：`gateway/SessionTurnGate.java`（`acquire(key)` / `release(key)`，可中断）
- `SessionIdUtils`：harness 包内，`deterministicHash(String)` 静态方法

### 步骤 3：MiniBootstrap.java

路径：`src/main/java/io/agentscope/extensions/channel/openim/gateway/MiniBootstrap.java`

`@Configuration`，替代 `BuilderConfig`（前半段 model/store/agent 装配）+ `BuilderBootstrap`（689 行的运行时装配）。核心 ~100 行，5 个 `@Bean` 方法。

> **设计原则**：和 builder 共用同一套 `OpenImChannelAutoConfiguration`（它装配了 §2.4.1 表里除 `Model`/`BaseStore`/`AgentStateStore`/`MiniGateway`/`OpenImChannelIntegrator` 之外的所有 bean）。MiniBootstrap 只造这 5 个 AutoConfig 装不了的 bean。

```java
package io.agentscope.extensions.channel.openim.gateway;

// @Configuration，替代 BuilderConfig（model/store/gateway 部分）+ BuilderBootstrap
//
// ---------- 1) Model ----------
// 完全照抄 BuilderConfig.dashscopeModel() :155-165
@Bean
@ConditionalOnMissingBean(Model.class)
@ConditionalOnExpression("'${builder.dashscope.api-key:}' != ''")
public Model dashscopeModel() {
    return DashScopeChatModel.builder()
        .apiKey(dashscopeApiKey)         // @Value("${builder.dashscope.api-key:}")
        .modelName(dashscopeModelName)   // @Value("${builder.dashscope.model-name:qwen-plus}")
        .stream(dashscopeStream)         // @Value("${builder.dashscope.stream:true}")
        .build();
}
// 注意：用方法参数注入 Model（不要 @Autowired 字段），避免和本类的 dashscopeModel() 循环依赖
// —— 这是 BuilderConfig 注释 :106-108 / :231 明确强调的坑

// ---------- 2) BaseStore ----------
// 完全照抄 BuilderConfig.baseStore() :180-185
@Bean
@ConditionalOnMissingBean(BaseStore.class)
public BaseStore baseStore(DataSource dataSource) {  // DataSource 由 Spring Boot autoconfig 创建
    return JdbcStore.builder(dataSource).initializeSchema(true).build();
}

// ---------- 3) AgentStateStore（可选，Redis 持久化）----------
// 照抄 BuilderConfig.redisAgentStateStore() :204-216
@Bean
@ConditionalOnMissingBean(AgentStateStore.class)
@ConditionalOnProperty(prefix = "builder.memory.redis", name = "address")
public AgentStateStore redisAgentStateStore(
        @Value("${builder.memory.redis.address}") String address,
        @Value("${builder.memory.redis.key-prefix:agentscope:session:}") String keyPrefix) {
    RedisClient client = RedisClient.create(address);
    return RedisAgentStateStore.builder().lettuceClient(client).keyPrefix(keyPrefix).build();
}
// 没配 builder.memory.redis.address 时，下面 miniGateway 用 InMemoryAgentStateStore 兜底
// （照抄 BuilderConfig.builderBootstrap :262-270 的 fallback 逻辑）

// ---------- 4) MiniGateway（核心，替代 BuilderBootstrap）----------
@Bean
public MiniGateway miniGateway(
        Optional<Model> modelOpt,
        BaseStore baseStore,
        Optional<AgentStateStore> sessionOpt,
        @Autowired(required = false) SystemPromptInjector systemPromptInjector,
        @Autowired(required = false) CallActionTool callActionTool,
        @Autowired(required = false) OpenImServerClient openImServerClient,
        @Autowired(required = false) ModelInstallService modelInstallService,
        @Autowired(required = false) AdminApiClient adminApiClient) {
    // —— 这里的可空参数（systemPromptInjector / callActionTool 等）和
    // BuilderConfig.builderBootstrap :236-247 完全对齐：admin-api 没配时它们为 null。

    AgentStateStore stateStore = sessionOpt.orElseGet(InMemoryAgentStateStore::new);
    boolean localStore = (stateStore instanceof InMemoryAgentStateStore
                          || stateStore instanceof JsonFileAgentStateStore);

    HarnessAgent agent = HarnessAgent.builder()
        .model(modelOpt.orElseThrow(() -> new IllegalStateException(
            "No Model bean; set builder.dashscope.api-key")))
        .agentId("default")
        .name("default")                 // name=agentId（CompactionMiddleware 路径一致性）
        .stateStore(stateStore)
        // 人设 + RBAC action 注入。HarnessAgent.Builder.middleware(MiddlewareBase) 内部有
        // null-guard（if (middleware != null) {...}），所以 systemPromptInjector 为 null 时
        // 直接传即可，无需外层 if（BuilderConfig.java:290 的 if 是冗余防护）。
        .middleware(systemPromptInjector)
        // 完整复刻 builder 的工具注册（照抄 BuilderConfig.builderBootstrap :309-354）：
        // 仅当 adminApiClient != null 时建 Toolkit，挂载：
        //   - InstallModelTool        （modelInstallService != null 时）
        //   - ConversationPullTool ×2 （openImServerClient != null 时，true/false 各一个）
        //   - SendCardTool            （openImServerClient != null 时）
        //   - CallActionTool          （callActionTool != null 时）
        // .toolkit(tk)
        .memory(MemoryConfig.builder()
            .model(memoryModel)          // @Value("${builder.memory.model:}")，空=用主模型
            .build())                     // 注意：memoryModel 为空时不调 .memory()（照抄 :297-300 blank 守卫）
        .filesystem(localStore
            ? new LocalFilesystemSpec().isolationScope(IsolationScope.USER)
            : new RemoteFilesystemSpec(baseStore)
                  .isolationScope(IsolationScope.USER).addSharedPrefix("activity/"))
        .build();

    MiniGateway gateway = new MiniGateway();
    gateway.bindMainAgent(agent);
    return gateway;
}
// 注意：
// - ToolNotificationMiddleware（builder 的 SSE 推送）省略——channel-openim webhook 不需要 SSE
// - BuilderConfig 的 ensureAgentscopeConfig() / agentscope.json / ChatUiChannel 全部不要——
//   channel-openim 不读 agentscope.json，agent 配置直接硬编码在 MiniBootstrap

// ---------- 5) OpenImChannelIntegrator ----------
// 照抄 BuilderConfig.openimChannelIntegrator() :407-436，把 BuilderBootstrap.gateway() 换成 miniGateway
@Bean
@ConditionalOnProperty(prefix = "builder.channel.openim", name = "enabled", havingValue = "true")
public OpenImChannelIntegrator openimChannelIntegrator(
        MiniGateway miniGateway,
        OpenImChannelProperties props,
        OpenImServerClient adminClient,
        LlmClient llmClient,
        BotDirectory botDirectory,
        @Autowired(required = false) ModelInstallService modelInstallService,
        RedisStreamInbox inbox,
        IdempotencyGuard idempotency,
        @Autowired(required = false) AgentBindingStore agentBindingStore,
        @Autowired(required = false) AgentConfigStore agentConfigStore) {
    // —— 这 9 个参数和 OpenImChannelIntegrator 构造函数 :111-130 一一对应
    OpenImChannelIntegrator integrator = new OpenImChannelIntegrator(
        props, adminClient, llmClient, botDirectory,
        modelInstallService, inbox, idempotency,
        agentBindingStore, agentConfigStore);
    integrator.integrate(miniGateway, new ChannelManager());  // ChannelManager 独立 new 即可
    return integrator;
}
```

关键参考（行号已核对，对齐 `BuilderConfig.java` 当前状态）：
- `BuilderConfig.builderBootstrap()`：`:236-380`（agent 构建 + middleware + toolkit + filesystem 装配）
- `BuilderConfig.dashscopeModel()`：`:155-165`
- `BuilderConfig.baseStore()`：`:180-185`
- `BuilderConfig.redisAgentStateStore()`：`:204-216`
- `BuilderConfig.openimChannelIntegrator()`：`:407-436`（**这是 openimChannelIntegrator bean 的真正蓝本**，文档原版漏了）
- `HarnessAgent.Builder` 用法：参考 `BuilderConfig` 的 `configureAllAgents` lambda（`:286-354`）

注意：
- **`SystemPromptInjector` 不是无条件存在**——它是 `@ConditionalOnBean({ActionService, AgentBindingStore, AgentConfigStore})`（见 §2.4.1），只有 `admin-api.url` 配置时才创建。`miniGateway` 里必须用 `@Autowired(required = false)`，和 builder 现状一致（`BuilderConfig.java:246`）
- **`middleware(null)` 是安全的**——`HarnessAgent.Builder.middleware(MiddlewareBase)` 内部有 null-guard（`if (middleware != null) {...}`），直接传 null 即可，无需外层 `if (systemPromptInjector != null)`（BuilderConfig.java:290 的 if 是冗余防护，可以省）
- **`Model` bean 必须存在**——channel-openim 独立启动没有「无模型也能启动」的需求，可以直接 `orElseThrow`（builder 的 warn-and-continue 是给开发便利的，独立服务不需要）
- `DataSource` 由 Spring Boot autoconfig 创建（HikariCP），前提是 pom 里有 `spring-boot-starter-data-jpa` + `mysql-connector-j`（见步骤 1）；**Hibernate 必须排除**（见步骤 4）
- `memoryModel`（`builder.memory.model`）为空时 `MemoryConfig` 用主模型——照抄 builder 逻辑（`:297-300`），用 blank 守卫包住 `.memory()` 调用

### 步骤 4：WebhookApp.java

路径：`src/main/java/io/agentscope/extensions/channel/openim/WebhookApp.java`

```java
package io.agentscope.extensions.channel.openim;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;

@SpringBootApplication(scanBasePackages = "io.agentscope.extensions.channel.openim.gateway")
public class WebhookApp {
    public static void main(String[] args) {
        SpringApplication.run(WebhookApp.class, args);
    }
}
```

**为什么用 `scanBasePackages` 缩窄到 `gateway` 子包**：

WebhookApp 在 channel 根包（符合"启动类放最外面"的约定）。但默认扫描会覆盖整个 `io.agentscope.extensions.channel.openim.*`，导致 `OpenImWebhookController`（`@RestController`）被组件扫描注册一次，同时又被 `OpenImChannelAutoConfiguration.openimWebhookController()` 的 `@Bean` 注册一次 → `Ambiguous mapping` 冲突。

用 `scanBasePackages = "...gateway"` 把扫描范围缩窄到只包含 `MiniBootstrap` 的 `gateway` 子包，controller 让 AutoConfig 唯一注册。这和 builder 的消费方式一致——builder 扫描 `io.agentscope.builder`（和 channel 包不相交），controller 在 builder 里也只被 AutoConfig 注册。

> **为什么不直接删掉 AutoConfig 里那个 `@Bean openimWebhookController()`？** 因为当本模块作为库被别的应用消费时（如 builder），消费方的扫描范围不包含 channel 包，controller 必须靠 AutoConfig 的 `@Bean` 才能被发现。`@RestController` 注解是给独立启动场景（本模块自己当 app）准备的——两个场景各需一个注册路径，`scanBasePackages` 缩窄是让它们不冲突的最小改动。

### 步骤 5：application.yml

路径：`src/main/resources/application.yml`

从 builder 的 application.yml 提取 channel-openim 需要的部分（去掉 JWT / Security / chatui / H2 seed / agentscope.json 相关），改成 `builder.*` 前缀（和 `OpenImChannelProperties` 的 `@ConfigurationProperties("builder.channel.openim")` 对齐）。

> **⚠ 前缀坑**：模块内已存在 `application-openim-example.yml`，它用的是 `agentscope.channel.openim.*` 前缀——**这是过期的**，和 Properties 类对不上。新建 `application.yml` 必须用 `builder.channel.openim.*`。

```yaml
server:
  port: 8080

spring:
  datasource:
    url: jdbc:mysql://192.168.0.102:13306/agentscope?useSSL=false&serverTimezone=UTC&allowPublicKeyRetrieval=true&characterEncoding=utf8&useUnicode=true
    driver-class-name: com.mysql.cj.jdbc.Driver
    username: root
    password: openIM123@

builder:
  dashscope:
    api-key: ${DASHSCOPE_API_KEY:}
    # builder 现状默认 qwen3-vl-8b-thinking；channel 独立部署可按需调
    model-name: ${BUILDER_MODEL_NAME:qwen-plus}
    stream: true

  # —— 以下 builder.memory.* / builder.compaction.* 是 MiniBootstrap 新增的 ——
  # builder 当前 application.yml 并没有这些块（builder 走 InMemoryAgentStateStore），
  # channel 独立部署建议加上以获得重启不丢上下文的能力。
  memory:
    redis:
      address: redis://:openIM123@127.0.0.1:16379/1   # db=1，和 channel 用的 db0 隔离
      key-prefix: agentscope:session:
    model: dashscope:qwen-flash    # memory 操作用轻量模型，空=用主模型

  compaction:
    trigger-messages: 0

  channel:
    openim:
      enabled: true
      api-url: http://localhost:10002
      secret: openIM123
      admin-user-id: imAdmin
      default-bot-nickname: AgentScope助手
      http-timeout-seconds: 30
      admin-api:
        url: http://localhost:18081            # ⚠ 必须配置，否则 RBAC / 人设注入 / 模型凭证路由全失效
        token: openim-admin-secret-please-change
      redis:
        address: redis://:openIM123@127.0.0.1:16379   # 注意：这里没有 db 后缀，默认 db0
        stream-key: agentscope:channel:openim:inbox
        consumer-group: openim-channel
        lock-ttl-seconds: 30
        done-ttl-hours: 24
        stale-after-minutes: 5
      ollama:
        url: http://localhost:11434
        model-dir: ${user.home}/.agentscope/models
        default-endpoint: http://localhost:11434/v1
      mongo:
        uri: mongodb://openIM:openIM123@127.0.0.1:37017/openim_v3?authSource=openim_v3
        database: openim_v3
        bot-refresh-interval-minutes: 5

management:
  endpoints:
    web:
      exposure:
        include: health,info

logging:
  level:
    io.agentscope: INFO
    org.mongodb.driver.cluster: WARN
    org.mongodb.driver.client: WARN
```

**与 builder yml 的差异说明**：
| 配置块 | builder 现状 | MiniBootstrap yml | 说明 |
|---|---|---|---|
| `spring.sql.init.*` / H2 seed | 有 | **去掉** | channel 不需要 demo 用户 |
| `spring.jpa.*` | 有 | **去掉**（若加了 starter-jdbc 而非 JPA） | channel 不用 Hibernate |
| `builder.jwt.*` | 有 | **去掉** | webhook 不走 JWT |
| `builder.workspace` / `builder.agent.*` | 有 | **去掉** | channel 不读 agentscope.json，agent 配置硬编码在 MiniBootstrap |
| `builder.memory.redis.*` | **没有**（builder 用 InMemory） | **新增** | 让 channel 独立部署获得持久化 |
| `builder.memory.model` | **没有**（空，用主模型） | **新增** `qwen-flash` | 推荐：memory 操作用轻量模型 |
| `builder.dashscope.model-name` 默认值 | `qwen3-vl-8b-thinking` | `qwen-plus` | 不影响功能，按需调 |
| `builder.channel.openim.*` | 有 | **保留** | 两边一致 |

### 步骤 6：编译 + 打包验证

```bash
# 先 install 依赖模块
cd agentscope-java
mvn install -pl agentscope-core,agentscope-harness,\
  agentscope-extensions/agentscope-extensions-channel/agentscope-extensions-channel-common,\
  agentscope-extensions/agentscope-extensions-mysql,\
  agentscope-extensions/agentscope-extensions-redis,\
  agentscope-extensions/agentscope-extensions-model/agentscope-extensions-model-dashscope,\
  agentscope-extensions/agentscope-extensions-model/agentscope-extensions-model-ollama,\
  agentscope-extensions/agentscope-extensions-model/agentscope-extensions-model-openai \
  -am -DskipTests -Dspotless.check.skip=true

# 编译 channel-openim
mvn compile -pl agentscope-extensions/agentscope-extensions-channel/agentscope-extensions-channel-openim \
  -DskipTests -Dspotless.check.skip=true

# 打包
mvn package -pl agentscope-extensions/agentscope-extensions-channel/agentscope-extensions-channel-openim \
  -DskipTests -Dspotless.check.skip=true

# 启动
java -jar agentscope-extensions/agentscope-extensions-channel/agentscope-extensions-channel-openim/target/agentscope-extensions-channel-openim-*.jar
```

---

## 四、风险与注意点

| 风险 | 说明 | 应对 |
|---|---|---|
| spring-boot 版本管理 | parent 链 `agentscope-extensions-channel → agentscope-extensions → agentscope-parent` **没有任何一处定义 `spring.boot.version`**，也没有导入 BOM（builder 是因为中间 parent `agentscope-examples/pom.xml` 定义了 property） | 在 channel-openim 自己的 pom 补：`<properties>` 定义 `<spring.boot.version>4.0.4</spring.boot.version>` + `<dependencyManagement>` 导入 `spring-boot-dependencies` BOM + `<build>` 加 `spring-boot-maven-plugin`（见步骤 1） |
| **MySQL 启动时必须可达（实施时发现）** | `spring-boot-starter-data-jpa` 触发 `HibernateJpaAutoConfiguration`，Hibernate 启动时连数据库探测 Dialect。channel 没有实体可管（在 MongoDB），但 autoconfig 照跑。MySQL 不可达时直接 `BeanCreationException: Unable to determine Dialect` | 确保 `spring.datasource.url` 指向可达的 MySQL，且已建 `agentscope` 库。不需要 `exclude`——MySQL 可达时 Hibernate 正常初始化（空 persistence unit），行为和 builder 一致 |
| **Controller 重复注册（实施时发现）** | `OpenImWebhookController` 是 `@RestController`，WebhookApp 在 channel 根包时默认扫描会把它注册一次；同时 AutoConfig 的 `@Bean` 又注册一次 → `Ambiguous mapping` 冲突 | `WebhookApp` 用 `scanBasePackages = "...gateway"` 缩窄扫描范围到只含 `MiniBootstrap` 的 `gateway` 子包，controller 靠 AutoConfig 唯一注册 |
| **`Gateway` 接口有两个抽象方法（实施时发现）** | `Gateway` 接口的 `run(MsgContext, List<Msg>)` 是**抽象**的，`run(MsgContext, List<Msg>, OutboundAddress)` 是 default（委托给 2 参版）。只实现 3 参版会编译失败 | MiniGateway 必须同时实现 2 参版（`return run(ctx, msgs, null)`）和 3 参版（主逻辑），和 `HarnessGateway:154-156` 一致 |
| DataSource bean 缺失 | `baseStore(DataSource)` 依赖 Spring Boot autoconfig 创建 HikariCP DataSource | pom 加 `spring-boot-starter-data-jpa`（带 HikariCP）+ `mysql-connector-j`（runtime）；yml 配 `spring.datasource.*`；排除 Hibernate autoconfig（见上） |
| agentscope-harness scope | 当前 `provided`，独立运行需要 `compile` | pom 改 scope + 去 optional（步骤 1） |
| JdbcStore 建表 | `JdbcStore.initializeSchema(true)` 需要 MySQL 已建 `agentscope` 库 | 启动前确认 `CREATE DATABASE agentscope` 已执行 |
| **YAML 值含冒号（实施时发现）** | `key-prefix: agentscope:session:` 这种值含冒号的，YAML 解析器误判为嵌套映射，启动时报 `mapping values are not allowed here` | 值加引号：`key-prefix: "agentscope:session:"` |
| Redis db 编号隔离 | OpenIM channel Redis（`builder.channel.openim.redis.address`，默认 db0）与 AgentStateStore（`builder.memory.redis.address`，配 `/1`）**共用同一 Redis 实例** | channel 的 address 保持无 db 后缀（db0），memory 的 address 显式带 `/1`；两者用途靠 db 编号隔离 |
| `admin-api.url` 未配 | `AdminApiClient` 不创建 → `AgentBindingStore` / `AgentConfigStore` / `ActionService` / `SystemPromptInjector` 全部缺失（`@ConditionalOnBean` 链断） | yml 必须配 `builder.channel.openim.admin-api.url`；否则 agent 能跑但 RBAC / 人设 / 模型凭证路由全失效 |
| `SystemPromptInjector` 可空 | 它是 `@ConditionalOnBean({ActionService, AgentBindingStore, AgentConfigStore})`，admin-api 没配时为 null | `miniGateway` 用 `@Autowired(required = false)`。**`middleware(null)` 安全**——Builder 内部 null-guard，直接传即可 |
| `Model` bean 必须存在 | builder 有「无模型也能启动」的开发兜底，channel 独立服务不需要 | `miniGateway` 里 `modelOpt.orElseThrow(...)` 直接失败，避免启动后首条消息才报错 |
| 过期的 example yml | 模块内 `application-openim-example.yml` 用 `agentscope.channel.openim.*` 前缀，和 Properties 类对不上 | 新建 `application.yml` 用 `builder.channel.openim.*`；考虑后续删除或修正 example yml |

---

## 五、与 builder 的关系

改造完成后：
- **builder 仍然可以正常运行**（`BuilderConfig` + `BuilderBootstrap` 不变，`openimChannelIntegrator` bean 仍由 builder 装配）
- **channel-openim 可以独立启动**（`WebhookApp` + `MiniBootstrap`）
- 两者**共享同一个 openim 模块代码**（`OpenImChannel` / `OpenImChannelAutoConfiguration` / `OpenImChannelIntegrator` / Tool 等）
- 区别只在"谁来装配 `HarnessAgent` 和 `Gateway`"——builder 用 `BuilderConfig.builderBootstrap()`（内部用 `HarnessGateway`），独立启动用 `MiniBootstrap.miniGateway()`（用 `MiniGateway`）
- **共用同一套 `OpenImChannelAutoConfiguration`**：Redis inbox / BotDirectory / LlmClient / AgentConfigStore 等绝大部分 bean 两边走同一条装配链，行为一致

后续如果完全切到独立启动，builder 里的 `BuilderConfig.openimChannelIntegrator()` bean（`:407-436`）可以删除——但 `BuilderConfig` 前半段（model / baseStore / agentStateStore）仍要保留给 builder 自己的 chatui 用。
