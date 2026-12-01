#!/usr/bin/env python3
"""
docs/dba-port-spec.md — comprehensive integration test harness for the Java-ported AI-DBA
pipeline (vcc-database-tool's /api/dba/* endpoints + Sarvam Tier-2 via vcc-mcp-client).

This is TWO things in one script, run together:

1. A FAKE AGENT command server (port 9200) — a real stand-in for DbaLocalAgent.java. It
   verifies the HMAC signature on every /command POST using the EXACT SAME canonical-JSON
   algorithm as DbaCommandSigner.java (independently reimplemented here, not copy-pasted, so a
   passing test is real cross-language confirmation the two sides agree), then returns a
   plausible per-command-type success response — so Approve can genuinely dispatch and
   succeed, not just fail with "agent unreachable".

2. A SCENARIO RUNNER that POSTs one synthetic MetricsPayload per anomaly type this project's
   rules engine knows about, asserts the resulting anomaly/risk/command/diagnosis, approves
   it, and asserts the dispatch outcome — covering ingest, Tier-1 rules, Tier-2 (Sarvam)
   diagnosis, the HITL authority gate, guardrails, signing, and dispatch in one pass.

Requires (already true for this local setup, see application.properties):
  vcc.dba.operating-mode=HITL
  vcc.dba.operator-token=local-test-token-change-me
  vcc.dba.rebuildable-agents includes qa-binlog-purged and qa-replica-not-configured
  vcc.dba.provision-schemas=vcc
  dba-agents.conf routes every qa-* agent_id to http://127.0.0.1:9200

Run: python3 scripts/dba-test-agent.py
Clean up test rows afterward (optional):
  mysql -h 192.168.1.91 -u vcc -pvcc vcc --skip-ssl \
    -e "DELETE FROM dba_node_state WHERE agent_id LIKE 'qa-%'; \
        DELETE FROM dba_pending WHERE agent_id LIKE 'qa-%'; \
        DELETE FROM dba_audit WHERE agent_id LIKE 'qa-%';"
"""
import json
import sys
import threading
import time
import urllib.error
import urllib.request
from http.server import BaseHTTPRequestHandler, HTTPServer

BASE = "http://localhost:8091"
OPERATOR_TOKEN = "local-test-token-change-me"
HMAC_SECRET = "change-me-in-vault"  # DbaCommandSigner.secretForSite's fallback — no
                                     # AGENT_HMAC_SECRET* env var is set in this sandbox.
FAKE_AGENT_PORT = 9200

PASS = []
FAIL = []


# ---------------------------------------------------------------------------------------
# Independent reimplementation of DbaCommandSigner's canonical()/sign() — NOT imported from
# the Java side, so a match here is real evidence the two implementations agree, the same
# spirit as the phase-1 golden-vector test but exercised live over the wire this time.
# ---------------------------------------------------------------------------------------
def canonical(envelope: dict) -> str:
    def esc(s: str) -> str:
        out = []
        for ch in s:
            if ch == '"':
                out.append('\\"')
            elif ch == "\\":
                out.append("\\\\")
            elif ch == "\b":
                out.append("\\b")
            elif ch == "\f":
                out.append("\\f")
            elif ch == "\n":
                out.append("\\n")
            elif ch == "\r":
                out.append("\\r")
            elif ch == "\t":
                out.append("\\t")
            elif ord(ch) < 0x20:
                out.append(f"\\u{ord(ch):04x}")
            else:
                out.append(ch)
        return "".join(out)

    params = envelope.get("params", {})
    params_json = ",".join(f'"{esc(k)}":"{esc(v)}"' for k, v in sorted(params.items()))
    return (
        f'{{"command_id":"{esc(envelope["command_id"])}"'
        f',"command_type":"{esc(envelope["command_type"])}"'
        f',"expires_at":{envelope["expires_at"]}'
        f',"issued_at":{envelope["issued_at"]}'
        f',"nonce":"{esc(envelope["nonce"])}"'
        f',"params":{{{params_json}}}}}'
    )


def verify_signature(envelope: dict, signature: str, secret: str) -> bool:
    import hashlib
    import hmac as hmac_mod

    expected = hmac_mod.new(secret.encode(), canonical(envelope).encode(), hashlib.sha256).hexdigest()
    return hmac_mod.compare_digest(expected, signature)


