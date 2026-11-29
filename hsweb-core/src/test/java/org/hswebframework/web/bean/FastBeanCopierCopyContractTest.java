package org.hswebframework.web.bean;

import org.junit.Test;
import org.springframework.core.ParameterizedTypeReference;
import org.springframework.core.ResolvableType;

import java.util.*;

import static org.junit.Assert.*;

public class FastBeanCopierCopyContractTest {
    public record Reading(String id) { }
    public record Key(String id) { }
    public static class Opaque<T> implements Cloneable {
        private T value;
        public Opaque(T value) { this.value = value; }
        public T getValue() { return value; }
        public void replace(T value) { this.value = value; }
        @SuppressWarnings("unchecked")
        public Opaque<T> clone() {
            try { return (Opaque<T>) super.clone(); }
            catch (CloneNotSupportedException e) { throw new AssertionError(e); }
        }
    }
    public static class Mutable<T> extends Opaque<T> {
        private final int calibration;
        public Mutable(T value, int calibration) { super(value); this.calibration = calibration; }
        public void setValue(T value) { replace(value); }
        public int getCalibration() { return calibration; }
    }
    public static class Owner {
        private Opaque<String> opaque;
        private Mutable<String> mutable;
        public Opaque<String> getOpaque() { return opaque; }
        public void setOpaque(Opaque<String> opaque) { this.opaque = opaque; }
        public Mutable<String> getMutable() { return mutable; }
        public void setMutable(Mutable<String> mutable) { this.mutable = mutable; }
    }
    public static class ListSource {
        private ArrayList<Map<String, String>> values;
        public ArrayList<Map<String, String>> getValues() { return values; }
        public void setValues(ArrayList<Map<String, String>> values) { this.values = values; }
    }
    public static class ListTarget {
        private ArrayList<Reading> values;
        public ArrayList<Reading> getValues() { return values; }
        public void setValues(ArrayList<Reading> values) { this.values = values; }
    }
    public static class GenericList<T> {
        private ArrayList<T> values;
        public ArrayList<T> getValues() { return values; }
        public void setValues(ArrayList<T> values) { this.values = values; }
    }
    public static class GenericArray<T> {
        private T[] values;
        public T[] getValues() { return values; }
        public void setValues(T[] values) { this.values = values; }
    }
    public static class SortedSource {
        private TreeMap<Key, Map<String, String>> values;
        public TreeMap<Key, Map<String, String>> getValues() { return values; }
        public void setValues(TreeMap<Key, Map<String, String>> values) { this.values = values; }
    }
    public static class SortedTarget {
        private TreeMap<Key, Reading> values;
        public TreeMap<Key, Reading> getValues() { return values; }
        public void setValues(TreeMap<Key, Reading> values) { this.values = values; }
    }

    public static class NonCloneable<T> {
        private T value;
        private NonCloneable<T> next;
        private final int calibration;
        public NonCloneable() { calibration = 17; }
        public NonCloneable(T value, int calibration) { this.value = value; this.calibration = calibration; }
        public T getValue() { return value; }
        public void setValue(T value) { this.value = value; }
        public NonCloneable<T> getNext() { return next; }
        public void setNext(NonCloneable<T> next) { this.next = next; }
        public int getCalibration() { return calibration; }
    }
    public static class WithoutDefault<T> extends NonCloneable<T> {
        public WithoutDefault(T value) { super(value, 99); }
    }
    public static class WithoutDefaultOwner {
        private WithoutDefault<String> state;
        public WithoutDefault<String> getState() { return state; }
        public void setState(WithoutDefault<String> state) { this.state = state; }
    }
    public static class ReferenceOwner {
        private NonCloneable<String> state;
        private List<String> values;
        private Map<String, String> attributes;
        public NonCloneable<String> getState() { return state; }
        public void setState(NonCloneable<String> state) { this.state = state; }
        public List<String> getValues() { return values; }
        public void setValues(List<String> values) { this.values = values; }
        public Map<String, String> getAttributes() { return attributes; }
        public void setAttributes(Map<String, String> attributes) { this.attributes = attributes; }
    }
    public static class RebindingSource {
        private NonCloneable<Map<String, String>> state;
        public NonCloneable<Map<String, String>> getState() { return state; }
        public void setState(NonCloneable<Map<String, String>> state) { this.state = state; }
    }
    public static class RebindingTarget {
        private NonCloneable<Reading> state;
        public NonCloneable<Reading> getState() { return state; }
        public void setState(NonCloneable<Reading> state) { this.state = state; }
    }
    public static class GenericOwner<T> {
        private T state;
        public T getState() { return state; }
        public void setState(T state) { this.state = state; }
    }
    public static class ResolvedOwner<X> extends GenericOwner<WithoutDefault<String>> { }
    public static class NumericOwner<T extends Number> {
        private T value;
        public T getValue() { return value; }
        public void setValue(T value) { this.value = value; }
    }
    public record WithoutDefaultRecord(WithoutDefault<String> state) { }
    public record ReferenceRecord(NonCloneable<String> state) { }

