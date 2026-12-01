#!/usr/bin/env bash
# Starts vcc-database-tool. Run from the directory containing the jar itself.
# Uses ~/jdk17/bin/java if present (for a no-root JDK17 install on an old-OS box like
# CentOS 7), otherwise falls back to whatever "java" is already on PATH.
set -uo pipefail

JAR="vcc-database-tool-0.0.1-SNAPSHOT.jar"
PROPS="db-tool.properties"
LOG="db-tool.log"
PORT=8091

if [[ -x "$HOME/jdk17/bin/java" ]]; then
  JAVA="$HOME/jdk17/bin/java"
else
  JAVA="java"
fi

if [[ ! -f "$JAR" ]]; then
  echo "FAIL: $JAR not found in $(pwd)" >&2
  exit 1
fi
if [[ ! -f "$PROPS" ]]; then
  echo "FAIL: $PROPS not found in $(pwd)" >&2
  exit 1
fi

echo "using java: $("$JAVA" -version 2>&1 | head -1)"

pkill -9 -f "$JAR" 2>/dev/null
sleep 2

nohup "$JAVA" -jar "$JAR" --spring.config.additional-location=file:./"$PROPS" > "$LOG" 2>&1 &
PID=$!
echo "started $JAR pid=$PID"

sleep 8
if ! kill -0 "$PID" 2>/dev/null; then
  echo "FAIL: process died within 8s — check $LOG"
  tail -60 "$LOG"
  exit 1
fi

if ss -ltn 2>/dev/null | grep -q ":$PORT "; then
  echo "OK: listening on port $PORT"
else
  echo "WARN: not yet listening on port $PORT — check $LOG"
  tail -40 "$LOG"
fi
