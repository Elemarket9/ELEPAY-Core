package com.elepay.merchanttools.pos;

import com.elepay.common.ApiException;
import com.elepay.identity.KillSwitchService;
import java.util.ArrayList;
import java.util.List;
import org.springframework.stereotype.Component;

/**
 * Which payment methods a till may take, driven by admin switches in the Ops dashboard.
 *
 * <ul>
 *   <li>Cash is always allowed.</li>
 *   <li>{@link KillSwitchService#POS_RECORDED_TENDERS}: payments the restaurant receives directly (own MoMo number,
 *       own card machine or POS, bank transfer) that are only recorded at the till.</li>
 *   <li>{@link KillSwitchService#POS_ELEPAY_TENDERS}: payments ELEPAY processes (MoMo push, GhQR, card, tap-to-pay,
 *       wallet). These need a payments licence.</li>
 * </ul>
 * Switches stop new payments only; a payment already in flight can still be confirmed or cancelled.
 */
@Component
public class PosTenderPolicy {
    private final KillSwitchService switches;

    public PosTenderPolicy(KillSwitchService switches) {
        this.switches = switches;
    }

    public record AvailableTenders(List<TenderType> tenders, boolean elepayPayments, boolean recordedPayments) {}

    public static boolean isElepayProcessed(TenderType type) {
        return type != TenderType.CASH && !type.isExternalRecorded();
    }

    public boolean elepayPaymentsEnabled() {
        return switches.isModuleEnabled(KillSwitchService.POS_ELEPAY_TENDERS);
    }

    public boolean recordedPaymentsEnabled() {
        return switches.isModuleEnabled(KillSwitchService.POS_RECORDED_TENDERS);
    }

    public boolean allowed(TenderType type) {
        if (type == null) return false;
        if (type == TenderType.CASH) return true;
        return type.isExternalRecorded() ? recordedPaymentsEnabled() : elepayPaymentsEnabled();
    }

    /** Refuses a new payment of a switched-off type with a clear message for the cashier. */
    public void require(TenderType type) {
        if (type == null || allowed(type)) return;
        if (isElepayProcessed(type)) {
            throw ApiException.forbidden("tender_disabled",
                    "ELEPAY payments at the till are switched off. Take cash or another enabled payment method.");
        }
        throw ApiException.forbidden("tender_disabled",
                "Recording non-cash payments at the till is switched off. Take cash.");
    }

    /** For entry points that always start an ELEPAY-processed payment (digital checkout, tap-to-pay). */
    public void requireElepay() {
        require(TenderType.GHQR);
    }

    public AvailableTenders available() {
        boolean elepay = elepayPaymentsEnabled();
        boolean recorded = recordedPaymentsEnabled();
        List<TenderType> tenders = new ArrayList<>();
        for (TenderType t : TenderType.values()) {
            if (t == TenderType.WALLET) continue; // not offered at the till
            if (t == TenderType.CASH || (t.isExternalRecorded() ? recorded : elepay)) tenders.add(t);
        }
        return new AvailableTenders(List.copyOf(tenders), elepay, recorded);
    }
}
