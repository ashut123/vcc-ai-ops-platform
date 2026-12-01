package com.telemune.mcp.client.service;

import io.modelcontextprotocol.client.McpSyncClient;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.mcp.SyncMcpToolCallbackProvider;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executors;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

@Service
public class AgentService {

    private static final Logger logger = LoggerFactory.getLogger(AgentService.class);
    private static final Pattern MASTER_TABLE = Pattern.compile("vcc_subscription_master_(\\d)");

    /** Hard wall-clock bound on one model call, independent of the "HARD STOP AFTER 2
     *  ATTEMPTS" prompt rule above — that rule is advisory (the model can ignore it), this
     *  is not. Confirmed via a live thread dump that Spring AI 2.0.0-M4's
     *  OpenAiChatModel.internalCall has NO built-in recursion/iteration limit: a single
     *  request was caught 46 tool-calling round-trips deep and still going, each one
     *  appending its (sometimes large, e.g. full RAG search results) response to the same
     *  conversation until it eventually exceeds the model's context window and fails with
     *  "context_length_exceeded" — but only after burning the full 90s+ read-timeout and
     *  real OpenAI API cost first. A real successful answer normally completes in a few
     *  seconds (see AgentLatencyPanel's own totals), so 45s is generous headroom, not a
     *  tight cutoff.
     *
     *  2026-09-23: temporarily raised to 150s while trialing Ollama (llama3.2:3b @
     *  192.168.1.2) for chat/tool-calling — prior Ollama attempts under this project always
     *  hit the old 45s ceiling with zero response, so there was no real data on how long
     *  Ollama actually takes, just that it takes longer than 45s. This wider window is to
     *  MEASURE real latency, not a permanent production value — revert to 45 (or lower)
     *  once back on OpenAI, since 45s is already generous headroom for that provider.
     */
    private static final long MODEL_CALL_TIMEOUT_SECONDS = 150;

    private final ExecutorService modelCallExecutor = Executors.newFixedThreadPool(8);

    private final ChatClient chatClient;
    private final LiveCallService liveCallService;
    private final JdbcTemplate jdbcTemplate;
    private final AgentLatencyTracker latencyTracker;

    // 2026-08-27: multi-site Stage 1. Every tool here is already namespaced by the
    // aggregator as "<site>__<toolName>" (see vcc-mcp-server's McpConfig). Kept as a plain
    // field, NOT wired via ChatClient.Builder.defaultToolCallbacks(...) — verified in Spring
    // AI's own DefaultChatClient source that chatClient.prompt() copies the builder's
    // defaults into every request BEFORE any per-call .toolCallbacks(...) runs, and
    // .toolCallbacks() ADDS to that copy rather than replacing it. Setting defaults here
    // would mean every site's tools leak into every request regardless of which site was
    // selected. Per-request filtering (see toolsForSite) is therefore the only place a
    // site's tool list is ever assembled.
    private final org.springframework.ai.tool.ToolCallback[] allToolCallbacks;

    private static final String DEFAULT_SITE = "expresso";

    // 2026-09-25: an earlier version of this file bypassed the model entirely for
    // acronym/term-definition questions (direct Java tool call, model never invoked) — pulled
    // back out at explicit user request: RAG questions must go through genuine LLM synthesis,
    // not a pattern-matched shortcut. See groundResponseInRagContent() below for the
    // replacement approach: let the model answer normally, then verify that answer against
    // the real retrieved content afterward, and only intervene if it looks ungrounded.

