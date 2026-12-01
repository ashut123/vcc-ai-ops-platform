// Extracted from src/routes/index.tsx (Phase 2 refactor).
// 2026-08-28: multi-site Stage 1.5 — the site selector moved OUT of this panel to
// Dashboard (routes/index.tsx) so it visibly governs the whole page, not just the chatbot.
// `site` now arrives as a prop instead of being owned here.
import { memo, useEffect, useRef, useState, type ComponentPropsWithoutRef } from "react";
import ReactMarkdown from "react-markdown";
import remarkGfm from "remark-gfm";
import { ArrowUp, ArrowUpRight, Command, Cpu, Sparkles } from "lucide-react";
import { askQuestion } from "@/lib/vcc-api";
import { MermaidDiagram } from "./MermaidDiagram";

type Msg = { role: "user" | "assistant"; text: string };

const suggestions = [
  "Total subscribers",
  "Live call volume right now",
  "Subscribers active on voicemail",
  "Which service is active for 9305895286?",
];

// Hoisted to module scope on purpose — react-markdown remounts its whole custom-component
// tree (MermaidDiagram included) whenever `components`/`remarkPlugins` are new object/array
// references, which they would be on every render if defined inline in JSX. Dashboard polls
// live-calls every 5s and re-renders this panel as a result even though nothing chat-related
// changed, so an inline object here caused every rendered diagram to flicker back to its
// loading skeleton and re-render on that same 5s cadence. Stable references fix it.
const remarkPlugins = [remarkGfm];
const markdownComponents = {
  // A ```mermaid fenced block renders as a real diagram; every other code block (inline or
  // fenced) keeps the default plain rendering.
  code({ className, children, ...props }: ComponentPropsWithoutRef<"code">) {
    const lang = /language-(\w+)/.exec(className || "")?.[1];
    if (lang === "mermaid") {
      return <MermaidDiagram chart={String(children)} />;
    }
    return (
      <code className={className} {...props}>
        {children}
      </code>
    );
  },
};

// Memoized on `text` alone. Hoisting remarkPlugins/markdownComponents (above) stopped
// react-markdown from remounting on an unstable-reference basis, but AssistantPanel itself
// still re-renders every ~5s from Dashboard's live-calls/freeswitch polling (site prop is
// stable, but React re-runs the function body regardless) — which re-invokes <ReactMarkdown>
// and reparses the whole message from scratch every time, tearing down and rebuilding any
// MermaidDiagram inside it even with stable props/plugins. Wrapping the actual rendered
// bubble in React.memo makes React skip that reparse entirely whenever `text` (a primitive
// string) hasn't changed — the real fix for the flicker, not just a mitigation of it.
const AssistantBubble = memo(function AssistantBubble({ text }: { text: string }) {
  return (
    <ReactMarkdown remarkPlugins={remarkPlugins} components={markdownComponents}>
      {text}
    </ReactMarkdown>
  );
});

