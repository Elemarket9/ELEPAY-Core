package com.elepay;

import static org.assertj.core.api.Assertions.assertThat;

import com.elepay.common.VerificationDelivery;
import com.elepay.identity.SoftwareAuthenticator;
import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.web.client.RestClient;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

/**
 * Optional security keys for ops_admin / finance_ops, end to end over HTTP: registration, the key step at
 * sign-in, recovery codes, key removal and the ops-admin reset. Uses a software FIDO2 authenticator.
 */
class SecurityKeyLoginIT extends PostgresTestBase {
    private static final String ORIGIN = "http://localhost:5173";
    private static final String PASSWORD = "StrongPass123!";

    @LocalServerPort int port;
    @Autowired VerificationDelivery verificationDelivery;
    @Autowired JdbcClient db;

    private RestClient http() {
        return RestClient.create("http://127.0.0.1:" + port);
    }

    record Account(UUID id, String email, String phone) {}

    @Test
    void keyIsOptionalThenRequiredOnceRegisteredWithRecoveryAndAdminReset() {
        Account admin = createAccount("ops_admin");
        Account otherAdmin = createAccount("ops_admin");
        Account merchant = createAccount("user");

        // Without a key: password + email + SMS still signs in as before.
        String token = signInWithCodes(admin).get("accessToken").asString();
        assertThat(roles(token)).contains("ops_admin");
        assertThat(amr(token)).containsExactly("pwd", "email_otp", "sms_otp");

        JsonNode status = get("/v1/auth/security-keys", token);
        assertThat(status.get("enabled").asBoolean()).isTrue();
        assertThat(status.get("eligible").asBoolean()).isTrue();
        assertThat(status.get("keyRequiredAtSignIn").asBoolean()).isFalse();

        // Non-privileged accounts cannot register keys.
        String merchantToken = signInWithCodes(merchant).get("accessToken").asString();
        assertThat(post("/v1/auth/security-keys/registration/options", merchantToken, Map.of()).status).isEqualTo(403);

        // Register a key: the first key returns ten one-time recovery codes.
        var key = new SoftwareAuthenticator(ORIGIN);
        JsonNode options = post("/v1/auth/security-keys/registration/options", token, Map.of()).json;
        JsonNode registered = post("/v1/auth/security-keys/registration", token, Map.of(
                "ceremonyId", options.get("ceremonyId").asString(),
                "credential", key.register(options.get("publicKeyOptionsJson").asString()),
                "nickname", "YubiKey 5C")).json;
        assertThat(registered.get("key").get("nickname").asString()).isEqualTo("YubiKey 5C");
        assertThat(registered.get("recoveryCodes")).hasSize(10);
        String recoveryCode = registered.get("recoveryCodes").get(0).asString();

        // Now the codes alone no longer produce a token: the key step is required.
        JsonNode step = signInWithCodes(admin);
        assertThat(step.get("verified").asBoolean()).isFalse();
        assertThat(step.get("securityKeyRequired").asBoolean()).isTrue();
        assertThat(step.get("accessToken").isNull()).isTrue();
        String challengeId = step.get("challengeId").asString();
        String getOptions = step.get("securityKeyOptions").asString();
        assertThat(getOptions).contains("\"rpId\":\"localhost\"");

        // A forged signature or a look-alike (phishing) origin is refused.
        assertThat(verifyKey(challengeId, key.assertion(getOptions, ORIGIN, true), null).status).isEqualTo(403);
        JsonNode retry = signInWithCodes(admin);
        assertThat(verifyKey(retry.get("challengeId").asString(),
                key.assertion(retry.get("securityKeyOptions").asString(), "https://elepay-login.example", false),
                null).status).isEqualTo(403);

        // The real key completes sign-in, with amr = hwk and the privileged role.
        JsonNode good = signInWithCodes(admin);
        Response done = verifyKey(good.get("challengeId").asString(),
                key.assertion(good.get("securityKeyOptions").asString()), null);
        assertThat(done.status).isEqualTo(200);
        String keyToken = done.json.get("accessToken").asString();
        assertThat(roles(keyToken)).contains("ops_admin");
        assertThat(amr(keyToken)).contains("hwk");

        // Adding a backup key excludes the one already registered (the browser refuses to register it twice).
        JsonNode backupOptions = post("/v1/auth/security-keys/registration/options", keyToken, Map.of()).json;
        assertThat(backupOptions.get("publicKeyOptionsJson").asString()).contains("excludeCredentials");

        // A recovery code works once, instead of the key.
        JsonNode viaRecovery = signInWithCodes(admin);
        Response recovered = verifyKey(viaRecovery.get("challengeId").asString(), null, recoveryCode.toUpperCase());
        assertThat(recovered.status).isEqualTo(200);
        assertThat(amr(recovered.json.get("accessToken").asString())).contains("recovery_code");
        JsonNode reuse = signInWithCodes(admin);
        assertThat(verifyKey(reuse.get("challengeId").asString(), null, recoveryCode).status).isEqualTo(403);

        // Five failed key attempts lock that sign-in challenge.
        JsonNode locked = signInWithCodes(admin);
        String lockedId = locked.get("challengeId").asString();
        for (int i = 0; i < 5; i++) {
            assertThat(verifyKey(lockedId, null, "wrong-code-" + i + "xxxxxx").status).isEqualTo(403);
        }
        assertThat(verifyKey(lockedId, null, registered.get("recoveryCodes").get(1).asString()).status).isEqualTo(403);

        // Managing keys needs a key-verified session; an ops admin cannot reset their own keys.
        assertThat(get("/v1/auth/security-keys", keyToken).get("keys")).hasSize(1);
        assertThat(post("/v1/auth/admin/accounts/" + admin.id() + "/security-keys/reset", keyToken, Map.of()).status)
                .isEqualTo(403);

        // Resetting someone's keys needs a fresh security-key sign-in: codes alone are refused.
        String otherToken = signInWithCodes(otherAdmin).get("accessToken").asString();
        Response codesOnly = post("/v1/auth/admin/accounts/" + admin.id() + "/security-keys/reset", otherToken,
                Map.of("reason", "lost key, ticket #42"));
        assertThat(codesOnly.status).isEqualTo(403);
        assertThat(codesOnly.json.get("code").asString()).isEqualTo("fresh_security_key_required");
        assertThat(codesOnly.json.get("reason").asString()).isEqualTo("security_key_not_used");

        // Another ops admin, signed in with their own key, resets the lost key: back to password + codes.
        var otherKey = new SoftwareAuthenticator(ORIGIN);
        JsonNode otherOptions = post("/v1/auth/security-keys/registration/options", otherToken, Map.of()).json;
        post("/v1/auth/security-keys/registration", otherToken, Map.of(
                "ceremonyId", otherOptions.get("ceremonyId").asString(),
                "credential", otherKey.register(otherOptions.get("publicKeyOptionsJson").asString()),
                "nickname", "Other key"));
        JsonNode otherStep = signInWithCodes(otherAdmin);
        String otherKeyToken = verifyKey(otherStep.get("challengeId").asString(),
                otherKey.assertion(otherStep.get("securityKeyOptions").asString()), null).json.get("accessToken").asString();
        Response reset = post("/v1/auth/admin/accounts/" + admin.id() + "/security-keys/reset", otherKeyToken,
                Map.of("reason", "lost key, ticket #42"));
        assertThat(reset.status).isEqualTo(200);
        assertThat(reset.json.get("revokedKeys").asInt()).isEqualTo(1);
        JsonNode afterReset = signInWithCodes(admin);
        assertThat(afterReset.get("verified").asBoolean()).isTrue();
        assertThat(afterReset.get("securityKeyRequired").asBoolean()).isFalse();
        // A non-admin cannot reset anyone.
        assertThat(post("/v1/auth/admin/accounts/" + otherAdmin.id() + "/security-keys/reset", merchantToken,
                Map.of()).status).isEqualTo(403);
    }

