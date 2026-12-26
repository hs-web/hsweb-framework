package org.hswebframework.web.crud.events;

import org.hswebframework.ezorm.core.GlobalConfig;
import org.hswebframework.ezorm.core.ObjectPropertyOperator;
import org.hswebframework.ezorm.rdb.events.ContextKey;
import org.hswebframework.ezorm.rdb.events.EventContext;
import org.hswebframework.ezorm.rdb.mapping.DefaultEntityColumnMapping;
import org.hswebframework.ezorm.rdb.mapping.EntityColumnMapping;
import org.hswebframework.ezorm.rdb.mapping.SyncRepository;
import org.hswebframework.ezorm.rdb.mapping.events.MappingContextKeys;
import org.hswebframework.ezorm.rdb.mapping.events.MappingEventTypes;
import org.hswebframework.ezorm.rdb.metadata.RDBColumnMetadata;
import org.hswebframework.ezorm.rdb.metadata.RDBTableMetadata;
import org.hswebframework.ezorm.rdb.operator.builder.fragments.NativeSql;
import org.hswebframework.ezorm.rdb.operator.dml.update.UpdateAssignments;
import org.hswebframework.ezorm.rdb.supports.h2.H2SchemaMetadata;
import org.hswebframework.web.api.crud.entity.ExtendableEntity;
import org.hswebframework.web.crud.entity.EventTestEntity;
import org.hswebframework.web.crud.events.expr.AbstractSqlExpressionInvoker;
import org.hswebframework.web.crud.events.expr.JSqlParserSqlExpressionInvoker;
import org.hswebframework.web.event.GenericsPayloadApplicationEvent;
import org.junit.Test;
import reactor.function.Function3;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Function;

import static org.junit.Assert.*;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.mock;

public class EntitySubmittedValuesTest {
    private DefaultEntityColumnMapping eventMapping() {
        return eventMapping(EventTestEntity.class);
    }

    private DefaultEntityColumnMapping eventMapping(Class<?> type) {
        var table = new H2SchemaMetadata("PUBLIC").newTable("events");
        var mapping = new DefaultEntityColumnMapping(table, type);
        for (String property : List.of("name", "age")) {
            var column = new RDBColumnMetadata();
            column.setName("c_" + property);
            column.setAlias(property);
            table.addColumn(column);
            mapping.addMapping(column.getName(), property);
        }
        return mapping;
    }

    @Test
    public void onlyEnabledModifyListenersRequestBatchSnapshots() {
        var config = new DefaultEntityEventListenerConfigure();
        var listeners = new CompositeEventListener();
        listeners.addListener((type, context) -> {});
        assertFalse(listeners.requiresBatchUpdateSnapshot(EventTestEntity.class));
        listeners.addListener(new EntityEventListener(event -> {}, config));
        assertFalse(listeners.requiresBatchUpdateSnapshot(String.class));
        config.enable(EventTestEntity.class, EntityEventType.modify, EntityEventPhase.prepare);
        assertTrue(listeners.requiresBatchUpdateSnapshot(EventTestEntity.class));
        config.disable(EventTestEntity.class, EntityEventType.modify, EntityEventPhase.values());
        assertFalse(listeners.requiresBatchUpdateSnapshot(EventTestEntity.class));
    }

    @Test
    public void customInvokerSharesOneCompleteMutableMappingPerRow() {
        var listener = new EntityEventListener(event -> {}, new DefaultEntityEventListenerConfigure());
        listener.setExpressionInvoker((sql, mapping, row) -> {
            assertTrue(row.keySet().containsAll(List.of("name", "c_name", "age", "c_age", "id")));
            assertNull(row.get("c_name"));
            if (sql.getSql().equals("first")) {
                assertNull(row.put("saved", row.get("age")));
                return "updated";
            }
            assertEquals(row.get("age"), row.get("saved"));
            return (Integer) row.get("saved") + 1;
        });
        var columns = new LinkedHashMap<String, Object>();
        columns.put("c_name", NativeSql.of("first"));
        columns.put("c_age", NativeSql.of("second"));
        var context = EventContext.create()
            .set(MappingContextKeys.columnMapping, eventMapping())
            .set(MappingContextKeys.updateColumnInstance, columns);
        var first = EventTestEntity.of(null, 7);
        var second = EventTestEntity.of(null, 12);
        first.setId("first");
        second.setId("second");
        var after = listener.createAfterData(List.of(first, second), context);
        assertEquals("updated", ((EventTestEntity) after.get(0)).getName());
        assertEquals(Integer.valueOf(8), ((EventTestEntity) after.get(0)).getAge());
        assertEquals(Integer.valueOf(13), ((EventTestEntity) after.get(1)).getAge());
    }

