package com.otel.dynamic.jmx;

import com.otel.dynamic.agent.DynamicInstrumentationConfig;
import com.otel.dynamic.agent.InstrumentationAccessor;
import com.otel.dynamic.agent.InstrumentationDiff;
import com.otel.dynamic.config.ConfigurationManager;
import com.otel.dynamic.config.ConfigurationWatcher;
import com.otel.dynamic.config.RegistryPopulator;
import com.otel.dynamic.config.model.InstrumentationConfig;
import com.otel.dynamic.config.model.MethodConfig;
import com.otel.dynamic.config.model.PackageConfig;
import com.otel.dynamic.util.Logger;

import javax.management.InstanceAlreadyExistsException;
import javax.management.MBeanServer;
import javax.management.ObjectName;
import java.lang.annotation.Annotation;
import java.lang.instrument.Instrumentation;
import java.lang.management.ManagementFactory;
import java.lang.reflect.Modifier;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.Callable;
import java.util.concurrent.locks.ReentrantLock;

/**
 * JMX implementation for configuration management.
 *
 * Provides runtime management capabilities for the instrumentation extension.
 * Allows reloading configuration, querying state, and controlling debug logging.
 */
public class ConfigManager implements ConfigManagerMBean {

    private static final String MBEAN_NAME = "com.otel.dynamic:type=ConfigManager";

    private final ConfigurationManager configManager;
    private final ReentrantLock reloadLock = new ReentrantLock();

    private static volatile ConfigManager instance;

    private ConfigurationWatcher watcher;
    private Thread mbeanRegistrationThread;
    private Thread initialRetransformThread;

    /**
     * Get the singleton instance of ConfigManager.
     */
    public static synchronized ConfigManager getInstance() {
        if (instance == null) {
            throw new IllegalStateException("ConfigManager not initialized. Call initialize() first.");
        }
        return instance;
    }

    private static final long MBEAN_REGISTRATION_DELAY_MS = 30_000;
    private static final long MBEAN_REGISTRATION_RETRY_MS = 10_000;
    private static final int MBEAN_REGISTRATION_MAX_RETRIES = 12;

    /**
     * Delays (ms from thread start) for catch-up retransforms. Needed because
     * ByteBuddy skips classes defined while already inside a transform — common for
     * Spring {@code @Service} implementations loaded during controller instrumentation.
     */
    private static final long[] INITIAL_RETRANSFORM_DELAYS_MS = {5_000L, 15_000L, 35_000L};

    /**
     * Initialize the ConfigManager with the required dependencies.
     * MBean registration is deferred to a background thread to avoid triggering
     * LogManager initialization during the OTel agent premain phase, which would
     * fail because JBoss LogManager is not yet on the classpath.
     */
    public static synchronized ConfigManager initialize(ConfigurationManager configManager) {
        if (instance == null) {
            instance = new ConfigManager(configManager);
            instance.deferMBeanRegistration();
            instance.deferInitialRetransform();
            instance.startWatcherIfEnabled(
                    ConfigurationWatcher.DEFAULT_DEBOUNCE_MS,
                    ConfigurationWatcher.DEFAULT_POLL_INTERVAL_MS);
        }
        return instance;
    }

    /**
     * Retransform classes that were skipped at first definition (ByteBuddy reentrancy)
     * or defined outside ClassFileTransformer hooks (e.g. some CGLIB proxies).
     */
    private void deferInitialRetransform() {
        Thread t = new Thread(() -> {
            long elapsed = 0L;
            for (long delay : INITIAL_RETRANSFORM_DELAYS_MS) {
                try {
                    Thread.sleep(Math.max(0L, delay - elapsed));
                    elapsed = delay;
                    retransformAllMatchingClasses();
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    Logger.warn("Initial retransform thread interrupted");
                    return;
                } catch (Exception e) {
                    Logger.error("Initial catch-up retransform failed", e);
                }
            }
        }, "DynamicInstrumentation-InitialRetransform");
        t.setDaemon(true);
        initialRetransformThread = t;
        t.start();
    }

