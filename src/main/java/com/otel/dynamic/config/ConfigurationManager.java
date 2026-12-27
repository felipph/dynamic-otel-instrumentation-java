package com.otel.dynamic.config;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.otel.dynamic.config.model.AttributeDefinition;
import com.otel.dynamic.config.model.InstrumentationConfig;
import com.otel.dynamic.config.model.MethodConfig;
import com.otel.dynamic.config.model.PackageConfig;
import com.otel.dynamic.config.model.ReturnValueAttribute;
import com.otel.dynamic.util.Logger;

import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Manages the loading, parsing, and access to instrumentation configuration.
 *
 * This class is thread-safe and provides atomic reloads without blocking reads.
 * Configuration is stored as an immutable snapshot for thread-safe access.
 */
public class ConfigurationManager {

    private static final String DEFAULT_CONFIG_PATH = "/opt/otel/config/instrumentation.json";
    private static final String ENV_CONFIG_PATH = "INSTRUMENTATION_CONFIG_PATH";

    private static volatile ConfigurationManager instance;

    private final ObjectMapper objectMapper;
    private final AtomicReference<ConfigSnapshot> currentConfig;
    private final String configFilePath;

    // Configuration change listeners
    private final java.util.List<ConfigurationChangeListener> listeners;

    /**
     * Private constructor for singleton pattern
     */
    private ConfigurationManager(String configFilePath) {
        this.objectMapper = new ObjectMapper();
        // Ignore unknown properties for forward compatibility
        this.objectMapper.configure(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES, false);
        this.currentConfig = new AtomicReference<ConfigSnapshot>();
        this.configFilePath = configFilePath != null ? configFilePath : getConfigPathFromEnv();
        this.listeners = new java.util.concurrent.CopyOnWriteArrayList<ConfigurationChangeListener>();

        // Load initial configuration
        loadConfiguration();
    }

    /**
     * Get the singleton instance of ConfigurationManager
     */
    public static synchronized ConfigurationManager getInstance() {
        if (instance == null) {
            instance = new ConfigurationManager(null);
        }
        return instance;
    }

    /**
     * Initialize the singleton with a specific config file path
     */
    public static synchronized ConfigurationManager initialize(String configFilePath) {
        if (instance == null) {
            instance = new ConfigurationManager(configFilePath);
        }
        return instance;
    }

    /**
     * Reset the singleton instance (primarily for testing)
     */
    public static synchronized void reset() {
        instance = null;
    }

    /**
     * Get config file path from environment variable or use default
     */
    private String getConfigPathFromEnv() {
        String path = System.getenv(ENV_CONFIG_PATH);
        return path != null ? path : DEFAULT_CONFIG_PATH;
    }

    /**
     * Load configuration from the configured file path
     */
    public void loadConfiguration() {
        loadConfiguration(configFilePath);
    }

    /**
     * Load configuration from a specific file path.
     * On the initial load, a missing or unreadable file yields an empty configuration.
     * After a configuration is already active, a failed load keeps the last good snapshot.
     */
    public void loadConfiguration(String path) {
        boolean initialLoad = currentConfig.get() == null;
        try {
            Logger.info("Loading configuration from: " + path);

            if (path == null) {
                handleLoadFailure(initialLoad, "Configuration path is null", null);
                return;
            }

            File configFile = new File(path);
            if (!configFile.exists() || !configFile.isFile()) {
                if (initialLoad) {
                    Logger.warn("Configuration file not found: " + path + ". Using empty configuration.");
                    updateConfig(new InstrumentationConfig());
                } else {
                    Logger.error("Configuration file not found or is not a file: " + path
                            + ". Keeping last good configuration.");
                }
                return;
            }

            InstrumentationConfig config = objectMapper.readValue(configFile, InstrumentationConfig.class);
            if (config == null) {
                handleLoadFailure(initialLoad, "Configuration parsed as null from: " + path, null);
                return;
            }
            updateConfig(config);

            InstrumentationConfig loaded = getConfig();
            int instCount = loaded.getInstrumentations() != null ? loaded.getInstrumentations().size() : 0;
            int pkgCount = loaded.getPackages() != null ? loaded.getPackages().size() : 0;
            Logger.info("Configuration loaded successfully. Instrumentations: " + instCount + ", Packages: " + pkgCount);

        } catch (IOException e) {
            handleLoadFailure(initialLoad, "Failed to load configuration from: " + path, e);
        } catch (RuntimeException e) {
            handleLoadFailure(initialLoad, "Failed to load configuration from: " + path, e);
        }
    }