    @Test
    public void customCompilerReceivesTheCompleteRowAndFallback() {
        var listener = new EntityEventListener(event -> {}, new DefaultEntityEventListenerConfigure());
        listener.setExpressionInvoker(new AbstractSqlExpressionInvoker() {
            @Override
            public Object invokeOrDefault(NativeSql sql, EntityColumnMapping mapping,
                                          Map<String, Object> row, Object fallback) {
                assertEquals(7, fallback);
                row.put("saved", fallback);
                return super.invokeOrDefault(sql, mapping, row, fallback);
            }

            @Override
            protected Function3<EntityColumnMapping, Object[], Map<String, Object>, Object> compile(String sql) {
                return (mapping, args, row) -> (Integer) row.get("saved") + (Integer) row.get("c_age");
            }
        });
        var context = EventContext.create()
            .set(MappingContextKeys.columnMapping, eventMapping())
            .set(MappingContextKeys.updateColumnInstance, Map.of("c_age", NativeSql.of("custom")));
        var after = listener.createAfterData(List.of(EventTestEntity.of("first", 7)), context);
        assertEquals(Integer.valueOf(14), ((EventTestEntity) after.get(0)).getAge());
    }

    @Test
    public void customInvokerCanDelegateSqlNullAndFallbackToParser() {
        var parser = new JSqlParserSqlExpressionInvoker();
        SqlExpressionInvoker invoker = new SqlExpressionInvoker() {
            @Override
            public Object invoke(NativeSql sql, EntityColumnMapping mapping, Map<String, Object> row) {
                return invokeOrDefault(sql, mapping, row, null);
            }

            @Override
            public Object invokeOrDefault(NativeSql sql, EntityColumnMapping mapping,
                                          Map<String, Object> row, Object fallback) {
                if ("custom".equals(sql.getSql())) return row.get("name");
                return parser.invokeOrDefault(sql, mapping, row, fallback);
            }
        };
        var before = EventTestEntity.of("first", 7);
        var evaluate = invoker.bind(eventMapping(), before, () -> Map.of("name", "first", "age", 7));
        assertEquals("first", evaluate.apply(NativeSql.of("custom"), "name"));
        assertEquals(7, evaluate.apply(NativeSql.of("c_age"), "age"));
        assertNull(evaluate.apply(NativeSql.of("null"), "age"));
        assertEquals(7, evaluate.apply(NativeSql.of("unsupported()"), "age"));
    }

    @Test
    public void parserReadsExtensionsThroughOrmAndKeepsRowsIndependent() {
        var invoker = new JSqlParserSqlExpressionInvoker();
        var mapping = eventMapping(ExtendableEntity.class);
        for (int age : new int[]{7, 12}) {
            var before = new ExtendableEntity<>();
            before.setExtension("age", age);
            var evaluate = invoker.bind(mapping, before, () -> { throw new AssertionError(); });
            assertEquals(age, evaluate.apply(NativeSql.of("c_age"), "age"));
            assertEquals(age, evaluate.apply(NativeSql.of("unsupported()"), "age"));
        }
    }

