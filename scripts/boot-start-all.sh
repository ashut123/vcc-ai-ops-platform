#!/usr/bin/env bash
# Brings up the ENTIRE QCell-SL stack from a cold boot, in dependency order, with the same
# verification discipline as restart-qcellsl-stack.sh. Meant to be run from the user's own
# crontab via @reboot (no root/systemd available on this box — see CLAUDE.md deployment
# notes), so it must be fully self-contained: no assumptions about cwd, no assumptions that
# any other service is already up, and tolerant of the network/filesystem not being fully
# ready for a while after boot.
#
# 2026-10-12: a real reboot left vcc-rag-tool up but vcc-mcp-server/vcc-mcp-client both down.
# Root cause: restart-qcellsl-stack.sh hard-fails (exit 1) the instant its tunnel/reachability
# gate doesn't pass, and the old version of this script only ever called it ONCE — so a slow
# boot (SSH/tunnel/networking taking longer than the original 20s budget to settle) meant the
# aggregator and client were simply never attempted again that night. Fixed by retrying the
# WHOLE verified chain several times, several minutes apart, instead of giving up after one try.
set -uo pipefail

AI_AGENTS_DEV="/telemune/ai-agents/development"
LOGS="/telemune/ai-agents/logs"
BOOT_LOG="$LOGS/boot-start.log"

mkdir -p "$LOGS"
exec >> "$BOOT_LOG" 2>&1
echo "===== boot-start-all.sh run at $(date -Iseconds) ====="

# Give the network/filesystem/DNS a moment to settle right after boot.
sleep 30

echo "--- 1/5: vcc-rag-tool (independent of the tunnel, start it once up front) ---"
cd "$AI_AGENTS_DEV/vcc-rag-agent" && ./start-rag-agent.sh || echo "WARN: vcc-rag-tool start reported a problem, see its own log"

echo "--- 2/5: tunnel + reachability + aggregator + client (verified chain, retried) ---"
MAX_ATTEMPTS=6
RETRY_DELAY=30
chain_ok=0
for attempt in $(seq 1 "$MAX_ATTEMPTS"); do
  echo "--- chain attempt $attempt/$MAX_ATTEMPTS at $(date -Iseconds) ---"
  if "$AI_AGENTS_DEV/scripts/restart-qcellsl-stack.sh"; then
    chain_ok=1
    echo "--- chain succeeded on attempt $attempt/$MAX_ATTEMPTS ---"
    break
  fi
  echo "WARN: chain attempt $attempt/$MAX_ATTEMPTS failed — retrying in ${RETRY_DELAY}s"
  sleep "$RETRY_DELAY"
done
if [[ "$chain_ok" -ne 1 ]]; then
  echo "FAIL: tunnel/aggregator/client chain did not come up healthy after $MAX_ATTEMPTS attempts — "
  echo "      check $LOGS/vcc-mcp-server and $LOGS/vcc-mcp-client logs, and the tunnel watchdog output."
fi

echo "--- 3/5: frontend ---"
cd "$AI_AGENTS_DEV/frontend/telemune-vcc-portal" && ./start-frontend.sh || echo "WARN: frontend start reported a problem"

echo "===== boot-start-all.sh finished at $(date -Iseconds) ====="