    /**
     * Load configuration from an InputStream.
     * Failed loads after a configuration is already active keep the last good snapshot.
     */
    public void loadConfiguration(InputStream inputStream) {
        boolean initialLoad = currentConfig.get() == null;
        try {
            if (inputStream == null) {
                handleLoadFailure(initialLoad, "Configuration input stream is null", null);
                return;
            }
            InstrumentationConfig config = objectMapper.readValue(inputStream, InstrumentationConfig.class);
            if (config == null) {
                handleLoadFailure(initialLoad, "Configuration parsed as null from input stream", null);
                return;
            }
            updateConfig(config);
            Logger.info("Configuration loaded from input stream. Instrumentations defined: " + getConfig().size());
        } catch (IOException e) {
            handleLoadFailure(initialLoad, "Failed to load configuration from input stream", e);
        } catch (RuntimeException e) {
            handleLoadFailure(initialLoad, "Failed to load configuration from input stream", e);
        }
    }

    /**
     * Reload configuration from the configured file path.
     *
     * @return {@code true} if the new configuration was applied; {@code false} if the
     *         last good configuration was preserved
     */
    public boolean reloadConfiguration() {
        return reloadConfiguration(configFilePath);
    }

    /**
     * Reload configuration from a specific file path.
     * Never replaces the current configuration when the file is missing or invalid.
     *
     * @return {@code true} if the new configuration was applied; {@code false} otherwise
     */
    public boolean reloadConfiguration(String path) {
        try {
            if (path == null) {
                Logger.error("Cannot reload configuration: path is null. Keeping last good configuration.");
                return false;
            }

            File file = new File(path);
            if (!file.exists() || !file.isFile()) {
                Logger.error("Cannot reload configuration: file not found or is not a file: " + path
                        + ". Keeping last good configuration.");
                return false;
            }

            InstrumentationConfig config = objectMapper.readValue(file, InstrumentationConfig.class);
            if (config == null) {
                Logger.error("Cannot reload configuration: parsed config is null from " + path
                        + ". Keeping last good configuration.");
                return false;
            }

            updateConfig(config);
            Logger.info("Configuration reloaded successfully from: " + path);
            return true;
        } catch (IOException e) {
            Logger.error("Failed to reload configuration from: " + path
                    + ". Keeping last good configuration.", e);
            return false;
        } catch (RuntimeException e) {
            Logger.error("Failed to reload configuration from: " + path
                    + ". Keeping last good configuration.", e);
            return false;
        }
    }

    /**
     * Reload configuration from an InputStream.
     * Never replaces the current configuration when the stream is missing or invalid.
     *
     * @return {@code true} if the new configuration was applied; {@code false} otherwise
     */
    public boolean reloadConfiguration(InputStream inputStream) {
        try {
            if (inputStream == null) {
                Logger.error("Cannot reload configuration: input stream is null. Keeping last good configuration.");
                return false;
            }

            InstrumentationConfig config = objectMapper.readValue(inputStream, InstrumentationConfig.class);
            if (config == null) {
                Logger.error("Cannot reload configuration: parsed config is null from input stream. "
                        + "Keeping last good configuration.");
                return false;
            }

            updateConfig(config);
            Logger.info("Configuration reloaded successfully from input stream.");
            return true;
        } catch (IOException e) {
            Logger.error("Failed to reload configuration from input stream. Keeping last good configuration.", e);
            return false;
        } catch (RuntimeException e) {
            Logger.error("Failed to reload configuration from input stream. Keeping last good configuration.", e);
            return false;
        }
    }

