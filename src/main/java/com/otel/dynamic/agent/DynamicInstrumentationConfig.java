package com.otel.dynamic.agent;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Static registry that holds attribute extraction rules for instrumented methods.
 *
 * Uses System properties as the backing store so that data is shared across all
 * classloaders in the JVM. This solves the classloader isolation problem where
 * the agent classloader (which populates the config) and the app classloader
 * (where inlined advice runs) would otherwise see different static fields.
 *
 * Serialization format per system property:
 *   Key:   "otel.dynamic.rules.{className}#{methodName}"
 *   Value: "argIndex|methodCall|attributeName;argIndex|methodCall|attributeName;..."
 *
 * This class is intentionally free of any external dependencies (no Jackson, no
 * ConfigurationManager) because it gets injected into the application classloader
 * as a helper class and is accessed by inlined ByteBuddy advice code.
 */
public class DynamicInstrumentationConfig {

    private static final String PROP_PREFIX = "otel.dynamic.rules.";
    private static final String RETURN_PROP_PREFIX = "otel.dynamic.return.";
    private static final String CHECKSUM_PREFIX = "otel.dynamic.checksum.";
    private static final String META_CHECKSUM_KEY = "otel.dynamic.meta.checksum";
    private static final String SPAN_ONLY_MARKER = "__SPAN_ONLY__";
    private static final String SPAN_ONLY_CHECKSUM = "SPAN_ONLY";

    /**
     * Simple POJO representing a single attribute extraction rule.
     * No external dependencies — safe for use in inlined advice.
     */
    public static class AttributeRule {
        private final int argIndex;
        private final String methodCall;
        private final String attributeName;

        public AttributeRule(int argIndex, String methodCall, String attributeName) {
            this.argIndex = argIndex;
            this.methodCall = methodCall;
            this.attributeName = attributeName;
        }

        public int getArgIndex() {
            return argIndex;
        }

        public String getMethodCall() {
            return methodCall;
        }

        public String getAttributeName() {
            return attributeName;
        }
    }

    /**
     * Simple POJO representing a return value attribute extraction rule.
     * No external dependencies — safe for use in inlined advice.
     */
    public static class ReturnValueRule {
        private final String methodCall;
        private final String attributeName;

        public ReturnValueRule(String methodCall, String attributeName) {
            this.methodCall = methodCall;
            this.attributeName = attributeName;
        }

        public String getMethodCall() {
            return methodCall;
        }

        public String getAttributeName() {
            return attributeName;
        }
    }

    /**
     * Register attribute extraction rules for a specific class+method pair.
     * Serializes the rules into a system property for cross-classloader access.
     * Methods without attributes are recorded with a SPAN_ONLY marker so hot-reload
     * diffs still see them. The combined checksum is recomputed from the current
     * attribute and return rules so register/registerReturn order does not matter.
     *
     * @param className  fully qualified class name (dot-separated)
     * @param methodName method name
     * @param rules      list of attribute extraction rules
     */
    public static void register(String className, String methodName, List<AttributeRule> rules) {
        String key = className + "#" + methodName;
        if (rules != null && !rules.isEmpty()) {
            StringBuilder sb = new StringBuilder();
            for (int i = 0; i < rules.size(); i++) {
                if (i > 0) {
                    sb.append(';');
                }
                AttributeRule r = rules.get(i);
                sb.append(r.getArgIndex())
                  .append('|')
                  .append(escape(r.getMethodCall() != null ? r.getMethodCall() : ""))
                  .append('|')
                  .append(escape(r.getAttributeName() != null ? r.getAttributeName() : ""));
            }
            System.setProperty(PROP_PREFIX + key, sb.toString());
        } else {
            System.setProperty(PROP_PREFIX + key, SPAN_ONLY_MARKER);
        }
        updateCombinedChecksum(className, methodName);
    }

    /**
     * Look up attribute extraction rules for a given class+method.
     * Deserializes from the system property on each call.
     *
     * @param className  fully qualified class name (dot-separated)
     * @param methodName method name
     * @return list of rules, or null if none configured
     */
    public static List<AttributeRule> getRules(String className, String methodName) {
        String value = System.getProperty(PROP_PREFIX + className + "#" + methodName);
        if (value == null || value.isEmpty() || SPAN_ONLY_MARKER.equals(value)) {
            return null;
        }
        List<AttributeRule> rules = new ArrayList<AttributeRule>();
        List<String> entries = splitUnescaped(value, ';');
        for (int i = 0; i < entries.size(); i++) {
            List<String> parts = splitUnescaped(entries.get(i), '|');
            if (parts.size() == 3) {
                try {
                    int argIndex = Integer.parseInt(parts.get(0));
                    String methodCall = unescape(parts.get(1));
                    String attributeName = unescape(parts.get(2));
                    rules.add(new AttributeRule(argIndex, methodCall.isEmpty() ? null : methodCall, attributeName));
                } catch (NumberFormatException ignored) {
                    // Skip corrupted entries so advice never fails on parseInt
                }
            }
        }
        return rules.isEmpty() ? null : rules;
    }

