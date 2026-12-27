package com.otel.dynamic.jmx;

import com.otel.dynamic.agent.DynamicInstrumentationConfig;
import com.otel.dynamic.agent.InstrumentationAccessor;
import com.otel.dynamic.config.ConfigurationManager;
import com.otel.dynamic.config.RegistryPopulator;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;

import java.io.File;
import java.io.FileWriter;
import java.io.IOException;
import java.lang.instrument.ClassDefinition;
import java.lang.instrument.ClassFileTransformer;
import java.lang.instrument.Instrumentation;
import java.lang.instrument.UnmodifiableClassException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Callable;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.jar.JarFile;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

/**
 * JMX ConfigManager: class counts, failed reload preservation, missing/failing
 * Instrumentation, matcher-wide hot reload, recursive superinterfaces, MBean
 * retry and opt-in file watching.
 */
public class JmxConfigManagerTest {

    private File tempConfigFile;
    private ConfigurationManager configurationManager;
    private ConfigManager configManager;
    private RecordingInstrumentation instrumentation;
    private Instrumentation previousInstrumentation;
    private String previousWatchProperty;

    public interface BaseInterface {
        void ping();
    }

    public interface SubInterface extends BaseInterface {
    }

    public static class TestImpl implements SubInterface {
        public void ping() {
        }
    }

    public static class ReloadTarget {
        public void work() {
        }
    }

    public static class OtherTarget {
        public void run() {
        }
    }

    @Before
    public void setUp() throws IOException {
        previousWatchProperty = System.getProperty("otel.dynamic.watch.enabled");
        System.clearProperty("otel.dynamic.watch.enabled");

        previousInstrumentation = InstrumentationAccessor.getInstrumentation();
        instrumentation = new RecordingInstrumentation();
        instrumentation.addLoaded(TestImpl.class);
        instrumentation.addLoaded(ReloadTarget.class);
        instrumentation.addLoaded(OtherTarget.class);
        InstrumentationAccessor.setInstrumentation(instrumentation);

        tempConfigFile = File.createTempFile("jmx-instrumentation", ".json");
        tempConfigFile.deleteOnExit();

        ConfigurationManager.reset();
        ConfigManager.shutdown();
        DynamicInstrumentationConfig.clear();
    }

    @After
    public void tearDown() {
        ConfigManager.shutdown();
        ConfigurationManager.reset();
        DynamicInstrumentationConfig.clear();
        InstrumentationAccessor.setInstrumentation(previousInstrumentation);

        if (previousWatchProperty == null) {
            System.clearProperty("otel.dynamic.watch.enabled");
        } else {
            System.setProperty("otel.dynamic.watch.enabled", previousWatchProperty);
        }

        if (tempConfigFile != null && tempConfigFile.exists()) {
            tempConfigFile.delete();
        }
    }

    @Test
    public void instrumentedClassCountCountsDistinctClassNames() throws IOException {
        writeFile("{\n"
                + "  \"instrumentations\": [\n"
                + "    { \"className\": \"" + ReloadTarget.class.getName() + "\", \"methodName\": \"work\" },\n"
                + "    { \"className\": \"" + ReloadTarget.class.getName() + "\", \"methodName\": \"toString\" },\n"
                + "    { \"className\": \"" + OtherTarget.class.getName() + "\", \"methodName\": \"run\" }\n"
                + "  ]\n"
                + "}");

        initializeManagers();

        assertEquals(3, configManager.getInstrumentationCount());
        assertEquals(2, configManager.getInstrumentedClassCount());
    }

