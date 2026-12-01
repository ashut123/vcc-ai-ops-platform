#!/usr/bin/env bash
# Local dev stack control for the Telemune VCC Operations Portal.
#
#   ./scripts/stack.sh start          | stop          | restart          # everything below
#   ./scripts/stack.sh start-backend  | stop-backend  | restart-backend  # Java services only
#   ./scripts/stack.sh start-frontend | stop-frontend                    # Vite only
#   ./scripts/stack.sh start-dba-agent | stop-dba-agent                  # master91's AI-DBA agent
#   ./scripts/stack.sh start-slave-tunnel | stop-slave-tunnel            # SSH tunnel to vccslave's agent
#   ./scripts/stack.sh status | verify | build | logs <name>
#
# For "the frontend is already running, just bring up the backend" use scripts/backend.sh
# (a thin wrapper over start-backend that also builds missing jars).
#
# Starts the four active services (vcc-rag-tool resumed 2026-08-24). vcc-action-tool
# (8093) is deliberately NOT started — still paused per CLAUDE.md. Note the aggregator
# must NOT have a paused tool-server configured in its application.yml while it is down:
# an unreachable SSE connection times out MCP init after 20s and stops the aggregator
# from starting.

set -uo pipefail

ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
RUN="$ROOT/.run"
mkdir -p "$RUN"

# Application log files (log4j2-spring.xml in each service reads this).
# Absolute, so log location never depends on the caller's cwd.
#   /home/Ashutosh/logs/<service>.log        full log,  daily/20MB roll, 14d or 500MB
#   /home/Ashutosh/logs/<service>-error.log  WARN+ only, 30d
#   /home/Ashutosh/logs/archive/             compressed rotations
# Distinct from $RUN/<service>.log, which is raw stdout capture — that one catches
# JVM-level failures (port in use, OOM) that happen before Log4j2 is initialised.
export VCC_LOG_DIR="${VCC_LOG_DIR:-/home/Ashutosh/logs}"
mkdir -p "$VCC_LOG_DIR"

# mvn needs JAVA_HOME on Java 17+; the shell profile here points it at Java 8, which
# breaks the Maven wrapper (Spring Boot 4 requires 17). Override it for this script only.
export JAVA_HOME="${JAVA_HOME_17:-/usr/lib/jvm/java-17-openjdk}"

# Shared secret for signing/verifying AI-DBA commands between vcc-database-tool (the
# "brain") and every DbaLocalAgent (master91, vccslave) — both sides must use the same
# value or the agent rejects every command with "bad signature" (DbaCommandSigner falls
# back to the literal "change-me-in-vault" if this is unset, which will NOT match an
# agent started with -Dhmac.secret=local-test-secret). Local/dev value only — replace
# with a real secrets manager (Vault/KMS) before this ever points at a non-test agent.
export AGENT_HMAC_SECRET="${AGENT_HMAC_SECRET:-local-test-secret}"

# SMTP credentials for replica stop/recovery alert emails (DbaMailService) — untracked,
# .gitignore'd (never commit SMTP_PASSWORD). Silently absent is fine: DbaMailService logs a
# warning and skips sending rather than failing ingest if these aren't set.
if [[ -f "$ROOT/.env.mail" ]]; then
  set -a
  # shellcheck disable=SC1091
  source "$ROOT/.env.mail"
  set +a
fi

# name|port|jar-relative-path   (start order matters: tool servers -> aggregator -> agent)
SERVICES=(
  "vcc-database-tool|8091|vcc-database-tool/target/vcc-database-tool-0.0.1-SNAPSHOT.jar"
  "vcc-rag-tool|8092|vcc-rag-tool/target/vcc-rag-tool-0.0.1-SNAPSHOT.jar"
  "vcc-mcp-server|8090|vcc-mcp-server/target/vcc-mcp-server-0.0.1-SNAPSHOT.jar"
  "vcc-mcp-client|8083|vcc-mcp-client/target/vcc-mcp-client-0.0.1-SNAPSHOT.jar"
)
BACKEND_PORTS=(8091 8092 8090 8083)
FRONTEND_PORT=8080

