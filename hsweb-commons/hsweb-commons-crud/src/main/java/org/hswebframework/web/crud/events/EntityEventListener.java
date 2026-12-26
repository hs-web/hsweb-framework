package org.hswebframework.web.crud.events;


import lombok.RequiredArgsConstructor;
import lombok.Setter;
import org.apache.commons.collections4.CollectionUtils;
import org.apache.commons.collections4.MapUtils;
import org.hswebframework.ezorm.core.Extendable;
import org.hswebframework.ezorm.core.param.QueryParam;
import org.hswebframework.ezorm.rdb.events.EventListener;
import org.hswebframework.ezorm.rdb.events.*;
import org.hswebframework.ezorm.rdb.executor.NullValue;
import org.hswebframework.ezorm.rdb.mapping.*;
import org.hswebframework.ezorm.rdb.mapping.events.MappingContextKeys;
import org.hswebframework.ezorm.rdb.mapping.events.MappingEventTypes;
import org.hswebframework.ezorm.rdb.mapping.events.ReactiveResultHolder;
import org.hswebframework.ezorm.rdb.metadata.RDBColumnMetadata;
import org.hswebframework.ezorm.rdb.operator.builder.fragments.NativeSql;
import org.hswebframework.ezorm.rdb.operator.dml.update.UpdateAssignments;
import org.hswebframework.ezorm.rdb.utils.PropertyUtils;
import org.hswebframework.web.api.crud.entity.Entity;
import org.hswebframework.web.bean.FastBeanCopier;
import org.hswebframework.web.event.AsyncEvent;
import org.hswebframework.web.event.GenericsPayloadApplicationEvent;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.core.Ordered;
import reactor.core.publisher.Mono;
import reactor.function.Function3;

import java.util.*;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BiFunction;
import java.util.function.Function;
import java.util.function.Supplier;
import java.util.function.UnaryOperator;

import static org.hswebframework.web.crud.events.EntityEventHelper.publishEvent;

@SuppressWarnings("all")
@RequiredArgsConstructor
public class EntityEventListener implements EventListener, Ordered {

    public static final ContextKey<List<Object>> readyToDeleteContextKey = ContextKey.of("readyToDelete");
    //更新前的数据
    public static final ContextKey<List<Object>> readyToUpdateBeforeContextKey = ContextKey.of("readyToUpdateBefore");
    //更新后的数据
    public static final ContextKey<List<Object>> readyToUpdateAfterContextKey = ContextKey.of("readyToUpdateAfter");
    // 原子列按旧值计算，排除列保留旧值。旧 ORM 的普通更新没有这个可选键。
    static final ContextKey<Map<String, UnaryOperator<Object>>> updateExpressions =
            ContextKey.of(MappingContextKeys.UPDATE_EXPRESSIONS);
    private static final ContextKey<Function<Object, Map<String, Object>>> batchValues =
        ContextKey.of(MappingContextKeys.BATCH_UPDATE_VALUES);
    private static final ContextKey<Supplier<List<Object>>> batchSnapshot =
        ContextKey.of(MappingContextKeys.BATCH_UPDATE_SNAPSHOT);
    private static final ContextKey<List<Map<String, Object>>> submittedRows = ContextKey.of("entitySubmittedRows");
    private static final ContextKey<Map<String, Object[]>> projectedValues = ContextKey.of("entityProjectedValues");
    // 同一列可能只有部分行是表达式，不能把普通赋值与表达式求出的 SQL NULL 混为一谈。
    private static final Object NOT_PROJECTED = new Object();
    private static final ContextKey<Map<String, Object>> submittedValuesContextKey = ContextKey.of("entitySubmittedValues");

    private final ApplicationEventPublisher eventPublisher;

    private final EntityEventListenerConfigure listenerConfigure;

    @Setter
    private SqlExpressionInvoker expressionInvoker;

    @Override
    public String getId() {
        return "entity-listener";
    }

    @Override
    public String getName() {
        return "实体变更事件监听器";
    }

