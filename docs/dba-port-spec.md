# AI-DBA → Telemune VCC Portal: port specification

Read this fully before writing code. It is written for a Claude Code session working in
**TelemuneAIPortal**, and for the developer reviewing it.

Source project: `/home/Ashutosh/Development/DBAgent` (the "DBAgent" repo).
**`DBAgent/central/central_brain.py` is the source of truth.** When this document and that file
disagree, the Python wins and this document is the bug. Reproduce behaviour; do not reinterpret it.

## 1. What is being moved, and what is not

| Part (in DBAgent) | Moves? | Where it ends up |
|---|---|---|
| `central/central_brain.py` — rules engine, authority gate, guardrails, approvals, signing, dispatch | **Yes, ported to Java** | `vcc-database-tool`, package `com.telemune.tool.database.dba` |
| `ui/` — AI-DBA console (React 18) | **Yes, rebuilt** | `telemune-vcc-portal`, route `/dba` (a read-only version already exists) |
| `agent/DbaLocalAgent.java` — collector + command executor | **No** | Stays on each DB server (.10 / .11). It must remain **Java 8**, one file, two external jars. |
| Tier-2 LLM diagnosis | **Optional, see §6** | Never inside `vcc-database-tool` |

Already done (read-only): `GET /api/dba/state`, `DbaTools` (2 read-only `@Tool`s), the `/dba` page.
Everything below is what remains. Do it in the phases of §9, one phase at a time.

## 2. Safety invariants — must hold in the Java port

These are the reason the system is allowed to touch production. If a change would weaken one,
stop and tell the human.

1. **The LLM proposes; it never executes.** Execution authority lives only in the deterministic
   authority gate. A failed, slow or unparseable LLM answer must fail safe to
   `risk=HIGH, recommended_action=null`. The LLM may **raise** a risk, never lower it.
2. **Nothing that executes, approves or rejects may be an `@Tool` method.** `vcc-database-tool`
   is an MCP tool server the LLM calls. All write paths are plain REST controllers behind
   authentication (§5). `DbaTools` stays read-only forever.
3. **HIGH-risk actions never auto-execute**, in any mode: schema changes, `read_only` flips,
   failover, replica rebuild, skip-one-transaction.
4. **Guardrails run before every dispatch AND again at approval time** (state changes between
   proposal and approval). They block on: target `read_only` for data writes (split-brain),
   replication lag > 10 s, stopped replication, `Threads_running` > 30. Replication-plane
   commands and read-only diagnostics are exempt from the lag/health checks (otherwise a repair
   could never run on the fault it repairs) — copy `guardrails_pass()` exactly.
5. **`SHADOW` mode never dispatches.** It only logs intent. This is also the kill switch.
6. **The agent command server binds to 127.0.0.1 only.** The brain reaches it through an SSH
   tunnel. Never expose it.
7. **The agent's command allow-list is the last line of defence.** Never add a command that runs
   a raw shell string. The Java brain only ever sends a command type the agent already accepts.
8. **HMAC canonicalization is a byte-for-byte contract** with the agents (§4).
9. **Least privilege** for the agents' DB user (read-only, `REPLICATION CLIENT`, `PROCESS`,
   `SELECT` on `information_schema`/`sys`).

## 3. Behaviour to reproduce

Authoritative reading list in `central_brain.py`: `Settings`, `classify_replication_error`,
`evaluate_rules`, `guardrails_pass`, `effective_risk`, `handle_action`, `run_action`
(console), `approve` (HITL), `proposal_suppressed`, `maintenance_active`, `skip_budget_remaining`,
`repair_budget_remaining`, `get_state`.

### 3.1 Telemetry ingest — `POST /api/v1/metrics`
Agents POST every `COLLECT_INTERVAL_SECONDS` (60 in production). Payload model
`MetricsPayload`: `agent_id, site_id, node_role, read_only, collected_at, replication[],
global_status, disk, locks, tables[], telemetry_errors[]`. The brain must: run the rules,
audit-log what it found, detect new/cleared anomalies, drop stale pending approvals, compute
queries/sec as the delta of `Questions` between consecutive samples (null on counter reset),
and keep the latest picture per agent. A node silent for > 180 s is `stale`.

