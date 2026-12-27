package com.otel.dynamic.util;

import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.util.HashSet;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Utility class for safe reflection operations.
 *
 * Provides cached method lookup and safe invocation with proper error handling.
 * Used by DynamicAdvice to extract attributes from method arguments without
 * referencing application classes directly (to avoid ClassLoader isolation issues).
 */
public class ReflectionHelper {

    // Cache for Method objects to avoid repeated lookup overhead.
    // Optional.empty() records a miss so absent methods are not looked up again.
    // Do not introduce extra nested types: the OTel agent injects only
    // ReflectionHelper and ReflectionHelper$MethodKey as helper classes.
    private static final ConcurrentHashMap<MethodKey, Optional<Method>> methodCache =
            new ConcurrentHashMap<MethodKey, Optional<Method>>();

    /**
     * Invoke a method on a target object safely.
     *
     * This method handles all reflection exceptions and returns an Optional
     * that is empty if the invocation fails for any reason.
     *
     * @param target the object to invoke the method on
     * @param methodName the name of the method to invoke
     * @return an Optional containing the result, or empty if invocation failed
     */
    public static Optional<Object> invokeMethodSafely(Object target, String methodName) {
        if (target == null || methodName == null || methodName.isEmpty()) {
            Logger.debug("Invalid invocation: target=" + target + ", methodName=" + methodName);
            return Optional.empty();
        }

        try {
            Class<?> targetClass = target.getClass();
            MethodKey key = new MethodKey(targetClass, methodName);

            Optional<Method> cached = methodCache.get(key);
            if (cached == null) {
                Optional<Method> lookedUp = Optional.ofNullable(findMethod(targetClass, methodName));
                Optional<Method> raced = methodCache.putIfAbsent(key, lookedUp);
                cached = raced != null ? raced : lookedUp;
            }

            if (!cached.isPresent()) {
                Logger.debug("Method not found: " + methodName + " on class: " + targetClass.getName());
                return Optional.empty();
            }

            Method method = cached.get();

            // Invoke the method
            Object result = method.invoke(target);

            // Handle null result vs empty optional
            return Optional.ofNullable(result);

        } catch (IllegalAccessException e) {
            Logger.debug("Method not accessible: " + methodName + " on class: " + target.getClass().getName(), e);
            return Optional.empty();
        } catch (IllegalArgumentException e) {
            Logger.debug("Invalid arguments for method: " + methodName, e);
            return Optional.empty();
        } catch (InvocationTargetException e) {
            Logger.debug("Method threw exception: " + methodName, e.getCause());
            return Optional.empty();
        } catch (Throwable t) {
            Logger.debug("Unexpected error invoking method: " + methodName, t);
            return Optional.empty();
        }
    }

    /**
     * Find a no-arg method by name on the given class.
     *
     * Prefers a public declaring class so that {@link Method#invoke} succeeds
     * under JPMS without {@code setAccessible(true)}. When the concrete class
     * or the declaring superclass is not public, looks up the same method on a
     * public interface (including superinterfaces) or on a public superclass.
     *
     * @param clazz the class to search
     * @param methodName the name of the method
     * @return the Method object, or null if not found
     */
    private static Method findMethod(Class<?> clazz, String methodName) {
        if (clazz == null || methodName == null) {
            return null;
        }

        if (Modifier.isPublic(clazz.getModifiers())) {
            Method direct = getNoArgMethod(clazz, methodName);
            if (direct != null && Modifier.isPublic(direct.getDeclaringClass().getModifiers())) {
                return direct;
            }
        }

        Set<Class<?>> visited = new HashSet<Class<?>>();
        Class<?> current = clazz;
        while (current != null) {
            Method fromInterface = findMethodOnPublicInterfaces(current, methodName, visited);
            if (fromInterface != null) {
                return fromInterface;
            }
            current = current.getSuperclass();
        }

        Class<?> superclass = clazz.getSuperclass();
        while (superclass != null) {
            if (Modifier.isPublic(superclass.getModifiers())) {
                Method inherited = getNoArgMethod(superclass, methodName);
                if (inherited != null && Modifier.isPublic(inherited.getDeclaringClass().getModifiers())) {
                    return inherited;
                }
            }
            superclass = superclass.getSuperclass();
        }

        Logger.debug("No-arg method not found: " + methodName + " on class: " + clazz.getName());
        return null;
    }

    private static Method getNoArgMethod(Class<?> clazz, String methodName) {
        try {
            return clazz.getMethod(methodName);
        } catch (NoSuchMethodException e) {
            return null;
        }
    }

    /**
     * Walk interfaces of {@code clazz}, including non-public ones, and return
     * the method from the first public interface (or public superinterface)
     * that declares it.
     */
    private static Method findMethodOnPublicInterfaces(Class<?> clazz, String methodName, Set<Class<?>> visited) {
        Class<?>[] interfaces = clazz.getInterfaces();
        for (int i = 0; i < interfaces.length; i++) {
            Method found = findMethodOnPublicInterface(interfaces[i], methodName, visited);
            if (found != null) {
                return found;
            }
        }
        return null;
    }

