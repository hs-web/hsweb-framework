package org.hswebframework.web.oauth2.server.impl;

import org.hswebframework.web.authorization.token.UserTokenManager;
import org.junit.Test;

import java.lang.reflect.Proxy;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.junit.Assert.assertFalse;

public class RedisAccessTokenManagerLifecycleTest {

    @Test
    public void doesNotCloseInjectedSharedUserTokenManager() {
        AtomicBoolean closed = new AtomicBoolean();
        UserTokenManager shared = (UserTokenManager) Proxy.newProxyInstance(UserTokenManager.class.getClassLoader(),
            new Class<?>[]{UserTokenManager.class, AutoCloseable.class}, (proxy, method, arguments) -> {
                if ("close".equals(method.getName())) closed.set(true);
                return null;
            });
        RedisAccessTokenManager manager = new RedisAccessTokenManager(null, shared);
        manager.close();
        manager.close();
        assertFalse(closed.get());
    }
}