    @Override
    public void onEvent(EventType type, EventContext context) {

        if (context.get(MappingContextKeys.error).isPresent()) {
            return;
        }
        EntityColumnMapping mapping = context.get(MappingContextKeys.columnMapping).orElse(null);
        Class<Entity> entityType;

        if (mapping == null ||
                !Entity.class.isAssignableFrom(entityType = (Class) mapping.getEntityType()) ||
                !listenerConfigure.isEnabled(entityType)) {
            return;
        }

        // 查询之前
        if (type == MappingEventTypes.select_before) {
            handleQueryBefore(mapping, context);
        }
        // 查询包装列
        else if (type == MappingEventTypes.select_wrapper_column) {

        }
        // 查询包装对象完成
        else if (type == MappingEventTypes.select_wrapper_done) {

        }
        // 查询完成
        else if (type == MappingEventTypes.select_done) {

        }
        // insert
        else if (type == MappingEventTypes.insert_before) {
            boolean single = context.get(MappingContextKeys.type).map("single"::equals).orElse(false);
            if (single) {
                handleSingleOperation(mapping.getEntityType(),
                        EntityEventType.create,
                        context,
                        EntityPrepareCreateEvent::new,
                        EntityBeforeCreateEvent::new,
                        EntityCreatedEvent::new);
            } else {
                handleBatchOperation(mapping.getEntityType(),
                        EntityEventType.create,
                        context,
                        EntityPrepareCreateEvent::new,
                        EntityBeforeCreateEvent::new,
                        EntityCreatedEvent::new);
            }
        } else if (type == MappingEventTypes.insert_after) {
            boolean single = context.get(MappingContextKeys.type).map("single"::equals).orElse(false);
            if (single) {
                handleSingleOperationAfter(mapping.getEntityType(),
                        EntityEventType.create,
                        context,
                        EntityCreatedEvent::new);
            } else {
                handleBatchOperationAfter(mapping.getEntityType(),
                        EntityEventType.create,
                        context,
                        EntityCreatedEvent::new);
            }
        }
        // save
        else if (type == MappingEventTypes.save_before) {
            boolean single = context.get(MappingContextKeys.type).map("single"::equals).orElse(false);
            if (single) {
                handleSingleOperation(mapping.getEntityType(),
                        EntityEventType.save,
                        context,
                        EntityPrepareSaveEvent::new,
                        EntityBeforeSaveEvent::new,
                        EntitySavedEvent::new);
            } else {
                handleBatchOperation(mapping.getEntityType(),
                        EntityEventType.save,
                        context,
                        EntityPrepareSaveEvent::new,
                        EntityBeforeSaveEvent::new,
                        EntitySavedEvent::new);
            }
        } else if (type == MappingEventTypes.save_after) {
            boolean single = context.get(MappingContextKeys.type).map("single"::equals).orElse(false);
            if (single) {
                handleSingleOperationAfter(mapping.getEntityType(),
                        EntityEventType.save,
                        context,
                        EntitySavedEvent::new);
            } else {
                handleBatchOperationAfter(mapping.getEntityType(),
                        EntityEventType.save,
                        context,
                        EntitySavedEvent::new);
            }
        }
        // update
        else if (type == MappingEventTypes.update_before) {
            handleUpdateBefore(context);
        } else if (type == MappingEventTypes.update_after) {
            handleUpdateAfter(context);
        }
        // delete
        else if (type == MappingEventTypes.delete_before) {
            handleDeleteBefore(entityType, context);
        } else if (type == MappingEventTypes.delete_after) {
            handleDeleteAfter(context);
        }
    }

    protected void handleQueryBefore(EntityColumnMapping mapping, EventContext context) {
        context.get(MappingContextKeys.reactiveResultHolder)
                .ifPresent(holder -> {
                    context.get(MappingContextKeys.queryOaram)
                            .ifPresent(queryParam -> {
                                EntityBeforeQueryEvent event = new EntityBeforeQueryEvent<>(queryParam, mapping.getEntityType());
                                eventPublisher.publishEvent(new GenericsPayloadApplicationEvent<>(this, event, mapping.getEntityType()));
                                holder
                                        .before(
                                                event.getAsync()
                                        );
                            });
                });
    }