    /**
     * Register return value attribute extraction rules for a specific class+method pair.
     * Serializes the rules into a system property for cross-classloader access.
     * Empty or null lists clear any previous return rules for the method.
     *
     * Serialization format:
     *   Key:   "otel.dynamic.return.{className}#{methodName}"
     *   Value: "methodCall|attributeName;methodCall|attributeName;..."
     *
     * @param className  fully qualified class name (dot-separated)
     * @param methodName method name
     * @param rules      list of return value extraction rules
     */
    public static void registerReturn(String className, String methodName, List<ReturnValueRule> rules) {
        String key = className + "#" + methodName;
        if (rules != null && !rules.isEmpty()) {
            StringBuilder sb = new StringBuilder();
            for (int i = 0; i < rules.size(); i++) {
                if (i > 0) {
                    sb.append(';');
                }
                ReturnValueRule r = rules.get(i);
                sb.append(escape(r.getMethodCall() != null ? r.getMethodCall() : ""))
                  .append('|')
                  .append(escape(r.getAttributeName() != null ? r.getAttributeName() : ""));
            }
            System.setProperty(RETURN_PROP_PREFIX + key, sb.toString());
        } else {
            System.clearProperty(RETURN_PROP_PREFIX + key);
        }
        updateCombinedChecksum(className, methodName);
    }

    /**
     * Look up return value extraction rules for a given class+method.
     * Deserializes from the system property on each call.
     *
     * @param className  fully qualified class name (dot-separated)
     * @param methodName method name
     * @return list of rules, or null if none configured
     */
    public static List<ReturnValueRule> getReturnRules(String className, String methodName) {
        String value = System.getProperty(RETURN_PROP_PREFIX + className + "#" + methodName);
        if (value == null || value.isEmpty()) {
            return null;
        }
        List<ReturnValueRule> rules = new ArrayList<ReturnValueRule>();
        List<String> entries = splitUnescaped(value, ';');
        for (int i = 0; i < entries.size(); i++) {
            List<String> parts = splitUnescaped(entries.get(i), '|');
            if (parts.size() == 2) {
                String methodCall = unescape(parts.get(0));
                String attributeName = unescape(parts.get(1));
                rules.add(new ReturnValueRule(methodCall.isEmpty() ? null : methodCall, attributeName));
            }
        }
        return rules.isEmpty() ? null : rules;
    }

    /**
     * Look up return value extraction rules by walking the class hierarchy.
     *
     * @param runtimeClassName the actual class name at runtime (dot-separated)
     * @param methodName       method name
     * @return list of rules, or null if none configured
     */
    public static List<ReturnValueRule> getReturnRulesForHierarchy(String runtimeClassName, String methodName) {
        return getReturnRulesForHierarchy(null, runtimeClassName, methodName);
    }

    /**
     * Look up return value extraction rules by walking the class hierarchy.
     * When {@code runtimeClass} is provided it is walked directly, avoiding
     * {@code Class.forName} with the thread context classloader.
     *
     * @param runtimeClass     optional already-loaded runtime class
     * @param runtimeClassName the actual class name at runtime (dot-separated)
     * @param methodName       method name
     * @return list of rules, or null if none configured
     */
    public static List<ReturnValueRule> getReturnRulesForHierarchy(
            Class<?> runtimeClass, String runtimeClassName, String methodName) {
        List<ReturnValueRule> rules = getReturnRules(runtimeClassName, methodName);
        if (rules != null) {
            return rules;
        }

        Class<?> clazz = resolveRuntimeClass(runtimeClass, runtimeClassName);
        if (clazz == null) {
            return null;
        }

        if (runtimeClassName == null || !clazz.getName().equals(runtimeClassName)) {
            rules = getReturnRules(clazz.getName(), methodName);
            if (rules != null) {
                return rules;
            }
        }

        Set<Class<?>> visited = new HashSet<Class<?>>();
        return findReturnRulesInHierarchy(clazz, methodName, visited);
    }

