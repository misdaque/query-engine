# Query Engine — repository instructions

These instructions apply to the whole repository, including production Java, model prompts, SQL, configuration, tests and documentation. Follow applicable nested `AGENTS.md` files as well; they must not weaken the project-wide requirements below.

## 1. Read before working

- Read [README.md](README.md) for the existing implementation, configuration, setup, API contracts and documented limitations.
- Read [agent-docs/ARCHITECTURE.md](agent-docs/ARCHITECTURE.md) for the system boundaries, request paths, module responsibilities and scalability gaps.
- Read [agent-docs/DECISIONS.md](agent-docs/DECISIONS.md) for architectural constraints and the reasons behind them.
- Inspect the relevant source, configuration and regression tests. For existing features or defects, consult relevant `docs/plans/` and `docs/finding/` files if available; proposed plans are not implemented capabilities.
- Before editing a module, check for additional instructions in its directory and ancestors. If documentation and code disagree, establish actual behavior from the implementation; flag contradictions with the requirements rather than silently changing the requirements.

## 2. Non-negotiable problem constraints

- Convert business users' natural-language questions into correct, validated, read-only PostgreSQL queries.
- Design for **1,000+ business tables across multiple evolving schemas** and a target of **1,000 incoming chatbot requests per second** (not 1,000 SQL queries or model calls per second). These are design targets, not measured production capacity.
- Maintain the Spring Boot/Java 21 modular monolith deployed as multiple stateless application instances, with shared durable state in PostgreSQL and Redis where appropriate. Local bounded caches are optimizations, not authoritative shared state.
- Discover newly added or modified supported business tables dynamically through schema synchronization, without Java changes or application redeployment for each table.
- Preserve provider independence, query correctness, access boundaries and predictable resource use. The current isolated demo shares business access; production user authentication and RBAC are not implemented guarantees.

## 3. Schema-agnostic design — mandatory

**Fix the underlying class of problem, not the individual question or demo schema.** Never implement a production branch, lookup map, system-prompt example/default, validator rule or shortcut keyed to a particular physical business schema, table, column, join, category value, employee/student name or business formula.

- Resolve business identities, data types, keys, aliases, relationships, and available categories from approved metadata, including schema-qualified names and complete composite relationships.
- Store domain-specific meanings, vocabulary, units and calculations in administrator-approved business rules or supported metadata/configuration; do not bake them into general-purpose Java or prompt logic. Such rules do not grant access or override validation.
- Never assume HR, academic, sales, or library exists in a deployment. Treat them as demo fixtures. Do not assume all entities have simple IDs, all columns are present, or all short table names are unique.
- Do not infer business relationships from naming conventions alone. Use approved relationships; clarify ambiguous intent or reject unsupported operations instead of guessing, silently dropping requirements or picking an arbitrary join.
- Exceptions: concrete names are permitted in clearly isolated demo data, demo vocabulary/rules, examples in human documentation, tests, and migrations/queries for the engine-owned knowledge database. Generic SQL syntax and supported PostgreSQL data types may be explicit. Demo metadata must not be required for discovery or correctness on a new business schema.
- Do not use the demo DDL in `db/` as a source of business truth for query-processing fixes. For business behavior, prefer approved metadata contracts and independent synthetic fixtures. Inspect engine-owned DDL when a storage contract is genuinely involved.

## 4. Scalability and cache correctness

- Never send the entire business catalog to the model. Keep retrieval, relationship discovery, rule selection, prompt size, candidate lookup, retries and local cache memory bounded. Preserve required columns, keys, rule dependencies and bridge tables; clarify if required context cannot fit.
- Avoid introducing per-table database/network/model calls, per-request catalog-wide column loads, unbounded history scans or unbounded graph traversals. Existing expensive paths are improvement candidates, not patterns to copy. Investigate query plans and measure before claiming improvements.
- Scope catalog, embeddings and templates by compatible schema/policy/model identities and effective access. Preserve atomic publication, current-permission checks, failure recovery and cache invalidation on changes.
- Similarity identifies a candidate, not proof of equivalence. Preserve approval, active-template, equivalence and typed-binding checks. Verify projections, filters/operators, aggregations, grouping, ordering/limits and changed values for the supported reuse path; if equivalence is uncertain, miss safely.
- Honor the semantic-cache read toggle and feedback-controlled write lifecycle. Cache SQL templates, not stale business results; execute against current data. Do not silently reduce the similarity threshold or skip equivalence to increase hits.

## 5. Safety and reliability

- Intent screening is preliminary; validate every generated, retried, refined and reused query independently of the model. Enforce current catalog permissions and supported SELECT grammar, complete approved joins, typed named parameters, read-only execution, statement timeout and row/complexity limits.
- Do not weaken validation, authorization, retry limits or result semantics to make a demo question pass. Unsupported or ambiguous requests must produce an explicit rejection or clarification. Explain model decisions through a concise user-facing rationale, not hidden chain-of-thought.
- Do not modify live business data, sync the user's catalog, invoke billable/live model calls, expose credentials/sensitive data, or apply destructive migrations without explicit task authorization. Prefer isolated test data and mock providers.
- Preserve current public API/configuration contracts unless the task explicitly requires a documented change. Keep provider-specific behavior behind existing abstractions.

## 6. Implementation and definition of done

1. Identify the failing stage and reproduce the issue with relevant diagnostics/tests before changing behavior. For a proposed design, clearly distinguish assumptions from findings.
2. Choose the smallest reusable change in the appropriate module. For significant work, explain how it affects 1,000+ tables, request cost, model usage, permissions and existing paths.
3. Add focused regression tests. For schema-dependent behavior, use unrelated synthetic schemas with renamed physical identifiers, duplicate short names where relevant, and metadata-driven relationships; a test of a single demo question is insufficient. For scaling changes, exercise representative catalog sizes (100, 1,000, 1,500+) and measure relevant costs.
4. Run relevant focused Maven tests (`./mvnw -Dtest=ClassName test`) and `./mvnw test` when feasible. Use the isolated integration procedure in README only when appropriate; report any unavailable prerequisites or unrun tests honestly.
5. Update README for changed public behavior/configuration, ARCHITECTURE for changed boundaries/flows, and DECISIONS for intentional architectural decisions. Keep plans and benchmark claims clearly labeled with their evidence/status.
6. Report changed files, regression evidence, scalability implications, remaining limitations and any tests not run. Do not claim 1,000 QPS or full production readiness without reproducible load/security evidence.

## Code review rules

Flag production business-schema hardcoding; business-specific prompt patches; bypasses of validation, access checks or equivalence; stale version use; unbounded request-time work; incorrect or dropped query semantics; and unverified scalability claims. Prefer a general metadata-driven fix and a regression demonstrating it with different physical names.
