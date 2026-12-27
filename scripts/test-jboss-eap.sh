#!/bin/bash
# ============================================================================
# E2E automatizado em WildFly / JBoss EAP local (sem Docker)
# ============================================================================
#
# Requisitos: JDK 21, Maven, curl, python3, jcmd.
# Variáveis:
#   WILDFLY_HOME   default /tmp/wildfly-env/wildfly
#                  (baixa WildFly 35.0.1.Final se o diretório não existir)
#   STANDALONE_CONF  cópia de standalone.conf (default: work dir)
#                    No Unix o WildFly lê RUN_CONF, não STANDALONE_CONF.
#   PORT_OFFSET    default 0 (HTTP 8080). Use 20000 para HTTP 28080.
#   JAVA_HOME      preferencialmente JDK 21
#
# Uso:
#   ./scripts/test-jboss-eap.sh
#
# ============================================================================

set -euo pipefail

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
ROOT_DIR="$(dirname "$SCRIPT_DIR")"
SAMPLE_DIR="$ROOT_DIR/sample-projects/sample-spring-webmvc"
OTEL_AGENT_DIR="$ROOT_DIR/sample-projects/.otel-agent"
OTEL_AGENT_PATH="$OTEL_AGENT_DIR/opentelemetry-javaagent.jar"
OTEL_AGENT_VERSION="2.25.0"
OTEL_AGENT_URL="https://github.com/open-telemetry/opentelemetry-java-instrumentation/releases/download/v${OTEL_AGENT_VERSION}/opentelemetry-javaagent.jar"

WILDFLY_VERSION="35.0.1.Final"
WILDFLY_HOME="${WILDFLY_HOME:-/tmp/wildfly-env/wildfly}"
WILDFLY_ZIP_URL="https://github.com/wildfly/wildfly/releases/download/${WILDFLY_VERSION}/wildfly-${WILDFLY_VERSION}.zip"
PORT_OFFSET="${PORT_OFFSET:-0}"
HTTP_PORT=$((8080 + PORT_OFFSET))
MGMT_PORT=$((9990 + PORT_OFFSET))
JMX_PORT="${JMX_PORT:-29999}"
BASE_URL="http://127.0.0.1:${HTTP_PORT}/sample-spring-webmvc"

WORK_DIR="${WORK_DIR:-$(mktemp -d /tmp/otel-jboss-e2e.XXXXXX)}"
LOG_FILE="$WORK_DIR/wildfly-stdout.log"
CONFIG_PATH="$WORK_DIR/instrumentation.json"
CONF_COPY="${STANDALONE_CONF:-$WORK_DIR/standalone.conf}"
JMX_CLIENT_DIR="$WORK_DIR/jmx-client"
WILDFLY_PID=""
STARTED_BY_US=0

RED='\033[0;31m'
GREEN='\033[0;32m'
YELLOW='\033[1;33m'
NC='\033[0m'

log() { echo -e "${GREEN}[e2e]${NC} $*"; }
warn() { echo -e "${YELLOW}[e2e]${NC} $*"; }
fail() { echo -e "${RED}[e2e]${NC} $*" >&2; exit 1; }

cleanup() {
    local exit_code=$?
    if [ "$STARTED_BY_US" -eq 1 ]; then
        log "Encerrando WildFly..."
        if [ -x "$WILDFLY_HOME/bin/jboss-cli.sh" ]; then
            "$WILDFLY_HOME/bin/jboss-cli.sh" --connect --controller="127.0.0.1:${MGMT_PORT}" :shutdown >/dev/null 2>&1 || true
        fi
        if [ -n "${WILDFLY_PID}" ] && kill -0 "$WILDFLY_PID" 2>/dev/null; then
            kill "$WILDFLY_PID" 2>/dev/null || true
            sleep 2
            kill -9 "$WILDFLY_PID" 2>/dev/null || true
        fi
        pkill -f "$WILDFLY_HOME/jboss-modules.jar" >/dev/null 2>&1 || true
    fi
    if [ "$exit_code" -ne 0 ]; then
        warn "E2E falhou (exit $exit_code). Logs em $WORK_DIR"
        if [ -f "$LOG_FILE" ]; then
            tail -n 80 "$LOG_FILE" >&2 || true
        fi
    fi
    exit "$exit_code"
}
trap cleanup EXIT INT TERM