# AI-DBA fleet: master91's local agent + the SSH tunnel that exposes the slave
# (vccslave, 192.168.1.112) agent's command port to this box's dba-agents.conf entry
# (vccslave|http://127.0.0.1:9100). Both were previously started by hand (nohup / ssh -f)
# and died silently on reboot or terminal exit — managed here the same way as the Java
# services above so `stack.sh start`/`status` cover the whole fleet, not just the portal.
DBA_AGENT_JAR="/home/Ashutosh/Development/DBAgent/agent/target/dba-local-agent.jar"
DBA_AGENT_PORT=9099
SLAVE_SSH_HOST="192.168.1.112"
SLAVE_SSH_USER="telemune"
SLAVE_TUNNEL_LOCAL_PORT=9100

port_up()  { (ss -lnt 2>/dev/null || netstat -lnt 2>/dev/null) | grep -q ":$1[[:space:]]"; }

wait_port() { # wait_port <port> <timeout-s> <logfile>
  local p=$1 t=${2:-90} lf=${3:-}
  local end=$((SECONDS + t))
  while (( SECONDS < end )); do
    port_up "$p" && return 0
    # Fail fast on a crashed startup instead of burning the whole timeout. Spring Boot
    # does not always print "APPLICATION FAILED TO START" — a bean-creation failure
    # (e.g. an MCP SSE init timeout) surfaces as "Application run failed" instead.
    if [[ -n "$lf" ]] && grep -qiE "APPLICATION FAILED TO START|Application run failed|Error starting ApplicationContext" "$lf" 2>/dev/null; then
      return 1
    fi
    sleep 2
  done
  return 1
}

# ---------------------------------------------------------------- start

start_backend() {
  local failed=0
  for svc in "${SERVICES[@]}"; do
    IFS='|' read -r name port jar <<< "$svc"
    if port_up "$port"; then
      echo "  = $name already listening on $port"
      continue
    fi
    if [[ ! -f "$ROOT/$jar" ]]; then
      echo "  ! $name: jar missing ($jar) — run './scripts/stack.sh build' first"
      failed=1
      continue
    fi
    nohup java -jar "$ROOT/$jar" > "$RUN/$name.log" 2>&1 &
    echo $! > "$RUN/$name.pid"
    printf "  … %s starting on %s" "$name" "$port"
    if wait_port "$port" 120 "$RUN/$name.log"; then
      echo " — up"
    else
      echo " — FAILED (see $RUN/$name.log and $VCC_LOG_DIR/$name.log)"
      tail -20 "$RUN/$name.log"
      failed=1
    fi
  done
  return $failed
}

start_dba_agent() {
  if port_up "$DBA_AGENT_PORT"; then
    echo "  = master91 agent already listening on $DBA_AGENT_PORT"
    return 0
  fi
  if [[ ! -f "$DBA_AGENT_JAR" ]]; then
    echo "  ! master91 agent: jar missing ($DBA_AGENT_JAR)"
    return 1
  fi
  nohup java \
    -Dagent.id=master91 -Dsite.id=site1 -Dnode.role=master-a \
    -Ddb.url=jdbc:mariadb://127.0.0.1:3306/ \
    -Ddb.user=ai_dba_agent -Ddb.pass=ai_dba_agent \
    -Dcentral.url=http://127.0.0.1:8091 -Dhmac.secret=local-test-secret \
    -Dcommand.port="$DBA_AGENT_PORT" -Dcollect.interval.seconds=60 \
    -Dcheck.every.n.cycles=2 -Dcheck.mode=QUICK \
    -Dadmin.user=root -Dadmin.pass= \
    -jar "$DBA_AGENT_JAR" > "$RUN/master91-agent.log" 2>&1 &
  echo $! > "$RUN/master91-agent.pid"
  printf "  … master91 agent starting on %s" "$DBA_AGENT_PORT"
  wait_port "$DBA_AGENT_PORT" 30 "$RUN/master91-agent.log" && { echo " — up"; return 0; } \
    || { echo " — FAILED (see $RUN/master91-agent.log)"; return 1; }
}

