#!/bin/bash

# Sample Spring WebFlux - Startup Script
# This script starts the application with OpenTelemetry instrumentation

set -e

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
PROJECT_DIR="$(dirname "$SCRIPT_DIR")"
EXTENSION_DIR="$(dirname "$(dirname "$PROJECT_DIR")")"
ROOT_DIR="$EXTENSION_DIR"

# Default values
OTEL_AGENT_VERSION="2.25.0"
OTEL_AGENT_URL="https://github.com/open-telemetry/opentelemetry-java-instrumentation/releases/download/v${OTEL_AGENT_VERSION}/opentelemetry-javaagent.jar"
OTEL_AGENT_DIR="$(cd "$PROJECT_DIR/.." && pwd)/.otel-agent"
OTEL_AGENT_PATH="${OTEL_AGENT_DIR}/opentelemetry-javaagent.jar"
CONFIG_PATH="${PROJECT_DIR}/src/main/resources/instrumentation.json"
OTEL_ENDPOINT="${OTEL_ENDPOINT:-http://localhost:4317}"
SERVICE_NAME="${SERVICE_NAME:-sample-spring-webflux}"
SERVER_PORT="${SERVER_PORT:-8081}"

export OTEL_METRICS_EXPORTER="${OTEL_METRICS_EXPORTER:-none}"
export OTEL_LOGS_EXPORTER="${OTEL_LOGS_EXPORTER:-none}"
export OTEL_TRACES_EXPORTER="${OTEL_TRACES_EXPORTER:-otlp}"

# Colors for output
RED='\033[0;31m'
GREEN='\033[0;32m'
YELLOW='\033[1;33m'
NC='\033[0m'

log_info() { echo -e "${GREEN}[INFO]${NC} $1"; }
log_warn() { echo -e "${YELLOW}[WARN]${NC} $1"; }
log_error() { echo -e "${RED}[ERROR]${NC} $1"; }

resolve_extension() {
    EXTENSION_PATH="$(/bin/ls -t "$ROOT_DIR"/target/dynamic-instrumentation-agent-*.jar 2>/dev/null | grep -v original- | head -1 || true)"
}

check_maven() {
    if ! command -v mvn &> /dev/null; then
        log_error "Maven is not installed."
        exit 1
    fi
}

build_project() {
    log_info "Building project..."
    cd "$PROJECT_DIR"
    mvn clean package -DskipTests -q
}

download_otel_agent() {
    if [ ! -f "$OTEL_AGENT_PATH" ]; then
        log_info "Downloading OpenTelemetry Java Agent..."
        mkdir -p "$OTEL_AGENT_DIR"
        curl -L -o "$OTEL_AGENT_PATH" "$OTEL_AGENT_URL"
    else
        log_info "OpenTelemetry Java Agent already exists at $OTEL_AGENT_PATH"
    fi
}

build_extension() {
    resolve_extension
    if [ -z "$EXTENSION_PATH" ] || [ ! -f "$EXTENSION_PATH" ]; then
        log_info "Building extension..."
        cd "$EXTENSION_DIR"
        mvn clean package -DskipTests -q
        resolve_extension
    else
        log_info "Extension already exists: $EXTENSION_PATH"
    fi
    if [ -z "$EXTENSION_PATH" ] || [ ! -f "$EXTENSION_PATH" ]; then
        log_error "Could not resolve dynamic-instrumentation-agent JAR in $ROOT_DIR/target"
        exit 1
    fi
}

start_app() {
    log_info "Starting application..."
    log_info "  Service: $SERVICE_NAME"
    log_info "  Endpoint: $OTEL_ENDPOINT"
    log_info "  Config: $CONFIG_PATH"
    log_info "  Extension: $EXTENSION_PATH"
    log_info "  Agent: $OTEL_AGENT_PATH"
    log_info "  Server Port: $SERVER_PORT"
    cd "$PROJECT_DIR"
    java \
        -javaagent:"$OTEL_AGENT_PATH" \
        -javaagent:"$EXTENSION_PATH" \
        -Dotel.javaagent.extensions="$EXTENSION_PATH" \
        -Dinstrumentation.config.path="$CONFIG_PATH" \
        -Dotel.service.name="$SERVICE_NAME" \
        -Dotel.exporter.otlp.endpoint="$OTEL_ENDPOINT" \
        -Dotel.exporter.otlp.protocol=grpc \
        -Dserver.port="$SERVER_PORT" \
        -jar target/sample-spring-webflux-1.0.0.jar
}

main() {
    log_info "Sample Spring WebFlux - Startup"
    check_maven
    build_extension
    build_project
    download_otel_agent
    start_app
}

main "$@"