    /**
     * Result of a hierarchy-aware rule lookup.
     * Carries both the rules and the class name where they were found,
     * so callers can determine if the match came from an interface or superclass.
     */
    public static class RuleMatch {
        private final String sourceClassName;
        private final List<AttributeRule> rules;
        private final boolean fromInterface;

        public RuleMatch(String sourceClassName, List<AttributeRule> rules, boolean fromInterface) {
            this.sourceClassName = sourceClassName;
            this.rules = rules;
            this.fromInterface = fromInterface;
        }

        public String getSourceClassName() {
            return sourceClassName;
        }

        public List<AttributeRule> getRules() {
            return rules;
        }

        public boolean isFromInterface() {
            return fromInterface;
        }
    }

    /**
     * Look up attribute extraction rules by walking the class hierarchy.
     *
     * @param runtimeClassName the actual class name at runtime (dot-separated)
     * @param methodName       method name
     * @return list of rules, or null if none configured
     */
    public static List<AttributeRule> getRulesForHierarchy(String runtimeClassName, String methodName) {
        RuleMatch match = findRulesForHierarchy(runtimeClassName, methodName);
        return match != null ? match.getRules() : null;
    }

    /**
     * Look up attribute extraction rules by walking the class hierarchy,
     * returning a {@link RuleMatch} that includes the source class name
     * and whether the match came from an interface.
     *
     * @param runtimeClassName the actual class name at runtime (dot-separated)
     * @param methodName       method name
     * @return a RuleMatch with rules and source info, or null if none configured
     */
    public static RuleMatch findRulesForHierarchy(String runtimeClassName, String methodName) {
        return findRulesForHierarchy(null, runtimeClassName, methodName);
    }

    /**
     * Look up attribute extraction rules by walking the class hierarchy.
     * When {@code runtimeClass} is provided it is walked directly, avoiding
     * {@code Class.forName} with the thread context classloader.
     *
     * @param runtimeClass     optional already-loaded runtime class
     * @param runtimeClassName the actual class name at runtime (dot-separated)
     * @param methodName       method name
     * @return a RuleMatch with rules and source info, or null if none configured
     */
    public static RuleMatch findRulesForHierarchy(
            Class<?> runtimeClass, String runtimeClassName, String methodName) {
        List<AttributeRule> rules = getRules(runtimeClassName, methodName);
        if (rules != null) {
            return new RuleMatch(runtimeClassName, rules, false);
        }

        Class<?> clazz = resolveRuntimeClass(runtimeClass, runtimeClassName);
        if (clazz == null) {
            return null;
        }

        if (runtimeClassName == null || !clazz.getName().equals(runtimeClassName)) {
            rules = getRules(clazz.getName(), methodName);
            if (rules != null) {
                return new RuleMatch(clazz.getName(), rules, clazz.isInterface());
            }
        }

        Set<Class<?>> visited = new HashSet<Class<?>>();
        return findRulesInHierarchy(clazz, methodName, visited, true);
    }

    /**
     * Clear all registered rules (useful for tests and full resets).
     */
    public static void clear() {
        List<String> toRemove = new ArrayList<String>();
        for (String key : System.getProperties().stringPropertyNames()) {
            if (key.startsWith(PROP_PREFIX) || key.startsWith(RETURN_PROP_PREFIX)
                    || key.startsWith(CHECKSUM_PREFIX) || META_CHECKSUM_KEY.equals(key)) {
                toRemove.add(key);
            }
        }
        for (int i = 0; i < toRemove.size(); i++) {
            System.clearProperty(toRemove.get(i));
        }
    }

    /**
     * Remove registry keys for a single {@code className#methodName} entry.
     * Used for incremental updates without a global {@link #clear()}.
     *
     * @param classMethod class#method key to drop
     */
    public static void removeEntry(String classMethod) {
        if (classMethod == null) {
            return;
        }
        System.clearProperty(PROP_PREFIX + classMethod);
        System.clearProperty(RETURN_PROP_PREFIX + classMethod);
        System.clearProperty(CHECKSUM_PREFIX + classMethod);
    }

    /**
     * Store the metadata checksum covering packages, publicOnly, annotations
     * and concreteOnly. A {@code null} value clears the property.
     *
     * @param checksum hex checksum, or {@code null} to clear
     */
    public static void setMetaChecksum(String checksum) {
        if (checksum == null) {
            System.clearProperty(META_CHECKSUM_KEY);
        } else {
            System.setProperty(META_CHECKSUM_KEY, checksum);
        }
    }

    /**
     * @return the stored metadata checksum, or empty string if none
     */
    public static String getMetaChecksum() {
        String value = System.getProperty(META_CHECKSUM_KEY);
        return value != null ? value : "";
    }

