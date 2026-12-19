# Let users choose the SQL generation model

**Status — proposed for a future release.** A user can choose a model in the chat composer. Each question carries that choice to the server. The server controls which models users can select and how to call them.

**Acceptance scenario.** Open two chats. Select Qwen 7B in one and Qwen 14B in the other. Turn off **Reuse saved queries** and submit the same question in both chats. Each answer and its audit record should identify the model that generated its SQL, including every retry. Approve one answer with five stars. With reuse enabled, ask the identical standalone question from the other chat. Expect a cache hit and zero SQL generation calls.

## Proposed product decisions

- A new chat starts with the server default. Each open chat remembers its own selection for the lifetime of the page. Switching users starts a new chat. Persistence across browser reloads or devices can be decided separately.
- Capture the model when the user presses **Send**. Changes affect subsequent requests, including follow-ups. A refinement uses the selected model even if the parent used another one.
- Offer models explicitly configured by the operator. A listed model may be unloaded or temporarily offline. Listing the catalog must never trigger inference, downloads or warm-up. For the first rollout, confirm that the operator has installed each advertised tag.
- Model selection applies to SQL generation. The server controls embedding and separate explanation models. Inline explanations follow the selected generator's response format.
- A selection error or provider outage must be visible. Require an explicit user choice to switch to another model after a failure.

## 1. Configure the catalog

Today `nl2sql.generation` supplies one model, currently `qwen2.5-coder:14b` before environment overrides. Preserve its existing property names, environment variables and legacy provider fallbacks. Reserve the ID `default` for its effective configuration. Derive its display label from the effective model tag so an environment override cannot leave a stale label.

Add an optional, independently bound `nl2sql.generation-models` list in the config module. This example shows the proposed addition to the existing configuration.

```yaml
nl2sql:
  generation-models:
    - id: qwen-coder-7b
      label: Qwen 2.5 Coder 7B
      model: qwen2.5-coder:7b
      profile: STRUCTURED_JSON
      timeout: 120s
```

1. Require a stable, unique ID matching `[a-z0-9][a-z0-9_-]{0,63}`, a nonempty label and a model tag. Reject reserved IDs and duplicate IDs at startup. Preserve configured display order, with the default first.
2. Resolve each entry into the existing `QueryEngineProperties.Generation` type. Inherit omitted profile, token limit, temperature and timeout from the default. Use nullable override fields so explicit zero temperature survives binding.
3. Treat provider, URL and credentials as one connection. Inherit the entire default connection when omitted. For a different connection require an explicit provider and URL, source its own key from server configuration and apply that provider's credential requirements. Never forward the default key to an overridden host.
4. Validate additional entries through the registered generation factory and existing generation constraints. Identify invalid entries by ID and field name in errors. Keep the existing single-model startup and diagnostics behavior when no list is configured.
5. Apply catalog changes on application restart. Switching among configured entries requires only a request. The embedding identity and schema index are independent of this setting.

## 2. Assemble one generator per selection

| Existing component | Planned change |
| --- | --- |
| `model/ModelProviderRegistry` | Continue resolving factories by protocol and capability. Several model IDs can share one protocol. |
| `model/ModelConfiguration` | Use `textProvider(Generation)` to create each additional metered provider once. Reuse the existing default provider bean and its HTTP client. |
| `generation/GenerationConfiguration` | Extract the existing profile switch into a factory method accepting the effective profile. Pair each provider with the matching strategy. |
| `generation/LlmSqlGenerator` | Reuse its constructor and existing prompt, parsing and correction logic for each catalog entry. |
| New `generation/GenerationCatalog` | Hold immutable entries indexed by ID. Expose a public list of safe descriptors and a resolver for a single selected generator. |
| `chat/ChatOrchestrator` | Resolve once per request and pass the selected entry through generation, retries and audit. |

Keep the default `SqlGenerator` bean for existing injection points. Build additional generators as catalog entries to avoid ambiguous Spring beans. The catalog can depend on the default generator, provider factory and strategy factory. The default generator must be constructible independently of the catalog.

