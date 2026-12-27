package com.otel.dynamic.extension;

import com.otel.dynamic.config.ConfigurationManager;
import net.bytebuddy.description.method.MethodDescription;
import net.bytebuddy.description.type.TypeDescription;
import net.bytebuddy.matcher.ElementMatcher;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;

import java.io.File;
import java.io.FileWriter;
import java.io.IOException;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

/**
 * Matcher tests for {@link GlobalTypeInstrumentation} using loaded {@link TypeDescription}s.
 */
public class GlobalTypeInstrumentationMatcherTest {

    private static final String TEST_PACKAGE = "com.otel.dynamic.extension";
    private static final String TEST_SERVICE_ANNOTATION =
            GlobalTypeInstrumentationMatcherTest.class.getName() + "$TestService";

    private File tempConfigFile;
    private GlobalTypeInstrumentation instrumentation;
    private ElementMatcher<TypeDescription> typeMatcher;
    private ElementMatcher<MethodDescription> methodMatcher;

    @Retention(RetentionPolicy.RUNTIME)
    public @interface TestService {
    }

    public static class PackageVisibilityTarget {
        static {
            // Forces a <clinit> method for matcher exclusion tests.
        }

        public PackageVisibilityTarget() {
        }

        public void publicMethod() {
        }

        protected void protectedMethod() {
        }

        void packagePrivateMethod() {
        }

        private void privateMethod() {
        }

        @Override
        public boolean equals(Object obj) {
            return super.equals(obj);
        }

        @Override
        public int hashCode() {
            return super.hashCode();
        }

        @Override
        public String toString() {
            return super.toString();
        }
    }

    public interface BaseService {
        void execute();
    }

    public interface SubService extends BaseService {
    }

    public static class SubServiceImpl implements SubService {
        public void execute() {
        }
    }

    public abstract static class AbstractWorker implements BaseService {
        public abstract void execute();
    }

    @TestService
    public static class AnnotatedOrderServiceImpl {
        public void placeOrder() {
        }
    }

    public static class OrderServiceImpl$$SpringCGLIB$$0 extends AnnotatedOrderServiceImpl {
        public void placeOrder() {
        }
    }

    public static class FallthroughTarget implements BaseService {
        public void execute() {
        }
    }

    @Before
    public void setUp() throws IOException {
        tempConfigFile = File.createTempFile("instrumentation-gti-matcher", ".json");
        tempConfigFile.deleteOnExit();
        ConfigurationManager.reset();
        instrumentation = new GlobalTypeInstrumentation();
        typeMatcher = instrumentation.typeMatcher();
        methodMatcher = instrumentation.methodMatcher();
    }

    @After
    public void tearDown() {
        if (tempConfigFile != null && tempConfigFile.exists()) {
            tempConfigFile.delete();
        }
        ConfigurationManager.reset();
    }

    @Test
    public void constructorsAndClinitNeverMatchEvenWhenPublicOnlyIsFalse() throws IOException {
        loadConfig(packageConfigJson(false, null));

        TypeDescription target = TypeDescription.ForLoadedType.of(PackageVisibilityTarget.class);
        assertTrue(typeMatcher.matches(target));

        MethodDescription constructor = findConstructor(PackageVisibilityTarget.class);
        MethodDescription clinit = findTypeInitializer(PackageVisibilityTarget.class);

        assertFalse(methodMatcher.matches(constructor));
        assertFalse(methodMatcher.matches(clinit));
        assertTrue(methodMatcher.matches(declaredMethod(PackageVisibilityTarget.class, "publicMethod")));
    }

    @Test
    public void packageModePublicOnlyDefaultMatchesOnlyPublicMethods() throws IOException {
        loadConfig(packageConfigJson(null, null));

        assertTrue(methodMatcher.matches(declaredMethod(PackageVisibilityTarget.class, "publicMethod")));
        assertFalse(methodMatcher.matches(declaredMethod(PackageVisibilityTarget.class, "protectedMethod")));
        assertFalse(methodMatcher.matches(declaredMethod(PackageVisibilityTarget.class, "packagePrivateMethod")));
        assertFalse(methodMatcher.matches(declaredMethod(PackageVisibilityTarget.class, "privateMethod")));
    }

