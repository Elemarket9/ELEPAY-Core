package com.elepay.identity;

import com.elepay.common.RuntimeMode;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.stream.Collectors;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.core.env.Environment;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.security.oauth2.server.resource.InvalidBearerTokenException;
import org.springframework.stereotype.Component;

/**
 * Staff roles are never taken from a token alone. On every request, the staff roles a token claims are intersected
 * with the roles and status the server keeps for that account in {@code auth_account}:
 *
 * <ul>
 *   <li>staff roles in a token from an issuer other than the configured staff issuers are dropped;</li>
 *   <li>the account is the token's {@code uid} (ELEPAY sign-in) or its verified e-mail (external identity
 *       provider); with no such account, no staff role survives;</li>
 *   <li>a suspended, disabled or closed account is refused outright (401);</li>
 *   <li>{@code main_admin} survives only for the single account that holds it.</li>
 * </ul>
 *
 * Merchant and customer roles are passed through unchanged. Lookups are cached for at most 30 seconds and the
 * cache is cleared whenever this instance changes a role or status.
 */
@Component
public class StaffAccountBinding {
    private static final Logger log = LoggerFactory.getLogger(StaffAccountBinding.class);
    static final long MAX_CACHE_TTL_SECONDS = 30;

    record Snapshot(UUID accountId, String email, String status, Set<String> roles, boolean soleMainAdmin) {
        static final Snapshot MISSING = new Snapshot(null, null, "missing", Set.of(), false);
    }

    private record Cached(Snapshot snapshot, long expiresAtNanos) {}

    private final JdbcClient db;
    private final String nativeIssuer;
    private final Set<String> staffIssuers;
    private final boolean devTokensTrusted;
    private final long ttlNanos;
    private final ConcurrentHashMap<String, Cached> cache = new ConcurrentHashMap<>();

    @Autowired
    public StaffAccountBinding(
            JdbcClient db,
            Environment env,
            @Value("${elepay.auth.jwt-issuer:" + NativeJwtDecoderConfig.DEFAULT_NATIVE_ISSUER + "}") String nativeIssuer,
            @Value("${spring.security.oauth2.resourceserver.jwt.issuer-uri:}") String oidcIssuer,
            @Value("${elepay.auth.staff-token-issuers:}") String staffTokenIssuers,
            @Value("${elepay.auth.staff-roles.cache-ttl-seconds:15}") long cacheTtlSeconds) {
        // Read from the environment rather than a placeholder default, so the scope gate's credential-default rule holds.
        this(db, env, nativeIssuer, oidcIssuer, staffTokenIssuers,
                Boolean.parseBoolean(env.getProperty("elepay.auth.dev-tokens.trusted", "false").trim()), cacheTtlSeconds);
    }

    StaffAccountBinding(
            JdbcClient db,
            Environment env,
            String nativeIssuer,
            String oidcIssuer,
            String staffTokenIssuers,
            boolean devTokensTrusted,
            long cacheTtlSeconds) {
        this.db = db;
        this.nativeIssuer = nativeIssuer == null || nativeIssuer.isBlank()
                ? NativeJwtDecoderConfig.DEFAULT_NATIVE_ISSUER : nativeIssuer.trim();
        Set<String> issuers = split(staffTokenIssuers);
        if (issuers.isEmpty()) {
            issuers = new LinkedHashSet<>();
            issuers.add(this.nativeIssuer);
            issuers.addAll(split(oidcIssuer));
        }
        this.staffIssuers = Set.copyOf(issuers);
        // Unsigned-issuer development tokens exist only on the test classpath; the packaged application never trusts them.
        this.devTokensTrusted = devTokensTrusted && !RuntimeMode.isProduction(env);
        this.ttlNanos = Math.max(0, Math.min(MAX_CACHE_TTL_SECONDS, cacheTtlSeconds)) * 1_000_000_000L;
    }

    public Set<String> staffIssuers() {
        return staffIssuers;
    }

    /** A development token (no issuer) on the test classpath with {@code elepay.auth.dev-tokens.trusted=true}. */
    public boolean isTrustedDevToken(Jwt jwt) {
        String iss = jwt.getClaimAsString("iss");
        return devTokensTrusted && (iss == null || iss.isBlank());
    }

