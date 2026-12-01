// AI-DBA (database fleet monitoring) — READ-ONLY view of the AI-DBA brain, relayed by
// vcc-database-tool at /api/dba/state (Vite proxies /api/dba to that service, see vite.config.ts).
// This page cannot approve or run database actions: those stay in the AI-DBA console until the
// relay sits behind authentication.

export type DbaReplication = {
  channel: string;
  slave_io_running: string | null;
  slave_sql_running: string | null;
  seconds_behind_master: number | null;
  last_io_errno: number | null;
  last_sql_errno: number | null;
  last_error: string | null;
};

export type DbaAnomaly = {
  code: string;
  severity: "LOW" | "MEDIUM" | "HIGH";
  risk: "LOW" | "MEDIUM" | "HIGH";
  summary: string;
  subject?: string | null;
};

export type DbaNode = {
  agent_id: string;
  site_id: string;
  node_role: string;
  read_only: boolean;
  threads_running: number;
  threads_connected: number;
  uptime: number;
  slow_queries: number;
  queries_per_sec: number | null;
  disk_used_pct: number | null;
  replication: DbaReplication[];
  telemetry_errors: string[];
  seconds_since_report: number;
  stale: boolean;
  anomalies: DbaAnomaly[];
};

export type DbaPending = {
  action_id: string;
  agent_id: string;
  node_role: string | null;
  source_code: string | null;
  age_seconds: number;
  scheduled_at: string | null;
  scheduled_by: string | null;
  action: { command_type: string; params: Record<string, string> };
  diagnosis: { root_cause: string; reasoning: string; risk: string; confidence: number };
};

export type DbaActivity = {
  ts: string;
  event: string;
  agent_id: string | null;
  command_type: string | null;
  operator: string | null;
  reason: string | null;
  result: string | null;
};

export type DbaState = {
  mode: "SANDBOX" | "SHADOW" | "HITL" | "AUTONOMOUS";
  generated_at: string;
  nodes: DbaNode[];
  pending: DbaPending[];
  activity: DbaActivity[];
};

// Phase 6: /api/dba/state is now built natively by this port's own Java pipeline
// (DbaController, docs/dba-port-spec.md) instead of proxying to the Python brain — same JSON
// shape on purpose, so every read-only panel below needed zero changes, only the new action
// buttons wired to runDbaAction/decideDbaPending.
export async function fetchDbaState(): Promise<DbaState> {
  const res = await fetch("/api/dba/state");
  if (!res.ok) throw new Error(`dba-state ${res.status}`);
  return res.json();
}

export class DbaActionError extends Error {}

/** Every mutating call needs this header (docs/dba-port-spec.md §5's auth requirement) — kept
 *  in React state only, NEVER localStorage/sessionStorage (CLAUDE.md §5), so it's re-entered
 *  each session rather than persisted anywhere the browser would remember it. */
function authHeaders(operatorToken: string): HeadersInit {
  return { "Content-Type": "application/json", "X-DBA-Operator-Token": operatorToken };
}

async function postAction<T>(path: string, operatorToken: string, body: unknown): Promise<T> {
  const res = await fetch(path, { method: "POST", headers: authHeaders(operatorToken), body: JSON.stringify(body) });
  if (!res.ok) {
    const detail = await res.json().catch(() => ({ error: res.statusText }));
    throw new DbaActionError(detail.error ?? `${path} ${res.status}`);
  }
  return res.json();
}

/** Operator console button (POST /api/dba/action) — Start/Stop/Repair/Check/etc. Bypasses the
 *  mode gate (a human pressed a real button) but NOT the guardrails, NOT the allow-list. */
export function runDbaAction(
  operatorToken: string,
  agentId: string,
  commandType: string,
  params: Record<string, string>,
  operator: string,
): Promise<{ status: string; result?: unknown }> {
  return postAction("/api/dba/action", operatorToken, {
    agentId, commandType, params, operator,
  });
}

