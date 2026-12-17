package com.elepay.common;

import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.util.Map;
import org.junit.jupiter.api.Test;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.mock.env.MockEnvironment;
import org.springframework.web.client.RestClient;

class VerificationDeliveryReceiptSmsTest {
    @Test
    void sendsConfiguredAuthenticatedWebhookAndStableReceiptKeyWithoutFollowingRedirect() {
        RestClient.Builder builder = mock(RestClient.Builder.class);
        RestClient client = mock(RestClient.class);
        RestClient.RequestBodyUriSpec post = mock(RestClient.RequestBodyUriSpec.class);
        RestClient.ResponseSpec response = mock(RestClient.ResponseSpec.class);
        String url = "https://sms.example.test/relay";
        var message = Map.of("channel", "sms", "from", "TEST", "to", "233245550005", "message", "Paid");
        when(builder.requestFactory(any())).thenReturn(builder);
        when(builder.build()).thenReturn(client);
        when(client.post()).thenReturn(post);
        when(post.uri(url)).thenReturn(post);
        when(post.contentType(MediaType.APPLICATION_JSON)).thenReturn(post);
        when(post.header("Authorization", "Bearer fixture-relay-key")).thenReturn(post);
        when(post.header("Idempotency-Key", "fixture-event-1")).thenReturn(post);
        when(post.body(message)).thenReturn(post);
        when(post.retrieve()).thenReturn(response);
        when(response.toBodilessEntity())
                .thenReturn(ResponseEntity.accepted().build(), ResponseEntity.status(302).build());

        var delivery = new VerificationDelivery(builder, new MockEnvironment()
                .withProperty("elepay.environment", "production"), "webhook", url,
                "fixture-relay-key", "", "TEST", "", "", "", "");
        delivery.sendPaymentReceiptSms("233245550005", "Paid", "fixture-event-1");
        verify(post).header("Authorization", "Bearer fixture-relay-key");
        verify(post).header("Idempotency-Key", "fixture-event-1");
        verify(post).body(message);
        assertThatThrownBy(() -> delivery.sendPaymentReceiptSms("233245550005", "Paid", "fixture-event-1"))
                .isInstanceOf(IllegalStateException.class).hasMessageContaining("did not accept");
    }

    @Test
    void missingAuthenticationOrHttpsFailsClosed() {
        var env = new MockEnvironment().withProperty("elepay.environment", "production");
        for (var settings : java.util.List.of(
                new String[]{"log", "https://sms.example.test/relay", "fixture"},
                new String[]{"webhook", "http://sms.example.test/relay", "fixture"},
                new String[]{"webhook", "https://sms.example.test/relay", ""})) {
            var delivery = new VerificationDelivery(RestClient.builder(), env, settings[0], settings[1],
                    settings[2], "", "TEST", "", "", "", "");
            assertThatThrownBy(delivery::requireReceiptSmsGateway).isInstanceOf(IllegalStateException.class);
        }
    }
}
