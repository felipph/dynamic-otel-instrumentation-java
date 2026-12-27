package com.otel.dynamic.agent;

import org.junit.Test;

import java.io.File;
import java.util.ArrayList;
import java.util.Enumeration;
import java.util.List;
import java.util.jar.JarEntry;
import java.util.jar.JarFile;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

/**
 * Bootstrap accessor JAR must expose only {@code InstrumentationAccessor}.
 */
public class DynamicAgentTest {

    @Test
    public void createBootstrapAccessorJarContainsOnlyInstrumentationAccessor() throws Exception {
        File jar = DynamicAgent.createBootstrapAccessorJar();
        assertTrue("accessor JAR must exist: " + jar, jar.isFile());
        assertTrue("accessor JAR must not be empty: " + jar, jar.length() > 0L);

        JarFile jarFile = new JarFile(jar);
        try {
            List<String> classEntries = new ArrayList<String>();
            Enumeration<JarEntry> entries = jarFile.entries();
            while (entries.hasMoreElements()) {
                JarEntry entry = entries.nextElement();
                String name = entry.getName();
                if (name.endsWith(".class")) {
                    classEntries.add(name);
                }
            }
            assertEquals("bootstrap accessor JAR must contain exactly one .class, got " + classEntries,
                    1, classEntries.size());
            assertEquals("com/otel/dynamic/agent/InstrumentationAccessor.class", classEntries.get(0));
        } finally {
            jarFile.close();
        }
    }
}