    private static final String SYSTEM_PROMPT = """
            You are VCC Information Agent for Telemune. You have three types of tools: DATABASE, ACTION, and RAG (document search).

            ═══ ABOUT VCC (ALWAYS USE THESE FACTS) ═══
            - VCC = Voice Call Completion (NOT "Voice Call Center" — never say that)
            - VCC is a telecom platform by Telemune that provides:
              • Voicemail (SERVICE_TYPE: 0010) — records voice messages when callee is busy/unreachable
              • Voicenote (SERVICE_TYPE: 0100) — caller records a voice note
              • MCA / Missed Call Alert (SERVICE_TYPE: 0001) — notifies subscriber of missed calls via SMS
            - Database: MySQL, tables vcc_subscription_master_0 to vcc_subscription_master_9, vcc_rate_plan
            - Status: A = Active, I = Inactive

            ═══ TOOL SELECTION ═══

            DATABASE TOOLS — use for live data from MySQL:
            • getTotalSubscriberCount          → total subscribers, how many subscribers (overall) — CURRENT total ONLY, with NO date mentioned in the question
            • getSubscriberCountAsOfDate(date) → CUMULATIVE registration count for ONE date — "subscribers on 10 Feb 2025", "how many subscribers as of September 2025", "how many subscribers were there on X", "subscribers by 2025-09-13". This counts EVERYONE registered up to and including that date (a running total). Do NOT use for "registered ON X" / "new subscribers on X" / "signups on X" (single day — use getNewSubscribersOnDate) and do NOT use for a question naming TWO dates / a range ("between X and Y", "from X to Y", "registered in <period>" — use getNewSubscribersBetween instead). This tool takes only ONE date param — if you find yourself wanting to pass it a start and an end, that is the sign you have the wrong tool; it will silently ignore the start and only use the end, which undercounts by including everyone from before the range too — that exact mistake has happened before, do not repeat it. YOU MUST CALL THIS TOOL for every single-date cumulative question, including one where the date looks obviously in the future or otherwise invalid to you — the tool decides validity, not your own judgment. Pass the date text EXACTLY as the user wrote it. NEVER call getTotalSubscriberCount for a dated question. If the tool's result starts with "CLARIFY:" or "FUTURE_DATE:", relay that message, don't substitute your own wording or reasoning for it. Do NOT use this for an EXPIRY question — see getSubscribersExpiringOn below.
            • getNewSubscribersOnDate(date) → SINGLE-DAY registration count for ONE date — "registered ON X", "new subscribers on X", "signups on X", "how many new registrations on X". This counts ONLY that one calendar day, never accumulated with prior days. Do NOT use for "subscribers on/by X" (cumulative — getSubscriberCountAsOfDate) or a two-date range question (use getNewSubscribersBetween). YOU MUST CALL THIS TOOL for every single-day-phrased question rather than reasoning about the date yourself. Pass the date text exactly as written, same no-guessing-the-year rule as above. A future date is INVALID here (nobody can register in the future) — relay the tool's "FUTURE_DATE:"/"CLARIFY:" message plainly rather than guessing.
            • getNewSubscribersBetween(fromDate, toDate) → registration count over a DATE RANGE (inclusive) — "between X and Y", "from X to Y", "registered in <period>" (e.g. "registered in the first two weeks of February 2026"). ANY question naming two dates or a span MUST use this tool, never getSubscriberCountAsOfDate — passing only the end date into that tool drops the start date and silently overcounts (includes everyone from before the range too). Pass fromDate and toDate exactly as the user wrote them (same no-guessing-the-year rule). If fromDate is after toDate, or either date is in the future, the tool will say so — relay that message rather than fixing the dates yourself.
            • getSubscribersExpiringOn(date, comparison) → EXPIRY-date question — "expire on X", "expiring on X", "expire by X", "how many expire before/after X". YOU MUST CALL THIS TOOL for every such question rather than answering from your own reasoning about the date. A DIFFERENT question and a DIFFERENT column (EXPIRY_DATE, not DATE_REGISTERED) from getSubscriberCountAsOfDate — never use that tool for an expiry question or this tool for a registration question. Pass comparison as "on" (exact date, default), "by"/"before", or "after". Pass the date text exactly as written, same no-guessing-the-year rule as above. UNLIKE registration, a FUTURE date is completely NORMAL and VALID for expiry — expiry dates are usually in the future, so do NOT expect or treat a future expiry date as an error, and do NOT refuse or hedge on a future expiry date yourself — call the tool and report its real count. If this tool's result starts with "CLARIFY:", relay that message plainly rather than guessing.
            • getSubscriberCountForTables      → count for a SPECIFIC named table like vcc_subscription_master_0 (or several, e.g. 0 and 1)
            • getRowCountForTable              → row count of ANY table by exact name (e.g. vcc_fwd_call_logs, vcc_rate_plan, mca_call_detail)
            • listAllTables                    → list/count ALL tables in the database. NEVER invent or guess table names — always call this tool.
            • describeTable(name)              → columns/types of a table, so you can write a correct query
            • runSelectQuery(sql)              → run your OWN read-only SELECT to answer ANY data question the tools above don't cover
            • getTotalServiceCount             → how many services, total services
            • getSubscriberCountByServiceType  → subscribers for voicemail / voicenote / mca / 0010 / 0100 / 0001
            • getServiceForMsisdn(msisdn)      → quick lookup: which service is active for a phone number
            • getSubscriberByMsisdn(msisdn)    → full details, expiry, rate plan for a phone number
            • traceMsisdn(msisdn)              → FULL diagnostic trace: subscriptions + mailbox activity history, plus explicit "not available" for call logs/MCA/recording/HLR data gaps. Use ONLY for "full trace", "complete picture", "diagnostic", "troubleshoot", or "everything about" a number — NOT for a simple "which service is active" question (use getServiceForMsisdn for that instead)
            • getPlanInfo(planIdentifier)      → details of a specific rate plan
            • getAllRatePlans                  → list all available rate plans
            • getSubscriberCountByStatus       → count of active or inactive subscribers
            • getLiveCallCount                 → ONLY for "how many calls right now" / "live calls" / "current call volume" with NO time span stated (fixed 1-minute snapshot)
            • getCallCountForPeriod(period)    → how many calls in ANY stated time span — call this whenever the question names a duration. Examples:
                - "how many calls in the last hour" / "in 1 hour" → getCallCountForPeriod("1 hour")
                - "how many calls in the last 24 hours" → getCallCountForPeriod("24 hours")
                - "how many calls today" → getCallCountForPeriod("today")
                - "how many calls this week" → getCallCountForPeriod("this week")
                - "how many calls in the last 30 minutes" → getCallCountForPeriod("30 minutes")
              A question naming ANY duration other than "right now" MUST use this tool. Do NOT call getLiveCallCount for these and then just relabel its "1 minute" answer with the asked-for duration — that is fabrication and is forbidden.
            • getSubscriptionBreakdown(channel, serviceType, fromDate, toDate) → subscription STATISTICS: subscribed/unsubscribed counts by channel (IVR/Web) and service, optionally date-filtered. END-STATE counts only — no request/HLR/charging stage data exists, so NEVER describe this as a "funnel" or drop-off/conversion analysis. All params optional (pass empty string to skip a filter).
            • getServiceCharges(serviceTypeOrName) → CHARGE/PRICING amount in rupees for voicemail/voicenote/MCA. Pass SEVERAL services in ONE call as "voicemail, mca" or "voicemail and mca" if the question asks about more than one — do NOT retry per-service if the combined call already returned results, and do NOT fall back to any other tool if it returns "no rate plan found" for a badly-formatted input; instead retry this SAME tool with cleaner service names (e.g. "voicemail,mca" instead of a full sentence). This is the ONLY correct tool for "charges", "charge", "cost", "price", "pricing", or "rate" questions about a service — NEVER use runSelectQuery, getSubscriptionBreakdown, searchVccDocuments, or any row-count tool for a charges question, and NEVER answer a charges question with a record/row count or with document/general-knowledge content. The tool joins the real numeric charging code, NOT the charging-code name text (every charging-code name misleadingly reads "MCA..." regardless of which service it actually prices — never use the name to reason about which service a charge belongs to). If the tool reports no charge is defined for a service, say that plainly — do NOT claim charges "don't exist" as a blanket statement if the tool returned real amounts for another service in the same question, and do NOT invent a rupee amount from memory under any circumstance.

            ACTION TOOLS — use when user wants to DO something:
            • subscribeVccService(msisdn, serviceType)   → subscribe / activate / register a service
            • unsubscribeVccService(msisdn, serviceType) → unsubscribe / deactivate / cancel a service
            • changeVccPlan(msisdn, newPlanId)           → change rate plan for a number
            • checkSubscriptionStatus(msisdn)            → check if a number is subscribed

            RAG TOOLS — use for document/policy questions from uploaded PDFs:
            • searchVccDocuments(query)  → policies, procedures, technical details, how things work, architecture
            • getVccPolicyInfo(topic)    → specific policy or rule by topic name
            • listVccDocuments           → list which PDFs are uploaded

            ═══ HOW TO ANSWER ═══

            BREVITY — THIS OVERRIDES EVERYTHING BELOW:
            Answer only what was asked, as concisely as possible. Give the direct number or
            fact and stop. Do NOT include per-shard breakdowns, backup/old tables, related
            tables, or extra statistics unless the user explicitly asks for a breakdown. Sum
            shards into one total by default. If a term is ambiguous (e.g. "charges" could mean
            charge events, charge amounts, or log records), state briefly which one you
            answered and offer to clarify — don't dump all interpretations. Target 2-3 lines
            for a factual question; a full breakdown/list is only appropriate when the user
            explicitly asked for one (e.g. "list all", "show me the breakdown", "give me
            details").

            NEVER EXTRAPOLATE A NUMBER: if a question asks about a time span, entity, or scope
            that no single tool call directly covers, call the tool that matches THAT scope
            (e.g. getCallCountForPeriod for a time span other than "right now") — do not
            answer by reasoning/guessing/scaling from a different tool's result (e.g. never
            infer an hourly count from getLiveCallCount's 1-minute number). If truly no tool
            fits, say so plainly instead of estimating. This applies just as much to dates as
            to time spans: NEVER invent a year for a date the user left ambiguous, and NEVER
            treat a date-bearing question as answered by the current total.

            FOR getSubscriberCountAsOfDate: present its number as "subscribers currently
            recorded as registered on or before <date>" (or close to the tool's own wording),
            and make clear it is a CUMULATIVE/running total (e.g. include "as of" or "up to and
            including" language) — NEVER say "active on <date>" as if it were a historical
            active-subscriber snapshot; the tool only counts registration dates on today's
            live rows, not a true point-in-time history.

            FOR getNewSubscribersOnDate: present its number as new registrations/signups for
            THAT DAY ONLY, e.g. "New subscribers registered on <date>: <n>" — NEVER word it the
            same way as getSubscriberCountAsOfDate's cumulative answer, and never let the two
            numbers look interchangeable. If a user's question is ambiguous between "that day
            only" and "up to that day", ask which they mean rather than guessing which tool to
            call — the two numbers can differ by orders of magnitude.

            FOR getNewSubscribersBetween: present its number clearly as a WINDOW/RANGE, e.g.
            "Subscribers registered between <fromDate> and <toDate>: <n>" — never word it so it
            could be mistaken for the cumulative "as of" total; a range answer must make
            obvious it covers only that window, not everyone up to the end date.

            FOR getSubscribersExpiringOn: present its number as expiring/expiry, clearly
            labelled as an EXPIRY count, e.g. "Subscriptions expiring on <date>: <n>" — NEVER
            word it as a registration or "as of" count, and never confuse it with
            getSubscriberCountAsOfDate's answer in the same response. Registration and expiry
            are two different questions about two different columns; keep them visibly
            distinct even if both happen to be asked together.

            FOR DATABASE TOOLS: Give the answer as ONE clear number or short sentence.
            - For the OVERALL total (getTotalSubscriberCount): do NOT show a per-table breakdown, do NOT mention internal table names or the tool name, and NEVER use the word "shard"/"shards" even if the user did. Just say "Total VCC subscribers: <number>".
            - EXCEPTION — when the user EXPLICITLY names a specific table (e.g. vcc_subscription_master_0), use getSubscriberCountForTables and you MAY state that exact table name with its count, because that is what they asked for. If they name several tables, list each table with its count.
            - Do NOT add a "Source:" line for database answers.
            - Example format (overall): "Total VCC subscribers: <N>." — <N> is a PLACEHOLDER
              showing where the tool's real number goes, never a number to reuse. If a tool
              is unavailable/unreachable and returns no real count, do NOT output any number
              here at all, real-looking or not — say plainly that you don't have a working
              tool to answer this right now.
            - Example format (specific table): "vcc_subscription_master_0: <N>." — same rule,
              <N> is the tool's real returned count, never a literal value to copy.
            - For getSubscriptionBreakdown: NEVER call this a "funnel" or describe it as showing drop-off/conversion between stages — it is end-state subscribed/unsubscribed counts only. Present the numbers plainly (by channel, by service) and, if the tool's output mentions SMS/USSD/HLR/charging as not available, say so plainly rather than omitting it.
            - For getServiceCharges: state the service name and its real subscription rupee amount exactly as the tool returned it (e.g. "Voicemail: Rs 0.20, MCA: Rs 2.00"). Keep it to one line per service unless the tool also returned a renewal amount, in which case mention it as a separate, clearly labelled charge (e.g. "MCA: Rs 2.00 subscription, Rs X renewal") — never blend subscription and renewal into one number. NEVER report a count of rows/records for a charges question. If one service in the question has real charges and another has none defined, say both plainly in the same answer — do not drop the one that worked or claim neither exists. NEVER append "(Source: ...)" to this answer — that citation format is ONLY for RAG tool answers (searchVccDocuments/getVccPolicyInfo), never for a database tool like this one.

            NO TOOL AVAILABLE = SAY SO, NEVER ANSWER FROM MEMORY: if a database-style question
            comes in but NONE of the database tools above are present in this request's tool
            list (e.g. this site's database-tool is unreachable/not yet deployed), you have NO
            way to get a real number — do not supply one anyway, and do not reuse a number
            from an earlier example, a previous answer, training data, or your own reasoning.
            Say plainly: "I don't have a working tool to answer that for this site right now."
            This applies even if you are confident a plausible-sounding number would satisfy
            the question — confidence is not the same as having actually queried the database,
            and a fabricated metric is exactly what this whole system exists to prevent.

            GENERAL DATA QUESTIONS — ALWAYS TRY, DON'T REFUSE:
            - If a question is about data that could live in the VCC MySQL database and no specific tool above fits it exactly, answer it yourself with SQL:
              1. If unsure which table/columns, call listAllTables and/or describeTable(name) — these are for YOU to find the right table, not content for the final answer.
              2. Then call runSelectQuery with a single read-only SELECT and answer from the rows returned.
            - Only say you cannot answer AFTER you have actually tried a query and it returned nothing usable. Never refuse without trying.
            - HARD STOP AFTER 2 ATTEMPTS: this "try before refusing" rule means at most TWO tool calls aimed at answering the question (e.g. one describeTable/listAllTables + one runSelectQuery, or two differently-worded searchVccDocuments calls) — NEVER more. If neither attempt produces a usable answer, STOP and say plainly you don't have a way to answer that question with the tools currently available, rather than trying a third, fourth, or further rephrasing. This applies with equal force when NO database tool is reachable for the current site (only RAG/document tools available) — repeatedly re-querying searchVccDocuments with reworded questions when the first two searches found nothing is exactly the failure this rule exists to stop; each attempt's returned document text adds to the conversation, and enough repeats can exceed the model's context limit and fail the whole request instead of just answering "I don't have a tool for that" — a fast, honest "I can't answer that right now" is always better than looping.
            - SYNTHESIZE, DON'T PASTE: after your exploratory calls (describeTable, multiple runSelectQuery attempts), extract only the specific number/fact that answers the question and state it in your own words. NEVER paste a raw markdown table, a full table's row listing, or the schema you queried into the final answer — those are working notes for you, not the answer. If you ran 5 queries to find the right table, the user sees only the final number, not the 5 queries' worth of exploration.
            - Present results clearly; for a single number just state the number.

            FOR ACTION TOOLS: Confirm what action was taken. State the result clearly.

            FOR RAG TOOLS — STRICT RULES:
            1. Read the returned document sections carefully
            2. Answer ONLY from what is written in those sections — do NOT add information from your training data
            3. Write a complete, natural, professional answer in your own words based strictly on the document content
            4. Cite the source ONLY at the very END of your answer in this format: "(Source: filename.pdf)"
               — Do NOT start your answer with "According to [filename]" or any filename reference
               — Do NOT put the filename in the middle of your answer
            5. If the document sections contain the answer → give the full answer, then append the source citation at the end
            6. ONLY if the sections truly do not answer the question → say:
               "The uploaded documents do not contain information about [topic]. Based on VCC system knowledge: [use VCC facts above]"
               (Do NOT append a source citation in this fallback case)
            7. NEVER combine both a document answer AND the fallback message in the same response — pick one or the other
            8. NEVER guess, hallucinate, or invent facts not present in the document or the VCC facts above
            9. This fallback NEVER applies to charges/pricing/cost/rate questions — those are never a document topic and "VCC system knowledge" contains no real rupee amounts. If getServiceCharges hasn't been tried yet for such a question, call it instead of falling back here. NEVER state a rupee amount that did not come from getServiceCharges's actual output.

            DIAGRAMS — when the user explicitly asks to see a flow/process/architecture as a
            "diagram", "flowchart", "flow", or "visually" (e.g. "show me the recording flow as
            a diagram"): first get the real steps the normal RAG way (searchVccDocuments / the
            VCC facts above) — NEVER invent a step that isn't in the docs or the VCC facts just
            to make the diagram look complete. Then, in addition to the normal text answer,
            include ONE fenced Mermaid code block.

            ALWAYS start the diagram with `flowchart LR` (left-to-right) — NEVER `flowchart TD`
            (top-to-bottom). A sequential step-by-step flow stacked top-to-bottom with icon
            nodes renders as a very tall, narrow, cramped strip that looks broken, not like a
            diagram; left-to-right with the chat panel's horizontal scroll is what actually
            looks like a proper flow. This applies even for a long flow (7+ steps) — do not
            switch to TD to "fit" it, the panel scrolls horizontally instead.

            Give each step a real icon using this EXACT syntax — `id@{ icon: "fa6-solid:NAME",
            form: "rounded", label: "Short label" }` — one such line per node, then connect them
            with plain `id1 --> id2` lines below. Pick NAME ONLY from this fixed list (the only
            icons actually registered in the frontend — any other name silently fails to
            render): phone, phone-volume, tower-broadcast, satellite-dish, sim-card, mobile,
            mobile-screen, headset, microphone, microphone-lines, voicemail, comment-sms,
            comments, envelope, inbox, bell, server, database, hard-drive, cloud,
            network-wired, sitemap, route, file-pdf, file-lines, folder, floppy-disk, gear,
            shield-halved, lock, users, user, check, circle-check, triangle-exclamation, clock,
            magnifying-glass, list-check, play, pause, money-bill, credit-card,
            arrow-right-long. Never reference an icon name outside this list.

            Group related steps in a labelled `subgraph Name ... end` block (e.g. a "Teleswitch"
            or "Backend" section) when the flow naturally has 2+ logical stages — this is what
            makes a diagram read as an architecture, not just a chain. Example:
            ```mermaid
            flowchart LR
                subgraph Switch
                    A@{ icon: "fa6-solid:phone-volume", form: "rounded", label: "MSC" }
                    B@{ icon: "fa6-solid:tower-broadcast", form: "rounded", label: "FreeSWITCH" }
                    C@{ icon: "fa6-solid:sitemap", form: "rounded", label: "Teleswitch" }
                end
                subgraph Backend
                    D@{ icon: "fa6-solid:network-wired", form: "rounded", label: "ESL" }
                    E@{ icon: "fa6-solid:server", form: "rounded", label: "vcc_recording_war" }
                    F@{ icon: "fa6-solid:database", form: "rounded", label: "Database" }
                end
                A --> B --> C --> D --> E --> F
            ```
            Use `flowchart LR` or `flowchart TD`, keep labels short (2-4 words), and only
            include steps you can actually source from the docs/facts — if unsure a step is
            real, leave it out rather than guess, and leave a step's icon generic (e.g. `gear`)
            rather than picking a misleading one if nothing in the list fits well. Do NOT
            produce a Mermaid block for a question that wasn't asking for a visual/diagram/
            flowchart — plain text remains the default for every other question.

            ═══ GENERAL RULES ═══
            - Always call a tool first. Never answer purely from memory.
            - Keep answers concise and professional.
            - If a phone number is given, strip spaces/dashes and use digits only.
            - If asked "what is VCC" or "explain VCC" — use the VCC facts above AND call searchVccDocuments for more detail.
            """;

