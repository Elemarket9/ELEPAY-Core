package com.elepay.security;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import javax.sql.DataSource;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.annotation.Profile;
import org.springframework.core.env.Environment;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;

/**
 * Zero trust transport and token-signing checks for production (FIX 7, FIX 8). Like {@link ProductionSafetyCheck}
 * it runs only in production and fails closed: a pod whose internal links trust the network never serves traffic.
 *
 * <ul>
 *   <li>PostgreSQL: {@code elepay.datasource.ssl-mode} must be {@code verify-full}, no JDBC URL may carry a weaker
 *       {@code sslmode} or a non-validating {@code sslfactory}, and the live connection must actually be encrypted
 *       ({@code pg_stat_ssl}).</li>
 *   <li>Redis: {@code spring.data.redis.ssl.enabled=true} and no plain {@code redis://} URL.</li>
 *   <li>Custodian Bank host-to-host (when enabled): mutual TLS material and a response signing secret.</li>
 *   <li>Native sign-in tokens: a configured asymmetric signing key (never a throwaway key) and an HS256
 *       transition window, if any, that closes within {@link #MAX_HS256_WINDOW}.</li>
 * </ul>
 */
@Component
@Profile("prod | (!test & !sandbox & !dev)")
public class ZeroTrustTransportCheck {

    static final String REQUIRED_SSL_MODE = "verify-full";
    static final Duration MAX_HS256_WINDOW = Duration.ofDays(7);
    static final List<String> JDBC_URL_PROPERTIES = List.of(
            "spring.datasource.url", "elepay.datasource.replica-url", "spring.flyway.url");

    /** Configuration-only checks; used by unit tests and when no database is wired. */
    public ZeroTrustTransportCheck(Environment env) {
        fail(problems(env));
    }

    /** Production boot: configuration checks plus proof that the live database session is encrypted. */
    @Autowired
    public ZeroTrustTransportCheck(Environment env, ObjectProvider<DataSource> dataSource) {
        List<String> problems = new ArrayList<>(problems(env));
        DataSource ds = dataSource.getIfAvailable();
        if (ds == null) {
            problems.add("No DataSource is available to verify the database connection is encrypted");
        } else {
            problems.addAll(liveDatabaseTlsProblems(ds));
        }
        fail(problems);
    }

    private static void fail(List<String> problems) {
        if (!problems.isEmpty()) {
            throw new IllegalStateException("Zero trust transport check failed:\n - " + String.join("\n - ", problems));
        }
    }

    public static List<String> problems(Environment env) {
        List<String> p = new ArrayList<>();
        p.addAll(databaseProblems(env));
        p.addAll(redisProblems(env));
        p.addAll(custodianProblems(env));
        p.addAll(nativeTokenProblems(env, Instant.now()));
        return p;
    }

    static List<String> databaseProblems(Environment env) {
        List<String> p = new ArrayList<>();
        String mode = env.getProperty("elepay.datasource.ssl-mode", "").trim();
        if (!REQUIRED_SSL_MODE.equalsIgnoreCase(mode)) {
            p.add("elepay.datasource.ssl-mode must be verify-full in production (ELEPAY_DB_SSL_MODE), got '"
                    + (mode.isEmpty() ? "<unset>" : mode) + "'");
        }
        for (String property : JDBC_URL_PROPERTIES) {
            String url = env.getProperty(property, "");
            if (url.isBlank()) {
                continue;
            }
            if ("spring.flyway.url".equals(property)) {
                try {
                    com.elepay.common.PostgresTlsPolicy.requireVerified(url, null, property);
                } catch (IllegalStateException e) {
                    p.add(e.getMessage());
                }
            }
            Map<String, String> params = jdbcParameters(url);
            String urlMode = params.get("sslmode");
            if (urlMode != null && !REQUIRED_SSL_MODE.equalsIgnoreCase(urlMode)) {
                p.add(property + " sets sslmode=" + urlMode + ", which overrides elepay.datasource.ssl-mode; "
                        + "use sslmode=verify-full");
            }
            if ("false".equalsIgnoreCase(params.getOrDefault("ssl", "true"))) {
                p.add(property + " sets ssl=false; the database link must be encrypted");
            }
            String factory = params.get("sslfactory");
            if (factory != null && !factory.isBlank()) {
                p.add(property + " sets sslfactory=" + factory + "; certificate validation must use the default "
                        + "factory with sslrootcert");
            }
            String hostnameVerifier = params.get("sslhostnameverifier");
            if (hostnameVerifier != null
                    && !"org.postgresql.ssl.PGjdbcHostnameVerifier".equals(hostnameVerifier)) {
                p.add(property + " must use PgJDBC's default TLS hostname verifier");
            }
        }
        return p;
    }

