# Local Runbook — how to configure and test the stack

**Verified working end-to-end on 2026-07-27** on this host. Every command below was run,
not assumed.

## TL;DR

```bash
./scripts/stack.sh start     # boots db-tool -> aggregator -> agent -> frontend, in order
./scripts/stack.sh verify    # 6 checks: DB, health, metric, proxy, full agent path, tool count
./scripts/stack.sh status    # port-by-port state
./scripts/stack.sh stop      # releases all four ports (verified clean)
./scripts/stack.sh logs vcc-mcp-client
```

Then open **http://localhost:8080**.

## Log files — `/home/Ashutosh/logs`

Every service writes its own files via `log4j2-spring.xml` in its `src/main/resources`:

| File | Contents |
|---|---|
| `/home/Ashutosh/logs/<service>.log` | full log — rolls daily or at 20 MB, kept 14 days / 500 MB |
| `/home/Ashutosh/logs/<service>-error.log` | **WARN+ only** — small and greppable, kept 30 days |
| `/home/Ashutosh/logs/archive/` | gzipped rotations, `<service>-YYYY-MM-DD-N.log.gz` |

Services: `vcc-mcp-client`, `vcc-mcp-server`, `vcc-database-tool`, `vcc-rag-tool`,
`vcc-action-tool`.

Override the location with `VCC_LOG_DIR` (env var or `-DVCC_LOG_DIR=`); `scripts/stack.sh`
exports it so the path never depends on cwd.

```bash
tail -f /home/Ashutosh/logs/vcc-mcp-client.log        # everything
tail -f /home/Ashutosh/logs/*-error.log               # only problems, all services
grep "SAFETY NET" /home/Ashutosh/logs/vcc-mcp-client.log     # tool-call leaks
grep "runSelectQuery" /home/Ashutosh/logs/vcc-database-tool.log  # LLM-composed SQL audit
```

**MSISDNs are masked in all log output** (last 4 digits only), per CLAUDE.md §5 — including
inside the agent's logged question and the action-tool's rule-engine payload, both of which
previously carried the full number. Verified: no unmasked MSISDN appears in any log file.

Separately, `.run/<service>.log` holds the raw **stdout** capture and `.run/<service>.pid`
the pidfile. Keep both: stdout catches JVM-level failures (port already bound, OOM) that
happen before Log4j2 initialises and so never reach the files above.

**Volume note:** the dashboard polls `/api/live-calls` and `/api/alerts` every few seconds.
Those per-request lines are logged at **DEBUG** deliberately — at INFO they'd add ~17k
lines/day per endpoint. `vcc-mcp-client` and `vcc-database-tool` currently run at DEBUG
(`logging.level.com.telemune.*` in their properties), so if the files grow faster than you
want, raise those two to `INFO`; anything abnormal is escalated to WARN and still lands in
`-error.log`.

---

## What actually runs

Start order matters — the aggregator federates the tool server, and the agent connects to
the aggregator.

| # | Service | Port | Start cmd | Verified |
|---|---|---|---|---|
| 1 | `vcc-database-tool` | 8091 | `java -jar vcc-database-tool/target/*.jar` | ✅ **14 tools registered** |
| 2 | `vcc-mcp-server` (aggregator) | 8090 | `java -jar vcc-mcp-server/target/*.jar` | ✅ **15 tools federated** |
| 3 | `vcc-mcp-client` (the agent) | 8083 | `java -jar vcc-mcp-client/target/*.jar` | ✅ started in 3.2s |
| 4 | `telemune-vcc-portal` | **8080** | `npm run dev` in `telemune-vcc-portal/` | ✅ Vite 8.1.5, proxy works |

**Not started, deliberately:** `vcc-rag-tool` (8092) and `vcc-action-tool` (8093) — both
paused per CLAUDE.md §2. Confirmed safe to leave down: the aggregator is configured to
connect to all three tool servers
([application.yml](../vcc-mcp-server/src/main/resources/application.yml)) but **starts
cleanly and still federates the database tool** when 8092/8093 are absent. No startup
failure, no retry storm.

Runtime versions found: **Spring Boot 4.0.5 / Spring 7.0.6, Tomcat 11, Java 17.0.15,
Vite 8.1.5, Node 22.22.2, Maven 3.9.14** (via wrapper).

---

## Prerequisites — two gotchas that will bite you

### 1. `JAVA_HOME` points at Java 8 — `mvn` will not run
```
$ mvn -version
The JAVA_HOME environment variable is not defined correctly
```
`JAVA_HOME` is `/usr/lib/jvm/java-1.8.0-openjdk-…` while `java` on `PATH` is **17.0.15**.
Spring Boot 4 needs 17+. You don't hit this while merely *running* the prebuilt jars (they
use `PATH`), only when **rebuilding** — which Phase 1 will require.

Fix for your shell (`~/.bashrc`):
```bash
export JAVA_HOME=/usr/lib/jvm/java-17-openjdk
```
`scripts/stack.sh` already sets this internally, so `./scripts/stack.sh build` works without
touching your profile. Verified: `Maven 3.9.14 / Java version: 17.0.15`.

### 2. All five jars are already built
`find . -path "*/target/*.jar"` finds all five, so you can `start` immediately without a
build. Rebuild only after changing Java source:
```bash
./scripts/stack.sh build     # db-tool, aggregator, client — skips tests
```

### External dependencies

