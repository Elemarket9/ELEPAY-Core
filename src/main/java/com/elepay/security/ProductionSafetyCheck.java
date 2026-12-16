package com.elepay.security;

import com.elepay.common.CustodyMode;
import com.elepay.common.DormantModules;
import com.elepay.common.PaymentCustody;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.Set;
import java.util.regex.Pattern;
import java.util.regex.PatternSyntaxException;
import javax.sql.DataSource;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.annotation.Profile;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.core.env.Environment;
import org.springframework.stereotype.Component;

/**
 * Refuses to start the {@code prod} profile with settings that would put money or card data at risk:
 * simulated rails, development tokens, missing or publicly known secrets, an unusable card vault key, or
 * outbound calls to private networks. Fail closed: a misconfigured production pod never serves traffic.
 */
@Component
@Profile("prod | (!test & !sandbox & !dev)")
public class ProductionSafetyCheck {
    /** Secrets that have appeared in this repository and are therefore public. */
    static final Set<String> KNOWN_SECRETS = Set.of(
            "elepay-default-signing-secret-key-32b", "elepay-default-secret-card-vault-key-32b!",
            "dev-only-secret-change-me-at-least-32-bytes", "sandbox-only-dev-secret-change-me-32bytes",
            "dev-only-signing-secret-change-me-32-bytes", "sandbox-ussd-secret",
            "ZGV2LW9ubHktY2FyZC12YXVsdC1rZXktMzItYnl0ZXM=", "dGVzdC1vbmx5LWNhcmQtdmF1bHQta2V5LTMyLWJ5dGU=",
            "test-only-signing-secret-at-least-32-bytes",
            "ZGV2LW9ubHktaW50ZWdyaXR5LW1hYy1rZXktZm9yLWF1ZGl0LWNoYWluLTY0LWJ5dGVzLWxvbmctZGF0YSE=");

    /** Upper bound for {@code elepay.edge.max-body-bytes} in production: 10 MiB. API payloads are far smaller. */
    static final long MAX_EDGE_BODY_BYTES = 10L * 1024 * 1024;

    /**
     * Addresses used to probe {@code server.tomcat.remoteip.internal-proxies}. Tomcat's built-in default
     * matches all the private ones; a correctly scoped regex matches only the listed edge proxies.
     */
    static final List<String> PROXY_REGEX_CANARIES = List.of(
            "10.254.254.254", "172.31.254.254", "192.168.254.254", "100.127.254.254", "169.254.169.254",
            "127.0.0.1", "0:0:0:0:0:0:0:1", "::1", "fd00:0:0:0:0:0:0:1",
            "203.0.113.7", "198.51.100.23", "8.8.8.8", "1.1.1.1");

    /** What the database says about the role the application is connected as. */
    record DatabaseRole(String name, boolean superuser, boolean createRole, boolean bypassRls,
                        long ownedPublicRelations, boolean memberOfOwnerRole) {}

    /** Configuration-only checks; used by unit tests and when no database is wired. */
    public ProductionSafetyCheck(Environment env) {
        fail(problems(env));
    }

    /** Production boot: configuration checks plus the least-privilege database role check (finding 6.1). */
    @Autowired
    public ProductionSafetyCheck(Environment env, ObjectProvider<DataSource> dataSource) {
        List<String> problems = new ArrayList<>(problems(env));
        DataSource ds = dataSource.getIfAvailable();
        if (ds == null) {
            problems.add("No DataSource is available to verify the database role is not a superuser");
        } else {
            problems.addAll(databaseRoleProblems(ds));
        }
        fail(problems);
    }

    private static void fail(List<String> problems) {
        if (!problems.isEmpty()) {
            throw new IllegalStateException("Unsafe production configuration:\n - " + String.join("\n - ", problems));
        }
    }

    /** Queries the connected role and fails closed if it cannot. */
    static List<String> databaseRoleProblems(DataSource ds) {
        DatabaseRole role;
        try {
            role = inspect(JdbcClient.create(ds));
        } catch (RuntimeException e) {
            return List.of("Could not verify the database role's privileges (" + e.getClass().getSimpleName()
                    + "); refusing to start");
        }
        return databaseRoleProblems(role);
    }

