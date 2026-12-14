package com.elepay.security;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.elepay.PostgresTestBase;
import com.elepay.TestApi;
import com.elepay.common.ApiException;
import com.elepay.common.PlatformSettings;
import com.elepay.merchanttools.crm.LoyaltyProgramService;
import com.elepay.merchanttools.payroll.GhanaianStatutoryDeductionsCalculator;
import com.elepay.payout.Payouts;
import java.util.Map;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.jdbc.core.simple.JdbcClient;

class PlatformSettingsIT extends PostgresTestBase {

    @Autowired private MakerCheckerService makerChecker;
    @Autowired private PlatformSettings settings;
    @Autowired private GhanaianStatutoryDeductionsCalculator payroll;
    @Autowired private Payouts payouts;
    @Autowired private JdbcClient db;
    @LocalServerPort private int port;

    /** Settings and proposals cannot be deleted, so tests put values back through the normal apply path. */
    @AfterEach
    void restoreDefaults() {
        for (var p : makerChecker.listProposals("PENDING")) {
            if ("PLATFORM_SETTING_CHANGE".equals(p.actionType())) makerChecker.reject(p.id(), "test-reset", "test cleanup");
        }
        for (var v : settings.list()) {
            if (!v.value().equals(v.defaultValue())) {
                settings.apply(v.key(), v.defaultValue(), v.version(), "test-reset", "test-reset", null, "test cleanup");
            }
        }
    }

    private MakerCheckerService.Proposal propose(String key, String value, int expectedVersion, String maker) {
        return makerChecker.propose("PLATFORM_SETTING_CHANGE", "platform_setting", key, null,
                Map.of("key", key, "value", value, "expectedVersion", expectedVersion), "Finance Act update", maker);
    }

    @Test
    void approvedChangeTakesEffectAndIsVersionedWithHistory() {
        String key = GhanaianStatutoryDeductionsCalculator.PAYE_BANDS.key();
        assertThat(payroll.calculateGraPayeTax(150_000)).isPositive();

        int before = settings.version(key);
        var p = propose(key, "100000:0,*:1000", before, "ops-maker");
        // Nothing changes until a second administrator approves.
        assertThat(settings.version(key)).isEqualTo(before);

        makerChecker.approve(p.id(), "ops-checker", "checked against the gazette");

        assertThat(payroll.calculateGraPayeTax(100_000)).isZero();
        assertThat(payroll.calculateGraPayeTax(150_000)).isEqualTo(5_000);
        assertThat(settings.version(key)).isEqualTo(before + 1);
        var history = settings.history(key);
        assertThat(history.get(0).version()).isEqualTo(before + 1);
        assertThat(history.get(0).oldValue()).isEqualTo(GhanaianStatutoryDeductionsCalculator.DEFAULT_PAYE_BANDS);
        assertThat(history.get(0).newValue()).isEqualTo("100000:0,*:1000");
        assertThat(history.get(0).proposedBy()).isEqualTo("ops-maker");
        assertThat(history.get(0).changedBy()).isEqualTo("ops-checker");
        assertThat(history.get(0).proposalId()).isEqualTo(p.id());
    }

    @Test
    void makerCannotApproveTheirOwnChange() {
        var p = propose(Payouts.MAX_BATCH_SIZE.key(), "200", settings.version(Payouts.MAX_BATCH_SIZE.key()), "ops-maker");
        assertThatThrownBy(() -> makerChecker.approve(p.id(), "ops-maker", "self"))
                .isInstanceOf(ApiException.class)
                .hasMessageContaining("cannot approve their own");
        assertThat(payouts.maxBatch()).isEqualTo(500);
    }

    @Test
    void staleProposalIsRefusedAndLeavesTheNewerValue() {
        String key = Payouts.MAX_BATCH_SIZE.key();
        int v = settings.version(key);
        var first = propose(key, "200", v, "ops-maker-a");
        var second = propose(key, "300", v, "ops-maker-b");
        makerChecker.approve(first.id(), "ops-checker", null);
        assertThatThrownBy(() -> makerChecker.approve(second.id(), "ops-checker", null))
                .isInstanceOf(ApiException.class)
                .hasMessageContaining("changed after the proposal");
        assertThat(payouts.maxBatch()).isEqualTo(200);
        assertThat(makerChecker.getProposal(second.id()).status()).isEqualTo("PENDING");
    }

