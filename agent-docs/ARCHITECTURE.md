# Query Engine architecture

This is an orientation guide for coding agents and maintainers. See [README](../README.md) for running the current implementation and [DECISIONS](DECISIONS.md) for durable constraints. Inspect Java source and effective configuration before relying on details here. This document describes the existing architecture separately from its production targets.

## 1. Problem and deployment model

The engine translates English business questions into safe PostgreSQL SELECT queries. It is designed for changing catalogs of 1,000+ tables spanning multiple schemas, with a target of 1,000 incoming chatbot requests per second. Neither size target nor throughput implies arbitrary SQL support; throughput is not yet proven by a production load test.

One Java 21/Spring Boot modular-monolith application is intended to run as multiple stateless instances. The current local demonstration exposes chat/Swagger/UI, supports guests and session users, and uses shared readable business access. A production SSO/RBAC boundary is future work.

| Component | Responsibility |
| --- | --- |
| Business PostgreSQL | Actual business data; discoverable metadata and approved read-only execution; separate datasource from knowledge storage. |
| Knowledge PostgreSQL + pgvector | Versioned metadata catalog, aliases, links, embedding index, approved business rules, query/template history, feedback and audit. Engine-owned tables may have fixed names. |
| Redis | Shared session/display history. Guests bypass session history but still have auditable executions. |
| Caffeine / bounded local state | Question embedding reuse and instance-local catalog directory optimizations; not an authoritative permission or cross-instance history store. |
| Model providers | Independently configurable embedding, generation and optional explanation roles; Ollama and OpenAI-compatible adapters. |

## 2. Request path

Entry points are in `ChatController`, orchestrated by `ChatOrchestrator`. Check README for exact routes and request JSON; do not infer API names from older designs.

```mermaid
flowchart TD
  Q[Guest or session question] --> I[Prepare question, audit, intent screening]
  I --> S[Resolve current catalog scope]
  S --> E{Eligible exact or parameter reuse?}
  E -->|Hit| V[Fresh SQL and binding validation]
  E -->|Miss or disabled| R[Question embedding and scoped RAG retrieval]
  R --> M{Eligible semantic reuse?}
  M -->|Hit| V
  M -->|Miss, disabled or ambiguous| G[Prompt and LLM generation]
  G --> V
  V --> X[Read-only PostgreSQL execution]
  X --> P[Explanation, diagnostics, audit and response]
  V -. eligible bounded correction for generated SQL .-> G
```

Standalone requests may use approved exact, parameter and semantic templates. Follow-ups resolve a selected parent and use the generation path, rather than directly reusing a standalone template. The read toggle disables direct reuse and saved examples, not schema retrieval or feedback indexing. Exact hits can avoid question embeddings and SQL generation; semantic hits still need retrieval/embedding unless supplied by the cache. Every successful path executes SQL with current business data and fresh validation; optional explanation generation can still involve a model call.

The audit starts after resolving the version and preparing the question. Both guards first apply local protected-information and raw SQL patterns. The default RegexIntentGuard then checks command words. DecisionIntentGuard sends only the prepared text (including any selected parent question and correction) to an IntentClassifier via OpenRouter Decisions. Every locally eligible request invokes it once before SQL reuse. Reported usage belongs to INTENT. Only a sufficiently probable READ proceeds. Rejections clear the UI refinement target and provider failures stop with 503. The optional external call adds latency and a quota dependency independent of catalog size. [Intent caching](../docs/plans/intent-cache/README.md) is proposed only.

Semantic lookup depends on compatible version/identity, approval and active status, similarity and supported equivalence/binding checks. The current matcher is intentionally conservative, not general semantic proof. Cache misses are normal. Eligible candidates may also provide validated SQL examples when reuse is not possible. Five-star feedback drives indexing; successful generation alone does not approve a template.

## 3. Schema lifecycle and retrieval

1. `SchemaIngestionService` discovers supported business tables, fields, types, keys, relationships and labels through PostgreSQL metadata, within the configured discovery role's visibility. It does not infer business semantics by sampling rows.
2. `SchemaSynchronizationService` builds table-level chunks and fingerprints, reuses compatible unchanged embeddings, embeds changed inputs, and publishes metadata/vectors to the knowledge database atomically. A failed build must not replace the active publication. Embedding identity changes can require a sync/migration; SQL-generation model changes alone do not.
3. `SchemaCatalogRepository` resolves versioned catalog identities and access scope. Instance-local table directories are version-scoped. Full column definitions are loaded for selected tables rather than included wholesale in each prompt.
4. `QueryContextRetriever` combines pgvector ranking with verified alias matches, approved rule dependencies, and `RelationshipPaths`. Relevant bridge tables preserve complete approved links. `BusinessRules` selects applicable approved definitions and `PromptBudget` bounds the context without dropping essential inputs.
5. Before executing any candidate, recheck current scope, schema/policy compatibility, approved links, typed bindings and access constraints. Demo labels, synonyms and rules may enrich the catalog but cannot be dependencies for discovering new business schemas.

