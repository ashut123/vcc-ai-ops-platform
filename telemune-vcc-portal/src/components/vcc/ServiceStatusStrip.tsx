// Extracted from src/routes/index.tsx (Phase 2 refactor). Behaviour unchanged.
import { useEffect, useState } from "react";
import { Server } from "lucide-react";
import {
  fetchServiceHealth,
  type ServiceStatus,
  type ServiceHealthResponse,
} from "@/lib/vcc-api";
import { StatusPill } from "./StatusPill";

// 2026-09-29: site is now a required prop, not fetched implicitly — the "mysql" entry in the
// response is site-specific (see ServiceHealthService), so this component must know which
// site is currently selected and re-poll when it changes, same as the other site-aware tiles.
export function ServiceStatusStrip({ site }: { site: string }) {
  const [data, setData] = useState<ServiceHealthResponse | null>(null);
  const [reachable, setReachable] = useState(true);

  useEffect(() => {
    let active = true;
    async function poll() {
      try {
        const d = await fetchServiceHealth(site);
        if (!active) return;
        setData(d);
        setReachable(true);
      } catch {
        if (active) setReachable(false);
      }
    }
    poll();
    const id = setInterval(poll, 15000);
    return () => {
      active = false;
      clearInterval(id);
    };
  }, [site]);

  const dotFor = (s: ServiceStatus) =>
    s === "UP" ? "success" : s === "DOWN" ? "danger" : "info";

  const checking = !!data && data.checkedAt === null;

  return (
    <section className="fade-up mb-6 rounded-2xl border border-border bg-card px-5 py-4 shadow-[var(--shadow-md)]">
      <div className="flex flex-wrap items-center gap-x-4 gap-y-3">
        <div className="flex items-center gap-2">
          <Server className="h-4 w-4 text-primary" />
          <span className="text-xs font-semibold uppercase tracking-wider text-muted-foreground">
            Services
          </span>
        </div>

        {!reachable ? (
          <span className="text-sm text-muted-foreground">
            Can&apos;t reach the backend on port 8083.
          </span>
        ) : !data ? (
          <span className="text-sm text-muted-foreground">Loading…</span>
        ) : checking ? (
          <span className="text-sm text-muted-foreground">Checking services…</span>
        ) : (
          <>
            <div className="flex flex-wrap items-center gap-2">
              {data.services.map((s) => (
                <span key={s.name} title={`${s.target} — ${s.detail}`}>
                  <StatusPill
                    dot={dotFor(s.status)}
                    label={
                      s.status === "NOT_CONFIGURED"
                        ? `${s.name} · not set`
                        : `${s.name} · ${s.status}${s.latencyMs > 0 ? ` ${s.latencyMs}ms` : ""}`
                    }
                  />
                </span>
              ))}
            </div>
            <span className="ml-auto text-[11px] text-muted-foreground">
              {data.downCount > 0
                ? `${data.downCount} down`
                : `${data.upCount} up`}
              {data.notConfiguredCount > 0 && ` · ${data.notConfiguredCount} not configured`}
            </span>
          </>
        )}
      </div>
    </section>
  );
}

/**
 * Phase 2 — agent latency breakdown. Shows where each question's time actually went:
 * LLM-pick (model choosing a tool) / MCP-DB (running the query) / LLM-phrase (wording
 * the answer). gapMs is model time between two tool rounds; it is shown in the bar so the
 * segments add up to the total instead of silently misattributing it.
 */