### 3.2 Tier-1 rules — `evaluate_rules`
Codes: `REPL_STOPPED`, `REPL_LAG`, `REPLICA_NOT_CONFIGURED`, `THREADS_HIGH`, `TABLE_LOCKED`,
`TABLE_CORRUPT`, `TABLE_BLOAT`, `TELEMETRY_BLIND`.

Thresholds: replication lag warn **120 s**; threads running warn **80**; bloat ratio **0.30**
and ignore tables under **100 MB**; guardrail lag **10 s**; guardrail threads **30**.

Replication error classification (SQL thread, by `last_sql_errno`):

| Class | errnos | Offered action | Risk |
|---|---|---|---|
| none | 0 / absent | `REPLICATION_START` | LOW |
| skippable | 1062, 1032 | `REPLICATION_SKIP_ONE` (needs `expect_errno`) | HIGH |
| never skip | 1146, 1050, 1051, 1054, 1049, 1091 | `REPLICATION_STATUS` (escalate) | HIGH |
| repairable | 1194, 1195, 1034, 126, 145 | `REPAIR_AND_RESUME_REPLICATION` | LOW on a read-only replica, MEDIUM on a writer |
| unknown | anything else | `REPLICATION_STATUS` (escalate) | HIGH |

**Checked first, before the table above:** `last_io_errno == 1236` with IO thread not `Yes`
means the master purged binlogs the replica needs. A plain START can never recover it. Offer
`REBUILD_REPLICA` (HIGH) only if the agent is in `REBUILDABLE_AGENTS`; otherwise offer
`REPLICATION_STATUS` with an explanation. This was a real bug: the SQL-only classifier called it
"a clean START is lossless".

Budgets: max **5** skips/hour and **3** repairs/hour per channel/table; when exhausted, stop
offering the fix and say the fault is structural.

### 3.3 Authority gate — `handle_action`
By `OPERATING_MODE`:
- `SHADOW`: log `SHADOW_INTENT`, return. Never execute, never notify.
- `SANDBOX`: auto-eligible. `AUTONOMOUS`: auto-eligible only if the **deterministic** gate risk
  is LOW. `HITL`: never auto, always a pending approval.
- Suppress an identical proposal inside `PROPOSAL_BACKOFF_SECONDS` (300).
- Auto path: maintenance flag file holds execution; then guardrails; then sign + dispatch; audit
  every outcome including `DISPATCH_FAILED`.
- HITL path: create a pending entry (id, metrics, action, diagnosis, `source_code`,
  `created_at`).

Prefer the Tier-1 `REBUILD_REPLICA` over whatever the LLM recommends (the LLM tends to suggest
START for error 1236). A node with **no** open anomalies has all its pending approvals cleared
(`HITL_AUTO_CLEARED`); otherwise LLM-originated cards (no `source_code`) pile up forever.

### 3.4 Console and approval API
Keep the same JSON shapes so the existing UI and the new `/dba` page keep working:
`GET /api/v1/state` → `{mode, generated_at, nodes[], pending[], ui_actions{}, activity[]}`;
`POST /api/v1/action {agent_id, command_type, params, operator}`;
`POST /api/v1/approve {action_id, decision: approve|reject, approver}`.
`run_action` only accepts command types listed in `UI_ACTIONS`, re-runs `guardrails_pass` with
an operator, then signs and dispatches. `approve` re-runs the guardrails against **live** state.
In the Java port these live under `/api/dba/...` (§5).

### 3.5 Command set the agent accepts (`CommandExecutor.execute`)
`REPAIR_TABLE, OPTIMIZE_TABLE, COLLECT_THREAD_DUMP, PT_ARCHIVER, CHECK_TABLE, REPLICATION_STATUS,
REPLICATION_START, REPLICATION_STOP, REPLICATION_SKIP_ONE, REPAIR_AND_RESUME_REPLICATION,
PROVISION_REPLICA, REBUILD_REPLICA, JOB_STATUS, KILL_CONNECTION`.
`REBUILD_REPLICA` additionally needs `provision.allowed=true` **on the agent** and the agent in
the brain's `REBUILDABLE_AGENTS`; both, or nothing happens. It overwrites the replica's data
from the master, so approve it only deliberately.

## 4. HMAC signing — exact contract

