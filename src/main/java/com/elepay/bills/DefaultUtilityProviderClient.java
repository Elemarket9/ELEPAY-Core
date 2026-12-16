package com.elepay.bills;

import java.math.BigDecimal;
import org.springframework.stereotype.Component;

/** Unavailable until a deployment supplies a provider implementation. */
@Component
public class DefaultUtilityProviderClient implements UtilityProviderClient {

    @Override
    public boolean isConfigured(String code) {
        return false;
    }

    @Override
    public UtilityVerificationResponse verifyAccount(String provider, String accountNumber) {
        if (!isConfigured(provider)) {
            return new UtilityVerificationResponse("UNAVAILABLE", provider, accountNumber, null, 0L, false,
                    "Provider gateway unconfigured: " + provider);
        }
        // When configured with live endpoint, real HTTP request to provider gateway would be made here.
        return new UtilityVerificationResponse("UNAVAILABLE", provider, accountNumber, null, 0L, false,
                "Live provider connection not established");
    }

    @Override
    public PrepaidPurchaseResponse purchasePrepaid(String provider, String meterNumber, long amountPesewas) {
        if (!isConfigured(provider)) {
            return new PrepaidPurchaseResponse("UNAVAILABLE", null, null, BigDecimal.ZERO,
                    "Provider gateway unconfigured: " + provider);
        }
        return new PrepaidPurchaseResponse("UNAVAILABLE", null, null, BigDecimal.ZERO,
                "Live provider connection not established");
    }

    @Override
    public PostpaidPaymentResponse payPostpaid(String provider, String accountNumber, long amountPesewas) {
        if (!isConfigured(provider)) {
            return new PostpaidPaymentResponse("UNAVAILABLE", null, null, null,
                    "Provider gateway unconfigured: " + provider);
        }
        return new PostpaidPaymentResponse("UNAVAILABLE", null, null, null,
                "Live provider connection not established");
    }
}