    protected List<Object> createAfterData(List<Object> olds,
                                           EventContext context) {
        List<Object> newValues = new ArrayList<>(olds.size());

        EntityColumnMapping mapping = context
                .get(MappingContextKeys.columnMapping)
                .orElseThrow(UnsupportedOperationException::new);

        var common = context.get(MappingContextKeys.updateColumnInstance).orElse(Collections.emptyMap());
        var batch = context.get(batchValues).orElse(null);
        List<Map<String, Object>> submitted = batch == null ? null : new ArrayList<>(olds.size());

        var rules = context.get(updateExpressions).orElse(Collections.emptyMap());
        boolean prepare = isEnabled(mapping.getEntityType(), EntityEventType.modify, EntityEventPhase.prepare);
        Map<String, Object[]> projected = new HashMap<>();
        for (Object old : olds) {
            Map<String, Object> columns = batch == null ? common : batch.apply(old);
            if (submitted != null) {
                Map<String, Object> snapshot = new LinkedHashMap<>();
                columns.forEach((key, value) -> snapshot.put(key, snapshotSubmittedValue(value)));
                submitted.add(Collections.unmodifiableMap(snapshot));
            }
            // 普通更新的原子列与排除列由上下文提供。逐行更新的表达式直接保留在对应行中。
            if (!rules.isEmpty()) {
                columns = new LinkedHashMap<>(columns);
                columns.putAll(rules);
            }
            BiFunction<NativeSql, String, Object> evaluate = null;
            Object data = FastBeanCopier.copy(old, mapping.newInstance());
            for (Map.Entry<String, Object> entry : columns.entrySet()) {

                RDBColumnMetadata column = mapping.getColumnByName(entry.getKey()).orElse(null);
                if (column == null) {
                    continue;
                }

                String property = column.getAlias();
                Object value = entry.getValue();
                if (batch != null && value == null) continue;
                UnaryOperator<Object> compute = rules.get(entry.getKey());
                if (value instanceof UpdateAssignments.Expression expression) compute = expression;
                if (compute != null) {
                    value = compute.apply(PropertyUtils.getProperty(old, property, mapping).orElse(null));
                }
                // setIfNull 仅在旧值为空时返回其操作数，原生操作数与直接 set 共用行求值器。
                boolean readOnly = compute != null || value instanceof NativeSql;
                if (value instanceof NativeSql sql) {
                    if (evaluate == null && expressionInvoker != null) {
                        evaluate = expressionInvoker.bind(mapping, old, () -> createFullMapping(old, mapping));
                    }
                    value = evaluate == null
                        ? PropertyUtils.getProperty(old, property, mapping).orElse(null)
                        : evaluate.apply(sql, property);
                }
                if (value instanceof NullValue) value = null;
                PropertyUtils.setProperty(data, property, value, mapping);

                if (prepare && readOnly) {
                    projected.computeIfAbsent(property, key -> {
                        Object[] values = new Object[olds.size()];
                        Arrays.fill(values, NOT_PROJECTED);
                        return values;
                    })[newValues.size()] = value;
                }
            }
            newValues.add(data);
        }
        if (submitted != null && !submitted.isEmpty()) {
            context.set(submittedRows, List.copyOf(submitted));
            var shared = new LinkedHashMap<>(submitted.get(0));
            for (var row : submitted) {
                // 同一列的显式空值可能各自携带独立的 JDBC 类型标记。
                shared.entrySet().removeIf(entry -> {
                    Object value = row.get(entry.getKey());
                    if (value instanceof NullValue && entry.getValue() instanceof NullValue) return false;
                    return !row.containsKey(entry.getKey()) || !Objects.equals(entry.getValue(), value);
                });
                if (shared.isEmpty()) break;
            }
            context.set(submittedValuesContextKey, Collections.unmodifiableMap(shared));
        }
        if (!projected.isEmpty()) context.set(projectedValues, projected);
        return newValues;
    }

    protected Map<String, Object> createFullMapping(Object old, EntityColumnMapping mapping) {
        Map<String, Object> map = FastBeanCopier.copy(old, new HashMap<>());

        // Bean 拷贝会省略 null。已映射的空列仍需参与 IS NULL 和 COALESCE 求值。
        mapping.getColumnPropertyMapping().forEach((column, property) -> {
            map.putIfAbsent(property, null);
            map.put(column, map.get(property));
        });

        return map;
    }

    protected Mono<Void> sendUpdateEvent(List<Object> before,
                                         List<Object> after,
                                         Class<Object> type,
                                         Function3<List<Object>, List<Object>, Class<Object>, AsyncEvent> mapper) {

        return publishEvent(this,
                type,
                () -> mapper.apply(before, after, type),
                eventPublisher::publishEvent);
    }

    /**
     * Original partial-update input survives physical-column omission. The entity bridge owns
     * Extendable semantics; EasyORM only carries the generic changed-values snapshot.
     * A null extension map retains the existing empty-extension semantics.
     */
    protected Map<String, Object> submittedValues(EventContext context) {
        return context.get(submittedValuesContextKey).orElseGet(() -> {
            Map<String, Object> values = new LinkedHashMap<>();
            context.get(MappingContextKeys.instance).filter(Extendable.class::isInstance)
                .map(Extendable.class::cast).map(Extendable::extensions).ifPresent(values::putAll);
            values.putAll(context.get(MappingContextKeys.submittedValues)
                .orElseGet(() -> context.get(MappingContextKeys.updateColumnInstance).orElse(Collections.emptyMap())));
            values.replaceAll((key, value) -> snapshotSubmittedValue(value));
            Map<String, Object> immutable = Collections.unmodifiableMap(values);
            context.set(submittedValuesContextKey, immutable);
            return immutable;
        });
    }

    private static Object snapshotSubmittedValue(Object value) {
        if (value instanceof Map<?, ?> map) {
            Map<Object, Object> result = new LinkedHashMap<>();
            map.forEach((key, item) -> result.put(key, snapshotSubmittedValue(item)));
            return Collections.unmodifiableMap(result);
        }
        if (value instanceof Collection<?> collection) {
            List<Object> result = new ArrayList<>(collection.size());
            collection.forEach(item -> result.add(snapshotSubmittedValue(item)));
            return Collections.unmodifiableList(result);
        }
        return value;
    }

