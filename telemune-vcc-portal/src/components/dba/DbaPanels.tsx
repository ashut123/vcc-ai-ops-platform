import { useEffect, useState } from "react";
import {
  AlertTriangle, CheckCircle2, Database, Download, FileCode, Loader2, Minimize2, Server, Trash2,
} from "lucide-react";
import { StatusPill } from "@/components/vcc";
import {
  ago,
  commandLabel,
  decideDbaPending,
  fetchJobStatus,
  fetchTopTables,
  previewCleanup,
  previewCleanupWhere,
  replicationHealthy,
  requestCleanup,
  requestCleanupWhere,
  requestDump,
  requestInstallProcedure,
  requestReclaim,
  requestTruncate,
  scheduleDbaPending,
  type DbaActivity,
  type DbaNode,
  type DbaPending,
  type DbaState,
  type DbaTopTable,
  type DumpMode,
} from "@/lib/dba-api";

/** Shared by every action button below — the operator identity the action/approve endpoints
 *  record in the audit log, and the shared token that authenticates the call. Both live only
 *  in the page's own React state (see DbaPage), never localStorage/sessionStorage. */
export type DbaOperator = { token: string; name: string };

const SEV_CLASS = {
  HIGH: "bg-destructive/10 text-destructive ring-destructive/20",
  MEDIUM: "bg-warning/10 text-warning ring-warning/20",
  LOW: "bg-info/10 text-info ring-info/20",
} as const;

function Section({ title, hint, children }: { title: string; hint?: string; children: React.ReactNode }) {
  return (
    <section className="panel fade-up mt-6 rounded-2xl">
      <div className="flex items-baseline justify-between border-b border-border/60 px-6 py-4">
        <div className="text-xs font-semibold uppercase tracking-wider text-muted-foreground">{title}</div>
        {hint && <div className="text-xs text-muted-foreground">{hint}</div>}
      </div>
      <div className="px-6 py-4">{children}</div>
    </section>
  );
}

function Empty({ text }: { text: string }) {
  return <div className="py-6 text-center text-sm text-muted-foreground">{text}</div>;
}

/** Fleet-wide numbers. Every figure is derived from the brain's live state. */
export function FleetSummary({ state }: { state: DbaState }) {
  const nodes = state.nodes;
  const alerts = nodes.flatMap((n) => n.anomalies);
  const critical = alerts.filter((a) => a.severity === "HIGH").length;
  const links = nodes.flatMap((n) => n.replication);
  const streaming = links.filter(replicationHealthy).length;
  const cells: { label: string; value: string; tone: string; hint: string }[] = [
    {
      label: "Open alerts",
      value: String(alerts.length),
      tone: critical ? "text-destructive" : alerts.length ? "text-warning" : "text-success",
      hint: critical ? `${critical} critical` : "none critical",
    },
    {
      label: "Replication",
      value: `${streaming}/${links.length}`,
      tone: streaming === links.length ? "text-success" : "text-destructive",
      hint: "channels streaming",
    },
    {
      label: "Nodes reporting",
      value: `${nodes.filter((n) => !n.stale).length}/${nodes.length}`,
      tone: nodes.every((n) => !n.stale) ? "text-success" : "text-warning",
      hint: "fresh telemetry",
    },
    {
      label: "Awaiting approval",
      value: String(state.pending.length),
      tone: state.pending.length ? "text-warning" : "text-foreground",
      hint: "proposed actions",
    },
  ];
  return (
    <div className="grid grid-cols-2 gap-px overflow-hidden rounded-2xl border border-border bg-border md:grid-cols-4">
      {cells.map((c) => (
        <div key={c.label} className="bg-card p-5">
          <div className="text-xs font-semibold uppercase tracking-wide text-muted-foreground">{c.label}</div>
          <div className={`mt-3 text-3xl font-semibold tracking-tight ${c.tone}`}>{c.value}</div>
          <div className="mt-1 text-xs text-muted-foreground">{c.hint}</div>
        </div>
      ))}
    </div>
  );
}

function NodeCard({ node }: { node: DbaNode }) {
  const bad = node.anomalies.length > 0 || node.stale;
  return (
    <div className="rounded-xl border border-border bg-card p-4">
      <div className="flex items-center justify-between">
        <div className="flex items-center gap-2">
          <Server className="h-4 w-4 text-muted-foreground" />
          <span className="text-sm font-semibold">{node.agent_id}</span>
          <span className="text-xs text-muted-foreground">{node.node_role}</span>
        </div>
        <StatusPill
          dot={node.stale ? "danger" : bad ? "warning" : "success"}
          label={node.stale ? "No report" : bad ? "Needs attention" : "Healthy"}
        />
      </div>
      <dl className="mt-3 grid grid-cols-3 gap-3 text-xs">
        <div><dt className="text-muted-foreground">Threads running</dt><dd className="text-base font-semibold">{node.threads_running}</dd></div>
        <div><dt className="text-muted-foreground">Connections</dt><dd className="text-base font-semibold">{node.threads_connected}</dd></div>
        <div><dt className="text-muted-foreground">Disk used</dt><dd className="text-base font-semibold">{node.disk_used_pct != null ? `${node.disk_used_pct}%` : "—"}</dd></div>
        <div><dt className="text-muted-foreground">Queries/s</dt><dd className="text-base font-semibold">{node.queries_per_sec ?? "—"}</dd></div>
        <div><dt className="text-muted-foreground">Slow queries</dt><dd className="text-base font-semibold">{node.slow_queries}</dd></div>
        <div><dt className="text-muted-foreground">Last report</dt><dd className="text-base font-semibold">{ago(node.seconds_since_report)}</dd></div>
      </dl>
      {node.telemetry_errors.length > 0 && (
        <div className="mt-3 rounded-lg bg-warning/10 px-3 py-2 text-xs text-warning">
          {node.telemetry_errors.join("; ")}
        </div>
      )}
    </div>
  );
}

