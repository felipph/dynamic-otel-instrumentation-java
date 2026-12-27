package com.otel.dynamic.agent;

import com.otel.dynamic.config.RegistryPopulator;
import com.otel.dynamic.config.model.AttributeDefinition;
import com.otel.dynamic.config.model.InstrumentationConfig;
import com.otel.dynamic.config.model.MethodConfig;
import com.otel.dynamic.config.model.PackageConfig;
import com.otel.dynamic.config.model.ReturnValueAttribute;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Map;

import static org.junit.Assert.*;

/**
 * Unit tests for registry markers, escaping, checksum order, hierarchy lookup
 * and incremental {@link RegistryPopulator} updates.
 */
public class DynamicInstrumentationConfigTest {

    public interface Base {
    }

    public interface Sub extends Base {
    }

    public static class Impl implements Sub {
    }

    @Before
    @After
    public void clearRegistry() {
        DynamicInstrumentationConfig.clear();
    }

    @Test
    public void testSpanOnlyAppearsInChecksumsAndDiffDetectsAddAndRemove() {
        Map<String, String> before = DynamicInstrumentationConfig.getAllChecksums();

        DynamicInstrumentationConfig.register("com.example.SpanOnly", "ping", null);

        Map<String, String> afterAdd = DynamicInstrumentationConfig.getAllChecksums();
        assertEquals("SPAN_ONLY", afterAdd.get("com.example.SpanOnly#ping"));
        assertNull(DynamicInstrumentationConfig.getRules("com.example.SpanOnly", "ping"));

        InstrumentationDiff added = InstrumentationDiff.compute(before, afterAdd);
        assertTrue(added.hasChanges());
        assertTrue(added.getAddedOrChanged().contains("com.example.SpanOnly#ping"));

        DynamicInstrumentationConfig.removeEntry("com.example.SpanOnly#ping");
        Map<String, String> afterRemove = DynamicInstrumentationConfig.getAllChecksums();
        InstrumentationDiff removed = InstrumentationDiff.compute(afterAdd, afterRemove);
        assertTrue(removed.hasChanges());
        assertTrue(removed.getRemoved().contains("com.example.SpanOnly#ping"));
        assertFalse(afterRemove.containsKey("com.example.SpanOnly#ping"));
    }

    @Test
    public void testEmptyRulesAlsoRegisterSpanOnly() {
        DynamicInstrumentationConfig.register(
                "com.example.SpanOnly", "empty",
                Collections.<DynamicInstrumentationConfig.AttributeRule>emptyList());
        assertEquals("SPAN_ONLY",
                DynamicInstrumentationConfig.getChecksum("com.example.SpanOnly", "empty"));
        assertNull(DynamicInstrumentationConfig.getRules("com.example.SpanOnly", "empty"));
    }

    @Test
    public void testEscapeRoundTripForPipeSemicolonAndBackslash() {
        String methodCall = "get|Id;raw\\path";
        String attributeName = "app|id;name\\x";
        List<DynamicInstrumentationConfig.AttributeRule> rules = Arrays.asList(
                new DynamicInstrumentationConfig.AttributeRule(0, methodCall, attributeName)
        );
        DynamicInstrumentationConfig.register("com.example.Escape", "run", rules);

        List<DynamicInstrumentationConfig.AttributeRule> loaded =
                DynamicInstrumentationConfig.getRules("com.example.Escape", "run");
        assertNotNull(loaded);
        assertEquals(1, loaded.size());
        assertEquals(methodCall, loaded.get(0).getMethodCall());
        assertEquals(attributeName, loaded.get(0).getAttributeName());

        List<DynamicInstrumentationConfig.ReturnValueRule> returnRules = Arrays.asList(
                new DynamicInstrumentationConfig.ReturnValueRule(methodCall, attributeName)
        );
        DynamicInstrumentationConfig.registerReturn("com.example.Escape", "run", returnRules);
        List<DynamicInstrumentationConfig.ReturnValueRule> loadedReturn =
                DynamicInstrumentationConfig.getReturnRules("com.example.Escape", "run");
        assertNotNull(loadedReturn);
        assertEquals(1, loadedReturn.size());
        assertEquals(methodCall, loadedReturn.get(0).getMethodCall());
        assertEquals(attributeName, loadedReturn.get(0).getAttributeName());
    }