    @Test
    public void customPropertyReaderControlsBothTheSourceColumnAndFallback() {
        var before = EventTestEntity.of("first", 1);
        var custom = mock(ObjectPropertyOperator.class);
        doReturn(Optional.of(99)).when(custom).getProperty(before, "age");
        var original = GlobalConfig.getPropertyOperator();
        try {
            GlobalConfig.setPropertyOperator(custom);
            var invoker = new JSqlParserSqlExpressionInvoker();
            var copies = new AtomicInteger();
            var evaluate = invoker.bind(eventMapping(), before, () -> {
                copies.incrementAndGet();
                return Map.of("id", "legacy", "c_age", 1, "age", 1);
            });
            assertEquals(99, evaluate.apply(NativeSql.of("c_age"), "age"));
            assertEquals(99, evaluate.apply(NativeSql.of("unsupported()"), "age"));
            assertNull(evaluate.apply(NativeSql.of("null"), "age"));
            assertEquals(0, copies.get());
            assertEquals("legacy", evaluate.apply(NativeSql.of("id"), "name"));
            assertEquals(99, evaluate.apply(NativeSql.of("age"), "age"));
            assertEquals(99, evaluate.apply(NativeSql.of("missing"), "age"));
            assertEquals(1, copies.get());
        } finally {
            GlobalConfig.setPropertyOperator(original);
        }
    }

    public static class CountedEntity extends EventTestEntity {
        int ageReads;
        int nameReads;

        @Override
        public Integer getAge() {
            ageReads++;
            return super.getAge();
        }

        @Override
        public String getName() {
            nameReads++;
            return super.getName();
        }
    }

    @Test
    public void nativeExpressionsOnlyReadVisitedColumnsFromTheOriginalRow() {
        var listener = new EntityEventListener(event -> {}, new DefaultEntityEventListenerConfigure());
        listener.setExpressionInvoker(new JSqlParserSqlExpressionInvoker());
        var before = new CountedEntity();
        before.setAge(7);
        var columns = new LinkedHashMap<String, Object>();
        columns.put("c_name", NativeSql.of("?", "new"));
        columns.put("c_age", NativeSql.of("case when c_name is null then null else age end"));
        var context = EventContext.create()
            .set(MappingContextKeys.columnMapping, eventMapping(CountedEntity.class))
            .set(MappingContextKeys.updateColumnInstance, columns);
        var after = (CountedEntity) listener.createAfterData(List.of(before), context).get(0);
        assertEquals("new", after.getName());
        assertNull(after.getAge());
        // 独立的 after 副本读取各属性一次，只有命中的条件再读取一次 name。
        assertEquals(1, before.ageReads);
        assertEquals(2, before.nameReads);

        columns.put("c_age", NativeSql.of("unknown_function(age)"));
        after = (CountedEntity) listener.createAfterData(List.of(before), context).get(0);
        assertEquals(Integer.valueOf(7), after.getAge());
        assertEquals(3, before.ageReads);
        assertEquals(3, before.nameReads);

        // 老版本映射包含未声明为列的属性，真正缺失的键也不能当作 SQL NULL。
        before.setId("legacy");
        columns.put("c_name", NativeSql.of("coalesce(id, 'missing')"));
        columns.put("c_age", NativeSql.of("coalesce(missing_column, 0)"));
        after = (CountedEntity) listener.createAfterData(List.of(before), context).get(0);
        assertEquals("legacy", after.getName());
        assertEquals(Integer.valueOf(7), after.getAge());
    }

    @Test
    public void prepareRetainsPerRowNativeValuesWithoutInvokingTheEvaluatorAgain() {
        var config = new DefaultEntityEventListenerConfigure();
        config.enable(EventTestEntity.class, EntityEventType.modify, EntityEventPhase.prepare);
        var listener = new EntityEventListener(event -> {}, config);
        var calls = new AtomicInteger();
        listener.setExpressionInvoker((sql, mapping, row) -> {
            calls.incrementAndGet();
            return "first".equals(row.get("name")) ? 9 : null;
        });
        var columns = new LinkedHashMap<String, Object>();
        columns.put("c_age", NativeSql.of("c_age+2"));
        var context = EventContext.create()
            .set(MappingContextKeys.columnMapping, eventMapping())
            .set(MappingContextKeys.updateColumnInstance, columns);
        List<Object> before = List.of(EventTestEntity.of("first", 7), EventTestEntity.of("second", 12));
        var after = listener.createAfterData(before, context);
        after.forEach(item -> ((EventTestEntity) item).setAge(90));
        listener.prepareUpdateInstance(before, after, context);
        assertEquals(Integer.valueOf(9), ((EventTestEntity) after.get(0)).getAge());
        assertEquals(Integer.valueOf(12), ((EventTestEntity) after.get(1)).getAge());
        assertEquals(2, calls.get());
    }

