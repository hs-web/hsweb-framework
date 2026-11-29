package org.hswebframework.web.bean;

import org.junit.Test;
import org.springframework.core.ParameterizedTypeReference;
import org.springframework.core.ResolvableType;

import java.util.*;

import static org.junit.Assert.*;

public class FastBeanCopierNestedTypeTest {
    public record Reading(String id) { }
    public record Envelope(Map<String, List<Reading>> groups, List<List<Reading>> rows,
                           List<Reading>[] arrays) { }
    public record Box<T>(T value, Map<String, List<T>> groups, T[] array) { }
    public static class Bean<T> {
        private Map<String, List<T>> groups;
        public Map<String, List<T>> getGroups() { return groups; }
        public void setGroups(Map<String, List<T>> groups) { this.groups = groups; }
    }
    public static class Readings extends Bean<Reading> { }
    public static class SetterOnly {
        private List<List<Reading>> result;
        public List<List<Reading>> getRows() { return result; }
        public void setRows(List<List<Reading>> rows) { result = rows; }
    }
    public record Leaves(Class<?> type, Optional<String> optional) { }
    public record Holder<T>(T value) { }
    public static class CustomValue<T> {
        private final T content;
        public CustomValue(T content) { this.content = content; }
        public T getContent() { return content; }
    }
    public record CustomHolder(CustomValue<String> value) { }
    public record ReadingList(List<Reading> values) { }
    public record Counter(long value) { }
    public record CounterHolder(Counter counter) { }
    public static class InheritedValue<T> {
        private T value;
        public T getValue() { return value; }
        public void setValue(T value) { this.value = value; }
    }
    public static class SameName<T> extends InheritedValue<List<T>> { }
    public static class DifferentName<U> extends InheritedValue<List<U>> { }
    public static class Middle<T> extends InheritedValue<Map<String, List<T>>> { }
    public static class Deep<T> extends Middle<List<T>> { }

    private Map<String, Object> reading() { return Map.of("id", "point"); }
    private Map<String, Object> groups() { return Map.of("group", List.of(reading())); }

    @Test
    public void restoresNestedRecordContainersAndGenericArrays() {
        Envelope result = FastBeanCopier.copy(Map.of("groups", groups(), "rows", List.of(List.of(reading())),
            "arrays", List.of(List.of(reading()))), Envelope.class);
        assertEquals("point", result.groups().get("group").get(0).id());
        assertEquals("point", result.rows().get(0).get(0).id());
        assertEquals("point", result.arrays()[0].get(0).id());
    }

    @Test
    public void resolvesRootTypeVariablesAndKeepsTypedLeavesShared() {
        Reading leaf = new Reading("typed");
        ResolvableType type = ResolvableType.forType(new ParameterizedTypeReference<Box<Reading>>() { }.getType());
        Box<Reading> result = FastBeanCopier.DEFAULT_CONVERT.convert(
            Map.of("value", reading(), "groups", Map.of("group", List.of(leaf)), "array", List.of(reading())), type);
        assertEquals("point", result.value().id());
        assertSame(leaf, result.groups().get("group").get(0));
        assertEquals(Reading[].class, result.array().getClass());
        assertEquals("point", result.array()[0].id());
    }

    @Test
    public void bindsGenericAndInheritedBeansAndSetterMetadata() {
        ResolvableType type = ResolvableType.forType(new ParameterizedTypeReference<Bean<Reading>>() { }.getType());
        Bean<Reading> bean = FastBeanCopier.DEFAULT_CONVERT.convert(Map.of("groups", groups()), type);
        assertEquals("point", bean.getGroups().get("group").get(0).id());
        Readings inherited = FastBeanCopier.copy(Map.of("groups", groups()), Readings.class);
        assertEquals("point", inherited.getGroups().get("group").get(0).id());
        SetterOnly setter = FastBeanCopier.copy(Map.of("rows", List.of(List.of(reading()))), SetterOnly.class);
        assertEquals("point", setter.getRows().get(0).get(0).id());
    }

    @Test
    public void preservesCustomConverterContractAndIgnoreRules() {
        Converter converter = new Converter() {
            public <T> T convert(Object value, Class<T> type, Class[] generics) {
                return type == String.class ? (T) "converted" : FastBeanCopier.DEFAULT_CONVERT.convert(value, type, generics);
            }
        };
        assertEquals(new Reading("converted"), FastBeanCopier.copy(Map.of("id", 7), new Reading(""), converter));
        Envelope ignored = FastBeanCopier.copy(Map.of("groups", groups()), Envelope.class, "groups");
        assertNull(ignored.groups());
    }

    @Test
    public void restoresNestedRootMapKeysAndWildcardBounds() {
        ResolvableType type = ResolvableType.forType(new ParameterizedTypeReference<Map<Integer, List<? extends Reading>>>() { }.getType());
        Map<Integer, List<? extends Reading>> result = FastBeanCopier.DEFAULT_CONVERT.convert(
            Map.of("1", List.of(reading())), type);
        assertEquals("point", result.get(1).get(0).id());
    }

    @Test
    public void doesNotReuseComparatorsAcrossNestedKeyConversion() {
        TreeMap<List<Map<String, Object>>, String> source = new TreeMap<>(
            Comparator.comparing(key -> (String) key.get(0).get("id")));
        source.put(List.of(reading()), "value");
        ResolvableType type = ResolvableType.forType(new ParameterizedTypeReference<Map<List<Reading>, String>>() { }.getType());
        Map<List<Reading>, String> result = FastBeanCopier.DEFAULT_CONVERT.convert(source, type);
        assertTrue(result instanceof LinkedHashMap);
        assertEquals("value", result.get(List.of(new Reading("point"))));
    }

