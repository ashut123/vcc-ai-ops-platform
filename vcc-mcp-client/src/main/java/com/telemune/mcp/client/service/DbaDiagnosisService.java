package com.telemune.mcp.client.service;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.openai.OpenAiChatOptions;
import org.springframework.stereotype.Service;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;

import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

/**
 * docs/dba-port-spec.md §6, option 2 — Tier-2 (LLM) diagnosis, deliberately living HERE in
 * vcc-mcp-client (the chat agent), not in vcc-database-tool: "vcc-database-tool is a tool
 * server, not an LLM client." This is advisory only — it can only ever RAISE the deterministic
 * Tier-1 risk, never author execution authority or lower it (see
 * {@code DbaIngestController.effectiveRisk} on the vcc-database-tool side, which enforces that).
 *
 * <p>System prompt below is copied from {@code central_brain.py}'s own {@code SYSTEM_PROMPT},
 * not reinterpreted. {@code max_tokens=8192} is set explicitly per request — the project
 * already confirmed live that Sarvam (a reasoning model) burns completion tokens on internal
 * chain-of-thought before its answer, and the provider default of 2048 returns EMPTY content
 * once that's exhausted (same finding recorded in central_brain.py's own Settings comment).
 *
 * <p>Fails safe: ANY exception, timeout, or unparseable response returns
 * {@code {"root_cause":"LLM unavailable", "confidence":0.0, "risk":"HIGH", "recommended_action":null}}
 * — matching the Python {@code Diagnosis} model's own defaults exactly, so a flaky/slow LLM can
 * never silently look like "no risk" to the authority gate.
 */
@Service
public class DbaDiagnosisService {

    private static final Logger logger = LoggerFactory.getLogger(DbaDiagnosisService.class);

    // 40s mirrors central_brain.py's Settings.llm_timeout default; Sarvam's own reasoning
    // overhead is why this is generous rather than a typical sub-second API timeout.
    private static final long LLM_TIMEOUT_SECONDS = 40;

    private static final String SYSTEM_PROMPT = """
            You are the diagnostic core of an autonomous DBA system for a multi-site,
            DUAL-MASTER (active-active) MariaDB/MySQL fleet. Each site has Master-A and
            Master-B replicating to each other. You receive live telemetry plus a list of
            anomalies already flagged by a deterministic engine.

            Your job: identify the single most likely ROOT CAUSE and, if remediation is
            warranted, propose exactly ONE action drawn ONLY from this allow-list:
              - REPAIR_TABLE   {schema, table}         # MyISAM/Aria repair (LOW risk)
              - OPTIMIZE_TABLE {schema, table}         # MyISAM/Aria defrag (LOW risk)
              - PT_ARCHIVER    {schema, table, where}  # archive old rows (LOW risk)
              - COLLECT_THREAD_DUMP {reason}           # read-only diagnostic (LOW risk)
              - CHECK_TABLE    {schema, table}         # read-only corruption check (LOW risk)
              - REPLICATION_STATUS {channel}           # read-only replication detail (LOW risk)
              - REPLICATION_START  {channel}           # START SLAVE, lossless (MEDIUM risk)
              - REPLICATION_SKIP_ONE {channel, expect_errno}
                                                       # DISCARDS one transaction (HIGH risk)
              - ONLINE_SCHEMA_NOOP {schema, table}     # InnoDB pt-osc/gh-ost (HIGH risk)
              - SET_READ_ONLY {value}                  # failover-adjacent (HIGH risk)

            Replication remediation rules you MUST respect:
              * Threads stopped with NO SQL error -> REPLICATION_START. This is lossless.
              * SQL error 1062 (duplicate key) or 1032 (row not found) -> these are the ONLY
                errors for which REPLICATION_SKIP_ONE may be proposed. Skipping discards a
                transaction the master applied; treat it as HIGH risk every time.
              * SQL error 1146/1050/1051/1054/1049/1091 (missing table, unknown column,
                conflicting DDL) -> NEVER propose a skip. These mean the replica's schema is
                out of sync; skipping does not recover the channel, it only discards data
                while the next statement fails the same way. Propose REPLICATION_STATUS and
                state plainly that a human must re-seed or repair the schema.
              * Any unrecognised errno -> treat as structural. Do not skip.

            Dual-master safety rules you MUST respect:
              * NEVER propose a write action that could run simultaneously on both masters.
              * Treat any InnoDB schema change, read_only flip, or failover as HIGH risk.
              * If evidence is ambiguous, lower your confidence and set risk to HIGH.

            Respond with STRICT JSON only, no prose, matching:
            {"root_cause": str, "confidence": 0.0-1.0, "risk": "LOW|MEDIUM|HIGH",
             "reasoning": str,
             "recommended_action": null | {"command_type": str, "params": {..}}}
            """;

