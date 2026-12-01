# Phase 1 — Foundation (self-contained monitoring)

**Built and verified 2026-08-14.** Every value below was observed from a running stack, not
assumed. Live check: `./scripts/stack.sh verify` (checks 7 and 8 are Phase 1).

Scope per your Option 2 decision: **`vcc_portal_metrics` only — `incidents` deferred to
Phase 5.** No Phase 2 work started.

---

## 1. What was delivered

| Item | Status |
|---|---|
| `vcc_portal_metrics` table | ✅ created, receiving samples |
| `@Scheduled` sampling job, 3 tiers | ✅ all three tiers verified firing |
| `/api/metrics/...` controller pattern | ✅ 3 endpoints |
| `/api/health/services` service ping | ✅ 6 targets incl. FreeSWITCH ESL |
| `incidents` table | ⏸ deferred to Phase 5 (your call) |
| Frontend tiles | ⏸ Phase 2 — none written, by design |

Demoable by `curl`. There is deliberately no UI yet.

---

## 2. Metric catalog — 13 metrics, 3 tiers

Tiers were set from Phase 0 measurements. **Do not lower an interval without re-measuring.**

| Metric | Tier | Source | Cost |
|---|---|---|---|
| `calls.last_minute` | fast / 60s | `LiveCallService` cache | **0** — no DB query |
| `calls.today` | fast / 60s | `LiveCallService` cache | **0** |
| `db.slow_queries` | fast / 60s | `DbMonitorService` cache | **0** |
| `calls.total` | medium / 300s | `LiveCallService` cache | **0** |
| `health.vcc-mcp-server` | medium / 300s | health sweep cache | 0 |
| `health.vcc-database-tool` | medium / 300s | health sweep cache | 0 |
| `health.mysql` | medium / 300s | health sweep cache | 0 |
| `health.sarvam` | medium / 300s | health sweep cache | 0 |
| `health.freeswitch-esl` | medium / 300s | health sweep cache | 0 |
| `subscribers.total` | **slow / 3600s** | 10× shard `COUNT(*)` | 362 ms measured, **624 ms observed** |
| `subscribers.service.0010` | **slow / 3600s** | shards `GROUP BY SERVICE_TYPE` | ~1.8 s measured, **3369 ms observed** |
| `subscribers.service.0001` | **slow / 3600s** | *same single pass as above* | shared |
| `subscriptions.events_last_hour` | **slow / 3600s** | 10× `vcc_mailbox_log_*`, unindexed | ~1.7 s measured, **950 ms observed** |

**The fast and medium tiers add zero load to MySQL.** They read caches that
`LiveCallService` (5s), `DbMonitorService` (10s) and `ServiceHealthService` (30s) already
maintain. Only the slow tier issues queries.

Observed timings ran **higher than the Phase 0 measurements** (3.4 s vs ~1.8 s for the
per-service scan) — different cache state. That is exactly why these are hourly.

### Deliberate omissions
- **`0100` (voicenote)** — Phase 0 found 0 subscribers, so it would be a permanently flat
  series. One line to add when real data exists.
- **`health.freeswitch-esl` records nothing** while `NOT_CONFIGURED`. Writing `0` would be a
  fabricated metric implying we checked a host. It appears in the catalog as
  `(no data yet)` — hence 12/13 metrics have data.
- **`db.slow_queries` is skipped** when the DB monitor is itself in an error state: its alert
  list is empty then, and recording `0` would read as "healthy" when the truth is "unknown".

### Values confirmed against Phase 0
`subscribers.total = 3,510,895`, `0010 = 3,510,270`, `0001 = 620` — exact match with the
Phase 0 audit, i.e. the sampler reads the **authoritative shards**, not the dummy-inflated
parent table.

---

## 3. Endpoints

### `GET /api/metrics`
Catalog of every known metric with tier, latest value, and 24h sample count. Also returns
`metricsTableAvailable` and any `orphanedMetrics` (rows present for a metric the sampler no
longer writes — surfaced rather than silently dropped).

