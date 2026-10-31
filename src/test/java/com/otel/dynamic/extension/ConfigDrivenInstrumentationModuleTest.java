package com.otel.dynamic.extension;

import org.junit.Test;

import java.util.List;

import static org.junit.Assert.assertTrue;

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
}