export function ServersPanel({ nodes }: { nodes: DbaNode[] }) {
  return (
    <Section title="Servers" hint="Live agent telemetry">
      {nodes.length === 0 ? (
        <Empty text="No node has reported yet." />
      ) : (
        <div className="grid gap-4 md:grid-cols-2">{nodes.map((n) => <NodeCard key={n.agent_id} node={n} />)}</div>
      )}
    </Section>
  );
}

export function ReplicationPanel({ nodes }: { nodes: DbaNode[] }) {
  // A stopped channel now recovers on its own (vcc.dba.auto-start-replication /
  // auto-rebuild-replica) with no approval click - DETECTED/RESOLVED mail is the record of
  // it, not a dashboard warning. So this panel only ever shows healthy channels; a stopped
  // one simply disappears from view here for the short window until it's auto-fixed, rather
  // than surfacing a "Stopped" card with a manual Start button that duplicates what the
  // backend is already doing by itself.
  const rows = nodes
      .flatMap((n) => n.replication.map((r) => ({ node: n, r })))
      .filter(({ r }) => replicationHealthy(r));
  return (
    <Section title="Replication" hint="Both threads must run">
      {rows.length === 0 ? (
        <Empty text="No replication channel is configured on any reporting node." />
      ) : (
        <div className="divide-y divide-border/60">
          {rows.map(({ node, r }) => (
            <div key={`${node.agent_id}-${r.channel}`} className="flex flex-wrap items-center justify-between gap-3 py-3">
              <div className="flex items-center gap-3">
                <Database className="h-4 w-4 text-muted-foreground" />
                <div>
                  <div className="text-sm font-medium">{node.agent_id} · {r.channel}</div>
                  <div className="text-xs text-muted-foreground">
                    IO {r.slave_io_running ?? "?"} · SQL {r.slave_sql_running ?? "?"} ·{" "}
                    {r.seconds_behind_master != null ? `${r.seconds_behind_master}s behind` : "lag unknown"}
                  </div>
                </div>
              </div>
              <StatusPill dot="success" label="Streaming" />
            </div>
          ))}
        </div>
      )}
    </Section>
  );
}

/** One table row: "older than N days" input + Preview + Request Cleanup. Preview never deletes;
 *  Request Cleanup only ever creates a pending approval card (same HITL path as everything else
 *  in PendingPanel — it is not executed from here). */
