package com.elepay.security;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.sql.SQLException;
import javax.sql.DataSource;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.tomcat.autoconfigure.TomcatServerProperties;
import org.springframework.mock.env.MockEnvironment;
import org.springframework.jdbc.datasource.AbstractDataSource;

/** Audit findings 6.1 (database role) and 6.3 (forwarded headers) in {@link ProductionSafetyCheck}. */
class ProductionSafetyCheckWeek1Test {

    private static MockEnvironment safe() {
        return new ProductionSafetyCheckTest().safe();
    }

    private static final ProductionSafetyCheck.DatabaseRole APP_ROLE =
            new ProductionSafetyCheck.DatabaseRole("elepay_app", false, false, false, 0, false);

    // ---- 6.3 forwarded headers ---------------------------------------------------------------------------

    @Test
    void cidrInternalProxiesMirroringTrustedProxiesIsAccepted() {
        var env = safe()
                .withProperty("elepay.security.trusted-proxies", "172.30.240.1/32,10.20.0.0/16")
                .withProperty("server.tomcat.remoteip.internal-proxies", "172.30.240.1/32,10.20.0.0/16");
        assertThat(ProductionSafetyCheck.forwardedHeaderProblems(env)).isEmpty();
        assertThat(ProductionSafetyCheck.problems(env)).isEmpty();
    }

    @Test
    void cidrInternalProxiesBroaderThanTrustedProxiesAreRefused() {
        var env = safe()
                .withProperty("elepay.security.trusted-proxies", "10.20.0.0/16")
                .withProperty("server.tomcat.remoteip.internal-proxies", "10.0.0.0/8");
        assertThat(ProductionSafetyCheck.forwardedHeaderProblems(env))
                .singleElement().asString().contains("not trusted: 10.0.0.0/8");
    }

    @Test
    void cidrInternalProxiesMissingATrustedEdgeHostAreRefused() {
        var env = safe()
                .withProperty("elepay.security.trusted-proxies", "172.30.240.1/32,172.30.240.2/32")
                .withProperty("server.tomcat.remoteip.internal-proxies", "172.30.240.1/32");
        assertThat(ProductionSafetyCheck.forwardedHeaderProblems(env))
                .singleElement().asString().contains("does not include 172.30.240.2");
    }

    @Test
    void aBareAddressWithoutSlashIsRefusedBecauseTomcatReadsItAsARegex() {
        var env = safe()
                .withProperty("elepay.security.trusted-proxies", "172.30.240.1")
                .withProperty("server.tomcat.remoteip.internal-proxies", "172.30.240.1");
        assertThat(ProductionSafetyCheck.forwardedHeaderProblems(env))
                .singleElement().asString().contains("write single hosts as /32");
    }

    @Test
    void withinComparesCidrBlocks() {
        var slash8 = com.elepay.identity.CidrBlock.parse("10.0.0.0/8");
        var slash16 = com.elepay.identity.CidrBlock.parse("10.20.0.0/16");
        assertThat(ProductionSafetyCheck.within(slash16, slash8)).isTrue();
        assertThat(ProductionSafetyCheck.within(slash8, slash16)).isFalse();
        assertThat(ProductionSafetyCheck.within(com.elepay.identity.CidrBlock.parse("::1/128"), slash8)).isFalse();
    }

    @Test
    void regexInternalProxiesMirroringTrustedProxiesIsAccepted() {
        var env = safe()
                .withProperty("elepay.security.trusted-proxies", "172.30.240.1,10.20.0.0/16")
                .withProperty("server.tomcat.remoteip.internal-proxies", "172\\.30\\.240\\.1|10\\.20\\.\\d{1,3}\\.\\d{1,3}");
        assertThat(ProductionSafetyCheck.forwardedHeaderProblems(env)).isEmpty();
        assertThat(ProductionSafetyCheck.problems(env)).isEmpty();
    }

    @Test
    void nativeWithBlankInternalProxiesIsRefused() {
        var env = safe().withProperty("server.tomcat.remoteip.internal-proxies", "  ");
        assertThat(ProductionSafetyCheck.forwardedHeaderProblems(env))
                .singleElement().asString().contains("must be set");
        assertThatThrownBy(() -> new ProductionSafetyCheck(env))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("internal-proxies");
    }

    @Test
    void nativeWithInternalProxiesUnsetIsRefused() {
        var env = new MockEnvironment()
                .withProperty("server.forward-headers-strategy", "native")
                .withProperty("elepay.security.trusted-proxies", "10.0.0.0/8");
        assertThat(ProductionSafetyCheck.forwardedHeaderProblems(env)).hasSize(1);
    }

    @Test
    void tomcatsBuiltInDefaultRegexIsRefused() {
        String tomcatDefault = new TomcatServerProperties().getRemoteip().getInternalProxies();
        assertThat(tomcatDefault).isNotBlank();
        var env = safe()
                .withProperty("elepay.security.trusted-proxies", "172.30.240.1")
                .withProperty("server.tomcat.remoteip.internal-proxies", tomcatDefault);
        assertThat(tomcatDefault).contains("192.168.0.0/16");
        assertThat(ProductionSafetyCheck.forwardedHeaderProblems(env))
                .anySatisfy(p -> assertThat(p).contains("Tomcat default or too broad").contains("192.168.0.0/16"));
    }

