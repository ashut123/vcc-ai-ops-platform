package com.telemune.tool.action.tools;


import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.ai.tool.annotation.Tool;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.io.PrintWriter;
import java.net.Socket;
import java.util.List;
import java.util.Map;

@Component
public class VccActionTools {

    private static final Logger logger = LoggerFactory.getLogger(VccActionTools.class);

    /**
     * Masks an MSISDN for logging — last 4 digits only, per CLAUDE.md §5 (subscriber PII).
     * This service performs mutating writes, so its log is an audit trail; it must record
     * WHICH action happened without leaking the full subscriber number.
     */
    static String mask(String msisdn) {
        if (msisdn == null) return "null";
        String d = msisdn.replaceAll("[^0-9]", "");
        if (d.isEmpty()) return "(no digits)";
        if (d.length() <= 4) return "****";
        return "*".repeat(d.length() - 4) + d.substring(d.length() - 4);
    }

    private static final int    TABLE_COUNT       = 10;
    private static final String TABLE_PREFIX      = "vcc_subscription_master_";

    private static final String RULE_ENGINE_HOST  = "192.168.1.91";
    private static final int    RULE_ENGINE_PORT  = 9111;
    private static final String ACTION_SUBSCRIBE  = "4";

    private final JdbcTemplate jdbcTemplate;
    private final ObjectMapper objectMapper = new ObjectMapper();

    public VccActionTools(JdbcTemplate jdbcTemplate) {
        this.jdbcTemplate = jdbcTemplate;
    }

    @Tool(description = "Subscribe a phone number (MSISDN) to a VCC service. Service type can be: 0001 (MCA), 0010 (Voicemail), 0100 (Voicenote), or use names: mca, voicemail, voicenote. Use when user says: subscribe, activate, register, start service for a number.")
    public String subscribeVccService(String msisdn, String serviceType) {
        logger.info("[Action Tool] subscribeVccService - msisdn={} serviceType={}", mask(msisdn), serviceType);

        String cleanMsisdn = msisdn.trim().replaceAll("[^0-9]", "");
        String resolvedType = resolveServiceType(serviceType);
        String serviceName  = resolveServiceName(resolvedType);

        String rawResponse = callRuleEngine(cleanMsisdn, ACTION_SUBSCRIBE, resolvedType);
        logger.info("[Action Tool] Rule engine response for subscribe msisdn={}: {}", mask(cleanMsisdn), rawResponse);

        try {
            JsonNode json  = objectMapper.readTree(rawResponse);
            String result  = json.path("result").asText();
            String message = json.path("message").asText();

            if ("success".equalsIgnoreCase(result)) {
                return "Successfully subscribed MSISDN " + cleanMsisdn + " to " + serviceName
                        + " (SERVICE_TYPE: " + resolvedType + "). " + message;
            } else {
                return "Subscription failed for MSISDN " + cleanMsisdn
                        + " (" + serviceName + "): " + message;
            }
        } catch (Exception e) {
            logger.error("[Action Tool] Failed to parse rule engine response: {}", rawResponse, e);
            return "Rule engine responded: " + rawResponse;
        }
    }

    @Tool(description = "Unsubscribe a phone number (MSISDN) from a VCC service. Service type: 0001 (MCA), 0010 (Voicemail), 0100 (Voicenote), or names: mca, voicemail, voicenote. Use when user says: unsubscribe, deactivate, stop, cancel service for a number.")
    public String unsubscribeVccService(String msisdn, String serviceType) {
        logger.info("[Action Tool] unsubscribeVccService - msisdn={} serviceType={}", mask(msisdn), serviceType);

        String cleanMsisdn = msisdn.trim().replaceAll("[^0-9]", "");
        String resolvedType = resolveServiceType(serviceType);
        String serviceName  = resolveServiceName(resolvedType);

        for (int i = 0; i < TABLE_COUNT; i++) {
            String table = TABLE_PREFIX + i;
            try {
                int updated = jdbcTemplate.update(
                    "UPDATE " + table + " SET STATUS = 'I' WHERE MSISDN = ? AND SERVICE_TYPE = ? AND STATUS = 'A'",
                    cleanMsisdn, resolvedType);

                if (updated > 0) {
                    return "Successfully unsubscribed MSISDN " + cleanMsisdn + " from " + serviceName + ". Status: Inactive.";
                }
            } catch (Exception e) {
                logger.warn("Error updating table {}: {}", table, e.getMessage());
            }
        }
        return "MSISDN " + cleanMsisdn + " was not found with an active " + serviceName + " subscription.";
    }

    @Tool(description = "Change the rate plan of an existing VCC subscriber. Pass MSISDN and new plan ID (numeric). Use when user says: change plan, update plan, switch plan for a number.")
    public String changeVccPlan(String msisdn, String newPlanId) {
        logger.info("[Action Tool] changeVccPlan - msisdn={} newPlanId={}", mask(msisdn), newPlanId);

        String cleanMsisdn = msisdn.trim().replaceAll("[^0-9]", "");

        int planId;
        try {
            planId = Integer.parseInt(newPlanId.trim());
        } catch (NumberFormatException e) {
            return "Invalid plan ID: " + newPlanId + ". Please provide a numeric plan ID.";
        }

        try {
            List<Map<String, Object>> plan = jdbcTemplate.queryForList(
                "SELECT plan_id, plan_name FROM vcc_rate_plan WHERE plan_id = ?", planId);
            if (plan.isEmpty()) {
                return "Plan ID " + planId + " does not exist in vcc_rate_plan.";
            }

            for (int i = 0; i < TABLE_COUNT; i++) {
                String table = TABLE_PREFIX + i;
                int updated = jdbcTemplate.update(
                    "UPDATE " + table + " SET RATE_PLAN = ? WHERE MSISDN = ? AND STATUS = 'A'",
                    planId, cleanMsisdn);

                if (updated > 0) {
                    String planName = String.valueOf(plan.get(0).get("plan_name"));
                    return "Successfully changed plan for MSISDN " + cleanMsisdn
                           + " to Plan ID " + planId + " (" + planName + ").";
                }
            }
            return "MSISDN " + cleanMsisdn + " not found as an active subscriber.";

        } catch (Exception e) {
            logger.error("Failed to change plan for msisdn={}: {}", mask(cleanMsisdn), e.getMessage(), e);
            return "Failed to change plan: " + e.getMessage();
        }
    }