    protected Mono<Void> sendDeleteEvent(List<Object> olds,
                                         Class<Object> type,
                                         BiFunction<List<Object>, Class<Object>, AsyncEvent> eventBuilder) {
        return publishEvent(this,
                type,
                () -> eventBuilder.apply(olds, type),
                eventPublisher::publishEvent);
    }

    // 回填修改后的字段到准备更新的数据中
    // 用于实现通过事件来修改即将被修改的数据
    protected void prepareUpdateInstance(List<Object> before, List<Object> after, EventContext ctx) {
        Map<String, Object> instance = ctx
                .get(MappingContextKeys.updateColumnInstance)
                .orElse(null);
        if (instance == null || before.size() != after.size()) {
            return;
        }
        EntityColumnMapping mapping = ctx
                .get(MappingContextKeys.columnMapping)
                .orElseThrow(UnsupportedOperationException::new);

        // prepare 只能回填普通字段，后续事件仍按只读规则展示原子列和排除列。
        ctx.get(projectedValues).ifPresent(columns -> columns.forEach((property, values) -> {
            for (int i = 0; i < after.size(); i++) {
                if (values[i] != NOT_PROJECTED) {
                    PropertyUtils.setProperty(after.get(i), property, values[i], mapping);
                }
            }
        }));
        var batch = ctx.get(batchValues).orElse(null);
        if (batch != null) {
            for (int i = 0; i < before.size(); i++) {
                applyPreparedRow(before.get(i), after.get(i), batch.apply(before.get(i)), mapping, ctx);
            }
        } else if (before.size() == 1) {
            applyPreparedRow(before.get(0), after.get(0), instance, mapping, ctx);
        }
    }

    private void applyPreparedRow(Object beforeEntity, Object afterEntity, Map<String, Object> instance,
                                  EntityColumnMapping mapping, EventContext ctx) {
        Map<String, Object> copy = new HashMap<>(instance);
        var expressions = ctx.get(updateExpressions).orElse(Collections.emptyMap());

        // Bean 转 Map 会丢失 null。遍历映射列，区分 Prepare 清空、显式置空与未提交的空字段。
        for (var entry : mapping.getColumnPropertyMapping().entrySet()) {
            RDBColumnMetadata column = mapping.getColumnByName(entry.getKey()).orElse(null);
            if (column == null || !column.isUpdatable() || column.isPrimaryKey()) continue;

            String property = entry.getValue();
            String key = copy.containsKey(property) ? property : column.getName();
            Object origin = copy.remove(key);
            // 事件中的预期值不能替代数据库按当前列值执行的表达式。
            if (origin instanceof NativeSql || origin instanceof UpdateAssignments.Expression
                || expressions.containsKey(column.getName())) continue;

            Object value = PropertyUtils.getProperty(afterEntity, property, mapping).orElse(null);
            if (origin == null && Objects.equals(value,
                    PropertyUtils.getProperty(beforeEntity, property, mapping).orElse(null))) continue;
            instance.put(key, value == null ? NullValue.of(column.getType()) : value);
        }

        DSLUpdate<?, ?> operator = ctx
                .get(ContextKeys.<DSLUpdate<?, ?>>source())
                .orElse(null);

        if (ctx.get(batchValues).isPresent()) {
            // 批量更新只移除当前行未映射的项，不能排除其它行的同名列。
            copy.keySet().forEach(instance::remove);
        } else if (operator != null && MapUtils.isNotEmpty(copy)) {
            for (Map.Entry<String, Object> entry : copy.entrySet()) {
                Object val = entry.getValue();
                if (val instanceof NullValue || val instanceof NativeSql) {
                    continue;
                }
                operator.excludes(entry.getKey());
            }

        }

    }

    // 阻塞式更新
    protected void handleUpdateAfter(EventContext context) {
        Object repo = context.get(MappingContextKeys.repository).orElse(null);
        if (repo instanceof SyncRepository<?, ?>) {
            List<Object> before = context.get(readyToUpdateBeforeContextKey).orElse(null);
            List<Object> after = context.get(readyToUpdateAfterContextKey).orElse(null);
            if (before == null || after == null) {
                return;
            }
            EntityColumnMapping mapping = context
                    .get(MappingContextKeys.columnMapping)
                    .orElseThrow(UnsupportedOperationException::new);
            Class entityType = (Class) mapping.getEntityType();
            if (isEnabled(entityType, EntityEventType.modify, EntityEventPhase.after)) {
                block(publishModify(context, entityType, context.get(MappingContextKeys.result).orElse(null)));
            }
        }
    }

