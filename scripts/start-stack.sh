#!/bin/bash
# ============================================================================
# Script para iniciar a stack completa de testes (Jaeger + WildFly)
# ============================================================================
#
# Este script:
# 1. Compila o agente e o sample-spring-webmvc.war (-Pjboss) se necessário
# 2. Baixa o OTel Java Agent 2.25.0 se ausente
# 3. Inicia a stack Docker Compose v2
# 4. Aguarda os serviços e mostra as URLs
#
# Uso:
#   ./scripts/start-stack.sh
#
# ============================================================================

set -e
set -u

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
ROOT_DIR="$(dirname "$SCRIPT_DIR")"
SAMPLE_DIR="$ROOT_DIR/sample-projects/sample-spring-webmvc"
OTEL_AGENT_DIR="$ROOT_DIR/sample-projects/.otel-agent"
OTEL_AGENT_PATH="$OTEL_AGENT_DIR/opentelemetry-javaagent.jar"
OTEL_AGENT_VERSION="2.25.0"
OTEL_AGENT_URL="https://github.com/open-telemetry/opentelemetry-java-instrumentation/releases/download/v${OTEL_AGENT_VERSION}/opentelemetry-javaagent.jar"
WAR_PATH="$SAMPLE_DIR/target/sample-spring-webmvc.war"

RED='\033[0;31m'
GREEN='\033[0;32m'
YELLOW='\033[1;33m'
BLUE='\033[0;34m'
NC='\033[0m'

resolve_agent_jar() {
    AGENT_JAR="$(/bin/ls -t "$ROOT_DIR"/target/dynamic-instrumentation-agent-*.jar 2>/dev/null | grep -v original- | head -1 || true)"
}

wait_for_service() {
    local name=$1
    local url=$2
    local max_attempts=${3:-30}

    echo -n "Aguardando $name..."
    for i in $(seq 1 "$max_attempts"); do
        if curl -sf "$url" > /dev/null 2>&1; then
            echo -e " ${GREEN}✓${NC}"
            return 0
        fi
        echo -n "."
        sleep 2
    done
    echo -e " ${RED}✗${NC}"
    return 1
}

echo "=========================================="
echo "  Dynamic OTel Instrumentation - Stack"
echo "=========================================="
echo ""

if ! command -v mvn >/dev/null 2>&1; then
    echo -e "${RED}Maven não encontrado${NC}"
    exit 1
fi
if ! command -v docker >/dev/null 2>&1; then
    echo -e "${RED}Docker não encontrado${NC}"
    exit 1
fi

echo -e "${BLUE}Preparando artefatos...${NC}"
echo ""

resolve_agent_jar
if [ -z "${AGENT_JAR}" ] || [ ! -f "$AGENT_JAR" ]; then
    echo "Compilando o agente..."
    (cd "$ROOT_DIR" && mvn -q clean package -DskipTests)
    resolve_agent_jar
fi
if [ -z "${AGENT_JAR}" ] || [ ! -f "$AGENT_JAR" ]; then
    echo -e "${RED}JAR do agente não encontrado em target/dynamic-instrumentation-agent-*.jar${NC}"
    exit 1
fi
echo -e "${GREEN}✓ Agente: $AGENT_JAR${NC}"

# Compose mounts the 1.2.0 filename; keep a copy if the build produced another version.
if [ ! -f "$ROOT_DIR/target/dynamic-instrumentation-agent-1.2.0.jar" ]; then
    cp "$AGENT_JAR" "$ROOT_DIR/target/dynamic-instrumentation-agent-1.2.0.jar"
    echo -e "${YELLOW}Copiado para target/dynamic-instrumentation-agent-1.2.0.jar (mount do Compose)${NC}"
fi

if [ ! -f "$OTEL_AGENT_PATH" ]; then
    echo "Baixando OpenTelemetry Java Agent ${OTEL_AGENT_VERSION}..."
    mkdir -p "$OTEL_AGENT_DIR"
    curl -fL -o "$OTEL_AGENT_PATH" "$OTEL_AGENT_URL"
fi
echo -e "${GREEN}✓ OTel Java Agent: $OTEL_AGENT_PATH${NC}"

if [ ! -f "$WAR_PATH" ]; then
    echo "Compilando sample-spring-webmvc.war (-Pjboss)..."
    (cd "$ROOT_DIR" && mvn -q -f sample-projects/sample-spring-webmvc/pom.xml clean package -Pjboss -DskipTests)
fi
if [ ! -f "$WAR_PATH" ]; then
    echo -e "${RED}WAR não encontrado: $WAR_PATH${NC}"
    exit 1
fi
echo -e "${GREEN}✓ WAR: $WAR_PATH${NC}"

echo ""
echo -e "${BLUE}Iniciando stack Docker...${NC}"
echo ""

cd "$ROOT_DIR"
docker compose -f docker/docker-compose.yml down 2>/dev/null || true
docker compose -f docker/docker-compose.yml up -d

echo ""
echo -e "${GREEN}Stack iniciada!${NC}"
echo ""

echo -e "${BLUE}Aguardando serviços ficarem prontos...${NC}"
echo ""

wait_for_service "Jaeger" "http://localhost:16686" 15 || true

echo ""
echo "Aguardando WildFly iniciar (pode demorar até 2 minutos)..."
wait_for_service "WildFly" "http://localhost:8080/sample-spring-webmvc/api/products" 60 || true

echo ""
echo "=========================================="
echo -e "${GREEN}  Stack pronta!${NC}"
echo "=========================================="
echo ""
echo -e "${BLUE}URLs de Acesso:${NC}"
echo ""
echo "  Aplicação:"
echo "    http://localhost:8080/sample-spring-webmvc"
echo "    http://localhost:8080/sample-spring-webmvc/api/products"
echo "    http://localhost:8080/sample-spring-webmvc/api/customers"
echo "    http://localhost:8080/sample-spring-webmvc/api/orders"
echo "    http://localhost:8080/sample-spring-webmvc/api/payments/process"
echo ""
echo "  Observabilidade:"
echo "    Jaeger UI:  http://localhost:16686"
echo "    OTLP gRPC:  localhost:4317"
echo "    OTLP HTTP:  localhost:4318"
echo ""
echo "  Management WildFly:"
echo "    http://localhost:9990"
echo ""
echo "=========================================="
echo ""
echo -e "${BLUE}Comandos úteis:${NC}"
echo ""
echo "  Ver logs do WildFly:"
echo "    docker logs -f otel-jboss"
echo ""
echo "  Testar instrumentação:"
echo "    ./scripts/test-instrumentation.sh"
echo ""
echo "  Recarregar configuração (após o MBean registrar, ~30s):"
echo "    docker exec otel-jboss jcmd 1 JMX.invoke com.otel.dynamic:type=ConfigManager reloadConfiguration"
echo ""
echo "  Parar stack:"
echo "    ./scripts/stop-stack.sh"
echo ""
echo "=========================================="
echo ""

echo -e "${BLUE}Status dos containers:${NC}"
echo ""
docker compose -f docker/docker-compose.yml ps
echo ""
