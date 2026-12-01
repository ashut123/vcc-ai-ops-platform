import { createFileRoute, Link } from "@tanstack/react-router";
import { useEffect, useState } from "react";
import { ArrowLeft, KeyRound } from "lucide-react";
import { StatusPill } from "@/components/vcc";
import {
  ActivityPanel,
  AlertsPanel,
  DiskCleanupPanel,
  DumpAndProceduresPanel,
  FleetSummary,
  PendingPanel,
  ReplicationPanel,
  ServersPanel,
  type DbaOperator,
} from "@/components/dba/DbaPanels";
import { fetchDbaState, type DbaState } from "@/lib/dba-api";

const POLL_MS = 5000;

export const Route = createFileRoute("/dba")({
  head: () => ({
    meta: [
      { title: "Telemune — Database Operations" },
      { name: "description", content: "Replication and database health across the VCC database fleet." },
    ],
  }),
  component: DbaPage,
});

function DbaPage() {
  // Per-section state, in memory only (no localStorage/sessionStorage, CLAUDE.md §5) — the
  // operator token/name are re-entered every page load on purpose, same rule.
  const [state, setState] = useState<DbaState | null>(null);
  const [online, setOnline] = useState<boolean | null>(null);
  const [operator, setOperator] = useState<DbaOperator>({ token: "", name: "" });

  const poll = async () => {
    try {
      const s = await fetchDbaState();
      setState(s);
      setOnline(true);
    } catch {
      setOnline(false); // keep the last good state on screen rather than blanking
    }
  };

  useEffect(() => {
    poll();
    const id = setInterval(poll, POLL_MS);
    return () => clearInterval(id);
    // eslint-disable-next-line react-hooks/exhaustive-deps
  }, []);

  return (
    <div className="min-h-screen w-full">
      <div className="w-full px-6 py-6">
        <div className="flex flex-wrap items-center justify-between gap-3">
          <div>
            <Link to="/" className="inline-flex items-center gap-1 text-xs text-muted-foreground hover:text-foreground">
              <ArrowLeft className="h-3 w-3" /> Live Operations
            </Link>
            <h1 className="mt-1 text-xl font-semibold tracking-tight">Database Operations</h1>
          </div>
          <div className="flex items-center gap-2">
            {state && <StatusPill dot="info" label={`Mode: ${state.mode}`} />}
            <StatusPill
              dot={online === null ? "warning" : online ? "success" : "danger"}
              label={online === null ? "Connecting" : online ? "Live" : "AI-DBA offline"}
            />
          </div>
        </div>

        {online === false && !state && (
          <div className="mt-6 rounded-2xl border border-border bg-card p-8 text-center text-sm text-muted-foreground">
            The AI-DBA brain is unreachable, so database health is unknown.
          </div>
        )}

        {/* Re-entered every page load, held only in this component's state — never persisted
            (CLAUDE.md §5). Required before Start/Approve/Reject can do anything; without it
            every action call is refused server-side anyway (fail-closed, see
            DbaActionController). */}
        <div className="mt-6 flex flex-wrap items-center gap-2 rounded-2xl border border-border bg-card p-4">
          <KeyRound className="h-4 w-4 text-muted-foreground" />
          <input
            type="password"
            placeholder="Operator token"
            value={operator.token}
            onChange={(e) => setOperator((o) => ({ ...o, token: e.target.value }))}
            className="w-48 rounded-md border border-border bg-background px-2.5 py-1.5 text-xs"
          />
          <input
            type="text"
            placeholder="Your name"
            value={operator.name}
            onChange={(e) => setOperator((o) => ({ ...o, name: e.target.value }))}
            className="w-36 rounded-md border border-border bg-background px-2.5 py-1.5 text-xs"
          />
          <span className="text-xs text-muted-foreground">
            Optional — recorded against the audit log, but no longer required to Start/Stop
            replication or Approve/Reject a pending action.
          </span>
        </div>

        {state && (
          <>
            <div className="mt-6"><FleetSummary state={state} /></div>
            <AlertsPanel nodes={state.nodes} />
            <ReplicationPanel nodes={state.nodes} />
            <ServersPanel nodes={state.nodes} />
            <DiskCleanupPanel nodes={state.nodes} operator={operator} onChanged={poll} />
            <DumpAndProceduresPanel nodes={state.nodes} operator={operator} onChanged={poll} />
            <PendingPanel pending={state.pending} operator={operator} onChanged={poll} />
            <ActivityPanel activity={state.activity} />
          </>
        )}
      </div>
    </div>
  );
}