    @Test
    public void reloadReturnsFalseWhenFileDeletedAndKeepsPreviousState() throws IOException {
        writeFile(singleRuleJson(ReloadTarget.class.getName(), "work"));
        initializeManagers();
        RegistryPopulator.populate(configurationManager.getConfig());

        Map<String, String> checksumsBefore = DynamicInstrumentationConfig.getAllChecksums();
        String metaBefore = DynamicInstrumentationConfig.getMetaChecksum();
        String classBefore = configurationManager.getConfig().getInstrumentations().get(0).getClassName();

        assertTrue(tempConfigFile.delete());

        assertFalse(configManager.reloadConfiguration());
        assertEquals(classBefore, configurationManager.getConfig().getInstrumentations().get(0).getClassName());
        assertEquals(checksumsBefore, DynamicInstrumentationConfig.getAllChecksums());
        assertEquals(metaBefore, DynamicInstrumentationConfig.getMetaChecksum());
        assertTrue(instrumentation.retransformedClasses().isEmpty());
    }

    @Test
    public void reloadReturnsFalseWhenJsonInvalidAndKeepsPreviousState() throws IOException {
        writeFile(singleRuleJson(ReloadTarget.class.getName(), "work"));
        initializeManagers();
        RegistryPopulator.populate(configurationManager.getConfig());

        Map<String, String> checksumsBefore = DynamicInstrumentationConfig.getAllChecksums();
        String metaBefore = DynamicInstrumentationConfig.getMetaChecksum();

        writeFile("{ this is not valid json");

        assertFalse(configManager.reloadConfiguration());
        assertEquals(ReloadTarget.class.getName(),
                configurationManager.getConfig().getInstrumentations().get(0).getClassName());
        assertEquals(checksumsBefore, DynamicInstrumentationConfig.getAllChecksums());
        assertEquals(metaBefore, DynamicInstrumentationConfig.getMetaChecksum());
        assertTrue(instrumentation.retransformedClasses().isEmpty());
    }

    @Test
    public void reloadReturnsFalseWhenInstrumentationMissing() throws IOException {
        writeFile(singleRuleJson(ReloadTarget.class.getName(), "work"));
        initializeManagers();
        RegistryPopulator.populate(configurationManager.getConfig());

        InstrumentationAccessor.setInstrumentation(null);

        writeFile(singleRuleJson(OtherTarget.class.getName(), "run"));
        assertFalse(configManager.reloadConfiguration());
    }

    @Test
    public void reloadReturnsFalseWhenRetransformThrows() throws IOException {
        writeFile(singleRuleJson(ReloadTarget.class.getName(), "work"));
        initializeManagers();
        RegistryPopulator.populate(configurationManager.getConfig());

        instrumentation.failRetransform(true);
        writeFile(singleRuleJson(OtherTarget.class.getName(), "run"));

        assertFalse(configManager.reloadConfiguration());
    }

    @Test
    public void reloadRetransformsWhenOnlyPackagesChange() throws IOException {
        writeFile(singleRuleJson(OtherTarget.class.getName(), "run"));
        initializeManagers();
        RegistryPopulator.populate(configurationManager.getConfig());

        writeFile("{\n"
                + "  \"instrumentations\": [\n"
                + "    { \"className\": \"" + OtherTarget.class.getName() + "\", \"methodName\": \"run\" }\n"
                + "  ],\n"
                + "  \"packages\": [\n"
                + "    { \"packageName\": \"com.otel.dynamic.jmx\", \"recursive\": true }\n"
                + "  ]\n"
                + "}");

        assertTrue(configManager.reloadConfiguration());
        assertTrue("package-only reload must retransform the newly matched class",
                instrumentation.wasRetransformed(ReloadTarget.class));
    }

    @Test
    public void reloadRetransformsWhenOnlyConcreteOnlyChanges() throws IOException {
        writeFile("{\n"
                + "  \"concreteOnly\": false,\n"
                + "  \"instrumentations\": [\n"
                + "    { \"className\": \"" + BaseInterface.class.getName() + "\", \"methodName\": \"ping\" }\n"
                + "  ]\n"
                + "}");
        initializeManagers();
        RegistryPopulator.populate(configurationManager.getConfig());

        writeFile("{\n"
                + "  \"concreteOnly\": true,\n"
                + "  \"instrumentations\": [\n"
                + "    { \"className\": \"" + BaseInterface.class.getName() + "\", \"methodName\": \"ping\" }\n"
                + "  ]\n"
                + "}");

        assertTrue(configManager.reloadConfiguration());
        assertTrue("concreteOnly-only reload must retransform the matching implementation",
                instrumentation.wasRetransformed(TestImpl.class));
    }

