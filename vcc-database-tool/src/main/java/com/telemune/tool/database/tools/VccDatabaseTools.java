package com.telemune.tool.database.tools;

import jakarta.annotation.PostConstruct;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.ai.tool.annotation.Tool;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

@Component
public class VccDatabaseTools {

    private static final Logger logger = LoggerFactory.getLogger(VccDatabaseTools.class);

    private static final int TABLE_COUNT = 10;
    private static final String TABLE_PREFIX = "vcc_subscription_master_";
    private static final String MAILBOX_LOG_BASE = "vcc_mailbox_log";

    private final JdbcTemplate jdbcTemplate;

    public VccDatabaseTools(JdbcTemplate jdbcTemplate) {
        this.jdbcTemplate = jdbcTemplate;
    }

    /** Some deployments shard subscriber tables into <base>_0..9; others have a single
     *  <base> table with no shards. SHARDED and SINGLE_TABLE are mutually exclusive — never
     *  merge results across them, and never fall back to a bare parent table that coexists
     *  with real shards (that parent may hold generated filler data, as it does on this box). */
    private enum SchemaMode { SHARDED, SINGLE_TABLE, UNKNOWN }

    /** Cached result of detecting one table family's shape. Detected once at startup — never
     *  re-queried per call. */
    private record SchemaShape(SchemaMode mode, List<String> shardTables, String singleTable) {}

    private volatile SchemaShape subscriptionSchema;
    private volatile SchemaShape mailboxSchema;

    @PostConstruct
    public void detectSchemaOnStartup() {
        subscriptionSchema = detectSchema(TABLE_PREFIX.substring(0, TABLE_PREFIX.length() - 1));
        mailboxSchema = detectSchema(MAILBOX_LOG_BASE);
    }

    /** Detects whether <baseTable> exists as <baseTable>_0.._9 shards, a single unsharded
     *  <baseTable>, both (shards win), or neither. Matches shard names with the strict
     *  "_<single digit>" suffix only, so a bare parent table that happens to coexist with
     *  real shards (this box) is never mistaken for one of them, and legacy siblings like
     *  <baseTable>_old/_temp are never picked up either. */
    private SchemaShape detectSchema(String baseTable) {
        List<String> found;
        try {
            found = jdbcTemplate.queryForList(
                "SELECT table_name FROM information_schema.tables WHERE table_schema = DATABASE() " +
                "AND (table_name = ? OR table_name REGEXP ?)",
                String.class, baseTable, "^" + baseTable + "_[0-9]$");
        } catch (Exception e) {
            logger.error("[DB Tool] schema detection failed for {}: {}", baseTable, e.getMessage());
            return new SchemaShape(SchemaMode.UNKNOWN, List.of(), null);
        }

        List<String> shards = new ArrayList<>();
        for (String t : found) {
            if (t.matches(baseTable + "_[0-9]")) shards.add(t);
        }
        shards.sort(null);

        if (!shards.isEmpty()) {
            if (shards.size() < TABLE_COUNT) {
                logger.warn("[DB Tool] schema detection: only {} of {} shards found for {}: {}",
                    shards.size(), TABLE_COUNT, baseTable, shards);
            }
            logger.info("[DB Tool] schema detected for {}: SHARDED ({} table(s))", baseTable, shards.size());
            return new SchemaShape(SchemaMode.SHARDED, shards, null);
        }
        if (found.contains(baseTable)) {
            logger.info("[DB Tool] schema detected for {}: SINGLE_TABLE", baseTable);
            return new SchemaShape(SchemaMode.SINGLE_TABLE, List.of(), baseTable);
        }
        logger.error("[DB Tool] schema detection: no {} table (sharded or single) found in this database", baseTable);
        return new SchemaShape(SchemaMode.UNKNOWN, List.of(), null);
    }

    /** All subscription tables getServiceForMsisdn/getSubscriberByMsisdn should loop over:
     *  every confirmed shard in SHARDED mode (same set as today, just schema-driven instead
     *  of assumed), or the one table in SINGLE_TABLE mode. Empty in UNKNOWN mode. */
    private List<String> subscriptionTablesToScan() {
        return switch (subscriptionSchema.mode()) {
            case SHARDED -> subscriptionSchema.shardTables();
            case SINGLE_TABLE -> List.of(subscriptionSchema.singleTable());
            case UNKNOWN -> List.of();
        };
    }

    /** traceMsisdn's ordered candidate list: direct shard first (if SHARDED) with the
     *  remaining shards as the drift-detection fallback, or just the one table in
     *  SINGLE_TABLE mode — no shard index, no drift check, since there's nothing to drift
     *  from on a single-table deployment. */
    private List<String> subscriptionTablesForTrace(String cleanMsisdn) {
        if (subscriptionSchema.mode() == SchemaMode.SHARDED) {
            String primary = TABLE_PREFIX + (cleanMsisdn.charAt(cleanMsisdn.length() - 1) - '0');
            List<String> ordered = new ArrayList<>();
            if (subscriptionSchema.shardTables().contains(primary)) ordered.add(primary);
            for (String t : subscriptionSchema.shardTables()) {
                if (!t.equals(primary)) ordered.add(t);
            }
            return ordered;
        }
        if (subscriptionSchema.mode() == SchemaMode.SINGLE_TABLE) {
            return List.of(subscriptionSchema.singleTable());
        }
        return List.of();
    }

    /** The one mailbox-log table traceMsisdn's mailbox-activity section should query: the
     *  direct shard by last digit (SHARDED), the bare table (SINGLE_TABLE), or null
     *  (UNKNOWN — section renders as unavailable rather than querying a guessed name). */
    private String mailboxTableFor(String cleanMsisdn) {
        return switch (mailboxSchema.mode()) {
            case SHARDED -> MAILBOX_LOG_BASE + "_" + (cleanMsisdn.charAt(cleanMsisdn.length() - 1) - '0');
            case SINGLE_TABLE -> mailboxSchema.singleTable();
            case UNKNOWN -> null;
        };
    }

    /** All mailbox-log tables getSubscriptionBreakdown should scan (an aggregate, so unlike
     *  mailboxTableFor there's no single MSISDN to shard by): every confirmed shard in
     *  SHARDED mode, or the one table in SINGLE_TABLE mode. Empty in UNKNOWN mode. */
    private List<String> mailboxTablesToScan() {
        return switch (mailboxSchema.mode()) {
            case SHARDED -> mailboxSchema.shardTables();
            case SINGLE_TABLE -> List.of(mailboxSchema.singleTable());
            case UNKNOWN -> List.of();
        };
    }

    /**
     * Masks an MSISDN for logging — keeps only the last 4 digits, per CLAUDE.md §5
     * (subscriber PII). Log files are read by more people than the UI is, so raw MSISDNs
     * must never reach them.
     */
    static String mask(String msisdn) {
        if (msisdn == null) return "null";
        String digits = msisdn.replaceAll("[^0-9]", "");
        if (digits.isEmpty()) return "(no digits)";
        if (digits.length() <= 4) return "****";
        return "*".repeat(digits.length() - 4) + digits.substring(digits.length() - 4);
    }

    /** Truncates SQL/text for a single readable log line. */
    static String brief(String s, int max) {
        if (s == null) return "null";
        String one = s.replaceAll("\\s+", " ").trim();
        return (one.length() <= max) ? one : one.substring(0, max) + "…";
    }

    @Tool(description = "Get the CURRENT TOTAL subscriber count, summed across ALL 10 shards — a "
        + "snapshot right now, with NO time filter. Use ONLY for a plain 'total subscribers' / "
        + "'how many subscribers' question with no time phrase at all. If the question has ANY "
        + "relative-time wording ('last 24 hours', 'last N hours/days', 'today', 'this week') "
        + "use getSubscriptionsInPeriod (or getUnsubscriptionsInPeriod) instead — never answer a time-windowed question with "
        + "this tool's all-time total.")
    public String getTotalSubscriberCount() {
        logger.info("[DB Tool] getTotalSubscriberCount called");
        long t0 = System.currentTimeMillis();
        long total = 0;
        for (int i = 0; i < TABLE_COUNT; i++) {
            String table = TABLE_PREFIX + i;
            try {
                Long count = jdbcTemplate.queryForObject("SELECT COUNT(*) FROM " + table, Long.class);
                total += (count != null) ? count : 0;
            } catch (Exception e) {
                logger.warn("Could not query {}: {}", table, e.getMessage());
            }
        }
        logger.info("[DB Tool] getTotalSubscriberCount -> {} across {} shards in {} ms",
                total, TABLE_COUNT, System.currentTimeMillis() - t0);
        return "Total subscribers: " + total;
    }

    private static final java.util.regex.Pattern YEAR_PATTERN = java.util.regex.Pattern.compile("\\b(19|20)\\d{2}\\b");

    /** Case-insensitive so "10 feb 2025" and "10 Feb 2025" both parse. */
    private static java.time.format.DateTimeFormatter dateFmt(String pattern) {
        return new java.time.format.DateTimeFormatterBuilder()
            .parseCaseInsensitive()
            .appendPattern(pattern)
            .toFormatter(java.util.Locale.ENGLISH);
    }

