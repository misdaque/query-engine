# Testing the business rules prompt

The [live benchmark](../../../src/test/java/com/nl2query/query_engine/benchmark/PromptComparisonTest.java) compares four ways of giving the same local model information about the same business database. It tests SQL generation and validation with the relevant domain already identified. It does not measure search quality, UI latency, or how well retrieval scales to thousands of tables.

## What changes

| Configuration | System prompt | Per-question information |
|---|---|---|
| A · Current | [Current system prompt](../../../src/main/resources/prompts/postgresql/query-generation-system.txt), including the business rules and worked examples | Base schema and, in Education, the approved percentage formula |
| B · Schema | Generic SQL and interpretation instructions with one unrelated JSON example | Base schema only |
| C · Metadata | Same as B | B plus catalog labels, the first sentence of table descriptions, column comments where available, nullability and a foreign key explanation |
| D · Definitions | Same as B | C plus a small set of domain definitions and, in Education, the approved percentage formula |

Base schema includes the approved table and column names and types, primary keys, and foreign key relationships in one domain. Each question gets the complete approved schema for its domain in all four configurations. This prevents a change in which tables were retrieved from being mistaken for an improvement in the model.

The test snapshot has 22 tables across Education, HR, Sales and Library. The catalog has no column comments. The demo descriptions include instructions such as which join to use in their second sentences, so C and D use only the first sentence. The descriptive metadata in C still supplies meaningful business context, such as what a sales line total represents.

D supplies these definitions as test input. They are held constant within each domain. They are not generated from the reference SQL.

- **Education** defines the default student fields, CS and department scope, which marks count towards an overall percentage, the meaning of average marks and the relationship between course marks and enrollments.
- **HR** defines lakh and the stored spelling of Bengaluru.
- **Sales** defines the delivered status value and sales at purchase prices.
- **Library** uses the same input as C. There is no extra definition for these questions.

A and B differ in more than the business rules. In particular, A already contains a near-exact worked example for E1 and related examples for E2 and E3. A separate follow-up removes only the text between the BUSINESS RULES and BUSINESS RATIONALE headings from A. This keeps the worked examples and metric input, so domain knowledge remains in that follow-up. Compare its answers with A to investigate the effect of the block itself.

## What stays fixed

- Local Ollama, `qwen2.5-coder:7b` (local ID `dae161e27b0e`), temperature 0, JSON object response, maximum 1,500 completion tokens per call.
- Semantic cache disabled in Spring. No SQL template lookup, saved SQL examples, employee canonical query, enrollment pruning, prior turns, feedback indexing or history writes. The model sees no business result rows.
- The same application JSON parser, JSqlParser validator, active schema permissions, approved metric check and read-only PostgreSQL executor in every configuration. The existing validator only accepts a specific percentage formula. B and C get no formula in the input or retry instructions, so these questions also test compatibility with a strict SQL grammar.
- One unscored warm-up, then one run per question and configuration. The order cycles through ABDC, BCAD, CDBA, DACB. Every configuration runs in each position four times. The follow-up runs separately, so its times are not part of the primary comparison.
- One initial generation and at most three corrections. Each correction receives the accumulated distinct validation messages. A clarification, refusal, or executed query stops that trial. An incorrect answer never triggers another attempt. The model never sees the scoring results.

## Scoring

The question list and independently written reference SQL are in the test's `CASES` list. Fifteen questions have reference answers. E6, “Show the top five students”, has no ranking measure. A relevant clarification is the intended behavior. It is scored separately.

The test compares every returned value against the reference. Row order and column labels are ignored. Column position and duplicate rows matter. Numeric scale is normalized. For E1, the intended list is student ID and name, with Computer Science interpreted as the department. This is an application convention and the original wording is ambiguous. E5 makes that scope explicit. Both use all relevant marks, including historical marks. The references compare the sums by cross multiplication to avoid rounding at the cutoff.

A match establishes agreement on this database snapshot. A structurally different query can produce the same answer on a particular dataset. For example, an inner join and a left join can agree if every parent has a child. A mismatch means the rows differed from the specified reference, which can include a difference in the selected fields. The reference results and active schema version are checked again at the end.

The scorecard distinguishes first-try matches, matches after retries, different rows, clarification requests and final failures. FORMAT denotes an invalid response shape, LITERAL a quoted SQL literal, LINK an unsupported relationship, and BINDING an invalid named parameter or type. The per-attempt files include generated SQL and bindings only for queries that executed. They never contain returned rows.

The test measures time around each local model HTTP call and records prompt and completion token usage from Ollama. A question's cost includes every attempt. The timing excludes database work and application routing. Warm model state, prompt prefix reuse and other local activity can affect speed even with semantic cache reads disabled. One run on a small, hand-selected set is descriptive evidence, not a general accuracy estimate.

## Reproduction

Use the project's local synthetic databases with the HR extension installed, schema already synchronized, and the model available in local Ollama. The benchmark uses the active catalog and business connections. It does not create or migrate databases. Run from the repository root. The test refuses to overwrite an existing measurements file, so archive any previous measurements first.

```sh
QE_PROMPT_COMPARISON=1 ./mvnw -o -Dtest=PromptComparisonTest test
python3 docs/benchmarks/prompt-comparison/summarize.py target/prompt-comparison.jsonl
QE_PROMPT_COMPARISON=remove-block ./mvnw -o -Dtest=PromptComparisonTest test
```

The second test writes `target/prompt-without-block.jsonl`. A successful Maven exit means the experiment completed and the references stayed stable. Model failures count as observations. The opt-in test stays disabled during the default test run.
