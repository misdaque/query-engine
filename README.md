# Query Engine

A local Spring Boot application that translates English questions into read-only PostgreSQL queries and displays the results. It uses Ollama for embeddings and SQL generation, PostgreSQL with pgvector for retrieval, and Redis for chat sessions. The local profile binds to 127.0.0.1. User IDs group demo sessions without authentication.

**Demo access is shared.** Guests and session users can query the same readable business data, including salaries. Use an isolated synthetic database. The [production authorization plan](docs/plans/authorization/README.md) describes the future SSO, pre-model authorization, PostgreSQL roles and rollout tests. These controls are deferred.


## Run from a fresh clone

Run the commands from the repository root in Bash or Zsh. Install JDK 21 or later, PostgreSQL 15 or later with the PostgreSQL command-line tools, Redis, and Ollama. The Maven wrapper downloads Maven and dependencies on the first build.

### 1. Start PostgreSQL and Redis

Use an existing local PostgreSQL server with **pgvector** (with HNSW support) and **pg_trgm** available, plus Redis on port 6379. Alternatively, if ports 5432 and 6379 are free, start both services with Docker. The following commands use a persistent PostgreSQL volume and publish ports only on loopback.

```sh
export NL2SQL_DB_PASSWORD="$(openssl rand -hex 24)"
export PGPASSWORD="$NL2SQL_DB_PASSWORD"
docker run -d --name qe-postgres -p 127.0.0.1:5432:5432 \
  -e POSTGRES_PASSWORD="$NL2SQL_DB_PASSWORD" \
  -v qe-postgres-data:/var/lib/postgresql/data pgvector/pgvector:pg16
docker run -d --name qe-redis -p 127.0.0.1:6379:6379 redis:7-alpine
```

Keep the generated password in a password manager. Use the same shell for setup and startup. On later runs use `docker start qe-postgres qe-redis` and restore the original password in both variables. Changing the environment variable alone leaves the initialized database password intact.

For an existing password-protected server, set `NL2SQL_DB_PASSWORD` and `PGPASSWORD` to its password. The default local account is `postgres`. Set `NL2SQL_DB_USER` to use another account with permission to create databases and install both extensions.

### 2. Initialize the databases

Once PostgreSQL accepts connections, run this command with `psql` installed on the host.

```sh
psql -X -h localhost -p 5432 -U "${NL2SQL_DB_USER:-postgres}" -d postgres -f db/setup.sql
```

If using the Docker setup without a local PostgreSQL client, use these commands instead.

```sh
docker cp db qe-postgres:/tmp/
docker exec qe-postgres psql -X -U postgres -d postgres -f /tmp/db/setup.sql
```

| Database | Contents |
| --- | --- |
| `nl2ql` | [14 knowledge tables](db/knowledge.sql), active schema and policy versions, two 1,536-dimensional vector columns, indexes and constraints |
| `nl2sql_business` | 18 tables across [academic and HR](db/business.sql), including [teaching and enrollments](db/teaching-schema.sql), [sales](db/sales.sql) and [library](db/library.sql) with synthetic sample rows |

[setup.sql](db/setup.sql) uses psql commands. Run it outside a transaction. Each database initializes in its own transaction. Reruns check for required tables and preserve existing data and history. An existing demo without the rule catalog receives the catalog and demo definitions once. Other legacy schema changes still require their own migrations. For a conflicting or incomplete installation, choose fresh database names with `-v knowledge_db=qe_knowledge -v business_db=qe_business` before `-f` and set both JDBC URLs below to match.

### Academic courses, teachers and enrollments

Fresh installations load [teaching-data.sql](db/teaching-data.sql) automatically. The standard dataset includes 55 departments, 205 students, 507 marks, 110 teacher profiles, 110 courses, 110 offerings, 410 enrollments and 56 employees. The optional [HR history](db/hr.sql) adds four tables that discovery includes automatically on the next manual sync.

**For older installations only**, run the following from the repository root. The first command tops up the base student and employee samples. The second command upgrades the old teacher table in a transaction. **It deletes the UUID-only teacher rows** before creating teacher profiles. It refuses to clear a referenced or unexpected legacy table and skips the upgrade once the profiles and course tables exist.

```sh
psql -X -h localhost -U "${NL2SQL_DB_USER:-postgres}" -d nl2sql_business --single-transaction -f db/expand-sample-data.sql
psql -X -h localhost -U "${NL2SQL_DB_USER:-postgres}" -d nl2sql_business -f db/upgrade-academic.sql
```

The scripts issue SQL only. Rebuild the application after upgrading. When ready, run the manual schema sync in step 4 to index the new tables and relationships.

Each teacher belongs to a department. A course offering identifies the teacher, course, year, semester and room. Enrollments link students to specific offerings. Use `enrollment_id` to connect a mark to the correct teacher and course. The 307 original marks have no known offering and retain a null `enrollment_id`. Joining marks by student alone can repeat a score across courses.

Try these questions after the manual sync.

| Question | Expected result on the standard sample |
| --- | --- |
| Which teachers teach Computer Science courses in 2026? | Aditi Bhat and Kunal Bhat |
| How many students are enrolled in Machine Learning in 2026? | 20 |
| Show student names and marks for Natural Language Processing in 2026. | 20 scores |
| How many students are in the Cybersecurity department? | 20 |

### Add sales and library to an existing demo

Fresh installs include these schemas automatically. For an existing HR and academic database, run the following command from the repository root.

```sh
psql -X -h localhost -U "${NL2SQL_DB_USER:-postgres}" -d nl2sql_business --single-transaction -f db/add-domains.sql
```

The script creates missing schemas, skips existing schemas and checks the ten table names. Rebuild and restart the application, then run schema sync as shown below. The new schema version requires fresh approvals for SQL template reuse.