    /**
     * Retransform every loaded, modifiable class that matches the current configuration
     * (package rules, explicit classes, or hierarchy under configured interfaces).
     */
    void retransformAllMatchingClasses() {
        reloadLock.lock();
        try {
            Instrumentation inst = InstrumentationAccessor.getInstrumentation();
            if (inst == null) {
                Logger.warn("Instrumentation instance not available - skipping catch-up retransform. "
                        + "Add this JAR as -javaagent for hot reload / catch-up support.");
                return;
            }

            ConfigurationManager.ConfigSnapshot snapshot = configManager.getCurrentConfig();
            if (snapshot == null || snapshot.getConfig() == null) {
                return;
            }

            Set<Class<?>> toRetransform = collectMatchingClasses(inst, snapshot, null);
            if (toRetransform.isEmpty()) {
                Logger.info("Catch-up retransform: no matching loaded classes");
                return;
            }

            try {
                List<String> names = new ArrayList<String>();
                for (Class<?> c : toRetransform) {
                    names.add(c.getName());
                }
                names.sort(String::compareTo);
                Logger.info("Catch-up retransform: " + toRetransform.size() + " classes: " + names);
                inst.retransformClasses(toRetransform.toArray(new Class<?>[0]));
                Logger.info("Catch-up retransform complete");
            } catch (Exception e) {
                Logger.error("Catch-up retransform failed", e);
            }
        } finally {
            reloadLock.unlock();
        }
    }

    /**
     * Runtime equivalent of GlobalTypeInstrumentation type matching for catch-up
     * and matcher-wide hot reload.
     */
    boolean matchesConfig(Class<?> clazz, ConfigurationManager.ConfigSnapshot snapshot) {
        if (clazz == null || snapshot == null || snapshot.getConfig() == null) {
            return false;
        }
        if (clazz.isInterface() || clazz.isAnnotation() || clazz.isArray() || clazz.isPrimitive()) {
            return false;
        }

        InstrumentationConfig config = snapshot.getConfig();
        String name = clazz.getName();

        if (Modifier.isAbstract(clazz.getModifiers()) && shouldSkipAbstract(clazz, snapshot)) {
            return false;
        }

        if (snapshot.hasConfigForClass(name)) {
            return true;
        }

        List<PackageConfig> packages = config.getPackages() != null
                ? config.getPackages()
                : Collections.<PackageConfig>emptyList();
        for (PackageConfig pkg : packages) {
            if (!ConfigurationManager.matchesPackage(name, pkg)) {
                continue;
            }
            List<String> annotations = pkg.getAnnotations();
            if (annotations == null || annotations.isEmpty()) {
                return true;
            }
            if (hasAnyAnnotationInHierarchy(clazz, annotations)) {
                return true;
            }
        }

        Set<String> configuredClasses = configuredClassNames(config);
        return implementsConfiguredType(clazz, configuredClasses, new HashSet<Class<?>>());
    }

    private boolean shouldSkipAbstract(Class<?> clazz, ConfigurationManager.ConfigSnapshot snapshot) {
        InstrumentationConfig config = snapshot.getConfig();
        if (config != null && Boolean.TRUE.equals(config.getConcreteOnly())) {
            return true;
        }
        if (config == null || config.getInstrumentations() == null) {
            return false;
        }
        for (MethodConfig mc : config.getInstrumentations()) {
            if (mc == null || mc.getMethodName() == null) {
                continue;
            }
            if (configManager.isConcreteOnlyForHierarchy(clazz, clazz.getName(), mc.getMethodName())) {
                return true;
            }
        }
        return configManager.isConcreteOnlyForHierarchy(clazz, clazz.getName(), "*");
    }

    private static Set<String> configuredClassNames(InstrumentationConfig config) {
        Set<String> names = new HashSet<String>();
        if (config == null || config.getInstrumentations() == null) {
            return names;
        }
        for (MethodConfig mc : config.getInstrumentations()) {
            if (mc != null && mc.getClassName() != null && !mc.getClassName().isEmpty()) {
                names.add(mc.getClassName());
            }
        }
        return names;
    }

    private boolean implementsConfiguredType(Class<?> clazz, Set<String> configuredClasses, Set<Class<?>> visited) {
        Class<?> current = clazz;
        while (current != null && current != Object.class) {
            if (current != clazz && configuredClasses.contains(current.getName())) {
                return true;
            }
            if (walkInterfaces(current, configuredClasses, visited)) {
                return true;
            }
            current = current.getSuperclass();
        }
        return false;
    }

    private boolean walkInterfaces(Class<?> type, Set<String> configuredClasses, Set<Class<?>> visited) {
        Class<?>[] interfaces;
        try {
            interfaces = type.getInterfaces();
        } catch (Throwable ignored) {
            return false;
        }
        for (int i = 0; i < interfaces.length; i++) {
            Class<?> iface = interfaces[i];
            if (iface == null || !visited.add(iface)) {
                continue;
            }
            if (configuredClasses.contains(iface.getName())) {
                return true;
            }
            if (walkInterfaces(iface, configuredClasses, visited)) {
                return true;
            }
        }
        return false;
    }