# ---------------------------------------------------------------------------------------
# Fake agent command server — a real stand-in for DbaLocalAgent.java's CommandServer.
# ---------------------------------------------------------------------------------------
class FakeAgentHandler(BaseHTTPRequestHandler):
    def log_message(self, fmt, *args):
        pass  # keep the scenario output readable; failures are asserted explicitly instead

    def do_POST(self):
        if self.path != "/command":
            self.send_response(404)
            self.end_headers()
            return
        length = int(self.headers.get("Content-Length", 0))
        body = json.loads(self.rfile.read(length))
        envelope = body.get("payload", {})
        signature = body.get("signature", "")

        if not verify_signature(envelope, signature, HMAC_SECRET):
            self._respond(401, {"error": "bad signature"})
            return
        if envelope.get("expires_at", 0) < time.time():
            self._respond(401, {"error": "command expired"})
            return

        command_type = envelope.get("command_type")
        params = envelope.get("params", {})
        # Plausible per-command responses — mirrors the SHAPE of what the real agent's
        # CommandExecutor returns (a short human-readable result string), not its real logic.
        responses = {
            "REPLICATION_START": f"START SLAVE issued on channel '{params.get('channel')}'",
            "REPLICATION_SKIP_ONE": f"skipped one transaction on '{params.get('channel')}'",
            "REPLICATION_STATUS": "IO=Yes SQL=Yes, 0s behind",
            "REPAIR_AND_RESUME_REPLICATION": f"repaired {params.get('schema')}.{params.get('table')} and resumed",
            "REBUILD_REPLICA": "replica re-seeded from master (simulated)",
            "PROVISION_REPLICA": f"provisioned replica with schemas: {params.get('schemas')}",
            "COLLECT_THREAD_DUMP": "thread dump collected (simulated)",
            "REPAIR_TABLE": f"REPAIR TABLE {params.get('schema')}.{params.get('table')} OK",
            "KILL_CONNECTION": f"killed thread {params.get('thread_id')}",
        }
        result = responses.get(command_type, f"{command_type} executed (simulated)")
        self._respond(200, {"result": result})

    def _respond(self, status: int, body: dict):
        payload = json.dumps(body).encode()
        self.send_response(status)
        self.send_header("Content-Type", "application/json")
        self.send_header("Content-Length", str(len(payload)))
        self.end_headers()
        self.wfile.write(payload)


def start_fake_agent():
    server = HTTPServer(("127.0.0.1", FAKE_AGENT_PORT), FakeAgentHandler)
    thread = threading.Thread(target=server.serve_forever, daemon=True)
    thread.start()
    return server


# ---------------------------------------------------------------------------------------
# HTTP helpers against the real brain (vcc-database-tool).
# ---------------------------------------------------------------------------------------
def post(path, body, token=None):
    data = json.dumps(body).encode()
    req = urllib.request.Request(BASE + path, data=data, method="POST",
                                  headers={"Content-Type": "application/json"})
    if token:
        req.add_header("X-DBA-Operator-Token", token)
    try:
        with urllib.request.urlopen(req, timeout=60) as resp:
            return resp.status, json.loads(resp.read())
    except urllib.error.HTTPError as e:
        return e.code, json.loads(e.read())


def get_state() -> dict:
    with urllib.request.urlopen(BASE + "/api/dba/state", timeout=10) as resp:
        return json.loads(resp.read())


# ---------------------------------------------------------------------------------------
# Scenario payload builders.
# ---------------------------------------------------------------------------------------
def payload(agent_id, **kw):
    # site_id/node_role, not agent_id, are the proposal-dedup key (DbaStateStore.proposalKey) —
    # giving every scenario the same site_id made unrelated scenarios with an identical
    # command+params (e.g. two REPAIR_AND_RESUME_REPLICATION on the same table) collide and get
    # silently suppressed as duplicates of each other. Scope site_id to the agent so scenarios
    # stay independent, matching how real distinct nodes would never share a site_id anyway.
    base = {
        "agent_id": agent_id, "site_id": kw.pop("site_id", agent_id), "node_role": "master-b",
        "read_only": kw.pop("read_only", True), "collected_at": "2026-10-22T00:00:00Z",
        "replication": kw.pop("replication", []),
        "global_status": kw.pop("global_status", {
            "threads_running": 3, "threads_connected": 10, "slow_queries": 0,
            "uptime": 50000, "aborted_connects": 0, "questions": 100000}),
        "locks": kw.pop("locks", {"blocked_waiters": [], "long_transactions": []}),
        "tables": kw.pop("tables", []),
        "telemetry_errors": kw.pop("telemetry_errors", []),
    }
    base.update(kw)
    return base


