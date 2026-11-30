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
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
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
        redis.expireAt(tokenKey(token), Instant.EPOCH).block(TIMEOUT);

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
    public void userQueriesUseCursorAndOnlyReturnOwnedTokens() {
        ReactiveSetOperations<Object, Object> sets = redis.opsForSet();
        ReactiveSetOperations<Object, Object> checkedSets = proxy(ReactiveSetOperations.class, (method, args) -> {
            if ("members".equals(method.getName())) {
                throw new AssertionError("SMEMBERS must not be used");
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
        AtomicInteger scans = new AtomicInteger();
        ReactiveSetOperations<Object, Object> interceptedSets = proxy(ReactiveSetOperations.class, (method, args) -> {
            if ("members".equals(method.getName())) throw new AssertionError("SMEMBERS must not be used");
            if ("scan".equals(method.getName())) scans.incrementAndGet();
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
        assertTrue(scans.get() >= 3);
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
            if ("scan".equals(method.getName()) && userKey(id).equals(args[0])) return Flux.just(resigned, valid);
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
