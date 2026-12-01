import { createFileRoute, Link } from "@tanstack/react-router";
import { useEffect, useState } from "react";
import { Clock, Moon, Signal, Sparkles, Sun } from "lucide-react";
import { fetchLiveCalls, fetchFreeswitchLive, type FreeswitchLive } from "@/lib/vcc-api";
import { useClock } from "@/hooks/use-clock";
import { useTheme } from "@/hooks/use-theme";
import {
  StatusPill,
  MetricsRow,
  LiveCallsChart,
  AssistantPanel,
  ServiceStatusStrip,
  AgentLatencyPanel,
  ToolActivityPanel,
  QaFeedPanel,
  McpConnectionPanel,
  DbAlertsPanel,
} from "@/components/vcc";

// Fallback ONLY for the very first request before the backend's real vcc.live-calls.*
// configured value is known (or if a request fails) — not the steady-state cadence, which
// follows whatever /api/live-calls reports back on every poll.
const LIVE_POLL_FALLBACK_MS = 5000;
const MAX_BARS = 48;

// 2026-08-28: multi-site Stage 1.5. Site ids here MUST match the prefix used in
// vcc-mcp-server/sites.conf and McpConfig's tool-name prefixing ("expresso__...", etc.) —
// these are display labels over the same ids, not independently invented strings. Lifted to
// Dashboard (was previously owned inside AssistantPanel alone) so the whole page — the
// "<site> · Live Monitoring" label and the call tiles, not just the chatbot — follows one
// selection.
const SITES = [
  { id: "expresso", label: "Expresso" },
  { id: "qcellsl", label: "Qcell-SL" },
  { id: "qcellgambia", label: "Qcell-Gambia" },
] as const;

export const Route = createFileRoute("/")({
  head: () => ({
    meta: [
      { title: "Telemune — VCC Live Operations" },
      {
        name: "description",
        content:
          "Enterprise real-time monitoring for VCC subscribers and call traffic, with an AI-powered operations assistant.",
      },
    ],
  }),
  component: Dashboard,
});