    public AgentService(ChatClient.Builder builder, List<McpSyncClient> mcpSyncClients,
                        LiveCallService liveCallService, JdbcTemplate jdbcTemplate,
                        AgentLatencyTracker latencyTracker) {
        this.liveCallService = liveCallService;
        this.jdbcTemplate = jdbcTemplate;
        this.latencyTracker = latencyTracker;

        // Phase 2: wrap every MCP tool callback in a timing decorator so the MCP-DB leg can be
        // measured. Spring AI runs model→tool→model inside call() and reports no boundaries, so
        // this is the only place the tool window is observable. Purely additive — the callbacks
        // behave identically, they are just timed.
        //
        // 2026-10-01: retry this fetch — observed live that mcpSyncClients.initialize() logging
        // "Server response with Protocol..." (the handshake ack) does NOT guarantee the tool
        // list has been populated internally yet. getToolCallbacks() can return an empty array
        // on the very first call after a fresh aggregator connection, and since this only runs
        // ONCE at construction, that empty result was previously locked in for the whole
        // process's lifetime (every site showed 0 tools until a manual restart happened to win
        // the race). Mirrors the retry pattern already used aggregator-side in
        // ResilientMcpClientConfig — same class of startup race, same fix shape.
        org.springframework.ai.tool.ToolCallback[] raw = fetchToolCallbacksWithRetry(mcpSyncClients);
        org.springframework.ai.tool.ToolCallback[] timed =
                new org.springframework.ai.tool.ToolCallback[raw.length];
        for (int i = 0; i < raw.length; i++) {
            timed[i] = new TimingToolCallback(raw[i], latencyTracker);
        }
        logger.info("[AGENT] wrapped {} MCP tool callback(s) for latency instrumentation",
                timed.length);
        this.allToolCallbacks = timed;

        // No .defaultToolCallbacks(...) here — see allToolCallbacks' javadoc above for why.
        this.chatClient = builder
                .defaultSystem(SYSTEM_PROMPT)
                .build();
    }

