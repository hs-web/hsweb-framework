package org.hswebframework.web.crud.sql;

import io.r2dbc.pool.ConnectionPool;
import io.r2dbc.pool.ConnectionPoolConfiguration;
import io.r2dbc.spi.ConnectionFactories;
import io.r2dbc.spi.R2dbcException;
import org.hswebframework.ezorm.rdb.executor.DefaultBatchSqlRequest;
import org.hswebframework.ezorm.rdb.executor.EmptySqlRequest;
import org.hswebframework.ezorm.rdb.executor.SqlRequest;
import org.hswebframework.ezorm.rdb.executor.SqlRequests;
import org.hswebframework.ezorm.rdb.executor.reactive.ReactiveSqlExecutor;
import org.hswebframework.web.api.crud.entity.TransactionManagers;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.reactivestreams.Publisher;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.r2dbc.connection.R2dbcTransactionManager;
import org.springframework.r2dbc.core.DatabaseClient;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.annotation.EnableTransactionManagement;
import org.springframework.transaction.reactive.TransactionSynchronizationManager;
import org.springframework.transaction.reactive.TransactionalOperator;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.test.StepVerifier;

import java.time.Duration;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.Assert.assertEquals;

public class DefaultR2dbcExecutorTransactionTest {

    private static final Duration TIMEOUT = Duration.ofSeconds(10);
    private static final SqlRequest UPDATE = SqlRequests.of("update tx_test set n = n + 1 where id = 1");
    private static final SqlRequest INVALID = SqlRequests.of("update tx_test set n = -1 where id = 1");

    private final AnnotationConfigApplicationContext context = new AnnotationConfigApplicationContext();
    private final AtomicInteger begins = new AtomicInteger();
    private ReactiveSqlExecutor executor;
    private TransactionalOperator transaction;
    private DatabaseClient client;

    @TestConfiguration
    @EnableTransactionManagement
    static class Config {
    }

    @Before
    public void createTable() {
        // 单连接池也验证嵌套调用没有另借连接，异常、取消后归还连接。
        String url = System.getProperty("test.r2dbc.url", "r2dbc:h2:mem:///single_update");
        ConnectionPool pool = new ConnectionPool(ConnectionPoolConfiguration
            .builder(ConnectionFactories.get(url))
            .initialSize(1).maxSize(1).maxAcquireTime(Duration.ofSeconds(3)).build());
        R2dbcTransactionManager manager = new R2dbcTransactionManager(pool) {
            @Override
            protected Mono<Void> doBegin(TransactionSynchronizationManager sync, Object tx, TransactionDefinition definition) {
                begins.incrementAndGet();
                return super.doBegin(sync, tx, definition);
            }
        };
        context.register(Config.class);
        context.registerBean(ConnectionPool.class, () -> pool, bean -> bean.setDestroyMethodName("dispose"));
        context.registerBean(TransactionManagers.reactiveTransactionManager, R2dbcTransactionManager.class, () -> manager);
        context.registerBean(DefaultR2dbcExecutor.class);
        context.refresh();
        executor = context.getBean(ReactiveSqlExecutor.class);
        transaction = TransactionalOperator.create(manager);
        client = DatabaseClient.create(pool);
        client.sql("create local temporary table tx_test (id int primary key, n int check(n >= 0))").then()
              .then(client.sql("insert into tx_test values (1, 0)").then())
              .block(TIMEOUT);
    }

    @After
    public void close() {
        context.close();
    }

    @Test
    public void standaloneUpdatesUseAutoCommitAndKeepAffectedRows() {
        Mono<Integer> change = executor.update(UPDATE);
        assertEquals(Integer.valueOf(1), change.block(TIMEOUT));
        assertEquals(Integer.valueOf(1), change.block(TIMEOUT));
        assertEquals(Integer.valueOf(0), executor.update(SqlRequests.of("update tx_test set n=5 where id=2")).block(TIMEOUT));
        assertEquals(Integer.valueOf(0), executor.update(EmptySqlRequest.INSTANCE).block(TIMEOUT));
        assertConstraintFailure(executor.update(INVALID));
        assertValue(2, 0);
    }