/** HITL approve/reject (POST /api/dba/approve) for a pending card. */
export function decideDbaPending(
  operatorToken: string,
  actionId: string,
  decision: "approve" | "reject",
  approver: string,
): Promise<{ status: string; result?: unknown }> {
  return postAction("/api/dba/approve", operatorToken, { actionId, decision, approver });
}

/** Defers an already-reviewed pending card to run at a specific future time instead of right
 *  now (POST /api/dba/schedule) — e.g. a big cleanup at 3 AM. scheduledAt must be ISO-8601
 *  local date-time with no timezone suffix (e.g. "2026-11-26T03:00:00"), interpreted as UTC. */
export async function scheduleDbaPending(
  actionId: string,
  scheduledAt: string,
  operator: string,
): Promise<{ status: string; scheduledAt: string }> {
  const res = await fetch("/api/dba/schedule", {
    method: "POST",
    headers: { "Content-Type": "application/json" },
    body: JSON.stringify({ actionId, scheduledAt, operator }),
  });
  if (!res.ok) {
    const detail = await res.json().catch(() => ({ error: res.statusText }));
    throw new DbaActionError(detail.error ?? `schedule ${res.status}`);
  }
  return res.json();
}

// Plain-language names for the command codes the brain proposes.
const COMMAND_LABELS: Record<string, string> = {
  REPLICATION_START: "Start replication",
  REPLICATION_STOP: "Stop replication",
  REPLICATION_SKIP_ONE: "Skip one transaction",
  REPLICATION_STATUS: "Check status",
  REPAIR_TABLE: "Repair table",
  OPTIMIZE_TABLE: "Optimize table",
  CHECK_TABLE: "Check table",
  REPAIR_AND_RESUME_REPLICATION: "Repair table and resume",
  PROVISION_REPLICA: "Build replica",
  REBUILD_REPLICA: "Rebuild replica from master",
  KILL_CONNECTION: "End blocking session",
  COLLECT_THREAD_DUMP: "Collect thread dump",
  INSPECT_TABLE_FOR_CLEANUP: "Inspect tables for cleanup",
  COUNT_OLD_ROWS: "Preview old-row count",
  DELETE_OLD_ROWS: "Delete old rows",
  COUNT_ROWS_WHERE: "Preview custom condition",
  DELETE_ROWS_WHERE: "Delete rows (custom condition)",
  ONLINE_SCHEMA_NOOP: "Reclaim table space",
  SWAP_RETENTION_PREPARE: "Prepare retention rebuild",
  SWAP_RETENTION_FINALIZE: "Finalize retention rebuild (swap)",
  SWAP_RETENTION_DROP_OLD: "Drop old table (retention rebuild)",
  TRUNCATE_TABLE: "Truncate table (wipe all rows)",
  DB_DUMP: "Database dump",
  INSTALL_PROCEDURE: "Install stored procedure/function",
};
export const commandLabel = (c: string | null | undefined) =>
  c ? (COMMAND_LABELS[c] ?? c) : "—";

export type DbaTopTable = {
  schema_name: string;
  table_name: string;
  engine: string | null;
  size_mb: number;
};

export type DbaTopTablesResponse = {
  agentId: string;
  usedPct: number;
  diskHighThresholdPct: number;
  topTables: DbaTopTable[];
};

export async function fetchTopTables(agentId: string): Promise<DbaTopTablesResponse> {
  const res = await fetch(`/api/dba/${encodeURIComponent(agentId)}/top-tables`);
  if (!res.ok) throw new DbaActionError(`top-tables ${res.status}`);
  return res.json();
}

export type CleanupPreviewResult = { dateColumnUsed: string; rowCount: number; raw: string };