    private static Method findMethodOnPublicInterface(Class<?> iface, String methodName, Set<Class<?>> visited) {
        if (iface == null || !visited.add(iface)) {
            return null;
        }

        if (Modifier.isPublic(iface.getModifiers())) {
            Method method = getNoArgMethod(iface, methodName);
            if (method != null) {
                return method;
            }
        }

        Class<?>[] superInterfaces = iface.getInterfaces();
        for (int i = 0; i < superInterfaces.length; i++) {
            Method found = findMethodOnPublicInterface(superInterfaces[i], methodName, visited);
            if (found != null) {
                return found;
            }
        }
        return null;
    }

    /**
     * Clear the method cache.
     *
     * Useful for testing or if you want to free memory.
     */
    public static void clearCache() {
        methodCache.clear();
    }

    /**
     * Get the current size of the method cache.
     */
    public static int getCacheSize() {
        return methodCache.size();
    }

    /**
     * Key class for caching Method objects.
     * Combines class and method name for unique identification.
     */
    private static class MethodKey {
        private final Class<?> clazz;
        private final String methodName;

        public MethodKey(Class<?> clazz, String methodName) {
            this.clazz = clazz;
            this.methodName = methodName;
        }

        @Override
        public boolean equals(Object o) {
            if (this == o) return true;
            if (o == null || getClass() != o.getClass()) return false;

            MethodKey methodKey = (MethodKey) o;

            if (!clazz.equals(methodKey.clazz)) return false;
            return methodName.equals(methodKey.methodName);
        }

        @Override
        public int hashCode() {
            int result = clazz.hashCode();
            result = 31 * result + methodName.hashCode();
            return result;
        }
    }

    /**
     * Get the class name of an object (handles null safely).
     *
     * @param obj the object
     * @return the class name, or "null" if obj is null
     */
    public static String getClassName(Object obj) {
        return obj != null ? obj.getClass().getName() : "null";
    }

    /**
     * Convert an object to String safely.
     *
     * @param obj the object to convert
     * @return the string representation, or "null" if obj is null
     */
    public static String safeToString(Object obj) {
        return obj != null ? obj.toString() : "null";
    }

    /**
     * Invoke a chain of methods on a target object safely.
     *
     * Supports syntax like "getCustomer.getAddress.getCity" where each method
     * in the chain is called on the result of the previous method.
     *
     * @param target the object to start the chain on
     * @param methodChain dot-separated method names (e.g., "getCustomer.getAddress.getCity")
     * @return an Optional containing the final result, or empty if any step failed
     */
    public static Optional<Object> invokeMethodChain(Object target, String methodChain) {
        if (target == null || methodChain == null || methodChain.isEmpty()) {
            Logger.debug("Invalid chain invocation: target=" + target + ", methodChain=" + methodChain);
            return Optional.empty();
        }

        Object current = target;
        int start = 0;
        int length = methodChain.length();

        while (start <= length) {
            int dot = methodChain.indexOf('.', start);
            String methodName;
            if (dot < 0) {
                methodName = methodChain.substring(start);
                start = length + 1;
            } else {
                methodName = methodChain.substring(start, dot);
                start = dot + 1;
            }

            methodName = methodName.trim();
            if (methodName.isEmpty()) {
                Logger.debug("Malformed method chain: " + methodChain);
                return Optional.empty();
            }

            if (current == null) {
                Logger.debug("Chain terminated early: null result for method in chain: " + methodChain);
                return Optional.empty();
            }

            Optional<Object> result = invokeMethodSafely(current, methodName);
            if (!result.isPresent()) {
                Logger.debug("Chain invocation failed at method: " + methodName + " on class: " + current.getClass().getName());
                return Optional.empty();
            }
            current = result.get();
        }

        return Optional.ofNullable(current);
    }

    /**
     * Extract a value from {@code target} as a String by invoking a single
     * method or a dotted method chain.
     *
     * @param target the object to inspect
     * @param methodCall method name, dotted chain, {@code toString}, or empty/null
     * @return the extracted string, or {@code null} if extraction failed
     */
    public static String extractValueAsString(Object target, String methodCall) {
        if (target == null) {
            return null;
        }

        try {
            if (methodCall == null || methodCall.isEmpty() || "toString".equals(methodCall)) {
                return target.toString();
            }

            Optional<Object> result;
            if (methodCall.indexOf('.') >= 0) {
                result = invokeMethodChain(target, methodCall);
            } else {
                result = invokeMethodSafely(target, methodCall);
            }

            if (!result.isPresent()) {
                return null;
            }

            Object value = result.get();
            return value != null ? value.toString() : null;
        } catch (Throwable t) {
            Logger.debug("Failed to extract value as string using methodCall: " + methodCall, t);
            return null;
        }
    }
}
