// Extracted from src/routes/index.tsx (Phase 2 refactor). Behaviour unchanged.

export function StatusPill({
  dot,
  label,
}: {
  dot: "success" | "warning" | "info" | "danger";
  label: string;
}) {
  const colors = {
    success: "text-success",
    warning: "text-warning",
    info: "text-info",
    danger: "text-destructive",
  } as const;
  return (
    <span className="inline-flex items-center gap-2 rounded-full border border-border bg-surface px-2.5 py-1 text-[11px] font-medium text-foreground/80">
      <span className={`dot-live inline-block h-1.5 w-1.5 rounded-full ${colors[dot]}`} style={{ backgroundColor: "currentColor" }} />
      {label}
    </span>
  );
}