    @Test
    void ownerCanRemoveTheirLastKeyFromAKeyVerifiedSession() {
        Account finance = createAccount("finance_ops");
        String token = signInWithCodes(finance).get("accessToken").asString();
        var key = new SoftwareAuthenticator(ORIGIN);
        JsonNode options = post("/v1/auth/security-keys/registration/options", token, Map.of()).json;
        JsonNode registered = post("/v1/auth/security-keys/registration", token, Map.of(
                "ceremonyId", options.get("ceremonyId").asString(),
                "credential", key.register(options.get("publicKeyOptionsJson").asString()),
                "nickname", "Backup")).json;
        String keyId = registered.get("key").get("id").asString();

        JsonNode step = signInWithCodes(finance);
        String keyToken = verifyKey(step.get("challengeId").asString(),
                key.assertion(step.get("securityKeyOptions").asString()), null).json.get("accessToken").asString();

        assertThat(delete("/v1/auth/security-keys/" + keyId, keyToken)).isEqualTo(200);
        assertThat(get("/v1/auth/security-keys", keyToken).get("recoveryCodesRemaining").asInt()).isZero();
        assertThat(signInWithCodes(finance).get("verified").asBoolean()).isTrue();
    }

    // ---- helpers ---------------------------------------------------------------------------------------------