    /** Every format tried, in order, for free-text date params (getSubscriberCountAsOfDate,
     *  getSubscribersExpiringOn). Deliberately does NOT include any pattern without a year —
     *  the year-presence check runs first, on the raw text, so a caller can never get past it
     *  by supplying a yearless pattern here. */
    private static final List<java.time.format.DateTimeFormatter> FLEXIBLE_DATE_FORMATTERS = List.of(
        dateFmt("yyyy-MM-dd"),
        dateFmt("d MMM yyyy"),
        dateFmt("d MMMM yyyy"),
        dateFmt("MMM d yyyy"),
        dateFmt("MMMM d yyyy"),
        dateFmt("MMM d, yyyy"),
        dateFmt("MMMM d, yyyy"),
        dateFmt("dd/MM/yyyy"),
        dateFmt("MM/dd/yyyy")
    );

    /** Either a successfully parsed date, or a human-readable message (already prefixed with
     *  "CLARIFY:" when it's a request for more info) to return to the caller as-is. Shared by
     *  every tool that takes a free-text date, so "no year" / "can't parse" are answered
     *  identically everywhere rather than each tool inventing its own wording. Deliberately
     *  does NOT judge past-vs-future — that's meaningful for some date questions (can't
     *  register in the future) and not others (expiry dates are normally future), so each
     *  caller applies its own future-date policy, if any, after this returns. */
    private record ParsedDate(java.time.LocalDate date, String clarifyMessage) {
        boolean ok() { return date != null; }
    }

    private ParsedDate parseFlexibleDate(String rawDate) {
        if (rawDate == null || rawDate.isBlank()) {
            return new ParsedDate(null, "Please give a date, e.g. '10 February 2025'.");
        }
        String trimmed = rawDate.trim();
        if (!YEAR_PATTERN.matcher(trimmed).find()) {
            return new ParsedDate(null, "CLARIFY: '" + trimmed + "' doesn't include a year. Which year did you mean?");
        }
        for (var fmt : FLEXIBLE_DATE_FORMATTERS) {
            try {
                return new ParsedDate(java.time.LocalDate.parse(trimmed, fmt), null);
            } catch (Exception ignored) {
                // try the next format
            }
        }
        return new ParsedDate(null, "CLARIFY: I couldn't understand the date '" + trimmed
            + "'. Please give a clear date, e.g. '10 February 2025' or '2025-02-10'.");
    }

    @Tool(description = "Get the CUMULATIVE count of subscribers CURRENTLY recorded as "
        + "registered on or before a given date — i.e. 'how many subscribers existed by that "
        + "date', counting everyone registered any time up to and including it. Use for "
        + "phrasings like 'subscribers on 10 Feb 2025', 'how many subscribers by September "
        + "2025', 'how many subscribers were there on X'. Do NOT use this for 'registered ON "
        + "X' / 'new subscribers on X' / 'signups on X' — those mean ONLY that single day and "
        + "must use getNewSubscribersOnDate instead; this tool's number is always much larger "
        + "because it accumulates every prior day too. For an EXPIRY-date question ('expire on "
        + "X', 'expiring by X') use getSubscribersExpiringOn instead, never this one. Pass the "
        + "date EXACTLY as the user wrote it, including if they gave no year — do NOT fill in "
        + "or guess a year yourself, the tool will ask if one is needed. This is a "
        + "REGISTRATION-date count, not a historical active-subscriber count — never describe "
        + "its result as who was 'active' on that date. A future date is INVALID here (nobody "
        + "can register in the future) and the tool will say so — relay that message, don't "
        + "substitute the current total yourself. NEVER answer a dated registration question "
        + "with getTotalSubscriberCount's current total instead.")
    public String getSubscriberCountAsOfDate(String date) {
        logger.info("[DB Tool] getSubscriberCountAsOfDate called with date={}", date);
        ParsedDate parsed = parseFlexibleDate(date);
        if (!parsed.ok()) return parsed.clarifyMessage();

        java.time.LocalDate today = java.time.LocalDate.now();
        if (parsed.date().isAfter(today)) {
            return "FUTURE_DATE: " + parsed.date() + " hasn't happened yet, so there's no registered-by-date "
                + "count for it. I can give the current total instead if you'd like.";
        }

        try {
            long total = 0;
            java.time.LocalDateTime cutoff = parsed.date().atTime(23, 59, 59);
            for (String table : subscriptionTablesToScan()) {
                Long c = jdbcTemplate.queryForObject(
                    "SELECT COUNT(*) FROM " + table + " WHERE DATE_REGISTERED <= ?", Long.class, cutoff);
                total += (c != null ? c : 0);
            }
            return "CUMULATIVE total — subscribers currently recorded as registered on or before "
                + parsed.date() + " (all prior days included): " + total;
        } catch (Exception e) {
            logger.warn("Error in getSubscriberCountAsOfDate('{}'): {}", date, e.getMessage());
            return "Error: " + e.getMessage();
        }
    }

    @Tool(description = "Get the SINGLE-DAY count of subscribers whose registration date falls "
        + "ON EXACTLY the given date — that day only, NOT accumulated with any other day. Use "
        + "for phrasings like 'registered ON X', 'new subscribers on X', 'signups on X', 'how "
        + "many new registrations on X'. Do NOT use this for 'subscribers on/by X' or 'how many "
        + "subscribers were there on X' — those are cumulative-as-of-date questions and must "
        + "use getSubscriberCountAsOfDate instead; this tool's number will be much smaller "
        + "since it only counts one calendar day. Pass the date EXACTLY as the user wrote it, "
        + "including if they gave no year — do NOT guess a year yourself. A future date is "
        + "INVALID here (nobody can register in the future) and the tool will say so — relay "
        + "that message plainly.")
    public String getNewSubscribersOnDate(String date) {
        logger.info("[DB Tool] getNewSubscribersOnDate called with date={}", date);
        ParsedDate parsed = parseFlexibleDate(date);
        if (!parsed.ok()) return parsed.clarifyMessage();

        java.time.LocalDate today = java.time.LocalDate.now();
        if (parsed.date().isAfter(today)) {
            return "FUTURE_DATE: " + parsed.date() + " hasn't happened yet, so there's no new-registrations "
                + "count for it.";
        }

        try {
            long total = 0;
            for (String table : subscriptionTablesToScan()) {
                Long c = jdbcTemplate.queryForObject(
                    "SELECT COUNT(*) FROM " + table + " WHERE DATE(DATE_REGISTERED) = ?", Long.class, parsed.date());
                total += (c != null ? c : 0);
            }
            return "SINGLE-DAY total — new subscribers registered ON " + parsed.date()
                + " (that day only, not cumulative): " + total;
        } catch (Exception e) {
            logger.warn("Error in getNewSubscribersOnDate('{}'): {}", date, e.getMessage());
            return "Error: " + e.getMessage();
        }
    }

    @Tool(description = "Get the count of subscribers whose registration date falls WITHIN a "
        + "date range (inclusive of both ends) — use for 'between X and Y', 'from X to Y', "
        + "'registered in <period>'. Do NOT use getSubscriberCountAsOfDate for a range question "
        + "— that tool only takes ONE date and silently ignores a start date if you try to "
        + "stuff a range into it, which undercounts by including everyone from before the "
        + "range too; a two-date question always means THIS tool. Pass fromDate and toDate "
        + "EXACTLY as the user wrote them, including if either has no year — do NOT guess a "
        + "year yourself. If fromDate is after toDate, the tool will say so — relay that "
        + "message rather than swapping the dates yourself. A future range, or a range partly "
        + "in the future, is INVALID (same as single-date registration questions) since nobody "
        + "can register in the future.")
    public String getNewSubscribersBetween(String fromDate, String toDate) {
        logger.info("[DB Tool] getNewSubscribersBetween called with fromDate={}, toDate={}", fromDate, toDate);
        ParsedDate from = parseFlexibleDate(fromDate);
        if (!from.ok()) return from.clarifyMessage();
        ParsedDate to = parseFlexibleDate(toDate);
        if (!to.ok()) return to.clarifyMessage();

        if (from.date().isAfter(to.date())) {
            return "CLARIFY: the start date (" + from.date() + ") is after the end date (" + to.date()
                + "). Please give the range the other way round, or check the dates.";
        }

        java.time.LocalDate today = java.time.LocalDate.now();
        if (from.date().isAfter(today) || to.date().isAfter(today)) {
            return "FUTURE_DATE: part or all of " + from.date() + " to " + to.date()
                + " hasn't happened yet, so there's no registration count for it.";
        }

        try {
            long total = 0;
            java.time.LocalDateTime fromCutoff = from.date().atStartOfDay();
            java.time.LocalDateTime toCutoff = to.date().atTime(23, 59, 59);
            for (String table : subscriptionTablesToScan()) {
                Long c = jdbcTemplate.queryForObject(
                    "SELECT COUNT(*) FROM " + table + " WHERE DATE_REGISTERED >= ? AND DATE_REGISTERED <= ?",
                    Long.class, fromCutoff, toCutoff);
                total += (c != null ? c : 0);
            }
            return "Subscribers registered between " + from.date() + " and " + to.date() + ": " + total;
        } catch (Exception e) {
            logger.warn("Error in getNewSubscribersBetween('{}', '{}'): {}", fromDate, toDate, e.getMessage());
            return "Error: " + e.getMessage();
        }
    }

