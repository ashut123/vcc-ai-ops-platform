# Project status — what is done and what is working

**As of 2026-08-24.** Every "working" claim below was verified by running it, not assumed.
Live check any time with `./scripts/stack.sh verify`.

---

## 1. TL;DR

| | |
|---|---|
| **Phase 0 (Prep & confirm)** | ✅ **Complete** |
| **Phase 1 (Foundation)** | ✅ **Complete** — see [phase1-foundation.md](phase1-foundation.md) |
| **Phase 2 (Agent observability)** | ✅ **Complete — all 3 batches** — see §8 and [phase2-batch1.md](phase2-batch1.md) / [phase2-batch2.md](phase2-batch2.md) / [phase2-batch3.md](phase2-batch3.md) |
| **Phase 6 (Diagnostic tools)** | ✅ **Complete to the extent current data allows** — see §9/§10. Delivered: RAG (live), MSISDN Trace, Subscription Breakdown, schema-adaptive lookups. Deferred — blocked on live call data (no FreeSWITCH ESL / real `vcc_fwd_call_logs`): Call Journey and Anomaly. These are **built-when-data-exists, not skipped.** |
| **Stack right now** | ✅ All 5 processes UP, all **11** health checks pass |

Extra work delivered outside the roadmap because it was blocking or broken:
a dev runbook + start/stop scripts, file-based logging for all 5 services, MSISDN masking in
logs, an LLM read-timeout/retry fix, and several real bug fixes — deprecated LLM model,
aggregator startup failure, script races, a tool-outcome misclassification, a broken
`scripts/stack.sh` dispatcher, and an HTTP 500 on the new MCP health endpoint.

---

## 2. What is running right now

```
SERVICE              PORT   STATE
vcc-database-tool    8091   UP
vcc-rag-tool         8092   UP  (resumed 2026-08-24 — see §9)
vcc-mcp-server       8090   UP
vcc-mcp-client       8083   UP
frontend             8080   UP
vcc-action-tool      8093   paused (mutating — Phase 7)
```

### All 11 health checks pass

| # | Check | Result |
|---|---|---|
| 1 | MariaDB read path | ✅ `10.3.39-MariaDB-log`, schema `vcc` |
| 2 | Backend health (8083) | ✅ `{"status":"UP"}` |
| 3 | `/api/live-calls` direct | ✅ `totalCalls: 11` |
| 4 | Same via Vite proxy (real browser path) | ✅ |
| 5 | **Full agent path** Sarvam → MCP → db-tool → MariaDB | ✅ `Total VCC subscribers: 3,510,895` |
| 6 | Tools federated by aggregator | ✅ **18 tools** (14 → 17 after vcc-rag-tool resumed §9, → 18 after traceMsisdn added §10) |
| 7 | **Phase 1** service health strip | ✅ 5 UP, 0 DOWN, 1 NOT_CONFIGURED (FreeSWITCH) |
| 8 | **Phase 1** metric sampler | ✅ table present, **14/15 metrics have data** |
| 9 | **Phase 2** tool invocation log + safety-net counter | ✅ table present, real outcomes classified |
| 10 | **Phase 2** recent Q&A feed | ✅ real entries, question + answer both MSISDN-redacted |
| 11 | **Phase 2** MCP/SSE connection health, both hops | ✅ client→aggregator and aggregator→tool-server both `CONNECTED` |

### Features confirmed working
- **Dashboard tiles** — Calls Per Minute / Total Calls / Live Calls, polling MySQL directly.
- **Database Health** — slow/stuck query detection via `information_schema.processlist`.
- **Log-errors panel** — scans a directory tree for ERROR/FATAL lines.
- **Operations Assistant** — natural-language questions through Sarvam + MCP + MariaDB, now
  routing to either the DB tool or the RAG tool depending on the question (§9).
  Working questions: *total subscribers*, *list all rate plans*, *calls in the last minute*,
  *which service is active for &lt;MSISDN&gt;*, *how does voicemail recording work* (RAG).
- **Phase 2 dashboard panels** (`src/components/vcc/`) — service status strip, agent latency
  breakdown (3-leg, with p50/p95 thresholds tuned for a reasoning model), tool activity
  (invocation log + outcome classification), recent Q&A feed, MCP/SSE connection panel.

---

## 3. How to run it

```bash
./scripts/backend.sh          # backend only (safe while frontend already runs)
./scripts/backend.sh stop|restart|status|check|build|logs
./scripts/stack.sh start      # backend + frontend
./scripts/stack.sh verify     # the 11 checks above
```
Portal: **http://localhost:8080**. Full detail in [runbook-local.md](runbook-local.md).

**Two environment gotchas** (documented, worked around in the scripts):
- `JAVA_HOME` points at **Java 8** while `java` on PATH is 17. Breaks `mvn` on rebuild only;
  the scripts override it internally.
- A **paused** tool-server must stay **commented out of the aggregator config** — see §5.
  `vcc-rag-tool` is no longer in this category (resumed, §9); `vcc-action-tool` still is.

---

## 4. Phase 0 — complete

Full findings: [phase0-data-sources.md](phase0-data-sources.md). Headlines:

| Finding | Detail |
|---|---|
| **Server is MariaDB 10.3.39**, not MySQL | Affects version-sensitive SQL |
| **`SERVICE_TYPE` list confirmed** | `0010` voicemail, `0100` voicenote, `0001` MCA. `0000` = unset, not a service. Two plans share `0001`, so `SERVICE_TYPE` alone can't split `basic_mca` from `try_buy` |
| **All 10 shards schema-identical** | Verified by MD5 fingerprint over columns/types/keys |
| **Shard key = last digit of MSISDN** | Clean, no bleed |
| **Shards are authoritative** | `vcc_subscription_master_0..9` = 3,510,895 rows, **100% referentially valid**. The parent `vcc_subscription_master` (13,860,277) is the same data **plus ~10.35M generated dummy rows** — proven to a 174-row residual |
| **Nothing here is live traffic** | Newest timestamp anywhere is 2026-07-20; most report tables stop in 2020–21 |
| **`vcc_fwd_call_logs` holds 11 synthetic rows** | The table behind every current call tile |
| **No read-only DB account exists** | `vcc` has `ALL PRIVILEGES` + `SUPER` |
| **FreeSWITCH ESL :8021 unreachable** | Phase 2 live-call feature blocked, as CLAUDE.md anticipated |

### The correction worth remembering
I initially told you the parent table was authoritative and that 3,510,895 was a ~75%
undercount. **That was wrong.** Three independent lines of evidence show the shards are
correct and CLAUDE.md's shard-looping guidance is right:

1. **Referential integrity** — shards use 2 rate plans, all valid. Parent uses 50 distinct
   values spanning 1–50 (a `RAND()*50` signature), only 32% valid, and puts MCA subscribers
   on the *voicemail* plan.
2. **MSISDN prefixes** — real data is `2217`/`2213`. The dummy batch is prefix `2210` with
   **exactly 10,000,000 rows** and appears in no shard.
3. **`vcc_auth_user`** (one row per provisioned mailbox) totals ~3.5M, nowhere near 13.86M.

Plus stored procedures named `generate_vcc_dummy_data`, `generate_0001_subscribers` and
`SP_PREPARE_VCC_DUMP_DATA`, created within minutes of the matching `DATE_REGISTERED` maxima.

**So `getTotalSubscriberCount()` needs no change and 3,510,895 is the right answer.**

### Upstream systems — queryable vs not
1 queryable, 4 stale, 5 need instrumentation. Only `vcc_mailbox_log_*` (3.51M rows, newest
2026-07-16) has recent real data — and it logs only terminal states (`SUBSCRIBED` /
`UNSUBSCRIBED`), with no HLR or charging attempt records. **Phase 4's
request→HLR→charging→subscribed funnel is therefore not buildable as designed.**

---

## 5. Bugs found and fixed

| Bug | Fix |
|---|---|
| **Sarvam retired `sarvam-30b`** — the Operations Assistant returned a raw HTTP 400 into the chat bubble | Switched to `sarvam-105b` (confirmed via `/v1/models` as the only option). Needed a **rebuild**, not a restart — `application.properties` is packaged inside the jar. CLAUDE.md §2 updated |
| **Aggregator failed to start** — it was configured for rag (8092) and action (8093) while both were down; an unreachable SSE connection times out MCP init after 20s and kills startup, taking the whole agent path down | Commented those two out of `vcc-mcp-server/application.yml` with a note to re-enable only when running. Whether it survived was a **startup race** — my earlier "confirmed safe to leave down" was too strong a conclusion from 3 lucky starts |
| **`stop` raced with `start`** — returned before ports were released, so a restart silently skipped services | `stop` now waits for release, escalating to `SIGKILL` after 30s; `start` fails fast on a crashed service instead of burning a 120s timeout |
| **Backend-only stop would have killed the frontend** — the port sweep waited on all four ports including 8080 | Port cleanup is now scope-aware. Verified: after `backend.sh stop`, the frontend still answered HTTP 200 |
| **Raw MSISDNs in log files** — `AgentService` logged the full question, `VccActionTools` logged the entire rule-engine JSON payload | Both redact to last 4 digits. Verified empirically: `grep` for unmasked numbers returns nothing |

### Known issue — the safety net still lacks a `listAllTables` branch
*"How many tables are in the database?"* can still fail: Sarvam sometimes emits a raw
`<tool_call>listAllTables` as text, and the safety net in `AgentService` has a branch for
`getLiveCallCount` but **none for `listAllTables`**, so it falls through to a generic error.
Not reproducible on every run — later Phase 2 testing saw it succeed as often as fail — so
"reproducibly fails" (my original wording) overstated it; it's intermittent. Now that Phase 2
Batch 2's safety-net counter exists, its true frequency is directly observable via
`agent.safety_net.total` rather than estimated from a handful of manual runs. The missing
branch itself is still a small, not-yet-made fix.

Measured leak rate across small manual samples during Phase 0/2 testing (5 questions/run):

| Model | Leaks | Recovered | Unrecovered |
|---|---|---|---|
| `sarvam-30b` (retired) | 3 | 1 | 2 |
| `sarvam-105b` | 2 | 1 | 1 |

The bigger model did not fix it — it's a model-behaviour trait, not a size problem.

---

## 6. Logging — all 5 services write files

Location: **`/home/Ashutosh/logs`**

| File | Contents |
|---|---|
| `<service>.log` | full log — rolls daily or at 20 MB, kept 14 days / 500 MB |
| `<service>-error.log` | **WARN+ only** — small and greppable, kept 30 days |
| `archive/` | gzipped rotations |

Services: `vcc-mcp-client`, `vcc-mcp-server`, `vcc-database-tool`, `vcc-rag-tool`,
`vcc-action-tool`. Override with `VCC_LOG_DIR`.

Each has its own `log4j2-spring.xml` rather than Spring Boot's `logging.file.name`, because
Boot's bundled config names every archive `app-*.log.gz` in a shared folder — five services in
one directory would **overwrite each other's archives** — and it sets no retention cap.

### Logging added inside the code (10 files had none)
- **All 5 startup banners** — port, datasource, LLM model, log dir, federated targets. API key
  masked, passwords never logged.
- **All 4 MCP configs** — transport endpoints, tool counts, per-downstream client info.
- **`LiveCallController`** — previously zero logging despite serving all dashboard polls.
- **`VccDatabaseTools`** — timing on expensive shard scans, and **the LLM-composed SQL is
  logged** with an explicit `REJECTED by read-only guard` line (audit trail for the one path
  where a model writes SQL).
- **`AgentService`** — per-request timing; safety-net hits tagged `SAFETY NET` so they're greppable.
- **`VccActionTools`** — every mutating action logged as an audit trail.

**MSISDNs masked everywhere** (last 4 digits), per CLAUDE.md §5.

```bash
tail -f /home/Ashutosh/logs/*-error.log                          # problems, all services
grep "SAFETY NET" /home/Ashutosh/logs/vcc-mcp-client.log         # tool-call leaks
grep "runSelectQuery" /home/Ashutosh/logs/vcc-database-tool.log  # LLM SQL audit
```

Volume note: `vcc-mcp-client` and `vcc-database-tool` run at DEBUG and the dashboard polls
every few seconds. Per-request lines are DEBUG deliberately — at INFO they'd add ~17k
lines/day per endpoint. Raise those two to `INFO` if the files grow too fast; anything
abnormal escalates to WARN and still lands in `-error.log`.

---

## 7. Phase 1 — complete

Built and verified 2026-08-14. Detail: [phase1-foundation.md](phase1-foundation.md).

Delivered per your **Option 2** decision — `vcc_portal_metrics` only, `incidents` deferred to
Phase 5:

- **`vcc_portal_metrics`** table, receiving samples.
- **3-tier `@Scheduled` sampler**, 13 metrics. Fast (60s) and medium (300s) tiers read
  existing caches and add **zero** MySQL load; only the slow tier (3600s) queries, holding the
  362 ms shard count and the ~1.8 s unindexed scans as you instructed.
- **`/api/metrics`**, `/api/metrics/{metric}/latest`, `/api/metrics/{metric}/history` —
  metric names validated against a fixed registry, unknown → 404, windows clamped, explicit
  `truncated` flag.
- **`/api/health/services`** — 6 targets from a 30s cached sweep, so a hanging target adds no
  request latency.

Sampled values match Phase 0 exactly (`subscribers.total = 3,510,895`, `0010 = 3,510,270`,
`0001 = 620`), confirming the sampler reads the authoritative shards.

No frontend tiles — those are Phase 2, by design. Phase 1 is `curl`-demoable.

### A real bug caught during Phase 1
The first implementation stamped rows with a Java `Timestamp`. Because the JDBC URL says
`serverTimezone=UTC` while the server runs **IST**, rows landed **exactly 330 minutes behind**
`NOW()`, so every history window silently matched nothing. Fixed by letting the DB stamp rows
with `NOW()`; verified by watching the app's window pick up a row inserted from an IST CLI
session. The existing tiles were never affected — they compare DB-side `NOW()` to DB-side
columns and never route a timestamp through Java.

Also added `spring.task.scheduling.pool.size=4`: Spring Boot's default scheduler is a **single
thread**, so the health sweep or the slow tier would have delayed `LiveCallService`'s 5s poll.

### ⚠️ Two things still yours to do
1. **Run `db/migrations/002_vcc_portal_user.sql`** (set passwords first), then switch
   `vcc-database-tool` → `vcc_ro` and `vcc-mcp-client` → `vcc_portal` and **rebuild**
   (properties live inside the jar). A `TODO(phase1-switch)` marker sits at the exact lines.
   Both services are still on `vcc` on purpose — `vcc_portal` does not exist yet, and
   switching first would break every DB-backed tile.
