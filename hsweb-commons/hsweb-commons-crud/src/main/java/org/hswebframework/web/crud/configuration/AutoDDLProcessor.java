package org.hswebframework.web.crud.configuration;

import lombok.Getter;
import lombok.Setter;
import lombok.SneakyThrows;
import lombok.extern.slf4j.Slf4j;
import org.hswebframework.ezorm.rdb.executor.SqlRequest;
import org.hswebframework.ezorm.rdb.metadata.RDBSchemaMetadata;
import org.hswebframework.ezorm.rdb.metadata.RDBTableMetadata;
import org.hswebframework.ezorm.rdb.executor.reactive.ReactiveSqlExecutor;
import org.hswebframework.ezorm.rdb.metadata.parser.TableMetadataParser;
import org.hswebframework.ezorm.rdb.operator.DatabaseOperator;
import org.hswebframework.ezorm.rdb.operator.dml.query.ReactiveKeyLock;
import org.hswebframework.ezorm.rdb.operator.builder.fragments.ddl.CreateTableSqlBuilder;
import org.hswebframework.web.api.crud.entity.EntityFactory;
import org.hswebframework.web.crud.annotation.DDL;
import org.hswebframework.web.crud.events.EntityDDLEvent;
import org.hswebframework.web.event.GenericsPayloadApplicationEvent;
import org.hswebframework.web.crud.sql.ReactiveSchemaInitializer;
import org.springframework.beans.factory.InitializingBean;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.core.annotation.AnnotatedElementUtils;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;

@Getter
@Setter
@Slf4j
public class AutoDDLProcessor implements InitializingBean {

    private Set<EntityInfo> entities = new HashSet<>();

    @Autowired
    private DatabaseOperator operator;

    @Autowired
    private EasyormProperties properties;

    @Autowired
    private EntityTableMetadataResolver resolver;

    @Autowired
    private EntityFactory entityFactory;

    @Autowired
    private ApplicationEventPublisher eventPublisher;

    private boolean reactive;

    @Override
    @SneakyThrows
    public void afterPropertiesSet() {

        List<Class<?>> readyToDDL = new ArrayList<>(this.entities.size());
        List<Class<?>> nonDDL = new ArrayList<>();

        for (EntityInfo entity : this.entities) {
            Class<?> type = entityFactory.getInstanceType(entity.getRealType(), true);
            DDL ddl = AnnotatedElementUtils.findMergedAnnotation(type, DDL.class);
            if (properties.isAutoDdl() && (ddl == null || ddl.value())) {
                readyToDDL.add(entity.getEntityType());
            } else {
                nonDDL.add(entity.getEntityType());
            }
        }

        if (!readyToDDL.isEmpty()) {
            //加载全部表信息
            if (reactive) {
                Flux.fromIterable(readyToDDL)
                    .doOnNext(type -> log.trace("auto ddl for {}", type))
                    .map(type -> {
                        RDBTableMetadata metadata = resolver.resolve(type);
                        EntityDDLEvent<?> event = new EntityDDLEvent<>(this, type, metadata);
                        eventPublisher.publishEvent(new GenericsPayloadApplicationEvent<>(this, event, type));
                        return metadata;
                    })
                    .as(this::initializeTables)
                    .block(Duration.ofMinutes(5));
            } else {
                for (Class<?> type : readyToDDL) {
                    log.trace("auto ddl for {}", type);
                    try {
                        RDBTableMetadata metadata = resolver.resolve(type);
                        EntityDDLEvent<?> event = new EntityDDLEvent<>(this, type, metadata);
                        eventPublisher.publishEvent(new GenericsPayloadApplicationEvent<>(this, event, type));
                        operator.ddl()
                                .createOrAlter(metadata)
                                .autoLoad(false)
                                .commit()
                                .sync();
                    } catch (Exception e) {
                        log.error(e.getLocalizedMessage(), e);
                        throw e;
                    }
                }
            }
        }

        for (Class<?> entity : nonDDL) {
            RDBTableMetadata metadata = resolver.resolve(entity);
            RDBSchemaMetadata schema = metadata.getSchema();
            RDBTableMetadata table = schema
                .getTable(metadata.getName())
                .orElse(null);
            if (table == null) {
                SqlRequest request = schema.findFeatureNow(CreateTableSqlBuilder.ID).build(metadata);
                log.info("DDL SQL for {} \n{}", entity, request.toNativeSql());
                schema.addTable(metadata);
            } else {
                table.merge(metadata);
            }

        }
    }

    Mono<Void> initializeTables(Flux<RDBTableMetadata> tables) {
        return tables.collectMultimap(RDBTableMetadata::getSchema)
                     .flatMapMany(groups -> Flux.fromIterable(groups.entrySet()))
                     .concatMap(group -> initializeSchema(group.getKey(), group.getValue()))
                     .then();
    }

    private Mono<Void> initializeSchema(RDBSchemaMetadata schema, Collection<RDBTableMetadata> tables) {
        var lock = schema.findFeature(ReactiveKeyLock.ID);
        if (lock.isEmpty() || !(schema.findFeatureNow(ReactiveSqlExecutor.ID) instanceof ReactiveSchemaInitializer tx)) {
            return initializeConcurrently(Flux.fromIterable(tables));
        }

        // 空库没有锁表。待建表仅提供执行器，所有实例使用相同的 schema 键。
        long key = UUID.nameUUIDFromBytes(("hsweb.auto-ddl:" + schema.getName()).getBytes(StandardCharsets.UTF_8))
                       .getMostSignificantBits();
        var acquire = lock.get().acquireNative(tables.iterator().next(), key);

        // 锁前预载的结构可能已经过期。只刷新本批表，保留其他实体的映射。
        TableMetadataParser parser = schema.findFeatureNow(TableMetadataParser.id);
        var targets = new HashSet<String>();
        tables.forEach(table -> targets.add(table.catalogName()));
        var refresh = Flux.defer(parser::parseAllReactive).cast(RDBTableMetadata.class)
                          .filter(table -> targets.contains(table.catalogName()))
                          .doOnNext(schema::addTable);
        return tx.initializeSchema(acquire.thenMany(refresh)
                                          .thenMany(Flux.fromIterable(tables).concatMap(this::apply))
                                          .then());
    }

    private Mono<Void> initializeConcurrently(Flux<RDBTableMetadata> tables) {
        return tables.flatMap(table -> apply(table).subscribeOn(Schedulers.boundedElastic()), 8, 8).then();
    }

    private Mono<Boolean> apply(RDBTableMetadata table) {
        return Mono.defer(() -> operator.ddl().createOrAlter(table).autoLoad(false).commit().reactive())
                   .doOnError(error -> log.error("execute ddl {} failed", table.getName(), error));
    }
}
