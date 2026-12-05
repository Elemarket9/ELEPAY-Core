package com.elepay.rails;

import java.util.Locale;
import org.springframework.boot.autoconfigure.condition.ConditionalOnExpression;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * Account name checks through GhIPSS name enquiry (interoperability gaps M-2 and B-3). Before this, no
 * {@link NameVerification} existed, so every payout went out "unverified". One switch covers every bank and,
 * for networks with a configured GhIPSS institution code, every mobile money wallet.
 */
@Configuration(proxyBeanMethods = false)
@ConditionalOnExpression("${elepay.rails.ghipss.enabled:false} and ${elepay.rails.ghipss.name-enquiry:true}")
class GhipssNameEnquiryConfig {

    @Bean
    NameVerification ghipssBankNameEnquiry(GhipssInstantPayRail ghipss) {
        return new NameVerification() {
            @Override public String rail() { return "bank"; }

            @Override public Result verify(String network, String account) {
                if (!GhipssInstantPayRail.isBankCode(network)) return Result.unavailable("ghipss_name_enquiry");
                return ghipss.nameEnquiry(network.trim().toUpperCase(Locale.ROOT), "BANK", account);
            }
        };
    }

    @Bean
    NameVerification ghipssWalletNameEnquiry(GhipssInstantPayRail ghipss) {
        return new NameVerification() {
            @Override public String rail() { return "momo"; }

            @Override public Result verify(String network, String account) {
                return ghipss.walletInstitution(network)
                        .map(code -> ghipss.nameEnquiry(code, "MOBILE_MONEY", account))
                        .orElseGet(() -> Result.unavailable("ghipss_name_enquiry"));
            }
        };
    }
}