For `STRUCTURED_JSON`, use the existing structured prompt builder and parser. For `GENERIC_SQL` and `SQLCODER`, use the correct raw prompt, prefix, stop sequences and parser. Preserve the configured context budget and SQL validation for every profile. Raw SQL profiles with inline explanations use the existing SQL-derived explanation fallback.

Keep the selected entry and token recorder local to the request. Shared entries hold immutable configuration and reusable clients. Avoid mutable current-model fields on Spring services.

## 3. Define the HTTP contract

Add `GET /api/v1/generation-models` alongside the chat endpoints under the same application profile. Return a dedicated response type with only IDs and display labels. Example with the current default and the proposed additional model follows.

```json
{
  "defaultId": "default",
  "models": [
    {"id": "default", "label": "qwen2.5-coder:14b"},
    {"id": "qwen-coder-7b", "label": "Qwen 2.5 Coder 7B"}
  ]
}
```

Add optional `generationModelId` to `ChatController.Question`, `Request` and `Refinement`. Document the field and catalog endpoint in OpenAPI. Keep the current session, question and correction fields.

| Route | When to send the selection |
| --- | --- |
| `POST /api/v1/chat/query/guest` | Every standalone guest question |
| `POST /api/v1/chat/query` | Every session question, including a clarification resubmitted as a new question |
| `POST /api/v1/queries/{queryId}/refine` | Every correction, together with the selected parent and session |

Example guest request for a direct model comparison:

```json
{
  "question": "List all the students who got more than 80 marks in all the subjects",
  "generationModelId": "qwen-coder-7b",
  "readSemanticCache": false
}
```

- Omitted or JSON null selects `default`. Existing clients can keep sending their current payloads.
- Reject blank, malformed, unknown or removed IDs with HTTP 400 and a stable `INVALID_GENERATION_MODEL` code. Use the existing error envelope and a message such as “Choose an available SQL model and try again.”
- Resolve the ID before writing session messages, starting an execution or invoking a model. Apply the same validation on a potential cache hit. Preserve session and parent ownership checks.
- Accept only server-defined IDs for routing. Keep connection details, credentials, prompt settings and model limits server-side. If model access becomes role-specific, apply the same eligibility check to listing and resolution. See the [authorization plan](../authorization/README.md).
- Keep `GET /api/v1/diagnostics` compatible. Its generation fields describe the server default. The catalog endpoint supplies the choices and each query response supplies its own selection.

## 4. Execute and account for the request

Resolve a single immutable selection before entering the query workflow. Carry it through `ask`, `askAsGuest`, `process`, `run` and `generateAndExecute`, preferably via the existing per-query trace where appropriate. Keep overloads that delegate to the default for existing Java callers.

| Scenario | Expected behavior |
| --- | --- |
| Reuse on, exact hit | Execute the validated approved SQL. Skip question embedding and SQL generation. |
| Reuse on, direct parameter match | Bind the incoming values and execute the approved SQL. Preserve `PARAMETER_MATCH` and skip SQL generation. |
| Reuse on, semantic hit | Use the existing embedding and candidate checks. Execute the rebound query and skip SQL generation. |
| Reuse on, miss or conflicting approvals | Generate with the selected entry using the existing validated context. |
| Reuse off at client or server | Bypass saved SQL and examples. Use the selected generator. The question vector cache can still serve embeddings. |
| Refinement | Use the selected generator with the existing correction context. Preserve the existing refinement rules. |
| Correctable failure | Use the same provider, profile and model on every attempt within the existing retry budget. |
| Timeout, refusal or unavailable provider | Keep existing stop rules and error mapping. Preserve known usage and let the user retry or change the selection. |

Keep the SQL generation model out of the cache identity. Five-star approvals remain reusable across users and generation models under the current schema, policy, embedding and validation checks. Running a comparison requires disabling reuse. A separate explanation provider can still consume tokens on a SQL cache hit.

### Diagnostics and stored history

