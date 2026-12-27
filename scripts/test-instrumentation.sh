#!/bin/bash

# =============================================================================
# Test script for Dynamic OTel Instrumentation
# Builds/checks artifacts, exercises sample-spring-webmvc and verifies Jaeger spans
# =============================================================================

set -e
set -u

RED='\033[0;31m'
GREEN='\033[0;32m'
YELLOW='\033[1;33m'
CYAN='\033[0;36m'
NC='\033[0m'

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
ROOT_DIR="$(dirname "$SCRIPT_DIR")"
SAMPLE_DIR="$ROOT_DIR/sample-projects/sample-spring-webmvc"
OTEL_AGENT_DIR="$ROOT_DIR/sample-projects/.otel-agent"
OTEL_AGENT_PATH="$OTEL_AGENT_DIR/opentelemetry-javaagent.jar"
OTEL_AGENT_VERSION="2.25.0"
OTEL_AGENT_URL="https://github.com/open-telemetry/opentelemetry-java-instrumentation/releases/download/v${OTEL_AGENT_VERSION}/opentelemetry-javaagent.jar"

APP_URL="${APP_URL:-http://localhost:8080/sample-spring-webmvc/api}"
JAEGER_URL="${JAEGER_URL:-http://localhost:16686}"
SERVICE_NAME="${SERVICE_NAME:-sample-spring-webmvc}"
RUN_ID="$(date +%s)-$$-$RANDOM"

echo -e "${CYAN}========================================${NC}"
echo -e "${CYAN} Dynamic Instrumentation Test Script${NC}"
echo -e "${CYAN}========================================${NC}"
echo ""

echo -e "${YELLOW}[0/4] Checking build artifacts...${NC}"

AGENT_JAR="$(/bin/ls -t "$ROOT_DIR"/target/dynamic-instrumentation-agent-*.jar 2>/dev/null | grep -v original- | head -1 || true)"
if [ -z "$AGENT_JAR" ] || [ ! -f "$AGENT_JAR" ]; then
    echo "  Building dynamic-instrumentation-agent..."
    (cd "$ROOT_DIR" && mvn -q clean package -DskipTests)
    AGENT_JAR="$(/bin/ls -t "$ROOT_DIR"/target/dynamic-instrumentation-agent-*.jar 2>/dev/null | grep -v original- | head -1 || true)"
fi
if [ -z "$AGENT_JAR" ] || [ ! -f "$AGENT_JAR" ]; then
    echo -e "${RED}  ERROR: target/dynamic-instrumentation-agent-*.jar not found${NC}"
    exit 1
fi
echo -e "${GREEN}  Agent JAR: $AGENT_JAR${NC}"

if [ ! -f "$OTEL_AGENT_PATH" ]; then
    echo "  Downloading OpenTelemetry Java Agent ${OTEL_AGENT_VERSION}..."
    mkdir -p "$OTEL_AGENT_DIR"
    curl -fL -o "$OTEL_AGENT_PATH" "$OTEL_AGENT_URL"
fi
echo -e "${GREEN}  OTel Java Agent: $OTEL_AGENT_PATH${NC}"

WAR_PATH="$SAMPLE_DIR/target/sample-spring-webmvc.war"
if [ ! -f "$WAR_PATH" ]; then
    echo "  Building sample-spring-webmvc.war (-Pjboss)..."
    (cd "$ROOT_DIR" && mvn -q -f sample-projects/sample-spring-webmvc/pom.xml clean package -Pjboss -DskipTests)
fi
if [ ! -f "$WAR_PATH" ]; then
    echo -e "${RED}  ERROR: $WAR_PATH not found${NC}"
    exit 1
fi
echo -e "${GREEN}  WAR: $WAR_PATH${NC}"
echo ""

echo -e "${YELLOW}[1/4] Checking services...${NC}"

if ! curl -sf "$APP_URL/products" > /dev/null 2>&1; then
    echo -e "${RED}  ERROR: Sample app is not reachable at $APP_URL${NC}"
    echo "  Start the stack with ./scripts/start-stack.sh"
    exit 1
fi
echo -e "${GREEN}  Sample app is up${NC}"

if ! curl -sf "$JAEGER_URL/" > /dev/null 2>&1; then
    echo -e "${RED}  ERROR: Jaeger is not reachable at $JAEGER_URL${NC}"
    exit 1
fi
echo -e "${GREEN}  Jaeger is up${NC}"
echo ""

echo -e "${YELLOW}[2/4] Sending test requests...${NC}"

CUSTOMER_JSON=$(curl -sf -X POST "$APP_URL/customers" \
    -H "Content-Type: application/json" \
    -d '{
        "firstName": "Ada",
        "lastName": "Lovelace",
        "email": "ada.'"$RUN_ID"'@example.com",
        "phone": "+55-11-90000",
        "address": {"street":"Rua 1","city":"Sao Paulo","state":"SP","zipCode":"01000","country":"BR"}
    }')
