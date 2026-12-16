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
 *   <li>{@link KillSwitchService#POS_RECORDED_TENDERS}: payments the restaurant receives directly (own mobile money number,
 *       own card machine or POS, bank transfer) that are only recorded at the till.</li>
 *   <li>{@link KillSwitchService#POS_ELEPAY_TENDERS}: payments ELEPAY processes (mobile money prompts, GhQR, card, tap-to-pay,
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

    private java.util.Set<String> networks = java.util.Set.of();

    @org.springframework.beans.factory.annotation.Value(com.elepay.common.MomoNetworks.COLLECTION)
    void configureNetworks(String csv) {
        networks = com.elepay.common.MomoNetworks.parse(csv);
    }

    @org.springframework.beans.factory.annotation.Autowired
    private org.springframework.beans.factory.ObjectProvider<com.elepay.rails.RailTransactions> railProvider;

    public record AvailableTenders(List<TenderType> tenders, boolean elepayPayments, boolean recordedPayments, List<String> momoNetworks) {}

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
        var rails = elepay && railProvider != null ? railProvider.getIfAvailable() : null;
        List<String> active = rails == null ? List.of() : networks.stream()
                .filter(code -> rails.available("charge", "momo", code)).toList();
        if (active.isEmpty()) tenders.remove(TenderType.MOMO);
        return new AvailableTenders(List.copyOf(tenders), elepay, recorded, active);
    }
}
