#!/usr/bin/env bash
# Starts vcc-mcp-client (the chat agent). Run from the vcc-mcp-client directory itself.
set -uo pipefail

JAR="vcc-mcp-client-0.0.1-SNAPSHOT.jar"
PROPS="mcp-client.properties"
LOG_DIR="/telemune/ai-agents/logs/vcc-mcp-client"
LOG="$LOG_DIR/mcp-client.log"
PORT=8083

mkdir -p "$LOG_DIR"
export VCC_LOG_DIR="$LOG_DIR"

if [[ ! -f "$JAR" ]]; then
  echo "FAIL: $JAR not found in $(pwd)" >&2
  exit 1
fi
if [[ ! -f "$PROPS" ]]; then
  echo "FAIL: $PROPS not found in $(pwd)" >&2
  exit 1
fi

pkill -9 -f "$JAR" 2>/dev/null
sleep 2

nohup java -jar "$JAR" --spring.config.additional-location=file:./"$PROPS" > "$LOG" 2>&1 &
PID=$!
echo "started $JAR pid=$PID"

sleep 12
if ! kill -0 "$PID" 2>/dev/null; then
  echo "FAIL: process died within 12s — check $LOG"
  tail -60 "$LOG"
  exit 1
fi

echo "--- config in effect ---"
grep "llm.base-url\|llm.model\|mcp.aggregator" "$LOG"

# 2026-10-01: AgentService now retries its MCP tool-callback fetch up to 5x (1s apart) to
# dodge a known startup race against the aggregator — that alone can add ~5s on top of the
# ~6-9s Tomcat+Hikari already take, so give the port up to 25s total (12s above + up to 13
# more here) before calling it a real failure, instead of a single premature check.
for i in $(seq 1 13); do
  if ss -ltn 2>/dev/null | grep -q ":$PORT "; then
    echo "OK: listening on port $PORT"
    break
  fi
  sleep 1
  if [[ $i -eq 13 ]]; then
    echo "WARN: not yet listening on port $PORT after 25s total — check $LOG"
    tail -40 "$LOG"
  fi
done

echo "--- tool callback fetch outcome ---"
grep -i "wrapped.*MCP tool callback\|tool callback fetch" "$LOG" | tail -10
