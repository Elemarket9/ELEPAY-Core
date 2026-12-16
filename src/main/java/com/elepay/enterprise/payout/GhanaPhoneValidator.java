package com.elepay.enterprise.payout;

import com.elepay.common.ApiException;

import java.util.Set;

/**
 * Validates and normalizes Ghana mobile subscriber numbers to canonical E.164 format (+233...).
 * Normalizes Ghana mobile numbers independently of the payment network.
 */
public final class GhanaPhoneValidator {


    public record NormalizedPhone(
            String canonicalE164,
            String network,
            String nationalDigits
    ) {}

    private GhanaPhoneValidator() {}

    /**
     * Normalizes and validates a Ghana phone number into canonical E.164 (+233XXXXXXXXX).
     *
     * @param rawPhone raw input phone string
     * @return NormalizedPhone containing canonical format and identified network
     */
    public static NormalizedPhone validateAndNormalize(String rawPhone) {
        if (rawPhone == null || rawPhone.isBlank()) {
            throw ApiException.badRequest("invalid_phone", "Phone number is required");
        }

        String digits = rawPhone.replaceAll("[^0-9]", "");

        // Format 1: 0XXXXXXXXX (10 digits)
        if (digits.startsWith("0") && digits.length() == 10) {
            digits = "233" + digits.substring(1);
        }

        // Format 2: 233XXXXXXXXX (12 digits)
        if (!digits.matches("233[1-9][0-9]{8}")) {
            throw ApiException.badRequest("invalid_phone",
                    "Invalid Ghana phone number. Expected formats: +233XXXXXXXXX, 024XXXXXXX, or 233XXXXXXXXX");
        }

        String nationalDigits = digits.substring(3); // 9 digits
        String prefix = nationalDigits.substring(0, 2);

        // A portable phone number does not identify its current network.
        String network = "unknown";
        if (!Set.of("24", "54", "55", "59", "25", "20", "50", "27", "57", "26", "56").contains(prefix))
            throw ApiException.badRequest("invalid_phone", "Unrecognized Ghana mobile prefix");

        String canonicalE164 = "+" + digits;
        return new NormalizedPhone(canonicalE164, network, nationalDigits);
    }
}