    /**
     * Compute an MD5 checksum for a list of attribute rules.
     * Used to detect changes during configuration reload.
     *
     * @param rules list of attribute rules
     * @return hex string of MD5 checksum, or empty string if rules is null/empty
     */
    public static String computeChecksum(List<AttributeRule> rules) {
        if (rules == null || rules.isEmpty()) {
            return "";
        }
        StringBuilder sb = new StringBuilder();
        for (AttributeRule r : rules) {
            sb.append(r.getArgIndex())
              .append('|')
              .append(r.getMethodCall() != null ? r.getMethodCall() : "")
              .append('|')
              .append(r.getAttributeName())
              .append(';');
        }
        return md5(sb.toString());
    }

    /**
     * Compute an MD5 checksum for a list of return value rules.
     * Used to detect changes during configuration reload.
     *
     * @param rules list of return value rules
     * @return hex string of MD5 checksum, or empty string if rules is null/empty
     */
    public static String computeReturnChecksum(List<ReturnValueRule> rules) {
        if (rules == null || rules.isEmpty()) {
            return "";
        }
        StringBuilder sb = new StringBuilder();
        for (ReturnValueRule r : rules) {
            sb.append(r.getMethodCall() != null ? r.getMethodCall() : "")
              .append('|')
              .append(r.getAttributeName())
              .append(';');
        }
        return md5(sb.toString());
    }

    /**
     * Compute MD5 hash of a string.
     */
    static String md5(String input) {
        try {
            MessageDigest md = MessageDigest.getInstance("MD5");
            byte[] digest = md.digest(input.getBytes(StandardCharsets.UTF_8));
            StringBuilder sb = new StringBuilder();
            for (byte b : digest) {
                sb.append(String.format("%02x", b));
            }
            return sb.toString();
        } catch (NoSuchAlgorithmException e) {
            return Integer.toHexString(input.hashCode());
        }
    }

    /**
     * Store checksum for a class#method pair.
     */
    private static void storeChecksum(String className, String methodName, String checksum) {
        System.setProperty(CHECKSUM_PREFIX + className + "#" + methodName, checksum);
    }

    /**
     * Get checksum for a class#method pair.
     */
    public static String getChecksum(String className, String methodName) {
        return System.getProperty(CHECKSUM_PREFIX + className + "#" + methodName, "");
    }

    /**
     * Snapshot all current checksums for change detection.
     * Returns a map of "className#methodName" -> checksum.
     *
     * @return map of all current checksums
     */
    public static Map<String, String> getAllChecksums() {
        Map<String, String> checksums = new HashMap<String, String>();
        for (String key : System.getProperties().stringPropertyNames()) {
            if (key.startsWith(CHECKSUM_PREFIX)) {
                String classMethod = key.substring(CHECKSUM_PREFIX.length());
                checksums.put(classMethod, System.getProperty(key, ""));
            }
        }
        return checksums;
    }

    /**
     * Recompute the combined checksum from the currently stored attribute and
     * return rules so registration order does not affect the stored value.
     */
    private static void updateCombinedChecksum(String className, String methodName) {
        String key = className + "#" + methodName;
        String rawAttr = System.getProperty(PROP_PREFIX + key);
        String rawRet = System.getProperty(RETURN_PROP_PREFIX + key);
        String attrSum = (rawAttr != null && !rawAttr.isEmpty() && !SPAN_ONLY_MARKER.equals(rawAttr))
                ? computeChecksum(getRules(className, methodName)) : "";
        String retSum = (rawRet != null && !rawRet.isEmpty())
                ? computeReturnChecksum(getReturnRules(className, methodName)) : "";
        if (!attrSum.isEmpty() && !retSum.isEmpty()) {
            storeChecksum(className, methodName, attrSum + ":" + retSum);
        } else if (!attrSum.isEmpty()) {
            storeChecksum(className, methodName, attrSum);
        } else if (!retSum.isEmpty()) {
            storeChecksum(className, methodName, retSum);
        } else if (SPAN_ONLY_MARKER.equals(rawAttr)) {
            storeChecksum(className, methodName, SPAN_ONLY_CHECKSUM);
        } else {
            System.clearProperty(CHECKSUM_PREFIX + key);
        }
    }

    private static Class<?> resolveRuntimeClass(Class<?> runtimeClass, String runtimeClassName) {
        if (runtimeClass != null) {
            return runtimeClass;
        }
        if (runtimeClassName == null) {
            return null;
        }
        try {
            return Class.forName(runtimeClassName, false, Thread.currentThread().getContextClassLoader());
        } catch (Throwable ignored) {
            return null;
        }
    }