    // 阻塞式删除
    protected void handleDeleteAfter(EventContext context) {
        Object repo = context.get(MappingContextKeys.repository).orElse(null);
        if (repo instanceof SyncRepository<?, ?>) {
            List<Object> deleted = context.get(readyToDeleteContextKey).orElse(null);
            if (deleted == null) {
                return;
            }
            EntityColumnMapping mapping = context
                    .get(MappingContextKeys.columnMapping)
                    .orElseThrow(UnsupportedOperationException::new);
            Class entityType = (Class) mapping.getEntityType();
            if (isEnabled(entityType, EntityEventType.delete, EntityEventPhase.after)) {
                block(sendDeleteEvent(deleted, entityType, EntityDeletedEvent::new));
            }
        }
    }


    @Override
    public boolean requiresBatchUpdateSnapshot(Class<?> entityType) {
        return Entity.class.isAssignableFrom(entityType) && listenerConfigure.isEnabled((Class) entityType)
            && isEnabled(entityType, EntityEventType.modify,
                         EntityEventPhase.prepare, EntityEventPhase.before, EntityEventPhase.after);
    }

    protected void handleUpdateBefore(DSLUpdate<?, ?> update, EventContext context) {
        Object repo = context.get(MappingContextKeys.repository).orElse(null);
        EntityColumnMapping mapping = context
                .get(MappingContextKeys.columnMapping)
                .orElseThrow(UnsupportedOperationException::new);
        Class entityType = (Class) mapping.getEntityType();
        if (repo instanceof ReactiveRepository) {
            ReactiveResultHolder holder = context.get(MappingContextKeys.reactiveResultHolder).orElse(null);
            if (holder == null) return;
            boolean prepare = isEnabled(entityType, EntityEventType.modify, EntityEventPhase.prepare);
            boolean before = isEnabled(entityType, EntityEventType.modify, EntityEventPhase.before);
            boolean after = isEnabled(entityType, EntityEventType.modify, EntityEventPhase.after);
            if (!prepare && !before && !after) return;

            holder.before(doAsyncEvent(() -> context.get(batchSnapshot)
                .map(Supplier::get)
                .map(Mono::just)
                .orElseGet(() -> ((ReactiveRepository<Object, ?>) repo)
                    .createQuery().setParam(update.toQueryParam()).fetch().collectList())
                .flatMap(rows -> {
                    if (rows.isEmpty()) return Mono.empty();
                    List<Object> changed = createAfterData(rows, context);
                    context.set(readyToUpdateBeforeContextKey, rows);
                    context.set(readyToUpdateAfterContextKey, changed);
                    if (!prepare) return Mono.empty();

                    // 同步监听器可直接编辑实体，无需注册异步任务。
                    return sendUpdateEvent(rows, changed, entityType,
                        (old, fresh, type) -> new EntityPrepareModifyEvent(old, fresh, type, submittedValues(context), context.get(submittedRows).orElse(null)))
                        .then(Mono.fromRunnable(() -> prepareUpdateInstance(rows, changed, context)));
                })));
            if (before) {
                holder.invoke(doAsyncEvent(() -> sendPreparedUpdate(context, entityType,
                    (old, fresh, type) -> new EntityBeforeModifyEvent(old, fresh, type, submittedValues(context), context.get(submittedRows).orElse(null)))));
            }
            if (after) {
                holder.after(result -> doAsyncEvent(() -> publishModify(context, entityType, result)));
            }
        } else if (repo instanceof SyncRepository) {
            if (isEnabled(entityType, EntityEventType.modify, EntityEventPhase.prepare, EntityEventPhase.before, EntityEventPhase.after)) {
                SyncRepository<Object, ?> syncRepository = ((SyncRepository<Object, ?>) repo);
                List<Object> before = context.get(batchSnapshot)
                    .map(Supplier::get)
                    .orElseGet(() -> syncRepository.createQuery().setParam(update.toQueryParam()).fetch());
                if (before.isEmpty()) {
                    return;
                }
                List<Object> after = createAfterData(before, context);
                context.set(readyToUpdateBeforeContextKey, before);
                context.set(readyToUpdateAfterContextKey, after);

                // prepare
                if (isEnabled(entityType, EntityEventType.modify, EntityEventPhase.prepare)) {
                    EntityPrepareModifyEvent event = new EntityPrepareModifyEvent(before, after, entityType, submittedValues(context), context.get(submittedRows).orElse(null));
                    block(
                            sendUpdateEvent(before,
                                    after,
                                    entityType,
                                    (_list, _after, _type) -> event)
                    );

                    prepareUpdateInstance(before, after, context);
                }
                // before
                if (isEnabled(entityType, EntityEventType.modify, EntityEventPhase.before)) {
                    block(sendUpdateEvent(before,
                            after,
                            entityType,
                            (old, fresh, entityType0) -> new EntityBeforeModifyEvent(old, fresh, entityType0, submittedValues(context), context.get(submittedRows).orElse(null))));
                }

            }
        }
    }

