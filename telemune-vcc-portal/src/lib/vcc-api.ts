// Calls go to the same origin and Vite proxies /api and /agent to the VCC backend
// (see vite.config.ts). No CORS, no hardcoded backend host in the browser bundle.

// 2026-09-17: `enabled`/`refreshMs` come from vcc.live-calls.* in the backend's
// application.properties, not a hardcoded frontend constant — an operator can disable this
// tile or retune its cadence with a properties edit + restart, no frontend rebuild needed.
// The count fields are only present when enabled=true (backend omits them when disabled
// rather than sending stale/zero numbers).
export type LiveCalls = {
  enabled: boolean;
  callsLastMinute?: number;
  callsToday?: number;
  totalCalls?: number;
  source: string;
  site?: string;
  refreshMs?: number;
};

// 2026-08-27: multi-site Stage 1.5 — "site" travels with the poll so switching the
// dashboard's selector re-fetches. The backend echoes it back but (honestly, for now) the
// underlying numbers are identical across sites — there's no per-site DataSource yet, only
// one shared local DB. This proves the plumbing without faking real per-site data.
export async function fetchLiveCalls(site?: string): Promise<LiveCalls> {
  const params = site ? `?site=${encodeURIComponent(site)}` : "";
  const res = await fetch(`/api/live-calls${params}`);
  if (!res.ok) throw new Error(`live-calls ${res.status}`);
  return res.json();
}

export type FreeswitchLive = {
  site: string;
  connected: boolean;
  configured: boolean;
  liveChannelCount?: number;
  callsThisMinute?: number;
  error?: string;
};

// 2026-08-31: real switch state via Teleswitch's own ESL event stream — distinct from
// fetchLiveCalls above, which reads DB history (vcc_fwd_call_logs). No dependency on any DB
// write ever succeeding; showing both tiles together is itself a health signal (CLAUDE.md §2
// Phase 2) — if this shows channels moving but Total Calls doesn't, the recording pipeline's
// DB write is broken.
export async function fetchFreeswitchLive(site?: string): Promise<FreeswitchLive> {
  const params = site ? `?site=${encodeURIComponent(site)}` : "";
  const res = await fetch(`/api/freeswitch/live${params}`);
  if (!res.ok) throw new Error(`freeswitch-live ${res.status}`);
  return res.json();
}

// 2026-08-27: multi-site Stage 1 — "site" travels with every question so the backend can
// route to that site's tool-servers. Kept optional (undefined = backend's own default) so
// nothing breaks if a caller doesn't pass one.
export async function askQuestion(question: string, site?: string): Promise<string> {
  const params = new URLSearchParams({ q: question });
  if (site) params.set("site", site);
  const res = await fetch(`/agent/ask?${params.toString()}`);
  if (!res.ok) throw new Error(`ask ${res.status}`);
  const data = await res.json();
  return data.answer ?? "No answer.";
}

export type DbAlert = {
  ID: number;
  USER: string;
  DB: string;
  COMMAND: string;
  TIME: number;
  STATE: string;
  INFO: string;
};

export type AlertsResponse = {
  thresholdSeconds: number;
  alerts: DbAlert[];
  error: string | null;
};

export async function fetchAlerts(): Promise<AlertsResponse> {
  const res = await fetch("/api/alerts");
  if (!res.ok) throw new Error(`alerts ${res.status}`);
  return res.json();
}

/** Changes the "stuck query" threshold on the fly — not persisted across a backend restart. */
export async function setAlertThreshold(thresholdSeconds: number): Promise<{ thresholdSeconds: number }> {
  const res = await fetch("/api/alerts/threshold", {
    method: "POST",
    headers: { "Content-Type": "application/json" },
    body: JSON.stringify({ thresholdSeconds }),
  });
  if (!res.ok) {
    const detail = await res.json().catch(() => ({ error: res.statusText }));
    throw new Error(detail.error ?? `alerts/threshold ${res.status}`);
  }
  return res.json();
}

export type LogError = { time: string; file: string; line: string };

export type LogErrorsResponse = {
  logDir: string;
  events: LogError[];
};

export async function fetchLogErrors(): Promise<LogErrorsResponse> {
  const res = await fetch("/api/log-errors");
  if (!res.ok) throw new Error(`log-errors ${res.status}`);
  return res.json();
}

/* ---------------------------------------------------------------- Phase 2 */

/** NOT_CONFIGURED is distinct from DOWN on purpose: it means we were never told where to
 *  look (e.g. no FreeSWITCH host), not that the target is unhealthy. */
export type ServiceStatus = "UP" | "DOWN" | "NOT_CONFIGURED";

export type ServiceHealth = {
  name: string;
  target: string;
  status: ServiceStatus;
  latencyMs: number;
  detail: string;
  /** Only present on the "mysql" entry — since 2026-09-29 that check runs per-site (see
   *  ServiceHealthService), so its status genuinely differs by which site is selected,
   *  unlike every other entry in this list. */
  site?: string;
};

