# Development Guide

Guia para entender, modificar e testar a extensão v1.2.0.

---

## Table of Contents

1. [Project Structure](#project-structure)
2. [Technology Stack](#technology-stack)
3. [Key Concepts](#key-concepts)
4. [Build & Run](#build--run)
5. [Code Walkthrough](#code-walkthrough)
6. [Adding New Features](#adding-new-features)
7. [Common Pitfalls](#common-pitfalls)
8. [Testing](#testing)
9. [Docker Development Workflow](#docker-development-workflow)

---

## Project Structure

```
.
├── pom.xml
├── src/main/java/com/otel/dynamic/
│   ├── agent/
│   │   ├── DynamicAgent.java
│   │   ├── InstrumentationAccessor.java
│   │   ├── DynamicInstrumentationConfig.java
│   │   └── InstrumentationDiff.java
│   ├── config/
│   │   ├── ConfigurationManager.java
│   │   ├── RegistryPopulator.java
│   │   ├── ConfigurationWatcher.java
│   │   └── model/
│   ├── extension/
│   │   ├── ConfigDrivenInstrumentationModule.java
│   │   ├── GlobalTypeInstrumentation.java
│   │   └── DynamicAdvice.java
│   ├── jmx/
│   │   ├── ConfigManagerMBean.java
│   │   ├── ConfigManager.java
│   │   └── JmxReloadCli.java
│   └── util/
│       ├── Logger.java
│       └── ReflectionHelper.java
├── src/test/java/          # JUnit 4 + Byte Buddy Agent + OTel SDK Testing
├── docker/
├── scripts/
│   ├── build.sh
│   ├── start-stack.sh
│   ├── stop-stack.sh
│   ├── reload.sh
│   ├── test-instrumentation.sh
│   └── test-jboss-eap.sh
├── sample-projects/
├── README.md
├── ARCHITECTURE.md
├── CHANGELOG.md
└── DEVELOPMENT.md
```

`GlobalTypeInstrumentation` é o único matcher registrado. O SPI **não** instancia instrumentadores por classe ou por pacote.

---

## Technology Stack

| Technology | Version | Purpose |
|------------|---------|---------|
| **Java** | 8+ (source/target 1.8); samples e WildFly em 21 | Language |
| **Maven** | 3.6+ | Build |
| **OpenTelemetry Java Agent** | 2.25.0 | Host agent |
| **OpenTelemetry API** | 1.48.0 | Spans |
| **ByteBuddy** | 1.15.10 | Advice (provided pelo agent) |
| **Jackson** | 2.18.2 | JSON (shaded) |
| **Google AutoService** | 1.1.1 | SPI |
| **JUnit 4** | 4.13.2 | Testes |
| **Byte Buddy Agent** | (test) | Attach / retransform em teste |
| **OTel SDK Testing** | (test) | Asserções de span |
| **JaCoCo** | (verify) | Cobertura no CI |

### Dependency Scopes

- **provided**: OTel API, Extension API, ByteBuddy
- **compile (shaded)**: Jackson, relocacionado para `com.otel.dynamic.shaded.jackson`
- **test**: JUnit 4, Byte Buddy Agent, OpenTelemetry SDK Testing, JaCoCo no `verify`

---

## Key Concepts

### 1. Extensão do OTel Java Agent

O JAR é extensão **e** `-javaagent`. O segundo papel publica `Instrumentation` no bootstrap para hot reload. `DynamicAgent` gera um mini-JAR temporário contendo apenas `InstrumentationAccessor.class` e anexa esse JAR ao bootstrap classloader.

### 2. Isolamento de classloader

Advice e helpers rodam no classloader da aplicação. `ConfigurationManager` e Jackson ficam no classloader do agent. A ponte é `DynamicInstrumentationConfig` + System properties.

### 3. Matcher único

`GlobalTypeInstrumentation` lê a config no match. Pacote, classe explícita e hierarquia de interfaces passam pelo mesmo ponto. `publicOnly` default `true`. `<clinit>` é ignorado.

### 4. ReflectionHelper

Lookup JPMS-safe, cache de hits e misses, cadeias `a.b.c`. A inner class `MethodKey` precisa estar na lista de helpers.

### 5. File watcher opt-in

`ConfigurationWatcher` só é iniciado com `-Dotel.dynamic.watch.enabled=true` ou `OTEL_DYNAMIC_WATCH_ENABLED=true`. O caminho padrão de reload é JMX.

### 6. WildFly / JBoss EAP

Anexe flags ao `standalone.conf` original. Não use `com.sun.management.jmxremote.*` no start. WAR Spring Boot 3 precisa de `jboss-deployment-structure.xml`.

---

## Build & Run

```bash
mvn clean verify
bash scripts/build.sh
```

Saída: `target/dynamic-instrumentation-agent-1.2.0.jar` (o script imprime o caminho real).

```bash
java \
  -javaagent:sample-projects/.otel-agent/opentelemetry-javaagent.jar \
  -javaagent:target/dynamic-instrumentation-agent-1.2.0.jar \
  -Dotel.javaagent.extensions=target/dynamic-instrumentation-agent-1.2.0.jar \
  -Dinstrumentation.config.path=sample-projects/sample-spring-webmvc/src/main/resources/instrumentation.json \
  -jar sample-projects/sample-spring-webmvc/target/sample-spring-webmvc-1.0.0.jar
```

WildFly local: `./scripts/test-jboss-eap.sh`.

---

## Code Walkthrough

### Startup Flow

```
1. DynamicAgent.premain captura Instrumentation e anexa ao bootstrap um JAR temporário só com InstrumentationAccessor.class
2. OTel Agent inicializa e descobre o módulo via SPI
3. ConfigDrivenInstrumentationModule.typeInstrumentations()
   ├── lê instrumentation.config.path
   ├── ConfigurationManager → snapshot validado
   ├── agenda registro JMX (30s)
   ├── popula DynamicInstrumentationConfig
   ├── inicia ConfigurationWatcher somente se opt-in
   └── registra GlobalTypeInstrumentation
4. Helpers injetados no classloader da app
5. ByteBuddy transforma no load
6. Catch-up retransform 5s / 15s / 35s
```

### Request-Time Flow

```
1. Método instrumentado
2. DynamicAdvice.onEnter cria span, resolve regras, extrai atributos
3. Método original
4. onExit grava retorno/exceção e encerra o span
```

### Key Classes

#### `ConfigDrivenInstrumentationModule`
SPI. Lê a config, registra JMX, popula o registry e devolve só `GlobalTypeInstrumentation`.

#### `GlobalTypeInstrumentation`
Matcher global: pacote + `publicOnly` + anotações na hierarquia, classes explícitas, interfaces/superinterfaces, `concreteOnly`, exclusão de `<clinit>`.

#### `DynamicAdvice`
Cria o span, detecta interface, extrai atributos via `ReflectionHelper`, captura `Throwable`.

#### `ConfigurationManager`
Snapshot imutável, validação, keep-last-good.

#### `RegistryPopulator`
Atualiza o registry de forma incremental, sem limpar as chaves antes de gravar o snapshot novo.

#### `DynamicAgent`
Captura `Instrumentation` e anexa ao bootstrap classloader um JAR temporário dedicado contendo apenas `InstrumentationAccessor.class`.

#### `ConfigManager` (JMX)
`reloadConfiguration()`, diff incremental, catch-up.

#### `JmxReloadCli`
Cliente JMX RMI no próprio JAR: `reload`, `status`, `debug-on`, `debug-off`.

---

## Adding New Features

### Novo campo de config
1. Modelo + getter/setter
2. Validação no snapshot
3. Incluir no diff de hot reload se afetar classes já carregadas
4. Se o advice precisar do valor, serializar em System property

### Novo helper
Incluir o FQCN e inner classes em `getAdditionalHelperClassNames()`.

---

## Common Pitfalls

1. Referenciar `ConfigurationManager` no advice → `ClassNotFoundException`
2. Esquecer inner class na lista de helpers → `IllegalAccessError`
3. Lambdas no advice → ByteBuddy não inlined
4. `@Advice.Origin("#t")` usa barras (`com/foo/Bar`)
5. Alterar advice exige rebuild **e** restart (retransform só reaplica config)
6. Jackson no classloader da app
7. Substituir o `standalone.conf` inteiro do WildFly
8. JMX remoto no boot do WildFly (`WFLYSRV0056`)

---

## Testing

```bash
mvn test
mvn -B clean verify
```

Stack real de testes: JUnit 4, Byte Buddy Agent, OpenTelemetry SDK Testing, JaCoCo.

### E2E

```bash
./scripts/start-stack.sh
./scripts/test-instrumentation.sh
./scripts/test-jboss-eap.sh
```

| Feature | Como verificar |
|---------|----------------|
| Método / interface | Span `OrderServiceImpl.createOrder` + `code.instrumented.interface` |
| Cadeia | `app.order.item_count` |
| Retorno | `app.customer.created_id` |
| Pacote + publicOnly | só métodos públicos; sem `<clinit>` |
| Hot reload | novo atributo após `jcmd` reload |
| @Async | `PaymentServiceImpl.processPaymentAsync` filho do controller |

---

## Docker Development Workflow

```bash
bash scripts/build.sh
mvn -f sample-projects/sample-spring-webmvc/pom.xml clean package -Pjboss -DskipTests
docker compose -f docker/docker-compose.yml up -d
docker compose -f docker/docker-compose.yml logs -f jboss
```

Para mudar `instrumentation.json`, edite o arquivo montado e rode `./scripts/reload.sh`. Restart do container não é necessário se o MBean já registrou.

### Ports

| Port | Service |
|------|---------|
| 8080 | WildFly HTTP (`/sample-spring-webmvc`) |
| 16686 | Jaeger UI |
| 4317 | OTLP gRPC |
| 4318 | OTLP HTTP |
| 9990 | WildFly management |