function CleanupRow({
  agentId, schema, table, sizeMb, engine, isBloated, operator, onRequested,
}: {
  agentId: string; schema: string; table: string; sizeMb?: number; engine?: string | null;
  isBloated: boolean; operator: DbaOperator; onRequested: () => void;
}) {
  const [days, setDays] = useState(90);
  const [dateColumn, setDateColumn] = useState("");
  const [busy, setBusy] = useState<"preview" | "request" | null>(null);
  const [error, setError] = useState<string | null>(null);
  const [preview, setPreview] = useState<{ rowCount: number; dateColumnUsed: string } | null>(null);
  const [requested, setRequested] = useState(false);
  const [reclaimBusy, setReclaimBusy] = useState(false);
  const [reclaimRequested, setReclaimRequested] = useState(false);
  const [reclaimError, setReclaimError] = useState<string | null>(null);

  // Fallback path for tables with no date column at all (e.g. vcc.left_msisdn): a caller-
  // supplied condition instead of an age cutoff, surfaced only once age-based Preview has
  // actually hit that specific wall, not shown pre-emptively for every table.
  const [noDateColumn, setNoDateColumn] = useState(false);
  const [whereClause, setWhereClause] = useState("");
  const [whereBusy, setWhereBusy] = useState<"preview" | "request" | null>(null);
  const [whereError, setWhereError] = useState<string | null>(null);
  const [wherePreview, setWherePreview] = useState<{ rowCount: number } | null>(null);
  const [whereRequested, setWhereRequested] = useState(false);

  // One-click whole-table wipe — no retyping required. A first click arms it ("Click again to
  // truncate <table>"), the second click actually requests it; this creates a pending approval
  // card same as everything else here, it never executes directly from this button.
  const [truncateArmed, setTruncateArmed] = useState(false);
  const [truncateBusy, setTruncateBusy] = useState(false);
  const [truncateRequested, setTruncateRequested] = useState(false);
  const [truncateError, setTruncateError] = useState<string | null>(null);

  const doTruncate = async () => {
    if (!truncateArmed) {
      setTruncateArmed(true);
      return;
    }
    setTruncateBusy(true);
    setTruncateError(null);
    try {
      await requestTruncate(agentId, {
        schema, table, confirmTable: table, operator: operator.name || "console",
      });
      setTruncateRequested(true);
      onRequested();
    } catch (e) {
      setTruncateError(e instanceof Error ? e.message : String(e));
    } finally {
      setTruncateBusy(false);
    }
  };

  const doPreviewWhere = async () => {
    if (!whereClause.trim()) return;
    setWhereBusy("preview");
    setWhereError(null);
    setWherePreview(null);
    try {
      const res = await previewCleanupWhere(agentId, { schema, table, whereClause });
      setWherePreview(res);
    } catch (e) {
      setWhereError(e instanceof Error ? e.message : String(e));
    } finally {
      setWhereBusy(null);
    }
  };

  const doRequestWhere = async () => {
    if (!wherePreview) return;
    setWhereBusy("request");
    setWhereError(null);
    try {
      await requestCleanupWhere(agentId, {
        schema, table, whereClause, expectedRowCount: wherePreview.rowCount,
        operator: operator.name || "console",
      });
      setWhereRequested(true);
      onRequested();
    } catch (e) {
      setWhereError(e instanceof Error ? e.message : String(e));
    } finally {
      setWhereBusy(null);
    }
  };

  // Independent of the delete flow above - a DELETE only frees space WITHIN the table's own
  // file, it never shrinks it; this physically rebuilds the file (ALTER TABLE ... ENGINE=InnoDB)
  // to actually return space to the OS, so it needs no row-count preview of its own.
  const doReclaim = async () => {
    setReclaimBusy(true);
    setReclaimError(null);
    try {
      await requestReclaim(agentId, { schema, table, operator: operator.name || "console" });
      setReclaimRequested(true);
      onRequested();
    } catch (e) {
      setReclaimError(e instanceof Error ? e.message : String(e));
    } finally {
      setReclaimBusy(false);
    }
  };

  const doPreview = async () => {
    setBusy("preview");
    setError(null);
    setPreview(null);
    try {
      const res = await previewCleanup(agentId, {
        schema, table, dateColumn: dateColumn || undefined, olderThanDays: days,
      });
      setPreview(res);
    } catch (e) {
      const msg = e instanceof Error ? e.message : String(e);
      // No DATE/DATETIME/TIMESTAMP column at all isn't a failure to recover from (no column to
      // type in) - it's this table permanently not being a candidate for age-based cleanup
      // (e.g. vcc.left_msisdn, a flat MSISDN list with nothing to date). Say that plainly
      // instead of surfacing the raw "agent refused the command: ..." 403 body, which reads as
      // a system error on repeat.
      const hasNoDateColumn = msg.includes("no DATE/DATETIME/TIMESTAMP column found");
      setNoDateColumn(hasNoDateColumn);
      setError(
        hasNoDateColumn
          ? "This table has no date/time column, so it isn't eligible for age-based cleanup. "
            + "Use the custom condition below instead."
          : msg,
      );
    } finally {
      setBusy(null);
    }
  };

  const doRequest = async () => {
    if (!preview) return;
    setBusy("request");
    setError(null);
    try {
      await requestCleanup(agentId, {
        schema, table, dateColumn: preview.dateColumnUsed || undefined, olderThanDays: days,
        expectedRowCount: preview.rowCount, operator: operator.name || "console",
      });
      setRequested(true);
      onRequested();
    } catch (e) {
      setError(e instanceof Error ? e.message : String(e));
    } finally {
      setBusy(null);
    }
  };

  // Once truncate is requested the table is about to be (or already was, by the time it's
  // approved) wiped - leaving the row sitting here inviting a second click, or staring at a
  // disabled "Requested" button until the next telemetry cycle quietly drops it from the
  // top-tables list, is just noise. Pull it out of the list immediately instead.
  if (truncateRequested) return null;

  return (
    <div className="py-2">
    <div className="flex flex-wrap items-center gap-2 text-xs">
      <span className="min-w-0 flex-1 font-medium">
        {schema}.{table}
        {sizeMb != null && (
          <span className="ml-2 font-normal text-muted-foreground">
            {sizeMb.toLocaleString()} MB{engine ? ` · ${engine}` : ""}
          </span>
        )}
      </span>
      <input
        type="number"
        min={1}
        value={days}
        onChange={(e) => { setDays(Number(e.target.value) || 1); setPreview(null); }}
        className="w-16 rounded-md border border-border bg-background px-2 py-1"
      />
      <span className="text-muted-foreground">days</span>
      <input
        type="text"
        placeholder="dateColumn (optional)"
        value={dateColumn}
        onChange={(e) => { setDateColumn(e.target.value); setPreview(null); }}
        className="w-36 rounded-md border border-border bg-background px-2 py-1"
      />
      <button
        type="button"
        onClick={doPreview}
        disabled={busy !== null}
        className="rounded-md border border-border px-2.5 py-1 font-medium hover:bg-surface-elevated disabled:opacity-50"
      >
        {busy === "preview" ? <Loader2 className="h-3 w-3 animate-spin" /> : "Preview"}
      </button>
      {preview && (
        <span className="text-muted-foreground">
          {preview.rowCount} row(s) older than {days}d (on {preview.dateColumnUsed})
        </span>
      )}
      <button
        type="button"
        onClick={doRequest}
        disabled={busy !== null || !preview || requested}
        className="inline-flex items-center gap-1 rounded-md bg-primary px-2.5 py-1 font-medium text-primary-foreground hover:opacity-90 disabled:opacity-50"
      >
        {busy === "request" ? <Loader2 className="h-3 w-3 animate-spin" /> : <Trash2 className="h-3 w-3" />}
        {requested ? "Requested" : "Request Cleanup"}
      </button>
      <button
        type="button"
        onClick={doReclaim}
        disabled={reclaimBusy || reclaimRequested || !isBloated}
        title={
          isBloated
            ? "Rebuilds the table in place to shrink its file and return space to the OS — use after a delete to actually reduce disk %"
            : "Not currently bloated — nothing to reclaim on this table"
        }
        className="inline-flex items-center gap-1 rounded-md border border-border px-2.5 py-1 font-medium hover:bg-surface-elevated disabled:opacity-50"
      >
        {reclaimBusy ? <Loader2 className="h-3 w-3 animate-spin" /> : <Minimize2 className="h-3 w-3" />}
        {reclaimRequested ? "Requested" : "Reclaim space"}
      </button>
      {error && <span className="text-destructive">{error}</span>}
      {reclaimError && <span className="text-destructive">{reclaimError}</span>}
    </div>
    {noDateColumn && (
      <div className="mt-1 flex flex-wrap items-center gap-2 pl-0 text-xs">
        <span className="text-muted-foreground">Custom condition:</span>
        <input
          type="text"
          placeholder="e.g. msisdn IN ('911234567890')"
          value={whereClause}
          onChange={(e) => { setWhereClause(e.target.value); setWherePreview(null); }}
          className="w-64 rounded-md border border-border bg-background px-2 py-1"
        />
        <button
          type="button"
          onClick={doPreviewWhere}
          disabled={whereBusy !== null || !whereClause.trim()}
          className="rounded-md border border-border px-2.5 py-1 font-medium hover:bg-surface-elevated disabled:opacity-50"
        >
          {whereBusy === "preview" ? <Loader2 className="h-3 w-3 animate-spin" /> : "Preview"}
        </button>
        {wherePreview && (
          <span className="text-muted-foreground">{wherePreview.rowCount} row(s) match</span>
        )}
        <button
          type="button"
          onClick={doRequestWhere}
          disabled={whereBusy !== null || !wherePreview || whereRequested}
          className="inline-flex items-center gap-1 rounded-md bg-primary px-2.5 py-1 font-medium text-primary-foreground hover:opacity-90 disabled:opacity-50"
        >
          {whereBusy === "request" ? <Loader2 className="h-3 w-3 animate-spin" /> : <Trash2 className="h-3 w-3" />}
          {whereRequested ? "Requested" : "Request Cleanup"}
        </button>
        {whereError && <span className="text-destructive">{whereError}</span>}
      </div>
    )}
    <div className="mt-1 flex flex-wrap items-center gap-2 pl-0 text-xs">
      <button
        type="button"
        onClick={doTruncate}
        onBlur={() => setTruncateArmed(false)}
        disabled={truncateBusy || truncateRequested}
        title="Creates a pending approval to TRUNCATE this table — all rows gone instantly, no WHERE clause, cannot be undone"
        className="inline-flex items-center gap-1 rounded-md border border-destructive bg-destructive/10 px-2.5 py-1 font-medium text-destructive hover:bg-destructive/20 disabled:opacity-50"
      >
        {truncateBusy ? <Loader2 className="h-3 w-3 animate-spin" /> : <AlertTriangle className="h-3 w-3" />}
        {truncateRequested ? "Requested" : truncateArmed ? `Click again to truncate ${table}` : "Truncate table"}
      </button>
      {truncateError && <span className="text-destructive">{truncateError}</span>}
    </div>
    </div>
  );
}

