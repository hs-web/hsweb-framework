package org.hswebframework.web.authorization.token.redis;

import io.lettuce.core.resource.DefaultClientResources;
import org.hswebframework.web.authorization.token.TokenState;
import org.hswebframework.web.authorization.token.UserToken;
import org.hswebframework.web.authorization.token.UserTokenManager;
import org.hswebframework.web.authorization.token.AuthenticationUserToken;
import org.hswebframework.web.authorization.token.UserTokenBeforeCreateEvent;
import org.hswebframework.web.authorization.simple.SimpleAuthentication;
import org.junit.After;
import org.junit.AfterClass;
import org.junit.Before;
import org.junit.BeforeClass;
import org.junit.Test;
import org.springframework.context.support.GenericApplicationContext;
import org.springframework.data.redis.connection.RedisStandaloneConfiguration;
import org.springframework.data.redis.connection.lettuce.LettuceClientConfiguration;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import org.springframework.data.redis.core.ReactiveHashOperations;
import org.springframework.data.redis.core.ReactiveRedisOperations;
import org.springframework.data.redis.core.ReactiveRedisTemplate;
import org.springframework.data.redis.core.ReactiveSetOperations;
import org.springframework.data.redis.core.ScanOptions;
import org.springframework.data.redis.serializer.RedisSerializationContext;
import org.springframework.data.redis.serializer.RedisSerializer;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.core.publisher.Sinks;
import reactor.test.StepVerifier;
import reactor.test.scheduler.VirtualTimeScheduler;

import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.Assert.*;

/** Requires a dedicated Redis at test.redis.host/test.redis.port; never flushes the database. */
public class RedisUserTokenManagerCleanupTest {

    private static final Duration TIMEOUT = Duration.ofSeconds(10);
    private static LettuceConnectionFactory factory;
    private static DefaultClientResources resources;
    private ReactiveRedisOperations<Object, Object> redis;
    private final List<RedisUserTokenManager> managers = new ArrayList<>();
    private String id;

    @BeforeClass
    public static void connect() {
        resources = DefaultClientResources.builder().ioThreadPoolSize(2).computationThreadPoolSize(2).build();
        RedisStandaloneConfiguration server = new RedisStandaloneConfiguration(
            System.getProperty("test.redis.host", "127.0.0.1"), Integer.getInteger("test.redis.port", 16389));
        String password = System.getenv("JETLINKS_TEST_REDIS_PASSWORD");
        if (password != null && !password.isEmpty()) server.setPassword(password);
        factory = new LettuceConnectionFactory(server, LettuceClientConfiguration.builder()
            .clientResources(resources).commandTimeout(TIMEOUT).build());
        factory.afterPropertiesSet();
        factory.start();
    }

    @AfterClass
    public static void disconnect() {
        factory.destroy();
        resources.shutdown();
    }

    @Before
    public void prepare() {
        id = "token-cleanup-test-" + UUID.randomUUID();
        redis = new ReactiveRedisTemplate<>(factory, RedisSerializationContext.<Object, Object>newSerializationContext()
            .key((RedisSerializer) RedisSerializer.string()).value(RedisSerializer.java())
            .hashKey(RedisSerializer.string()).hashValue(RedisSerializer.java()).build());
    }

    @After
    public void cleanup() {
        managers.forEach(RedisUserTokenManager::close);
        redis.scan(ScanOptions.scanOptions().match("*" + id + "*").build())
             .concatMap(redis::delete).then().block(TIMEOUT);
    }

    @Test
    public void removesExpiredMappingsWithoutConsultingLocalCache() {
        RedisUserTokenManager manager = manager(redis);
        String token = token("expired");
        UserToken snapshot = manager.signIn(token, "test", id, 60_000).block(TIMEOUT);
        manager.setLocalCache(new HashMap<>(Collections.singletonMap(token, (SimpleUserToken) snapshot)));
        // Wait for actual TTL expiry before asserting what index reconciliation does.
        assertTrue(redis.expire(tokenKey(token), Duration.ofMillis(25)).block(TIMEOUT));
        StepVerifier.create(Mono.defer(() -> redis.hasKey(tokenKey(token)))
            .filter(exists -> !exists).repeatWhenEmpty(100, times -> times.delayElements(Duration.ofMillis(10))))
            .expectNext(false).verifyComplete();

        manager.checkExpiredToken().block(TIMEOUT);
        assertFalse(redis.hasKey(userKey(id)).block(TIMEOUT));
        assertFalse(redis.hasKey(tokenKey(token)).block(TIMEOUT));
        manager.checkExpiredToken().block(TIMEOUT);
    }

