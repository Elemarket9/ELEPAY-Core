package com.elepay.security;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.elepay.PostgresTestBase;
import javax.sql.DataSource;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.ApplicationContext;
import org.springframework.core.env.Environment;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.mock.env.MockEnvironment;

/**
 * FIX 7 against a real PostgreSQL: the production boot check refuses a database session that is not encrypted
 * and refuses this (development) configuration's prefer / plain-Redis settings, while staying inactive in tests.
 */
class ZeroTrustTransportIT extends PostgresTestBase {

    @Autowired ApplicationContext context;
    @Autowired Environment env;
    @Autowired DataSource dataSource;

    @Test
    void inactiveOutsideProductionButWouldRefuseThisDevelopmentConfiguration() {
        assertThat(context.getBeanProvider(ZeroTrustTransportCheck.class).getIfAvailable()).isNull();
        assertThat(ZeroTrustTransportCheck.problems(env))
                .anyMatch(p -> p.contains("elepay.datasource.ssl-mode must be verify-full"))
                .anyMatch(p -> p.contains("spring.data.redis.ssl.enabled must be true"));
        assertThatThrownBy(() -> new ZeroTrustTransportCheck(env, provider(dataSource)))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("verify-full");
    }

    @Test
    void productionBootRefusesAnUnencryptedDatabaseSession() {
        MockEnvironment prod = ZeroTrustTransportCheckTest.safe();
        assertThat(ZeroTrustTransportCheck.problems(prod)).isEmpty();

        DriverManagerDataSource plain = new DriverManagerDataSource(
                withSslDisabled(env.getProperty("spring.datasource.url")),
                env.getProperty("spring.datasource.username"), env.getProperty("spring.datasource.password"));
        assertThat(JdbcClient.create(plain).sql("SELECT ssl FROM pg_stat_ssl WHERE pid = pg_backend_pid()")
                .query(Boolean.class).single()).isFalse();
        assertThatThrownBy(() -> new ZeroTrustTransportCheck(prod, provider(plain)))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("not encrypted");

        assertThatThrownBy(() -> new ZeroTrustTransportCheck(prod, provider(null)))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("No DataSource");
    }

    private static String withSslDisabled(String url) {
        return url + (url.contains("?") ? "&" : "?") + "sslmode=disable";
    }

    private ObjectProvider<DataSource> provider(DataSource ds) {
        return new ObjectProvider<>() {
            @Override
            public DataSource getObject(Object... args) {
                return ds;
            }

            @Override
            public DataSource getIfAvailable() {
                return ds;
            }

            @Override
            public DataSource getIfUnique() {
                return ds;
            }

            @Override
            public DataSource getObject() {
                return ds;
            }
        };
    }
}
