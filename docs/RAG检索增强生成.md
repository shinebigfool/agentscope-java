# RAG（检索增强生成）学习笔记

> 整理自 agentscope-java 项目实战 + Dify/Bailian 调研。
> 面向"能讲清楚原理 + 能说清工程取舍 + 能写接入代码"的目标。

---

## 目录

1. [RAG 是什么 & 为什么用它](#1-rag-是什么--为什么用它)
2. [托管 RAG 服务 vs 自建 RAG](#2-托管-rag-服务-vs-自建-rag) ⭐
3. [常用向量数据库](#3-常用向量数据库) ⭐
4. [自建 RAG 需要实现的 6 步（含代码）](#4-自建-rag-需要实现的-6-步含代码) ⭐
5. [智能体怎么对接 RAG（两种模式）](#5-智能体怎么对接-rag两种模式) ⭐
6. [检索质量优化（进阶）](#6-检索质量优化进阶)
7. [常见面试问答](#7-常见面试问答)
8. [记忆口诀 & 决策树](#8-记忆口诀--决策树)

---

## 1. RAG 是什么 & 为什么用它

### 定义
**RAG = Retrieval-Augmented Generation（检索增强生成）**。核心思想：**先查资料，再回答**——不让 LLM 凭训练时的记忆硬答，而是先从外部知识库检索相关资料，把资料塞进 prompt，让 LLM 基于资料生成答案。

### 解决 LLM 的 4 个硬伤

| LLM 的硬伤 | RAG 怎么补 |
|---|---|
| **知识有截止日期**（训练数据是过去的） | 实时从知识库检索最新资料 |
| **不知道私有数据**（公司文档、个人笔记它没见过） | 私有数据进向量库，检索出来喂给它 |
| **会幻觉**（不懂装懂编答案） | 基于检索资料作答，可追溯、可引用 |
| **上下文窗口有限**（塞不下整个知识库） | 只检索最相关的几段，不全塞 |

### 和微调的区别（高频面试题）

| 维度 | 微调（Fine-tuning） | RAG |
|---|---|---|
| 怎么让 LLM 懂私有知识 | 重新训练模型权重 | 外接知识库实时查 |
| 更新成本 | 高（要训练、要算力、要数据清洗） | 低（加文档进库即可） |
| 知识时效性 | 差（每次更新都要重训） | 好（实时检索） |
| 可解释性 | 差（知识融在权重里） | 好（能引用来源） |
| 适合场景 | 改变模型的风格/行为/领域适配 | 灌输动态知识、外部资料 |

> 💡 **一句话**：微调改"能力"，RAG 补"知识"。实际项目常组合用（微调调风格 + RAG 补知识）。

### 完整流程图

```
【离线入库】（文档更新时跑）
原始文档 → ①解析 → ②切片 → ③向量化 → ④存入向量库（建索引）

【在线检索】（用户提问时跑）
用户问题 → ⑤问题向量化 → ⑥向量库相似度检索 → 取 Top-K 段落
         → 拼进 prompt → LLM 基于资料生成答案
```

---

## 2. 托管 RAG 服务 vs 自建 RAG ⭐

### 核心区别

```
自建：你自己拼整条流水线（切片+embedding+向量库+检索全自己干）
托管：云服务把整条流水线打包，你只管"传文档"+"调检索API"
```

### 对比表

| 维度 | 托管 RAG（Dify/Bailian/RAGFlow） | 自建 RAG |
|---|---|---|
| 文档向量化 | ✅ 服务端自动（切片+embedding） | 🔧 自己调 embedding + 选切片策略 |
| 向量存储 | ✅ 服务托管，不用运维 | 🔧 自己部署/运维向量库 |
| 灌库方式 | 网页控制台上传 | 代码调 `addDocuments()` |
| 检索 | 调 retrieve API | 代码调 `search()` 自己算相似度 |
| Embedding 模型 | 用它内置的 | 自己挑 |
| 运维成本 | 几乎为零 | 高（向量库要部署监控扩容） |
| 数据控制权 | 数据在它服务器 | 完全在自己手里 |
| 可定制 | 受它功能限制 | 完全可控 |
| 增强能力 | 通常送 rerank/混合检索/查询改写 | 要自己实现 |

### 托管服务的代表

| 服务 | 特点 |
|---|---|
| **Dify** | 开源可私有部署，内置 Weaviate 向量库，还有应用编排能力（拖拽搭应用） |
| **Bailian（百炼）** | 阿里云托管，支持 rerank、查询改写、多轮，国内访问快 |
| **RAGFlow** | 开源，深度文档解析（OCR、表格、知识图谱）强 |
| **Haystack** | 开源框架，偏库而非平台 |

### ⚠️ 重要澄清：托管服务 ≠ 纯向量库

| | 纯向量库（Milvus/Qdrant） | 托管 RAG 服务（Dify） |
|---|---|---|
| 存向量+算相似度 | ✅ 核心功能 | ✅（内部用向量库实现） |
| 文档解析/切片 | ❌ 你自己做 | ✅ 自带 |
| 调 embedding | ❌ 你自己调 | ✅ 自带 |
| 接收原始 query 文本检索 | ❌ 只收向量 | ✅ 直接收文本 |

> **托管 RAG = 把"解析→切片→embedding→向量库→检索"整条链打包的云服务**，比纯向量库省事得多。

---

## 3. 常用向量数据库 ⭐

### 选型速查

| 向量库 | 特点 | 适合场景 | 运维 |
|---|---|---|---|
| **Milvus** | 工业级、大规模、高性能 | 海量向量（>百万）、生产环境 | 重（需 etcd+minio） |
| **Qdrant** | Rust 写、高性能、轻量 | 中大规模、追求性能 | 中 |
| **PgVector** | PostgreSQL 扩展 | 已有 PG、中小规模、不想多装服务 | 轻（装个扩展） |
| **Weaviate** | 支持混合检索、AI 原生 | 语义+结构混合搜索 | 中 |
| **Chroma** | 极轻量、纯 Python | 开发测试、小数据 | 零 |
| **Elasticsearch** | dense_vector + kNN | 已有 ES 集群 | 中 |
| **Redis Stack** | 复用 Redis | 已有 Redis、要低延迟 | 轻 |
| **InMemoryStore** | 进程内 Map | 仅开发测试（重启即丢） | 零 |

### 选型口诀
> 轻量用 Chroma，本地用 PgVector，大规模用 Milvus，混合检索用 Weaviate，全托管用托管服务。

### 面试常问：向量库和普通数据库的区别？
普通数据库按"字段值精确匹配"查（`WHERE id=123`）；向量库按"向量相似度"查（找距离最近的 K 个向量），用的是**近似最近邻（ANN）算法**（HNSW/IVF 等），牺牲一点精度换海量数据的检索速度。

---

## 4. 自建 RAG 需要实现的 6 步（含代码）⭐

### 6 步总览

| 步骤 | 阶段 | 说明 |
|---|---|---|
| ① 文档解析 | 离线 | PDF/Word/Markdown → 统一的文本结构 |
| ② 文本切片 | 离线 | 长文本切成语义块（chunk） |
| ③ 向量化（embedding） | 离线 | 每个文本块 → 高维向量（调 embedding 大模型） |
| ④ 存入向量库 + 建索引 | 离线 | 向量+原文+元数据一起存 |
| ⑤ 问题向量化 | 在线 | 用户问题 → 向量（**必须用同一个 embedding 模型**） |
| ⑥ 相似度检索 | 在线 | 在库里找最像的 Top-K 块，喂给 LLM |

### 代码示例（agentscope 风格，6 步全包）

```java
// ============ 离线入库（文档更新时跑）============

// 选 embedding 模型（③ 用）
EmbeddingModel embedder = DashScopeTextEmbedding.builder()
        .apiKey("sk-xxx")
        .modelName("text-embedding-v3")
        .dimensions(1024)                    // 维度要和向量库一致！
        .build();

// 选向量库（④ 用）
VDBStoreBase store = MilvusStore.builder()   // 也可换 PgVector/InMemoryStore
        .uri("http://localhost:19530")
        .dimensions(1024)                    // 必须和 embedder 维度一致！
        .build();

// 组装 Knowledge（把 embedder + store 绑在一起）
SimpleKnowledge knowledge = SimpleKnowledge.builder()
        .embeddingModel(embedder)
        .embeddingStore(store)
        .build();

// 解析 + 切片 + 向量化 + 入库（①②③④ 一步搞定）
Reader reader = new PDFReader();             // ① 选解析器（PDFReader/WordReader/TextReader）
List<Document> docs = reader.read(           // ①② 解析+切片（默认按段落，512字，overlap50）
        ReaderInput.fromString("/path/to/制度.pdf")).block();
knowledge.addDocuments(docs).block();        // ③④ 内部自动 embed + 存库建索引


// ============ 在线检索（用户提问时跑）============

List<Document> hits = knowledge.retrieve(    // ⑤⑥ 自动把问题 embed + 库里检索
        "差旅报销标准是多少？",
        RetrieveConfig.builder()
                .limit(5)                    // 取 Top-5
                .scoreThreshold(0.5)         // 相似度门槛
                .build()).block();
// hits = 找到的 5 个最相关文档块，拼进 prompt 喂给 LLM
```

### 切片策略（高频面试点）

| 策略 | 说明 | 优缺点 |
|---|---|---|
| `CHARACTER` | 按字符数硬切 | 简单，但可能切坏词 |
| `PARAGRAPH` | 按段落边界切（默认） | 尊重语义，推荐 |
| `TOKEN` | 按 token（≈4字符）切 | 对齐 LLM 计费 |
| `overlap` | 相邻块重叠（如50字） | 保留上下文，避免边界信息丢失 |

> 经验值：**chunkSize=500~1000 字，overlap=50~100**。

### ⚠️ 自建必踩的坑

1. **embedding 维度全程一致**：入库 1024 维，检索必须同模型同维度。换模型=维度变=全废，要重灌库。
2. **切片大小影响质量**：太大浪费 token 且答非所问，太小上下文断裂。
3. **向量库要自己运维**：InMemory 重启即丢，生产要 Milvus/PgVector。
4. **纯向量检索可能不准**：要加 rerank/混合检索（见第 6 节）。

---

## 5. 智能体怎么对接 RAG（两种模式）⭐

Agent 接 RAG 有两种集成模式，核心区别是"**谁来决定何时检索**"：

### 模式对比

| 模式 | 谁决定检索 | 怎么工作 | 适合 |
|---|---|---|---|
| **GENERIC（自动注入）** | 系统（每次必查） | 加个 Hook，每次调用前自动检索，结果以 `<retrieved_knowledge>` 注入 prompt | 简单问答（每问必查） |
| **AGENTIC（工具调用）** | LLM 自己决定 | 暴露 `retrieve_knowledge` 工具，LLM 判断要不要查 | 复杂任务（有时不需要查） |

### 代码示例

```java
// GENERIC 模式：每次调用自动检索注入
ReActAgent agent = ReActAgent.builder()
        .name("QA机器人")
        .model(chatModel)
        .knowledge(knowledge)                // 注入知识库
        .ragMode(RAGMode.GENERIC)            // 自动模式
        .build();
// 用户每问一句，系统自动先 retrieve 再让 LLM 答

// AGENTIC 模式：LLM 自己决定何时查
ReActAgent agent = ReActAgent.builder()
        .name("智能助手")
        .model(chatModel)
        .knowledge(knowledge)
        .ragMode(RAGMode.AGENTIC)            // 工具模式
        .sysPrompt("需要查资料时调用 retrieve_knowledge 工具")
        .build();
// LLM 觉得需要才调工具查，不需要就直接答
```

### 应用层集成方式（绕开框架内置）

如果框架的 RAG 能力废弃/不可用，标准做法是**自己写个工具挂到 agent**：

```java
public class CompanyKnowledgeSearchTool {
    @Tool(name = "company_knowledge_search",
          description = "检索公司文档知识库")
    public String search(@ToolParam("query") String query) {
        // 调你的 RAG 服务（自建向量库 或 Dify/Bailian API）
        return knowledge.retrieve(query, config).toString();
    }
}
// 注册到 agent 工具箱
toolkit.registerTool(new CompanyKnowledgeSearchTool(...));
```

这种方式等价于 AGENTIC 模式，但不依赖框架的 RAG 抽象——更灵活、更可控。

### 三种"知识接入"对比（面试可展开）

| 方式 | 机制 | 适合 |
|---|---|---|
| RAG（向量检索） | embedding + 向量库语义检索 | 大量文档、语义模糊查询 |
| 长上下文（塞全文） | 把文档全塞 prompt | 文档很小（<几万字） |
| 关键词搜索 | BM25/正则扫文件 | 精确关键词匹配 |

> 现在 LLM 上下文窗口越来越大（百万 token），但 RAG 仍必要：①成本（塞全文贵）②精度（噪音多反而答不准）③时效（每次检索最新）。

---

## 6. 检索质量优化（进阶）

纯向量检索（embedding 相似度）有时不准，进阶优化手段：

### ① Rerank（重排序）⭐ 最常用
```
向量检索召回 20 条（快，粗）→ Rerank 模型精排取前 5（慢，准）
```
- Embedding 负责"召回"（从海量里快速找候选）
- Rerank 负责"精排"（对候选做精细化排序）
- Dify/Bailian 内置；自建要接 rerank 模型（如 bge-reranker）

### ② 混合检索（Hybrid Search）
- **向量检索**（语义）+ **关键词检索**（BM25）结合
- 各打分后加权融合
- 例：用户搜"Q3 销售报告"——向量找到"三季度业绩"，关键词命中"Q3"字面

### ③ 查询改写（Query Rewriting）
- 用户口语化问题 → 改写成更适合检索的词
- 例："那个报销的事" → "差旅费用报销流程标准"
- Bailian 等托管服务内置

### ④ 元数据过滤
- 检索时加过滤条件：只查"部门=财务"的文档
- 缩小检索范围，提升精度和速度

### ⑤ 多路召回
- 同时查多个知识库 / 多种检索方式，结果合并去重

---

## 7. 常见面试问答

### Q1: RAG 和微调怎么选？
**答**：RAG 补"知识"（动态、可更新、可引用），微调改"能力/风格"（领域适配、语气）。实际常组合：微调让模型更懂领域表达，RAG 补最新知识。**知识频繁变化优先 RAG**（更新成本低）。

### Q2: 为什么检索时必须用入库时的同一个 embedding 模型？
**答**：向量库的索引是按某个模型的向量空间建的（如 1024 维）。换模型=向量空间变了=之前存的向量和新的问题向量不在同一空间，相似度计算无意义。**换 embedding 模型必须重新灌整个库**。

### Q3: 切片（chunking）为什么重要？怎么切？
**答**：切片决定了"检索单元"的粒度。太大→检索到冗余信息、浪费 token；太小→上下文断裂、答非所问。一般按段落切（PARAGRAPH），chunkSize 500~1000 字，加 overlap 50~100 防边界丢信息。

### Q4: 向量检索不准怎么办？
**答**：三招递进：① 加 **Rerank**（向量召回粗排+精排，最有效）；② **混合检索**（向量+关键词，各取所长）；③ **查询改写**（口语→规范查询词）。还可加元数据过滤缩小范围。

### Q5: GENERIC 和 AGENTIC 两种 RAG 模式怎么选？
**答**：GENERIC 每次自动查，适合纯问答（每问必查，简单可靠）；AGENTIC 让 LLM 自己决定查不查，适合复杂任务（有时不需要查，省 token 省 latency）。**简单场景用 GENERIC，复杂 agent 用 AGENTIC**。

### Q6: 上下文窗口都百万 token 了，RAG 还有必要吗？
**答**：必要。①**成本**：每次塞全文，token 费用爆炸；②**精度**：噪音多反而干扰 LLM 答准（"大海捞针"问题）；③**时效**：RAG 每次检索最新，长上下文是静态的；④**规模**：企业知识库动辄 GB 级，再大的窗口也塞不下。

### Q7: 自建 RAG vs 托管服务怎么选？
**答**：看运维能力和数据敏感度。**数据敏感/要精细控制/已有基础设施**→自建（PgVector 最省事）；**想快速上线/不想运维**→托管（Dify 开源可自部署，Bailian 国内云托管）。**先托管验证，再视需要迁自建**。

---

## 8. 记忆口诀 & 决策树

### RAG 六步口诀
> **解析 → 切片 → 向量 → 入库 → 问量 → 检索**
> （前 4 步离线灌库，后 2 步在线查）

### 选型决策树

```
要接 RAG？
├─ 文档很少（<50篇）→ 长上下文塞全文 / 放 workspace，不用 RAG
├─ 想最省事、不运维 → 托管服务（Dify自部署 / Bailian云）
└─ 要自建、数据自控
   ├─ 已有 PostgreSQL → PgVector（装扩展即可）
   ├─ 海量数据/高性能 → Milvus
   └─ 先验证流程 → InMemory（跑通后换正式库）
```

### 两模式口诀
> **GENERIC 每问必查（自动），AGENTIC 想查才查（工具）**

---

## 附：本笔记的知识来源

- **agentscope-java 项目实战**：`agentscope-extensions-rag` 模块（自建 RAG 实现：SimpleKnowledge/VDBStoreBase/Reader/TextChunker）
- **Dify 调研**：开源 LLMOps 平台，默认 Weaviate 向量库，含应用编排
- **Bailian/RAGFlow**：托管 RAG 服务代表（rerank/查询改写/混合检索）
- 原理部分参考：[Dify 知识库全链路图解](https://zhuanlan.zhihu.com/p/1941226051314358177)、[Milvus 官方文档](https://milvus.io/docs/zh/quickstart.md)