    static DatabaseRole inspect(JdbcClient db) {
        return db.sql("""
                SELECT r.rolname, r.rolsuper, r.rolcreaterole, r.rolbypassrls,
                       (SELECT count(*) FROM pg_class c JOIN pg_namespace n ON n.oid = c.relnamespace
                         WHERE n.nspname = 'public' AND c.relowner = r.oid) AS owned,
                       (EXISTS (SELECT 1 FROM pg_roles o WHERE o.rolname = 'elepay_owner')
                         AND pg_has_role(r.oid, 'elepay_owner', 'MEMBER')) AS owner_member
                FROM pg_roles r
                WHERE r.rolname = current_user""")
                .query((rs, i) -> new DatabaseRole(rs.getString(1), rs.getBoolean(2), rs.getBoolean(3),
                        rs.getBoolean(4), rs.getLong(5), rs.getBoolean(6)))
                .single();
    }

    /**
     * The runtime role must not be able to switch off the ledger's DB-level guarantees: no superuser
     * ({@code SET session_replication_role}, {@code COPY ... PROGRAM}, event-trigger changes), no role
     * administration, no RLS bypass, and no ownership of (or membership in the owner of) ELEPAY tables.
     */
    static List<String> databaseRoleProblems(DatabaseRole role) {
        List<String> p = new ArrayList<>();
        if (role.superuser()) {
            p.add("The application database role '" + role.name() + "' is a superuser (pg_roles.rolsuper = true). "
                    + "Connect as the least-privilege elepay_app role; see deploy/postgres/README.md");
        }
        if (role.createRole()) {
            p.add("The application database role '" + role.name() + "' has CREATEROLE");
        }
        if (role.bypassRls()) {
            p.add("The application database role '" + role.name() + "' has BYPASSRLS");
        }
        if (role.ownedPublicRelations() > 0) {
            p.add("The application database role '" + role.name() + "' owns " + role.ownedPublicRelations()
                    + " relation(s) in schema public; ownership belongs to elepay_owner");
        }
        if (role.memberOfOwnerRole()) {
            p.add("The application database role '" + role.name() + "' is a member of elepay_owner");
        }
        return p;
    }