    @Test
    public void prepareRestoresOnlyProjectedCellsIncludingSqlNull() {
        var config = new DefaultEntityEventListenerConfigure();
        config.enable(EventTestEntity.class, EntityEventType.modify, EntityEventPhase.prepare);
        var listener = new EntityEventListener(event -> {}, config);
        listener.setExpressionInvoker(new JSqlParserSqlExpressionInvoker());
        var first = EventTestEntity.of("first", 7);
        var middle = EventTestEntity.of("middle", 8);
        var last = EventTestEntity.of("last", 9);
        List<Object> before = List.of(first, middle, last);
        var rows = List.of(new LinkedHashMap<String, Object>(), new LinkedHashMap<String, Object>(),
                           new LinkedHashMap<String, Object>());
        rows.get(0).put("c_age", 11);
        rows.get(1).put("c_age", NativeSql.of("null"));
        rows.get(2).put("c_age", NativeSql.of("unknown_function(age)"));
        var batch = ContextKey.<Function<Object, Map<String, Object>>>of(MappingContextKeys.BATCH_UPDATE_VALUES);
        var context = EventContext.create()
            .set(MappingContextKeys.columnMapping, eventMapping())
            .set(MappingContextKeys.updateColumnInstance, new LinkedHashMap<>())
            .set(batch, old -> rows.get(before.indexOf(old)));
        var after = listener.createAfterData(before, context);
        after.forEach(item -> ((EventTestEntity) item).setAge(42));
        listener.prepareUpdateInstance(before, after, context);
        assertEquals(Integer.valueOf(42), ((EventTestEntity) after.get(0)).getAge());
        assertEquals(42, rows.get(0).get("c_age"));
        assertNull(((EventTestEntity) after.get(1)).getAge());
        assertEquals(Integer.valueOf(9), ((EventTestEntity) after.get(2)).getAge());
        assertTrue(rows.get(1).get("c_age") instanceof NativeSql);
        assertTrue(rows.get(2).get("c_age") instanceof NativeSql);
    }

    @Test
    public void prepareReplacesPhysicalAssignmentWithoutAddingAnAlias() {
        var columns = new LinkedHashMap<String, Object>();
        columns.put("c_name", "input");
        var context = EventContext.create()
            .set(MappingContextKeys.columnMapping, eventMapping())
            .set(MappingContextKeys.updateColumnInstance, columns);
        var listener = new EntityEventListener(event -> {}, new DefaultEntityEventListenerConfigure());
        listener.prepareUpdateInstance(List.of(EventTestEntity.of("old", 7)),
                                       List.of(EventTestEntity.of("prepared", 7)), context);
        assertEquals(Map.of("c_name", "prepared"), columns);
    }