    @Test
    public void preservesValidPermanentAndOfflineTokensAndRejectsMalformedOrForeignMappings() {
        RedisUserTokenManager manager = manager(redis);
        for (String suffix : Arrays.asList("valid", "permanent", "offline", "locked")) {
            manager.signIn(token(suffix), "test", id, "permanent".equals(suffix) ? -1 : 60_000).block(TIMEOUT);
        }
        manager.changeTokenState(token("offline"), TokenState.offline).block(TIMEOUT);
        manager.changeTokenState(token("locked"), TokenState.lock).block(TIMEOUT);
        manager.signIn(token("foreign"), "test", id + "-other", 60_000).block(TIMEOUT);
        redis.opsForHash().put(tokenKey(token("malformed")), "lastRequestTime", 1L).block(TIMEOUT);
        redis.opsForSet().add(userKey(id), token("malformed"), token("foreign"), token("missing")).block(TIMEOUT);

        manager.checkExpiredToken().block(TIMEOUT);

        assertEquals(Long.valueOf(4), redis.opsForSet().size(userKey(id)).block(TIMEOUT));
        assertEquals(Long.valueOf(-1), redis.execute(connection -> connection.keyCommands()
            .pTtl(ByteBuffer.wrap(tokenKey(token("permanent")).getBytes(StandardCharsets.UTF_8)))).single().block(TIMEOUT));
        assertTrue(redis.hasKey(tokenKey(token("foreign"))).block(TIMEOUT));
        assertTrue(redis.opsForSet().isMember(userKey(id + "-other"), token("foreign")).block(TIMEOUT));
        assertTrue(redis.hasKey(tokenKey(token("malformed"))).block(TIMEOUT));
    }

    @Test
    public void userQueriesUseBoundedSnapshotsAndOnlyReturnOwnedTokens() {
        ReactiveSetOperations<Object, Object> sets = redis.opsForSet();
        ReactiveSetOperations<Object, Object> checkedSets = proxy(ReactiveSetOperations.class, (method, args) -> {
            if ("members".equals(method.getName()) || "scan".equals(method.getName())) {
                throw new AssertionError("Unbounded reads and cursor enumeration must not be used");
            }
            return invoke(sets, method, args);
        });
        RedisUserTokenManager manager = manager(withSets(checkedSets));
        manager.signIn(token("valid"), "test", id, 60_000).block(TIMEOUT);
        manager.signIn(token("foreign"), "test", id + "-other", 60_000).block(TIMEOUT);
        sets.add(userKey(id), token("missing"), token("foreign")).block(TIMEOUT);

        StepVerifier.create(manager.getByUserId(id)).expectNextMatches(t -> t.getToken().equals(token("valid")))
                    .verifyComplete();
        assertEquals(Long.valueOf(3), sets.size(userKey(id)).block(TIMEOUT));
        manager.checkExpiredToken().block(TIMEOUT);
        assertEquals(Long.valueOf(1), sets.size(userKey(id)).block(TIMEOUT));
    }

    @Test
    public void restoresIndexIfTokenWasRecreatedBeforeRemoval() {
        AtomicReference<RedisUserTokenManager> owner = new AtomicReference<>();
        AtomicBoolean recreate = new AtomicBoolean(true);
        ReactiveSetOperations<Object, Object> sets = redis.opsForSet();
        ReactiveSetOperations<Object, Object> intercepted = proxy(ReactiveSetOperations.class, (method, args) -> {
            Object result = invoke(sets, method, args);
            if ("remove".equals(method.getName()) && recreate.compareAndSet(true, false)) {
                return owner.get().signIn(token("resigned"), "test", id, 60_000).then((Mono<Long>) result);
            }
            return result;
        });
        RedisUserTokenManager manager = manager(withSets(intercepted));
        owner.set(manager);
        sets.add(userKey(id), token("resigned")).block(TIMEOUT);

        manager.checkExpiredToken().block(TIMEOUT);

        assertFalse(recreate.get());
        assertTrue(sets.isMember(userKey(id), token("resigned")).block(TIMEOUT));
        assertTrue(redis.hasKey(tokenKey(token("resigned"))).block(TIMEOUT));
    }