    /**
     * With {@code server.forward-headers-strategy=native}, Tomcat's RemoteIpValve rewrites the client address
     * from {@code X-Forwarded-For} for any peer matching {@code server.tomcat.remoteip.internal-proxies}
     * before {@link com.elepay.identity.ClientIpResolver} sees the request (finding 6.3). Tomcat 11 reads the
     * value as a CIDR list when it contains '/', otherwise as a regex. Either way it must be set and must not
     * trust any address outside {@code elepay.security.trusted-proxies}; Spring Boot's default (all RFC 1918,
     * CGNAT, link-local and loopback ranges) is therefore refused.
     */
    static List<String> forwardedHeaderProblems(Environment env) {
        List<String> p = new ArrayList<>();
        if (!"native".equalsIgnoreCase(env.getProperty("server.forward-headers-strategy", "").trim())) {
            return p;
        }
        String value = env.getProperty("server.tomcat.remoteip.internal-proxies", "").trim();
        if (value.isEmpty()) {
            p.add("server.tomcat.remoteip.internal-proxies (ELEPAY_TOMCAT_INTERNAL_PROXIES, defaulting to "
                    + "ELEPAY_TRUSTED_PROXIES) must be set when server.forward-headers-strategy=native; "
                    + "Tomcat's default trusts every private address");
            return p;
        }
        List<com.elepay.identity.CidrBlock> trusted = new ArrayList<>();
        List<String> trustedSingleHosts = new ArrayList<>();
        for (String entry : env.getProperty("elepay.security.trusted-proxies", "").split(",")) {
            String trimmed = entry.trim();
            if (trimmed.isEmpty()) continue;
            try {
                trusted.add(com.elepay.identity.CidrBlock.parse(trimmed));
            } catch (IllegalArgumentException ignored) {
                continue; // Reported by problems(env).
            }
            if (trimmed.indexOf('/') < 0 || trimmed.endsWith("/32") || trimmed.endsWith("/128")) {
                trustedSingleHosts.add(trimmed.contains("/") ? trimmed.substring(0, trimmed.indexOf('/')) : trimmed);
            }
        }

        if (value.indexOf('/') >= 0) {
            // CIDR list: every entry must sit inside a trusted-proxies block.
            List<String> outside = new ArrayList<>();
            List<com.elepay.identity.CidrBlock> internal = new ArrayList<>();
            for (String entry : value.split(",")) {
                String trimmed = entry.trim();
                if (trimmed.isEmpty()) continue;
                com.elepay.identity.CidrBlock block;
                try {
                    block = com.elepay.identity.CidrBlock.parse(trimmed);
                } catch (IllegalArgumentException e) {
                    p.add("server.tomcat.remoteip.internal-proxies contains an invalid CIDR/IP literal: " + trimmed);
                    continue;
                }
                internal.add(block);
                if (trusted.stream().noneMatch(t -> within(block, t))) outside.add(trimmed);
            }
            if (!outside.isEmpty()) {
                p.add("server.tomcat.remoteip.internal-proxies must not be broader than "
                        + "elepay.security.trusted-proxies (Tomcat default or too broad); not trusted: "
                        + String.join(", ", outside));
            }
            for (String host : trustedSingleHosts) {
                if (internal.stream().noneMatch(b -> contains(b, host))) {
                    p.add("server.tomcat.remoteip.internal-proxies must mirror elepay.security.trusted-proxies; "
                            + "it does not include " + host);
                }
            }
            return p;
        }

        // Regex form.
        Pattern pattern;
        try {
            pattern = Pattern.compile(value);
        } catch (PatternSyntaxException e) {
            p.add("server.tomcat.remoteip.internal-proxies is not a valid regular expression");
            return p;
        }
        boolean bareAddressList = true;
        for (String entry : value.split(",")) {
            try {
                com.elepay.identity.CidrBlock.parse(entry.trim());
            } catch (IllegalArgumentException e) {
                bareAddressList = false;
            }
        }
        if (bareAddressList) {
            p.add("server.tomcat.remoteip.internal-proxies is a bare address list without '/', which Tomcat "
                    + "reads as a regex ('.' matches any character); write single hosts as /32 or /128");
        }
        List<String> broad = new ArrayList<>();
        for (String canary : PROXY_REGEX_CANARIES) {
            if (pattern.matcher(canary).matches() && trusted.stream().noneMatch(b -> contains(b, canary))) {
                broad.add(canary);
            }
        }
        if (!broad.isEmpty()) {
            p.add("server.tomcat.remoteip.internal-proxies must match only the edge proxies in "
                    + "elepay.security.trusted-proxies (Tomcat default or too broad; it also matches "
                    + String.join(", ", broad) + ")");
        }
        for (String host : trustedSingleHosts) {
            if (!pattern.matcher(host).matches()) {
                p.add("server.tomcat.remoteip.internal-proxies must mirror elepay.security.trusted-proxies; "
                        + "it does not match " + host);
            }
        }
        return p;
    }

