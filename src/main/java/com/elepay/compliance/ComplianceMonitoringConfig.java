package com.elepay.compliance;

import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.jdbc.core.simple.JdbcClient;

/**
 * Registers the AML and structuring engines as beans so the money flows can use them (bug-hunt I1). Their
 * thresholds are console settings (Settings → AML monitoring / AML structuring), applied through the engines'
 * platform-settings setter, not environment variables.
 */
@Configuration(proxyBeanMethods = false)
class ComplianceMonitoringConfig {

    @Bean
    AmlMonitoringService amlMonitoringService(JdbcClient db) {
        return new AmlMonitoringService(db);
    }

    @Bean
    StructuringDetectionService structuringDetectionService(JdbcClient db) {
        return new StructuringDetectionService(db);
    }
}
