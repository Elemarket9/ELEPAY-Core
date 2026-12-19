package com.elepay.common;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.support.StaticListableBeanFactory;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.web.context.request.RequestContextHolder;
import org.springframework.web.context.request.ServletRequestAttributes;

class IdempotencyKeyPolicyTest {
    private final SimpleMeterRegistry registry = new SimpleMeterRegistry();
    private final MockHttpServletResponse response = new MockHttpServletResponse();

    private ObjectProvider<MeterRegistry> meters() {
        var factory = new StaticListableBeanFactory();
        factory.addBean("meters", registry);
        return factory.getBeanProvider(MeterRegistry.class);
    }

    private void inRequest() {
        RequestContextHolder.setRequestAttributes(new ServletRequestAttributes(new MockHttpServletRequest(), response));
    }

    @AfterEach
    void clear() {
        RequestContextHolder.resetRequestAttributes();
    }

    @Test
    void keylessRequestStillRunsButIsMarkedAndCounted() {
        inRequest();
        var policy = new IdempotencyKeyPolicy(false, meters());
        assertThat(policy.check(null, "invoice-create", "merchant")).isNull();
        assertThat(response.getHeader("Warning")).isEqualTo(IdempotencyKeyPolicy.WARNING);
        assertThat(registry.counter("elepay.idempotency.keyless", "operation", "invoice-create").count()).isEqualTo(1.0);
    }

    @Test
    void keyedRequestIsLeftAlone() {
        inRequest();
        var policy = new IdempotencyKeyPolicy(true, meters());
        assertThat(policy.check("key-1", "quote-create", "merchant")).isEqualTo("key-1");
        assertThat(response.getHeader("Warning")).isNull();
        assertThat(registry.find("elepay.idempotency.keyless").counter()).isNull();
    }

    @Test
    void keylessRequestIsRefusedOnceTheKeyIsRequired() {
        var policy = new IdempotencyKeyPolicy(true, meters());
        assertThatThrownBy(() -> policy.check(null, "stock-adjustment", "merchant"))
                .isInstanceOf(ApiException.class)
                .hasMessageContaining("Idempotency-Key");
    }

    @Test
    void worksOutsideAWebRequestAndWithoutMetrics() {
        var policy = new IdempotencyKeyPolicy(false, new StaticListableBeanFactory().getBeanProvider(MeterRegistry.class));
        assertThat(policy.check(null, "stock-adjustment", "merchant")).isNull();
    }
}