/** Read-only row-count preview (COUNT_OLD_ROWS) — never deletes anything. */
export async function previewCleanup(
  agentId: string,
  body: { schema: string; table: string; dateColumn?: string; olderThanDays: number },
): Promise<CleanupPreviewResult> {
  const res = await fetch(`/api/dba/${encodeURIComponent(agentId)}/cleanup-preview`, {
    method: "POST",
    headers: { "Content-Type": "application/json" },
    body: JSON.stringify(body),
  });
  if (!res.ok) {
    const detail = await res.json().catch(() => ({ error: res.statusText }));
    throw new DbaActionError(detail.error ?? `cleanup-preview ${res.status}`);
  }
  return res.json();
}

/** Creates a pending approval card (DELETE_OLD_ROWS) — still requires decideDbaPending/approve
 *  and DbaGuardrails before anything is actually deleted. */
export async function requestCleanup(
  agentId: string,
  body: {
    schema: string; table: string; dateColumn?: string; olderThanDays: number;
    expectedRowCount: number; operator: string;
  },
): Promise<{ status: string; actionId: string }> {
  const res = await fetch(`/api/dba/${encodeURIComponent(agentId)}/cleanup-execute`, {
    method: "POST",
    headers: { "Content-Type": "application/json" },
    body: JSON.stringify(body),
  });
  if (!res.ok) {
    const detail = await res.json().catch(() => ({ error: res.statusText }));
    throw new DbaActionError(detail.error ?? `cleanup-execute ${res.status}`);
  }
  return res.json();
}

/** Requests a disk-space reclaim rebuild (ALTER TABLE ... ENGINE=InnoDB) on a bloated table -
 *  unlike requestCleanup, this physically shrinks the file instead of just freeing space inside
 *  it. Still only creates a pending approval card; nothing runs until it's approved. */
export async function requestReclaim(
  agentId: string,
  body: { schema: string; table: string; operator: string },
): Promise<{ status: string; actionId: string }> {
  const res = await fetch(`/api/dba/${encodeURIComponent(agentId)}/reclaim-execute`, {
    method: "POST",
    headers: { "Content-Type": "application/json" },
    body: JSON.stringify(body),
  });
  if (!res.ok) {
    const detail = await res.json().catch(() => ({ error: res.statusText }));
    throw new DbaActionError(detail.error ?? `reclaim-execute ${res.status}`);
  }
  return res.json();
}

/** Read-only row-count preview for a caller-supplied condition (COUNT_ROWS_WHERE) — for tables
 *  with no usable date column (e.g. vcc.left_msisdn), instead of the age-based previewCleanup. */
export async function previewCleanupWhere(
  agentId: string,
  body: { schema: string; table: string; whereClause: string },
): Promise<{ rowCount: number; raw: string }> {
  const res = await fetch(`/api/dba/${encodeURIComponent(agentId)}/cleanup-preview-where`, {
    method: "POST",
    headers: { "Content-Type": "application/json" },
    body: JSON.stringify(body),
  });
  if (!res.ok) {
    const detail = await res.json().catch(() => ({ error: res.statusText }));
    throw new DbaActionError(detail.error ?? `cleanup-preview-where ${res.status}`);
  }
  return res.json();
}

/** Creates a pending approval card (DELETE_ROWS_WHERE) for a caller-supplied condition — same
 *  HITL path as requestCleanup; DbaGuardrails always requires an operator for this one. */
export async function requestCleanupWhere(
  agentId: string,
  body: { schema: string; table: string; whereClause: string; expectedRowCount: number; operator: string },
): Promise<{ status: string; actionId: string }> {
  const res = await fetch(`/api/dba/${encodeURIComponent(agentId)}/cleanup-execute-where`, {
    method: "POST",
    headers: { "Content-Type": "application/json" },
    body: JSON.stringify(body),
  });
  if (!res.ok) {
    const detail = await res.json().catch(() => ({ error: res.statusText }));
    throw new DbaActionError(detail.error ?? `cleanup-execute-where ${res.status}`);
  }
  return res.json();
}

