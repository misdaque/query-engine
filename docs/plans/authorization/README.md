# Authorization before model calls

**Status — proposed.** The demo deliberately gives every caller the same access to the business catalog. This plan is for a later production release. No identity provider, roles, grants, background jobs or access restrictions are enabled by these documents.

1. [Implementation order and contracts](implementation.md) covers the changes to the Spring modules, PostgreSQL and cache keys.
2. [Verification and rollout](verification-rollout.md) defines the acceptance tests, deployment gates and incident response.

## Decision

Keep physical discovery dynamic. Let the identity provider establish who is calling, PostgreSQL enforce the maximum readable data, and the application narrow that scope before retrieval. A new database object can be discovered without becoming available to a user. No physical table list belongs in Java.

**Acceptance case.** A guest asks “Show employees earning more than one lakh”. Salary is a dependency even though the response would display only names. The application must return HTTP 403 without calling the question embedder, vector search, SQL generator or business query executor. An authorized HR manager may ask the same question. A subsequent guest must still be denied even if the manager approved the generated SQL for reuse.

## Boundary between demo and production

| Concern | Current demo | Production target |
| --- | --- | --- |
| Identity | Guest or caller-supplied user ID and Redis session | Verified subject and tenant, or an explicit guest principal |
| Discovery | Readable business tables and columns on manual sync | Internal inventory plus explicit publication policy |
| Role assignment | Shared business datasource | Server-selected database role per transaction, or separate low-privilege pools |
| Question screening | IntentGuard and employee parser | Intent guard, local entity resolution and permission decision |
| Reuse | Schema, policy, model and employee signature | Also isolate by tenant, effective permissions and row scope |
| Validation | Restricted SQL grammar checked against selected catalog | Same grammar checked against current authorized metadata on every path |
| Errors | Input, generation and execution errors | Distinguish denial, unresolved intent and unavailable policy |

## Request flow

```mermaid
flowchart TD
    A[Resolve trusted principal] --> B[Check session and parent ownership]
    B --> C[Resolve complete request locally]
    C --> D{Authorize dependencies}
    D -->|Denied| E[403 and audit]
    D -->|Unknown| F[422 clarification]
    D -->|Policy unavailable| G[503 without model calls]
    D -->|Allowed| H[Build authorized context]
    H --> I{Scoped template hit}
    I -->|Yes| J[Bind fresh parameters]
    I -->|No| K[Retrieve permitted schema and examples]
    K --> L[Generate candidate SQL]
    L --> M[Validate AST and current scope]
    J --> M
    M -->|Allowed| N[Read-only transaction with database role]
    M -->|Forbidden| E
    M -->|Correctable grammar error| O[Bounded correction]
    O --> L
```

## Proposed initial policy

Business owners must confirm this example matrix before granting access. Guest access is optional. Privileged admin routes require a separate administrative permission.

| Resource | Guest | Employee | HR manager | Payroll manager |
| --- | --- | --- | --- | --- |
| Directory ID, name, location | Read | Read | Read | Read |
| Salary and salary-derived filters | Deny | Deny | Read | Read |
| Leave and attendance | Deny | Own rows | HR scope | Deny |
| Payslips and adjustments | Deny | Own rows | Deny | Payroll scope |
| Newly discovered resources | Pending | Pending | Pending | Pending |

Treat compensation as a business capability. A restriction on salary also needs a decision for base pay, payslips, derived metrics, rankings and indirect inferences. Avoid a global ban on a word such as “salary” when the user is authorized or the request is ambiguous.

## Design constraints

- Deny unapproved access by default. A verified session is insufficient evidence of a role.
- Every allowed query must pass database checks even when the classifier makes a mistake.
- Free text cannot guarantee complete preflight detection. For a strict zero-model guarantee, admit only locally resolved intents with known dependencies. Ask the user to clarify other requests without echoing hidden names. Measure clarification rates before widening coverage.
- Keep demo data synthetic. Never point the unrestricted demo profile at production. A production outage must not activate demo access.
- Preserve the guest question format, three-correction budget, schema version checks and read-only execution limits. Production authentication changes the source of identity.