function NodeDiskCleanup({ node, operator, onChanged }: {
  node: DbaNode; operator: DbaOperator; onChanged: () => void;
}) {
  const [topTables, setTopTables] = useState<DbaTopTable[] | null>(null);
  const [error, setError] = useState<string | null>(null);
  // "vcc" is the only real schema in this system (CLAUDE.md s1) - a separate schema box only
  // invited mistakes (observed live 2026-11-25: a user typed the table name into both fields,
  // pointing at a nonexistent "schema_name == table_name" pair), so manual search is table-only.
  const MANUAL_SEARCH_SCHEMA = "vcc";
  const [manualTable, setManualTable] = useState("");

  useEffect(() => {
    let cancelled = false;
    fetchTopTables(node.agent_id)
      .then((r) => { if (!cancelled) setTopTables(r.topTables); })
      .catch((e) => { if (!cancelled) setError(e instanceof Error ? e.message : String(e)); });
    return () => { cancelled = true; };
    // eslint-disable-next-line react-hooks/exhaustive-deps
  }, [node.agent_id]);

  return (
    <div className="rounded-xl border border-border bg-card p-4">
      <div className="flex items-center justify-between">
        <div className="flex items-center gap-2">
          <Server className="h-4 w-4 text-muted-foreground" />
          <span className="text-sm font-semibold">{node.agent_id}</span>
        </div>
        <StatusPill dot="warning" label={`Disk ${node.disk_used_pct}%`} />
      </div>
      {error && <div className="mt-2 text-xs text-destructive">Could not load top tables: {error}</div>}
      {!error && topTables == null && (
        <div className="mt-2 flex items-center gap-2 text-xs text-muted-foreground">
          <Loader2 className="h-3 w-3 animate-spin" /> Loading top tables…
        </div>
      )}
      {topTables && topTables.length === 0 && (
        <div className="mt-2 text-xs text-muted-foreground">No tables reported.</div>
      )}
      {topTables && topTables.length > 0 && (
        <div className="mt-2 divide-y divide-border/60">
          {topTables.map((t) => {
            const subject = `${t.schema_name}.${t.table_name}`;
            const isBloated = node.anomalies.some((a) => a.code === "TABLE_BLOAT" && a.subject === subject);
            return (
              <CleanupRow
                key={subject}
                agentId={node.agent_id}
                schema={t.schema_name}
                table={t.table_name}
                sizeMb={t.size_mb}
                engine={t.engine}
                isBloated={isBloated}
                operator={operator}
                onRequested={onChanged}
              />
            );
          })}
        </div>
      )}
      <div className="mt-3 border-t border-border/60 pt-3">
        <div className="mb-2 text-xs font-semibold uppercase tracking-wide text-muted-foreground">
          Search other table
        </div>
        <div className="flex flex-wrap items-center gap-2 text-xs">
          <input
            type="text"
            placeholder="table name"
            value={manualTable}
            onChange={(e) => setManualTable(e.target.value)}
            className="w-48 rounded-md border border-border bg-background px-2 py-1"
          />
        </div>
        {manualTable && (
          <CleanupRow
            agentId={node.agent_id}
            schema={MANUAL_SEARCH_SCHEMA}
            table={manualTable}
            // Not in the top-10 list, so there's no anomaly to check locally - let the
            // server-side guardrail (re-checked against live bloat at approval time) be the
            // real gate instead of guessing here.
            isBloated={true}
            operator={operator}
            onRequested={onChanged}
          />
        )}
      </div>
    </div>
  );
}

