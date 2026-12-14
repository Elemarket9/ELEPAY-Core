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
import org.springframework.test.context.TestPropertySource;
import org.springframework.web.client.RestClient;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

/** ELEPAY_ADMIN_SECURITY_KEY_REQUIRED=true: privileged roles only in key-verified tokens. */
@TestPropertySource(properties = "elepay.auth.security-key.required=true")
class SecurityKeyMandatoryModeIT extends PostgresTestBase {
    @LocalServerPort int port;
    @Autowired VerificationDelivery verificationDelivery;
    @Autowired JdbcClient db;

    @Test
    void privilegedRolesNeedAKeyButTheAccountCanStillEnrolOne() {
        var http = RestClient.create("http://127.0.0.1:" + port);
        String unique = UUID.randomUUID().toString().substring(0, 8);
        String email = "mandatory-" + unique + "@elepay.gh";
        String phone = "+23320" + String.format("%07d", Math.abs(unique.hashCode()) % 10_000_000);
        JsonNode reg = http.post().uri("/v1/auth/register")
                .body(Map.of("fullName", "Efua Owusu", "email", email, "phone", phone, "password", "StrongPass123!"))
                .retrieve().body(JsonNode.class);
        http.post().uri("/v1/auth/verify").body(Map.of("challengeId", reg.get("challengeId").asString(),
                "emailCode", verificationDelivery.lastDispatchedForTest("email", email).code(),
                "smsCode", verificationDelivery.lastDispatchedForTest("sms", phone).code())).retrieve().toBodilessEntity();
        db.sql("UPDATE auth_account SET roles = 'ops_admin' WHERE email = :e").param("e", email).update();

        // No key yet: signed in, told to set one up, but ops_admin is withheld from the token.
        JsonNode first = signIn(http, email, phone);
        assertThat(first.get("verified").asBoolean()).isTrue();
        assertThat(first.get("securityKeySetupRequired").asBoolean()).isTrue();
        String limited = first.get("accessToken").asString();
        assertThat(claim(limited, "roles")).doesNotContain("ops_admin");
        int adminList = http.get().uri("/v1/auth/admin/accounts").headers(h -> h.setBearerAuth(limited))
                .exchange((req, res) -> res.getStatusCode().value());
        assertThat(adminList).isEqualTo(403);

        // The limited session can still enrol a key (eligibility comes from the account, not the token).
        var key = new SoftwareAuthenticator("http://localhost:5173");
        JsonNode options = http.post().uri("/v1/auth/security-keys/registration/options")
                .headers(h -> h.setBearerAuth(limited)).body(Map.of()).retrieve().body(JsonNode.class);
        http.post().uri("/v1/auth/security-keys/registration").headers(h -> h.setBearerAuth(limited))
                .body(Map.of("ceremonyId", options.get("ceremonyId").asString(),
                        "credential", key.register(options.get("publicKeyOptionsJson").asString()),
                        "nickname", "YubiKey")).retrieve().toBodilessEntity();

        // Signing in with the key restores ops_admin.
        JsonNode step = signIn(http, email, phone);
        assertThat(step.get("securityKeyRequired").asBoolean()).isTrue();
        JsonNode done = http.post().uri("/v1/auth/verify-security-key")
                .body(Map.of("challengeId", step.get("challengeId").asString(),
                        "credential", key.assertion(step.get("securityKeyOptions").asString())))
                .retrieve().body(JsonNode.class);
        assertThat(done.get("securityKeySetupRequired").asBoolean()).isFalse();
        assertThat(claim(done.get("accessToken").asString(), "roles")).contains("ops_admin");
    }

    private JsonNode signIn(RestClient http, String email, String phone) {
        JsonNode login = http.post().uri("/v1/auth/login")
                .body(Map.of("identifier", email, "password", "StrongPass123!")).retrieve().body(JsonNode.class);
        String challengeId = login.get("challengeId").asString();
        JsonNode verified = http.post().uri("/v1/auth/verify").body(Map.of("challengeId", challengeId,
                "emailCode", verificationDelivery.lastDispatchedForTest("email", email).code(),
                "smsCode", verificationDelivery.lastDispatchedForTest("sms", phone).code())).retrieve().body(JsonNode.class);
        var copy = (tools.jackson.databind.node.ObjectNode) verified.deepCopy();
        copy.put("challengeId", challengeId);
        return copy;
    }

    private static java.util.List<String> claim(String jwt, String name) {
        JsonNode claims = new ObjectMapper().readTree(
                new String(Base64.getUrlDecoder().decode(jwt.split("\\.")[1]), StandardCharsets.UTF_8));
        return claims.get(name).valueStream().map(JsonNode::asString).toList();
    }
}