| Domain | Relationships | Example question |
| --- | --- | --- |
| Sales | Customers place orders. Order items reference orders and products. Products belong to categories. | Count orders by status |
| Library | Loans reference members, branches and books. Books reference authors. | Count books by genre |

Sales prices are in INR. Each order has three line items, so count orders directly when measuring order volume. The two schemas have independent foreign keys.

### 3. Prepare Ollama and start the application

Start the Ollama desktop app or run `ollama serve` in another terminal. Then run the following commands.

```sh
ollama pull qwen3-embedding:4b
ollama pull qwen2.5-coder:7b
./mvnw clean verify
java -jar target/query-engine-0.0.1-SNAPSHOT.jar --spring.profiles.active=local
```

### 4. Index the schema and run a first query

From a second terminal, run the following requests after Spring Boot starts.

```sh
curl -fsS http://localhost:8080/api/v1/diagnostics
curl -fsS -X POST http://localhost:8080/api/v1/admin/schema/sync
curl -fsS -H 'Content-Type: application/json' \
  -d '{"question":"Show employees earning more than 1 lakh"}' \
  http://localhost:8080/api/v1/chat/query/guest
```

On a fresh installation the sample query should return **39 employees**. Repeat schema sync after changing table definitions, relationships, comments, vocabulary or the embedding model. Inserting business rows alone needs no sync.

### Dynamic business catalog

Each application instance keeps one in-memory directory of table names and catalog IDs, keyed by schema version, policy version and embedding identity. After adding, removing or renaming tables, run the existing schema sync. The next request for the published version loads a new directory. An empty bootstrap directory is never cached.

Retrieval keeps verified table mentions even when they fall outside the nearest vector matches. It checks nearby approved relationships in batches. If a named table or an approved rule dependency needs a longer path, one additional query reads the current readable relationship endpoints. A breadth-first search connects the highest-ranked starting table to the other targets. Vector rank and then table name break ties. Only selected tables supply full column metadata. Execution rechecks the current version, permissions, links and live category declarations. Stored queries use their parsed table references to narrow the lookup and still undergo normal SQL validation.

The retrieval `top-k` setting limits vector candidates. The optional `nl2sql.retrieval.max-optional-tables` setting defaults to `top-k` and limits extra neighboring tables independently. Zero keeps only anchors, required rule inputs and connecting paths. A single anchor without external dependencies then skips neighbor discovery. Required bridge tables do not consume those slots. The prompt keeps the original context when it fits. If it exceeds `max-context-chars`, the engine first omits saved examples, then removes optional leaf tables, then narrows wide tables to keys, relationship endpoints, explicitly mentioned fields and declared rule inputs. It requests clarification if the reduced prompt still exceeds the budget. These reductions affect the model input only.

On manual sync, the engine reads PostgreSQL metadata in bulk from the configured business datasource. It reads no business rows during discovery. New tables need no Java registration. PostgreSQL schema usage and column SELECT privileges of the configured login determine what the demo can discover. Every caller shares that scope. The knowledge and business databases must remain separate.

| Sample installation | Tables and table chunks | Columns | Single-column foreign keys |
| --- | ---: | ---: | ---: |
| Standard setup | 18 | 77 | 17 |
| Standard setup plus HR history | 22 | 97 | 21 |

Counts depend on your database. Discovery includes ordinary and partitioned business tables, including those in public. It skips PostgreSQL system namespaces, temporary and extension-owned tables, and identifiers outside the supported lowercase identifier grammar. Views, quoted mixed-case names and self-joins are outside the current SQL grammar. Tables without a primary key remain queryable. After catalog synchronization, each validated foreign key is available as one relationship when all its columns are readable. For composite keys, use every approved equality in the same ON clause joined by AND. Pair order and operand direction may vary. Partial keys, mixed relationships and additional filters in ON are rejected.

[Demo vocabulary](src/main/resources/demo-vocabulary.properties) supplies optional labels, synonyms and descriptions. An unlisted table defaults to its physical name with underscores converted to spaces and its schema as the domain. PostgreSQL comments enrich the text sent to the configured provider. Keep sensitive data out of comments. Set `--nl2sql.vocabulary=` to use database metadata alone or set `--nl2sql.vocabulary=file:/path/to/vocabulary.properties` to supply your own labels. Business definitions live in the knowledge database.

Restart after installing this code, then run `POST /api/v1/admin/schema/sync` once to refresh any old chunks containing a built-in formula. The old catalog stays active until a new version is published. A changed chunk format may require a one-time refresh. Subsequent syncs reuse matching chunk hashes and submit changed chunks in batches of up to 32. New versions prevent old templates from being reused automatically. Current catalog flags still filter non-queryable and sensitive fields on reads. Manual flags are version-specific and are insufficient for production access control.

