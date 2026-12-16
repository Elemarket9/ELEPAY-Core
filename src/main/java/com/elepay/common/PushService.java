package com.elepay.common;

import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.core.env.Environment;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/** Device registry. Delivery requires an explicitly installed transport. */
@Service
public class PushService {
    private static final Logger log = LoggerFactory.getLogger(PushService.class);
    private static final Set<String> ALLOWED_PLATFORMS = Set.of("android", "ios", "web");
    private static final int MAX_CAPTURED_DISPATCHES = 200;

    public record RegisteredDevice(
            UUID id,
            String subject,
            UUID merchantId,
            String platform,
            String maskedToken,
            String appId,
            boolean active,
            OffsetDateTime lastSeenAt
    ) {}

    public record PushDispatchResult(
            int attempted,
            int delivered,
            int deactivated,
            int failed
    ) {}

    public record CapturedDispatch(
            String maskedToken,
            String title,
            String body,
            Map<String, String> data,
            Instant timestamp
    ) {}


    public enum Outcome { DELIVERED, STALE, FAILED }

    @FunctionalInterface
    public interface Transport {
        Outcome send(String token, String title, String body, Map<String, String> data);
    }

    private final JdbcClient db;
    private final Environment env;
    private final java.util.Optional<Transport> transport;
    private final List<CapturedDispatch> capturedDispatches = new CopyOnWriteArrayList<>();

    public PushService(JdbcClient db, Environment env, java.util.Optional<Transport> transport) {
        this.db = db;
        this.env = env;
        this.transport = transport;
    }

    public boolean isEnabled() {
        return transport.isPresent();
    }

    public List<CapturedDispatch> recentDispatches() {
        return Collections.unmodifiableList(capturedDispatches);
    }

    public void clearCapturedDispatches() {
        capturedDispatches.clear();
    }

    /**
     * Registers or refreshes a push device token for an authenticated subject.
     * Rebinds the token if the physical device changes user accounts on sign-in.
     */
    @Transactional
    public RegisteredDevice registerDevice(String subject, UUID merchantId, String platform, String deviceToken, String appId) {
        if (subject == null || subject.isBlank()) {
            throw ApiException.badRequest("subject_required", "Authenticated subject is required");
        }
        String normalizedPlatform = platform == null ? "" : platform.trim().toLowerCase(Locale.ROOT);
        if (!ALLOWED_PLATFORMS.contains(normalizedPlatform)) {
            throw ApiException.badRequest("invalid_platform", "Platform must be one of: android, ios, web");
        }
        String normalizedToken = deviceToken == null ? "" : deviceToken.trim();
        if (normalizedToken.length() < 20 || normalizedToken.length() > 4096 || containsWhitespace(normalizedToken)) {
            throw ApiException.badRequest("invalid_device_token", "device token is malformed");
        }
        String normalizedAppId = (appId == null || appId.isBlank()) ? "merchant-app" : appId.trim();
        if (normalizedAppId.length() > 64) {
            throw ApiException.badRequest("invalid_app_id", "appId must be 64 characters or fewer");
        }

        UUID newId = UUID.randomUUID();
        return db.sql("""
                INSERT INTO push_device_token (id, subject, merchant_id, platform, fcm_token, app_id, active, last_seen_at, created_at, updated_at)
                VALUES (:id, :subject, :merchantId, :platform, :token, :appId, TRUE, now(), now(), now())
                ON CONFLICT (fcm_token) DO UPDATE
                SET subject = EXCLUDED.subject,
                    merchant_id = EXCLUDED.merchant_id,
                    platform = EXCLUDED.platform,
                    app_id = EXCLUDED.app_id,
                    active = TRUE,
                    last_seen_at = now(),
                    updated_at = now()
                RETURNING id, subject, merchant_id, platform, fcm_token, app_id, active, last_seen_at
                """)
                .param("id", newId)
                .param("subject", subject.trim())
                .param("merchantId", merchantId)
                .param("platform", normalizedPlatform)
                .param("token", normalizedToken)
                .param("appId", normalizedAppId)
                .query((rs, rowNum) -> new RegisteredDevice(
                        rs.getObject("id", UUID.class),
                        rs.getString("subject"),
                        rs.getObject("merchant_id", UUID.class),
                        rs.getString("platform"),
                        maskToken(rs.getString("fcm_token")),
                        rs.getString("app_id"),
                        rs.getBoolean("active"),
                        rs.getObject("last_seen_at", OffsetDateTime.class)
                ))
                .single();
    }

    /**
     * Deactivates a push token owned by the caller (e.g., on sign-out).
     */
    @Transactional
    public boolean unregisterDevice(String subject, String deviceToken) {
        if (subject == null || subject.isBlank() || deviceToken == null || deviceToken.isBlank()) {
            return false;
        }
        int updated = db.sql("""
                UPDATE push_device_token
                SET active = FALSE, updated_at = now()
                WHERE subject = :subject AND fcm_token = :token AND active = TRUE
                """)
                .param("subject", subject.trim())
                .param("token", deviceToken.trim())
                .update();
        return updated > 0;
    }