start_slave_tunnel() {
  if port_up "$SLAVE_TUNNEL_LOCAL_PORT"; then
    echo "  = vccslave tunnel already listening on $SLAVE_TUNNEL_LOCAL_PORT"
    return 0
  fi
  ssh -f -N -o ExitOnForwardFailure=yes -o ConnectTimeout=5 \
    -L "$SLAVE_TUNNEL_LOCAL_PORT:127.0.0.1:9099" "$SLAVE_SSH_USER@$SLAVE_SSH_HOST"
  local rc=$?
  if (( rc != 0 )); then
    echo "  ! vccslave tunnel: ssh -f failed (host unreachable?)"
    return 1
  fi
  # ssh -f daemonizes itself; recover its pid by matching the exact forward spec so
  # stop_one's `kill -- -$pid` targets only this tunnel, not an unrelated ssh session.
  local pid
  pid=$(pgrep -f "ssh -f -N .* -L $SLAVE_TUNNEL_LOCAL_PORT:127.0.0.1:9099 $SLAVE_SSH_USER@$SLAVE_SSH_HOST" | head -1)
  [[ -n "$pid" ]] && echo "$pid" > "$RUN/vccslave-tunnel.pid"
  echo "  vccslave tunnel up: 127.0.0.1:$SLAVE_TUNNEL_LOCAL_PORT -> $SLAVE_SSH_HOST:9099"
}

start_frontend() {
  # Vite dev server on 8080, proxies /api and /agent to 8083.
  if port_up "$FRONTEND_PORT"; then
    echo "  = frontend already listening on $FRONTEND_PORT"
    return 0
  fi
  if [[ ! -d "$ROOT/telemune-vcc-portal/node_modules" ]]; then
    echo "  ! frontend: node_modules missing — run 'npm install' in telemune-vcc-portal"
    return 1
  fi
  # setsid so npm becomes a process-group leader — otherwise `kill -- -PID` on stop is a
  # no-op and Vite's child node process keeps holding 8080.
  ( cd "$ROOT/telemune-vcc-portal" && setsid nohup npm run dev > "$RUN/frontend.log" 2>&1 & echo $! > "$RUN/frontend.pid" )
  printf "  … frontend starting on %s" "$FRONTEND_PORT"
  wait_port "$FRONTEND_PORT" 120 && { echo " — up"; return 0; } \
    || { echo " — FAILED (see $RUN/frontend.log)"; return 1; }
}

# ---------------------------------------------------------------- stop

stop_one() { # stop_one <name>
  local name=$1 pf="$RUN/$1.pid"
  if [[ -f "$pf" ]]; then
    local pid; pid=$(cat "$pf")
    kill -- "-$pid" 2>/dev/null || kill "$pid" 2>/dev/null   # group first, then bare pid
    rm -f "$pf"
    echo "  stopped $name (pid $pid)"
  else
    echo "  $name: no pidfile (not started by this script)"
  fi
}

# Kills anything still holding the given ports, then waits for release. Scoped to the
# ports passed in — a backend-only stop must never wait on or kill :8080, or it would
# take down a frontend the caller deliberately left running.
release_ports() {
  local ports=("$@") p pid pids

  for p in "${ports[@]}"; do
    if port_up "$p"; then
      pids=$(ss -lntp 2>/dev/null | grep ":$p " | grep -oE 'pid=[0-9]+' | cut -d= -f2 | sort -u)
      for pid in $pids; do
        kill "$pid" 2>/dev/null && echo "  stopped survivor on :$p (pid $pid)"
      done
    fi
  done

  # Wait for actual release. Without this, `stop && start` races: start's port_up check
  # still sees the old listener and silently skips launching the service.
  local end=$((SECONDS + 30)) held
  while (( SECONDS < end )); do
    held=0
    for p in "${ports[@]}"; do port_up "$p" && held=1; done
    (( held )) || return 0
    sleep 1
  done

  # Still held after 30s — escalate rather than leave a half-stopped stack.
  for p in "${ports[@]}"; do
    if port_up "$p"; then
      pids=$(ss -lntp 2>/dev/null | grep ":$p " | grep -oE 'pid=[0-9]+' | cut -d= -f2 | sort -u)
      for pid in $pids; do
        kill -9 "$pid" 2>/dev/null && echo "  SIGKILLed stubborn pid $pid on :$p"
      done
    fi
  done
}