    private static boolean hasAnyAnnotationInHierarchy(Class<?> clazz, List<String> annotationNames) {
        Class<?> current = clazz;
        while (current != null && current != Object.class) {
            for (Annotation annotation : current.getAnnotations()) {
                String annName = annotation.annotationType().getName();
                for (String wanted : annotationNames) {
                    if (wanted.equals(annName)) {
                        return true;
                    }
                }
            }
            current = current.getSuperclass();
        }
        return false;
    }

    private Set<Class<?>> collectMatchingClasses(
            Instrumentation inst,
            ConfigurationManager.ConfigSnapshot first,
            ConfigurationManager.ConfigSnapshot second) {
        Set<Class<?>> toRetransform = new HashSet<Class<?>>();
        Class<?>[] loaded = inst.getAllLoadedClasses();
        if (loaded == null) {
            return toRetransform;
        }
        for (int i = 0; i < loaded.length; i++) {
            Class<?> clazz = loaded[i];
            if (clazz == null || !inst.isModifiableClass(clazz)) {
                continue;
            }
            if (clazz.isInterface() || clazz.isAnnotation() || clazz.isArray() || clazz.isPrimitive()) {
                continue;
            }
            if (matchesConfig(clazz, first) || (second != null && matchesConfig(clazz, second))) {
                toRetransform.add(clazz);
            }
        }
        return toRetransform;
    }

