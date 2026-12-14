package com.elepay.wallet;

import com.elepay.common.SettingDefinition;
import com.elepay.common.SettingDefinitions;
import java.util.List;
import org.springframework.stereotype.Component;

/** Platform-wide wallet limits on top of the KYC tier limits, set in the console. 0 means no extra limit. */
@Component
public class WalletSettings implements SettingDefinitions {
    private static final String AREA = "Wallets";

    public static final SettingDefinition MAX_TRANSFER = SettingDefinition.amount("wallet.limits.max_transfer", AREA,
            "Largest wallet transfer", "Platform-wide cap on one wallet transfer, on top of KYC tier limits; 0 = none.",
            0, 0, 100_000_000_000L);
    public static final SettingDefinition MAX_DAILY = SettingDefinition.amount("wallet.limits.max_daily", AREA,
            "Daily wallet transfers", "Platform-wide cap on a wallet's transfers per day, on top of KYC tier limits; "
                    + "0 = none.", 0, 0, 100_000_000_000L);
    public static final SettingDefinition MAX_PER_MINUTE = SettingDefinition.whole("wallet.limits.transfers_per_minute",
            AREA, "Transfers per minute", "Most transfers one wallet may send per minute; 0 = none.", "count", 0, 0, 10_000);
    public static final SettingDefinition MAX_TOPUP = SettingDefinition.amount("wallet.topup.max", AREA,
            "Largest top-up", "Largest single mobile-money top-up into a wallet.", 100_000_000, 1, 100_000_000_000L);

    @Override
    public List<SettingDefinition> settings() {
        return List.of(MAX_TRANSFER, MAX_DAILY, MAX_PER_MINUTE, MAX_TOPUP);
    }
}