2. **FreeSWITCH host** (optional) — one properties line to turn `NOT_CONFIGURED` into a real
   UP/DOWN check.

I did run `001_vcc_portal_metrics.sql` myself, so Phase 1 shipped tested rather than untested.
It is additive and portal-owned; `DROP TABLE vcc_portal_metrics;` reverses it.

---

## 8. Phase 2 — complete (all 3 batches)

Agent-and-platform observability, reordered ahead of Phases 3/4 because it measures our own
portal rather than stale VCC data. Detail: [phase2-batch1.md](phase2-batch1.md) /
[phase2-batch2.md](phase2-batch2.md) / [phase2-batch3.md](phase2-batch3.md). FreeSWITCH ESL
live calls deliberately left out — still blocked on the FreeSWITCH host IP (Q-B).

**Batch 1 — service status strip + agent latency breakdown.**
`GET /api/health/services` (6 targets) and a 3-leg breakdown (Sarvam-pick / MCP-DB /
Sarvam-phrase) derived by decorating each MCP `ToolCallback` and timing when tools actually
execute, since Spring AI reports no boundaries itself. Reconciles exactly:
`totalMs = pickMs + mcpDbMs + gapMs + phraseMs`, verified on every tool-invoking sample.

**Batch 2 — tool invocation log + safety-net trigger counter.**
`vcc_portal_tool_invocations` table + `GET /api/agent/tools`; two cumulative-since-start
counters (`agent.requests.total`, `agent.safety_net.total`) sampled into `vcc_portal_metrics`.

**Batch 3 — recent Q&A feed + MCP/SSE connection health.**
`GET /api/agent/qa` (extends the existing latency ring with a redacted `answer` field) and
`GET /api/mcp/connections` (merges this process's hop to the aggregator with a new endpoint
added to `vcc-mcp-server` for the aggregator's own hop to the tool-server — the first code
change to that service in Phases 1–2, approved before writing it).

### Key findings from Phase 2

**1. Read-timeout 30s→90s cut tail latency ~3×, and revealed it as a real amplifier.**
The agent latency panel showed p95 latency clustering suspiciously near ~33s and ~73s — i.e.
30s (the read-timeout) plus retry backoff, once or twice. A controlled before/after on the
same 20-question set confirmed it:

| read-timeout | p50 | p95 | max | avg |
|---|---|---|---|---|
| 30s | 2,632 ms | 75,934 ms | 75,934 ms | 14,300 ms |
| **90s** | 3,023 ms | **24,060 ms** | **24,060 ms** | **4,854 ms** |

The 30s cap was cutting off calls Sarvam would have finished on its own, then paying for a
retry on top — manufacturing the exact tail it was meant to prevent. Also corrected an
earlier claim of mine: `spring.http.clients.read-timeout` is not a pure inactivity timeout as
I first said — a live thread dump later in Phase 2 showed a call block for 20+ minutes with
**no retry ever firing**, meaning a sufficiently slow-but-non-silent Sarvam response can still
evade it. Paired with `spring.ai.retry.max-attempts=3` +
`spring.ai.retry.backoff.max-interval=10s` (Spring AI's defaults were `max-attempts=10` with
**no** interval cap — a theoretical ~271-hour worst-case thread hold).