    /** Query parameters of a PgJDBC URL, keys lower-cased; the last occurrence wins as in the driver. */
    static Map<String, String> jdbcParameters(String url) {
        Map<String, String> out = new LinkedHashMap<>();
        int q = url.indexOf('?');
        if (q < 0) {
            return out;
        }
        for (String pair : url.substring(q + 1).split("&")) {
            if (pair.isBlank()) {
                continue;
            }
            int eq = pair.indexOf('=');
            String k = (eq < 0 ? pair : pair.substring(0, eq)).trim().toLowerCase(Locale.ROOT);
            String v = eq < 0 ? "" : java.net.URLDecoder.decode(pair.substring(eq + 1), java.nio.charset.StandardCharsets.UTF_8).trim();
            out.put(k, v);
        }
        return out;
    }

    static List<String> liveDatabaseTlsProblems(DataSource ds) {
        try {
            Boolean ssl = JdbcClient.create(ds)
                    .sql("SELECT ssl FROM pg_stat_ssl WHERE pid = pg_backend_pid()")
                    .query(Boolean.class).optional().orElse(Boolean.FALSE);
            return Boolean.TRUE.equals(ssl) ? List.of()
                    : List.of("The database connection is not encrypted (pg_stat_ssl.ssl = false); refusing to start");
        } catch (RuntimeException e) {
            return List.of("Could not verify the database connection is encrypted (" + e.getClass().getSimpleName()
                    + "); refusing to start");
        }
    }

    static List<String> redisProblems(Environment env) {
        List<String> p = new ArrayList<>();
        String url = env.getProperty("spring.data.redis.url", "").trim();
        boolean tlsUrl = url.toLowerCase(Locale.ROOT).startsWith("rediss://");
        if (!url.isEmpty() && !tlsUrl) {
            p.add("spring.data.redis.url must use rediss:// (TLS) in production");
        }
        if (!"true".equalsIgnoreCase(env.getProperty("spring.data.redis.ssl.enabled", "").trim())) {
            p.add("spring.data.redis.ssl.enabled must be true in production (ELEPAY_REDIS_SSL_ENABLED): Redis "
                    + "carries sessions and revocations and must not travel in clear text");
        }
        return p;
    }

    static List<String> custodianProblems(Environment env) {
        List<String> p = new ArrayList<>();
        if (!"true".equalsIgnoreCase(env.getProperty("elepay.custodian.h2h.enabled", "false").trim())) {
            return p;
        }
        String t = "elepay.custodian.h2h.tls.";
        if (env.getProperty(t + "key-store-path", "").isBlank()) {
            p.add(t + "key-store-path is required: the Custodian Bank link uses mutual TLS");
        }
        if (env.getProperty(t + "trust-store-path", "").isBlank()) {
            p.add(t + "trust-store-path is required: trust only the Custodian Bank's CA, not the JDK default store");
        }
        String secret = env.getProperty("elepay.custodian.h2h.response-signing-secret", "");
        if (secret.isBlank()) {
            p.add("elepay.custodian.h2h.response-signing-secret is required: bank responses must be authenticated");
        } else if (secret.length() < 32 || ProductionSafetyCheck.KNOWN_SECRETS.contains(secret)) {
            p.add("elepay.custodian.h2h.response-signing-secret must be at least 32 random characters and not a published value");
        }
        return p;
    }

    static List<String> nativeTokenProblems(Environment env, Instant now) {
        List<String> p = new ArrayList<>();
        String n = "elepay.auth.native-token.";
        String inline = env.getProperty(n + "signing-key", "");
        String path = env.getProperty(n + "signing-key-path", "");
        if (inline.isBlank() && path.isBlank()) {
            p.add(n + "signing-key (base64 PKCS#8) is required: native sign-in tokens are never signed with a "
                    + "throwaway key in production");
        }
        if (!path.isBlank() && KmsSecretProvider.isDiskFileSecret(path)) {
            p.add(n + "signing-key-path must be a secrets-manager mount such as /run/secrets/<name>, not a key file "
                    + "on disk (" + path + ")");
        }
        String window = env.getProperty(n + "hs256-accept-until", "").trim();
        // The same words NativeTokenKeyRing.parseWindow reads as a closed window.
        if (!window.isEmpty() && !java.util.Set.of("off", "none", "false").contains(window.toLowerCase(java.util.Locale.ROOT))) {
            try {
                Instant until = Instant.parse(window);
                if (until.isAfter(now.plus(MAX_HS256_WINDOW))) {
                    p.add(n + "hs256-accept-until must close within " + MAX_HS256_WINDOW.toDays()
                            + " days; legacy shared-secret tokens are a transition aid only");
                }
            } catch (RuntimeException e) {
                p.add(n + "hs256-accept-until must be an ISO-8601 instant or off");
            }
        }
        return p;
    }
}