stop_backend() {
  # Reverse of start order: agent -> aggregator -> tool servers.
  stop_one vcc-mcp-client
  stop_one vcc-mcp-server
  stop_one vcc-rag-tool
  stop_one vcc-database-tool
  release_ports "${BACKEND_PORTS[@]}"
}

stop_frontend() {
  stop_one frontend
  release_ports "$FRONTEND_PORT"
}

stop_dba_agent() {
  stop_one master91-agent
  release_ports "$DBA_AGENT_PORT"
}

stop_slave_tunnel() {
  stop_one vccslave-tunnel
  release_ports "$SLAVE_TUNNEL_LOCAL_PORT"
}

# ---------------------------------------------------------------- info

status() {
  printf "%-20s %-6s %s\n" SERVICE PORT STATE
  for row in "vcc-database-tool 8091" "vcc-rag-tool 8092" "vcc-mcp-server 8090" "vcc-mcp-client 8083" "frontend 8080" "master91-agent $DBA_AGENT_PORT" "vccslave-tunnel $SLAVE_TUNNEL_LOCAL_PORT"; do
    set -- $row
    port_up "$2" && printf "%-20s %-6s %s\n" "$1" "$2" "UP" || printf "%-20s %-6s %s\n" "$1" "$2" "down"
  done
  printf "%-20s %-6s %s\n" "vcc-action-tool" 8093 "paused (mutating — Phase 7)"
}