Envelope: `{command_id (uuid), nonce (32 hex), issued_at (epoch s), expires_at (issued_at + 60),
command_type, params (string→string map)}`.
Signature: `HMAC-SHA256(secret, canonical(envelope))`, lowercase hex. Dispatch body:
`{"payload": <envelope>, "signature": "<hex>"}` POSTed to `<agent_url>/command`.
Secret per site: env `AGENT_HMAC_SECRET_<SITE>` else `AGENT_HMAC_SECRET`.

Canonical form: keys **sorted**, **compact** separators (`,` `:`), raw UTF-8 (no `\uXXXX`
escaping, **no HTML escaping**), numbers as integers, no whitespace stripping. `params` values
must stay plain ASCII (U+2028/U+2029 are the known serializer edge case).

Golden test vector — the Java output must match this exactly, in a unit test:

```
secret    = test-secret
envelope  = {"command_id":"11111111-2222-3333-4444-555555555555","nonce":"abc123",
             "issued_at":1760000000,"expires_at":1760000060,
             "command_type":"REPLICATION_START","params":{"channel":"default"}}
canonical = {"command_id":"11111111-2222-3333-4444-555555555555","command_type":"REPLICATION_START","expires_at":1760000060,"issued_at":1760000000,"nonce":"abc123","params":{"channel":"default"}}
signature = 216d63d550c746fae4d7ad37c5e8a282b56a69533ef4b6db753732a946bff623
```

In Spring/Jackson 3, build the canonical string with a `TreeMap` and a mapper configured for
sorted keys and no escaping, or hand-roll it; do **not** trust default Jackson settings. Then
prove it against the vector above **and** against a live agent (a signed `REPLICATION_STATUS`
must return 200, not 401 "bad signature").

## 5. Where it lives in vcc-database-tool, and the auth requirement

Package `com.telemune.tool.database.dba`:
`DbaRulesEngine` (pure, no I/O), `DbaGuardrails` (pure), `DbaAuthorityGate`,
`DbaCommandSigner`, `DbaAgentDispatcher` (HTTP to the tunnel ports), `DbaStateStore` (latest
state per agent, pending approvals, audit), `DbaIngestController` (`POST /api/dba/metrics`,
called by the agents), `DbaController` (console API). Keep rules and guardrails free of Spring and
I/O so they can be tested with plain JUnit tables.

**Authentication comes first.** `/api/dba/action`, `/api/dba/approve` and `/api/dba/metrics`
execute or influence production database operations. Do not enable any of them until:
1. the caller is authenticated (portal login or role check, or a signed token), and
2. only a DBA role may approve/act, and the approver's identity is recorded in the audit log, and
3. `/api/dba/metrics` accepts only agents (shared per-site HMAC on the payload, later mTLS).

The earlier attempt to relay approve/action with no login was blocked for exactly this reason.
This also satisfies the portal's own `CLAUDE.md` Phase 7 rule: guardrails and role-based access
before anything mutating.

Persistence: the Python store is in-memory (lost on restart). The port should use MySQL tables
(`dba_pending`, `dba_audit`, `dba_node_state`) so approvals survive a restart; this is the known
"in-memory PENDING → durable store" shortcut. Follow the portal's rule: no external stack
(no Redis/Prometheus needed).

## 6. The LLM (Tier-2) — keep it out of vcc-database-tool

`vcc-database-tool` is a tool server, not an LLM client. Options, in order of preference:
1. **Skip Tier-2 in the first port.** Tier-1 is deterministic and carries a safe action for every
   anomaly. The authority gate does not need the LLM.
2. If wanted later, call the existing Spring AI `ChatClient` that lives in **vcc-mcp-client**,
   advisory only, with the same fail-safe (`HIGH`, no action) and `llm_risk_veto` semantics, and
   `max_tokens` high enough for reasoning models (Sarvam needed 8192; the default 2048 returned
   empty content).

## 7. Frontend (telemune-vcc-portal)

Read-only `/dba` already exists: `src/lib/dba-api.ts`, `src/components/dba/DbaPanels.tsx`,
`src/routes/dba.tsx`, the `/api/dba` proxy above `/api` in `vite.config.ts`.
To add: Approve / Reject on pending cards, Start / Stop / Repair buttons on the Replication
panel, using the portal's shadcn `Button` and `AlertDialog` (confirm every HIGH-risk action and
show the agent's own message). Show the **IO error** next to a stopped link, and an explicit
"re-seed required" note for errno 1236. Per the portal rules: no `localStorage`/`sessionStorage`,
each panel degrades on its own, mask nothing here (no MSISDNs), poll every 5 s.