    @Test
    public void boundsMemberChecksAcrossMultipleLargeSets() throws Exception {
        ReactiveHashOperations<Object, String, Object> hashes = redis.opsForHash();
        Sinks.Empty<Void> gate = Sinks.empty();
        CountDownLatch firstBatch = new CountDownLatch(16);
        AtomicInteger active = new AtomicInteger();
        AtomicInteger maximum = new AtomicInteger();
        ReactiveHashOperations<Object, String, Object> interceptedHashes = proxy(ReactiveHashOperations.class, (method, args) -> {
            Object result = invoke(hashes, method, args);
            if ("multiGet".equals(method.getName())) {
                return Mono.defer(() -> {
                    maximum.accumulateAndGet(active.incrementAndGet(), Math::max);
                    firstBatch.countDown();
                    return gate.asMono().then((Mono<List<Object>>) result)
                               .doOnSuccess(ignore -> active.decrementAndGet());
                });
            }
            return result;
        });
        ReactiveSetOperations<Object, Object> sets = redis.opsForSet();
        AtomicInteger batches = new AtomicInteger();
        ReactiveSetOperations<Object, Object> interceptedSets = proxy(ReactiveSetOperations.class, (method, args) -> {
            if ("members".equals(method.getName()) || "scan".equals(method.getName())) throw new AssertionError("Unbounded reads and cursor enumeration must not be used");
            if ("pop".equals(method.getName())) batches.incrementAndGet();
            return invoke(sets, method, args);
        });
        ReactiveRedisOperations<Object, Object> operations = proxy(ReactiveRedisOperations.class, (method, args) -> {
            if ("opsForHash".equals(method.getName())) return interceptedHashes;
            if ("opsForSet".equals(method.getName())) return interceptedSets;
            return invoke(redis, method, args);
        });
        for (int user = 0; user < 3; user++) {
            Object[] members = new Object[600];
            for (int member = 0; member < members.length; member++) members[member] = token(user + "-" + member);
            sets.add(userKey(id + user), members).block(TIMEOUT);
        }
        RedisUserTokenManager manager = manager(operations);
        CompletableFuture<Void> completed = manager.checkExpiredToken().toFuture();
        try {
            assertTrue("Expected a full concurrent batch", firstBatch.await(5, TimeUnit.SECONDS));
            assertEquals(16, active.get());
        } finally {
            gate.tryEmitEmpty();
        }
        completed.get(20, TimeUnit.SECONDS);
        assertTrue(maximum.get() <= 16);
        assertTrue(batches.get() >= 15);
        for (int user = 0; user < 3; user++) assertFalse(redis.hasKey(userKey(id + user)).block(TIMEOUT));
    }

    @Test
    public void failedRedisReadDoesNotRemoveMappingAndNextRunCanRecover() {
        AtomicBoolean fail = new AtomicBoolean(true);
        ReactiveHashOperations<Object, String, Object> hashes = redis.opsForHash();
        ReactiveHashOperations<Object, String, Object> intercepted = proxy(ReactiveHashOperations.class, (method, args) -> {
            if ("multiGet".equals(method.getName()) && fail.get()) {
                return Mono.error(new IllegalStateException("simulated read failure"));
            }
            return invoke(hashes, method, args);
        });
        ReactiveRedisOperations<Object, Object> operations = proxy(ReactiveRedisOperations.class, (method, args) ->
            "opsForHash".equals(method.getName()) ? intercepted : invoke(redis, method, args));
        RedisUserTokenManager manager = manager(operations);
        redis.opsForSet().add(userKey(id), token("missing")).block(TIMEOUT);

        StepVerifier.create(manager.checkExpiredToken()).expectError(IllegalStateException.class).verify();
        assertTrue(redis.opsForSet().isMember(userKey(id), token("missing")).block(TIMEOUT));
        fail.set(false);
        manager.checkExpiredToken().block(TIMEOUT);
        assertFalse(redis.hasKey(userKey(id)).block(TIMEOUT));
    }

