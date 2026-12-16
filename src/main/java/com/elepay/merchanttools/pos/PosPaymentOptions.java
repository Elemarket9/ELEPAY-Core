package com.elepay.merchanttools.pos;

import com.elepay.common.CustodyMode;
import com.elepay.common.PaymentCustody;
import java.util.Arrays;
import java.util.List;
import java.util.UUID;
import org.springframework.stereotype.Service;

/**
 * Which tenders a merchant's POS, waiter and merchant apps may offer right now.
 *
 * <p>Non-custodial merchants get cash and their own external payment rails only (each external tender needs
 * the processor's reference). Custodial merchants additionally get ELEPAY mobile money, card, GhQR and wallet.
 * The server enforces the same rule in {@link PosOrderService}; this endpoint lets the apps hide what would
 * be refused anyway.
 */
@Service
public class PosPaymentOptions {
    private final PaymentCustody custody;
    private final PosTenderPolicy policy;

    public PosPaymentOptions(PaymentCustody custody, PosTenderPolicy policy) {
        this.custody = custody;
        this.policy = policy;
    }

    public record TenderOption(TenderType tenderType, String label, String settlementChannel,
                               boolean requiresReference) {}

    public record PaymentOptions(UUID merchantId, CustodyMode custodyMode, List<TenderOption> tenders) {}

    public PaymentOptions forMerchant(UUID merchantId) {
        CustodyMode mode = custody.modeFor(merchantId);
        boolean recorded = policy.recordedPaymentsEnabled();
        boolean processed = mode.isCustodial() && policy.elepayPaymentsEnabled();
        List<TenderOption> tenders = Arrays.stream(TenderType.values())
                .filter(t -> t == TenderType.CASH || (t.isExternalRecorded() ? recorded : processed))
                .map(t -> new TenderOption(t, t.displayLabel(),
                        PosDailyReportService.classifySettlementChannel(t.name()), t.requiresReference()))
                .toList();
        return new PaymentOptions(merchantId, mode, tenders);
    }
}
