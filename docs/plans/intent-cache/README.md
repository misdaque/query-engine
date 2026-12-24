# Exact intent decision cache

**Proposed only.** Today DecisionIntentGuard calls IntentClassifier for every request that passes the local screen. There is no lookup, write, coalescing or intent-cache setting. SQL template reuse and question embeddings have separate lifecycles.

## Decide whether to build it

First measure uncached calls per request, exact repeats within candidate TTLs, provider errors and throttling, p50/p95/p99 latency and classification errors on approved synthetic or redacted fixtures. Include paraphrases, mixed reads and changes, ambiguous follow-ups, quoted values, greetings and instructions embedded in text. Review false READs separately. A cache repeats model errors. Resolve quality issues before enabling reuse.

Estimate provider demand as eligible requests per second × (1 − measured hit fraction), including per-instance cold starts. Compare against minute and daily quotas and peak bursts. At 1,000 eligible requests/s and a 20 requests/minute limit, at most one in 3,000 requests can miss even before daily limits. Do not rely on a cache to make a free endpoint production-ready.

## Proposed implementation

1. Decorate IntentClassifier at the marked call in DecisionIntentGuard. Always run local screening first. Keep per-request auditing, the current threshold, response messages, template checks, access resolution and SQL validation outside the cache. A hit must never authorize SQL.
2. Use a versioned, length-delimited identity over the exact UTF-8 prepared request, request kind, selected parent context, provider, endpoint, pinned model revision, instructions and criteria revision, threshold and policy version. Include effective access scope and catalog version for isolation. Pass any missing scope explicitly from orchestration before enabling reuse. Bypass if identity is unavailable. Never include credentials. Preserve case, punctuation, numbers, whitespace and negation. No vector or fuzzy matching.
3. Store a keyed digest as the key and only a validated label, probability and expiration as the value. Keep raw text, SQL, rows and secrets out of entries, logs and metric labels. Begin with high-confidence READ decisions only after evaluation. Never store uncertain, malformed, rejected, timed-out, rate-limited or failed outcomes. Re-evaluate thresholds on hits. Invalidate through identity changes, explicit purge and expiry. Disable reuse for unversioned model changes until a revision can be assigned.
4. Start with bounded per-instance Caffeine and an independent default-off switch. Trial 10,000 entries and 5 minutes after write as hypotheses. Measure heap impact and eviction before selecting limits. Bound concurrent loads and wait times. Coalesce identical requests only within the same scope. Charge provider usage only to the loader. Remove failed loads immediately. Cache errors fall through to fresh classification, and provider failure still returns 503. Consider shared Redis only if cross-instance duplication warrants it.
5. Record disabled, bypass, hit, miss, load failure and eviction counts separately from SQL cache diagnostics. Preserve per-request INTENT diagnostics, with zero provider attempts for a hit. Keep the SQL reuse toggle independent.

## Verification and rollout

- Use a fake clock and mock classifier. Assert one call on an identical warm repeat, new calls after expiry, eviction or identity changes, and no reuse for different parent questions, access scopes, negation or numeric values.
- Test concurrent identical and distinct inputs, failed loaders, traffic spikes, provider recovery, permission changes, rolling upgrades and two instances with independent cold caches. Verify rejection resets and downstream safety checks on every path.
- Compare disabled and enabled runs with 100, 1,000 and 1,500+ table fixtures. Measure memory, provider calls, latency percentiles, errors and DB work. Expect no new catalog scans. Verify unchanged decisions with deterministic fixtures and evaluate live drift only with explicit authorization.
- Canary behind the switch after reviewing accuracy and quota headroom. Stop on any cross-scope reuse, stale policy, validation bypass or unexplained increase in false READs. Roll back by disabling the decorator and clearing entries across instances. Keep the uncached provider capacity and failure policy explicit.
