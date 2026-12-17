package org.hswebframework.web.crud.events;


import lombok.RequiredArgsConstructor;
import lombok.Setter;
import org.apache.commons.collections4.CollectionUtils;
import org.apache.commons.collections4.MapUtils;
import org.hswebframework.ezorm.core.GlobalConfig;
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
import reactor.util.function.Tuple2;
import reactor.util.function.Tuples;

import java.util.*;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BiFunction;
import java.util.function.Supplier;

import static org.hswebframework.web.crud.events.EntityEventHelper.publishEvent;

@SuppressWarnings("all")
@RequiredArgsConstructor
public class EntityEventListener implements EventListener, Ordered {

    public static final ContextKey<List<Object>> readyToDeleteContextKey = ContextKey.of("readyToDelete");
    //更新前的数据
    public static final ContextKey<List<Object>> readyToUpdateBeforeContextKey = ContextKey.of("readyToUpdateBefore");
    //更新后的数据
    public static final ContextKey<List<Object>> readyToUpdateAfterContextKey = ContextKey.of("readyToUpdateAfter");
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

        Map<String, Object> columns = context
                .get(MappingContextKeys.updateColumnInstance)
                .orElse(Collections.emptyMap());

        for (Object old : olds) {
            Map<String, Object> oldMap = null;
            Object data = FastBeanCopier.copy(old, mapping.newInstance());
            for (Map.Entry<String, Object> entry : columns.entrySet()) {

                RDBColumnMetadata column = mapping.getColumnByName(entry.getKey()).orElse(null);
                if (column == null) {
                    continue;
                }

                Object value = entry.getValue();
                if (value instanceof UpdateAssignments.Expression expression) {
                    projectExpression(old, data, mapping, column, expression);
                    continue;
                }

                //set null
                if (value instanceof NullValue) {
                    value = null;
                }
                //原生sql
                if (value instanceof NativeSql) {
                    value = expressionInvoker == null ? null : expressionInvoker.invoke(
                            ((NativeSql) value),
                            mapping,
                            oldMap == null ? oldMap = createFullMapping(old, mapping) : oldMap);
                    if (value == null) {
                        continue;
                    }
                }

                GlobalConfig
                        .getPropertyOperator()
                        .setProperty(data, column.getAlias(), value);

            }
            newValues.add(data);
        }
        return newValues;
    }

    private static void projectExpression(Object before, Object after, EntityColumnMapping mapping,
                                          RDBColumnMetadata column, UpdateAssignments.Expression expression) {
        String property = column.getAlias();
        Object current = PropertyUtils.getProperty(before, property, mapping).orElse(null);
        PropertyUtils.setProperty(after, property, expression.apply(current), mapping);
    }

    protected Map<String, Object> createFullMapping(Object old, EntityColumnMapping mapping) {
        Map<String, Object> map = FastBeanCopier.copy(old, new HashMap<>());

        for (RDBColumnMetadata column : mapping.getTable().getColumns()) {
            if (map.containsKey(column.getAlias())) {
                map.put(column.getName(), map.get(column.getAlias()));
            }
        }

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
            Map<String, Object> snapshot = new LinkedHashMap<>();
            values.forEach((key, value) -> snapshot.put(key, snapshotSubmittedValue(value)));
            Map<String, Object> immutable = Collections.unmodifiableMap(snapshot);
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

        // prepare 可以编辑普通字段，表达式列在后续事件中仍应反映数据库将执行的操作。
        instance.forEach((name, value) -> {
            if (value instanceof UpdateAssignments.Expression expression) {
                mapping.getColumnByName(name).ifPresent(column -> {
                    for (int i = 0; i < before.size(); i++) {
                        projectExpression(before.get(i), after.get(i), mapping, column, expression);
                    }
                });
            }
        });
        if (before.size() != 1) {
            return;
        }

        Object afterEntity = after.get(0);
        Object beforeEntity = before.get(0);
        Map<String, Object> copy = new HashMap<>(instance);

        Map<String, Object> afterMap = FastBeanCopier.copy(afterEntity, new HashMap<>());
        Map<String, Object> beforeMap = FastBeanCopier.copy(beforeEntity, new HashMap<>());

        //设置实体类中指定的字段值
        for (Map.Entry<String, Object> entry : afterMap.entrySet()) {
            RDBColumnMetadata column = mapping.getColumnByProperty(entry.getKey()).orElse(null);
            if (column == null || !column.isUpdatable()) {
                continue;
            }

            //原始值
            Object origin = copy.remove(column.getAlias());
            if (origin == null) {
                origin = copy.remove(column.getName());
            }
            //没有指定原始值,说明是通过事件指定的.
            if (origin == null) {
                //值相同忽略更新,可能是事件并没有修改这个字段.
                if (Objects.equals(beforeMap.get(column.getAlias()), entry.getValue()) ||
                        Objects.equals(beforeMap.get(column.getName()), entry.getValue())) {
                    continue;
                }
            }

            // 事件中的预期值不能替代数据库按当前列值执行的表达式。
            if (isExpression(origin)) {
                continue;
            }
            //设置新的值
            instance.put(column.getAlias(), entry.getValue());
        }

        DSLUpdate<?, ?> operator = ctx
                .get(ContextKeys.<DSLUpdate<?, ?>>source())
                .orElse(null);

        if (operator != null && MapUtils.isNotEmpty(copy)) {
            for (Map.Entry<String, Object> entry : copy.entrySet()) {
                Object val = entry.getValue();
                if (val instanceof NullValue || isExpression(val)) {
                    continue;
                }
                operator.excludes(entry.getKey());
            }

        }

    }

    private static boolean isExpression(Object value) {
        return value instanceof NativeSql || value instanceof UpdateAssignments.Expression;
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
                block(sendUpdateEvent(before, after, entityType,
                    (old, fresh, entityType0) -> new EntityModifyEvent(old, fresh, entityType0, submittedValues(context))));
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


    protected void handleUpdateBefore(DSLUpdate<?, ?> update, EventContext context) {
        Object repo = context.get(MappingContextKeys.repository).orElse(null);
        EntityColumnMapping mapping = context
                .get(MappingContextKeys.columnMapping)
                .orElseThrow(UnsupportedOperationException::new);
        Class entityType = (Class) mapping.getEntityType();
        if (repo instanceof ReactiveRepository) {
            ReactiveResultHolder holder = context.get(MappingContextKeys.reactiveResultHolder).orElse(null);
            if (holder != null) {
                AtomicReference<Tuple2<List<Object>, List<Object>>> updated = new AtomicReference<>();
                //prepare
                if (isEnabled(entityType,
                        EntityEventType.modify,
                        EntityEventPhase.prepare,
                        EntityEventPhase.before,
                        EntityEventPhase.after)) {
                    holder.before(
                            this.doAsyncEvent(() -> ((ReactiveRepository<Object, ?>) repo)
                                    .createQuery()
                                    .setParam(update.toQueryParam())
                                    .fetch()
                                    .collectList()
                                    .flatMap((list) -> {
                                        //没有数据被修改则不触发事件
                                        if (list.isEmpty()) {
                                            return Mono.empty();
                                        }
                                        List<Object> after = createAfterData(list, context);
                                        updated.set(Tuples.of(list, after));
                                        context.set(readyToUpdateBeforeContextKey, list);
                                        context.set(readyToUpdateAfterContextKey, after);
                                        EntityPrepareModifyEvent event = new EntityPrepareModifyEvent(list, after, entityType, submittedValues(context));

                                        return sendUpdateEvent(list,
                                                after,
                                                entityType,
                                                (_list, _after, _type) -> event)
                                                .then(Mono.fromRunnable(() -> {
                                                    if (event.hasListener()) {
                                                        prepareUpdateInstance(list, after, context);
                                                    }
                                                }));

                                    }).then())
                    );
                }
                //before
                if (isEnabled(entityType, EntityEventType.modify, EntityEventPhase.before)) {
                    holder.invoke(this.doAsyncEvent(() -> {
                        Tuple2<List<Object>, List<Object>> _tmp = updated.get();
                        if (_tmp != null) {
                            return sendUpdateEvent(_tmp.getT1(),
                                    _tmp.getT2(),
                                    entityType,
                                    (old, fresh, entityType0) -> new EntityBeforeModifyEvent(old, fresh, entityType0, submittedValues(context)));
                        }
                        return Mono.empty();
                    }));
                }

                //after
                if (isEnabled(entityType, EntityEventType.modify, EntityEventPhase.after)) {
                    holder.after(v -> this
                            .doAsyncEvent(() -> {
                                Tuple2<List<Object>, List<Object>> _tmp = updated.getAndSet(null);
                                if (_tmp != null) {
                                    return sendUpdateEvent(_tmp.getT1(),
                                            _tmp.getT2(),
                                            entityType,
                                            (old, fresh, entityType0) -> new EntityModifyEvent(old, fresh, entityType0, submittedValues(context)));
                                }
                                return Mono.empty();
                            }));
                }
            }
        } else if (repo instanceof SyncRepository) {
            if (isEnabled(entityType, EntityEventType.modify, EntityEventPhase.prepare, EntityEventPhase.before, EntityEventPhase.after)) {
                QueryParam param = update.toQueryParam();
                SyncRepository<Object, ?> syncRepository = ((SyncRepository<Object, ?>) repo);
                List<Object> before = syncRepository.createQuery().setParam(param).fetch();
                if (before.isEmpty()) {
                    return;
                }
                List<Object> after = createAfterData(before, context);
                context.set(readyToUpdateBeforeContextKey, before);
                context.set(readyToUpdateAfterContextKey, after);

                // prepare
                if (isEnabled(entityType, EntityEventType.modify, EntityEventPhase.prepare)) {
                    EntityPrepareModifyEvent event = new EntityPrepareModifyEvent(before, after, entityType, submittedValues(context));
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
                            (old, fresh, entityType0) -> new EntityBeforeModifyEvent(old, fresh, entityType0, submittedValues(context))));
                }

            }
        }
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