    private void handleLoadFailure(boolean initialLoad, String message, Throwable error) {
        if (error != null) {
            Logger.error(message, error);
        } else if (initialLoad) {
            Logger.warn(message);
        } else {
            Logger.error(message);
        }

        if (initialLoad) {
            Logger.warn("Using empty configuration due to load failure.");
            updateConfig(new InstrumentationConfig());
        } else {
            Logger.error("Keeping last good configuration due to load failure.");
        }
    }

    /**
     * Update the current configuration atomically and notify listeners
     */
    private void updateConfig(InstrumentationConfig newConfig) {
        ConfigSnapshot newSnapshot = new ConfigSnapshot(newConfig);
        currentConfig.set(newSnapshot);

        InstrumentationConfig published = newSnapshot.getConfig();
        // Notify listeners of configuration change
        for (ConfigurationChangeListener listener : listeners) {
            try {
                listener.onConfigurationChanged(published);
            } catch (Exception e) {
                Logger.error("Error notifying configuration listener", e);
            }
        }
    }

    /**
     * Get the current configuration snapshot
     */
    public ConfigSnapshot getCurrentConfig() {
        return currentConfig.get();
    }

    /**
     * Get the instrumentation config (for backward compatibility)
     */
    public InstrumentationConfig getConfig() {
        ConfigSnapshot snapshot = currentConfig.get();
        return snapshot != null ? snapshot.getConfig() : new InstrumentationConfig();
    }

    /**
     * Find configuration for a specific method
     */
    public MethodConfig getConfigFor(Method method) {
        ConfigSnapshot snapshot = currentConfig.get();
        if (snapshot == null) {
            return null;
        }

        String className = method.getDeclaringClass().getName();
        String methodName = method.getName();
        return snapshot.getConfigFor(className, methodName);
    }

    /**
     * Find configuration for a specific class and method name
     */
    public MethodConfig getConfigFor(String className, String methodName) {
        ConfigSnapshot snapshot = currentConfig.get();
        if (snapshot == null) {
            return null;
        }

        return snapshot.getConfigFor(className, methodName);
    }

    /**
     * Add a configuration change listener
     */
    public void addListener(ConfigurationChangeListener listener) {
        if (listener != null) {
            listeners.add(listener);
        }
    }

    /**
     * Remove a configuration change listener
     */
    public void removeListener(ConfigurationChangeListener listener) {
        listeners.remove(listener);
    }

    /**
     * Get the configuration file path
     */
    public String getConfigFilePath() {
        return configFilePath;
    }

    /**
     * Null-safe package matcher shared by class and method instrumentation checks.
     *
     * @param className fully qualified class name
     * @param pkg       package configuration to test
     * @return {@code true} if {@code className} belongs to the configured package
     */
    public static boolean matchesPackage(String className, PackageConfig pkg) {
        if (className == null || pkg == null) {
            return false;
        }
        String packageName = pkg.getPackageName();
        if (packageName == null || packageName.trim().isEmpty()) {
            return false;
        }
        if (!className.startsWith(packageName + ".")) {
            return false;
        }
        if (pkg.isRecursive()) {
            return true;
        }
        String remainder = className.substring(packageName.length() + 1);
        return !remainder.contains(".");
    }

    /**
     * Check if a class should be instrumented (either explicitly or via package config)
     */
    public boolean isClassInstrumented(String className) {
        ConfigSnapshot snapshot = currentConfig.get();
        if (snapshot == null) return false;

        // Check exact class match
        if (snapshot.hasConfigForClass(className)) {
            return true;
        }

        if (snapshot.getConfig().getPackages() != null) {
            for (PackageConfig pkg : snapshot.getConfig().getPackages()) {
                if (matchesPackage(className, pkg)) {
                    return true;
                }
            }
        }
        return false;
    }

