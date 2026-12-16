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
    static final long TOPUP_CEILING = 100_000_000L;
    public static final SettingDefinition MAX_TOPUP = SettingDefinition.amount("wallet.topup.max", AREA,
            "Largest top-up", "Largest single mobile-money top-up into a wallet.", TOPUP_CEILING, 1, TOPUP_CEILING);

    private record Caps(int tier, SettingDefinition balance, SettingDefinition daily, SettingDefinition monthly) {
        Caps(TransferLimits.TierLimit limit) {
            this(limit.tier(), cap(limit.tier(), "balance", limit.maxBalance()),
                    cap(limit.tier(), "daily", limit.dailyLimit()), cap(limit.tier(), "monthly", limit.monthlyLimit()));
        }

        TransferLimits.TierLimit resolve(com.elepay.common.SettingValues values) {
            return new TransferLimits.TierLimit(tier, values.getLong(balance), values.getLong(daily), values.getLong(monthly));
        }
    }

    private static SettingDefinition cap(int tier, String name, long ceiling) {
        return SettingDefinition.amount("wallet.kyc." + tier + "." + name, AREA,
                "Tier " + tier + " " + name + " limit", "Maximum in pesewas for this wallet tier. "
                + "The approved value cannot exceed the original tier ceiling.", ceiling, 1, ceiling);
    }

    private static final List<Caps> TIERS = List.of(new Caps(TransferLimits.TierLimit.TIER_1),
            new Caps(TransferLimits.TierLimit.TIER_2), new Caps(TransferLimits.TierLimit.TIER_3));

    static List<TransferLimits.TierLimit> tiers(com.elepay.common.SettingValues values) {
        return TIERS.stream().map(caps -> caps.resolve(values)).toList();
    }

    static TransferLimits.TierLimit tier(int number, com.elepay.common.SettingValues values) {
        return TIERS.stream().filter(caps -> caps.tier() == number).findFirst()
                .orElseThrow(() -> new IllegalArgumentException("Unknown KYC tier " + number)).resolve(values);
    }

    @Override
    public List<SettingDefinition> settings() {
        var definitions = new java.util.ArrayList<>(List.of(MAX_TRANSFER, MAX_DAILY, MAX_PER_MINUTE, MAX_TOPUP));
        for (var caps : TIERS) definitions.addAll(List.of(caps.balance(), caps.daily(), caps.monthly()));
        return List.copyOf(definitions);
    }
}