/** DISK CLEANUP — only shown for nodes whose last-reported disk usage is at/above the configured
 *  threshold (same number the rules engine used to raise DISK_HIGH_WITH_CANDIDATES). Degrades
 *  independently: a node whose top-tables fetch fails shows its own inline error, never blanks
 *  the rest of the dashboard. */
export function DiskCleanupPanel({ nodes, operator, onChanged }: {
  nodes: DbaNode[]; operator: DbaOperator; onChanged: () => void;
}) {
  // Reuse the backend's own verdict (DISK_HIGH_WITH_CANDIDATES) instead of re-deriving the
  // threshold client-side - a hardcoded number here would drift from vcc.dba.disk-high-threshold-pct.
  const highNodes = nodes.filter((n) => n.anomalies.some((a) => a.code === "DISK_HIGH_WITH_CANDIDATES"));
  return (
    <Section title="Disk cleanup" hint="Top-10 largest tables when disk usage is high">
      {highNodes.length === 0 ? (
        <Empty text="No node is currently at/above the disk-high threshold." />
      ) : (
        <div className="grid gap-4 md:grid-cols-2">
          {highNodes.map((n) => (
            <NodeDiskCleanup key={n.agent_id} node={n} operator={operator} onChanged={onChanged} />
          ))}
        </div>
      )}
    </Section>
  );
}