    /**
     * Schedule MBean registration on a daemon thread after a delay,
     * giving WildFly time to fully boot and set up its classloaders.
     */
    private void deferMBeanRegistration() {
        Thread registrationThread = new Thread(() -> {
            try {
                Logger.info("MBean registration deferred, waiting for server startup...");
                Thread.sleep(MBEAN_REGISTRATION_DELAY_MS);

                boolean registered = registerMBeanWithRetry(
                        MBEAN_REGISTRATION_MAX_RETRIES,
                        MBEAN_REGISTRATION_RETRY_MS,
                        new Callable<Void>() {
                            @Override
                            public Void call() throws Exception {
                                registerMBean();
                                return null;
                            }
                        });
                if (!registered) {
                    Logger.error("MBean registration failed after " + MBEAN_REGISTRATION_MAX_RETRIES + " attempts");
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                Logger.warn("MBean registration thread interrupted");
            }
        }, "DynamicInstrumentation-MBeanRegistration");
        registrationThread.setDaemon(true);
        mbeanRegistrationThread = registrationThread;
        registrationThread.start();
    }

    /**
     * Retry MBean registration until success or {@code maxRetries} is exhausted.
     * Package-private so tests can exercise the loop with millisecond delays.
     *
     * @return {@code true} if an attempt succeeded
     */
    boolean registerMBeanWithRetry(int maxRetries, long retryDelayMs, Callable<Void> registerAttempt) {
        int retries = maxRetries > 0 ? maxRetries : 1;
        for (int attempt = 1; attempt <= retries; attempt++) {
            try {
                registerAttempt.call();
                return true;
            } catch (Exception e) {
                Logger.warn("MBean registration attempt " + attempt + " failed: " + e.getMessage());
                if (attempt < retries) {
                    try {
                        Thread.sleep(Math.max(0L, retryDelayMs));
                    } catch (InterruptedException interrupted) {
                        Thread.currentThread().interrupt();
                        Logger.warn("MBean registration retry interrupted");
                        return false;
                    }
                }
            }
        }
        return false;
    }

    /**
     * Start {@link ConfigurationWatcher} when the opt-in flag is set.
     * Package-private so tests can use a short poll interval.
     */
    void startWatcherIfEnabled(long debounceMs, long pollIntervalMs) {
        boolean watchEnabled = Boolean.getBoolean("otel.dynamic.watch.enabled")
                || "true".equalsIgnoreCase(System.getenv("OTEL_DYNAMIC_WATCH_ENABLED"));
        if (!watchEnabled) {
            return;
        }
        String path = configManager.getConfigFilePath();
        if (path == null) {
            return;
        }
        stopWatcher();
        watcher = new ConfigurationWatcher(path, new Runnable() {
            @Override
            public void run() {
                reloadConfiguration();
            }
        }, debounceMs, pollIntervalMs);
        watcher.start();
    }

    boolean isWatcherRunning() {
        return watcher != null && watcher.isRunning();
    }

    private void stopWatcher() {
        if (watcher != null) {
            watcher.stop();
            watcher = null;
        }
    }

    /**
     * Private constructor.
     */
    private ConfigManager(ConfigurationManager configManager) {
        this.configManager = configManager;
    }

    /**
     * Register this MBean with the platform MBean server.
     * {@link InstanceAlreadyExistsException} (or an already registered name) is
     * treated as success; any other failure is rethrown so the retry loop can run.
     */
    void registerMBean() throws Exception {
        MBeanServer mbs = ManagementFactory.getPlatformMBeanServer();
        ObjectName name = new ObjectName(MBEAN_NAME);

        if (mbs.isRegistered(name)) {
            Logger.warn("ConfigManager MBean already registered");
            return;
        }

        try {
            mbs.registerMBean(this, name);
            Logger.info("ConfigManager MBean registered: " + MBEAN_NAME);
        } catch (InstanceAlreadyExistsException e) {
            Logger.warn("ConfigManager MBean already exists, skipping registration");
        }
    }

    /**
     * Unregister this MBean from the platform MBean server.
     */
    private void unregisterMBean() {
        try {
            MBeanServer mbs = ManagementFactory.getPlatformMBeanServer();
            ObjectName name = new ObjectName(MBEAN_NAME);

            if (mbs.isRegistered(name)) {
                mbs.unregisterMBean(name);
                Logger.info("ConfigManager MBean unregistered");
            }

        } catch (Exception e) {
            Logger.error("Failed to unregister ConfigManager MBean", e);
        }
    }

    @Override
    public boolean reloadConfiguration() {
        reloadLock.lock();
        try {
            Logger.info("Configuration reload requested via JMX");

            ConfigurationManager.ConfigSnapshot oldSnapshot = configManager.getCurrentConfig();
            Map<String, String> oldChecksums = DynamicInstrumentationConfig.getAllChecksums();
            String oldMetaChecksum = DynamicInstrumentationConfig.getMetaChecksum();

            boolean loaded = configManager.reloadConfiguration();
            if (!loaded) {
                Logger.error("Configuration reload failed; keeping last good configuration and registry");
                return false;
            }

            RegistryPopulator.populate(configManager.getConfig());

            String newMetaChecksum = DynamicInstrumentationConfig.getMetaChecksum();
            Map<String, String> newChecksums = DynamicInstrumentationConfig.getAllChecksums();

            Instrumentation inst = InstrumentationAccessor.getInstrumentation();
            if (inst == null) {
                Logger.warn("Instrumentation instance not available - cannot retransform classes. "
                        + "Make sure the agent is configured as a javaagent.");
                return false;
            }

            ConfigurationManager.ConfigSnapshot newSnapshot = configManager.getCurrentConfig();
            try {
                if (!Objects.equals(oldMetaChecksum, newMetaChecksum)) {
                    retransformMatchingOldOrNew(inst, oldSnapshot, newSnapshot);
                } else {
                    retransformClassesIncremental(inst, oldChecksums, newChecksums);
                }
                return true;
            } catch (Exception e) {
                Logger.error("Failed to retransform classes after configuration reload", e);
                return false;
            }
        } catch (Exception e) {
            Logger.error("Failed to reload configuration via JMX", e);
            return false;
        } finally {
            reloadLock.unlock();
        }
    }

    private void retransformMatchingOldOrNew(
            Instrumentation inst,
            ConfigurationManager.ConfigSnapshot oldSnapshot,
            ConfigurationManager.ConfigSnapshot newSnapshot) throws Exception {
        Set<Class<?>> toRetransform = collectMatchingClasses(inst, oldSnapshot, newSnapshot);
        if (toRetransform.isEmpty()) {
            Logger.info("Matcher-wide reload: no matching loaded classes");
            return;
        }
        Logger.info("Matcher-wide reload: retransforming " + toRetransform.size() + " classes");
        inst.retransformClasses(toRetransform.toArray(new Class<?>[0]));
        Logger.info("Matcher-wide retransformation complete");
    }

    /**
     * Perform incremental retransformation by comparing old and new checksums.
     * Only classes affected by configuration changes are retransformed.
     */
    private void retransformClassesIncremental(
            Instrumentation inst,
            Map<String, String> oldChecksums,
            Map<String, String> newChecksums) throws Exception {
        InstrumentationDiff diff = InstrumentationDiff.compute(oldChecksums, newChecksums);

        Logger.info("Instrumentation diff: added/changed=" + diff.getAddedOrChanged().size()
                + ", removed=" + diff.getRemoved().size()
                + ", unchanged=" + diff.getUnchanged().size());

        if (!diff.hasChanges()) {
            Logger.info("No configuration changes detected - skipping retransformation");
            return;
        }

        Set<String> affected = diff.getAffected();
        Logger.info("Retransforming classes affected by " + affected.size() + " configuration changes...");

        Class<?>[] loadedClasses = inst.getAllLoadedClasses();
        Set<Class<?>> classesToRetransform = new HashSet<Class<?>>();

        Set<String> affectedClassNames = new HashSet<String>();
        for (String classMethod : affected) {
            int hashIndex = classMethod.indexOf('#');
            if (hashIndex > 0) {
                affectedClassNames.add(classMethod.substring(0, hashIndex));
            }
        }

        if (loadedClasses != null) {
            for (int i = 0; i < loadedClasses.length; i++) {
                Class<?> clazz = loadedClasses[i];
                if (clazz == null || !inst.isModifiableClass(clazz)) {
                    continue;
                }
                if (clazz.isInterface() || clazz.isAnnotation() || clazz.isArray() || clazz.isPrimitive()) {
                    continue;
                }

                String className = clazz.getName();
                if (affectedClassNames.contains(className) || isClassAffectedByDiff(clazz, affectedClassNames)) {
                    classesToRetransform.add(clazz);
                }
            }
        }

        if (!classesToRetransform.isEmpty()) {
            Logger.info("Retransforming " + classesToRetransform.size() + " classes (incremental)...");
            inst.retransformClasses(classesToRetransform.toArray(new Class<?>[0]));
            Logger.info("Incremental retransformation complete");
        } else {
            Logger.info("No matching loaded classes found for affected configurations");
        }
    }

    /**
     * Check if a class is affected by the diff through its hierarchy (interfaces/superclasses).
     * Superinterfaces are walked recursively.
     */
    private boolean isClassAffectedByDiff(Class<?> clazz, Set<String> affectedClassNames) {
        Set<Class<?>> visited = new HashSet<Class<?>>();
        Class<?> current = clazz;
        while (current != null && current != Object.class) {
            if (current != clazz && affectedClassNames.contains(current.getName())) {
                return true;
            }
            if (hierarchyContainsAffected(current, affectedClassNames, visited)) {
                return true;
            }
            current = current.getSuperclass();
        }
        return false;
    }

    private boolean hierarchyContainsAffected(
            Class<?> type, Set<String> affectedClassNames, Set<Class<?>> visited) {
        Class<?>[] interfaces;
        try {
            interfaces = type.getInterfaces();
        } catch (Throwable ignored) {
            return false;
        }
        for (int i = 0; i < interfaces.length; i++) {
            Class<?> iface = interfaces[i];
            if (iface == null || !visited.add(iface)) {
                continue;
            }
            if (affectedClassNames.contains(iface.getName())) {
                return true;
            }
            if (hierarchyContainsAffected(iface, affectedClassNames, visited)) {
                return true;
            }
        }
        return false;
    }

    @Override
    public String getConfigFilePath() {
        return configManager.getConfigFilePath();
    }

    @Override
    public int getInstrumentationCount() {
        InstrumentationConfig config = configManager.getConfig();
        return config != null ? config.size() : 0;
    }

    @Override
    public void setDebugEnabled(boolean enabled) {
        Logger.info("Debug logging " + (enabled ? "enabled" : "disabled") + " via JMX");
        Logger.setDebugEnabled(enabled);
    }

    @Override
    public boolean isDebugEnabled() {
        return Logger.isDebugEnabled();
    }

    @Override
    public int getInstrumentedClassCount() {
        InstrumentationConfig config = configManager.getConfig();
        if (config == null || config.getInstrumentations() == null) {
            return 0;
        }
        Set<String> classNames = new HashSet<String>();
        for (MethodConfig mc : config.getInstrumentations()) {
            if (mc == null) {
                continue;
            }
            String className = mc.getClassName();
            if (className != null && !className.isEmpty()) {
                classNames.add(className);
            }
        }
        return classNames.size();
    }

    /**
     * Shutdown the ConfigManager and unregister the MBean.
     */
    public static synchronized void shutdown() {
        if (instance != null) {
            instance.stopWatcher();
            instance.interruptBackgroundThreads();
            instance.unregisterMBean();
            instance = null;
        }
    }

    private void interruptBackgroundThreads() {
        if (mbeanRegistrationThread != null) {
            mbeanRegistrationThread.interrupt();
            mbeanRegistrationThread = null;
        }
        if (initialRetransformThread != null) {
            initialRetransformThread.interrupt();
            initialRetransformThread = null;
        }
    }
}
