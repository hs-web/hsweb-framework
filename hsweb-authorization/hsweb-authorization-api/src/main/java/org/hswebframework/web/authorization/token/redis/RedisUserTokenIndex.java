package org.hswebframework.web.authorization.token.redis;

import org.springframework.data.redis.connection.ClusterSlotHashUtil;
import org.springframework.data.redis.core.ReactiveRedisOperations;
import org.springframework.data.redis.core.script.RedisScript;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

import java.nio.ByteBuffer;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.UUID;

/** Bounded per-user membership reads. Only the disposable copy is ever popped. */
final class RedisUserTokenIndex {
    static final int BATCH = 128;
    static final String SNAPSHOT_PREFIX = "session-index-copy:";
    private static final RedisScript<List> SMALL = RedisScript.of("""
        local n = redis.call('SCARD', KEYS[1])
        if n == 0 or n > %d then return {n} end
        local members = redis.call('SRANDMEMBER', KEYS[1], n)
        table.insert(members, 1, n)
        return members
        """.formatted(BATCH), List.class);
    private static final RedisScript<Long> COPY = RedisScript.of("""
        local n = redis.call('SCARD', KEYS[1])
        if n == 0 then return 0 end
        local copied = redis.call('SUNIONSTORE', KEYS[2], KEYS[1])
        redis.call('PEXPIRE', KEYS[2], 300000)
        if copied ~= n then error('Incomplete user index copy') end
        return n
        """, Long.class);

    private final ReactiveRedisOperations<Object, Object> redis;

    RedisUserTokenIndex(ReactiveRedisOperations<Object, Object> redis) {
        this.redis = redis;
    }

    Flux<String> members(String key) {
        return redis.execute(SMALL, Collections.singletonList(key), Collections.emptyList())
            .single()
            .flatMapMany(reply -> {
                if (reply.isEmpty() || !(reply.get(0) instanceof Number size)) {
                    return Flux.error(new IllegalStateException("Missing user index count"));
                }
                if (size.longValue() > BATCH) return snapshot(key);
                return checkedMembers(reply.subList(1, reply.size()), size.longValue());
            });
    }

    private Flux<String> snapshot(String key) {
        return Flux.usingWhen(
            Mono.fromSupplier(() -> snapshotKey(key)),
            copy -> redis.execute(COPY, List.of(key, copy), Collections.emptyList())
                .single()
                .flatMapMany(size -> Flux.range(0, Math.toIntExact((size + BATCH - 1) / BATCH))
                    .concatMap(page -> redis.opsForSet().pop(copy, BATCH)
                        .collectList()
                        .flatMapMany(batch -> checkedMembers(batch, Math.min(BATCH, size - (long) page * BATCH))), 1)),
            copy -> redis.delete(copy).then());
    }

    private static Flux<String> checkedMembers(List<?> batch, long expected) {
        if (batch.size() != expected || new HashSet<>(batch).size() != expected) {
            return Flux.error(new IllegalStateException("Incomplete user index snapshot"));
        }
        return Flux.fromIterable(batch).map(String::valueOf);
    }

    // Existing user keys may have no hash tag, or a custom key codec. Match their actual
    // serialized slot without embedding the user key in the host's SCAN MATCH namespace.
    String snapshotKey(String key) {
        int slot = slot(key);
        String copy = SNAPSHOT_PREFIX + "{" + SlotTags.TAGS[slot] + "}:" + UUID.randomUUID();
        if (slot(copy) != slot) throw new IllegalStateException("Cannot colocate user index copy");
        return copy;
    }

    private int slot(String key) {
        ByteBuffer encoded = redis.getSerializationContext().getKeySerializationPair().write(key).duplicate();
        byte[] bytes = new byte[encoded.remaining()];
        encoded.get(bytes);
        return ClusterSlotHashUtil.calculateSlot(bytes);
    }

    private static final class SlotTags {
        private static final String[] TAGS = new String[ClusterSlotHashUtil.SLOT_COUNT];
        static {
            int missing = TAGS.length;
            for (int i = 0; missing > 0; i++) {
                String tag = Integer.toString(i);
                int slot = ClusterSlotHashUtil.calculateSlot(tag);
                if (TAGS[slot] == null) {
                    TAGS[slot] = tag;
                    missing--;
                }
            }
        }
    }
}
