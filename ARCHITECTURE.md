# Architecture & Instrumentation Flow

Diagramas do carregamento, matching, criação de spans e hot reload da extensão v1.2.0.

---

## Table of Contents

1. [System Overview](#system-overview)
2. [Component Diagram](#component-diagram)
3. [Classloader Architecture](#classloader-architecture)
4. [Startup & Instrumentation Loading Flow](#startup--instrumentation-loading-flow)
5. [Type Matching Flow](#type-matching-flow)
6. [Request-Time Span Creation Flow](#request-time-span-creation-flow)
7. [Interface Detection Flow](#interface-detection-flow)
8. [Attribute Extraction Flow](#attribute-extraction-flow)
9. [Cross-Classloader Data Flow](#cross-classloader-data-flow)
10. [Hot Reload Flow (Incremental Retransformation)](#hot-reload-flow-incremental-retransformation)
11. [Docker Deployment Topology](#docker-deployment-topology)
12. [Configuration Model](#configuration-model)

---

## System Overview

```
┌─────────────────────────────────────────────────────────────────────────────┐
│                              JVM Process                                    │
│                                                                             │
│  ┌───────────────────────────────────────────────────────────────────────┐  │
│  │                    OpenTelemetry Java Agent                           │  │
│  │                    (opentelemetry-javaagent.jar)                      │  │
│  │                                                                       │  │
│  │  ┌─────────────────────────────────────────────────────────────────┐  │  │
│  │  │          Dynamic Instrumentation Extension                      │  │  │
│  │  │          (dynamic-instrumentation-agent-1.2.0.jar)              │  │  │
│  │  │                                                                 │  │  │
│  │  │  ConfigDrivenInstrumentationModule ◄── SPI Discovery            │  │  │
│  │  │       │                                                         │  │  │
│  │  │       ├── ConfigurationManager ── instrumentation.json          │  │  │
│  │  │       │                                                         │  │  │
│  │  │       └── GlobalTypeInstrumentation (única TypeInstrumentation) │  │  │
│  │  └─────────────────────────────────────────────────────────────────┘  │  │
│  └───────────────────────────────────────────────────────────────────────┘  │
│                                                                             │
│  ┌───────────────────────────────────────────────────────────────────────┐  │
│  │                    Application (WildFly / Tomcat / Spring Boot)       │  │
│  │                                                                       │  │
│  │  Injected helpers: DynamicAdvice, DynamicInstrumentationConfig,       │  │
│  │                    ReflectionHelper (+ MethodKey)                     │  │
│  └───────────────────────────────────────────────────────────────────────┘  │
└──────────────────────────────────────┬──────────────────────────────────────┘
                                       │ OTLP gRPC (:4317)
                                       ▼
                          ┌────────────────────────┐
                          │   Jaeger               │
                          │   :4317 OTLP gRPC      │
                          │   :4318 OTLP HTTP      │
                          │   :16686 Tracing UI    │
                          └────────────────────────┘
```

A extensão **não** registra um `TypeInstrumentation` por classe ou por pacote. `ConfigDrivenInstrumentationModule.typeInstrumentations()` devolve uma única instância de `GlobalTypeInstrumentation`, que consulta o `ConfigurationManager` no momento do match. Isso permite hot reload sem registrar novos instrumentadores.

---

## Component Diagram

```
┌────────────────────────────────────────────────────────────────────┐
│                        Extension Components                        │
│                                                                    │
│  ConfigDrivenInstrumentationModule (SPI)                           │
│       │                                                            │
│       ├── ConfigurationManager / ConfigSnapshot                    │
│       ├── ConfigurationWatcher (opt-in)                            │
│       ├── GlobalTypeInstrumentation                                │
│       └── ConfigManager (JMX, registro adiado ~30s)                │
│                                                                    │
│  agent/                                                            │
│       ├── DynamicAgent          só InstrumentationAccessor no boot │
│       ├── InstrumentationAccessor                                  │
│       ├── DynamicInstrumentationConfig  registry via System props  │
│       └── InstrumentationDiff                                      │
│                                                                    │
│  extension/                                                        │
│       ├── GlobalTypeInstrumentation  matcher único                 │
│       └── DynamicAdvice              spans + atributos             │
│                                                                    │
│  jmx/     ConfigManager + ConfigManagerMBean + JmxReloadCli        │
│  util/    Logger, ReflectionHelper                                 │
│  config/  ConfigurationManager, RegistryPopulator,                 │
│           ConfigurationWatcher, model/*                            │
└────────────────────────────────────────────────────────────────────┘
```

Pastas reais em `src/main/java/com/otel/dynamic/`:

| Pacote | Papel |
|--------|--------|
| `agent/` | `DynamicAgent`, `InstrumentationAccessor`, `DynamicInstrumentationConfig`, `InstrumentationDiff` |
| `config/` | carga JSON, snapshot imutável, `RegistryPopulator`, watcher opt-in, modelos |
| `extension/` | SPI, `GlobalTypeInstrumentation`, `DynamicAdvice` |
| `jmx/` | MBean de reload e debug, `JmxReloadCli` |
| `util/` | `Logger`, `ReflectionHelper` |

---

## Classloader Architecture

```
Bootstrap Classloader
  └── InstrumentationAccessor (único tipo no mini-JAR temporário anexado por DynamicAgent.premain)

Agent Classloader
  └── OTel Java Agent + esta extensão
        ConfigurationManager, Jackson shaded, GlobalTypeInstrumentation,
        ConfigManager JMX, ConfigurationWatcher

Application Classloader (ModuleClassLoader no WildFly, webapp no Tomcat)
  └── helpers injetados: DynamicAdvice, DynamicInstrumentationConfig
        (+ inner classes), ReflectionHelper, ReflectionHelper$MethodKey
```

Regras:
- O advice inlined **não** pode referenciar Jackson nem `ConfigurationManager`.
- Regras de atributos cruzam classloaders via `System` properties (`otel.dynamic.rules.*`).
- Classes aninhadas de helpers precisam estar em `getAdditionalHelperClassNames()`. Sem `ReflectionHelper$MethodKey`, cadeias como `getItems.size` falham com `IllegalAccessError`.

---

## Startup & Instrumentation Loading Flow

```
JVM Start
    │  -javaagent:opentelemetry-javaagent.jar
    │  -javaagent:dynamic-instrumentation-agent-1.2.0.jar
    │  -Dotel.javaagent.extensions=dynamic-instrumentation-agent-1.2.0.jar
    │  -Dinstrumentation.config.path=...
    ▼
1. DynamicAgent.premain
     captura Instrumentation; gera JAR temporário só com InstrumentationAccessor.class
     e anexa esse JAR ao bootstrap classloader
    ▼
2. OTel Agent descobre ConfigDrivenInstrumentationModule via SPI
    ▼
3. typeInstrumentations()
     lê instrumentation.config.path
     ConfigurationManager.initialize() → snapshot validado
     registra ConfigManager JMX (thread com delay de 30s)
     popula DynamicInstrumentationConfig
     registra somente GlobalTypeInstrumentation
     opcional: ConfigurationWatcher se otel.dynamic.watch.enabled=true
    ▼
4. Helper injection (DynamicAdvice, registry, ReflectionHelper$MethodKey)
    ▼
5. ByteBuddy transforma classes no load, consultando o matcher global
    ▼
6. Catch-up retransform em 5s, 15s e 35s
     cobre *ServiceImpl e proxies CGLIB carregados fora do transformer
```

Log esperado: `Dynamic instrumentation: N method rules configured` e `Registered GlobalTypeInstrumentation`.

---

## Type Matching Flow

`GlobalTypeInstrumentation.typeMatcher()`:

1. Config explícita de classe (`instrumentations`). Interfaces são puladas; classes abstratas saem se `concreteOnly`.
2. Pacote (`packages`) com filtro de anotações na hierarquia de superclasses (proxies CGLIB). `publicOnly` (default `true`) restringe métodos públicos. `<clinit>` nunca é instrumentado.
3. Se o filtro de anotação falha, o matching **continua** para a hierarquia de interfaces/superinterfaces, em vez de rejeitar cedo.

`transform()` aplica `DynamicAdvice` e ignora construtores, `equals`/`hashCode`/`toString`/`getClass`, internals CGLIB, e métodos sintéticos/bridge fora de proxies Spring.

```
Classe carregada: com.otel.sample.webmvc.service.impl.OrderServiceImpl
        │
        ▼
hasExplicitClassConfig? ── não
        │
        ▼
package com.otel.sample.webmvc + @Service (ou superclasse) ── sim
        │
        ▼
métodos públicos, sem <clinit> ── advice inlined
```

Quando a regra aponta para a interface `OrderService`, o span da implementação recebe `code.instrumented.interface=com.otel.sample.webmvc.service.OrderService`.

---

## Request-Time Span Creation Flow

```
OrderServiceImpl.createOrder(...)
    │
    ▼
DynamicAdvice.onEnter
    unwrap proxy $$...
    tracer.spanBuilder("OrderServiceImpl.createOrder")
    code.namespace / code.function
    findRulesForHierarchy → atributos de argumento (ReflectionHelper)
    span.makeCurrent()
    │
    ▼
método original
    │
    ▼
DynamicAdvice.onExit
    returnValueAttributes (getId, getOrderNumber, getStatus.name)
    record exception se houver
    scope.close(); span.end()
```

Falhas de extração capturam `Throwable` e não impedem o `end()` do span.

---

## Interface Detection Flow

1. Busca regras pelo nome concreto.
2. Percorre interfaces e superinterfaces recursivamente.
3. Sobe a cadeia de superclasses.
4. Sem regra de método, o modo pacote ainda pode marcar `code.instrumented.interface` se o método for declarado por uma interface.

---

## Attribute Extraction Flow

`ReflectionHelper` resolve getters públicos, inclusive quando a classe concreta JDK não é pública (`List.of` → `List.size`). Cadeias usam `indexOf('.')`. Misses entram no cache. Não há `setAccessible(true)`.

Exemplo do sample: `getItems.size` → `app.order.item_count`; retorno `getId` → `app.order.created_id`.

---

## Cross-Classloader Data Flow

```
Agent CL: register("...OrderService", "createOrder", rules)
    → System property otel.dynamic.rules....OrderService#createOrder

App CL: DynamicAdvice → findRulesForHierarchy(OrderServiceImpl, createOrder)
    → lê a property, desserializa AttributeRule, aplica no span
```

---

## Hot Reload Flow (Incremental Retransformation)

Pré-requisito: o JAR também precisa estar como `-javaagent` para `DynamicAgent` publicar `Instrumentation`.

```
JMX reloadConfiguration()  -ou-  ConfigurationWatcher (opt-in)
    │
    ▼
reload do JSON; se inválido, keep-last-good e retorna false
    │
    ▼
snapshot de checksums → novo registry → InstrumentationDiff
    │  inclui métodos, pacotes, concreteOnly e regras sem atributos
    ▼
retransform só das classes afetadas
```

Acesso recomendado:

```bash
jcmd <pid> ManagementAgent.start jmxremote.port=29999 jmxremote.rmi.port=29999 \
  jmxremote.authenticate=false jmxremote.ssl=false
java -cp dynamic-instrumentation-agent-1.2.0.jar \
  com.otel.dynamic.jmx.JmxReloadCli 127.0.0.1:29999 reload
```

No WildFly / JBoss EAP, **não** ligue `com.sun.management.jmxremote.*` no boot. Abra o management agent depois do start e invoque `JmxReloadCli`.

O watcher de arquivo só inicia com `-Dotel.dynamic.watch.enabled=true` ou `OTEL_DYNAMIC_WATCH_ENABLED=true`.

---

## Docker Deployment Topology

```
otel-network
  ├── jaeger  jaegertracing/jaeger:2.6.0     :16686 :4317 :4318
  └── jboss   quay.io/wildfly/wildfly:35.0.1.Final-jdk21
        volumes:
          sample-projects/.otel-agent/opentelemetry-javaagent.jar
          target/dynamic-instrumentation-agent-1.2.0.jar
          docker/configs/instrumentation.json
          sample-projects/sample-spring-webmvc/target/sample-spring-webmvc.war
        JAVA_OPTS_APPEND: LogManager + dois -javaagent + extensions + config path
        OTEL_METRICS_EXPORTER=none  OTEL_LOGS_EXPORTER=none
        HTTP: /sample-spring-webmvc/api/...
        H2 em memória (sem PostgreSQL)
```

A imagem oficial já possui `standalone.conf` completo. O Compose **não** monta um conf truncado por cima. Em instalação local, anexe `docker/configs/standalone.conf` ao arquivo original.

O WAR inclui `WEB-INF/jboss-deployment-structure.xml` para isolar Logback do SLF4J do servidor.

---

## Configuration Model

```
InstrumentationConfig
  ├── concreteOnly: Boolean
  ├── packages: List<PackageConfig>
  │     packageName, recursive, annotations, publicOnly (default true)
  └── instrumentations: List<MethodConfig>
        className, methodName, concreteOnly
        attributes: argIndex, methodCall, attributeName
        returnValueAttributes: methodCall, attributeName
```

O snapshot é imutável. Reload inválido preserva a última config boa.