need_cmd() {
    command -v "$1" >/dev/null 2>&1 || fail "Comando obrigatório ausente: $1"
}

resolve_java() {
    if [ -n "${JAVA_HOME:-}" ] && [ -x "$JAVA_HOME/bin/java" ]; then
        JAVA_BIN="$JAVA_HOME/bin/java"
        JCMD_BIN="$JAVA_HOME/bin/jcmd"
        JAVAC_BIN="$JAVA_HOME/bin/javac"
    else
        JAVA_BIN="$(command -v java)"
        JCMD_BIN="$(command -v jcmd || true)"
        JAVAC_BIN="$(command -v javac || true)"
    fi
    [ -n "$JAVA_BIN" ] || fail "java não encontrado"
    [ -n "$JCMD_BIN" ] && [ -x "$JCMD_BIN" ] || fail "jcmd não encontrado (use um JDK, não só o JRE)"
    [ -n "$JAVAC_BIN" ] && [ -x "$JAVAC_BIN" ] || fail "javac não encontrado"
}

download_wildfly() {
    if [ -x "$WILDFLY_HOME/bin/standalone.sh" ]; then
        log "WildFly encontrado em $WILDFLY_HOME"
        return 0
    fi
    log "Baixando WildFly ${WILDFLY_VERSION}..."
    local parent
    parent="$(dirname "$WILDFLY_HOME")"
    mkdir -p "$parent"
    local zip="$parent/wildfly-${WILDFLY_VERSION}.zip"
    curl -fL -o "$zip" "$WILDFLY_ZIP_URL"
    unzip -q -o "$zip" -d "$parent"
    if [ -d "$parent/wildfly-${WILDFLY_VERSION}" ] && [ "$WILDFLY_HOME" != "$parent/wildfly-${WILDFLY_VERSION}" ]; then
        rm -rf "$WILDFLY_HOME"
        mv "$parent/wildfly-${WILDFLY_VERSION}" "$WILDFLY_HOME"
    fi
    [ -x "$WILDFLY_HOME/bin/standalone.sh" ] || fail "Falha ao instalar WildFly em $WILDFLY_HOME"
}

prepare_artifacts() {
    need_cmd mvn
    need_cmd curl
    need_cmd python3
    need_cmd unzip

    AGENT_JAR="$(/bin/ls -t "$ROOT_DIR"/target/dynamic-instrumentation-agent-*.jar 2>/dev/null | grep -v original- | head -1 || true)"
    if [ -z "$AGENT_JAR" ] || [ ! -f "$AGENT_JAR" ]; then
        log "Compilando o agente..."
        (cd "$ROOT_DIR" && mvn -q clean package -DskipTests)
        AGENT_JAR="$(/bin/ls -t "$ROOT_DIR"/target/dynamic-instrumentation-agent-*.jar 2>/dev/null | grep -v original- | head -1 || true)"
    fi
    [ -n "$AGENT_JAR" ] && [ -f "$AGENT_JAR" ] || fail "JAR do agente ausente"
    log "Agente: $AGENT_JAR"

    if [ ! -f "$OTEL_AGENT_PATH" ]; then
        log "Baixando OTel Java Agent ${OTEL_AGENT_VERSION}..."
        mkdir -p "$OTEL_AGENT_DIR"
        curl -fL -o "$OTEL_AGENT_PATH" "$OTEL_AGENT_URL"
    fi

    log "Compilando sample-spring-webmvc.war (-Pjboss)..."
    (cd "$ROOT_DIR" && mvn -q -f sample-projects/sample-spring-webmvc/pom.xml clean package -Pjboss -DskipTests)
    WAR_PATH="$SAMPLE_DIR/target/sample-spring-webmvc.war"
    [ -f "$WAR_PATH" ] || fail "WAR não gerado: $WAR_PATH"

    cp "$SAMPLE_DIR/src/main/resources/instrumentation.json" "$CONFIG_PATH"
}