    @Test
    public void shortCircuitLoginQueryDoesNotLoseConcurrentlyResignedMapping() throws Exception {
        String resigned = token("query-resigned");
        String valid = token("query-valid");
        CountDownLatch initialRead = new CountDownLatch(1);
        CountDownLatch removed = new CountDownLatch(1);
        AtomicInteger removals = new AtomicInteger();
        Sinks.Empty<Void> allowRemove = Sinks.empty();
        Sinks.Empty<Void> allowValid = Sinks.empty();
        ReactiveHashOperations<Object, String, Object> hashes = redis.opsForHash();
        ReactiveHashOperations<Object, String, Object> observedHashes = proxy(ReactiveHashOperations.class, (method, args) -> {
            Object result = invoke(hashes, method, args);
            if ("entries".equals(method.getName()) && tokenKey(resigned).equals(args[0])) {
                return ((Flux<?>) result).doFinally(ignore -> initialRead.countDown());
            }
            if ("entries".equals(method.getName()) && tokenKey(valid).equals(args[0])) {
                return allowValid.asMono().thenMany((Flux<?>) result);
            }
            if ("multiGet".equals(method.getName()) && tokenKey(resigned).equals(args[0])) {
                return Mono.never(); // Hold the repair read until any() cancels the unfinished branch.
            }
            return result;
        });
        ReactiveSetOperations<Object, Object> sets = redis.opsForSet();
        ReactiveSetOperations<Object, Object> observedSets = proxy(ReactiveSetOperations.class, (method, args) -> {
            Object result = invoke(sets, method, args);
            if ("remove".equals(method.getName()) && userKey(id).equals(args[0])) {
                removals.incrementAndGet();
                return allowRemove.asMono().then((Mono<Long>) result).doOnSuccess(ignore -> removed.countDown());
            }
            return result;
        });
        ReactiveRedisOperations<Object, Object> operations = proxy(ReactiveRedisOperations.class, (method, args) -> {
            if ("opsForHash".equals(method.getName())) return observedHashes;
            if ("opsForSet".equals(method.getName())) return observedSets;
            return invoke(redis, method, args);
        });
        RedisUserTokenManager manager = manager(operations);
        manager.signIn(valid, "test", id, 60_000).block(TIMEOUT);
        sets.add(userKey(id), resigned).block(TIMEOUT);
        manager.setLocalCache(new HashMap<>());
        CompletableFuture<Boolean> query = manager.userIsLoggedIn(id).toFuture();
        try {
            assertTrue(initialRead.await(5, TimeUnit.SECONDS));
            manager.signIn(resigned, "test", id, 60_000).block(TIMEOUT);
            allowRemove.tryEmitEmpty();
            if (removals.get() != 0) assertTrue(removed.await(5, TimeUnit.SECONDS));
            allowValid.tryEmitEmpty();
            assertTrue(query.get(5, TimeUnit.SECONDS));
            assertTrue(redis.hasKey(tokenKey(resigned)).block(TIMEOUT));
            assertTrue(sets.isMember(userKey(id), resigned).block(TIMEOUT));
        } finally {
            allowRemove.tryEmitEmpty();
            allowValid.tryEmitEmpty();
            query.cancel(true);
        }
    }

    @Test
    public void atomicTouchUpdatesBinaryHashValuesAndDoesNotRecreateDeletedTokens() {
        RedisUserTokenManager manager = manager(redis);
        UserToken token = manager.signIn(token("touch"), "test", id, 60_000).block(TIMEOUT);
        ((SimpleUserToken) token).setLastRequestTime(123456L);
        manager.touchToken(token).block(TIMEOUT);
        assertEquals(123456L, redis.opsForHash().get(tokenKey(token.getToken()), "lastRequestTime").block(TIMEOUT));
        Duration ttl = redis.getExpire(tokenKey(token.getToken())).block(TIMEOUT);
        assertTrue(ttl.toMillis() > 50_000 && ttl.toMillis() <= 60_000);

        redis.delete(tokenKey(token.getToken())).block(TIMEOUT);
        manager.touchToken(token).block(TIMEOUT);
        assertFalse(redis.hasKey(tokenKey(token.getToken())).block(TIMEOUT));
        redis.opsForHash().put(tokenKey(token.getToken()), "lastRequestTime", 1L).block(TIMEOUT);
        manager.touchToken(token).block(TIMEOUT);
        assertEquals(1L, redis.opsForHash().get(tokenKey(token.getToken()), "lastRequestTime").block(TIMEOUT));
    }

    @Test
    public void touchAndDeleteCanRaceWithoutResurrection() {
        RedisUserTokenManager manager = manager(redis);
        for (int i = 0; i < 30; i++) {
            UserToken token = manager.signIn(token("race"), "test", id, 60_000).block(TIMEOUT);
            Mono.when(manager.touchToken(token), redis.delete(tokenKey(token.getToken()))).block(TIMEOUT);
            assertFalse(redis.hasKey(tokenKey(token.getToken())).block(TIMEOUT));
        }
    }

    @Test
    public void staleTouchDoesNotShortenResignedTokenLifetime() {
        RedisUserTokenManager manager = manager(redis);
        UserToken previous = manager.signIn(token("resign-timeout"), "test", id, 1_000).block(TIMEOUT);
        manager.signIn(previous.getToken(), "test", id, 60_000).block(TIMEOUT);

        manager.touchToken(previous).block(TIMEOUT);

        assertTrue(redis.getExpire(tokenKey(previous.getToken())).block(TIMEOUT).toMillis() > 50_000);
        assertEquals(60_000L, redis.opsForHash().get(tokenKey(previous.getToken()), "maxInactiveInterval").block(TIMEOUT));
    }

