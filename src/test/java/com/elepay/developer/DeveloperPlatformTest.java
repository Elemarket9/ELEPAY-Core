package com.elepay.developer;

import static org.junit.jupiter.api.Assertions.*;

import com.elepay.common.HmacVerification;
import com.elepay.outbox.Webhooks;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.ObjectMapper;

class DeveloperPlatformTest {

    private final ObjectMapper json = new ObjectMapper();

    @Test
    void testSnippetGenerationForMultipleLanguagesAndActions() {
        DeveloperService service = new DeveloperService(null, null, null, json, null, null);

        String sentinelKey = "credential-must-not-be-echoed";
        String sentinelHost = "https://configured.example.invalid";

        for (String language : List.of("nodejs", "python")) {
            var create = service.generateSnippet("create_checkout", language, sentinelKey, sentinelHost);
            assertEquals(language, create.language());
            assertTrue(create.code().contains("/v1/merchants/"));
            assertTrue(create.code().contains("/checkouts"));
            assertTrue(create.code().contains("orderReference"));
            assertTrue(create.code().contains("ELEPAY_IDEMPOTENCY_KEY"));
            assertTrue(create.code().contains("elepay-request:v2"));
            assertTrue(create.code().contains("X-Elepay-Signature-Version"));
            assertFalse(create.code().contains(sentinelKey) || create.code().contains(sentinelHost));
            assertFalse(create.code().contains("returnUrl") || create.code().contains("@elepay/sdk"));
            var status = service.generateSnippet("verify_payment", language, null, null);
            assertTrue(status.code().contains("/orders/"));
            assertTrue(status.code().contains("subtotal"));
            var refund = service.generateSnippet("create_refund", language, null, null);
            assertTrue(refund.code().contains("/allocations/"));
        }
        var setup = service.generateSnippet("register_webhook", "nodejs", null, null);
        assertEquals("text", setup.language());
        assertTrue(setup.code().contains("Developer → Webhooks"));
        assertTrue(setup.code().contains("Elepay-Event-Id"));
        assertEquals("nodejs", service.generateSnippet("create_checkout", "curl", null, null).language());
    }

    @Test
    void testWebhookSignatureAndVerification() {
        String secret = "whsec_0123456789abcdef0123456789abcdef";
        String payload = "{\"event\":\"checkout.paid\",\"reference\":\"chk_test123\",\"amount\":25000}";
        long timestamp = 1732250000L;

        String signature = Webhooks.sign(secret, timestamp + "." + payload);
        assertNotNull(signature);
        assertFalse(signature.isBlank());

        // Verify with HmacVerification
        boolean isValid = HmacVerification.verify(secret, timestamp + "." + payload, signature);
        assertTrue(isValid, "HMAC signature generated for webhook must match verification");

        // Verify tampering fails
        boolean tampered = HmacVerification.verify(secret, timestamp + "." + payload + "tampered", signature);
        assertFalse(tampered, "Tampered payload must fail HMAC verification");
    }

    @Test
    void testOpenApiSummary() {
        DeveloperService service = new DeveloperService(null, null, null, json, null, null);
        DeveloperController controller = new DeveloperController(service);

        Map<String, Object> summary = controller.openApiSummary();
        assertNotNull(summary);
        assertEquals("ELEPAY Developer Platform", summary.get("platform"));
        assertEquals("1.0.0", summary.get("version"));
        assertEquals("/v3/api-docs", summary.get("openApiDocsUrl"));

        @SuppressWarnings("unchecked")
        List<String> events = (List<String>) summary.get("supportedEvents");
        assertTrue(events.contains("checkout.paid"));
        assertTrue(events.contains("refund.completed"));
        assertTrue(events.contains("dispute.opened"));
    }

    @Test
    void testApiKeyValidationConstraints() {
        assertTrue(DeveloperService.ALLOWED_SCOPES.containsAll(List.of("view", "collect", "refund")));
        assertTrue(DeveloperService.ALLOWED_SCOPES.contains("withdraw"));
        assertTrue(DeveloperService.ALLOWED_SCOPES.contains("payouts"));
        assertFalse(DeveloperService.ALLOWED_SCOPES.contains("admin_superuser"));
    }