    @Test
    public void reloadRetransformsImplementationWhenSpanOnlyInterfaceRuleChanges() throws IOException {
        writeFile("{ \"instrumentations\": [] }");
        initializeManagers();
        RegistryPopulator.populate(configurationManager.getConfig());

        writeFile(singleRuleJson(BaseInterface.class.getName(), "ping"));

        assertTrue(configManager.reloadConfiguration());
        assertTrue("implementation of a sub-interface must be retransformed for a span-only rule",
                instrumentation.wasRetransformed(TestImpl.class));

        instrumentation.clearRetransformed();
        writeFile("{ \"instrumentations\": [] }");

        assertTrue(configManager.reloadConfiguration());
        assertTrue("removing the span-only interface rule must still retransform the implementation",
                instrumentation.wasRetransformed(TestImpl.class));
    }

    @Test
    public void registerMBeanWithRetrySucceedsOnThirdAttempt() {
        initializeManagersWithoutFile();
        final AtomicInteger attempts = new AtomicInteger();

        boolean registered = configManager.registerMBeanWithRetry(5, 1L, new Callable<Void>() {
            @Override
            public Void call() throws Exception {
                int attempt = attempts.incrementAndGet();
                if (attempt < 3) {
                    throw new Exception("transient failure " + attempt);
                }
                return null;
            }
        });

        assertTrue(registered);
        assertEquals(3, attempts.get());
    }

    @Test
    public void registerMBeanWithRetryFailsAfterMaxRetries() {
        initializeManagersWithoutFile();
        final AtomicInteger attempts = new AtomicInteger();

        boolean registered = configManager.registerMBeanWithRetry(4, 1L, new Callable<Void>() {
            @Override
            public Void call() throws Exception {
                attempts.incrementAndGet();
                throw new Exception("permanent failure");
            }
        });

        assertFalse(registered);
        assertEquals(4, attempts.get());
    }

    @Test
    public void watcherReloadsOnFileEditAndStopsOnShutdown() throws Exception {
        System.setProperty("otel.dynamic.watch.enabled", "true");
        writeFile(singleRuleJson(ReloadTarget.class.getName(), "work"));
        initializeManagers();
        RegistryPopulator.populate(configurationManager.getConfig());

        configManager.startWatcherIfEnabled(50L, 40L);
        assertTrue(configManager.isWatcherRunning());

        writeFile(singleRuleJson(OtherTarget.class.getName(), "run"));

        long deadline = System.currentTimeMillis() + 2000L;
        while (System.currentTimeMillis() < deadline
                && !instrumentation.wasRetransformed(OtherTarget.class)
                && !instrumentation.wasRetransformed(ReloadTarget.class)) {
            Thread.sleep(40L);
        }

        assertTrue("editing the JSON file must trigger reload and retransform",
                instrumentation.wasRetransformed(OtherTarget.class)
                        || instrumentation.wasRetransformed(ReloadTarget.class));
        assertEquals(OtherTarget.class.getName(),
                configurationManager.getConfig().getInstrumentations().get(0).getClassName());

        ConfigManager.shutdown();
        configManager = null;

        int callsAfterShutdown = instrumentation.retransformCallCount();
        writeFile(singleRuleJson(ReloadTarget.class.getName(), "work"));
        Thread.sleep(250L);
        assertEquals("shutdown must stop the watcher so later edits do not reload",
                callsAfterShutdown, instrumentation.retransformCallCount());
    }