    /** Resolved [start, end] window plus a human label, or a clarify message when the phrase
     *  couldn't be parsed. Deterministic, code-only date math — the model must never compute
     *  "yesterday"/"last N hours" itself and pass raw timestamps, since that's exactly the
     *  freelancing this resolver exists to prevent. */
    private record ParsedWindow(java.time.LocalDateTime start, java.time.LocalDateTime end,
                                 String label, String clarifyMessage) {
        boolean ok() { return clarifyMessage == null; }
    }

    private static final java.util.regex.Pattern LAST_N_HOURS =
        java.util.regex.Pattern.compile("last\\s+(\\d+)\\s*hour", java.util.regex.Pattern.CASE_INSENSITIVE);
    private static final java.util.regex.Pattern LAST_N_DAYS =
        java.util.regex.Pattern.compile("last\\s+(\\d+)\\s*day", java.util.regex.Pattern.CASE_INSENSITIVE);
    private static final java.util.regex.Pattern PLAIN_N_HOURS =
        java.util.regex.Pattern.compile("(\\d+)\\s*hour", java.util.regex.Pattern.CASE_INSENSITIVE);

    /** Resolves relative-time phrasing to a concrete [start, end] window using SERVER time
     *  (java.time.LocalDateTime.now()), never the model's own idea of "now" or arithmetic. */
    private ParsedWindow resolvePeriod(String period) {
        if (period == null || period.isBlank()) {
            return new ParsedWindow(null, null, null,
                "Please give a time period, e.g. 'last 24 hours', 'yesterday', or 'today'.");
        }
        String p = period.trim().toLowerCase();
        java.time.LocalDateTime now = java.time.LocalDateTime.now();

        if (p.contains("yesterday")) {
            java.time.LocalDate y = java.time.LocalDate.now().minusDays(1);
            return new ParsedWindow(y.atStartOfDay(), y.atTime(23, 59, 59),
                "yesterday (" + y + ", full calendar day)", null);
        }
        if (p.contains("today")) {
            java.time.LocalDate t = java.time.LocalDate.now();
            return new ParsedWindow(t.atStartOfDay(), now,
                "today (" + t + ", midnight to now)", null);
        }
        if (p.contains("this week")) {
            java.time.LocalDate mon = java.time.LocalDate.now()
                .with(java.time.DayOfWeek.MONDAY);
            return new ParsedWindow(mon.atStartOfDay(), now,
                "this week (" + mon + " to now)", null);
        }
        var mH = LAST_N_HOURS.matcher(p);
        if (mH.find()) {
            int hours = Integer.parseInt(mH.group(1));
            return new ParsedWindow(now.minusHours(hours), now,
                "last " + hours + " hour(s)", null);
        }
        var mD = LAST_N_DAYS.matcher(p);
        if (mD.find()) {
            int days = Integer.parseInt(mD.group(1));
            return new ParsedWindow(now.minusDays(days), now,
                "last " + days + " day(s)", null);
        }
        // Fallback: a bare "24 hours" / "N hours" without "last" prefix.
        var mPlain = PLAIN_N_HOURS.matcher(p);
        if (mPlain.find()) {
            int hours = Integer.parseInt(mPlain.group(1));
            return new ParsedWindow(now.minusHours(hours), now,
                "last " + hours + " hour(s)", null);
        }
        return new ParsedWindow(null, null, null,
            "CLARIFY: couldn't understand the time period '" + period + "'. Please use a phrasing "
                + "like 'last 24 hours', 'last 7 days', 'yesterday', 'today', or 'this week'.");
    }

    /** Shared by the subscribe/unsubscribe time-windowed tools below — same shard loop, same
     *  window resolution, only the TYPE code and labels differ. */
    private String countMailboxEventsInPeriod(String period, String typeCode, String eventLabel) {
        ParsedWindow w = resolvePeriod(period);
        if (!w.ok()) return w.clarifyMessage();

        List<String> tables = mailboxTablesToScan();
        if (tables.isEmpty()) {
            return "Mailbox log table not found — this deployment has neither vcc_mailbox_log "
                + "nor vcc_mailbox_log_0..9, so a time-windowed " + eventLabel.toLowerCase()
                + " count isn't available.";
        }

        long total = 0;
        int tablesQueried = 0;
        for (String table : tables) {
            try {
                Long c = jdbcTemplate.queryForObject(
                    "SELECT COUNT(*) FROM " + table + " WHERE TYPE = ? AND REQUEST_DATE >= ? AND REQUEST_DATE <= ?",
                    Long.class, typeCode, w.start(), w.end());
                total += (c != null ? c : 0);
                tablesQueried++;
            } catch (Exception e) {
                logger.warn("[DB Tool] countMailboxEventsInPeriod({}): error querying {}: {}",
                    typeCode, table, e.getMessage());
            }
        }
        logger.info("[DB Tool] countMailboxEventsInPeriod({}) -> {} across {} of {} shard(s), window={}",
            typeCode, total, tablesQueried, tables.size(), w.label());
        return eventLabel + " events (TYPE='" + typeCode + "') " + w.label() + ", window "
            + w.start() + " to " + w.end() + ", summed across " + tablesQueried + " of "
            + tables.size() + " mailbox-log shard(s): " + total;
    }

    @Tool(description = "Get the count of NEW SUBSCRIBE EVENTS in a relative time period — use "
        + "for ANY relative-time phrasing: 'last 24 hours', 'last N hours', 'last N days', "
        + "'yesterday', 'today', 'this week'. Pass the period PHRASE AS-IS (e.g. 'last 24 "
        + "hours', 'yesterday') — do NOT convert it to a date or timestamp yourself, this tool "
        + "resolves the exact window from real server time internally; the model doing its own "
        + "date math here is exactly the bug this tool exists to prevent. This is the ONLY "
        + "correct tool for these phrasings — never answer them with getTotalSubscriberCount "
        + "(current-total snapshot, no time filter at all) or getSubscriberCountForTables (a "
        + "user-named single shard, never for an aggregate/time question). Reads "
        + "vcc_mailbox_log's real subscribe-event log (TYPE='S', timestamped by REQUEST_DATE) "
        + "summed across ALL mailbox-log shards — NOT vcc_subscription_master's DATE_REGISTERED, "
        + "which only reflects each subscriber's most-recent registration and cannot answer a "
        + "rolling-window question correctly.")
    public String getSubscriptionsInPeriod(String period) {
        logger.info("[DB Tool] getSubscriptionsInPeriod called with period={}", period);
        return countMailboxEventsInPeriod(period, "S", "Subscribe");
    }

    @Tool(description = "Get the count of UNSUBSCRIBE EVENTS in a relative time period — use for "
        + "ANY relative-time phrasing: 'last 24 hours', 'last N hours', 'last N days', "
        + "'yesterday', 'today', 'this week', for unsubscribe/cancellation questions ('how many "
        + "unsubscribed', 'how many unsub', 'cancellations'). Pass the period PHRASE AS-IS (e.g. "
        + "'last 24 hours', 'yesterday') — do NOT convert it to a date or timestamp yourself, "
        + "this tool resolves the exact window from real server time internally. Reads "
        + "vcc_mailbox_log's real unsubscribe-event log (TYPE='U', timestamped by REQUEST_DATE) "
        + "summed across ALL mailbox-log shards. Never answer this with getSubscriptionBreakdown "
        + "alone unless a channel/service breakdown was specifically asked for — this tool gives "
        + "the plain time-windowed total directly.")
    public String getUnsubscriptionsInPeriod(String period) {
        logger.info("[DB Tool] getUnsubscriptionsInPeriod called with period={}", period);
        return countMailboxEventsInPeriod(period, "U", "Unsubscribe");
    }

    @Tool(description = "Get the count of subscribers whose EXPIRY_DATE matches a given date — "
        + "use for any EXPIRY question ('expire on X', 'expiring on X', 'expire by X', "
        + "'how many subscriptions expire before X'). Pass the date EXACTLY as the user wrote "
        + "it, including if they gave no year. Pass comparison as 'on' (exact date — the "
        + "default if unsure), 'by'/'before' (that date or earlier), or 'after' (that date or "
        + "later). A FUTURE date is NORMAL and VALID here — expiry dates are usually in the "
        + "future, so unlike getSubscriberCountAsOfDate this tool does NOT reject future dates. "
        + "NEVER use getSubscriberCountAsOfDate for an expiry question and never use this tool "
        + "for a registration question — they read different columns and answer different "
        + "questions.")
    public String getSubscribersExpiringOn(String date, String comparison) {
        logger.info("[DB Tool] getSubscribersExpiringOn called with date={}, comparison={}", date, comparison);
        ParsedDate parsed = parseFlexibleDate(date);
        if (!parsed.ok()) return parsed.clarifyMessage();

        String cmp = comparison == null ? "" : comparison.trim().toLowerCase();
        String sql;
        Object bindValue;
        String label;
        if (cmp.contains("by") || cmp.contains("before")) {
            sql = " WHERE EXPIRY_DATE <= ?";
            bindValue = parsed.date().atTime(23, 59, 59);
            label = "on or before " + parsed.date();
        } else if (cmp.contains("after")) {
            sql = " WHERE EXPIRY_DATE >= ?";
            bindValue = parsed.date().atStartOfDay();
            label = "on or after " + parsed.date();
        } else {
            sql = " WHERE DATE(EXPIRY_DATE) = ?";
            bindValue = parsed.date();
            label = "on " + parsed.date();
        }

        try {
            long total = 0;
            for (String table : subscriptionTablesToScan()) {
                Long c = jdbcTemplate.queryForObject("SELECT COUNT(*) FROM " + table + sql, Long.class, bindValue);
                total += (c != null ? c : 0);
            }
            return "Subscriptions expiring " + label + ": " + total;
        } catch (Exception e) {
            logger.warn("Error in getSubscribersExpiringOn('{}', '{}'): {}", date, comparison, e.getMessage());
            return "Error: " + e.getMessage();
        }
    }