prepare_standalone_conf() {
    local original="$WILDFLY_HOME/bin/standalone.conf"
    [ -f "$original" ] || fail "standalone.conf original não encontrado: $original"
    cp "$original" "$CONF_COPY"

    append_once() {
        local line="$1"
        if ! grep -Fqx "$line" "$CONF_COPY"; then
            printf '%s\n' "$line" >> "$CONF_COPY"
        fi
    }

    {
        echo ""
        echo "# --- dynamic OTel instrumentation (appended, original defaults preserved) ---"
    } >> "$CONF_COPY"

    append_once 'JAVA_OPTS="$JAVA_OPTS -Djava.util.logging.manager=org.jboss.logmanager.LogManager"'
    append_once "JAVA_OPTS=\"\$JAVA_OPTS -javaagent:${OTEL_AGENT_PATH}\""
    append_once "JAVA_OPTS=\"\$JAVA_OPTS -javaagent:${AGENT_JAR}\""
    append_once "JAVA_OPTS=\"\$JAVA_OPTS -Dotel.javaagent.extensions=${AGENT_JAR}\""
    append_once "JAVA_OPTS=\"\$JAVA_OPTS -Dinstrumentation.config.path=${CONFIG_PATH}\""

    if grep -q 'com.sun.management.jmxremote' "$CONF_COPY"; then
        fail "standalone.conf contém com.sun.management.jmxremote — isso quebra o LogManager no boot"
    fi
}

wait_http() {
    local url="$1"
    local attempts="${2:-90}"
    local i
    for i in $(seq 1 "$attempts"); do
        if curl -sf "$url" >/dev/null 2>&1; then
            return 0
        fi
        sleep 2
    done
    return 1
}

start_wildfly() {
    if curl -sf "$BASE_URL/api/products" >/dev/null 2>&1; then
        fail "Já existe aplicação em $BASE_URL — pare o servidor antes de rodar o E2E"
    fi

    rm -rf "$WILDFLY_HOME/standalone/deployments/sample-spring-webmvc.war"*
    mkdir -p "$WILDFLY_HOME/standalone/deployments"
    cp "$WAR_PATH" "$WILDFLY_HOME/standalone/deployments/sample-spring-webmvc.war"

    export JAVA_HOME="${JAVA_HOME:-}"
    # logging-otlp imprime scope.version e parentSpanId no stdout do servidor.
    export OTEL_TRACES_EXPORTER="${OTEL_TRACES_EXPORTER:-logging-otlp}"
    export OTEL_METRICS_EXPORTER=none
    export OTEL_LOGS_EXPORTER=none
    export OTEL_SERVICE_NAME=sample-spring-webmvc
    # standalone.sh no Unix sourceia RUN_CONF; STANDALONE_CONF é só o .bat.
    export RUN_CONF="$CONF_COPY"
    export STANDALONE_CONF="$CONF_COPY"

    log "Iniciando WildFly (HTTP ${HTTP_PORT}, management ${MGMT_PORT})..."
    "$WILDFLY_HOME/bin/standalone.sh" \
        -Djboss.socket.binding.port-offset="${PORT_OFFSET}" \
        >"$LOG_FILE" 2>&1 &
    WILDFLY_PID=$!
    STARTED_BY_US=1

    wait_http "$BASE_URL/api/products" 90 || fail "WildFly não respondeu em $BASE_URL"
    log "Aplicação no ar: $BASE_URL"

    assert_agents_loaded

    log "Aguardando catch-up retransform (~35s)..."
    sleep 36
}