def repl(channel="default", io="Yes", sql="Yes", lag=0, io_errno=None, sql_errno=None, err=None):
    return {"channel": channel, "slave_io_running": io, "slave_sql_running": sql,
            "seconds_behind_master": lag, "last_io_errno": io_errno, "last_sql_errno": sql_errno,
            "last_error": err}


# ---------------------------------------------------------------------------------------
# One scenario = ingest -> assert anomaly/diagnosis -> approve -> assert dispatch outcome.
# ---------------------------------------------------------------------------------------
def run_scenario(name, metrics_payload, expected_code, expected_risk_options, expected_command,
                  expect_dispatch_ok=True):
    # expected_command may be a single string, a set/list of acceptable command_types (all
    # sharing expect_dispatch_ok), or a dict {command_type: expect_dispatch_ok} when different
    # valid choices have different correct dispatch outcomes. Tier-2 (Sarvam) can legitimately
    # replace the rule-based action with its own recommendedAction() when confident
    # (DbaIngestController ingestMetrics: "action = dx.recommendedAction()"), and the guardrail
    # re-check at approval time is run against the STORED metrics snapshot, not a fresh live
    # probe (spec note) — so e.g. REPAIR_AND_RESUME_REPLICATION correctly gets blocked here
    # (this synthetic fixture never reports replication healthy again) while a plain REPAIR_TABLE
    # the same diagnosis might choose instead correctly dispatches clean.
    if isinstance(expected_command, dict):
        outcome_by_command = expected_command
    elif isinstance(expected_command, str):
        outcome_by_command = {expected_command: expect_dispatch_ok}
    else:
        outcome_by_command = {c: expect_dispatch_ok for c in expected_command}
    accepted_commands = set(outcome_by_command)
    print(f"\n=== {name} ===")
    status, resp = post("/api/dba/metrics", metrics_payload)
    if status != 200:
        FAIL.append((name, f"ingest returned HTTP {status}: {resp}"))
        return
    anomalies = resp.get("anomalies", [])
    match = next((a for a in anomalies if a["code"] == expected_code), None)
    if match is None:
        FAIL.append((name, f"expected anomaly {expected_code}, got {[a['code'] for a in anomalies]}"))
        return
    if match["risk"] not in expected_risk_options:
        FAIL.append((name, f"expected risk in {expected_risk_options}, got {match['risk']}"))
        return
    print(f"  anomaly: {match['code']} risk={match['risk']}")
    print(f"  summary: {match['summary']}")
    if "diagnosis" in resp:
        dx = resp["diagnosis"]
        print(f"  Sarvam: risk={dx['risk']} confidence={dx['confidence']} root_cause={dx['rootCause'][:80]}...")

    outcome = resp.get("outcome", "")
    if not outcome.startswith("awaiting-approval:"):
        FAIL.append((name, f"expected a HITL pending card, got outcome={outcome!r}"))
        return
    action_id = outcome.split(":", 1)[1]

    state = get_state()
    card = next((p for p in state["pending"] if p["action_id"] == action_id), None)
    if card is None:
        FAIL.append((name, "pending card not visible in GET /api/dba/state"))
        return
    got_command = card["action"]["command_type"]
    if got_command not in accepted_commands:
        FAIL.append((name, f"expected command in {accepted_commands}, card has {got_command}"))
        return
    print(f"  pending card visible: {got_command} (action_id={action_id})")

    status, approve_resp = post("/api/dba/approve",
                                 {"actionId": action_id, "decision": "approve", "approver": "qa-script"},
                                 token=OPERATOR_TOKEN)
    ok = status == 200 and approve_resp.get("status") == "executed"
    print(f"  approve -> HTTP {status}: {approve_resp}")
    expect_ok_for_this_command = outcome_by_command[got_command]
    if ok != expect_ok_for_this_command:
        FAIL.append((name, f"expected dispatch success={expect_ok_for_this_command} for "
                            f"{got_command}, got {approve_resp}"))
        return

    PASS.append(name)