    private Mono<Void> publishModify(EventContext context, Class<Object> type, Object result) {
        var before = context.get(readyToUpdateBeforeContextKey).orElse(null);
        var after = context.get(readyToUpdateAfterContextKey).orElse(null);
        if (before == null || after == null || before.isEmpty()) return Mono.empty();
        Mono<Void> verify = Mono.empty();
        if (context.get(batchValues).isPresent() && result instanceof Integer count && count != before.size()) {
            // 部分驱动仅统计值发生变化的行。只在计数不一致时，按快照主键批量核实目标与写入结果。
            // 不能复用原 WHERE，更新本身可能改变其中的状态列。
            if (count > before.size() || count < 0) return Mono.error(conflict(before.size(), count));
            verify = verifyUpdate(context, before, after, count);
        }
        return verify.then(Mono.defer(() -> sendUpdateEvent(before, after, type,
            (old, fresh, entityType) -> new EntityModifyEvent(old, fresh, entityType,
                submittedValues(context), context.get(submittedRows).orElse(null)))));
    }

    @SuppressWarnings("unchecked")
    private Mono<Void> verifyUpdate(EventContext context, List<Object> before, List<Object> after, int count) {
        var mapping = context.get(MappingContextKeys.columnMapping).orElseThrow();
        var primary = mapping.getTable().getColumns().stream().filter(RDBColumnMetadata::isPrimaryKey)
            .findFirst().orElseThrow();
        String key = mapping.getPropertyByColumnName(primary.getName()).orElseThrow();
        Function<Object, Object> id = row -> PropertyUtils.getProperty(row, key, mapping).orElseThrow();
        List<Object> ids = before.stream().map(id).toList();
        Object repo = context.get(MappingContextKeys.repository).orElseThrow();
        Mono<List<Object>> rows = repo instanceof SyncRepository
            ? Mono.fromSupplier(() -> ((SyncRepository<Object, Object>) repo).findById(ids))
            : ((ReactiveRepository<Object, Object>) repo).findById(ids).collectList();
        return rows.doOnNext(stored -> {
            var actual = new HashMap<Object, Object>();
            stored.forEach(row -> actual.put(id.apply(row), row));
            for (int i = 0; i < ids.size(); i++) {
                Object row = actual.get(ids.get(i));
                if (row == null) throw conflict(ids.size(), count);
                for (String property : mapping.getColumnPropertyMapping().values()) {
                    Object old = PropertyUtils.getProperty(before.get(i), property, mapping).orElse(null);
                    Object expected = PropertyUtils.getProperty(after.get(i), property, mapping).orElse(null);
                    if (!Objects.deepEquals(old, expected)
                        && !Objects.deepEquals(expected, PropertyUtils.getProperty(row, property, mapping).orElse(null))) {
                        throw conflict(ids.size(), count);
                    }
                }
            }
        }).then();
    }

    private static ConcurrentModificationException conflict(int expected, int affected) {
        return new ConcurrentModificationException("Batch update expected " + expected + " rows but affected " + affected);
    }

    private Mono<Void> sendPreparedUpdate(EventContext context, Class<Object> entityType,
                                          Function3<List<Object>, List<Object>, Class<Object>, AsyncEvent> factory) {
        List<Object> before = context.get(readyToUpdateBeforeContextKey).orElse(null);
        List<Object> after = context.get(readyToUpdateAfterContextKey).orElse(null);
        if (before == null || after == null) return Mono.empty();
        return sendUpdateEvent(before, after, entityType, factory);
    }

    protected void handleUpdateBefore(EventContext context) {
        DSLUpdate<?, ?> update = context.<DSLUpdate<?, ?>>get(ContextKeys.source()).orElse(null);
        if (update != null) {
            handleUpdateBefore(update, context);
        }

    }

