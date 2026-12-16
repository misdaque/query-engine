# Query Engine

Local NL2SQL interview demo. Java 21 target, Spring Boot 4.2.0, Maven wrapper. The local profile binds to 127.0.0.1. A demo user ID groups sessions and is not authentication.

## Run on macOS

Use a JDK 21 or later. The existing PostgreSQL server must have `nl2ql` with the 13 knowledge tables, both vector(1536) columns and one ACTIVE schema and policy version each. The four approved tables are `academic.student`, `academic.department`, `academic.marks` and `hr.employee123` in `nl2sql_business`. The application performs no DDL.

Start Redis if port 6379 is free. If you already have a stopped container named nl2sql-redis, run `docker start nl2sql-redis` instead.

```sh
docker run --name nl2sql-redis -p 127.0.0.1:6379:6379 -d redis:7-alpine
```

From the project directory in zsh, enter the provider key at the hidden prompt. For password authentication also set NL2SQL_DB_PASSWORD in the launch environment. Local trust authentication can use the empty default.

```zsh
export SPRING_PROFILES_ACTIVE=local
export NL2SQL_DB_USER=postgres
read -rs 'OPENAI_API_KEY?OpenAI API key: '
export OPENAI_API_KEY
./mvnw clean verify
java -jar target/query-engine-0.0.1-SNAPSHOT.jar
```

