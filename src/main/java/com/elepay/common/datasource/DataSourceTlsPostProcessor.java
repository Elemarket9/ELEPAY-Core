package com.elepay.common.datasource;

import com.elepay.common.PostgresTlsPolicy;
import com.elepay.common.RuntimeMode;
import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import org.springframework.beans.factory.config.BeanPostProcessor;
import org.springframework.context.EnvironmentAware;
import org.springframework.core.env.Environment;
import org.springframework.stereotype.Component;

/**
 * Applies {@code elepay.datasource.ssl-mode} and {@code elepay.datasource.ssl-root-cert} to every Hikari pool in the
 * context, including Spring Boot's default pool (the read/write split pools get them from
 * {@link ReadWriteDataSourceConfig}). The JDBC URL still wins over these driver properties in PgJDBC, which is why
 * {@code com.elepay.security.ZeroTrustTransportCheck} also rejects a weaker {@code sslmode} in the URL in production.
 */
@Component
class DataSourceTlsPostProcessor implements BeanPostProcessor, EnvironmentAware {

    private Environment env;

    @Override
    public void setEnvironment(Environment environment) {
        this.env = environment;
    }

    @Override
    public Object postProcessAfterInitialization(Object bean, String beanName) {
        if (bean instanceof HikariDataSource hikari && env != null) {
            if (!hikari.isRunning()) {
                apply(hikari, env.getProperty("elepay.datasource.ssl-mode", ""),
                        env.getProperty("elepay.datasource.ssl-root-cert", ""));
            }
            if (RuntimeMode.isProduction(env)) requireVerified(hikari);
        }
        return bean;
    }

    static void requireVerified(HikariConfig hikari) {
        if (hikari.getDataSource() != null || hikari.getDataSourceClassName() != null
                || hikari.getDataSourceJNDI() != null) {
            throw new IllegalStateException("Production pools must expose a PostgreSQL JDBC URL for TLS validation");
        }
        PostgresTlsPolicy.requireVerified(hikari.getJdbcUrl(), hikari.getDataSourceProperties(), "Production pool");
    }

    static void apply(HikariConfig hikari, String sslMode, String sslRootCert) {
        try {
            if ("verify-full".equals(sslMode) && !hikari.getDataSourceProperties().containsKey("gssEncMode")) {
                hikari.addDataSourceProperty("gssEncMode", "disable");
            }
            if (sslMode != null && !sslMode.isBlank() && !"disable".equalsIgnoreCase(sslMode.trim())
                    && !hikari.getDataSourceProperties().containsKey("sslmode")) {
                hikari.addDataSourceProperty("sslmode", sslMode.trim());
            }
            if (sslRootCert != null && !sslRootCert.isBlank()
                    && !hikari.getDataSourceProperties().containsKey("sslrootcert")) {
                hikari.addDataSourceProperty("sslrootcert", sslRootCert.trim());
            }
        } catch (IllegalStateException sealed) {
            // Pool already started (configuration sealed): nothing to change; the production check still verifies
            // the live connection is encrypted.
        }
    }
}