    protected void handleDeleteBefore(Class<Entity> entityType, EventContext context) {
        EntityColumnMapping mapping = context
                .get(MappingContextKeys.columnMapping)
                .orElseThrow(UnsupportedOperationException::new);
        context.<DSLDelete>get(ContextKeys.source())
                .ifPresent(dslUpdate -> {
                    Object repo = context.get(MappingContextKeys.repository).orElse(null);
                    if (repo instanceof ReactiveRepository) {
                        context.get(MappingContextKeys.reactiveResultHolder)
                                .ifPresent(holder -> {
                                    AtomicReference<List<Object>> deleted = new AtomicReference<>();
                                    if (isEnabled(entityType, EntityEventType.delete, EntityEventPhase.before, EntityEventPhase.after)) {
                                        holder.before(
                                                this.doAsyncEvent(() -> ((ReactiveRepository<Object, ?>) repo)
                                                        .createQuery()
                                                        .setParam(dslUpdate.toQueryParam())
                                                        .fetch()
                                                        .collectList()
                                                        .doOnNext(list -> {
                                                            context.set(readyToDeleteContextKey, list);
                                                        })
                                                        .filter(CollectionUtils::isNotEmpty)
                                                        .flatMap(list -> {
                                                            deleted.set(list);
                                                            return this
                                                                    .sendDeleteEvent(list, (Class) mapping.getEntityType(), EntityBeforeDeleteEvent::new);
                                                        })
                                                )
                                        );
                                    }
                                    if (isEnabled(entityType, EntityEventType.delete, EntityEventPhase.after)) {
                                        holder.after(v -> this
                                                .doAsyncEvent(() -> {
                                                    List<Object> _tmp = deleted.getAndSet(null);
                                                    if (CollectionUtils.isNotEmpty(_tmp)) {
                                                        return sendDeleteEvent(_tmp, (Class) mapping.getEntityType(), EntityDeletedEvent::new);
                                                    }
                                                    return Mono.empty();
                                                }));
                                    }

                                });
                    } else if (repo instanceof SyncRepository) {
                        QueryParam param = dslUpdate.toQueryParam();
                        SyncRepository<Object, ?> syncRepository = ((SyncRepository<Object, ?>) repo);
                        List<Object> list = syncRepository.createQuery()
                                .setParam(param)
                                .fetch();
                        context.set(readyToDeleteContextKey, list);
                        block(this.sendDeleteEvent(list, (Class) mapping.getEntityType(), EntityBeforeDeleteEvent::new));
                    }
                });
    }


    protected void handleSingleOperationAfter(Class clazz,
                                              EntityEventType entityEventType,
                                              EventContext context,
                                              BiFunction<List<?>, Class, AsyncEvent> after) {
        Object repo = context.get(MappingContextKeys.repository).orElse(null);
        if (repo instanceof SyncRepository) {
            Entity lst = context
                    .get(MappingContextKeys.instance)
                    .filter(Entity.class::isInstance)
                    .map(Entity.class::cast)
                    .orElse(null);
            if (lst == null) {
                return;
            }
            if (isEnabled(clazz, entityEventType, EntityEventPhase.after)) {
                AsyncEvent afterEvent = after.apply(Collections.singletonList(lst), clazz);
                block(publishEvent(this,
                        clazz,
                        () -> afterEvent,
                        eventPublisher::publishEvent));
            }
        }
    }

    protected void handleBatchOperationAfter(Class clazz,
                                             EntityEventType entityEventType,
                                             EventContext context,
                                             BiFunction<List<?>, Class, AsyncEvent> after) {
        Object repo = context.get(MappingContextKeys.repository).orElse(null);
        if (repo instanceof SyncRepository) {
            List<?> lst = context.get(MappingContextKeys.instance)
                    .filter(List.class::isInstance)
                    .map(List.class::cast)
                    .orElse(null);
            if (lst == null) {
                return;
            }
            if (isEnabled(clazz, entityEventType, EntityEventPhase.after)) {
                AsyncEvent afterEvent = after.apply(lst, clazz);
                block(publishEvent(this,
                        clazz,
                        () -> afterEvent,
                        eventPublisher::publishEvent));
            }
        }
    }

