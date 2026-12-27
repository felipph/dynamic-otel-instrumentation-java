package com.otel.dynamic.util;

import org.junit.Before;
import org.junit.Test;

import java.io.File;
import java.lang.reflect.Method;
import java.net.URL;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

/**
 * Tests for JPMS-safe reflection, method chains, negative cache, and resilience.
 */
public class ReflectionHelperTest {

    @Before
    public void setUp() {
        ReflectionHelper.clearCache();
    }

    @Test
    public void testUnmodifiableListSizeAndEmpty() {
        List<String> list = Collections.unmodifiableList(Arrays.asList("x", "y"));
        assertEquals("2", ReflectionHelper.extractValueAsString(list, "size"));
        assertEquals("false", ReflectionHelper.extractValueAsString(list, "isEmpty"));
    }

    @Test
    public void testSingletonList() {
        List<String> list = Collections.singletonList("only");
        assertEquals("1", ReflectionHelper.extractValueAsString(list, "size"));
        assertEquals("false", ReflectionHelper.extractValueAsString(list, "isEmpty"));
    }

    @Test
    public void testEmptyList() {
        List<String> list = Collections.emptyList();
        assertEquals("0", ReflectionHelper.extractValueAsString(list, "size"));
        assertEquals("true", ReflectionHelper.extractValueAsString(list, "isEmpty"));
    }

    @Test
    public void testArraysAsList() {
        List<String> list = Arrays.asList("x", "y");
        assertEquals("2", ReflectionHelper.extractValueAsString(list, "size"));
        assertEquals("false", ReflectionHelper.extractValueAsString(list, "isEmpty"));
    }

    @Test
    public void testStreamCollectToList() {
        List<Integer> list = Stream.of(1, 2, 3).collect(Collectors.toList());
        assertEquals("3", ReflectionHelper.extractValueAsString(list, "size"));
        assertEquals("false", ReflectionHelper.extractValueAsString(list, "isEmpty"));
    }

    @Test
    public void testHashMapKeySet() {
        Map<String, String> map = new HashMap<String, String>() {{
            put("a", "b");
        }};
        Set<String> keys = map.keySet();
        assertEquals("1", ReflectionHelper.extractValueAsString(keys, "size"));
        assertEquals("false", ReflectionHelper.extractValueAsString(keys, "isEmpty"));
    }

    @Test
    public void testListOfWhenAvailable() throws Exception {
        Method of;
        try {
            of = List.class.getMethod("of", Object.class, Object.class);
        } catch (NoSuchMethodException e) {
            return;
        }

        @SuppressWarnings("unchecked")
        List<String> list = (List<String>) of.invoke(null, "x", "y");
        assertEquals("2", ReflectionHelper.extractValueAsString(list, "size"));
        assertEquals("false", ReflectionHelper.extractValueAsString(list, "isEmpty"));
    }

    @Test
    public void testStreamToListWhenAvailable() throws Exception {
        Method toList;
        try {
            toList = Stream.class.getMethod("toList");
        } catch (NoSuchMethodException e) {
            return;
        }

        Object list = toList.invoke(Stream.of(1, 2, 3));
        assertEquals("3", ReflectionHelper.extractValueAsString(list, "size"));
        assertEquals("false", ReflectionHelper.extractValueAsString(list, "isEmpty"));
    }

    @Test
    public void testPrivateClassImplementingPublicSuperInterface() {
        Object hidden = new HiddenImpl();
        assertEquals("hidden-name", ReflectionHelper.extractValueAsString(hidden, "getName"));
        Optional<Object> result = ReflectionHelper.invokeMethodSafely(hidden, "getName");
        assertTrue(result.isPresent());
        assertEquals("hidden-name", result.get());
    }

    @Test
    public void testPublicClassExtendingPackagePrivateParent() {
        PublicChild child = new PublicChild();
        assertEquals("CODE-42", ReflectionHelper.extractValueAsString(child, "getCode"));
        Optional<Object> result = ReflectionHelper.invokeMethodSafely(child, "getCode");
        assertTrue(result.isPresent());
        assertEquals("CODE-42", result.get());
    }

    @Test
    public void testInvokeMethodChainOnUnmodifiableList() {
        ChainHolder holder = new ChainHolder();
        Optional<Object> size = ReflectionHelper.invokeMethodChain(holder, "getItems.size");
        assertTrue(size.isPresent());
        assertEquals(2, size.get());
        assertEquals("2", ReflectionHelper.extractValueAsString(holder, "getItems.size"));
    }

    @Test
    public void testInvokeMethodChainOnListOfWhenAvailable() throws Exception {
        Method of;
        try {
            of = List.class.getMethod("of", Object.class, Object.class);
        } catch (NoSuchMethodException e) {
            return;
        }

        ListOfHolder holder = new ListOfHolder(of.invoke(null, "x", "y"));
        Optional<Object> size = ReflectionHelper.invokeMethodChain(holder, "getItems.size");
        assertTrue(size.isPresent());
        assertEquals(2, size.get());
        assertEquals("2", ReflectionHelper.extractValueAsString(holder, "getItems.size"));
    }