| Dependency | Status | Consequence |
|---|---|---|
| MariaDB `192.168.1.91:3306` | ✅ reachable | core data path fine |
| Sarvam `api.sarvam.ai` | ✅ reachable (HTTP 404 on `/` is expected) | agent works |
| Ollama `192.168.1.211:11434` | ❌ **unreachable** | `vcc-rag-tool` cannot start — it needs this for embeddings. Another reason it stays paused. |
| FreeSWITCH ESL `:8021` | ❌ **unreachable** (tried `192.168.1.91`, `127.0.0.1`) | Phase 2 live-call tiles blocked |

Note there *is* a local Ollama on `127.0.0.1:11434`, but the rag-tool is configured for
`192.168.1.211`. If you want to resume rag later, that's the knob.

---

## What `verify` proves (actual output)

```
1. MySQL/MariaDB read path
   ok — 10.3.39-MariaDB-log schema=vcc
2. Backend health (8083)          {"service":"VCC MCP Client","status":"UP"}
3. Metric endpoint (8083 direct)  {"callsLastMinute":0,"totalCalls":11,...}
4. Same endpoint through Vite proxy (the real browser path)   {…same…}
5. Full agent path: Sarvam -> MCP aggregator -> db-tool -> MariaDB
   {"answer":"Total VCC subscribers: **3,510,895**."}
6. Tools federated by the aggregator    Registered tools: 15
```

Check 4 matters most: it exercises the *browser's* path (`:8080/api/...` → Vite proxy →
`:8083`), which is what breaks if the proxy config drifts. Check 5 is the only one that
costs a Sarvam call.

### Existing endpoints you can hit directly
```bash
curl localhost:8083/agent/health          # {"status":"UP"}
curl localhost:8083/api/live-calls        # {"callsLastMinute":0,"totalCalls":11,...}
curl localhost:8083/api/alerts            # {"alerts":[],"thresholdSeconds":20}
curl localhost:8083/api/log-errors        # {"logDir":"…/.test-logs","events":[]}
curl -X POST localhost:8083/agent/ask -H 'Content-Type: application/json' \
     -d '{"question":"How many subscribers are there in total?"}'
```

---

## Known issues found while testing (not fixed — Phase 0 is docs-only)

### A. `"How many tables are in the database?"` reproducibly fails
Returns `Sorry, I couldn't complete that request.` Reproduced 2/2.

Cause: Sarvam leaks the call as raw text —
`<tool_call>listAllTables<arg_key></arg_key><arg_value>{}</arg_value></tool_call>` — and the
safety net in
[AgentService.java:390-419](../vcc-mcp-client/src/main/java/com/telemune/mcp/client/service/AgentService.java#L390-L419)
has an explicit branch for `getLiveCallCount` (line 393) but **none for `listAllTables`**.
The `countIntent` path then calls `countAnyTable(question)`, which looks for a *named* table
— "database" isn't one — so it falls through to the generic error at line 419.

Observed leak rate, 5 questions per run:

| Model | Leaks | Recovered | Unrecovered |
|---|---|---|---|
| `sarvam-30b` (retired) | 3 | 1 (`getLiveCallCount`) | 2 (`listAllTables` ×2) |
| **`sarvam-105b`** (current) | **2** | 1 (`getLiveCallCount`) | 1 (`listAllTables`) |

Switching to 105b did **not** fix this — the model still emits raw `<tool_call>` text, and
`listAllTables` still fails because the safety net has no branch for it. The leak is a
model-behaviour trait, not a model-size one. Quantified evidence for the Phase 2 "safety-net
trigger counter" item; the `listAllTables` gap is a small fix when we get there.

**Don't use that question to judge stack health.** `verify` uses the subscriber question
instead.

Questions confirmed working: *"How many subscribers are there in total?"*, *"List all rate
plans"*, *"How many calls in the last minute?"*

### B. The numbers are correct, but the underlying data isn't production traffic
See [phase0-data-sources.md](phase0-data-sources.md):
- `totalCalls: 11` — `vcc_fwd_call_logs` holds 11 rows of **synthetic seed data**.
- `3,510,895` subscribers — **this is the right answer.** The agent loops the `_0`–`_9`
  shards, which are the referentially-consistent set. The larger `vcc_subscription_master`
  (13,860,277) is that same data plus ~10.35M generated dummy rows, so it would be the
  *wrong* number to report.

  (An earlier draft of the Phase 0 doc claimed the opposite — that 3,510,895 was a ~75%
  undercount. That was wrong and has been retracted.)

### C. `/api/log-errors` returns `events: []`
The monitored dir is the local fixture folder
(`/home/Ashutosh/Development/AiLabs/.test-logs`), not real Expresso logs — see Q4.

---

## Stopping cleanly

`stop` kills each pidfile's process group, then sweeps any survivor still holding 8080/8083/
8090/8091. The sweep is needed: `npm run dev` spawns Vite as a child that outlives the npm
wrapper, so killing the recorded pid alone leaves **8080 bound**. Verified clean:

```
  stopped frontend (pid 300255)
  … stopped survivor on :8080 (pid 300271)
-> ALL PORTS RELEASED
```

⚠️ Do **not** clean up with `pkill -f "npm run dev"` — `pkill -f` matches your own shell's
command line and will kill the terminal running it. (Learned the hard way during this
session.) The script's port-scoped sweep avoids that.
