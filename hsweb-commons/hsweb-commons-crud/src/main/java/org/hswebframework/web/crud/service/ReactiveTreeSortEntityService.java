package org.hswebframework.web.crud.service;

import org.apache.commons.collections4.CollectionUtils;
import org.hswebframework.ezorm.rdb.mapping.ReactiveDelete;
import org.hswebframework.ezorm.rdb.mapping.ReactiveQuery;
import org.hswebframework.ezorm.rdb.mapping.defaults.SaveResult;
import org.hswebframework.ezorm.rdb.operator.dml.Terms;
import org.hswebframework.web.api.crud.entity.*;
import org.hswebframework.web.id.IDGenerator;
import org.hswebframework.web.crud.events.EntityBeforeModifyEvent;
import org.hswebframework.web.crud.utils.TransactionUtils;
import org.reactivestreams.Publisher;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.DefaultTransactionDefinition;
import org.springframework.util.ObjectUtils;
import org.springframework.util.StringUtils;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

import java.util.*;
import java.util.function.Function;
import java.util.function.Predicate;

/**
 * 响应式树 CRUD，Save 准备关系与遗漏后代后通过正式仓储 Save 写入。
 * null 父级沿用已有关系，显式根标记由 isRootNode 判定；UPDATE 保持正式 Modify 事件。
 * 每次订阅独立准备树快照，复合操作及全部批次共享事务。
 *
 * @param <E> TreeSortSupportEntity
 * @param <K> ID
 * @see GenericReactiveTreeSupportCrudService
 */