export function AssistantPanel({ site }: { site: string }) {
  const [messages, setMessages] = useState<Msg[]>([]);
  const [input, setInput] = useState("");
  const [thinking, setThinking] = useState(false);
  const scrollRef = useRef<HTMLDivElement>(null);

  useEffect(() => {
    scrollRef.current?.scrollTo({ top: scrollRef.current.scrollHeight, behavior: "smooth" });
  }, [messages, thinking]);

  const submit = async (text: string) => {
    if (!text.trim() || thinking) return;
    setMessages((m) => [...m, { role: "user", text }]);
    setInput("");
    setThinking(true);
    try {
      const answer = await askQuestion(text, site);
      setMessages((m) => [...m, { role: "assistant", text: answer }]);
    } catch (e) {
      setMessages((m) => [
        ...m,
        { role: "assistant", text: `Could not reach the VCC backend. ${(e as Error).message}` },
      ]);
    } finally {
      setThinking(false);
    }
  };

  return (
          <div className="panel fade-up flex flex-col rounded-2xl lg:col-span-3">
            <div className="flex items-center justify-between border-b border-border/60 px-6 py-4">
              <div className="flex items-center gap-3">
                <span className="flex h-9 w-9 items-center justify-center rounded-xl bg-primary/10 text-primary ring-1 ring-inset ring-primary/15">
                  <Sparkles className="h-4 w-4" />
                </span>
                <div>
                  <div className="text-xs font-semibold uppercase tracking-wider text-muted-foreground">
                    Operations Assistant
                  </div>
                  <div className="mt-0.5 text-sm font-medium">Ask about the live VCC database</div>
                </div>
              </div>
              <div className="hidden items-center gap-1 rounded-md border border-border bg-surface px-2 py-1 text-mono text-[10px] text-muted-foreground md:flex">
                <Command className="h-3 w-3" />K
              </div>
            </div>

            <div
              ref={scrollRef}
              className="flex h-[440px] flex-col gap-3 overflow-y-auto px-6 py-5"
            >
              {messages.length === 0 && (
                <div className="flex flex-1 flex-col items-center justify-center gap-5 py-6 text-center">
                  <div className="relative">
                    <div className="absolute inset-0 rounded-full bg-primary/20 blur-2xl" />
                    <div className="relative flex h-14 w-14 items-center justify-center rounded-full border border-border bg-surface-elevated">
                      <Cpu className="h-6 w-6 text-primary" />
                    </div>
                  </div>
                  <div className="space-y-1">
                    <p className="text-sm font-medium text-foreground">
                      Ready when you are.
                    </p>
                    <p className="max-w-sm text-xs text-muted-foreground">
                      Query subscribers, services, numbers, or call volume in natural language.
                    </p>
                  </div>
                </div>
              )}

              {messages.map((m, i) => (
                <div
                  key={i}
                  className={`fade-up flex ${m.role === "user" ? "justify-end" : "justify-start"}`}
                >
                  <div
                    className={
                      m.role === "user"
                        ? "max-w-[80%] rounded-2xl rounded-br-md bg-primary px-4 py-2.5 text-sm text-primary-foreground shadow-sm"
                        : "vcc-md max-w-[85%] rounded-2xl rounded-bl-md border border-border bg-surface px-4 py-2.5 text-sm text-foreground/90"
                    }
                  >
                    {m.role === "user" ? m.text : <AssistantBubble text={m.text} />}
                  </div>
                </div>
              ))}
              {thinking && (
                <div className="flex justify-start">
                  <div className="flex items-center gap-1.5 rounded-2xl rounded-bl-md border border-border bg-surface px-4 py-3">
                    <span className="h-1.5 w-1.5 animate-bounce rounded-full bg-primary [animation-delay:-0.3s]" />
                    <span className="h-1.5 w-1.5 animate-bounce rounded-full bg-primary [animation-delay:-0.15s]" />
                    <span className="h-1.5 w-1.5 animate-bounce rounded-full bg-primary" />
                  </div>
                </div>
              )}
            </div>

            {messages.length === 0 && (
              <div className="grid grid-cols-1 gap-2 px-6 pb-4 sm:grid-cols-2">
                {suggestions.map((s) => (
                  <button
                    key={s}
                    onClick={() => submit(s)}
                    className="group flex items-center justify-between gap-2 rounded-lg border border-border bg-surface px-3 py-2.5 text-left text-xs text-muted-foreground transition hover:border-primary/40 hover:bg-surface-elevated hover:text-foreground"
                  >
                    <span className="truncate">{s}</span>
                    <ArrowUpRight className="h-3 w-3 flex-shrink-0 opacity-0 transition group-hover:opacity-100" />
                  </button>
                ))}
              </div>
            )}

            <form
              onSubmit={(e) => {
                e.preventDefault();
                submit(input);
              }}
              className="flex items-center gap-2 border-t border-border/60 p-3"
            >
              <div className="flex flex-1 items-center gap-2 rounded-xl border border-border bg-surface px-3 focus-within:border-primary/50 focus-within:ring-2 focus-within:ring-primary/15">
                <Sparkles className="h-4 w-4 text-primary" />
                <input
                  value={input}
                  onChange={(e) => setInput(e.target.value)}
                  placeholder="Ask anything about your VCC data…"
                  className="flex-1 bg-transparent py-2.5 text-sm text-foreground placeholder:text-muted-foreground focus:outline-none"
                />
              </div>
              <button
                type="submit"
                className="flex h-10 w-10 items-center justify-center rounded-xl bg-[image:var(--gradient-primary)] text-primary-foreground shadow-md transition hover:brightness-110 active:scale-95"
                aria-label="Send"
              >
                <ArrowUp className="h-4 w-4" strokeWidth={2.5} />
              </button>
            </form>
          </div>
  );
}