CUSTOMER_ID=$(echo "$CUSTOMER_JSON" | grep -o '"id":[0-9]*' | head -1 | cut -d: -f2)
echo -e "  POST /customers ... ${GREEN}OK${NC} id=${CUSTOMER_ID}"

PRODUCT_JSON=$(curl -sf -X POST "$APP_URL/products" \
    -H "Content-Type: application/json" \
    -d '{
        "sku": "SKU-'"$RUN_ID"'",
        "name": "Trace Product",
        "description": "instrumentation",
        "price": 19.90,
        "stockQuantity": 10
    }')
PRODUCT_ID=$(echo "$PRODUCT_JSON" | grep -o '"id":[0-9]*' | head -1 | cut -d: -f2)
echo -e "  POST /products ... ${GREEN}OK${NC} id=${PRODUCT_ID}"

ORDER_JSON=$(curl -sf -X POST "$APP_URL/orders" \
    -H "Content-Type: application/json" \
    -d '{
        "customerId": '"$CUSTOMER_ID"',
        "items": [{"productName":"Trace Product","sku":"SKU-'"$RUN_ID"'","quantity":2,"unitPrice":19.90}]
    }')
ORDER_ID=$(echo "$ORDER_JSON" | grep -o '"id":[0-9]*' | head -1 | cut -d: -f2)
echo -e "  POST /orders ... ${GREEN}OK${NC} id=${ORDER_ID}"

curl -sf "$APP_URL/orders/$ORDER_ID" > /dev/null
echo -e "  GET /orders/${ORDER_ID} ... ${GREEN}OK${NC}"

HTTP_STATUS=$(curl -s -o /dev/null -w "%{http_code}" -X POST \
    "$APP_URL/payments/process?orderId=$ORDER_ID&amount=39.80&paymentMethod=PIX")
if [ "$HTTP_STATUS" != "202" ]; then
    echo -e "${RED}  POST /payments/process returned HTTP $HTTP_STATUS${NC}"
    exit 1
fi
echo -e "  POST /payments/process ... ${GREEN}OK${NC}"
echo ""

echo -e "${YELLOW}[3/4] Waiting 5s for trace export...${NC}"
sleep 5
echo ""

echo -e "${YELLOW}[4/4] Verifying traces in Jaeger...${NC}"
echo ""

PASS=0
FAIL=0

check_trace() {
    local operation="$1"
    local expected_attr="$2"
    local description="$3"

    local result
    result=$(curl -s "${JAEGER_URL}/api/traces?service=${SERVICE_NAME}&limit=20&lookback=1h" 2>&1)

    local found
    found=$(echo "$result" | python3 -c "
import sys, json
op = '''${operation}'''
attr = '''${expected_attr}'''
d = json.load(sys.stdin)
for t in d.get('data', []):
    for span in t.get('spans', []):
        name = span.get('operationName', '')
        if op not in name:
            continue
        if not attr:
            print('yes')
            sys.exit(0)
        for tag in span.get('tags', []):
            if tag.get('key') == attr:
                print(tag.get('value', 'yes'))
                sys.exit(0)
print('')
" 2>/dev/null || true)

    if [ -n "$found" ]; then
        echo -e "  ${GREEN}PASS${NC} $description"
        if [ -n "$expected_attr" ]; then
            echo -e "       ${expected_attr} = ${found}"
        fi
        PASS=$((PASS + 1))
    else
        echo -e "  ${RED}FAIL${NC} $description"
        echo -e "       span '${operation}' / attr '${expected_attr}' not found"
        FAIL=$((FAIL + 1))
    fi
}

check_trace "CustomerController.createCustomer" "" \
    "CustomerController.createCustomer span exists"
check_trace "OrderController.createOrder" "" \
    "OrderController.createOrder span exists"
check_trace "CustomerServiceImpl.createCustomer" "app.customer.created_id" \
    "CustomerServiceImpl.createCustomer has app.customer.created_id"
check_trace "OrderServiceImpl.createOrder" "app.order.item_count" \
    "OrderServiceImpl.createOrder has app.order.item_count"
check_trace "OrderServiceImpl.createOrder" "code.instrumented.interface" \
    "OrderServiceImpl.createOrder has code.instrumented.interface"
check_trace "PaymentServiceImpl.processPaymentAsync" "app.payment.method" \
    "PaymentServiceImpl.processPaymentAsync (@Async) has app.payment.method"

echo ""
echo -e "${CYAN}========================================${NC}"
TOTAL=$((PASS + FAIL))
if [ "$FAIL" -eq 0 ]; then
    echo -e "${GREEN}  ALL $TOTAL CHECKS PASSED${NC}"
else
    echo -e "${RED}  $FAIL/$TOTAL CHECKS FAILED${NC}"
fi
echo -e "${CYAN}========================================${NC}"

exit "$FAIL"