verify() {
  echo "1. MySQL/MariaDB read path"
  mysql -h 192.168.1.91 -u vcc -pvcc -N -B -e "SELECT CONCAT('   ok — ',@@version,' schema=',DATABASE());" vcc 2>/dev/null \
    || echo "   FAIL — cannot reach 192.168.1.91:3306"

  echo "2. Backend health (8083)"
  curl -sf --max-time 10 http://localhost:8083/agent/health && echo || echo "   FAIL"

  echo "3. Metric endpoint (8083 direct)"
  curl -sf --max-time 10 http://localhost:8083/api/live-calls && echo || echo "   FAIL"

  echo "4. Same endpoint through the Vite proxy (the real browser path)"
  if port_up "$FRONTEND_PORT"; then
    curl -sf --max-time 15 http://localhost:8080/api/live-calls && echo || echo "   FAIL"
  else
    echo "   SKIPPED — frontend not running on $FRONTEND_PORT (backend-only run)"
  fi

  # NOTE: use a question known to work. "How many tables are in the database?" is a
  # reproducible FAILURE — the model leaks a raw <tool_call>listAllTables and the safety net
  # in AgentService has no branch for that tool, so it returns the generic error.
  # Don't treat that question as a stack-health signal.
  echo "5. Full agent path: LLM (OpenAI) -> MCP aggregator -> db-tool -> MariaDB"
  curl -sf --max-time 120 -X POST http://localhost:8083/agent/ask \
    -H 'Content-Type: application/json' \
    -d '{"question":"How many subscribers are there in total?"}' && echo || echo "   FAIL"

  echo "6. Tools federated by the aggregator"
  # Read the application log, not the stdout capture: the latter contains ANSI colour codes
  # that make grep treat it as binary ("Binary file ... matches"). -a keeps it text either way.
  grep -ah "federated .* tool(s) total\|Registered tools" \
      "$VCC_LOG_DIR"/vcc-mcp-server.log "$RUN"/vcc-mcp-server.log 2>/dev/null \
      | tail -1 || echo "   (no aggregator log)"

  # ---- Phase 1 ----
  echo "7. Service health strip (/api/health/services)"
  curl -sf --max-time 10 http://localhost:8083/api/health/services \
    | python3 -c 'import sys,json;d=json.load(sys.stdin);print("   up=%s down=%s notConfigured=%s checkedAt=%s"%(d["upCount"],d["downCount"],d["notConfiguredCount"],d["checkedAt"]));[print("     %-20s %-15s %s"%(s["name"],s["status"],s["target"])) for s in d["services"]]' \
    2>/dev/null || echo "   FAIL"

  echo "8. Metric sampler (/api/metrics)"
  curl -sf --max-time 10 http://localhost:8083/api/metrics \
    | python3 -c '
import sys,json
d=json.load(sys.stdin)
if not d.get("metricsTableAvailable"):
    print("   table NOT present — run db/migrations/001_vcc_portal_metrics.sql")
else:
    m=d["metrics"]; have=[x for x in m if x["latestValue"] is not None]
    print("   table present — %d/%d metrics have data" % (len(have), len(m)))
    for x in m:
        v = x["latestValue"]
        print("     %-32s %-12s %s" % (x["metric"], x["tier"],
              ("(no data yet)" if v is None else v)))' \
    2>/dev/null || echo "   FAIL"

  echo "9. Tool invocation log + safety-net counter (/api/agent/tools)"
  curl -sf --max-time 10 http://localhost:8083/api/agent/tools \
    | python3 -c '
import sys,json
d=json.load(sys.stdin)
if not d.get("tableAvailable"):
    print("   table NOT present — run db/migrations/003_tool_invocations.sql")
else:
    oc=d.get("outcomeCounts",{})
    print("   table present — %d invocation(s) in last %sm, outcomes=%s"
          % (sum(oc.values()), d.get("outcomeCountsWindowMinutes"), oc))
    for r in d["recent"][:3]:
        print("     %-28s %-10s %5sms  %s" % (r["tool"], r["outcome"], r["ms"], (r.get("detail") or "")[:40]))' \
    2>/dev/null || echo "   FAIL"

  echo "10. Recent Q&A feed (/api/agent/qa)"
  curl -sf --max-time 10 http://localhost:8083/api/agent/qa \
    | python3 -c '
import sys,json
d=json.load(sys.stdin); r=d.get("recent",[])
print("   %d entr%s in ring" % (len(r), "y" if len(r)==1 else "ies"))
for e in r[:2]:
    print("     %-40s -> %-30s (%sms)" % ((e["question"] or "")[:40], (e.get("answer") or "")[:30], e["totalMs"]))' \
    2>/dev/null || echo "   FAIL"

  echo "11. MCP/SSE connection health, both hops (/api/mcp/connections)"
  curl -sf --max-time 10 http://localhost:8083/api/mcp/connections \
    | python3 -c '
import sys,json
d=json.load(sys.stdin)
for h in d.get("hops",[]):
    print("   %-24s %-20s %-12s ping=%sms reconnects=%s" % (
        h["hop"], h["target"], h["status"], h["pingMs"], h.get("reconnectsObserved")))' \
    2>/dev/null || echo "   FAIL"
}
build() {
  echo "JAVA_HOME=$JAVA_HOME"
  for d in vcc-database-tool vcc-rag-tool vcc-mcp-server vcc-mcp-client; do
    echo "=== building $d ==="
    ( cd "$ROOT/$d" && ./mvnw -q -DskipTests package ) || { echo "BUILD FAILED: $d"; return 1; }
  done
  echo "all builds ok"
}

case "${1:-}" in
  start)            start_backend; start_dba_agent; start_slave_tunnel; start_frontend ;;
  stop)             stop_frontend; stop_dba_agent; stop_slave_tunnel; stop_backend ;;
  restart)          stop_frontend; stop_dba_agent; stop_slave_tunnel; stop_backend
                    start_backend; start_dba_agent; start_slave_tunnel; start_frontend ;;
  start-backend)    start_backend ;;
  stop-backend)     stop_backend ;;
  restart-backend)  stop_backend; start_backend ;;
  start-frontend)   start_frontend ;;
  stop-frontend)    stop_frontend ;;
  start-dba-agent)  start_dba_agent ;;
  stop-dba-agent)   stop_dba_agent ;;
  start-slave-tunnel) start_slave_tunnel ;;
  stop-slave-tunnel)  stop_slave_tunnel ;;
  status)           status ;;
  verify)           verify ;;
  build)            build ;;
  logs)             tail -f "$VCC_LOG_DIR/${2:-vcc-mcp-client}.log" ;;
  *) echo "usage: $0 {start|stop|restart|start-backend|stop-backend|restart-backend|start-frontend|stop-frontend|start-dba-agent|stop-dba-agent|start-slave-tunnel|stop-slave-tunnel|status|verify|build|logs <name>}"; exit 1 ;;
esac
