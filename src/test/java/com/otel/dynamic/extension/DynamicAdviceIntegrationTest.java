package com.otel.dynamic.extension;

import com.otel.dynamic.agent.DynamicInstrumentationConfig;
import com.otel.external.ExternalPackageTarget;
import io.opentelemetry.api.GlobalOpenTelemetry;
import io.opentelemetry.api.trace.Span;
import io.opentelemetry.api.trace.StatusCode;
import io.opentelemetry.api.trace.Tracer;
import io.opentelemetry.context.Scope;
import io.opentelemetry.sdk.OpenTelemetrySdk;
import io.opentelemetry.sdk.testing.exporter.InMemorySpanExporter;
import io.opentelemetry.sdk.trace.SdkTracerProvider;
import io.opentelemetry.sdk.trace.data.EventData;
import io.opentelemetry.sdk.trace.data.SpanData;
import io.opentelemetry.sdk.trace.export.SimpleSpanProcessor;
import net.bytebuddy.ByteBuddy;
import net.bytebuddy.agent.ByteBuddyAgent;
import net.bytebuddy.asm.Advice;
import net.bytebuddy.dynamic.ClassFileLocator;
import net.bytebuddy.dynamic.loading.ClassReloadingStrategy;
import org.junit.After;
import org.junit.Before;
import org.junit.BeforeClass;
import org.junit.Test;

import java.lang.reflect.Method;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;

import static net.bytebuddy.matcher.ElementMatchers.named;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

/**
 * End-to-end Byte Buddy + OpenTelemetry SDK coverage for {@link DynamicAdvice}.
 */
public class DynamicAdviceIntegrationTest {

    private InMemorySpanExporter exporter;
    private SdkTracerProvider tracerProvider;

    @BeforeClass
    public static void installAgentAndInstrumentTargets() throws Exception {
        ByteBuddyAgent.install();
        instrument(AdviceArgTarget.class, "handle");
        instrument(AdviceBoomTarget.class, "boom");
        instrument(FooServiceImpl.class, "execute");
        instrument(FooServiceImpl$$SpringCGLIB$$0.class, "execute");
        instrument(ExternalPackageTarget.class, "ping");
    }

    @Before
    public void setUp() {
        DynamicInstrumentationConfig.clear();
        GlobalOpenTelemetry.resetForTest();

        exporter = InMemorySpanExporter.create();
        tracerProvider = SdkTracerProvider.builder()
                .addSpanProcessor(SimpleSpanProcessor.create(exporter))
                .build();
        OpenTelemetrySdk sdk = OpenTelemetrySdk.builder()
                .setTracerProvider(tracerProvider)
                .build();
        GlobalOpenTelemetry.set(sdk);
    }

    @After
    public void tearDown() {
        DynamicInstrumentationConfig.clear();
        if (tracerProvider != null) {
            tracerProvider.close();
        }
        GlobalOpenTelemetry.resetForTest();
    }

    @Test
    public void extractsSimpleArgumentChainedListSizeAndReturnAttribute() throws Exception {
        DynamicInstrumentationConfig.register(
                AdviceArgTarget.class.getName(),
                "handle",
                Arrays.asList(
                        new DynamicInstrumentationConfig.AttributeRule(0, null, "app.id"),
                        new DynamicInstrumentationConfig.AttributeRule(1, "getItems.size", "app.item.count")));
        DynamicInstrumentationConfig.registerReturn(
                AdviceArgTarget.class.getName(),
                "handle",
                Collections.singletonList(
                        new DynamicInstrumentationConfig.ReturnValueRule("getCode", "app.result")));

        AdviceArgTarget target = new AdviceArgTarget();
        PublicItemHolder unmodifiable = new PublicItemHolder(
                Collections.unmodifiableList(Arrays.asList("a", "b")));
        PublicResult unmodifiableResult = target.handle("ID-1", unmodifiable);
        assertEquals("done", unmodifiableResult.getCode());

        SpanData unmodifiableSpan = singleFinishedSpan();
        assertEquals("AdviceArgTarget.handle", unmodifiableSpan.getName());
        assertEquals("ID-1", stringAttr(unmodifiableSpan, "app.id"));
        assertEquals("2", stringAttr(unmodifiableSpan, "app.item.count"));
        assertEquals("done", stringAttr(unmodifiableSpan, "app.result"));

        exporter.reset();

        List<?> listOf = listOfViaReflection("x", "y", "z");
        if (listOf != null) {
            PublicItemHolder immutable = new PublicItemHolder(listOf);
            target.handle("ID-2", immutable);
            SpanData listOfSpan = singleFinishedSpan();
            assertEquals("ID-2", stringAttr(listOfSpan, "app.id"));
            assertEquals("3", stringAttr(listOfSpan, "app.item.count"));
            assertEquals("done", stringAttr(listOfSpan, "app.result"));
        }
    }