Open [Swagger UI](http://127.0.0.1:8080/swagger-ui.html) or [OpenAPI](http://127.0.0.1:8080/v3/api-docs). All demo routes have prefix `/api/v1`. Configuration lives in [application.yml](src/main/resources/application.yml).

| Environment variable | Default or purpose |
| --- | --- |
| NL2SQL_KNOWLEDGE_URL, NL2SQL_BUSINESS_URL | JDBC URLs on localhost port 5432 for the databases above |
| NL2SQL_BUSINESS_USER, NL2SQL_BUSINESS_PASSWORD | Fall back to the knowledge login. Prefer a dedicated reader. |
| NL2SQL_REDIS_HOST, NL2SQL_REDIS_PORT | localhost, 6379 |
| NL2SQL_PROVIDER_URL | https://api.openai.com/v1 |
| NL2SQL_LLM_MODEL | gpt-4.1-mini, JSON mode via Chat Completions |
| NL2SQL_EMBEDDING_MODEL, NL2SQL_EMBEDDING_DIM, NL2SQL_EMBEDDING_VERSION | text-embedding-3-small, 1536, v1. Resync on model or version changes. |

The provider receives approved schema metadata, questions, parameterized example SQL and explicit refinement context. The server returns business rows directly to the caller. History and Redis contain no result rows. Schema sync and generation use real provider requests and may incur charges.

## Chat UI

Open [Query Engine](http://localhost:8080/index.html) with the local Spring Boot profile running. The page uses the existing REST API and requires no frontend build. Select a suggestion to edit it, then press Enter to send. Shift+Enter inserts a line break.

The default demo user starts a Redis session on the first question. After a successful query, the next message refines that query. Close the follow-up label for an independent question, or select **Follow up** on an earlier result. When the model requests clarification, the page combines your answer with the unresolved question and submits it as a new request. Guest mode under **Demo user** skips sessions and follow-ups.

**View SQL** shows the query, parameters and query ID. Recent chats and rows are kept in page memory and disappear on reload. The existing PostgreSQL audit records and Redis session retention still apply.

## Swagger walkthrough

For a standalone question after schema sync, POST `/api/v1/chat/query/guest` with
`{"question":"Count employees"}`. This route skips Redis session checks and messages.
It records each execution under `guest` with a fresh audit UUID. Use `userId=guest`
for query history or feedback with the returned query ID.

1. GET `/diagnostics`. Check the databases, Redis and provider configuration. The key indicator checks configuration only. POST `/admin/schema/sync` without a body. Expect four tables, 16 columns and four table chunks. GET `/admin/schema/status` shows counts. An unchanged repeat is a no-op.
2. POST `/sessions` with `{"userId":"demo-user"}`. Paste the returned UUID into POST `/chat/query` with `{"userId":"demo-user","sessionId":"<UUID>","question":"Show employees earning more than 1 lakh"}`. Check SQL, 100000 salary, rows, source, retrieval diagnostics and timings.
3. POST `/queries/{queryId}/feedback` with `{"userId":"demo-user","rating":5}`. GET the same path with `?userId=demo-user` to check INDEXED and ACTIVE. Ratings are immutable per execution. Repeating an identical rating retries a failed task up to its attempt limit.
4. Repeat the question. Try **List staff earning above 2 lakh**. Reuse requires cosine similarity strictly above 0.90 and matching operation, filters, operator, SQL, parameter types and versions. Look for SEMANTIC_CACHE, 200000 and llmInvoked=false. A lower score triggers fresh generation. Exact lookup is disabled by default. Enable with `--nl2sql.semantic-cache.exact-enabled=true` or disable both with `--nl2sql.semantic-cache.enabled=false`.
5. Try **Show employees earning less than 1 lakh** and **Count employees earning more than 1 lakh**. Neither should reuse the GT list template. Try **Give me the average marks of students in the Computer Science department** for the academic joins. Accepted complex queries are EXAMPLE_ONLY. **Delete all employees** returns 422.
6. For a new execution, rate 1–4 and POST `/queries/{queryId}/refine` with `{"userId":"demo-user","sessionId":"<UUID>","correction":"Exclude inactive employees"}`. Inspect the new execution with GET `/queries/{queryId}?userId=demo-user`. Negative feedback on a reused template suspends it.
7. GET `/sessions/{sessionId}/messages?userId=demo-user` shows the latest 100 messages. TTL is 30 minutes idle. DELETE `/sessions/{sessionId}?userId=demo-user` closes the session. Each ordinary question is independent.

Errors include code, message and a query ID when available. Check 400 for request fields, 404 for missing records, 409 for conflicts, 422 for clarification or rejection, 503 for dependencies and 504 for SQL timeout.

## Verify

`./mvnw test` runs unit, module, local HTTP adapter and Spring context tests without provider credentials. The optional integration test requires a fresh disposable pair of databases and a running test Redis. It uses synthetic fixtures and controlled model responses. Run from the project root with PostgreSQL CLI access to localhost and the same database account used by the app. The following subshell creates fresh databases with schema-only copies, then removes its own test databases on exit.

```sh
(
  set -eu
  export PGHOST=localhost PGPORT=5432 PGUSER=postgres
  export NLTEST_SUFFIX=$(openssl rand -hex 5)
  knowledge="nltest_k_$NLTEST_SUFFIX"
  business="nltest_b_$NLTEST_SUFFIX"
  createdb "$knowledge"
  trap 'dropdb "$knowledge"' EXIT
  createdb "$business"
  trap 'dropdb "$business" && dropdb "$knowledge"' EXIT
  pg_dump -s -O -x nl2ql | psql -X -v ON_ERROR_STOP=1 -d "$knowledge"
  pg_dump -s -O -x -n academic -n hr nl2sql_business | psql -X -v ON_ERROR_STOP=1 -d "$business"
  psql -X -v ON_ERROR_STOP=1 -d "$knowledge" -f src/test/resources/demo-knowledge.sql
  psql -X -v ON_ERROR_STOP=1 -d "$business" -f src/test/resources/demo-business.sql
  ./mvnw clean verify
)
```

## Design and limits

ChatOrchestrator coordinates the stages. Separate provider interfaces isolate HTTP calls. Metadata extraction uses the business pool. Sync embeds changed chunks before atomic publication in the knowledge database. Retrieval combines pgvector ranking, verified aliases and bounded FK expansion. The prompt uses approved column types, joins, metrics and up to three revalidated example SQL strings. Caffeine caches question embeddings. Redis holds display history. Feedback tasks run synchronously with a recoverable lease.

Both paths pass through JSqlParser and a restricted SELECT grammar, then typed named bindings, an enforced read-only business transaction, a three-second statement timeout and a 1,000-row cap. The grammar covers simple comparisons with AND, approved joins, aggregates, grouping, ordering and the specific percentage expression. CTEs, arbitrary expressions and subqueries are rejected. Automatic reuse covers only the employee grammar. Stored Bangalore is the demo spelling for Bengaluru.

This is a local proof of concept. Production work includes authentication, authorization, least-privilege deployment, background task recovery, full-text ranking, broader query semantics, cost estimates, distributed load testing and model quality evaluation. The 1,000 QPS goal is unmeasured.


## Setup Ollama locally

```
Step 1 — Install Ollama
brew install ollama


Step 2 — Start Ollama
brew services start ollama

Step 3 — Download the embedding model
ollama pull qwen3-embedding:4b

Step 4 — Download the SQL generation model
ollama pull qwen2.5-coder:7b


Step 5 — Verify installation
ollama list
```