    /**
     * Security keys are mandatory in production for privileged staff and must be bound to the real console: the
     * relying-party ID and https origins are set, every origin is on the relying-party domain, and the step-up
     * guard, the staff-role account binding and the grant cooling period cannot be relaxed.
     */
    public static List<String> securityKeyProblems(Environment env) {
        List<String> p = new ArrayList<>();
        String rpId = env.getProperty("elepay.auth.security-key.rp-id", "").trim().toLowerCase(java.util.Locale.ROOT);
        String origins = env.getProperty("elepay.auth.security-key.origins", "").trim();
        boolean required = Boolean.parseBoolean(env.getProperty("elepay.auth.security-key.required", "false").trim());
        if (!required) {
            p.add("elepay.auth.security-key.required must be true (ELEPAY_ADMIN_SECURITY_KEY_REQUIRED): privileged "
                    + "staff sign in with a security key");
        }
        if (!Boolean.parseBoolean(env.getProperty("elepay.auth.step-up.enforced", "true").trim())) {
            p.add("elepay.auth.step-up.enforced must not be false (fresh security-key sign-in for powerful switches)");
        }
        if (Boolean.parseBoolean(env.getProperty("elepay.auth.dev-tokens.trusted", "false").trim())) {
            p.add("elepay.auth.dev-tokens.trusted must not be set (development tokens)");
        }
        String cooling = env.getProperty("elepay.security.staff-role-grant.cooling-period-hours", "72").trim();
        try {
            if (Long.parseLong(cooling) < 24) {
                p.add("elepay.security.staff-role-grant.cooling-period-hours must be at least 24");
            }
        } catch (NumberFormatException e) {
            p.add("elepay.security.staff-role-grant.cooling-period-hours must be a whole number of hours");
        }
        if (rpId.isEmpty()) {
            p.add("ELEPAY_SECURITY_KEY_RP_ID (elepay.auth.security-key.rp-id) must be the console domain");
            if (origins.isEmpty()) {
                p.add("ELEPAY_SECURITY_KEY_ORIGINS must list the https origin(s) of the ELEPAY console");
            }
            return p;
        }
        if ("localhost".equals(rpId) || rpId.contains("/") || rpId.contains(":")) {
            p.add("ELEPAY_SECURITY_KEY_RP_ID must be the production console domain, not " + rpId);
        }
        if (origins.isEmpty()) {
            p.add("ELEPAY_SECURITY_KEY_ORIGINS must list the https origin(s) of the ELEPAY console");
        }
        for (String raw : origins.split(",")) {
            String origin = raw.trim();
            if (origin.isEmpty()) continue;
            java.net.URI uri;
            try {
                uri = java.net.URI.create(origin);
            } catch (IllegalArgumentException e) {
                p.add("Invalid security key origin: " + origin);
                continue;
            }
            String host = uri.getHost() == null ? "" : uri.getHost().toLowerCase(java.util.Locale.ROOT);
            if (!"https".equalsIgnoreCase(uri.getScheme())) {
                p.add("Security key origin must use https: " + origin);
            }
            if (!(host.equals(rpId) || host.endsWith("." + rpId))) {
                p.add("Security key origin " + origin + " is not on the relying-party domain " + rpId);
            }
            if (uri.getPath() != null && !uri.getPath().isEmpty() && !"/".equals(uri.getPath())) {
                p.add("Security key origin must not contain a path: " + origin);
            }
        }
        return p;
    }

    /** True when every address of {@code inner} lies inside {@code outer}. */
    static boolean within(com.elepay.identity.CidrBlock inner, com.elepay.identity.CidrBlock outer) {
        return inner.bytes() == outer.bytes()
                && inner.mask().and(outer.mask()).equals(outer.mask())
                && inner.network().and(outer.mask()).equals(outer.network());
    }

    private static boolean contains(com.elepay.identity.CidrBlock block, String address) {
        try {
            return block.contains(address);
        } catch (RuntimeException e) {
            return false;
        }
    }