Open the [chat UI](http://localhost:8080/index.html), [Swagger UI](http://localhost:8080/swagger-ui.html) or [OpenAPI specification](http://localhost:8080/v3/api-docs). API paths below use the `/api/v1` prefix.

### Business rules for each question

**Upgrading an existing demo** — Rerun step 2 before starting the updated application. To upgrade only the knowledge database, install the following files once. Omit the second file for a custom deployment. Fresh demo setups already include both. Restart and sync once after the vocabulary changes in this release.

```sh
psql -X -h localhost -U "${NL2SQL_DB_USER:-postgres}" -d nl2ql -v ON_ERROR_STOP=1 \
  --single-transaction -f db/business-rules.sql -f db/demo-rules.sql
```

The [rule catalog](db/business-rules.sql) holds short, administrator-reviewed definitions. The [demo data](db/demo-rules.sql) covers HR, academic, sales and library. The system prompt keeps the shared SQL grammar, safety checks and response format. All three generation profiles receive matching definitions as `businessRules` in their input. A rule cannot add tables, permit a calculation or override validation. Keep secrets out of definitions. Use database permissions and validation for mandatory controls.

1. The existing verified aliases and vector search select the question's tables. With no alias match, the nearest retrieved table is the starting point. A rule needs at least one of these tables in `applies_to`. Tables added just to follow foreign keys cannot trigger their own defaults.
2. The indexed lookup filters approved rules to those whose `required_columns` are all present in the permitted context, including related tables. List every referenced column as `schema.table.column`. Rules with an empty `phrases` array are table defaults. Otherwise at least one phrase must match as whole words, ignoring case. Use space-separated words and list synonyms explicitly. A standalone `%` matches `80%`. This step uses no extra model calls.
3. Higher `priority` wins. Ties favor phrase matches, then sort by `rule_key`. The first `nl2sql.retrieval.max-rules` matches (default 6, each definition up to 512 characters) share the existing `max-context-chars` budget with the question, schema and examples. Lower-ranked matches beyond the cap are omitted. Duplicate definitions appear once. No matches means no rules field. Check `diagnostics.selectedRuleKeys` on a generated answer. Retries reuse the same selection.

For example, after syncing a new `billing.invoices` table, a knowledge database administrator can register a definition and approve it after review.

```sql
INSERT INTO business_rule (rule_key, applies_to, required_columns, phrases, definition, priority)
VALUES ('billing.settled', ARRAY['billing.invoices'], ARRAY['billing.invoices.status'],
        ARRAY['settled', 'paid in full'], 'Settled invoices have status PAID.', 50);

UPDATE business_rule SET is_approved = true WHERE rule_key = 'billing.settled';
```

Approved changes take effect on commit without a restart, schema sync or embedding refresh. Set `is_approved = false` to withdraw a rule. Changes involving approved rules advance the **global policy version**, so previously approved SQL templates and examples in every domain need fresh approval. Draft-only edits leave the version unchanged. Review rules after renaming fields. Missing required columns automatically exclude the rule.

For numeric units, specify one table, one required column, single-word unit names in `phrases` and a positive `multiplier`. The engine adds the factor to the definition and uses it when rebinding a simple numeric comparison on that column. Unknown or conflicting factors prevent that conversion during reuse.

### Local configuration

See [application.yml](src/main/resources/application.yml) for the defaults.

| Environment variable | Default or purpose |
| --- | --- |
| NL2SQL_KNOWLEDGE_URL | jdbc:postgresql://localhost:5432/nl2ql |
| NL2SQL_BUSINESS_URL | jdbc:postgresql://localhost:5432/nl2sql_business |
| NL2SQL_DB_USER, NL2SQL_DB_PASSWORD | Knowledge database login, default user postgres |
| NL2SQL_BUSINESS_USER, NL2SQL_BUSINESS_PASSWORD | Fall back to the knowledge login. Prefer a dedicated reader. |
| NL2SQL_REDIS_HOST, NL2SQL_REDIS_PORT | localhost, 6379 |
| NL2SQL_EMBEDDING_MODEL | qwen3-embedding:4b |
| NL2SQL_GENERATION_MODEL | qwen2.5-coder:7b |
| NL2SQL_EMBEDDING_URL, NL2SQL_GENERATION_URL | Each defaults to http://localhost:11434/v1 |
| NL2SQL_EMBEDDING_KEY, NL2SQL_GENERATION_KEY | Each defaults to the local placeholder `ollama` |
| NL2SQL_GENERATION_PROFILE | STRUCTURED_JSON |
| NL2SQL_EXPLANATION_MODE | INLINE |
| NL2SQL_LLM_TEMPERATURE | SQL generation only. Defaults to `0.0` for local Ollama. Accepts `0` through `2`. |

For a model that does not support custom temperature, set `NL2SQL_LLM_TEMPERATURE` to an empty string or remove `nl2sql.generation.temperature` from the active configuration. The client then omits the field. Restart after changes. Embeddings are unaffected.

The provider receives approved schema metadata, questions, parameterized example SQL and explicit refinement context. The server returns business rows directly to the caller. History and Redis contain no result rows. Schema sync and generation use real provider requests and may incur charges.

### Intent screening

The default `nl2sql.intent.provider=REGEX` keeps the original local keyword checks and needs no credentials. It can miss paraphrases and greetings. To try the three-way classifier, supply `OPENROUTER_API_KEY` through your environment or secret manager and start with:

```sh
./mvnw spring-boot:run -Dspring-boot.run.arguments=--nl2sql.intent.provider=OPENROUTER
```

The remote mode requires a key at startup. The defaults under `nl2sql.intent` are `model=perplexity/pplx-decider-v1.3:free`, `url=https://openrouter.ai/api/v1` (base URL), `timeout=1500ms` and `min-read-probability=0.95` (above 0.5 through 1). The threshold is provisional. Evaluate with representative labeled questions before deployment.

Both modes keep the local raw SQL and protected-information patterns. They are preliminary checks and can miss sensitive text. **Remote mode sends the question, including the previous question for a refinement, to OpenRouter and its serving provider.** Use only approved inputs. The engine attaches no catalog, executed SQL or results. Each locally eligible guest, session or refinement request makes one [Decisions API](https://openrouter.ai/docs/guides/features/decisions) call, even on an exact SQL hit. Repeated questions are classified again. The SQL cache switch has no effect on intent. See the [future cache plan](docs/plans/intent-cache/README.md).

| Decision | User experience |
|---|---|
| READ at or above the threshold | Continue to normal query processing and show the result or downstream error. |
| MODIFY, including mixed read and write | Explain that the application only reads data. |
| OTHER, including greetings | Suggest a count, list or comparison. |
| READ below threshold | Explain that read-only intent could not be confirmed. |

Intent rejections return HTTP 422 `REJECTED` at stage `INTENT` with zero SQL generation attempts. Chat starts a fresh question, including when editing a rejected refinement. Prior successful results stay available. Downstream clarification works as before. Provider errors, refusals, missing or invalid choice distributions and timeouts stop processing with HTTP 503. There is no automatic retry or paid fallback. Check [free-tier limits](https://openrouter.ai/docs/api/reference/limits) before testing. Set the provider back to `REGEX` to disable remote screening.

### Independent model settings

Configure `nl2sql.embedding`, `nl2sql.generation` and, for a separate explanation model, `nl2sql.explanation.generator` independently. Each has a provider, URL, key, model and timeout. Use `OPENAI_COMPATIBLE` with an API base such as `http://localhost:11434/v1` or `OLLAMA` with the server root `http://localhost:11434`. Native Ollama accepts an empty key. Supply credentials through the environment. The old `nl2sql.provider.*` settings remain fallbacks for embedding and generation. Replace shared settings with per-role settings before splitting hosts.

Select a generation profile by its input and output contract. Model names are passed through unchanged.

| Profile | Model input | Accepted response |
| --- | --- | --- |
| `STRUCTURED_JSON` | Chat messages with approved schema metadata | Status, named SQL, typed parameters, clarification and optional rationale |
| `GENERIC_SQL` | Chat messages with restricted PostgreSQL DDL | One literal SELECT |
| `SQLCODER` | Text completion with question, restricted DDL and SQL prefix | One literal SELECT |

Both SQL-only profiles accept plain SQL or one complete SQL code block and parse it with JSqlParser. After a format failure the SQLCoder profile can prefill `SELECT` and validate the complete response including that prefix. Java converts recognized comparisons, aggregate cutoffs and limits to typed bindings using the approved schema. The standard validator checks the resulting template again before execution. Unsupported expressions, extra statements and prose are rejected. The raw profiles recognize `CLARIFICATION_REQUIRED` and `REJECTED` with an optional rejection code and ask about a missing metric for simple top/bottom requests. Clarification quality depends on the model and profile.

For example, run a temporary SQLCoder configuration with an already installed model and the existing embedding index. These overrides last for one process.

```sh
java -jar target/query-engine-0.0.1-SNAPSHOT.jar \
  --nl2sql.generation.provider=OLLAMA \
  --nl2sql.generation.url=http://localhost:11434 \
  --nl2sql.generation.model=sqlcoder:7b \
  --nl2sql.generation.profile=SQLCODER \
  --nl2sql.explanation.mode=SEPARATE_MODEL \
  --nl2sql.semantic-cache.enabled=false
```

Changing only the SQL or explanation model needs no schema sync. Check `GET /api/v1/diagnostics` for the effective settings. Test answers against reference data before adopting a different model.

**Embedding changes.** Keep `dimensions` equal to both database vector column widths. Set `send-dimensions: false` for a fixed-width API that rejects that request field. Returned vectors must still match the configured width. Changing the width requires a database and index migration. Set `question-prefix` and `document-prefix` for models that use different retrieval instructions. Increment `version` when the weights or preprocessing behind an existing name change.

Restart and run `POST /api/v1/admin/schema/sync` after changing the embedding model, endpoint, protocol, revision, dimensions or input prefixes. The service stores a separate set of vectors for each identity under the same unchanged schema. It reuses compatible vectors on rollback. Existing approved question vectors stay scoped to their original identity. The new semantic cache starts empty and fills through five-star feedback. Schema sync does not send historical questions to a new provider. Recheck similarity thresholds when changing models.

For a new protocol, add an adapter in `model` and register it in `ModelConfiguration`. For a new response format, pair its prompt and parser in a `SqlGenerationStrategy` registered in `GenerationConfiguration`. Compatible model swaps only require configuration.

## Chat UI

Open [Query Engine](http://localhost:8080/index.html) with the local Spring Boot profile running. The page uses the existing REST API and requires no frontend build. Select a suggestion to edit it, then press Enter to send. Shift+Enter inserts a line break.

The default demo user starts a Redis session on the first question. After a successful query, **Follow-up** is selected by default. Choose **New question** to keep the chat visible and ask without including earlier messages in the model's context. Switching modes preserves your draft. Select **Follow up** on any earlier result to refine it.

When the model requests clarification, **Clarify** combines your answer with the unresolved question. You can still choose **New question** to change topics. Guest mode under **Demo user** skips sessions and follow-ups.

**View SQL** shows the query, parameters and query ID. Recent chats and rows are kept in page memory and disappear on reload. The existing PostgreSQL audit records and Redis session retention still apply.

### Business explanations

**Why this approach** explains how the model interpreted the request and why the main choice fits it. By default, `qwen2.5-coder:7b` supplies this summary alongside the query in the same response. For example, when listing students with a qualifying score, checking for any match prevents several scores from producing several entries for the same student. **How the result was calculated** shows the actual filters, calculations, grouping, ordering and limits. A separate note flags results shortened by the server's row cap.

Successful guest, session and refinement responses include an `explanation` object. A typical response includes the following fields.

```json
{
  "explanation": {
    "rationale": "I applied the salary cutoff to each employee because you asked who qualifies based on their own pay.",
    "steps": [
      "Start with Employee records.",
      "Include records where salary is greater than 100,000.",
      "Show employee ID, employee name."
    ],
    "limitations": []
  }
}
```

The default structured SQL generation call also requests a `rationale` with an `approach` code and short `why` text. The engine checks the code against the final validated JSqlParser statement and screens the wording for conflicting claims. These checks cannot prove every sentence or establish that the query matches the user's intent. Review the calculation details to confirm the interpretation. They come from the executed statement, catalog labels and current bindings. Result rows stay out of the model prompt.

In `INLINE` mode, cache hits, raw SQL responses and missing or unsupported rationales show the calculation details directly. `DETERMINISTIC` always uses the SQL-derived details. `SEPARATE_MODEL` requests a short justification after successful execution, including cache hits. This sends the question and executed SQL template to the explanation endpoint. It omits result rows and the binding map. An explanation outage falls back to the verified steps without rerunning the query. The final explanation is saved in the execution's `query_history.query_signature` JSON alongside the existing signature and parameter types. GET `/api/v1/queries/{queryId}?userId=...` returns the saved explanation. No schema migration is needed. Older entries and executions where rendering failed can have a null explanation.

### Reuse saved queries

The **Reuse saved queries** switch starts on and remembers your choice in this browser.

- **On** allows direct reuse of a five-star standalone query approved by any user. The engine checks the schema, policy, embedding version and active template, then validates the SQL and typed bindings again. The shared `guest` ID represents all anonymous requests.
- **Exact matches** use the approved SQL and bindings without an embedding call. Setting `--nl2sql.semantic-cache.exact-enabled=false` skips this shortcut. Similar questions can still qualify for semantic reuse.
- **Parameter changes** with otherwise identical wording can reuse approved SQL directly. Explicit numbers, ISO dates and quoted text must map unambiguously to the saved typed bindings. The engine binds the incoming values and executes the SQL again. This covers aggregate thresholds such as `HAVING MIN(marks_obtained) > :threshold`. Direct parameter hits report `PARAMETER_MATCH` without a vector similarity score.
- **Similar questions** use one ranked lookup. The defaults below retrieve up to three candidates at cosine similarity 0.80 or higher. Ties use the embedding ID. If generation is needed, the model receives distinct, validated SQL examples without saved values or questions.
- **Semantic reuse** requires at least 0.90 similarity and a supported wording match. The engine checks parameter-free paraphrases such as “Count employees” and “How many employees?” It also handles a single numeric WHERE comparison when the wording, operator and original binding agree. It binds the new amount from the incoming question. The engine skips candidates with a different comparison. If no candidate qualifies or eligible templates disagree, it generates fresh SQL.
- **Off** skips both direct reuse and saved examples. Schema retrieval and SQL generation still run. Follow-ups keep their selected parent query.
- **Writes** still require five-star feedback. Approved refinements can supply examples. Old approvals need a fresh standalone approval for direct reuse after this upgrade.

```yaml
nl2sql:
  semantic-cache:
    enabled: true
    exact-enabled: true
    top-k: 3
    min-similarity: 0.90
    example-retrieval-threshold: 0.80
```

Both thresholds are inclusive. Set a positive `top-k` and keep `0 <= example-retrieval-threshold <= min-similarity <= 1`. The separate `nl2sql.retrieval.top-k` controls schema retrieval as described above. Vector-based semantic hits report `source=SEMANTIC_CACHE`, the selected `templateId` and `similarityScore`. The engine runs the SQL against current data.

In Swagger, add `"readSemanticCache": false` to the JSON body of a guest question, session question or refinement. For example, send this to `POST /api/v1/chat/query/guest`.

```json
{
  "question": "Show employees earning more than 1 lakh",
  "readSemanticCache": false
}
```

Omitting the field allows reads by default. The server setting `--nl2sql.semantic-cache.enabled=false` overrides all clients and disables the switch. Feedback indexing stays available.

To diagnose a miss, filter the application log for `Cache step` and the answer's query ID. The numbered INFO
entries cover read eligibility, exact lookup, question embedding reuse, candidate retrieval, semantic
eligibility and the final decision. `sharedEligibleApprovals=0` means no approval matched all lookup
conditions across users. A candidate can still be retrieved as an example. To diagnose indexing,
look for `Cache write step` under the ID of the rated execution and check for `INDEXED` and `ACTIVE`.
To test an identical replay, rate a successful standalone query five stars and submit it under any
user ID with **New question** selected. With exact lookup enabled, the expected source is `EXACT_CACHE`.

## Token usage per question

Expand the token count beside the answer in chat to see the model, input, output and total for each call.
Guest queries, session queries and refinements return `diagnostics.tokenUsage`. The same snapshot is available
on audited failures and through `GET /api/v1/queries/{queryId}?userId=...`. Older history can lack this field.
Usage is stored in the existing `query_signature` JSON. No migration or extra inference call is required.

| Query path | `embeddingCache` | Calls counted |
|---|---|---|
| Exact SQL hit | `SKIPPED` | No embedding or SQL generation |
| Semantic SQL hit with a new vector | `MISS` | Question embedding |
| Semantic SQL hit with a reused vector | `HIT` | No embedding or SQL generation |
| SQL generation, including bypassed reads | `MISS` or `HIT` | Embedding on a vector miss and every SQL attempt |

Remote screening adds an `INTENT` call before the paths above, including on rejected requests that reached the classifier.
The vector cache works independently of SQL cache reads. `SEPARATE_MODEL` adds an explanation call after
successful execution on any path. An inline explanation is part of the generation output. Schema sync
and feedback indexing run outside the question's usage record.

Use `totalInputTokens`, `totalOutputTokens` and `totalTokens` for the request totals. The `intent`, `embedding`,
`generation` and `explanation` objects give stage totals and invocation counts in `attempts`. The ordered
`calls` list includes the operation, configured provider and model, and usage for each invocation.
Rejected, malformed or truncated outputs count when the provider returned usage.

| `measurement` | Meaning |
|---|---|
| `NO_CALLS` | No model was invoked. All totals are zero. |
| `PROVIDER_REPORTED` | All call totals are known. A provider may omit the input/output split. |
| `PARTIAL` | Some counts are available. The overall total is unknown. |
| `UNAVAILABLE` | Calls were made without usable counts. |

Unknown totals are null. Each model uses its own tokenizer, so the sum describes reported usage across
models. Pricing, provider-side prompt caching and hardware work require separate accounting.

### Adding a model provider

For a new wire protocol, register a Spring bean implementing `ModelProviderRegistry.EmbeddingFactory`,
`GenerationFactory`, or both. Give each capability a unique provider ID and override `configured` for
provider-specific checks. Choose the ID in the corresponding model settings. Existing protocols only
need configuration changes for models supporting an existing prompt profile.

Create the client once per role. Return a `ModelResponse` for each call with normalized `TokenUsage`
and a decoder for the already received payload. Use `TokenUsage.UNKNOWN` when counts are missing.
The metering decorator records usage before decoding, so the decoder can handle refusals and
incomplete output without losing the counts. Neither the factory nor the client should retain a
query recorder. Changing the embedding identity still requires schema sync.

## Swagger walkthrough

For a standalone question after schema sync, POST `/api/v1/chat/query/guest` with
`{"question":"Count employees"}`. This route skips Redis session checks and messages.
It records each execution under `guest` with a fresh audit UUID. Use `userId=guest`
for query history or feedback with the returned query ID.

1. GET `/diagnostics`. Check the databases, Redis and provider configuration. The key indicator checks configuration only. POST `/admin/schema/sync` without a body. Check the expected counts for your installation in the dynamic catalog section. GET `/admin/schema/status` shows counts. An unchanged repeat is a no-op.
2. POST `/sessions` with `{"userId":"demo-user"}`. Paste the returned UUID into POST `/chat/query` with `{"userId":"demo-user","sessionId":"<UUID>","question":"Show employees earning more than 1 lakh"}`. Check SQL, 100000 salary, rows, source, retrieval diagnostics and timings.
3. POST `/queries/{queryId}/feedback` with `{"userId":"demo-user","rating":5}`. GET the same path with `?userId=demo-user` to check INDEXED and ACTIVE. Ratings are immutable per execution. Repeating an identical rating retries a failed task up to its attempt limit.
4. Repeat the identical question with any user ID. Look for `EXACT_CACHE` and `llmInvoked=false`. Try **List employees earning above 2 lakh**. For an eligible match at or above the reuse threshold, look for `SEMANTIC_CACHE`, `llmInvoked=false` and a salary binding of 200000.
5. Try **Show employees earning less than 1 lakh** and **Count employees earning more than 1 lakh**. Check the comparison and aggregate in each result. Try **Give me the average marks of students in the Computer Science department** for the academic joins. **Delete all employees** returns 422.
6. For a new execution, rate 1–4 and POST `/queries/{queryId}/refine` with `{"userId":"demo-user","sessionId":"<UUID>","correction":"Exclude inactive employees"}`. Inspect the new execution with GET `/queries/{queryId}?userId=demo-user`. Negative feedback on a reused template suspends it.
7. GET `/sessions/{sessionId}/messages?userId=demo-user` shows the latest 100 messages. TTL is 30 minutes idle. DELETE `/sessions/{sessionId}?userId=demo-user` closes the session. Each ordinary question is independent.

Errors include code, message and a query ID when available. Check 400 for request fields, 404 for missing records, 409 for conflicts, 422 for clarification or rejection, 503 for dependencies and 504 for SQL timeout.

## Verify

Run `./mvnw test` for the default suite. Run `./db/verify.sh` for the full suite with PostgreSQL and Redis running locally. The script requires Bash, OpenSSL, psql, createdb and dropdb. It creates two temporary databases on localhost:5432 using the same DDL and isolated test fixtures, runs Maven with a mock model provider and removes only its own databases on exit. Use the same database credentials as in step 1.

## Design and limits

ChatOrchestrator coordinates the stages. Separate provider interfaces isolate HTTP calls. Metadata extraction uses the business pool. Sync embeds changed chunks before atomic publication in the knowledge database. Retrieval combines pgvector ranking, verified aliases and bounded FK expansion. The prompt uses approved column types, keys, joins and up to three revalidated example SQL strings by default. Caffeine caches question embeddings. Redis holds display history. Feedback tasks run synchronously with a recoverable lease.

Both paths pass through JSqlParser and a restricted SELECT grammar, then typed named bindings, an enforced read-only business transaction, a three-second statement timeout and a 1,000-row cap. The grammar covers simple comparisons with AND, approved joins, aggregates, grouping, aggregate filters and ordering. Use `column IS NULL` or `column IS NOT NULL` to check for missing or recorded values without a binding. A WHERE filter may use `IN` or `=` with a single-level subquery that selects one related key from one approved table. Its WHERE must still include a typed parameter filter. Use `IN` for multi-row results. Correlated lookups, deeper nesting, CTEs and arbitrary expressions are rejected.

By default, on a cache miss the engine allows one generation and up to three corrections across malformed responses, invalid bindings, SQL validation failures, and PostgreSQL grammar or scalar cardinality errors. Each retry keeps the original question, schema and refinement and adds fixed guidance about prior failures. The engine checks every candidate against the current policy. Explicit refusals, clarification requests, unsupported calculations flagged as `CALCULATION`, stale schemas, timeouts and provider errors stop immediately. Successful responses include `diagnostics.generationAttempts` (zero for cache hits) and `retryReasons` when a correction was needed.

### Operational limits

These settings apply across schemas. Set them in `application.yml` under `nl2sql`. The defaults preserve the previous behavior.

| Setting | Default | Effect |
|---|---:|---|
| `retrieval.top-k` | 10 | Vector candidates |
| `retrieval.max-optional-tables` | Follows `top-k` | Extra tables beyond required paths, zero or greater |
| `retrieval.max-context-chars` | 10000 | Dynamic prompt character budget |
| `retrieval.max-rules` | 6 | Maximum selected business rules |
| `execution.max-generation-retries` | 3 | Zero to three corrections after the first attempt |
| `execution.sql.max-chars` | 4000 | SQL length including any generated stage wrapper |
| `execution.sql.max-tokens` | 300 | Whitespace-separated tokens in the input SELECT |
| `execution.sql.max-parentheses` | 24 | Opening parentheses in the input SELECT |
| `execution.max-rows` | 1000 | Returned rows, up to 10000 |
| `execution.statement-timeout-ms` | 3000 | Database statement timeout, up to 60000 ms |

The three SQL budgets accept positive values up to the defaults. They apply to generated SQL and cached templates. For staged queries, the parser checks the inner SELECT and validates the engine-generated wrapper separately. Expression depth, permitted syntax, access checks and the explicit SQL LIMIT ceiling of 1000 remain independent of these budgets.

### Entity grouping and categorical filters

Ordinary SQL and structured groups use the same identity check. For explicit entity requests such as “by …”, “for each …” or “per …”, the engine can complete a missing key for a single source or a joined parent whose display field is projected and grouped. Separate phrases such as “per team per round” can identify multiple parents. Ambiguous labels and explicit attribute groups are left unchanged. The engine projects complete grouped keys, retains other dimensions and validates the edited statement again. An approved template needing this change is skipped. The success diagnostic `completedEntityKey` identifies a repair. Composite keys are available for grouping only when all catalog components are readable. Distinct key counts and single-column lookups still require independently approved single-column keys.

The engine reads PostgreSQL enum labels and simple validated text or varchar membership checks from live metadata when loading access. It does not sample business rows. Equality and inequality filters prefer an exact spelling, then a unique case-insensitive match. Ambiguous or unknown categorical values require clarification. Free text and unsupported check expressions do not trigger normalization. The response, explanation and audit use the executed bindings.

Optional operator-approved mappings go in `nl2sql.categories.aliases` as a list of entries with `column` (fully qualified), `input` and `target`. Only a unique target that exists in the declared domain can resolve an otherwise unknown spelling. No aliases are enabled by default.

### Structured analytical plans

In structured generation, the model can return a single `plan` with `sql` set to null in the same response. The plan names one stored measure, an aggregate, grouping dimensions, an optional entity display field and typed row filters. It uses fully qualified catalog fields. The engine supplies the entity key and joins. The `analyticalPlan` diagnostic identifies the operation used.

- `GROUP` supports a single aggregate, including a distinct key count. An entity includes its complete readable primary key. Shared attributes can be grouped independently. A positive per-entity count cutoff can use `having` with operator `>` or `>=` and a named BIGINT parameter. Null tests in `filters` use `IS_NULL` or `IS_NOT_NULL` without a parameter. More complex thresholds continue through ordinary SQL generation.
- `RANK` and `MONTHLY_RANK` keep all tied leaders. `RANK_LOWEST` and `MONTHLY_RANK_LOWEST` keep all tied minima. `INCREASE` and `DECREASE` compare sums or counts for two chronological calendar months with data in both. These operations use the staged query checks and require a single-column entity key.
- Planning follows unique shortest child-to-parent paths within the retrieved catalog subset. Equal shortest paths require clarification. The engine rebuilds the candidate with fresh access and validates the SQL and parameters before execution.

The existing SQL contract remains available for group cutoffs, multiple measures, optional matches, expressions and refinements. Exact approved matches can reuse a canonical staged query after revalidation. Semantic matches cannot supply a new stage.

### Analytical expressions

Analytical expressions are always available during generation and validation. Cached statements still have to pass the active validator.

- In `SELECT`, `HAVING` and `ORDER BY`, numeric aggregates can use addition and subtraction with other numeric aggregates or grouped numeric fields. A zero fallback is supported through `COALESCE(aggregate, 0)`. Multiplication, division, arbitrary constants and nested aggregates are still rejected.
- Use `FILTER (WHERE ...)` on an aggregate to restrict its inputs. The predicate supports simple comparisons, null checks, parentheses, `AND` and `OR`. These additions do not permit `OR` in ordinary row filters or group predicates. A single searched `CASE WHEN ... THEN column END` inside an aggregate can also omit nonmatching records. Only `SUM` permits a zero alternative.
- To require multiple kinds of records while totaling all of them, use one filtered count per required kind in `HAVING` and leave the sum unfiltered. Signed values retain their stored signs.
- For an explicit request to include empty groups, the engine can move one equality on the final left-joined table into a single zero-defaulted sum. This requires a chain of left joins, grouping on the starting table, and no group predicate. The engine validates the rewritten SQL again and reports `preservedZeroGroups` in the response diagnostics.

### Comparisons and tied winners

The engine automatically selects a supported calculation when the question calls for it.

- For a maximum or minimum per group with explicit ties, the engine ranks grouped measures and keeps every first-place result. Calendar-month totals roll up daily sums or ordinary counts by month and year before ranking. Daily averages and distinct counts cannot be added safely and are rejected. The display order never breaks a tie.
- For stored measures, comparisons allow a date from a related parent and non-date row filters. The engine checks the actual join equalities to prevent multiplying records. A base amount plus signed changes requires a direct left join to the detail table and no row filters. The path to the entity can include additional parents.
- For an increase or decrease from one named month to another with records required in both months, the engine compares two monthly totals per entity. Specify the year of the second month and both years when crossing years. An absent month cannot qualify. A record with no signed changes can still contribute its base value.
- The plan compiler or the model supplies one grouped SELECT with four fields in order (partition or date, single-column entity key, display field, measure). The engine checks that SELECT under the existing access rules and supplies the fixed outer SQL. Cached queries must match a supported form exactly and pass current validation. Semantic rebinding is disabled for these queries. General user-defined CTEs and windows remain unsupported.

### Stored values and aggregate filters

The engine can filter stored numeric fields, including stored percentages. It no longer supplies custom formulas or prebuilt employee SQL. The demo percentage rule asks for clarification when a derived percentage is requested. The validator continues to reject unsupported formulas. Ask for the underlying fields to calculate it separately.

For example, to find students whose average marks exceed a cutoff, use a grouped average.

```sql
SELECT student_id
FROM academic.marks
GROUP BY student_id
HAVING AVG(marks_obtained) > :score
```

Bind `score` as NUMERIC. After `GROUP BY`, `HAVING` can compare a supported aggregate to a typed parameter or a compatible aggregate in the same group. Numeric aggregate results can be compared across numeric types. Thresholds still require their exact binding type. Combine comparisons with `AND`. Repeat the expression in full. Aliases, subqueries, arbitrary formulas and literal cutoffs are rejected.

To check whether every item has a match, preserve the required items with a left join. Compare the number of distinct item keys with the number of distinct matching foreign keys. The validator flags equality between distinct counts of both sides of an inner join as `COVERAGE` because that join has already removed any unmatched items. For explicit coverage questions with a distinct parent minimum and a final child join used solely for the coverage test, the engine can change that join to a left join. It validates the entire statement again and marks the response with `preservedCoverage`. Other ambiguous cases go back to generation.

| Calculation | Threshold type |
| --- | --- |
| COUNT, including distinct keys | BIGINT |
| AVG | NUMERIC |
| SUM of int2 or int4 | BIGINT |
| SUM of int8 or numeric | NUMERIC |
| MIN or MAX | Same as the supported numeric, text or date field |

### Join validation and recovery

A join must match every pair of one approved relationship. A generated query with a single LEFT JOIN can sometimes place a right-side null test after the key equalities in ON. When a positive lower bound on COUNT of a right-side column rules out every unmatched row, the engine can normalize that narrow form to INNER JOIN and WHERE. It revalidates the complete rewritten statement against current access. It does not apply this transformation to zero-inclusive thresholds, COUNT(*), or unrelated measures. The `movedCountFilter` diagnostic identifies this repair during question validation.

For an unresolved relationship, inspect `joinIssue` on the warning and `diagnostics.joinIssues` in history. Join positions are one-based, with zero reserved for lookup and plan failures. Examples include `ON_PREDICATE`, `PARTIAL_KEY`, `KEY_MISMATCH` and `NO_DIRECT_LINK`. A retry checks scoped metadata, omits examples and gives the model fixed guidance for the failure. Repeating the same normalized invalid join stops generation early. The configured retry budget still applies.

### Query logs and rejection messages

Search the Spring Boot application log for the query ID shown in chat. `ChatOrchestrator` logs successful executions at INFO with the source, execution time and validated SQL. It replaces named parameters and numeric limits with `?`. It logs retries and stopped requests at WARN with the processing stage, attempt count and reason code. For rejected SELECT candidates, WARN includes `generatedSql` with named placeholders retained, inline string and numeric values masked and line breaks removed. `source=LLM` identifies model SQL and `source=PLAN` identifies SQL compiled from a structured plan. Some inputs are marked `[redacted]` or `[unavailable]` when no suitable statement is available. Parameter maps and result rows are excluded. For binding failures, look for `bindingIssue` in the log and `diagnostics.bindingIssues` in the response or saved history. Each entry identifies the attempt, issue and clause, with the parameter name, aggregate and expected and supplied types when available. Structured retries receive the latest issue as data. Structured refinements also receive the previous parameter types when the prompt budget permits. The separate `query_history` audit still stores questions and successful bindings for replay.

For a refusal, the structured model can send a `reason` field and SQL-only models can return a code after `REJECTED`. The application maps `MISSING_DATA`, `MISSING_RELATIONSHIP`, `UNSUPPORTED_CALCULATION`, `READ_ONLY` and `OUT_OF_SCOPE` to guidance in chat. If the reason is absent or unknown, chat explains that the model declined without a specific reason.

To diagnose inline literals temporarily, set `NL2SQL_REJECTED_SQL_LOG_LEVEL=DEBUG` and restart the application. Search for `nl2sql.rejected` and the query ID. The `originalSql` field retains literal values from the generated SELECT with control characters replaced for single-line logging. This can expose sensitive data. Restrict access and retention, then unset the variable and restart to restore the default OFF. Bound parameter values are never appended. The setting cannot recover past failures.

Chat displays a specific message and the query ID. The error response and GET `/api/v1/queries/{queryId}?userId=...` include `diagnostics.generationAttempts`, `validationFailures` in order (including repeats and the final failed candidate), and `failureStage`. For example, `INTENT` with zero attempts means the input was blocked before generation. A model refusal stops in `GENERATION`. An unsupported group filter may finish in `VALIDATION` with `HAVING`. SQL errors during execution use `EXECUTION`. Successful history entries retain any preceding validation failures.

The audit saves these diagnostics in the existing `query_signature` JSON and fixed rejection messages in `error_message`. Rejected SQL, raw model responses and database error details are omitted. No migration is needed. Older records lack these diagnostics.

### Choosing joins and subqueries

The model receives the permitted primary keys and approved relationships. Each equality lists the child foreign key on the left and the parent key on the right. The prompt asks the model to decide what each row represents before choosing a query. PostgreSQL chooses the execution plan.

| Business request | Preferred SQL | Why |
| --- | --- | --- |
| List students in the CS department | `INNER JOIN` from student to department | Each student has a single department. |
| List students with any score above 80 | `student_id IN (SELECT student_id FROM academic.marks WHERE marks_obtained > :score)` | Multiple qualifying marks still yield one row per student. |
| Count customers with delivered orders | `COUNT(DISTINCT customer_id)` on orders filtered by status | Avoids reading the customers table when no customer attributes are needed. |
| Count marks for every student, including zero | `LEFT JOIN` and `COUNT(m.marks_id)` grouped by student ID | Unmatched students remain visible with a zero count. |

Top-level `SELECT DISTINCT` removes duplicate projected rows. For one row per entity, include its complete approved identity key with its display fields. With `SELECT DISTINCT`, order by projected expressions or their aliases. `DISTINCT ON` is unsupported. Inside aggregates, `DISTINCT` is supported only in `COUNT` on one approved primary or foreign key. These query choices are guidance for the model. Validation checks the supported SQL grammar and permissions. It cannot establish that every valid query matches the user's intent.

This is a local proof of concept. Production work includes authentication, authorization, least-privilege deployment, background task recovery, full-text ranking, broader query semantics, cost estimates, distributed load testing and model quality evaluation. The 1,000 QPS goal is unmeasured.