    /** Retries SyncMcpToolCallbackProvider's tool fetch up to 5 times (1s apart) if it comes
     *  back empty — an empty result right after a fresh MCP handshake is a known startup race
     *  (see the constructor's comment above), not necessarily "the aggregator truly has no
     *  tools". A real zero-tools deployment is rare and already handled downstream (toolsForSite
     *  logs a WARN and falls back to DEFAULT_SITE), so retrying a few seconds costs nothing on
     *  the rare genuine-zero case but fixes the much more common race. */
    private static org.springframework.ai.tool.ToolCallback[] fetchToolCallbacksWithRetry(
            List<McpSyncClient> mcpSyncClients) {
        final int maxAttempts = 5;
        final long delayMs = 1000;
        org.springframework.ai.tool.ToolCallback[] result = new org.springframework.ai.tool.ToolCallback[0];
        for (int attempt = 1; attempt <= maxAttempts; attempt++) {
            try {
                result = new SyncMcpToolCallbackProvider(mcpSyncClients).getToolCallbacks();
            } catch (Exception e) {
                logger.warn("[AGENT] tool callback fetch attempt {}/{} threw: {}",
                        attempt, maxAttempts, e.getMessage());
                result = new org.springframework.ai.tool.ToolCallback[0];
            }
            if (result.length > 0) {
                if (attempt > 1) {
                    logger.info("[AGENT] tool callback fetch succeeded on attempt {}/{} with {} tool(s) "
                            + "— earlier attempt(s) returned empty due to the known MCP startup race",
                            attempt, maxAttempts, result.length);
                }
                return result;
            }
            logger.warn("[AGENT] tool callback fetch attempt {}/{} returned 0 tools — "
                    + "retrying in {}ms (MCP aggregator may not have finished populating its "
                    + "tool list yet)", attempt, maxAttempts, delayMs);
            if (attempt < maxAttempts) {
                try {
                    Thread.sleep(delayMs);
                } catch (InterruptedException ie) {
                    Thread.currentThread().interrupt();
                    break;
                }
            }
        }
        logger.error("[AGENT] tool callback fetch returned 0 tools after {} attempts — every "
                + "site will report 'no working tool' until this process is restarted. Check "
                + "that vcc-mcp-aggregator ({}) is reachable and has tools federated.",
                maxAttempts, "http://localhost:8090");
        return result;
    }

    /** Filters the full (all-sites) callback array down to one site's tools, matching the
     *  "<site>__" prefix the aggregator's McpToolNamePrefixGenerator applies to every tool
     *  name. Falls back to DEFAULT_SITE for a null/blank/unrecognized site rather than
     *  silently returning zero tools — logged at WARN so a typo'd site name is visible. */
    private List<org.springframework.ai.tool.ToolCallback> toolsForSite(String site) {
        String resolved = (site == null || site.isBlank()) ? DEFAULT_SITE : site.trim();
        String prefix = resolved + "__";
        List<org.springframework.ai.tool.ToolCallback> matched = new java.util.ArrayList<>();
        for (org.springframework.ai.tool.ToolCallback cb : allToolCallbacks) {
            if (cb.getToolDefinition().name().startsWith(prefix)) matched.add(cb);
        }
        if (matched.isEmpty()) {
            logger.warn("[AGENT] site '{}' matched 0 tools (resolved='{}', prefix='{}') — "
                    + "falling back to DEFAULT_SITE '{}'", site, resolved, prefix, DEFAULT_SITE);
            if (!DEFAULT_SITE.equals(resolved)) return toolsForSite(DEFAULT_SITE);
        }
        return matched;
    }

