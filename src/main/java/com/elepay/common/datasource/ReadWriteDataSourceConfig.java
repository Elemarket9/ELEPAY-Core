package com.elepay.common.datasource;

import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import io.micrometer.core.instrument.MeterRegistry;
import java.time.Duration;
import javax.sql.DataSource;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Primary;
import org.springframework.jdbc.datasource.LazyConnectionDataSourceProxy;

/**
 * PostgreSQL High Availability Connection Pooling, Read/Write Split &amp; Cell-Aware Routing
 * (Stage 3B + Stage 4 Shared Foundation).
 *
 * <p>When {@code elepay.datasource.read-write-split.enabled=true}:
 * <ul>
 *   <li>Creates a single HikariCP pool if {@code elepay.datasource.replica-url} is absent, blank,
 *       or identical to {@code spring.datasource.url} (never opening a duplicate idle pool).</li>
 *   <li>Wraps {@link CellAwareRoutingDataSource} in {@link LazyConnectionDataSourceProxy} as the
 *       {@code @Primary DataSource} so {@code @Transactional(readOnly = true)} is evaluated before
 *       acquiring a JDBC connection.</li>
 *   <li>Applies PostgreSQL JDBC batch/prepared-statement tuning ({@code reWriteBatchedInserts=true},
 *       {@code prepareThreshold=3}).</li>
 *   <li>Applies {@code elepay.datasource.ssl-mode} / {@code ssl-root-cert} (default {@code prefer} for development;
 *       production requires {@code verify-full}, enforced by {@code ZeroTrustTransportCheck}).</li>
 * </ul>
 */
@Configuration
public class ReadWriteDataSourceConfig {

    private static final Logger log = LoggerFactory.getLogger(ReadWriteDataSourceConfig.class);

    @Bean
    public ReplicaHealthTracker replicaHealthTracker(
            @Value("${elepay.datasource.replica.max-lag-ms:${elepay.datasource.replica-max-lag-ms:2000}}") long maxLagMs,
            @Value("${elepay.datasource.replica.cooldown-ms:15000}") long cooldownMs) {
        return new ReplicaHealthTracker(maxLagMs, Duration.ofMillis(cooldownMs));
    }

    @Bean
    @ConditionalOnProperty(name = "elepay.datasource.read-write-split.enabled", havingValue = "true")
    public CellAwareRoutingDataSource cellAwareRoutingDataSource(
            @Value("${spring.datasource.url}") String primaryUrl,
            @Value("${elepay.datasource.replica-url:}") String replicaUrl,
            @Value("${spring.datasource.username:elepay}") String username,
            @Value("${spring.datasource.password:}") String password,
            @Value("${spring.datasource.hikari.maximum-pool-size:50}") int maxPoolSize,
            @Value("${spring.datasource.hikari.minimum-idle:10}") int minIdle,
            @Value("${spring.datasource.hikari.leak-detection-threshold:60000}") long leakThreshold,
            @Value("${spring.datasource.hikari.idle-timeout:300000}") long idleTimeout,
            @Value("${spring.datasource.hikari.connection-timeout:20000}") long connectionTimeout,
            @Value("${spring.datasource.hikari.max-lifetime:1800000}") long maxLifetime,
            @Value("${elepay.datasource.pgbouncer.transaction-pooling:false}") boolean pgBouncerTxMode,
            @Value("${elepay.datasource.ssl-mode:prefer}") String sslMode,
            @Value("${elepay.datasource.ssl-root-cert:}") String sslRootCert,
            ReplicaHealthTracker replicaHealthTracker,
            ObjectProvider<MeterRegistry> meterRegistryProvider,
            org.springframework.core.env.Environment environment) {
        boolean production = com.elepay.common.RuntimeMode.isProduction(environment);

        HikariDataSource primaryDs = tlsPool(buildHikariConfig(
                "ElepayPrimaryPool", primaryUrl, username, password, maxPoolSize, minIdle, leakThreshold, false,
                pgBouncerTxMode, sslMode, idleTimeout, connectionTimeout, maxLifetime), sslMode, sslRootCert, production);

        HikariDataSource replicaDs = null;
        if (isDistinctReplicaUrl(primaryUrl, replicaUrl)) {
            replicaDs = tlsPool(buildHikariConfig(
                    "ElepayReplicaPool", replicaUrl.trim(), username, password, maxPoolSize, minIdle, leakThreshold, true,
                    pgBouncerTxMode, sslMode, idleTimeout, connectionTimeout, maxLifetime), sslMode, sslRootCert, production);
            log.info("Configured CellAwareRoutingDataSource with distinct primary and read-replica pools for {}",
                    CellDataSourceKey.DEFAULT_CELL_ID);
        } else {
            log.info("Replica URL absent or identical to primary URL; running CellAwareRoutingDataSource in safe single-pool mode for {}",
                    CellDataSourceKey.DEFAULT_CELL_ID);
        }

        CellAwareRoutingDataSource routingDataSource =
                new CellAwareRoutingDataSource(replicaHealthTracker, meterRegistryProvider.getIfAvailable());
        routingDataSource.registerCell(CellDataSourceKey.DEFAULT_CELL_ID, primaryDs, replicaDs);
        routingDataSource.setDefaultTargetDataSource(primaryDs);
        routingDataSource.afterPropertiesSet();
        return routingDataSource;
    }

