package org.hswebframework.web.oauth2.server;

import org.springframework.data.redis.connection.ReactiveRedisConnectionFactory;
import org.springframework.data.redis.connection.RedisStandaloneConfiguration;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import org.springframework.data.redis.core.ReactiveRedisTemplate;
import org.springframework.data.redis.serializer.RedisSerializationContext;
import org.springframework.data.redis.serializer.RedisSerializer;

@SuppressWarnings({"rawtypes", "unchecked"})
public class RedisHelper {

    public static LettuceConnectionFactory factory;
    public static ReactiveRedisTemplate<Object, Object> redis;

    static {
        factory = new LettuceConnectionFactory(new RedisStandaloneConfiguration("127.0.0.1"));
        factory.afterPropertiesSet();
        redis = new ReactiveRedisTemplate<>(factory, RedisSerializationContext.<Object, Object>newSerializationContext()
            .key((RedisSerializer) RedisSerializer.string())
            .value(RedisSerializer.java())
            .hashKey(RedisSerializer.string())
            .hashValue(RedisSerializer.java())
            .build());
    }
}
