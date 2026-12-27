package com.otel.dynamic.jmx;

import javax.management.MBeanServerConnection;
import javax.management.ObjectName;
import javax.management.remote.JMXConnector;
import javax.management.remote.JMXConnectorFactory;
import javax.management.remote.JMXServiceURL;

/**
 * Command-line JMX client for {@code com.otel.dynamic:type=ConfigManager}.
 *
 * OpenJDK {@code jcmd} has no {@code JMX.invoke} command. After boot, start the
 * management agent with {@code jcmd <pid> ManagementAgent.start ...} and invoke
 * this class against {@code host:port} or a full JMX service URL.
 *
 * Usage: {@code JmxReloadCli <jmxServiceUrlOrHostPort> [reload|status|debug-on|debug-off]}
 */
public final class JmxReloadCli {

    static final String MBEAN_NAME = "com.otel.dynamic:type=ConfigManager";

    private JmxReloadCli() {
    }

    public static void main(String[] args) {
        System.exit(run(args));
    }

    static int run(String[] args) {
        if (args == null || args.length < 1 || args[0] == null || args[0].trim().isEmpty()) {
            System.err.println("Usage: JmxReloadCli <jmxServiceUrlOrHostPort> [reload|status|debug-on|debug-off]");
            return 1;
        }

        String target = args[0].trim();
        String command = args.length > 1 && args[1] != null && !args[1].trim().isEmpty()
                ? args[1].trim()
                : "reload";

        JMXConnector connector = null;
        try {
            String serviceUrl = toServiceUrl(target);
            connector = JMXConnectorFactory.connect(new JMXServiceURL(serviceUrl));
            MBeanServerConnection mbsc = connector.getMBeanServerConnection();
            ObjectName name = new ObjectName(MBEAN_NAME);
            if (!mbsc.isRegistered(name)) {
                System.err.println("MBean not registered: " + MBEAN_NAME);
                return 1;
            }
            return invoke(mbsc, name, command);
        } catch (Exception e) {
            System.err.println("JMX command failed: " + e.getMessage());
            e.printStackTrace(System.err);
            return 1;
        } finally {
            if (connector != null) {
                try {
                    connector.close();
                } catch (Exception ignored) {
                    // Closing the connector must not hide the command result.
                }
            }
        }
    }

    static String toServiceUrl(String target) {
        if (target.startsWith("service:jmx:")) {
            return target;
        }
        return "service:jmx:rmi:///jndi/rmi://" + target + "/jmxrmi";
    }

    private static int invoke(MBeanServerConnection mbsc, ObjectName name, String command)
            throws Exception {
        if ("reload".equals(command)) {
            Object result = mbsc.invoke(name, "reloadConfiguration", new Object[0], new String[0]);
            System.out.println("reloadConfiguration=" + result);
            return Boolean.TRUE.equals(result) ? 0 : 1;
        }
        if ("status".equals(command)) {
            Object path = mbsc.getAttribute(name, "ConfigFilePath");
            Object count = mbsc.getAttribute(name, "InstrumentationCount");
            Object classes = mbsc.getAttribute(name, "InstrumentedClassCount");
            Object debug = mbsc.getAttribute(name, "DebugEnabled");
            System.out.println("ConfigFilePath=" + path);
            System.out.println("InstrumentationCount=" + count);
            System.out.println("InstrumentedClassCount=" + classes);
            System.out.println("DebugEnabled=" + debug);
            return 0;
        }
        if ("debug-on".equals(command)) {
            mbsc.invoke(name, "setDebugEnabled", new Object[] { Boolean.TRUE },
                    new String[] { "boolean" });
            System.out.println("setDebugEnabled=true");
            return 0;
        }
        if ("debug-off".equals(command)) {
            mbsc.invoke(name, "setDebugEnabled", new Object[] { Boolean.FALSE },
                    new String[] { "boolean" });
            System.out.println("setDebugEnabled=false");
            return 0;
        }
        System.err.println("Unknown command: " + command
                + " (expected reload|status|debug-on|debug-off)");
        return 1;
    }
}