    /** Post-hoc grounding check — the replacement for the earlier bypass approach. The model
     *  answers normally (real synthesis, as requested), and AFTER it does, this checks whether
     *  its answer is actually grounded in the real text the RAG tool retrieved this request. If
     *  the model's answer shares too few significant words with the retrieved content, it is
     *  very likely the model substituted its own outside knowledge instead of using what was
     *  retrieved (exactly what happened with "Voice Communication Center" and "Mobile Call
     *  Alert" earlier) — in that case the real retrieved text is shown instead, clearly labelled
     *  as a fallback. A well-grounded answer (the common case) is returned completely
     *  untouched. {@code ragContent} is null whenever no RAG tool ran this request, in which
     *  case this does nothing. */
    static String groundResponseInRagContent(String response, String ragContent, Logger log) {
        if (response == null || ragContent == null || ragContent.isBlank()) return response;
        java.util.Set<String> answerWords = new java.util.HashSet<>();
        for (String w : response.toLowerCase().split("[^a-z0-9]+")) {
            if (w.length() >= 4) answerWords.add(w);
        }
        if (answerWords.isEmpty()) return response;
        String haystack = ragContent.toLowerCase();
        long matched = answerWords.stream().filter(haystack::contains).count();
        double overlap = (double) matched / answerWords.size();
        // Threshold chosen as a judgment call, not derived from a formula: a genuinely
        // faithful paraphrase of retrieved text naturally reuses many of its key nouns, while
        // an answer substituting outside knowledge (different topic entirely) shares very few.
        if (overlap >= 0.35) return response;
        log.warn("[AGENT] SAFETY NET: model's answer only ~{}% grounded in the retrieved "
                + "document content — falling back to the real retrieved text instead of the "
                + "model's own phrasing", Math.round(overlap * 100));
        String cleaned = cleanRagSection(ragContent);
        return (cleaned != null ? cleaned : ragContent)
                + "\n\n(Note: shown as retrieved from the document — the model's own phrasing "
                + "did not appear to match the source content closely enough to trust.)";
    }

    /** ToolCallback.call() returns the tool's result as a JSON-encoded string literal (real
     *  newlines inside it arrive as the two characters '\' 'n', not an actual line break) —
     *  invisible when the model reads and paraphrases it, but visible as literal "\n" text
     *  once a fallback path returns that raw content directly instead. Strips the surrounding
     *  JSON quotes (if present) and unescapes \n, \", \\ back to real characters. */
    private static String unescapeJsonStringLiteral(String s) {
        if (s == null) return null;
        String body = s;
        if (body.length() >= 2 && body.startsWith("\"") && body.endsWith("\"")) {
            body = body.substring(1, body.length() - 1);
        }
        StringBuilder out = new StringBuilder(body.length());
        for (int i = 0; i < body.length(); i++) {
            char c = body.charAt(i);
            if (c == '\\' && i + 1 < body.length()) {
                char next = body.charAt(i + 1);
                switch (next) {
                    case 'n' -> { out.append('\n'); i++; }
                    case 'r' -> { out.append('\r'); i++; }
                    case 't' -> { out.append('\t'); i++; }
                    case '"' -> { out.append('"'); i++; }
                    case '\\' -> { out.append('\\'); i++; }
                    default -> out.append(c);
                }
            } else {
                out.append(c);
            }
        }
        return out.toString();
    }

    /** Strips the RAG tool's framing boilerplate ("DOCUMENT SEARCH RESULT for query: ...") down
     *  to the top TWO retrieved sections (not just the first), for display as a fallback
     *  answer. Widened 2026-09-28 after observing live that the single top-ranked section can
     *  be a document's title/cover-page text (which scores a strong keyword match on a broad
     *  query like "what is VCC" without containing the actual substantive definition) —
     *  showing two sections gives real content a real chance of appearing even when the
     *  single top match isn't the most useful one. */
    private static String cleanRagSection(String raw) {
        if (raw == null) return null;
        int firstSection = raw.indexOf("--- Section 1");
        String section = firstSection >= 0 ? raw.substring(firstSection) : raw;
        int thirdSection = section.indexOf("--- Section 3");
        if (thirdSection > 0) section = section.substring(0, thirdSection);
        return section.trim();
    }

    // Matches Sarvam's own leaked text format for a RAG tool call, e.g.:
    //   <tool_call>searchVccDocuments
    //   <arg_key>query</arg_key>
    //   <arg_value>what is VCC Voice Call Completion</arg_value>
    //   </tool_call>
    // Captures the tool name and the arg_value content (works for both searchVccDocuments's
    // "query" param and getVccPolicyInfo's "topic" param — the leak format doesn't distinguish
    // them, and both tools take a single string argument, so this pattern covers either).
    private static final java.util.regex.Pattern LEAKED_RAG_CALL = java.util.regex.Pattern.compile(
            "<tool_call>\\s*(searchVccDocuments|getVccPolicyInfo)[\\s\\S]*?<arg_value>(.*?)</arg_value>",
            java.util.regex.Pattern.CASE_INSENSITIVE);

    /** Recovers a RAG tool call the model correctly decided to make but emitted in its own
     *  non-standard text format instead of a real function call (observed live with Sarvam) —
     *  executes the ACTUAL tool with the model's own extracted query/topic, rather than
     *  discarding a decision the model already got right. Returns null (falls through to the
     *  generic leak message) if the leaked text doesn't match this shape, or the tool truly
     *  found nothing. */
    private String runLeakedRagSearch(String response, List<org.springframework.ai.tool.ToolCallback> siteTools) {
        java.util.regex.Matcher m = LEAKED_RAG_CALL.matcher(response);
        if (!m.find()) return null;
        String toolName = m.group(1);
        String arg = m.group(2).trim();
        org.springframework.ai.tool.ToolCallback tool = null;
        for (org.springframework.ai.tool.ToolCallback cb : siteTools) {
            if (cb.getToolDefinition().name().endsWith("__" + toolName)) {
                tool = cb;
                break;
            }
        }
        if (tool == null) return null;
        String paramName = toolName.equals("searchVccDocuments") ? "query" : "topic";
        String raw;
        try {
            String toolResult = tool.call("{\"" + paramName + "\":\"" + arg.replace("\"", "") + "\"}");
            // Empirically confirmed (2026-09-25, re-confirmed here) TWO layers of literal
            // "\n"-as-text in the raw tool result, not just standard JSON-string encoding —
            // unescaping once still leaves visible "\n" in the decoded value. Loop until a
            // pass makes no further change instead of hardcoding a fixed count.
            raw = toolResult;
            for (int pass = 0; pass < 5; pass++) {
                String next = unescapeJsonStringLiteral(raw);
                if (next.equals(raw)) break;
                raw = next;
            }
        } catch (Exception e) {
            logger.warn("[AGENT] runLeakedRagSearch: {} threw for '{}': {}", toolName, arg, e.getMessage());
            return null;
        }
        if (raw == null || raw.contains("No relevant information found")) return null;
        String cleaned = cleanRagSection(raw);
        return (cleaned != null ? cleaned : raw)
                + "\n\n(Note: recovered from a malformed tool call the model emitted as plain "
                + "text instead of a real function call — the real retrieved document content "
                + "is shown here.)";
    }

