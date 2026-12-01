// Extracted from src/routes/index.tsx (Phase 2 refactor). Behaviour unchanged.
import { useEffect, useRef, useState } from "react";
import { ShieldCheck, AlertTriangle, Loader2 } from "lucide-react";
import { fetchAlerts, setAlertThreshold, type DbAlert } from "@/lib/vcc-api";
import { StatusPill } from "./StatusPill";

export function DbAlertsPanel() {
  const [alerts, setAlerts] = useState<DbAlert[]>([]);
  const [threshold, setThreshold] = useState(20);
  const [reachable, setReachable] = useState(true);
  const [dbError, setDbError] = useState<string | null>(null);

  // Editable copy of the threshold, separate from the polled `threshold` above - this is what
  // the input shows/edits; it's re-synced from each poll UNLESS the operator is actively
  // editing the box (editingRef), so a change made elsewhere (another tab, a restart back to
  // default) is still reflected here without the 10s poll stomping on a half-typed value. A
  // ref (not state) tracks "is editing" because the poll's effect closure only runs once
  // (mount) and would otherwise always see the stale initial state value.
  const [editValue, setEditValue] = useState("20");
  const editingRef = useRef(false);
  const [saving, setSaving] = useState(false);
  const [saveError, setSaveError] = useState<string | null>(null);

  const saveThreshold = async () => {
    const seconds = Number(editValue);
    if (!Number.isFinite(seconds) || seconds < 1 || seconds > 3600) {
      setSaveError("Enter a number between 1 and 3600");
      return;
    }
    setSaving(true);
    setSaveError(null);
    try {
      const res = await setAlertThreshold(seconds);
      setThreshold(res.thresholdSeconds);
      editingRef.current = false;
    } catch (e) {
      setSaveError(e instanceof Error ? e.message : String(e));
    } finally {
      setSaving(false);
    }
  };

  useEffect(() => {
    let active = true;
    async function poll() {
      try {
        const data = await fetchAlerts();
        if (!active) return;
        setAlerts(data.alerts ?? []);
        const polled = data.thresholdSeconds ?? 20;
        setThreshold(polled);
        if (!editingRef.current) setEditValue(String(polled));
        setDbError(data.error ?? null);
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

  const healthy = reachable && !dbError && alerts.length === 0;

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
            {healthy ? <ShieldCheck className="h-4 w-4" /> : <AlertTriangle className="h-4 w-4" />}
          </span>
          <div>
            <div className="text-xs font-semibold uppercase tracking-wider text-muted-foreground">
              Database Health
            </div>
            <div className="mt-0.5 text-sm font-medium">
              Stuck / long-running queries (&gt; {threshold}s)
            </div>
          </div>
        </div>
        <div className="flex items-center gap-3">
          <div className="flex items-center gap-1.5 text-xs">
            <span className="text-muted-foreground">Threshold</span>
            <input
              type="number"
              min={1}
              max={3600}
              value={editValue}
              onFocus={() => { editingRef.current = true; }}
              onBlur={() => { if (editValue === String(threshold)) editingRef.current = false; }}
              onChange={(e) => { editingRef.current = true; setEditValue(e.target.value); }}
              className="w-16 rounded-md border border-border bg-background px-2 py-1"
            />
            <span className="text-muted-foreground">s</span>
            <button
              type="button"
              onClick={saveThreshold}
              disabled={saving || Number(editValue) === threshold}
              className="rounded-md border border-border px-2 py-1 font-medium hover:bg-surface-elevated disabled:opacity-50"
            >
              {saving ? <Loader2 className="h-3 w-3 animate-spin" /> : "Save"}
            </button>
          </div>
          {saveError && <span className="text-xs text-destructive">{saveError}</span>}
        </div>
        <StatusPill
          dot={healthy ? "success" : "danger"}
          label={
            !reachable
              ? "Monitor offline"
              : healthy
                ? "Healthy"
                : `${alerts.length} alert${alerts.length === 1 ? "" : "s"}`
          }
        />
      </div>

      <div className="px-6 py-5">
        {!reachable ? (
          <p className="text-sm text-muted-foreground">
            Can't reach the monitor backend on port 8083.
          </p>
        ) : dbError ? (
          <p className="text-sm text-destructive">Monitor error: {dbError}</p>
        ) : alerts.length === 0 ? (
          <div className="flex items-center gap-2 text-sm text-muted-foreground">
            <ShieldCheck className="h-4 w-4 text-success" />
            No stuck queries — the database is running normally.
          </div>
        ) : (
          <div className="overflow-x-auto">
            <table className="w-full text-left text-xs">
              <thead>
                <tr className="text-muted-foreground">
                  <th className="pb-2 pr-4 font-medium">Elapsed</th>
                  <th className="pb-2 pr-4 font-medium">User</th>
                  <th className="pb-2 pr-4 font-medium">DB</th>
                  <th className="pb-2 pr-4 font-medium">State</th>
                  <th className="pb-2 font-medium">Query</th>
                </tr>
              </thead>
              <tbody>
                {alerts.map((a) => (
                  <tr key={a.ID} className="border-t border-border/60 align-top">
                    <td className="py-2 pr-4 font-mono font-semibold text-destructive">{a.TIME}s</td>
                    <td className="py-2 pr-4">{a.USER}</td>
                    <td className="py-2 pr-4">{a.DB}</td>
                    <td className="py-2 pr-4 text-muted-foreground">{a.STATE}</td>
                    <td className="py-2 font-mono text-[11px] text-foreground/80">{a.INFO}</td>
                  </tr>
                ))}
              </tbody>
            </table>
          </div>
        )}
      </div>
    </section>
  );
}
