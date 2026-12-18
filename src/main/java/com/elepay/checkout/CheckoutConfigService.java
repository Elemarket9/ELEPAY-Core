package com.elepay.checkout;

import com.elepay.common.ApiException;
import com.elepay.common.PlatformSettings;
import com.elepay.common.SettingDefinition;
import com.elepay.common.SettingDefinitions;
import com.elepay.common.SettingValues;
import java.util.List;
import java.util.Locale;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

/**
 * Checkout limits, defaults and customer fees. These are business decisions, so operations set them in the
 * console (Settings → Checkout, Customer fees) with maker-checker approval; they are not environment variables.
 */
@Service
public class CheckoutConfigService {
    private static final String CHECKOUT = "Checkout";
    private static final String FEES = "Customer fees";

    public static final SettingDefinition MAX_ALLOCATIONS = SettingDefinition.whole("checkout.max_allocations", CHECKOUT,
            "Allocations per checkout", "Most sellers or lines one checkout can split between.", "count", 50, 1, 1000);
    public static final SettingDefinition MAX_TOTAL = SettingDefinition.amount("checkout.max_total", CHECKOUT,
            "Largest checkout", "Largest total one checkout may collect.", 500_000_000L, 1, 100_000_000_000_000L);
    public static final SettingDefinition DELIVERY_CONFIRM_DAYS = SettingDefinition.whole(
            "checkout.default_delivery_confirm_days", CHECKOUT, "Delivery auto-confirm",
            "Days after which delivery is treated as confirmed when the marketplace sets no rule.", "days", 14, 1, 365);
    public static final SettingDefinition SETTLEMENT_DELAY_HOURS = SettingDefinition.whole(
            "checkout.default_settlement_delay_hours", CHECKOUT, "Settlement delay",
            "Hours before a merchant's collected funds become available, unless agreed otherwise.", "hours", 24, 0, 8760);
    public static final SettingDefinition MAX_EXPIRY_MINUTES = SettingDefinition.whole("checkout.max_expiry_minutes",
            CHECKOUT, "Longest payment link", "Longest a checkout link may stay open.", "minutes", 10_080, 1, 525_600);
    public static final SettingDefinition MAX_RESERVE_BPS = SettingDefinition.bps("checkout.max_reserve_bps", CHECKOUT,
            "Largest seller reserve", "Largest share of a sale a marketplace may hold back as a rolling reserve.",
            5000, 10_000);
    public static final SettingDefinition POS_EXPIRY_MINUTES = SettingDefinition.whole("checkout.pos_expiry_minutes",
            CHECKOUT, "POS payment window", "How long a till payment request stays open.", "minutes", 30, 1, 1440);
    public static final SettingDefinition POS_GHQR_EXPIRY_MINUTES = SettingDefinition.whole(
            "checkout.pos_ghqr_expiry_minutes", CHECKOUT, "POS GhQR window", "How long a till GhQR code stays valid.",
            "minutes", 15, 1, 1440);

    public static final SettingDefinition FEE_WALLET_BPS = feeBps("wallet", "ELEPAY wallet");
    public static final SettingDefinition FEE_WALLET_FIXED = feeFixed("wallet", "ELEPAY wallet");
    public static final SettingDefinition FEE_MOMO_BPS = feeBps("momo", "mobile money");
    public static final SettingDefinition FEE_MOMO_FIXED = feeFixed("momo", "mobile money");
    public static final SettingDefinition FEE_CARD_BPS = feeBps("card", "card");
    public static final SettingDefinition FEE_CARD_FIXED = feeFixed("card", "card");
    public static final SettingDefinition FEE_GHQR_BPS = feeBps("ghqr", "GhQR");
    public static final SettingDefinition FEE_GHQR_FIXED = feeFixed("ghqr", "GhQR");
    public static final SettingDefinition FEE_BANK_BPS = feeBps("bank", "bank transfer");
    public static final SettingDefinition FEE_BANK_FIXED = feeFixed("bank", "bank transfer");
    public static final SettingDefinition BANK_ACCOUNT_EXPIRY_MINUTES = SettingDefinition.whole(
            "checkout.bank_account_expiry_minutes", CHECKOUT, "Bank transfer account window",
            "Longest a one-order bank account may accept payments before its checkout expires.", "minutes", 30, 1, 480);

