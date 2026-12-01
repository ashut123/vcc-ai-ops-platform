#!/usr/bin/env bash
# Starts vcc-rag-tool (aka vcc-rag-agent). Run from the vcc-rag-agent directory itself,
# expects vcc-rag-tool-0.0.1-SNAPSHOT.jar and rag-tool.properties to already be in this dir.
set -uo pipefail

JAR="vcc-rag-tool-0.0.1-SNAPSHOT.jar"
PROPS="rag-tool.properties"
LOG_DIR="/telemune/ai-agents/logs/vcc-rag-agent"
LOG="$LOG_DIR/rag-tool.log"
PORT=8092

mkdir -p "$LOG_DIR"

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

sleep 15
if ! kill -0 "$PID" 2>/dev/null; then
  echo "FAIL: process died within 15s — check $LOG"
  tail -40 "$LOG"
  exit 1
fi

if ss -ltn 2>/dev/null | grep -q ":$PORT "; then
  echo "OK: listening on port $PORT"
else
  echo "WARN: not yet listening on port $PORT — check $LOG"
  tail -40 "$LOG"
fi
