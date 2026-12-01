package com.telemune.mcp.client.service;

import com.telemune.mcp.client.repository.ToolInvocationRepository;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

import java.time.Instant;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Deque;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Phase 2 — per-request latency breakdown for the agent, split into the three legs the
 * roadmap asks for: <b>LLM-pick</b> / <b>MCP-DB</b> / <b>LLM-phrase</b> (LLM: Sarvam -> Ollama -> OpenAI, all 2026-08-26).
 *
 * <h3>How the legs are derived</h3>
 * Spring AI runs the whole tool loop inside {@code chatClient.prompt().call()}, so it never
 * reports the boundaries. They are inferred from when the MCP tools actually execute — see
 * {@link TimingToolCallback}, which reports each invocation here:
 *
 * <pre>
 *   requestStart ──► firstToolStart ──► lastToolEnd ──► requestEnd
 *            pickMs          (mcpDbMs + gapMs)   phraseMs
 * </pre>
 *
 * {@code totalMs = pickMs + mcpDbMs + gapMs + phraseMs} always reconciles, because inter-tool
 * model time (two tool rounds in one request) is accounted for separately as {@code gapMs}
 * rather than being silently folded into a leg it does not belong to.
 *
 * <h3>Where a split is NOT reported</h3>
 * <ul>
 *   <li><b>No tool ran</b> — the model answered from memory, or the safety net fired before
 *       any tool executed. There is no boundary, so {@code toolInvoked=false} and only
 *       {@code totalMs} is reported. The legs stay null rather than being fabricated.</li>
 *   <li><b>Safety net fired</b> — flagged per sample. That request's post-model time is Java
 *       and SQL, not the LLM, so reading it as "phrase" would be wrong.</li>
 *   <li><b>Tool ran on another thread</b> — the timing context is thread-scoped, so a tool
 *       executed off the request thread cannot be attributed. Those are counted as
 *       {@code orphanedToolHits} and flip {@code toolTimingReliable} to false in the summary
 *       instead of quietly producing a wrong split.</li>
 * </ul>
 *
 * <p>Storage is a bounded in-memory ring of the last {@value #RING_SIZE} requests. Nothing is
 * written to MySQL — persisting percentiles into {@code vcc_portal_metrics} is a deliberate
 * follow-up, not part of this batch.
 */
@Service
public class AgentLatencyTracker {

    private static final Logger logger = LoggerFactory.getLogger(AgentLatencyTracker.class);

    private static final int RING_SIZE = 50;
    private static final int MAX_QUESTION_CHARS = 120;

    /**
     * Outcome classification for a tool's RETURNED STRING. No @Tool method in
     * vcc-database-tool ever throws (verified: zero "throw new" in that class) — every
     * failure path returns a string like "Error: ...". An ok/fail boolean derived only from
     * caught exceptions would therefore read 100% success even on failure, so the actual
     * payload is matched against known prefixes instead.
     *
     * Order matters: REJECTED and BAD_INPUT are checked before the broader ERROR/EMPTY
     * buckets so a rejected query is never miscounted as a generic error.
     */
    /**
     * Best-effort unwrap of the MCP content-block JSON wrapper described above, falling back
     * to the raw string on any parse failure (never throws, never returns null).
     */
    private static String unwrapAndUnescape(String s) {
        String cur = s;
        for (int i = 0; i < 4; i++) {
            int t = cur.indexOf("\"text\":\"");
            if (t < 0) break;
            int start = t + 8;
            int end = findUnescapedQuote(cur, start);
            if (end < 0) break;
            String inner = cur.substring(start, end)
                    .replace("\\\\n", "\n")
                    .replace("\\\"", "\"")
                    .replace("\\\\", "\\");
            if (inner.equals(cur)) break;
            cur = inner;
        }
        return cur;
    }

    private static int findUnescapedQuote(String s, int from) {
        for (int i = from; i < s.length(); i++) {
            if (s.charAt(i) == '"' ) {
                int bs = 0, j = i - 1;
                while (j >= 0 && s.charAt(j) == '\\') { bs++; j--; }
                if (bs % 2 == 0) return i;
            }
        }
        return -1;
    }

    static String classifyOutcome(String result, boolean threw) {
        if (threw) return "EXCEPTION";
        if (result == null) return "OK"; // no tool ran on this path; not this method's concern
        // The raw callback result is MCP-wrapped, not the tool's plain return string — the
        // aggregator hop re-serialises it, so it arrives as nested/escaped JSON, e.g.
        // [{"text":"[{\"text\":\"\\\"Table 'x' does not exist...\\\"\"}]"}]
        // Matching a fixed prefix against that wrapper always misses (a real failure was
        // observed misclassified as OK), so the wrapper is unwound first and prefixes are
        // matched against the innermost text, wherever in the string it appears.
        String r = unwrapAndUnescape(result).trim();
        if (r.contains("Only read-only SELECT queries are allowed.")
                || r.contains("Disallowed keyword in query:")
                || r.contains("Only a single statement is allowed.")
                || r.contains("File operations are not allowed.")) {
            return "REJECTED"; // the read-only guard fired — the one place this is visible
        }
        if (r.contains("Invalid table name")
                || r.contains("Please provide a table name.")
                || r.contains("Please specify a table number")
                || r.contains("No query provided.")) {
            return "BAD_INPUT";
        }
        if (r.contains("Error") || r.contains("Query error")) {
            return "ERROR";
        }
        if (r.contains("No plan found for")
                || r.contains("No services found.")
                || r.contains("No rate plans found.")
                || r.contains("No service found for MSISDN")
                || r.contains("No subscriber found for MSISDN")
                || (r.contains("Table '") && r.contains("does not exist"))) {
            return "EMPTY";
        }
        return "OK";
    }

    /** One completed request. Leg fields are null when they could not be determined. */
    public record Sample(
            String at,
            String question,
            String answer, // MSISDN-redacted; null for the tiny window before finish() runs
            long totalMs,
            boolean toolInvoked,
            Long pickMs,
            Long mcpDbMs,
            Long gapMs,
            Long phraseMs,
            int toolCalls,
            List<String> tools,
            boolean safetyNet,
            boolean ok,
            String error) {}

    /** Mutable per-request state. Thread-scoped: one in-flight request per request thread. */
    private static final class Ctx {
        final long startMs = System.currentTimeMillis();
        final String threadName = Thread.currentThread().getName();
        final List<long[]> spans = new ArrayList<>();     // {startMs, endMs}
        final List<String> tools = new ArrayList<>();
        // One row per tool call: {tool, outcome, ms, detail}. Flushed to the DB in end(),
        // AFTER totalMs/legs are computed from the timestamps above, so the insert itself
        // can never inflate a reported leg.
        final List<Object[]> invocationRows = new ArrayList<>();
        String question;
        volatile String answer; // set via finish(); read by end() when it builds the Sample
        boolean safetyNet;
        // Raw (unwrapped, unredacted-except-MSISDN) text of the most recent RAG search-tool
        // call this request — set in recordTool(), read by AgentService AFTER the model
        // finishes, to check whether the model's own phrased answer is actually grounded in
        // what was really retrieved. See AgentService.groundResponseInRagContent() for why:
        // letting the model paraphrase retrieved content freely is exactly where every
        // observed hallucination came from, so this lets the real retrieved text act as a
        // safety net without bypassing the model's own answer generation entirely.
        volatile String lastRagContent;
    }

    private final ThreadLocal<Ctx> current = new ThreadLocal<>();
    private final ToolInvocationRepository toolInvocationRepository;

    private final Deque<Sample> ring = new ArrayDeque<>(RING_SIZE);
    private final AtomicLong orphanedToolHits = new AtomicLong();
    private volatile boolean warnedOrphan = false;

    // Cumulative since process start (Phase 2 Batch 2 safety-net counter). Sampled into
    // vcc_portal_metrics by MetricSamplerService — a restart resets these to zero, which a
    // trend chart must read as "process restarted", not "the problem went away".
    private final AtomicLong totalRequests = new AtomicLong();
    private final AtomicLong safetyNetFires = new AtomicLong();

    public AgentLatencyTracker(ToolInvocationRepository toolInvocationRepository) {
        this.toolInvocationRepository = toolInvocationRepository;
    }

    // ------------------------------------------------------------------ lifecycle

    /** Opens a timing context for the calling request thread. */
    public void begin(String question) {
        Ctx ctx = new Ctx();
        String q = (question == null) ? "" : AgentService.redactMsisdns(question);
        if (q.length() > MAX_QUESTION_CHARS) q = q.substring(0, MAX_QUESTION_CHARS) + "…";
        ctx.question = q;
        current.set(ctx);
    }

    /** Package-private handoff for callers that run the actual model/tool-calling work on a
     *  DIFFERENT thread than the one begin() was called on (AgentService's timeout-bounded
     *  executor, added 2026-09-17 — see MODEL_CALL_TIMEOUT_SECONDS). Without this, every tool
     *  call executes on the worker thread, current.get() there is always null, and every hit
     *  is counted as "orphaned" — not wrong data, just a needlessly degraded summary. Returns
     *  an opaque handle; pair with {@link #bindContext} on the worker thread and
     *  {@link #clearContext} once that thread is done, since pool threads are reused. */
    Object captureContext() {
        return current.get();
    }

    void bindContext(Object ctx) {
        current.set((Ctx) ctx);
    }

    void clearContext() {
        current.remove();
    }

    /**
     * Called by {@link TimingToolCallback} once per tool invocation, with the tool's raw
     * returned string (or null + threw=true if it actually threw).
     */
    void recordTool(String tool, long startMs, long endMs, String result, RuntimeException thrown) {
        boolean threw = thrown != null;
        String outcome = classifyOutcome(result, threw);
        Ctx ctx = current.get();
        if (ctx == null) {
            // The tool did not run on the request thread, so it cannot be attributed to a
            // request. Count it and degrade the summary rather than report a wrong split.
            long n = orphanedToolHits.incrementAndGet();
            if (!warnedOrphan) {
                warnedOrphan = true;
                logger.warn("[AGENT-LATENCY] tool '{}' executed on thread '{}' with no request "
                        + "context — leg attribution is unreliable and the summary will say so "
                        + "(orphaned hits: {})", tool, Thread.currentThread().getName(), n);
            }
            return;
        }
        ctx.spans.add(new long[]{startMs, endMs});
        ctx.tools.add(tool + ("OK".equals(outcome) ? "" : " (" + outcome + ")"));

        // Detail is redacted BEFORE it ever leaves this method — tool output (e.g.
        // getServiceForMsisdn) contains full MSISDNs, and this row is headed for a
        // long-retained table, not a transient log line.
        // Same unwrap as the classifier, so the stored detail is the human-readable tool
        // output ("Total subscribers: 3510895") rather than the raw MCP JSON wrapper.
        String rawDetail = threw ? thrown.getMessage() : unwrapAndUnescape(result == null ? "" : result);
        String detail = AgentService.redactMsisdns(rawDetail == null ? "" : rawDetail);
        if (tool != null && (tool.contains("searchVccDocuments") || tool.contains("getVccPolicyInfo"))
                && !threw && detail != null && !detail.isBlank()) {
            ctx.lastRagContent = detail; // full text, NOT truncated — see groundResponseInRagContent
        }
        if (detail.length() > 197) detail = detail.substring(0, 197) + "…";
        ctx.invocationRows.add(new Object[]{tool, outcome, (int) Math.max(0, endMs - startMs), detail});
    }

    /** The most recent RAG search-tool's raw retrieved text for the in-flight request on THIS
     *  thread, or null if no RAG tool has run yet (or none ever will, for a non-document
     *  question). Safe to call after the model finishes but before end() — see caller. */
    String getLastRagContent() {
        Ctx ctx = current.get();
        return ctx != null ? ctx.lastRagContent : null;
    }

    /**
     * Redacts and stashes the answer that {@code AgentService.ask()} is about to return, then
     * returns it UNCHANGED — so every {@code return x;} in ask() becomes {@code return
     * finish(x);}, a one-line wrap with no control-flow change. Safe to call with no context
     * open (returns the input as-is).
     */
    public String finish(String answer) {
        Ctx ctx = current.get();
        if (ctx != null) {
            ctx.answer = AgentService.redactMsisdns(answer == null ? "" : answer);
        }
        return answer;
    }

    /** Marks the in-flight request as having triggered the {@code <tool_call>} safety net. */
    public void markSafetyNet() {
        Ctx ctx = current.get();
        if (ctx != null) ctx.safetyNet = true;
    }

    /** Closes the context, computes the legs, and pushes the sample. Always safe to call. */
    public void end(boolean ok, String error) {
        Ctx ctx = current.get();
        current.remove();
        if (ctx == null) return;

        totalRequests.incrementAndGet();
        if (ctx.safetyNet) safetyNetFires.incrementAndGet();

        long endMs = System.currentTimeMillis();
        long totalMs = endMs - ctx.startMs;

        Sample s;
        if (ctx.spans.isEmpty()) {
            s = new Sample(Instant.now().toString(), ctx.question, ctx.answer, totalMs,
                    false, null, null, null, null,
                    0, List.of(), ctx.safetyNet, ok, error);
            // 2026-09-25: added at explicit user request — the "no tool called" case (the
            // model answering from its own memory instead of consulting a database/document
            // tool, the single most-diagnosed failure mode this whole project session) used
            // to print NOTHING here at all; the only way to notice it happened was the
            // ABSENCE of the tool-timing line below, which meant grepping the log and
            // reasoning "if I don't see an AGENT-LATENCY line, that means no tool ran" —
            // not something anyone should have to reverse-engineer from a log file. This is
            // now unconditional: every single question prints exactly one clear summary line
            // stating what happened and why, whether it succeeded, failed, or timed out.
            logger.info("[AGENT-SUMMARY] question=\"{}\" totalMs={} outcome={} tool=NONE "
                    + "(model answered directly from its own knowledge — no database or "
                    + "document tool was called for this question){}{}",
                    ctx.question, totalMs, ok ? "OK" : "FAILED",
                    (error != null ? " error=\"" + error + "\"" : ""),
                    ctx.safetyNet ? " SAFETY-NET-FIRED" : "");
        } else {
            long firstStart = Long.MAX_VALUE, lastEnd = Long.MIN_VALUE, sum = 0;
            for (long[] sp : ctx.spans) {
                firstStart = Math.min(firstStart, sp[0]);
                lastEnd = Math.max(lastEnd, sp[1]);
                sum += Math.max(0, sp[1] - sp[0]);
            }
            long pick = Math.max(0, firstStart - ctx.startMs);
            long phrase = Math.max(0, endMs - lastEnd);
            long span = Math.max(0, lastEnd - firstStart);
            // Inter-tool model time: the part of the tool window not spent inside a tool.
            long gap = Math.max(0, span - sum);
            s = new Sample(Instant.now().toString(), ctx.question, ctx.answer, totalMs,
                    true, pick, sum, gap, phrase,
                    ctx.spans.size(), List.copyOf(ctx.tools), ctx.safetyNet, ok, error);

            // The thread is logged deliberately: the whole leg split depends on tools running
            // on the request thread. If this ever shows a different thread from the one that
            // called begin(), the split is not trustworthy — see orphanedToolHits.
            boolean sameThread = ctx.threadName.equals(Thread.currentThread().getName());
            logger.info("[AGENT-LATENCY] total={}ms pick={}ms mcpDb={}ms gap={}ms phrase={}ms "
                    + "tools={} thread={}{}{}", totalMs, pick, sum, gap, phrase, ctx.tools,
                    ctx.threadName,
                    sameThread ? "" : " THREAD-CHANGED(now=" + Thread.currentThread().getName() + ")",
                    ctx.safetyNet ? " SAFETY-NET" : "");
            // Same [AGENT-SUMMARY] line as the no-tool branch above, so both cases can be
            // found with the SAME grep pattern instead of needing to know which branch fired.
            logger.info("[AGENT-SUMMARY] question=\"{}\" totalMs={} outcome={} tool={}{}{}",
                    ctx.question, totalMs, ok ? "OK" : "FAILED", ctx.tools,
                    (error != null ? " error=\"" + error + "\"" : ""),
                    ctx.safetyNet ? " SAFETY-NET-FIRED" : "");
        }

        synchronized (ring) {
            if (ring.size() >= RING_SIZE) ring.removeFirst();
            ring.addLast(s);
        }

        // Flush the tool-invocation rows LAST — after totalMs/legs above are already computed
        // from the captured timestamps, so this insert cannot inflate any reported leg.
        if (!ctx.invocationRows.isEmpty()) {
            int written = toolInvocationRepository.recordAll(ctx.invocationRows);
            if (written < ctx.invocationRows.size()) {
                logger.debug("[TOOL-LOG] wrote {}/{} invocation row(s) for this request",
                        written, ctx.invocationRows.size());
            }
        }
    }

    // ------------------------------------------------------------------ readers

    /** Most recent first. */
    public List<Sample> recent() {
        synchronized (ring) {
            List<Sample> out = new ArrayList<>(ring);
            Collections.reverse(out);
            return out;
        }
    }

    /** Cumulative since process start — for the Phase 1 metric sampler's medium tier. */
    public long totalRequestsCumulative() { return totalRequests.get(); }

    /** Cumulative since process start — for the Phase 1 metric sampler's medium tier. */
    public long safetyNetFiresCumulative() { return safetyNetFires.get(); }

    public Map<String, Object> summary() {
        List<Sample> all;
        synchronized (ring) {
            all = new ArrayList<>(ring);
        }

        Map<String, Object> m = new LinkedHashMap<>();
        m.put("windowSize", RING_SIZE);
        m.put("samples", all.size());
        m.put("orphanedToolHits", orphanedToolHits.get());
        // False means at least one tool ran off the request thread, so leg values in this
        // window may be understated. Surfaced so a tile can caveat rather than mislead.
        m.put("toolTimingReliable", orphanedToolHits.get() == 0);

        if (all.isEmpty()) {
            m.put("note", "No questions asked yet — ask the Operations Assistant to populate this.");
            return m;
        }

        List<Long> totals = new ArrayList<>();
        List<Long> picks = new ArrayList<>(), mcps = new ArrayList<>(), phrases = new ArrayList<>();
        int withTools = 0, safety = 0, failed = 0;
        for (Sample s : all) {
            totals.add(s.totalMs());
            if (s.toolInvoked()) {
                withTools++;
                picks.add(s.pickMs());
                mcps.add(s.mcpDbMs());
                phrases.add(s.phraseMs());
            }
            if (s.safetyNet()) safety++;
            if (!s.ok()) failed++;
        }

        m.put("totalMs", stats(totals));
        m.put("toolInvokedCount", withTools);
        m.put("noToolCount", all.size() - withTools);
        m.put("safetyNetCount", safety);
        m.put("failedCount", failed);
        if (withTools > 0) {
            m.put("pickMs", stats(picks));
            m.put("mcpDbMs", stats(mcps));
            m.put("phraseMs", stats(phrases));
        }
        return m;
    }

    /** p50/p95/max/avg over a small sample set. */
    private static Map<String, Object> stats(List<Long> v) {
        Map<String, Object> m = new LinkedHashMap<>();
        if (v.isEmpty()) return m;
        List<Long> s = new ArrayList<>(v);
        Collections.sort(s);
        long sum = 0;
        for (long x : s) sum += x;
        m.put("p50", s.get(Math.min(s.size() - 1, (int) Math.floor(0.50 * s.size()))));
        m.put("p95", s.get(Math.min(s.size() - 1, (int) Math.floor(0.95 * s.size()))));
        m.put("max", s.get(s.size() - 1));
        m.put("avg", Math.round((double) sum / s.size()));
        return m;
    }
}
