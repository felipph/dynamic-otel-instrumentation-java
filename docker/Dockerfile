# ============================================================================
# Dockerfile for WildFly 35 with Dynamic OTel Instrumentation Agent
# ============================================================================
#
# Build (from repository root, after producing the shaded JAR):
#   docker build -t otel-jboss -f docker/Dockerfile .
#
# Run:
#   docker run -p 8080:8080 -p 9990:9990 otel-jboss
#
# The Compose stack is preferred: it mounts the agents and the
# sample-spring-webmvc.war without baking them into the image.
# ============================================================================

FROM quay.io/wildfly/wildfly:35.0.1.Final-jdk21

LABEL maintainer="OpenTelemetry Dynamic Instrumentation"
LABEL description="WildFly 35 with Dynamic OpenTelemetry Instrumentation Agent"
LABEL version="1.2.0"

ENV INSTRUMENTATION_CONFIG_PATH=/opt/otel/config/instrumentation.json
ENV OTEL_EXPORTER_OTLP_ENDPOINT=http://jaeger:4317
ENV OTEL_SERVICE_NAME=sample-spring-webmvc
ENV OTEL_EXPORTER_OTLP_TIMEOUT=30000
ENV OTEL_METRICS_EXPORTER=none
ENV OTEL_LOGS_EXPORTER=none

USER root
RUN mkdir -p /opt/jboss/agents \
    && mkdir -p /opt/otel/config \
    && chown -R jboss:jboss /opt/jboss /opt/otel
USER jboss

COPY --chown=jboss:jboss target/dynamic-instrumentation-agent-1.2.0.jar /opt/jboss/agents/dynamic-instrumentation-agent.jar
COPY --chown=jboss:jboss docker/configs/instrumentation.json /opt/otel/config/instrumentation.json

# Official image appends JAVA_OPTS_APPEND to the original standalone.conf.
# Both -javaagent flags are required: OTel agent + DynamicAgent (hot reload).
ENV JAVA_OPTS_APPEND="-Djava.util.logging.manager=org.jboss.logmanager.LogManager \
    -javaagent:/opt/jboss/agents/opentelemetry-javaagent.jar \
    -javaagent:/opt/jboss/agents/dynamic-instrumentation-agent.jar \
    -Dotel.javaagent.extensions=/opt/jboss/agents/dynamic-instrumentation-agent.jar \
    -Dinstrumentation.config.path=${INSTRUMENTATION_CONFIG_PATH} \
    -Dotel.service.name=${OTEL_SERVICE_NAME} \
    -Dotel.exporter.otlp.endpoint=${OTEL_EXPORTER_OTLP_ENDPOINT} \
    -Dotel.exporter.otlp.timeout=${OTEL_EXPORTER_OTLP_TIMEOUT}"

EXPOSE 8080 8443 9990 8787

VOLUME ["/opt/otel/config"]

HEALTHCHECK --interval=30s --timeout=10s --start-period=120s --retries=3 \
    CMD curl -f http://localhost:8080/ || exit 1

CMD ["/opt/jboss/wildfly/bin/standalone.sh", "-b", "0.0.0.0", "-bmanagement", "0.0.0.0"]
