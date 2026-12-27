package com.otel.dynamic.extension;

import io.opentelemetry.api.GlobalOpenTelemetry;
import io.opentelemetry.api.trace.Span;
import io.opentelemetry.api.trace.SpanKind;
import io.opentelemetry.api.trace.StatusCode;
import io.opentelemetry.api.trace.Tracer;
import io.opentelemetry.context.Scope;
import net.bytebuddy.asm.Advice;
import net.bytebuddy.implementation.bytecode.assign.Assigner;
import com.otel.dynamic.agent.DynamicInstrumentationConfig;
import com.otel.dynamic.util.ReflectionHelper;

import java.lang.reflect.Method;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/**
 * ByteBuddy advice class for dynamic instrumentation.
 *
 * Creates OpenTelemetry spans for methods matched by GlobalTypeInstrumentation.
 * Since the type+method matchers already guarantee this advice only fires on
 * configured methods, we always create a span here.
 *
 * Uses GlobalOpenTelemetry which is provided by the OTel Java Agent
 * and works correctly across classloader boundaries. The tracer is cached
 * against the current OpenTelemetry instance so tests that call
 * {@code GlobalOpenTelemetry.resetForTest()} pick up the replacement.
 *
 * NOTE: Uses @Advice.Origin("#t") and @Advice.Origin("#m") instead of
 * @Advice.Origin Method to avoid expensive Class.getMethod() calls,
 * as recommended by OTel instrumentation docs.
 *
 * Custom attribute extraction: Looks up attribute rules from DynamicInstrumentationConfig
 * and uses {@link ReflectionHelper#extractValueAsString(Object, String)} on method arguments.
 * Hierarchy lookup uses the runtime class ({@code this} or the declaring class) so
 * application-server classloaders that leave the TCCL empty still resolve interfaces.
 */
public class DynamicAdvice {

    private static volatile io.opentelemetry.api.OpenTelemetry cachedOtel;
    private static volatile Tracer cachedTracer;

    public static Tracer getTracer() {
        io.opentelemetry.api.OpenTelemetry current = GlobalOpenTelemetry.get();
        Tracer t = cachedTracer;
        if (t == null || current != cachedOtel) {
            t = current.getTracer("dynamic-instrumentation", "1.2.0");
            cachedOtel = current;
            cachedTracer = t;
        }
        return t;
    }

    @Advice.OnMethodEnter(suppress = Throwable.class)
    public static Scope onEnter(
            @Advice.Origin("#t") String className,
            @Advice.Origin("#m") String methodName,
            @Advice.Origin Class<?> declaringClass,
            @Advice.This(typing = Assigner.Typing.DYNAMIC, optional = true) Object thiz,
            @Advice.AllArguments Object[] args,
            @Advice.Local("otelSpan") Span span,
            @Advice.Local("returnRules") List<DynamicInstrumentationConfig.ReturnValueRule> returnRules) {

        // #t returns internal name with slashes (e.g. com/sample/app/Foo), convert to dots
        String dotClassName = className.replace('/', '.');
        // Prefer the user/target class for Spring CGLIB/ByteBuddy proxies (FooImpl$$SpringCGLIB$$0)
        String logicalClassName = unwrapProxyClassName(dotClassName);
        Class<?> runtimeClass = (thiz != null) ? thiz.getClass() : declaringClass;

        // Get tracer from the OTel Java Agent's GlobalOpenTelemetry
        Tracer tracer = getTracer();

        // Build span name (extract simple class name from the logical/user class)
        int lastDot = logicalClassName.lastIndexOf('.');
        String simpleClassName = lastDot >= 0 ? logicalClassName.substring(lastDot + 1) : logicalClassName;
        String spanName = simpleClassName + "." + methodName;

        // Create and start span
        span = tracer.spanBuilder(spanName)
                .setSpanKind(SpanKind.INTERNAL)
                .setAttribute("code.namespace", logicalClassName)
                .setAttribute("code.function", methodName)
                .startSpan();

        // Detect if this method was instrumented via an interface and set attribute.
        // Uses findRulesForHierarchy for rule-based matches, and falls back to
        // checking declared methods on interfaces for package-level instrumentation.
        // Lookup starts from the runtime (possibly proxy) class so hierarchy walking works
        // even when the TCCL cannot load application types.
        try {
            DynamicInstrumentationConfig.RuleMatch ruleMatch =
                    DynamicInstrumentationConfig.findRulesForHierarchy(runtimeClass, dotClassName, methodName);
            List<DynamicInstrumentationConfig.AttributeRule> rules =
                    ruleMatch != null ? ruleMatch.getRules() : null;
            if (ruleMatch != null && ruleMatch.isFromInterface()) {
                span.setAttribute("code.instrumented.interface", ruleMatch.getSourceClassName());
            } else if (ruleMatch == null) {
                // No explicit rules — this is likely a package-level instrumented method.
                // Check if the method is declared by an interface this class (or superclass) implements.
                String interfaceName = findDeclaringInterface(runtimeClass, dotClassName, methodName);
                if (interfaceName != null) {
                    span.setAttribute("code.instrumented.interface", interfaceName);
                }
            }

            // Store return value rules for use in onExit
            returnRules = DynamicInstrumentationConfig.getReturnRulesForHierarchy(
                    runtimeClass, dotClassName, methodName);

            if (rules != null && args != null) {
                for (DynamicInstrumentationConfig.AttributeRule rule : rules) {
                    try {
                        int idx = rule.getArgIndex();
                        if (idx >= 0 && idx < args.length && args[idx] != null) {
                            String value = ReflectionHelper.extractValueAsString(
                                    args[idx], rule.getMethodCall());
                            if (value != null) {
                                span.setAttribute(rule.getAttributeName(), value);
                            }
                        }
                    } catch (Throwable ignored) {
                        // Catch Errors too (e.g. linkage errors): an escape here would skip remaining rules.
                    }
                }
            }
        } catch (Throwable ignored) {
            // Never let rule lookup or extraction prevent the span from becoming current.
        }

        return span.makeCurrent();
    }