    /** The token's roles with its staff roles cut down to what the server holds for the account. */
    public List<String> effectiveRoles(Jwt jwt, List<String> tokenRoles) {
        if (tokenRoles == null || tokenRoles.isEmpty()) return tokenRoles == null ? List.of() : tokenRoles;
        List<String> staff = tokenRoles.stream().filter(r -> StaffRole.of(r).isPresent()).toList();
        if (staff.isEmpty()) return tokenRoles;
        if (isTrustedDevToken(jwt)) return tokenRoles;

        String iss = jwt.getClaimAsString("iss");
        Snapshot account;
        if (iss == null || !staffIssuers.contains(iss.trim())) {
            log.warn("Dropping staff roles {} from a token issued by '{}' (not a staff issuer)", staff, iss);
            account = Snapshot.MISSING;
        } else {
            account = lookup(jwt, iss.trim());
        }
        if (account.accountId() != null && isBlocked(account.status())) {
            throw new InvalidBearerTokenException("This account is suspended");
        }
        boolean active = "active".equals(account.status());
        List<String> out = new ArrayList<>();
        for (String role : tokenRoles) {
            if (StaffRole.of(role).isEmpty()) {
                out.add(role);
                continue;
            }
            if (!active || !account.roles().contains(role)) continue;
            if (Actor.MAIN_ADMIN.equals(role) && (!account.soleMainAdmin() || !account.roles().contains(Actor.OPS_ADMIN))) {
                continue;
            }
            out.add(role);
        }
        if (out.size() != tokenRoles.size()) {
            log.debug("Token for {} claimed {}, server holds {} ({})", jwt.getSubject(), tokenRoles,
                    account.roles(), account.status());
        }
        return out.isEmpty() ? List.of() : List.copyOf(out);
    }

    /** Forget every cached account; called whenever roles or status change. */
    public void evictAll() {
        cache.clear();
    }

    private Snapshot lookup(Jwt jwt, String iss) {
        String key;
        if (nativeIssuer.equals(iss)) {
            String uid = jwt.getClaimAsString("uid");
            UUID parsed;
            try {
                parsed = uid == null ? null : UUID.fromString(uid.trim());
            } catch (IllegalArgumentException e) {
                parsed = null;
            }
            if (parsed == null) return Snapshot.MISSING;
            final UUID id = parsed;
            key = "uid:" + id;
            Snapshot s = cached(key, () -> load("id = :k", id));
            // An ELEPAY token names its account twice; both must agree.
            String sub = jwt.getSubject();
            if (s.email() != null && (sub == null || !s.email().equalsIgnoreCase(sub.trim()))) return Snapshot.MISSING;
            return s;
        }
        // External identity provider: the account is the one registered under the token's verified e-mail.
        String email = jwt.getClaimAsString("email");
        if (email == null || email.isBlank() || !Boolean.TRUE.equals(asBoolean(jwt.getClaims().get("email_verified")))) {
            return Snapshot.MISSING;
        }
        String normalized = email.trim().toLowerCase(Locale.ROOT);
        return cached("email:" + iss + ":" + normalized, () -> load("lower(email) = :k", normalized));
    }

    private Snapshot cached(String key, java.util.function.Supplier<Snapshot> loader) {
        if (ttlNanos <= 0) return loader.get();
        long now = System.nanoTime();
        Cached hit = cache.get(key);
        if (hit != null && hit.expiresAtNanos() - now > 0) return hit.snapshot();
        Snapshot fresh = loader.get();
        cache.put(key, new Cached(fresh, now + ttlNanos));
        return fresh;
    }

    private Snapshot load(String where, Object key) {
        return db.sql("SELECT id, email, status, roles FROM auth_account WHERE " + where)
                .param("k", key)
                .query((rs, i) -> {
                    Set<String> roles = Arrays.stream(String.valueOf(rs.getString("roles")).split(","))
                            .map(String::trim).filter(s -> !s.isEmpty()).collect(Collectors.toUnmodifiableSet());
                    UUID id = rs.getObject("id", UUID.class);
                    return new Snapshot(id, rs.getString("email"), rs.getString("status"), roles,
                            roles.contains(Actor.MAIN_ADMIN) && soleMainAdmin(id));
                })
                .optional().orElse(Snapshot.MISSING);
    }

    private boolean soleMainAdmin(UUID id) {
        List<UUID> holders = db.sql("""
                SELECT id FROM auth_account
                WHERE 'main_admin' = ANY (regexp_split_to_array(trim(roles), '\\s*,\\s*')) LIMIT 2""")
                .query(UUID.class).list();
        if (holders.size() > 1) log.error("More than one account holds main_admin; main_admin is refused to all of them");
        return holders.size() == 1 && holders.get(0).equals(id);
    }

    static boolean isBlocked(String status) {
        return "suspended".equalsIgnoreCase(status) || "disabled".equalsIgnoreCase(status)
                || "closed".equalsIgnoreCase(status);
    }

    private static Boolean asBoolean(Object value) {
        if (value instanceof Boolean b) return b;
        if (value instanceof String s) return Boolean.parseBoolean(s.trim());
        return null;
    }

    private static Set<String> split(String csv) {
        if (csv == null || csv.isBlank()) return Set.of();
        return Arrays.stream(csv.split(",")).map(String::trim).filter(s -> !s.isEmpty())
                .collect(Collectors.toCollection(LinkedHashSet::new));
    }
}