    @Test
    public void projectExpressionsPerRowAndKeepPhysicalAssignmentsOnPrepare() {
        var mapping = eventMapping();
        var listener = new EntityEventListener(event -> {}, new DefaultEntityEventListenerConfigure());
        var assignments = Map.<String, java.util.function.UnaryOperator<Object>>of("c_name", new UpdateAssignments.IfNull("new"),
                                                "c_age", new UpdateAssignments.Increment(2));
        var submitted = new LinkedHashMap<String, Object>(assignments);
        submitted.put("excluded", "input");
        var columns = new LinkedHashMap<String, Object>();
        var context = EventContext.create()
            .set(MappingContextKeys.submittedValues, submitted)
            .set(MappingContextKeys.columnMapping, mapping)
            .set(EntityEventListener.updateExpressions, assignments)
            .set(MappingContextKeys.updateColumnInstance, columns);
        List<Object> before = List.of(EventTestEntity.of("old", 7), EventTestEntity.of(null, null));
        var after = listener.createAfterData(before, context);
        var first = (EventTestEntity) after.get(0);
        var second = (EventTestEntity) after.get(1);
        assertEquals("old", first.getName());
        assertEquals(Integer.valueOf(9), first.getAge());
        assertEquals("new", second.getName());
        assertNull(second.getAge());
        assertEquals(submitted, listener.submittedValues(context));
        assertTrue(columns.isEmpty());

        // 即使 prepare 修改了实体，更新仍使用数据库当前值，不追加别名赋值。
        first.setAge(100);
        listener.prepareUpdateInstance(before.subList(0, 1), after.subList(0, 1), context);
        assertEquals(Integer.valueOf(9), first.getAge());
        first.setAge(null);
        second.setName("edited");
        listener.prepareUpdateInstance(before, after, context);
        assertEquals(Integer.valueOf(9), first.getAge());
        assertEquals("new", second.getName());
        assertTrue(columns.isEmpty());
        assertEquals(Integer.valueOf(7), ((EventTestEntity) before.get(0)).getAge());
    }

    @Test
    public void verifiesChangedRowCountsAgainstTheOriginalKeysBeforePublishing() {
        var config = new DefaultEntityEventListenerConfigure();
        config.enable(EventTestEntity.class);
        var published = new ArrayList<Object>();
        var listener = new EntityEventListener(published::add, config);
        var mapping = eventMapping();
        var key = new RDBColumnMetadata();
        key.setName("pk");
        key.setAlias("id");
        key.setPrimaryKey(true);
        ((RDBTableMetadata) mapping.getTable()).addColumn(key);
        mapping.addMapping("pk", "id");
        var a = EventTestEntity.of("same", 1);
        a.setId("a");
        var old = EventTestEntity.of("old", 2);
        old.setId("b");
        var b = EventTestEntity.of("new", 2);
        b.setId("b");
        var repo = mock(SyncRepository.class);
        var context = EventContext.create()
            .set(MappingContextKeys.repository, repo)
            .set(MappingContextKeys.columnMapping, mapping)
            .set(ContextKey.<Function<Object, Map<String, Object>>>of(MappingContextKeys.BATCH_UPDATE_VALUES),
                 ignored -> Map.of())
            .set(EntityEventListener.readyToUpdateBeforeContextKey, List.of(a, old))
            .set(EntityEventListener.readyToUpdateAfterContextKey, List.of(a, b))
            .set(MappingContextKeys.result(1));
        doReturn(List.of(b, a)).when(repo).findById(List.of("a", "b"));
        listener.onEvent(MappingEventTypes.update_after, context);
        assertEquals(1, published.size());
        context.set(MappingContextKeys.result(0))
            .set(EntityEventListener.readyToUpdateBeforeContextKey, List.of(a, b));
        listener.onEvent(MappingEventTypes.update_after, context);
        assertEquals(2, published.size());
        context.set(EntityEventListener.readyToUpdateBeforeContextKey, List.of(a, old));
        doReturn(List.of(a, old)).when(repo).findById(List.of("a", "b"));
        assertThrows(java.util.ConcurrentModificationException.class,
            () -> listener.onEvent(MappingEventTypes.update_after, context));
        doReturn(List.of(b)).when(repo).findById(List.of("a", "b"));
        assertThrows(java.util.ConcurrentModificationException.class,
            () -> listener.onEvent(MappingEventTypes.update_after, context));
        assertEquals(2, published.size());
    }

