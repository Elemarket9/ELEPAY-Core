package com.elepay.common;

import io.micrometer.core.instrument.MeterRegistry;
import jakarta.servlet.http.HttpServletResponse;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import org.springframework.web.context.request.RequestContextHolder;
import org.springframework.web.context.request.ServletRequestAttributes;

/**
 * Rollout policy for merchant writes whose {@code Idempotency-Key} is still optional for older API clients
 * (invoice and quote creation, manual stock adjustments).
 *
 * <p>Requiring the key at once would break integrations that never sent it. Instead, a keyless call still runs,
 * but its response carries a {@code Warning} header, the call is logged and counted
 * ({@code elepay.idempotency.keyless}), so operators can see which clients still omit it. Once they all send a
 * key, set {@code elepay.idempotency.require-key-for-merchant-writes=true} and keyless calls are refused with
 * {@code 400 idempotency_key_required}.
 */
@Component
public class IdempotencyKeyPolicy {
    public static final String WARNING = "299 elepay \"Send an Idempotency-Key header so a retried request "
            + "cannot create a duplicate; keyless requests will be refused in a future release\"";

    private static final Logger log = LoggerFactory.getLogger(IdempotencyKeyPolicy.class);

    private final boolean required;
    private final ObjectProvider<MeterRegistry> meters;

    @Autowired
    public IdempotencyKeyPolicy(@Value("${elepay.idempotency.require-key-for-merchant-writes:false}") boolean required,
                                ObjectProvider<MeterRegistry> meters) {
        this.required = required;
        this.meters = meters;
    }

    public boolean required() {
        return required;
    }

    /**
     * Returns the caller's key, or {@code null} when the key may still be omitted. A blank key is returned
     * as is, so the idempotency registry rejects it as malformed.
     */
    public String check(String key, String operation, Object owner) {
        if (key != null) return key;
        if (required) {
            throw ApiException.badRequest("idempotency_key_required",
                    "An Idempotency-Key header is required so a retried request cannot create a duplicate");
        }
        if (RequestContextHolder.getRequestAttributes() instanceof ServletRequestAttributes attributes) {
            HttpServletResponse response = attributes.getResponse();
            if (response != null) response.addHeader("Warning", WARNING);
        }
        MeterRegistry registry = meters.getIfAvailable();
        if (registry != null) registry.counter("elepay.idempotency.keyless", "operation", operation).increment();
        log.warn("Keyless {} request for {}: a retry of it could create a duplicate", operation, owner);
        return null;
    }
}