    @Test
    public void staleTouchDoesNotOverwriteALaterSignInWithTheSameTimeout() {
        RedisUserTokenManager manager = manager(redis);
        UserToken previous = manager.signIn(token("resign-generation"), "test", id, 60_000).block(TIMEOUT);
        String key = tokenKey(previous.getToken());
        long currentRequestTime = previous.getLastRequestTime() + 1;
        // Model a later issuance deterministically, without relying on wall-clock timing between Redis calls.
        HashMap<String, Object> current = new HashMap<>();
        current.put("signInTime", previous.getSignInTime() + 1);
        current.put("lastRequestTime", currentRequestTime);
        redis.opsForHash().putAll(key, current).block(TIMEOUT);

        manager.touchToken(previous).block(TIMEOUT);

        assertEquals(currentRequestTime, redis.opsForHash().get(key, "lastRequestTime").block(TIMEOUT));
    }

    @Test
    public void creationEventExpiryIsAppliedToStoredAndCachedToken() {
        RedisUserTokenManager manager = manager(redis);
        manager.setEventPublisher(event -> {
            if (event instanceof UserTokenBeforeCreateEvent) {
                ((UserTokenBeforeCreateEvent) event).setExpires(60_000);
            }
        });
        UserToken signed = manager.signIn(token("event-expiry"), "test", id, 600_000).block(TIMEOUT);
        String key = tokenKey(signed.getToken());

        assertEquals(60_000L, signed.getMaxInactiveInterval());
        assertEquals(60_000L, redis.opsForHash().get(key, "maxInactiveInterval").block(TIMEOUT));
        manager.touchToken(signed).block(TIMEOUT);
        assertTrue(redis.getExpire(key).block(TIMEOUT).toMillis() <= 60_000);
        ((SimpleUserToken) signed).setLastRequestTime(System.currentTimeMillis() - 60_001);
        assertTrue(signed.isExpired());
    }

    @Test
    public void resigningAsPermanentRemovesPreviousExpiryAndRejectsOldTouch() {
        RedisUserTokenManager manager = manager(redis);
        for (long permanent : new long[]{-1, 0}) {
            String token = token("permanent-resign-" + permanent);
            UserToken previous = manager.signIn(token, "test", id, 1_000).block(TIMEOUT);
            manager.signIn(token, "test", id, permanent).block(TIMEOUT);
            manager.touchToken(previous).block(TIMEOUT);

            assertEquals(Long.valueOf(-1), redis.execute(connection -> connection.keyCommands()
                .pTtl(ByteBuffer.wrap(tokenKey(token).getBytes(StandardCharsets.UTF_8)))).single().block(TIMEOUT));
            assertEquals(permanent, redis.opsForHash().get(tokenKey(token), "maxInactiveInterval").block(TIMEOUT));
        }
    }

    @Test
    public void authenticationSnapshotsAndSignOutFlowsSurviveIndexMaintenance() {
        RedisUserTokenManager manager = manager(redis);
        UserToken first = manager.signIn(token("auth"), "test", id, 60_000, new SimpleAuthentication()).block(TIMEOUT);
        manager.signIn(token("other"), "test", id, 60_000).block(TIMEOUT);
        manager.touchToken(first).block(TIMEOUT);
        manager.checkExpiredToken().block(TIMEOUT);
        manager.setLocalCache(new HashMap<>());

        UserToken stored = manager.getByToken(first.getToken()).block(TIMEOUT);
        assertTrue(stored instanceof AuthenticationUserToken);
        assertNotNull(((AuthenticationUserToken) stored).getAuthentication());
        manager.signOutByToken(first.getToken()).block(TIMEOUT);
        assertFalse(redis.hasKey(tokenKey(first.getToken())).block(TIMEOUT));
        assertEquals(Long.valueOf(1), redis.opsForSet().size(userKey(id)).block(TIMEOUT));
        manager.signOutByUserId(id).block(TIMEOUT);
        assertFalse(redis.hasKey(tokenKey(token("other"))).block(TIMEOUT));
        assertFalse(redis.hasKey(userKey(id)).block(TIMEOUT));
    }