    static List<String> problems(Environment env) {
        List<String> p = new ArrayList<>();
        // Explicit environment anchor: flipping a Spring profile must not silently remove this guardrail.
        // A production deployment must declare elepay.environment=production AND must not run any
        // non-production (sandbox/dev/test) profile, which would otherwise relax money/secret settings.
        String declaredEnv = env.getProperty("elepay.environment", "");
        boolean productionDeclared = "production".equalsIgnoreCase(declaredEnv) || "prod".equalsIgnoreCase(declaredEnv);
        if (!productionDeclared) {
            p.add("elepay.environment must be set to 'production' for a production deployment "
                    + "(explicit guardrail anchor; current value: '" + declaredEnv + "')");
        }
        List<String> activeProfiles = List.of(env.getActiveProfiles());
        for (String profile : activeProfiles) {
            if (profile.equalsIgnoreCase("sandbox") || profile.equalsIgnoreCase("dev") || profile.equalsIgnoreCase("test")) {
                p.add("A production deployment must not run with the '" + profile + "' profile active "
                        + "(active profiles: " + activeProfiles + ")");
            }
        }
        if (env.getProperty("elepay.rails.sandbox.enabled", Boolean.class, false)) {
            p.add("elepay.rails.sandbox.enabled must be false (simulated money)");
        }
        p.addAll(testEndpointProblems(env));
        if (has(env, "elepay.security.dev-jwt-secret")) {
            p.add("elepay.security.dev-jwt-secret must not be set (development tokens)");
        }
        if (!has(env, "spring.security.oauth2.resourceserver.jwt.issuer-uri")) {
            p.add("spring.security.oauth2.resourceserver.jwt.issuer-uri (ELEPAY_OIDC_ISSUER) is required");
        }
        if (!has(env, "spring.security.oauth2.resourceserver.jwt.audiences")) {
            p.add("spring.security.oauth2.resourceserver.jwt.audiences (ELEPAY_OIDC_AUDIENCE) is required");
        }
        if ("framework".equalsIgnoreCase(env.getProperty("server.forward-headers-strategy", ""))) {
            p.add("server.forward-headers-strategy must be native: framework trusts spoofed X-Forwarded-* headers");
        }
        if (!env.getProperty("elepay.rate-limits.enabled", Boolean.class, true)) {
            p.add("elepay.rate-limits.enabled must be true");
        }
        if (!env.getProperty("elepay.security.request-signing.enforce", Boolean.class, true)
                || !env.getProperty("elepay.security.request-signing.require-v2", Boolean.class, true)) {
            p.add("Production merchant API signing and signature version 2 must be enforced");
        }
        // EdgeProtectionFilter is what caps request bodies before RequestSigningFilter buffers them, and it
        // carries the URI cap, per-client limits and load shedding. ELEPAY_EDGE_ENABLED=false must not reach prod.
        if (!env.getProperty("elepay.edge.enabled", Boolean.class, true)) {
            p.add("elepay.edge.enabled must be true in production (request body and URI caps, per-client limits)");
        }
        Long edgeMaxBody = env.getProperty("elepay.edge.max-body-bytes", Long.class, 1_048_576L);
        if (edgeMaxBody == null || edgeMaxBody <= 0 || edgeMaxBody > MAX_EDGE_BODY_BYTES) {
            p.add("elepay.edge.max-body-bytes must be between 1 and " + MAX_EDGE_BODY_BYTES
                    + " bytes in production (current value: " + edgeMaxBody + ")");
        }
        if (!env.getProperty("elepay.rate-limits.shared-required", Boolean.class, true)) {
            p.add("Production rate limiting must use shared storage");
        }
        String signing = env.getProperty("elepay.security.signing-secret", "");
        if (!signing.isBlank() && (signing.length() < 32 || KNOWN_SECRETS.contains(signing))) {
            p.add("elepay.security.signing-secret must be at least 32 random characters and not a published value");
        }
        String vault = env.getProperty("elepay.vault.master-key", "");
        if (KNOWN_SECRETS.contains(vault) || !isBase64Key(vault)) {
            p.add("elepay.vault.master-key must be base64 of 32 random bytes (openssl rand -base64 32)");
        }
        String ussd = env.getProperty("elepay.ussd.generic.secret", "");
        if (!ussd.isBlank() && (ussd.length() < 32 || KNOWN_SECRETS.contains(ussd))) {
            p.add("elepay.ussd.generic.secret must be at least 32 random characters");
        }
        String mac = env.getProperty("elepay.integrity.mac-key", "");
        if (KNOWN_SECRETS.contains(mac) || !base64AtLeast(mac, 32)) {
            p.add("elepay.integrity.mac-key must be base64 of at least 32 random bytes (64 recommended)");
        }
        if (!has(env, "elepay.integrity.ed25519-private-key") || !has(env, "elepay.integrity.mldsa65-private-key")) {
            p.add("elepay.integrity.ed25519-private-key and mldsa65-private-key are required (see IntegrityKeys.main)");
        }
        if (env.getProperty("elepay.integrity.allow-ephemeral-signing-keys", Boolean.class, false)) {
            p.add("elepay.integrity.allow-ephemeral-signing-keys must be false");
        }
        if (env.getProperty("elepay.outbound.allow-http", Boolean.class, false)
                || env.getProperty("elepay.outbound.allow-private-hosts", Boolean.class, false)) {
            p.add("elepay.outbound.allow-http and allow-private-hosts must be false (webhook SSRF)");
        }
        // Scoped egress posture (OutboundUrlGuard.validatePartnerEgress): partner/system calls must be
        // constrained to an explicit host allowlist. This does NOT apply to merchant webhook delivery.
        p.addAll(partnerAllowlistProblems(env));
        int coolingOffHours = env.getProperty("elepay.security.destination-cooling-off-hours", Integer.class, 24);
        if (coolingOffHours < 24) {
            p.add("elepay.security.destination-cooling-off-hours must be >= 24 in production");
        }
        if (!env.getProperty("elepay.security.destination-oob-required", Boolean.class, true)) {
            p.add("elepay.security.destination-oob-required must be true");
        }
        if (!env.getProperty("elepay.security.destination-name-match-required", Boolean.class, true)) {
            p.add("elepay.security.destination-name-match-required must be true");
        }
        if (!env.getProperty("elepay.security.dual-control.enforced", Boolean.class, true)) {
            p.add("elepay.security.dual-control.enforced must be true");
        }
        if (!env.getProperty("elepay.wallet.require-recipient-confirmation", Boolean.class, true)) {
            p.add("elepay.wallet.require-recipient-confirmation must be true");
        }
        if (!env.getProperty("elepay.wallet.topup-own-msisdn-only", Boolean.class, true)) {
            p.add("elepay.wallet.topup-own-msisdn-only must be true");
        }
        if (env.getProperty("elepay.modules.merchanttools.enabled", Boolean.class, true)) {
            String bdk = env.getProperty("elepay.pos.dukpt.bdk-hex", "");
            // The DUKPT base key lets ELEPAY read cards itself (acquiring), which only a custodial deployment
            // does. A non-custodial POS records the restaurant's own card machine, so the key may be absent;
            // if one is configured anyway it must still not be the public ANSI test key.
            boolean custodial = custodyMode(env, p).isCustodial();
            if ((custodial && bdk.isBlank()) || bdk.equalsIgnoreCase("0123456789ABCDEFFEDCBA9876543210")) {
                p.add("elepay.pos.dukpt.bdk-hex must be a KMS or HSM key and must not be the public ANSI test key");
            }
        }
        if (!env.getProperty("spring.flyway.clean-disabled", Boolean.class, true)) {
            p.add("spring.flyway.clean-disabled must be true in production");
        }
        if (env.getProperty("spring.flyway.out-of-order", Boolean.class, false)) {
            p.add("spring.flyway.out-of-order must be false in production");
        }
        String legacyVault = env.getProperty("elepay.vault.legacy-master-key", "");
        if (!legacyVault.isBlank()) {
            if ("test-fixture-card-migration-key-32bytes-only".equals(legacyVault)
                    || KNOWN_SECRETS.contains(legacyVault)) {
                p.add("elepay.vault.legacy-master-key must not use a test fixture or published secret");
            }
            if (KmsSecretProvider.isDiskFileSecret(legacyVault)) {
                p.add("elepay.vault.legacy-master-key must be provided via KMS/HSM, never a disk secret file path (" + legacyVault + ")");
            }
        }
        if (!env.getProperty("elepay.stage1.strict-kill-switch-enabled", Boolean.class, true)) {
            p.add("elepay.stage1.strict-kill-switch-enabled must be true in production");
        }
        String dormantModulesEnabled = env.getProperty(DormantModules.PROPERTY);
        if (dormantModulesEnabled == null || !"false".equalsIgnoreCase(dormantModulesEnabled.trim())) {
            p.add(DormantModules.PROPERTY
                    + " must be explicitly set to false in production (current value: '"
                    + dormantModulesEnabled + "')");
        }
        p.addAll(forwardedHeaderProblems(env));
        p.addAll(securityKeyProblems(env));
        String proxies = env.getProperty("elepay.security.trusted-proxies", "");
        if ("native".equalsIgnoreCase(env.getProperty("server.forward-headers-strategy", "")) && proxies.isBlank()) {
            p.add("elepay.security.trusted-proxies must be non-blank when server.forward-headers-strategy=native");
        }
        if (!proxies.isBlank()) {
            List<com.elepay.identity.CidrBlock> loopbackRanges = List.of(
                    com.elepay.identity.CidrBlock.parse("127.0.0.0/8"),
                    com.elepay.identity.CidrBlock.parse("::1/128")
            );
            for (String entry : proxies.split(",")) {
                String trimmed = entry.trim();
                if (trimmed.isEmpty()) continue;
                try {
                    com.elepay.identity.CidrBlock block = com.elepay.identity.CidrBlock.parse(trimmed);
                    boolean isWildcard = block.mask().bitCount() <= 1;
                    boolean overlapsLoopback = loopbackRanges.stream().anyMatch(block::overlaps);
                    if (isWildcard || overlapsLoopback) {
                        p.add("elepay.security.trusted-proxies must list only real ingress addresses, never loopback or the whole internet: " + trimmed);
                        break;
                    }
                } catch (IllegalArgumentException e) {
                    p.add("elepay.security.trusted-proxies contains an invalid CIDR/IP literal: " + trimmed);
                    break;
                }
            }
        }
        String authJwtSecret = env.getProperty("elepay.auth.jwt-signing-secret", "");
        if (!authJwtSecret.isBlank() && (authJwtSecret.length() < 32 || KNOWN_SECRETS.contains(authJwtSecret))) {
            p.add("elepay.auth.jwt-signing-secret must be at least 32 random characters and not a published value");
        }
        for (String secretProp : List.of(
                "elepay.security.signing-secret",
                "elepay.auth.jwt-signing-secret",
                "elepay.vault.master-key",
                "elepay.integrity.mac-key",
                "elepay.integrity.ed25519-private-key",
                "elepay.integrity.mldsa65-private-key",
                "elepay.ussd.generic.secret"
        )) {
            String val = env.getProperty(secretProp, "");
            if (KmsSecretProvider.isDiskFileSecret(val)) {
                p.add(secretProp + " must be provided via KMS/HSM, never a disk secret file path (" + val + ")");
            }
        }
        return p;
    }

