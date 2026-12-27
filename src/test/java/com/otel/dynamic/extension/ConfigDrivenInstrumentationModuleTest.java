package com.otel.dynamic.extension;

import org.junit.Test;

import java.io.File;
import java.util.ArrayList;
import java.util.List;

import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

/**
 * Unit tests for ConfigDrivenInstrumentationModule.
 */
public class ConfigDrivenInstrumentationModuleTest {

    /**
     * Helpers are injected into the application classloader. A nested class left out of the
     * list resolves from a different loader, and private access across loaders fails with
     * IllegalAccessError at runtime (silently swallowed by the advice).
     */
    @Test
    public void testHelperClassesIncludeAllNestedClasses() throws Exception {
        List<String> helpers = new ConfigDrivenInstrumentationModule().getAdditionalHelperClassNames();

        for (String helper : helpers) {
            for (Class<?> nested : Class.forName(helper).getDeclaredClasses()) {
                assertTrue("Missing nested helper class: " + nested.getName(),
                        helpers.contains(nested.getName()));
            }
        }
    }

    /**
     * Scan compiled classes so every inner class of the advice helpers is declared,
     * including types that reflection on the current helper list would miss if the
     * outer class itself were omitted.
     */
    @Test
    public void testCompiledInnerClassesOfAdviceHelpersAreDeclared() {
        List<String> helpers = new ConfigDrivenInstrumentationModule().getAdditionalHelperClassNames();
        assertTrue("Logger must be injected as a helper class",
                helpers.contains("com.otel.dynamic.util.Logger"));

        File classesRoot = resolveClassesRoot();
        String[] packages = {
                "com/otel/dynamic/agent",
                "com/otel/dynamic/util",
                "com/otel/dynamic/extension"
        };
        String[] owners = {
                "DynamicAdvice",
                "DynamicInstrumentationConfig",
                "ReflectionHelper",
                "Logger"
        };

        List<String> missing = new ArrayList<String>();
        for (int p = 0; p < packages.length; p++) {
            File dir = new File(classesRoot, packages[p]);
            if (!dir.isDirectory()) {
                fail("Compiled classes directory not found: " + dir.getAbsolutePath());
            }
            collectMissingInnerHelpers(dir, packages[p].replace('/', '.'), owners, helpers, missing);
        }

        if (!missing.isEmpty()) {
            fail("Inner helper classes missing from getAdditionalHelperClassNames(): " + missing);
        }
    }

    private static File resolveClassesRoot() {
        File classesRoot = new File("target/classes");
        if (!classesRoot.isDirectory()) {
            classesRoot = new File(System.getProperty("user.dir"), "target/classes");
        }
        return classesRoot;
    }

    private static void collectMissingInnerHelpers(
            File dir,
            String packageName,
            String[] owners,
            List<String> helpers,
            List<String> missing) {
        File[] files = dir.listFiles();
        if (files == null) {
            return;
        }
        for (int i = 0; i < files.length; i++) {
            File file = files[i];
            if (file.isDirectory()) {
                collectMissingInnerHelpers(
                        file, packageName + "." + file.getName(), owners, helpers, missing);
                continue;
            }
            String fileName = file.getName();
            if (!fileName.endsWith(".class")) {
                continue;
            }
            String simpleName = fileName.substring(0, fileName.length() - ".class".length());
            int dollar = simpleName.indexOf('$');
            if (dollar <= 0) {
                continue;
            }
            String owner = simpleName.substring(0, dollar);
            if (!isTrackedOwner(owner, owners)) {
                continue;
            }
            String className = packageName + "." + simpleName;
            if (!helpers.contains(className)) {
                missing.add(className);
            }
        }
    }

    private static boolean isTrackedOwner(String owner, String[] owners) {
        for (int i = 0; i < owners.length; i++) {
            if (owners[i].equals(owner)) {
                return true;
            }
        }
        return false;
    }
}
