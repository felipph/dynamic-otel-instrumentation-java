#!/bin/bash

# Reload script for triggering configuration reload via JMX.
# On WildFly/JBoss EAP, never enable com.sun.management.jmxremote at JVM start:
# it breaks org.jboss.logmanager.LogManager (WFLYSRV0056). Prefer jcmd after boot.

set -e
set -u

RED='\033[0;31m'
GREEN='\033[0;32m'
YELLOW='\033[1;33m'
NC='\033[0m'

CONTAINER_NAME=otel-jboss
PID=""

usage() {
    cat << EOF
Usage: $0 [OPTIONS]

Trigger configuration reload via JMX (jcmd) after the JVM has started.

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

echo "=========================================="
echo "Configuration Reload via JMX (jcmd)"
echo "=========================================="
echo ""
echo "WildFly/JBoss EAP: do not pass -Dcom.sun.management.jmxremote.* at boot."
echo "The ConfigManager MBean registers about 30s after start."
echo ""

MBEAN_NAME="com.otel.dynamic:type=ConfigManager"

reload_with_jcmd() {
    local runner="$1"
    local pid="$2"
    echo "Invoking ${MBEAN_NAME} reloadConfiguration on pid ${pid}..."
    if $runner jcmd "$pid" JMX.invoke "$MBEAN_NAME" reloadConfiguration; then
        return 0
    fi
    echo -e "${YELLOW}jcmd JMX.invoke failed; trying ManagementAgent.start after boot...${NC}"
    $runner jcmd "$pid" ManagementAgent.start \
        jmxremote.port=29999 \
        jmxremote.rmi.port=29999 \
        jmxremote.authenticate=false \
        jmxremote.ssl=false || true
    $runner jcmd "$pid" JMX.invoke "$MBEAN_NAME" reloadConfiguration
}

if [ -n "$PID" ]; then
    reload_with_jcmd "" "$PID"
    echo ""
    echo -e "${GREEN}Configuration reload triggered via jcmd.${NC}"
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
docker exec "$CONTAINER_NAME" jcmd "$JBOSS_PID" JMX.invoke "$MBEAN_NAME" reloadConfiguration

echo ""
echo -e "${GREEN}Configuration reload triggered via jcmd!${NC}"
echo ""
