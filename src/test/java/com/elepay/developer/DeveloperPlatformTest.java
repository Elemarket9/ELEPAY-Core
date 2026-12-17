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

        String apiKey = "ek_live_abcdef1234567890abcdef12";
        String baseUrl = "https://api.elepay.com";

        // 1. Node.js
        var nodeSnippet = service.generateSnippet("create_checkout", "nodejs", apiKey, baseUrl);
        assertEquals("nodejs", nodeSnippet.language());
        assertTrue(nodeSnippet.code().contains("ElepayClient"));
        assertTrue(nodeSnippet.code().contains(apiKey));
        assertTrue(nodeSnippet.code().contains(baseUrl));

        // 2. Python
        var pySnippet = service.generateSnippet("verify_payment", "python", apiKey, baseUrl);
        assertEquals("python", pySnippet.language());
        assertTrue(pySnippet.code().contains("verify_payment"));
        assertTrue(pySnippet.code().contains("requests.get"));
        assertTrue(pySnippet.code().contains(apiKey));

        // 3. PHP
        var phpSnippet = service.generateSnippet("create_checkout", "php", apiKey, baseUrl);
        assertEquals("php", phpSnippet.language());
        assertTrue(phpSnippet.code().contains("curl_init"));
        assertTrue(phpSnippet.code().contains("X-Elepay-Api-Key"));

        // 4. Java
        var javaSnippet = service.generateSnippet("create_checkout", "java", apiKey, baseUrl);
        assertEquals("java", javaSnippet.language());
        assertTrue(javaSnippet.code().contains("HttpClient"));
        assertTrue(javaSnippet.code().contains("HttpRequest"));

        // 5. cURL
        var curlSnippet = service.generateSnippet("create_refund", "curl", apiKey, baseUrl);
        assertEquals("curl", curlSnippet.language());
        assertTrue(curlSnippet.code().contains("curl -X POST"));
        assertTrue(curlSnippet.code().contains("X-Elepay-Api-Key"));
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
