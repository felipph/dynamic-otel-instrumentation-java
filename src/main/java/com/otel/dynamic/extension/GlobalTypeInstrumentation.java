package com.otel.dynamic.extension;

import java.util.HashSet;
import java.util.List;
import java.util.Set;

import com.otel.dynamic.config.ConfigurationManager;
import com.otel.dynamic.config.model.PackageConfig;
import com.otel.dynamic.util.Logger;
import io.opentelemetry.javaagent.extension.instrumentation.TypeInstrumentation;
import io.opentelemetry.javaagent.extension.instrumentation.TypeTransformer;
import net.bytebuddy.description.method.MethodDescription;
import net.bytebuddy.description.type.TypeDescription;
import net.bytebuddy.matcher.ElementMatcher;
import net.bytebuddy.matcher.ElementMatchers;

/**
 * A global type instrumentation that matches classes dynamically based on the
 * current configuration in ConfigurationManager.
 *
 * This allows classes to be instrumented or un-instrumented at runtime when
 * configuration changes, without needing to register new TypeInstrumentation instances.
 *
 * IMPORTANT: This instrumentation checks configuration at match time, enabling
 * hot-reload functionality. When retransformClasses() is called after a config
 * change, this matcher will re-evaluate against the updated configuration.
 *
 * Spring AOP notes:
 * <ul>
 *   <li>{@code @Transactional}/{@code @Async} services are invoked via CGLIB proxies
 *       ({@code FooImpl$$SpringCGLIB$$0}) that live in the same package as the target but
 *       do not carry {@code @Service}. Annotation checks therefore walk superclasses.</li>
 *   <li>If a class is in a configured package but fails the annotation filter, matching
 *       falls through to interface-hierarchy checks instead of rejecting early.</li>
 *   <li>Configured <em>interfaces</em> are not instrumented themselves (abstract methods
 *       have no body). Concrete implementations / proxies are matched via hierarchy.</li>
 *   <li>Some application classes (notably Spring {@code @Service} implementations) can be
 *       defined while ByteBuddy is already inside a transform, which skips instrumentation.
 *       {@link com.otel.dynamic.jmx.ConfigManager} performs a catch-up retransform after
 *       startup to cover those classes.</li>
 * </ul>
 */
public class GlobalTypeInstrumentation implements TypeInstrumentation {

    @Override
    public ElementMatcher<TypeDescription> typeMatcher() {
        return new ElementMatcher.Junction.AbstractBase<TypeDescription>() {
            @Override
            public boolean matches(TypeDescription target) {
                String className = target.getName();

                // 1. Explicit class configuration (instrumentations section).
                //    Skip interfaces — abstract methods cannot receive OnMethodEnter advice.
                //    Implementations are matched in step 3 via hierarchy.
                if (ConfigurationManager.getInstance().hasExplicitClassConfig(className)) {
                    if (target.isInterface()) {
                        return false;
                    }
                    if (shouldSkipAbstractClass(target, className)) {
                        return false;
                    }
                    return true;
                }

                // 2. Package configuration with annotation filtering (incl. superclass
                //    annotations for Spring CGLIB proxies). Fall through on annotation miss.
                PackageConfig pkgConfig = ConfigurationManager.getInstance().getMatchingPackageConfig(className);
                if (pkgConfig != null && matchesPackageAnnotations(target, pkgConfig)) {
                    return true;
                }

                // 3. Hierarchy: class implements / extends a configured interface or class
                return matchesConfiguredInterface(target);
            }
        };
    }