    @Test
    public void testRegisterOrderDoesNotChangeCombinedChecksum() {
        List<DynamicInstrumentationConfig.AttributeRule> attrRules = Arrays.asList(
                new DynamicInstrumentationConfig.AttributeRule(0, "getId", "app.id")
        );
        List<DynamicInstrumentationConfig.ReturnValueRule> returnRules = Arrays.asList(
                new DynamicInstrumentationConfig.ReturnValueRule("getStatus", "app.status")
        );

        DynamicInstrumentationConfig.register("com.example.Order", "first", attrRules);
        DynamicInstrumentationConfig.registerReturn("com.example.Order", "first", returnRules);
        String registerThenReturn = DynamicInstrumentationConfig.getChecksum("com.example.Order", "first");

        DynamicInstrumentationConfig.clear();

        DynamicInstrumentationConfig.registerReturn("com.example.Order", "first", returnRules);
        DynamicInstrumentationConfig.register("com.example.Order", "first", attrRules);
        String returnThenRegister = DynamicInstrumentationConfig.getChecksum("com.example.Order", "first");

        assertNotNull(registerThenReturn);
        assertTrue(registerThenReturn.contains(":"));
        assertEquals(registerThenReturn, returnThenRegister);
    }

    @Test
    public void testCorruptedArgIndexDoesNotThrow() {
        System.setProperty("otel.dynamic.rules.com.example.Corrupt#run", "abc|getId|app.id");
        List<DynamicInstrumentationConfig.AttributeRule> onlyCorrupt =
                DynamicInstrumentationConfig.getRules("com.example.Corrupt", "run");
        assertNull(onlyCorrupt);

        System.setProperty("otel.dynamic.rules.com.example.Corrupt#run",
                "abc|getId|app.id;0|getName|app.name");
        List<DynamicInstrumentationConfig.AttributeRule> mixed =
                DynamicInstrumentationConfig.getRules("com.example.Corrupt", "run");
        assertNotNull(mixed);
        assertEquals(1, mixed.size());
        assertEquals(0, mixed.get(0).getArgIndex());
        assertEquals("getName", mixed.get(0).getMethodCall());
    }

    @Test
    public void testSuperinterfaceLookupWithEmptyTcclAndRuntimeClass() {
        List<DynamicInstrumentationConfig.AttributeRule> rules = Arrays.asList(
                new DynamicInstrumentationConfig.AttributeRule(0, "getId", "app.id")
        );
        DynamicInstrumentationConfig.register(Base.class.getName(), "handle", rules);
        DynamicInstrumentationConfig.registerReturn(
                Base.class.getName(), "handle",
                Arrays.asList(new DynamicInstrumentationConfig.ReturnValueRule("getStatus", "app.status")));

        ClassLoader previous = Thread.currentThread().getContextClassLoader();
        Thread.currentThread().setContextClassLoader(new ClassLoader(null) { });
        try {
            DynamicInstrumentationConfig.RuleMatch match =
                    DynamicInstrumentationConfig.findRulesForHierarchy(
                            Impl.class, Impl.class.getName(), "handle");
            assertNotNull(match);
            assertEquals(Base.class.getName(), match.getSourceClassName());
            assertTrue(match.isFromInterface());
            assertEquals(1, match.getRules().size());

            List<DynamicInstrumentationConfig.ReturnValueRule> returnRules =
                    DynamicInstrumentationConfig.getReturnRulesForHierarchy(
                            Impl.class, Impl.class.getName(), "handle");
            assertNotNull(returnRules);
            assertEquals(1, returnRules.size());
            assertEquals("getStatus", returnRules.get(0).getMethodCall());

            assertNull("TCCL vazio nao deve resolver a classe sem runtimeClass",
                    DynamicInstrumentationConfig.findRulesForHierarchy(Impl.class.getName(), "handle"));
        } finally {
            Thread.currentThread().setContextClassLoader(previous);
        }
    }

