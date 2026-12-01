#!/usr/bin/env bash
# Starts the frontend in dev mode (npm run dev). Self-locating — safe to run as
# ./start-frontend.sh, bash start-frontend.sh, or sh start-frontend.sh, from ANY directory;
# it finds telemune-vcc-portal/ itself instead of requiring the caller to already be there.
set -uo pipefail

# Resolve this script's own real directory, then look for telemune-vcc-portal as a sibling
# of scripts/ (local dev layout) or as the current/parent directory (live-server layout where
# this script is copied directly inside telemune-vcc-portal/) — tries both so it works on
# either deployment shape without editing paths per-server.
SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]:-$0}")" && pwd)"
if [[ -f "$SCRIPT_DIR/package.json" ]]; then
  APP_DIR="$SCRIPT_DIR"
elif [[ -f "$SCRIPT_DIR/../telemune-vcc-portal/package.json" ]]; then
  APP_DIR="$(cd "$SCRIPT_DIR/../telemune-vcc-portal" && pwd)"
elif [[ -f "$(pwd)/package.json" ]]; then
  APP_DIR="$(pwd)"
else
  echo "FAIL: could not find telemune-vcc-portal/package.json near $SCRIPT_DIR or $(pwd)" >&2
  exit 1
fi
cd "$APP_DIR"

LOG="$APP_DIR/../frontend-dev.log"
PORT=8080

# Node was installed as a no-root portable tarball on servers with no internet access and no
# sudo — it is NOT on PATH by default in a fresh shell there. Try every known install spot
# before giving up; additive only — a real system Node found via `command -v` always wins.
if ! command -v node >/dev/null 2>&1; then
  for CAND in "$HOME/node22/bin" "$HOME/node/bin" "/usr/local/node22/bin" "/opt/node22/bin"; do
    if [[ -x "$CAND/node" ]]; then
      export PATH="$CAND:$PATH"
      break
    fi
  done
fi

if ! command -v node >/dev/null 2>&1; then
  echo "FAIL: node not found on PATH, and none of the known portable-install paths" \
       "(~/node22, ~/node, /usr/local/node22, /opt/node22) have it either." \
       "Either install Node, or scp the node22 tarball here and extract it to ~/node22." >&2
  exit 1
fi
if ! command -v npm >/dev/null 2>&1; then
  echo "FAIL: npm not found even though node is on PATH ($(command -v node)) — check the" \
       "Node install is complete (npm ships alongside node in the same bin/ dir)." >&2
  exit 1
fi

echo "using node: $(command -v node) ($(node --version))"

if [[ ! -d node_modules ]]; then
  echo "node_modules missing — running npm install first (one-time, may take a minute)..."
  npm install || { echo "FAIL: npm install failed — check network/registry access from this host" >&2; exit 1; }
fi

pkill -9 -f "vite dev" 2>/dev/null || true
sleep 2

nohup npm run dev -- --host 0.0.0.0 > "$LOG" 2>&1 &
PID=$!
echo "started pid=$PID"

sleep 10
if ! kill -0 "$PID" 2>/dev/null; then
  echo "FAIL: process died within 10s — check $LOG" >&2
  tail -40 "$LOG"
  exit 1
fi

if ss -ltn 2>/dev/null | grep -q ":$PORT "; then
  echo "OK: listening on port $PORT"
else
  echo "WARN: not yet listening on port $PORT — check $LOG"
  tail -40 "$LOG"
fi
