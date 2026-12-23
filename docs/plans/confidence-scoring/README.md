# Measure confidence in generated SQL

**Implementation status.** The first internal observation phase supports the local OpenAI-compatible chat endpoint at port 11434, model `qwen2.5-coder:14b`, structured JSON and temperature 0. The bundled local configuration selects `DISPLAY`. New guest and session results show SQL generation confidence beside token usage. Expand the score to inspect parameter scores and byte coverage. Select `OBSERVE` for internal audit only, or `OFF` to disable measurement, then restart. Recheck the server and model after upgrades. The correctness benchmark is future work.

On Ollama 0.40.21 the Java provider scored the salary example in one call. Its SQL score was 0.97897 across 17 tokens (76 of 76 bytes), and the bound value 150000 scored 0.99642 across six tokens (six of six bytes). These measure token likelihood. The experiment used the application prompt with a synthetic employee schema.

After a successful execution, OBSERVE writes an internal aggregate to `query_history.query_signature.generationConfidence`. This separate JSON field keeps public diagnostics and history compatible. The aggregate includes SQL statistics, the count of complete bindings, and the lowest score among complete bindings. Binding names, individual binding reports, and token payloads are excluded from the aggregate. Cache hits carry the status `NOT_APPLICABLE`.

### Changing the field scoring formula

The default strategy is `TOKEN_GEOMETRIC_MEAN_V1`. To add a formula, implement `ConfidenceScoringStrategy` and register it as a Spring component with a unique versioned name. Its `score` method receives one field’s validated token log probabilities in generation order and returns a number from 0 to 1. Set `nl2sql.confidence.strategy` to the component name and restart. An unknown name fails at startup. Observations record the selected method so that scores from different formulas can be identified in history.

For example, a weakest-token strategy would return `Math.exp(Collections.min(logProbabilities))`. For token probabilities of 0.81 and 1.00, that formula returns 0.81 and the default returns 0.90. The shared scorer handles token alignment, field coverage and diagnostic statistics for both. A future method using execution results or user feedback would also need a source for those inputs.

**Goal.** Measure how certain the generator was about its SQL and individual parameter values. Determine experimentally whether those measurements help identify incorrect answers. A model can confidently omit a required filter, choose the wrong aggregation or bind the wrong date. A score of 0.95 does **not** mean a 95% chance of a correct result.

**Acceptance scenario.** With reuse disabled, ask for employees earning more than 1.5 lakh. On a supported provider, verify that the executed candidate has separate scores for SQL and the value 150000. Force the first candidate to fail validation and verify that only the successful candidate supplies scores, while both attempts contribute to token usage. Approve the query and repeat it with reuse enabled. An exact hit should report no fresh generation score and make zero SQL generation calls.

## Decisions to confirm

These are open questions for the implementation and release reviews. The defaults allow work on the prototype without waiting for product decisions.

| When | Question and owner | Recommended default |
| --- | --- | --- |
| Before provider integration | Which deployed server versions, model tags, profiles and endpoints must work? Operator | Verify the configured default first, then native Ollama structured chat. Enable each combination independently after a successful probe. |
| Before provider integration | Can an unsupported option trigger an extra paid model request? Operator | No automatic replay. Keep unverified configurations off. Preserve existing provider errors. |
| Before persistence | Who may read scores and how long can individual parameter summaries be retained? Data owner | Apply current query-history access and retention. Store aggregates only until field-level retention is approved. Check guest records too. |
| Before evaluation | What constitutes a correct answer, including ambiguous questions, row ordering, rounding and empty results? Domain owners | Review reference answers and expected clarifications. Treat ambiguous cases separately. |
| Before display | Who should see scores, including guests, and how should uncertainty be explained? Product | Start with internal observation. Require an explicit decision before public or guest display. |
| Before rollout | What score coverage, latency overhead and false reassurance rate are acceptable? Product and operations | Record baseline and agree on measurable limits before enabling display. Keep observation internal if evidence is inconclusive. |
| Before any automated action | Should uncertainty cause a warning, clarification or refusal? Product and domain owners | No automated decisions in v1. Require a separate reviewed policy and held-out evaluation. |

## 1. Verify the provider before changing the pipeline

The defaults in [application.yml](../../../src/main/resources/application.yml) use OpenAI-compatible chat at `http://localhost:11434/v1`, `qwen2.5-coder:14b`, `STRUCTURED_JSON`, temperature 0 and a 1,500-token limit. Check effective overrides. Record server version, model tag and digest if available, profile, temperature and prompt revision, excluding secrets.

