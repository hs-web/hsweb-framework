package org.hswebframework.web.crud.events;

import org.hswebframework.ezorm.rdb.mapping.ReactiveRepository;
import org.hswebframework.ezorm.rdb.operator.builder.fragments.NativeSql;
import org.hswebframework.web.crud.TestApplication;
import org.hswebframework.web.crud.entity.EventTestEntity;
import org.junit.Assert;
import org.junit.Before;
import org.junit.Ignore;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Component;
import org.springframework.test.context.junit4.SpringRunner;
import org.springframework.transaction.reactive.TransactionalOperator;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.test.StepVerifier;

import jakarta.annotation.PostConstruct;

import static org.junit.Assert.*;

@RunWith(SpringRunner.class)
@SpringBootTest(classes = {TestApplication.class, EntityEventListenerTest.DefaultListenerConfiguration.class})
public class EntityEventListenerTest {

    @org.springframework.boot.test.context.TestConfiguration
    static class DefaultListenerConfiguration implements EntityEventListenerCustomizer {
        private EntityEventListenerConfigure events;

        @Override
        public void customize(EntityEventListenerConfigure configure) {
            events = configure;
        }

        @Bean
        org.hswebframework.ezorm.rdb.events.EventListener extensionListener() {
            return (type, context) -> { };
        }
    }

    @Autowired
    private ReactiveRepository<EventTestEntity, String> reactiveRepository;

    @Autowired
    private TransactionalOperator transactionalOperator;

    @Autowired
    private TestEntityListener listener;

    @Autowired
    private DefaultListenerConfiguration configuration;

    @Before
    public void before() {
        listener.reset();
    }

    @Test
    public void test() {
        Mono.just(EventTestEntity.of("test", 1))
            .as(reactiveRepository::insert)
            .as(StepVerifier::create)
            .expectNext(1)
            .verifyComplete();
        Assert.assertEquals(listener.created.getAndSet(0), 1);


    }

    @Test
    public void afterOnlyDoesNotRunPrepareOrBefore() {
        var entity = EventTestEntity.of("old", 7);
        reactiveRepository.insert(entity).block();
        configuration.events.disable(EventTestEntity.class, EntityEventType.modify,
                                     EntityEventPhase.prepare, EntityEventPhase.before);
        try {
            reactiveRepository.createUpdate().set("name", "prepare-xx").increment("age", 2)
                .where("id", entity.getId()).execute().block();
            var stored = reactiveRepository.findById(entity.getId()).block();
            assertEquals("prepare-xx", stored.getName());
            assertEquals(Integer.valueOf(9), stored.getAge());
            assertEquals(0, listener.beforeModify.get());
            assertEquals(1, listener.modified.get());
        } finally {
            configuration.events.enable(EventTestEntity.class, EntityEventType.modify,
                                        EntityEventPhase.prepare, EntityEventPhase.before);
        }
    }

    @Test
    public void prepareCannotChangeAnExcludedColumnInTheEventOrDatabase() {
        var entity = EventTestEntity.of("old", 7);
        reactiveRepository.insert(entity).block();
        reactiveRepository.createUpdate().set("name", "prepare-direct").increment("age", 2)
            .excludes(EventTestEntity::getAge).where("id", entity.getId()).execute().block();
        var stored = reactiveRepository.findById(entity.getId()).block();
        assertEquals("prepared", stored.getName());
        assertEquals(Integer.valueOf(7), stored.getAge());
        assertEquals(stored.getAge(), listener.lastModifiedAge);
    }

    @Test
    public void prepareKeepsAtomicAssignmentsAndCanEditOrdinaryColumns() {
        EventTestEntity entity = EventTestEntity.of("old", 7);
        reactiveRepository.insert(entity)
            .then(Mono.defer(() -> reactiveRepository.createUpdate()
                .setIfNull(EventTestEntity::getName, "new")
                .increment(EventTestEntity::getAge, 2)
                .where("id", entity.getId()).execute()))
            .then(Mono.defer(() -> reactiveRepository.findById(entity.getId())))
            .as(StepVerifier::create)
            .assertNext(row -> {
                assertEquals("old", row.getName());
                assertEquals(Integer.valueOf(9), row.getAge());
            })
            .verifyComplete();

        reactiveRepository.createUpdate()
            .set("name", "prepare-xx")
            .increment("age", 1)
            .where("id", entity.getId()).execute()
            .then(reactiveRepository.findById(entity.getId()))
            .as(StepVerifier::create)
            .assertNext(row -> {
                assertEquals("prepare-0", row.getName());
                assertEquals(Integer.valueOf(10), row.getAge());
            })
            .verifyComplete();
    }