    @Bean
    @Primary
    @ConditionalOnProperty(name = "elepay.datasource.read-write-split.enabled", havingValue = "true")
    public DataSource routingDataSource(CellAwareRoutingDataSource cellAwareRoutingDataSource) {
        return new LazyConnectionDataSourceProxy(cellAwareRoutingDataSource);
    }

    private static HikariDataSource tlsPool(HikariConfig config, String sslMode, String sslRootCert, boolean production) {
        DataSourceTlsPostProcessor.apply(config, sslMode, sslRootCert);
        if (production) DataSourceTlsPostProcessor.requireVerified(config);
        return new HikariDataSource(config);
    }

    static boolean isDistinctReplicaUrl(String primaryUrl, String replicaUrl) {
        if (replicaUrl == null || replicaUrl.isBlank()) {
            return false;
        }
        if (primaryUrl == null || primaryUrl.isBlank()) {
            return true;
        }
        return !replicaUrl.trim().equals(primaryUrl.trim());
    }

    public static HikariDataSource createHikariDataSource(
            String poolName, String jdbcUrl, String user, String pass,
            int maxPool, int minIdle, long leakThreshold, boolean readOnly) {
        return createHikariDataSource(
                poolName, jdbcUrl, user, pass, maxPool, minIdle, leakThreshold, readOnly, false, "prefer");
    }

    public static HikariDataSource createHikariDataSource(
            String poolName, String jdbcUrl, String user, String pass,
            int maxPool, int minIdle, long leakThreshold, boolean readOnly,
            boolean pgBouncerTxMode, String sslMode) {
        return createHikariDataSource(
                poolName, jdbcUrl, user, pass, maxPool, minIdle, leakThreshold, readOnly,
                pgBouncerTxMode, sslMode, 300_000L, 20_000L, 1_800_000L);
    }

    public static HikariDataSource createHikariDataSource(
            String poolName, String jdbcUrl, String user, String pass,
            int maxPool, int minIdle, long leakThreshold, boolean readOnly,
            boolean pgBouncerTxMode, String sslMode,
            long idleTimeout, long connectionTimeout, long maxLifetime) {

        HikariConfig config = buildHikariConfig(
                poolName, jdbcUrl, user, pass, maxPool, minIdle, leakThreshold, readOnly,
                pgBouncerTxMode, sslMode, idleTimeout, connectionTimeout, maxLifetime);
        return new HikariDataSource(config);
    }

    static HikariConfig buildHikariConfig(
            String poolName, String jdbcUrl, String user, String pass,
            int maxPool, int minIdle, long leakThreshold, boolean readOnly) {
        return buildHikariConfig(
                poolName, jdbcUrl, user, pass, maxPool, minIdle, leakThreshold, readOnly, false, "prefer");
    }

    static HikariConfig buildHikariConfig(
            String poolName, String jdbcUrl, String user, String pass,
            int maxPool, int minIdle, long leakThreshold, boolean readOnly,
            boolean pgBouncerTxMode, String sslMode) {
        return buildHikariConfig(
                poolName, jdbcUrl, user, pass, maxPool, minIdle, leakThreshold, readOnly,
                pgBouncerTxMode, sslMode, 300_000L, 20_000L, 1_800_000L);
    }

    static HikariConfig buildHikariConfig(
            String poolName, String jdbcUrl, String user, String pass,
            int maxPool, int minIdle, long leakThreshold, boolean readOnly,
            boolean pgBouncerTxMode, String sslMode,
            long idleTimeout, long connectionTimeout, long maxLifetime) {

        HikariConfig config = new HikariConfig();
        config.setPoolName(poolName);
        config.setJdbcUrl(jdbcUrl);
        config.setUsername(user);
        config.setPassword(pass);
        config.setMaximumPoolSize(maxPool);
        config.setMinimumIdle(minIdle);
        config.setIdleTimeout(Math.max(10_000L, idleTimeout));
        config.setConnectionTimeout(Math.max(1_000L, connectionTimeout));
        config.setMaxLifetime(Math.max(30_000L, maxLifetime));
        config.setLeakDetectionThreshold(leakThreshold);
        config.setReadOnly(readOnly);
        PgBouncerConnectionPoolManager.applyPgBouncerAndTlsProperties(config, pgBouncerTxMode, sslMode);

        return config;
    }
}