    protected void handleBatchOperation(Class clazz,
                                        EntityEventType entityEventType,
                                        EventContext context,
                                        BiFunction<List<?>, Class, AsyncEvent> before,
                                        BiFunction<List<?>, Class, AsyncEvent> execute,
                                        BiFunction<List<?>, Class, AsyncEvent> after) {

        List<?> lst = context.get(MappingContextKeys.instance)
                .filter(List.class::isInstance)
                .map(List.class::cast)
                .orElse(null);
        if (lst == null) {
            return;
        }

        AsyncEvent prepareEvent = before.apply(lst, clazz);
        AsyncEvent afterEvent = after.apply(lst, clazz);
        AsyncEvent beforeEvent = execute.apply(lst, clazz);
        Object repo = context.get(MappingContextKeys.repository).orElse(null);
        // 响应式
        if (repo instanceof ReactiveRepository) {
            Optional<ReactiveResultHolder> resultHolder = context.get(MappingContextKeys.reactiveResultHolder);
            if (resultHolder.isPresent()) {
                ReactiveResultHolder holder = resultHolder.get();
                if (null != prepareEvent && isEnabled(clazz, entityEventType, EntityEventPhase.prepare)) {
                    holder.before(
                            this.doAsyncEvent(() -> {
                                return publishEvent(this,
                                        clazz,
                                        () -> prepareEvent,
                                        eventPublisher::publishEvent);
                            })
                    );
                }

                if (null != beforeEvent && isEnabled(clazz, entityEventType, EntityEventPhase.before)) {
                    holder.invoke(
                            this.doAsyncEvent(() -> {
                                return publishEvent(this,
                                        clazz,
                                        () -> beforeEvent,
                                        eventPublisher::publishEvent);
                            })
                    );
                }
                if (null != afterEvent && isEnabled(clazz, entityEventType, EntityEventPhase.after)) {
                    holder.after(v -> {
                        return this.doAsyncEvent(() -> {
                            return publishEvent(this,
                                    clazz,
                                    () -> afterEvent,
                                    eventPublisher::publishEvent);
                        });
                    });
                }
                return;
            }
        } else {
            if (isEnabled(clazz, entityEventType, EntityEventPhase.prepare)) {
                block(publishEvent(this,
                        clazz,
                        () -> prepareEvent,
                        eventPublisher::publishEvent)) ;
            }

            if (isEnabled(clazz, entityEventType, EntityEventPhase.before)) {
                block(publishEvent(this,
                        clazz,
                        () -> beforeEvent,
                        eventPublisher::publishEvent));
            }
        }
    }

    boolean isEnabled(Class clazz, EntityEventType entityEventType, EntityEventPhase... phase) {
        for (EntityEventPhase entityEventPhase : phase) {
            if (listenerConfigure.isEnabled(clazz, entityEventType, entityEventPhase)) {
                return true;
            }
        }
        return false;
    }

    protected void handleSingleOperation(Class clazz,
                                         EntityEventType entityEventType,
                                         EventContext context,
                                         BiFunction<List<?>, Class, AsyncEvent> before,
                                         BiFunction<List<?>, Class, AsyncEvent> execute,
                                         BiFunction<List<?>, Class, AsyncEvent> after) {
        Entity entity = context.get(MappingContextKeys.instance)
                .filter(Entity.class::isInstance)
                .map(Entity.class::cast).orElse(null);
        if (entity == null) {
            return;
        }

        AsyncEvent prepareEvent = before.apply(Collections.singletonList(entity), clazz);
        AsyncEvent beforeEvent = execute.apply(Collections.singletonList(entity), clazz);
        AsyncEvent afterEvent = after.apply(Collections.singletonList(entity), clazz);

        Object repo = context.get(MappingContextKeys.repository).orElse(null);

        // 响应式
        if (repo instanceof ReactiveRepository) {
            Optional<ReactiveResultHolder> resultHolder = context.get(MappingContextKeys.reactiveResultHolder);
            if (resultHolder.isPresent()) {
                ReactiveResultHolder holder = resultHolder.get();
                if (null != prepareEvent && isEnabled(clazz, entityEventType, EntityEventPhase.prepare)) {
                    holder.before(
                            this.doAsyncEvent(() -> {
                                return publishEvent(this,
                                        clazz,
                                        () -> prepareEvent,
                                        eventPublisher::publishEvent);
                            })
                    );
                }

                if (null != beforeEvent && isEnabled(clazz, entityEventType, EntityEventPhase.before)) {
                    holder.invoke(
                            this.doAsyncEvent(() -> {
                                return publishEvent(this,
                                        clazz,
                                        () -> beforeEvent,
                                        eventPublisher::publishEvent);
                            })
                    );
                }
                if (null != afterEvent && isEnabled(clazz, entityEventType, EntityEventPhase.after)) {
                    holder.after(v -> {
                        return this.doAsyncEvent(() -> {
                            return publishEvent(this,
                                    clazz,
                                    () -> afterEvent,
                                    eventPublisher::publishEvent);
                        });
                    });
                }
                return;
            }
        } else {

            // 非响应式
            if (isEnabled(clazz, entityEventType, EntityEventPhase.prepare)) {
                block(
                        publishEvent(this,
                                clazz,
                                () -> prepareEvent,
                                eventPublisher::publishEvent)
                );
            }

            if (isEnabled(clazz, entityEventType, EntityEventPhase.before)) {
                block(
                        publishEvent(this,
                                clazz,
                                () -> beforeEvent,
                                eventPublisher::publishEvent)
                );
            }
        }
    }

    protected Mono<Void> doAsyncEvent(Supplier<Mono<Void>> eventSupplier) {
        return EntityEventHelper.tryFireEvent(eventSupplier);
    }

    private void block(Mono<?> mono) {
        mono.block();
    }

    @Override
    public int getOrder() {
        return Ordered.LOWEST_PRECEDENCE - 100;
    }
}
