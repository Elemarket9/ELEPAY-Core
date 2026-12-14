package com.elepay.compliance;

import java.time.Duration;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.jdbc.core.simple.JdbcClient;

/** Registers the AML and structuring engines as beans so the money flows can use them (bug-hunt I1). */
@Configuration(proxyBeanMethods = false)
class ComplianceMonitoringConfig {

    @Bean
    AmlMonitoringService amlMonitoringService(
            JdbcClient db,
            @Value("${elepay.compliance.aml.dormancy-days:180}") long dormancyDays,
            @Value("${elepay.compliance.aml.dormancy-min-amount-pesewas:1000000}") long dormancyMinAmountPesewas,
            @Value("${elepay.compliance.aml.velocity-spike-multiplier:4}") int velocitySpikeMultiplier,
            @Value("${elepay.compliance.aml.rapid-movement-window-minutes:15}") long rapidMovementWindowMinutes,
            @Value("${elepay.compliance.aml.rapid-movement-ratio:0.80}") double rapidMovementRatio) {
        return new AmlMonitoringService(
                db,
                dormancyDays,
                dormancyMinAmountPesewas,
                velocitySpikeMultiplier,
                rapidMovementWindowMinutes,
                rapidMovementRatio);
    }

    @Bean
    StructuringDetectionService structuringDetectionService(
            JdbcClient db,
            @Value("${elepay.compliance.structuring.reporting-threshold-pesewas:2000000}") long reportingThresholdPesewas,
            @Value("${elepay.compliance.structuring.rolling-window-hours:24}") long rollingWindowHours,
            @Value("${elepay.compliance.structuring.smurf-ratio-min:0.70}") double smurfRatioMin,
            @Value("${elepay.compliance.structuring.smurf-ratio-max:0.99}") double smurfRatioMax,
            @Value("${elepay.compliance.structuring.min-txn-count:3}") int minTxnCount) {
        return new StructuringDetectionService(
                db,
                reportingThresholdPesewas,
                Duration.ofHours(rollingWindowHours > 0 ? rollingWindowHours : 24L),
                smurfRatioMin,
                smurfRatioMax,
                minTxnCount);
    }
}