    public record Diagnosis(String rootCause, double confidence, String risk, String reasoning,
                             Map<String, Object> recommendedAction) {
        /** rootCause is the EXACT literal "LLM unavailable" on purpose — effective_risk's
         *  llm_usable check (ported on the vcc-database-tool side) does an exact string match
         *  against this, same as central_brain.py's own
         *  {@code dx.root_cause not in ("diagnosis error", "LLM unavailable", "unknown")}. The
         *  actual failure detail goes in {@code reasoning} instead, so this stays matchable. */
        public static Diagnosis unavailable(String reason) {
            return new Diagnosis("LLM unavailable", 0.0, "HIGH", reason, null);
        }
    }

    private final ChatClient diagnosisClient;
    private final ObjectMapper mapper = JsonMapper.builder().build();

    public DbaDiagnosisService(ChatClient.Builder builder) {
        // A SEPARATE ChatClient instance from AgentService's own — no MCP tools attached here on
        // purpose. Tier-2 reasons over the JSON context it's given; it never calls a tool, and
        // must never gain the ability to (that would blur "the LLM proposes, it never executes"
        // — spec §2 invariant 1 — since a tool call IS an execution path).
        this.diagnosisClient = builder.defaultSystem(SYSTEM_PROMPT).build();
    }

    public Diagnosis diagnose(Map<String, Object> context) {
        try {
            // Serialized here (not left to the controller/Spring's own body converter) so this
            // method has one clear contract regardless of how the caller's HTTP layer handles
            // content negotiation — a raw @RequestBody String parameter would otherwise require
            // the caller to send text/plain, an easy-to-get-wrong detail for an internal API.
            String contextJson = mapper.writeValueAsString(context);
            CompletableFuture<String> future = CompletableFuture.supplyAsync(() ->
                    diagnosisClient.prompt()
                            .options(OpenAiChatOptions.builder().maxTokens(8192).build())
                            .user(contextJson)
                            .call()
                            .content());
            String raw = future.get(LLM_TIMEOUT_SECONDS, TimeUnit.SECONDS);
            return parse(raw);
        } catch (TimeoutException e) {
            logger.warn("[DBA-DIAGNOSIS] LLM call timed out after {}s", LLM_TIMEOUT_SECONDS);
            return Diagnosis.unavailable("timed out after " + LLM_TIMEOUT_SECONDS + "s");
        } catch (Exception e) {
            logger.warn("[DBA-DIAGNOSIS] LLM call failed: {}", e.getMessage());
            return Diagnosis.unavailable(e.getMessage());
        }
    }

    private Diagnosis parse(String raw) {
        if (raw == null || raw.isBlank()) {
            return Diagnosis.unavailable("empty response (reasoning model may have exhausted max_tokens)");
        }
        try {
            // Models sometimes wrap strict JSON in prose or a code fence despite the system
            // prompt's instruction — extract the outermost {...} rather than failing outright.
            String jsonOnly = extractJsonObject(raw);
            JsonNode node = mapper.readTree(jsonOnly);
            String rootCause = node.path("root_cause").asString("unknown");
            double confidence = node.path("confidence").asDouble(0.0);
            String risk = node.path("risk").asString("HIGH").toUpperCase();
            if (!risk.equals("LOW") && !risk.equals("MEDIUM") && !risk.equals("HIGH")) risk = "HIGH";
            String reasoning = node.path("reasoning").asString("");
            Map<String, Object> action = null;
            JsonNode actionNode = node.get("recommended_action");
            if (actionNode != null && !actionNode.isNull()) {
                action = mapper.convertValue(actionNode, Map.class);
            }
            return new Diagnosis(rootCause, confidence, risk, reasoning, action);
        } catch (Exception e) {
            logger.warn("[DBA-DIAGNOSIS] could not parse LLM response as the required JSON shape: {} — raw: {}",
                    e.getMessage(), raw.length() > 300 ? raw.substring(0, 300) + "..." : raw);
            return Diagnosis.unavailable("unparseable response");
        }
    }

    private static String extractJsonObject(String raw) {
        int start = raw.indexOf('{');
        int end = raw.lastIndexOf('}');
        if (start < 0 || end < start) throw new IllegalArgumentException("no JSON object found in response");
        return raw.substring(start, end + 1);
    }
}
