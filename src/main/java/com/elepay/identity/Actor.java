package com.elepay.identity;

import com.elepay.common.ApiException;
import java.util.Set;
import java.util.UUID;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.GrantedAuthority;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.oauth2.server.resource.authentication.JwtAuthenticationToken;

/**
 * The authenticated caller. Either an OIDC user (subject from the JWT) or a
 * merchant API credential scoped to exactly one merchant.
 */
public record Actor(String subject, Set<String> roles, UUID apiKeyMerchant, Set<String> scopes,
                    String keyType, java.util.List<String> allowedIps) {

    public Actor(String subject, Set<String> roles, UUID apiKeyMerchant, Set<String> scopes) {
        this(subject, roles, apiKeyMerchant, scopes, apiKeyMerchant != null ? "legacy" : null, java.util.List.of());
    }

    public static final String OPS = "ops";
    public static final String OPS_ADMIN = "ops_admin";
    /** The single platform owner account; always also an ops_admin. Only it can switch payment custody on. */
    public static final String MAIN_ADMIN = "main_admin";
    public static final String SUPPORT_AGENT = "support_agent";
    public static final String ONBOARDING_OFFICER = "onboarding_officer";
    public static final String FINANCE_OPS = "finance_ops";
    public static final String RISK_COMPLIANCE = "risk_compliance";
    public static final String SUPPORT_SUPERVISOR = "support_supervisor";
    public static final String DISPUTES_OFFICER = "disputes_officer";
    public static final String TECHNICAL_OPS = "technical_ops";
    public static final String HELP_EDITOR = "help_editor";
    public static final String AUDITOR = "auditor";

    /** Any staff role. Says only that the caller works here; what they may do is a {@link Duty}. */
    public boolean isOps() {
        return roles.stream().anyMatch(r -> !MAIN_ADMIN.equals(r) && StaffRole.of(r).isPresent());
    }

    public boolean can(Duty duty) {
        return roles.stream().filter(r -> !MAIN_ADMIN.equals(r)).map(StaffRole::of)
                .anyMatch(r -> r.isPresent() && duty.heldBy(r.get()));
    }

    /** The caller needs at least one of these duties. */
    public void require(Duty... anyOf) {
        for (Duty duty : anyOf) if (can(duty)) return;
        throw ApiException.forbidden("Your role does not cover this. It needs: " + anyOf[0].label());
    }

    public boolean isOpsAdmin() { return roles.contains(OPS_ADMIN); }
    public boolean isMainAdmin() { return roles.contains(MAIN_ADMIN) && roles.contains(OPS_ADMIN); }
    public boolean canManageSupport() { return can(Duty.SUPPORT); }
    public boolean canOnboardMerchants() { return can(Duty.ONBOARD); }
    public boolean canManageFinance() { return can(Duty.FINANCE); }
    public boolean canFreezeRisk() { return can(Duty.RISK); }
    public String primaryRole() {
        if (isMainAdmin()) return MAIN_ADMIN;
        if (isOpsAdmin()) return OPS_ADMIN;
        if (roles.contains(RISK_COMPLIANCE)) return RISK_COMPLIANCE;
        if (roles.contains(FINANCE_OPS)) return FINANCE_OPS;
        if (roles.contains(TECHNICAL_OPS)) return TECHNICAL_OPS;
        if (roles.contains(DISPUTES_OFFICER)) return DISPUTES_OFFICER;
        if (roles.contains(SUPPORT_SUPERVISOR)) return SUPPORT_SUPERVISOR;
        if (roles.contains(ONBOARDING_OFFICER)) return ONBOARDING_OFFICER;
        if (roles.contains(SUPPORT_AGENT)) return SUPPORT_AGENT;
        if (roles.contains(HELP_EDITOR)) return HELP_EDITOR;
        if (roles.contains(AUDITOR)) return AUDITOR;
        if (roles.contains(OPS)) return OPS;
        return "customer";
    }
    public boolean isApiKey() { return apiKeyMerchant != null; }
    public boolean isCustomer() { return !isOps() && !isApiKey(); }
    public boolean isPublishableKey() { return "publishable".equalsIgnoreCase(keyType); }
    public boolean isSecretKey() { return "secret".equalsIgnoreCase(keyType); }
    public boolean isPayoutKey() { return "payout".equalsIgnoreCase(keyType); }
    public boolean isPosTerminalKey() { return "pos_terminal".equalsIgnoreCase(keyType); }

    public UUID apiKeyCredentialId() {
        if (!isApiKey() || subject == null || !subject.startsWith("apikey:")) return null;
        try {
            return UUID.fromString(subject.substring(7));
        } catch (IllegalArgumentException e) {
            return null;
        }
    }

    public static Actor current() {
        Authentication auth = SecurityContextHolder.getContext().getAuthentication();
        if (auth instanceof ApiKeyAuthentication key) {
            return new Actor("apikey:" + key.credentialId(), Set.of(), key.merchantId(), key.scopes(),
                    key.keyType(), key.allowedIps());
        }
        if (auth instanceof JwtAuthenticationToken jwt) {
            Set<String> roles = new java.util.HashSet<>();
            for (GrantedAuthority authority : jwt.getAuthorities()) {
                if (authority.getAuthority().startsWith("ROLE_")) roles.add(authority.getAuthority().substring(5));
            }
            return new Actor(jwt.getToken().getSubject(), Set.copyOf(roles), null, Set.of(), null, java.util.List.of());
        }
        throw new ApiException(org.springframework.http.HttpStatus.UNAUTHORIZED, "unauthenticated", "Authentication required");
    }

    public static java.util.Optional<Actor> optional() {
        Authentication auth = SecurityContextHolder.getContext().getAuthentication();
        if (auth instanceof ApiKeyAuthentication || auth instanceof JwtAuthenticationToken) return java.util.Optional.of(current());
        return java.util.Optional.empty();
    }

    public static java.util.Optional<String> currentDisplayName() {
        Authentication auth = SecurityContextHolder.getContext().getAuthentication();
        if (auth instanceof JwtAuthenticationToken jwt) {
            for (String claim : new String[]{"name", "preferred_username"}) {
                String value = jwt.getToken().getClaimAsString(claim);
                if (value != null && !value.isBlank()) {
                    return java.util.Optional.of(value.strip());
                }
            }
        }
        return java.util.Optional.empty();
    }

    public void requireOps() {
        if (!isOps()) throw ApiException.forbidden("Operations role required");
    }

    public void requireOpsAdmin() {
        if (!isOpsAdmin()) throw ApiException.forbidden("Operations administrator role required");
    }

    public void requireMainAdmin() {
        if (!isMainAdmin()) throw ApiException.forbidden("Only the main administrator can do this");
    }

    public void requireFreezeRisk() {
        if (!canFreezeRisk()) throw ApiException.forbidden("Risk and compliance role required");
    }

    public void requireFinance() {
        if (!canManageFinance()) throw ApiException.forbidden("Finance operations role required");
    }

    public void requireOnboarding() {
        if (!canOnboardMerchants()) throw ApiException.forbidden("Merchant onboarding role required");
    }

    public void requireSupport() {
        if (!canManageSupport()) throw ApiException.forbidden("Support role required");
    }

    public void requireUser() {
        if (isApiKey()) throw ApiException.forbidden("This operation requires a signed-in user");
    }

    public void requireCustomer() {
        if (!isCustomer()) throw ApiException.forbidden("Customer role required");
    }
}