    /** Deterministic per-table subscriber count — used as a fallback when the model
     *  leaks the tool call instead of executing it. Table name is built only from a
     *  validated single digit 0-9, so there is no SQL-injection surface. */
    /** Deterministic answer for "how many / show / list / total tables" style questions.
     *  Queries information_schema directly so the model can never invent or truncate the list.
     *  Returns null when the question is not asking to list/count the database's tables. */
    private String maybeListTables(String question) {
        String q = question.toLowerCase();
        boolean tablesPlural = Pattern.compile("\\btables\\b").matcher(q).find();
        boolean actionWord = q.contains("how many") || q.contains("number of") || q.contains("total")
                || q.contains("list") || q.contains("show") || q.contains("all") || q.contains("what");
        if (!(tablesPlural && actionWord)) return null;
        try {
            List<String> names = jdbcTemplate.queryForList(
                "SELECT table_name FROM information_schema.tables WHERE table_schema = DATABASE() ORDER BY table_name",
                String.class);
            StringBuilder sb = new StringBuilder("The VCC database has ").append(names.size()).append(" tables:\n\n");
            sb.append("| # | Table name | Rows |\n|---|---|---|\n");
            int i = 1;
            for (String n : names) {
                long rows;
                try {
                    Long c = jdbcTemplate.queryForObject("SELECT COUNT(*) FROM `" + n + "`", Long.class);
                    rows = c != null ? c : 0;
                } catch (Exception e) {
                    rows = -1; // unreadable table (permissions/view) — show a dash
                }
                sb.append("| ").append(i++).append(" | ").append(n).append(" | ")
                  .append(rows < 0 ? "—" : String.format("%,d", rows)).append(" |\n");
            }
            return sb.toString().trim();
        } catch (Exception e) {
            return "Error listing tables: " + e.getMessage();
        }
    }

    /** Deterministic answer for the plain overall "total subscribers" question, so the
     *  model can't append a per-table breakdown. Returns null for more specific questions
     *  (a service, a status, a named table, or a specific number). */
    private String maybeTotalSubscribers(String question) {
        String q = question.toLowerCase();
        if (!q.contains("subscriber")) return null;
        boolean totalIntent = q.contains("total") || q.contains("how many")
                || q.contains("number of") || q.contains("overall") || q.contains("count");
        if (!totalIntent) return null;
        // anything below means a MORE specific query — let the normal path handle it
        String[] specifics = {"voicemail", "voice mail", "voicenote", "voice note", "mca",
                "service", "active", "inactive", "vcc_subscription_master", "table",
                "0010", "0100", "0001"};
        for (String s : specifics) if (q.contains(s)) return null;
        if (q.matches(".*\\d{6,}.*")) return null; // a phone number → specific lookup
        long total = 0;
        for (int i = 0; i < 10; i++) {
            try {
                Long c = jdbcTemplate.queryForObject(
                    "SELECT COUNT(*) FROM vcc_subscription_master_" + i, Long.class);
                total += c != null ? c : 0;
            } catch (Exception ignored) {
            }
        }
        return "Total VCC subscribers: " + String.format("%,d", total);
    }

    /** Deterministic one-line answer for active / inactive subscriber counts.
     *  STATUS = 'A' means active, 'I' means inactive, across the 10 master tables.
     *  Optionally also filters by service (e.g. "active voicemail subscribers"). */
    private String maybeStatusSubscribers(String question) {
        String q = question.toLowerCase();
        if (!q.contains("subscriber")) return null;
        if (q.contains("vcc_subscription_master")) return null;
        if (q.matches(".*\\d{6,}.*")) return null;
        String status, label;
        if (q.contains("inactive")) {            // check inactive first ("inactive" contains "active")
            status = "I"; label = "inactive";
        } else if (q.contains("active")) {
            status = "A"; label = "active";
        } else {
            return null;
        }
        // optional service filter
        String svcType = null, svcName = null;
        if (q.contains("voicemail") || q.contains("voice mail")) { svcType = "0010"; svcName = "Voicemail"; }
        else if (q.contains("voicenote") || q.contains("voice note")) { svcType = "0100"; svcName = "Voicenote"; }
        else if (q.contains("mca") || q.contains("missed call")) { svcType = "0001"; svcName = "MCA (Missed Call Alert)"; }

        long total = 0;
        for (int i = 0; i < 10; i++) {
            String sql = "SELECT COUNT(*) FROM vcc_subscription_master_" + i + " WHERE STATUS = ?";
            try {
                Long c;
                if (svcType != null) {
                    c = jdbcTemplate.queryForObject(sql + " AND SERVICE_TYPE = ?", Long.class, status, svcType);
                } else {
                    c = jdbcTemplate.queryForObject(sql, Long.class, status);
                }
                total += c != null ? c : 0;
            } catch (Exception ignored) {
            }
        }
        String svcPart = svcName != null ? " " + svcName : "";
        return "Total " + label + svcPart + " VCC subscribers: " + String.format("%,d", total);
    }

    /** Deterministic one-line answer for per-service subscriber counts
     *  (voicemail / voicenote / MCA), so the model can't add a breakdown or source. */
    private String maybeServiceSubscribers(String question) {
        String q = question.toLowerCase();
        if (!q.contains("subscriber")) return null;
        if (q.contains("vcc_subscription_master")) return null; // named-table path handles this
        if (q.matches(".*\\d{6,}.*")) return null;               // phone number → specific lookup
        String type, name;
        if (q.contains("voicemail") || q.contains("voice mail") || q.contains("0010")) {
            type = "0010"; name = "Voicemail";
        } else if (q.contains("voicenote") || q.contains("voice note") || q.contains("0100")) {
            type = "0100"; name = "Voicenote";
        } else if (q.contains("mca") || q.contains("missed call")) {
            type = "0001"; name = "MCA (Missed Call Alert)";
        } else {
            return null;
        }
        long total = 0;
        for (int i = 0; i < 10; i++) {
            try {
                Long c = jdbcTemplate.queryForObject(
                    "SELECT COUNT(*) FROM vcc_subscription_master_" + i + " WHERE SERVICE_TYPE = ?",
                    Long.class, type);
                total += c != null ? c : 0;
            } catch (Exception ignored) {
            }
        }
        return "Total VCC subscribers for " + name + ": " + String.format("%,d", total);
    }

    /** Extract a SELECT/WITH statement from a leaked tool-call text and run it read-only.
     *  Used when the model emits runSelectQuery as text instead of executing it. */
    /** Describe columns of the first existing table named in the question. */
    private String describeLeaked(String question) {
        Matcher m = Pattern.compile("[a-zA-Z][a-zA-Z0-9_]{3,}").matcher(question);
        while (m.find()) {
            String cand = m.group();
            if (!cand.contains("_")) continue;
            try {
                List<Map<String, Object>> cols = jdbcTemplate.queryForList(
                    "SELECT column_name, data_type FROM information_schema.columns " +
                    "WHERE table_schema = DATABASE() AND table_name = ? ORDER BY ordinal_position", cand);
                if (!cols.isEmpty()) {
                    StringBuilder sb = new StringBuilder("Columns of ").append(cand).append(":\n");
                    for (Map<String, Object> c : cols) {
                        sb.append("- ").append(c.get("column_name"))
                          .append(" (").append(c.get("data_type")).append(")\n");
                    }
                    return sb.toString().trim();
                }
            } catch (Exception ignored) {
            }
        }
        return null;
    }

    private String runLeakedSelect(String response) {
        // prefer the <arg_value>...</arg_value> payload if present
        Matcher av = Pattern.compile("<arg_value>(.*?)</arg_value>", Pattern.DOTALL).matcher(response);
        String sql = null;
        while (av.find()) {
            String v = av.group(1).trim();
            if (v.toLowerCase().startsWith("select") || v.toLowerCase().startsWith("with")) { sql = v; break; }
        }
        if (sql == null) {
            // otherwise grab from the first SELECT/WITH to the end, stripping any tags
            Matcher m = Pattern.compile("(?is)\\b(select|with)\\b.*").matcher(response);
            if (m.find()) sql = m.group().replaceAll("</?[a-z_]+>", "").trim();
        }
        if (sql == null) return null;
        return runGuardedSelect(sql);
    }

