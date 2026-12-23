package org.hswebframework.web.authorization.token.redis;

import lombok.AccessLevel;
import lombok.EqualsAndHashCode;
import lombok.Getter;
import lombok.Setter;
import lombok.ToString;
import org.hswebframework.web.authorization.Authentication;
import org.hswebframework.web.authorization.token.TokenState;
import org.hswebframework.web.authorization.token.UserToken;
import org.hswebframework.web.bean.FastBeanCopier;

import java.util.Map;

@Getter
@Setter
@ToString(exclude = {"token", "sessionRevision"})
@EqualsAndHashCode(of = "token")
public class SimpleUserToken implements UserToken {

    private static final long serialVersionUID = 8512188800970804082L;

    // Redis-only identity of this issuance. Keep the public token and its wire format unchanged.
    @Getter(AccessLevel.NONE)
    @Setter(AccessLevel.NONE)
    transient String sessionRevision;

    private String userId;

    private String token;

    private long requestTimes;

    private long lastRequestTime;

    private long signInTime;

    private TokenState state;

    private String type;

    private long maxInactiveInterval;

    public static SimpleUserToken of(Map<String, Object> map) {
        Object authentication = map.get("authentication");
        SimpleUserToken token = authentication instanceof Authentication auth
            ? new SimpleAuthenticationUserToken(auth) : new SimpleUserToken();
        FastBeanCopier.copy(map, token);
        token.sessionRevision = (String) map.get("sessionRevision");
        return token;
    }

    public TokenState getState() {
        if (state == TokenState.normal) {
            checkExpired();
        }
        return state;
    }

    @Override
    public boolean checkExpired() {
        if (UserToken.super.checkExpired()) {
            setState(TokenState.expired);
            return true;
        }
        return false;
    }
}