    @Test
    public void testThreeLevelMethodChain() {
        RootHolder root = new RootHolder();
        Optional<Object> email = ReflectionHelper.invokeMethodChain(root, "getOrder.getCustomer.getEmail");
        assertTrue(email.isPresent());
        assertEquals("user@example.com", email.get());
        assertEquals("user@example.com",
                ReflectionHelper.extractValueAsString(root, "getOrder.getCustomer.getEmail"));
    }

    @Test
    public void testNullIntermediateChainValue() {
        NullOrderHolder holder = new NullOrderHolder();
        Optional<Object> email = ReflectionHelper.invokeMethodChain(holder, "getOrder.getCustomer.getEmail");
        assertFalse(email.isPresent());
        assertNull(ReflectionHelper.extractValueAsString(holder, "getOrder.getCustomer.getEmail"));
    }

    @Test
    public void testExtractValueAsStringFallsBackToToString() {
        List<String> list = new ArrayList<String>();
        list.add("a");
        String expected = list.toString();
        assertEquals(expected, ReflectionHelper.extractValueAsString(list, null));
        assertEquals(expected, ReflectionHelper.extractValueAsString(list, ""));
        assertEquals(expected, ReflectionHelper.extractValueAsString(list, "toString"));
    }

    @Test
    public void testExtractValueAsStringNullTarget() {
        assertNull(ReflectionHelper.extractValueAsString(null, "size"));
        assertNull(ReflectionHelper.extractValueAsString(null, null));
    }

    @Test
    public void testMalformedMethodChainsReturnEmpty() {
        ChainHolder holder = new ChainHolder();
        assertFalse(ReflectionHelper.invokeMethodChain(holder, "getItems..size").isPresent());
        assertFalse(ReflectionHelper.invokeMethodChain(holder, ".size").isPresent());
        assertFalse(ReflectionHelper.invokeMethodChain(holder, "size.").isPresent());
        assertNull(ReflectionHelper.extractValueAsString(holder, "getItems..size"));
        assertNull(ReflectionHelper.extractValueAsString(holder, ".size"));
        assertNull(ReflectionHelper.extractValueAsString(holder, "size."));
    }

    @Test
    public void testNegativeCacheStoresMissOnce() {
        ChainHolder holder = new ChainHolder();
        ReflectionHelper.clearCache();
        assertFalse(ReflectionHelper.invokeMethodSafely(holder, "metodoInexistente").isPresent());
        assertFalse(ReflectionHelper.invokeMethodSafely(holder, "metodoInexistente").isPresent());
        assertFalse(ReflectionHelper.invokeMethodSafely(holder, "metodoInexistente").isPresent());
        assertEquals(1, ReflectionHelper.getCacheSize());
    }

    @Test
    public void testRuntimeExceptionInsideTargetMethod() {
        Bomb bomb = new Bomb();
        Optional<Object> result = ReflectionHelper.invokeMethodSafely(bomb, "boomRuntime");
        assertFalse(result.isPresent());
        assertNull(ReflectionHelper.extractValueAsString(bomb, "boomRuntime"));
    }

    @Test
    public void testErrorInsideTargetMethod() {
        Bomb bomb = new Bomb();
        Optional<Object> result = ReflectionHelper.invokeMethodSafely(bomb, "boomError");
        assertFalse(result.isPresent());
        assertNull(ReflectionHelper.extractValueAsString(bomb, "boomError"));
    }

    @Test
    public void testUtilPackageHasOnlyExpectedClassFiles() throws Exception {
        URL classUrl = ReflectionHelper.class.getResource("ReflectionHelper.class");
        File dir = new File(classUrl.toURI()).getParentFile();
        File[] files = dir.listFiles();
        Set<String> classNames = new HashSet<String>();
        if (files != null) {
            for (int i = 0; i < files.length; i++) {
                String name = files[i].getName();
                if (name.endsWith(".class")) {
                    classNames.add(name);
                }
            }
        }

        Set<String> expected = new HashSet<String>();
        expected.add("ReflectionHelper.class");
        expected.add("ReflectionHelper$MethodKey.class");
        expected.add("Logger.class");
        assertEquals(expected, classNames);
    }

    public interface BaseInterface {
        String getName();
    }

    interface SubInterface extends BaseInterface {
    }

    private static class HiddenImpl implements SubInterface {
        public String getName() {
            return "hidden-name";
        }
    }

    static class PackagePrivateParent {
        public String getCode() {
            return "CODE-42";
        }
    }

    public static class PublicChild extends PackagePrivateParent {
    }

    public static class ChainHolder {
        public List<String> getItems() {
            return Collections.unmodifiableList(Arrays.asList("a", "b"));
        }
    }

    public static class ListOfHolder {
        private final Object items;

        public ListOfHolder(Object items) {
            this.items = items;
        }

        public Object getItems() {
            return items;
        }
    }

    public static class Customer {
        public String getEmail() {
            return "user@example.com";
        }
    }

    public static class Order {
        private final Customer customer = new Customer();

        public Customer getCustomer() {
            return customer;
        }
    }

    public static class RootHolder {
        private final Order order = new Order();

        public Order getOrder() {
            return order;
        }
    }

    public static class NullOrderHolder {
        public Order getOrder() {
            return null;
        }
    }

    public static class Bomb {
        public String boomRuntime() {
            throw new RuntimeException("boom-runtime");
        }

        public String boomError() {
            throw new AssertionError("boom-error");
        }
    }
}
