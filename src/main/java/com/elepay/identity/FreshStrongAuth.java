package com.elepay.identity;

import com.elepay.common.ApiException;
import com.elepay.common.RuntimeMode;
import java.time.Duration;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.core.env.Environment;
import org.springframework.http.HttpStatus;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.security.oauth2.server.resource.authentication.JwtAuthenticationToken;
import org.springframework.stereotype.Component;

/**
 * Step-up guard for the most powerful switches (payment custody, staff roles and account status, security key
 * resets, approving platform-setting and staff-role changes). A valid token is not enough: it must come from a
 * sign-in that used a security key ({@code amr} contains {@value SecurityKeyService#AMR_KEY}) no more than
 * {@code elepay.auth.step-up.max-age-seconds} (default 300) ago. The sign-in time is the token's {@code auth_time}
 * claim when present. Only a native ELEPAY token may fall back to its {@code iat}, because native tokens are minted at
 * sign-in and never refreshed. An identity provider's refreshed access token keeps the original {@code amr} with a
 * new {@code iat}, so a token from another issuer without {@code auth_time} is treated as too old.
 *
 * <p>Refusals are {@code 403} with problem code {@value #PROBLEM_CODE} and a {@code reason}
 * ({@code security_key_not_used} or {@code sign_in_too_old}); the console should ask the person to sign in again
 * with their security key and retry. A recovery code is not a security key sign-in.
 */
@Component
public class FreshStrongAuth {
    public static final String PROBLEM_CODE = "fresh_security_key_required";
    static final Duration CLOCK_SKEW = Duration.ofSeconds(60);

    private final boolean enforced;
    private final Duration maxAge;
    private final StaffAccountBinding binding;

    @Autowired
    public FreshStrongAuth(Environment env,
                           @Value("${elepay.auth.step-up.enforced:true}") boolean enforced,
                           @Value("${elepay.auth.step-up.max-age-seconds:300}") long maxAgeSeconds,
                           @Autowired(required = false) StaffAccountBinding binding) {
        // Only the test classpath (local sandbox / dev) may switch the guard off.
        this.enforced = enforced || RuntimeMode.isProduction(env);
        this.maxAge = Duration.ofSeconds(Math.max(30, Math.min(900, maxAgeSeconds)));
        this.binding = binding;
    }

    public boolean enforced() {
        return enforced;
    }

    public Duration maxAge() {
        return maxAge;
    }

    /** Refuses the current request unless it carries a fresh security-key sign-in. */
    public void require(String action) {
        if (!enforced) return;
        Authentication auth = SecurityContextHolder.getContext().getAuthentication();
        if (!(auth instanceof JwtAuthenticationToken jwtAuth)) {
            throw new Required("not_signed_in", action, maxAge);
        }
        Jwt jwt = jwtAuth.getToken();
        if (binding != null && binding.isTrustedDevToken(jwt)) return;
        String reason = check(jwt, Instant.now(), maxAge);
        if (reason != null) throw new Required(reason, action, maxAge);
    }

    /** Null when the token shows a security-key sign-in within {@code maxAge}; otherwise why not. */
    static String check(Jwt jwt, Instant now, Duration maxAge) {
        List<String> amr = jwt.getClaimAsStringList("amr");
        if (amr == null || !amr.contains(SecurityKeyService.AMR_KEY)) return "security_key_not_used";
        Instant signedIn = authTime(jwt);
        if (signedIn == null || signedIn.isBefore(now.minus(maxAge)) || signedIn.isAfter(now.plus(CLOCK_SKEW))) {
            return "sign_in_too_old";
        }
        return null;
    }

    private static Instant authTime(Jwt jwt) {
        Object raw = jwt.getClaims().get("auth_time");
        if (raw instanceof Instant i) return i;
        if (raw instanceof java.util.Date d) return d.toInstant();
        if (raw instanceof Number n) return Instant.ofEpochSecond(n.longValue());
        if (raw instanceof String s) {
            try {
                return Instant.ofEpochSecond(Long.parseLong(s.trim()));
            } catch (NumberFormatException ignored) {
                // fall through to iat
            }
        }
        return NativeJwtDecoderConfig.isNativeToken(jwt) ? jwt.getIssuedAt() : null;
    }

    /** 403 the console can act on: sign in again with a security key, then retry. */
    public static final class Required extends ApiException {
        private final Map<String, Object> details;

        Required(String reason, String action, Duration maxAge) {
            super(HttpStatus.FORBIDDEN, PROBLEM_CODE, "not_signed_in".equals(reason)
                    ? "Sign in with your security key to " + action
                    : "Sign in again with your security key (within the last " + maxAge.toMinutes()
                            + " minutes) to " + action);
            Map<String, Object> d = new LinkedHashMap<>();
            d.put("reason", reason);
            d.put("maxAgeSeconds", maxAge.toSeconds());
            d.put("action", action);
            this.details = Map.copyOf(d);
        }

        @Override
        public Map<String, Object> details() {
            return details;
        }
    }
}