export function AlertsPanel({ nodes }: { nodes: DbaNode[] }) {
  const rows = nodes.flatMap((n) => n.anomalies.map((a) => ({ node: n, a })));
  return (
    <Section title="Alerts" hint="Detected by the rules engine">
      {rows.length === 0 ? (
        <div className="flex items-center justify-center gap-2 py-6 text-sm text-success">
          <CheckCircle2 className="h-4 w-4" /> No open alerts.
        </div>
      ) : (
        <ul className="space-y-2">
          {rows.map(({ node, a }, i) => (
            <li key={`${node.agent_id}-${a.code}-${i}`} className="flex gap-3 rounded-xl border border-border bg-card p-3">
              <AlertTriangle className="mt-0.5 h-4 w-4 shrink-0 text-destructive" />
              <div className="min-w-0">
                <div className="flex flex-wrap items-center gap-2">
                  <span className="text-sm font-semibold">{a.code}</span>
                  <span className={`rounded-full px-2 py-0.5 text-[10px] font-semibold ring-1 ring-inset ${SEV_CLASS[a.severity] ?? SEV_CLASS.LOW}`}>{a.severity}</span>
                  <span className="text-xs text-muted-foreground">on {node.agent_id}</span>
                </div>
                <div className="mt-1 break-words text-xs text-muted-foreground">{a.summary}</div>
              </div>
            </li>
          ))}
        </ul>
      )}
    </Section>
  );
}

function PendingCard({ p, operator, onDone }: { p: DbaPending; operator: DbaOperator; onDone: () => void }) {
  const [busy, setBusy] = useState<"approve" | "reject" | "schedule" | null>(null);
  const [error, setError] = useState<string | null>(null);
  const [scheduleAt, setScheduleAt] = useState("");

  const decide = async (decision: "approve" | "reject") => {
    setBusy(decision);
    setError(null);
    try {
      await decideDbaPending(operator.token, p.action_id, decision, operator.name || "console");
      onDone();
    } catch (e) {
      setError(e instanceof Error ? e.message : String(e));
    } finally {
      setBusy(null);
    }
  };

  // Defers this already-reviewed action to a specific future time instead of running it now
  // (e.g. 3 AM, to avoid any live-traffic impact) — not unattended auto-approval: a human is
  // choosing the delay right now, and DbaScheduledExecutor re-checks guardrails again when it
  // actually fires, same as clicking Approve would.
  const doSchedule = async () => {
    if (!scheduleAt) return;
    setBusy("schedule");
    setError(null);
    try {
      await scheduleDbaPending(p.action_id, scheduleAt, operator.name || "console");
      onDone();
    } catch (e) {
      setError(e instanceof Error ? e.message : String(e));
    } finally {
      setBusy(null);
    }
  };

  return (
    <li className="rounded-xl border border-border bg-card p-3">
      <div className="flex flex-wrap items-center justify-between gap-2">
        <span className="text-sm font-semibold">{commandLabel(p.action.command_type)}</span>
        <span className="text-xs text-muted-foreground">{p.agent_id} · {ago(p.age_seconds)}</span>
      </div>
      {p.diagnosis?.reasoning && (
        <div className="mt-1 line-clamp-3 text-xs text-muted-foreground">
          <span className="font-medium text-foreground">Sarvam:</span> {p.diagnosis.reasoning}
        </div>
      )}
      {p.scheduled_at && (
        <div className="mt-1 text-xs text-muted-foreground">
          Scheduled for {new Date(p.scheduled_at).toLocaleString()}
          {p.scheduled_by ? ` by ${p.scheduled_by}` : ""} — runs automatically, or click
          Approve below to run it right now instead.
        </div>
      )}
      <div className="mt-2 flex flex-wrap items-center gap-2">
        <button
          type="button"
          onClick={() => decide("approve")}
          disabled={busy !== null}
          className="rounded-md bg-primary px-2.5 py-1 text-xs font-medium text-primary-foreground hover:opacity-90 disabled:opacity-50"
        >
          {busy === "approve" ? <Loader2 className="h-3 w-3 animate-spin" /> : "Approve"}
        </button>
        <button
          type="button"
          onClick={() => decide("reject")}
          disabled={busy !== null}
          className="rounded-md border border-border px-2.5 py-1 text-xs font-medium hover:bg-surface-elevated disabled:opacity-50"
        >
          {busy === "reject" ? <Loader2 className="h-3 w-3 animate-spin" /> : "Reject"}
        </button>
        <input
          type="datetime-local"
          value={scheduleAt}
          onChange={(e) => setScheduleAt(e.target.value)}
          className="rounded-md border border-border bg-background px-2 py-1 text-xs"
        />
        <button
          type="button"
          onClick={doSchedule}
          disabled={busy !== null || !scheduleAt}
          title="Run this action automatically at the chosen time instead of now"
          className="rounded-md border border-border px-2.5 py-1 text-xs font-medium hover:bg-surface-elevated disabled:opacity-50"
        >
          {busy === "schedule" ? <Loader2 className="h-3 w-3 animate-spin" /> : "Schedule"}
        </button>
        {error && <span className="text-xs text-destructive">{error}</span>}
      </div>
    </li>
  );
}

export function PendingPanel({ pending, operator, onChanged }: {
  pending: DbaPending[]; operator: DbaOperator; onChanged: () => void;
}) {
  return (
    <Section title="Awaiting approval" hint="HITL — approve or reject below">
      {pending.length === 0 ? (
        <Empty text="Nothing is waiting for approval." />
      ) : (
        <ul className="space-y-2">
          {pending.map((p) => (
            <PendingCard key={p.action_id} p={p} operator={operator} onDone={onChanged} />
          ))}
        </ul>
      )}
    </Section>
  );
}