- Add a nullable `generationModelId` to the stored `QueryDiagnostics` snapshot and live diagnostics map. Store the resolved ID, including `default` when omitted. Include the resolved model tag and profile so later catalog edits cannot relabel historical selections.
- In `ChatOrchestrator`, replace the global `settings.generation().model()` used for successful generated SQL with the selected entry's tag. Preserve null `llm_model_version` for SQL cache hits.
- Use `tokenUsage.calls` with operation `SQL_GENERATION` for actual invocation counts, providers and model tags. A selected model can have zero calls after a cache hit, intent rejection or prompt construction failure. Keep missing counts unknown.
- Save the snapshot through the existing success and failure paths in `QueryAuditService`. Use the existing `query_signature` JSON and verify older entries deserialize with absent fields. Keep cached approval signatures independent of selection metadata.
- Confirm the response, error envelope and history endpoint agree for the same query ID. Keep credentials, endpoint URLs and raw provider payloads out of these responses.

## 5. Add the chat selector

1. Replace the static `#model` label in `static/index.html` with an accessible native select labeled **SQL generation model**. Preserve the composer layout, keyboard navigation, mobile sizing and dark theme in `chat.css`.
2. In `chat.js`, fetch the catalog on page load. Remove the hard-coded 7B display mapping and prevent the diagnostics refresh from overwriting a user's selection. For a single entry show its label without an unnecessary menu.
3. Initialize each chat with the default ID in `newChat`. Restore its choice in `openChat`. Changing the selector updates only that chat.
4. In `submit`, copy the selected ID onto the turn before any asynchronous session creation. In `run`, send the captured ID on all three routes. Render past answers from their recorded diagnostics, including after changing chats or models.
5. Show the generation model beside generated answers. On cache hits show the existing cache source and token details. Avoid attributing cached SQL to a generator that never ran.
6. If catalog loading fails, offer retry and allow the server default for a new chat. If an explicit choice disappears, preserve the draft, refresh the catalog and require reselection before resubmission. Keep a failed question available for editing.

## 6. Verification and rollout

Use mocked providers, local HTTP fixtures and the project's disposable database integration suite. The automated tests should never load a local 14B model.

| Test area | Required assertions |
| --- | --- |
| Configuration and catalog | Legacy configuration exposes one default. Overrides and inheritance work. Duplicate IDs, missing credentials and unsupported protocols fail clearly. Serialized descriptors contain only public fields. |
| API | All three routes accept explicit and omitted selections. Invalid IDs return 400 before model calls or session writes. Session and parent checks still apply. |
| Adapter and strategy pairing | Send one structured and one raw request through independent HTTP fixtures. Verify model tags, request formats, parser behavior and credentials at each endpoint. |
| Isolation and retries | Interleave two users selecting different models. Force one retry and verify both attempts, token counts and audit tags stay with that user. |
| Cache | Approve the 70-mark query on one model. Replay from another user and model, then change 70 to 80. Verify source, rows, bindings and zero SQL calls. Disable reuse and verify the selected model receives the request. |
| Failures and history | Cover timeout, malformed response, exhausted retries, separate explanations, missing usage and historical JSON without model fields. Verify the server never silently changes models. |
| Browser | Check chat switching, switching during a pending response, guest mode, refinements, stale choices, catalog errors, single-model mode and a narrow viewport. |

Extend `IndependentModelsTest`, `GuestQueryTest`, `QueryTokenUsageTest`, `SqlGenerationRetryTest` and `DemoIntegrationTest` where they already exercise these paths. Keep Spring Modulith boundary checks in the normal suite. Run `./mvnw test` and then `./db/verify.sh` with local PostgreSQL and Redis.

**Release sequence**

1. Deploy the catalog and optional API field with the current default alone. Verify a legacy client, generated answer, cache hit and saved history.
2. Deploy the selector. Add the second configured model in a controlled environment. Verify the catalog lists both entries without initiating inference.
3. For an optional live smoke test, run one short standalone question per model sequentially with reuse off. Check the actual model tags, elapsed time and usage. On a memory-constrained machine, avoid simultaneous live requests and allow for model load time.
4. Enable both choices for users after the acceptance scenario passes. Document the new configuration, API field and comparison workflow in the project README during implementation.

**Rollback.** Remove the optional list and restart to restore the single default. Clients holding a removed ID should refresh the catalog and ask for a new choice. Preserve history and approved templates. Verify the previous build can read the added JSON fields before rolling back the application binary.
