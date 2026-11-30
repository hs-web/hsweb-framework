package org.hswebframework.web.oauth2.server.impl;

import org.hswebframework.web.authorization.simple.SimpleAuthentication;
import org.hswebframework.web.authorization.token.LocalAuthenticationUserToken;
import org.hswebframework.web.authorization.token.UserTokenManager;
import org.hswebframework.web.oauth2.server.AccessTokenManager;
import org.hswebframework.web.oauth2.server.OAuth2ServerAutoConfiguration;
import org.hswebframework.web.oauth2.server.code.AuthorizationCodeGranter;
import org.junit.Test;
import org.springframework.boot.web.reactive.context.AnnotationConfigReactiveWebApplicationContext;
import org.springframework.data.redis.core.ReactiveRedisOperations;
import reactor.core.publisher.Mono;

import java.lang.reflect.Proxy;
import java.time.Duration;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertTrue;

public class RedisAccessTokenManagerInjectionTest {

    @Test
    public void autoConfigurationUsesSharedManagerAndContainerOwnsItsLifecycle() {
        SimpleAuthentication authentication = new SimpleAuthentication();
        AtomicInteger lookups = new AtomicInteger();
        AtomicInteger closes = new AtomicInteger();
        UserTokenManager shared = (UserTokenManager) Proxy.newProxyInstance(UserTokenManager.class.getClassLoader(),
            new Class<?>[]{UserTokenManager.class, AutoCloseable.class}, (proxy, method, arguments) -> {
                if ("getByToken".equals(method.getName())) {
                    assertEquals("shared-token", arguments[0]);
                    lookups.incrementAndGet();
                    return Mono.just(new LocalAuthenticationUserToken(authentication));
                }
                if ("close".equals(method.getName())) {
                    closes.incrementAndGet();
                    return null;
                }
                throw new AssertionError("Unexpected manager call: " + method);
            });

        try (AnnotationConfigReactiveWebApplicationContext context = new AnnotationConfigReactiveWebApplicationContext()) {
            context.registerBean("redis", ReactiveRedisOperations.class,
                                 () -> unsupported(ReactiveRedisOperations.class));
            context.registerBean("userTokenManager", UserTokenManager.class, () -> shared);
            context.registerBean("authorizationCodeGranter", AuthorizationCodeGranter.class,
                                 () -> unsupported(AuthorizationCodeGranter.class));
            context.register(OAuth2ServerAutoConfiguration.class);
            context.refresh();

            AccessTokenManager accessTokens = context.getBean(AccessTokenManager.class);
            assertTrue(accessTokens instanceof RedisAccessTokenManager);
            assertSame(authentication, accessTokens.getAuthenticationByToken("shared-token").block(Duration.ofSeconds(5)));
            assertEquals(1, lookups.get());
            assertEquals(0, closes.get());
        }
        assertEquals(1, closes.get());
    }

    private static <T> T unsupported(Class<T> type) {
        return type.cast(Proxy.newProxyInstance(type.getClassLoader(), new Class<?>[]{type},
            (proxy, method, arguments) -> {
                throw new AssertionError("Unexpected dependency call: " + method);
            }));
    }
}
