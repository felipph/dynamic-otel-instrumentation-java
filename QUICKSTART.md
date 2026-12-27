# Guia Rápido - Dynamic OpenTelemetry Instrumentation Agent

Caminhos relativos à raiz deste repositório.

## Início Rápido - Stack Completa

### 1. Build do agente
```bash
./scripts/build.sh
```

O script imprime o JAR sombreado real, por exemplo `target/dynamic-instrumentation-agent-1.2.0.jar`.

### 2. Build do sample WAR
```bash
mvn -f sample-projects/sample-spring-webmvc/pom.xml clean package -Pjboss -DskipTests
```

Gera `sample-projects/sample-spring-webmvc/target/sample-spring-webmvc.war` (H2 em memória).

### 3. Iniciar a stack
```bash
./scripts/start-stack.sh
```

O script baixa o OTel Java Agent 2.25.0 para `sample-projects/.otel-agent/` se ainda não existir e sobe Jaeger + WildFly com `docker compose` v2.

### 4. Testar
```bash
curl http://localhost:8080/sample-spring-webmvc/api/products
./scripts/test-instrumentation.sh
```

### 5. Ver traces
Abra http://localhost:16686 (Jaeger UI) e busque o serviço `sample-spring-webmvc`.

---

## WildFly / JBoss EAP local (sem Docker)

```bash
./scripts/test-jboss-eap.sh
```

O script usa `WILDFLY_HOME` (default `/tmp/wildfly-env/wildfly`), baixa WildFly 35.0.1.Final se necessário, **anexa** as flags dos agents a uma cópia do `standalone.conf` original, faz deploy de `sample-spring-webmvc.war`, executa `sample-projects/sample-spring-webmvc/scripts/test.sh` duas vezes, confere os spans OTLP, testa hot reload JMX após o boot e encerra o servidor.

Não passe `-Dcom.sun.management.jmxremote.*` no start: isso quebra `org.jboss.logmanager.LogManager` (`WFLYSRV0056`).

Receita manual de append:

```bash
cat docker/configs/standalone.conf >> "$WILDFLY_HOME/bin/standalone.conf"
# ajuste os caminhos dos JARs no arquivo anexado
export OTEL_METRICS_EXPORTER=none
export OTEL_LOGS_EXPORTER=none
$WILDFLY_HOME/bin/standalone.sh
```

O WAR precisa de `WEB-INF/jboss-deployment-structure.xml` para isolar Logback do SLF4J do servidor.

---

## URLs da Stack

| Serviço | URL |
|---------|-----|
| **Aplicação** | http://localhost:8080/sample-spring-webmvc |
| API Produtos | http://localhost:8080/sample-spring-webmvc/api/products |
| API Clientes | http://localhost:8080/sample-spring-webmvc/api/customers |
| API Pedidos | http://localhost:8080/sample-spring-webmvc/api/orders |
| Pagamentos | http://localhost:8080/sample-spring-webmvc/api/payments/process |
| **Jaeger UI** | http://localhost:16686 |
| OTLP gRPC | localhost:4317 |
| OTLP HTTP | localhost:4318 |
| Management WildFly | localhost:9990 |

---

## Comandos Úteis

### Stack Docker

```bash
./scripts/start-stack.sh
./scripts/stop-stack.sh

docker logs -f otel-jboss
docker compose -f docker/docker-compose.yml logs -f
docker compose -f docker/docker-compose.yml ps
```

### Testar API

```bash
curl http://localhost:8080/sample-spring-webmvc/api/products

curl -X POST http://localhost:8080/sample-spring-webmvc/api/customers \
  -H "Content-Type: application/json" \
  -d '{"email":"test@email.com","firstName":"João","lastName":"Silva","phone":"+55-11-90000"}'

curl -X POST http://localhost:8080/sample-spring-webmvc/api/orders \
  -H "Content-Type: application/json" \
  -d '{"customerId":1,"items":[{"productName":"Item","sku":"SKU-1","quantity":1,"unitPrice":10.0}]}'
```

### JMX - Recarregar Config

O MBean `com.otel.dynamic:type=ConfigManager` registra cerca de 30 segundos após o start.

O OpenJDK `jcmd` **não** possui o comando `JMX.invoke`. Abra o agente JMX **depois** do boot e chame `JmxReloadCli`:

```bash
# Script (Docker ou JVM local)
./scripts/reload.sh
./scripts/reload.sh -p <pid>

# JVM local, passo a passo
jcmd <pid> ManagementAgent.start jmxremote.port=29999 jmxremote.rmi.port=29999 \
  jmxremote.authenticate=false jmxremote.ssl=false
java -cp target/dynamic-instrumentation-agent-1.2.0.jar \
  com.otel.dynamic.jmx.JmxReloadCli 127.0.0.1:29999 reload
```

Opcional: `-Dotel.dynamic.watch.enabled=true` recarrega quando o arquivo JSON muda.

---

## Docker Compose v2

```bash
docker compose -f docker/docker-compose.yml up -d
docker compose -f docker/docker-compose.yml down
```