    @Test
    public void reusesCompatibleGenericComponentsFromBeansAndRecords() {
        WithoutDefault<String> state = new WithoutDefault<>("point");
        WithoutDefaultOwner bean = new WithoutDefaultOwner();
        bean.setState(state);
        for (Object source : List.of(bean, new WithoutDefaultRecord(state))) {
            assertSame(state, FastBeanCopier.copy(source, WithoutDefaultRecord.class).state());
        }
    }

    @Test
    public void preservesReadonlyStateAndCyclesWhenCopyingToRecords() {
        NonCloneable<String> state = new NonCloneable<>("point", 99);
        state.setNext(state);
        ReferenceOwner bean = new ReferenceOwner();
        bean.setState(state);
        for (Object source : List.of(bean, new ReferenceRecord(state))) {
            ReferenceRecord target = FastBeanCopier.copy(source, ReferenceRecord.class);
            assertSame(state, target.state());
            assertSame(state, target.state().getNext());
            assertEquals(99, target.state().getCalibration());
        }
    }

    @Test
    public void reusesCompatibleGenericValuesWithoutRequiringADefaultConstructor() {
        WithoutDefaultOwner source = new WithoutDefaultOwner();
        source.setState(new WithoutDefault<>("point"));
        WithoutDefaultOwner target = FastBeanCopier.copy(source, new WithoutDefaultOwner());
        assertSame(source.getState(), target.getState());
    }

    @Test
    public void preservesCompatibleGenericReferencesAndReadonlyState() {
        ReferenceOwner source = new ReferenceOwner();
        source.setState(new NonCloneable<>("point", 99));
        source.setValues(List.of("point"));
        source.setAttributes(Map.of("id", "point"));
        ReferenceOwner target = FastBeanCopier.copy(source, new ReferenceOwner());
        assertSame(source.getState(), target.getState());
        assertEquals(99, target.getState().getCalibration());
        assertSame(source.getValues(), target.getValues());
        assertSame(source.getAttributes(), target.getAttributes());
    }

    @Test
    public void keepsCompatibleCyclicGenericValuesShallow() {
        ReferenceOwner source = new ReferenceOwner();
        NonCloneable<String> state = new NonCloneable<>("point", 99);
        state.setNext(state);
        source.setState(state);
        ReferenceOwner target = FastBeanCopier.copy(source, new ReferenceOwner());
        assertSame(state, target.getState());
        assertSame(state, target.getState().getNext());
    }

    @Test
    public void bindsIncompatibleGenericPropertiesInsteadOfReusingTheReference() {
        RebindingSource source = new RebindingSource();
        source.setState(new NonCloneable<>(Map.of("id", "point"), 99));
        RebindingTarget target = FastBeanCopier.copy(source, new RebindingTarget());
        assertNotSame(source.getState(), target.getState());
        assertEquals(new Reading("point"), target.getState().getValue());
        assertEquals(Map.of("id", "point"), source.getState().getValue());
    }

    @Test
    public void resolvesInheritedGenericPropertiesIndependentlyOfOtherTypeVariables() {
        ResolvedOwner<String> source = new ResolvedOwner<>();
        source.setState(new WithoutDefault<>("point"));
        ResolvedOwner<String> target = FastBeanCopier.copy(source, new ResolvedOwner<>());
        assertSame(source.getState(), target.getState());
    }

    @Test
    public void bindsUnresolvedBoundedTypeVariablesInTheCurrentContext() {
        NumericOwner<Integer> source = new NumericOwner<>();
        source.setValue(7);
        NumericOwner<Long> target = FastBeanCopier.DEFAULT_CONVERT.convert(source,
            ResolvableType.forType(new ParameterizedTypeReference<NumericOwner<Long>>() { }.getType()));
        assertEquals(Long.valueOf(7), target.getValue());
    }

    @Test
    public void clonesCompatibleReadOnlyGenericValues() {
        Owner source = new Owner();
        source.setOpaque(new Opaque<>("original"));
        Owner target = FastBeanCopier.copy(source, new Owner());
        assertNotSame(source.getOpaque(), target.getOpaque());
        target.getOpaque().replace("changed");
        assertEquals("original", source.getOpaque().getValue());
    }

    @Test
    public void clonesGenericBeansWithoutRequiringADefaultConstructor() {
        Owner source = new Owner();
        source.setMutable(new Mutable<>("original", 37));
        Owner target = FastBeanCopier.copy(source, new Owner());
        assertNotSame(source.getMutable(), target.getMutable());
        assertEquals(37, target.getMutable().getCalibration());
        target.getMutable().setValue("changed");
        assertEquals("original", source.getMutable().getValue());
    }

    @Test
    public void clonesCompatibleSortedPropertiesWithTheirComparator() {
        SortedTarget source = new SortedTarget();
        TreeMap<Key, Reading> values = new TreeMap<>(Comparator.comparing(Key::id));
        Key key = new Key("point");
        values.put(key, new Reading("original"));
        source.setValues(values);
        SortedTarget target = FastBeanCopier.copy(source, new SortedTarget());
        assertNotSame(values, target.getValues());
        assertSame(values.comparator(), target.getValues().comparator());
        assertEquals(new Reading("original"), target.getValues().get(key));
    }