    @Test
    public void containerCloseCancelsOwnedChannelSubscription() {
        AtomicBoolean cancelled = new AtomicBoolean();
        ReactiveRedisOperations<Object, Object> operations = proxy(ReactiveRedisOperations.class, (method, args) -> {
            if ("listenToChannel".equals(method.getName())) return Flux.never().doOnCancel(() -> cancelled.set(true));
            return invoke(redis, method, args);
        });
        RedisUserTokenManager manager = manager(operations);
        try (GenericApplicationContext context = new GenericApplicationContext()) {
            context.registerBean(UserTokenManager.class, () -> manager);
            context.refresh();
            assertFalse(cancelled.get());
        }
        assertTrue(cancelled.get());
        manager.close();
        assertTrue(cancelled.get());
    }

    @Test
    public void slowTouchBatchDoesNotTerminateLaterTouchBatches() {
        VirtualTimeScheduler clock = VirtualTimeScheduler.getOrSet();
        Sinks.Empty<Void> pending = Sinks.empty();
        AtomicInteger batches = new AtomicInteger();
        RedisUserTokenManager manager = new RedisUserTokenManager(redis) {
            @Override
            Mono<Void> touchToken(UserToken token) {
                batches.incrementAndGet();
                return pending.asMono();
            }
        };
        managers.add(manager);
        SimpleUserToken token = new SimpleUserToken();
        token.setToken(token("slow"));
        token.setUserId(id);
        token.setState(TokenState.normal);
        token.setMaxInactiveInterval(60_000);
        token.setLastRequestTime(System.currentTimeMillis());
        manager.setLocalCache(new HashMap<>(Collections.singletonMap(token.getToken(), token)));
        try {
            for (int i = 0; i < 4; i++) {
                manager.touch(token.getToken()).block(TIMEOUT);
                clock.advanceTimeBy(Duration.ofSeconds(10));
            }
            pending.tryEmitEmpty();
            int completed = batches.get();
            manager.touch(token.getToken()).block(TIMEOUT);
            clock.advanceTimeBy(Duration.ofSeconds(10));
            assertTrue(batches.get() > completed);
        } finally {
            manager.close();
            VirtualTimeScheduler.reset();
        }
    }

    @Test
    public void returnsEveryDistinctMemberAtBatchBoundaries() {
        RedisUserTokenIndex index = new RedisUserTokenIndex(redis);
        for (int n : new int[]{0, 1, 127, 128, 129, 256, 257, 300, 550, 1025}) {
            String key = userKey(id + "-" + n);
            List<String> expected = java.util.stream.IntStream.range(0, n)
                .mapToObj(i -> token("member-" + i)).toList();
            if (n > 0) redis.opsForSet().add(key, expected.toArray()).block(TIMEOUT);
            List<String> actual = index.members(key).collectList().block(TIMEOUT);
            assertEquals(n, actual.size());
            assertEquals(new HashSet<>(expected), new HashSet<>(actual));
        }
    }

    @Test
    public void snapshotSurvivesEqualSizeReplacementAndIsFreedOnCancel() {
        String key = userKey(id);
        List<String> initial = java.util.stream.IntStream.range(0, 550).mapToObj(i -> token("member-" + i)).toList();
        redis.opsForSet().add(key, initial.toArray()).block(TIMEOUT);
        AtomicReference<Object> snapshot = new AtomicReference<>();
        ReactiveSetOperations<Object, Object> sets = redis.opsForSet();
        ReactiveSetOperations<Object, Object> observed = proxy(ReactiveSetOperations.class, (method, args) -> {
            Object result = invoke(sets, method, args);
            if ("pop".equals(method.getName()) && snapshot.compareAndSet(null, args[0])) {
                return sets.remove(key, initial.get(0)).then(sets.add(key, token("replacement")))
                    .thenMany((Flux<?>) result);
            }
            return result;
        });
        RedisUserTokenIndex index = new RedisUserTokenIndex(withSets(observed));
        assertEquals(new HashSet<>(initial), index.members(key).collect(java.util.stream.Collectors.toSet()).block(TIMEOUT));
        assertTrue(sets.isMember(key, token("replacement")).block(TIMEOUT));
        assertFalse(redis.hasKey(snapshot.get()).block(TIMEOUT));
        snapshot.set(null);
        StepVerifier.create(index.members(key).take(1)).expectNextCount(1).verifyComplete();
        assertNotNull(snapshot.get());
        StepVerifier.create(Mono.defer(() -> redis.hasKey(snapshot.get()))
            .filter(exists -> !exists).repeatWhenEmpty(100, times -> times.delayElements(Duration.ofMillis(10))))
            .expectNext(false).verifyComplete();
    }

