# CLAUDE.md — Telemune VCC Operations Portal

Project instructions for Claude Code / VS Code. Read this fully before writing code.
This is a **solo developer** project (Mon–Fri). Ship phase by phase; keep each phase
independently demoable.

## 1. What this system is

**VCC (Voice Call Completion)** sits behind an MSC/FreeSWITCH voice network and offers
three subscriber services:
- **Voicemail** — caller leaves up to a **30 second** recording when B-party is unreachable.
- **Voicenote** — same, up to **90 seconds**.
- **MCA (Missed Call Alert)** — B-party gets an SMS with A-party's MSISDN when reachable again.

### Call flow (recording)
`MSC -> FreeSWITCH (SIP) -> Teleswitch -> ESL -> vcc_recording_war` — saves audio to the
recording server and writes metadata (file name, duration, MSISDN, timestamp) to the DB.

### Call flow (retrieval / playback)
`Teleswitch -> Plivo -> XML controller` — pulls the recording and plays IVR prompts.

### Subscription flow (3 channels, one backend)
- **SMS**: keyword -> `unip_sms` -> rule engine
- **USSD**: `*123#` -> `ussdxml controller` -> rule engine
- **Web**: `VCC_Admin` GUI -> rule engine

Rule engine on every request: (1) HLR flag check -> (2) charging -> (3) activate subscriber.

### Notification flow
When A calls unreachable B and B comes back online, B gets an SMS matching A's service
("missed call from <MSISDN>" for MCA, "one voicemail from <MSISDN>" for voicemail/voicenote).

## 2. Architecture — confirmed, do not rebuild

Terminology (use precisely): there is **one agent** — the LLM loop in `vcc-mcp-client`
that reasons with an LLM and decides what to call. The three tool-servers are **not
agents**; they expose **tools** (`@Tool` methods) and only run when the agent calls them.
New capability = a new `@Tool` method, not a new service.

| Process | Port | Role |
|---|---|---|
| telemune-vcc-portal (React + Vite) | 8080 | Browser UI. `/agent` & `/api` proxied to 8083, no CORS. |
| vcc-mcp-client (Spring Boot, Java) | 8083 | The agent. AgentController -> AgentService -> Spring AI ChatClient (OpenAI + MCP tools + system prompt). |
| vcc-mcp-server | 8090 | MCP aggregator over SSE. Federates tool-servers. No business logic. |
| vcc-database-tool | 8091 | `@Tool` Java methods (JdbcTemplate) — real SQL vs MySQL. Powers the Operations Assistant. |
| vcc-rag-tool | — | Doc/SOP vector search. **Built, currently paused.** |
| vcc-action-tool | — | Mutating actions (subscribe/unsubscribe/retry). **Built, currently paused.** |
| OpenAI (`gpt-4o` chat, `text-embedding-3-small` embeddings) | api.openai.com | Chat model called twice/question: pick tool, then phrase answer. Never touches DB directly. **2026-08-26: LLM provider history — Sarvam** (`sarvam-105b`, dropped after HTTP 402 `insufficient_quota_error`) **-> Ollama** (`llama3.1`, dropped — CPU-only inference, ~30-60s just to process the tool-schema prompt on every call, measured live) **-> OpenAI** (current). Also replaced Ollama's `nomic-embed-text` for RAG embeddings. |
| MySQL | 192.168.1.91 | 161 tables. Subscriber data **sharded**: `vcc_subscription_master_0`…`_9` — subscriber queries must span all 10 shards. |

Request path: browser `fetch('/agent/ask')` -> Vite proxy -> AgentController (8083) ->
OpenAI picks tool -> MCP `client -> aggregator(8090) -> tool-server(8091)` over SSE -> JDBC
-> MySQL -> result back -> OpenAI phrases answer -> chat bubble.

**Safety net:** if the LLM prints a raw `<tool_call>` instead of executing it, AgentService
detects and runs the query itself. Any new tool follows this defensive pattern.

## 3. Current working state (as of latest screenshot)

Already built and working: React portal, the full MCP agent stack, Sarvam wiring, and:
- **Calls Per Minute / Total Calls** tiles — poll MySQL (`vcc_fwd_call_logs`) directly on a timer.
- **Live Calls** chart (5s refresh) — direct DB poll.
- **System Status** tile — reflects backend reachability (shows "Offline" when 8083 is down).
- **Operations Assistant** — natural-language questions through the Sarvam/MCP/DB path.
- **Database Health** — stuck/long-running query check.

