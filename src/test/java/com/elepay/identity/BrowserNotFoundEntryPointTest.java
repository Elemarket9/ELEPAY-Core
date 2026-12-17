package com.elepay.identity;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.security.authentication.InsufficientAuthenticationException;
import org.springframework.web.servlet.HandlerExecutionChain;
import org.springframework.web.servlet.mvc.method.annotation.RequestMappingHandlerMapping;

class BrowserNotFoundEntryPointTest {
    private final RequestMappingHandlerMapping mappings = mock(RequestMappingHandlerMapping.class);
    private final BrowserNotFoundEntryPoint entryPoint = new BrowserNotFoundEntryPoint(() -> mappings);

    @Test
    void missingDocumentGetsAnHtml404WithAHomeLink() throws Exception {
        var response = handle(request("GET", "/missing/page", "text/html,application/xhtml+xml"));

        assertThat(response.getStatus()).isEqualTo(404);
        assertThat(response.getContentType()).startsWith("text/html");
        assertThat(response.getContentAsString()).contains("Page not found", "href=\"/\"");
    }

    @Test
    void criticalRequestsKeepTheirBearerChallenge() throws Exception {
        var known = request("GET", "/known-page", "text/html");
        when(mappings.getHandler(known)).thenReturn(new HandlerExecutionChain(new Object()));
        var bearer = request("GET", "/missing", "text/html");
        bearer.addHeader("Authorization", "Bearer opaque");

        for (var request : new MockHttpServletRequest[] { known, bearer,
                request("GET", "/v1/wallet", "text/html"),
                request("GET", "/api/v1/risk", "text/html"),
                request("GET", "/actuator/prometheus", "text/html"),
                request("POST", "/missing", "text/html"),
                request("GET", "/missing", "application/json,*/*"),
                request("GET", "/missing", "text/html;q=0") }) {
            var response = handle(request);
            assertThat(response.getStatus()).isEqualTo(401);
            assertThat(response.getHeader("WWW-Authenticate")).startsWith("Bearer");
        }
    }

    private static MockHttpServletRequest request(String method, String uri, String accept) {
        var request = new MockHttpServletRequest(method, uri);
        request.addHeader("Accept", accept);
        return request;
    }

    private MockHttpServletResponse handle(MockHttpServletRequest request) throws Exception {
        var response = new MockHttpServletResponse();
        entryPoint.commence(request, response, new InsufficientAuthenticationException("Authentication required"));
        return response;
    }
}