    /** Settings that hold an address the platform sends money or customer messages to, beyond the networks. */
    static final List<String> PARTNER_URLS = List.of("elepay.custodian.h2h.base-url",
            "elepay.notifications.sms.api-url", "elepay.notifications.email.api-url");

    /**
     * Settings of every payment network ({@code elepay.rails.<name>.*}), found by shape and not by name, so a network
     * connected later is checked too. Environment variables ({@code ELEPAY_RAILS_<NAME>_BASE_URL}) count as well.
     */
    static List<String> railSettings(Environment env, String... endings) {
        java.util.Map<String, String> found = new java.util.TreeMap<>();
        if (env instanceof org.springframework.core.env.ConfigurableEnvironment configurable) {
            for (var source : configurable.getPropertySources()) {
                if (!(source instanceof org.springframework.core.env.EnumerablePropertySource<?> named)) continue;
                for (String name : named.getPropertyNames()) {
                    String plain = name.toLowerCase(java.util.Locale.ROOT).replaceAll("[^a-z0-9]", "");
                    // A callback or return address is ELEPAY's own, not somewhere money is sent.
                    if (!plain.startsWith("elepayrails") || plain.contains("callback") || plain.contains("return")) continue;
                    for (String ending : endings) {
                        if (plain.endsWith(ending)) found.putIfAbsent(plain, name);
                    }
                }
            }
        }
        return List.copyOf(found.values());
    }