A stack padrão sobe Jaeger e WildFly. O sample usa H2 em memória.

---

## Estrutura de Arquivos

```
.
├── docker/
│   ├── docker-compose.yml
│   ├── Dockerfile
│   └── configs/
│       ├── instrumentation.json
│       └── standalone.conf      # anexar ao standalone.conf original
├── scripts/
│   ├── build.sh
│   ├── start-stack.sh
│   ├── stop-stack.sh
│   ├── reload.sh
│   ├── test-instrumentation.sh
│   └── test-jboss-eap.sh
├── sample-projects/sample-spring-webmvc/
├── target/
│   └── dynamic-instrumentation-agent-1.2.0.jar
├── README.md
├── QUICKSTART.md
├── ARCHITECTURE.md
├── CHANGELOG.md
└── ROADMAP.md
```

---

## Variáveis de Ambiente

| Variável | Padrão | Descrição |
|----------|--------|-----------|
| `INSTRUMENTATION_CONFIG_PATH` | `/opt/otel/config/instrumentation.json` | Caminho do arquivo de configuração |
| `OTEL_SERVICE_NAME` | — | Nome do serviço nos traces |
| `OTEL_EXPORTER_OTLP_ENDPOINT` | `http://localhost:4317` | Endpoint do collector OTLP |
| `OTEL_EXPORTER_OTLP_PROTOCOL` | `grpc` | Protocolo: `grpc` ou `http/protobuf` |
| `OTEL_METRICS_EXPORTER` | `none` no sample/JBoss | Evita `UNIMPLEMENTED` no Jaeger |
| `OTEL_LOGS_EXPORTER` | `none` no sample/JBoss | Evita `UNIMPLEMENTED` no Jaeger |
| `OTEL_DYNAMIC_WATCH_ENABLED` | desligado | Liga o file watcher (`true`) |
| `WILDFLY_HOME` | `/tmp/wildfly-env/wildfly` | Instalação local usada por `test-jboss-eap.sh` |
| `WILDFLY_ADMIN_USER` / `WILDFLY_ADMIN_PASSWORD` | `admin` / `Admin#12345` | Usuário de management no Compose |

### Propriedades do Sistema

| Propriedade | Padrão | Descrição |
|-------------|--------|-----------|
| `instrumentation.config.path` | `/opt/otel/config/instrumentation.json` | Caminho do JSON (tem precedência sobre env var) |
| `otel.dynamic.watch.enabled` | `false` | File watcher opt-in |

---

## Configuração de Instrumentação

Arquivo: `docker/configs/instrumentation.json`

```json
{
  "packages": [
    {
      "packageName": "com.otel.sample.webmvc",
      "recursive": true,
      "publicOnly": true,
      "annotations": [
        "org.springframework.stereotype.Service",
        "org.springframework.stereotype.Repository",
        "org.springframework.web.bind.annotation.RestController"
      ]
    }
  ],
  "instrumentations": [
    {
      "className": "com.otel.sample.webmvc.service.OrderService",
      "methodName": "createOrder",
      "attributes": [
        { "argIndex": 0, "methodCall": "getCustomerId", "attributeName": "app.order.customer_id" },
        { "argIndex": 0, "methodCall": "getItems.size", "attributeName": "app.order.item_count" }
      ],
      "returnValueAttributes": [
        { "methodCall": "getId", "attributeName": "app.order.created_id" },
        { "methodCall": "getOrderNumber", "attributeName": "app.order.order_number" }
      ]
    }
  ]
}
```

### Hot Reload

Edite o JSON montado em `docker/configs/instrumentation.json` e recarregue:

```bash
./scripts/reload.sh
```

O hot reload retransforma só as classes afetadas pelo diff (métodos, pacotes e `concreteOnly`).

---

## Troubleshooting

| Problema | Solução |
|----------|---------|
| Agente não carrega | Confirme o JAR versionado em `target/` e os dois `-javaagent` |
| WAR não faz deploy no WildFly | Inclua `jboss-deployment-structure.xml` e use o profile `-Pjboss` |
| WildFly aborta com WFLYSRV0056 | Remova `com.sun.management.jmxremote.*` do start; abra JMX depois com `jcmd` |
| Aplicação não responde | Aguarde o deploy, veja `docker logs otel-jboss` |
| Sem traces | Confira o JSON, `OTEL_METRICS_EXPORTER=none` e `OTEL_LOGS_EXPORTER=none` |
| Spans de Service ausentes no Spring Boot | Espere `Catch-up retransform complete` (~5–35s) |

### Logs

```bash
docker logs otel-jboss 2>&1 | grep "DynamicInstrumentation"
docker logs -f otel-jboss
```

---

## Próximos Passos

1. Verificar traces no Jaeger (`OrderServiceImpl.createOrder`, `app.order.item_count`)
2. Editar `docker/configs/instrumentation.json`
3. Recarregar via JMX
4. Rodar `./scripts/test-jboss-eap.sh` numa instalação local

---

Documentação completa em [README.md](README.md)
