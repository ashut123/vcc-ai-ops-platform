#!/usr/bin/env bash
# Stops all three services started by start-all-live.sh. Safe to run even if some/none
# are actually running — pkill just reports nothing to kill in that case.

echo "Stopping vcc-mcp-client..."
pkill -f "vcc-mcp-client-0.0.1-SNAPSHOT.jar" && echo "stopped" || echo "was not running"

echo "Stopping vcc-mcp-server..."
pkill -f "vcc-mcp-server-0.0.1-SNAPSHOT.jar" && echo "stopped" || echo "was not running"

echo "Stopping vcc-rag-tool..."
pkill -f "vcc-rag-tool-0.0.1-SNAPSHOT.jar" && echo "stopped" || echo "was not running"

sleep 2
echo
echo "Remaining (should be empty):"
ps aux | grep -E "vcc-rag-tool|vcc-mcp-server|vcc-mcp-client" | grep -v grep
