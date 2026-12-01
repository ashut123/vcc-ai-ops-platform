// Extracted from src/routes/index.tsx (Phase 2 refactor). Behaviour unchanged.
import { useEffect, useState } from "react";
import { FileWarning, FileCheck } from "lucide-react";
import { fetchLogErrors, type LogError } from "@/lib/vcc-api";
import { StatusPill } from "./StatusPill";

export function LogErrorsPanel() {
  const [events, setEvents] = useState<LogError[]>([]);
  const [logDir, setLogDir] = useState("");
  const [reachable, setReachable] = useState(true);

  useEffect(() => {
    let active = true;
    async function poll() {
      try {
        const data = await fetchLogErrors();
        if (!active) return;
        setEvents(data.events ?? []);
        setLogDir(data.logDir ?? "");
        setReachable(true);
      } catch {
        if (active) setReachable(false);
      }
    }
    poll();
    const id = setInterval(poll, 8000);
    return () => {
      active = false;
      clearInterval(id);
    };
  }, []);

  const healthy = reachable && events.length === 0;

  return (
    <section className="panel fade-up mt-6 rounded-2xl">
      <div className="flex items-center justify-between border-b border-border/60 px-6 py-4">
        <div className="flex items-center gap-3">
          <span
            className={`flex h-9 w-9 items-center justify-center rounded-xl ring-1 ring-inset ${
              healthy
                ? "bg-success/10 text-success ring-success/15"
                : "bg-destructive/10 text-destructive ring-destructive/20"
            }`}
          >
            {healthy ? <FileCheck className="h-4 w-4" /> : <FileWarning className="h-4 w-4" />}
          </span>
          <div>
            <div className="text-xs font-semibold uppercase tracking-wider text-muted-foreground">
              Log Errors
            </div>
            <div className="mt-0.5 text-mono text-[11px] text-muted-foreground/70">
              {logDir || "watching log directory"} · 5s refresh
            </div>
          </div>
        </div>
        <StatusPill
          dot={healthy ? "success" : "danger"}
          label={
            !reachable
              ? "Monitor offline"
              : healthy
                ? "No errors"
                : `${events.length} error${events.length === 1 ? "" : "s"}`
          }
        />
      </div>

      <div className="max-h-[320px] overflow-y-auto px-6 py-5">
        {!reachable ? (
          <p className="text-sm text-muted-foreground">
            Can't reach the monitor backend on port 8083.
          </p>
        ) : events.length === 0 ? (
          <div className="flex items-center gap-2 text-sm text-muted-foreground">
            <FileCheck className="h-4 w-4 text-success" />
            No errors detected in the logs.
          </div>
        ) : (
          <div className="flex flex-col gap-2">
            {events.map((e, i) => (
              <div
                key={i}
                className="flex flex-col gap-1 rounded-lg border border-destructive/20 bg-destructive/5 px-3 py-2 sm:flex-row sm:items-baseline sm:gap-3"
              >
                <span className="text-mono text-[10px] whitespace-nowrap text-muted-foreground">
                  {e.time}
                </span>
                <span className="text-mono text-[10px] whitespace-nowrap font-semibold text-destructive">
                  {e.file}
                </span>
                <span className="text-mono text-[11px] break-all text-foreground/80">{e.line}</span>
              </div>
            ))}
          </div>
        )}
      </div>
    </section>
  );
}