    @Test
    public void testNullableExtensionsDoNotBreakOrdinaryModifyEvent() {
        DefaultEntityEventListenerConfigure configure = new DefaultEntityEventListenerConfigure();
        configure.enable(NullableExtensions.class);
        List<Object> published = new ArrayList<>();
        EntityEventListener listener = new EntityEventListener(published::add, configure);
        EntityColumnMapping mapping = mock(EntityColumnMapping.class);
        doReturn(NullableExtensions.class).when(mapping).getEntityType();
        List<Object> before = List.of(new NullableExtensions());
        List<Object> after = List.of(new NullableExtensions());
        Map<String, Object> columns = new LinkedHashMap<>();
        columns.put("name", "updated");
        columns.put("description", null);
        // Use the ordinary update-after context without a CRUD interceptor or submittedValues key.
        EventContext context = EventContext.create()
            .set(MappingContextKeys.repository, mock(SyncRepository.class))
            .set(MappingContextKeys.columnMapping, mapping)
            .set(MappingContextKeys.instance(new NullableExtensions()))
            .set(MappingContextKeys.updateColumnInstance, columns)
            .set(EntityEventListener.readyToUpdateBeforeContextKey, before)
            .set(EntityEventListener.readyToUpdateAfterContextKey, after);

        listener.onEvent(MappingEventTypes.update_after, context);

        assertEquals(1, published.size());
        EntityModifyEvent<?> event = (EntityModifyEvent<?>)
            ((GenericsPayloadApplicationEvent<?>) published.get(0)).getPayload();
        assertSame(before, event.getBefore());
        assertSame(after, event.getAfter());
        assertEquals(columns, event.getSubmittedValues());
        columns.put("name", "later");
        assertEquals("updated", event.getSubmittedValues().get("name"));
        assertTrue(event.getSubmittedValues().containsKey("description"));
        assertNull(event.getSubmittedValues().get("description"));
    }

    public static class NullableExtensions extends ExtendableEntity<String> {
        @Override
        public Map<String, Object> extensions() {
            return null;
        }
    }

    @Test
    public void testOriginalPatchSurvivesOmissionAndSnapshotsContainersAndNulls() {
        EntityEventListener listener = new EntityEventListener(event -> { }, new DefaultEntityEventListenerConfigure());
        ExtendableEntity<String> input = new ExtendableEntity<>();
        Map<String, Object> nested = new LinkedHashMap<>();
        nested.put("clear", null);
        nested.put("list", new ArrayList<>(List.of("before")));
        input.setExtension("virtual", nested);
        Map<String, Object> original = new LinkedHashMap<>();
        original.put("name", null);
        EventContext context = EventContext.create()
            .set(MappingContextKeys.instance(input))
            .set(MappingContextKeys.submittedValues, original)
            .set(MappingContextKeys.updateColumnInstance, Map.of());

        Map<String, Object> submitted = listener.submittedValues(context);
        nested.put("clear", "later");
        original.put("name", "later");
        assertTrue(submitted.containsKey("name"));
        assertNull(submitted.get("name"));
        assertNull(((Map<?, ?>) submitted.get("virtual")).get("clear"));
        assertThrows(UnsupportedOperationException.class, () -> submitted.put("new", "value"));
        assertThrows(UnsupportedOperationException.class, () -> ((Map<String, Object>) submitted.get("virtual")).put("new", "value"));
        assertSame(submitted, listener.submittedValues(context));
        assertEquals(submitted, new EntityPrepareModifyEvent<>(List.of(), List.of(), ExtendableEntity.class, submitted).getSubmittedValues());
        assertEquals(submitted, new EntityBeforeModifyEvent<>(List.of(), List.of(), ExtendableEntity.class, submitted).getSubmittedValues());
        assertEquals(submitted, new EntityModifyEvent<>(List.of(), List.of(), ExtendableEntity.class, submitted).getSubmittedValues());
    }

    @Test
    public void testExistingConstructorsKeepEmptySubmissionContract() {
        assertTrue(new EntityPrepareModifyEvent<>(List.of(), List.of(), ExtendableEntity.class).getSubmittedValues().isEmpty());
        assertTrue(new EntityBeforeModifyEvent<>(List.of(), List.of(), ExtendableEntity.class).getSubmittedValues().isEmpty());
        assertTrue(new EntityModifyEvent<>(List.of(), List.of(), ExtendableEntity.class).getSubmittedValues().isEmpty());
    }
}
