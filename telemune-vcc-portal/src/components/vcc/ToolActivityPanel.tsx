// Phase 2 Batch 2 — tool invocation log + safety-net trigger counter, per CLAUDE.md's Phase 2
// checklist. One panel covers both items: they are both about what happens when the agent
// calls a @Tool, so a single "Tool Activity" section reads better than two near-duplicate ones.
import { useEffect, useState } from "react";
import { Wrench, ShieldAlert } from "lucide-react";
import {
  fetchToolActivity,
  fetchAgentLatency,
  type ToolActivityResponse,
  type ToolOutcome,
} from "@/lib/vcc-api";
import { StatusPill } from "./StatusPill";
import { MiniStat } from "./MiniStat";

// Outcome -> pill colour. REJECTED gets its own warning colour rather than being folded into
// ERROR: it is the only visible signal that the read-only guard blocked an LLM-composed query.
const OUTCOME_DOT: Record<ToolOutcome, "success" | "warning" | "danger" | "info"> = {
  OK: "success",
  EMPTY: "info",
  BAD_INPUT: "warning",
  REJECTED: "warning",
  ERROR: "danger",
  EXCEPTION: "danger",
};

function relativeTime(iso: string): string {
  const ms = Date.now() - new Date(iso).getTime();
  if (ms < 0 || Number.isNaN(ms)) return "just now";
  const s = Math.floor(ms / 1000);
  if (s < 5) return "just now";
  if (s < 60) return `${s}s ago`;
  const m = Math.floor(s / 60);
  if (m < 60) return `${m}m ago`;
  const h = Math.floor(m / 60);
  return `${h}h ago`;
}

export function ToolActivityPanel() {
  const [data, setData] = useState<ToolActivityResponse | null>(null);
  const [reachable, setReachable] = useState(true);

  // Safety-net rate needs a denominator (total requests), which lives in the latency
  // tracker, not the tool-invocation table — so this panel polls both endpoints.
  const [requestsTotal, setRequestsTotal] = useState<number | null>(null);
  const [safetyNetTotal, setSafetyNetTotal] = useState<number | null>(null);

  useEffect(() => {
    let active = true;
    async function poll() {
      try {
        const [tools, latency] = await Promise.all([fetchToolActivity(), fetchAgentLatency()]);
        if (!active) return;
        setData(tools);
        setRequestsTotal(latency.summary.toolInvokedCount != null
          ? (latency.summary.toolInvokedCount ?? 0) + (latency.summary.noToolCount ?? 0)
          : null);
        setSafetyNetTotal(latency.summary.safetyNetCount ?? null);
        setReachable(true);
      } catch {
        if (active) setReachable(false);
      }
    }
    poll();
    const id = setInterval(poll, 10000);
    return () => {
      active = false;
      clearInterval(id);
    };
  }, []);

  const outcomes = data?.outcomeCounts ?? {};
  const outcomeTotal = Object.values(outcomes).reduce((a, b) => a + (b ?? 0), 0);
  const rejectedCount = outcomes.REJECTED ?? 0;
  const errorCount = (outcomes.ERROR ?? 0) + (outcomes.EXCEPTION ?? 0);

  // Cumulative-since-process-start ratio shown in the window's log too — see
  // AgentLatencyTracker: a restart resets both counters to zero, which is why this is
  // labelled "since start", not implied to be a rolling rate.
  const safetyNetRate =
    requestsTotal && requestsTotal > 0 && safetyNetTotal != null
      ? ((safetyNetTotal / requestsTotal) * 100).toFixed(0)
      : null;

  return (
    <section className="panel fade-up mt-6 rounded-2xl">
      <div className="flex items-center justify-between border-b border-border/60 px-6 py-4">
        <div className="flex items-center gap-3">
          <span className="flex h-9 w-9 items-center justify-center rounded-xl bg-primary/10 text-primary ring-1 ring-inset ring-primary/15">
            <Wrench className="h-4 w-4" />
          </span>
          <div>
            <div className="text-xs font-semibold uppercase tracking-wider text-muted-foreground">
              Tool Activity
            </div>
            <div className="mt-0.5 text-sm font-medium">
              @Tool invocations · safety-net trigger rate
            </div>
          </div>
        </div>
        {rejectedCount > 0 && (
          <StatusPill dot="warning" label={`${rejectedCount} rejected (1h)`} />
        )}
      </div>

      <div className="px-6 py-5">
        {!reachable ? (
          <p className="text-sm text-muted-foreground">
            Can&apos;t reach the monitor backend on port 8083.
          </p>
        ) : !data ? (
          <p className="text-sm text-muted-foreground">Loading…</p>
        ) : (
          <>
            <div className="mb-5 grid grid-cols-2 gap-4 sm:grid-cols-4">
              <MiniStat
                label="Safety-net fires"
                value={safetyNetTotal != null ? String(safetyNetTotal) : "—"}
              />
              <MiniStat
                label="Safety-net rate"
                value={safetyNetRate != null ? `${safetyNetRate}%` : "—"}
              />
              <MiniStat label="Tool calls (1h)" value={String(outcomeTotal)} />
              <MiniStat
                label="Rejected / errors (1h)"
                value={`${rejectedCount} / ${errorCount}`}
              />
            </div>

            {!data.tableAvailable ? (
              <p className="text-sm text-muted-foreground">
                {data.note ?? "Tool invocation logging is not active yet."}
              </p>
            ) : data.recent.length === 0 ? (
              <p className="text-sm text-muted-foreground">
                No tool calls recorded yet — ask the Operations Assistant a question above.
              </p>
            ) : (
              <div className="overflow-x-auto">
                <table className="w-full text-left text-xs">
                  <thead>
                    <tr className="text-muted-foreground">
                      <th className="pb-2 pr-4 font-medium">Tool</th>
                      <th className="pb-2 pr-4 font-medium">Outcome</th>
                      <th className="pb-2 pr-4 font-medium">Duration</th>
                      <th className="pb-2 pr-4 font-medium">When</th>
                      <th className="pb-2 font-medium">Detail</th>
                    </tr>
                  </thead>
                  <tbody>
                    {data.recent.map((r, i) => (
                      <tr key={`${r.ts}-${i}`} className="border-t border-border/40">
                        <td className="py-1.5 pr-4 text-mono">{r.tool}</td>
                        <td className="py-1.5 pr-4">
                          <StatusPill dot={OUTCOME_DOT[r.outcome] ?? "info"} label={r.outcome} />
                        </td>
                        <td className="py-1.5 pr-4 text-mono text-muted-foreground">{r.ms} ms</td>
                        <td className="py-1.5 pr-4 text-muted-foreground">
                          {relativeTime(r.ts)}
                        </td>
                        <td className="max-w-xs truncate py-1.5 text-muted-foreground" title={r.detail ?? ""}>
                          {r.detail ?? "—"}
                        </td>
                      </tr>
                    ))}
                  </tbody>
                </table>
              </div>
            )}

            {(errorCount > 0 || rejectedCount > 0) && (
              <p className="mt-3 flex items-center gap-1.5 text-xs text-muted-foreground">
                <ShieldAlert className="h-3.5 w-3.5" />
                {rejectedCount} query/queries blocked by the read-only guard, {errorCount}{" "}
                genuine error(s) in the last hour.
              </p>
            )}
          </>
        )}
      </div>
    </section>
  );
}