export function ActivityPanel({ activity }: { activity: DbaActivity[] }) {
  return (
    <Section title="Audit log" hint="Latest events">
      {activity.length === 0 ? (
        <Empty text="No activity recorded yet." />
      ) : (
        <ul className="divide-y divide-border/60">
          {activity.slice(0, 25).map((e, i) => (
            <li key={`${e.ts}-${i}`} className="flex flex-wrap items-baseline justify-between gap-2 py-2 text-xs">
              <span className="font-medium">
                {e.event}
                {e.command_type ? ` · ${commandLabel(e.command_type)}` : ""}
                {e.agent_id ? ` · ${e.agent_id}` : ""}
              </span>
              <span className="text-muted-foreground">
                {e.operator ? `${e.operator} · ` : ""}
                {new Date(e.ts).toLocaleTimeString()}
              </span>
            </li>
          ))}
        </ul>
      )}
    </Section>
  );
}

// "vcc" is the only real schema in this system (same simplification as NodeDiskCleanup's
// manual search box, and for the same reason: a free-text schema field only invites mistakes).
const DUMP_SCHEMA = "vcc";

function NodeDump({ agentId, operator }: { agentId: string; operator: DbaOperator }) {
  const [mode, setMode] = useState<DumpMode>("FULL");
  const [table, setTable] = useState("");
  const [ignoreTables, setIgnoreTables] = useState("");
  // PROCEDURES mode only: blank = every routine in the schema, filled in = just that one
  // (mysqldump itself has no "one named routine" flag - the backend/agent special-cases this).
  const [procedureName, setProcedureName] = useState("");
  const [busy, setBusy] = useState(false);
  const [error, setError] = useState<string | null>(null);
  const [jobId, setJobId] = useState<string | null>(null);
  const [jobState, setJobState] = useState<string | null>(null);
  const [jobDetail, setJobDetail] = useState<string>("");

  // Poll the async dump job every 3s until it finishes - dumps run in the background on the
  // agent host (mysqldump can take a long time on a full shard), so there is nothing to await
  // synchronously; this is the same job_id/JOB_STATUS pattern every other long-running command
  // here uses (DELETE_OLD_ROWS, SWAP_RETENTION_*, REBUILD_REPLICA), just polled from the browser
  // instead of only from the audit log.
  useEffect(() => {
    if (!jobId || jobState === "SUCCESS" || jobState === "FAILED") return;
    let active = true;
    const id = setInterval(async () => {
      try {
        const res = await fetchJobStatus(agentId, jobId);
        if (!active) return;
        setJobState(res.state);
        setJobDetail(res.detail);
      } catch (e) {
        if (active) setJobDetail(e instanceof Error ? e.message : String(e));
      }
    }, 3000);
    return () => { active = false; clearInterval(id); };
  }, [jobId, jobState, agentId]);

  const doDump = async () => {
    setBusy(true);
    setError(null);
    setJobId(null);
    setJobState(null);
    setJobDetail("");
    try {
      const res = await requestDump(agentId, {
        schema: DUMP_SCHEMA, mode,
        table: mode === "TABLE" ? table : undefined,
        ignoreTables: mode === "FULL" || mode === "SCHEMA_ONLY" ? ignoreTables : undefined,
        procedureName: mode === "PROCEDURES" ? procedureName : undefined,
        operator: operator.name || "console",
      });
      if (!res.jobId) {
        setError(res.raw || "agent did not return a job id");
      } else {
        setJobId(res.jobId);
        setJobState("RUNNING");
      }
    } catch (e) {
      setError(e instanceof Error ? e.message : String(e));
    } finally {
      setBusy(false);
    }
  };

  return (
    <div className="rounded-xl border border-border/60 p-4">
      <div className="mb-3 flex items-center gap-2 text-sm font-medium">
        <Download className="h-4 w-4 text-muted-foreground" /> {agentId}
      </div>
      <div className="flex flex-wrap items-center gap-2 text-xs">
        <select
          value={mode}
          onChange={(e) => { setMode(e.target.value as DumpMode); setJobId(null); setJobState(null); }}
          className="rounded-md border border-border bg-background px-2 py-1"
        >
          <option value="FULL">Full database (schema + data)</option>
          <option value="SCHEMA_ONLY">Schema only (no data)</option>
          <option value="TABLE">Single table</option>
          <option value="PROCEDURES">Procedures only</option>
        </select>
        {mode === "TABLE" && (
          <input
            type="text"
            placeholder="table name"
            value={table}
            onChange={(e) => setTable(e.target.value)}
            className="w-40 rounded-md border border-border bg-background px-2 py-1"
          />
        )}
        {(mode === "FULL" || mode === "SCHEMA_ONLY") && (
          <input
            type="text"
            placeholder="tables to ignore (comma-separated, optional)"
            value={ignoreTables}
            onChange={(e) => setIgnoreTables(e.target.value)}
            className="w-64 rounded-md border border-border bg-background px-2 py-1"
          />
        )}
        {mode === "PROCEDURES" && (
          <input
            type="text"
            placeholder="one procedure/function name (blank = all)"
            value={procedureName}
            onChange={(e) => setProcedureName(e.target.value)}
            className="w-64 rounded-md border border-border bg-background px-2 py-1"
          />
        )}
        <button
          type="button"
          onClick={doDump}
          disabled={busy || (mode === "TABLE" && !table.trim()) || jobState === "RUNNING"}
          className="inline-flex items-center gap-1 rounded-md bg-primary px-2.5 py-1 font-medium text-primary-foreground hover:opacity-90 disabled:opacity-50"
        >
          {busy || jobState === "RUNNING" ? <Loader2 className="h-3 w-3 animate-spin" /> : <Download className="h-3 w-3" />}
          {jobState === "RUNNING" ? "Dumping…" : "Take dump"}
        </button>
      </div>
      {error && <div className="mt-2 text-xs text-destructive">{error}</div>}
      {jobState && (
        <div className={`mt-2 text-xs ${jobState === "FAILED" ? "text-destructive" : jobState === "SUCCESS" ? "text-success" : "text-muted-foreground"}`}>
          {jobState}: {jobDetail}
        </div>
      )}
    </div>
  );
}