    @Tool(description = "Get subscriber count for one or more SPECIFIC subscription tables the user names by number 0-9 (for example 'vcc_subscription_master_0', or just '0', or several like '0,1'). Use ONLY when the user explicitly names specific table(s) in their question. NEVER use this for a general/ambiguous count question ('how many subscribers', 'how many subscribed') just because you are unsure which shard to check — a total-subscription question always means ALL 10 shards summed together, never a single shard chosen by you. For the overall total use getTotalSubscriberCount; for a time-windowed count use getSubscriptionsInPeriod or getUnsubscriptionsInPeriod.")
    public String getSubscriberCountForTables(String tableIdentifiers) {
        logger.info("[DB Tool] getSubscriberCountForTables called with: {}", tableIdentifiers);
        if (tableIdentifiers == null || tableIdentifiers.isBlank()) {
            return "Please specify a table number between 0 and 9.";
        }
        // Each subscription table index is a single digit 0-9, so every digit in the
        // input maps to one table. Build the name only from validated ints (no injection).
        java.util.LinkedHashSet<Integer> indexes = new java.util.LinkedHashSet<>();
        for (char c : tableIdentifiers.toCharArray()) {
            if (c >= '0' && c <= '9') indexes.add(c - '0');
        }
        if (indexes.isEmpty()) {
            return "Please specify a table number between 0 and 9.";
        }
        StringBuilder result = new StringBuilder();
        for (int idx : indexes) {
            String table = TABLE_PREFIX + idx;
            try {
                Long count = jdbcTemplate.queryForObject("SELECT COUNT(*) FROM " + table, Long.class);
                result.append("Subscribers in ").append(table).append(": ")
                      .append(count != null ? count : 0).append("\n");
            } catch (Exception e) {
                result.append("Error querying ").append(table).append(": ").append(e.getMessage()).append("\n");
            }
        }
        return result.toString().trim();
    }

    @Tool(description = "List ALL tables in the VCC database, with the total number of tables. Use when asked: how many tables, show tables, list tables, total tables, what tables are there.")
    public String listAllTables() {
        logger.info("[DB Tool] listAllTables called");
        try {
            List<String> names = jdbcTemplate.queryForList(
                "SELECT table_name FROM information_schema.tables WHERE table_schema = DATABASE() ORDER BY table_name",
                String.class);
            StringBuilder sb = new StringBuilder("The VCC database has ").append(names.size()).append(" tables:\n");
            for (String n : names) sb.append("- ").append(n).append("\n");
            return sb.toString().trim();
        } catch (Exception e) {
            return "Error listing tables: " + e.getMessage();
        }
    }

