// Extracted from src/routes/index.tsx (Phase 2 refactor).
// 2026-08-31: added the Live Channels (Switch) tile — Teleswitch's own ESL event stream,
// deliberately kept separate from Calls per minute/Total calls (which read vcc_fwd_call_logs,
// DB history). Showing both is itself a health signal: if this tile shows channels moving
// but Total calls doesn't, the recording pipeline's DB write is broken, not this tile.
import { PhoneCall, Radio, Signal } from "lucide-react";
import type { FreeswitchLive } from "@/lib/vcc-api";
import { Metric } from "./Metric";

export function MetricsRow({
  callCount,
  todayCalls,
  totalCalls,
  online,
  peak,
  freeswitch,
}: {
  callCount: number | null;
  todayCalls: number | null;
  totalCalls: number | null;
  online: boolean | null;
  peak: number;
  freeswitch: FreeswitchLive | null;
}) {
  const fsValue = !freeswitch
    ? "—"
    : !freeswitch.configured
      ? "Not configured"
      : !freeswitch.connected
        ? "Unreachable"
        : String(freeswitch.liveChannelCount ?? 0);
  const fsHint = !freeswitch
    ? "checking…"
    : !freeswitch.configured
      ? "no Teleswitch entry for this site"
      : !freeswitch.connected
        ? (freeswitch.error ?? "ESL connection down")
        : "channels on the switch right now";

  return (
        <section className="fade-up grid grid-cols-1 gap-px overflow-hidden rounded-2xl border border-border bg-border/60 shadow-[var(--shadow-md)] sm:grid-cols-2 lg:grid-cols-4">
          <Metric
            icon={<PhoneCall className="h-4 w-4" />}
            label="Calls per minute"
            value={callCount === null ? "—" : String(callCount)}
            hint="last 60 seconds"
            delta={`peak ${peak}`}
            positive
          />
          <Metric
            icon={<PhoneCall className="h-4 w-4" />}
            label="Total calls"
            value={totalCalls === null ? "—" : totalCalls.toLocaleString()}
            hint="all rows in vcc_fwd_call_logs"
            delta={todayCalls === null ? undefined : `${todayCalls.toLocaleString()} today`}
            positive
          />
          <Metric
            icon={<Radio className="h-4 w-4" />}
            label="Live channels (switch)"
            value={fsValue}
            valueClass={freeswitch?.connected === false ? "text-muted-foreground" : undefined}
            hint={fsHint}
            live={freeswitch?.connected === true}
          />
          <Metric
            icon={<Signal className="h-4 w-4" />}
            label="System status"
            value={online === false ? "Offline" : "Operational"}
            valueClass={online === false ? "text-destructive" : "text-primary"}
            hint={online === false ? "backend unreachable" : "all systems nominal"}
            live={online !== false}
          />
        </section>
  );
}