    /**
     * Check if a class has an explicit configuration (not from package matching).
     * Use this to distinguish explicit class configs from package-based configs.
     */
    public boolean hasExplicitClassConfig(String className) {
        ConfigSnapshot snapshot = currentConfig.get();
        if (snapshot == null) return false;
        return snapshot.hasConfigForClass(className);
    }

    /**
     * Find the package configuration that matches this class (if any).
     * Returns null if no package config matches.
     */
    public PackageConfig getMatchingPackageConfig(String className) {
        ConfigSnapshot snapshot = currentConfig.get();
        if (snapshot == null) return null;

        if (snapshot.getConfig().getPackages() != null) {
            for (PackageConfig pkg : snapshot.getConfig().getPackages()) {
                if (matchesPackage(className, pkg)) {
                    return pkg;
                }
            }
        }
        return null;
    }

    /**
     * Check if a method should be instrumented
     */
    public boolean isMethodInstrumented(String className, String methodName) {
        ConfigSnapshot snapshot = currentConfig.get();
        if (snapshot == null) return false;

        // Check explicit method config
        if (snapshot.getConfigFor(className, methodName) != null) {
            return true;
        }

        // Check package config (implies all public/protected/package-private methods)
        if (snapshot.getConfig().getPackages() != null) {
            for (PackageConfig pkg : snapshot.getConfig().getPackages()) {
                if (matchesPackage(className, pkg)) {
                    // For package instrumentation, we usually want to exclude some methods (like constructors, synthetic)
                    // But the matcher caller (ByteBuddy) will ask "is this method instrumented?"
                    // The actual exclusion logic (no constructors, etc) is usually in the matcher construction.
                    // Here we just say "yes, this method falls under the scope".
                    // The caller should apply additional filtering (like isConstructor).
                    return true;
                }
            }
        }
        return false;
    }

    /**
     * Check if concreteOnly is enabled for a specific class and method.
     * Precedence: method-level > global > false (default)
     *
     * This is used to determine if abstract classes should be skipped
     * when instrumenting via interface-based configuration.
     *
     * @param className the class name (can be an interface or concrete class)
     * @param methodName the method name
     * @return true if only concrete classes should be instrumented
     */
    public boolean isConcreteOnly(String className, String methodName) {
        ConfigSnapshot snapshot = currentConfig.get();
        if (snapshot == null) return false;

        // 1. Check method-level configuration first
        MethodConfig methodConfig = snapshot.getConfigFor(className, methodName);
        if (methodConfig != null && methodConfig.getConcreteOnly() != null) {
            return methodConfig.getConcreteOnly();
        }

        // 2. Check global configuration
        if (snapshot.getConfig().getConcreteOnly() != null) {
            return snapshot.getConfig().getConcreteOnly();
        }

        // 3. Default: false
        return false;
    }

    /**
     * Check if concreteOnly is enabled for any method in the hierarchy.
     * This walks the class hierarchy to find if any interface or superclass
     * has concreteOnly enabled.
     *
     * @param className the runtime class name
     * @param methodName the method name
     * @return true if concreteOnly is enabled anywhere in the hierarchy
     */
    public boolean isConcreteOnlyForHierarchy(String className, String methodName) {
        return isConcreteOnlyForHierarchy(null, className, methodName);
    }