**2. `max_tokens` 1024→3000 — a correctness fix, not a tuning knob.**
`sarvam-105b` is a reasoning model: it spends completion tokens on `reasoning_content` before
answering. At 1024 tokens, direct API tests showed it exhausting the whole budget on reasoning
and returning `content: null, finish_reason: length` — a real answer, silently empty. At 3000
it reliably reaches `finish_reason: stop` with real content. Never observed causing an empty
answer *through* the agent (its longer system prompt seems to change the model's behaviour),
but the failure is real and reproducible at the API level, so this stays a preventive fix.

**3. Tool-outcome classifier bug — caught before shipping, via a written test.**
No `@Tool` method in `vcc-database-tool` ever throws (`grep -c "throw new"` = 0) — every
failure is a returned string. The first classifier matched fixed prefixes against that string,
but tool results arrive wrapped in nested, doubly-escaped MCP JSON
(`[{"text":"[{\"text\":\"...`), so a genuine failure ("Table 'x' does not exist") was
misclassified as `OK`. Caught by testing a deliberate failure case, fixed by unwrapping the
MCP envelope before matching, and confirmed via a standalone test (captured live strings +
synthetic REJECTED/ERROR cases + a false-positive guard, all passing) before it was trusted
live. `REJECTED` — the read-only guard firing on LLM-composed SQL — is kept as its own
outcome rather than folded into a generic failure, since it's the only visibility into that
guard's activity.

**4. `src/routes/index.tsx` 958→160 lines.**
Extracted into 11 files under `src/components/vcc/` + 2 hooks under `src/hooks/`, ahead of
Batch 2 adding 3 more panels. Pure refactor, verified behaviourally identical: all 166
`className` strings from the original preserved (checked programmatically, comments/whitespace
stripped so re-indentation couldn't mask a real change), every panel heading present in the
SSR'd HTML, all data endpoints still 200 through the Vite proxy.

**5. `scripts/stack.sh` was silently broken for about an hour, by my own edit — and it caused
real operational confusion before I found it.** Adding verify checks 10/11 used a Python
string-replace (`s = s[:idx] + new`) that discarded everything after the matched point,
deleting the `build()` function and the entire `case` dispatcher at the bottom of the file.
Every subsequent `stack.sh`/`backend.sh` call matched nothing and exited 0 silently — no
error, just nothing happening. That's what made a `restart` not actually restart
`vcc-mcp-client` (the same PID persisted across several "restarts") and made `status`/`verify`
print nothing, which I initially chased as a possible deadlock in the new MCP
connection-health code. A thread dump cleared that suspicion (the stuck thread was purely
inside the existing Sarvam HTTP call, nothing from Phase 2's new code anywhere in the stack)
before I found the actual cause. Fixed by restoring `build()` and the dispatcher; verified
`bash scripts/stack.sh` with no args now correctly prints usage and exits 1, and `status`/
`verify` dispatch correctly again.

**6. A real HTTP 500 on the new MCP health endpoint.** The aggregator's MCP SSE
auto-configuration defaults content negotiation to `text/event-stream` for the whole app, not
just `/sse` — so a plain `Map` JSON response from the new `/api/mcp/health` controller had no
matching converter. Fixed with an explicit `produces = MediaType.APPLICATION_JSON_VALUE` on
the new endpoints, without touching the shared MCP config Batches 1–2 depend on.

---

## 9. Phase 6 (RAG resumption) — complete

`vcc-rag-tool` is live. What changed, in the order it was verified:

1. **Document scope decided.** Only `VCC_Documentation_RAG_corrected.md` is indexed — it's
   the sole source with a correct, consistent 30-second Voicemail/Voicenote rule. Three other
   candidate documents (`VCC_RAG_Knowledge_Base.pdf`, `Airtel MCA VMS Health Check.pdf`,
   `VoiceCallCompl_Architecture.pdf`) were found to conflict with it or with each other on
   service count/naming (two vs. three core services; "Voice SMS"/"NotifyMe" vs. "Voicenote")
   and were moved to `vcc-rag-tool/vcc-docs-excluded/` so they can't be picked up by
   `loadExistingDocs()`. Can be reconsidered later, one at a time, once the conflicts are
   resolved.
2. **`MarkdownSectionSplitter`** (new class, `com.telemune.tool.rag.splitter`) replaces
   fixed-size token chunking for this doc — splits on real `#`/`##`/`###` headings, one chunk
   per section, with `source`/`section`/`heading`/`level` metadata per chunk. (A separate
   `HeadingAwareTextSplitter`, built for the excluded 13-section PDF's unstructured heading
   detection, remains in the repo unused for now.)
3. **Ollama reachability confirmed from inside the running service** — not just from a shell —
   via a new `GET /rag/ollama-health` endpoint that calls the actual `EmbeddingModel` bean.
   Result: `reachable=true`, `model=nomic-embed-text`, `dimensions=768`.
4. **Indexed**: 25 chunks embedded via Ollama (`nomic-embed-text`, 768-dim) into the in-memory
   `SimpleVectorStore` — confirmed 25/25, zero errors, verified retrievable via `/rag/search`.
5. **Aggregator re-enabled only after 1–4 passed** — `vcc-mcp-server/application.yml`
   uncommented for `vcc-rag-tool` (8092). `vcc-action-tool` stays commented out (still
   paused, Phase 7). Aggregator came up clean, tools **14 → 17**
   (`searchVccDocuments`, `getVccPolicyInfo`, `listVccDocuments`).
6. **Regression + routing verified**: "How many subscribers are there in total?" still
   returns `3,510,895` via `getTotalSubscriberCount` (DB tool, unaffected). "How does
   voicemail recording work?" routes to `searchVccDocuments` (RAG) and answers correctly
   from the doc, citing the 30-second rule.
7. **`scripts/stack.sh`** updated: `vcc-rag-tool` added to `SERVICES`/`BACKEND_PORTS` between
   `vcc-database-tool` and `vcc-mcp-server` (start order: tool servers → aggregator → agent),
   so it's now under the same start/stop/status/build lifecycle as the other three. It was
   not previously — a killed rag-tool process would go unnoticed and unrestarted.

**Vector store caveat (pre-existing, still true):** `SimpleVectorStore` is in-memory only —
a `vcc-rag-tool` restart re-ingests from `vcc-docs/` at `@PostConstruct` (cheap, ~9s for 25
chunks) rather than persisting embeddings, so this is a non-issue as long as the source `.md`
stays in place.

---

## 10. Phase 6 (MSISDN Trace) — complete

New `traceMsisdn(msisdn)` tool in `vcc-database-tool` — a full diagnostic view of one
subscriber in a single answer, built as **Option A, the honest version**: only sections
backed by real data are populated; everything else is labelled as an explicit data gap
rather than a query that happens to come back empty.

1. **Shard logic verified, not assumed.** Shard index = the last digit of the MSISDN
   string (character extraction, not a numeric modulo — avoids any parsing/overflow risk on
   a 15-digit number). Confirmed empirically this session with a zero-mismatch scan against
   `vcc_auth_user_0..3` and `vcc_mailbox_log_0..3`, on top of the same confirmation already
   recorded for `vcc_subscription_master_0..9` in Phase 0. A same-shard query is used
   directly (unlike `getServiceForMsisdn`/`getSubscriberByMsisdn`, which loop all 10 blindly);
   a full 10-shard fallback only fires — and logs a `WARN`, i.e. a shard-drift alarm — if the
   direct shard comes back empty. Has not fired in testing.
2. **Two real sections:**
   - **Subscriptions** — direct-shard query against `vcc_subscription_master_<N>`, joined to
     `vcc_rate_plan`. Superset of `getServiceForMsisdn`'s fields (`SERVICE_TYPE`, `STATUS`,
     `EXPIRY_DATE`, `plan_name`, `remarks`) plus `RATE_PLAN`, `DATE_REGISTERED`,
     `SERVICE_FLAG`, `LAST_VISIT_TIME`.
   - **Mailbox activity** — last 5 rows from `vcc_mailbox_log_<N>` (subscribe/unsubscribe
     events, channel, mailbox type) — a section `getServiceForMsisdn` doesn't have at all.
3. **Four explicit "not available" sections** (no query attempted, not an empty-result
   render): recent calls (`vcc_fwd_call_logs` is synthetic seed data, Phase 0), MCA events
   (`mca_call_detail` has no usable history), recording metadata (no per-subscriber table
   exists — only MSISDN-less daily aggregates), HLR/charging history (snapshot tables, not
   event logs). Labelling these explicitly means a support user sees "no data source", never
   a false "nothing found for this subscriber."
4. **Both MSISDN tools kept, by design** — `getServiceForMsisdn` stays for the cheap
   single-fact lookup (~25ms, one query); `traceMsisdn` is the deliberately heavier
   diagnostic call (~320ms, two queries + formatting). Same narrow-vs-broad pattern already
   used elsewhere in this file (`getTotalSubscriberCount` vs `getSubscriberCountForTables`).
5. **Routing verified** with real tool-invocation-log evidence, not just the phrased
   answer: *"Give me a full trace / complete picture for MSISDN …"* → `traceMsisdn` (322ms,
   6-section output). *"What service is active for MSISDN …"* → `getServiceForMsisdn`
   (25ms, one-line output) — unchanged, still routes correctly.
6. **Aggregator tool count 17 → 18** after rebuild/restart (`vcc-database-tool` gained one
   tool; `vcc-rag-tool`/`vcc-mcp-server`/`vcc-mcp-client` unaffected).

**Files touched:** `vcc-database-tool/.../tools/VccDatabaseTools.java` (new `traceMsisdn` +
`queryShardSubscriptions` helper; no changes to existing methods),
`vcc-mcp-client/.../service/AgentService.java` (one new `SYSTEM_PROMPT` bullet disambiguating
`traceMsisdn` from `getServiceForMsisdn`).

**Not done — flagged, not decided silently:** `vcc_auth_user` (profile: login name,
language, email, IMSI) was in an earlier draft of this plan as a candidate third real
section, but wasn't in the final scope you gave — it's left out of `traceMsisdn` for now.
It's genuinely populated and same-shard, so cheap to add later if wanted.

### 10.1 Schema-adaptive lookup — deployment portability

Some sites shard subscribers into `vcc_subscription_master_0..9`; others have a single
unsharded `vcc_subscription_master`. `getServiceForMsisdn`, `getSubscriberByMsisdn`, and
`traceMsisdn` now **detect** which shape exists instead of assuming this box's shape
everywhere.

1. **Detection, not merging.** A new `@PostConstruct detectSchemaOnStartup()` in
   `VccDatabaseTools` runs one `information_schema` query per table family
   (`vcc_subscription_master`, `vcc_mailbox_log`) and caches the result in a
   `SchemaShape(mode, shardTables, singleTable)` record — `SHARDED`, `SINGLE_TABLE`, or
   `UNKNOWN`. Detected once at startup, never re-queried per call. Shard matching uses a
   strict `^<base>_[0-9]$` regex, so a bare parent table is never mistaken for a shard and
   legacy siblings (`_old`, `_temp`) are never picked up.
2. **Edge case — both shards and a single/parent table present (this box):** `SHARDED`
   wins. Verified live: schema detection logged `SHARDED (10 table(s))` for both families on
   restart, and the dummy MSISDN `221000000003` (real only in the parent, never in a real
   shard) still correctly returns "no service"/"no subscriber"/"no subscription record"
   across all three tools — same behaviour as before this change, confirmed via the
   tool-invocation log (no `SHARD DRIFT` warning fired, meaning the direct-shard hit worked
   first try).
3. **Edge case — neither shards nor a single table exist:** all three tools check
   `tables.isEmpty()` / `candidates.isEmpty()` **before** issuing any data query and return
   an explicit `"Subscriber table not found — this deployment has neither
   vcc_subscription_master nor vcc_subscription_master_0..9"` message — never a silent empty
   result, never an exception. Verified the underlying detection query behaves safely
   (empty result, no error) against a genuinely nonexistent table family; the `UNKNOWN`-mode
   code path was verified by inspection, not by breaking this live box's real schema, which
   the read-only constraint on this task rules out.
4. **Edge case — single-table site:** built, not yet verified end-to-end — there's no
   single-table deployment reachable from here to test against. Logic: `subscriptionSchema.mode()
   == SINGLE_TABLE` collapses each tool's table list to the one bare table, and `traceMsisdn`
   additionally skips its last-digit shard-index computation and drift-detection fallback
   entirely (nothing to compute or drift from with one table), labelling its header
   `"(single-table deployment)"` instead of `"(shard N)"`. **Pending real-deployment
   verification** — noted, to be tested when this tool is pointed at an actual single-table
   site.
5. **Files touched (this change only):** `vcc-database-tool/.../tools/VccDatabaseTools.java`
   — `SchemaMode` enum, `SchemaShape` record, `detectSchema()`/`detectSchemaOnStartup()`,
   `subscriptionTablesToScan()`, `subscriptionTablesForTrace()`, `mailboxTableFor()`; the loop
   bodies of `getServiceForMsisdn`/`getSubscriberByMsisdn` and `traceMsisdn`'s table-selection
   unchanged otherwise. Count-aggregation tools (`getTotalSubscriberCount`,
   `getSubscriberCountForTables`, `getSubscriberCountByServiceType`,
   `getSubscriberCountByStatus`) were **not** touched — still hardcoded to the 10-shard loop,
   out of scope for this change.
6. **Aggregator tool count unchanged at 18** — this was a behavioural change inside existing
   tools, not a new tool.

### 10.2 Call Journey — deferred, not built (schema analysis only)

Planned next: a read-only `@Tool` tracing one call hop-by-hop (arrival → recording →
storage / retrieval / MCA). **Not built.** Inspected the real schema first, as with every
other tool in this phase, and the honest verdict is that today's data supports **1 of 8**
hops — not enough to be a useful diagnostic. Recorded here so the reasoning isn't lost and
doesn't need re-deriving when real call data eventually exists.

**The only real per-call identifier in the whole schema is `vcc_fwd_call_logs.CALL_ID`**
(a UUID). Every other candidate table was checked for a way to join back to it — none exists:

| Hop | Table | Join key checked | Verdict |
|---|---|---|---|
| Arrival (MSC→TeleSwitch) | `vcc_fwd_call_logs` | `CALL_ID` (native) | ✅ Schema/mechanism real — but the only 11 rows in this table are confirmed synthetic seed data (Phase 0), not live traffic |
| Recording (ESL→`vcc_recording_war`) | same table | same | ✅ `FILENAME` populated; **`MSG_LENGTH` (duration) confirmed always `0`**, never populated regardless of which call |
| Storage confirmation | — | — | ❌ No table anywhere tracks recording-server disk state |
| Retrieval (TeleSwitch→Plivo→XML) | `vcc_retrieval_log` | `CALL_ID` | ❌ **Structurally unlinkable, not just stale**: verified live — `vcc_retrieval_log.CALL_ID` and `vcc_fwd_call_logs.CALL_ID` are two independently-generated UUID spaces with **zero overlapping values**. A recording call's retrieval can never be found this way, on any data. |
| MCA path | `mca_call_detail` | none exists | ❌ Table has **1 row total** and no `CALL_ID` column at all (keyed on `ORIGINATION_NUMBER`+`DESTINATION_NUMBER`+`CALL_COUNTER`) |
| Notification/SMS delivery | `vcc_notification` | `VOICE_MSG_INDEX` | ❌ **Unjoinable by construction**: `vcc_fwd_call_logs.VOICE_MSG_INDEX` is confirmed always `0` for every row — the only column that could link to `vcc_notification`'s primary key never carries a real value |
| Charging | `chg_response` | `REQ_ID` | ❌ Checked the one `mca_call_detail` row's `REQ_ID` (232032021) against `chg_response` directly — zero matches |
| HLR | `vcc_hlr_active`/`_inactive` | — | ❌ State snapshot only, no per-call event (same verdict as MSISDN Trace §10) |

**Decision: defer.** Building this now would be either a wall of "not available" (if
`vcc_fwd_call_logs` is treated as off-limits, consistent with `traceMsisdn`'s "call logs
unusable" verdict) or a single working hop dressed up as an 8-section tool. Revisit once a
site has live call traffic — the mechanism (schema, join logic, honest-degradation pattern)
is already worked out above and doesn't need re-deriving, only real data to point at.

### 10.3 Subscription Breakdown — built (real data, deliberately NOT called a "funnel")

Unlike Call Journey, this one has real, substantial data — built as `getSubscriptionBreakdown`
in `VccDatabaseTools.java`. Originally scoped as "Funnel Q&A" per the CLAUDE.md roadmap, but
**renamed and re-described on purpose**: only terminal `SUBSCRIBED`/`UNSUBSCRIBED` states
exist in `vcc_mailbox_log`, with no per-attempt request/HLR/charging event anywhere — calling
this a "funnel" would mislead a support user into expecting drop-off/conversion analysis that
the data cannot support. Both the `@Tool` description and `AgentService.SYSTEM_PROMPT` are
worded to actively prevent Sarvam from using the word "funnel" or describing stage drop-off.

**Real data, confirmed live:** channel × outcome × service counts from `vcc_mailbox_log_0..9`
(reusing the schema-adaptive detection already built for MSISDN Trace — same
`mailboxSchema`/`detectSchema` mechanism, new `mailboxTablesToScan()` helper), optionally
filtered by channel, service type, and date range (`REQUEST_DATE` spans 2024-06-10 to
2026-07-16, so date filtering is meaningful, not decorative). Verified: "subscription
breakdown by channel and service" → IVR 3,510,876 subscribed, Web 66 subscribed/43
unsubscribed, Voicemail 3,510,310, MCA 632, Voicenote 0; a filtered query ("voicemail via
IVR") returned 3,510,257, cross-checked against a direct `SUM` over all 10 shards —
exact match.

**Real finding worth keeping on record — a genuine channel gap, not a query artifact:**
`vcc_mailbox_log.INTERFACE` contains **only** `I` (IVR) and `W` (Web) across all ~3.51M rows
and 2+ years of history. **Zero SMS or USSD subscription events exist anywhere in this
table**, despite both being real subscriber-facing subscription channels per CLAUDE.md §1
(`unip_sms` → rule engine for SMS; `*123#` → `ussdxml controller` → rule engine for USSD).
This isn't staleness like the call-log tables — it's a **complete absence of a channel's
events** in the one table that should record them. Flagged here as a finding, not yet
root-caused: either those channels' subscription requests never reach the point that writes
to `vcc_mailbox_log`, or something upstream of that write was never instrumented. Worth
raising with whoever owns the SMS/USSD subscription path if this ever needs explaining to a
support user who expects to see SMS/USSD activity.

Also explicitly labelled "not available" every time (same honest-degradation pattern):
HLR-check stage (snapshot tables, no per-request record) and charging stage (`chg_response`
exists but its MSISDN population has **zero overlap** with real subscriber prefixes
`2217`/`2213` — checked live, not assumed — so no charging row can be attributed to a real
subscription event).

**Aggregator tool count 18 → 19.**

### 10.4 Answer brevity fix — the agent was dumping raw exploration into answers

**Reported (2026-08-25):** "how many charges for voicemail and MCA" returned a multi-section
data dump — plan details, full charging-code tables, extraneous rate-plan info — instead of
an answer.

**Root cause, confirmed by reproducing it before touching anything:** there's no dedicated
tool for "charges" questions, so Sarvam falls into the `runSelectQuery` exploration path
(`listAllTables`/`describeTable`/`runSelectQuery`, per the existing "GENERAL DATA QUESTIONS"
prompt section). Reproduced live: the model made 7 exploratory calls (schema lookups, a few
`runSelectQuery` probes) working out which table "charges" even meant — then **pasted the
raw findings from all 7 calls into the final answer** instead of extracting one fact. The
prompt had no instruction to synthesize after exploring; it only said "answer it yourself
with SQL," so the model treated its own working notes as the answer.

**Secondary contributor found while checking tool outputs (as asked):** `getSubscriptionBreakdown`
(§10.3) always printed the **full grid** — both channels, all 3 services — even when a
filter narrowed the request to one of each, padding the response with zero-rows for
categories the caller explicitly excluded.

**Fix — two changes, no query logic or numbers touched, only what's returned/phrased:**
1. `AgentService.SYSTEM_PROMPT`: added a `BREVITY` section ahead of `HOW TO ANSWER` ("answer
   only what was asked... 2-3 lines for a factual question... state briefly which
   interpretation you answered [for an ambiguous term] and offer to clarify — don't dump all
   interpretations"), and strengthened the exploratory-SQL section: `listAllTables`/
   `describeTable` results are "for YOU to find the right table, not content for the final
   answer," and raw markdown tables/schema dumps must never reach the final answer.
2. `getSubscriptionBreakdown`: when a channel/service filter is passed, the output now shows
   only the matching line(s), not the full grid with zeros for excluded categories.
   Unfiltered calls ("give me the full breakdown") still return the complete grid —
   verified unregressed.

**Verified before/after, same question, live:**
- Before: 5-paragraph answer covering voicemail/voicenote/MCA plan details plus a full
  charging-code table dump, for a question that only asked about voicemail and MCA charges.
- After: *"The `err_charging_log` table contains only 1 charge record (charging code -1,
  which is not a voicemail or MCA code), so there are 0 charges for voicemail and MCA in
  that table. If you meant a different table (e.g., `unip_cdrs`, `vcc_fwd_call_logs`, or
  `mca_call_detail`), let me know and I can check those."* — 3 lines, states which
  interpretation it answered, offers to clarify rather than dumping every table it touched.
  Same 7-call exploration happened behind the scenes; only the final synthesis changed.
- Regression-checked: "How many subscribers are there in total?" still returns
  `"Total VCC subscribers: 3,510,895."` unchanged. An explicit unfiltered breakdown request
  still returns the complete grid, unregressed. A filtered breakdown request
  ("voicemail via IVR") now returns one line instead of a 5-line grid with zeros, same
  number as before (3,510,257) — cross-checked against a direct DB query, unchanged.

### 10.5 Chat model switched: Sarvam → Ollama, everywhere

**Why:** Sarvam started returning `HTTP 402 insufficient_quota_error` on every single call
(2026-08-26, first seen 11:42:52) — an account/billing issue, not a code problem, confirmed
by reproducing it live before touching anything (every failure was identical, failed fast in
200-360ms, before ever reaching a tool). Decision: stop depending on Sarvam's billing status
at all — move the agent's chat/reasoning role onto the same Ollama host already serving RAG
embeddings (`192.168.1.211:11434`).

**Verified feasible before switching, not assumed:** direct `POST /api/chat` to
`llama3.1:latest` with one real tool definition correctly returned a `tool_calls` response
(not prose) — confirming tool-calling actually works on this model before any code changed.

**What changed:**
- `vcc-mcp-client/pom.xml`: `spring-ai-starter-model-openai` → `spring-ai-starter-model-ollama`.
- `vcc-mcp-client/application.properties`: `spring.ai.openai.*` (Sarvam, api-key, `sarvam-105b`,
  `max-tokens=3000` — a workaround specifically for Sarvam's chain-of-thought token budget)
  replaced with `spring.ai.ollama.base-url=http://192.168.1.211:11434`,
  `chat.options.model=llama3.1:latest`. The `max-tokens` workaround was **not** carried over —
  llama3.1 doesn't emit a separate `reasoning_content` block (confirmed in the live tool-call
  test above), so the reason for that workaround doesn't apply; left unset, flagged to revisit
  if answers start truncating.
- **Real bug caught, not cosmetic:** `ServiceHealthService`'s Sarvam health check read
  `${spring.ai.openai.base-url:}` — once that property no longer existed, the health strip
  would have silently shown the LLM as `NOT_CONFIGURED` even though it was live and working.
  Renamed to `ollamaChatCheck()` reading `spring.ai.ollama.base-url`, and the matching key in
  `MetricSamplerService`'s `HEALTH_TARGETS` array (`"sarvam"` → `"ollama-chat"`) — both had to
  change together since they're correlated by string match; missing one would have silently
  stopped that metric from being sampled, the same class of false-negative bug already fixed
  once before for the `PROCESS` privilege (§ db-users.md).
- Every other Sarvam reference updated for accuracy: `AgentService` log lines/comments,
  `HealthController`/`AgentMetricsController`/`AgentLatencyTracker` javadoc, frontend labels
  in `AgentLatencyPanel.tsx`/`ServiceStatusStrip.tsx` ("Sarvam pick/phrase" → "LLM pick/phrase"),
  `stack.sh`'s verify-step label, and `CLAUDE.md` §2's architecture table (asserted as
  "confirmed, do not rebuild" — was factually wrong once Sarvam was gone, so this doc's
  ground-truth claim needed correcting, not just this status file).
- **Deliberately NOT changed:** `AgentLatencyPanel.tsx`'s P95_AMBER/P95_RED thresholds
  (30s/45s) — those were specifically measured against Sarvam-105b's reasoning-model latency
  profile. Rather than invent new numbers, the comment above them now says plainly these are
  **unrecalibrated for Ollama** and provisional until real traffic is observed. Needs real
  measurement, not a guess.

**Verified end-to-end, live, after rebuild+restart:**
- The exact question that was failing ("How many subscribers are there in total?") now
  returns `"Total VCC subscribers: 3,510,895."` — correct number, correctly concise.
- `getServiceForMsisdn` (DB tool) and `searchVccDocuments` (RAG) both still route and answer
  correctly through the new chat model.
- `/api/health/services` now shows `ollama-chat UP` (not `NOT_CONFIGURED`) — confirms the
  property-key fix actually works, not just that it compiles.
- `/api/metrics` shows `health.ollama-chat: 1.0` — confirms the `MetricSamplerService` key
  rename took effect.
- Full `./scripts/stack.sh verify` (11 checks) passes, tool count unchanged at **19** (this
  was a chat-model swap, not a tool change).

**Not done — flagged, not fixed silently:** `CLAUDE.md`'s `vcc-rag-tool` row still says
"Built, currently paused" — noticed while editing the adjacent Sarvam row, but it's stale for
an unrelated reason (RAG was resumed in §9, this line was just never updated then) and out
of scope for this change, so left as-is rather than silently fixing something not asked for
this turn.

### 10.6 `getServiceCharges` — charges/pricing tool, and the join everyone assumed was wrong

**Reported (2026-08-26):** "how many cost charges for voicemail and MCA" returned a
meaningless row count ("11"); "show me that charges" claimed charges don't exist. No tool
correctly read the charging data.

**The assumed join (`vcc_rate_plan.SUB_CODE = vcc_charging_code.CHARGING_CODE`) was checked
live and found to be actively wrong, not just incomplete:**
- `vcc_charging_code` contains **only MCA-named rows** (`MCA for N days`, `MCA-RENEW for N
  days`, `MCA`, `FREE CHARGING`) — nothing voicemail- or voicenote-specific exists in it.
- Voicemail's `SUB_CODE=5` and voicenote's `SUB_CODE=5` both numerically collide with
  `CHARGING_CODE=5` ("MCA-RENEW for 7 days", ₹0.20) — a coincidental small-integer match, not
  a real relationship. Joining on it would report an MCA renewal fee as a voicemail charge.
  MCA's own `SUB_CODE=7` only matches the flat "MCA" code (₹2.00), missing the tiered
  1/7/30-day pricing entirely.

**The real join key is `vcc_rate_plan_new.SUB_FB_CHG_CODE`/`SUB_RENEW_FB_CHG_CODE`** —
encoded strings like `"CC:1,DAYS:30,STID:300;CC:2,DAYS:7,STID:300;CC:3,DAYS:1,STID:300"`.
Each `CC:<n>` is the real charging code, paired inline with its `DAYS:<n>` tier. Verified:
MCA's subscription codes (1/2/3) resolve to ₹1.00/₹0.20/₹0.10 for 30/7/1 days; renewal codes
(4/5/6) resolve to the same; `try_buy` (also an MCA plan) resolves `CC:8`→"FREE CHARGING"
₹0.00 — internally consistent across both MCA plans. **Voicemail and voicenote's
`SUB_FB_CHG_CODE` is a bare, unencoded number** (no `CC:`/`DAYS:` tokens at all) — confirmed
there is genuinely no charge defined for either service anywhere in this database, across
all three rate-plan tables and the only charging-code table that exists.

**Built:** `getServiceCharges(serviceTypeOrName)` in `VccDatabaseTools.java` — parses the
`CC:<n>,DAYS:<n>` tokens out of `vcc_rate_plan_new`'s two charge-code fields with a regex,
resolves each real code against a `vcc_charging_code` lookup map (8 rows, loaded once), and
reports "no charge amount is defined" for a plan whose field isn't in that encoded form
(never a numeric coincidence-match). Accepts one or several services in one call
("voicemail, mca" / "voicemail and mca"), or "all".

**Two bugs caught testing, not assumed fixed:**
1. First test ("what are the charges for voicemail and MCA?") — the model called the tool
   with the literal string `"voicemail, mca"`, which the original single-service resolver
   couldn't parse, returned "no rate plan found," and the model then wandered through 4
   unrelated tools before falling back to the RAG "no info in documents... based on VCC
   system knowledge" path and **hallucinating fake numbers** ("voicemail Rs 0.50/minute,
   MCA is free") — neither figure came from any tool. Fixed two ways: `getServiceCharges` now
   parses multi-service input directly (comma/"and"-separated, resolved to a `SERVICE_TYPE
   IN (...)` query), and the RAG fallback rule in `SYSTEM_PROMPT` now explicitly excludes
   charges/pricing questions and forbids stating a rupee amount that didn't come from this
   tool's actual output.
2. Second test ("show me the charges for MCA") — correct rupee amounts, but the model
   appended a stray `(Source: filename.pdf)` citation to a pure DB-tool answer (no RAG tool
   was invoked — confirmed via the tool-invocation log). A general "no Source: line for
   database answers" rule already existed but llama3.1 didn't reliably apply it once other
   tool-specific instructions were nearby; added an explicit redundant reminder directly on
   `getServiceCharges`'s answer-formatting line. Fixed — re-verified twice, no citation.

**Verified, final, run twice for consistency:** *"what are the charges for voicemail and
MCA?"* → *"The charges for voicemail are not defined in the database. For MCA... Subscription:
30-day: Rs 1.00, 7-day: Rs 0.20, 1-day: Rs 0.10... Renewal: [same]... Try_buy... 3-day: Rs
0.00."* — real amounts, correctly attributed, honest about the one service with no data,
identical on a repeat run. Regression-checked: total-subscribers question unaffected.

### 10.7 LLM provider switched again: Ollama → OpenAI (`gpt-4o-mini` chat, `text-embedding-3-small` RAG)

**Why:** Ollama (§10.5) worked correctly but was measured too slow for real use — CPU-only
inference (`size_vram: 0`, confirmed via `/api/ps`), ~60 tokens/sec prompt-eval on an 8B
model, and the real system prompt (~2,250 tokens of instructions + 19 tool schemas, ~3,000-
4,000 tokens total) meant 30-60+ seconds just to process the prompt before any output token —
matching the live-measured 30-63s "pick" leg exactly. Root cause confirmed with real numbers
before doing anything, not assumed.

**Both roles moved off Ollama, not just chat:**
- `vcc-mcp-client` (chat/tool-calling): `spring-ai-starter-model-ollama` → `-model-openai`,
  config → `spring.ai.openai.*`, model `gpt-4o` initially, then **`gpt-4o-mini`** (cheaper/
  faster, still OpenAI's native function-calling — same reliability expected, verified live
  rather than assumed).
- `vcc-rag-tool` (embeddings): same dependency swap, model → `text-embedding-3-small`
  (1536-dim vs `nomic-embed-text`'s 768 — harmless, `SimpleVectorStore` is in-memory and
  re-ingests from `vcc-docs/` on every restart anyway).
- API key pasted directly into both `application.properties`/`.yml` by the user (not by me —
  they explicitly asked to handle the credential themselves; I only wired the surrounding
  config and left `PASTE_YOUR_OPENAI_API_KEY_HERE` placeholders for the two lines that needed it).

**Provider-agnostic naming this time**, since this is the third LLM-provider switch in one
day (Sarvam → Ollama → OpenAI) and the second embedding-provider switch (Ollama → OpenAI):
`ServiceHealthService`'s check is now `llmChatCheck()` / entry `"llm-chat"` (was
`"ollama-chat"`, `"sarvam"` before that) — one more provider swap only needs the `@Value` key
changed, not the method/entry name again. Same idea for `vcc-rag-tool`:
`checkEmbeddingReachability()` / `GET /rag/embedding-health` (was `checkOllamaReachability()`
/ `/rag/ollama-health`).

**A real bug caught in the sweep, not just cosmetics:** `VccRagToolApplication`'s startup log
was still reading `spring.ai.ollama.base-url` — since that property no longer exists, it
would have silently logged `null` forever at every startup instead of the real embedding
provider. Fixed to read `spring.ai.openai.base-url`.

**Verified live, end-to-end, after rebuild+restart with the real API key:**
- Total-subscribers question: **4.2s** (was 30-83s under Ollama; Sarvam's own worst case was
  ~9.3s single-call, so this is faster than every prior provider).
- Multi-service charges question ("voicemail and MCA"): correct rupee amounts, honest about
  voicemail, in **2.4s**.
- RAG question: correctly routed to `searchVccDocuments`, answered from the doc, in **4.2s**.
  `/rag/embedding-health` confirms `reachable=true, model=text-embedding-3-small,
  dimensions=1536`; log shows `Ingested 25 chunks from Markdown` on the OpenAI-backed restart.
- MSISDN lookup: correct, **2.2s**.
- `/api/health/services` shows `llm-chat UP` against `https://api.openai.com` — confirms the
  property-key/health-check rename actually works, not just compiles.
- Tool count confirmed **20**, not 19 as last recorded here — recounted directly
  (`vcc-database-tool`: 17 `@Tool` methods, `vcc-rag-tool`: 3) and confirmed this was already
  20 before today's model change too, so the earlier "19" in this file was simply an
  undercount from an earlier entry, unrelated to this switch. Corrected here for the record.

**Not yet done:** the `AgentLatencyPanel` P95 amber/red thresholds (30s/45s) are still sized
for Sarvam/Ollama's much slower profile — real gpt-4o-mini latency (2-5s observed above) is
far under even the amber line, so the dashboard will currently show everything green/healthy,
which is directionally fine but the thresholds themselves haven't been deliberately re-tuned
for this provider, just left conservative. Low priority given they're erring toward
under-alerting, not over-alerting.

### 10.8 Sarvam → OpenAI migration — confirmed complete, verified point by point (2026-08-26)

Full confirmation pass requested separately from §10.7's initial switch — re-verified each
claim live rather than re-stating what was already written.

**1. RAG re-index — confirmed correct, no separate dimension config exists.**
`GET /rag/embedding-health` → `reachable=true, model=text-embedding-3-small, dimensions=1536`.
Checked `McpConfig.java` directly: `SimpleVectorStore.builder(embeddingModel).build()` takes
only the embedding model as input — there is no hardcoded dimension setting anywhere to
"update"; the store is dimension-agnostic by construction. Combined with `SimpleVectorStore`
being in-memory and rebuilt from `vcc-docs/` on every restart (no persisted old-dimension
vectors survive), a 768-dim/1536-dim mismatch was never structurally possible here. Live RAG
question post-confirmation: *"What is the maximum length of a voicemail?"* → *"30 seconds...
longer is classified as a voicenote"* — correct, 4.2s.

**2. Tool-calling — routes correctly on the standard question set.** Total subscribers,
MSISDN service lookup, unfiltered subscription breakdown, full MSISDN trace, and the charges
questions (§10.6) all routed to the correct tool with correct answers. **Safety-net: 0
triggers this session** (13 samples) — but a rigorous numeric "fires less than under Sarvam"
claim isn't possible: zero `SAFETY NET` log lines exist anywhere in the retained log history
(checked all current + archived logs), and `agent.safety_net.total` is cumulative-since-
process-start, so any Sarvam-era count was lost across the subsequent Ollama/OpenAI restarts.
The only documented Sarvam signal (§7, "Known issue") was qualitative — "intermittent" on one
question type, no count. Reporting 0-so-far as directionally consistent, not as a proven
reduction with a real before/after number, because that number doesn't exist.

**3. Latency — real per-leg numbers, and the honest result is mixed, not a clean win on both
legs.** Compared against real documented Sarvam figures (`phase2-batch1.md`, not invented):

| Leg | Sarvam (documented) | OpenAI gpt-4o-mini (live) |
|---|---|---|
| Pick (p50) | 559 ms | **1,005 ms — slower** |
| Phrase (p50) | 1,968 ms | **1,179 ms — faster** |
| Total (p50) | 3,023 ms | 3,206 ms — about even |
| Total (p95) | 24,060 ms | **13,009 ms — much better tail** |

OpenAI is slower than Sarvam on the pick leg at p50, faster on phrase, roughly even on total
p50, and clearly better on p95 tail latency. Reported exactly as measured — not smoothed into
"faster on both legs," which the data doesn't support. (Both providers' Ollama comparison
point, for scale: Ollama's pick leg alone ran 30-63s, §10.5/§10.7 — OpenAI and Sarvam are
both far ahead of that regardless of which of the two is marginally faster on any given leg.)

**4. Config hygiene — confirmed clean.** `vcc-database-tool` and `vcc-mcp-server`: zero
`spring-ai-starter-model-*` dependencies, zero AI config of any kind, confirmed by direct
grep of `pom.xml`/`application.yml` — neither service has ever needed one, since only
`vcc-mcp-client` (chat) and `vcc-rag-tool` (embeddings) call an LLM at all; the tool servers
are pure JDBC/MCP routing (this architecture fact is why none of the three provider switches
this session — Sarvam→Ollama, Ollama→OpenAI — ever touched those two services). `vcc-mcp-client`:
zero functional Sarvam config remaining — no base-url, no API key, no model reference; only
three historical comment lines document the provider history, no live wiring left half-done.

### 10.9 `getServiceCharges` corrected — the join was by NAME, should be NUMERIC (§10.6 reversed)

**§10.6's join was itself wrong**, in the opposite direction from the original bug it fixed.
It parsed `vcc_rate_plan_new`'s `SUB_FB_CHG_CODE`/`SUB_RENEW_FB_CHG_CODE` encoded strings and
only trusted a charging code if it appeared inside that `CC:<n>,DAYS:<n>` encoding — which,
combined with `vcc_charging_code.CHARGING_CODE_NAME` all reading "MCA...", led to reasoning
by name: voicemail/voicenote have no `CC:`-encoded field, so they got reported as "no charge
defined," while MCA (whose plan *does* use the encoding) got the full tiered breakdown. That
name-shaped reasoning was the bug — the numeric code is authoritative regardless of what its
name text says, and the name text is simply mislabeled data (every row says "MCA..." even
where it prices voicemail/voicenote).

**Corrected join, verified live before writing code:**
```sql
SELECT r.plan_name, r.SERVICE_TYPE, sc.AMOUNT_PRE AS sub_amount, rc.AMOUNT_PRE AS renew_amount
FROM vcc_rate_plan r
LEFT JOIN vcc_charging_code sc ON r.SUB_CODE = sc.CHARGING_CODE
LEFT JOIN vcc_charging_code rc ON r.RENEW  = rc.CHARGING_CODE
```
`vcc_rate_plan` (not `_new`) — `SUB_CODE` for the subscription charge, `RENEW` for the
renewal charge, each independently joined to `vcc_charging_code.CHARGING_CODE`. Verified live
against the exact traced values given: **voicemail SUB_CODE=5 → code 5 → Rs 0.20; MCA
SUB_CODE=7 → code 7 → Rs 2.00; voicenote SUB_CODE=5 → code 5 → Rs 0.20** — all three matched
exactly before any code was written.

**Rebuilt `getServiceCharges`**: dropped the `vcc_rate_plan_new`/`CC:`-token parsing entirely
(now-dead code — `CHG_CODE_TOKEN` pattern, `formatChargeTiers()` — removed, along with the
now-unused `java.util.regex` imports). Reports one subscription-charge line per service, plus
a renewal line only when `RENEW` resolves to a real charging code, explicitly labelled
"(separate charge)" — RENEW is never blended into the subscription figure. `SYSTEM_PROMPT`
updated to state plainly that `CHARGING_CODE_NAME` must never be used to reason about which
service a charge belongs to; only the numeric code is authoritative.

**Verified, live, after rebuild+restart:** *"what are the charges for voicemail and MCA?"* →
*"Voicemail: Rs 0.20 subscription, Rs 0.20 renewal. MCA: Rs 2.00 subscription, Rs 0.10
renewal."* — one clean `getServiceCharges` call, 3.1s. *"what is the charge for voicenote?"*
→ *"Voicenote: Rs 0.20 subscription, Rs 1.00 renewal."* — 2.2s. All three traced values match
exactly: **voicemail=0.20, MCA=2.00, voicenote=0.20.** Regression-checked: total-subscribers
question unaffected.

### 10.10 Multi-site support — Stage 1 built (routing plumbing, local backend only)

Design approved after research into Spring AI's actual MCP client capabilities (not
assumed): every MCP connection is static, resolved once at startup — no dynamic per-request
client creation exists in this Spring AI version. So site routing happens by **filtering an
already-connected, already-namespaced tool list**, one layer above the aggregator, not by the
aggregator dynamically picking a target per request.

**Two mechanisms verified against actual Spring AI 2.0.0-M4 source before writing any code:**
1. **Tool-name collision, real not theoretical.** Every site runs the identical
   `vcc-database-tool`/`vcc-rag-tool` jar, so all three sites' tools have identical names.
   `SyncMcpToolCallbackProvider` (confirmed by reading its source) throws
   `IllegalStateException: Multiple tools with the same name` the moment two sites are
   federated unprefixed. Fixed using a built-in Spring AI hook made exactly for this —
   `McpToolNamePrefixGenerator`, passed via `SyncMcpToolCallbackProvider.builder()`. The site
   is recovered per-connection via `mcpClient.getClientInfo().title()`, which (confirmed by
   reading `McpClientAutoConfiguration`'s source) equals the YAML connection name verbatim
   (e.g. `expresso__database-tool`) — not list-order-dependent, not guessed.
2. **`.toolCallbacks()` vs `.defaultToolCallbacks()` — verified, not assumed, and the
   difference matters.** Read `DefaultChatClient`'s source directly: `chatClient.prompt()`
   copies the builder's `.defaultToolCallbacks(...)` into every new request *first*, and a
   per-call `.toolCallbacks(...)` **adds** to that copy — it does not replace it. So setting
   defaults to "all sites' tools" and then adding a site's subset per call would still leak
   every other site's tools into every request. Fix: `.defaultToolCallbacks()` is not called
   at all; the full (timed, site-prefixed) callback array is kept as a plain field, and each
   request builds its complete tool list from scratch via `toolsForSite(site)`, passed only
   through the per-call override.

**Built:**
- `vcc-mcp-server/sites.conf` — site registry (`site|tooltype|host|port`), all three sites
  pointing at the same local `localhost:8091`/`8092` for Stage 1.
- `scripts/site-reachability-check.sh` — TCP-probes every `sites.conf` row, writes only
  reachable ones as `spring.ai.mcp.client.sse.connections.<site>__<tooltype>.url=...` into
  `vcc-mcp-server/site-connections.properties`. This is the mitigation for an
  **already-documented failure mode in this exact codebase** (Phase 6, RAG resumption): an
  unreachable SSE connection times out MCP init after 20s and kills the aggregator's startup
  *entirely*, not just that one connection. Excluding an unreachable entry before the
  aggregator ever starts means it's never attempted, so it can't be the thing that kills
  startup.
- `vcc-mcp-server/application.yml` — static `connections:` block removed; imports
  `site-connections.properties` via `spring.config.import` instead.
- `McpConfig.java` — `aggregatedToolCallbackProvider` rebuilt on `SyncMcpToolCallbackProvider.builder()`
  with a custom site-aware `McpToolNamePrefixGenerator`.
- `AgentController`/`AgentService` — `site` added as an optional param on both `/agent/ask`
  endpoints, defaulting to `expresso` when absent; `toolsForSite(site)` filters the full
  callback array by `"<site>__"` prefix, with a documented fallback to the default site if a
  site name matches zero tools (logged at WARN, not silently swallowed).
- Frontend: in-memory `useState` site selector in `AssistantPanel.tsx` (three buttons —
  Expresso/Qcell-SL/Qcell-Gambia — **no localStorage**, per CLAUDE.md §5), `site` threaded
  through `askQuestion()` on every call.

**Verified live, in this order:**
1. All three sites answer the same question correctly (`3,510,895`, identical — expected,
   same local backend) — but the tool-invocation log shows three **distinct** tool names
   actually called: `expresso__getTotalSubscriberCount`, `qcellsl__getTotalSubscriberCount`,
   `qcellgambia__getTotalSubscriberCount` — proving the routing/namespacing/filtering chain
   works end to end, not just that the answers happen to match.
2. Aggregator federated **60 tools** (20 per site × 3 sites) with all sites reachable.
3. **Failure-mode mitigation demonstrated, not just described**: temporarily pointed
   `qcellgambia`'s rag-tool entry at a closed port (`8099`), re-ran the reachability script —
   it correctly excluded only that one entry (5 reachable, 1 excluded) — then restarted the
   aggregator: it came up in under 2 seconds with **57 tools** (60 − 3, only the excluded
   site's rag-tool subset missing; its database-tool subset stayed). Restored the correct
   config afterward and re-verified all three sites back to 60 tools and correct routing.

**Not done — explicitly Stage 2, deployment work, per your instruction:** real per-site IPs.
All three sites still point at the identical local backend, so this proves the plumbing, not
real per-site data separation. The dashboard tiles (Calls Per Minute, Total Calls, Live
Calls) are **not** part of this build — those poll MySQL directly, bypass MCP entirely, and
need their own per-site `DataSource` registry (a separate, already-designed extension to this
plan, not built this pass).

### 10.11 Multi-site — Stage 1.5: selector lifted page-level, call tiles follow it

§10.10's selector lived inside `AssistantPanel` — it only governed the chatbot. This stage
moves it up so the whole dashboard follows one selection.

**Found while scoping:** all three call tiles (Calls per minute, Total calls, Live Calls
chart) turn out to be fed by a single `fetchLiveCalls()` poll in `Dashboard`
(`routes/index.tsx`), not three separate calls — simpler to wire than expected.

**Changed:**
- `Dashboard` now owns the `SITES` list and the lifted `site` state (in-memory `useState`,
  still no localStorage per CLAUDE.md §5) — moved out of `AssistantPanel`, which now takes
  `site` as a prop instead.
- The `"<site> · Live Monitoring"` label reads from `site` instead of a hardcoded `"Expresso"`.
- The live-calls polling `useEffect` now depends on `site`: switching the selector tears down
  the old interval and immediately re-fetches (not waiting up to 5s for the next tick), and
  clears the chart history so it doesn't show a mix of two sites' bars.
- New page-level selector UI sits next to the hero label, governing the label, the tiles, and
  (passed down as a prop) the chatbot — one selection, one place.
- `fetchLiveCalls(site)` and `GET /api/live-calls?site=...` — the backend **echoes** the site
  back but, stated plainly in both the frontend and backend code comments, does **not** yet
  return different numbers per site. `LiveCallService` has one shared `JdbcTemplate` against
  one local DB — there's no per-site `DataSource` registry yet (still the not-built extension
  flagged in §10.10). This was a deliberate choice, not an oversight: wire the parameter
  through honestly, don't fabricate per-site data that doesn't exist.

**Verified live:**
- `GET /api/live-calls?site=expresso|qcellsl|qcellgambia` — each echoes its own `site` field
  correctly, identical `totalCalls`/`callsToday`/`callsLastMinute` numbers across all three
  (expected — one shared backend).
- Chatbot question with `site=qcellsl` still routes to `qcellsl__getTotalSubscriberCount`
  (proving the lifted state reaches `AssistantPanel` the same as before, just via a prop
  instead of its own internal state).
- `AssistantPanel.tsx` confirmed to have zero leftover `SITES`/`setSite` references — the
  selector exists in exactly one place on the page now, not two.
- `tsc --noEmit` clean.

### 10.12 Teleswitch/FreeSWITCH ESL — multi-site client built, verified against a mock server

CLAUDE.md's Phase 2 roadmap always planned this; it was never built — `vcc.freeswitch.host`
had been empty since day one, only a TCP-reachability health-check stub existed. Built for
real this session, at the user's repeated request, extended for multi-site from the start.

**Confirmed from the architecture doc first:** in this deployment, Teleswitch *is* FreeSWITCH
("customized 'TeleSwitch'... built on an open-source/free switch base") — connecting to
Teleswitch's ESL port is connecting to FreeSWITCH itself, not a separate box (worth
reconfirming live per site with `ss -lntp | grep 8021`, since CLAUDE.md's own caution about
Teleswitch being merely an ESL *client* elsewhere still applies in general).

**Built:**
- `TeleswitchEslConnection` — one persistent **inbound** ESL socket (we connect out; the
  opposite of FreeSWITCH's outbound/call-control mode) implementing the real wire framing:
  Content-Type/Content-Length envelopes, the `auth`/`+OK accepted` handshake, `event plain
  CHANNEL_CREATE CHANNEL_HANGUP` subscription (never `ALL` — floods a busy switch). Maintains
  a live channel count (net of create/hangup) and a periodically-reset calls-this-minute
  counter; reconnects with a 5s backoff on any failure, indefinitely.
- `TeleswitchEslRegistry` — one connection **per site**, read from `teleswitch-esl.conf`
  (`site|host|port|password` rows, absolute path — learned the CWD-resolution lesson from
  `site-connections.properties` again and used an absolute default immediately this time). A
  site absent from the file reports `configured:false`, never a fabricated value.
- `GET /api/freeswitch/live?site=...` and a new "Live channels (switch)" dashboard tile,
  deliberately kept separate from "Total calls" (DB history) — CLAUDE.md's own reasoning:
  if the switch shows channels moving but the DB tile doesn't, that gap itself means the
  recording pipeline's DB write is broken, a signal you'd lose if one tile replaced the other.

**Verified against a protocol-accurate local mock ESL server (`mock_esl_server.py`) — NOT
against a real FreeSWITCH/Teleswitch build, which has never been reachable from this
environment. That distinction is stated in the code's own class-level comment, not just
here.** What was actually proven, live:
- Full handshake + auth success + event subscription.
- Correct event parsing and counting: scripted 3× `CHANNEL_CREATE` + 2× `CHANNEL_HANGUP` →
  `liveChannelCount` settled at exactly 1, `callsThisMinute` at 3.
- Unconfigured site → honest `configured:false`, never fabricated.
- Mock server killed mid-session → `connected:false` with the real exception message
  surfaced, live count reset to 0 (not carried over as stale), **rest of the app (chatbot,
  DB tiles) completely unaffected** — proving per-site isolation, not just in theory.
- Mock server restarted → client auto-reconnected within one backoff cycle, **no restart of
  `vcc-mcp-client` needed**.
- Wrong password configured → distinct `"auth rejected: -ERR invalid"` error, not a generic
  connection failure — so a real deployment issue reads as "credentials," not "network," at
  a glance.

**Test artifacts cleaned up after verification** — mock server stopped, test
`teleswitch-esl.conf` removed, `vcc-mcp-client` restarted clean; confirmed it now honestly
reports `configured:false` for every site (nothing real is connected) rather than leaving a
stale test entry retrying a dead port forever.

**Not done:** real per-site ESL host/port/password for Expresso, Qcell-SL, or Qcell-Gambia —
none exist yet. This is the same "code proven, real credentials still needed" state as the
multi-site MCP routing work before it.

---

## 11. Open questions

| # | Question | Blocks |
|---|---|---|
| ~~Q-A~~ | ~~Phase 1 table decision~~ — **resolved: Option 2**, `vcc_portal_metrics` built, `incidents` deferred to Phase 5 | — |
| **Q-B** | **FreeSWITCH host IP** — the box that actually binds 8021. Note ESL is a *FreeSWITCH* interface; Teleswitch is an ESL *client*, so the Teleswitch IP may be the wrong box | ESL health entry (defaults to `NOT_CONFIGURED`, no fake data) |
| Q-C | `vcc_rate_plan` or `vcc_rate_plan_new`? Tools read the old one; `_new` adds `try_buy` | Rate-plan accuracy |
| Q-D | Real log access — `/home/vccuser` exists but is permission-denied | Real log parsing |
| ~~Q-E~~ | ~~Sequencing~~ — **resolved: Phase 2 next**, not 3/4 | — |
| Q-F | Confirm `left_msisdn` / `check_msisdn` / `vcc_dump_data` (~2.6GB of generator scratch) are safe to exclude from growth tiles | Phase 5 accuracy |

---

## 12. Files delivered

| File | Purpose |
|---|---|
| `docs/STATUS.md` | this document |
| `docs/phase0-data-sources.md` | Phase 0 audit — schema, service types, shard proof, upstream verdicts |
| `docs/runbook-local.md` | how to run, verify, and read logs; known issues |
| `docs/db-users.md` | `vcc_ro` + `vcc_portal` grant SQL, per-service switch matrix, the `PROCESS` warning |
| `scripts/stack.sh` | full stack control (backend + frontend, scoped subcommands) |
| `scripts/backend.sh` | backend-only runner — safe while the frontend is running |
| `*/src/main/resources/log4j2-spring.xml` | file logging for all 5 services |

Modified: `CLAUDE.md` (§2 model name), `vcc-mcp-client/application.properties` (model),
`vcc-mcp-server/application.yml` (paused connections), plus logging inside 15 Java files.

**Phase 1 additions:** `docs/phase1-foundation.md`, `db/migrations/001_vcc_portal_metrics.sql`,
`db/migrations/002_vcc_portal_user.sql`, plus 5 new Java classes in `vcc-mcp-client`
(`PortalMetricsRepository`, `MetricSamplerService`, `ServiceHealthService`,
`MetricsController`, `HealthController`).

**Phase 2 additions:**
- `docs/phase2-batch1.md`, `phase2-batch2.md`, `phase2-batch3.md`
- `db/migrations/003_tool_invocations.sql`
- `vcc-mcp-client`: `TimingToolCallback`, `AgentLatencyTracker`, `ToolInvocationRepository`,
  `McpConnectionHealthService`, `AgentMetricsController`, `McpHealthController`
- `vcc-mcp-server`: `McpConnectionHealthService`, `McpHealthController` (its first
  `@RestController` — previously exposed only the MCP SSE transport)
- `telemune-vcc-portal/src/components/vcc/` (11 files) + `src/hooks/` (2 files) — the
  958→160-line route refactor plus 5 new panels: `ServiceStatusStrip`, `AgentLatencyPanel`,
  `ToolActivityPanel`, `QaFeedPanel`, `McpConnectionPanel`

**Phase 6 additions:**
- `vcc-rag-tool`: `splitter/MarkdownSectionSplitter.java` (used),
  `splitter/HeadingAwareTextSplitter.java` (built for an excluded PDF, unused for now),
  `VccRagService.checkOllamaReachability()` + Markdown ingestion path,
  `GET /rag/ollama-health` in `PdfIngestionController`
- `vcc-rag-tool/vcc-docs/VCC_Documentation_RAG_corrected.md` — the indexed doc (corrected
  with the 30s VM/VN rule and two new FAQ entries)
- `vcc-rag-tool/vcc-docs-excluded/` — the three conflicting documents, moved out so they
  can't be picked up by ingestion
- Modified: `vcc-mcp-server/application.yml` (`vcc-rag-tool` connection uncommented),
  `scripts/stack.sh` (`vcc-rag-tool` added to `SERVICES`/`BACKEND_PORTS`/`status`/`build`)

### ⚠️ Not done — needs you
- **The `vcc_ro` / `vcc_portal` account switch is deliberately deferred (2026-08-24
  decision) — running on the single `vcc` account for now, by choice, not oversight.**
  Correction to an earlier note in this file: it previously said the accounts had been
  created; re-checked live this session and that was wrong — `db/migrations/002_vcc_portal_user.sql`
  has **never actually been run**, `vcc_ro`/`vcc_portal` do not exist, and both
  `vcc-database-tool` and `vcc-mcp-client` still connect as `vcc` with `ALL PRIVILEGES` on
  `vcc.*` + `SUPER`. This is **pre-production hardening, pending `CREATE USER` access**:
  `vcc@192.168.1.91`'s only global privilege is `SUPER` (confirmed via
  `information_schema.USER_PRIVILEGES`), and `SUPER` does **not** imply `CREATE USER` in
  MariaDB — migration 002's `CREATE USER IF NOT EXISTS` lines need a higher-privileged
  account to run. **Revisit before production.**
- **SQL write-guard: confirmed already in place, verified, closed as satisfied.** The
  concern behind the account switch (an LLM-composed query running a write even on the
  `vcc` account) is already covered by `vcc-database-tool`'s existing `executeGuardedSelect`
  (§5, [VccDatabaseTools.java:158](../vcc-database-tool/src/main/java/com/telemune/tool/database/tools/VccDatabaseTools.java#L158)) — the guard on `runSelectQuery`, the **one** tool
  where the LLM composes free-text SQL; every other `@Tool` method uses fixed, hardcoded SQL
  templates with only parameterized values from the LLM, never LLM-composed SQL text. Verified
  this session with a live battery of attacks (rejected before touching the database, in every
  case): `INSERT`/`UPDATE`/`DELETE`/`DROP`/`ALTER`/`TRUNCATE`/`REPLACE`/`GRANT`,
  multi-statement injection (`SELECT 1; DROP TABLE ...`), and `INTO OUTFILE`. No second guard
  was built — would have been duplicate code next to something already working. Two decisions
  made, not open: skip adding `call` to the keyword blacklist (no stored procs are exposed
  through any tool; revisit only if that changes). **Known low-priority edge case, not
  fixed:** a legitimate query containing a semicolon inside a string literal (e.g.
  `WHERE name = 'a;b'`) is rejected as "multi-statement" by the guard's semicolon check —
  fails safe (over-rejects, never under-rejects), and no current tool usage needs semicolons
  in literals, so left as-is.
- **FreeSWITCH host** (Q-B) — still not set; ESL health reports `NOT_CONFIGURED`.
- ~~Ollama reachability and the voicenote (`0100`) doc note~~ — **resolved, Phase 6 (§9)**:
  Ollama confirmed reachable, doc corrected with the 30s rule, RAG live.

### 10.13 Flexible time-window call-count questions — real bug found and fixed (2026-09-02)

User asked whether the agent reliably answers "how many calls in 1 hour"-style questions.
Live test found a real bug: `getLiveCallCount` (`VccDatabaseTools.java`) was the **only**
call-count tool in the whole codebase, hardcoded to exactly "last 1 minute." Asked "How many
calls in the last hour?", the model reused that 1-minute tool and then **verbally
extrapolated** ("the call volume in the last hour would also be very low or nonexistent")
instead of running a real 1-hour query. The returned number (0) was only coincidentally
correct — confirmed by direct SQL that the dev DB's `vcc_fwd_call_logs` data is old/synthetic
(dated 2026-07-21) — not because the model computed anything. A clear violation of CLAUDE.md
§5 "never fabricate metrics," happening silently.

**Fix, two parts:**
1. New `@Tool getCallCountForPeriod(String period)` in `VccDatabaseTools.java` — parses free
   text ("1 hour", "24 hours", "30 minutes", "today", "this week") into a whitelisted
   `PeriodUnit` (`MINUTE`/`HOUR`/`DAY`/`WEEK` only — the raw string is never interpolated into
   SQL, only the validated integer amount and the enum name are) and always runs a real
   time-bounded `COUNT(*)` query. `getLiveCallCount`'s tool description narrowed to
   "right now"/"live" only, explicitly pointing elsewhere for any other span.
2. `AgentService`'s system prompt — added an explicit `NEVER EXTRAPOLATE A NUMBER` rule plus
   five concrete few-shot examples mapping phrasings ("in the last hour", "in the last 24
   hours", "today", "this week", "in the past 30 minutes") to `getCallCountForPeriod` calls.
   **The abstract rule alone was not enough** — first test after adding the new tool still
   showed the model calling `getLiveCallCount` for a "1 hour" question and relabeling its
   1-minute answer (caught via the tool-invocation log, not just the phrased answer — this is
   why that log exists). Only after adding the concrete few-shot examples did routing become
   reliable. Notable since the model is `gpt-4o-mini` (chosen 2026-08-26 for cost/speed, see
   §10.8) — a weaker instruction-follower than `gpt-4o`; concrete examples mattered more than
   they would on the larger model.

**Verified live**, across sites, via `/api/agent/tools`: "1 hour"/"24 hours"/"today"/"this
week"/"in the past 30 minutes" (unseen exact phrasing) each triggered
`<site>__getCallCountForPeriod` with the right period parsed out; "right now" still correctly
used `<site>__getLiveCallCount`. Tested on `expresso`, `qcellsl`, and `qcellgambia` — correct
site prefix on every call.

**Not addressed, still an open reliability gap:** this is a prompt-engineering fix, not a
deterministic guarantee — `gpt-4o-mini` could still misroute an untested phrasing. No
deterministic backstop was added at the `AgentService` layer (it does have its own
`jdbcTemplate` from the existing `<tool_call>` safety net, §2) because that connection is the
shared local DB, not site-routed — a bypass there would silently ignore the selected site and
regress the multi-site work in §10.10/§10.11. If misrouting recurs after deployment, revisit
with either a stronger model for this one call-count classification step, or a regex
pre-router in `AgentService` that still dispatches through the per-site MCP tool rather than
querying `jdbcTemplate` directly.

### 10.14 Date-based subscriber counts — investigated, real bug fixed (2026-09-02)

User reported three different wrong behaviors for "subscribers on <date>" questions: returned
the current grand total (3,510,895) for "10 Feb 2025" as if it were that date's count;
invented the year 2023 for "29 September" and said zero; flatly refused "2026-09-13". Root
cause: no tool answered subscriber counts as-of a date, so the model flailed differently each
time.

**Investigated before building anything**, per instruction:
- **"Registered by date X" is real and directly supportable.** `DATE_REGISTERED` exists on
  every `vcc_subscription_master_N` shard, real range 2024-09-06 → 2026-07-16, zero NULLs.
  Verified with a real query summed across all 10 shards: 10 Feb 2025 → **20** subscribers —
  vs. the 3,510,895 the agent had actually been returning for that question.
- **"Active as of date X" is a genuinely different number, NOT safely built from
  `vcc_mailbox_log` alone, and deliberately NOT shipped.** Reconstructed it via a window
  function (latest `S`/`U` event per MSISDN+SERVICE_TYPE before the cutoff) and it happened to
  match the `DATE_REGISTERED`-based count exactly for the sample date — but only because
  unsubscribes are nearly nonexistent in this data (3 of 357,856 events in shard 0), and
  `vcc_subscription_master` only ever holds a subscriber's *current* row (confirmed: a row's
  `DATE_REGISTERED` reflects the most recent (re-)subscription, not necessarily the original
  one — one of the 3 unsubscribed MSISDNs re-subscribed a minute later and its current row
  shows that later date). In real production data with real churn, `DATE_REGISTERED <= X`
  will silently **undercount** by excluding anyone who registered before X and has since fully
  unsubscribed with no resubscription — their row no longer exists to count.
  **Deliberately deferred, not built**: a true point-in-time "active as of X" reconstruction
  from `vcc_mailbox_log` is real and technically possible, but unvalidated at production scale
  and risks becoming a second, subtly-different-but-similarly-named number next to the one
  just fixed. Revisit if/when real production churn data is available to validate it against.
- **MSISDN `220833000017` "no subscriber found" — not a bug.** Checked all 10 shards
  directly: the number doesn't exist anywhere in this DB. Every real number here uses the
  `221` (Senegal/Expresso) prefix; `220833000017` is Gambia-format (`220`) — same
  synthetic/site-mismatch pattern as prior sessions, not a defect. `traceMsisdn` already falls
  back across all shards and reported honestly.

**Built, on the investigation's basis:**
1. `VccDatabaseTools.getSubscriberCountAsOfDate(String date)` — sums
   `DATE_REGISTERED <= date` across every confirmed shard (via the existing
   `subscriptionTablesToScan()`, so it also works in `SINGLE_TABLE` mode). Phrases its result
   as *"subscribers currently recorded as registered on or before X"* — never "active as of".
2. Deterministic validation inside the tool, ahead of any LLM reasoning: a year-presence regex
   check runs on the raw input FIRST (so no formatter pattern can be reached without one); a
   list of `DateTimeFormatter`s (ISO, `d MMM yyyy`, `MMMM d yyyy`, `dd/MM/yyyy`, etc., all
   case-insensitive) is tried in order; a parsed date after `LocalDate.now()` returns a
   `FUTURE_DATE:` message instead of a count. No year, no parse, and future-date are three
   distinct, non-guessing responses — the tool decides, not the model.
3. `AgentService`'s system prompt: `getSubscriberCountAsOfDate` is now the ONLY tool for a
   date-bearing subscriber question; `getTotalSubscriberCount`'s entry is now explicitly
   scoped to "CURRENT total ONLY, with NO date mentioned"; an instruction tells the model to
   pass the date text verbatim (never resolve/guess a year itself) and to relay a `CLARIFY:`/
   `FUTURE_DATE:` result plainly rather than substituting its own guess.

**Verified live** via `/agent/ask` + `/api/agent/tools` (confirming the actual tool called, not
just the phrased answer):
| Question | Tool called | Result |
|---|---|---|
| "subscribers on 10 Feb 2025" | `getSubscriberCountAsOfDate` | "...registered on or before 2025-02-10: 20" (was: current total 3,510,895) |
| "subscribers on 29 September" (no year) | `getSubscriberCountAsOfDate` | "CLARIFY: ... doesn't include a year" (was: invented 2023, said zero) |
| "subscribers on 2026-09-13" (future) | `getSubscriberCountAsOfDate` | "FUTURE_DATE: ... hasn't happened yet ... current total instead if you'd like" (was: flat refusal) |
| "subscribers on blorptember fifty+th" (garbage, no year) | `getSubscriberCountAsOfDate` | correctly hit the no-year branch |
| "subscribers on blorptember 45th, 2025" (garbage, WITH year) | `getSubscriberCountAsOfDate` | correctly hit the separate unparseable-date branch: "CLARIFY: I couldn't understand..." |
| "how many total subscribers" (no date, sanity check) | `getTotalSubscriberCount` | "Total VCC subscribers: 3,510,895" — unaffected |

### 10.15 Expiry-date questions — future-date guard was scoped too broadly, fixed (2026-09-02)

Follow-up bug from §10.14: "how many subscribers expire on 2026-09-13" got a `FUTURE_DATE`
rejection meant for registration questions. Root cause: `getSubscriberCountAsOfDate` was the
only date tool that existed, so an expiry question got misrouted to it, and its future-date
guard (correct for registration — nobody registers in the future) fired on a question where a
future date is completely normal (that's what an expiry date is).

**Investigated `EXPIRY_DATE` first**, same column detection discipline as §10.14: real range
`2024-09-15` → `2026-07-23` across shard 0, zero NULLs. Sample query, summed across all 10
shards:
```sql
SELECT COUNT(*) FROM vcc_subscription_master_N WHERE DATE(EXPIRY_DATE) = '2025-08-29';
```
→ **435,098** (44918+43475+43683+43240+43333+43432+43558+42862+43327+43270) — a real nonzero
result confirming the column and query are sound, not just a zero-everywhere coincidence.

**Built:**
- `getSubscribersExpiringOn(date, comparison)` — new tool, reads `EXPIRY_DATE` (never
  `DATE_REGISTERED`), summed across `subscriptionTablesToScan()`. `comparison` selects exact
  date (`"on"`, default), `<=` (`"by"`/`"before"`), or `>=` (`"after"`). Deliberately has **no**
  future-date guard — future is the normal case for an expiry date.
- Refactored the shared date-parsing logic (year-presence check, then a list of
  case-insensitive `DateTimeFormatter`s) out of `getSubscriberCountAsOfDate` into a private
  `parseFlexibleDate()` helper returning a `ParsedDate` record, so both tools give identically
  worded "no year"/"can't parse" responses and neither tool re-implements the parsing. The
  helper deliberately does NOT judge past-vs-future itself — each tool applies its own policy
  (registration: reject future; expiry: no restriction) after parsing succeeds.
- System prompt: split into two clearly distinct tool entries with an explicit column
  difference callout ("EXPIRY_DATE, not DATE_REGISTERED") and a "never use one for the
  other's question" instruction in both directions. Added an explicit phrasing rule so an
  expiry answer is never worded as a registration/"as of" answer or vice versa.

**A second bug surfaced during verification, also fixed**: the first pass at wording the
future-date rule directly in the tool description (*"a future date is INVALID... the tool
will say so"*) taught the model the rule well enough that it started **answering the
registration future-date case directly from its own reasoning, without calling the tool at
all** — confirmed via `/api/agent/tools` showing no `getSubscriberCountAsOfDate` invocation
for that request, despite a plausible-sounding correct-looking answer. This is the same
failure class as §10.10's "safety net" concern: a confidently-worded answer that happened to
be right this time, arrived at by the model's own reasoning instead of the deterministic tool
— exactly what §10.14's `NEVER EXTRAPOLATE` rule exists to prevent, just not caught by it
because the shortcut here wasn't a wrong number. Fixed by rewording both tool-selection
entries to an explicit imperative ("YOU MUST CALL THIS TOOL... answering directly without
calling it is exactly the kind of guess this system forbids, even if your guess would happen
to be right") instead of explaining the *reasoning* behind the guard, which had been inviting
the model to replicate that reasoning itself rather than delegate to the tool. Re-verified
after the fix: the tool log now shows a real `getSubscriberCountAsOfDate` call for every
registration-future-date test, including repeats of the same question.

**Verified live**, via `/agent/ask` + `/api/agent/tools`:
| Question | Tool called | Result |
|---|---|---|
| "subscribers expire on 2026-09-13" (future) | `getSubscribersExpiringOn` | "Subscriptions expiring on 2026-09-13: 0" — real query, real (zero) answer, no rejection |
| "subscribers expire on 29 August 2025" (real data) | `getSubscribersExpiringOn` | "Subscriptions expiring on 29 August 2025: 435,098" — matches the direct-SQL sample above |
| "subscribers registered on 2026-09-29" (future) | `getSubscriberCountAsOfDate` | "FUTURE_DATE: 2026-09-29 hasn't happened yet..." — still correctly rejected, now via a real tool call every time |

### 10.16 Single-day new-registrations tool — split from the cumulative one (2026-09-08)

`getSubscriberCountAsOfDate` (§10.14) only ever answered "how many subscribers existed by
date X" (cumulative). No tool answered "how many registered on that ONE day" — a genuinely
different, much smaller number that a naive re-use of the cumulative tool would badly
misrepresent.

**Verified first** with direct SQL for 10 Feb 2026, summed across all 10 shards:
```sql
-- single-day
SELECT COUNT(*) FROM vcc_subscription_master_N WHERE DATE(DATE_REGISTERED) = '2026-02-10';
-- cumulative
SELECT COUNT(*) FROM vcc_subscription_master_N WHERE DATE_REGISTERED <= '2026-02-10 23:59:59';
```
Single-day: **3,193**. Cumulative: **3,001,422** — nearly a thousand-fold difference,
confirming these are genuinely distinct questions, not a rounding nuance.

**Built** `getNewSubscribersOnDate(date)` — reuses the existing `parseFlexibleDate()` helper
(§10.15) for identical "no year"/"can't parse" handling, keeps the same future-date rejection
policy as the cumulative tool (registration, unlike expiry, can't happen in the future), and
is worded distinctly in its own return value ("SINGLE-DAY total... that day only, not
cumulative") so the two tools' raw output can never be mistaken for each other even before
the LLM rephrases it. Reworded `getSubscriberCountAsOfDate`'s own description and return
value to explicitly say "CUMULATIVE"/"all prior days included", and cross-referenced each
tool's description against the other so the model is told which phrasings belong where and
warned that using the wrong one gives an order-of-magnitude-different number.

**Verified live** via `/agent/ask` + `/api/agent/tools`, including phrasing variants beyond
the two the user specified:
| Question | Tool called | Result |
|---|---|---|
| "subscribers registered on 10 Feb 2026" | `getNewSubscribersOnDate` | "New subscribers registered on 10 Feb 2026: 3,193" |
| "new subscribers on 10 Feb 2026" (variant phrasing) | `getNewSubscribersOnDate` | same, 3,193 |
| "subscribers were there on 10 Feb 2026" | `getSubscriberCountAsOfDate` | "...registered on or before 10 Feb 2026: 3,001,422" |
| "subscribers by 10 Feb 2026" (variant phrasing) | `getSubscriberCountAsOfDate` | same, 3,001,422 |

Both match the direct-SQL numbers above exactly, and the tool-invocation log confirms each
question hit its own distinct tool rather than one being reused for the other.

### 10.17 Date-range registration questions — dropped the start date, fixed (2026-09-08)

Bug: "total subscribers registered between 10 Feb 2026 and 20 Feb 2026" fell back to
`getSubscriberCountAsOfDate` (only takes one date) with the END date, silently dropping the
START date — returning "registered on or before 20 Feb: 3,032,739", which wrongly includes
everyone registered before 10 Feb too.

**Verified the fix reconciles against the DB before/after building**, summed across all 10
shards:
```sql
-- range
SELECT COUNT(*) FROM vcc_subscription_master_N
  WHERE DATE_REGISTERED >= '2026-02-10 00:00:00' AND DATE_REGISTERED <= '2026-02-20 23:59:59';
-- => 34,510
-- on-or-before 20 Feb minus on-or-before 9 Feb
-- => 3,032,739 - 2,998,229 = 34,510 — reconciles exactly
```

**Built** `getNewSubscribersBetween(fromDate, toDate)` — inclusive range on `DATE_REGISTERED`,
reusing `parseFlexibleDate()` for both ends (§10.15/§10.16 pattern). Validates both dates
independently, rejects `from > to` with a `CLARIFY:` message rather than silently swapping
them, and applies the same future-date policy as the other registration tools (a range partly
or wholly in the future is invalid, since registration can't happen in the future — unlike
expiry). System prompt updated to explicitly warn that stuffing a two-date question into
`getSubscriberCountAsOfDate` is the exact mistake that caused this bug, and that tool's
description now says outright it takes only one date and will silently misbehave if asked to
cover a range.

**Verified live** via `/agent/ask` + `/api/agent/tools`:
| Question | Tool called | Result |
|---|---|---|
| "registered between 10 Feb 2026 and 20 Feb 2026" (the reported bug) | `getNewSubscribersBetween` | "Subscribers registered between 2026-02-10 and 2026-02-20: 34,510" — matches DB reconciliation exactly |
| "registered from 10 Feb 2026 to 20 Feb 2026" (variant phrasing) | `getNewSubscribersBetween` | same, 34,510 |
| "registered between 20 Feb 2026 and 10 Feb 2026" (reversed order) | `getNewSubscribersBetween` | "CLARIFY: the start date... is after the end date..." — correctly rejected, not silently swapped |
| "subscribers by 20 Feb 2026" (single-date cumulative, regression check) | `getSubscriberCountAsOfDate` | unaffected — "...registered on or before 2026-02-20: 3,032,739" |

### 10.18 Dashboard tiles (direct-DB-poll path) — genuinely per-site now (2026-09-11)

Previously (§10.11): the `site` param on `/api/live-calls` was accepted and echoed back in the
response, but `LiveCallService` had ONE shared `JdbcTemplate` against one local DB, so
"Calls per minute" / "Total calls" / the Live Calls chart never actually differed by site —
only the chatbot's MCP tool-routing was genuinely per-site. Also relevant this session:
`vcc-mcp-server/sites.conf` was updated with the real per-site IPs (Expresso `10.71.0.45`,
Qcell-SL `10.130.5.12`, Qcell-Gambia `10.223.4.78`) for the eventual real deployment — from
this dev machine those are correctly unreachable, so the aggregator now runs with 0 MCP tools
(verified it still boots cleanly rather than crashing — the reachability filter from §10.10
doing its job). That made this the right moment to fix the tiles' side too, kept
**independent of that MCP path entirely** (same intentional split as CLAUDE.md §2/§4:
chatbot → LLM/MCP, tiles → direct DB poll).

**Built**, mirroring the existing `TeleswitchEslRegistry`/sites.conf pattern (§10.12) rather
than inventing a new shape:
- `site-databases.conf` (new, in `vcc-mcp-client/`) — `site|jdbcUrl|username|password` rows.
  All three sites deliberately point at the same local dev DB for now (Stage 1 style, same as
  the chatbot's original sites.conf) — swapping one row's URL/credentials to a real site
  database is the only change needed later, no code change.
- `SiteDataSourceRegistry` (new `@Service`) — reads that file at `@PostConstruct`, builds one
  pooled `HikariDataSource` (`maximumPoolSize=3` — tile polling, not request traffic) +
  `JdbcTemplate` per site. `jdbcTemplateFor(site)` returns `null` for an unknown site rather
  than silently reusing another site's connection.
- `LiveCallService` rewritten from one shared `JdbcTemplate` + 3 `AtomicLong`s to a
  `Map<site, SiteCounts>`, each site's 3 counters refreshed against ITS OWN `JdbcTemplate` on
  the same 5s/30s schedule as before. Unknown/blank site falls back to `expresso` with a
  logged warning (same convention as `AgentService.toolsForSite`).
- `LiveCallController` and `AgentService`'s safety-net branch (the one raw-`<tool_call>`
  fallback that calls `liveCallService` directly) both updated to pass the real resolved site
  through instead of the old no-arg calls.
- `MetricSamplerService` (the `vcc_portal_metrics` history sampler) deliberately LEFT
  single-site (passes `null` → default) — that table has no `site` column at all
  (`metric, value, ts` only), so making its history genuinely per-site is a schema change,
  explicitly out of scope for this fix and commented as such at the call site.

**Verified live**: started the aggregator with `sites.conf` pointing at the real (from-here
unreachable) site IPs — confirmed it still boots cleanly with 0 MCP tools, proving the
reachability filter isn't just a startup nicety. Started `vcc-mcp-client` and confirmed via
its own startup log **three separate HikariCP pools with three separate live JDBC
connections** (`site-db-expresso`, `site-db-qcellsl`, `site-db-qcellgambia`, distinct
`ConnectionImpl@...` object hashes) — genuine per-site plumbing, not one connection relabeled.
`/api/live-calls?site=expresso|qcellsl|qcellgambia` each returned real (currently identical,
since Stage 1) numbers from three independent queries; `?site=nonexistent` correctly logged
the fallback warning and returned Expresso's numbers rather than a silent zero. Also
confirmed `AgentService`'s safety-net path still works end-to-end with the site-aware call:
"Live calls?" with `site=qcellsl` → "Live calls: 1." — a real number from that site's own
JdbcTemplate, not a stale no-arg call.

**Still not done** (unchanged from before, restated for clarity): making the *numbers actually
differ* per site requires swapping each site's row in `site-databases.conf` to that site's
real database once deployed — pure config, no code change, exactly like `sites.conf` for the
chatbot side.

### 10.19 Gambia MCA/SMS call flow added to RAG docs, diagram feature enhanced (2026-09-11)

**Two unrelated pieces of work landed together this session**, both already covered above in
detail:

- **Mermaid diagram feature, iterated three times**: the flicker bug's real cause was a
  react-markdown gotcha (unstable `components`/`remarkPlugins` references remount the tree on
  every parent render) COMBINED with `AssistantPanel` re-rendering every ~5s from Dashboard's
  own tile polling — fixed for good only after wrapping the message bubble in `React.memo`
  keyed on message text (first fix alone still showed 12 remounts/12s; verified 0 after the
  memo fix, by tracking the actual SVG DOM node's identity across several poll cycles). Then
  added: brand-color theming (`themeVariables`), a deterministic post-render regex that tags
  every real edge with Mermaid's own built-in `edge-animation-fast` class (flowing dashes —
  verified via the Web Animations API's `currentTime`, not just CSS presence, since
  `getComputedStyle` proved unreliable for this in headless Chrome), and real vector icons via
  `@iconify-json/fa6-solid` registered through `mermaid.registerIconPacks()` — the model is
  given a fixed, verified list of ~40 real icon names (phone, database, voicemail,
  tower-broadcast, etc.) it can reference in the new `id@{ icon: "fa6-solid:name", label: "..."
  }` node syntax, plus labelled `subgraph` grouping, so a diagram can never reference a
  nonexistent icon. Verified live: real icons + a subgraph cluster rendered for "the recording
  flow as a diagram," 0 render errors.

- **Gambia MCA/SMS call flow — added to the RAG doc, re-indexed, verified.** New §4.2.3 in
  `VCC_Documentation_RAG_corrected.md`, explicitly headed "GAMBIA-SPECIFIC" with a bolded
  site-scope warning that it does NOT apply to Expresso/Qcell-SL. Verified two real
  inconsistencies against the existing generic MCA flow (§4.2.2) before indexing, and
  documented both directly in the new section rather than silently smoothing them over:
  (1) the generic flow's subscriber-eligibility check happens at Recording War, checking
  Voicemail subscription, *before* the MCA Handler is ever reached; the Gambia flow's check
  happens *inside* `McaCallHandler` itself, against MCA subscription directly — a different
  decision point, not a contradiction. (2) the generic flow never describes a flag-down path
  or HLR request type codes at all — Gambia's flag-down (type 4) and the type-3/type-4
  numbering are new information specific to this section, not confirmed as generic-platform
  behavior. Also confirmed both referenced tables (`mca_call_detail`, `gmat_msg_store`) are
  real, existing tables in the live DB — not newly invented names.
  **Re-indexed** by restarting `vcc-rag-tool` (26 chunks now, up from 25) and, since that
  breaks the aggregator's and client's existing SSE connections to it, restarted
  `vcc-mcp-server` and `vcc-mcp-client` too so both reconnect fresh.
  **Verified live**: "What is the MCA call flow in Gambia?" (`site=qcellgambia`) → correctly
  answers from the new section, cites the source file, and states plainly that the flow "is
  specific to the Gambia deployment." Cross-checked isolation: "What is the MCA call flow?"
  (`site=expresso`, no "Gambia" in the question) → correctly returns the **generic** §4.2.2
  flow, not the Gambia one — confirming the Gambia content doesn't leak into other sites'
  answers just because it's in the same shared document.

**Part 2 (diagram of the Gambia flow) — options presented, nothing built yet**, pending the
user's choice between (a) enhancing the now-improved Mermaid/icon pipeline to also cover this
flow dynamically, or (b) a hand-built static diagram matching the reference image style the
user shared. See conversation for the full options writeup; revisit once decided.

### 10.20 Shared subscription flow added to RAG; wide-diagram sizing bug fixed (2026-09-11)

**Subscription flow (SMS interface + shared backend sequence) added to the RAG doc**, per a
flow the user provided — but per their explicit "do not guess it" instruction, stopped and
confirmed one ambiguous point before indexing rather than assuming: the user's step 6a said
the Rule Engine "sends a flag request to the HLR to enable the service" without stating
up/down, while their message separately second-guessed whether it should be flag-down. Checked
the existing doc first: `§5.1`/`§5.5` already define flag-up as *"to enable/flag the
service"* — the exact word "enable" the user's new step used. Asked via `AskUserQuestion`
with that evidence; user confirmed flag-up (type 3). Proceeded to merge the full branching
flow (already-subscribed / not-subscribed / charging-failure "low balance") into existing
`§5.1` and `§5.5` — reconciled into the existing sections rather than duplicated — and used
the confirmation to refine the earlier Gambia §4.2.3 caveat (§10.19): flag-up/type-3 is now
confirmed generic across sites; flag-down/type-4 remains Gambia-MCA-specific, no equivalent
exists in the shared flow.

**Immediately after, a real correction surfaced**: the user pointed out Gambia only actually
offers the MCA service — Voicemail and Voicenote are not available there at all. This
contradicted three "applies to all three services on all three sites" claims just written
into `§5.1`/`§5.5`. Fixed by distinguishing MECHANISM from AVAILABILITY throughout: the
Rule-Engine→HLR→Charging sequence is one shared mechanism used by whichever services a site
actually offers, but Gambia offers MCA only while Expresso/Qcell-SL offer all three — added an
explicit service-availability note to `§5.1` and reworded the `§5.5` callout and the
end-of-section note accordingly, rather than only patching one of the three overstated claims.

**Re-indexed** (rag-tool → aggregator → client restart sequence, same as §10.19) and
**verified live** both corrections:
| Question | Result |
|---|---|
| "How does SMS subscription work?" (expresso and qcellgambia) | Both answer correctly from the merged branching flow, sourced |
| "Which services are available in Gambia?" | "the only service currently available is MCA... Voicemail and Voicenote are not available" |
| "Can I subscribe to Voicemail in Gambia?" | "No... Qcell-Gambia only offers the MCA... Voicemail and Voicenote are not available" |
| "Which services are available on Expresso?" (regression check) | "three services: Voicemail, Voicenote, and MCA" — unaffected |

**Also fixed, surfaced while testing the Gambia MCA flow's diagram** (asked for as part of the
same conversation, testing that flows with branching render well): Mermaid emits
`width="100%"` on its root `<svg>`, which for a diagram wider than the chat bubble **shrinks
the whole thing down** to fit rather than overflowing — confirmed a 9-node branching diagram
(real size 1718×277) was rendering squished to ~470px wide, icons and labels overlapping and
illegible. The wrapper div's `overflow-x-auto` only helps if the SVG is allowed to exceed its
container instead of shrinking to match it. Fixed with `withNaturalSize()`: reads the
diagram's own `viewBox` (its real, unshrunk dimensions) and sets `width`/`height` from that
directly, so a wide diagram now overflows and scrolls at full legible size instead of
miniaturizing. Verified: the same Gambia diagram now renders at its full natural size with a
real, usable horizontal scrollbar (1771px content in a 1500px view), confirmed via the Web
platform's own `scrollWidth`/`clientWidth`, not just a visual glance.

### 10.21 Unbounded tool-retry loop — real Spring AI gap, hard-timeout fix (2026-09-17)

User reported errors on DB and RAG questions. Reproduced live: a DB question (`site=expresso`,
where `sites.conf` currently has database-tool pointed at real, from-here-unreachable
deployment IPs per §10.19/§10.20 — only 3 RAG tools available) hung with zero response for
over 2 minutes, eventually surfacing as an OpenAI `400 context_length_exceeded` — 128,491
tokens for a single question, 128,334 of it in `messages` alone (functions were only 157
tokens, ruling out a bloated tool-schema list as the cause).

**Root-caused with a live thread dump, not guessed.** `jstack` on the running process caught
the request thread 46 frames deep in `OpenAiChatModel.internalCall` → `internalCall` →
`internalCall` ... — a real, confirmed recursive tool-calling loop with **no built-in
iteration/depth limit in Spring AI 2.0.0-M4** (checked `ToolCallingChatOptions`'s decompiled
API surface directly — no max-iterations knob exists to configure). With `only 3 tools`
(RAG) available and no database tool able to answer a subscriber-count question, the model
kept re-invoking `searchVccDocuments` with reworded queries; each attempt's full result text
appended to the same conversation, compounding until the accumulated history blew past the
128k context window.

**Two-part fix, since the user explicitly asked to leave `sites.conf` untouched and fix the
underlying resilience gap instead:**
1. Added a "HARD STOP AFTER 2 ATTEMPTS" rule to the system prompt — advisory, not a real
   guarantee (LLM instructions can be ignored), but still worth stating explicitly since it
   directly names the actual observed failure mode (repeatedly rewording a RAG query).
2. **The real fix**: wrapped the model call in a `CompletableFuture` on a dedicated
   `Executors.newFixedThreadPool(8)`, bounded with `future.get(45, TimeUnit.SECONDS)`. On
   timeout: `future.cancel(true)` (best-effort interrupt — the underlying OpenAI HTTP call may
   not honor it immediately, but it frees OUR thread immediately regardless) and return an
   honest "that's taking too long... try rephrasing" message instead of hanging or eventually
   surfacing a raw JSON error blob. 45s chosen as generous headroom — real successful answers
   complete in a few seconds per `AgentLatencyPanel`'s own logged totals. Also added a
   dedicated catch for `context_length_exceeded` specifically, as a second-layer defensive
   message, in case a request ever legitimately takes longer than 45s of genuine (not
   runaway-loop) work before hitting that error.

**Verified live**: re-ran the exact same DB question — now fails cleanly at exactly 45s (not
2+ minutes) with the honest message, confirmed via the WARN log line naming the timeout.
Confirmed no regression: the same RAG question that already worked (§10.19/§10.20) still
answers correctly in ~6s. Confirmed the server stays fully healthy and responsive immediately
after a timeout fires (`5 UP, 0 DOWN` on `/api/health/services`) — the bounded, separate
thread pool means one runaway request never starves the ones that follow it.

**Not fixed, and can't be from our side**: the underlying Spring AI recursion-limit gap itself
is a library issue, not something patchable in application code beyond bounding it externally
as done here. If this library is upgraded past 2.0.0-M4 in the future, re-check whether a
native max-iterations option exists and prefer it over this timeout wrapper.

**Follow-up regression from the timeout fix itself, caught live while monitoring logs during
user testing, fixed same session**: moving the model call onto `modelCallExecutor`'s worker
thread meant every tool execution now ran there too — but `AgentLatencyTracker`'s per-request
context is a plain `ThreadLocal`, set on the ORIGINAL request thread in `begin()`. The worker
thread saw no context, so `recordTool()` logged `orphaned hits` and degraded every summary's
`toolTimingReliable` flag to false, even though the request itself completed fine. Fixed by
adding `captureContext()`/`bindContext()`/`clearContext()` to `AgentLatencyTracker` and having
`AgentService` explicitly hand the captured context across into the executor's lambda (clearing
it afterward, since pool threads are reused — never leak stale context into the next task).
Verified: same DB question, `orphanedToolHits: 0`, `toolTimingReliable: true`, and the real
`mcpDbMs` leg timing (384ms) correctly attributed instead of lost.

**Also, separately during this same live-testing session**: the user asked for DB questions to
actually work against their local `vcc` database rather than continuing to fail — added a
LOCAL override to `sites.conf` (all three sites' `database-tool` rows temporarily pointed at
`localhost:8093`, the port `vcc-database-tool` is running on since port 8091 is held by an
unrelated process on this box), with the real per-site deployment IPs commented out
immediately above each line, not deleted — trivial to restore for actual deployment. Re-ran
`site-reachability-check.sh` (now `6 reachable, 0 excluded`) and restarted the aggregator +
client. Verified live: "How many total subscribers?" → real answer (`Total VCC subscribers:
3,510,895`) in ~3s instead of the 45s timeout fallback.

### 10.22 Live Calls tile — timing/enable-disable made configurable (2026-09-17)

User asked to move hardcoded values (starting with Live Calls' 5s refresh and the ability to
turn the tile off) into properties, end-to-end — not just the backend constant, since the
frontend previously had its OWN separately-hardcoded poll interval (`LIVE_POLL_MS = 5000` in
`routes/index.tsx`) and refresh-caption text (`vcc_fwd_call_logs · 5s refresh` in
`LiveCallsChart.tsx`) that could silently drift out of sync with whatever the backend was
actually doing.

**Backend** (`LiveCallService`/`LiveCallController`): `@Scheduled(fixedRate = 5000)` and
`(fixedRate = 30000)` replaced with `fixedRateString = "${vcc.live-calls.fast-refresh-ms:5000}"`
/ `slow-refresh-ms`, plus a new `vcc.live-calls.enabled` flag checked at the top of both
scheduled methods (skips the query entirely when disabled — no DB load, not just a hidden
tile). `/api/live-calls` now returns `enabled`/`refreshMs` in the response, and omits the count
fields entirely when disabled rather than sending stale/zero numbers — same "honest disabled
state" convention already used for FreeSWITCH's `NOT_CONFIGURED`.

**Frontend**: `LiveCalls` type, `LiveCallsChart`, and the poll loop in `routes/index.tsx` all
now read `enabled`/`refreshMs` from that same API response instead of their own hardcoded
constants. The poll loop switched from `setInterval` (fixed at effect-setup time) to a
self-rescheduling `setTimeout` chain specifically so it can adopt a new cadence after learning
it from the backend's response — a `setInterval` can't do that once started.
`LIVE_POLL_FALLBACK_MS` (5000) remains only as the value used for the very first request
before any real backend value is known, or if a request fails — never the steady-state
cadence. `LiveCallsChart` gained a real disabled-state render (not just blank/greyed) when
`enabled=false`.

Properties added to `application.properties`:
```
vcc.live-calls.enabled=true
vcc.live-calls.fast-refresh-ms=5000
vcc.live-calls.slow-refresh-ms=30000
```

**Verified live, three ways, no code changes between them** — only property overrides via
`--vcc.live-calls.*` on the java command line:
1. Default: `/api/live-calls` → `refreshMs: 5000, enabled: true`.
2. `--vcc.live-calls.fast-refresh-ms=2000` → `refreshMs: 2000` in the response — confirms the
   property genuinely drives the cadence, not just documentation.
3. `--vcc.live-calls.enabled=false` → `{"enabled": false, "site": "expresso", "source":
   "vcc_fwd_call_logs"}` — no count fields at all. Confirmed in the browser too (screenshot):
   the other tiles show `—` (not stale/fake data) and the Live Calls panel renders a real
   "Disabled via vcc.live-calls.enabled=false on the backend" message.

**Scope note, not done in this pass**: this was the one concrete example the user gave,
built and verified end-to-end as the template. Other `@Scheduled(fixedRate = N)` call sites
following the exact same pattern, not yet converted: `DbMonitorService` (10s),
`LogMonitorService` (5s), `TeleswitchEslRegistry.resetWindows` (60s). Same mechanical change
each time (`fixedRateString` + a `${...}` property placeholder); flagged for the user to
prioritize rather than converted unprompted.

### 10.23 Real data-fabrication bug caught live on the real deployment, fixed (2026-09-17)

While the user was deploying to the real `telemune-agentic@10.100.1.57` / Expresso
(`10.71.0.45`) servers — `vcc-database-tool` not yet up on Expresso — the frontend answered
"Total subscribers" with **"Total VCC subscribers: 3,510,895."**, a real-looking number,
despite no database tool being reachable for that site at all. This is exactly the "never
fabricate metrics" rule (CLAUDE.md §5) being violated in practice, not just in theory.

**Root-caused, not guessed**: `AgentService`'s own `SYSTEM_PROMPT` phrasing-guidance section
contained a literal worked example with a REAL number from this project's dev database:
```
- Example (overall): "Total VCC subscribers: 3,510,895."
```
With zero database tools available for the site, the model had nothing real to report —
and it reached for this example, presenting it as if it were a genuine answer. The exact
number matching the dev database's real count (not a coincidence) is what made this so
dangerous: it looked completely legitimate.

**Fixed two ways:**
1. Replaced both literal number examples (`3,510,895` and `357,853`) in the prompt with an
   explicit `<N>` placeholder plus a direct instruction that `<N>` is never a value to reuse.
2. Added a new, explicit "NO TOOL AVAILABLE = SAY SO, NEVER ANSWER FROM MEMORY" rule stating
   plainly that if no database tool is present in the current request's tool list, the
   correct answer is "I don't have a working tool to answer that for this site right now" —
   never a number, regardless of how confident the phrasing would sound.

**Verified live**, reproducing the exact live-server condition locally: temporarily excluded
`expresso__database-tool` from `sites.conf` (commented out, reachability check re-run,
confirmed only `rag-tool` connected for `expresso`), then re-asked the same question against
a freshly rebuilt jar. Result: **no fabricated number** — the model made 26 real tool-call
attempts (visible in `AgentLatencyTracker`'s tool list — mostly repeated `getVccPolicyInfo`,
confirming yet again that the "stop after 2 attempts" prompt rule alone isn't reliably
followed by this model) before correctly falling back to the honest 45s-timeout message from
§10.21's fix, rather than the old hallucinated answer. The critical bug (fabricating a real-
looking number) is fixed; the residual 45s wait before that honest failure is a known,
separate, lower-severity rough edge from the same underlying "no hard iteration cap in Spring
AI 2.0.0-M4" limitation documented in §10.21 — safe now, just not fast in this one dead-end
case. Restored local `sites.conf` to its normal all-local-instance test config afterward.

**Action for the user**: redeploy the rebuilt `vcc-mcp-client-0.0.1-SNAPSHOT.jar` to the live
support server — this fix only takes effect once that jar is copied over and the service
restarted, same as any other code change in this project.