function Dashboard() {
  const now = useClock();
  const { theme, toggle } = useTheme();

  // In-memory only — no localStorage/sessionStorage per CLAUDE.md §5. Resets to the first
  // site on every page reload, which is fine for Stage 1.5 (all three point at the same
  // local backend anyway).
  const [site, setSite] = useState<string>(SITES[0].id);
  const siteLabel = SITES.find((s) => s.id === site)?.label ?? site;

  // ── real live-call polling ──
  const [callCount, setCallCount] = useState<number | null>(null);
  const [todayCalls, setTodayCalls] = useState<number | null>(null);
  const [totalCalls, setTotalCalls] = useState<number | null>(null);
  const [online, setOnline] = useState<boolean | null>(null);
  const [history, setHistory] = useState<number[]>([]);
  const [freeswitch, setFreeswitch] = useState<FreeswitchLive | null>(null);
  const [liveCallsEnabled, setLiveCallsEnabled] = useState(true);
  const [liveCallsRefreshMs, setLiveCallsRefreshMs] = useState(LIVE_POLL_FALLBACK_MS);

  // `site` in the dependency array means switching the selector tears down the old interval
  // and immediately re-fetches for the new site, rather than waiting up to 5s for the next
  // tick — visible as an immediate new `?site=...` request.
  //
  // 2026-09-17: setTimeout-recursion, not setInterval, on purpose — the cadence itself
  // (vcc.live-calls.fast-refresh-ms) is configured on the BACKEND, so this loop has to be able
  // to change its own delay after learning it from the last response, which a fixed setInterval
  // can't do.
  useEffect(() => {
    let active = true;
    let timer: ReturnType<typeof setTimeout>;
    async function poll() {
      let delay = LIVE_POLL_FALLBACK_MS;
      try {
        const data = await fetchLiveCalls(site);
        if (!active) return;
        setLiveCallsEnabled(data.enabled);
        if (data.enabled) {
          setCallCount(data.callsLastMinute ?? null);
          setTodayCalls(data.callsToday ?? null);
          setTotalCalls(data.totalCalls ?? null);
          setHistory((h) => [...h, data.callsLastMinute ?? 0].slice(-MAX_BARS));
          if (data.refreshMs) {
            delay = data.refreshMs;
            setLiveCallsRefreshMs(data.refreshMs);
          }
        }
        setOnline(true);
      } catch {
        if (!active) return;
        setOnline(false);
      }
      if (active) timer = setTimeout(poll, delay);
    }
    setHistory([]); // fresh chart when switching sites, not a mix of two sites' bars
    poll();
    return () => {
      active = false;
      clearTimeout(timer);
    };
  }, [site]);

  // 2026-08-31: separate poll for Teleswitch's own ESL live state — deliberately independent
  // of the DB-backed poll above (different data source, different failure mode). A failure
  // here (site not configured, or its Teleswitch unreachable) only degrades this one tile,
  // never the DB-backed tiles or the chatbot.
  useEffect(() => {
    let active = true;
    async function poll() {
      try {
        const data = await fetchFreeswitchLive(site);
        if (active) setFreeswitch(data);
      } catch {
        if (active) setFreeswitch(null);
      }
    }
    poll();
    const id = setInterval(poll, LIVE_POLL_FALLBACK_MS);
    return () => {
      active = false;
      clearInterval(id);
    };
  }, [site]);

  // Kept here because MetricsRow needs it; LiveCallsChart derives its own from `history`.
  const peak = history.length ? Math.max(...history) : 0;

  return (
    <div className="min-h-screen w-full">
      {/* Top nav */}
      <nav className="sticky top-0 z-40 border-b border-border/60 bg-background/70 backdrop-blur-xl">
        <div className="flex w-full items-center justify-between px-6 py-3.5">
          <div className="flex items-center gap-3">
            <div className="flex h-8 w-8 items-center justify-center rounded-lg bg-[image:var(--gradient-primary)] shadow-[0_2px_8px_rgba(12,102,228,0.35)]">
              <Signal className="h-4 w-4 text-primary-foreground" strokeWidth={2.5} />
            </div>
            <div className="flex items-baseline gap-2">
              <span className="text-sm font-semibold tracking-tight">Telemune</span>
              <span className="text-xs text-muted-foreground">/ VCC Operations</span>
            </div>
          </div>

          <div className="flex items-center gap-2">
            <Link
              to="/dba"
              className="rounded-md border border-border bg-surface px-2.5 py-1.5 text-xs font-medium text-muted-foreground transition hover:bg-surface-elevated hover:text-foreground"
            >
              Database Ops
            </Link>
            <StatusPill dot="warning" label="LOCAL" />
            <StatusPill
              dot={online === false ? "danger" : "success"}
              label={online === false ? "Backend offline" : online === true ? "Backend online" : "Connecting…"}
            />
            <div className="hidden items-center gap-1.5 rounded-md border border-border bg-surface px-2.5 py-1.5 text-mono text-xs text-muted-foreground md:flex">
              <Clock className="h-3 w-3" />
              {now.toLocaleTimeString("en-GB")}
            </div>
            <button
              onClick={toggle}
              aria-label="Toggle theme"
              className="flex h-8 w-8 items-center justify-center rounded-md border border-border bg-surface text-muted-foreground transition hover:bg-surface-elevated hover:text-foreground"
            >
              {theme === "dark" ? <Sun className="h-4 w-4" /> : <Moon className="h-4 w-4" />}
            </button>
          </div>
        </div>
      </nav>

      <main className="w-full px-6 py-6 md:py-8">
        {/* Hero */}
        <header className="fade-up mb-10 flex flex-col justify-between gap-6 md:flex-row md:items-end">
          <div>
            <div className="mb-3 inline-flex items-center gap-2 rounded-full border border-border bg-surface px-3 py-1 text-xs text-muted-foreground">
              <Sparkles className="h-3 w-3 text-primary" />
              {siteLabel} · Live Monitoring
            </div>
            <h1 className="text-4xl leading-none tracking-tight md:text-5xl">
              <span className="serif italic text-foreground">Real-time</span>{" "}
              <span className="font-medium">operations overview</span>
            </h1>
            <p className="mt-3 max-w-xl text-sm text-muted-foreground">
              Monitor subscriber shards, live call throughput, and query the VCC database in
              natural language.
            </p>
          </div>

          {/* 2026-08-28: page-level site selector — governs the label above, the call
              tiles below, and the Operations Assistant. One selection for the whole page. */}
          <div className="flex items-center gap-1 rounded-lg border border-border bg-surface p-0.5">
            {SITES.map((s) => (
              <button
                key={s.id}
                type="button"
                onClick={() => setSite(s.id)}
                className={
                  site === s.id
                    ? "rounded-md bg-primary px-3 py-1.5 text-xs font-medium text-primary-foreground"
                    : "rounded-md px-3 py-1.5 text-xs font-medium text-muted-foreground hover:text-foreground"
                }
              >
                {s.label}
              </button>
            ))}
          </div>
        </header>

        {/* Phase 2: dependency status at a glance — answers "is it us or a dependency?"
            before you start reading tiles. */}
        <ServiceStatusStrip site={site} />
        <MetricsRow
          callCount={callCount}
          todayCalls={todayCalls}
          totalCalls={totalCalls}
          online={online}
          peak={peak}
          freeswitch={freeswitch}
        />

        {/* Main grid */}
        <section className="mt-6 grid gap-6 lg:grid-cols-5">
          <LiveCallsChart
            history={history}
            callCount={callCount}
            online={online}
            enabled={liveCallsEnabled}
            refreshMs={liveCallsRefreshMs}
          />
          <AssistantPanel site={site} />
        </section>

        <AgentLatencyPanel />

        <ToolActivityPanel />

        <QaFeedPanel />

        <McpConnectionPanel />

        <DbAlertsPanel />

        {/* Log Errors panel hidden for now — re-enable once pointed at live /home/vccuser/logs
        <LogErrorsPanel />
        */}

        <footer className="mt-12 flex flex-col items-center justify-between gap-2 border-t border-border/60 pt-6 text-xs text-muted-foreground md:flex-row">
          <div>© Telemune · Expresso VCC Platform</div>
          <div className="text-mono">v2.4.1 · region eu-west-1</div>
        </footer>

      </main>
    </div>
  );
}