    /**
     * Check if concreteOnly is enabled for any type in the runtime class hierarchy.
     * When {@code runtimeClass} is provided it is used directly, avoiding
     * {@code Class.forName} with the thread context classloader.
     *
     * Superinterfaces are walked recursively so a rule on {@code A} is found when
     * {@code class C implements B} and {@code interface B extends A}.
     *
     * @param runtimeClass     optional already-loaded runtime class
     * @param runtimeClassName runtime class name used when {@code runtimeClass} is null
     * @param methodName       the method name
     * @return true if concreteOnly is enabled anywhere in the hierarchy
     */
    public boolean isConcreteOnlyForHierarchy(Class<?> runtimeClass, String runtimeClassName, String methodName) {
        ConfigSnapshot snapshot = currentConfig.get();
        if (snapshot == null) return false;

        String className = runtimeClassName;
        if (className == null && runtimeClass != null) {
            className = runtimeClass.getName();
        }

        if (className != null && isConcreteOnly(className, methodName)) {
            return true;
        }
        if (runtimeClass != null && runtimeClassName != null
                && !runtimeClass.getName().equals(runtimeClassName)
                && isConcreteOnly(runtimeClass.getName(), methodName)) {
            return true;
        }

        try {
            Class<?> clazz = runtimeClass;
            if (clazz == null) {
                if (className == null) {
                    return false;
                }
                clazz = Class.forName(className, false, Thread.currentThread().getContextClassLoader());
            }

            Set<Class<?>> visited = new HashSet<Class<?>>();
            return walkHierarchyForConcreteOnly(clazz, methodName, visited);
        } catch (Throwable ignored) {
            // If the class cannot be loaded or inspected, fall through
        }

        return false;
    }

    private boolean walkHierarchyForConcreteOnly(Class<?> clazz, String methodName, Set<Class<?>> visited) {
        if (clazz == null || clazz == Object.class || !visited.add(clazz)) {
            return false;
        }

        if (isConcreteOnly(clazz.getName(), methodName)) {
            return true;
        }

        Class<?>[] interfaces;
        try {
            interfaces = clazz.getInterfaces();
        } catch (Throwable ignored) {
            interfaces = new Class<?>[0];
        }
        for (Class<?> iface : interfaces) {
            if (walkHierarchyForConcreteOnly(iface, methodName, visited)) {
                return true;
            }
        }

        Class<?> superClass;
        try {
            superClass = clazz.getSuperclass();
        } catch (Throwable ignored) {
            superClass = null;
        }
        return walkHierarchyForConcreteOnly(superClass, methodName, visited);
    }

    /**
     * Immutable snapshot of the configuration for thread-safe access
     */
    public static class ConfigSnapshot {
        private final InstrumentationConfig config;
        private final Map<String, MethodConfig> methodConfigMap;
        private final java.util.Set<String> configuredClasses;

        public ConfigSnapshot(InstrumentationConfig config) {
            this.methodConfigMap = new ConcurrentHashMap<String, MethodConfig>();
            this.configuredClasses = ConcurrentHashMap.newKeySet();
            this.config = sanitizeAndFreeze(config);

            // Build lookup map for fast access
            if (this.config.getInstrumentations() != null) {
                for (MethodConfig methodConfig : this.config.getInstrumentations()) {
                    String key = buildKey(methodConfig.getClassName(), methodConfig.getMethodName());
                    methodConfigMap.put(key, methodConfig);
                    configuredClasses.add(methodConfig.getClassName());
                }
            }
        }

        public boolean hasConfigForClass(String className) {
            return className != null && configuredClasses.contains(className);
        }

        public InstrumentationConfig getConfig() {
            return config;
        }

        public MethodConfig getConfigFor(String className, String methodName) {
            String key = buildKey(className, methodName);
            return methodConfigMap.get(key);
        }

        private String buildKey(String className, String methodName) {
            return className + "." + methodName;
        }
    }