    @Test
    public void testRegistryPopulatorRemovesObsoleteKeysAndTracksMetaChecksum() {
        InstrumentationConfig first = new InstrumentationConfig();
        MethodConfig keep = new MethodConfig("com.example.Keep", "run");
        keep.addAttribute(new AttributeDefinition(0, "getId", "app.id"));
        MethodConfig drop = new MethodConfig("com.example.Drop", "gone");
        first.addInstrumentation(keep);
        first.addInstrumentation(drop);
        first.setConcreteOnly(Boolean.FALSE);
        first.setPackages(Collections.singletonList(
                new PackageConfig("com.example.pkg", true, Arrays.asList("com.example.Ann"))));

        RegistryPopulator.populate(first);
        assertTrue(DynamicInstrumentationConfig.getAllChecksums().containsKey("com.example.Keep#run"));
        assertTrue(DynamicInstrumentationConfig.getAllChecksums().containsKey("com.example.Drop#gone"));
        String metaAfterFirst = DynamicInstrumentationConfig.getMetaChecksum();
        assertFalse(metaAfterFirst.isEmpty());
        assertEquals(metaAfterFirst, RegistryPopulator.computeMetaChecksum(first));

        InstrumentationConfig second = new InstrumentationConfig();
        MethodConfig keepAgain = new MethodConfig("com.example.Keep", "run");
        keepAgain.addAttribute(new AttributeDefinition(0, "getId", "app.id"));
        keepAgain.addReturnValueAttribute(new ReturnValueAttribute("getStatus", "app.status"));
        second.addInstrumentation(keepAgain);
        second.setConcreteOnly(Boolean.FALSE);
        second.setPackages(Collections.singletonList(
                new PackageConfig("com.example.pkg", true, Arrays.asList("com.example.Ann"))));

        RegistryPopulator.populate(second);
        Map<String, String> afterSecond = DynamicInstrumentationConfig.getAllChecksums();
        assertTrue(afterSecond.containsKey("com.example.Keep#run"));
        assertFalse(afterSecond.containsKey("com.example.Drop#gone"));
        assertNull(DynamicInstrumentationConfig.getRules("com.example.Drop", "gone"));
        assertNotNull(DynamicInstrumentationConfig.getReturnRules("com.example.Keep", "run"));

        InstrumentationConfig packagesChanged = copyMeta(second);
        packagesChanged.setPackages(Collections.singletonList(
                new PackageConfig("com.example.other", true, Arrays.asList("com.example.Ann"))));
        RegistryPopulator.populate(packagesChanged);
        String metaAfterPackages = DynamicInstrumentationConfig.getMetaChecksum();
        assertFalse(metaAfterFirst.equals(metaAfterPackages));

        InstrumentationConfig publicOnlyChanged = copyMeta(packagesChanged);
        PackageConfig pkg = publicOnlyChanged.getPackages().get(0);
        pkg.setPublicOnly(Boolean.FALSE);
        RegistryPopulator.populate(publicOnlyChanged);
        String metaAfterPublicOnly = DynamicInstrumentationConfig.getMetaChecksum();
        assertFalse(metaAfterPackages.equals(metaAfterPublicOnly));

        InstrumentationConfig concreteChanged = copyMeta(publicOnlyChanged);
        concreteChanged.setConcreteOnly(Boolean.TRUE);
        RegistryPopulator.populate(concreteChanged);
        String metaAfterConcrete = DynamicInstrumentationConfig.getMetaChecksum();
        assertFalse(metaAfterPublicOnly.equals(metaAfterConcrete));
    }

    @Test
    public void testMetaChecksumIsIndependentOfDeclarationOrder() {
        InstrumentationConfig left = new InstrumentationConfig();
        left.addInstrumentation(new MethodConfig("com.example.B", "b"));
        left.addInstrumentation(new MethodConfig("com.example.A", "a"));
        List<PackageConfig> leftPackages = new ArrayList<PackageConfig>();
        leftPackages.add(new PackageConfig("pkg.b", false, Arrays.asList("Z", "A")));
        leftPackages.add(new PackageConfig("pkg.a", true, Arrays.asList("M")));
        left.setPackages(leftPackages);

        InstrumentationConfig right = new InstrumentationConfig();
        right.addInstrumentation(new MethodConfig("com.example.A", "a"));
        right.addInstrumentation(new MethodConfig("com.example.B", "b"));
        List<PackageConfig> rightPackages = new ArrayList<PackageConfig>();
        rightPackages.add(new PackageConfig("pkg.a", true, Arrays.asList("M")));
        rightPackages.add(new PackageConfig("pkg.b", false, Arrays.asList("A", "Z")));
        right.setPackages(rightPackages);

        assertEquals(RegistryPopulator.computeMetaChecksum(left),
                RegistryPopulator.computeMetaChecksum(right));
    }

    private static InstrumentationConfig copyMeta(InstrumentationConfig source) {
        return new InstrumentationConfig(source);
    }
}
