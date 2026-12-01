# Phase 2 — Batch 1: service status strip + agent latency breakdown

**Built and verified 2026-08-14.** Batch stopped here for your verification, as asked.
FreeSWITCH ESL live calls deliberately excluded — blocked on the FS host IP (Q-B).

---

## 1. What shipped

| Item | Where |
|---|---|
| Service status strip | dashboard, above the metric tiles |
| Agent latency breakdown panel | dashboard, above Database Health |
| 3-leg instrumentation | `AgentService` + `TimingToolCallback` + `AgentLatencyTracker` |
| `GET /api/agent/latency` | read-only, in-memory, no DB |

`/agent/ask` contract unchanged. No new Maven or npm dependencies.

---

## 2. The measurement, and what it cost to get

Spring AI runs model→tool→model **inside** `chatClient.prompt().call()` and reports no
boundaries. The legs are reconstructed by decorating each MCP `ToolCallback` and observing when
tools actually execute:

```
requestStart ──► firstToolStart ──► lastToolEnd ──► requestEnd
         pickMs        mcpDbMs + gapMs       phraseMs
```

`totalMs = pickMs + mcpDbMs + gapMs + phraseMs` — **verified to hold exactly on every
tool-invoking sample.**

Two implementation details that would have produced wrong numbers if missed:

- **Both `call` overloads must be overridden.** `call(String, ToolContext)` is a *default*
  method on `ToolCallback`; overriding only `call(String)` would miss every context-carrying
  invocation and the MCP-DB leg would read as zero.
- **The timing context is closed in a `finally`.** `AgentService.ask()` returns from a dozen
  places inside the safety-net branch; a leaked `ThreadLocal` on a pooled request thread would
  corrupt the *next* request's measurement.

### Where a split is deliberately not reported
| Case | Behaviour | Verified |
|---|---|---|
| No tool ran | `toolInvoked: false`, legs `null`, total only | ✅ `"What is VCC?"` → 1350 ms, no split |
| Safety net fired | `safetyNet: true` — post-model time is Java/SQL, not Sarvam | ✅ 1 of 6 samples |
| Tool ran off the request thread | counted as `orphanedToolHits`, `toolTimingReliable: false` | ✅ 0 orphans observed |

The UI surfaces each of these in words rather than drawing a zeroed bar. A fabricated
`0 ms / 0 ms / 0 ms` split would violate CLAUDE.md §5.

---

## 3. Measured result — the bottleneck is Sarvam, not the database

Six real questions, p50 across the window:

| Leg | p50 | Share |
|---|---|---|
| Sarvam pick | 559 ms | ~20% |
| **MCP → DB** | **13 ms** | **~0.5%** |
| Sarvam phrase | **1968 ms** | **~71%** |

Worst case observed — *"List all rate plans"*: **4761 ms total, of which 4189 ms was Sarvam
phrasing** and 13 ms was the database.

This is the point of the feature. Before it, a slow answer was indistinguishable from a slow
query. It now shows the database is essentially never the problem — tuning prompts, response
length, or model choice is where the time is, and adding an index would achieve nothing.

Counter-example in the same window: *"How many subscribers are there in total?"* spent **617 ms**
in MCP→DB (the 10-shard `COUNT(*)`, matching Phase 0's 362 ms measurement plus overhead). So the
DB leg does move when a genuinely expensive tool runs — the instrument discriminates correctly.

---

## 4. UI notes

**Status strip** — one pill per dependency, polled every 15s. The backend does the pinging on
its own 30s cached sweep, so this never blocks on a dead target.

`NOT_CONFIGURED` renders as *info* with `· not set`, **not** red. FreeSWITCH has no host yet;
showing it as DOWN would claim we checked a box and found it broken. Hovering any pill shows the
target and detail. While `checkedAt` is null it shows "Checking services…" rather than reporting
everything down.

**Latency panel** — p50 for each leg, then a per-request 3-segment bar (plus a grey `gap`
segment when there were multiple tool rounds), the tool names used, and `safety-net` / `failed`
markers. Empty state says "No questions asked yet" instead of showing zeros. Both panels keep
their own error state so one failure cannot blank the dashboard.

MSISDNs in logged questions are redacted before storage — confirmed in the panel as
`Which service is active for ********4070?`.

---

## 5. Verified

```
GET :8080/                     -> 200
GET :8080/api/health/services  -> 200   (through the Vite proxy = real browser path)
GET :8080/api/agent/latency    -> 200
tsc --noEmit                   -> clean
[AGENT] wrapped 14 MCP tool callback(s) for latency instrumentation
```

Reconciliation check across 6 requests: **all samples add up**, `toolTimingReliable: true`,
`orphanedToolHits: 0`.

---

## 6. Deliberately not done in this batch

- **FreeSWITCH ESL live calls** — blocked on Q-B (the host that binds :8021; that is the
  FreeSWITCH box, not necessarily Teleswitch).
- **Persisting latency to `vcc_portal_metrics`** — in-memory ring of the last 50 only, so
  history is lost on restart. Worth adding two percentiles to the sampler now that the shape is
  known; it wasn't worth guessing at before seeing real data.
- Remaining Phase 2 items for later batches: tool-invocation log to a table, safety-net trigger
  counter, recent Q&A feed, MCP/SSE connection health.

## 7. One maintainability flag

`src/routes/index.tsx` is now **~950 lines** with five panels in it. I kept to the existing
single-file convention so `StatusPill` / `MiniStat` stay shared, but before Batch 2 adds three
more panels it is worth extracting them into `src/components/vcc/` with the shared helpers
lifted out. Say the word and I'll do that refactor first.
