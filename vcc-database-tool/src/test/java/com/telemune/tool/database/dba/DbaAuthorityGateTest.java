package com.telemune.tool.database.dba;

import com.telemune.tool.database.dba.DbaGateSettings.OperatingMode;
import com.telemune.tool.database.dba.DbaModels.CommandSpec;
import com.telemune.tool.database.dba.DbaModels.GlobalStatus;
import com.telemune.tool.database.dba.DbaModels.LockStatus;
import com.telemune.tool.database.dba.DbaModels.MetricsPayload;
import com.telemune.tool.database.dba.DbaModels.RiskLevel;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * Phases 4 + 5 — focused tests on the literal named safety invariants (spec §2), not a full
 * characterization suite like phase 2's: "SHADOW never dispatches", "HIGH-risk never
 * auto-executes", maintenance hold, proposal backoff, and the HITL/auto routing split. Uses
 * Mockito for {@link DbaStateStore} (real one needs MySQL, not available in this test
 * environment) and {@link DbaAgentDispatcher} (must never make a real HTTP call from a test).
 */
class DbaAuthorityGateTest {

    private final DbaRulesSettings rulesSettings = DbaRulesSettings.defaults();

    private static MetricsPayload payload(String agentId) {
        return new MetricsPayload(agentId, "site-x", "master-a", false, "2026-01-01T00:00:00Z",
                List.of(), new GlobalStatus(0, 0, 0, 0, 0, 0, 0L, 0L), null,
                new LockStatus(List.of(), List.of()), List.of(), List.of(), List.of());
    }

    private DbaStateStore fakeStateStoreAllowingProposal() {
        DbaStateStore store = mock(DbaStateStore.class);
        when(store.proposalSuppressed(any(), any(), anyInt())).thenReturn(false);
        return store;
    }

    private DbaAuthorityGate gate(DbaGateSettings gateSettings, DbaStateStore store, DbaAgentDispatcher dispatcher) {
        // Unstubbed mock returns null for every agentId — matches "no target configured" cases;
        // tests that need dispatch to actually happen set a target URL directly on the action
        // via withTargetAgentUrl(...) instead, so this registry is never consulted for them.
        DbaAgentRegistry registry = mock(DbaAgentRegistry.class);
        return new DbaAuthorityGate(store, dispatcher, registry, rulesSettings, gateSettings);
    }

    @Test
    void shadowModeNeverDispatchesAndLogsIntentOnly() {
        DbaStateStore store = fakeStateStoreAllowingProposal();
        DbaAgentDispatcher dispatcher = mock(DbaAgentDispatcher.class);
        DbaGateSettings settings = new DbaGateSettings(OperatingMode.SHADOW, "", 300, 60, true, "http://localhost:8083/agent/dba-diagnose");

        String outcome = gate(settings, store, dispatcher).handleAction(
                payload("agent-1"), new CommandSpec("REPLICATION_START", Map.of("channel", "default")),
                RiskLevel.LOW, "REPL_STOPPED", null);

        assertEquals("shadow-logged", outcome);
        verify(dispatcher, never()).dispatch(any(), any(), any());
        verify(store).audit(eq("SHADOW_INTENT"), any(), any(), any(), any(), any());
    }

    @Test
    void hitlModeAlwaysCreatesPendingNeverDispatches() {
        DbaStateStore store = fakeStateStoreAllowingProposal();
        when(store.createPending(any(), any(), any(), any())).thenReturn("fake-id-123");
        DbaAgentDispatcher dispatcher = mock(DbaAgentDispatcher.class);
        DbaGateSettings settings = new DbaGateSettings(OperatingMode.HITL, "", 300, 60, true, "http://localhost:8083/agent/dba-diagnose");

        // Even a LOW-risk, lossless action must still go to a human in HITL mode.
        String outcome = gate(settings, store, dispatcher).handleAction(
                payload("agent-1"), new CommandSpec("REPLICATION_START", Map.of("channel", "default")),
                RiskLevel.LOW, "REPL_STOPPED", null);

        assertEquals("awaiting-approval:fake-id-123", outcome);
        verify(dispatcher, never()).dispatch(any(), any(), any());
        verify(store).createPending(any(), any(), any(), any());
    }