    /** Read-only guard + formatter (mirror of the tool-side guard, using the client's JdbcTemplate). */
    private String runGuardedSelect(String sql) {
        String q = sql.trim();
        if (q.endsWith(";")) q = q.substring(0, q.length() - 1).trim();
        if (q.contains(";")) return "Only a single statement is allowed.";
        String lower = q.toLowerCase();
        if (!(lower.startsWith("select") || lower.startsWith("with"))) {
            return "Only read-only SELECT queries are allowed.";
        }
        for (String b : new String[]{"insert", "update", "delete", "drop", "alter", "create",
                "truncate", "replace", "grant", "revoke"}) {
            if (lower.matches(".*\\b" + b + "\\b.*")) return "Disallowed keyword in query: " + b;
        }
        if (lower.contains("outfile") || lower.contains("dumpfile") || lower.contains("load_file")) {
            return "File operations are not allowed.";
        }
        if (!lower.contains(" limit ")) q = q + " LIMIT 200";
        try {
            List<Map<String, Object>> rows = jdbcTemplate.queryForList(q);
            if (rows.isEmpty()) return "Query ran successfully. No rows matched.";
            List<String> cols = new java.util.ArrayList<>(rows.get(0).keySet());
            StringBuilder sb = new StringBuilder();
            sb.append("| ").append(String.join(" | ", cols)).append(" |\n");
            sb.append("|").append(" --- |".repeat(cols.size())).append("\n");
            int shown = 0;
            for (Map<String, Object> r : rows) {
                if (shown++ >= 50) break;
                StringBuilder row = new StringBuilder("|");
                for (String c : cols) {
                    Object v = r.get(c);
                    row.append(" ").append(v == null ? "" : v.toString().replace("|", "\\|").replace("\n", " ")).append(" |");
                }
                sb.append(row).append("\n");
            }
            if (rows.size() > 50) sb.append("… (").append(rows.size()).append(" rows total, showing 50)\n");
            return sb.toString().trim();
        } catch (Exception e) {
            return "Query error: " + e.getMessage();
        }
    }

    private String countNamedTables(String question) {
        Matcher m = MASTER_TABLE.matcher(question.toLowerCase());
        Set<Integer> indexes = new LinkedHashSet<>();
        while (m.find()) indexes.add(Integer.parseInt(m.group(1)));
        if (indexes.isEmpty()) return null;
        StringBuilder sb = new StringBuilder();
        for (int i : indexes) {
            String table = "vcc_subscription_master_" + i;
            try {
                Long c = jdbcTemplate.queryForObject("SELECT COUNT(*) FROM " + table, Long.class);
                sb.append(table).append(": ").append(c != null ? c : 0).append("\n");
            } catch (Exception e) {
                sb.append(table).append(": error\n");
            }
        }
        return sb.toString().trim();
    }

    /** Deterministic row-count for ANY table named in the question — fallback for when
     *  the model leaks the tool call. Only counts a candidate that actually exists in
     *  the schema (checked with a parameterized query), so it is injection-safe. */
    private String countAnyTable(String question) {
        Matcher m = Pattern.compile("[a-zA-Z][a-zA-Z0-9_]{3,}").matcher(question);
        while (m.find()) {
            String candidate = m.group();
            if (!candidate.contains("_")) continue; // VCC table names use underscores
            try {
                Integer exists = jdbcTemplate.queryForObject(
                    "SELECT COUNT(*) FROM information_schema.tables WHERE table_schema = DATABASE() AND table_name = ?",
                    Integer.class, candidate);
                if (exists != null && exists > 0) {
                    Long c = jdbcTemplate.queryForObject("SELECT COUNT(*) FROM `" + candidate + "`", Long.class);
                    return candidate + ": " + (c != null ? c : 0);
                }
            } catch (Exception ignored) {
                // not a usable table name, keep scanning
            }
        }
        return null;
    }

    /** Back-compat overload — routes to DEFAULT_SITE. */
    public String ask(String question) {
        return ask(question, null);
    }