    @Test
    public void preservesCompatibleGenericLeavesWithoutConstructingThem() {
        Optional<String> value = Optional.of("point");
        Leaves result = FastBeanCopier.copy(Map.of("type", String.class, "optional", value), Leaves.class);
        assertSame(String.class, result.type());
        assertSame(value, result.optional());
    }

    @Test
    public void usesRegisteredConvertersBeforeGenericBeanConstruction() {
        var converters = org.apache.commons.beanutils.BeanUtilsBean.getInstance().getConvertUtils();
        converters.register(new org.apache.commons.beanutils.Converter() {
            @Override
            public <T> T convert(Class<T> type, Object value) {
                return (T) new CustomValue<>("converted:" + value);
            }
        }, CustomValue.class);
        try {
            CustomHolder result = FastBeanCopier.copy(Map.of("value", "wire"), CustomHolder.class);
            assertEquals("converted:wire", result.value().getContent());
            CustomValue<String> typed = new CustomValue<>("typed");
            assertSame(typed, FastBeanCopier.copy(Map.of("value", typed), CustomHolder.class).value());
        } finally {
            converters.deregister(CustomValue.class);
        }
    }

    @Test
    public void bindsGenericPropertiesEvenWhenTheRawClassAlreadyMatches() {
        ResolvableType recordType = ResolvableType.forType(new ParameterizedTypeReference<Holder<Reading>>() { }.getType());
        Holder<Reading> record = FastBeanCopier.DEFAULT_CONVERT.convert(new Holder<>(reading()), recordType);
        assertEquals("point", record.value().id());

        Bean<Map<String, Object>> source = new Bean<>();
        source.setGroups(Map.of("group", List.of(reading())));
        ResolvableType beanType = ResolvableType.forType(new ParameterizedTypeReference<Bean<Reading>>() { }.getType());
        Bean<Reading> bean = FastBeanCopier.DEFAULT_CONVERT.convert(source, beanType);
        assertEquals("point", bean.getGroups().get("group").get(0).id());
    }

    @Test
    public void keepsTheLegacyCustomConverterContractForGenericProperties() {
        List<Class<?>> targets = new ArrayList<>();
        Converter converter = new Converter() {
            public <T> T convert(Object value, Class<T> type, Class[] generics) {
                targets.add(type);
                assertArrayEquals(new Class[]{Reading.class}, generics);
                return FastBeanCopier.DEFAULT_CONVERT.convert(value, type, generics);
            }
        };
        ReadingList result = FastBeanCopier.copy(Map.of("values", List.of(reading())), new ReadingList(null), converter);
        assertEquals("point", result.values().get(0).id());
        assertEquals(List.of(List.class), targets);
    }

    @Test
    public void usesRegisteredRecordConvertersBeforeCanonicalConstruction() {
        var converters = org.apache.commons.beanutils.BeanUtilsBean.getInstance().getConvertUtils();
        converters.register(new org.apache.commons.beanutils.Converter() {
            public <T> T convert(Class<T> type, Object value) {
                return (T) new Counter(Long.parseLong(String.valueOf(value)));
            }
        }, Counter.class);
        try {
            assertEquals(new Counter(42), FastBeanCopier.copy(Map.of("counter", "42"), CounterHolder.class).counter());
            assertEquals(new Counter(43), FastBeanCopier.DEFAULT_CONVERT.convert("43", Counter.class, FastBeanCopier.EMPTY_CLASS_ARRAY));
            ResolvableType mapType = ResolvableType.forType(new ParameterizedTypeReference<Map<String, Counter>>() { }.getType());
            Map<String, Counter> nested = FastBeanCopier.DEFAULT_CONVERT.convert(Map.of("counter", "45"), mapType);
            assertEquals(new Counter(45), nested.get("counter"));
            Counter typed = new Counter(44);
            assertSame(typed, FastBeanCopier.DEFAULT_CONVERT.convert(typed, ResolvableType.forClass(Counter.class)));
        } finally {
            converters.deregister(Counter.class);
        }
    }

    @Test
    public void resolvesInheritedTypeVariablesFromTheirDeclaringClass() {
        ResolvableType sameType = ResolvableType.forType(new ParameterizedTypeReference<SameName<Reading>>() { }.getType());
        SameName<Reading> same = FastBeanCopier.DEFAULT_CONVERT.convert(Map.of("value", List.of(reading())), sameType);
        assertEquals("point", same.getValue().get(0).id());

        ResolvableType otherType = ResolvableType.forType(new ParameterizedTypeReference<DifferentName<Reading>>() { }.getType());
        DifferentName<Reading> other = FastBeanCopier.DEFAULT_CONVERT.convert(Map.of("value", List.of(reading())), otherType);
        assertEquals("point", other.getValue().get(0).id());
    }

    @Test
    public void resolvesMultiLevelSubstitutionsAndAlreadyMatchingGenericBeans() {
        ResolvableType deepType = ResolvableType.forType(new ParameterizedTypeReference<Deep<Reading>>() { }.getType());
        Deep<Reading> deep = FastBeanCopier.DEFAULT_CONVERT.convert(
            Map.of("value", Map.of("group", List.of(List.of(reading())))), deepType);
        assertEquals("point", deep.getValue().get("group").get(0).get(0).id());

        SameName<Map<String, Object>> source = new SameName<>();
        source.setValue(List.of(reading()));
        ResolvableType type = ResolvableType.forType(new ParameterizedTypeReference<SameName<Reading>>() { }.getType());
        SameName<Reading> rebound = FastBeanCopier.DEFAULT_CONVERT.convert(source, type);
        assertEquals("point", rebound.getValue().get(0).id());
    }
}
