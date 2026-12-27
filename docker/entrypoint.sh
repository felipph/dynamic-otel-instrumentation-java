#!/bin/bash
# Entrypoint for WildFly with the OTel Java Agent and the dynamic extension.
# Appends agent flags; never replaces the original standalone.conf.

export JAVA_OPTS="${JAVA_OPTS} -Djava.util.logging.manager=org.jboss.logmanager.LogManager"
export JAVA_OPTS="${JAVA_OPTS} -javaagent:/opt/jboss/agents/opentelemetry-javaagent.jar"
export JAVA_OPTS="${JAVA_OPTS} -javaagent:/opt/jboss/agents/dynamic-instrumentation-agent.jar"
export JAVA_OPTS="${JAVA_OPTS} -Dotel.javaagent.extensions=/opt/jboss/agents/dynamic-instrumentation-agent.jar"
export JAVA_OPTS="${JAVA_OPTS} -Dinstrumentation.config.path=${INSTRUMENTATION_CONFIG_PATH:-/opt/otel/config/instrumentation.json}"

exec /opt/jboss/wildfly/bin/standalone.sh -b 0.0.0.0 -bmanagement 0.0.0.0 "$@"
