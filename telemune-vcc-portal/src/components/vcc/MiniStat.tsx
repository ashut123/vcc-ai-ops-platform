// Extracted from src/routes/index.tsx (Phase 2 refactor). Behaviour unchanged.

export function MiniStat({ label, value }: { label: string; value: string }) {
  return (
    <div>
      <div className="text-mono text-[10px] uppercase tracking-wider text-muted-foreground">
        {label}
      </div>
      <div className="mt-1 text-lg font-medium text-foreground">{value}</div>
    </div>
  );
}