    private static SettingDefinition feeBps(String method, String name) {
        return SettingDefinition.bps("checkout.fee.customer." + method + "_bps", FEES, "Customer fee: " + name + " (%)",
                "Percentage the customer pays on top when paying by " + name + ".", 0, 10_000);
    }

    private static SettingDefinition feeFixed(String method, String name) {
        return SettingDefinition.amount("checkout.fee.customer." + method + "_fixed", FEES,
                "Customer fee: " + name + " (fixed)", "Fixed amount the customer pays on top when paying by " + name + ".",
                0, 0, 100_000_000);
    }

    private final SettingValues settings;

    public CheckoutConfigService() {
        this(null);
    }

    @Autowired
    public CheckoutConfigService(@Autowired(required = false) PlatformSettings settings) {
        this.settings = SettingValues.orDefaults(settings);
    }

    /** Registers the checkout settings with the console (kept apart from the service to avoid a startup cycle). */
    @org.springframework.stereotype.Component
    static class Settings implements SettingDefinitions {
        @Override
        public List<SettingDefinition> settings() {
            return List.of(MAX_ALLOCATIONS, MAX_TOTAL, DELIVERY_CONFIRM_DAYS, SETTLEMENT_DELAY_HOURS, MAX_EXPIRY_MINUTES,
                MAX_RESERVE_BPS, POS_EXPIRY_MINUTES, POS_GHQR_EXPIRY_MINUTES, FEE_WALLET_BPS, FEE_WALLET_FIXED,
                FEE_MOMO_BPS, FEE_MOMO_FIXED, FEE_CARD_BPS, FEE_CARD_FIXED, FEE_GHQR_BPS, FEE_GHQR_FIXED,
                FEE_BANK_BPS, FEE_BANK_FIXED, BANK_ACCOUNT_EXPIRY_MINUTES);
        }
    }

    public int maxAllocations() {
        return settings.getInt(MAX_ALLOCATIONS);
    }

    public long maxTotal() {
        return settings.getLong(MAX_TOTAL);
    }

    public int defaultDeliveryConfirmDays() {
        return settings.getInt(DELIVERY_CONFIRM_DAYS);
    }

    public int defaultSettlementDelayHours() {
        return settings.getInt(SETTLEMENT_DELAY_HOURS);
    }

    public int maxExpiryMinutes() {
        return settings.getInt(MAX_EXPIRY_MINUTES);
    }

    public int maxReserveBps() {
        return settings.getInt(MAX_RESERVE_BPS);
    }

    public int posExpiryMinutes() {
        return settings.getInt(POS_EXPIRY_MINUTES);
    }

    public int posGhqrExpiryMinutes() {
        return settings.getInt(POS_GHQR_EXPIRY_MINUTES);
    }

    public int bankAccountExpiryMinutes() {
        return settings.getInt(BANK_ACCOUNT_EXPIRY_MINUTES);
    }

    public long calculateCustomerFee(String method, long subtotal) {
        if (method == null) throw ApiException.badRequest("invalid_method", "Payment method is required");
        SettingDefinition bps;
        SettingDefinition fixed;
        switch (method.toLowerCase(Locale.ROOT)) {
            case "wallet" -> { bps = FEE_WALLET_BPS; fixed = FEE_WALLET_FIXED; }
            case "momo" -> { bps = FEE_MOMO_BPS; fixed = FEE_MOMO_FIXED; }
            case "card" -> { bps = FEE_CARD_BPS; fixed = FEE_CARD_FIXED; }
            case "ghqr" -> { bps = FEE_GHQR_BPS; fixed = FEE_GHQR_FIXED; }
            case "bank" -> { bps = FEE_BANK_BPS; fixed = FEE_BANK_FIXED; }
            default -> throw ApiException.badRequest("invalid_method", "Choose wallet, momo, card, ghqr or bank");
        }
        return Math.addExact(Math.multiplyExact(subtotal, settings.getLong(bps)) / 10_000L, settings.getLong(fixed));
    }
}
