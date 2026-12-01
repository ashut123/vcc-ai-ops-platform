// Phase 2 Batch 3 — recent Q&A feed, per CLAUDE.md's Phase 2 checklist.
import { useEffect, useState } from "react";
import { MessageSquareText } from "lucide-react";
import { fetchQaFeed, type QaEntry } from "@/lib/vcc-api";
import { StatusPill } from "./StatusPill";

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

function QaRow({ entry }: { entry: QaEntry }) {
  const [expanded, setExpanded] = useState(false);
  const answer = entry.answer ?? "(no answer recorded)";
  const long = answer.length > 160;
  const shown = expanded || !long ? answer : answer.slice(0, 160) + "…";

  return (
    <div className="border-t border-border/40 py-3 first:border-t-0 first:pt-0">
      <div className="flex items-start justify-between gap-3">
        <p className="text-sm font-medium text-foreground/90">{entry.question || "—"}</p>
        <span className="shrink-0 text-[11px] text-muted-foreground">
          {relativeTime(entry.ts)}
        </span>
      </div>
      <p className="mt-1 whitespace-pre-wrap text-xs text-muted-foreground">
        {shown}
        {long && (
          <button
            onClick={() => setExpanded((e) => !e)}
            className="ml-1.5 text-primary hover:underline"
          >
            {expanded ? "show less" : "show more"}
          </button>
        )}
      </p>
      <div className="mt-1.5 flex items-center gap-2 text-[11px] text-muted-foreground">
        <span className="text-mono">{entry.totalMs} ms</span>
        {entry.safetyNet && <StatusPill dot="warning" label="safety-net" />}
        {!entry.ok && <StatusPill dot="danger" label="failed" />}
      </div>
    </div>
  );
}

export function QaFeedPanel() {
  const [entries, setEntries] = useState<QaEntry[]>([]);
  const [reachable, setReachable] = useState(true);
  const [loaded, setLoaded] = useState(false);

  useEffect(() => {
    let active = true;
    async function poll() {
      try {
        const data = await fetchQaFeed();
        if (!active) return;
        setEntries(data.recent ?? []);
        setReachable(true);
        setLoaded(true);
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

  return (
    <section className="panel fade-up mt-6 rounded-2xl">
      <div className="flex items-center justify-between border-b border-border/60 px-6 py-4">
        <div className="flex items-center gap-3">
          <span className="flex h-9 w-9 items-center justify-center rounded-xl bg-primary/10 text-primary ring-1 ring-inset ring-primary/15">
            <MessageSquareText className="h-4 w-4" />
          </span>
          <div>
            <div className="text-xs font-semibold uppercase tracking-wider text-muted-foreground">
              Recent Q&amp;A
            </div>
            <div className="mt-0.5 text-sm font-medium">
              Last questions, answers &amp; latency (MSISDNs masked)
            </div>
          </div>
        </div>
      </div>

      <div className="px-6 py-5">
        {!reachable ? (
          <p className="text-sm text-muted-foreground">
            Can&apos;t reach the monitor backend on port 8083.
          </p>
        ) : !loaded ? (
          <p className="text-sm text-muted-foreground">Loading…</p>
        ) : entries.length === 0 ? (
          <p className="text-sm text-muted-foreground">
            No questions asked yet — ask the Operations Assistant above.
          </p>
        ) : (
          entries.map((e, i) => <QaRow key={`${e.ts}-${i}`} entry={e} />)
        )}
      </div>
    </section>
  );
}