    private void initializeManagers() {
        configurationManager = ConfigurationManager.initialize(tempConfigFile.getAbsolutePath());
        configManager = ConfigManager.initialize(configurationManager);
        assertNotNull(configManager);
    }

    private void initializeManagersWithoutFile() {
        try {
            writeFile("{ \"instrumentations\": [] }");
        } catch (IOException e) {
            fail(e.getMessage());
        }
        initializeManagers();
    }

    private void writeFile(String content) throws IOException {
        FileWriter writer = new FileWriter(tempConfigFile);
        try {
            writer.write(content);
        } finally {
            writer.close();
        }
    }

    private static String singleRuleJson(String className, String methodName) {
        return "{ \"instrumentations\": [ { \"className\": \"" + className
                + "\", \"methodName\": \"" + methodName + "\" } ] }";
    }

    /**
     * Minimal {@link Instrumentation} stub that records {@code retransformClasses}.
     * Methods that mention {@code java.lang.Module} are omitted so the test still
     * compiles with {@code --release 8}; ConfigManager never calls them.
     */
    static final class RecordingInstrumentation implements Instrumentation {
        private final List<Class<?>> loaded = new ArrayList<Class<?>>();
        private final List<Class<?>> retransformed = Collections.synchronizedList(new ArrayList<Class<?>>());
        private final AtomicInteger retransformCalls = new AtomicInteger();
        private volatile boolean failRetransform;

        void addLoaded(Class<?> clazz) {
            loaded.add(clazz);
        }

        void failRetransform(boolean fail) {
            this.failRetransform = fail;
        }

        void clearRetransformed() {
            retransformed.clear();
            retransformCalls.set(0);
        }

        List<Class<?>> retransformedClasses() {
            synchronized (retransformed) {
                return new ArrayList<Class<?>>(retransformed);
            }
        }

        boolean wasRetransformed(Class<?> clazz) {
            synchronized (retransformed) {
                return retransformed.contains(clazz);
            }
        }

        int retransformCallCount() {
            return retransformCalls.get();
        }

        @Override
        public void addTransformer(ClassFileTransformer transformer, boolean canRetransform) {
        }

        @Override
        public void addTransformer(ClassFileTransformer transformer) {
        }

        @Override
        public boolean removeTransformer(ClassFileTransformer transformer) {
            return false;
        }

        @Override
        public boolean isRetransformClassesSupported() {
            return true;
        }

        @Override
        public void retransformClasses(Class<?>... classes) throws UnmodifiableClassException {
            retransformCalls.incrementAndGet();
            if (failRetransform) {
                throw new UnmodifiableClassException("stub refuses retransformation");
            }
            if (classes != null) {
                for (int i = 0; i < classes.length; i++) {
                    retransformed.add(classes[i]);
                }
            }
        }

        @Override
        public boolean isRedefineClassesSupported() {
            return false;
        }

        @Override
        public void redefineClasses(ClassDefinition... definitions) {
        }

        @Override
        public boolean isModifiableClass(Class<?> theClass) {
            return theClass != null && !theClass.isArray() && !theClass.isPrimitive();
        }

        @Override
        public Class[] getAllLoadedClasses() {
            return loaded.toArray(new Class[loaded.size()]);
        }

        @Override
        public Class[] getInitiatedClasses(ClassLoader loader) {
            return new Class[0];
        }

        @Override
        public long getObjectSize(Object objectToSize) {
            return 0L;
        }

        @Override
        public void appendToBootstrapClassLoaderSearch(JarFile jarfile) {
        }

        @Override
        public void appendToSystemClassLoaderSearch(JarFile jarfile) {
        }

        @Override
        public boolean isNativeMethodPrefixSupported() {
            return false;
        }

        @Override
        public void setNativeMethodPrefix(ClassFileTransformer transformer, String prefix) {
        }
    }
}