    @Test
    void autonomousModeNeverAutoExecutesHighRisk() {
        DbaStateStore store = fakeStateStoreAllowingProposal();
        when(store.createPending(any(), any(), any(), any())).thenReturn("fake-id-456");
        DbaAgentDispatcher dispatcher = mock(DbaAgentDispatcher.class);
        DbaGateSettings settings = new DbaGateSettings(OperatingMode.AUTONOMOUS, "", 300, 60, true, "http://localhost:8083/agent/dba-diagnose");

        // HIGH risk — must fall through to HITL even in AUTONOMOUS mode. This is the literal
        // "HIGH-risk actions never auto-execute, in any mode" invariant (spec §2.3).
        String outcome = gate(settings, store, dispatcher).handleAction(
                payload("agent-1"), new CommandSpec("REPLICATION_SKIP_ONE",
                        Map.of("channel", "default", "expect_errno", "1062")),
                RiskLevel.HIGH, "REPL_STOPPED", null);

        assertTrue(outcome.startsWith("awaiting-approval:"));
        verify(dispatcher, never()).dispatch(any(), any(), any());
    }

    @Test
    void autonomousModeAutoExecutesLowRiskWhenGuardrailsPassAndTargetKnown() {
        DbaStateStore store = fakeStateStoreAllowingProposal();
        DbaAgentDispatcher dispatcher = mock(DbaAgentDispatcher.class);
        when(dispatcher.dispatch(any(), any(), any()))
                .thenReturn(new DbaAgentDispatcher.DispatchResult(200, "{\"result\":\"ok\"}"));
        DbaGateSettings settings = new DbaGateSettings(OperatingMode.AUTONOMOUS, "", 300, 60, true, "http://localhost:8083/agent/dba-diagnose");

        CommandSpec action = new CommandSpec("REPLICATION_START", Map.of("channel", "default"))
                .withTargetAgentUrl("http://127.0.0.1:9099");

        String outcome = gate(settings, store, dispatcher).handleAction(
                payload("agent-1"), action, RiskLevel.LOW, "REPL_STOPPED", null);

        assertEquals("auto-executed", outcome);
        verify(dispatcher, times(1)).dispatch(any(), any(), any());
        verify(store).audit(eq("AUTO_EXECUTED"), any(), any(), any(), any(), any());
    }

    @Test
    void sandboxModeAutoExecutesRegardlessOfRisk() {
        DbaStateStore store = fakeStateStoreAllowingProposal();
        DbaAgentDispatcher dispatcher = mock(DbaAgentDispatcher.class);
        when(dispatcher.dispatch(any(), any(), any()))
                .thenReturn(new DbaAgentDispatcher.DispatchResult(200, "{}"));
        DbaGateSettings settings = new DbaGateSettings(OperatingMode.SANDBOX, "", 300, 60, true, "http://localhost:8083/agent/dba-diagnose");

        CommandSpec action = new CommandSpec("REPAIR_TABLE", Map.of("schema", "vcc", "table", "t"))
                .withTargetAgentUrl("http://127.0.0.1:9099");

        String outcome = gate(settings, store, dispatcher).handleAction(
                payload("agent-1"), action, RiskLevel.LOW, "TABLE_CORRUPT", null);

        assertEquals("auto-executed", outcome);
    }

    @Test
    void noTargetAgentUrlRefusesToDispatch() {
        DbaStateStore store = fakeStateStoreAllowingProposal();
        DbaAgentDispatcher dispatcher = mock(DbaAgentDispatcher.class);
        DbaGateSettings settings = new DbaGateSettings(OperatingMode.SANDBOX, "", 300, 60, true, "http://localhost:8083/agent/dba-diagnose");

        CommandSpec action = new CommandSpec("REPLICATION_START", Map.of("channel", "default")); // no target

        String outcome = gate(settings, store, dispatcher).handleAction(
                payload("agent-1"), action, RiskLevel.LOW, "REPL_STOPPED", null);

        assertEquals("no-target-agent-url", outcome);
        verify(dispatcher, never()).dispatch(any(), any(), any());
    }

