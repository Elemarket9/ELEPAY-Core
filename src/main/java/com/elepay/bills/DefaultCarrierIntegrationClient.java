package com.elepay.bills;

import org.springframework.stereotype.Component;

/** Unavailable until a deployment supplies a provider implementation. */
@Component
public class DefaultCarrierIntegrationClient implements CarrierIntegrationClient {

    @Override
    public boolean isConfigured(String code) {
        return false;
    }

    @Override
    public AirtimeDeliveryResponse deliverAirtime(String network, String phoneNumber, long amountPesewas, String internalReference) {
        if (!isConfigured(network)) {
            return new AirtimeDeliveryResponse("UNAVAILABLE", null, null, 0L,
                    "Carrier integration unconfigured for network: " + network);
        }
        return new AirtimeDeliveryResponse("UNAVAILABLE", null, null, 0L,
                "Live carrier connection not established");
    }

    @Override
    public BundleDeliveryResponse deliverBundle(String network, String productCode, String phoneNumber, long amountPesewas, String internalReference) {
        if (!isConfigured(network)) {
            return new BundleDeliveryResponse("UNAVAILABLE", null, null,
                    "Carrier integration unconfigured for network: " + network);
        }
        return new BundleDeliveryResponse("UNAVAILABLE", null, null,
                "Live carrier connection not established");
    }
}
