# Changelog

Todas as mudanças notáveis deste projeto são documentadas neste arquivo.

O formato segue [Keep a Changelog](https://keepachangelog.com/pt-BR/1.1.0/),
e o versionamento segue [Semantic Versioning](https://semver.org/lang/pt-BR/).

## [1.2.0] - 2026-12-27

### Added
- Validação do JSON de configuração: regras inválidas são ignoradas com warning, sem derrubar o snapshot.
- Política *keep-last-good*: reload com arquivo ausente ou JSON corrompido preserva a última configuração boa.
- `publicOnly` em `packages` (default `true`) para instrumentar apenas métodos públicos no modo pacote.
- Filtro de `<clinit>` no matcher de métodos, evitando spans de inicializador estático.
- File watcher opt-in: `-Dotel.dynamic.watch.enabled=true` ou `OTEL_DYNAMIC_WATCH_ENABLED=true`. Sem a flag, o reload continua via JMX.
- Superinterfaces percorridas de forma recursiva no matching de hierarquia e em `concreteOnly`.
- Reflexão JPMS: getters em classes JDK não públicas (`List.of`, coleções encapsuladas) passam a ser invocados pela interface pública, sem `setAccessible(true)`.
- Profile `-Pjboss` no `sample-spring-webmvc`, gerando `sample-spring-webmvc.war` com H2 em memória.
- Descritor `jboss-deployment-structure.xml` para isolar SLF4J/Logback do WAR no WildFly / JBoss EAP.
- Script `scripts/test-jboss-eap.sh` para E2E local em WildFly 35 / JBoss EAP 8, sem Docker.
- CI multi-JDK (8, 17 e 21) com `mvn -B clean verify`, relatório JaCoCo e smoke E2E dos samples.
- `com.otel.dynamic.jmx.JmxReloadCli`: CLI embutido no JAR para `reload`, `status`, `debug-on`/`debug-off` via JMX RMI pós-boot, substituindo `jcmd JMX.invoke` inexistente no OpenJDK.
- `RegistryPopulator`: atualização incremental do registry sem janela vazia.
- Suíte automatizada expandida de 33 para 99 testes, incluindo integração Byte Buddy + OTel SDK em pacote externo.
- `CHANGELOG.md`.

### Changed
- Hot reload incremental passa a considerar métodos, pacotes, `concreteOnly` e regras sem atributos.
- Catch-up retransform após o start (5s, 15s e 35s) cobre `*ServiceImpl` e proxies CGLIB.
- `DynamicAdvice` captura `Throwable` na extração de atributos e sempre encerra o span.
- Docker Compose usa WildFly `35.0.1.Final-jdk21`, Jaeger `2.6.0` e o WAR deste repositório.
- Flags dos agents no WildFly vão em `JAVA_OPTS_APPEND` (imagem oficial) ou são **anexadas** ao `standalone.conf` original.
- Documentação alinhada à arquitetura real: um único `GlobalTypeInstrumentation`.
- Permissões do workflow GitHub: `contents: read` no topo; `contents: write` só no job `release`.

### Fixed
- Cadeias como `getItems.size` e `getStatus.name` no sample WebMVC, com `ReflectionHelper$MethodKey` registrado como helper.
- Matching de `@Service` em proxies `$$SpringCGLIB$$` e fallthrough de pacote para hierarquia de interfaces.
- `GET /api/orders/{id}` e segunda execução de `test.sh` no sample WebMVC.
- Isolamento do bootstrap classloader em `DynamicAgent`: gera mini-JAR temporário contendo apenas `InstrumentationAccessor.class`, evitando `IllegalAccessError` entre `'bootstrap'` e `ExtensionClassLoader`.
- Visibilidade `public` dos helpers inlined de `DynamicAdvice`.
- Sequences H2 do `sample-spring-batch`.
- Degradação graciosa sem RabbitMQ no `sample-microservices`.

### Validated
- WildFly 35.0.1.Final + JDK 21 e receita equivalente para JBoss EAP 8: append no `standalone.conf`, WAR com isolamento de logging, spans de Controller/`*ServiceImpl`, `code.instrumented.interface`, `app.order.item_count`, `app.customer.created_id` e parentesco `@Async`.
- Reload JMX após o boot (`jcmd` / `ManagementAgent.start`). `-Dcom.sun.management.jmxremote.*` no start do WildFly permanece incompatível com `org.jboss.logmanager.LogManager`.
- Validação E2E do watcher opt-in (`-Dotel.dynamic.watch.enabled=true`) dentro do WildFly 35.0.1.Final.
- 8/8 execuções consecutivas de `test.sh` nos 4 samples (`webmvc`, `webflux`, `batch`, `microservices`).

## [1.1.0] - 2026-02-19

### Added
- Modo `concreteOnly` global e por método, para instrumentar só implementações concretas.
- Matching por hierarquia de interfaces e classes abstratas.

## [1.0.1] - 2026-02

### Added
- Retransformação incremental por checksum (`InstrumentationDiff`) no hot reload JMX.

## [1.0.0] - 2026-02

### Added
- Extensão configuration-driven para o OpenTelemetry Java Agent.
- Instrumentação por método, pacote e interface via `instrumentation.json`.
- Extração de atributos de argumentos, cadeias de getters e valores de retorno.
- MBean JMX `com.otel.dynamic:type=ConfigManager` com `reloadConfiguration()`.
- Samples Spring Boot e stack Docker de desenvolvimento.
