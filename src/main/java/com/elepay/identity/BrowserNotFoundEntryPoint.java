package com.elepay.identity;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.util.function.Supplier;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.security.core.AuthenticationException;
import org.springframework.security.oauth2.server.resource.web.BearerTokenAuthenticationEntryPoint;
import org.springframework.security.web.AuthenticationEntryPoint;
import org.springframework.web.servlet.mvc.method.annotation.RequestMappingHandlerMapping;
import org.springframework.web.util.ServletRequestPathUtils;

/** Render missing browser pages without letting unmatched requests through the security chain. */
final class BrowserNotFoundEntryPoint implements AuthenticationEntryPoint {
    private static final String NOT_FOUND = """
            <!doctype html><html lang="en"><head><meta charset="utf-8">
            <meta name="viewport" content="width=device-width, initial-scale=1">
            <title>Page not found</title></head><body><main><h1>Page not found</h1>
            <p>This page doesn’t exist or may have moved.</p><a href="/">Return home</a>
            </main></body></html>
            """;
    private final AuthenticationEntryPoint bearer = new BearerTokenAuthenticationEntryPoint();
    private final Supplier<RequestMappingHandlerMapping> mappings;

    BrowserNotFoundEntryPoint(Supplier<RequestMappingHandlerMapping> mappings) {
        this.mappings = mappings;
    }

    @Override
    public void commence(HttpServletRequest request, HttpServletResponse response,
                         AuthenticationException denied) throws IOException, jakarta.servlet.ServletException {
        if (!isMissingBrowserPage(request)) {
            bearer.commence(request, response, denied);
            return;
        }
        response.setStatus(HttpServletResponse.SC_NOT_FOUND);
        response.setContentType("text/html;charset=UTF-8");
        response.getWriter().write(NOT_FOUND);
    }

    private boolean isMissingBrowserPage(HttpServletRequest request) {
        if (!"GET".equals(request.getMethod()) || request.getHeader(HttpHeaders.AUTHORIZATION) != null) return false;
        String path = RequestPaths.normalized(request);
        if (path == null || !path.matches("/[A-Za-z0-9_-]+(?:/[A-Za-z0-9_-]+)*/?")) return false;
        // Keep API and internal infrastructure challenges unchanged, even for unregistered URLs.
        String namespace = path.split("/", 3)[1];
        if (namespace.matches("v[0-9]+|api|actuator|dev|sandbox|assets|error")) return false;
        try {
            String accept = request.getHeader(HttpHeaders.ACCEPT);
            if (accept == null || MediaType.parseMediaTypes(accept).stream()
                    .noneMatch(type -> type.getQualityValue() > 0
                            && "text".equals(type.getType()) && "html".equals(type.getSubtype()))) return false;
            var mapping = mappings.get();
            if (mapping == null) return false;
            // A known controller still gets the standard challenge; no controller is invoked here.
            var previous = ServletRequestPathUtils.hasParsedRequestPath(request)
                    ? ServletRequestPathUtils.getParsedRequestPath(request) : null;
            try {
                ServletRequestPathUtils.parseAndCache(request);
                return mapping.getHandler(request) == null;
            } finally {
                ServletRequestPathUtils.setParsedRequestPath(previous, request);
            }
        } catch (Exception ignored) {
            // In doubt, retain the normal authentication response.
            return false;
        }
    }
}