export type ServiceHealthResponse = {
  /** null until the backend's first sweep completes (~2s after boot) — show "checking…". */
  checkedAt: string | null;
  upCount: number;
  downCount: number;
  notConfiguredCount: number;
  services: ServiceHealth[];
};

// 2026-09-29: site now travels with this request, same as fetchLiveCalls above — the "mysql"
// entry in the response is site-specific; without this, every site tab showed the same
// (potentially wrong) mysql status regardless of which site actually had a real DB configured.
export async function fetchServiceHealth(site?: string): Promise<ServiceHealthResponse> {
  const params = site ? `?site=${encodeURIComponent(site)}` : "";
  const res = await fetch(`/api/health/services${params}`);
  if (!res.ok) throw new Error(`health/services ${res.status}`);
  return res.json();
}

export type LatencyStats = { p50: number; p95: number; max: number; avg: number };

/** Leg fields are null when the split could not be determined — when no tool ran there is no
 *  boundary to measure from, so the UI must show "no tool" rather than zeros. */
export type LatencySample = {
  at: string;
  question: string;
  totalMs: number;
  toolInvoked: boolean;
  pickMs: number | null;
  mcpDbMs: number | null;
  gapMs: number | null;
  phraseMs: number | null;
  toolCalls: number;
  tools: string[];
  safetyNet: boolean;
  ok: boolean;
  error: string | null;
};

export type AgentLatencyResponse = {
  summary: {
    windowSize: number;
    samples: number;
    orphanedToolHits: number;
    /** false => a tool ran off the request thread, so leg values may be understated. */
    toolTimingReliable: boolean;
    totalMs?: LatencyStats;
    pickMs?: LatencyStats;
    mcpDbMs?: LatencyStats;
    phraseMs?: LatencyStats;
    toolInvokedCount?: number;
    noToolCount?: number;
    safetyNetCount?: number;
    failedCount?: number;
    note?: string;
  };
  recent: LatencySample[];
};

export async function fetchAgentLatency(): Promise<AgentLatencyResponse> {
  const res = await fetch("/api/agent/latency");
  if (!res.ok) throw new Error(`agent/latency ${res.status}`);
  return res.json();
}

/* ---------------------------------------------------------------- Phase 2 Batch 2 */

/** No @Tool method in vcc-database-tool ever throws — every failure is a returned string,
 *  so the outcome is classified server-side rather than reported as a bare ok/fail flag.
 *  REJECTED is kept distinct: it is the only visibility into the read-only guard firing on
 *  LLM-composed SQL. EXCEPTION is reserved and expected to stay at zero. */
export type ToolOutcome = "OK" | "ERROR" | "REJECTED" | "BAD_INPUT" | "EMPTY" | "EXCEPTION";

export type ToolInvocation = {
  ts: string;
  tool: string;
  outcome: ToolOutcome;
  ms: number;
  /** MSISDN-redacted server-side before storage — never contains a full subscriber number. */
  detail: string | null;
};

export type ToolActivityResponse = {
  tableAvailable: boolean;
  table: string;
  outcomeCountsWindowMinutes: number;
  outcomeCounts: Partial<Record<ToolOutcome, number>>;
  recent: ToolInvocation[];
  note?: string;
};

export async function fetchToolActivity(): Promise<ToolActivityResponse> {
  const res = await fetch("/api/agent/tools");
  if (!res.ok) throw new Error(`agent/tools ${res.status}`);
  return res.json();
}

/* ---------------------------------------------------------------- Phase 2 Batch 3 */

export type QaEntry = {
  ts: string;
  /** MSISDN-redacted server-side — see AgentLatencyTracker.finish(). */
  question: string;
  /** MSISDN-redacted server-side; null for the brief window before the model returns. */
  answer: string | null;
  totalMs: number;
  safetyNet: boolean;
  ok: boolean;
};

export type QaFeedResponse = { recent: QaEntry[] };

export async function fetchQaFeed(): Promise<QaFeedResponse> {
  const res = await fetch("/api/agent/qa");
  if (!res.ok) throw new Error(`agent/qa ${res.status}`);
  return res.json();
}

/** UNKNOWN is distinct from DISCONNECTED: it means hop 2 could not be fetched at all (the
 *  aggregator itself was unreachable), not that a real check found it down. */
export type McpHopStatus = "CONNECTED" | "DISCONNECTED" | "UNKNOWN";

export type McpHop = {
  hop: string;
  target: string;
  status: McpHopStatus;
  pingMs: number;
  /** Self-observed failed→healthy transitions since THIS process started — never a
   *  library-reported lifetime count. null when the hop is UNKNOWN. */
  reconnectsObserved: number | null;
  /** ISO timestamp this process began observing — pairs with reconnectsObserved so a restart
   *  reading as "0 reconnects" is never mistaken for a long, trouble-free history. */
  observedSince: string | null;
  lastError: string | null;
};

export type McpConnectionsResponse = { hops: McpHop[] };

export async function fetchMcpConnections(): Promise<McpConnectionsResponse> {
  const res = await fetch("/api/mcp/connections");
  if (!res.ok) throw new Error(`mcp/connections ${res.status}`);
  return res.json();
}
