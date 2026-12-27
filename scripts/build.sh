#!/bin/bash

# Build script for Dynamic OpenTelemetry Instrumentation Agent
# This script builds the agent JAR with all dependencies shaded

set -e
set -u

RED='\033[0;31m'
GREEN='\033[0;32m'
YELLOW='\033[1;33m'
NC='\033[0m'

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
PROJECT_ROOT="$(dirname "$SCRIPT_DIR")"

echo "=========================================="
echo "Dynamic Instrumentation Agent Build Script"
echo "=========================================="

if ! command -v mvn &> /dev/null; then
    echo -e "${RED}Error: Maven is not installed${NC}"
    echo "Please install Maven 3.6+ to build this project"
    exit 1
fi

echo -e "${GREEN}Maven version:${NC}"
mvn --version | head -n 1

echo ""
echo "Building project..."

cd "$PROJECT_ROOT"

echo "Running: mvn clean package -DskipTests"
mvn clean package -DskipTests

AGENT_JAR="$(/bin/ls -t "$PROJECT_ROOT"/target/dynamic-instrumentation-agent-*.jar 2>/dev/null | grep -v original- | head -1 || true)"

if [ -z "$AGENT_JAR" ] || [ ! -f "$AGENT_JAR" ]; then
    echo ""
    echo -e "${RED}========================================${NC}"
    echo -e "${RED}Build failed: shaded JAR not found${NC}"
    echo -e "${RED}========================================${NC}"
    exit 1
fi

echo ""
echo -e "${GREEN}========================================${NC}"
echo -e "${GREEN}Build successful!${NC}"
echo -e "${GREEN}========================================${NC}"
echo ""
echo "Agent JAR location: $AGENT_JAR"
echo ""
echo "To use the agent, add both -javaagent flags and the OTel extension:"
echo "  java \\"
echo "    -javaagent:/path/to/opentelemetry-javaagent.jar \\"
echo "    -javaagent:$AGENT_JAR \\"
echo "    -Dotel.javaagent.extensions=$AGENT_JAR \\"
echo "    -Dinstrumentation.config.path=/path/to/instrumentation.json \\"
echo "    -jar my-application.jar"
echo ""
echo "Hot reload of instrumentation.json also requires the second -javaagent."
echo "Optional file watcher: -Dotel.dynamic.watch.enabled=true"
echo ""