## 8. Reconciling with the portal's CLAUDE.md

- It says monitoring endpoints go under `/api/...` in `vcc-mcp-client` (8083). The DBA endpoints
  go in `vcc-database-tool` (8091) under `/api/dba` because that is where the DB access is;
  `vite.config.ts` proxies `/api/dba` there. Record this exception in the portal's CLAUDE.md.
- "One agent" terminology: the AI-DBA **agent** on each DB server is a different thing from the
  portal's LLM agent. Say "DBA agent" vs "LLM agent" to avoid confusion.
- "Ask before assuming a table/column exists" applies to the new `dba_*` tables: create them with
  a migration under `db/migrations`, do not assume them.

## 9. Build order (one phase per session, each independently demoable)

0. **Done.** Read-only state relay, two read-only tools, `/dba` page.
1. **Contract tests.** Java `DbaCommandSigner` + the golden vector (§4). Prove against a live
   agent with `REPLICATION_STATUS`. Nothing else is safe until this passes.
2. **Rules + guardrails.** Port `evaluate_rules`, `classify_replication_error`, `guardrails_pass`
   as pure functions. Characterization tests: generate input/expected pairs by running the
   Python (`evaluate_rules(MetricsPayload(...))`) and assert Java returns the same codes, risks and
   commands. Include the errno 1236 case and every row of the §3.2 table.
3. **Ingest + state.** `POST /api/dba/metrics`, stale detection, queries/sec, the state store, the
   anomaly new/cleared audit events. Point a test agent at it in `SHADOW`.
4. **Authority gate (SHADOW and HITL only).** Pending approvals, backoff, clearing. No dispatch
   yet.
5. **Authentication, then dispatch.** Add the auth layer, then `action` / `approve` with
   guardrails re-checked at approval, dispatch over the tunnel, and audit including approver.
6. **Portal buttons** (§7).
7. **Cut over.** Run the Java brain beside the Python one in `SHADOW`, compare their audit logs
   for a few days, then repoint the agents (`CENTRAL_URL`) and retire the Python brain.
   Keep the Python brain until the logs match.

## 10. Pitfalls already hit — do not repeat

- `START SLAVE` reports `IO=Connecting` immediately and fails seconds later; read the status
  *after* a delay, and surface `Last_IO_Error`, not just the SQL error.
- Agents report every 60 s, so the UI lags a minute behind a manual stop/start. Not a bug.
- An LLM-recommended action that matches no anomaly has no `source_code`, so per-code clearing
  never removes it. The "no open anomalies ⇒ clear all of that node's pending" rule fixes it.
- Reasoning models return empty `content` if `max_tokens` is too low.
- Do not loop `mysqldump` of the `mysql` schema into a replica: it replaces the replica's own
  accounts. Rebuild covers user schemas only.
- After `STOP SLAVE`, loading a dump on a replica must use `sql_log_bin=0` in a dual-master pair,
  or the load replicates back to the master.
- `sql_slave_skip_counter` under GTID has not been verified on this fleet. Test with a controlled
  1062 before relying on it.
- Do not use Maven from `PATH` for `vcc-database-tool`; use `./mvnw` (Spring Boot 4 needs a newer
  Maven than the system one). Java 17.

## 11. Paste into the portal's CLAUDE.md

```
## AI-DBA (database fleet monitoring and remediation)
Spec: docs/dba-port-spec.md. Source of truth for behaviour: DBAgent/central/central_brain.py.
- DBA backend lives in vcc-database-tool (package ...tool.database.dba), REST under /api/dba.
  vite proxies /api/dba to 8091 (above /api). DBA agents on the DB servers stay Java 8.
- Invariants: the LLM proposes and never executes; nothing that executes/approves is an @Tool;
  HIGH risk never auto-executes; guardrails run at dispatch AND approval; SHADOW never
  dispatches; HMAC canonicalization is byte-for-byte (golden vector in the spec).
- No mutating endpoint (/api/dba/action, /approve, /metrics) before authentication exists.
- Port in the phases of the spec, one per session. Never skip the characterization tests.
```
