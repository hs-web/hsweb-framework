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
}