    @Test
    public void joinsCallerTransactionOnCommitAndRollback() {
        transaction.transactional(executor.update(Mono.just(UPDATE)).then(executor.update(UPDATE))).block(TIMEOUT);
        assertValue(2, 1);

        IllegalStateException failure = new IllegalStateException("caller failed");
        transaction.transactional(executor.update(UPDATE).then(executor.update(Mono.just(UPDATE))).then(Mono.error(failure)))
                   .as(StepVerifier::create).expectErrorMatches(error -> error == failure).verify(TIMEOUT);
        assertValue(2, 2);
    }

    @Test
    public void cancellationAfterUpdateRollsBackCallerTransaction() {
        transaction.transactional(executor.update(UPDATE).concatWith(Mono.never()))
                   .as(StepVerifier::create).expectNext(1).thenCancel().verify(TIMEOUT);
        assertValue(0, 1);
    }

    @Test
    public void directBatchIsAtomicAndJoinsCallerTransaction() {
        SqlRequest invalidBatch = DefaultBatchSqlRequest.of(UPDATE.getSql()).addBatch(INVALID);
        assertConstraintFailure(executor.update(invalidBatch));
        assertValue(0, 1);

        SqlRequest batch = DefaultBatchSqlRequest.of(UPDATE.getSql()).addBatch(UPDATE);
        assertEquals(Integer.valueOf(2), executor.update(batch).block(TIMEOUT));
        assertValue(2, 2);
        transaction.transactional(executor.update(batch).then(executor.update(INVALID)))
                   .as(StepVerifier::create).expectError(R2dbcException.class).verify(TIMEOUT);
        assertValue(2, 3);
    }

    @Test
    public void manuallyCreatedExecutorKeepsItsPublisherTransaction() {
        DefaultR2dbcExecutor standalone = new DefaultR2dbcExecutor() {
            @Override
            public Mono<Integer> update(Publisher<SqlRequest> requests) {
                return transaction.transactional(super.update(requests));
            }
        };
        standalone.setDefaultFactory(context.getBean(ConnectionPool.class));
        assertConstraintFailure(standalone.update(DefaultBatchSqlRequest.of(UPDATE.getSql()).addBatch(INVALID)));
        assertValue(0, 1);
    }

    @Test
    public void requestAndStringOverloadsKeepTheirTransactionBoundaries() {
        String sql = UPDATE.getSql() + ";";
        executor.update(SqlRequests.of(sql)).block(TIMEOUT);
        assertValue(1, 0);
        executor.update(sql).block(TIMEOUT);
        assertValue(2, 1);
    }

    @Test
    public void publisherKeepsItsTransaction() {
        DefaultBatchSqlRequest batch = DefaultBatchSqlRequest.of(UPDATE.getSql()).addBatch(INVALID);
        assertConstraintFailure(executor.update(Mono.just(batch)));
        assertValue(0, 1);
        assertConstraintFailure(executor.update(Flux.just(UPDATE, INVALID)));
        assertValue(0, 2);
        assertEquals(Integer.valueOf(2), executor.update(Flux.just(UPDATE, UPDATE)).block(TIMEOUT));
        assertValue(2, 3);
    }

    private void assertConstraintFailure(Mono<Integer> change) {
        change.as(StepVerifier::create).expectError(R2dbcException.class).verify(TIMEOUT);
    }

    private void assertValue(int expected, int transactions) {
        assertEquals(Integer.valueOf(expected), client.sql("select n from tx_test where id=1")
            .map((row, meta) -> row.get(0, Integer.class)).one().block(TIMEOUT));
        assertEquals(transactions, begins.get());
    }
}