    /**
     * Lists active registered devices for the caller, with masked tokens.
     */
    public List<RegisteredDevice> listDevices(String subject) {
        if (subject == null || subject.isBlank()) {
            return List.of();
        }
        return db.sql("""
                SELECT id, subject, merchant_id, platform, fcm_token, app_id, active, last_seen_at
                FROM push_device_token
                WHERE subject = :subject AND active = TRUE
                ORDER BY last_seen_at DESC
                """)
                .param("subject", subject.trim())
                .query((rs, rowNum) -> new RegisteredDevice(
                        rs.getObject("id", UUID.class),
                        rs.getString("subject"),
                        rs.getObject("merchant_id", UUID.class),
                        rs.getString("platform"),
                        maskToken(rs.getString("fcm_token")),
                        rs.getString("app_id"),
                        rs.getBoolean("active"),
                        rs.getObject("last_seen_at", OffsetDateTime.class)
                ))
                .list();
    }

    /**
     * Sends a push notification to all active devices registered to a given user subject.
     */
    public PushDispatchResult sendToSubject(String subject, String title, String body, Map<String, String> data) {
        if (subject == null || subject.isBlank()) {
            return new PushDispatchResult(0, 0, 0, 0);
        }
        List<String> tokens = db.sql("""
                SELECT fcm_token FROM push_device_token
                WHERE subject = :subject AND active = TRUE
                """)
                .param("subject", subject.trim())
                .query(String.class)
                .list();
        return sendToTokens(tokens, title, body, data);
    }

    /**
     * Sends a push notification to the active devices registered to a merchant, but only those signed in as one
     * of {@code currentMemberSubjects}. The caller passes the merchant's current members, so a removed member's
     * phone stops receiving the merchant's payment alerts even though its token row is still there.
     */
    public PushDispatchResult sendToMerchant(UUID merchantId, java.util.Collection<String> currentMemberSubjects,
                                             String title, String body, Map<String, String> data) {
        if (merchantId == null || currentMemberSubjects == null || currentMemberSubjects.isEmpty()) {
            return new PushDispatchResult(0, 0, 0, 0);
        }
        List<String> tokens = db.sql("""
                SELECT fcm_token FROM push_device_token
                WHERE merchant_id = :merchantId AND active = TRUE AND subject IN (:subjects)
                """)
                .param("merchantId", merchantId)
                .param("subjects", List.copyOf(currentMemberSubjects))
                .query(String.class)
                .list();
        return sendToTokens(tokens, title, body, data);
    }

    /**
     * Sends a push notification to a single token.
     */
    public PushDispatchResult sendToToken(String deviceToken, String title, String body, Map<String, String> data) {
        if (deviceToken == null || deviceToken.isBlank()) {
            return new PushDispatchResult(0, 0, 0, 0);
        }
        return sendToTokens(List.of(deviceToken.trim()), title, body, data);
    }

    private PushDispatchResult sendToTokens(List<String> tokens, String title, String body, Map<String, String> data) {
        if (tokens == null || tokens.isEmpty()) {
            return new PushDispatchResult(0, 0, 0, 0);
        }
        Map<String, String> safeData = sanitizeData(data);
        int delivered = 0;
        int deactivated = 0;
        int failed = 0;

        for (String token : tokens) {
            if (transport.isEmpty()) {
                recordNonProdDispatch(token, title, body, safeData);
                failed++;
                continue;
            }
            try {
                switch (transport.get().send(token, title, body, safeData)) {
                    case DELIVERED -> delivered++;
                    case STALE -> {
                        deactivateToken(token);
                        deactivated++;
                    }
                    case FAILED -> failed++;
                }
            } catch (RuntimeException failure) {
                failed++;
                log.warn("Push delivery failed for one device");
            }
        }
        return new PushDispatchResult(tokens.size(), delivered, deactivated, failed);
    }

    private void deactivateToken(String deviceToken) {
        try {
            db.sql("UPDATE push_device_token SET active = FALSE, updated_at = now() WHERE fcm_token = :token")
                    .param("token", deviceToken)
                    .update();
        } catch (Exception e) {
            log.warn("Failed to deactivate stale token {}: {}", maskToken(deviceToken), e.getMessage());
        }
    }

    private synchronized void recordNonProdDispatch(String token, String title, String body, Map<String, String> data) {
        boolean isProd = RuntimeMode.isProduction(env);
        if (!isProd) {
            if (capturedDispatches.size() >= MAX_CAPTURED_DISPATCHES) {
                capturedDispatches.remove(0);
            }
            capturedDispatches.add(new CapturedDispatch(maskToken(token), title, body, data, Instant.now()));
        }
        log.debug("Push disabled; skipped live push to token {} (title='{}')", maskToken(token), title);
    }

    private static Map<String, String> sanitizeData(Map<String, String> data) {
        if (data == null || data.isEmpty()) {
            return Map.of();
        }
        Map<String, String> clean = new LinkedHashMap<>();
        data.forEach((k, v) -> {
            if (k != null && !k.isBlank() && v != null) {
                clean.put(k.trim(), v);
            }
        });
        return Collections.unmodifiableMap(clean);
    }

    private static boolean containsWhitespace(String s) {
        for (int i = 0; i < s.length(); i++) {
            if (Character.isWhitespace(s.charAt(i))) {
                return true;
            }
        }
        return false;
    }

    private static String trim(String value) {
        return value == null ? "" : value.trim();
    }

    public static String maskToken(String token) {
        if (token == null || token.length() <= 10) {
            return "***";
        }
        return token.substring(0, 6) + "..." + token.substring(token.length() - 4);
    }
}
