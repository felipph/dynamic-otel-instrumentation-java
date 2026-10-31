package com.otel.dynamic.extension;

import java.util.List;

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

    @Override
    public void transform(TypeTransformer typeTransformer) {
        typeTransformer.applyAdviceToMethod(
            new ElementMatcher.Junction.AbstractBase<MethodDescription>() {
                @Override
                public boolean matches(MethodDescription target) {
                    if (target.isConstructor()) {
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

                    // 1. Explicit method configuration
                    if (ConfigurationManager.getInstance().isMethodInstrumented(declaringClassName, methodName)) {
                        return !shouldSkipAbstractMethod(declaringType, methodName);
                    }

                    // 2. Package-level (annotation check walks superclasses for CGLIB)
                    PackageConfig pkgConfig = ConfigurationManager.getInstance()
                            .getMatchingPackageConfig(declaringClassName);
                    if (pkgConfig != null && matchesPackageAnnotations(declaringType, pkgConfig)) {
                        return true;
                    }

                    // 3. Interface hierarchy
                    return matchesConfiguredInterfaceMethod(declaringType, methodName);
                }
            },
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
     * explicit instrumentation configuration.
     */
    private static boolean matchesConfiguredInterface(TypeDescription target) {
        // Never apply advice to the interface type itself
        if (target.isInterface()) {
            return false;
        }

        TypeDescription current = target;
        try {
            while (current != null && !current.represents(Object.class)) {
                for (TypeDescription.Generic iface : current.getInterfaces()) {
                    String interfaceName = iface.asErasure().getName();
                    if (ConfigurationManager.getInstance().hasExplicitClassConfig(interfaceName)) {
                        if (shouldSkipAbstractClassForInterface(target, interfaceName)) {
                            return false;
                        }
                        if (Logger.isDebugEnabled()) {
                            Logger.debug("typeMatcher hierarchy match: " + target.getName()
                                    + " via " + interfaceName);
                        }
                        return true;
                    }
                }

                TypeDescription.Generic superClassGen = current.getSuperClass();
                current = (superClassGen != null) ? superClassGen.asErasure() : null;
            }
        } catch (Exception e) {
            // Ignore resolution errors
        }
        return false;
    }

    /**
     * True if this type (or a superclass) implements an interface with an explicit
     * method-level instrumentation rule for {@code methodName}.
     */
    private static boolean matchesConfiguredInterfaceMethod(TypeDescription declaringType, String methodName) {
        TypeDescription current = declaringType;
        try {
            while (current != null && !current.represents(Object.class)) {
                for (TypeDescription.Generic iface : current.getInterfaces()) {
                    String interfaceName = iface.asErasure().getName();
                    if (ConfigurationManager.getInstance().isMethodInstrumented(interfaceName, methodName)) {
                        if (shouldSkipAbstractMethodForInterface(declaringType, interfaceName, methodName)) {
                            return false;
                        }
                        return true;
                    }
                }

                TypeDescription.Generic superClassGen = current.getSuperClass();
                current = (superClassGen != null) ? superClassGen.asErasure() : null;
            }
        } catch (Exception e) {
            // Ignore resolution errors
        }
        return false;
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
        } catch (Exception e) {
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
        return ConfigurationManager.getInstance().getCurrentConfig().getConfig().getConcreteOnly() != null
                && ConfigurationManager.getInstance().getCurrentConfig().getConfig().getConcreteOnly();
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
        return ConfigurationManager.getInstance().getCurrentConfig().getConfig().getConcreteOnly() != null
                && ConfigurationManager.getInstance().getCurrentConfig().getConfig().getConcreteOnly();
    }
}