Keep the split intact: **dashboard tiles poll the DB/backend directly; the assistant goes
through Sarvam.** Do not route simple metric tiles through the LLM.

## 4. MONITORING APPROACH — self-contained, NO external stack

**Decision: we are NOT using Grafana, Prometheus, OpenTelemetry, Loki, or any external
monitoring stack.** All monitoring lives inside the existing React portal + Spring Boot
backend. This keeps the project self-contained and shippable by one developer.

For every monitoring tile:
- The **backend (`vcc-mcp-client`, port 8083)** exposes a plain REST endpoint under `/api/...`
  returning the metric as JSON (querying MySQL or checking a service directly).
- The **React frontend** polls that endpoint on a timer and renders a tile in the existing card style.
- "Is this service up?" = the backend pings the target (health endpoint / socket) and
  returns status. No Prometheus scrape.
- History/trends = store lightweight time-series in a small MySQL table
  (`vcc_portal_metrics(metric, value, ts)`) written by a scheduled job, and query it back.
  Do NOT pull in a TSDB.
- Alerts = a backend scheduled check that writes to an `incidents` table + optionally posts
  to a webhook (Slack/Telegram). No Alertmanager.

Trade-off accepted deliberately: less built-in history/alerting depth, in exchange for one
self-contained codebase. Revisit an external stack only if this ever needs to scale.

## 5. Ground rules for Claude Code

- **Never fabricate metrics.** Every tile is backed by a real query/endpoint, or a clearly
  labelled `TODO(data-source)` stub if the data doesn't exist yet. Ask before assuming a
  table/column exists.
- **Confirm schema first.** Don't guess column names — inspect, or ask. Subscriber data
  spans 10 shards; any subscriber query must UNION/loop across `_0`–`_9`.
- **Mask MSISDNs** by default in list/table views (show last 4 digits) — subscriber PII.
- Reuse existing card/layout components; match the current visual style (light bg, white
  rounded cards, blue `#2563eb` accents, uppercase gray labels, serif italic only in the hero).
- Each tile degrades independently — one broken data source must not blank the dashboard.
  Wrap each in its own loading/error state.
- Poll intervals: 5s for live tiles (matching current), slower (30s–5m) for aggregates.
  Don't hammer MySQL every 5s for daily counts.
- New backend endpoints go under `/api/...`; the agent path stays `/agent/...`.
- Never use browser localStorage/sessionStorage in the frontend.

## 6. Roadmap — build in this order (phases match the execution plan)

### Phase 0 — Prep & confirm (do first, no feature code)
- [ ] Document DB schema: full `service_type` code list; confirm all 10 shards identical;
      note key tables (call logs, subscription master, recordings, notifications).
- [ ] For each upstream system (recording, retrieval, HLR, charging, rule engine,
      notifications): find where it logs and mark "queryable" or "needs instrumentation".
- [ ] Confirm a staging/dev DB or safe read path so monitoring work never risks live.

### Phase 1 — Foundation (self-contained)
- [ ] Create the `vcc_portal_metrics` table + a Spring `@Scheduled` job that samples key
      metrics on an interval and writes rows (this replaces Prometheus).
- [ ] Add a generic `/api/metrics/...` controller pattern the tiles will consume.
- [ ] Add a lightweight service-ping utility (checks 8083/8090/8091 health + Sarvam
      reachability) at `/api/health/services`.

### Phase 2 — Agent & platform observability tiles
- [ ] **FreeSWITCH live call monitoring via ESL (port 8021).** Add alongside the existing
      DB-backed call tiles — do NOT replace them. The DB (`vcc_fwd_call_logs`) is durable
      history; FreeSWITCH ESL is live switch state. Showing both is itself a health signal:
      if FS shows calls arriving but the DB count isn't moving, the `vcc_recording_war` -> DB
      write path is broken.
      - Backend: one shared, long-lived ESL connection in `vcc-mcp-client` (not one per
        request). Prereq to verify FIRST: `nc -zv <fs-ip> 8021` reachable from the
        vcc-mcp-client host, ESL bound to the right interface in `event_socket.conf.xml`,
        and the ESL password known. If unreachable, this feature is blocked until network/FS
        config is fixed — surface a clear "FreeSWITCH unreachable" state, don't fake data.
      - **Snapshot (live channels now):** on a 5s timer run `show channels count` / `status`;
        expose at `/api/freeswitch/live`.
      - **Rate (calls/sec at switch):** subscribe to `CHANNEL_CREATE` and `CHANNEL_HANGUP`
        events ONLY (never `ALL` — floods the backend on a busy switch). Count CHANNEL_CREATE
        per second/minute for arrival rate; CREATE minus HANGUP for concurrent channels.
      - Frontend: a "Live channels (now)" tile + "Calls/sec at switch" tile, next to the
        existing DB "Total Calls". Degrade independently if ESL drops.