assert_agents_loaded() {
    local pid cmdline
    pid="$(find_wildfly_java_pid)"
    cmdline="$(ps -p "$pid" -o args= 2>/dev/null || true)"
    echo "$cmdline" | grep -F -q -- "-javaagent:${OTEL_AGENT_PATH}" \
        || fail "OTel Java Agent ausente na JVM — RUN_CONF/standalone.conf não foi aplicado"
    echo "$cmdline" | grep -F -q -- "-javaagent:${AGENT_JAR}" \
        || fail "Dynamic agent ausente na JVM — RUN_CONF/standalone.conf não foi aplicado"
    grep -F -q "org.jboss.logmanager.LogManager" "$WILDFLY_HOME/standalone/log/server.log" \
        || fail "LogManager não aparece no server.log"
    if grep -E -q "Failed to deploy|SLF4J: Failed to load class|LoggerFactory is not a Logback" \
        "$WILDFLY_HOME/standalone/log/server.log" "$LOG_FILE"; then
        fail "Deploy falhou ou houve erro de SLF4J/Logback"
    fi
    log "OK  agents na JVM, LogManager ativo, deploy sem erro SLF4J/Logback"
}

run_sample_tests() {
    local n
    for n in 1 2; do
        log "Executando sample-spring-webmvc/scripts/test.sh (${n}/2)..."
        "$SAMPLE_DIR/scripts/test.sh" "$BASE_URL"
    done
}

assert_log_contains() {
    local needle="$1"
    local label="$2"
    if grep -F -q "$needle" "$LOG_FILE"; then
        log "OK  $label"
    else
        fail "Não encontrado nos logs OTLP: $label ($needle)"
    fi
}

verify_spans() {
    log "Verificando spans nos logs OTLP..."
    # Give the batch exporter a moment after the second test run.
    sleep 5
    assert_log_contains "CustomerController.createCustomer" "span de Controller"
    assert_log_contains "OrderController.createOrder" "span de OrderController"
    assert_log_contains "CustomerServiceImpl.createCustomer" "span *ServiceImpl (Customer)"
    assert_log_contains "OrderServiceImpl.createOrder" "span *ServiceImpl (Order)"
    assert_log_contains "code.instrumented.interface" "atributo code.instrumented.interface"
    assert_log_contains "app.order.item_count" "atributo app.order.item_count"
    assert_log_contains "app.customer.created_id" "atributo app.customer.created_id"
    assert_log_contains "PaymentServiceImpl.processPaymentAsync" "span @Async"
    assert_log_contains '"version":"1.2.0"' "scope.version 1.2.0"
    if grep -F -q "<clinit>" "$LOG_FILE"; then
        fail "Encontrado span <clinit> nos logs — o filtro de static initializer falhou"
    fi
    log "OK  nenhum span <clinit>"
}

find_wildfly_java_pid() {
    local pid
    pid="$(pgrep -f "$WILDFLY_HOME/jboss-modules.jar" | head -1 || true)"
    if [ -z "$pid" ]; then
        pid="$(pgrep -f "org.jboss.as.standalone" | head -1 || true)"
    fi
    [ -n "$pid" ] || fail "PID Java do WildFly não encontrado"
    echo "$pid"
}

write_jmx_client() {
    mkdir -p "$JMX_CLIENT_DIR"
    cat > "$JMX_CLIENT_DIR/JmxReloadClient.java" << 'EOF'
import javax.management.MBeanServerConnection;
import javax.management.ObjectName;
import javax.management.remote.JMXConnector;
import javax.management.remote.JMXConnectorFactory;
import javax.management.remote.JMXServiceURL;

public class JmxReloadClient {
    public static void main(String[] args) throws Exception {
        String url = args.length > 0 ? args[0]
                : "service:jmx:rmi:///jndi/rmi://127.0.0.1:29999/jmxrmi";
        try (JMXConnector c = JMXConnectorFactory.connect(new JMXServiceURL(url))) {
            MBeanServerConnection mbsc = c.getMBeanServerConnection();
            ObjectName name = new ObjectName("com.otel.dynamic:type=ConfigManager");
            if (!mbsc.isRegistered(name)) {
                System.err.println("MBean not registered: " + name);
                System.exit(2);
            }
            Object result = mbsc.invoke(name, "reloadConfiguration", new Object[0], new String[0]);
            System.out.println("reloadConfiguration=" + result);
        }
    }
}
EOF
    "$JAVAC_BIN" -d "$JMX_CLIENT_DIR" "$JMX_CLIENT_DIR/JmxReloadClient.java"
}

