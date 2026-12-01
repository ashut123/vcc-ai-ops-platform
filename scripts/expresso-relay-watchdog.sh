#!/usr/bin/env bash
# Self-healing TCP relay for support@10.100.1.37 -> Expresso vcc-database-tool (10.71.0.44:8091).
# Deploy and run on .37 only. Not a one-shot command: this loops forever, so start it once
# with nohup/disown and leave it running.
#
# Why this exists (2026-09-23): a bare `socat TCP-LISTEN:...,fork ... &` kept failing three
# different ways over one debugging session — (1) process exits and nothing restarts it,
# (2) process stays alive but a connection returns "Empty reply from server" (accepted then
# closed with zero bytes), (3) a connection opens and the TCP handshake succeeds but the
# actual HTTP request payload never arrives at the backend at all (silent). Plain process
# supervision only catches failure mode (1) — this script also actively probes the SSE
# endpoint on every cycle and force-restarts on failure modes (2) and (3) too.

TARGET_HOST=10.71.0.44
TARGET_PORT=8091
LISTEN_PORT=8091
LOG=~/expresso-relay-watchdog.log
RELAY_LOG=~/expresso-tcp-proxy.log
CHECK_INTERVAL=15

log() { echo "$(date '+%Y-%m-%d %H:%M:%S') $1" >> "$LOG"; }

start_relay() {
    pkill -9 -f "socat TCP-LISTEN:${LISTEN_PORT}" 2>/dev/null
    sleep 1
    nohup socat TCP-LISTEN:${LISTEN_PORT},fork,reuseaddr,bind=0.0.0.0,keepalive,keepidle=20,keepintvl=10,keepcnt=3 \
        TCP:${TARGET_HOST}:${TARGET_PORT},keepalive,keepidle=20,keepintvl=10,keepcnt=3 \
        >> "$RELAY_LOG" 2>&1 &
    log "started relay, pid=$!"
}

is_relay_running() {
    pgrep -f "socat TCP-LISTEN:${LISTEN_PORT}" > /dev/null
}

# Reads the first ~200 bytes of the SSE stream through our OWN relay (not Expresso directly)
# so this exercises the exact path real clients use. `head -c` closing the pipe early is what
# lets this return instead of hanging on a stream that never ends by itself.
is_relay_healthy() {
    local resp
    resp=$(timeout 6 curl -s -m 5 "http://localhost:${LISTEN_PORT}/sse" 2>/dev/null | head -c 200)
    [[ "$resp" == *"event: endpoint"* ]]
}

log "watchdog starting (target=${TARGET_HOST}:${TARGET_PORT}, listen=${LISTEN_PORT})"
start_relay
sleep 2

while true; do
    if ! is_relay_running; then
        log "relay process missing — restarting"
        start_relay
        sleep 3
    elif ! is_relay_healthy; then
        log "relay running but failed health check (no valid SSE response) — restarting"
        start_relay
        sleep 3
    fi
    sleep "$CHECK_INTERVAL"
done
