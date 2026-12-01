#!/usr/bin/env bash
# Starts vcc-mcp-server (the aggregator). Run from the vcc-mcp-server directory itself.
# ALWAYS re-runs the site reachability check first — it must be freshly regenerated before
# every aggregator start/restart (see scripts/site-reachability-check.sh's own header), since
# a stale site-connections.properties could point at a site that's since gone down.
set -uo pipefail

JAR="vcc-mcp-server-0.0.1-SNAPSHOT.jar"
PROPS="mcp-server.properties"
LOG_DIR="/telemune/ai-agents/logs/vcc-mcp-server"
LOG="$LOG_DIR/mcp-server.log"
PORT=8090

mkdir -p "$LOG_DIR"

if [[ ! -f "$JAR" ]]; then
  echo "FAIL: $JAR not found in $(pwd)" >&2
  exit 1
fi
if [[ ! -f "$PROPS" ]]; then
  echo "FAIL: $PROPS not found in $(pwd)" >&2
  exit 1
fi

echo "--- running site reachability check ---"
if [[ -x ../scripts/site-reachability-check.sh ]]; then
  ../scripts/site-reachability-check.sh
else
  echo "WARN: ../scripts/site-reachability-check.sh not found or not executable — skipping" >&2
fi

pkill -9 -f "$JAR" 2>/dev/null
sleep 2

nohup java -jar "$JAR" --spring.config.additional-location=file:./"$PROPS" > "$LOG" 2>&1 &
PID=$!
echo "started $JAR pid=$PID"

sleep 10
if ! kill -0 "$PID" 2>/dev/null; then
  echo "FAIL: process died within 10s — check $LOG"
  tail -60 "$LOG"
  exit 1
fi

echo "--- site connection results ---"
grep -i "resilient\|-> connected\|SKIPPED" "$LOG"

if ss -ltn 2>/dev/null | grep -q ":$PORT "; then
  echo "OK: listening on port $PORT"
else
  echo "WARN: not yet listening on port $PORT — check $LOG"
  tail -40 "$LOG"
fi
