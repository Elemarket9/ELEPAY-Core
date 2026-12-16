package com.elepay.identity;

import com.nimbusds.jose.JWSAlgorithm;
import com.nimbusds.jose.JWSHeader;
import com.nimbusds.jose.crypto.MACSigner;
import com.nimbusds.jwt.JWTClaimsSet;
import com.nimbusds.jwt.SignedJWT;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.Date;
import java.util.List;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;

/** Test tokens shaped like ELEPAY sign-in tokens (issuer, uid, amr), signed with the test secret. */
public final class StaffTokens {
    public static final String TEST_SECRET = "test-secret-that-is-at-least-32-bytes-long!!";

    private StaffTokens() {}

    public record Account(UUID id, String email) {}

    /** An account as the server stores it; {@code roles} is the stored comma-separated list. */
    public static Account account(JdbcClient db, String roles, String status) {
        UUID id = UUID.randomUUID();
        String email = "zt-" + id.toString().substring(0, 12) + "@elepay.test";
        db.sql("""
                INSERT INTO auth_account (id, email, phone, full_name, password_hash, roles, status)
                VALUES (:id, :e, :p, 'Zero Trust', 'x', :r, :s)""")
                .param("id", id).param("e", email)
                .param("p", "+23320" + String.format("%07d", Math.floorMod(id.getLeastSignificantBits(), 10_000_000L)))
                .param("r", roles).param("s", status).update();
        return new Account(id, email);
    }

    /** A fresh security-key sign-in token for the account claiming these roles. */
    public static String keySignIn(Account a, String... roles) {
        return token("elepay-native", a.id(), a.email(), List.of(roles), List.of("pwd", "email_otp", "sms_otp", "hwk"),
                Instant.now());
    }

    /** A password + codes sign-in (no security key). */
    public static String codesSignIn(Account a, String... roles) {
        return token("elepay-native", a.id(), a.email(), List.of(roles), List.of("pwd", "email_otp", "sms_otp"),
                Instant.now());
    }

    public static String token(String issuer, UUID uid, String subject, List<String> roles, List<String> amr,
                               Instant issuedAt) {
        try {
            var claims = new JWTClaimsSet.Builder()
                    .issuer(issuer).audience("elepay-api").jwtID(UUID.randomUUID().toString())
                    .subject(subject).claim("uid", uid == null ? null : uid.toString()).claim("email", subject)
                    .claim("roles", roles).claim("amr", amr)
                    .issueTime(Date.from(issuedAt)).expirationTime(Date.from(Instant.now().plusSeconds(3600)))
                    .build();
            var jwt = new SignedJWT(new JWSHeader(JWSAlgorithm.HS256), claims);
            jwt.sign(new MACSigner(TEST_SECRET.getBytes(StandardCharsets.UTF_8)));
            return jwt.serialize();
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }
}