    /**
     * Validate, copy and freeze a configuration so the snapshot cannot be mutated
     * through the lists returned by getters. Newly created instances used by
     * Jackson or callers remain mutable until they are snapshotted.
     */
    static InstrumentationConfig sanitizeAndFreeze(InstrumentationConfig source) {
        InstrumentationConfig sanitized = new InstrumentationConfig();
        if (source == null) {
            freezeConfig(sanitized);
            return sanitized;
        }

        sanitized.setConcreteOnly(source.getConcreteOnly());

        LinkedHashMap<String, MethodConfig> uniqueMethods = new LinkedHashMap<String, MethodConfig>();
        List<MethodConfig> rawMethods = source.getInstrumentations();
        if (rawMethods != null) {
            for (int i = 0; i < rawMethods.size(); i++) {
                MethodConfig methodConfig = rawMethods.get(i);
                if (methodConfig == null) {
                    Logger.warn("Skipping invalid instrumentation rule at index " + i + ": MethodConfig is null");
                    continue;
                }
                String className = methodConfig.getClassName();
                String methodName = methodConfig.getMethodName();
                if (className == null || className.trim().isEmpty()) {
                    Logger.warn("Skipping invalid instrumentation rule at index " + i
                            + ": className is null or empty");
                    continue;
                }
                if (methodName == null || methodName.trim().isEmpty()) {
                    Logger.warn("Skipping invalid instrumentation rule at index " + i
                            + ": methodName is null or empty for class " + className);
                    continue;
                }

                MethodConfig sanitizedMethod = sanitizeMethodConfig(methodConfig);
                String duplicateKey = className + "#" + methodName;
                if (uniqueMethods.containsKey(duplicateKey)) {
                    Logger.warn("Duplicate instrumentation rule for " + duplicateKey
                            + "; keeping the last occurrence");
                }
                uniqueMethods.put(duplicateKey, sanitizedMethod);
            }
        }
        sanitized.setInstrumentations(new ArrayList<MethodConfig>(uniqueMethods.values()));

        List<PackageConfig> sanitizedPackages = new ArrayList<PackageConfig>();
        List<PackageConfig> rawPackages = source.getPackages();
        if (rawPackages != null) {
            for (int i = 0; i < rawPackages.size(); i++) {
                PackageConfig pkg = rawPackages.get(i);
                if (pkg == null) {
                    Logger.warn("Skipping invalid package configuration at index " + i + ": PackageConfig is null");
                    continue;
                }
                String packageName = pkg.getPackageName();
                if (packageName == null || packageName.trim().isEmpty()) {
                    Logger.warn("Skipping invalid package configuration at index " + i
                            + ": packageName is null or empty");
                    continue;
                }
                sanitizedPackages.add(sanitizePackageConfig(pkg));
            }
        }
        sanitized.setPackages(sanitizedPackages);

        freezeConfig(sanitized);
        return sanitized;
    }

    private static MethodConfig sanitizeMethodConfig(MethodConfig source) {
        MethodConfig copy = new MethodConfig();
        copy.setClassName(source.getClassName());
        copy.setMethodName(source.getMethodName());
        copy.setConcreteOnly(source.getConcreteOnly());

        List<AttributeDefinition> attributes = new ArrayList<AttributeDefinition>();
        if (source.getAttributes() != null) {
            for (int i = 0; i < source.getAttributes().size(); i++) {
                AttributeDefinition attribute = source.getAttributes().get(i);
                if (attribute == null) {
                    Logger.warn("Skipping null AttributeDefinition for "
                            + source.getClassName() + "#" + source.getMethodName()
                            + " at index " + i);
                    continue;
                }
                if (attribute.getArgIndex() < 0) {
                    Logger.warn("Skipping AttributeDefinition with argIndex < 0 for "
                            + source.getClassName() + "#" + source.getMethodName()
                            + " at index " + i + " (argIndex=" + attribute.getArgIndex() + ")");
                    continue;
                }
                String attributeName = attribute.getAttributeName();
                if (attributeName == null || attributeName.trim().isEmpty()) {
                    Logger.warn("Skipping AttributeDefinition with null or empty attributeName for "
                            + source.getClassName() + "#" + source.getMethodName()
                            + " at index " + i);
                    continue;
                }
                attributes.add(new AttributeDefinition(
                        attribute.getArgIndex(), attribute.getMethodCall(), attribute.getAttributeName()));
            }
        }
        copy.setAttributes(attributes);

        List<ReturnValueAttribute> returnValueAttributes = new ArrayList<ReturnValueAttribute>();
        if (source.getReturnValueAttributes() != null) {
            for (int i = 0; i < source.getReturnValueAttributes().size(); i++) {
                ReturnValueAttribute attribute = source.getReturnValueAttributes().get(i);
                if (attribute == null) {
                    Logger.warn("Skipping null ReturnValueAttribute for "
                            + source.getClassName() + "#" + source.getMethodName()
                            + " at index " + i);
                    continue;
                }
                String attributeName = attribute.getAttributeName();
                if (attributeName == null || attributeName.trim().isEmpty()) {
                    Logger.warn("Skipping ReturnValueAttribute with null or empty attributeName for "
                            + source.getClassName() + "#" + source.getMethodName()
                            + " at index " + i);
                    continue;
                }
                returnValueAttributes.add(new ReturnValueAttribute(
                        attribute.getMethodCall(), attribute.getAttributeName()));
            }
        }
        copy.setReturnValueAttributes(returnValueAttributes);
        return copy;
    }