### `GET /api/metrics/{metric}/latest`
```json
{"metric":"subscribers.total","tier":"slow/3600s","metricsTableAvailable":true,
 "value":3510895.0,"ts":"2026-08-14T12:59:28"}
```

### `GET /api/metrics/{metric}/history?minutes=60`
Points oldest-first. `minutes` is **clamped** to 7 days rather than rejected — an over-wide
request returns `minutesClampedFrom` so the caller knows. Rows cap at 2000 with an explicit
`truncated` flag, so a partial series can never be mistaken for a full one.

`{metric}` is validated against a fixed registry (`MetricSamplerService.KNOWN_METRICS`) and
bound as a parameter. Unknown name → **404** with the known list, never a query.

### `GET /api/health/services`
```
up=5 down=0 notConfigured=1
  vcc-mcp-client       UP              localhost:8083
  vcc-mcp-server       UP              localhost:8090
  vcc-database-tool    UP              localhost:8091
  mysql                UP              192.168.1.91:3306
  sarvam               UP              https://api.sarvam.ai
  freeswitch-esl       NOT_CONFIGURED  (not set)
```
Served from a 30s cached sweep, so a hanging target adds **no latency** to the request.
`checkedAt` is `null` until the first sweep completes (~2s after boot) — a tile should show
"checking…" then, not "all down".

**Honest limits:**
- 8090/8091 use a **TCP connect**, not HTTP. Neither has actuator, `GET /` returns 404, and
  `GET /sse` opens a real SSE stream that would hang the check. A bound port proves the
  process is listening — **not** that MCP federation is healthy. Real federation health is a
  Phase 2 item and is not claimed here.
- The Sarvam check proves *reachability only*. It cannot detect a deprecated model — that
  surfaces as HTTP 400 on an actual chat call, which is how the `sarvam-30b` outage appeared.

---

## 4. Two behaviours worth knowing

### The sampler self-heals if the table is missing
The table is created by a DBA, possibly while the service is running. So the repository never
assumes it exists: it probes, caches the answer, logs the transition **once** at each edge,
and re-probes every 60s.

Verified: with the table absent it logged one WARN and skipped sampling (no 60s spam); after
the DDL was applied it logged `table 'vcc_portal_metrics' is present — metric sampling is
active` and began writing **with no restart**.

`/api/metrics` reports `metricsTableAvailable: false` plus a `note` in that state, and all
values stay `null`. A tile must render "not collecting yet" rather than a flat zero line —
CLAUDE.md §5 forbids fabricated metrics.

### ⚠️ Timestamps come from the DB (`NOW()`), never from Java — this was a real bug
The first implementation stamped rows with a `java.sql.Timestamp`. Every
`ts >= NOW() - INTERVAL n MINUTE` window then matched **nothing**.

Cause: the JDBC URL sets `serverTimezone=UTC` while this MariaDB server runs **IST**
(`@@system_time_zone=IST`). A JVM-side timestamp was shifted by the IST offset on write —
rows landed **exactly 330 minutes (5h30m) behind** `NOW()` — while `NOW()` in the WHERE clause
evaluated on the server's own clock. Silent, and it would have made every history tile look
permanently empty.

Fix: `INSERT ... VALUES (?, ?, NOW())`. Writes and reads are now on one clock. Confirmed by
inserting a row from an IST `mysql` CLI session and watching the app's 60-minute window pick
it up contiguously with its own samples; `TIMESTAMPDIFF(MINUTE, MAX(ts), NOW()) = 0`.

Trade-off accepted: samples inside one tier run differ by milliseconds (a few seconds for the
slow tier, whose queries take that long). Immaterial at 60s/300s/3600s resolution.

**The existing tiles were never affected.** `LiveCallService` and `DbMonitorService` compare
DB-side `NOW()` against DB-side columns and never route a timestamp through Java. Any *new*
code touching a timestamp column must do the same.

---

## 5. Growth and retention

At the shipped cadences: ~6,150 rows/day ≈ **2.2M/year ≈ ~200 MB** with the index.