    @Test
    public void unwrapsSpringCglibProxyAndResolvesBaseInterfaceThroughSubInterface() throws Exception {
        DynamicInstrumentationConfig.register(
                BaseInterface.class.getName(),
                "execute",
                Collections.singletonList(
                        new DynamicInstrumentationConfig.AttributeRule(0, null, "app.value")));

        BaseInterface proxy = new FooServiceImpl$$SpringCGLIB$$0();
        assertEquals("ok:payload", proxy.execute("payload"));

        SpanData span = singleFinishedSpan();
        assertEquals("FooServiceImpl.execute", span.getName());
        assertEquals("com.otel.dynamic.extension.FooServiceImpl", stringAttr(span, "code.namespace"));
        assertFalse(stringAttr(span, "code.namespace").contains("$$SpringCGLIB$$0"));
        assertEquals(BaseInterface.class.getName(), stringAttr(span, "code.instrumented.interface"));
        assertEquals("payload", stringAttr(span, "app.value"));
    }

    @Test
    public void recordsErrorStatusAndExceptionEventWhenTargetThrows() {
        AdviceBoomTarget target = new AdviceBoomTarget();
        try {
            target.boom();
            fail("expected IllegalStateException");
        } catch (IllegalStateException expected) {
            assertEquals("boom", expected.getMessage());
        }

        SpanData span = singleFinishedSpan();
        assertEquals("AdviceBoomTarget.boom", span.getName());
        assertEquals(StatusCode.ERROR, span.getStatus().getStatusCode());
        assertTrue(span.hasEnded());
        boolean foundException = false;
        List<EventData> events = span.getEvents();
        for (int i = 0; i < events.size(); i++) {
            if ("exception".equals(events.get(i).getName())) {
                foundException = true;
                break;
            }
        }
        assertTrue("span must record the thrown exception", foundException);
    }

    @Test
    public void onExitEndsSpanWhenScopeCloseThrows() {
        Tracer tracer = GlobalOpenTelemetry.getTracer("dynamic-instrumentation", "1.2.0");
        Span span = tracer.spanBuilder("c2.scope").startSpan();
        Scope throwingScope = new Scope() {
            @Override
            public void close() {
                throw new RuntimeException("boom");
            }
        };

        try {
            DynamicAdvice.onExit(
                    "onExit",
                    DynamicAdvice.class.getName().replace('.', '/'),
                    null,
                    span,
                    null,
                    throwingScope,
                    null);
        } catch (Throwable thrown) {
            // C2: even if close() escapes, span.end() must still have run.
        }

        SpanData finished = singleFinishedSpan();
        assertEquals("c2.scope", finished.getName());
        assertTrue(finished.hasEnded());
    }

    @Test
    public void createsSpanForTargetInExternalPackage() {
        ExternalPackageTarget target = new ExternalPackageTarget();
        assertEquals("pong", target.ping());

        SpanData span = singleFinishedSpan();
        assertEquals("ExternalPackageTarget.ping", span.getName());
        assertEquals("com.otel.external.ExternalPackageTarget", stringAttr(span, "code.namespace"));
        assertEquals("1.2.0", span.getInstrumentationScopeInfo().getVersion());
    }

