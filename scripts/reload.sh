#!/bin/bash

# Reload script for triggering configuration reload via JMX.
# On WildFly/JBoss EAP, never enable com.sun.management.jmxremote at JVM start:
# it breaks org.jboss.logmanager.LogManager (WFLYSRV0056).
# OpenJDK jcmd has no JMX.invoke. After boot, start ManagementAgent and call
# com.otel.dynamic.jmx.JmxReloadCli against 127.0.0.1:${JMX_PORT}.

set -e
set -u

RED='\033[0;31m'
GREEN='\033[0;32m'
YELLOW='\033[1;33m'
NC='\033[0m'

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
ROOT_DIR="$(dirname "$SCRIPT_DIR")"

CONTAINER_NAME=otel-jboss
PID=""
JMX_PORT="${JMX_PORT:-29999}"
AGENT_JAR="${AGENT_JAR:-}"
DOCKER_AGENT_JAR="/opt/jboss/agents/dynamic-instrumentation-agent.jar"

usage() {
    cat << EOF
Usage: $0 [OPTIONS]

Trigger configuration reload via JMX after the JVM has started.

Options:
    -c, --container NAME    Docker container name (default: otel-jboss)
    -p, --pid PID           Local JVM pid (skips Docker)
    --help                  Show this help message

Examples:
    $0
    $0 -c my-jboss-container
    $0 -p 12345

EOF
    exit 1
}

while [[ $# -gt 0 ]]; do
    case $1 in
        -c|--container)
            CONTAINER_NAME="$2"
            shift 2
            ;;
        -p|--pid)
            PID="$2"
            shift 2
            ;;
        --help)
            usage
            ;;
        *)
            echo -e "${RED}Unknown option: $1${NC}"
            usage
            ;;
    esac
done

resolve_agent_jar() {
    if [ -n "$AGENT_JAR" ] && [ -f "$AGENT_JAR" ]; then
        return 0
    fi
    AGENT_JAR="$(/bin/ls -t "$ROOT_DIR"/target/dynamic-instrumentation-agent-*.jar 2>/dev/null | grep -v original- | head -1 || true)"
    if [ -z "$AGENT_JAR" ] || [ ! -f "$AGENT_JAR" ]; then
        echo -e "${RED}JAR do agente não encontrado em target/dynamic-instrumentation-agent-*.jar${NC}"
        echo "Compile com mvn -q clean package -DskipTests ou defina AGENT_JAR."
        exit 1
    fi
}

start_management_agent() {
    local runner="$1"
    local pid="$2"
    echo "Opening ManagementAgent on pid ${pid} port ${JMX_PORT} (ignored if already started)..."
    # Already-open agent returns a non-zero jcmd status; continue either way.
    $runner jcmd "$pid" ManagementAgent.start \
        "jmxremote.port=${JMX_PORT}" \
        "jmxremote.rmi.port=${JMX_PORT}" \
        jmxremote.authenticate=false \
        jmxremote.ssl=false || true
}

echo "=========================================="
echo "Configuration Reload via JMX"
echo "=========================================="
echo ""
echo "WildFly/JBoss EAP: do not pass -Dcom.sun.management.jmxremote.* at boot."
echo "The ConfigManager MBean registers about 30s after start."
echo ""

if [ -n "$PID" ]; then
    resolve_agent_jar
    start_management_agent "" "$PID"
    java -cp "$AGENT_JAR" com.otel.dynamic.jmx.JmxReloadCli "127.0.0.1:${JMX_PORT}" reload
    echo ""
    echo -e "${GREEN}Configuration reload triggered via JmxReloadCli.${NC}"
    exit 0
fi

if ! docker ps --format '{{.Names}}' 2>/dev/null | grep -q "^${CONTAINER_NAME}$"; then
    echo -e "${RED}Container '$CONTAINER_NAME' is not running${NC}"
    echo "Start the stack with ./scripts/start-stack.sh or pass --pid for a local JVM."
    exit 1
fi

JBOSS_PID=$(docker exec "$CONTAINER_NAME" pgrep -f 'jboss.home|jboss-modules|standalone' 2>/dev/null | head -1 || true)
if [ -z "$JBOSS_PID" ]; then
    echo -e "${RED}Could not find WildFly PID inside container${NC}"
    exit 1
fi

echo "Found WildFly PID: $JBOSS_PID"
start_management_agent "docker exec $CONTAINER_NAME" "$JBOSS_PID"
docker exec "$CONTAINER_NAME" java -cp "$DOCKER_AGENT_JAR" \
    com.otel.dynamic.jmx.JmxReloadCli "127.0.0.1:${JMX_PORT}" reload

echo ""
echo -e "${GREEN}Configuration reload triggered via JmxReloadCli!${NC}"
echo ""
