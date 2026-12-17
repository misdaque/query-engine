# Verification and rollout

[Plan overview](README.md) · [Implementation contracts](implementation.md)

## Test layers

1. Use unit tests for claim mapping, local entity resolution, policy intersection, scope hashing and terminal denials. Spy on provider, cache and executor interfaces. Assert invocation counts at the boundary.
2. Use disposable PostgreSQL databases with non-owner runtime credentials and real grants. Keep synthetic rows for two tenants and two employees with different salaries. Give two profiles deliberately conflicting access. Verify privilege inspection and actual execution agree. Use fixed vectors and scripted SQL responses.
3. Run API tests for guest, SSO, sessions, parent queries, feedback, history, schema administration and diagnostics. Capture sanitized provider payloads in tests. Check that hidden field names and values do not appear in instructions, examples, retries or corrections.
4. Run two stateless instances sharing Redis and the same catalogs. Revoke access mid-request, drop an invalidation message, rotate an SSO key, change a foreign key and simulate an unavailable policy store. Verify both instances fail closed.

## Release checklist

| Test | Expected outcome |
| --- | --- |
| Invalid token or user ID spoofing | 401 or ownership denial before retrieval |
| Guest asks for names and location | Only permitted columns in the prompt and result |
| Guest asks for salary, average pay, highest earner, salary filter or ordering | 403, one audit decision, zero embedding or generation calls |
| Ambiguous reference with unresolved dependencies | Local clarification without model calls |
| Employee asks for a colleague's payslip or adjustment | Denied or no rows according to the approved policy |
| HR manager approves a query and guest repeats it | No visible candidate, example, cached SQL or result |
| User loses HR role and refines a previous salary query | Parent reauthorized, no old SQL disclosed |
| Model invents an unauthorized subquery after an allowed question | Terminal denial, no execution or repair call |
| Correctable syntax error for permitted data | Existing initial attempt plus at most three corrections |
| Policy revoked between validation and execution | Stale request aborted or PostgreSQL denies the read |
| Reuse a single pooled connection after success, exception, timeout and cancellation | No prior role or employee context survives |
| New table, salary-like column or inferred alias appears | Pending publication, invisible until reviewed |
| Explicit schema sync fails halfway | No partially active schema or policy pair |
| Policy service or permissions snapshot is unavailable | 503, no fallback to unrestricted access |
| User accesses another subject's history, feedback or session | No metadata or records disclosed |
| Unknown schema or unsupported SQL syntax | Existing read-only validator remains effective |

## Deployment sequence

- **Prepare.** Inventory current roles, PUBLIC privileges, functions, schemas, aliases, sensitive columns and inherited grants. Obtain a reviewed access matrix, guest policy, model-data boundary, audit retention rule and revocation deadline. Keep credentials outside Git.
- **Migrate.** Apply additive knowledge migrations and restricted business roles in staging. Backfill stable mappings. Verify scope completeness and rollback scripts. Protect all administrative routes before testing non-admin users.
- **Shadow test.** Compare old and new decisions offline on approved synthetic or redacted requests. Do not send a shadow-denied prompt to a provider. Map false positives to missing aliases or ambiguous intent rules. Require zero unauthorized disclosure in the test corpus.
- **Canary.** Enable production enforcement first for internal test accounts. Begin with cold permission caches. Test both allowed and denied requests after warming caches and changing policy. Expand one tenant or profile at a time.
- **Operate.** Alert on any post-denial model call, authorization bypass test failure, stale policy, failed refresh or unexpected privilege mismatch. Record decisions, reason codes, version pairs and stage latency. Exclude raw prompts, tokens, bound values and result rows from operational logs.
- **Rollback.** Disable affected endpoints or return policy unavailable. Revoke suspect database grants, invalidate all affected caches and stop publication jobs. Roll back only to a release that enforces a verified policy. Never restore a previously revoked grant by reactivating an old snapshot. Reconcile permissions and rerun the failure cases before reopening.

## Performance evaluation

Test a representative schema with at least 1,000 tables and a mix of accessible, denied and ambiguous requests. Measure discovery, catalog publication and request-time authorization separately. Track p50/p95/p99 latency, provider calls per request, policy snapshot size, pool utilization, stale-policy incidents, cache hit rates and access-revocation propagation time. Compare observed peak throughput with the 1,000 QPS design target. Count savings only for calls that would have occurred without the early decision. Keep the cost and throughput figures as measured results, separate from planning assumptions.
