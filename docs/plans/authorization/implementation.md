# Implementation order and contracts

[Plan overview](README.md) · [Verification and rollout](verification-rollout.md)

Deliver these as separate, reviewable changes. Add no production grants to the demo bootstrap. Introduce a production profile with mandatory policy configuration and a startup check that rejects unrestricted access. Deploy enforcement before opening any production endpoint.

## 1. Establish a trusted principal

1. Configure Spring Security as an OAuth2 resource server for the existing SSO provider. Validate signature, issuer, audience, expiry and tenant. Map the stable issuer and subject to an internal account. Never derive privileges from email, request headers, a role in the prompt or the caller's user ID.
2. Define an immutable RequestPrincipal with subject, tenant, verified role claims, optional employee ID and guest flag. Resolve employee ID server-side. An explicit guest route always selects the fixed guest scope. Unrecognized authenticated roles receive no permissions.
3. Change ChatController, session, history, refinement and feedback endpoints to derive identity from the principal. Reject conflicting legacy user IDs during migration. Scope Redis keys and database lookups by tenant and owner. Prevent retrieval of a parent query by UUID alone. Give guests an opaque server-issued ownership handle or disable all guest history and feedback reads. The literal user ID guest cannot prove ownership.
4. Protect schema sync, diagnostics, policy refresh and audit access separately. Keep Swagger and demo conveniences local. Send anonymous callers of protected routes HTTP 401.

**Exit test.** Forged identities, reused guest IDs and another user's session, query ID or feedback ID cannot expose data. No model call occurs on failure.

## 2. Prepare the PostgreSQL boundary

Use separate identities for knowledge storage, metadata discovery and business execution. The execution login must have no ownership, superuser, BYPASSRLS, DDL, grant administration or broad inherited read privileges. Limit database connectivity and schema usage to the required scopes. Review PUBLIC grants, inherited memberships and default privileges.

- Create non-login roles for approved access profiles. Grant a guest directory role schema usage and SELECT only on employee ID, name and location. Never grant whole-table SELECT to a role that must be denied even one column. Test effective privileges using the actual execution login.
- Map validated claims to one approved role profile with an explicit rule for overlapping roles. Do not merge unrelated tenant permissions. Reject ambiguous mappings. Restrict role switching to approved memberships. Separate pools are preferable for strongly isolated tenants or privilege tiers.
- In QueryExecutor, select the server-owned role on the same transaction-bound business connection that executes the SQL. Use SET LOCAL ROLE with a fixed, validated role mapping, never a user-supplied identifier. Set tenant and employee context using bound values and transaction-local set_config calls. Keep statement timeout, fixed search path, enforced read-only mode and row cap. A rollback or commit must clear all request context.
- Apply RLS to each table with row restrictions. Verify dependent tables too, including adjustments reached through payslips. Missing context must expose zero rows. Test with the application role, including cases where table ownership or inherited privileges could bypass policy. Restrict access to views and functions that could sidestep the intended rules.
- Keep role switching, session configuration, arbitrary functions and multi-statement SQL outside generated SQL. Treat SQLSTATE 42501 as a terminal authorization error. Never feed raw database messages into a retry prompt.

**Exit test.** Independently run direct SELECT, filter, aggregate, ORDER BY and subquery checks as each role. A guest cannot infer pay by filtering on it. Verify transaction cleanup with a pool of size one.

## 3. Add versioned policy storage

Use additive migrations in the knowledge database. Retain schema_catalog, column_catalog, schema_relationship, schema_alias, business_metric, schema_version and policy_version. UUIDs for tables and columns can change on each publication. Store rules against stable database and qualified object identities, then resolve them to the active catalog IDs. Renames, dropped and recreated objects and changed types require review before carrying a grant forward.

| Proposed relation | Key and important fields | Purpose |
| --- | --- | --- |
| role_mapping | tenant, issuer, external role, profile, database role, enabled | Trusted role selection |
| discovery_policy | data source, schema pattern, classification, publication mode | Keep new objects pending until approved |
| resource_policy | profile, qualified resource, action, allow or deny, row scope, policy version | Explicit business restrictions and derived metrics |
| effective_column_access | schema version, policy version, tenant, profile, table ID, column ID, can read | Indexed snapshot of effective access |
| authorization_audit | event ID, query ID, subject reference, timestamp, decision, reason, versions, phase | Trace allow, deny, clarification and stale-policy outcomes |