    @Test
    void invalidValuesAreRefusedEvenIfProposedDirectly() {
        String key = GhanaianStatutoryDeductionsCalculator.PAYE_BANDS.key();
        int v = settings.version(key);
        var p = propose(key, "49000:0,11000:500", v, "ops-maker");
        assertThatThrownBy(() -> makerChecker.approve(p.id(), "ops-checker", null))
                .isInstanceOf(ApiException.class)
                .hasMessageContaining("last PAYE band");
        assertThat(settings.version(key)).isEqualTo(v);
    }

    @Test
    void crossSettingRulesUseCurrentValues() {
        // Gold must stay above Silver (500 by default).
        assertThatThrownBy(() -> settings.validate(LoyaltyProgramService.GOLD_MIN.key(), "400"))
                .isInstanceOf(ApiException.class)
                .hasMessageContaining("above 500");
        assertThat(settings.validate(LoyaltyProgramService.GOLD_MIN.key(), " 2500 ")).isEqualTo("2500");
    }

    @Test
    void consoleListsSettingsAndValidatesChanges() {
        var api = new TestApi(port);
        String admin = api.token("ops-admin-1", "ops_admin");
        String support = api.token("support-1", "ops");

        var list = api.call("GET", "/v1/ops/settings", support, null, null);
        assertThat(list.status()).isEqualTo(200);
        assertThat(list.body().toString()).contains("payroll.gh.paye_bands", "enterprise.payout.tier3_daily_limit",
                "loyalty.gold.min_lifetime_points", "risk.merchant.surge.critical_factor", "payouts.max_batch_size");

        // Only an operations administrator may propose.
        var denied = api.call("POST", "/v1/ops/settings/payouts.max_batch_size/changes", support, null,
                Map.of("value", "250", "reason", "partner limit"));
        assertThat(denied.status()).isEqualTo(403);

        var bad = api.call("POST", "/v1/ops/settings/payouts.max_batch_size/changes", admin, null,
                Map.of("value", "abc", "reason", "typo"));
        assertThat(bad.status()).isEqualTo(400);
        assertThat(bad.body().path("code").asString()).isEqualTo("invalid_setting");

        var unknown = api.call("POST", "/v1/ops/settings/no.such.setting/changes", admin, null,
                Map.of("value", "1", "reason", "x"));
        assertThat(unknown.status()).isEqualTo(404);

        // Dual control is switched off in tests, so the change applies directly here.
        var ok = api.call("POST", "/v1/ops/settings/payouts.max_batch_size/changes", admin, null,
                Map.of("value", "250", "reason", "partner limit"));
        assertThat(ok.status()).isEqualTo(200);
        assertThat(payouts.maxBatch()).isEqualTo(250);

        var history = api.call("GET", "/v1/ops/settings/payouts.max_batch_size/history", support, null, null);
        assertThat(history.body().get(0).path("newValue").asString()).isEqualTo("250");
    }

    @Test
    void everyBusinessAreaIsManagedInTheConsole() {
        var keys = settings.list().stream().map(PlatformSettings.View::key).toList();
        assertThat(keys).doesNotHaveDuplicates();
        assertThat(keys).contains(
                "checkout.fee.customer.momo_bps", "rails.mtn.fee_bps", "rails.routing.max_amount",
                "treasury.revenue_sweep.clawback_buffer", "compliance.aml.dormancy_days",
                "compliance.retention.kyc_months", "compliance.alerts.critical_score", "risk.ato.reject_score",
                "risk.velocity.window_24h.max_amount", "credit.underwriting.base_factor_rate",
                "lending.delinquency.default_days", "agents.tier3.daily_limit", "wallet.limits.max_daily",
                "payouts.large_payout_threshold", "settlement.max_hold_days", "fx.rate.ttl_minutes",
                "bills.ecg.rate.commercial", "pos.reconciliation.max_tolerance", "kds.receipt.footer");
        // Every stored default passes its own validation.
        for (var v : settings.list()) {
            assertThat(settings.validate(v.key(), v.defaultValue())).isEqualTo(v.defaultValue());
        }
    }

    @Test
    void consoleChangesReachTheMoneyPaths() {
        var checkout = new com.elepay.checkout.CheckoutConfigService(settings);
        assertThat(checkout.calculateCustomerFee("momo", 10_000)).isZero();
        com.elepay.TestSettings.set(settings, com.elepay.checkout.CheckoutConfigService.FEE_MOMO_BPS, 150);
        assertThat(checkout.calculateCustomerFee("momo", 10_000)).isEqualTo(150);
    }
}