    @Advice.OnMethodExit(onThrowable = Throwable.class, suppress = Throwable.class)
    public static void onExit(
            @Advice.Origin("#m") String methodName,
            @Advice.Origin("#t") String className,
            @Advice.Return(typing = Assigner.Typing.DYNAMIC, readOnly = false) Object returnValue,
            @Advice.Local("otelSpan") Span span,
            @Advice.Local("returnRules") List<DynamicInstrumentationConfig.ReturnValueRule> returnRules,
            @Advice.Enter Scope scope,
            @Advice.Thrown Throwable throwable) {

        if (scope != null) {
            try {
                scope.close();
            } catch (Throwable ignored) {
                // Closing the scope must not skip span.end().
            }
        }

        if (span != null) {
            try {
                // Extract return value attributes
                if (returnRules != null && returnValue != null) {
                    for (DynamicInstrumentationConfig.ReturnValueRule rule : returnRules) {
                        try {
                            String value = ReflectionHelper.extractValueAsString(
                                    returnValue, rule.getMethodCall());
                            if (value != null) {
                                span.setAttribute(rule.getAttributeName(), value);
                            }
                        } catch (Throwable ignored) {
                            // Catch Errors too: keep extracting remaining return attributes.
                        }
                    }
                }

                if (throwable != null) {
                    span.setStatus(StatusCode.ERROR, throwable.getMessage());
                    span.recordException(throwable);
                }
            } catch (Throwable ignored) {
                // Extraction or status recording must not skip span.end().
            } finally {
                span.end();
            }
        }
    }

    /**
     * Strip Spring CGLIB / ByteBuddy proxy suffixes so spans use the user class name.
     * Example: {@code com.foo.BarImpl$$SpringCGLIB$$0} → {@code com.foo.BarImpl}
     */
    public static String unwrapProxyClassName(String className) {
        if (className == null) {
            return null;
        }
        int idx = className.indexOf("$$");
        if (idx > 0) {
            return className.substring(0, idx);
        }
        return className;
    }

    /**
     * Find an interface (on the class or any superclass) that declares {@code methodName}.
     * Walks superclasses so Spring CGLIB proxies still resolve the business interface.
     * Resolves {@code runtimeClassName} through the thread context classloader.
     */
    public static String findDeclaringInterface(String runtimeClassName, String methodName) {
        return findDeclaringInterface(null, runtimeClassName, methodName);
    }

    /**
     * Find an interface that declares {@code methodName}, walking superclasses and
     * superinterfaces recursively. When {@code runtimeClass} is provided it is used
     * directly, avoiding {@code Class.forName} with the thread context classloader.
     *
     * @param runtimeClass     optional already-loaded runtime class
     * @param runtimeClassName the actual class name at runtime (dot-separated)
     * @param methodName       method name
     * @return the declaring interface name, or {@code null} if none is found
     */
    public static String findDeclaringInterface(
            Class<?> runtimeClass, String runtimeClassName, String methodName) {
        try {
            Class<?> clazz = runtimeClass;
            if (clazz == null) {
                if (runtimeClassName == null) {
                    return null;
                }
                clazz = Class.forName(runtimeClassName, false,
                        Thread.currentThread().getContextClassLoader());
            }
            Set<Class<?>> visited = new HashSet<Class<?>>();
            Class<?> current = clazz;
            while (current != null && current != Object.class) {
                String found = findDeclaringInterfaceOnInterfaces(current, methodName, visited);
                if (found != null) {
                    return found;
                }
                try {
                    current = current.getSuperclass();
                } catch (Throwable ignored) {
                    break;
                }
            }
        } catch (Throwable ignored) {
            // skip
        }
        return null;
    }

    private static String findDeclaringInterfaceOnInterfaces(
            Class<?> type, String methodName, Set<Class<?>> visited) {
        Class<?>[] interfaces;
        try {
            interfaces = type.getInterfaces();
        } catch (Throwable ignored) {
            return null;
        }
        for (int i = 0; i < interfaces.length; i++) {
            String found = findDeclaringInterfaceOnType(interfaces[i], methodName, visited);
            if (found != null) {
                return found;
            }
        }
        return null;
    }

    private static String findDeclaringInterfaceOnType(
            Class<?> iface, String methodName, Set<Class<?>> visited) {
        if (iface == null || !visited.add(iface)) {
            return null;
        }
        try {
            Method[] methods = iface.getMethods();
            for (int i = 0; i < methods.length; i++) {
                if (methods[i].getName().equals(methodName)) {
                    return iface.getName();
                }
            }
        } catch (Throwable ignored) {
            // try superinterfaces
        }
        Class<?>[] superInterfaces;
        try {
            superInterfaces = iface.getInterfaces();
        } catch (Throwable ignored) {
            return null;
        }
        for (int i = 0; i < superInterfaces.length; i++) {
            String found = findDeclaringInterfaceOnType(superInterfaces[i], methodName, visited);
            if (found != null) {
                return found;
            }
        }
        return null;
    }
}
