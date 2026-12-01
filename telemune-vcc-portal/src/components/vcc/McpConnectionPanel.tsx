// Phase 2 Batch 3 — MCP/SSE connection health across both hops of
// client -> aggregator -> tool-server. See vcc-api.ts McpHop for what "reconnectsObserved"
// does and does not mean: it is a count THIS process observed itself (failed->healthy
// transitions since it started), not a value the MCP library reports. There is no library
// API for a true lifetime reconnect count — checked before building this.
import { useEffect, useState } from "react";
import { Cable } from "lucide-react";
import { fetchMcpConnections, type McpHop, type McpHopStatus } from "@/lib/vcc-api";
import { StatusPill } from "./StatusPill";

const DOT: Record<McpHopStatus, "success" | "danger" | "warning"> = {
  CONNECTED: "success",
  DISCONNECTED: "danger",
  UNKNOWN: "warning",
};

function HopRow({ hop }: { hop: McpHop }) {
  return (
    <div className="flex flex-wrap items-center justify-between gap-2 border-t border-border/40 py-3 first:border-t-0 first:pt-0">
      <div>
        <div className="text-sm font-medium text-foreground/90">{hop.hop}</div>
        <div className="text-xs text-muted-foreground">{hop.target}</div>
      </div>
      <div className="flex items-center gap-3">
        {hop.status === "CONNECTED" && (
          <span className="text-xs text-mono text-muted-foreground">{hop.pingMs} ms</span>
        )}
        <span className="text-xs text-muted-foreground" title={hop.observedSince ?? undefined}>
          {hop.reconnectsObserved != null
            ? `${hop.reconnectsObserved} reconnect(s) observed`
            : "not observed"}
        </span>
        <StatusPill dot={DOT[hop.status] ?? "warning"} label={hop.status} />
      </div>
      {hop.lastError && (
        <p className="w-full text-[11px] text-destructive">{hop.lastError}</p>
      )}
    </div>
  );
}

export function McpConnectionPanel() {
  const [hops, setHops] = useState<McpHop[] | null>(null);
  const [reachable, setReachable] = useState(true);

  useEffect(() => {
    let active = true;
    async function poll() {
      try {
        const data = await fetchMcpConnections();
        if (!active) return;
        setHops(data.hops ?? []);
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
  }, []);

  const anyDown = hops?.some((h) => h.status === "DISCONNECTED") ?? false;
  const anyUnknown = hops?.some((h) => h.status === "UNKNOWN") ?? false;

  return (
    <section className="panel fade-up mt-6 rounded-2xl">
      <div className="flex items-center justify-between border-b border-border/60 px-6 py-4">
        <div className="flex items-center gap-3">
          <span className="flex h-9 w-9 items-center justify-center rounded-xl bg-primary/10 text-primary ring-1 ring-inset ring-primary/15">
            <Cable className="h-4 w-4" />
          </span>
          <div>
            <div className="text-xs font-semibold uppercase tracking-wider text-muted-foreground">
              MCP / SSE Connections
            </div>
            <div className="mt-0.5 text-sm font-medium">client ↔ aggregator ↔ tool-server</div>
          </div>
        </div>
        {hops && (
          <StatusPill
            dot={anyDown ? "danger" : anyUnknown ? "warning" : "success"}
            label={anyDown ? "connection down" : anyUnknown ? "partially unknown" : "all connected"}
          />
        )}
      </div>

      <div className="px-6 py-5">
        {!reachable ? (
          <p className="text-sm text-muted-foreground">
            Can&apos;t reach the monitor backend on port 8083.
          </p>
        ) : !hops ? (
          <p className="text-sm text-muted-foreground">Loading…</p>
        ) : hops.length === 0 ? (
          <p className="text-sm text-muted-foreground">No MCP connections reported.</p>
        ) : (
          hops.map((h, i) => <HopRow key={`${h.hop}-${h.target}-${i}`} hop={h} />)
        )}
      </div>
    </section>
  );
}