    @Test
    public void testPrepareModifySetNull() {
        EventTestEntity entity = EventTestEntity.of("prepare-setNull", 20);
        reactiveRepository
            .insert(entity)
            .as(StepVerifier::create)
            .expectNext(1)
            .verifyComplete();
        Assert.assertEquals(listener.created.getAndSet(0), 1);

        reactiveRepository
            .createUpdate()
            .set("name", "prepare-setNull-set")
            .setNull("age")
            .where("id", entity.getId())
            .execute()
            .as(StepVerifier::create)
            .expectNextCount(1)
            .verifyComplete();

        reactiveRepository
            .findById(entity.getId())
            .mapNotNull(EventTestEntity::getAge)
            .as(StepVerifier::create)
            .expectComplete()
            .verify();

    }

    @Test
    public void updateByIdWritesPreparedFieldsInsteadOfReplayingThePatch() {
        var entity = EventTestEntity.of("old", 7);
        reactiveRepository.insert(entity).block();
        var patch = EventTestEntity.of("prepare-direct", 8);
        assertEquals(Integer.valueOf(1), reactiveRepository.updateById(entity.getId(), Mono.just(patch)).block());
        var stored = reactiveRepository.findById(entity.getId()).block();
        assertEquals("prepared", stored.getName());
        assertEquals(Integer.valueOf(90), stored.getAge());
        assertEquals(stored.getAge(), listener.lastModifiedAge);
    }

    @Test
    public void testUpdateByIdPreservesEntityEventsWithDefaultIdListener() {
        EventTestEntity entity = EventTestEntity.of("update-by-id", 10);
        reactiveRepository.insert(entity).block();
        EventTestEntity patch = new EventTestEntity();
        patch.setAge(20);

        assertEquals(Integer.valueOf(1), reactiveRepository.updateById(entity.getId(), Mono.just(patch)).block());
        assertEquals(1, listener.modified.get());
        assertEquals(1, listener.beforeModify.get());
        EventTestEntity saved = reactiveRepository.findById(entity.getId()).block();
        assertEquals("update-by-id", saved.getName());
        assertEquals(Integer.valueOf(20), saved.getAge());
    }

    @Test
    public void testPrepareModify() {
        EventTestEntity entity = EventTestEntity.of("prepare", 10);
        reactiveRepository
            .insert(entity)
            .as(StepVerifier::create)
            .expectNext(1)
            .verifyComplete();
        Assert.assertEquals(listener.created.getAndSet(0), 1);

        reactiveRepository
            .createUpdate()
            .set("name", "prepare-xx")
            .set("age", 20)
            .where("id", entity.getId())
            .execute()
            .as(StepVerifier::create)
            .expectNextCount(1)
            .verifyComplete();

        reactiveRepository
            .findById(entity.getId())
            .map(EventTestEntity::getName)
            .as(StepVerifier::create)
            .expectNext("prepare-0")
            .verifyComplete();

    }

    @Test
    public void nativeCaseUsesTheSameOldRowInTheEventAndDatabase() {
        var entity = EventTestEntity.of("old", 7);
        reactiveRepository.insert(entity).block();
        for (int expected : new int[]{5, 3, 1, 0}) {
            reactiveRepository.createUpdate()
                .set("name", "prepare-direct")
                .set("age", NativeSql.of("case when age - ? <= ? then 0 else age - ? end", 2, 0, 2))
                .where("id", entity.getId()).execute().block();
            var stored = reactiveRepository.findById(entity.getId()).block();
            assertEquals(Integer.valueOf(expected), stored.getAge());
            assertEquals(stored.getAge(), listener.lastModifiedAge);
            assertEquals("prepared", stored.getName());
        }
    }