/** Creates a pending approval card (TRUNCATE_TABLE) — a whole-table, instant, irreversible wipe.
 *  No row-count preview exists (truncate doesn't care how many rows there are); instead the
 *  operator must retype the exact table name as confirmTable, both here and again by
 *  DbaGuardrails at approval time. Same HITL path as every other request* function — this only
 *  ever creates the pending card, the actual TRUNCATE still needs decideDbaPending/approve. */
export async function requestTruncate(
  agentId: string,
  body: { schema: string; table: string; confirmTable: string; operator: string },
): Promise<{ status: string; actionId: string }> {
  const res = await fetch(`/api/dba/${encodeURIComponent(agentId)}/truncate-execute`, {
    method: "POST",
    headers: { "Content-Type": "application/json" },
    body: JSON.stringify(body),
  });
  if (!res.ok) {
    const detail = await res.json().catch(() => ({ error: res.statusText }));
    throw new DbaActionError(detail.error ?? `truncate-execute ${res.status}`);
  }
  return res.json();
}

export type DumpMode = "FULL" | "SCHEMA_ONLY" | "TABLE" | "PROCEDURES";

/** Requests a mysqldump-based dump (DB_DUMP) — dispatched immediately (not a pending card):
 *  it only writes a .sql file to the agent host's own disk, never touches the monitored
 *  database's data. Returns a jobId to poll with fetchJobStatus (dumps run async). */
export async function requestDump(
  agentId: string,
  body: {
    schema: string; mode: DumpMode; table?: string; ignoreTables?: string;
    procedureName?: string; operator: string;
  },
): Promise<{ jobId: string; raw: string }> {
  const res = await fetch(`/api/dba/${encodeURIComponent(agentId)}/dump`, {
    method: "POST",
    headers: { "Content-Type": "application/json" },
    body: JSON.stringify(body),
  });
  if (!res.ok) {
    const detail = await res.json().catch(() => ({ error: res.statusText }));
    throw new DbaActionError(detail.error ?? `dump ${res.status}`);
  }
  return res.json();
}

export type JobStatusResult = { state: "RUNNING" | "SUCCESS" | "FAILED" | "UNKNOWN"; detail: string; raw: string };

/** Polls an async job (DB_DUMP, DELETE_OLD_ROWS, etc.) — read-only, no approval involved. */
export async function fetchJobStatus(agentId: string, jobId: string): Promise<JobStatusResult> {
  const res = await fetch(`/api/dba/${encodeURIComponent(agentId)}/job-status?jobId=${encodeURIComponent(jobId)}`);
  if (!res.ok) {
    const detail = await res.json().catch(() => ({ error: res.statusText }));
    throw new DbaActionError(detail.error ?? `job-status ${res.status}`);
  }
  return res.json();
}

/** Creates a pending approval card (INSTALL_PROCEDURE) for an operator-authored CREATE
 *  PROCEDURE/FUNCTION statement — always requires approval, never auto-executed (see
 *  DbaGuardrails/DbaAuthorityGate: this is the one command that runs human-written SQL text). */
export async function requestInstallProcedure(
  agentId: string,
  body: { schema: string; procedureName: string; sql: string; operator: string },
): Promise<{ status: string; actionId: string }> {
  const res = await fetch(`/api/dba/${encodeURIComponent(agentId)}/procedure-install`, {
    method: "POST",
    headers: { "Content-Type": "application/json" },
    body: JSON.stringify(body),
  });
  if (!res.ok) {
    const detail = await res.json().catch(() => ({ error: res.statusText }));
    throw new DbaActionError(detail.error ?? `procedure-install ${res.status}`);
  }
  return res.json();
}

export function ago(seconds: number): string {
  if (seconds < 90) return `${Math.round(seconds)}s ago`;
  if (seconds < 5400) return `${Math.round(seconds / 60)}m ago`;
  return `${Math.round(seconds / 3600)}h ago`;
}

// A replication link is healthy only when BOTH threads run; NULL lag means unknown, not zero.
export const replicationHealthy = (r: DbaReplication) =>
  r.slave_io_running === "Yes" && r.slave_sql_running === "Yes";