    @Test
    public void extractsInterfaceRulesWhenTcclCannotLoadApplicationClasses() {
        DynamicInstrumentationConfig.register(
                BaseInterface.class.getName(),
                "execute",
                Collections.singletonList(
                        new DynamicInstrumentationConfig.AttributeRule(0, null, "app.value")));

        ClassLoader previous = Thread.currentThread().getContextClassLoader();
        Thread.currentThread().setContextClassLoader(new ClassLoader(null) { });
        try {
            FooServiceImpl target = new FooServiceImpl();
            assertEquals("ok:appserver", target.execute("appserver"));
        } finally {
            Thread.currentThread().setContextClassLoader(previous);
        }

        SpanData span = singleFinishedSpan();
        assertEquals("FooServiceImpl.execute", span.getName());
        assertEquals("appserver", stringAttr(span, "app.value"));
        assertEquals(BaseInterface.class.getName(), stringAttr(span, "code.instrumented.interface"));
    }

    private static void instrument(Class<?> type, String methodName) {
        // Read the currently loaded bytecode so JaCoCo (and other agents) keep their members.
        // redefine(Class) would reload the original class file and retransformation would
        // fail with "attempted to delete a method".
        new ByteBuddy()
                .redefine(type, ClassFileLocator.ForInstrumentation.of(
                        ByteBuddyAgent.getInstrumentation(), type))
                .visit(Advice.to(DynamicAdvice.class).on(named(methodName)))
                .make()
                .load(type.getClassLoader(), ClassReloadingStrategy.fromInstalledAgent());
    }

    private SpanData singleFinishedSpan() {
        List<SpanData> spans = exporter.getFinishedSpanItems();
        assertEquals("expected exactly one finished span, got " + spans, 1, spans.size());
        SpanData span = spans.get(0);
        assertTrue(span.hasEnded());
        return span;
    }

    private static String stringAttr(SpanData span, String key) {
        String value = span.getAttributes().get(io.opentelemetry.api.common.AttributeKey.stringKey(key));
        assertNotNull("missing attribute " + key + " on " + span.getName(), value);
        return value;
    }

    public static class PublicItemHolder {
        private final List<?> items;

        PublicItemHolder(List<?> items) {
            this.items = items;
        }

        public List<?> getItems() {
            return items;
        }
    }

    public static class PublicResult {
        private final String code;

        PublicResult(String code) {
            this.code = code;
        }

        public String getCode() {
            return code;
        }
    }

    private static List<?> listOfViaReflection(String a, String b, String c) throws Exception {
        try {
            Method of = List.class.getMethod("of", Object.class, Object.class, Object.class);
            return (List<?>) of.invoke(null, a, b, c);
        } catch (NoSuchMethodException ignored) {
            return null;
        }
    }
}

interface BaseInterface {
    String execute(String value);
}

interface SubInterface extends BaseInterface {
}

class FooServiceImpl implements SubInterface {
    @Override
    public String execute(String value) {
        return "ok:" + value;
    }
}

/**
 * Runtime stand-in for a Spring CGLIB proxy. The method is overridden so Byte Buddy
 * can attach advice to the proxy class itself; the body does not call {@code super}
 * to avoid a second span from {@link FooServiceImpl}.
 */
class FooServiceImpl$$SpringCGLIB$$0 extends FooServiceImpl {
    @Override
    public String execute(String value) {
        return "ok:" + value;
    }
}

class AdviceArgTarget {
    public DynamicAdviceIntegrationTest.PublicResult handle(
            String id, DynamicAdviceIntegrationTest.PublicItemHolder holder) {
        return new DynamicAdviceIntegrationTest.PublicResult("done");
    }
}

class AdviceBoomTarget {
    public void boom() {
        throw new IllegalStateException("boom");
    }
}