    private static List<String> partnerUrlSettings(Environment env) {
        List<String> settings = new ArrayList<>(PARTNER_URLS);
        settings.addAll(railSettings(env, "url", "endpoint"));
        return settings;
    }

    /**
     * A partner's test system approves payments without moving money, so a production deployment pointed at one
     * would credit customers and merchants with money that does not exist.
     */
    static List<String> testEndpointProblems(Environment env) {
        List<String> p = new ArrayList<>();
        for (String property : railSettings(env, "sandboxenabled", "targetenvironment")) {
            if (property.startsWith("elepay.rails.sandbox.")) continue; // Checked on its own above.
            String value = env.getProperty(property, "").trim();
            if ("true".equalsIgnoreCase(value) || "sandbox".equalsIgnoreCase(value)) {
                p.add(property + " must select the network's live environment (current value: " + value + ")");
            }
        }
        String cardMode = env.getProperty("elepay.rails.card.mode", "live").trim();
        if (!cardMode.isEmpty() && !"live".equalsIgnoreCase(cardMode)) {
            p.add("elepay.rails.card.mode must be live (current value: " + cardMode + ")");
        }
        for (String property : partnerUrlSettings(env)) {
            String url = env.getProperty(property, "").trim();
            if (!url.isEmpty() && com.elepay.common.PartnerUrls.isTestHost(url)) {
                p.add(property + " points at a partner's test system: " + url);
            }
        }
        String publicUrl = env.getProperty("elepay.public-base-url", "").trim();
        java.net.URI uri = uri(publicUrl);
        if (uri == null || !"https".equalsIgnoreCase(uri.getScheme()) || uri.getHost() == null
                || "localhost".equalsIgnoreCase(uri.getHost()) || uri.getHost().startsWith("127.")) {
            p.add("elepay.public-base-url (ELEPAY_PUBLIC_BASE_URL) must be the platform's public https address: it is "
                    + "written into payment links, receipts and tap to pay tags");
        }
        return p;
    }

