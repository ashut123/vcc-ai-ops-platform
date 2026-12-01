#!/usr/bin/env bash
# Run ONLY the VCC backend — the three Java services. Never touches the frontend, so it is
# safe to use while `npm run dev` is already serving the portal on :8080.
#
#   ./scripts/backend.sh              # build if needed, then start
#   ./scripts/backend.sh start        #   (same)
#   ./scripts/backend.sh stop
#   ./scripts/backend.sh restart
#   ./scripts/backend.sh status
#   ./scripts/backend.sh check        # health-check the backend (skips the browser-proxy step)
#   ./scripts/backend.sh build        # force a rebuild of all three jars
#   ./scripts/backend.sh logs [name]  # tail an application log (default vcc-mcp-client)
#
# Startup order matters and is handled by stack.sh:
#   vcc-database-tool (8091) -> vcc-mcp-server (8090) -> vcc-mcp-client (8083)
# The aggregator federates the tool server, and the agent connects to the aggregator.
#
# All real logic lives in scripts/stack.sh; this is a convenience front-end so there is
# only one implementation to maintain.

set -uo pipefail

ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
STACK="$ROOT/scripts/stack.sh"
LOG_DIR="${VCC_LOG_DIR:-/home/Ashutosh/logs}"

JARS=(
  "$ROOT/vcc-database-tool/target/vcc-database-tool-0.0.1-SNAPSHOT.jar"
  "$ROOT/vcc-mcp-server/target/vcc-mcp-server-0.0.1-SNAPSHOT.jar"
  "$ROOT/vcc-mcp-client/target/vcc-mcp-client-0.0.1-SNAPSHOT.jar"
)

missing_jars() {
  local j
  for j in "${JARS[@]}"; do [[ -f "$j" ]] || return 0; done
  return 1
}

banner() {
  echo
  echo "backend services"
  bash "$STACK" status | grep -vE "frontend|rag-tool|action-tool"
  echo
  echo "logs: $LOG_DIR/<service>.log        (full, rotated)"
  echo "      $LOG_DIR/<service>-error.log  (WARN+ only)"
  echo "      tail -f $LOG_DIR/*-error.log  # problems across all services"
  echo
}

start() {
  # Only build when a jar is actually absent — an unconditional rebuild would turn a
  # 10-second start into several minutes.
  if missing_jars; then
    echo "one or more jars missing — building first"
    bash "$STACK" build || { echo "BUILD FAILED — not starting"; exit 1; }
  fi
  bash "$STACK" start-backend
  local rc=$?
  banner
  if (( rc != 0 )); then
    echo "at least one service failed to start — check the logs above"
    exit 1
  fi
  if bash "$STACK" status | grep -q "frontend .*down"; then
    echo "note: the frontend is not running. Start it with:"
    echo "      ./scripts/stack.sh start-frontend"
    echo "      (or 'npm run dev' in telemune-vcc-portal)"
  fi
}

case "${1:-start}" in
  start)   start ;;
  stop)    bash "$STACK" stop-backend ;;
  restart) bash "$STACK" stop-backend; start ;;
  status)  bash "$STACK" status ;;
  check)   bash "$STACK" verify ;;
  build)   bash "$STACK" build ;;
  logs)    bash "$STACK" logs "${2:-vcc-mcp-client}" ;;
  *) echo "usage: $0 {start|stop|restart|status|check|build|logs [name]}"; exit 1 ;;
esac
