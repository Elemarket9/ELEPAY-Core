package com.elepay.identity;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.RedisScript;
import org.springframework.mock.web.MockFilterChain;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;

class RateLimitFilterTest {
    int call(RateLimitFilter f, String method, String uri, String ip) throws Exception {
        var req = new MockHttpServletRequest(method, uri);
        req.setRemoteAddr(ip);
        var res = new MockHttpServletResponse();
        f.doFilter(req, res, new MockFilterChain());
        return res.getStatus();
    }

    @Test
    void cardTestingIsThrottledPerClient() throws Exception {
        var f = new RateLimitFilter(true, 1);
        for (int i = 0; i < 10; i++) assertThat(call(f, "POST", "/v1/rails/card/tokens", "41.66.1.1")).isEqualTo(200);
        assertThat(call(f, "POST", "/v1/rails/card/tokens", "41.66.1.1")).isEqualTo(429);
        // Another client is unaffected, and reading a token is not the throttled action.
        assertThat(call(f, "POST", "/v1/rails/card/tokens", "41.66.1.2")).isEqualTo(200);
        assertThat(call(f, "GET", "/v1/rails/card/tokens/tok_x", "41.66.1.1")).isEqualTo(200);
    }

    @Test
    void recipientLookupsAreThrottledAgainstEnumeration() throws Exception {
        var f = new RateLimitFilter(true, 1);
        for (int i = 0; i < 20; i++) call(f, "POST", "/v1/wallet/recipients/lookup", "41.66.2.2");
        assertThat(call(f, "POST", "/v1/wallet/recipients/lookup", "41.66.2.2")).isEqualTo(429);
    }

    @Test
    void signedRailCallbacksAreNotLimited() throws Exception {
        var f = new RateLimitFilter(true, 1);
        for (int i = 0; i < 500; i++) assertThat(call(f, "POST", "/v1/rails/mtn/callbacks", "10.0.0.1")).isEqualTo(200);
    }

    @Test
    void authAndUnauthIpBucketsUseDistinctRedisNamespaces() throws Exception {
        List<String> recordedKeys = new ArrayList<>();
        StringRedisTemplate recordingRedis = new StringRedisTemplate() {
            @Override
            @SuppressWarnings("unchecked")
            public <T> T execute(RedisScript<T> script, List<String> keys, Object... args) {
                recordedKeys.addAll(keys);
                return (T) Long.valueOf(1L);
            }
        };
        var f = new RateLimitFilter(true, 1, recordingRedis, false, "", 2097152, 300, 1200, 3000, 60000);

        // Authenticated request with plausible 3-segment JWT on non-public route uses ip:auth:<ip>
        var authReq = new MockHttpServletRequest("GET", "/v1/capabilities");
        authReq.setRemoteAddr("41.66.9.9");
        authReq.addHeader("Authorization", "Bearer eyJhbGciOiJIUzI1NiJ9.eyJzdWIiOiJ1c2VyLTEifQ.signaturevalue123456");
        f.doFilter(authReq, new MockHttpServletResponse(), new MockFilterChain());

        // Unauthenticated request on public route uses ip:unauth:<ip> (cannot clamp ip:auth:<ip>)
        var unauthReq = new MockHttpServletRequest("GET", "/v1/public/integrity/keys");
        unauthReq.setRemoteAddr("41.66.9.9");
        f.doFilter(unauthReq, new MockHttpServletResponse(), new MockFilterChain());

        // Dummy/bogus Bearer header on public route stays on ip:unauth:<ip>
        recordedKeys.clear();
        var bogusReq = new MockHttpServletRequest("GET", "/v1/public/integrity/keys");
        bogusReq.setRemoteAddr("41.66.9.9");
        bogusReq.addHeader("Authorization", "Bearer eyJhbGciOiJIUzI1NiJ9.eyJzdWIiOiJmYWtlIn0.fakesig1234567890");
        f.doFilter(bogusReq, new MockHttpServletResponse(), new MockFilterChain());
        assertThat(recordedKeys).contains("elepay:ratelimit:ip:unauth:41.66.9.9");
        assertThat(recordedKeys).doesNotContain("elepay:ratelimit:ip:auth:41.66.9.9");

        // Re-verify authentic request hits ip:auth:<ip>
        recordedKeys.clear();
        f.doFilter(authReq, new MockHttpServletResponse(), new MockFilterChain());
        assertThat(recordedKeys).contains("elepay:ratelimit:ip:auth:41.66.9.9");
        assertThat(recordedKeys).doesNotContain("elepay:ratelimit:ip:unauth:41.66.9.9");
    }
}
