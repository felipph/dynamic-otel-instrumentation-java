package com.otel.dynamic.agent;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.lang.instrument.Instrumentation;
import java.util.jar.JarEntry;
import java.util.jar.JarFile;
import java.util.jar.JarOutputStream;

/**
 * Java Agent entry point to capture the Instrumentation instance.
 */
public class DynamicAgent {
    public static void premain(String agentArgs, Instrumentation inst) {
        setupInstrumentation(inst);
    }

    public static void agentmain(String agentArgs, Instrumentation inst) {
        setupInstrumentation(inst);
    }

    /**
     * Build a temporary JAR that contains only {@code InstrumentationAccessor}.
     * Appending the full shaded agent JAR to the bootstrap search would load
     * other {@code com.otel.dynamic.*} types on bootstrap while the extension
     * classloader still defines the same names, which breaks inner-class access.
     */
    static File createBootstrapAccessorJar() throws IOException {
        File accessorJar = File.createTempFile("otel-dynamic-accessor-", ".jar");
        accessorJar.deleteOnExit();

        InputStream in = DynamicAgent.class.getResourceAsStream(
                "/com/otel/dynamic/agent/InstrumentationAccessor.class");
        if (in == null) {
            throw new IOException("InstrumentationAccessor.class not found on the agent classpath");
        }

        JarOutputStream jos = null;
        try {
            jos = new JarOutputStream(new FileOutputStream(accessorJar));
            jos.putNextEntry(new JarEntry("com/otel/dynamic/agent/InstrumentationAccessor.class"));
            byte[] buf = new byte[8192];
            int n;
            while ((n = in.read(buf)) >= 0) {
                jos.write(buf, 0, n);
            }
            jos.closeEntry();
        } finally {
            in.close();
            if (jos != null) {
                jos.close();
            }
        }
        return accessorJar;
    }

    private static void setupInstrumentation(Instrumentation inst) {
        try {
            // Only InstrumentationAccessor belongs on the bootstrap classloader.
            File accessorJar = createBootstrapAccessorJar();
            inst.appendToBootstrapClassLoaderSearch(new JarFile(accessorJar));

            // Load InstrumentationAccessor from the bootstrap classloader (loader=null)
            // and set the instrumentation instance on IT, so it's visible to the OTel extension.
            Class<?> accessorClass = Class.forName("com.otel.dynamic.agent.InstrumentationAccessor", true, null);
            java.lang.reflect.Method setMethod = accessorClass.getMethod("setInstrumentation", Instrumentation.class);
            setMethod.invoke(null, inst);

            System.out.println("[DynamicAgent] Instrumentation instance registered in bootstrap classloader");

        } catch (Throwable e) {
            System.err.println("[DynamicAgent] Failed to setup instrumentation: " + e.getMessage());
            e.printStackTrace();
        }
    }
}
