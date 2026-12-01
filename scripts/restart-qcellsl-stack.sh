#!/usr/bin/env bash
# One-command, ordered, VERIFIED restart of the whole QCell-SL chain:
#   tunnel (ai-agents -> aiops-readonly, ports 3306+8091)
#     -> site-reachability-check (regenerates site-connections.properties)
#     -> vcc-mcp-server (aggregator — must show N/N sites connected + federated tools)
#     -> vcc-mcp-client (chat agent — must show a non-zero wrapped tool count)
#
# Exists because every one of today's incidents was the SAME root cause: one link in this
# chain was restarted (or recovered) without the links after it being restarted too, so a
# stale/empty state silently persisted until a human noticed days later. This script refuses
# to proceed past a stage that didn't actually verify healthy — no more "it looked like it
# started so I assumed it worked."
set -uo pipefail

AI_AGENTS_DEV="/telemune/ai-agents/development"
LOGS="/telemune/ai-agents/logs"

fail() { echo "FAIL: $*" >&2; exit 1; }
ok()   { echo "OK: $*"; }

echo "=== 1/4: tunnel ==="
if ss -ltn 2>/dev/null | grep -q ':3306 ' && ss -ltn 2>/dev/null | grep -q ':8091 '; then
  ok "tunnel already up (3306 + 8091 listening)"
else
  echo "tunnel down — starting watchdog..."
  nohup setsid "$AI_AGENTS_DEV/scripts/qcellsl-dbtool-tunnel-watchdog.sh" \
      > "$AI_AGENTS_DEV/scripts/tunnel-watchdog.out" 2>&1 &
  disown
  for i in $(seq 1 15); do
    sleep 1
    if ss -ltn 2>/dev/null | grep -q ':3306 ' && ss -ltn 2>/dev/null | grep -q ':8091 '; then
      ok "tunnel came up after ${i}s"
      break
    fi
    [[ $i -eq 15 ]] && fail "tunnel did not come up after 15s — check $AI_AGENTS_DEV/scripts/tunnel-watchdog.out"
  done
fi

echo
echo "=== 2/4: site reachability check ==="
cd "$AI_AGENTS_DEV/vcc-mcp-server" || fail "vcc-mcp-server directory not found"
"$AI_AGENTS_DEV/scripts/site-reachability-check.sh" || fail "site-reachability-check.sh exited non-zero"
REACHABLE=$(grep -c '^spring.ai.mcp' site-connections.properties 2>/dev/null || echo 0)
[[ "$REACHABLE" -gt 0 ]] || fail "site-connections.properties has 0 reachable sites — nothing to federate, stopping before touching the aggregator"
ok "$REACHABLE site(s) reachable"

echo
echo "=== 3/4: aggregator (vcc-mcp-server) ==="
./start-mcp-server.sh || fail "start-mcp-server.sh failed"
sleep 2
LAST_RESILIENT=$(grep "resilient startup complete" "$LOGS/vcc-mcp-server/mcp-server.log" | tail -1)
echo "$LAST_RESILIENT"
echo "$LAST_RESILIENT" | grep -qE '([1-9][0-9]*)/\1 site' || fail "aggregator did not report N/N sites connected — check $LOGS/vcc-mcp-server/mcp-server.log"
FED_COUNT=$(grep -c "federated tool:" "$LOGS/vcc-mcp-server/mcp-server.log" | tail -1)
[[ "$FED_COUNT" -gt 0 ]] || fail "aggregator reported connected sites but federated 0 tools — check $LOGS/vcc-mcp-server/mcp-server.log"
ok "aggregator federated $FED_COUNT tool(s) across all connected sites"

echo
echo "=== 4/4: client (vcc-mcp-client) ==="
cd "$AI_AGENTS_DEV/vcc-mcp-client" || fail "vcc-mcp-client directory not found"
./start-mcp-client.sh || fail "start-mcp-client.sh failed"
sleep 2
LAST_WRAPPED=$(grep -i "wrapped.*MCP tool callback" "$LOGS/vcc-mcp-client/mcp-client.log" | tail -1)
echo "$LAST_WRAPPED"
echo "$LAST_WRAPPED" | grep -qE "wrapped [1-9][0-9]* MCP tool callback" || fail "client ended up with 0 tool callbacks — check $LOGS/vcc-mcp-client/mcp-client.log"
ok "client loaded a real tool list"

echo
echo "=========================================="
echo "ALL 4 STAGES VERIFIED — stack is healthy."
echo "=========================================="
