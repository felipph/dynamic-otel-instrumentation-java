package com.otel.dynamic.config;

import com.otel.dynamic.config.model.AttributeDefinition;
import com.otel.dynamic.config.model.InstrumentationConfig;
import com.otel.dynamic.config.model.MethodConfig;
import com.otel.dynamic.config.model.PackageConfig;
import com.otel.dynamic.config.model.ReturnValueAttribute;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;

import java.io.ByteArrayInputStream;
import java.io.File;
import java.io.FileWriter;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;

import static org.junit.Assert.*;

/**
 * Validation, keep-last-good reload, snapshot immutability and hierarchy tests.
 */
public class ConfigurationManagerValidationTest {

    private File tempConfigFile;
    private ConfigurationManager manager;

    public interface BaseIface {
        void process();
    }

    public interface SubIface extends BaseIface {
    }

    public static class Impl implements SubIface {
        public void process() {
        }
    }

    @Before
    public void setUp() throws IOException {
        tempConfigFile = File.createTempFile("instrumentation-validation", ".json");
        tempConfigFile.deleteOnExit();
        ConfigurationManager.reset();
    }

    @After
    public void tearDown() {
        if (tempConfigFile != null && tempConfigFile.exists()) {
            tempConfigFile.delete();
        }
        ConfigurationManager.reset();
    }

    @Test
    public void testReloadKeepsLastGoodWhenFileDeleted() throws IOException {
        writeConfig(validSingleMethodJson("com.example.Keep", "stay"));
        manager = ConfigurationManager.initialize(tempConfigFile.getAbsolutePath());
        assertEquals(1, manager.getConfig().size());
        assertNotNull(manager.getConfigFor("com.example.Keep", "stay"));

        assertTrue(tempConfigFile.delete());

        assertFalse(manager.reloadConfiguration());
        assertEquals(1, manager.getConfig().size());
        assertNotNull(manager.getConfigFor("com.example.Keep", "stay"));
    }

    @Test
    public void testReloadKeepsLastGoodWhenJsonCorrupted() throws IOException {
        writeConfig(validSingleMethodJson("com.example.Keep", "stay"));
        manager = ConfigurationManager.initialize(tempConfigFile.getAbsolutePath());
        assertEquals(1, manager.getConfig().size());

        writeConfig("{ invalid");

        assertFalse(manager.reloadConfiguration());
        assertEquals(1, manager.getConfig().size());
        assertNotNull(manager.getConfigFor("com.example.Keep", "stay"));
    }

    @Test
    public void testReloadInputStreamKeepsLastGoodWhenInvalid() throws IOException {
        writeConfig(validSingleMethodJson("com.example.Keep", "stay"));
        manager = ConfigurationManager.initialize(tempConfigFile.getAbsolutePath());
        assertEquals(1, manager.getConfig().size());

        ByteArrayInputStream invalid = new ByteArrayInputStream("{ invalid".getBytes(StandardCharsets.UTF_8));
        assertFalse(manager.reloadConfiguration(invalid));
        assertEquals(1, manager.getConfig().size());
        assertNotNull(manager.getConfigFor("com.example.Keep", "stay"));

        assertFalse(manager.reloadConfiguration((java.io.InputStream) null));
        assertEquals(1, manager.getConfig().size());
    }