    @Test
    public void bindsSortedMapValuesWithoutLosingACompatibleKeyComparator() {
        SortedSource source = new SortedSource();
        TreeMap<Key, Map<String, String>> values = new TreeMap<>(Comparator.comparing(Key::id));
        Key key = new Key("point");
        values.put(key, Map.of("id", "reading"));
        source.setValues(values);
        SortedTarget target = FastBeanCopier.copy(source, new SortedTarget());
        assertSame(values.comparator(), target.getValues().comparator());
        assertEquals(new Reading("reading"), target.getValues().get(key));
        assertEquals(Map.of("id", "reading"), values.get(key));
    }

    @Test
    public void bindsDifferentGenericArgumentsInsteadOfCloningTheRawContainer() {
        ListSource source = new ListSource();
        source.setValues(new ArrayList<>(List.of(Map.of("id", "point"))));
        ListTarget target = FastBeanCopier.copy(source, new ListTarget());
        assertEquals(new Reading("point"), target.getValues().get(0));
        assertEquals(Map.of("id", "point"), source.getValues().get(0));

        GenericList<Map<String, String>> generic = new GenericList<>();
        generic.setValues(source.getValues());
        ResolvableType type = ResolvableType.forType(new ParameterizedTypeReference<GenericList<Reading>>() { }.getType());
        GenericList<Reading> bound = FastBeanCopier.DEFAULT_CONVERT.convert(generic, type);
        assertEquals(new Reading("point"), bound.getValues().get(0));
    }

    @Test
    public void preservesMatchingPrimitiveAndReferenceArrayKeys() {
        byte[] binary = {1, 2, 3};
        String[] text = {"point"};
        Map<byte[], String> bytes = FastBeanCopier.DEFAULT_CONVERT.convert(Map.of(binary, "binary"),
            ResolvableType.forType(new ParameterizedTypeReference<Map<byte[], String>>() { }.getType()));
        Map<String[], String> strings = FastBeanCopier.DEFAULT_CONVERT.convert(Map.of(text, "text"),
            ResolvableType.forType(new ParameterizedTypeReference<Map<String[], String>>() { }.getType()));
        assertSame(binary, bytes.keySet().iterator().next());
        assertSame(text, strings.keySet().iterator().next());
        assertEquals("binary", bytes.get(binary));
        assertEquals("text", strings.get(text));
    }

    @Test
    @SuppressWarnings("unchecked")
    public void bindsGenericArrayContentsEvenWhenTheArrayClassMatches() {
        List<?>[] source = new List<?>[]{List.of(Map.of("id", "point"))};
        ResolvableType type = ResolvableType.forType(new ParameterizedTypeReference<List<Reading>[]>() { }.getType());
        List<Reading>[] result = FastBeanCopier.DEFAULT_CONVERT.convert(source, type);
        assertEquals(source.getClass(), result.getClass());
        assertEquals(new Reading("point"), result[0].get(0));
        assertTrue(source[0].get(0) instanceof Map);

        List<?>[][] nested = new List<?>[][]{source};
        ResolvableType synthetic = ResolvableType.forArrayComponent(ResolvableType.forArrayComponent(
            ResolvableType.forClassWithGenerics(List.class, Reading.class)));
        List<Reading>[][] deep = FastBeanCopier.DEFAULT_CONVERT.convert(nested, synthetic);
        assertEquals(new Reading("point"), deep[0][0].get(0));

        GenericArray<Map<String, String>> bean = new GenericArray<>();
        bean.setValues(new Map[]{Map.of("id", "point")});
        GenericArray<Reading> bound = FastBeanCopier.DEFAULT_CONVERT.convert(bean,
            ResolvableType.forType(new ParameterizedTypeReference<GenericArray<Reading>>() { }.getType()));
        assertEquals(Reading[].class, bound.getValues().getClass());
        assertEquals(new Reading("point"), bound.getValues()[0]);
        GenericArray<Reading> copied = FastBeanCopier.DEFAULT_CONVERT.convert(bound,
            ResolvableType.forType(new ParameterizedTypeReference<GenericArray<Reading>>() { }.getType()));
        assertNotSame(bound.getValues(), copied.getValues());
    }

    @Test
    public void doesNotReuseComparatorsWhenGenericArrayKeyContentsChange() {
        TreeMap<List<?>[], String> source = new TreeMap<>(
            Comparator.comparing(key -> (String) ((Map<?, ?>) key[0].get(0)).get("id")));
        source.put(new List<?>[]{List.of(Map.of("id", "point"))}, "value");
        Map<List<Reading>[], String> target = FastBeanCopier.DEFAULT_CONVERT.convert(source,
            ResolvableType.forType(new ParameterizedTypeReference<Map<List<Reading>[], String>>() { }.getType()));
        assertTrue(target instanceof LinkedHashMap);
        assertEquals(new Reading("point"), target.keySet().iterator().next()[0].get(0));
        assertEquals("value", target.values().iterator().next());
    }
}