    @Test
    public void missingSnapshotIsAnErrorAndLeavesSourceIntact() {
        String key = userKey(id);
        Object[] members = java.util.stream.IntStream.range(0, 300).mapToObj(i -> token("member-" + i)).toArray();
        redis.opsForSet().add(key, members).block(TIMEOUT);
        ReactiveSetOperations<Object, Object> sets = redis.opsForSet();
        AtomicInteger reads = new AtomicInteger();
        ReactiveSetOperations<Object, Object> interrupted = proxy(ReactiveSetOperations.class, (method, args) -> {
            Object result = invoke(sets, method, args);
            if ("pop".equals(method.getName()) && reads.incrementAndGet() == 2) {
                return redis.delete(args[0]).thenMany((Flux<?>) result);
            }
            return result;
        });
        StepVerifier.create(new RedisUserTokenIndex(withSets(interrupted)).members(key))
            .expectNextCount(128).expectErrorMessage("Incomplete user index snapshot").verify(TIMEOUT);
        assertEquals(Long.valueOf(300), sets.size(key).block(TIMEOUT));
    }

    @Test
    public void concurrentQueriesReconciliationAndBulkStateUseCompleteSnapshots() {
        RedisUserTokenManager writer = manager(redis);
        RedisUserTokenManager reader = manager(redis);
        Duration timeout = Duration.ofSeconds(60);
        List<String> tokens = java.util.stream.IntStream.range(0, 300).mapToObj(i -> token("session-" + i)).toList();
        Flux.fromIterable(tokens).flatMap(t -> writer.signIn(t, "test", id, 300_000), 24).then().block(timeout);
        redis.opsForSet().add(userKey(id), token("missing")).block(TIMEOUT);
        Mono.when(Flux.range(0, 4).flatMap(i -> reader.getByUserId(id).map(UserToken::getToken)
                .collectList().doOnNext(actual -> {
                    assertEquals(tokens.size(), actual.size());
                    assertEquals(new HashSet<>(tokens), new HashSet<>(actual));
                }), 4), writer.checkExpiredToken(), writer.changeUserState(id, TokenState.lock)).block(timeout);
        assertEquals(Long.valueOf(300), redis.opsForSet().size(userKey(id)).block(TIMEOUT));
        assertEquals(Long.valueOf(300), reader.getByUserId(id).filter(t -> t.getState() == TokenState.lock)
            .count().block(timeout));
        Mono.when(writer.signOutByUserId(id), reader.signOutByUserId(id)).block(timeout);
        assertFalse(redis.hasKey(userKey(id)).block(TIMEOUT));
        assertEquals(Long.valueOf(0), Flux.fromIterable(tokens).flatMap(t -> redis.hasKey(tokenKey(t)), 16)
            .filter(Boolean::booleanValue).count().block(timeout));
    }

    @Test
    public void signingInDuringBulkLogoutDoesNotLoseNewOrReissuedSessions() {
        RedisUserTokenManager writer = manager(redis);
        String old = token("old");
        String resigned = token("resigned");
        String fresh = token("new");
        for (String t : List.of(old, resigned)) writer.signIn(t, "test", id, 60_000).block(TIMEOUT);
        AtomicBoolean replaced = new AtomicBoolean();
        ReactiveSetOperations<Object, Object> sets = redis.opsForSet();
        ReactiveSetOperations<Object, Object> intercepted = proxy(ReactiveSetOperations.class, (method, args) -> {
            Object result = invoke(sets, method, args);
            if ("remove".equals(method.getName()) && Arrays.asList((Object[]) args[1]).contains(resigned)
                && replaced.compareAndSet(false, true)) {
                return writer.signIn(resigned, "test", id, 60_000)
                    .then(writer.signIn(fresh, "test", id, 60_000)).then((Mono<?>) result);
            }
            return result;
        });
        manager(withSets(intercepted)).signOutByUserId(id).block(TIMEOUT);
        assertTrue(replaced.get());
        assertFalse(redis.hasKey(tokenKey(old)).block(TIMEOUT));
        assertEquals(java.util.Set.of(resigned, fresh),
            writer.getByUserId(id).map(UserToken::getToken).collect(java.util.stream.Collectors.toSet()).block(TIMEOUT));
    }