    /**
     * Method matcher used by {@link #transform(TypeTransformer)}. Package-private so
     * unit tests can evaluate matching with {@code TypeDescription.ForLoadedType}.
     */
    ElementMatcher<MethodDescription> methodMatcher() {
        return new ElementMatcher.Junction.AbstractBase<MethodDescription>() {
            @Override
            public boolean matches(MethodDescription target) {
                if (target.isConstructor() || target.isTypeInitializer()) {
                    return false;
                }

                String methodName = target.getName();
                String ownerName = target.getDeclaringType().asErasure().getName();

                // Skip synthetic/bridge methods, except on Spring CGLIB proxies where
                // overridden business methods may be marked synthetic.
                boolean springProxy = ownerName.contains("$$SpringCGLIB$$")
                        || ownerName.contains("$$EnhancerBySpringCGLIB$$");
                if (!springProxy && (target.isSynthetic() || target.isBridge())) {
                    return false;
                }

                if (methodName.equals("equals") || methodName.equals("hashCode") ||
                    methodName.equals("toString") || methodName.equals("getClass") ||
                    methodName.startsWith("CGLIB$") || methodName.startsWith("FastClass")) {
                    return false;
                }

                TypeDescription declaringType = target.getDeclaringType().asErasure();
                String declaringClassName = declaringType.getName();

                // 1. Explicit method configuration only. Package membership is handled
                //    in step 2 so publicOnly and annotation filters still apply.
                if (ConfigurationManager.getInstance().getConfigFor(declaringClassName, methodName) != null) {
                    return !shouldSkipAbstractMethod(declaringType, methodName);
                }

                // 2. Package-level (annotation check walks superclasses for CGLIB)
                PackageConfig pkgConfig = ConfigurationManager.getInstance()
                        .getMatchingPackageConfig(declaringClassName);
                if (pkgConfig != null && matchesPackageAnnotations(declaringType, pkgConfig)) {
                    if (!pkgConfig.isPublicOnly() || target.isPublic()) {
                        return true;
                    }
                    // publicOnly && non-public: fall through to interface hierarchy
                }

                // 3. Interface hierarchy
                return matchesConfiguredInterfaceMethod(declaringType, methodName);
            }
        };
    }

    @Override
    public void transform(TypeTransformer typeTransformer) {
        typeTransformer.applyAdviceToMethod(
            methodMatcher(),
            DynamicAdvice.class.getName()
        );
    }

    /**
     * Returns true when package config has no annotation filter, or when {@code target}
     * (or one of its superclasses) carries at least one required annotation.
     */
    private static boolean matchesPackageAnnotations(TypeDescription target, PackageConfig pkgConfig) {
        List<String> annotations = pkgConfig.getAnnotations();
        if (annotations == null || annotations.isEmpty()) {
            return true;
        }
        for (String annotation : annotations) {
            if (hasAnnotationInHierarchy(target, annotation)) {
                return true;
            }
        }
        return false;
    }

    /**
     * True if this type implements (directly or via superclass) an interface that has
     * explicit instrumentation configuration. Superinterfaces are walked recursively
     * because Byte Buddy {@code getInterfaces()} returns only direct interfaces.
     */
    private static boolean matchesConfiguredInterface(TypeDescription target) {
        // Never apply advice to the interface type itself
        if (target.isInterface()) {
            return false;
        }

        TypeDescription current = target;
        Set<String> visitedInterfaces = new HashSet<String>();
        try {
            while (current != null && !current.represents(Object.class)) {
                Boolean matched = matchConfiguredInterfacesForType(current, target, visitedInterfaces);
                if (matched != null) {
                    return matched.booleanValue();
                }

                TypeDescription.Generic superClassGen = current.getSuperClass();
                current = (superClassGen != null) ? superClassGen.asErasure() : null;
            }
        } catch (Throwable e) {
            // Ignore resolution errors
        }
        return false;
    }

    /**
     * @return {@code TRUE} on a configured interface match, {@code FALSE} when
     *         {@code concreteOnly} skips the target, {@code null} when nothing matched
     */
    private static Boolean matchConfiguredInterfacesForType(
            TypeDescription current, TypeDescription target, Set<String> visitedInterfaces) {
        for (TypeDescription.Generic iface : current.getInterfaces()) {
            TypeDescription erased = iface.asErasure();
            String interfaceName = erased.getName();
            if (!visitedInterfaces.add(interfaceName)) {
                continue;
            }
            if (ConfigurationManager.getInstance().hasExplicitClassConfig(interfaceName)) {
                if (shouldSkipAbstractClassForInterface(target, interfaceName)) {
                    return Boolean.FALSE;
                }
                if (Logger.isDebugEnabled()) {
                    Logger.debug("typeMatcher hierarchy match: " + target.getName()
                            + " via " + interfaceName);
                }
                return Boolean.TRUE;
            }
            Boolean nested = matchConfiguredInterfacesForType(erased, target, visitedInterfaces);
            if (nested != null) {
                return nested;
            }
        }
        return null;
    }