- [ ] Service status strip — from `/api/health/services` (include FreeSWITCH ESL reachability here too).
- [ ] Agent latency breakdown — instrument AgentService to record the 3 legs (Sarvam pick /
      MCP-DB / Sarvam phrase) per request; expose + render.
- [ ] Tool invocation log — log each `@Tool` call (name, ok/fail, ms) to a table; render last N.
- [ ] Safety-net trigger counter — increment when the `<tool_call>` fallback fires; render.
- [ ] Recent Q&A feed — last N questions/answers/latency.
- [ ] MCP/SSE connection health — client<->aggregator<->tool-server status + reconnects.

### Phase 3 — Recording & retrieval pipeline health
- [ ] Recording funnel (started->completed->failed, split voicemail/voicenote).
- [ ] Retrieval funnel (attempt->played->failed).
- [ ] Avg recording duration vs 30s/90s cap.
- [ ] ESL status; XML/Plivo latency — only if Phase 0 marked these queryable.

### Phase 4 — Subscriptions & notifications
- [ ] Subscription funnel by channel (IVR/SMS/USSD/Web): request->HLR->charging->subscribed.
- [ ] HLR-vs-charging failure split, trended.
- [ ] Active subscribers by service (voicemail/voicenote/MCA), trended.
- [ ] MCA/voicemail delivery: queued/delivered/failed + delivery latency.
- [ ] Unsubscribe/expiry counts.

### Phase 5 — Infra, storage & alerting (self-contained)
- [ ] Recording storage: used %, growth/day, days-to-full (backend reads disk stats).
- [ ] Per-shard health grid (`_0`–`_9`): row count + query latency, flag laggards.
- [ ] DB table growth + rule-engine queue depth.
- [ ] Active Incidents panel — reads the `incidents` table (written by scheduled threshold checks).
- [ ] Optional webhook post (Slack/Telegram) on new incident. No Alertmanager.

### Phase 6 — Diagnostic tools (read-only)
- [ ] Resume `vcc-rag-tool` first (read-only, register with aggregator).
- [ ] New `@Tool` methods in `vcc-database-tool`: **MSISDN Trace** (highest value, build
      first), **Call Journey**, **Funnel Q&A**, **Anomaly** (defer if noisy).

### Phase 7 — Action tools (mutating) — GUARDRAILS FIRST
- [ ] Build guardrails before enabling anything mutating: confirm-before-execute (propose ->
      human confirms -> execute), role-based access, full audit log, blast-radius limits.
- [ ] Audit `vcc-action-tool` against that checklist (it was paused, not shipped — assume
      nothing is already safe).
- [ ] Enable one at a time: **Subscription Management** first (prove the pattern), then
      Retry/Remediation, Notification Resend, Recording Ops, and **Bulk Operations last**.

## 7. Open questions to resolve while building

- Full `service_type` code list and confirmation all 10 shards share one schema.
- Which upstream systems already log to a queryable place vs need instrumentation first.
- Where recording storage disk stats can be read from (endpoint / filesystem / cron-to-table).
- **FreeSWITCH ESL reachability from the vcc-mcp-client host** (`nc -zv <fs-ip> 8021`), the
  ESL bind interface in `event_socket.conf.xml`, and the ESL password. Blocks the live-call
  feature until confirmed.
- For action tools: does confirm-before-execute live in AgentService (before dispatching the
  tool call) or in the React chat UI (before calling `/agent/ask`)?

## 8. Non-goals

- Do NOT set up Grafana/Prometheus/OTel/Loki — monitoring is self-contained (section 4).
- Do NOT modify FreeSWITCH, Teleswitch, Plivo, or XML controller configs — the portal is observational.
- Do NOT build subscription/charging business logic — only surface its outcomes (until the
  Phase 7 action tools, which call existing backend paths, never reimplement them).