    @Test
    public void reissuedTokenWithIdenticalTimestampSurvivesStaleStateChangeAndLogout() {
        RedisUserTokenManager writer = manager(redis);
        String token = token("same-ms");
        for (boolean logout : List.of(false, true)) {
            UserToken original = writer.signIn(token, "test", id, 60_000).block(TIMEOUT);
            AtomicBoolean replaced = new AtomicBoolean();
            ReactiveRedisOperations<Object, Object> delayed = proxy(ReactiveRedisOperations.class, (method, args) -> {
                Object result = invoke(redis, method, args);
                if ("execute".equals(method.getName()) && args.length == 5 && replaced.compareAndSet(false, true)) {
                    return writer.signIn(token, "test", id, 60_000)
                        .then(redis.opsForHash().put(tokenKey(token), "signInTime", original.getSignInTime()))
                        .thenMany((Flux<?>) result);
                }
                return result;
            });
            RedisUserTokenManager stale = manager(delayed);
            (logout ? stale.signOutByUserId(id) : stale.changeUserState(id, TokenState.lock)).block(TIMEOUT);
            assertTrue(replaced.get());
            long newerRequest = original.getLastRequestTime() + 1234;
            redis.opsForHash().put(tokenKey(token), "lastRequestTime", newerRequest).block(TIMEOUT);
            writer.touchToken(original).block(TIMEOUT);
            assertEquals(newerRequest, redis.opsForHash().get(tokenKey(token), "lastRequestTime").block(TIMEOUT));
            assertEquals(TokenState.normal, writer.getByUserId(id).single().block(TIMEOUT).getState());
        }
    }

    @Test
    public void handlesOldHashesAndOnlyOfflinesMatchingTokenTypes() {
        RedisUserTokenManager manager = manager(redis);
        String old = token("old");
        String other = token("other");
        manager.signIn(old, "web", id, 60_000).block(TIMEOUT);
        redis.opsForHash().remove(tokenKey(old), "sessionRevision").block(TIMEOUT);
        manager.signIn(other, "app", id, 60_000).block(TIMEOUT);
        manager.setAllopatricLoginMode(org.hswebframework.web.authorization.token.AllopatricLoginMode.offlineOther);
        manager.signIn(token("new"), "web", id, 60_000).block(TIMEOUT);
        var sessions = manager.getByUserId(id).collectMap(UserToken::getToken, UserToken::getState).block(TIMEOUT);
        assertEquals(TokenState.offline, sessions.get(old));
        assertEquals(TokenState.normal, sessions.get(other));
        assertEquals(TokenState.normal, sessions.get(token("new")));
        manager.signOutByUserId(id).block(TIMEOUT);
        assertFalse(redis.hasKey(userKey(id)).block(TIMEOUT));
    }

    @Test
    public void copiesUseTheSerializedSourceSlotAndSeparateNamespace() {
        for (var context : List.of(redis.getSerializationContext(), RedisSerializationContext.java())) {
            RedisUserTokenIndex index = new RedisUserTokenIndex(new ReactiveRedisTemplate<>(factory, context));
            for (String key : List.of(userKey(id), userKey("{tenant}:中文"), userKey("x{}y"))) {
                String copy = index.snapshotKey(key);
                assertFalse(copy.contains("user-token-user:"));
                assertTrue(org.springframework.data.redis.connection.ClusterSlotHashUtil.isSameSlotForAllKeys(
                    context.getKeySerializationPair().write(key), context.getKeySerializationPair().write(copy)));
            }
        }
    }

    private RedisUserTokenManager manager(ReactiveRedisOperations<Object, Object> operations) {
        RedisUserTokenManager manager = new RedisUserTokenManager(operations);
        managers.add(manager);
        return manager;
    }

    private ReactiveRedisOperations<Object, Object> withSets(ReactiveSetOperations<Object, Object> sets) {
        return proxy(ReactiveRedisOperations.class, (method, args) ->
            "opsForSet".equals(method.getName()) ? sets : invoke(redis, method, args));
    }

    private String token(String suffix) { return id + "-" + suffix; }
    private static String tokenKey(String token) { return "user-token:" + token; }
    private static String userKey(String user) { return "user-token-user:" + user; }

    @SuppressWarnings("unchecked")
    private static <T> T proxy(Class<?> type, Invocation invocation) {
        return (T) Proxy.newProxyInstance(type.getClassLoader(), new Class<?>[]{type},
                                         (proxy, method, args) -> invocation.call(method, args));
    }

    private static Object invoke(Object target, Method method, Object[] args) throws Throwable {
        try {
            return method.invoke(target, args);
        } catch (InvocationTargetException error) {
            throw error.getCause();
        }
    }

    private interface Invocation { Object call(Method method, Object[] args) throws Throwable; }
}