    /**
     * Each configured partner address must also be on the operator's allowlist. Two settings have to agree before
     * money or customer data goes anywhere, so one wrong or tampered address stops the platform from starting.
     */
    static List<String> partnerAllowlistProblems(Environment env) {
        Set<String> allowed = new java.util.HashSet<>();
        for (String host : env.getProperty("elepay.outbound.partner-egress.allowed-hosts", "").split(",")) {
            if (!host.isBlank()) allowed.add(host.trim().toLowerCase(java.util.Locale.ROOT));
        }
        List<String> p = new ArrayList<>();
        for (String property : partnerUrlSettings(env)) {
            String url = env.getProperty(property, "").trim();
            if (url.isEmpty()) continue; // An enabled connection refuses to start without its address.
            String host = com.elepay.common.PartnerUrls.host(url);
            if (host == null || !url.toLowerCase(java.util.Locale.ROOT).startsWith("https://")) {
                p.add(property + " must be an https address");
            } else if (!allowed.contains(host)) {
                p.add(property + " uses " + host + ", which is not listed in "
                        + "elepay.outbound.partner-egress.allowed-hosts (ELEPAY_PARTNER_EGRESS_HOSTS)");
            }
        }
        return p;
    }

    private static java.net.URI uri(String value) {
        try {
            return value.isEmpty() ? null : java.net.URI.create(value);
        } catch (IllegalArgumentException e) {
            return null;
        }
    }

    private static CustodyMode custodyMode(Environment env, List<String> problems) {
        try {
            return CustodyMode.parse(env.getProperty(PaymentCustody.PROPERTY));
        } catch (IllegalStateException e) {
            problems.add(e.getMessage());
            return CustodyMode.NON_CUSTODIAL;
        }
    }

    private static boolean has(Environment env, String key) {
        String v = env.getProperty(key);
        return v != null && !v.isBlank();
    }

    static boolean base64AtLeast(String value, int bytes) {
        try {
            return value != null && Base64.getDecoder().decode(value.trim()).length >= bytes;
        } catch (IllegalArgumentException e) {
            return false;
        }
    }

    static boolean isBase64Key(String value) {
        try {
            return value != null && Base64.getDecoder().decode(value.trim()).length == 32;
        } catch (IllegalArgumentException e) {
            return false;
        }
    }
}