    /**
     * True if this type (or a superclass) implements an interface with an explicit
     * method-level instrumentation rule for {@code methodName}. Superinterfaces are
     * walked recursively.
     */
    private static boolean matchesConfiguredInterfaceMethod(TypeDescription declaringType, String methodName) {
        TypeDescription current = declaringType;
        Set<String> visitedInterfaces = new HashSet<String>();
        try {
            while (current != null && !current.represents(Object.class)) {
                Boolean matched = matchConfiguredInterfaceMethods(
                        current, declaringType, methodName, visitedInterfaces);
                if (matched != null) {
                    return matched.booleanValue();
                }

                TypeDescription.Generic superClassGen = current.getSuperClass();
                current = (superClassGen != null) ? superClassGen.asErasure() : null;
            }
        } catch (Throwable e) {
            // Ignore resolution errors
        }
        return false;
    }

    /**
     * @return {@code TRUE} on a configured interface-method match, {@code FALSE} when
     *         {@code concreteOnly} skips the declaring type, {@code null} when nothing matched
     */
    private static Boolean matchConfiguredInterfaceMethods(
            TypeDescription current,
            TypeDescription declaringType,
            String methodName,
            Set<String> visitedInterfaces) {
        for (TypeDescription.Generic iface : current.getInterfaces()) {
            TypeDescription erased = iface.asErasure();
            String interfaceName = erased.getName();
            if (!visitedInterfaces.add(interfaceName)) {
                continue;
            }
            if (ConfigurationManager.getInstance().getConfigFor(interfaceName, methodName) != null) {
                if (shouldSkipAbstractMethodForInterface(declaringType, interfaceName, methodName)) {
                    return Boolean.FALSE;
                }
                return Boolean.TRUE;
            }
            Boolean nested = matchConfiguredInterfaceMethods(
                    erased, declaringType, methodName, visitedInterfaces);
            if (nested != null) {
                return nested;
            }
        }
        return null;
    }

    /**
     * Check annotation on the class and its superclasses. Needed because Spring
     * stereotypes like {@code @Service} are not {@code @Inherited}, yet CGLIB
     * proxies subclass the annotated implementation.
     */
    private static boolean hasAnnotationInHierarchy(TypeDescription target, String annotationName) {
        try {
            TypeDescription current = target;
            while (current != null && !current.represents(Object.class)) {
                if (ElementMatchers.isAnnotatedWith(ElementMatchers.named(annotationName)).matches(current)) {
                    return true;
                }
                TypeDescription.Generic superClassGen = current.getSuperClass();
                current = (superClassGen != null) ? superClassGen.asErasure() : null;
            }
        } catch (Throwable e) {
            return false;
        }
        return false;
    }

    private static boolean shouldSkipAbstractClass(TypeDescription target, String configuredClassName) {
        if (!target.isAbstract()) {
            return false;
        }
        return ConfigurationManager.getInstance().isConcreteOnlyForHierarchy(target.getName(), "*");
    }

    private static boolean shouldSkipAbstractClassForInterface(TypeDescription target, String interfaceName) {
        if (!target.isAbstract()) {
            return false;
        }
        if (ConfigurationManager.getInstance().isConcreteOnly(interfaceName, "*")) {
            return true;
        }
        ConfigurationManager.ConfigSnapshot snap = ConfigurationManager.getInstance().getCurrentConfig();
        Boolean globalConcrete = (snap != null && snap.getConfig() != null)
                ? snap.getConfig().getConcreteOnly()
                : null;
        return Boolean.TRUE.equals(globalConcrete);
    }

    private static boolean shouldSkipAbstractMethod(TypeDescription declaringType, String methodName) {
        if (!declaringType.isAbstract()) {
            return false;
        }
        return ConfigurationManager.getInstance().isConcreteOnly(declaringType.getName(), methodName);
    }

    private static boolean shouldSkipAbstractMethodForInterface(
            TypeDescription declaringType, String interfaceName, String methodName) {
        if (!declaringType.isAbstract()) {
            return false;
        }
        if (ConfigurationManager.getInstance().isConcreteOnly(interfaceName, methodName)) {
            return true;
        }
        ConfigurationManager.ConfigSnapshot snap = ConfigurationManager.getInstance().getCurrentConfig();
        Boolean globalConcrete = (snap != null && snap.getConfig() != null)
                ? snap.getConfig().getConcreteOnly()
                : null;
        return Boolean.TRUE.equals(globalConcrete);
    }
}