1. Use synthetic questions and the same request options as the production adapter. Run paired requests with scoring off and on for a count, a multi-table aggregation, a parameterized filter and an ambiguous request. Keep JSON mode and temperature fixed. Use a direct local test or opt-in fixture, never an automatic startup probe.
2. For [OpenAI-compatible chat](https://docs.ollama.com/api/openai-compatibility), add `logprobs: true` to the request body and inspect `choices[0].logprobs.content` alongside `choices[0].message.content`. For [native Ollama chat](https://docs.ollama.com/api/chat), inspect top-level `logprobs` alongside `message.content`. Omit alternative-token requests. Verify actual wire shapes and byte availability.
3. Confirm that tokens reconstruct the entire original content, values are finite and nonpositive, and probabilities show meaningful variation across positions and cases. Check for missing entries, sentinel values, all-zero logs and JSON constraints that make tokens nearly deterministic. Compare result correctness, response size, reported usage and latency against the baseline.
4. Save small synthetic success, missing-data and malformed-metadata fixtures for adapter tests. Record the compatibility matrix and findings under `docs/benchmarks/confidence-scoring/` when the experiment runs.
5. **Decision point.** If the server rejects the option, silently ignores it or only returns unusable data, leave that combination disabled. Investigate a supported version or adapter separately. Do not silently change model, provider, sampling settings or prompts to manufacture variation.

## 2. Define configuration and contracts

Use a single mode to avoid conflicting feature flags. Bind it through `config/QueryEngineProperties` or an independently bound configuration record. Default absent configuration to `OFF` and reject unknown modes. The following example assumes the probe has passed for the current generator.

```yaml
nl2sql:
  confidence:
    mode: OBSERVE
```

| Mode | Provider request | Audit | Public response and UI |
| --- | --- | --- | --- |
| OFF | Unchanged | No new data | Existing shape |
| OBSERVE | Request metadata on verified structured SQL calls | Aggregate summary | Existing shape, including history and errors |
| DISPLAY | Same as OBSERVE | Same as OBSERVE | Optional confidence report for permitted audiences |

Tie capability to the effective SQL generator. If the [model selection plan](../generation-model-selection/README.md) lands first, carry the setting per catalog entry and default new entries to off. Recheck capability on version or model changes. Do not infer support from the provider name alone.

Add immutable records under `src/main/java/com/nl2query/query_engine/`:

- `model/GenerationOutput` carries the original content and optional ordered `TokenLogProbability` entries. Keep bytes and token text request-local and exclude them from logging, including record string representations.
- `confidence/FieldConfidence` holds the normalized score, scored token count, minimum and fifth percentile. Keep log sums for offline comparisons.
- `confidence/GenerationConfidence` holds SQL and per-binding summaries with availability reasons. `ConfidenceReport` adds method version, source and calibration status. Reuse existing diagnostics for attempts, failures and usage.
- `ConfidenceStatus` distinguishes `AVAILABLE`, `PARTIAL`, `UNAVAILABLE` and `NOT_APPLICABLE`. OFF omits the report. Missing measurements use null. Never substitute zero, one or cache similarity.

## 3. Carry metadata through the model layer

1. Add a metadata-aware method to `SqlGenerationProvider` with a text-only default so existing lambdas and test providers keep working. Route the real metered implementation through one invocation per call. Preserve the string entry point for separate explanations.
2. Update `ModelProviderRegistry.GenerationClient`, both factories, `OpenAiCompatibleClient`, `OllamaClient` and `MeteredProviders` together. Reuse `ModelResponse<GenerationOutput>` and deferred decoding. Record usage before decoding even on refusal, truncation or invalid output. Preserve unknown usage on transport errors.
3. Request probabilities only for enabled structured SQL calls. Embeddings, separate rationale calls and raw SQL profiles keep their current request bodies. Inline rationale tokens are excluded from scoring. Defer raw SQL until prefix insertion, stripping, literal extraction and completion-specific formats have dedicated tests.
4. Preserve existing finish-reason, refusal and HTTP checks. If valid content arrives with bad optional metadata, return the content and a safe reason code. An unreadable whole response remains a provider failure. `ModelHttpClient` currently generalizes most HTTP errors, so a 400 alone cannot identify unsupported logprobs. Never retry arbitrary errors without the flag or consume a SQL repair attempt to recover metadata.
5. Bound token processing against configured output limits. Avoid retaining provider trees beyond decoding. Verify concurrent requests cannot share token state.

## 4. Map fields and calculate scores

[The source article](https://medium.com/@vatvenger/confidence-unlocked-a-method-to-measure-certainty-in-llm-outputs-1d921a4ca43c) aggregates log probabilities across JSON key-value pairs. SQL varies considerably in length. Compare the original aggregation with a length-normalized calculation on value tokens, keeping both field selection and aggregation explicit in benchmark reports.

1. In `LlmSqlGenerator`, retain the original completion while the existing strategy and `StructuredResponseParser` validate the candidate. Continue to handle rejection, clarification and malformed output through their current paths. Never ask the model to return its own score or add fields to its strict JSON contract.
2. In `JsonFieldTokenMapper`, build contiguous half-open UTF-8 token ranges. Prefer returned bytes, falling back to exact token text only if the concatenation matches the original UTF-8 payload byte for byte. A mismatch invalidates the mapping. Never locate tokens in reserialized JSON, decoded SQL or the executed statement.
3. Use a byte-oriented JSON parser with tested offsets to locate the raw contents of `sql` and each `parameters[i].value`. Exclude surrounding quotes and retain escaped bytes. Associate the array index with its validated binding name regardless of property order. Ignore rationale, status, field names and structural punctuation. Handle numbers and booleans by their raw lexical spans.
4. For v1, score only tokens fully inside a value. Exclude boundary-crossing tokens and record excluded bytes. Mark a field partial if coverage is incomplete and unavailable if no tokens remain or a required probability is invalid. Report coverage separately and exclude incomplete fields from primary comparisons. An empty parameter list needs no score. Keep an independent valid SQL score if a parameter fails.
5. Implement a pure `LogProbabilityCalculator`. For n valid token log probabilities, compute the following without rounding until display.

| Measure | Calculation | Use |
| --- | --- | --- |
| Joint probability | exp(sum(logp)) | Benchmark length effects. Retain the log sum to avoid underflow. |
| Normalized score | exp(sum(logp) / n) | Primary generation metric for each value |
| Minimum | exp(min(logp)) | Identify isolated low probabilities |
| Fifth percentile | exp(sorted logp at one-based rank ceil(0.05 × n)) | Describe the lower tail. For small fields this can equal the minimum. |

For probabilities 0.81 and 1.00 the joint score is 0.81 and the normalized score is 0.90. Repeating the pair leaves the normalized score unchanged. Reject empty inputs, positive logs, non-finite values and documented provider sentinels. For the article baseline also measure the full key-value span separately. Never average SQL with rationale or invent weights for parameters.

## 5. Integrate generation, execution and history

- Extend `SqlGenerator.Candidate` with optional confidence and retain the two-argument constructor. Keep confidence errors outside the parser's invalid-candidate handling. A scoring failure must never cause SQL regeneration or re-execution.
- Carry the successful candidate summary through `ChatOrchestrator.Executed`. Assemble the report in `ConfidenceScoringService` after successful execution. Keep all existing guards, schema checks, validator, execution limits and retry rules. Discard failed candidates' scores. Preserve attempts, failure reasons and usage across the initial attempt and up to three retries.
- Score `LLM_GENERATED` and `FEEDBACK_CORRECTED` independently. For `EXACT_CACHE` and `SEMANTIC_CACHE`, use `NOT_APPLICABLE` with no generation score. Keep existing similarity and equivalence evidence separate. Never copy the parent or cached generation's score. Zero rows and truncated results do not change model confidence.
- Add an optional aggregate to the existing `query_signature.diagnostics` JSON through `QueryDiagnostics` and `QueryAuditService`. Read older records with absent fields and verify round trips before ruling out a migration. Keep the audit projection separate from public diagnostics to prevent accidental OBSERVE disclosure. Preserve existing error payloads and Redis session summaries.
- Record method version, effective model and profile, score summaries, coverage and safe reason codes. Exclude raw responses, token bytes, alternatives, extra copies of values and credentials. Use low-cardinality aggregate counters for availability and mapping failures.

## 6. Expose an optional report after evaluation

In DISPLAY, add one optional top-level field to `ChatOrchestrator.Response`. Use the same representation for guest and session success where authorized. Omit the field entirely in other modes. Example response fragment with illustrative values:

```json
{
  "confidence": {
    "status": "AVAILABLE",
    "method": "TOKEN_GEOMETRIC_MEAN_V1",
    "calibrated": false,
    "sql": { "score": 0.9472, "tokenCount": 24, "byteCoverage": 1.0 },
    "parameters": {
      "salary": { "score": 0.9821, "tokenCount": 2, "byteCoverage": 1.0 }
    }
  }
}
```

For PARTIAL, show only measured fields with their coverage and mark incomplete ones. For UNAVAILABLE, include a bounded reason such as `LOGPROBS_NOT_RETURNED`, `TOKEN_ALIGNMENT_FAILED` or `UNSUPPORTED_PROFILE`. Use NOT_APPLICABLE for cache hits. Distinguish missing data from a measured low value.

In `src/main/resources/static/chat.js` and `chat.css`, add accessible expandable details beside source and token usage. Label the metric **SQL generation confidence** and explain that it measures token likelihood and SQL may still be wrong. Render binding names as text, round only for presentation and handle old responses without a report. Keep cache similarity under its existing label. Avoid correctness badges, traffic-light thresholds or parameter warnings until validated.

## 7. Verification checklist

| Test area | Required checks |
| --- | --- |
| Calculator | Known vector above, length invariance, small samples, underflow, sentinel handling and no NaN in JSON |
| JSON mapper | Reordered fields, repeated values, escaped quotes, multiline SQL, split multibyte characters, decimals, empty arrays, missing tokens and boundary-spanning tokens |
| Provider fixtures | Both chat protocols, OFF request equality, missing or malformed metadata, refusal, truncation, 400, 429, timeouts, one call per attempt and usage recorded exactly once |
| Generation | Update test providers and cover structured, raw, prefixed, correction and independent explanation paths. Verify embedding and explanation requests never ask for logprobs. |
| Orchestration | Extend `SqlGenerationRetryTest`, `QueryTokenUsageTest`, `GuestQueryTest` and `DemoIntegrationTest`. Cover success after retry, exhausted retries, clarification, rejection, cache hits, stale schema, empty results and parallel requests. |
| Audit and API | Read legacy and new history, verify OFF and OBSERVE response compatibility, absence of sensitive tokens in logs and persistence, and unchanged feedback approval and template reuse |
| Browser | Verify guest and session visibility, old records, unavailable fields, cache hits, keyboard access, mobile width and long binding names |

Run from the repository root during implementation:

```sh
./mvnw test
./db/verify.sh
```

The second command requires local PostgreSQL, Redis and the prerequisites in the [project README](../../../README.md). It uses a mock model. Keep real-model evaluation opt-in and separate from the default suite.

## 8. Evaluate whether the score is useful

1. Build an opt-in `ConfidenceEvaluationTest` using the 16 reference cases in [PromptComparisonTest](../../../src/test/java/com/nl2query/query_engine/benchmark/PromptComparisonTest.java) and the [existing benchmark method](../../benchmarks/prompt-comparison/method.md). Reuse fixtures and result comparison, but exercise the actual provider and scoring code. The current benchmark has its own HTTP client. Disable template reuse and isolate audit and feedback from production.
2. Add reviewed variations covering missing delivery filters, duplicates from joins, salary units, date boundaries, alternative valid SQL, empty answers, business rules and ambiguous requests. Use distinguishing test data so wrong filters or joins cannot easily pass by coincidence. Keep reference SQL outside model prompts.
3. Compare results against reviewed references, including multiplicity, ordering where meaningful, numeric tolerance and truncation. Track correct clarifications, refusals and execution failures separately. Report end-to-end success across all cases and score coverage among eligible successful generations. Never drop unscored cases silently.
4. Compare full-pair joint probability, value-only joint probability, normalized SQL score, weakest binding and low-percentile measures. Segment by model, prompt revision, length, domain and retries. Report counts, accuracy by score band, incorrect high-score examples, accuracy versus coverage, payload size and median and p95 latency. Compute AUROC only with both correct and incorrect examples.
5. Treat the initial set as a feasibility check. Expand it with independently reviewed examples and separate question families across development and held-out sets. Choose any thresholds on development data only. Report uncertainty and inspect confident mistakes on held-out cases. If the signal is flat or unreliable, retain internal diagnostics and defer display.
6. Store the reproducible method and sanitized aggregate results in the benchmark directory. Document configuration, fixture revision, sample counts, exclusions and known limitations. Do not treat missing feedback as approval.

## 9. Delivery, rollback and future decisions

- [ ] **Provider and math.** Review compatibility evidence and fixtures. Merge adapters, calculator and field mapping behind OFF with unit tests.
- [ ] **Observation.** Integrate the successful candidate and audit summary. Verify no public schema, retry, token billing or execution changes in OBSERVE. Enable on one verified deployment and monitor missing scores, provider errors, latency and memory.
- [ ] **Display review.** Compare results against agreed limits. Record audience and retention decisions. Enable DISPLAY only after product review of the benchmark, wording and UI tests. Update the project README with configuration, supported combinations and limitations.
- [ ] **Rollback drill.** Change DISPLAY to OBSERVE to hide reports, or set OFF and restart to stop requesting metadata. Confirm baseline request bodies, successful queries and readable old history. If provider errors rise, switch directly to OFF. No data deletion is necessary.
- [ ] **Re-evaluation.** Repeat probes and evaluation after changes to server version, model, prompt, sampling, schema or mapping algorithm. Version incompatible score definitions.

**Later scope.** Evaluate retrieval relevance, verified business-rule adherence, approved examples and prior failures as independent predictors. A retrieved rule alone is insufficient evidence of compliance. Fit a correctness estimator only with enough reviewed examples, compare against the token-only baseline and check calibration on unseen data using reliability plots and Brier score. Evaluate cached answers separately. A future policy that changes execution must specify which evidence exists before execution, how clarification works and how to monitor missed errors. No v1 score changes validation, execution, authorization, template approval or feedback behavior.
