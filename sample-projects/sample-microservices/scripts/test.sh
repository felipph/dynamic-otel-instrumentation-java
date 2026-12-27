#!/bin/bash

# Test script for microservices sample
# Tests HTTP endpoints and messaging flow

set -e

BASE_URL=${1:-http://localhost:8080}
RUN_ID="$(date +%s)-$$-$RANDOM"

echo "==========================================" >&2
echo "Sample Microservices - Integration Test" >&2
echo "==========================================" >&2
echo "Base URL: $BASE_URL" >&2
echo "RUN_ID: $RUN_ID" >&2
echo "" >&2

# Colors for output
GREEN='\033[0;32m'
RED='\033[0;31m'
YELLOW='\033[1;33m'
NC='\033[0m' # No Color

# Test counter
TESTS_PASSED=0
TESTS_FAILED=0

log_info() { echo -e "${GREEN}[INFO]${NC} $1" >&2; }
log_pass() { echo -e "${GREEN}PASSED${NC} $1" >&2; }
log_fail() { echo -e "${RED}FAILED${NC} $1" >&2; }

test_endpoint() {
    local name="$1"
    local url="$2"
    local expected_status="$3"

    echo -n "Testing $name... " >&2

    response=$(curl -s -w "\n%{http_code}" "$url" 2>/dev/null)
    http_code=$(echo "$response" | tail -n1)
    body=$(echo "$response" | sed '$d')

    if [ "$http_code" == "$expected_status" ]; then
        echo -e "${GREEN}PASSED${NC} (HTTP $http_code)" >&2
        TESTS_PASSED=$((TESTS_PASSED + 1))
        if [ -n "$body" ]; then
            echo "   Response: $(echo $body | head -c 100)..." >&2
        fi
    else
        echo -e "${RED}FAILED${NC} (Expected HTTP $expected_status, got HTTP $http_code)" >&2
        TESTS_FAILED=$((TESTS_FAILED + 1))
    fi
}

# Logs go to stderr. On success, prints the created orderId to stdout.
# Returns non-zero when the HTTP status does not match, so callers using
# ORDER_ID=$(test_post ...) still fail the parent script under set -e.
test_post() {
    local name="$1"
    local url="$2"
    local data="$3"
    local expected_status="$4"

    echo -n "Testing $name... " >&2

    response=$(curl -s -w "\n%{http_code}" -X POST -H "Content-Type: application/json" -d "$data" "$url" 2>/dev/null)
    http_code=$(echo "$response" | tail -n1)
    body=$(echo "$response" | sed '$d')

    if [ "$http_code" == "$expected_status" ]; then
        echo -e "${GREEN}PASSED${NC} (HTTP $http_code)" >&2
        if [ -n "$body" ]; then
            echo "   Response: $body" >&2
        fi
        echo "$body" | grep -o '"orderId":"[^"]*"' | cut -d'"' -f4
        return 0
    else
        echo -e "${RED}FAILED${NC} (Expected HTTP $expected_status, got HTTP $http_code)" >&2
        echo "   Response: $body" >&2
        return 1
    fi
}

# Runs in the parent shell so TESTS_PASSED/TESTS_FAILED are preserved.
# Usage: record_post VAR_NAME "label" URL JSON EXPECTED_STATUS
record_post() {
    local varname="$1"
    local name="$2"
    local url="$3"
    local data="$4"
    local expected_status="$5"
    local order_id=""

    if order_id=$(test_post "$name" "$url" "$data" "$expected_status"); then
        TESTS_PASSED=$((TESTS_PASSED + 1))
        eval "$varname=\$order_id"
    else
        TESTS_FAILED=$((TESTS_FAILED + 1))
        eval "$varname="
    fi
}

echo "1. Health Check Tests" >&2
echo "----------------------" >&2
if curl -sf "$BASE_URL/api/health" > /dev/null; then
    log_pass "Health endpoint (curl -sf)"
    TESTS_PASSED=$((TESTS_PASSED + 1))
else
    log_fail "Health endpoint"
    TESTS_FAILED=$((TESTS_FAILED + 1))
fi
test_endpoint "Info endpoint" "$BASE_URL/api/info" "200"

echo "" >&2
echo "2. Order Creation Tests (HTTP -> Messaging Flow)" >&2
echo "-------------------------------------------------" >&2

# Create multiple orders to test messaging (unique customer ids per run)
record_post ORDER_ID_1 "Create order 1" "$BASE_URL/api/orders" \
    '{"customerId":"CUST-'"$RUN_ID"'-001","productId":"PROD-001","quantity":2,"unitPrice":999.99}' "201"

record_post ORDER_ID_2 "Create order 2" "$BASE_URL/api/orders" \
    '{"customerId":"CUST-'"$RUN_ID"'-002","productId":"PROD-002","quantity":5,"unitPrice":29.99}' "201"

record_post ORDER_ID_3 "Create order 3" "$BASE_URL/api/orders" \
    '{"customerId":"CUST-'"$RUN_ID"'-001","productId":"PROD-003","quantity":1,"unitPrice":79.99}' "201"

echo "" >&2
echo "3. Order Retrieval Tests" >&2
echo "------------------------" >&2
test_endpoint "Get all orders" "$BASE_URL/api/orders" "200"
test_endpoint "Get customer orders" "$BASE_URL/api/orders/customer/CUST-${RUN_ID}-001" "200"
test_endpoint "Get processing stats" "$BASE_URL/api/orders/stats" "200"

echo "" >&2
echo "4. Waiting for message processing..." >&2
echo "-------------------------------------" >&2
sleep 3

# Check if orders were processed (HTTP retrieval works even if RabbitMQ is down)
if [ -n "$ORDER_ID_1" ]; then
    test_endpoint "Get processed order 1" "$BASE_URL/api/orders/$ORDER_ID_1" "200"
fi

echo "" >&2
echo "5. Error Handling Tests" >&2
echo "------------------------" >&2
record_post INVALID_ORDER "Invalid product" "$BASE_URL/api/orders" \
    '{"customerId":"CUST-999","productId":"INVALID","quantity":1}' "400"

echo "" >&2
echo "==========================================" >&2
echo "Test Summary" >&2
echo "==========================================" >&2
echo -e "Passed: ${GREEN}$TESTS_PASSED${NC}" >&2
echo -e "Failed: ${RED}$TESTS_FAILED${NC}" >&2

echo "" >&2
echo "Check Jaeger UI at http://localhost:16686 for traces" >&2
echo "Service names to look for: order-service-*" >&2
echo "If RabbitMQ/Docker is unavailable, HTTP endpoints still succeed; orders remain CREATED." >&2

if [ $TESTS_FAILED -gt 0 ]; then
    exit 1
fi