    @Test
    void aMatchEverythingRegexIsRefusedIncludingPublicAddresses() {
        var env = safe().withProperty("server.tomcat.remoteip.internal-proxies", ".*");
        assertThat(ProductionSafetyCheck.forwardedHeaderProblems(env))
                .singleElement().asString().contains("8.8.8.8").contains("127.0.0.1");
    }

    @Test
    void aRegexThatMissesATrustedEdgeHostIsRefused() {
        var env = safe()
                .withProperty("elepay.security.trusted-proxies", "172.30.240.1")
                .withProperty("server.tomcat.remoteip.internal-proxies", "172\\.30\\.240\\.2");
        assertThat(ProductionSafetyCheck.forwardedHeaderProblems(env))
                .singleElement().asString().contains("does not match 172.30.240.1");
    }

    @Test
    void anInvalidRegexIsRefused() {
        var env = safe().withProperty("server.tomcat.remoteip.internal-proxies", "10\\.(");
        assertThat(ProductionSafetyCheck.forwardedHeaderProblems(env))
                .singleElement().asString().contains("not a valid regular expression");
    }

    @Test
    void strategyNoneDoesNotNeedInternalProxies() {
        var env = new MockEnvironment().withProperty("server.forward-headers-strategy", "none");
        assertThat(ProductionSafetyCheck.forwardedHeaderProblems(env)).isEmpty();
    }

    // ---- 6.1 database role -------------------------------------------------------------------------------

    @Test
    void theLeastPrivilegeAppRoleIsAccepted() {
        assertThat(ProductionSafetyCheck.databaseRoleProblems(APP_ROLE)).isEmpty();
    }

    @Test
    void aSuperuserRoleIsRefused() {
        var superuser = new ProductionSafetyCheck.DatabaseRole("elepay", true, true, true, 120, false);
        assertThat(ProductionSafetyCheck.databaseRoleProblems(superuser))
                .anySatisfy(p -> assertThat(p).contains("is a superuser").contains("rolsuper"))
                .anySatisfy(p -> assertThat(p).contains("CREATEROLE"))
                .anySatisfy(p -> assertThat(p).contains("BYPASSRLS"))
                .anySatisfy(p -> assertThat(p).contains("owns 120 relation"));
    }

    @Test
    void membershipInTheOwnerRoleIsRefused() {
        var member = new ProductionSafetyCheck.DatabaseRole("elepay_app", false, false, false, 0, true);
        assertThat(ProductionSafetyCheck.databaseRoleProblems(member))
                .singleElement().asString().contains("member of elepay_owner");
    }

    @Test
    void bootFailsClosedWhenTheRoleCannotBeQueried() {
        DataSource broken = new AbstractDataSource() {
            @Override public java.sql.Connection getConnection() throws SQLException {
                throw new SQLException("connection refused");
            }
            @Override public java.sql.Connection getConnection(String u, String p) throws SQLException {
                return getConnection();
            }
        };
        assertThat(ProductionSafetyCheck.databaseRoleProblems(broken))
                .singleElement().asString().contains("Could not verify");
        assertThatThrownBy(() -> new ProductionSafetyCheck(safe(), provider(broken)))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("Could not verify the database role");
    }

    @Test
    void bootFailsWhenNoDataSourceIsAvailable() {
        assertThatThrownBy(() -> new ProductionSafetyCheck(safe(), provider(null)))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("No DataSource");
    }

    @Test
    void configurationOnlyConstructorStillWorksForSafeConfig() {
        assertThatCode(() -> new ProductionSafetyCheck(safe())).doesNotThrowAnyException();
    }

    @Test
    void applicationProdPropertiesWireTheWeek1Settings() throws Exception {
        var env = new org.springframework.core.env.StandardEnvironment();
        env.getPropertySources().addFirst(new org.springframework.core.io.support.ResourcePropertySource(
                new org.springframework.core.io.ClassPathResource("application-prod.properties")));
        assertThat(env.getProperty("elepay.flyway.mode")).isEqualTo("validate");
        assertThat(env.getProperty("spring.flyway.init-sqls")).isEqualTo("SET elepay.least_privilege = 'true'");
        assertThat(env.getProperty("server.forward-headers-strategy")).isEqualTo("native");
        // With neither variable set it resolves to blank, which the safety check refuses.
        assertThat(env.getProperty("server.tomcat.remoteip.internal-proxies")).isEmpty();
        assertThat(ProductionSafetyCheck.forwardedHeaderProblems(env)).hasSize(1);
        // By default it mirrors ELEPAY_TRUSTED_PROXIES.
        env.getPropertySources().addFirst(new org.springframework.core.env.MapPropertySource("vars",
                java.util.Map.of("ELEPAY_TRUSTED_PROXIES", "172.30.240.1/32",
                        "elepay.security.trusted-proxies", "172.30.240.1/32")));
        assertThat(env.getProperty("server.tomcat.remoteip.internal-proxies")).isEqualTo("172.30.240.1/32");
        assertThat(ProductionSafetyCheck.forwardedHeaderProblems(env)).isEmpty();
    }

    @SuppressWarnings("unchecked")
    private static ObjectProvider<DataSource> provider(DataSource ds) {
        return new ObjectProvider<>() {
            @Override public DataSource getObject() { return ds; }
            @Override public DataSource getObject(Object... args) { return ds; }
            @Override public DataSource getIfAvailable() { return ds; }
            @Override public DataSource getIfUnique() { return ds; }
        };
    }
}
