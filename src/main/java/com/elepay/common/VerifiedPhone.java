package com.elepay.common;

import java.util.Optional;

/** The phone that proves a signed-in person is who they say they are. Asked in bean order; the first answer is used. */
public interface VerifiedPhone {
    /** {@code walletPayment}: the money leaves the person's own wallet, rather than a business they act for. */
    Optional<String> verifiedPhone(String subject, boolean walletPayment);
}
