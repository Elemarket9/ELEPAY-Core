package com.elepay.common;

import java.util.Properties;
import org.postgresql.Driver;

/** Validate the connection policy with the same URL parser as the PostgreSQL driver. */
public final class PostgresTlsPolicy {
    private PostgresTlsPolicy() {}

    public static void requireVerified(String url, Properties defaults, String source) {
        Properties effective = url == null || !url.startsWith("jdbc:postgresql://")
                ? null : Driver.parseURL(url, defaults);
        if (effective == null || !"verify-full".equals(effective.getProperty("sslmode"))
                || !isDefault(effective, "sslfactory", "org.postgresql.ssl.LibPQFactory")
                || !isDefault(effective, "sslhostnameverifier", "org.postgresql.ssl.PGjdbcHostnameVerifier")
                || !"disable".equals(effective.getProperty("gssEncMode"))) {
            throw new IllegalStateException(source + " must use PostgreSQL verify-full TLS and default certificate and hostname verification");
        }
    }

    private static boolean isDefault(Properties p, String key, String expected) {
        String value = p.getProperty(key);
        return value == null || expected.equals(value);
    }
}
