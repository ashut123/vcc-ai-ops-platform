// Extracted from src/routes/index.tsx (Phase 2 refactor). Behaviour unchanged.
import { useEffect, useState } from "react";
import { Timer } from "lucide-react";
import { fetchAgentLatency, type AgentLatencyResponse } from "@/lib/vcc-api";
import { StatusPill } from "./StatusPill";
import { MiniStat } from "./MiniStat";

// Latency thresholds — originally sized for Sarvam-105b (a REASONING model, 10-17s normal
// floor, up to ~35s on a long reasoning trace). 2026-08-26: chat model went Sarvam -> Ollama
// (too slow — CPU-only inference, ~30-60s just processing the tool-schema prompt, measured
// live) -> OpenAI gpt-4o. These thresholds are UNCHANGED and NOT yet re-measured against
// gpt-4o's actual latency profile, which should be much faster than either prior provider —
// treat amber/red as stale/conservative until real traffic under OpenAI is observed.
const P95_AMBER = 30000; // ms
const P95_RED = 45000; // ms

export function AgentLatencyPanel() {
  const [data, setData] = useState<AgentLatencyResponse | null>(null);
  const [reachable, setReachable] = useState(true);

  useEffect(() => {
    let active = true;
    async function poll() {
      try {
        const d = await fetchAgentLatency();
        if (!active) return;
        setData(d);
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

  const s = data?.summary;
  const recent = data?.recent ?? [];
  const hasData = !!s && (s.samples ?? 0) > 0;

  return (
    <section className="panel fade-up mt-6 rounded-2xl">
      <div className="flex items-center justify-between border-b border-border/60 px-6 py-4">
        <div className="flex items-center gap-3">
          <span className="flex h-9 w-9 items-center justify-center rounded-xl bg-primary/10 text-primary ring-1 ring-inset ring-primary/15">
            <Timer className="h-4 w-4" />
          </span>
          <div>
            <div className="text-xs font-semibold uppercase tracking-wider text-muted-foreground">
              Agent Latency
            </div>
            <div className="mt-0.5 text-sm font-medium">
              LLM&nbsp;pick · MCP→DB · LLM&nbsp;phrase
            </div>
          </div>
        </div>
        {hasData && s?.totalMs && (
          <StatusPill
            dot={
              s.totalMs.p95 >= P95_RED
                ? "danger"
                : s.totalMs.p95 >= P95_AMBER
                  ? "warning"
                  : "success"
            }
            label={`p95 ${s.totalMs.p95} ms`}
          />
        )}
      </div>

      <div className="px-6 py-5">
        {!reachable ? (
          <p className="text-sm text-muted-foreground">
            Can&apos;t reach the monitor backend on port 8083.
          </p>
        ) : !hasData ? (
          <p className="text-sm text-muted-foreground">
            No questions asked yet — ask the Operations Assistant above and the breakdown will
            appear here.
          </p>
        ) : (
          <>
            <div className="mb-5 grid grid-cols-2 gap-4 sm:grid-cols-4">
              <MiniStat label="Total p50" value={`${s!.totalMs!.p50} ms`} />
              <MiniStat label="LLM pick p50" value={s!.pickMs ? `${s!.pickMs.p50} ms` : "—"} />
              <MiniStat label="MCP→DB p50" value={s!.mcpDbMs ? `${s!.mcpDbMs.p50} ms` : "—"} />
              <MiniStat
                label="LLM phrase p50"
                value={s!.phraseMs ? `${s!.phraseMs.p50} ms` : "—"}
              />
            </div>

            {/* Honest caveats — never silently present an unreliable number as fact. */}
            {!s!.toolTimingReliable && (
              <p className="mb-3 text-xs text-warning">
                Leg attribution may be understated: {s!.orphanedToolHits} tool call(s) ran off
                the request thread.
              </p>
            )}
            {(s!.safetyNetCount ?? 0) > 0 && (
              <p className="mb-3 text-xs text-muted-foreground">
                {s!.safetyNetCount} of {s!.samples} request(s) hit the safety net — for those,
                post-model time is Java/SQL, not the LLM.
              </p>
            )}

            <div className="space-y-3">
              {recent.map((r, i) => {
                const legs = r.toolInvoked
                  ? [
                      { k: "pick", v: r.pickMs ?? 0, cls: "bg-primary/70" },
                      { k: "mcp", v: r.mcpDbMs ?? 0, cls: "bg-success/70" },
                      { k: "gap", v: r.gapMs ?? 0, cls: "bg-border" },
                      { k: "phrase", v: r.phraseMs ?? 0, cls: "bg-info/70" },
                    ]
                  : [];
                const denom = r.totalMs || 1;
                return (
                  <div key={`${r.at}-${i}`} className="text-xs">
                    <div className="mb-1 flex items-center justify-between gap-3">
                      <span className="truncate text-foreground/80">{r.question || "—"}</span>
                      <span className="shrink-0 text-mono text-muted-foreground">
                        {r.totalMs} ms
                        {r.safetyNet && <span className="ml-2 text-warning">safety-net</span>}
                        {!r.ok && <span className="ml-2 text-destructive">failed</span>}
                      </span>
                    </div>
                    {r.toolInvoked ? (
                      <>
                        <div className="flex h-2 overflow-hidden rounded-full bg-surface">
                          {legs.map((l) => (
                            <span
                              key={l.k}
                              className={l.cls}
                              style={{ width: `${(l.v / denom) * 100}%` }}
                              title={`${l.k}: ${l.v} ms`}
                            />
                          ))}
                        </div>
                        <div className="mt-1 text-[11px] text-muted-foreground">
                          pick {r.pickMs}ms · db {r.mcpDbMs}ms
                          {(r.gapMs ?? 0) > 0 && ` · gap ${r.gapMs}ms`} · phrase {r.phraseMs}ms
                          {r.tools.length > 0 && ` · ${r.tools.join(", ")}`}
                        </div>
                      </>
                    ) : (
                      <div className="text-[11px] text-muted-foreground">
                        No tool invoked — no boundary to measure, so only the total is known.
                      </div>
                    )}
                  </div>
                );
              })}
            </div>
          </>
        )}
      </div>
    </section>
  );
}
