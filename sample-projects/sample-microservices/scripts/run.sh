#!/bin/bash

# Run the microservices sample locally
# Usage: ./run.sh [port]

set -e

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
PROJECT_DIR="$(dirname "$SCRIPT_DIR")"
ROOT_DIR="$(dirname "$(dirname "$PROJECT_DIR")")"
PORT=${1:-8080}

OTEL_AGENT_VERSION="2.25.0"
OTEL_AGENT_URL="https://github.com/open-telemetry/opentelemetry-java-instrumentation/releases/download/v${OTEL_AGENT_VERSION}/opentelemetry-javaagent.jar"
OTEL_AGENT_DIR="$(cd "$PROJECT_DIR/.." && pwd)/.otel-agent"
OTEL_AGENT="${OTEL_AGENT_DIR}/opentelemetry-javaagent.jar"

export OTEL_METRICS_EXPORTER="${OTEL_METRICS_EXPORTER:-none}"
export OTEL_LOGS_EXPORTER="${OTEL_LOGS_EXPORTER:-none}"
export OTEL_TRACES_EXPORTER="${OTEL_TRACES_EXPORTER:-otlp}"
export MANAGEMENT_HEALTH_RABBIT_ENABLED="${MANAGEMENT_HEALTH_RABBIT_ENABLED:-false}"

echo "=========================================="
echo "Sample Microservices - Local Run"
echo "=========================================="
echo "Port: $PORT"
echo "Service Name: order-service-local"
echo ""

resolve_extension() {
    EXTENSION_PATH="$(/bin/ls -t "$ROOT_DIR"/target/dynamic-instrumentation-agent-*.jar 2>/dev/null | grep -v original- | head -1 || true)"
}

resolve_extension
if [ -z "$EXTENSION_PATH" ] || [ ! -f "$EXTENSION_PATH" ]; then
    echo "Building extension..."
    cd "$ROOT_DIR"
    mvn clean package -DskipTests -q
    resolve_extension
fi

if [ -z "$EXTENSION_PATH" ] || [ ! -f "$EXTENSION_PATH" ]; then
    echo "Could not resolve dynamic-instrumentation-agent JAR in $ROOT_DIR/target"
    exit 1
fi

# Download OTel agent if not present (centralized under sample-projects/.otel-agent)
if [ ! -f "$OTEL_AGENT" ]; then
    echo "Downloading OpenTelemetry Java Agent v${OTEL_AGENT_VERSION}..."
    mkdir -p "$OTEL_AGENT_DIR"
    curl -L -o "$OTEL_AGENT" "$OTEL_AGENT_URL"
fi

echo ""
echo "Starting application..."
echo "- Jaeger UI: http://localhost:16686"
echo "- RabbitMQ Management: http://localhost:15672 (guest/guest)"
echo "- Application Health: http://localhost:$PORT/api/health"
echo "- HTTP smoke without RabbitMQ: MANAGEMENT_HEALTH_RABBIT_ENABLED=false (default in this script)"
echo ""

cd "$PROJECT_DIR"

# Build if needed
if [ ! -f "target/sample-microservices-1.0.0.jar" ]; then
    echo "Building application..."
    mvn clean package -DskipTests -q
fi

# Run with OTel agent and extension
java \
    -javaagent:"$OTEL_AGENT" \
    -javaagent:"$EXTENSION_PATH" \
    -Dotel.javaagent.extensions="$EXTENSION_PATH" \
    -Dotel.service.name=order-service-local \
    -Dotel.exporter.otlp.endpoint=http://localhost:4317 \
    -Dotel.exporter.otlp.protocol=grpc \
    -Dinstrumentation.config.path="$PROJECT_DIR/config/instrumentation.json" \
    -DPORT=$PORT \
    -Dspring.application.name=order-service-local \
    -jar target/sample-microservices-1.0.0.jar