    private static PackageConfig sanitizePackageConfig(PackageConfig source) {
        PackageConfig copy = new PackageConfig();
        copy.setPackageName(source.getPackageName());
        copy.setRecursive(source.isRecursive());
        copy.setPublicOnly(source.getPublicOnly());

        List<String> annotations = new ArrayList<String>();
        if (source.getAnnotations() != null) {
            for (int i = 0; i < source.getAnnotations().size(); i++) {
                String annotation = source.getAnnotations().get(i);
                if (annotation == null || annotation.trim().isEmpty()) {
                    Logger.warn("Skipping null or empty annotation in package "
                            + source.getPackageName() + " at index " + i);
                    continue;
                }
                annotations.add(annotation);
            }
        }
        copy.setAnnotations(annotations);
        return copy;
    }

    private static void freezeConfig(InstrumentationConfig config) {
        List<MethodConfig> methods = config.getInstrumentations() != null
                ? config.getInstrumentations()
                : new ArrayList<MethodConfig>();
        for (MethodConfig methodConfig : methods) {
            if (methodConfig == null) {
                continue;
            }
            List<AttributeDefinition> attributes = methodConfig.getAttributes() != null
                    ? methodConfig.getAttributes()
                    : new ArrayList<AttributeDefinition>();
            methodConfig.setAttributes(Collections.unmodifiableList(new ArrayList<AttributeDefinition>(attributes)));

            List<ReturnValueAttribute> returnValueAttributes = methodConfig.getReturnValueAttributes() != null
                    ? methodConfig.getReturnValueAttributes()
                    : new ArrayList<ReturnValueAttribute>();
            methodConfig.setReturnValueAttributes(
                    Collections.unmodifiableList(new ArrayList<ReturnValueAttribute>(returnValueAttributes)));
        }
        config.setInstrumentations(Collections.unmodifiableList(new ArrayList<MethodConfig>(methods)));

        List<PackageConfig> packages = config.getPackages() != null
                ? config.getPackages()
                : new ArrayList<PackageConfig>();
        for (PackageConfig pkg : packages) {
            if (pkg == null) {
                continue;
            }
            List<String> annotations = pkg.getAnnotations() != null
                    ? pkg.getAnnotations()
                    : new ArrayList<String>();
            pkg.setAnnotations(Collections.unmodifiableList(new ArrayList<String>(annotations)));
        }
        config.setPackages(Collections.unmodifiableList(new ArrayList<PackageConfig>(packages)));
    }

    /**
     * Interface for configuration change listeners
     */
    public interface ConfigurationChangeListener {
        void onConfigurationChanged(InstrumentationConfig newConfig);
    }
}
