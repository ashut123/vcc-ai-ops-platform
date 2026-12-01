#!/usr/bin/env bash
# Starts rag-tool -> aggregator -> mcp-client, in that order, on the live server.
# Order matters: the aggregator can fail to start if it tries to reach a downstream
# tool-server that isn't up yet (see docs/STATUS.md's reachability-check notes).
#
# Usage: ./start-all-live.sh
# Run from anywhere — paths below are absolute to this server's real layout.

set -uo pipefail

BASE=/telemune/telemune-agentic/development
RAG_DIR="$BASE/vcc-rag-agent"
SERVER_DIR="$BASE/vcc-mcp-server"
CLIENT_DIR="$BASE/vcc-mcp-client"

export JAVA_HOME="${JAVA_HOME:-$HOME/jdk/java-17-openjdk-17.0.15.0.6-2.el8.x86_64}"
export PATH="$JAVA_HOME/bin:$PATH"

# Fail loudly and early if a required properties file is missing, rather than letting a
# service silently start with wrong/missing config (e.g. vcc-mcp-server's
# spring.config.import defaulting to the dev machine's path instead of this server's).
for f in "$RAG_DIR/rag-tool.properties" "$SERVER_DIR/mcp-server.properties" "$CLIENT_DIR/mcp-client.properties"; do
  if [ ! -f "$f" ]; then
    echo "MISSING: $f — create this file before running the script."
    exit 1
  fi
done

# Waits for a phrase to appear in a log file, polling every 2s, up to a timeout.
# Prints progress dots so a long wait (rag-tool's doc ingestion) doesn't look hung.
wait_for() {
  local logfile="$1" phrase="$2" timeout_s="$3" name="$4"
  local waited=0
  echo "Waiting for $name to be ready..."
  while ! grep -q "$phrase" "$logfile" 2>/dev/null; do
    sleep 2
    waited=$((waited + 2))
    printf '.'
    if [ "$waited" -ge "$timeout_s" ]; then
      echo
      echo "FAILED: $name did not report ready within ${timeout_s}s — check $logfile"
      return 1
    fi
  done
  echo
  echo "$name is ready."
  return 0
}

echo "=== 1/3: starting vcc-rag-tool ==="
cd "$RAG_DIR" || exit 1
nohup java -jar vcc-rag-tool-0.0.1-SNAPSHOT.jar \
  --spring.config.additional-location=file:./rag-tool.properties \
  > rag-tool.log 2>&1 &
echo "PID: $!"
wait_for "$RAG_DIR/rag-tool.log" "vcc-rag-tool READY" 60 "vcc-rag-tool" || exit 1

echo
echo "=== 2/3: starting vcc-mcp-server (aggregator) ==="
cd "$SERVER_DIR" || exit 1
nohup java -jar vcc-mcp-server-0.0.1-SNAPSHOT.jar \
  --spring.config.additional-location=file:./mcp-server.properties \
  > mcp-server.log 2>&1 &
echo "PID: $!"
wait_for "$SERVER_DIR/mcp-server.log" "aggregator) READY" 30 "vcc-mcp-server" || exit 1
echo "--- connection health ---"
grep "MCP-HEALTH" "$SERVER_DIR/mcp-server.log" | tail -5

echo
echo "=== 3/3: starting vcc-mcp-client (agent) ==="
cd "$CLIENT_DIR" || exit 1
nohup java -jar vcc-mcp-client-0.0.1-SNAPSHOT.jar \
  --spring.config.additional-location=file:./mcp-client.properties \
  > mcp-client.log 2>&1 &
echo "PID: $!"
wait_for "$CLIENT_DIR/mcp-client.log" "Started VccMcpClientApplication" 30 "vcc-mcp-client" || exit 1

echo
echo "=== All services started. Verifying... ==="
sleep 2
curl -s "http://localhost:8083/api/health/services" || echo "health check failed — is mcp-client really up?"
echo
echo "Done. Try: curl \"http://localhost:8083/agent/ask?q=How+many+total+subscribers?&site=expresso\""
