package org.hswebframework.web.crud.configuration;

import io.r2dbc.pool.ConnectionPool;
import io.r2dbc.pool.ConnectionPoolConfiguration;
import io.r2dbc.spi.ConnectionFactories;
import org.hswebframework.ezorm.rdb.executor.reactive.ReactiveSqlExecutor;
import org.hswebframework.ezorm.rdb.metadata.JdbcDataType;
import org.hswebframework.ezorm.rdb.operator.DefaultDatabaseOperator;
import org.hswebframework.ezorm.rdb.operator.dml.query.ReactiveKeyLock;
import org.hswebframework.web.api.crud.entity.TransactionManagers;
import org.hswebframework.web.crud.sql.DefaultR2dbcExecutor;
import org.hswebframework.web.crud.sql.ReactiveSchemaInitializer;
import org.junit.Test;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.r2dbc.connection.R2dbcTransactionManager;
import org.springframework.r2dbc.core.DatabaseClient;
import org.springframework.transaction.annotation.EnableTransactionManagement;
import org.springframework.transaction.reactive.TransactionSynchronizationManager;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.test.StepVerifier;

import java.sql.JDBCType;
import java.time.Duration;
import java.util.UUID;

import static org.junit.Assert.assertEquals;
import static org.junit.Assume.assumeTrue;

public class AutoDDLProcessorTest {

    private static final Duration TIMEOUT = Duration.ofSeconds(15);

    @EnableTransactionManagement
    static class Config {
    }

    @Test
    public void nativeLockIsSelectedBySchemaAndCannotFailOpen() {
        try (var context = instance("r2dbc:h2:mem:///ddl_lock")) {
            var properties = new EasyormProperties();
            properties.setDialect("h2");
            properties.setDefaultSchema("PUBLIC");
            var database = properties.createDatabaseMetadata();
            database.addFeature(context.getBean(ReactiveSqlExecutor.class));
            var schema = database.getSchema("PUBLIC").orElseThrow();
            var table = schema.newTable("before_create");
            var processor = new AutoDDLProcessor();
            processor.setOperator(DefaultDatabaseOperator.of(database));
            schema.addFeature((ReactiveKeyLock) (target, ids) -> {
                assertEquals(table, target);
                assertEquals(1, ids.size());
                return TransactionSynchronizationManager.forCurrentTransaction()
                    .filter(TransactionSynchronizationManager::isActualTransactionActive)
                    .switchIfEmpty(Mono.error(new AssertionError("Expected an active transaction")))
                    .thenReturn(0);
            });
            StepVerifier.create(processor.initializeTables(Flux.just(table)))
                        .expectErrorMessage("Incomplete key lock acquisition")
                        .verify(TIMEOUT);
        }
    }

    // 两个独立实例各自只允许一个连接，验证事务锁覆盖重新读取、补列和提交。
    @Test
    public void concurrentStartupOnPostgres() {
        String url = System.getenv("HS_TEST_R2DBC_URL");
        assumeTrue(url != null && url.startsWith("r2dbc:postgresql:"));
        String name = "Ddl_" + UUID.randomUUID().toString().replace("-", "");
        try (var first = instance(url); var second = instance(url)) {
            var client = DatabaseClient.create(first.getBean(ConnectionPool.class));
            try {
                Mono.when(initialize(first, name, "id"), initialize(second, name, "id")).block(TIMEOUT);
                Mono.when(initialize(first, name, "id", "a"), initialize(second, name, "id", "b")).block(TIMEOUT);
                var initializer = first.getBean(ReactiveSchemaInitializer.class);
                StepVerifier.create(initializer.initializeSchema(client.sql("alter table " + name + " add c int")
                    .then().then(client.sql("alter table " + name + " add id int").then())))
                    .expectError().verify(TIMEOUT);
                initialize(second, name, "id", "a", "b").block(TIMEOUT);
                assertEquals(3L, client.sql("select column_name from information_schema.columns " +
                    "where table_schema = 'public' and table_name = '" + name.toLowerCase(java.util.Locale.ROOT) + "'")
                    .fetch().all().count().block(TIMEOUT).longValue());
            } finally {
                client.sql("drop table if exists " + name).then().block(TIMEOUT);
            }
        }
    }

    @Test
    public void quotedIdentifiersKeepTheirCase() {
        String url = System.getenv("HS_TEST_R2DBC_URL");
        assumeTrue(url != null && url.startsWith("r2dbc:postgresql:"));
        String name = "Quoted_" + UUID.randomUUID().toString().replace("-", "");
        String quoted = "\"" + name + "\"";
        try (var first = instance(url); var second = instance(url)) {
            var client = DatabaseClient.create(first.getBean(ConnectionPool.class));
            try {
                Mono.when(initialize(first, quoted, "id"), initialize(second, quoted, "id", "added")).block(TIMEOUT);
                client.sql("select added from " + quoted).then().block(TIMEOUT);
            } finally {
                client.sql("drop table if exists " + quoted).then().block(TIMEOUT);
            }
        }
    }

    private AnnotationConfigApplicationContext instance(String url) {
        var context = new AnnotationConfigApplicationContext();
        context.register(Config.class);
        var pool = new ConnectionPool(ConnectionPoolConfiguration.builder(ConnectionFactories.get(url))
            .initialSize(1).maxSize(1).maxAcquireTime(Duration.ofSeconds(3)).build());
        context.registerBean(ConnectionPool.class, () -> pool, bean -> bean.setDestroyMethodName("dispose"));
        context.registerBean(TransactionManagers.reactiveTransactionManager, R2dbcTransactionManager.class,
                             () -> new R2dbcTransactionManager(pool));
        context.registerBean(DefaultR2dbcExecutor.class, () -> {
            var executor = new DefaultR2dbcExecutor();
            executor.setBindCustomSymbol(true);
            return executor;
        });
        context.refresh();
        return context;
    }

    private Mono<Void> initialize(AnnotationConfigApplicationContext instance, String name, String... columns) {
        var properties = new EasyormProperties();
        properties.setDialect("postgres");
        properties.setDefaultSchema("public");
        var database = properties.createDatabaseMetadata();
        database.addFeature(instance.getBean(ReactiveSqlExecutor.class));
        var table = database.getSchema("public").orElseThrow().newTable(name);
        for (String key : columns) {
            var column = table.newColumn();
            column.setName(key);
            column.setType(JdbcDataType.of(JDBCType.INTEGER, Integer.class));
            table.addColumn(column);
        }
        var processor = new AutoDDLProcessor();
        processor.setOperator(DefaultDatabaseOperator.of(database));
        return processor.initializeTables(Flux.just(table));
    }
}
