package com.elepay.merchanttools;

import com.elepay.common.SettingDefinition;
import com.elepay.common.SettingDefinitions;
import java.util.List;
import org.springframework.stereotype.Component;

/** Point-of-sale and kitchen defaults that operations set in the console. */
@Component
public class PosSettings implements SettingDefinitions {
    private static final String AREA = "POS and kitchen";

    public static final SettingDefinition RECON_MAX_TOLERANCE = SettingDefinition.amount(
            "pos.reconciliation.max_tolerance", AREA, "Largest cash-up tolerance",
            "Largest end-of-day cash difference a merchant may accept without investigation.", 10_000, 0, 100_000_000);
    public static final SettingDefinition RECON_MAX_AGE_DAYS = SettingDefinition.whole("pos.reconciliation.max_age_days",
            AREA, "Cash-up back-dating", "How many days back an end-of-day cash-up may be submitted.", "days", 400, 1, 3650);
    public static final SettingDefinition POS_RECEIPT_FOOTER = SettingDefinition.text("pos.receipt.footer", AREA,
            "POS receipt footer", "Last line printed on till receipts.", "THANK YOU FOR YOUR PATRONAGE", 120);
    public static final SettingDefinition KDS_RECEIPT_FOOTER = SettingDefinition.text("kds.receipt.footer", AREA,
            "Kitchen receipt footer", "Last line printed on kitchen-printed receipts.", "THANK YOU!", 120);

    public static final SettingDefinition TAP_WINDOW_SECONDS = SettingDefinition.whole("pos.tap.window_seconds", AREA,
            "Tap to pay window", "How long a till shows its bill to a phone that taps the tag before the cashier must "
                    + "show it again.", "seconds", 180, 30, 1800);

    @Override
    public List<SettingDefinition> settings() {
        return List.of(RECON_MAX_TOLERANCE, RECON_MAX_AGE_DAYS, POS_RECEIPT_FOOTER, KDS_RECEIPT_FOOTER, TAP_WINDOW_SECONDS);
    }
}