    @Test
    public void testValidationSkipsInvalidEntriesWithoutNpe() throws IOException {
        String json = "{\n" +
                "  \"instrumentations\": [\n" +
                "    null,\n" +
                "    { \"className\": null, \"methodName\": \"ignored\" },\n" +
                "    { \"className\": \"com.example.Valid\", \"methodName\": \"\" },\n" +
                "    {\n" +
                "      \"className\": \"com.example.Valid\",\n" +
                "      \"methodName\": \"ok\",\n" +
                "      \"attributes\": [\n" +
                "        null,\n" +
                "        { \"argIndex\": -1, \"methodCall\": \"bad\", \"attributeName\": \"app.bad\" },\n" +
                "        { \"argIndex\": 0, \"methodCall\": \"getId\", \"attributeName\": null },\n" +
                "        { \"argIndex\": 0, \"methodCall\": \"getId\", \"attributeName\": \"app.id\" }\n" +
                "      ],\n" +
                "      \"returnValueAttributes\": [\n" +
                "        null,\n" +
                "        { \"methodCall\": \"toString\", \"attributeName\": null },\n" +
                "        { \"methodCall\": \"getName\", \"attributeName\": \"app.name\" }\n" +
                "      ]\n" +
                "    },\n" +
                "    {\n" +
                "      \"className\": \"com.example.Dup\",\n" +
                "      \"methodName\": \"run\",\n" +
                "      \"attributes\": [\n" +
                "        { \"argIndex\": 0, \"methodCall\": \"first\", \"attributeName\": \"app.first\" }\n" +
                "      ]\n" +
                "    },\n" +
                "    {\n" +
                "      \"className\": \"com.example.Dup\",\n" +
                "      \"methodName\": \"run\",\n" +
                "      \"attributes\": [\n" +
                "        { \"argIndex\": 1, \"methodCall\": \"last\", \"attributeName\": \"app.last\" }\n" +
                "      ]\n" +
                "    }\n" +
                "  ],\n" +
                "  \"packages\": [\n" +
                "    null,\n" +
                "    { \"packageName\": null, \"recursive\": true },\n" +
                "    { \"packageName\": \"com.example.pkg\", \"recursive\": false,\n" +
                "      \"annotations\": [null, \"\", \"com.example.Ann\"] }\n" +
                "  ]\n" +
                "}";

        writeConfig(json);
        manager = ConfigurationManager.initialize(tempConfigFile.getAbsolutePath());

        InstrumentationConfig config = manager.getConfig();
        assertNotNull(config);
        assertEquals(2, config.size());

        MethodConfig valid = manager.getConfigFor("com.example.Valid", "ok");
        assertNotNull(valid);
        assertEquals(1, valid.getAttributes().size());
        assertEquals("app.id", valid.getAttributes().get(0).getAttributeName());
        assertEquals(1, valid.getReturnValueAttributes().size());
        assertEquals("app.name", valid.getReturnValueAttributes().get(0).getAttributeName());

        MethodConfig duplicate = manager.getConfigFor("com.example.Dup", "run");
        assertNotNull(duplicate);
        assertEquals(1, duplicate.getAttributes().size());
        assertEquals("app.last", duplicate.getAttributes().get(0).getAttributeName());

        assertNull(manager.getConfigFor("com.example.Valid", ""));
        assertEquals(1, config.getPackages().size());
        PackageConfig pkg = config.getPackages().get(0);
        assertEquals("com.example.pkg", pkg.getPackageName());
        assertEquals(Collections.singletonList("com.example.Ann"), pkg.getAnnotations());
        assertTrue(manager.isClassInstrumented("com.example.pkg.Service"));
    }

    @Test
    public void testSnapshotListsAreImmutable() throws IOException {
        String json = "{\n" +
                "  \"instrumentations\": [\n" +
                "    {\n" +
                "      \"className\": \"com.example.Service\",\n" +
                "      \"methodName\": \"process\",\n" +
                "      \"attributes\": [\n" +
                "        { \"argIndex\": 0, \"methodCall\": \"getId\", \"attributeName\": \"app.id\" }\n" +
                "      ],\n" +
                "      \"returnValueAttributes\": [\n" +
                "        { \"methodCall\": \"getName\", \"attributeName\": \"app.name\" }\n" +
                "      ]\n" +
                "    }\n" +
                "  ],\n" +
                "  \"packages\": [\n" +
                "    { \"packageName\": \"com.example.pkg\", \"annotations\": [\"com.example.Ann\"] }\n" +
                "  ]\n" +
                "}";
        writeConfig(json);
        manager = ConfigurationManager.initialize(tempConfigFile.getAbsolutePath());

        InstrumentationConfig config = manager.getConfig();
        try {
            config.getInstrumentations().add(new MethodConfig("com.example.Other", "x"));
            fail("instrumentations list must be immutable");
        } catch (UnsupportedOperationException expected) {
            // expected
        }

        try {
            config.getPackages().add(new PackageConfig("com.example.other", false, null));
            fail("packages list must be immutable");
        } catch (UnsupportedOperationException expected) {
            // expected
        }

        MethodConfig methodConfig = config.getInstrumentations().get(0);
        try {
            methodConfig.getAttributes().add(new AttributeDefinition(1, "x", "app.x"));
            fail("attributes list must be immutable");
        } catch (UnsupportedOperationException expected) {
            // expected
        }

        try {
            methodConfig.getReturnValueAttributes().add(new ReturnValueAttribute("x", "app.x"));
            fail("returnValueAttributes list must be immutable");
        } catch (UnsupportedOperationException expected) {
            // expected
        }

        try {
            config.getPackages().get(0).getAnnotations().add("com.example.OtherAnn");
            fail("annotations list must be immutable");
        } catch (UnsupportedOperationException expected) {
            // expected
        }
    }

