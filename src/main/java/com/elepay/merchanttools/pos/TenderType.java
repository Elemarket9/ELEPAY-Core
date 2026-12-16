package com.elepay.merchanttools.pos;

public enum TenderType {
    CASH,
    MOMO,
    CARD,
    WALLET,
    GHQR,
    BANK_TRANSFER,
    /** Restaurant's own external mobile money merchant SIM — recorded on POS only; ELEPAY never touches funds. */
    EXTERNAL_MOMO,
    /** Restaurant's own external bank card terminal — recorded on POS only; ELEPAY never touches funds. */
    EXTERNAL_CARD,
    /** Restaurant's own third-party POS/payment terminal — recorded on POS only; ELEPAY never touches funds. */
    EXTERNAL_POS;

    /** True for externally settled non-cash tenders recorded for POS/Z-report tracking without ELEPAY rails. */
    public boolean isExternalRecorded() {
        return this == BANK_TRANSFER
                || this == EXTERNAL_MOMO
                || this == EXTERNAL_CARD
                || this == EXTERNAL_POS;
    }

    /** True for tenders recorded directly on POS without creating an ELEPAY Core checkout. */
    public boolean isDirectPosTender() {
        return this == CASH || isExternalRecorded();
    }

    /** True for tenders that collect funds through ELEPAY (checkout, rails, wallet): licensed deployments only. */
    public boolean requiresCustody() {
        return !isDirectPosTender();
    }

    /** True when the cashier must enter the processor's reference (mobile money transaction ID, card slip number...). */
    public boolean requiresReference() {
        return isExternalRecorded();
    }

    public String displayLabel() {
        return switch (this) {
            case CASH -> "Cash";
            case MOMO -> "ELEPAY mobile money";
            case CARD -> "ELEPAY Card";
            case WALLET -> "ELEPAY Wallet";
            case GHQR -> "ELEPAY GhQR";
            case BANK_TRANSFER -> "Bank transfer";
            case EXTERNAL_MOMO -> "Own mobile money";
            case EXTERNAL_CARD -> "External card";
            case EXTERNAL_POS -> "External POS";
        };
    }
}