    @Tool(description = "Get the row count of ANY table in the VCC database by its exact table name (e.g. vcc_fwd_call_logs, vcc_rate_plan, mca_call_detail, vcc_mailbox_log). Use when the user asks how many rows/records/count a specific named table has.")
    public String getRowCountForTable(String tableName) {
        logger.info("[DB Tool] getRowCountForTable called with: {}", tableName);
        if (tableName == null || tableName.isBlank()) {
            return "Please provide a table name.";
        }
        String t = tableName.trim();
        // strict identifier validation — reject anything that isn't a plain table name
        if (!t.matches("[A-Za-z0-9_]+")) {
            return "Invalid table name: " + tableName;
        }
        try {
            // confirm the table really exists in the current schema (parameterized, safe)
            Integer exists = jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM information_schema.tables WHERE table_schema = DATABASE() AND table_name = ?",
                Integer.class, t);
            if (exists == null || exists == 0) {
                return "Table '" + t + "' does not exist in the VCC database.";
            }
            // t is validated [A-Za-z0-9_] AND confirmed to exist — safe to inline (backtick-quoted)
            Long count = jdbcTemplate.queryForObject("SELECT COUNT(*) FROM `" + t + "`", Long.class);
            return t + ": " + (count != null ? count : 0);
        } catch (Exception e) {
            return "Error counting " + t + ": " + e.getMessage();
        }
    }

    @Tool(description = "Describe a table's columns (name and type) by exact table name. Call this to learn a table's structure before writing a query against it.")
    public String describeTable(String tableName) {
        logger.info("[DB Tool] describeTable called with: {}", tableName);
        if (tableName == null || !tableName.trim().matches("[A-Za-z0-9_]+")) {
            return "Invalid table name.";
        }
        String t = tableName.trim();
        try {
            List<Map<String, Object>> cols = jdbcTemplate.queryForList(
                "SELECT column_name, data_type FROM information_schema.columns " +
                "WHERE table_schema = DATABASE() AND table_name = ? ORDER BY ordinal_position", t);
            if (cols.isEmpty()) return "Table '" + t + "' does not exist in the VCC database.";
            StringBuilder sb = new StringBuilder("Columns of ").append(t).append(":\n");
            for (Map<String, Object> c : cols) {
                sb.append("- ").append(c.get("column_name")).append(" (").append(c.get("data_type")).append(")\n");
            }
            return sb.toString().trim();
        } catch (Exception e) {
            return "Error describing " + t + ": " + e.getMessage();
        }
    }

    @Tool(description = "Run a single READ-ONLY SQL SELECT against the VCC database and return the rows. Use this to answer ANY data question the other tools do not directly cover. Only a single SELECT/WITH statement is allowed.")
    public String runSelectQuery(String sql) {
        logger.info("[DB Tool] runSelectQuery called, sql={}", brief(sql, 500));
        long t0 = System.currentTimeMillis();
        String out = executeGuardedSelect(sql, jdbcTemplate);
        long ms = System.currentTimeMillis() - t0;
        boolean rejected = out.startsWith("Only ") || out.startsWith("Disallowed")
                || out.startsWith("File operations") || out.startsWith("No query");
        if (rejected) {
            logger.warn("[DB Tool] runSelectQuery REJECTED by read-only guard in {} ms: {}", ms, out);
        } else if (out.startsWith("Query error")) {
            logger.warn("[DB Tool] runSelectQuery FAILED in {} ms: {}", ms, brief(out, 300));
        } else {
            logger.info("[DB Tool] runSelectQuery ok in {} ms", ms);
        }
        return out;
    }

    /** Shared read-only guard + formatter. Rejects anything that is not a single
     *  SELECT/WITH statement or that touches files/DDL/DML, and caps rows. */
    static String executeGuardedSelect(String sql, JdbcTemplate jdbc) {
        if (sql == null || sql.isBlank()) return "No query provided.";
        String q = sql.trim();
        if (q.endsWith(";")) q = q.substring(0, q.length() - 1).trim();
        if (q.contains(";")) return "Only a single statement is allowed.";
        String lower = q.toLowerCase();
        if (!(lower.startsWith("select") || lower.startsWith("with"))) {
            return "Only read-only SELECT queries are allowed.";
        }
        String[] banned = {"insert", "update", "delete", "drop", "alter", "create",
            "truncate", "replace", "grant", "revoke"};
        for (String b : banned) {
            if (lower.matches(".*\\b" + b + "\\b.*")) return "Disallowed keyword in query: " + b;
        }
        if (lower.contains("outfile") || lower.contains("dumpfile") || lower.contains("load_file")) {
            return "File operations are not allowed.";
        }
        if (!lower.contains(" limit ")) q = q + " LIMIT 200";
        try {
            List<Map<String, Object>> rows = jdbc.queryForList(q);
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

    @Tool(description = "Get the total number of services from vcc_rate_plan. Use when asked: how many services, total services, how many service types.")
    public String getTotalServiceCount() {
        logger.info("[DB Tool] getTotalServiceCount called");
        try {
            List<Map<String, Object>> rows = jdbcTemplate.queryForList(
                "SELECT SERVICE_TYPE, plan_name, remarks FROM vcc_rate_plan ORDER BY SERVICE_TYPE"
            );
            if (rows.isEmpty()) return "No services found.";
            StringBuilder result = new StringBuilder("Total services: ").append(rows.size()).append("\n\n");
            result.append("Available Services:\n");
            for (Map<String, Object> row : rows) {
                result.append("  Service Type: ").append(row.get("SERVICE_TYPE"))
                      .append(" | Name: ").append(row.get("plan_name"))
                      .append(" | Description: ").append(row.get("remarks")).append("\n");
            }
            return result.toString();
        } catch (Exception e) {
            return "Error: " + e.getMessage();
        }
    }

    @Tool(description = "Get subscriber count by SERVICE_TYPE code or name. Accepts: 0010, 0100, 0001, voicemail, voicenote, mca. Searches all 10 subscriber tables.")
    public String getSubscriberCountByServiceType(String serviceTypeOrName) {
        logger.info("[DB Tool] getSubscriberCountByServiceType called with: {}", serviceTypeOrName);
        String serviceType = resolveServiceType(serviceTypeOrName.trim());
        String serviceName = resolveServiceName(serviceType);
        long total = 0;
        for (int i = 0; i < TABLE_COUNT; i++) {
            String table = TABLE_PREFIX + i;
            try {
                Long count = jdbcTemplate.queryForObject(
                    "SELECT COUNT(*) FROM " + table + " WHERE SERVICE_TYPE = ?", Long.class, serviceType);
                total += (count != null) ? count : 0;
            } catch (Exception e) {
                logger.warn("Could not query {}: {}", table, e.getMessage());
            }
        }
        return "Subscribers for " + serviceName + ": " + total;
    }

    @Tool(description = "Get service info (SERVICE_TYPE, name, status, expiry) for a given MSISDN phone number. Searches all 10 subscriber tables. Use when asked: which service is active for number X, what service does X have.")
    public String getServiceForMsisdn(String msisdn) {
        logger.info("[DB Tool] getServiceForMsisdn called with msisdn={}", mask(msisdn));
        String clean = msisdn.trim().replaceAll("[^0-9]", "");
        List<String> tables = subscriptionTablesToScan();
        if (tables.isEmpty()) {
            logger.error("[DB Tool] getServiceForMsisdn: no subscriber table found (schema mode={})",
                subscriptionSchema.mode());
            return "Subscriber table not found — this deployment has neither vcc_subscription_master "
                + "nor vcc_subscription_master_0..9. Cannot look up MSISDN " + clean + ".";
        }
        StringBuilder result = new StringBuilder();
        int found = 0;
        for (String table : tables) {
            try {
                List<Map<String, Object>> rows = jdbcTemplate.queryForList(
                    "SELECT m.MSISDN, m.SERVICE_TYPE, m.STATUS, m.EXPIRY_DATE, r.plan_name, r.remarks " +
                    "FROM " + table + " m LEFT JOIN vcc_rate_plan r ON m.SERVICE_TYPE = r.SERVICE_TYPE " +
                    "WHERE m.MSISDN = ?", clean);
                for (Map<String, Object> row : rows) {
                    found++;
                    String status = "A".equalsIgnoreCase(String.valueOf(row.get("STATUS"))) ? "Active" : "Inactive";
                    result.append("MSISDN       : ").append(clean).append("\n")
                          .append("Service Type : ").append(row.get("SERVICE_TYPE")).append("\n")
                          .append("Service Name : ").append(row.get("plan_name")).append("\n")
                          .append("Description  : ").append(row.get("remarks")).append("\n")
                          .append("Status       : ").append(status).append("\n")
                          .append("Expiry Date  : ").append(row.get("EXPIRY_DATE")).append("\n---\n");
                }
            } catch (Exception e) {
                logger.warn("Error querying {}: {}", table, e.getMessage());
            }
        }
        logger.info("[DB Tool] getServiceForMsisdn msisdn={} -> {} record(s) across {} table(s) (mode={})",
                mask(clean), found, tables.size(), subscriptionSchema.mode());
        return found == 0
            ? "No service found for MSISDN: " + clean
            : "Services for " + clean + " (" + found + " record(s)):\n\n" + result;
    }

    @Tool(description = "Get full subscriber details (status, rate plan, expiry, registration date) for a phone number. Searches all 10 subscriber tables.")
    public String getSubscriberByMsisdn(String msisdn) {
        logger.info("[DB Tool] getSubscriberByMsisdn called with msisdn={}", mask(msisdn));
        String clean = msisdn.trim().replaceAll("[^0-9]", "");
        List<String> tables = subscriptionTablesToScan();
        if (tables.isEmpty()) {
            logger.error("[DB Tool] getSubscriberByMsisdn: no subscriber table found (schema mode={})",
                subscriptionSchema.mode());
            return "Subscriber table not found — this deployment has neither vcc_subscription_master "
                + "nor vcc_subscription_master_0..9. Cannot look up MSISDN " + clean + ".";
        }
        StringBuilder result = new StringBuilder();
        int found = 0;
        for (String table : tables) {
            try {
                List<Map<String, Object>> rows = jdbcTemplate.queryForList(
                    "SELECT MSISDN, SERVICE_TYPE, STATUS, RATE_PLAN, EXPIRY_DATE, DATE_REGISTERED " +
                    "FROM " + table + " WHERE MSISDN = ?", clean);
                for (Map<String, Object> row : rows) {
                    found++;
                    result.append("Found in ").append(table).append(":\n")
                          .append("  MSISDN         : ").append(row.get("MSISDN")).append("\n")
                          .append("  SERVICE_TYPE   : ").append(row.get("SERVICE_TYPE")).append("\n")
                          .append("  STATUS         : ").append(row.get("STATUS")).append("\n")
                          .append("  RATE_PLAN      : ").append(row.get("RATE_PLAN")).append("\n")
                          .append("  EXPIRY_DATE    : ").append(row.get("EXPIRY_DATE")).append("\n")
                          .append("  DATE_REGISTERED: ").append(row.get("DATE_REGISTERED")).append("\n\n");
                }
            } catch (Exception e) {
                logger.warn("Error querying {}: {}", table, e.getMessage());
            }
        }
        logger.info("[DB Tool] getSubscriberByMsisdn msisdn={} -> {} record(s) across {} table(s) (mode={})",
                mask(clean), found, tables.size(), subscriptionSchema.mode());
        return found == 0
            ? "No subscriber found for MSISDN: " + clean
            : "Subscriber info for " + clean + " (" + found + " record(s)):\n\n" + result;
    }

    /** Data sources with no live/usable content in this environment (Phase 0 audit) —
     *  labelled explicitly rather than silently querying and returning an empty result,
     *  which would be indistinguishable from "this subscriber has none". */
    private static final String[] TRACE_GAP_SECTIONS = {
        "RECENT CALLS\n  Not available — no live data source (vcc_fwd_call_logs contains only "
            + "synthetic seed data, not live traffic — confirmed in Phase 0 audit).",
        "MISSED CALL ALERT (MCA) EVENTS\n  Not available — no live data source (mca_call_detail "
            + "has no usable event history in this environment).",
        "RECORDING METADATA (duration, filename)\n  Not available — no live data source (no "
            + "per-subscriber recording-metadata table exists; the only recording tables are "
            + "daily aggregates with no MSISDN column).",
        "HLR / CHARGING HISTORY\n  Not available — no live data source (HLR/charging tables are "
            + "point-in-time snapshots, not per-lookup event logs — confirmed in Phase 0 audit)."
    };

    @Tool(description = "Get a FULL diagnostic trace for one MSISDN: subscription status across "
        + "all its services (richer than getServiceForMsisdn — includes rate plan id, registration "
        + "date, service flag, last visit time) plus voicemail/voicenote mailbox activity history. "
        + "Also explicitly reports which other data sources (call logs, MCA events, recording "
        + "metadata, HLR/charging history) have NO live data available, so the answer is honest "
        + "about data gaps instead of silent. Use for 'full trace', 'complete picture', "
        + "'diagnostic', 'troubleshoot', or 'everything about' a phone number. For a quick "
        + "'which service is active' question, use getServiceForMsisdn instead — do not use this "
        + "heavier tool for that.")
    public String traceMsisdn(String msisdn) {
        logger.info("[DB Tool] traceMsisdn called with msisdn={}", mask(msisdn));
        long t0 = System.currentTimeMillis();
        String clean = msisdn.trim().replaceAll("[^0-9]", "");
        if (clean.isEmpty()) {
            return "Invalid MSISDN.";
        }

        List<String> candidates = subscriptionTablesForTrace(clean);
        if (candidates.isEmpty()) {
            logger.error("[DB Tool] traceMsisdn: no subscriber table found (schema mode={})", subscriptionSchema.mode());
            return "Subscriber table not found — this deployment has neither vcc_subscription_master "
                + "nor vcc_subscription_master_0..9. Cannot trace MSISDN " + clean + ".";
        }
        boolean sharded = subscriptionSchema.mode() == SchemaMode.SHARDED;

        StringBuilder sb = new StringBuilder();
        sb.append("MSISDN Trace: ").append(clean)
          .append(sharded ? " (shard " + candidates.get(0).substring(TABLE_PREFIX.length()) + ")" : " (single-table deployment)")
          .append("\n\n");

        sb.append("SUBSCRIPTIONS\n");
        boolean shardDrift = false;
        List<Map<String, Object>> subRows = queryShardSubscriptions(candidates.get(0), clean);
        if (subRows.isEmpty() && sharded) {
            // Safety net, not the default path: the shard key is verified (last digit of
            // MSISDN, checked against real vcc_subscription_master/_auth_user/_mailbox_log
            // data with zero mismatches) — this fallback exists only to catch drift, which
            // it should never actually need to do. Not applicable in SINGLE_TABLE mode:
            // there's only one table, so there's nothing to fall back to.
            for (int idx = 1; idx < candidates.size() && subRows.isEmpty(); idx++) {
                List<Map<String, Object>> fallback = queryShardSubscriptions(candidates.get(idx), clean);
                if (!fallback.isEmpty()) {
                    logger.warn("[DB Tool] traceMsisdn SHARD DRIFT: msisdn={} expected {} but found in {}",
                        mask(clean), candidates.get(0), candidates.get(idx));
                    subRows = fallback;
                    shardDrift = true;
                }
            }
        }
        if (subRows.isEmpty()) {
            sb.append("  No subscription record found.\n");
        } else {
            for (Map<String, Object> row : subRows) {
                String status = "A".equalsIgnoreCase(String.valueOf(row.get("STATUS"))) ? "Active" : "Inactive";
                sb.append("  Service: ").append(row.get("plan_name")).append(" (").append(row.get("SERVICE_TYPE")).append(")")
                  .append(" | Status: ").append(status)
                  .append(" | Rate Plan: ").append(row.get("RATE_PLAN"))
                  .append(" | Registered: ").append(row.get("DATE_REGISTERED"))
                  .append(" | Expiry: ").append(row.get("EXPIRY_DATE"))
                  .append(" | Last Visit: ").append(row.get("LAST_VISIT_TIME"))
                  .append(" | Service Flag: ").append(row.get("SERVICE_FLAG"))
                  .append("\n");
            }
        }

        sb.append("\nMAILBOX ACTIVITY (voicemail/voicenote, last 5)\n");
        int mailboxRows = 0;
        String mailboxTable = mailboxTableFor(clean);
        if (mailboxTable == null) {
            logger.error("[DB Tool] traceMsisdn: no mailbox log table found (schema mode={})", mailboxSchema.mode());
            sb.append("  Not available — no vcc_mailbox_log table (sharded or single) found in this deployment.\n");
        } else {
            try {
                List<Map<String, Object>> rows = jdbcTemplate.queryForList(
                    "SELECT REQUEST_DATE, INTERFACE, MAILBOX_TYPE, SERVICE_TYPE, DESCRIPTION, TYPE " +
                    "FROM " + mailboxTable + " WHERE MSISDN = ? ORDER BY REQUEST_DATE DESC LIMIT 5", clean);
                mailboxRows = rows.size();
                if (rows.isEmpty()) {
                    sb.append("  No mailbox activity recorded.\n");
                } else {
                    for (Map<String, Object> row : rows) {
                        String iface = "I".equals(row.get("INTERFACE")) ? "IVR" : "W".equals(row.get("INTERFACE")) ? "Web" : String.valueOf(row.get("INTERFACE"));
                        sb.append("  ").append(row.get("REQUEST_DATE"))
                          .append(" | ").append(row.get("DESCRIPTION"))
                          .append(" via ").append(iface)
                          .append(" | ").append(row.get("MAILBOX_TYPE")).append("/").append(row.get("SERVICE_TYPE"))
                          .append("\n");
                    }
                }
            } catch (Exception e) {
                logger.warn("[DB Tool] traceMsisdn: error querying {}: {}", mailboxTable, e.getMessage());
                sb.append("  Error retrieving mailbox activity: ").append(e.getMessage()).append("\n");
            }
        }

        for (String gap : TRACE_GAP_SECTIONS) {
            sb.append("\n").append(gap).append("\n");
        }

        logger.info("[DB Tool] traceMsisdn msisdn={} -> {} subscription row(s), {} mailbox row(s){} in {} ms",
            mask(clean), subRows.size(), mailboxRows, shardDrift ? " [SHARD DRIFT]" : "", System.currentTimeMillis() - t0);
        return sb.toString();
    }

    /** Shared by traceMsisdn's direct-shard query and its drift-detection fallback. */
    private List<Map<String, Object>> queryShardSubscriptions(String table, String msisdn) {
        try {
            return jdbcTemplate.queryForList(
                "SELECT m.SERVICE_TYPE, m.STATUS, m.EXPIRY_DATE, m.RATE_PLAN, m.DATE_REGISTERED, " +
                "m.SERVICE_FLAG, m.LAST_VISIT_TIME, r.plan_name, r.remarks " +
                "FROM " + table + " m LEFT JOIN vcc_rate_plan r ON m.SERVICE_TYPE = r.SERVICE_TYPE " +
                "WHERE m.MSISDN = ?", msisdn);
        } catch (Exception e) {
            logger.warn("[DB Tool] traceMsisdn: error querying {}: {}", table, e.getMessage());
            return List.of();
        }
    }

    @Tool(description = "Get rate plan details from vcc_rate_plan by SERVICE_TYPE code (0010, 0100, 0001) or plan_id or plan name.")
    public String getPlanInfo(String planIdentifier) {
        logger.info("[DB Tool] getPlanInfo called with: {}", planIdentifier);
        String cleaned = planIdentifier.trim();
        List<Map<String, Object>> rows;
        try {
            rows = jdbcTemplate.queryForList(
                "SELECT plan_id, plan_name, SERVICE_TYPE, SUB_CODE, sub_validity, RENEW, renew_validity, remarks, scope " +
                "FROM vcc_rate_plan WHERE SERVICE_TYPE = ?", cleaned);
            if (rows.isEmpty()) {
                try {
                    int id = Integer.parseInt(cleaned);
                    rows = jdbcTemplate.queryForList(
                        "SELECT plan_id, plan_name, SERVICE_TYPE, SUB_CODE, sub_validity, RENEW, renew_validity, remarks, scope " +
                        "FROM vcc_rate_plan WHERE plan_id = ?", id);
                } catch (NumberFormatException e) {
                    rows = jdbcTemplate.queryForList(
                        "SELECT plan_id, plan_name, SERVICE_TYPE, SUB_CODE, sub_validity, RENEW, renew_validity, remarks, scope " +
                        "FROM vcc_rate_plan WHERE plan_name LIKE ?", "%" + cleaned + "%");
                }
            }
        } catch (Exception e) {
            return "Error fetching plan: " + e.getMessage();
        }
        if (rows.isEmpty()) return "No plan found for: " + planIdentifier;
        StringBuilder result = new StringBuilder("Rate Plan Information:\n\n");
        for (Map<String, Object> row : rows) {
            result.append("Plan ID              : ").append(row.get("plan_id")).append("\n")
                  .append("Plan Name            : ").append(row.get("plan_name")).append("\n")
                  .append("Service Type         : ").append(row.get("SERVICE_TYPE")).append("\n")
                  .append("Sub Validity (days)  : ").append(row.get("sub_validity")).append("\n")
                  .append("Renew Validity (days): ").append(row.get("renew_validity")).append("\n")
                  .append("Remarks              : ").append(row.get("remarks")).append("\n")
                  .append("Scope                : ").append(row.get("scope")).append("\n---\n");
        }
        return result.toString();
    }

    @Tool(description = "List all rate plans from vcc_rate_plan table with their IDs, names, service types and validity. Use when asked: list all plans, show all rate plans.")
    public String getAllRatePlans() {
        logger.info("[DB Tool] getAllRatePlans called");
        try {
            List<Map<String, Object>> rows = jdbcTemplate.queryForList(
                "SELECT plan_id, plan_name, SERVICE_TYPE, sub_validity, renew_validity, remarks FROM vcc_rate_plan ORDER BY plan_id");
            if (rows.isEmpty()) return "No rate plans found.";
            StringBuilder result = new StringBuilder("All Rate Plans:\n\n");
            for (Map<String, Object> row : rows) {
                result.append("Plan ID: ").append(row.get("plan_id"))
                      .append(" | Name: ").append(row.get("plan_name"))
                      .append(" | Service Type: ").append(row.get("SERVICE_TYPE"))
                      .append(" | Sub Validity: ").append(row.get("sub_validity")).append(" days")
                      .append(" | Renew Validity: ").append(row.get("renew_validity")).append(" days")
                      .append(" | Remarks: ").append(row.get("remarks")).append("\n");
            }
            return result.toString();
        } catch (Exception e) {
            return "Error: " + e.getMessage();
        }
    }

    @Tool(description = "Get the CHARGE/PRICING amount in rupees for a service — pass "
        + "'voicemail', 'voicenote', 'mca', 'all', or SEVERAL separated by commas/'and' "
        + "(e.g. 'voicemail, mca' or 'voicemail and mca') to get all of them in ONE call. "
        + "Returns each service's real subscription charge, joined from "
        + "vcc_rate_plan.SUB_CODE to vcc_charging_code.CHARGING_CODE — the NUMERIC code is "
        + "authoritative; vcc_charging_code.CHARGING_CODE_NAME is misleading/mislabeled text "
        + "(every row says 'MCA...' regardless of which service it actually prices) and must "
        + "NEVER be used to match a service to a charge. Also reports the renewal charge "
        + "separately (from vcc_rate_plan.RENEW) when one is defined, clearly labelled as a "
        + "distinct charge, not blended into the subscription amount. This is the ONLY "
        + "correct tool for 'charges', 'charge', 'cost', 'price', 'pricing', or 'rate' "
        + "questions about a service. Returns real rupee amounts, or an explicit statement "
        + "that no charge is defined — NEVER a row/record count, and never invent an amount. "
        + "Do NOT fall back to document search or general knowledge for pricing.")
    public String getServiceCharges(String serviceTypeOrName) {
        logger.info("[DB Tool] getServiceCharges called with: {}", serviceTypeOrName);

        // Accept one or several services in a single call ("voicemail, mca", "voicemail and
        // mca") — split on commas/"and"/whitespace runs, resolve each token independently, and
        // dedupe. An unresolvable token is silently dropped rather than poisoning the whole
        // filter (matches this file's graceful-degradation style elsewhere).
        java.util.LinkedHashSet<String> filters = new java.util.LinkedHashSet<>();
        boolean wantsAll = serviceTypeOrName == null || serviceTypeOrName.isBlank();
        if (!wantsAll) {
            for (String token : serviceTypeOrName.trim().toLowerCase()
                    .split("\\s*,\\s*|\\s+and\\s+|\\s*/\\s*")) {
                if (token.isBlank()) continue;
                if (token.equals("all")) { wantsAll = true; break; }
                String resolved = resolveServiceType(token.trim());
                if (resolved.matches("\\d{4}")) filters.add(resolved); // only keep real SERVICE_TYPE codes
            }
            if (filters.isEmpty() && !wantsAll) {
                return "Could not match '" + serviceTypeOrName + "' to voicemail, voicenote, or MCA.";
            }
        }

        // The join everyone assumes is by name is WRONG — vcc_charging_code.CHARGING_CODE_NAME
        // is mislabeled (every row reads "MCA..." regardless of which service it prices).
        // Verified live: vcc_rate_plan.SUB_CODE = vcc_charging_code.CHARGING_CODE is the real,
        // authoritative numeric link (voicemail SUB_CODE=5 -> code 5 -> Rs 0.20, MCA
        // SUB_CODE=7 -> code 7 -> Rs 2.00, voicenote SUB_CODE=5 -> code 5 -> Rs 0.20). RENEW is
        // joined the same way but reported as a separate line, never blended into "the charge".
        List<Map<String, Object>> plans;
        try {
            String base = "SELECT r.plan_id, r.plan_name, r.SERVICE_TYPE, r.remarks, "
                + "sc.AMOUNT_PRE AS sub_amount, rc.AMOUNT_PRE AS renew_amount "
                + "FROM vcc_rate_plan r "
                + "LEFT JOIN vcc_charging_code sc ON r.SUB_CODE = sc.CHARGING_CODE "
                + "LEFT JOIN vcc_charging_code rc ON r.RENEW = rc.CHARGING_CODE ";
            if (wantsAll) {
                plans = jdbcTemplate.queryForList(base + "ORDER BY r.plan_id");
            } else {
                String placeholders = String.join(",", java.util.Collections.nCopies(filters.size(), "?"));
                plans = jdbcTemplate.queryForList(
                    base + "WHERE r.SERVICE_TYPE IN (" + placeholders + ") ORDER BY r.plan_id",
                    filters.toArray());
            }
        } catch (Exception e) {
            logger.warn("[DB Tool] getServiceCharges: error querying vcc_rate_plan: {}", e.getMessage());
            return "Error querying rate plans: " + e.getMessage();
        }
        if (plans.isEmpty()) {
            return "No rate plan found for: " + serviceTypeOrName;
        }

        StringBuilder sb = new StringBuilder("SERVICE CHARGES (rupees)\n\n");
        for (Map<String, Object> plan : plans) {
            String svcType = String.valueOf(plan.get("SERVICE_TYPE"));
            sb.append(resolveServiceName(svcType)).append(" — ").append(plan.get("plan_name"));
            if (plan.get("remarks") != null) sb.append(" (").append(plan.get("remarks")).append(")");
            sb.append("\n");

            Object subAmount = plan.get("sub_amount");
            if (subAmount != null) {
                sb.append("  Subscription: Rs ").append(subAmount).append("\n");
            } else {
                sb.append("  No subscription charge amount is defined for this service.\n");
            }
            Object renewAmount = plan.get("renew_amount");
            if (renewAmount != null) {
                sb.append("  Renewal (separate charge): Rs ").append(renewAmount).append("\n");
            }
            sb.append("\n");
        }
        logger.info("[DB Tool] getServiceCharges -> {} plan(s), filters={}", plans.size(), wantsAll ? "all" : filters);
        return sb.toString().trim();
    }

    @Tool(description = "Get the number of calls handled in the last 1 minute from vcc_fwd_call_logs. Use ONLY for the current/right-now snapshot (\"how many calls right now\", \"live calls\", \"current call volume\"). For any OTHER time span — 1 hour, 24 hours, today, this week, etc. — call getCallCountForPeriod instead. NEVER estimate or extrapolate a different period's count from this tool's result.")
    public String getLiveCallCount() {
        logger.info("[DB Tool] getLiveCallCount called");
        try {
            Long count = jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM vcc_fwd_call_logs WHERE CALL_TIME >= NOW() - INTERVAL 1 MINUTE", Long.class);
            return "Calls in the last 1 minute: " + (count != null ? count : 0);
        } catch (Exception e) {
            logger.warn("Error querying vcc_fwd_call_logs: {}", e.getMessage());
            return "Error: " + e.getMessage();
        }
    }

    private static final java.util.regex.Pattern PERIOD_PATTERN =
        java.util.regex.Pattern.compile("(\\d+)\\s*(minute|hour|day|week)s?");

    /** Whitelisted SQL interval units only — never interpolate the caller's raw text into the
     *  query. amount is always a validated small integer; unit is always one of these four
     *  literals. This is the only place INTERVAL is built from user-influenced input. */
    private enum PeriodUnit { MINUTE, HOUR, DAY, WEEK }

    @Tool(description = "Get the real count of calls in vcc_fwd_call_logs for an arbitrary time window — always runs a fresh, correctly time-bounded query, never a guess. Pass the period as free text: '1 hour', '2 hours', '30 minutes', '24 hours', '1 day', '7 days', 'this week', or 'today'. Use this for ANY call-count question that is not exactly \"right now\"/\"live\" (that's getLiveCallCount). If you are unsure which period the user means, ask them rather than guessing.")
    public String getCallCountForPeriod(String period) {
        logger.info("[DB Tool] getCallCountForPeriod called with period={}", period);
        String normalized = period == null ? "" : period.trim().toLowerCase();
        try {
            if (normalized.isEmpty()) {
                return "Error: no time period given. Ask the user how far back to count (e.g. '1 hour', 'today').";
            }

            String sql;
            String label;
            if (normalized.contains("today")) {
                sql = "SELECT COUNT(*) FROM vcc_fwd_call_logs WHERE CALL_TIME >= CURDATE()";
                label = "today";
            } else if (normalized.contains("week")) {
                sql = "SELECT COUNT(*) FROM vcc_fwd_call_logs WHERE CALL_TIME >= NOW() - INTERVAL 7 DAY";
                label = "the last 7 days";
            } else {
                java.util.regex.Matcher m = PERIOD_PATTERN.matcher(normalized);
                if (!m.find()) {
                    return "Error: could not understand time period '" + period
                        + "'. Ask the user to clarify (e.g. '1 hour', '30 minutes', 'today').";
                }
                int amount = Integer.parseInt(m.group(1));
                PeriodUnit unit = PeriodUnit.valueOf(m.group(2).toUpperCase());
                if (amount <= 0 || amount > 3650) {
                    return "Error: time period out of range: " + period;
                }
                sql = "SELECT COUNT(*) FROM vcc_fwd_call_logs WHERE CALL_TIME >= NOW() - INTERVAL " + amount + " " + unit.name();
                label = "the last " + amount + " " + unit.name().toLowerCase() + (amount == 1 ? "" : "s");
            }

            Long count = jdbcTemplate.queryForObject(sql, Long.class);
            return "Calls in " + label + ": " + (count != null ? count : 0);
        } catch (Exception e) {
            logger.warn("Error in getCallCountForPeriod('{}'): {}", period, e.getMessage());
            return "Error: " + e.getMessage();
        }
    }

    @Tool(description = "Get subscriber count by status. Pass 'A' or 'active' for active, 'I' or 'inactive' for inactive. Searches all 10 tables.")
    public String getSubscriberCountByStatus(String status) {
        logger.info("[DB Tool] getSubscriberCountByStatus called with: {}", status);
        String s = status.trim().toUpperCase();
        if (s.equals("ACTIVE"))   s = "A";
        if (s.equals("INACTIVE")) s = "I";
        String label = "A".equals(s) ? "active" : "I".equals(s) ? "inactive" : s;
        long total = 0;
        for (int i = 0; i < TABLE_COUNT; i++) {
            String table = TABLE_PREFIX + i;
            try {
                Long count = jdbcTemplate.queryForObject(
                    "SELECT COUNT(*) FROM " + table + " WHERE STATUS = ?", Long.class, s);
                total += (count != null) ? count : 0;
            } catch (Exception e) {
                logger.warn("Error querying {}: {}", table, e.getMessage());
            }
        }
        return "Total " + label + " subscribers: " + total;
    }

    /** Channels/stages with no live data in this environment (checked, not assumed) — see
     *  Call Journey's (§10.2) and Phase 0's precedent: label explicitly rather than let an
     *  absent stage look like a real zero. */
    private static final String[] BREAKDOWN_GAP_SECTIONS = {
        "SMS CHANNEL\n  Not available — zero subscription events recorded via SMS in this "
            + "environment across the full mailbox-log history (2024-06 to present). SMS is "
            + "a real subscription channel per CLAUDE.md, but no row here has ever recorded one.",
        "USSD CHANNEL\n  Not available — zero subscription events recorded via USSD in this "
            + "environment across the same history, for the same reason as SMS above.",
        "HLR CHECK STAGE\n  Not available — no per-request HLR event exists; HLR tables "
            + "(vcc_hlr_active/vcc_hlr_inactive) are point-in-time snapshots, not attempt "
            + "records, so this stage cannot be counted or attributed to an outcome.",
        "CHARGING STAGE\n  Not available — the charging table (chg_response) exists but its "
            + "MSISDN population has zero overlap with real subscribers (checked against the "
            + "real prefixes 2217/2213), so no charging record can be attributed to a real "
            + "subscription event."
    };

    @Tool(description = "Get subscription STATISTICS: subscribed/unsubscribed counts broken "
        + "down by channel (IVR/Web) and service (voicemail/voicenote/MCA), optionally "
        + "filtered by channel, service type, and date range (YYYY-MM-DD). These are END-STATE "
        + "counts only — there is no request/HLR/charging stage data in this database, so this "
        + "tool does NOT show drop-off or conversion between stages, only final subscribed vs "
        + "unsubscribed totals. Use for 'subscription stats', 'subscription breakdown', 'how "
        + "many subscribed via X', 'subscribe vs unsubscribe' questions. This is NOT a funnel "
        + "tool — do not describe its output as funnel/drop-off analysis.")
    public String getSubscriptionBreakdown(String channel, String serviceType, String fromDate, String toDate) {
        logger.info("[DB Tool] getSubscriptionBreakdown called with channel={}, serviceType={}, fromDate={}, toDate={}",
            channel, serviceType, fromDate, toDate);
        long t0 = System.currentTimeMillis();

        String channelCode = resolveChannel(channel);
        String serviceCode = (serviceType == null || serviceType.isBlank()) ? null : resolveServiceType(serviceType.trim());
        String from = validDateOrNull(fromDate);
        String to = validDateOrNull(toDate);

        List<String> tables = mailboxTablesToScan();
        if (tables.isEmpty()) {
            logger.error("[DB Tool] getSubscriptionBreakdown: no mailbox log table found (schema mode={})", mailboxSchema.mode());
            return "Mailbox log table not found — this deployment has neither vcc_mailbox_log "
                + "nor vcc_mailbox_log_0..9.";
        }

        // key: INTERFACE|DESCRIPTION|SERVICE_TYPE -> count, merged across all scanned tables
        Map<String, Long> counts = new LinkedHashMap<>();
        for (String table : tables) {
            StringBuilder sql = new StringBuilder(
                "SELECT INTERFACE, DESCRIPTION, SERVICE_TYPE, COUNT(*) c FROM " + table + " WHERE 1=1");
            List<Object> params = new ArrayList<>();
            if (channelCode != null) { sql.append(" AND INTERFACE = ?"); params.add(channelCode); }
            if (serviceCode != null) { sql.append(" AND SERVICE_TYPE = ?"); params.add(serviceCode); }
            if (from != null) { sql.append(" AND REQUEST_DATE >= ?"); params.add(from); }
            if (to != null) { sql.append(" AND REQUEST_DATE <= ?"); params.add(to + " 23:59:59"); }
            sql.append(" GROUP BY INTERFACE, DESCRIPTION, SERVICE_TYPE");
            try {
                List<Map<String, Object>> rows = jdbcTemplate.queryForList(sql.toString(), params.toArray());
                for (Map<String, Object> row : rows) {
                    String key = row.get("INTERFACE") + "|" + row.get("DESCRIPTION") + "|" + row.get("SERVICE_TYPE");
                    long c = ((Number) row.get("c")).longValue();
                    counts.merge(key, c, Long::sum);
                }
            } catch (Exception e) {
                logger.warn("[DB Tool] getSubscriptionBreakdown: error querying {}: {}", table, e.getMessage());
            }
        }

        StringBuilder sb = new StringBuilder();
        sb.append("SUBSCRIPTION STATISTICS (end-state counts only — not a stage-by-stage funnel)\n");
        sb.append("Filters: channel=").append(channelCode == null ? "all" : channelLabel(channelCode))
          .append(", service=").append(serviceCode == null ? "all" : resolveServiceName(serviceCode))
          .append(", from=").append(from == null ? "(none)" : from)
          .append(", to=").append(to == null ? "(none)" : to)
          .append("\n\n");

        if (counts.isEmpty()) {
            sb.append("No subscription records matched these filters.\n");
        } else {
            // When the caller filtered to one channel/service, show only that line — not the
            // full grid with zeros for every category they explicitly excluded. Unfiltered
            // calls still get the full breakdown, since that's what "give me the breakdown"
            // without a filter is actually asking for.
            String[] channelsToShow = channelCode != null ? new String[]{channelCode} : new String[]{"I", "W"};
            String[] servicesToShow = serviceCode != null ? new String[]{serviceCode} : new String[]{"0010", "0100", "0001"};

            sb.append("BY CHANNEL\n");
            for (String ch : channelsToShow) {
                long sub = sumWhere(counts, ch, "SUBSCRIBED", null);
                long uns = sumWhere(counts, ch, "UNSUBSCRIBED", null);
                sb.append("  ").append(channelLabel(ch)).append(": Subscribed=").append(sub)
                  .append(", Unsubscribed=").append(uns).append("\n");
            }
            sb.append("\nBY SERVICE\n");
            for (String svc : servicesToShow) {
                long sub = sumWhere(counts, null, "SUBSCRIBED", svc);
                long uns = sumWhere(counts, null, "UNSUBSCRIBED", svc);
                sb.append("  ").append(resolveServiceName(svc)).append(" (").append(svc).append("): Subscribed=")
                  .append(sub).append(", Unsubscribed=").append(uns).append("\n");
            }
        }

        for (String gap : BREAKDOWN_GAP_SECTIONS) {
            sb.append("\n").append(gap).append("\n");
        }
        sb.append("\nNote: these are terminal subscribed/unsubscribed counts, not a "
            + "stage-by-stage funnel — no request/HLR/charging attempt data exists in this "
            + "environment to show drop-off before the final state.\n");

        logger.info("[DB Tool] getSubscriptionBreakdown -> {} distinct group(s) across {} table(s) in {} ms",
            counts.size(), tables.size(), System.currentTimeMillis() - t0);
        return sb.toString();
    }

    /** Sums counts keyed "INTERFACE|DESCRIPTION|SERVICE_TYPE", filtering on whichever of the
     *  three dimensions is non-null. */
    private long sumWhere(Map<String, Long> counts, String channel, String outcome, String service) {
        long total = 0;
        for (Map.Entry<String, Long> e : counts.entrySet()) {
            String[] parts = e.getKey().split("\\|", 3);
            if (channel != null && !channel.equals(parts[0])) continue;
            if (outcome != null && !outcome.equals(parts[1])) continue;
            if (service != null && !service.equals(parts[2])) continue;
            total += e.getValue();
        }
        return total;
    }

    private static String resolveChannel(String input) {
        if (input == null || input.isBlank()) return null;
        return switch (input.trim().toLowerCase()) {
            case "i", "ivr" -> "I";
            case "w", "web" -> "W";
            default -> null;
        };
    }

    private static String channelLabel(String code) {
        return "I".equals(code) ? "IVR" : "W".equals(code) ? "Web" : code;
    }

    /** Accepts only YYYY-MM-DD; anything else is treated as "no filter" rather than an error,
     *  matching this file's graceful-degradation style. */
    private static String validDateOrNull(String s) {
        if (s == null || !s.trim().matches("\\d{4}-\\d{2}-\\d{2}")) return null;
        return s.trim();
    }

    private String resolveServiceType(String input) {
        return switch (input.toLowerCase()) {
            case "voicemail", "voice mail" -> "0010";
            case "voicenote", "voice note" -> "0100";
            case "mca"                     -> "0001";
            default                        -> input;
        };
    }

    private String resolveServiceName(String serviceType) {
        return switch (serviceType) {
            case "0010" -> "Voicemail";
            case "0100" -> "Voicenote";
            case "0001" -> "MCA";
            default     -> serviceType;
        };
    }
}