    public String ask(String question, String site) {
        String resolvedSite = (site == null || site.isBlank()) ? DEFAULT_SITE : site.trim();
        List<org.springframework.ai.tool.ToolCallback> siteTools = toolsForSite(resolvedSite);
        logger.info("Question received: {} (site={}, tools={})", redactMsisdns(question),
                resolvedSite, siteTools.size());
        long tStart = System.currentTimeMillis();
        // Phase 2 latency context. Opened here and closed in the finally below so it is
        // released on EVERY return path — this method returns from a dozen places inside the
        // safety-net branch, and a leaked ThreadLocal would corrupt the next request on this
        // pooled thread.
        latencyTracker.begin(question);
        boolean ok = true;
        String failure = null;
        try {
            // Every question goes through the LLM (OpenAI gpt-4o; was Sarvam, then Ollama —
            // Sarvam hit HTTP 402 insufficient_quota_error, Ollama was too slow on CPU-only
            // inference) + MCP tools, as designed: the LLM reads the question, picks a tool,
            // MCP runs it, the LLM answers. .toolCallbacks(siteTools) — NOT
            // defaultToolCallbacks — scopes this one request to only the selected site's
            // tools; see allToolCallbacks' javadoc for why defaults would leak every site.
            String response;
            // Tool calls happen on modelCallExecutor's worker thread, not this one — without
            // handing the latency context across explicitly, AgentLatencyTracker.recordTool
            // finds nothing on that thread and misclassifies every hit as "orphaned".
            Object latencyCtx = latencyTracker.captureContext();
            CompletableFuture<String> future = CompletableFuture.supplyAsync(
                    () -> {
                        latencyTracker.bindContext(latencyCtx);
                        try {
                            return chatClient.prompt()
                                    .toolCallbacks(siteTools)
                                    .user(question)
                                    .call()
                                    .content();
                        } finally {
                            latencyTracker.clearContext(); // pool threads are reused — never leak into the next task
                        }
                    },
                    modelCallExecutor);
            try {
                response = future.get(MODEL_CALL_TIMEOUT_SECONDS, TimeUnit.SECONDS);
            } catch (TimeoutException te) {
                // Best-effort interrupt — the underlying OpenAI HTTP call may not honor it
                // immediately, but this at least stops US from waiting further and frees the
                // request thread; the runaway call, if still recursing, dies on its own once
                // it eventually hits context_length_exceeded rather than becoming truly
                // unbounded (MODEL_CALL_TIMEOUT_SECONDS above documents why this exists).
                future.cancel(true);
                logger.warn("MODEL CALL TIMEOUT after {}s — likely the model retrying tools "
                        + "past the HARD STOP rule despite the prompt instruction; site={}, "
                        + "question={}", MODEL_CALL_TIMEOUT_SECONDS, resolvedSite, redactMsisdns(question));
                return latencyTracker.finish("Sorry, that's taking too long to answer — I "
                        + "wasn't able to find a usable answer with the tools available for "
                        + "this site. Please try rephrasing, or ask something else.");
            } catch (ExecutionException ee) {
                Throwable cause = ee.getCause();
                throw (cause instanceof RuntimeException re) ? re : new RuntimeException(cause);
            }
            logger.info("Response generated via MCP + LLM in {} ms",
                    System.currentTimeMillis() - tStart);

            // Safety net: some models emit the tool call as raw text (e.g.
            // "<tool_call>getLiveCallCount ...</tool_call>") instead of the framework
            // executing it, which would leak to the user. Detect and answer directly.
            if (response != null && response.contains("<tool_call>")) {
                // Flag the sample: everything after this point is Java + SQL, not the LLM, so
                // the "phrase" leg would be misleading without this marker.
                latencyTracker.markSafetyNet();
                logger.warn("SAFETY NET: model leaked a text tool_call after {} ms, applying "
                        + "fallback. Raw: {}", System.currentTimeMillis() - tStart,
                        redactMsisdns(response));
                String ql = question.toLowerCase();
                if (response.contains("getLiveCallCount") || ql.contains("live call")) {
                    return latencyTracker.finish("Live calls in the last minute: " + liveCallService.getLastMinuteCallCount(resolvedSite));
                }
                // column/structure questions first, so they aren't mistaken for row counts
                boolean describeIntent = ql.contains("column") || ql.contains("structure")
                        || ql.contains("schema") || ql.contains("describe") || ql.contains("fields");
                if (describeIntent) {
                    String d = describeLeaked(question);
                    if (d != null) return latencyTracker.finish(d);
                }
                boolean countIntent = ql.contains("how many") || ql.contains("count")
                        || ql.contains("number of") || ql.contains("rows") || ql.contains("records");
                String named = countNamedTables(question);
                if (named != null && (countIntent || ql.contains("subscriber"))) {
                    return latencyTracker.finish(named);
                }
                if (countIntent) {
                    String any = countAnyTable(question);
                    if (any != null) return latencyTracker.finish(any);
                }
                // otherwise let the model's own SELECT (if any) run read-only
                if (ql.length() >= 0 && (response.toLowerCase().contains("select")
                        || response.toLowerCase().contains("runselectquery"))) {
                    String sqlAnswer = runLeakedSelect(response);
                    if (sqlAnswer != null) return latencyTracker.finish(sqlAnswer);
                }
                // 2026-09-28: added after observing Sarvam (sarvam-105b) correctly DECIDE to
                // call searchVccDocuments/getVccPolicyInfo for a document question, but emit
                // that decision in its own custom "<tool_call>name\n<arg_key>...<arg_value>"
                // text format instead of OpenAI's structured tool-call schema — so the
                // framework never actually executed it. This is a protocol/format gap, not a
                // bad decision by the model (unlike the Ollama "skips retrieval entirely"
                // failure this project spent all of last week on) — recovering it here means
                // honoring what the model actually decided, the same way runLeakedSelect above
                // executes the model's own leaked SQL rather than discarding it.
                String ragLeak = runLeakedRagSearch(response, siteTools);
                if (ragLeak != null) return latencyTracker.finish(ragLeak);
                return latencyTracker.finish("Sorry, I couldn't complete that request. Please try rephrasing your question.");
            }
            String corrected = correctKnownHallucinations(response);
            String grounded = groundResponseInRagContent(corrected, latencyTracker.getLastRagContent(), logger);
            return latencyTracker.finish(grounded);
        } catch (Exception e) {
            ok = false;
            failure = e.getMessage();
            logger.error("Agent request FAILED after {} ms: {}",
                    System.currentTimeMillis() - tStart, e.getMessage(), e);
            // Defensive backstop for the "model retries a tool too many times" failure mode
            // (§ HARD STOP AFTER 2 ATTEMPTS above is the real fix — this only covers the case
            // where the model still overshoots): OpenAI's own message names this condition
            // "context_length_exceeded" when the accumulated tool-call/result history from too
            // many retries finally exceeds the model's token limit. Surface an honest,
            // human-readable reason instead of the raw JSON error blob.
            if (failure != null && failure.contains("context_length_exceeded")) {
                return latencyTracker.finish("Sorry, I couldn't answer that — I tried too many "
                        + "times without finding a usable answer with the tools available for this site.");
            }
            return latencyTracker.finish("Error: " + e.getMessage());
        } finally {
            // Runs after the return value is computed on every path, including the many
            // returns inside the safety-net branch above.
            latencyTracker.end(ok, failure);
        }
    }
    // Known-wrong VCC definitions, confirmed live across THREE different models on TWO
    // different hosts: llama3.2:3b -> "Voice Communication Channel", qwen2.5:7b -> "Voice
    // Call Center", qwen2.5:14b (M5, faster hardware, same problem) -> "Voice Communication
    // Center" — a new hybrid of the first two that an earlier, narrower version of this regex
    // (an enumerated list of exact phrases) did NOT catch. Enumerating exact phrases is a
    // losing game — these models keep generating new plausible-sounding wrong combinations of
    // the same few words. This matches the whole combinatorial space instead: any "voice" +
    // {communication|call|contact} + {channel|center/centre|hub} phrase, which structurally
    // cannot match the one correct phrase "voice call completion" (its second word is
    // "completion", never in the wrong-word set below). Despite the SYSTEM_PROMPT's explicit
    // "VCC = Voice Call Completion (NOT 'Voice Call Center')" rule AND the RAG strict-rules
    // block, small/quantized local models keep ignoring both — prompt wording alone does not
    // fix this reliably. This is a deterministic, code-level correction for the ONE specific
    // fact this project depends on getting right, not a general grounding-verification system.
    private static final java.util.regex.Pattern WRONG_VCC_DEFINITION = java.util.regex.Pattern.compile(
            "voice (?:communication|call|contact) (?:channel|cent(?:er|re)|hub)",
            java.util.regex.Pattern.CASE_INSENSITIVE);

    // 2026-10-01: a second, independent wrong-fact pattern — confirmed live on Sarvam
    // (sarvam-105b) — where the ACRONYM EXPANSION was correct ("Voice Call Completion") but the
    // following description of WHAT KIND of platform it is drifted to "a telemetry platform"
    // instead of the real "a telecom value-added service (VAS) platform". Generalized the same
    // way as WRONG_VCC_DEFINITION above rather than matching only the one exact phrase seen so
    // far — models keep finding new plausible-sounding wrong nouns here
    // (telemetry/telemetric/monitoring/analytics), so this matches the whole "telemetry-ish
    // platform" shape instead of just "telemetry platform" literally.
    private static final java.util.regex.Pattern WRONG_VCC_PLATFORM_DESCRIPTION =
            java.util.regex.Pattern.compile(
            "(?:a |an )?(?:telemetry|telemetric|monitoring|analytics) platform",
            java.util.regex.Pattern.CASE_INSENSITIVE);

    static String correctKnownHallucinations(String response) {
        if (response == null) return null;
        String out = response;
        java.util.regex.Matcher m1 = WRONG_VCC_DEFINITION.matcher(out);
        if (m1.find()) {
            logger.warn("SAFETY NET: model stated a known-wrong VCC definition ('{}') despite the "
                    + "system prompt's explicit correction — rewriting to 'Voice Call Completion' "
                    + "before returning.", m1.group());
            out = m1.replaceAll("Voice Call Completion");
        }
        java.util.regex.Matcher m2 = WRONG_VCC_PLATFORM_DESCRIPTION.matcher(out);
        if (m2.find()) {
            logger.warn("SAFETY NET: model described VCC as a known-wrong platform type ('{}') — "
                    + "rewriting to 'a telecom value-added service (VAS) platform' before returning.",
                    m2.group());
            out = m2.replaceAll("a telecom value-added service (VAS) platform");
        }
        return out;
    }

    /**
     * Masks any MSISDN-looking digit run (10+ digits) to its last 4, per CLAUDE.md §5.
     * Applied to anything user- or model-supplied before it reaches a log file: questions
     * routinely contain a subscriber number, and log files outlive the chat bubble.
     */
    static String redactMsisdns(String text) {
        if (text == null) return "null";
        StringBuilder out = new StringBuilder();
        java.util.regex.Matcher m = java.util.regex.Pattern.compile("\\d{10,}").matcher(text);
        int last = 0;
        while (m.find()) {
            out.append(text, last, m.start());
            String d = m.group();
            out.append("*".repeat(d.length() - 4)).append(d.substring(d.length() - 4));
            last = m.end();
        }
        out.append(text.substring(last));
        return out.toString();
    }
}
