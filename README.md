# Dynamic OpenTelemetry Instrumentation Extension

A **configuration-driven** extension for the [OpenTelemetry Java Agent](https://github.com/open-telemetry/opentelemetry-java-instrumentation) that lets you instrument any Java application — without modifying source code — by editing a single JSON file.

---

## Table of Contents

1. [Overview](#overview)
2. [Quick Start](#quick-start)
3. [Configuration Reference](#configuration-reference)
   - [packages](#packages--package-level-instrumentation)
   - [instrumentations](#instrumentations--method-level-instrumentation)
   - [concreteOnly](#concreteonly--skip-abstract-classes)
4. [Instrumentation Modes](#instrumentation-modes)
5. [Advanced Attribute Extraction](#advanced-attribute-extraction)
6. [Span Attributes](#span-attributes)
7. [Deployment with Docker](#deployment-with-docker)
8. [JMX Management](#jmx-management)
9. [Troubleshooting](#troubleshooting)
10. [Full Examples](#full-examples)
11. [Sample Projects](#sample-projects)
12. [Further Reading](#further-reading)

---

## Overview

### What It Does

This project builds a JAR that plugs into the official **OpenTelemetry Java Agent** as an extension. At startup it reads `instrumentation.json` and dynamically instruments your application classes using ByteBuddy, creating OpenTelemetry spans for every matched method.

| Feature | Description |
|---------|-------------|
| **100% Config-Driven** | All instrumentation defined in `instrumentation.json` |
| **Zero Code Changes** | No modifications to the target application |
| **Method-Level Instrumentation** | Target specific classes and methods with custom attribute extraction |
| **Package-Level Instrumentation** | Instrument classes in a package, optionally filtered by annotations; `publicOnly` defaults to `true` |
| **No `<clinit>` spans** | Static initializers are skipped in package mode |
| **Interface-Aware** | Configure an interface — all implementations are instrumented automatically |
| **Concrete-Only Mode** | Skip abstract classes when instrumenting interfaces — only instrument leaf implementations |
| **Interface Detection** | Spans carry a `code.instrumented.interface` attribute when the match came from an interface |
| **Custom Attribute Extraction** | Extract method arguments into span attributes via reflection |
| **Chained Method Calls** | Navigate object graphs with `getCustomer.getAddress.getCity` syntax |
| **Return Value Capture** | Extract attributes from method return values |
| **ClassLoader Safe** | Runs as an OTel Agent extension — classloader isolation handled automatically |
| **JMX Management** | Runtime control via JMX MBeans |
| **Incremental Hot Reload** | Retransforms classes affected by method, package, and `concreteOnly` changes |
| **Keep-last-good config** | Invalid JSON on reload keeps the last good snapshot |
| **Optional file watcher** | Off by default; enable with `-Dotel.dynamic.watch.enabled=true` |

### How It Works (High Level)

```
┌─────────────────────────────────────────────────────────────┐
│  JVM Startup                                                │
│                                                             │
│  1. OTel Java Agent loads (-javaagent)                      │
│  2. Agent discovers this extension via SPI                  │
│  3. Extension reads instrumentation.json                    │
│  4. Registers a single GlobalTypeInstrumentation            │
│  5. ByteBuddy injects advice into matched methods           │
│  6. Every call to an instrumented method creates a Span     │
│  7. Spans are exported via OTLP to your collector           │
└─────────────────────────────────────────────────────────────┘
```

### Prerequisites

| Requirement | Version |
|-------------|---------|
| Java JDK | 8+ |
| Maven | 3.6+ |
| OpenTelemetry Java Agent | 2.25.0+ |
| An OTLP-compatible backend | Jaeger, SigNoz, Grafana Tempo, etc. |

---

## Quick Start

### 1. Build the Extension

```bash
# Using the build script
bash scripts/build.sh

# Or directly with Maven
mvn clean package -DskipTests
```

This produces `target/dynamic-instrumentation-agent-1.2.0.jar`.

### 2. Create Your Configuration

Create an `instrumentation.json` file:

```json
{
  "packages": [
    {
      "packageName": "com.myapp.service",
      "recursive": true,
      "annotations": [
        "org.springframework.stereotype.Service"
      ]
    }
  ],
  "instrumentations": [
    {
      "className": "com.myapp.controller.OrderController",
      "methodName": "createOrder",
      "attributes": [
        {
          "argIndex": 0,
          "methodCall": "getCustomerId",
          "attributeName": "app.customer_id"
        }
      ]
    }
  ]
}
```

### 3. Run Your Application

To enable **hot reload** (runtime configuration updates without restart), the extension JAR must be added as a `-javaagent` (so it can capture the JVM `Instrumentation` instance) AND as an OTel extension.

```bash
java \
  -javaagent:/path/to/opentelemetry-javaagent.jar \
  -javaagent:/path/to/dynamic-instrumentation-agent-1.2.0.jar \
  -Dotel.javaagent.extensions=/path/to/dynamic-instrumentation-agent-1.2.0.jar \
  -Dinstrumentation.config.path=/path/to/instrumentation.json \
  -Dotel.service.name=my-application \
  -Dotel.exporter.otlp.endpoint=http://localhost:4317 \
  -Dotel.exporter.otlp.protocol=grpc \
  -jar my-application.jar
```

> **Note:** The second `-javaagent` flag is required for hot reload functionality. Without it, the extension will still work for static instrumentation but `reloadConfiguration()` via JMX will not be able to retransform already-loaded classes.

To reload automatically when the JSON file changes, opt in to the file watcher:

```bash
-Dotel.dynamic.watch.enabled=true
# or
export OTEL_DYNAMIC_WATCH_ENABLED=true
```

Without that flag, reload stays on the JMX MBean. Open the management agent after boot and call `JmxReloadCli` (see [JMX Management](#jmx-management)).

### 4. View Traces

Open your tracing backend (e.g., Jaeger at `http://localhost:16686`) and search for your service name.

---

## Configuration Reference

The configuration file (`instrumentation.json`) has two top-level sections:

```json
{
  "packages": [ ... ],
  "instrumentations": [ ... ]
}
```

### `packages` — Package-Level Instrumentation

Each entry instruments **all public methods** of all classes in a package.

| Field | Type | Required | Default | Description |
|-------|------|----------|---------|-------------|
| `packageName` | String | **Yes** | — | Fully qualified package name (e.g., `com.myapp.service`) |
| `recursive` | boolean | No | `false` | If `true`, includes all sub-packages |
| `annotations` | String[] | No | `[]` | If non-empty, only classes annotated with at least one of these are instrumented |
| `publicOnly` | boolean | No | `true` | If `true`, package mode instruments only public methods. `<clinit>` is never instrumented |

**Example — Instrument all Spring services recursively:**

```json
{
  "packages": [
    {
      "packageName": "com.myapp",
      "recursive": true,
      "publicOnly": true,
      "annotations": [
        "org.springframework.stereotype.Service",
        "org.springframework.stereotype.Repository",
        "org.springframework.web.bind.annotation.RestController"
      ]
    }
  ]
}
```

**Example — Instrument everything in a single package (no filtering):**

```json
{
  "packages": [
    {
      "packageName": "com.myapp.service",
      "recursive": false
    }
  ]
}
```

### `instrumentations` — Method-Level Instrumentation

Each entry targets a **specific class and method** with optional custom attribute extraction.

| Field | Type | Required | Description |
|-------|------|----------|-------------|
| `className` | String | **Yes** | Fully qualified class or interface name |
| `methodName` | String | **Yes** | Method name to instrument |
| `attributes` | AttributeDefinition[] | No | Custom attributes to extract from method arguments |
| `returnValueAttributes` | ReturnValueAttribute[] | No | Attributes to extract from the method's return value |

#### `AttributeDefinition`

| Field | Type | Required | Description |
|-------|------|----------|-------------|
| `argIndex` | int | **Yes** | 0-based index of the method argument |
| `methodCall` | String | No | Method to invoke on the argument. Supports **chained calls** with dot notation (e.g., `getCustomer.getAddress.getCity`). If omitted or `"toString"`, uses `arg.toString()` |
| `attributeName` | String | **Yes** | Name of the span attribute to set |

#### `ReturnValueAttribute`

| Field | Type | Required | Description |
|-------|------|----------|-------------|
| `methodCall` | String | No | Method to invoke on the return value. Supports **chained calls** with dot notation (e.g., `getId`). If omitted or `"toString"`, uses `returnValue.toString()` |
| `attributeName` | String | **Yes** | Name of the span attribute to set |

**Example — Extract customer ID from first argument:**

```json
{
  "instrumentations": [
    {
      "className": "com.myapp.service.OrderService",
      "methodName": "createOrder",
      "attributes": [
        {
          "argIndex": 0,
          "methodCall": "getCustomerId",
          "attributeName": "app.customer_id"
        },
        {
          "argIndex": 0,
          "methodCall": "getPaymentMethod",
          "attributeName": "app.payment_method"
        }
      ]
    }
  ]
}
```

**Example — Use a primitive/String argument directly (no methodCall):**

```json
{
  "attributes": [
    { "argIndex": 0, "attributeName": "app.product_id" }
  ]
}
```

**Example — Chained method calls on argument:**

```json
{
  "instrumentations": [
    {
      "className": "com.myapp.service.OrderService",
      "methodName": "createOrder",
      "attributes": [
        { "argIndex": 0, "methodCall": "getCustomer.getAddress.getCity", "attributeName": "app.customer_city" },
        { "argIndex": 0, "methodCall": "getCustomer.getAddress.getState", "attributeName": "app.customer_state" }
      ]
    }
  ]
}
```

**Example — Extract attributes from return value:**

```json
{
  "instrumentations": [
    {
      "className": "com.myapp.service.OrderService",
      "methodName": "createOrder",
      "returnValueAttributes": [
        { "methodCall": "getId", "attributeName": "app.order_id" },
        { "methodCall": "getOrderNumber", "attributeName": "app.order_number" },
        { "methodCall": "getStatus.name", "attributeName": "app.order_status" }
      ]
    }
  ]
}
```

**Example — Combined: argument attributes + return value attributes:**

```json
{
  "instrumentations": [
    {
      "className": "com.myapp.service.OrderService",
      "methodName": "createOrder",
      "attributes": [
        { "argIndex": 0, "methodCall": "getCustomerId", "attributeName": "app.customer_id" },
        { "argIndex": 0, "methodCall": "getCustomer.getAddress.getCity", "attributeName": "app.customer_city" }
      ],
      "returnValueAttributes": [
        { "methodCall": "getId", "attributeName": "app.order_id" },
        { "methodCall": "getTotalAmount", "attributeName": "app.order_total" }
      ]
    }
  ]
}
```

### `concreteOnly` — Skip Abstract Classes

When instrumenting via interfaces, you may have intermediate abstract classes that shouldn't be instrumented. The `concreteOnly` option lets you skip abstract classes and only instrument concrete (non-abstract) implementations.

**Hierarchy Example:**
```
IOrderService (interface)
    ↑
AbstractOrderService (abstract class) ← skipped with concreteOnly=true
    ↑
OrderServiceImpl (concrete class) ← instrumented
```

| Level | Field | Type | Default | Description |
|-------|-------|------|---------|-------------|
| **Global** | `concreteOnly` | Boolean | `false` | Apply to all instrumentations |
| **Method-level** | `concreteOnly` | Boolean | (uses global) | Override global setting for specific method |

**Precedence:** Method-level > Global > `false` (default)

#### Global Configuration

Apply `concreteOnly` to all interface-based instrumentations:

```json
{
  "concreteOnly": true,
  "instrumentations": [
    {
      "className": "com.myapp.service.IOrderService",
      "methodName": "createOrder",
      "attributes": [
        { "argIndex": 0, "methodCall": "getCustomerId", "attributeName": "app.customer_id" }
      ]
    }
  ]
}
```

#### Method-Level Override

Override the global setting for specific methods:

```json
{
  "concreteOnly": true,
  "instrumentations": [
    {
      "className": "com.myapp.service.IOrderService",
      "methodName": "createOrder",
      "concreteOnly": false,
      "attributes": [
        { "argIndex": 0, "attributeName": "app.customer_id" }
      ]
    },
    {
      "className": "com.myapp.service.ICustomerService",
      "methodName": "getCustomer"
    }
  ]
}
```

In this example:
- `IOrderService.createOrder` → `concreteOnly: false` (overrides global) → instruments abstract classes too
- `ICustomerService.getCustomer` → uses global `concreteOnly: true` → skips abstract classes

#### When to Use

| Scenario | Recommendation |
|----------|----------------|
| Interface → Abstract → Concrete | Use `concreteOnly: true` to skip the abstract layer |
| Interface → Multiple Concrete | `concreteOnly: false` (default) works fine |
| Mix of both | Set global + override per method as needed |

---

## Instrumentation Modes

### Mode 1: Method-Level (Precise)

Target specific methods on specific classes. Supports custom attribute extraction.

```json
{
  "instrumentations": [
    {
      "className": "com.myapp.service.OrderService",
      "methodName": "processOrder",
      "attributes": [
        { "argIndex": 0, "attributeName": "app.order_id" }
      ]
    }
  ]
}
```

**When to use:** You need fine-grained control over which methods are traced and want to extract business-relevant attributes from method arguments.

### Mode 2: Interface-Level (Polymorphic)

Set `className` to an **interface** — all implementing classes are automatically instrumented.

```json
{
  "instrumentations": [
    {
      "className": "com.myapp.service.IOrderService",
      "methodName": "createOrder",
      "attributes": [
        { "argIndex": 0, "methodCall": "getCustomerId", "attributeName": "app.customer_id" }
      ]
    }
  ]
}
```

This instruments `createOrder` on **every class that implements `IOrderService`** (e.g., `OrderServiceImpl`, `OrderServiceMock`, etc.).

When a span is generated from an interface match, the span will carry:
- `code.instrumented.interface` = `com.myapp.service.IOrderService`

**When to use:** You have interfaces with multiple implementations (common in Spring/EJB) and want to instrument all of them with a single config entry.

### Mode 3: Package-Level (Broad)

Instrument all classes in a package. Optionally filter by annotations.

```json
{
  "packages": [
    {
      "packageName": "com.myapp.service",
      "recursive": true,
      "annotations": [
        "org.springframework.stereotype.Service"
      ]
    }
  ]
}
```

**When to use:** You want broad coverage across an entire package or layer of your application without listing every class.

### Combining Modes

All three modes can be used together in the same configuration file. Method-level rules take precedence for attribute extraction — if a method matches both a package rule and a method-level rule, the method-level attributes are extracted.

```json
{
  "packages": [
    {
      "packageName": "com.myapp",
      "recursive": true,
      "annotations": ["org.springframework.stereotype.Service"]
    }
  ],
  "instrumentations": [
    {
      "className": "com.myapp.service.OrderService",
      "methodName": "createOrder",
      "attributes": [
        { "argIndex": 0, "methodCall": "getCustomerId", "attributeName": "app.customer_id" }
      ]
    }
  ]
}
```

In this example:
- **All `@Service` classes** in `com.myapp` get basic span creation (class name, method name)
- **`OrderService.createOrder`** additionally extracts `app.customer_id` from the first argument

### Spring proxies (CGLIB)

Spring often invokes a service through a CGLIB proxy (`OrderServiceImpl$$SpringCGLIB$$0`) rather than the class you wrote. The extension treats that proxy as the user class:

- Package annotation filters walk the superclass chain, so a proxy matches `@Service` declared on `OrderServiceImpl`.
- The configured interface itself is not advised. Only implementations are.
- Synthetic and bridge methods are skipped, except on `$$SpringCGLIB$$` / `$$EnhancerBySpringCGLIB$$` proxies, where Spring marks overridden business methods as synthetic.
- Span name and `code.namespace` drop the `$$...` suffix, so the span is `OrderServiceImpl.createOrder`, not the proxy class name.

Spring can load `*ServiceImpl` and those proxies without passing through the ByteBuddy transformer. After startup the extension retransforms matching classes already loaded, at about 5s, 15s, and 35s. Wait for `Catch-up retransform complete` in the log before sending traffic, or the first requests can miss service spans.

---

## Advanced Attribute Extraction

### Chained Method Calls

The `methodCall` field supports **dot notation** for navigating object graphs. This allows you to traverse nested objects to extract deeply nested values.

**Syntax:** `method1.method2.method3` invokes methods sequentially, where each method is called on the result of the previous one.

**Example:** Extract the customer's city from a nested address object:

```json
{
  "attributes": [
    { "argIndex": 0, "methodCall": "getCustomer.getAddress.getCity", "attributeName": "app.customer_city" }
  ]
}
```

This is equivalent to: `orderRequest.getCustomer().getAddress().getCity()`

**Error Handling:** If any method in the chain returns `null`, throws, or fails to link, that attribute is skipped. The span is still ended and exported. A failure while reading one attribute does not drop the span.

### Return Value Capture

The `returnValueAttributes` array lets you extract attributes from the value returned by the instrumented method. This is useful for capturing IDs, status codes, or other data generated during method execution.

**Example:** Capture order ID and status from the returned Order object:

```json
{
  "instrumentations": [
    {
      "className": "com.myapp.service.OrderService",
      "methodName": "createOrder",
      "returnValueAttributes": [
        { "methodCall": "getId", "attributeName": "app.order_id" },
        { "methodCall": "getStatus.name", "attributeName": "app.order_status" }
      ]
    }
  ]
}
```

**Note:** Return value attributes are added to the span **after** the method completes (in the `@Advice.OnMethodExit` phase). If the method throws an exception, no return value attributes are captured.

**Combining with Argument Attributes:**

```json
{
  "instrumentations": [
    {
      "className": "com.myapp.service.OrderService",
      "methodName": "processPayment",
      "attributes": [
        { "argIndex": 0, "methodCall": "getOrderId", "attributeName": "app.input.order_id" },
        { "argIndex": 0, "methodCall": "getAmount", "attributeName": "app.input.amount" }
      ],
      "returnValueAttributes": [
        { "methodCall": "getTransactionId", "attributeName": "app.output.transaction_id" },
        { "methodCall": "isApproved", "attributeName": "app.output.approved" }
      ]
    }
  ]
}
```

---

## Span Attributes

Every instrumented method produces a span with these **automatic attributes**:

| Attribute | Description | Example |
|-----------|-------------|---------|
| `code.namespace` | Fully qualified user class name (proxy suffixes stripped) | `com.myapp.service.impl.OrderServiceImpl` |
| `code.function` | Method name | `createOrder` |
| `code.instrumented.interface` | *(Only if matched via interface)* The interface name | `com.myapp.service.IOrderService` |

Plus any **custom attributes** defined in the `attributes` array (extracted from method arguments) and `returnValueAttributes` array (extracted from the return value) of the method-level config.

### Span Naming

Spans are named `SimpleClassName.methodName` using the user class, not the interface and not a Spring proxy, e.g.:
- `OrderServiceImpl.createOrder`
- `CustomerRepository.findById`

### Interface Detection

The `code.instrumented.interface` attribute is set in two scenarios:

1. **Method-level instrumentation via interface:** When `className` in the config is an interface, and the method executes on an implementing class, the span carries the interface name.

2. **Package-level instrumentation:** When a method is instrumented via a package rule and the method is declared by an interface the class implements, the span carries that interface name.

This makes it easy to filter traces in your backend to find all spans that originated from interface-based instrumentation.

---

## Deployment with Docker

### Architecture

```
┌──────────────┐                              ┌─────────────┐
│  Application │─────────── OTLP ────────────▶│   Jaeger    │
│  (JBoss/     │                              │  (All-in-   │
│   Tomcat/    │                              │   One)      │
│   Spring)    │                              │  :16686 UI  │
│              │                              └─────────────┘
│              │
│  + OTel Agent│
│  + Extension │
└──────────────┘
```

### JBoss / WildFly

Validated on WildFly 35.0.1.Final + JDK 21 (Jakarta EE 10, same recipe as JBoss EAP 8).

**Never replace** the server's original `standalone.conf`. Append the agent flags so heap, `preferIPv4Stack`, `jboss.modules.system.pkgs` and the `--add-opens` injected by `standalone.sh` stay intact:

```bash
# Adjust JAR paths, then:
cat docker/configs/standalone.conf >> "$JBOSS_HOME/bin/standalone.conf"
```

```bash
# docker/configs/standalone.conf (append-only snippet)
JAVA_OPTS="$JAVA_OPTS -Djava.util.logging.manager=org.jboss.logmanager.LogManager"
JAVA_OPTS="$JAVA_OPTS -javaagent:/opt/jboss/agents/opentelemetry-javaagent.jar"
JAVA_OPTS="$JAVA_OPTS -javaagent:/opt/jboss/agents/dynamic-instrumentation-agent.jar"
JAVA_OPTS="$JAVA_OPTS -Dotel.javaagent.extensions=/opt/jboss/agents/dynamic-instrumentation-agent.jar"
JAVA_OPTS="$JAVA_OPTS -Dinstrumentation.config.path=/opt/otel/config/instrumentation.json"
```

Do **not** pass `-Dcom.sun.management.jmxremote.*` at WildFly/JBoss EAP start. The JDK JMX agent initializes JUL before `org.jboss.logmanager.LogManager` is on the boot classpath and the server aborts with `WFLYSRV0056`. After boot, open JMX and reload with:

```bash
jcmd <pid> ManagementAgent.start jmxremote.port=29999 jmxremote.rmi.port=29999 \
  jmxremote.authenticate=false jmxremote.ssl=false
java -cp /path/to/dynamic-instrumentation-agent-1.2.0.jar \
  com.otel.dynamic.jmx.JmxReloadCli 127.0.0.1:29999 reload
```

Spring Boot 3.x WAR deployments need `WEB-INF/jboss-deployment-structure.xml` to isolate Logback from the server SLF4J/JBoss LogManager binding. This repository ships that descriptor for `sample-spring-webmvc`. Build the WAR with:

```bash
mvn -f sample-projects/sample-spring-webmvc/pom.xml clean package -Pjboss -DskipTests
```

The app is served at `/sample-spring-webmvc` (`/api/products`, `/customers`, `/orders`, `/payments/process`) and uses in-memory H2.

Local E2E without Docker: `./scripts/test-jboss-eap.sh`.

In `docker-compose.yml` the official WildFly image appends `JAVA_OPTS_APPEND` to the original conf (no truncated `standalone.conf` mount):

```yaml
jboss:
  image: quay.io/wildfly/wildfly:35.0.1.Final-jdk21
  environment:
    JAVA_OPTS_APPEND: >-
      -Djava.util.logging.manager=org.jboss.logmanager.LogManager
      -javaagent:/opt/jboss/agents/opentelemetry-javaagent.jar
      -javaagent:/opt/jboss/agents/dynamic-instrumentation-agent.jar
      -Dotel.javaagent.extensions=/opt/jboss/agents/dynamic-instrumentation-agent.jar
      -Dinstrumentation.config.path=/opt/otel/config/instrumentation.json
    OTEL_METRICS_EXPORTER: "none"
    OTEL_LOGS_EXPORTER: "none"
  volumes:
    - ../sample-projects/.otel-agent/opentelemetry-javaagent.jar:/opt/jboss/agents/opentelemetry-javaagent.jar:ro
    - ../target/dynamic-instrumentation-agent-1.2.0.jar:/opt/jboss/agents/dynamic-instrumentation-agent.jar:ro
    - ./configs/instrumentation.json:/opt/otel/config/instrumentation.json:ro
    - ../sample-projects/sample-spring-webmvc/target/sample-spring-webmvc.war:/opt/jboss/wildfly/standalone/deployments/sample-spring-webmvc.war:ro
```

### Tomcat

```bash
# setenv.sh
export CATALINA_OPTS="$CATALINA_OPTS -javaagent:/opt/agents/opentelemetry-javaagent.jar"
export CATALINA_OPTS="$CATALINA_OPTS -Dotel.javaagent.extensions=/opt/agents/dynamic-instrumentation-extension.jar"
export CATALINA_OPTS="$CATALINA_OPTS -Dinstrumentation.config.path=/opt/config/instrumentation.json"
export CATALINA_OPTS="$CATALINA_OPTS -Dotel.service.name=my-tomcat-app"
```

### Spring Boot

```bash
java \
  -javaagent:/opt/agents/opentelemetry-javaagent.jar \
  -Dotel.javaagent.extensions=/opt/agents/dynamic-instrumentation-extension.jar \
  -Dinstrumentation.config.path=/opt/config/instrumentation.json \
  -Dotel.service.name=my-spring-app \
  -Dotel.exporter.otlp.endpoint=http://localhost:4317 \
  -jar my-spring-app.jar
```

### Environment Variables

| Variable | Default | Description |
|----------|---------|-------------|
| `OTEL_SERVICE_NAME` | — | Service name shown in traces |
| `OTEL_EXPORTER_OTLP_ENDPOINT` | `http://localhost:4317` | OTLP collector endpoint |
| `OTEL_EXPORTER_OTLP_PROTOCOL` | `grpc` | Protocol: `grpc` or `http/protobuf` |
| `OTEL_EXPORTER_OTLP_TIMEOUT` | `30000` | Export timeout in milliseconds |

### System Properties

| Property | Default | Description |
|----------|---------|-------------|
| `instrumentation.config.path` | `/opt/otel/config/instrumentation.json` | Path to the JSON config file |
| `otel.javaagent.extensions` | — | Path to this extension JAR |

### Environment Variables

| Variable | Default | Description |
|----------|---------|-------------|
| `INSTRUMENTATION_CONFIG_PATH` | `/opt/otel/config/instrumentation.json` | Alternative way to specify config path (overrides default, but system property takes precedence) |

---

## JMX Management

The extension registers a JMX MBean at `com.otel.dynamic:type=ConfigManager`.

> **Note:** MBean registration is deferred by ~30 seconds after JVM startup to allow application servers (like WildFly/JBoss) to fully initialize. This avoids classloader conflicts during the startup phase.

### Operations

| Operation | Description |
|-----------|-------------|
| `reloadConfiguration()` | Reload `instrumentation.json` from disk and retransform classes |
| `setDebugEnabled(boolean)` | Enable/disable debug logging |

### Attributes

| Attribute | Type | Description |
|-----------|------|-------------|
| `ConfigFilePath` | String | Path to the config file |
| `DebugEnabled` | boolean | Whether debug logging is on |
| `InstrumentationCount` | int | Number of method-level rules |
| `InstrumentedClassCount` | int | Number of instrumented classes |

### Hot Reload via JMX

Reload after the MBean registers (~30s). OpenJDK `jcmd` has no `JMX.invoke` command. Start the management agent after boot, then invoke `com.otel.dynamic.jmx.JmxReloadCli`. On WildFly/JBoss EAP do not enable `com.sun.management.jmxremote.*` at JVM start.

When you call `reloadConfiguration()`, the extension:

1. **Snapshots** current instrumentation checksums
2. **Reloads** the JSON configuration from disk
3. **Updates** the internal registry with new instrumentation rules
4. **Computes diff** between old and new configurations
5. **Retransforms only affected classes** (new, changed, or removed rules)

This allows you to add, remove, or modify instrumentation rules at runtime without restarting the application.

#### Incremental Retransformation

The extension uses **checksum-based incremental retransformation** to minimize the performance impact of hot reloads in large applications:

| Scenario | Classes Retransformed |
|----------|----------------------|
| Add 1 new method rule | ~1 class |
| Change 1 attribute | ~1 class |
| Reload unchanged config | 0 classes |
| Remove a rule | affected classes only |
| Change a package or `concreteOnly` | classes matching the changed package/hierarchy |

**How it works:**
- Each instrumentation rule (class#method) is assigned an MD5 checksum based on its attributes
- Before reload, current checksums are snapshotted
- After reload, the diff is computed to identify added, changed, removed, and unchanged entries
- Only classes with affected rules are retransformed

This optimization makes hot reload practical even in applications with thousands of instrumented classes.

### Access via JConsole

1. Open JConsole and connect to your Java process
2. Navigate to **MBeans** → `com.otel.dynamic` → `ConfigManager`
3. Invoke operations or read attributes

### Access via Command Line

```bash
# Open JMX after boot (safe to ignore "already started")
jcmd <pid> ManagementAgent.start jmxremote.port=29999 jmxremote.rmi.port=29999 \
  jmxremote.authenticate=false jmxremote.ssl=false

# Reload configuration
java -cp /path/to/dynamic-instrumentation-agent-1.2.0.jar \
  com.otel.dynamic.jmx.JmxReloadCli 127.0.0.1:29999 reload

# Enable debug logging
java -cp /path/to/dynamic-instrumentation-agent-1.2.0.jar \
  com.otel.dynamic.jmx.JmxReloadCli 127.0.0.1:29999 debug-on

# Or use the helper script
./scripts/reload.sh -p <pid>
```

---

## Troubleshooting

### Agent Not Loading

**Symptom:** No `[DynamicInstrumentation]` messages in logs.

**Checks:**
- Verify `-javaagent` path is correct
- For WildFly/JBoss local installs: **append** the flags to the original `standalone.conf`. On the official Docker image, `JAVA_OPTS_APPEND` is the supported path
- Verify `-Dotel.javaagent.extensions` points to the extension JAR

### No Spans Appearing

**Symptom:** Agent loads but no traces in your backend.

**Checks:**
- Verify `instrumentation.json` has correct fully-qualified class names
- Verify the OTLP endpoint is reachable from the application container
- Check protocol: OTel agent v2.25.0+ defaults to `http/protobuf` (port 4318). Use `grpc` (port 4317) if your collector expects it
- Check logs for `Dynamic instrumentation: N method rules configured`
- On Spring Boot, wait for `Catch-up retransform complete` before generating traffic. Service implementations and CGLIB proxies are often loaded outside the initial transformer
- Jaeger all-in-one does not implement the OTLP logs or metrics services. Set `OTEL_LOGS_EXPORTER=none` and `OTEL_METRICS_EXPORTER=none` to avoid `UNIMPLEMENTED` export errors. Traces are unaffected

### Span started but never exported

**Symptom:** A method is clearly invoked (child spans exist) but its own span never reaches the backend. Other methods on the same class export normally.

**Cause:** Attribute extraction used to let a linkage `Error` escape the advice. ByteBuddy `suppress` swallowed it, so the span was never ended. This showed up on chained calls such as `getItems.size` before nested helper classes were registered.

**Checks:**
- Custom attributes use public no-arg getters (`getX` or `getX.getY`)
- A missing attribute is skipped; the span should still appear

### ClassNotFoundException in Advice

**Symptom:** `ClassNotFoundException` for `DynamicInstrumentationConfig` or `DynamicAdvice`.

**Cause:** Helper classes not injected into the app classloader.

**Fix:** Ensure `getAdditionalHelperClassNames()` in `ConfigDrivenInstrumentationModule` lists every class the advice touches, including nested classes such as `ReflectionHelper$MethodKey`. A nested class left off the list is loaded from the bootstrap classloader and private access fails with `IllegalAccessError`.

### Interface Instrumentation Not Working

**Symptom:** Configuring an interface doesn't instrument implementations.

**Checks:**
- The `className` must be the fully-qualified **interface** name
- Matching walks the type hierarchy, so every implementation of that interface is included. The interface type itself is not advised
- On Spring, wait for `Catch-up retransform complete`. CGLIB proxies and `*ServiceImpl` classes are often loaded outside the first transformer pass

### Useful Log Patterns

```bash
# Check agent startup
grep "DynamicInstrumentation" /path/to/logs/server.log

# Check what was configured
grep "Dynamic instrumentation:" /path/to/logs/server.log
grep "Class:" /path/to/logs/server.log
grep "Package:" /path/to/logs/server.log
```

---

## Full Examples

### Example 1: Spring Boot Microservice

Instrument all `@Service` and `@Repository` classes, plus extract order details with chained calls and return values:

```json
{
  "packages": [
    {
      "packageName": "com.myapp",
      "recursive": true,
      "annotations": [
        "org.springframework.stereotype.Service",
        "org.springframework.stereotype.Repository"
      ]
    }
  ],
  "instrumentations": [
    {
      "className": "com.myapp.service.OrderService",
      "methodName": "createOrder",
      "attributes": [
        { "argIndex": 0, "methodCall": "getCustomerId", "attributeName": "app.customer_id" },
        { "argIndex": 0, "methodCall": "getCustomer.getAddress.getCity", "attributeName": "app.customer_city" },
        { "argIndex": 0, "methodCall": "getPaymentMethod", "attributeName": "app.payment_method" },
        { "argIndex": 0, "methodCall": "getTotalAmount", "attributeName": "app.total_amount" }
      ],
      "returnValueAttributes": [
        { "methodCall": "getId", "attributeName": "app.order_id" },
        { "methodCall": "getOrderNumber", "attributeName": "app.order_number" },
        { "methodCall": "getStatus.name", "attributeName": "app.order_status" }
      ]
    },
    {
      "className": "com.myapp.repository.OrderRepository",
      "methodName": "save",
      "attributes": [
        { "argIndex": 0, "methodCall": "getId", "attributeName": "app.order_id" }
      ],
      "returnValueAttributes": [
        { "methodCall": "getId", "attributeName": "app.saved_order_id" }
      ]
    }
  ]
}
```

### Example 2: EJB Application with Interfaces

Instrument via interfaces so all implementations are covered:

```json
{
  "instrumentations": [
    {
      "className": "com.myapp.service.IOrderService",
      "methodName": "createOrder",
      "attributes": [
        { "argIndex": 0, "methodCall": "getCustomerId", "attributeName": "app.customer_id" }
      ]
    },
    {
      "className": "com.myapp.service.ICustomerService",
      "methodName": "getCustomer",
      "attributes": [
        { "argIndex": 0, "attributeName": "app.customer_id" }
      ]
    },
    {
      "className": "com.myapp.service.IInventoryService",
      "methodName": "checkAvailability",
      "attributes": [
        { "argIndex": 0, "methodCall": "size", "attributeName": "app.item_count" }
      ]
    }
  ]
}
```

### Example 3: Broad Package Coverage (No Filtering)

Instrument every class and method in a package:

```json
{
  "packages": [
    {
      "packageName": "com.myapp.service",
      "recursive": false
    }
  ]
}
```

### Expected Trace Output

For a `POST /api/orders` call through a typical layered application:

```
POST /api/orders (HTTP span from OTel auto-instrumentation)
  └── OrderController.createOrder
      ├── code.namespace = com.myapp.controller.OrderController
      ├── code.function = createOrder
      │
      └── OrderServiceImpl.createOrder
          ├── code.namespace = com.myapp.service.impl.OrderServiceImpl
          ├── code.function = createOrder
          ├── code.instrumented.interface = com.myapp.service.IOrderService
          ├── app.customer_id = 42
          ├── app.customer_city = São Paulo
          ├── app.payment_method = CREDIT_CARD
          ├── app.total_amount = 199.99
          │
          │  (return value attributes added on method exit)
          ├── app.order_id = 1001
          ├── app.order_number = ORD-2024-001
          ├── app.order_status = CONFIRMED
          │
          ├── OrderValidator.validateOrder
          │   └── code.instrumented.interface = com.myapp.service.IOrderService
          │
          ├── InventoryService.checkAvailability
          │   └── app.item_count = 3
          │
          └── OrderRepository.save
              ├── app.order_id = 1001
              └── app.saved_order_id = 1001
```

---

## Sample Projects

This repository includes four sample Spring Boot projects that demonstrate the instrumentation capabilities:

| Project | Port | Start | Description |
|---------|------|-------|-------------|
| `sample-spring-webmvc` | 8080 | `./scripts/start.sh` | Spring WebMVC with JPA, Async, Virtual Threads; WAR via `-Pjboss` |
| `sample-spring-webflux` | 8081 | `./scripts/start.sh` | Reactive Spring WebFlux with R2DBC and Reactor |
| `sample-spring-batch` | 8082 | `./scripts/start.sh` | Spring Batch with chunk-oriented processing |
| `sample-microservices` | 8091 | `./scripts/run.sh` | HTTP + RabbitMQ microservices |

### Quick Start with Sample Projects

```bash
# Build the extension
./scripts/build.sh

# Start a sample project (WebMVC example)
cd sample-projects/sample-spring-webmvc
./scripts/start.sh

# Test the instrumentation (safe to run twice)
./scripts/test.sh
./scripts/test.sh
```

WebFlux and Batch also use `./scripts/start.sh`. Microservices uses `./scripts/run.sh`.

### View Traces

Open Jaeger at http://localhost:16686 and search for the sample service.

For detailed instructions, see [USING-SAMPLE-PROJECTS.md](USING-SAMPLE-PROJECTS.md).

---

## Further Reading

- [QUICKSTART.md](QUICKSTART.md) — Quick start guide with common commands
- [ARCHITECTURE.md](ARCHITECTURE.md) — Detailed architecture and instrumentation flow diagrams
- [ROADMAP.md](ROADMAP.md) — Planned features and enhancements
- [CHANGELOG.md](CHANGELOG.md) — Release notes
- [USING-SAMPLE-PROJECTS.md](USING-SAMPLE-PROJECTS.md) — Guide to using the sample projects
- [OpenTelemetry Java Agent Extensions](https://opentelemetry.io/docs/zero-code/java/agent/extensions/)
- [ByteBuddy Documentation](https://bytebuddy.net/)
- [OpenTelemetry Java Instrumentation](https://github.com/open-telemetry/opentelemetry-java-instrumentation)

---

**Version:** 1.2.0 | **Java:** 8+ | **OTel Agent:** 2.25.0+