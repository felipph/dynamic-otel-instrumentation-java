# Roadmap - Dynamic OpenTelemetry Instrumentation

## Status Atual (v1.2.0)

### Features Implementadas
- [x] Instrumentação configurável via JSON, com validação e *keep-last-good* no reload
- [x] Instrumentação em nível de método (classes específicas)
- [x] Instrumentação em nível de pacote, com filtro por anotações e `publicOnly` (default `true`)
- [x] Filtro de `<clinit>` no modo pacote
- [x] Suporte a interfaces (instrumenta as implementações; superinterfaces recursivas)
- [x] `concreteOnly` global e por método
- [x] Extração de atributos customizados via reflexão, inclusive cadeias (`getItems.size`)
- [x] Captura de atributos do valor de retorno
- [x] Detecção de interface (`code.instrumented.interface`)
- [x] Compatibilidade JPMS / JDK 21 na reflexão de getters
- [x] Hot reload via JMX sem reiniciar a aplicação
- [x] Diff incremental completo (métodos, pacotes, `concreteOnly` e regras sem atributos)
- [x] Catch-up retransform após o start (5s / 15s / 35s)
- [x] File watcher opt-in (`-Dotel.dynamic.watch.enabled=true`)
- [x] MBean JMX para gerenciamento em runtime
- [x] Logging de debug configurável via JMX
- [x] Blindagem de `DynamicAdvice` (`Throwable` na extração; span sempre encerrado)
- [x] Compatibilidade com Spring Boot 3.4, Tomcat e WildFly 35 / JBoss EAP 8
- [x] Profile `-Pjboss` do sample WebMVC validado em WildFly 35
- [x] Docker Compose (Jaeger + WildFly) e script E2E local `scripts/test-jboss-eap.sh`
- [x] JaCoCo e CI multi-JDK (8, 17, 21)
- [x] **Projetos de Exemplo Spring Boot 3.x**
  - [x] sample-spring-webmvc - Spring WebMVC com JPA, Async, Virtual Threads e WAR `-Pjboss`
  - [x] sample-spring-webflux - Spring WebFlux com R2DBC e Reactor
  - [x] sample-spring-batch - Spring Batch com chunk-oriented processing
  - [x] sample-microservices - Microserviços com HTTP e RabbitMQ
  - [x] Scripts de teste para validação da instrumentação
  - [x] Documentação de uso dos projetos de exemplo (USING-SAMPLE-PROJECTS.md)

---

## Próximas Features (Backlog)

### Alta Prioridade

- [ ] **Auto-métricas OpenTelemetry**
  - Contador de spans criados, falhas de extração e reloads
  - Usar o pipeline de métricas do Java Agent (Jaeger exige `OTEL_METRICS_EXPORTER=none` só porque não implementa OTLP metrics)
- [ ] **Mascaramento de PII**
  - Allowlist / redaction de atributos sensíveis (`email`, `phone`, documentos)
  - Evitar exportar `getEmail` em claro nos samples de produção

### Média Prioridade

- [ ] **Filtro de Métodos**
  - Incluir/excluir métodos por padrão (regex)
  - Exemplo: incluir apenas métodos que começam com `get*`
- [ ] **Inventário de instrumentação**
  - Inspecionar classes/métodos carregados e gravar um arquivo com candidatos
  - Liga/desliga independente da instrumentação
- [ ] Docker Compose com profiles (somente Jaeger no default; WildFly e Spring Boot em profiles)

### Baixa Prioridade

- [ ] **Configuração via HTTP**
  - Carregar configuração a partir de HTTP / config server
  - Autenticação, TLS e a mesma política *keep-last-good*
- [ ] **Interface Web de Gerenciamento**
  - Dashboard da configuração atual, editor de `instrumentation.json` e botão de reload
  - Só depois da API HTTP autenticada
- [ ] **Sampling Configurável**
  - Taxa de sampling por classe/método
  - Reusar o sampler do Java Agent quando bastar

---

## Ideias para Discussão

- Suporte a múltiplos arquivos de configuração (merge automático)
- Exportação da configuração atual via API
- Integração com OpenTelemetry Collector para configuração remota
- Scripts Groovy/Javascript para extração de atributos complexos

---

## Contribuindo

Sinta-se à vontade para abrir issues com sugestões ou pull requests com implementações.

### Como Priorizamos
1. Impacto na observabilidade
2. Facilidade de implementação
3. Compatibilidade com versões existentes
4. Feedback da comunidade
