package com.elepay.risk;

import com.elepay.common.ApiException;
import java.util.Map;
import org.springframework.http.HttpStatus;

/** A payment that did not start: refused, or waiting for the payer to enter a code. */
final class PaymentStopped extends ApiException {
    private final Map<String, Object> details;

    PaymentStopped(HttpStatus status, String code, String message, Map<String, Object> details) {
        super(status, code, message);
        this.details = details;
    }

    @Override
    public Map<String, Object> details() { return details; }
}
