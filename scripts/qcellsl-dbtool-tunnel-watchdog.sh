#!/usr/bin/env bash
# Self-healing SSH tunnel: ai-agents (10.100.1.33) -> aiops-readonly (10.130.5.10), carrying
# TWO forwarded ports over one SSH connection:
#   - local 8091 -> aiops-readonly's OWN port 8091 (vcc-database-tool, MCP)
#   - local 3306 -> 10.130.5.13:3306 (the real QCell-SL MySQL host, a THIRD machine reachable
#     only via aiops-readonly, not aiops-readonly itself — hence the different -L target form)
# Deploy and run on ai-agents ONLY. Not a one-shot command: this loops forever, so start it
# once with nohup/disown and leave it running.
#
# Why an SSH tunnel and not a plain TCP relay (contrast with expresso-relay-watchdog.sh):
# confirmed live 2026-09-29 that ONLY port 22 is open between ai-agents and aiops-readonly,
# and separately that ai-agents cannot reach 10.130.5.13 (MySQL) directly either — a raw TCP
# relay (socat) needs an already-open non-SSH path somewhere in the chain, and there isn't
# one here. SSH port forwarding is the only available transport for both.
#
# Known risk, already proven true once with Expresso's identical topology: SSH tunnels do not
# reliably sustain MCP's long-lived SSE session — expect "Session not found" errors to
# recur periodically for the 8091 forward. This script cannot fix that instability, only
# recover from it quickly by restarting the tunnel. The real fix is still the firewall rules
# opening 8091 and 3306 directly; treat this as a stopgap, not a permanent architecture.

REMOTE_USER="aiops-readonly"
REMOTE_HOST="10.130.5.10"
DBTOOL_PORT=8091
MYSQL_HOST="10.130.5.13"
MYSQL_PORT=3306
LOG=~/qcellsl-dbtool-tunnel-watchdog.log
TUNNEL_LOG=~/qcellsl-dbtool-tunnel.log
CHECK_INTERVAL=15

log() { echo "$(date '+%Y-%m-%d %H:%M:%S') $1" >> "$LOG"; }

# "--" before the pattern is required: pgrep/pkill can otherwise misparse a pattern starting
# with a dash ("-L ...") as an option flag to themselves rather than the search pattern —
# confirmed live 2026-09-29 this silently broke matching from inside this script even though
# the identical pattern worked fine tested standalone.
MATCH_PATTERN="-L ${DBTOOL_PORT}:localhost:${DBTOOL_PORT} -L ${MYSQL_PORT}:${MYSQL_HOST}:${MYSQL_PORT} ${REMOTE_USER}@${REMOTE_HOST}"

start_tunnel() {
    pkill -9 -f -- "$MATCH_PATTERN" 2>/dev/null
    sleep 1
    nohup ssh -N \
        -o "ServerAliveInterval=10" \
        -o "ServerAliveCountMax=3" \
        -o "ExitOnForwardFailure=yes" \
        -o "StrictHostKeyChecking=accept-new" \
        -L "${DBTOOL_PORT}:localhost:${DBTOOL_PORT}" \
        -L "${MYSQL_PORT}:${MYSQL_HOST}:${MYSQL_PORT}" \
        "${REMOTE_USER}@${REMOTE_HOST}" \
        >> "$TUNNEL_LOG" 2>&1 &
    log "started tunnel, pid=$!"
}

is_tunnel_running() {
    pgrep -f -- "$MATCH_PATTERN" > /dev/null
}

# Checks BOTH forwarded ports: the 8091 SSE endpoint (same check as before) AND a raw TCP
# connect to the local 3306 forward (MySQL has no simple HTTP-style health probe, so this
# just confirms the port accepts a connection rather than parsing protocol content).
is_tunnel_healthy() {
    local sse_resp mysql_ok
    sse_resp=$(timeout 6 curl -s -m 5 "http://localhost:${DBTOOL_PORT}/sse" 2>/dev/null | head -c 200)
    if [[ "$sse_resp" != *"event: endpoint"* ]]; then
        return 1
    fi
    timeout 5 bash -c "echo > /dev/tcp/localhost/${MYSQL_PORT}" 2>/dev/null
    mysql_ok=$?
    [[ "$mysql_ok" -eq 0 ]]
}

log "watchdog starting (dbtool: local ${DBTOOL_PORT} -> ${REMOTE_HOST}:${DBTOOL_PORT}; mysql: local ${MYSQL_PORT} -> ${MYSQL_HOST}:${MYSQL_PORT} via ${REMOTE_HOST})"
start_tunnel
sleep 5

while true; do
    if ! is_tunnel_running; then
        log "tunnel process missing — restarting"
        start_tunnel
        sleep 3
    elif ! is_tunnel_healthy; then
        log "tunnel running but failed health check (8091 SSE or 3306 MySQL not responding) — restarting"
        start_tunnel
        sleep 3
    fi
    sleep "$CHECK_INTERVAL"
done
