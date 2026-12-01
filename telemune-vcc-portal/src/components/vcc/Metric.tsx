// Extracted from src/routes/index.tsx (Phase 2 refactor). Behaviour unchanged.
import React from "react";

export function Metric({
  icon,
  label,
  value,
  valueClass,
  hint,
  delta,
  positive,
  live,
}: {
  icon: React.ReactNode;
  label: string;
  value: string;
  valueClass?: string;
  hint?: string;
  delta?: string;
  positive?: boolean;
  live?: boolean;
}) {
  return (
    <div className="group relative bg-card p-6 transition-colors hover:bg-surface">
      {/* accent bar that reveals on hover */}
      <span className="absolute inset-x-0 top-0 h-0.5 origin-left scale-x-0 bg-[image:var(--gradient-primary)] transition-transform duration-300 group-hover:scale-x-100" />
      <div className="flex items-center justify-between">
        <div className="flex items-center gap-2.5">
          <span className="flex h-8 w-8 items-center justify-center rounded-lg bg-primary/10 text-primary ring-1 ring-inset ring-primary/15">
            {icon}
          </span>
          <span className="text-xs font-semibold uppercase tracking-wide text-muted-foreground">
            {label}
          </span>
        </div>
        {live && (
          <span className="dot-live inline-block h-1.5 w-1.5 rounded-full bg-success text-success" />
        )}
      </div>
      <div className={`mt-4 text-3xl font-semibold tracking-tight ${valueClass ?? "text-foreground"}`}>
        {value}
      </div>
      <div className="mt-1.5 flex items-center justify-between text-xs">
        <span className="text-muted-foreground">{hint}</span>
        {delta && (
          <span
            className={
              positive
                ? "rounded-full bg-success/10 px-2 py-0.5 font-medium text-success"
                : "text-muted-foreground"
            }
          >
            {delta}
          </span>
        )}
      </div>
    </div>
  );
}
