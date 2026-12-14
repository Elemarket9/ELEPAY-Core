package com.elepay.identity;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockFilterChain;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;

/** Regression tests for AUTH-2: checkout kill-switch path matching and HTTP method awareness. */
class KillSwitchCheckoutRouteTest {

    @Test
    void checkoutKillSwitchBlocksAllCreationAndPayRoutesWhileAllowingReadLookups() throws Exception {
        KillSwitchService ks = new KillSwitchService(null, null, null, null, true, true, true, true, true, true);
        ks.setModuleEnabled(KillSwitchService.CHECKOUT, false, "incident", "ops-admin-1");
        Stage1KillSwitchFilter filter = new Stage1KillSwitchFilter(ks);

        for (String blockedPostPath : List.of(
                "/v1/merchants/11111111-1111-1111-1111-111111111111/checkouts",
                "/v1/merchants/11111111-1111-1111-1111-111111111111/checkouts/async",
                "/v1/merchants/11111111-1111-1111-1111-111111111111/checkouts/batch",
                "/v1/public/merchant-codes/844459/checkouts",
                "/v1/public/links/coffee-link/checkouts",
                "/v1/public/checkouts/EP-123/pay",
                "/v1/checkouts/EP-123/pay/wallet")) {
            MockHttpServletRequest req = new MockHttpServletRequest("POST", blockedPostPath);
            MockHttpServletResponse res = new MockHttpServletResponse();
            MockFilterChain chain = new MockFilterChain();
            filter.doFilter(req, res, chain);

            assertThat(res.getStatus())
                    .as("POST %s must be blocked with 404 when checkout is disabled", blockedPostPath)
                    .isEqualTo(404);
            assertThat(res.getContentAsString()).contains("FEATURE_NOT_ENABLED");
            assertThat(res.getContentAsString()).contains("\"module\":\"checkout\"");
            assertThat(chain.getRequest()).isNull();
        }

        for (String allowedGetPath : List.of(
                "/v1/merchants/11111111-1111-1111-1111-111111111111/checkouts",
                "/v1/merchants/11111111-1111-1111-1111-111111111111/checkouts/EP-123",
                "/v1/public/checkouts/EP-123",
                "/v1/public/checkouts/EP-123/status")) {
            MockHttpServletRequest req = new MockHttpServletRequest("GET", allowedGetPath);
            MockHttpServletResponse res = new MockHttpServletResponse();
            MockFilterChain chain = new MockFilterChain();
            filter.doFilter(req, res, chain);

            assertThat(res.getStatus())
                    .as("GET %s must remain available when checkout is disabled", allowedGetPath)
                    .isEqualTo(200);
            assertThat(chain.getRequest()).isNotNull();
        }
    }
}