1. Add a PermissionSynchronizationService. Bulk-read schema USAGE and effective SELECT privileges, including access granted through memberships. Use has_column_privilege for columns. Table-level SELECT alone misses column-only grants. A column grant cannot substitute for a row policy.
2. Intersect database privileges, publication rules, classification restrictions and explicit denials. Keep an internal metadata inventory separate from the queryable projection. Change the demo publication defaults in SchemaSynchronizationService before enabling enforcement. Do not mark new columns or relationships automatically approved.
3. Stage a complete snapshot for one schema version, validate counts and dependencies, lock publication, then atomically switch the active policy version. Rebuild if the schema changed mid-refresh. Persist a fingerprint covering grants, roles, memberships, row-policy definitions and business restrictions. A grant change does not automatically increment policy_version.
4. Refresh after managed permission changes and reconcile external DBA changes on a defined schedule. Invalidate caches on every instance through a version notification plus a periodic version check. For urgent revocation, block the scope and revoke in PostgreSQL immediately. Require current authoritative versions before model calls and execution. Refuse stale or unavailable decisions. Define a measurable revocation deadline before launch.
5. Do not embed permission snapshots. A role-only change can reuse unchanged private schema vectors when classification permits. Prevent restricted metadata from reaching an external embedding provider during ingestion. Use approved sanitized chunks or a trusted internal model for private inventory.

**Exit test.** Removing a grant invalidates access on two running instances without deployment. Newly discovered payroll data stays hidden until publication.

## 4. Resolve intent and authorize locally

Add EntityResolutionService and AuthorizationService. Pass a decision containing outcome, approved resources, operation, versions, permission scope and a safe reason code. Retain the original question only under the audit retention policy.

- Resolve verified aliases, column names, multiword terms, entities and metric dependencies locally. Keep an internal registry of restricted concepts for recognizing denials. The client must never receive that registry. Extend the employee parser for salary comparisons and rankings. Include projection, filters, joins, sorting, grouping, aggregates, limits and implicit fields.
- For refinements, first verify ownership and reauthorize the parent's dependencies. Resolve the full effective request, including earlier corrections. “Sort them by earnings” must recheck salary. Do not send old SQL, cached examples or session contents to a provider until reauthorized. Redact or suppress historical results after revocation.
- Insert the decision in ChatOrchestrator after local intent screening and before embeddings.question, cache.search, retrieval or generation. Apply it to guest, signed-in, refined and feedback-indexing flows. Treat a mixed allowed and denied request as denied, unless the user explicitly chooses a permissible alternative.
- Return 403 ACCESS_DENIED with “You don't have permission to access the requested information.” Include a query ID. Avoid disclosing the existence of hidden columns. Return 422 CLARIFICATION_REQUIRED for unresolved requests and 503 POLICY_UNAVAILABLE when policy cannot be verified. Record denials separately or migrate the query_history status constraint before introducing a new status.
- A denied request must have zero embedding, similarity-search, generation, query execution and retry calls. Audit storage and local policy checks are allowed.

**Exit test.** “List employees”, “list employees above one lakh”, “highest paid staff” and “sort them by earnings” exercise independent, indirect and follow-up decisions under multiple roles.

## 5. Constrain retrieval, templates and validation

Build an immutable AuthorizedSchemaContext by filtering SchemaCatalogRepository.Access. Pass it explicitly across modules. Remove disallowed columns, tables without readable fields, hidden primary keys, joins missing either endpoint and metrics with unavailable inputs. Authorize row-count operations separately when they can reveal restricted data.

| Component | Change |
| --- | --- |
| QueryContextRetriever | Apply policy filters before ranking and LIMIT, then expand only permitted edges. Recheck example SQL, ownership and parameter metadata. |
| SqlPromptBuilder | Use the authorized projection only. Audit fixed system examples, employee canonical SQL, percentage formulas and prior corrections for hidden references. |
| SqlTemplateCache | Scope both exact and semantic lookup, candidate diagnostics and acceptance tasks. Bind fresh parameters and revalidate the resulting statement. |
| SqlValidator | Walk every referenced field, including nested WHERE, joins, metric expressions, groups, ordering and aggregate inputs. Distinguish forbidden resources from repairable syntax failures. |
| ChatOrchestrator | Recheck versions on every attempt and immediately before execution. Discard candidates when permissions change. Do not retry a denied request. |
| FeedbackService and QueryAuditService | Reauthorize before embedding, publishing, reading or refining an accepted query. Do not expose restricted SQL through diagnostics or audit APIs. |

Key the catalog cache by data source and schema version. Key authorization snapshots by tenant, effective profile, schema and policy versions. Key templates by that scope plus model version and query signature. Include row scope and subject wherever visibility varies per user. Partition question embeddings across trust boundaries. Share no business result rows until a separately reviewed cache design exists. Never rely on cache expiry alone for revocation.

**Exit test.** An approved HR salary template cannot be retrieved, inspected, reused or refined by guests. The executor still blocks it if upstream checks are bypassed in a test.

## References

- [PostgreSQL privileges and column grants](https://www.postgresql.org/docs/current/sql-grant.html)
- [PostgreSQL privilege inspection](https://www.postgresql.org/docs/current/functions-info.html)
- [Transaction-scoped roles](https://www.postgresql.org/docs/current/sql-set-role.html)
- [PostgreSQL row security](https://www.postgresql.org/docs/current/ddl-rowsecurity.html)
- [OWASP Authorization Cheat Sheet](https://cheatsheetseries.owasp.org/cheatsheets/Authorization_Cheat_Sheet.html)
