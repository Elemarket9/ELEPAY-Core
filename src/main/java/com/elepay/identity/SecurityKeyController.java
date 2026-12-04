package com.elepay.identity;

import com.elepay.common.ApiException;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.oauth2.server.resource.authentication.JwtAuthenticationToken;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/** Security key management for the signed-in staff member, plus the ops-admin reset for lost keys. */
@RestController
@RequestMapping("/v1/auth")
public class SecurityKeyController {

    private final SecurityKeyService keys;

    public SecurityKeyController(SecurityKeyService keys) {
        this.keys = keys;
    }

    public record FinishRegistrationRequest(UUID ceremonyId, String credential, String nickname) {}
    public record AdminResetRequest(String reason) {}

    @GetMapping("/security-keys")
    public SecurityKeyService.Status status() {
        return keys.status(currentSession());
    }

    @PostMapping("/security-keys/registration/options")
    public SecurityKeyService.RegistrationStart startRegistration() {
        return keys.startRegistration(currentSession());
    }

    @PostMapping("/security-keys/registration")
    public SecurityKeyService.RegistrationFinish finishRegistration(@RequestBody FinishRegistrationRequest req) {
        return keys.finishRegistration(currentSession(), req.ceremonyId(), req.credential(), req.nickname());
    }

    @DeleteMapping("/security-keys/{id}")
    public Map<String, Object> remove(@PathVariable UUID id) {
        keys.removeKey(currentSession(), id);
        return Map.of("removed", true);
    }

    @PostMapping("/security-keys/recovery-codes")
    public Map<String, List<String>> regenerateRecoveryCodes() {
        return Map.of("recoveryCodes", keys.regenerateRecoveryCodes(currentSession()));
    }

    @PostMapping("/admin/accounts/{id}/security-keys/reset")
    public Map<String, Object> adminReset(@PathVariable UUID id, @RequestBody(required = false) AdminResetRequest req) {
        Actor actor = Actor.current();
        UUID caller = nativeAccountId().orElse(null);
        int revoked = keys.adminReset(actor, caller, id, req == null ? null : req.reason());
        return Map.of("revokedKeys", revoked);
    }

    /** Security keys belong to ELEPAY-native accounts; OIDC users manage MFA at their identity provider. */
    static SecurityKeyService.NativeSession currentSession() {
        Authentication auth = SecurityContextHolder.getContext().getAuthentication();
        if (!(auth instanceof JwtAuthenticationToken jwt)) {
            throw ApiException.unauthorized("Sign in to manage security keys");
        }
        UUID accountId = nativeAccountId().orElseThrow(() -> ApiException.badRequest("not_native_account",
                "Security keys for this account are managed by your identity provider"));
        List<String> amr = jwt.getToken().getClaimAsStringList("amr");
        Set<String> methods = amr == null ? Set.of() : new HashSet<>(amr);
        return new SecurityKeyService.NativeSession(accountId, jwt.getToken().getSubject(), Set.copyOf(methods));
    }

    static java.util.Optional<UUID> nativeAccountId() {
        Authentication auth = SecurityContextHolder.getContext().getAuthentication();
        // Only ELEPAY-native tokens (HS256, verified by NativeJwtDecoderConfig) carry a trusted uid claim;
        // OIDC tokens are RS256/ES256 and are never treated as native accounts here.
        if (auth instanceof JwtAuthenticationToken jwt
                && "HS256".equals(String.valueOf(jwt.getToken().getHeaders().get("alg")))) {
            String uid = jwt.getToken().getClaimAsString("uid");
            if (uid != null) {
                try {
                    return java.util.Optional.of(UUID.fromString(uid));
                } catch (IllegalArgumentException ignored) {
                    return java.util.Optional.empty();
                }
            }
        }
        return java.util.Optional.empty();
    }
}