public interface ReactiveTreeSortEntityService<E extends TreeSortSupportEntity<K>, K>
    extends ReactiveCrudService<E, K> {

    /** 启用派生字段后，在首笔写入前校验将一同更新的隐式下级。 */
    default Mono<Void> prepareTreeDescendants(Collection<K> ids) {
        return Mono.empty();
    }

    /** 按需启用业务派生字段，默认沿用原有树处理。 */
    default TreeNodeCustomizer<E> treeNodeCustomizer() {
        return null;
    }

    /**
     * 动态查询并将查询结构转为树形结构
     *
     * @param paramEntity 查询参数
     * @return 树形结构
     */
    default Mono<List<E>> queryResultToTree(Mono<? extends QueryParamEntity> paramEntity) {
        return paramEntity.flatMap(this::queryResultToTree);
    }

    /**
     * 动态查询并将查询结构转为树形结构
     *
     * @param paramEntity 查询参数
     * @return 树形结构
     */
    @Transactional(transactionManager = TransactionManagers.reactiveTransactionManager)
    default Mono<List<E>> queryResultToTree(QueryParamEntity paramEntity) {
        return query(paramEntity)
            .collectList()
            .map(list -> TreeSupportEntity.list2tree(list,
                                                     this::setChildren,
                                                     this::createRootNodePredicate));
    }

    /**
     * 动态查询并将查询结构转为树形结构,包含所有子节点
     *
     * @param paramEntity 查询参数
     * @return 树形结构
     */
    @Transactional(transactionManager = TransactionManagers.reactiveTransactionManager)
    default Mono<List<E>> queryIncludeChildrenTree(QueryParamEntity paramEntity) {
        return queryIncludeChildren(paramEntity)
            .collectList()
            .map(list -> TreeSupportEntity.list2tree(list,
                                                     this::setChildren,
                                                     this::createRootNodePredicate));
    }

    /**
     * 查询指定ID的实体以及对应的全部子节点
     *
     * @param idList ID集合
     * @return 包含子节点的所有节点
     */
    @Transactional(transactionManager = TransactionManagers.reactiveTransactionManager)
    default Flux<E> queryIncludeChildren(Collection<K> idList) {
        return queryIncludeChildren(Flux.fromIterable(idList).buffer(getBufferSize())
            .concatMap(ids -> findById(ids).collectList(), 1)
            .flatMapIterable(Function.identity()));
    }

    /**
     * 根据实体流查询全部子节点（包含原节点）
     *
     * @param entities 实体流
     * @return 包含子节点的所有节点
     * @since 4.0.18
     */
    @Transactional(transactionManager = TransactionManagers.reactiveTransactionManager)
    default Flux<E> queryIncludeChildren(Flux<E> entities) {
        return entities.buffer(getBufferSize())
            .concatMap(batch -> {
                var roots = new ArrayList<E>();
                var unassigned = new ArrayList<E>();
                for (E node : batch) {
                    (StringUtils.hasText(node.getPath()) ? roots : unassigned).add(node);
                }
                Flux<E> children = roots.isEmpty() ? Flux.empty()
                    : TreeSortServiceHelper.descendants(roots, this::createQuery, this::applyTreeScope).fetch();
                return Flux.concat(Flux.fromIterable(unassigned), children);
            }, 1)
            .distinct(TreeSupportEntity::getId);
    }

    /**
     * 查询指定ID的实体以及对应的全部父节点
     *
     * @param idList ID集合
     * @return 包含父节点的所有节点
     */
    @Transactional(transactionManager = TransactionManagers.reactiveTransactionManager)
    default Flux<E> queryIncludeParent(Collection<K> idList) {
        return queryIncludeParent(findById(idList));
    }

    /**
     * 根据实体流查询全部父节点（包含原节点）
     *
     * @param entities 实体流
     * @return 包含父节点的所有节点
     * @since 4.0.18
     */
    @Transactional(transactionManager = TransactionManagers.reactiveTransactionManager)
    default Flux<E> queryIncludeParent(Flux<E> entities) {
        return entities
            .concatMap(e -> !StringUtils.hasText(e.getPath())
                ? Mono.just(e)
                : applyTreeScope(e, createQuery())
                    .accept(Terms.Like.reversal("path", e.getPath(), false, true))
                    .notEmpty("path")
                    .notNull("path")
                    .fetch(), Integer.MAX_VALUE)
            .distinct(TreeSupportEntity::getId);
    }

    /**
     * 动态查询并将查询结构转为树形结构
     *
     * @param queryParam 查询参数
     * @return 树形结构
     */
    @Transactional(transactionManager = TransactionManagers.reactiveTransactionManager)
    default Flux<E> queryIncludeChildren(QueryParamEntity queryParam) {
        QueryParamEntity seeds = queryParam.clone();
        seeds.setIncludes(new HashSet<>());
        seeds.setExcludes(new HashSet<>());
        // 分组与去重必须使用完整内部节点，调用方的投影只应用于最终输出。
        Flux<E> fullNodes = queryIncludeChildren(query(seeds));
        if (queryParam.getIncludes().isEmpty() && queryParam.getExcludes().isEmpty()) {
            return fullNodes;
        }
        return fullNodes.map(TreeSupportEntity::getId).buffer(getBufferSize())
            .concatMap(ids -> createQuery().in("id", ids).as(q -> {
                if (CollectionUtils.isNotEmpty(queryParam.getIncludes())) {
                    q.select(queryParam.getIncludes().toArray(new String[0]));
                }
                if (CollectionUtils.isNotEmpty(queryParam.getExcludes())) {
                    q.selectExcludes(queryParam.getExcludes().toArray(new String[0]));
                }
                return q;
            }).fetch());
    }

    /**
     * 为同一数据表中的独立树追加分组条件，祖先、子树查询及子树删除统一使用此扩展点。
     * 默认不追加条件，保持已有单树服务的行为。分组实现应只追加条件，不修改实体或执行查询；
     * 传入实体必须包含分组字段，不能仅依靠随机 path 判断归属。
     *
     * @param node 当前树节点
     * @param query 已创建的查询
     * @return 追加同组约束后的查询
     * @since 5.0.2
     */
    default ReactiveQuery<E> applyTreeScope(E node, ReactiveQuery<E> query) {
        return query;
    }

    @Override
    @Transactional(rollbackFor = Throwable.class, transactionManager = TransactionManagers.reactiveTransactionManager)
    default Mono<Integer> insert(Publisher<E> entityPublisher) {
        return insertBatch(Flux.from(entityPublisher).collectList());
    }

    @Override
    @Transactional(rollbackFor = Throwable.class, transactionManager = TransactionManagers.reactiveTransactionManager)
    default Mono<Integer> insert(E data) {
        return this.insertBatch(Flux.just(Collections.singletonList(data)));
    }

    @Override
    @Transactional(rollbackFor = Throwable.class, transactionManager = TransactionManagers.reactiveTransactionManager)
    default Mono<Integer> insertBatch(Publisher<? extends Collection<E>> entityPublisher) {
        Mono<Integer> operation = Mono.defer(() -> {
            // 每次订阅独立准备；前一批 SQL 和异步实体事件完成后，才处理下一批。
            ReactiveTreeSortServiceHelper<E, K> helper = new ReactiveTreeSortServiceHelper<>(this);
            return helper.prepare(Flux.from(entityPublisher).flatMapIterable(Function.identity()))
                .buffer(getBufferSize())
                .concatMap(batch -> getRepository().insertBatch(Mono.just(batch)))
                .reduce(Math::addExact)
                .defaultIfEmpty(0);
        });
        return TransactionUtils.tryRunInTransaction(operation, new DefaultTransactionDefinition());
    }

    default int getBufferSize() {
        return 200;
    }

    /**
     * 保存树关系，已有节点的 null parentId 沿用持久父级；显式根标记表达移根。
     * 遗漏 children 不自动删除后代；业务列的 null 沿用 ORM 保存规则。
     */
    @Override
    @Transactional(rollbackFor = Throwable.class,
        transactionManager = TransactionManagers.reactiveTransactionManager)
    default Mono<SaveResult> save(Publisher<E> entityPublisher) {
        Mono<SaveResult> operation = Mono.defer(() -> {
            // 每次订阅独立准备树快照；helper 不在服务单例或重复订阅之间共享。
            ReactiveTreeSortServiceHelper<E, K> helper = new ReactiveTreeSortServiceHelper<>(this);
            return helper.writeBatches(helper.prepare(Flux.from(entityPublisher)), getBufferSize(), false)
                .concatMap(group -> group.update()
                    ? getRepository().updateById(helper.patches(group.nodes())).map(count -> SaveResult.of(0, count))
                    : getRepository().save(group.nodes()), 1)
                .reduce(SaveResult::merge);
        });
        return TransactionUtils.tryRunInTransaction(operation, new DefaultTransactionDefinition());

    }

    @Deprecated
    default Flux<E> tryRefactorPath(Flux<E> stream) {
        return new ReactiveTreeSortServiceHelper<>(this).prepare(stream);
    }

    @Override
    @Transactional(transactionManager = TransactionManagers.reactiveTransactionManager)
    default Mono<SaveResult> save(Collection<E> collection) {
        return save(Flux.fromIterable(collection));
    }

    @Override
    @Transactional(transactionManager = TransactionManagers.reactiveTransactionManager)
    default Mono<SaveResult> save(E data) {
        return save(Flux.just(data));
    }

    /**
     * 部分更新忽略 null；显式 children 参与修改和新增，遗漏后代仅维护树字段。
     * 目标及显式已有 child 始终执行 UPDATE，通过 ORM Modify 完整 before/after 事件校验。
     * 业务更新规则应监听 {@link EntityBeforeModifyEvent} 的 after；save(Publisher) 覆写只拥有 Save 入口。
     * 新 child 经过服务 save，使用对应的 BeforeSave/BeforeCreate 规则；任一拒绝回滚整个树更新。
     * 目标并发消失时返回零，不使用 Save/UPSERT 重建目标，也不继续写入 children。
     * 非 null 的根标记由 isRootNode 判定，null 沿用持久父级。
     */
    @Override
    @Transactional(rollbackFor = Throwable.class, transactionManager = TransactionManagers.reactiveTransactionManager)
    default Mono<Integer> updateById(K id, Mono<E> entityPublisher) {
        Mono<Integer> operation = entityPublisher.flatMap(data -> findById(id).flatMap(existing -> {
            data.setId(id);
            var customizer = treeNodeCustomizer();
            if (customizer != null && CollectionUtils.isEmpty(data.getChildren())
                && data.getPath() == null && data.getLevel() == null
                && (data.getParentId() == null || Objects.equals(data.getParentId(), existing.getParentId()))
                && !customizer.requiresTree(data, existing)) {
                return getRepository().updateById(id, data);
            }
            ReactiveTreeSortServiceHelper<E, K> helper = new ReactiveTreeSortServiceHelper<>(this);
            return helper.prepareUpdate(Flux.just(data))
                .collectList()
                .flatMap(nodes -> getRepository().updateById(id, helper.getUpdateData(data))
                    .flatMap(updated -> {
                        // 目标始终是 UPDATE；并发删除导致零修改时，不能新增目标或继续写 children。
                        if (updated == 0) {
                            return Mono.just(0);
                        }
                        Flux<E> children = Flux.fromIterable(nodes)
                            .filter(node -> !Objects.equals(id, node.getId()));
                        return helper.writeBatches(children, getBufferSize(), true)
                            .concatMap(group -> group.update()
                                ? getRepository().updateById(helper.patches(group.nodes()))
                                : saveTreeChildren(helper, group.nodes()), 1)
                            .reduce(updated, Math::addExact);
                    }));
        })).defaultIfEmpty(0);
        return TransactionUtils.tryRunInTransaction(operation, new DefaultTransactionDefinition());
    }

    private Mono<Integer> saveTreeChildren(ReactiveTreeSortServiceHelper<E, K> helper, List<E> nodes) {
        // 新增节点的业务 save 可重新分配路径，逐层回读后再准备下一层。
        return Flux.fromIterable(nodes)
            .bufferUntilChanged(TreeSupportEntity::getLevel)
            .concatMap(level -> {
                List<E> patches = helper.patches(level);
                List<K> ids = patches.stream().map(TreeSupportEntity::getId).toList();
                return save(patches)
                    .flatMap(result -> getRepository().findById(ids)
                        .doOnNext(helper::updateSavedNodePath)
                        .then(Mono.just(result.getTotal())));
            }, 1)
            .reduce(0, Math::addExact);
    }

    @Override
    @Transactional(transactionManager = TransactionManagers.reactiveTransactionManager)
    default Mono<Integer> updateById(K id, E entity) {
        return updateById(id, Mono.just(entity));
    }

    @Override
    @Transactional(transactionManager = TransactionManagers.reactiveTransactionManager)
    default Mono<Integer> deleteById(K id) {
        return this.deleteById(Flux.just(id));
    }

    @Override
    @Transactional(transactionManager = TransactionManagers.reactiveTransactionManager)
    default Mono<Integer> deleteById(Publisher<K> idPublisher) {
        return Flux.from(idPublisher).collectList().flatMap(ids -> ids.isEmpty()
            ? Mono.just(0)
            : createDelete().in("id", ids).execute());
    }

    IDGenerator<K> getIDGenerator();

    void setChildren(E entity, List<E> children);

    default List<E> getChildren(E entity) {
        return entity.getChildren();
    }

    default Predicate<E> createRootNodePredicate(TreeSupportEntity.TreeHelper<E, K> helper) {
        return node -> {
            //有父节点,但是父节点不存在
            if (!ObjectUtils.isEmpty(node.getParentId())) {
                return helper.getNode(node.getParentId()) == null;
            }
            return isRootNode(node);
        };
    }

    default boolean isRootNode(E entity) {
        return ObjectUtils.isEmpty(entity.getParentId()) || "-1".equals(String.valueOf(entity.getParentId()));
    }

    /**
     * 在当前树删除事务内准备删除条件，完成后才读取当前节点及子树。
     * 默认不执行任何操作；扩展实现不应修改查询参数或提前展开子树。
     *
     * @param queryParam 原始删除条件
     * @return 准备完成信号
     */
    default Mono<Void> prepareTreeDelete(QueryParamEntity queryParam) {
        return Mono.empty();
    }

    @Override
    default ReactiveDelete createDelete() {
        return ReactiveCrudService.super.createDelete().onExecute((delete, executor) ->
            TransactionUtils.tryRunInTransaction(
                // 完整实体用于分组和层级排序；叶先有界分片，每批SQL与事件完成后才删除父级。
                // 全部批次仍参与同一个原事务，后批事件或调用方失败必须整体回滚。
                Mono.defer(() -> {
                    QueryParamEntity queryParam = delete.toQueryParam(QueryParamEntity::new);
                    return prepareTreeDelete(queryParam)
                        .thenMany(Flux.defer(() -> queryIncludeChildren(queryParam)))
                        .sort(Comparator.comparing((E node) -> node.getLevel(),
                                                   Comparator.nullsFirst(Comparator.naturalOrder())).reversed())
                        .map(TreeSupportEntity::getId)
                        .buffer(getBufferSize())
                        .concatMap(ids -> getRepository().createDelete().in("id", ids).execute())
                        .reduce(Math::addExact)
                        .defaultIfEmpty(0);
                }),
                new DefaultTransactionDefinition()));
    }
}