There is **no automatic purge** — `vcc_portal` has no `DELETE` grant, deliberately. Manual
prune when wanted:
```sql
DELETE FROM vcc_portal_metrics WHERE ts < NOW() - INTERVAL 90 DAY;
```
For an automated job, add `GRANT DELETE ON vcc.vcc_portal_metrics TO 'vcc_portal'@...` first.

---

## 6. ⚠️ Still to do — yours

### a) Run the account SQL and switch the datasources
```bash
mysql -h 192.168.1.91 -u vcc -p vcc < db/migrations/002_vcc_portal_user.sql   # edit passwords first
```
Then edit the two properties files and rebuild (**properties are packaged inside the jar, so
a restart alone will not pick them up**):

| Service | Username |
|---|---|
| `vcc-database-tool` | `vcc_ro` |
| `vcc-mcp-client` | `vcc_portal` |

```bash
./scripts/backend.sh build && ./scripts/backend.sh restart
```

`vcc-mcp-client/application.properties` carries a `TODO(phase1-switch)` marker at the exact
lines. **It is still on `vcc` on purpose** — `vcc_portal` does not exist until you run that
SQL, and switching first would break every DB-backed tile with a connection failure.

Do **not** put `vcc_ro` in `vcc-mcp-client` — it cannot write metrics. If you do, the
repository logs `is the datasource user 'vcc_portal' with INSERT on vcc_portal_metrics?`
and stops sampling.

### b) FreeSWITCH host (optional, unblocks one health entry)
```properties
vcc.freeswitch.host=<host that binds ESL :8021>
```
Properties-only, no code change. Confirm with `ss -lntp | grep 8021` on the FreeSWITCH box —
ESL is a **FreeSWITCH** interface, and Teleswitch is itself an ESL *client*, so the Teleswitch
IP may be the wrong target.

### Note on what I already ran
I created `vcc_portal_metrics` by running `db/migrations/001_vcc_portal_metrics.sql`, because
otherwise Phase 1 would have shipped untested. It is additive, portal-owned, and touches no
VCC business table. Reversible with `DROP TABLE vcc_portal_metrics;` if you would rather
create it yourself. I did **not** run `002` (accounts) — that needs passwords you choose.

---

## 7. Files

**New**
```
db/migrations/001_vcc_portal_metrics.sql
db/migrations/002_vcc_portal_user.sql
vcc-mcp-client/src/main/java/com/telemune/mcp/client/repository/PortalMetricsRepository.java
vcc-mcp-client/src/main/java/com/telemune/mcp/client/service/MetricSamplerService.java
vcc-mcp-client/src/main/java/com/telemune/mcp/client/service/ServiceHealthService.java
vcc-mcp-client/src/main/java/com/telemune/mcp/client/controller/MetricsController.java
vcc-mcp-client/src/main/java/com/telemune/mcp/client/controller/HealthController.java
docs/phase1-foundation.md
```

**Modified**
- `vcc-mcp-client/src/main/resources/application.properties` — sampler intervals, health
  targets, FreeSWITCH placeholder, `TODO(phase1-switch)`, and
  **`spring.task.scheduling.pool.size=4`**
- `scripts/stack.sh` — verify checks 7 and 8

**Untouched:** every frontend file, `vcc-mcp-server`, `vcc-rag-tool`, `vcc-action-tool`,
`AgentService`, `VccDatabaseTools`. **No new Maven dependencies.**

### Why the scheduler pool size matters
Spring Boot's default scheduler is a **single thread**. `LiveCallService` (5s),
`DbMonitorService` (10s), `ServiceHealthService` (30s) and the three metric tiers now share
that pool — the health sweep's socket timeouts, or the slow tier's ~5s of scanning, would have
delayed the 5s live-call refresh. Pool size 4 keeps them independent.

---

## 8. Next — Phase 2 (not started)

Per your reorder: agent-and-platform observability, which measures our own portal and does not
depend on stale VCC data. Roadmap items: FreeSWITCH live calls via ESL (blocked on the host),
service status strip UI, agent latency breakdown, tool invocation log, **safety-net trigger
counter** (Phase 0 measured 2 leaks per 5 questions on `sarvam-105b`, with `listAllTables`
failing reproducibly), recent Q&A feed, and MCP/SSE connection health.
