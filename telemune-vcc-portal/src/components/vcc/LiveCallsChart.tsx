// Extracted from src/routes/index.tsx (Phase 2 refactor).
// 2026-09-17: `refreshMs` and `enabled` now come from the backend's vcc.live-calls.* properties
// (via /api/live-calls) instead of a hardcoded frontend constant — an operator can retune the
// cadence or turn this tile off with a properties edit + restart, no frontend rebuild needed.
import { PhoneCall } from "lucide-react";
import { MiniStat } from "./MiniStat";
import { StatusPill } from "./StatusPill";

export function LiveCallsChart({
  history,
  callCount,
  online,
  enabled,
  refreshMs,
}: {
  history: number[];
  callCount: number | null;
  online: boolean | null;
  enabled: boolean;
  refreshMs: number;
}) {
  if (!enabled) {
    return (
      <div className="panel fade-up relative overflow-hidden rounded-2xl p-6 lg:col-span-2">
        <div className="flex items-center gap-3">
          <span className="flex h-9 w-9 items-center justify-center rounded-xl bg-primary/10 text-primary ring-1 ring-inset ring-primary/15">
            <PhoneCall className="h-4 w-4" />
          </span>
          <div>
            <div className="text-xs font-semibold uppercase tracking-wider text-muted-foreground">
              Live Calls
            </div>
            <div className="mt-0.5 text-mono text-[11px] text-muted-foreground/70">
              vcc_fwd_call_logs
            </div>
          </div>
        </div>
        <p className="mt-8 text-sm text-muted-foreground">
          Disabled via <code className="text-mono">vcc.live-calls.enabled=false</code> on the backend.
        </p>
      </div>
    );
  }
  // Derived here rather than passed in: all four values are pure functions of `history`,
  // so recomputing keeps the prop surface small and the numbers identical.
  const maxCalls = Math.max(1, ...history);
  const bars = history.map((v) => v / maxCalls);
  const peak = history.length ? Math.max(...history) : 0;
  const avg = history.length
    ? (history.reduce((a, b) => a + b, 0) / history.length).toFixed(1)
    : "0";
  const total = history.reduce((a, b) => a + b, 0);

  return (
          <div className="panel fade-up relative overflow-hidden rounded-2xl p-6 lg:col-span-2">
            <div className="flex items-start justify-between">
              <div className="flex items-center gap-3">
                <span className="flex h-9 w-9 items-center justify-center rounded-xl bg-primary/10 text-primary ring-1 ring-inset ring-primary/15">
                  <PhoneCall className="h-4 w-4" />
                </span>
                <div>
                  <div className="text-xs font-semibold uppercase tracking-wider text-muted-foreground">
                    Live Calls
                  </div>
                  <div className="mt-0.5 text-mono text-[11px] text-muted-foreground/70">
                    vcc_fwd_call_logs · {(refreshMs / 1000).toFixed(refreshMs % 1000 ? 1 : 0)}s refresh
                  </div>
                </div>
              </div>
              <StatusPill
                dot={online === false ? "danger" : "success"}
                label={online === false ? "Offline" : "Streaming"}
              />
            </div>

            <div className="mt-6 flex items-baseline gap-2">
              <span className="text-6xl font-semibold tracking-tight text-foreground">
                {callCount === null ? "—" : callCount}
              </span>
              <div className="mb-2 flex flex-col text-xs">
                <span className="font-medium text-foreground">calls / min</span>
                <span className="text-muted-foreground">last 60 seconds</span>
              </div>
            </div>

            <div className="mt-6">
              <div className="flex h-24 items-end gap-[3px]">
                {bars.map((b, i) => {
                  const isRecent = i > bars.length - 6;
                  return (
                    <div
                      key={i}
                      className={`flex-1 rounded-sm transition-all duration-500 ${
                        isRecent ? "bg-primary" : "bg-primary/25"
                      }`}
                      style={{ height: `${b * 100}%`, minHeight: "3px" }}
                    />
                  );
                })}
              </div>
              <div className="mt-3 flex justify-between border-t border-border/60 pt-3 text-mono text-[10px] uppercase tracking-wider text-muted-foreground">
                <span>−60s</span>
                <span>−30s</span>
                <span>now</span>
              </div>
            </div>

            <div className="mt-5 grid grid-cols-3 gap-3 border-t border-border/60 pt-5">
              <MiniStat label="Peak" value={String(peak)} />
              <MiniStat label="Avg" value={avg} />
              <MiniStat label={`Total ${Math.round((history.length * refreshMs) / 1000)}s`} value={String(total)} />
            </div>
          </div>
  );
}