    private static RuleMatch findRulesInHierarchy(
            Class<?> clazz, String methodName, Set<Class<?>> visited, boolean skipSelf) {
        if (clazz == null || clazz == Object.class || !visited.add(clazz)) {
            return null;
        }

        if (!skipSelf) {
            List<AttributeRule> rules = getRules(clazz.getName(), methodName);
            if (rules != null) {
                return new RuleMatch(clazz.getName(), rules, clazz.isInterface());
            }
        }

        Class<?>[] interfaces;
        try {
            interfaces = clazz.getInterfaces();
        } catch (Throwable ignored) {
            interfaces = new Class<?>[0];
        }
        for (int i = 0; i < interfaces.length; i++) {
            RuleMatch match = findRulesInHierarchy(interfaces[i], methodName, visited, false);
            if (match != null) {
                return match;
            }
        }

        Class<?> superClass;
        try {
            superClass = clazz.getSuperclass();
        } catch (Throwable ignored) {
            superClass = null;
        }
        return findRulesInHierarchy(superClass, methodName, visited, false);
    }

    private static List<ReturnValueRule> findReturnRulesInHierarchy(
            Class<?> clazz, String methodName, Set<Class<?>> visited) {
        if (clazz == null || clazz == Object.class || !visited.add(clazz)) {
            return null;
        }

        Class<?>[] interfaces;
        try {
            interfaces = clazz.getInterfaces();
        } catch (Throwable ignored) {
            interfaces = new Class<?>[0];
        }
        for (int i = 0; i < interfaces.length; i++) {
            List<ReturnValueRule> rules = findReturnRulesOnType(interfaces[i], methodName, visited);
            if (rules != null) {
                return rules;
            }
        }

        Class<?> superClass;
        try {
            superClass = clazz.getSuperclass();
        } catch (Throwable ignored) {
            superClass = null;
        }
        if (superClass != null && superClass != Object.class) {
            List<ReturnValueRule> rules = getReturnRules(superClass.getName(), methodName);
            if (rules != null) {
                visited.add(superClass);
                return rules;
            }
            return findReturnRulesInHierarchy(superClass, methodName, visited);
        }
        return null;
    }

    private static List<ReturnValueRule> findReturnRulesOnType(
            Class<?> type, String methodName, Set<Class<?>> visited) {
        if (type == null || !visited.add(type)) {
            return null;
        }
        List<ReturnValueRule> rules = getReturnRules(type.getName(), methodName);
        if (rules != null) {
            return rules;
        }
        Class<?>[] superInterfaces;
        try {
            superInterfaces = type.getInterfaces();
        } catch (Throwable ignored) {
            superInterfaces = new Class<?>[0];
        }
        for (int i = 0; i < superInterfaces.length; i++) {
            rules = findReturnRulesOnType(superInterfaces[i], methodName, visited);
            if (rules != null) {
                return rules;
            }
        }
        return null;
    }

    private static String escape(String value) {
        if (value == null || value.isEmpty()) {
            return value == null ? "" : value;
        }
        StringBuilder sb = new StringBuilder(value.length());
        for (int i = 0; i < value.length(); i++) {
            char c = value.charAt(i);
            if (c == '\\' || c == '|' || c == ';') {
                sb.append('\\');
            }
            sb.append(c);
        }
        return sb.toString();
    }

    private static List<String> splitUnescaped(String value, char delimiter) {
        List<String> parts = new ArrayList<String>();
        if (value == null) {
            return parts;
        }
        StringBuilder current = new StringBuilder();
        boolean escaped = false;
        for (int i = 0; i < value.length(); i++) {
            char c = value.charAt(i);
            if (escaped) {
                current.append('\\');
                current.append(c);
                escaped = false;
            } else if (c == '\\') {
                escaped = true;
            } else if (c == delimiter) {
                parts.add(current.toString());
                current.setLength(0);
            } else {
                current.append(c);
            }
        }
        if (escaped) {
            current.append('\\');
        }
        parts.add(current.toString());
        return parts;
    }

    private static String unescape(String value) {
        if (value == null || value.isEmpty()) {
            return value == null ? "" : value;
        }
        StringBuilder sb = new StringBuilder(value.length());
        boolean escaped = false;
        for (int i = 0; i < value.length(); i++) {
            char c = value.charAt(i);
            if (escaped) {
                sb.append(c);
                escaped = false;
            } else if (c == '\\') {
                escaped = true;
            } else {
                sb.append(c);
            }
        }
        if (escaped) {
            sb.append('\\');
        }
        return sb.toString();
    }
}
