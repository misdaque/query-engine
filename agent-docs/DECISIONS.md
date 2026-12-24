# Query Engine — architectural decisions

This is a compact decision log, not an implementation progress tracker. `Accepted` describes a governing design choice; it does not establish that every production-hardening item is implemented. Consult [ARCHITECTURE](ARCHITECTURE.md), [README](../README.md), and the source for current capabilities. Record significant deliberate changes here (context, decision, alternatives/reason, consequences and status); supersede old decisions explicitly rather than silently rewriting them.

## ADR-001 — Modular monolith, horizontally scalable instances (Accepted)

**Context:** The assignment requires a multi-instance solution, with 1,000 incoming chatbot requests per second as a design target. **Decision:** Keep the Java/Spring Boot modular monolith, separated by module responsibility; use shared PostgreSQL/Redis state and bounded non-authoritative local caches. Avoid premature microservice decomposition. **Reason:** Simpler deployment, consistent in-process orchestration and lower distributed coordination overhead. **Consequence:** Independently measure DB/model capacity, connection pools and latency; horizontal instance scaling alone cannot prove the throughput target.

## ADR-002 — Schema-agnostic business processing (Accepted; non-negotiable)

**Context:** A production catalog can have 1,000+ tables in changing schemas, not just HR, academic, sales and library. **Decision:** Discover supported objects dynamically and derive physical identities, fields, categories, keys and relationships from approved metadata. Business meanings live in approved rules/config; never introduce special-case business names or formulas in production Java, generic prompts or SQL validation. **Rejected:** Fixed business allowlists, schema-specific generation branches, question-specific patches, and requiring redeployment for a new supported table. **Consequence:** Test general behavior on unrelated/renamed synthetic schemas. Demo fixtures and fixed engine-owned knowledge DDL are legitimate exceptions. Clarify or reject if metadata cannot support a correct interpretation.

## ADR-003 — Separate data and knowledge stores; versioned metadata (Accepted)

**Context:** The engine needs searchable metadata and durable query history without treating the business DB as an application-write store. **Decision:** Use separate PostgreSQL business and knowledge datasources; store the catalog, approved metadata/rules, pgvector embeddings, approvals and audits in knowledge storage. Discover through PostgreSQL metadata and publish compatible snapshots atomically. **Reason:** Keep business execution read-only, isolate application state, enable dynamic discovery and safe reuse. **Consequence:** Scope cached artifacts using schema, policy, embedding identity and effective access; preserve active snapshots on failure. Policy preservation across publications and efficient synchronization require explicit verification/hardening.

## ADR-004 — Selective RAG; bounded context instead of whole-schema prompts (Accepted)

**Context:** 1,000+ tables cannot be included in every prompt economically; vector similarity alone may miss required tables or joins. **Decision:** Retrieve relevant table chunks using vector ranking and verified alias evidence; add approved rule dependencies and necessary relationship paths, then budget context. **Rejected:** Entire schema per request, fixed schema selection, blindly truncating required context. **Consequence:** Preserve qualified identities, complete keys and mandatory paths; ask for clarification if required context cannot fit. Measure retrieval cost/recall and address existing broad scans when optimizing.

## ADR-005 — Provider independence (Accepted)

**Context:** Embedding, SQL generation and optional business explanation have different input/output and latency needs. **Decision:** Use independently configurable model roles, provider interfaces and generation strategies; keep provider-specific formats behind adapters/parsers. **Reason:** Models/providers can change without rewriting business orchestration or trusting their output. **Consequence:** Reindex when embedding identity requires it; preserve response contracts and independent validation. Do not add a schema-specific prompt or choose a model solely to patch one failing question.

## ADR-006 — Approved parameterized SQL reuse, not similarity alone (Accepted)

**Context:** Repeated or similar questions can reduce model calls, but high vector similarity does not establish identical result semantics. **Decision:** Reuse only approved active compatible templates with supported exact/parameter/semantic matching, equivalence and binding checks, followed by fresh SQL validation and execution. Honor read toggles independently of feedback-driven indexing. **Rejected:** Always choosing the top vector match, unsafe literal substitution, caching stale result rows, automatically approving every generated query. **Consequence:** Prefer misses over false hits; inspect diagnostics and approval/version/equivalence causes before tuning thresholds. Current matching covers a restricted set of paraphrases/bindings, not all natural-language equivalence.

## ADR-007 — Independent SQL execution boundary (Accepted)

**Context:** Model responses may be malformed, incorrect, malicious or overly broad. **Decision:** Screen inputs, parse/validate restricted SELECT SQL (including compiled plans), enforce current policy and approved relationships, bind typed named parameters, and execute using read-only transactions with timeouts, row and complexity limits. Apply the same rules to cache hits, retries and follow-ups. **Rejected:** LLM-only safety, validator bypasses, permissive arbitrary SQL, silently dropping requested predicates or changing calculations. **Consequence:** Some queries need bounded corrections, clarification or rejection. Correctness and data protection take precedence over a successful-looking answer.

## ADR-008 — Domain knowledge as approved metadata (Accepted)

**Context:** Businesses use different meanings, labels, categorical values, units and calculations; physical names alone are insufficient. **Decision:** Resolve those facts from approved catalog descriptions, aliases, PostgreSQL category declarations and administrator-reviewed business rules/configuration, not general Java conditionals or fixed business examples in system prompts. **Reason:** Domain knowledge can change independently of the engine and be scoped to relevant metadata. **Consequence:** Missing or ambiguous facts require clarification/unsupported behavior. Business rules never grant access or override validation. Demo vocabulary is optional for non-demo databases.

## ADR-009 — Shared demo scope is not production authorization (Accepted boundary; production RBAC deferred)

**Context:** The initial assignment has internal users with the same access and the local demo has guest/session paths without full authentication. **Decision:** Keep the existing demo scope and explicitly distinguish it from the proposed production SSO/RBAC/access model. Do not silently weaken current database privileges or catalog restrictions. **Consequence:** Do not describe the demo as production-grade multi-tenant RBAC. Consult the separate authorization plan if available; require verified access isolation, pre-model restrictions, revocation and cache-scope evidence before production use.

## ADR-010 — Generalized regression and measured scale (Accepted)

**Context:** A fix can look correct against demo data yet fail on a changed schema or cause cost to grow with catalog size/history. **Decision:** Reproduce the general failure, test equivalent behavior on independent synthetic schemas/renamed fields, and measure work at realistic catalog sizes for performance changes. **Rejected:** One-question patches, relying exclusively on LLM output or declaring the throughput target achieved from unit tests. **Consequence:** Preserve existing regression coverage, report unrun tests and outstanding limitations, and keep capacity claims tied to reproducible benchmarks. No production 1,000-QPS measurement is asserted by this decision log.

## ADR-011 — Selectable request intent screening (Accepted)

**Context** Command words also occur in legitimate reads. A binary response cannot distinguish a greeting from a modification for user feedback.

**Decision** Preserve the local regex default and opt into a three-way decision provider through configuration. Keep the wire format in the model adapter and the threshold and fixed messages in the guard. Every locally eligible request uses fresh inference in remote mode. Never fall back silently on errors. Rejected requests start fresh. All successful paths retain independent SQL validation and read-only execution.

**Consequences** Remote mode discloses question text to the configured service and adds one network dependency before even exact SQL hits. Mock tests establish the contract only. Evaluate classification quality, privacy, quotas and latency before broader rollout. Caching remains a separate proposal.