    @Tool(description = "Check the current subscription status of a phone number across all VCC services. Use when user asks: is my number subscribed, what is the status of my subscription.")
    public String checkSubscriptionStatus(String msisdn) {
        logger.info("[Action Tool] checkSubscriptionStatus - msisdn={}", mask(msisdn));

        String cleanMsisdn = msisdn.trim().replaceAll("[^0-9]", "");
        StringBuilder result = new StringBuilder();
        int found = 0;

        for (int i = 0; i < TABLE_COUNT; i++) {
            String table = TABLE_PREFIX + i;
            try {
                List<Map<String, Object>> rows = jdbcTemplate.queryForList(
                    "SELECT m.MSISDN, m.SERVICE_TYPE, m.STATUS, m.EXPIRY_DATE, m.RATE_PLAN, r.plan_name " +
                    "FROM " + table + " m LEFT JOIN vcc_rate_plan r ON m.RATE_PLAN = r.plan_id " +
                    "WHERE m.MSISDN = ?", cleanMsisdn);

                for (Map<String, Object> row : rows) {
                    found++;
                    String sType  = String.valueOf(row.get("SERVICE_TYPE"));
                    String status = "A".equals(String.valueOf(row.get("STATUS"))) ? "Active" : "Inactive";
                    result.append("Service Type : ").append(sType)
                          .append(" (").append(resolveServiceName(sType)).append(")\n")
                          .append("Status       : ").append(status).append("\n")
                          .append("Plan         : ").append(row.get("plan_name")).append("\n")
                          .append("Expiry Date  : ").append(row.get("EXPIRY_DATE")).append("\n---\n");
                }
            } catch (Exception e) {
                logger.warn("Error checking table {}: {}", table, e.getMessage());
            }
        }

        if (found == 0) {
            return "MSISDN " + cleanMsisdn + " has no VCC subscriptions.";
        }
        return "Subscription status for " + cleanMsisdn + " (" + found + " service(s)):\n\n" + result;
    }

    private String callRuleEngine(String msisdn, String actionId, String serviceType) {
        String tid = String.valueOf(System.currentTimeMillis());
        try {
            ObjectNode request = objectMapper.createObjectNode();
            request.put("msisdn",       msisdn);
            request.put("actionId",     actionId);
            request.put("tid",          tid);
            request.put("interFace",    "W");
            request.put("serviceType",  serviceType);
            request.put("lang",         1);
            request.put("reqBy",        "");
            request.put("actTrg",       0);
            request.put("cbcmEnable",   true);
            request.put("notification", true);

            String requestJson = objectMapper.writeValueAsString(request);

            // Log a REDACTED copy: the real payload carries the subscriber's full MSISDN and
            // this log is long-lived. The wire request below still uses the real value.
            ObjectNode redacted = request.deepCopy();
            redacted.put("msisdn", mask(msisdn));
            logger.info("[Rule Engine] Sending to {}:{} -> {}", RULE_ENGINE_HOST, RULE_ENGINE_PORT,
                    objectMapper.writeValueAsString(redacted));

            long t0 = System.currentTimeMillis();
            try (Socket socket = new Socket(RULE_ENGINE_HOST, RULE_ENGINE_PORT);
                 PrintWriter writer = new PrintWriter(socket.getOutputStream(), true);
                 BufferedReader reader = new BufferedReader(new InputStreamReader(socket.getInputStream()))) {

                writer.println(requestJson);
                String response = reader.readLine();
                logger.info("[Rule Engine] Response in {} ms (tid={}): {}",
                        System.currentTimeMillis() - t0, tid, response);
                return response;
            }

        } catch (Exception e) {
            logger.error("[Rule Engine] Failed to connect to {}:{} for msisdn={} tid={} - {}",
                    RULE_ENGINE_HOST, RULE_ENGINE_PORT, mask(msisdn), tid, e.getMessage(), e);
            return "{\"result\":\"fail\",\"message\":\"Rule engine unreachable: " + e.getMessage() + "\"}";
        }
    }

    private String resolveServiceType(String input) {
        if (input == null) return "0010";
        String lower = input.trim().toLowerCase();
        if (lower.equals("voicemail") || lower.equals("voice mail")) return "0010";
        if (lower.equals("voicenote") || lower.equals("voice note")) return "0100";
        if (lower.equals("mca")) return "0001";
        return input.trim();
    }

    private String resolveServiceName(String serviceType) {
        if ("0010".equals(serviceType)) return "Voicemail";
        if ("0100".equals(serviceType)) return "Voicenote";
        if ("0001".equals(serviceType)) return "MCA";
        return serviceType;
    }
}
