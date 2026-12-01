// Renders a Mermaid diagram from the raw ```mermaid fenced-block text the assistant's answer
// contains. Used only inside AssistantPanel's ReactMarkdown `code` override — never called
// directly on arbitrary/untrusted content from anywhere else.
//
// Mermaid's own render() throws on invalid diagram syntax (e.g. if the LLM produces malformed
// Mermaid). Per CLAUDE.md's "each tile/section degrades independently" rule, a bad diagram
// must show up as a visible error state, not blank the rest of the chat message or crash the
// panel — so render failures are caught and shown as a small error note with the raw source
// underneath, not thrown.
import { useEffect, useId, useState } from "react";
import mermaid from "mermaid";
import { icons as fa6SolidIcons } from "@iconify-json/fa6-solid";

let mermaidInitialized = false;

// Brand-matched theming (CLAUDE.md §5: blue #2563eb accents) instead of Mermaid's stock
// purple/gray palette, so a diagram looks like part of this app, not a pasted-in default.
function ensureMermaidInitialized(dark: boolean) {
  // Real vector icons inside nodes (fa6-solid via `A@{ icon: "fa6-solid:phone", label: "..." }`
  // node syntax) — the model can only ever reference these by name (see SYSTEM_PROMPT's fixed
  // icon list), never invent one, since an unregistered icon name fails the same way an
  // unknown table name would elsewhere in this project: caught and shown as an error state,
  // not silently blank.
  mermaid.registerIconPacks([{ name: "fa6-solid", icons: fa6SolidIcons }]);
  mermaid.initialize({
    startOnLoad: false,
    securityLevel: "strict", // renders untrusted-ish LLM output — no inline script/click bindings
    theme: "base",
    themeVariables: dark
      ? {
          primaryColor: "#1e2937",
          primaryBorderColor: "#3b82f6",
          primaryTextColor: "#e2e8f0",
          lineColor: "#3b82f6",
          secondaryColor: "#1e2937",
          tertiaryColor: "#1e2937",
          clusterBkg: "#111827",
          clusterBorder: "#3b82f6",
          fontFamily: "inherit",
        }
      : {
          primaryColor: "#eff6ff",
          primaryBorderColor: "#2563eb",
          primaryTextColor: "#1e293b",
          lineColor: "#2563eb",
          secondaryColor: "#eff6ff",
          tertiaryColor: "#eff6ff",
          clusterBkg: "#f8fafc",
          clusterBorder: "#93c5fd",
          fontFamily: "inherit",
        },
  });
  mermaidInitialized = true;
}

/** Mermaid ships a built-in "flowing dashes" animation (`edge-animation-fast`/`-slow` classes
 *  + `@keyframes dash` are already in every render's own <style>) — normally opt-in per edge
 *  via special `A e1@--> B` + `e1@{ animate: true }` syntax. Relying on the LLM to always
 *  produce that syntax correctly would be exactly the kind of unverified-model-behavior this
 *  project avoids elsewhere, so instead every edge is animated deterministically here, by
 *  tagging every real `.flowchart-link` path with the class Mermaid already ships CSS for —
 *  works the same regardless of what flowchart syntax the model wrote. */
function withAnimatedEdges(svg: string): string {
  return svg.replace(
    /class="([^"]*\bflowchart-link\b[^"]*)"/g,
    (_match, classes: string) => `class="${classes} edge-animation-fast"`
  );
}

/** Mermaid emits `width="100%"` on the root <svg>, which for a diagram wider than the chat
 *  bubble just SCALES THE WHOLE THING DOWN to fit the bubble's width — cramped, illegible
 *  icons/labels on anything more than a few nodes wide (confirmed: a 9-node branching diagram
 *  rendered at ~470px when its real content needs ~1560px). The wrapper div already has
 *  `overflow-x-auto` for exactly this case, but that only helps if the SVG is allowed to be
 *  WIDER than its container instead of shrinking to match it. Fix: read the diagram's own
 *  viewBox (its real, unshrunk size) and set width/height from that directly, so anything
 *  too wide for the bubble overflows and scrolls at full size instead of miniaturizing. */
function withNaturalSize(svg: string): string {
  const viewBox = /viewBox="([\d.]+) ([\d.]+) ([\d.]+) ([\d.]+)"/.exec(svg);
  if (!viewBox) return svg;
  const width = Math.ceil(Number(viewBox[3]));
  const height = Math.ceil(Number(viewBox[4]));
  return svg
    .replace(/width="100%"/, `width="${width}"`)
    .replace(/style="max-width:[^"]*"/, `style="width:${width}px;max-width:none;height:${height}px;"`);
}

export function MermaidDiagram({ chart }: { chart: string }) {
  const rawId = useId().replace(/:/g, "-");
  const [svg, setSvg] = useState<string | null>(null);
  const [error, setError] = useState<string | null>(null);

  useEffect(() => {
    let cancelled = false;
    const dark = document.documentElement.getAttribute("data-theme") === "dark"
      || (!document.documentElement.classList.contains("light")
          && window.matchMedia("(prefers-color-scheme: dark)").matches);

    if (!mermaidInitialized) ensureMermaidInitialized(dark);

    mermaid
      .render(`mermaid-${rawId}`, chart.trim())
      .then(({ svg }) => {
        if (!cancelled) {
          setSvg(withNaturalSize(withAnimatedEdges(svg)));
          setError(null);
        }
      })
      .catch((e) => {
        if (!cancelled) setError(e instanceof Error ? e.message : String(e));
      });

    return () => {
      cancelled = true;
    };
  }, [chart, rawId]);

  if (error) {
    return (
      <div className="my-2 rounded-lg border border-destructive/30 bg-destructive/5 p-3 text-xs">
        <p className="mb-1.5 font-medium text-destructive">Couldn't render this diagram.</p>
        <pre className="overflow-x-auto whitespace-pre-wrap text-muted-foreground">{chart}</pre>
      </div>
    );
  }

  if (!svg) {
    return <div className="my-2 h-16 animate-pulse rounded-lg bg-surface-elevated" />;
  }

  return (
    <div
      className="my-2 overflow-x-auto rounded-xl border border-border bg-surface p-4 shadow-sm"
      // eslint-disable-next-line react/no-danger -- svg is mermaid's own render output (plus our own class-attribute regex), not raw user HTML
      dangerouslySetInnerHTML={{ __html: svg }}
    />
  );
}
