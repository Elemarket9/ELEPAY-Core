package com.elepay.identity;

import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * Native authentication endpoints with dual-channel Email + SMS verification,
 * authoritative caller profile (/me), and ops_admin role management.
 */
@RestController
@RequestMapping("/v1/auth")
public class AuthController {
    private final NativeAuthService auth;

    public AuthController(NativeAuthService auth) {
        this.auth = auth;
    }

    public record RegisterRequest(String fullName, String email, String phone, String password) {}
    public record LoginRequest(String identifier, String password) {}
    public record VerifyRequest(UUID challengeId, String emailCode, String smsCode) {}
    public record ResendRequest(UUID challengeId) {}
    public record ForgotPasswordRequest(String identifier) {}
    public record ResetPasswordRequest(UUID challengeId, String emailCode, String smsCode, String newPassword) {}
    public record UpdateAccountRolesRequest(List<String> roles, String status) {}
    public record VerifySecurityKeyRequest(UUID challengeId, String credential, String recoveryCode) {}

    @PostMapping("/register")
    public NativeAuthService.ChallengeResponse register(@RequestBody RegisterRequest req) {
        return auth.register(req.fullName(), req.email(), req.phone(), req.password());
    }

    @PostMapping("/login")
    public NativeAuthService.ChallengeResponse login(@RequestBody LoginRequest req) {
        return auth.login(req.identifier(), req.password());
    }

    @PostMapping("/verify")
    public NativeAuthService.VerifyResponse verify(@RequestBody VerifyRequest req) {
        return auth.verify(req.challengeId(), req.emailCode(), req.smsCode());
    }

    /** Second sign-in step for accounts with a security key: a WebAuthn assertion or one recovery code. */
    @PostMapping("/verify-security-key")
    public NativeAuthService.VerifyResponse verifySecurityKey(@RequestBody VerifySecurityKeyRequest req) {
        return auth.verifySecurityKey(req.challengeId(), req.credential(), req.recoveryCode());
    }

    @PostMapping("/resend")
    public NativeAuthService.ChallengeResponse resend(@RequestBody ResendRequest req) {
        return auth.resend(req.challengeId());
    }

    @PostMapping("/forgot-password")
    public NativeAuthService.ChallengeResponse forgotPassword(@RequestBody ForgotPasswordRequest req) {
        return auth.requestPasswordReset(req.identifier());
    }

    @PostMapping("/reset-password")
    public Map<String, Object> resetPassword(@RequestBody ResetPasswordRequest req) {
        auth.resetPassword(req.challengeId(), req.emailCode(), req.smsCode(), req.newPassword());
        return Map.of("reset", true);
    }

    @GetMapping("/me")
    public NativeAuthService.CallerProfile me() {
        return auth.currentProfile(Actor.current());
    }

    /** Signs the caller out everywhere on success, so the next sign-in carries main_admin. */
    @PostMapping("/admin/main-admin/claim")
    public NativeAuthService.CallerProfile claimMainAdmin() {
        return auth.claimMainAdmin(Actor.current());
    }

    @GetMapping("/admin/accounts")
    public List<NativeAuthService.AuthUserView> listAccounts(@RequestParam(required = false) String q) {
        return auth.listAccounts(Actor.current(), q);
    }

    public record RoleView(String code, String title, String department, boolean assignable, List<String> duties) {}

    /** Every staff role with what it may do, straight from the rules the server enforces. */
    @GetMapping("/admin/roles")
    public List<RoleView> staffRoles() {
        Actor.current().requireOps();
        return java.util.Arrays.stream(StaffRole.values())
                .map(r -> new RoleView(r.code(), r.title(), r.department(),
                        r != StaffRole.OPS && r != StaffRole.MAIN_ADMIN,
                        java.util.Arrays.stream(Duty.values()).filter(d -> d.heldBy(r)).map(Duty::label).toList()))
                .toList();
    }

    @PatchMapping("/admin/accounts/{id}/roles")
    public NativeAuthService.AuthUserView updateAccountRoles(
            @PathVariable UUID id,
            @RequestBody UpdateAccountRolesRequest req) {
        return auth.updateAccountRolesAndStatus(Actor.current(), id, req.roles(), req.status());
    }
}