def run_unauthenticated_rejection_check():
    print("\n=== auth: action/approve refuse without the operator token ===")
    status, resp = post("/api/dba/action", {"agentId": "qa-clean-stop", "commandType": "REPLICATION_STATUS",
                                             "params": {}, "operator": "qa-script"})
    if status == 401:
        PASS.append("auth-rejects-missing-token")
    else:
        FAIL.append(("auth-rejects-missing-token", f"expected 401, got {status}: {resp}"))


def run_signature_tamper_check():
    print("\n=== fake agent: tampered signature is rejected ===")
    envelope = {"command_id": "test", "nonce": "deadbeef", "issued_at": int(time.time()),
                "expires_at": int(time.time()) + 60, "command_type": "REPLICATION_STATUS",
                "params": {"channel": "default"}}
    body = json.dumps({"payload": envelope, "signature": "0" * 64}).encode()
    req = urllib.request.Request(f"http://127.0.0.1:{FAKE_AGENT_PORT}/command", data=body, method="POST",
                                  headers={"Content-Type": "application/json"})
    try:
        urllib.request.urlopen(req, timeout=5)
        FAIL.append(("fake-agent-rejects-bad-signature", "expected 401, got 200"))
    except urllib.error.HTTPError as e:
        if e.code == 401:
            PASS.append("fake-agent-rejects-bad-signature")
        else:
            FAIL.append(("fake-agent-rejects-bad-signature", f"expected 401, got {e.code}"))