    @Test
    public void testPublicOnlyDefaultAndJsonPlusEqualsHashCode() throws IOException {
        PackageConfig omitted = new PackageConfig();
        assertTrue(omitted.isPublicOnly());
        assertNull(omitted.getPublicOnly());

        String jsonDefault = "{\n" +
                "  \"packages\": [\n" +
                "    { \"packageName\": \"com.example.pkg\" }\n" +
                "  ]\n" +
                "}";
        writeConfig(jsonDefault);
        manager = ConfigurationManager.initialize(tempConfigFile.getAbsolutePath());
        assertTrue(manager.getConfig().getPackages().get(0).isPublicOnly());

        ConfigurationManager.reset();
        String jsonFalse = "{\n" +
                "  \"packages\": [\n" +
                "    { \"packageName\": \"com.example.pkg\", \"publicOnly\": false }\n" +
                "  ]\n" +
                "}";
        writeConfig(jsonFalse);
        manager = ConfigurationManager.initialize(tempConfigFile.getAbsolutePath());
        PackageConfig loaded = manager.getConfig().getPackages().get(0);
        assertFalse(loaded.isPublicOnly());
        assertEquals(Boolean.FALSE, loaded.getPublicOnly());

        PackageConfig a = new PackageConfig("com.example.pkg", true, null);
        PackageConfig b = new PackageConfig("com.example.pkg", true, new ArrayList<String>());
        a.setPublicOnly(null);
        b.setPublicOnly(Boolean.TRUE);
        assertEquals(a, b);
        assertEquals(a.hashCode(), b.hashCode());

        PackageConfig c = new PackageConfig("com.example.pkg", true, Arrays.asList("com.example.Ann"));
        c.setPublicOnly(Boolean.FALSE);
        assertFalse(a.equals(c));

        InstrumentationConfig left = new InstrumentationConfig();
        left.setConcreteOnly(Boolean.TRUE);
        left.addInstrumentation(new MethodConfig("com.example.Service", "process"));
        left.setPackages(Collections.singletonList(new PackageConfig("com.example.pkg", false, null)));

        InstrumentationConfig right = new InstrumentationConfig();
        right.setConcreteOnly(Boolean.TRUE);
        right.addInstrumentation(new MethodConfig("com.example.Service", "process"));
        right.setPackages(Collections.singletonList(new PackageConfig("com.example.pkg", false, new ArrayList<String>())));

        assertEquals(left, right);
        assertEquals(left.hashCode(), right.hashCode());

        right.setConcreteOnly(Boolean.FALSE);
        assertFalse(left.equals(right));

        right.setConcreteOnly(Boolean.TRUE);
        right.setPackages(Collections.singletonList(new PackageConfig("com.example.other", false, null)));
        assertFalse(left.equals(right));
    }

    @Test
    public void testConcreteOnlyWalksSuperinterfacesRecursively() throws IOException {
        String json = "{\n" +
                "  \"instrumentations\": [\n" +
                "    {\n" +
                "      \"className\": \"" + BaseIface.class.getName() + "\",\n" +
                "      \"methodName\": \"process\",\n" +
                "      \"concreteOnly\": true\n" +
                "    }\n" +
                "  ]\n" +
                "}";
        writeConfig(json);
        manager = ConfigurationManager.initialize(tempConfigFile.getAbsolutePath());

        assertTrue(manager.isConcreteOnly(BaseIface.class.getName(), "process"));
        assertFalse(manager.isConcreteOnly(Impl.class.getName(), "process"));
        assertTrue(manager.isConcreteOnlyForHierarchy(Impl.class.getName(), "process"));
        assertTrue(manager.isConcreteOnlyForHierarchy(Impl.class, Impl.class.getName(), "process"));
        assertTrue(manager.isConcreteOnlyForHierarchy(SubIface.class, SubIface.class.getName(), "process"));
    }

    @Test
    public void testMatchesPackageIsNullSafe() {
        PackageConfig pkg = new PackageConfig("com.example.pkg", false, null);
        assertFalse(ConfigurationManager.matchesPackage(null, pkg));
        assertFalse(ConfigurationManager.matchesPackage("com.example.pkg.Service", null));
        assertFalse(ConfigurationManager.matchesPackage("com.example.pkg.Service", new PackageConfig()));
        assertTrue(ConfigurationManager.matchesPackage("com.example.pkg.Service", pkg));
        assertFalse(ConfigurationManager.matchesPackage("com.example.pkg.nested.Service", pkg));
        pkg.setRecursive(true);
        assertTrue(ConfigurationManager.matchesPackage("com.example.pkg.nested.Service", pkg));
    }

    private void writeConfig(String json) throws IOException {
        try (FileWriter writer = new FileWriter(tempConfigFile)) {
            writer.write(json);
        }
    }

    private static String validSingleMethodJson(String className, String methodName) {
        return "{\n" +
                "  \"instrumentations\": [\n" +
                "    {\n" +
                "      \"className\": \"" + className + "\",\n" +
                "      \"methodName\": \"" + methodName + "\"\n" +
                "    }\n" +
                "  ]\n" +
                "}";
    }
}
