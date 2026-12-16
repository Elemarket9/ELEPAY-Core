package com.elepay.common;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;

import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.mock.env.MockEnvironment;

class PushServiceTest {
    @Test
    void noTransportCannotReportSuccessOrCaptureProductionMessages() {
        var env = new MockEnvironment();
        env.setActiveProfiles("prod");
        var service = new PushService(mock(JdbcClient.class), env, Optional.empty());
        assertThat(service.isEnabled()).isFalse();
        var result = service.sendToToken("abcdef12345678901234", "Test", "body", Map.of());
        assertThat(result.failed()).isOne();
        assertThat(result.delivered()).isZero();
        assertThat(service.recentDispatches()).isEmpty();
    }

    @Test
    void capturesMaskedDeviceInDevelopment() {
        var env = new MockEnvironment();
        env.setActiveProfiles("dev");
        var service = new PushService(mock(JdbcClient.class), env, Optional.empty());
        service.sendToToken("abcdef12345678901234", "Test", "body", Map.of());
        assertThat(service.recentDispatches().getFirst().maskedToken()).isEqualTo("abcdef...1234");
    }

    @Test
    void usesInjectedTransport() {
        PushService.Transport transport = (token, title, body, data) -> PushService.Outcome.DELIVERED;
        var service = new PushService(mock(JdbcClient.class), new MockEnvironment(), Optional.of(transport));
        assertThat(service.sendToToken("test-token", "Test", "body", Map.of()).delivered()).isOne();
    }
}