    @Test
    public void packageModePublicOnlyFalseMatchesAllVisibilitiesButKeepsExclusions() throws IOException {
        loadConfig(packageConfigJson(Boolean.FALSE, null));

        assertTrue(methodMatcher.matches(declaredMethod(PackageVisibilityTarget.class, "publicMethod")));
        assertTrue(methodMatcher.matches(declaredMethod(PackageVisibilityTarget.class, "protectedMethod")));
        assertTrue(methodMatcher.matches(declaredMethod(PackageVisibilityTarget.class, "packagePrivateMethod")));
        assertTrue(methodMatcher.matches(declaredMethod(PackageVisibilityTarget.class, "privateMethod")));

        assertFalse(methodMatcher.matches(findConstructor(PackageVisibilityTarget.class)));
        MethodDescription clinit = findTypeInitializer(PackageVisibilityTarget.class);
        assertFalse(methodMatcher.matches(clinit));
        assertFalse(methodMatcher.matches(declaredMethod(PackageVisibilityTarget.class, "equals")));
        assertFalse(methodMatcher.matches(declaredMethod(PackageVisibilityTarget.class, "hashCode")));
        assertFalse(methodMatcher.matches(declaredMethod(PackageVisibilityTarget.class, "toString")));
    }

    @Test
    public void recursiveSuperinterfaceMatchesImplementation() throws IOException {
        loadConfig("{\n"
                + "  \"instrumentations\": [\n"
                + "    { \"className\": \"" + BaseService.class.getName() + "\", \"methodName\": \"execute\" }\n"
                + "  ]\n"
                + "}");

        assertFalse(typeMatcher.matches(TypeDescription.ForLoadedType.of(BaseService.class)));
        assertFalse(typeMatcher.matches(TypeDescription.ForLoadedType.of(SubService.class)));
        assertTrue(typeMatcher.matches(TypeDescription.ForLoadedType.of(SubServiceImpl.class)));
        assertTrue(methodMatcher.matches(declaredMethod(SubServiceImpl.class, "execute")));
    }

    @Test
    public void concreteOnlySkipsAbstractClassWhenEnabledGloballyOrOnMethod() throws IOException {
        loadConfig("{\n"
                + "  \"concreteOnly\": true,\n"
                + "  \"instrumentations\": [\n"
                + "    { \"className\": \"" + BaseService.class.getName() + "\", \"methodName\": \"execute\" }\n"
                + "  ]\n"
                + "}");
        assertFalse(typeMatcher.matches(TypeDescription.ForLoadedType.of(AbstractWorker.class)));
        assertFalse(methodMatcher.matches(declaredMethod(AbstractWorker.class, "execute")));
        assertTrue(typeMatcher.matches(TypeDescription.ForLoadedType.of(SubServiceImpl.class)));

        loadConfig("{\n"
                + "  \"concreteOnly\": false,\n"
                + "  \"instrumentations\": [\n"
                + "    { \"className\": \"" + BaseService.class.getName() + "\", \"methodName\": \"execute\" }\n"
                + "  ]\n"
                + "}");
        assertTrue(typeMatcher.matches(TypeDescription.ForLoadedType.of(AbstractWorker.class)));
        assertTrue(methodMatcher.matches(declaredMethod(AbstractWorker.class, "execute")));

        loadConfig("{\n"
                + "  \"instrumentations\": [\n"
                + "    { \"className\": \"" + BaseService.class.getName()
                + "\", \"methodName\": \"execute\", \"concreteOnly\": true }\n"
                + "  ]\n"
                + "}");
        assertFalse(methodMatcher.matches(declaredMethod(AbstractWorker.class, "execute")));

        loadConfig("{\n"
                + "  \"instrumentations\": [\n"
                + "    { \"className\": \"" + BaseService.class.getName()
                + "\", \"methodName\": \"execute\", \"concreteOnly\": false }\n"
                + "  ]\n"
                + "}");
        assertTrue(methodMatcher.matches(declaredMethod(AbstractWorker.class, "execute")));
    }