    @Test
    void guardrailBlockPreventsAutoDispatch() {
        DbaStateStore store = fakeStateStoreAllowingProposal();
        DbaAgentDispatcher dispatcher = mock(DbaAgentDispatcher.class);
        DbaGateSettings settings = new DbaGateSettings(OperatingMode.SANDBOX, "", 300, 60, true, "http://localhost:8083/agent/dba-diagnose");

        // read_only node, DATA_WRITE command -> split-brain guardrail blocks it.
        MetricsPayload readOnlyNode = new MetricsPayload("agent-1", "site-x", "master-a", true,
                "2026-01-01T00:00:00Z", List.of(), new GlobalStatus(0, 0, 0, 0, 0, 0, 0L, 0L), null,
                new LockStatus(List.of(), List.of()), List.of(), List.of(), List.of());
        CommandSpec action = new CommandSpec("OPTIMIZE_TABLE", Map.of("schema", "vcc", "table", "t"))
                .withTargetAgentUrl("http://127.0.0.1:9099");

        String outcome = gate(settings, store, dispatcher).handleAction(readOnlyNode, action, RiskLevel.LOW, null, null);

        assertTrue(outcome.startsWith("blocked-by-guardrail:"));
        verify(dispatcher, never()).dispatch(any(), any(), any());
    }

    @Test
    void maintenanceHoldPreventsAutoDispatchButStillSurfacesIt(@TempDir Path tempDir) throws Exception {
        Path flagFile = tempDir.resolve("maintenance");
        Files.writeString(flagFile, "agent-1\n");

        DbaStateStore store = fakeStateStoreAllowingProposal();
        DbaAgentDispatcher dispatcher = mock(DbaAgentDispatcher.class);
        DbaGateSettings settings = new DbaGateSettings(OperatingMode.AUTONOMOUS, flagFile.toString(), 300, 60, true, "http://localhost:8083/agent/dba-diagnose");

        CommandSpec action = new CommandSpec("REPLICATION_START", Map.of("channel", "default"))
                .withTargetAgentUrl("http://127.0.0.1:9099");

        String outcome = gate(settings, store, dispatcher).handleAction(
                payload("agent-1"), action, RiskLevel.LOW, "REPL_STOPPED", null);

        assertTrue(outcome.startsWith("held-for-maintenance:"));
        verify(dispatcher, never()).dispatch(any(), any(), any());
    }

    @Test
    void proposalSuppressedWithinBackoffWindowIsNotRetried() {
        DbaStateStore store = mock(DbaStateStore.class);
        when(store.proposalSuppressed(any(), any(), anyInt())).thenReturn(true);
        DbaAgentDispatcher dispatcher = mock(DbaAgentDispatcher.class);
        DbaGateSettings settings = new DbaGateSettings(OperatingMode.SANDBOX, "", 300, 60, true, "http://localhost:8083/agent/dba-diagnose");

        CommandSpec action = new CommandSpec("REPLICATION_START", Map.of("channel", "default"))
                .withTargetAgentUrl("http://127.0.0.1:9099");

        String outcome = gate(settings, store, dispatcher).handleAction(
                payload("agent-1"), action, RiskLevel.LOW, "REPL_STOPPED", null);

        assertEquals("suppressed-duplicate-proposal", outcome);
        verify(dispatcher, never()).dispatch(any(), any(), any());
    }

    @Test
    void dispatchFailureIsAuditedAndSurfacedNotSwallowed() {
        DbaStateStore store = fakeStateStoreAllowingProposal();
        DbaAgentDispatcher dispatcher = mock(DbaAgentDispatcher.class);
        when(dispatcher.dispatch(any(), any(), any()))
                .thenThrow(new DbaAgentDispatcher.DispatchException("agent returned HTTP 403: not allowed"));
        DbaGateSettings settings = new DbaGateSettings(OperatingMode.SANDBOX, "", 300, 60, true, "http://localhost:8083/agent/dba-diagnose");

        CommandSpec action = new CommandSpec("REPLICATION_START", Map.of("channel", "default"))
                .withTargetAgentUrl("http://127.0.0.1:9099");

        String outcome = gate(settings, store, dispatcher).handleAction(
                payload("agent-1"), action, RiskLevel.LOW, "REPL_STOPPED", null);

        assertTrue(outcome.startsWith("dispatch-failed:"));
        verify(store).audit(eq("DISPATCH_FAILED"), any(), any(), any(), any(), any());
    }
}
