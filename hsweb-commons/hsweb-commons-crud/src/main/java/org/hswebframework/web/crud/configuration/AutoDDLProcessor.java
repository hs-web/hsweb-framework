package org.hswebframework.web.crud.configuration;

import lombok.Getter;
import lombok.Setter;
import lombok.SneakyThrows;
import lombok.extern.slf4j.Slf4j;
import org.hswebframework.ezorm.core.utils.StringUtils;
import org.hswebframework.ezorm.rdb.executor.SqlRequest;
import org.hswebframework.ezorm.rdb.metadata.RDBSchemaMetadata;
import org.hswebframework.ezorm.rdb.metadata.RDBTableMetadata;
import org.hswebframework.ezorm.rdb.executor.reactive.ReactiveSqlExecutor;
import org.hswebframework.ezorm.rdb.metadata.dialect.Dialect;
import org.hswebframework.ezorm.rdb.metadata.parser.TableMetadataParser;
import org.hswebframework.ezorm.rdb.operator.DatabaseOperator;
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

import java.time.Duration;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;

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
        if (operator.getMetadata().getDialect() != Dialect.POSTGRES) {
            return initializeConcurrently(tables);
        }
        return tables.collectMultimap(RDBTableMetadata::getSchema)
                     .flatMapMany(groups -> Flux.fromIterable(groups.entrySet()))
                     .concatMap(group -> {
                         var schema = group.getKey();
                         var executor = schema.findFeatureNow(ReactiveSqlExecutor.ID);
                         if (!(executor instanceof ReactiveSchemaInitializer postgres)) {
                             return initializeConcurrently(Flux.fromIterable(group.getValue()));
                         }
                         // 预载结构可能早于其他实例的提交。拿到锁后只刷新本批表，保留已装配的其他实体映射。
                         TableMetadataParser parser = schema.findFeatureNow(TableMetadataParser.id);
                         var targets = new HashSet<String>();
                         group.getValue().forEach(table -> targets.add(postgresName(table)));
                         var refresh = Flux.defer(parser::parseAllReactive).cast(RDBTableMetadata.class)
                             .filter(table -> targets.contains(table.getRealName()))
                             .doOnNext(schema::addTable);
                         return postgres.initializeSchema(schema.getName(), refresh.thenMany(
                             Flux.fromIterable(group.getValue()).concatMap(this::apply)).then());
                     }).then();
    }

    // 解析器的逻辑名称可能已经折叠大小写，匹配目录中的实际标识符。
    private static String postgresName(RDBTableMetadata table) {
        String name = table.getRealName();
        String plain = StringUtils.getPlainName(name);
        return plain.equals(name) && name.equals(table.getName()) ? name.toLowerCase(Locale.ROOT) : plain;
    }

    private Mono<Void> initializeConcurrently(Flux<RDBTableMetadata> tables) {
        return tables.flatMap(table -> apply(table).subscribeOn(Schedulers.boundedElastic()), 8, 8).then();
    }

    private Mono<Boolean> apply(RDBTableMetadata table) {
        return Mono.defer(() -> operator.ddl().createOrAlter(table).autoLoad(false).commit().reactive())
                   .doOnError(error -> log.error("execute ddl {} failed", table.getName(), error));
    }
}