function NodeProcedureInstall({ agentId, operator, onRequested }: {
  agentId: string; operator: DbaOperator; onRequested: () => void;
}) {
  const [procedureName, setProcedureName] = useState("");
  const [sql, setSql] = useState("");
  const [busy, setBusy] = useState(false);
  const [error, setError] = useState<string | null>(null);
  const [requested, setRequested] = useState(false);

  const doInstall = async () => {
    setBusy(true);
    setError(null);
    try {
      await requestInstallProcedure(agentId, {
        schema: DUMP_SCHEMA, procedureName: procedureName.trim(), sql,
        operator: operator.name || "console",
      });
      setRequested(true);
      onRequested();
    } catch (e) {
      setError(e instanceof Error ? e.message : String(e));
    } finally {
      setBusy(false);
    }
  };

  if (requested) {
    return (
      <div className="rounded-xl border border-border/60 p-4 text-xs text-muted-foreground">
        <FileCode className="mr-1.5 inline h-3.5 w-3.5" />
        Submitted for approval — see the Pending panel below to approve or reject it.
      </div>
    );
  }

  return (
    <div className="rounded-xl border border-border/60 p-4">
      <div className="mb-3 flex items-center gap-2 text-sm font-medium">
        <FileCode className="h-4 w-4 text-muted-foreground" /> {agentId} — install procedure/function
      </div>
      <div className="flex flex-col gap-2 text-xs">
        <input
          type="text"
          placeholder="procedure/function name (must match the name in the SQL below)"
          value={procedureName}
          onChange={(e) => setProcedureName(e.target.value)}
          className="rounded-md border border-border bg-background px-2 py-1"
        />
        <textarea
          placeholder={"CREATE PROCEDURE my_proc(IN p1 INT)\nBEGIN\n  ...\nEND"}
          value={sql}
          onChange={(e) => setSql(e.target.value)}
          rows={6}
          className="rounded-md border border-border bg-background px-2 py-1 font-mono text-[11px]"
        />
        <div className="flex items-center gap-2">
          <button
            type="button"
            onClick={doInstall}
            disabled={busy || !procedureName.trim() || !sql.trim()}
            className="inline-flex items-center gap-1 rounded-md bg-primary px-2.5 py-1 font-medium text-primary-foreground hover:opacity-90 disabled:opacity-50"
          >
            {busy ? <Loader2 className="h-3 w-3 animate-spin" /> : <FileCode className="h-3 w-3" />}
            Submit for approval
          </button>
          <span className="text-muted-foreground">
            This always requires approval — a full CREATE PROCEDURE/FUNCTION statement, never auto-executed.
          </span>
        </div>
        {error && <span className="text-destructive">{error}</span>}
      </div>
    </div>
  );
}

export function DumpAndProceduresPanel({ nodes, operator, onChanged }: {
  nodes: DbaNode[]; operator: DbaOperator; onChanged: () => void;
}) {
  return (
    <Section title="Database Dump & Procedures" hint="mysqldump-based backups and operator-approved routine installs">
      {nodes.length === 0 ? (
        <Empty text="No node has reported yet." />
      ) : (
        <div className="grid gap-4 md:grid-cols-2">
          {nodes.map((n) => (
            <div key={n.agent_id} className="flex flex-col gap-3">
              <NodeDump agentId={n.agent_id} operator={operator} />
              <NodeProcedureInstall agentId={n.agent_id} operator={operator} onRequested={onChanged} />
            </div>
          ))}
        </div>
      )}
    </Section>
  );
}