A table added to a supported schema should become queryable after the appropriate catalog synchronization and access approval, without registering its name in Java or redeploying the application. Physical names, columns, composite key components, categories and business facts are data, not production control-flow conditions.

## 4. Code map

All packages below live under `src/main/java/com/nl2query/query_engine/`.

| Module | Key types and ownership |
| --- | --- |
| `chat` | `ChatController`, `ChatOrchestrator`, `RedisSessionStore`: request/session/refinement orchestration, cache vs generation path, retry diagnostics. |
| `security` | `IntentGuard`: preliminary screening of unsafe/raw-SQL/protected-information requests. Not full authentication or RBAC. |
| `schema` | `SchemaIngestionService`, `SchemaSynchronizationService`, `SchemaCatalogRepository`, `SchemaLink`, `CategoryCatalog`: discovery, chunks, publication, scope, metadata and categories. |
| `retrieval` | `QueryContextRetriever`, `RelationshipPaths`, `BusinessRules`: relevant context, candidate examples, approved rules and relationships. |
| `generation` | `SqlGenerator`, `LlmSqlGenerator`, `SqlPromptBuilder`, `PromptBudget`, `SqlGenerationStrategy`, structured/raw strategies and parsers: provider-independent prompt/response contracts, candidate generation. |
| `model` | `EmbeddingService`, provider interfaces, registry/factories and Ollama/OpenAI-compatible clients: model protocols, embedding caching and metered calls. |
| `execution` | `SqlValidator`, `ParameterizedQuery`, `QueryExecutor`, `SemanticQueryMatcher`, analytical helpers and explanation service: restricted grammar, bindings, equivalence, execution, guardrails and explanation. |
| `cache` | `SqlTemplateCache`: exact/parameter/semantic candidate lookup, approval and compatible template restoration. |
| `feedback`, `audit` | `FeedbackService`, `QueryAuditService`: ratings, approval/indexing lifecycle, query history and failures. |
| `usage`, `confidence` | Token usage collection and generation confidence reporting. |
| `config`, `common` | Datasources, typed configuration, shared API error and diagnostic contracts. |

## 5. Generation and trust boundaries

- All profiles (`STRUCTURED_JSON`, `GENERIC_SQL`, `SQLCODER`) share the final SQL validation and execution boundary. Raw profile literals are parsed and converted into supported typed named bindings. Structured analytical plans are compiled and validated; they do not bypass safety checks.
- JSqlParser validates restricted PostgreSQL SELECT grammar, approved tables/columns/relationships, supported expressions and bindings; `QueryExecutor` enforces read-only execution, statement timeout and row limits. Catalog restrictions and database privileges are independent of model guidance.
- Default limits described in README include retrieval top-k 10, dynamic context 10,000 characters, up to three corrections after the first attempt, execution row cap 1,000 and statement timeout 3,000 ms. These are configurable bounds, not unconditional guarantees; verify `application.yml` and `QueryEngineProperties` for effective values.
- Business rules can explain approved domain meanings, not authorize forbidden data or arbitrary SQL. The model's output and rationale are untrusted; returned explanations must remain consistent with the validated executed query.
- Current supported grammar and discovery have explicit restrictions (e.g. views, quoted mixed-case business identifiers, general self-joins/recursive queries, and arbitrary expressions are not universally supported). Generalize capabilities safely; never silently pretend unsupported requests succeeded.

## 6. Scalability status and open work

Current code uses bounded output/context budgets, metadata-driven selection, version-scoped storage, embedding reuse, and focused 1,500-table regression fixtures. These reduce work and demonstrate certain functional scenarios; they do not prove concurrent 1,000-QPS capacity.

The dynamic scalability plan in `docs/plans/dynamic-schema-scalability/README.md`, if present, describes proposed work. Existing ranking/alias queries can examine large eligible catalogs, relationship lookup can fall back to a broad graph read, and historical lookup can scan many approvals. Publication still has batching/policy-continuity improvement opportunities. Production identity/authentication and robust policy propagation remain open. Do not describe these as complete until verified.

For changes on a hot path, measure catalog rows/edges examined, database calls, query plans, prompt size, provider calls, latency percentiles, throughput, memory, pool wait and error rates. Use representative sizes (100, 1,000, 1,500+ tables), sparse/dense relationships, duplicate short names, wide tables, warm/cold caches and concurrent schema/policy changes. Distinguish model latency from application time; use current load-test evidence for instance and provider capacity assumptions. Use isolated fixtures, mock providers and relevant `./mvnw` tests by default.