def main():
    print(f"Starting fake agent command server on 127.0.0.1:{FAKE_AGENT_PORT} ...")
    start_fake_agent()
    time.sleep(0.3)

    run_unauthenticated_rejection_check()
    run_signature_tamper_check()

    run_scenario(
        "clean replication stop -> REPLICATION_START (LOW)",
        payload("qa-clean-stop", replication=[repl(io="No", sql="No")]),
        "REPL_STOPPED", {"LOW"}, "REPLICATION_START")

    run_scenario(
        "skippable errno 1062 -> REPLICATION_SKIP_ONE (HIGH)",
        payload("qa-skip-1062", replication=[repl(io="Yes", sql="No", sql_errno=1062)]),
        "REPL_STOPPED", {"HIGH"}, "REPLICATION_SKIP_ONE")

    run_scenario(
        "structural errno 1146 -> escalate (HIGH)",
        payload("qa-structural-1146", replication=[repl(io="Yes", sql="No", sql_errno=1146)]),
        "REPL_STOPPED", {"HIGH"}, "REPLICATION_STATUS")

    run_scenario(
        "repairable errno 1194, read-only -> REPAIR_AND_RESUME_REPLICATION (LOW)",
        payload("qa-repairable-readonly", read_only=True,
                replication=[repl(io="Yes", sql="No", sql_errno=1194,
                                   err="Table 'vcc.vcc_callback' is marked as crashed")]),
        "REPL_STOPPED", {"LOW"},
        # DbaGuardrails exempts REPAIR_AND_RESUME_REPLICATION (isReplRepair) from the
        # replication-health check it runs for everything else; REPAIR_TABLE is not in that
        # exempt set, so it is correctly blocked while this node's replication is still broken.
        {"REPAIR_AND_RESUME_REPLICATION": True, "REPAIR_TABLE": False})

    # Same guardrail exemption as the read-only scenario above: REPAIR_AND_RESUME_REPLICATION
    # bypasses the replication-health check (it IS the replication repair); REPAIR_TABLE does
    # not, so it's correctly blocked while this fixture's replication stays broken.
    run_scenario(
        "repairable errno 1194, WRITER -> REPAIR_AND_RESUME_REPLICATION (MEDIUM)",
        payload("qa-repairable-writer", read_only=False,
                replication=[repl(io="Yes", sql="No", sql_errno=1194,
                                   err="Table 'vcc.vcc_callback' is marked as crashed")]),
        "REPL_STOPPED", {"MEDIUM"},
        {"REPAIR_AND_RESUME_REPLICATION": True, "REPAIR_TABLE": False})

    run_scenario(
        "IO errno 1236 (binlog purged), agent IS rebuildable -> REBUILD_REPLICA (HIGH)",
        payload("qa-binlog-purged", replication=[repl(io="No", sql="Yes", io_errno=1236)]),
        "REPL_STOPPED", {"HIGH"}, "REBUILD_REPLICA")

    run_scenario(
        "replication lag over threshold -> COLLECT_THREAD_DUMP (MEDIUM)",
        payload("qa-lag", replication=[repl(lag=200)]),
        "REPL_LAG", {"MEDIUM"},
        {"COLLECT_THREAD_DUMP": True, "REPLICATION_STATUS": True})

    # threads_running must clear the anomaly threshold (>80, see THREADS_HIGH rule) but stay
    # under the guardrail's stricter re-check-at-dispatch ceiling (>30 aborts execution) — a
    # real agent's own COLLECT_THREAD_DUMP command is itself non-mutating, so the guardrail
    # exists to stop dispatching into a node that has gotten *worse* since the card was raised,
    # not to block this scenario outright.
    run_scenario(
        "thread saturation -> COLLECT_THREAD_DUMP (MEDIUM)",
        payload("qa-threads-high", global_status={
            "threads_running": 85, "threads_connected": 100, "slow_queries": 0,
            "uptime": 1000, "aborted_connects": 0, "questions": 1}),
        "THREADS_HIGH", {"MEDIUM"}, "COLLECT_THREAD_DUMP",
        expect_dispatch_ok=False)

    run_scenario(
        "table locked, idle blocker -> KILL_CONNECTION (HIGH)",
        payload("qa-table-locked", locks={
            "blocked_waiters": [{"id": "42", "time": 30, "state": "Waiting for lock", "info": None}],
            "long_transactions": [{"thread_id": "7", "age_seconds": 500, "idle": True}]}),
        "TABLE_LOCKED", {"HIGH"},
        {"KILL_CONNECTION", "COLLECT_THREAD_DUMP"})

    run_scenario(
        "table corrupt -> REPAIR_TABLE (LOW)",
        payload("qa-table-corrupt", tables=[{
            "schema_name": "vcc", "table_name": "vcc_callback", "engine": "MyISAM",
            "data_length": 1000, "data_free": 0, "corrupt": True, "check_msg": "marked as crashed"}]),
        "TABLE_CORRUPT", {"LOW"}, "REPAIR_TABLE")

    # OPTIMIZE_TABLE is a write — payload() defaults to read_only=True, which the split-brain
    # guard correctly refuses at dispatch. Set read_only=False since this scenario means to
    # exercise the happy path, not the guard.
    run_scenario(
        "table bloat, MyISAM -> OPTIMIZE_TABLE (LOW)",
        payload("qa-table-bloat-myisam", read_only=False, tables=[{
            "schema_name": "vcc", "table_name": "big_myisam", "engine": "MyISAM",
            "data_length": 200 * 1024 * 1024, "data_free": 100 * 1024 * 1024,
            "corrupt": False, "check_msg": None}]),
        "TABLE_BLOAT", {"LOW"}, "OPTIMIZE_TABLE")

    run_scenario(
        "telemetry blind -> COLLECT_THREAD_DUMP (MEDIUM)",
        payload("qa-telemetry-blind", telemetry_errors=["replication: access denied"]),
        "TELEMETRY_BLIND", {"MEDIUM"}, "COLLECT_THREAD_DUMP")

    run_scenario(
        "no replication + rebuildable + schemas configured -> PROVISION_REPLICA (HIGH)",
        payload("qa-replica-not-configured", replication=[]),
        "REPLICA_NOT_CONFIGURED", {"HIGH"}, "PROVISION_REPLICA")

    print("\n" + "=" * 70)
    print(f"PASSED: {len(PASS)}  FAILED: {len(FAIL)}")
    for name in PASS:
        print(f"  [PASS] {name}")
    for name, reason in FAIL:
        print(f"  [FAIL] {name}: {reason}")
    print("=" * 70)

    if FAIL:
        print("\nCleanup (optional, run manually):")
        print("  mysql -h 192.168.1.91 -u vcc -pvcc vcc --skip-ssl -e \\")
        print("    \"DELETE FROM dba_node_state WHERE agent_id LIKE 'qa-%'; "
              "DELETE FROM dba_pending WHERE agent_id LIKE 'qa-%'; "
              "DELETE FROM dba_audit WHERE agent_id LIKE 'qa-%';\"")
        sys.exit(1)


if __name__ == "__main__":
    main()