    @Test
    public void prepareCannotReplaceNativeSqlAndParametersKeepTheirOrder() {
        var entity = EventTestEntity.of("old", 7);
        reactiveRepository.insert(entity).block();
        reactiveRepository.createUpdate()
            .set("name", "prepare-direct")
            .set("age", NativeSql.of("coalesce(age + ?, ?)", 2, 10))
            .where("id", entity.getId()).execute().block();
        var stored = reactiveRepository.findById(entity.getId()).block();
        assertEquals("prepared", stored.getName());
        assertEquals(Integer.valueOf(9), stored.getAge());
        assertEquals(stored.getAge(), listener.lastModifiedAge);

        reactiveRepository.createUpdate().set("age", NativeSql.of("null"))
            .where("id", entity.getId()).execute().block();
        assertNull(reactiveRepository.findById(entity.getId()).block().getAge());
        assertNull(listener.lastModifiedAge);
    }

    @Test
    public void testUpdateNative() {
        EventTestEntity entity = EventTestEntity.of("test-update-native", null);
        reactiveRepository
            .insert(entity)
            .as(StepVerifier::create)
            .expectNext(1)
            .verifyComplete();
        Assert.assertEquals(listener.created.getAndSet(0), 1);

        reactiveRepository
            .createUpdate()
            .set(EventTestEntity::getAge, NativeSql.of("coalesce(age+1,?)", 10))
            .where()
            .is(entity::getName)
            .execute()
            .as(StepVerifier::create)
            .expectNext(1)
            .verifyComplete();

        Assert.assertEquals(1, listener.modified.getAndSet(0));
        assertEquals(Integer.valueOf(10), listener.lastModifiedAge);
        assertEquals(listener.lastModifiedAge, reactiveRepository.findById(entity.getId()).block().getAge());

    }

    @Test
    public void testInsertBatch() {
        reactiveRepository.createQuery()
                          .where(EventTestEntity::getId, "test")
                          .fetch()
                          .then()
                          .as(StepVerifier::create)
                          .expectComplete()
                          .verify();
        Assert.assertEquals(listener.beforeQuery.getAndSet(0), 1);


        Flux.just(EventTestEntity.of("test2", 1), EventTestEntity.of("test3", 2))
            .as(reactiveRepository::insert)
            .as(StepVerifier::create)
            .expectNext(2)
            .verifyComplete();
        Assert.assertEquals(listener.created.getAndSet(0), 2);
        Assert.assertEquals(listener.beforeCreate.getAndSet(0), 2);

        reactiveRepository
            .createUpdate().set("age", 3).where().in("name", "test2", "test3").execute()
            .as(StepVerifier::create)
            .expectNext(2)
            .verifyComplete();

        Assert.assertEquals(listener.modified.getAndSet(0), 2);
        Assert.assertEquals(listener.beforeModify.getAndSet(0), 2);

        reactiveRepository.createDelete().where().in("name", "test2", "test3").execute()
                          .as(StepVerifier::create)
                          .expectNext(2)
                          .verifyComplete();

        Assert.assertEquals(listener.deleted.getAndSet(0), 2);
        Assert.assertEquals(listener.beforeDelete.getAndSet(0), 2);

        reactiveRepository.save(EventTestEntity.of("test2", 1))
                          .then()
                          .as(StepVerifier::create)
                          .expectComplete()
                          .verify();

        Assert.assertEquals(listener.saved.getAndSet(0), 1);
        Assert.assertEquals(listener.beforeSave.getAndSet(0), 1);


    }

    @Test
    @Ignore
    public void testInsertError() {
        Flux.just(EventTestEntity.of("test2", 1), EventTestEntity.of("test3", 2))
            .as(reactiveRepository::insert)
            .flatMap(i -> Mono.error(new RuntimeException()))
            .as(transactionalOperator::transactional)
            .as(StepVerifier::create)
            .verifyError();

        Assert.assertEquals(listener.created.getAndSet(0), 0);
    }


    @Test
    public void testDoNotFire() {
        Mono.just(EventTestEntity.of("test", 1))
            .as(reactiveRepository::insert)
            .as(EntityEventHelper::setDoNotFireEvent)
            .as(StepVerifier::create)
            .expectNext(1)
            .verifyComplete();
        Assert.assertEquals(listener.created.getAndSet(0), 0);


    }

}