    @Test
    public void springCglibProxyInheritsPackageAnnotationFromSuperclass() throws IOException {
        loadConfig(packageConfigJson(null, TEST_SERVICE_ANNOTATION));

        TypeDescription proxy = TypeDescription.ForLoadedType.of(OrderServiceImpl$$SpringCGLIB$$0.class);
        assertTrue(typeMatcher.matches(proxy));
        assertTrue(methodMatcher.matches(declaredMethod(OrderServiceImpl$$SpringCGLIB$$0.class, "placeOrder")));
        assertTrue(typeMatcher.matches(TypeDescription.ForLoadedType.of(AnnotatedOrderServiceImpl.class)));
    }

    @Test
    public void packageAnnotationMissFallsThroughToConfiguredInterface() throws IOException {
        loadConfig("{\n"
                + "  \"instrumentations\": [\n"
                + "    { \"className\": \"" + BaseService.class.getName() + "\", \"methodName\": \"execute\" }\n"
                + "  ],\n"
                + "  \"packages\": [\n"
                + "    {\n"
                + "      \"packageName\": \"" + TEST_PACKAGE + "\",\n"
                + "      \"recursive\": true,\n"
                + "      \"annotations\": [\"" + TEST_SERVICE_ANNOTATION + "\"]\n"
                + "    }\n"
                + "  ]\n"
                + "}");

        TypeDescription target = TypeDescription.ForLoadedType.of(FallthroughTarget.class);
        assertTrue(typeMatcher.matches(target));
        assertTrue(methodMatcher.matches(declaredMethod(FallthroughTarget.class, "execute")));
        assertFalse(typeMatcher.matches(TypeDescription.ForLoadedType.of(PackageVisibilityTarget.class)));
    }

    private void loadConfig(String json) throws IOException {
        ConfigurationManager.reset();
        try (FileWriter writer = new FileWriter(tempConfigFile)) {
            writer.write(json);
        }
        ConfigurationManager.initialize(tempConfigFile.getAbsolutePath());
        instrumentation = new GlobalTypeInstrumentation();
        typeMatcher = instrumentation.typeMatcher();
        methodMatcher = instrumentation.methodMatcher();
    }

    private static String packageConfigJson(Boolean publicOnly, String annotation) {
        StringBuilder json = new StringBuilder();
        json.append("{\n  \"packages\": [\n    {\n");
        json.append("      \"packageName\": \"").append(TEST_PACKAGE).append("\",\n");
        json.append("      \"recursive\": true");
        if (publicOnly != null) {
            json.append(",\n      \"publicOnly\": ").append(publicOnly.booleanValue());
        }
        if (annotation != null) {
            json.append(",\n      \"annotations\": [\"").append(annotation).append("\"]");
        }
        json.append("\n    }\n  ]\n}");
        return json.toString();
    }

    private static MethodDescription declaredMethod(Class<?> type, String name) {
        TypeDescription description = TypeDescription.ForLoadedType.of(type);
        for (MethodDescription method : description.getDeclaredMethods()) {
            if (name.equals(method.getName()) && !method.isConstructor() && !method.isTypeInitializer()) {
                return method;
            }
        }
        fail("Declared method not found: " + type.getName() + "#" + name);
        return null;
    }

    private static MethodDescription findConstructor(Class<?> type) {
        TypeDescription description = TypeDescription.ForLoadedType.of(type);
        for (MethodDescription method : description.getDeclaredMethods()) {
            if (method.isConstructor()) {
                return method;
            }
        }
        fail("Constructor not found: " + type.getName());
        return null;
    }

    /**
     * Byte Buddy omits {@code <clinit>} from {@code getDeclaredMethods()} on both
     * {@code ForLoadedType} and {@code TypePool}. {@link MethodDescription.Latent.TypeInitializer}
     * is the description the matcher would see if a type initializer were presented.
     */
    private static MethodDescription findTypeInitializer(Class<?> type) {
        return new MethodDescription.Latent.TypeInitializer(TypeDescription.ForLoadedType.of(type));
    }
}