wait_for_mbean() {
    local pid="$1"
    local i
    log "Aguardando registro do MBean ConfigManager (~30s)..."
    for i in $(seq 1 40); do
        if grep -q "ConfigManager MBean registered" "$LOG_FILE" 2>/dev/null \
            || grep -q "ConfigManager MBean registered" "$WILDFLY_HOME/standalone/log/server.log" 2>/dev/null; then
            log "MBean registrado"
            return 0
        fi
        if "$JCMD_BIN" "$pid" JMX.invoke com.otel.dynamic:type=ConfigManager getInstrumentationCount >/dev/null 2>&1; then
            log "MBean acessível via jcmd"
            return 0
        fi
        sleep 3
    done
    fail "MBean com.otel.dynamic:type=ConfigManager não registrou a tempo"
}

reload_configuration() {
    local pid="$1"
    if "$JCMD_BIN" "$pid" JMX.invoke com.otel.dynamic:type=ConfigManager reloadConfiguration; then
        return 0
    fi
    warn "jcmd JMX.invoke indisponível; abrindo ManagementAgent após o boot"
    "$JCMD_BIN" "$pid" ManagementAgent.start \
        "jmxremote.port=${JMX_PORT}" \
        "jmxremote.rmi.port=${JMX_PORT}" \
        jmxremote.authenticate=false \
        jmxremote.ssl=false
    write_jmx_client
    "$JAVA_BIN" -cp "$JMX_CLIENT_DIR" JmxReloadClient \
        "service:jmx:rmi:///jndi/rmi://127.0.0.1:${JMX_PORT}/jmxrmi"
}

test_hot_reload() {
    local pid
    pid="$(find_wildfly_java_pid)"
    wait_for_mbean "$pid"

    log "Incluindo atributo app.customer.reload_phone na config de runtime..."
    python3 - "$CONFIG_PATH" << 'PY'
import json, sys
path = sys.argv[1]
with open(path) as f:
    cfg = json.load(f)
for rule in cfg.get("instrumentations", []):
    if rule.get("className", "").endswith("CustomerService") and rule.get("methodName") == "createCustomer":
        attrs = rule.setdefault("attributes", [])
        if not any(a.get("attributeName") == "app.customer.reload_phone" for a in attrs):
            attrs.append({"argIndex": 0, "methodCall": "getPhone", "attributeName": "app.customer.reload_phone"})
        break
else:
    raise SystemExit("CustomerService.createCustomer rule not found")
with open(path, "w") as f:
    json.dump(cfg, f, indent=2)
    f.write("\n")
PY

    log "Disparando reload JMX pós-boot..."
    reload_configuration "$pid"
    sleep 3

    local marker="reload.$(date +%s)@example.com"
    curl -sf -X POST "$BASE_URL/api/customers" \
        -H "Content-Type: application/json" \
        -d '{
            "firstName": "Reload",
            "lastName": "Check",
            "email": "'"$marker"'",
            "phone": "+55-11-97777",
            "address": {"street":"Rua 2","city":"Belem","state":"PA","zipCode":"66000","country":"BR"}
        }' >/dev/null

    sleep 5
    if grep -F -q "app.customer.reload_phone" "$LOG_FILE"; then
        log "OK  hot reload: app.customer.reload_phone apareceu em runtime"
    else
        fail "Hot reload não produziu o atributo app.customer.reload_phone"
    fi
}

main() {
    resolve_java
    mkdir -p "$WORK_DIR"
    download_wildfly
    prepare_artifacts
    prepare_standalone_conf
    start_wildfly
    run_sample_tests
    verify_spans
    test_hot_reload
    log "E2E WildFly/JBoss EAP concluído com sucesso"
}

main "$@"