    private Account createAccount(String role) {
        String unique = UUID.randomUUID().toString().substring(0, 8);
        String email = "staff-" + unique + "@elepay.gh";
        String phone = "+23324" + String.format("%07d", Math.abs(unique.hashCode()) % 10_000_000);
        JsonNode reg = http().post().uri("/v1/auth/register")
                .body(Map.of("fullName", "Kofi Boateng", "email", email, "phone", phone, "password", PASSWORD))
                .retrieve().body(JsonNode.class);
        http().post().uri("/v1/auth/verify")
                .body(Map.of("challengeId", reg.get("challengeId").asString(),
                        "emailCode", verificationDelivery.lastDispatchedForTest("email", email).code(),
                        "smsCode", verificationDelivery.lastDispatchedForTest("sms", phone).code()))
                .retrieve().body(JsonNode.class);
        UUID id = db.sql("UPDATE auth_account SET roles = :r WHERE email = :e RETURNING id")
                .param("r", role).param("e", email).query(UUID.class).single();
        return new Account(id, email, phone);
    }

    /** Password + email code + SMS code; returns the /verify response with challengeId added. */
    private JsonNode signInWithCodes(Account a) {
        JsonNode login = http().post().uri("/v1/auth/login")
                .body(Map.of("identifier", a.email(), "password", PASSWORD)).retrieve().body(JsonNode.class);
        String challengeId = login.get("challengeId").asString();
        JsonNode verified = http().post().uri("/v1/auth/verify")
                .body(Map.of("challengeId", challengeId,
                        "emailCode", verificationDelivery.lastDispatchedForTest("email", a.email()).code(),
                        "smsCode", verificationDelivery.lastDispatchedForTest("sms", a.phone()).code()))
                .retrieve().body(JsonNode.class);
        var copy = (tools.jackson.databind.node.ObjectNode) verified.deepCopy();
        copy.put("challengeId", challengeId);
        return copy;
    }

    private Response verifyKey(String challengeId, String credential, String recoveryCode) {
        var body = new java.util.HashMap<String, Object>();
        body.put("challengeId", challengeId);
        if (credential != null) body.put("credential", credential);
        if (recoveryCode != null) body.put("recoveryCode", recoveryCode);
        return post("/v1/auth/verify-security-key", null, body);
    }

    record Response(int status, JsonNode json) {}

    private Response post(String path, String token, Map<String, ?> body) {
        return http().post().uri(path)
                .headers(h -> { if (token != null) h.setBearerAuth(token); })
                .body(body)
                .exchange((req, res) -> {
                    byte[] bytes = res.getBody().readAllBytes();
                    JsonNode json = bytes.length == 0 ? null : new ObjectMapper().readTree(bytes);
                    return new Response(res.getStatusCode().value(), json);
                });
    }

    private JsonNode get(String path, String token) {
        return http().get().uri(path).headers(h -> h.setBearerAuth(token)).retrieve().body(JsonNode.class);
    }

    private int delete(String path, String token) {
        return http().delete().uri(path).headers(h -> h.setBearerAuth(token))
                .exchange((req, res) -> res.getStatusCode().value());
    }

    private static JsonNode claims(String jwt) {
        String payload = jwt.split("\\.")[1];
        return new ObjectMapper().readTree(new String(Base64.getUrlDecoder().decode(payload), StandardCharsets.UTF_8));
    }

    private static java.util.List<String> roles(String jwt) {
        return claims(jwt).get("roles").valueStream().map(JsonNode::asString).toList();
    }

    private static java.util.List<String> amr(String jwt) {
        return claims(jwt).get("amr").valueStream().map(JsonNode::asString).toList();
    }
}