    @Test
    void rotateApiKeyRejectsDeviceKeysBeforeRevoking() {
        var access = org.mockito.Mockito.mock(com.elepay.merchant.MerchantAccess.class);
        var apiKeys = org.mockito.Mockito.mock(com.elepay.identity.ApiKeys.class);
        var audit = org.mockito.Mockito.mock(com.elepay.common.Audit.class);
        UUID merchantId = UUID.randomUUID();
        UUID keyId = UUID.randomUUID();

        org.mockito.Mockito.when(apiKeys.rotationSource(merchantId, keyId))
                .thenReturn(java.util.Optional.of(new com.elepay.identity.ApiKeys.RotationSource(
                        "live", List.of("collect", "view"), "Kitchen Screen", "kitchen", List.of())));

        DeveloperService service = new DeveloperService(null, access, audit, json, apiKeys, null);
        com.elepay.common.ApiException ex = assertThrows(com.elepay.common.ApiException.class,
                () -> service.rotateApiKey(merchantId, keyId, "New label", "owner-1"));
        assertEquals("device_key_not_rotatable", ex.code());
        org.mockito.Mockito.verify(apiKeys, org.mockito.Mockito.never()).revoke(org.mockito.ArgumentMatchers.any(), org.mockito.ArgumentMatchers.any());
        org.mockito.Mockito.verify(apiKeys, org.mockito.Mockito.never()).expireAfter(org.mockito.ArgumentMatchers.any(),
                org.mockito.ArgumentMatchers.any(), org.mockito.ArgumentMatchers.any());
    }

    @Test
    void replayDeliveryRejectsInactiveWebhookAndUsesCurrentEndpointUrl() {
        var db = org.mockito.Mockito.mock(org.springframework.jdbc.core.simple.JdbcClient.class, org.mockito.Mockito.RETURNS_DEEP_STUBS);
        var access = org.mockito.Mockito.mock(com.elepay.merchant.MerchantAccess.class);
        var audit = org.mockito.Mockito.mock(com.elepay.common.Audit.class);
        var webhooks = org.mockito.Mockito.mock(Webhooks.class);
        UUID merchantId = UUID.randomUUID();
        UUID logId = UUID.randomUUID();
        UUID endpointId = UUID.randomUUID();

        var oldLog = new DeveloperService.WebhookDeliveryLogView(
                logId, UUID.randomUUID(), endpointId, null, merchantId, "ping",
                "https://old.example.com/hook", "{}", "{\"event\":\"ping\"}",
                200, null, "ok", 10, "DELIVERED", 1, false, java.time.OffsetDateTime.now());

        DeveloperService service = new DeveloperService(db, access, audit, json, null, webhooks) {
            @Override
            public WebhookDeliveryLogView getDeliveryLog(UUID m, UUID l) {
                return oldLog;
            }
        };

        // 1. Deactivated webhook must be rejected with 409 webhook_inactive
        org.mockito.Mockito.when(webhooks.endpoint(merchantId, endpointId))
                .thenReturn(java.util.Optional.of(new Webhooks.EndpointView(
                        endpointId, "https://new.example.com/hook", "whsec_test", "live",
                        "desc", List.of("*"), false, 0, null, java.time.OffsetDateTime.now())));

        com.elepay.common.ApiException ex = assertThrows(com.elepay.common.ApiException.class,
                () -> service.replayDelivery(merchantId, logId, "owner-1"));
        assertEquals("webhook_inactive", ex.code());
        org.mockito.Mockito.verify(webhooks, org.mockito.Mockito.never())
                .sendSigned(org.mockito.ArgumentMatchers.anyString(), org.mockito.ArgumentMatchers.any(),
                        org.mockito.ArgumentMatchers.anyString(), org.mockito.ArgumentMatchers.anyString());

        // 2. Active webhook with updated URL must deliver to the current endpoint URL, not old.requestUrl()
        org.mockito.Mockito.when(webhooks.endpoint(merchantId, endpointId))
                .thenReturn(java.util.Optional.of(new Webhooks.EndpointView(
                        endpointId, "https://new.example.com/hook", "whsec_test", "live",
                        "desc", List.of("*"), true, 0, null, java.time.OffsetDateTime.now())));
        org.mockito.Mockito.when(webhooks.destinationProblem("https://new.example.com/hook")).thenReturn(null);
        org.mockito.Mockito.when(webhooks.sendSigned(
                org.mockito.ArgumentMatchers.eq("https://new.example.com/hook"),
                org.mockito.ArgumentMatchers.any(),
                org.mockito.ArgumentMatchers.anyString(),
                org.mockito.ArgumentMatchers.eq("{\"event\":\"ping\"}"))).thenReturn(200);

        var replayed = service.replayDelivery(merchantId, logId, "owner-1");
        assertTrue(replayed.success());
        assertEquals(200, replayed.statusCode());
        org.mockito.Mockito.verify(webhooks).sendSigned(
                org.mockito.ArgumentMatchers.eq("https://new.example.com/hook"),
                org.mockito.ArgumentMatchers.any(),
                org.mockito.ArgumentMatchers.anyString(),
                org.mockito.ArgumentMatchers.eq("{\"event\":\"ping\"}"));
    }
}
