package com.elepay.merchanttools.pos;

import com.elepay.PostgresTestBase;
import com.elepay.TestApi;
import com.elepay.identity.KillSwitchService;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.web.server.LocalServerPort;
import static org.assertj.core.api.Assertions.assertThat;

/** Admin switches decide which payment methods a till may take; cash is always allowed. */
class PosTenderSwitchesIT extends PostgresTestBase {
    @LocalServerPort int port;
    @Autowired KillSwitchService killSwitch;

    TestApi api;
    String owner, admin, secondAdmin;
    UUID merchant;

    @BeforeEach
    void setUp() {
        killSwitch.resetForTesting();
        api = new TestApi(port);
        String s = UUID.randomUUID().toString().substring(0, 8);
        String ops = api.token("ops-" + s, "ops");
        admin = api.token("admin-" + s, "ops", "ops_admin", "risk");
        secondAdmin = api.token("admin2-" + s, "ops", "ops_admin", "risk");
        owner = api.token("owner-" + s);
        merchant = UUID.fromString(api.call("POST", "/v1/merchants", owner, null, Map.of("legalName", "Till " + s,
                "tradingName", "Till " + s, "kind", "merchant", "contactPhone", "0241234567")).body().get("id").asString());
        api.call("POST", "/v1/ops/merchants/" + merchant + "/review", ops, null, Map.of("decision", "approve"));
    }

    @AfterEach
    void restore() {
        killSwitch.resetForTesting();
    }

    private void toggle(String module, boolean enabled) {
        // Dual control: whoever switched a payment method off cannot switch it back on themselves.
        var r = api.call("POST", "/v1/ops/kill-switch/modules/" + module, enabled ? secondAdmin : admin, null,
                Map.of("enabled", enabled, "reason", enabled ? "licence granted" : "cash-only launch"));
        assertThat(r.status()).as(module + " " + r.body()).isEqualTo(200);
        assertThat(r.body().get("enabled").asBoolean()).isEqualTo(enabled);
    }

    private UUID order() {
        Map<String, Object> body = new HashMap<>();
        body.put("merchantId", merchant.toString());
        body.put("orderType", "TAKEAWAY");
        body.put("items", List.of(Map.of("itemName", "Waakye", "quantity", 1, "unitPricePesewas", 3000,
                "discountPesewas", 0, "taxPesewas", 0)));
        body.put("discountPesewas", 0);
        body.put("taxPesewas", 0);
        body.put("tipPesewas", 0);
        var r = api.call("POST", "/v1/pos/orders", owner, UUID.randomUUID().toString(), body);
        assertThat(r.status()).as(String.valueOf(r.body())).isEqualTo(200);
        return UUID.fromString(r.body().get("id").asString());
    }

    private List<String> available() {
        var r = api.call("GET", "/v1/pos/tenders/available", owner, null, null);
        assertThat(r.status()).isEqualTo(200);
        List<String> out = new ArrayList<>();
        r.body().get("tenders").forEach(t -> out.add(t.asString()));
        var options = api.call("GET", "/v1/pos/payment-options?merchantId=" + merchant, owner, null, null);
        assertThat(options.status()).isEqualTo(200);
        List<String> merchantOptions = new ArrayList<>();
        options.body().get("tenders").forEach(t -> merchantOptions.add(t.get("tenderType").asString()));
        // The wallet is a merchant payment option but has no till button.
        merchantOptions.remove("WALLET");
        assertThat(merchantOptions).containsExactlyInAnyOrderElementsOf(out);
        return out;
    }

    @Test
    @DisplayName("Cash-only launch: both switches off -> only cash is offered and accepted")
    void cashOnlyLaunch() {
        toggle(KillSwitchService.POS_ELEPAY_TENDERS, false);
        toggle(KillSwitchService.POS_RECORDED_TENDERS, false);
        assertThat(available()).containsExactly("CASH");

        UUID o = order();
        var momo = api.call("POST", "/v1/pos/orders/" + o + "/tenders", owner, UUID.randomUUID().toString(),
                Map.of("tenderType", "MOMO", "network", "mtn", "phone", "233241000005", "amountPesewas", 3000));
        assertThat(momo.status()).isEqualTo(403);
        assertThat(momo.body().get("code").asString()).isEqualTo("tender_disabled");
        for (String t : List.of("GHQR", "CARD")) {
            var r = api.call("POST", "/v1/pos/orders/" + o + "/tenders", owner, UUID.randomUUID().toString(),
                    Map.of("tenderType", t, "amountPesewas", 3000));
            assertThat(r.status()).as(t).isEqualTo(403);
        }
        assertThat(api.call("POST", "/v1/pos/orders/" + o + "/digital-checkout", owner, null, null).status()).isEqualTo(403);
        assertThat(api.call("POST", "/v1/pos/orders/" + o + "/nfc-tap", owner, UUID.randomUUID().toString(),
                Map.of("amountPesewas", 3000, "currency", "GHS", "cardScheme", "VISA")).status())
                .isEqualTo(403);
        for (String t : List.of("EXTERNAL_MOMO", "EXTERNAL_CARD", "EXTERNAL_POS", "BANK_TRANSFER")) {
            var r = api.call("POST", "/v1/pos/orders/" + o + "/payments", owner, UUID.randomUUID().toString(),
                    Map.of("tenderType", t, "amountPesewas", 3000, "reference", "REF-" + t));
            assertThat(r.status()).as(t).isEqualTo(403);
            assertThat(r.body().get("code").asString()).isEqualTo("tender_disabled");
        }

        var cash = api.call("POST", "/v1/pos/orders/" + o + "/payments", owner, UUID.randomUUID().toString(),
                Map.of("tenderType", "CASH", "amountPesewas", 5000));
        assertThat(cash.status()).as(String.valueOf(cash.body())).isEqualTo(200);
        assertThat(cash.body().get("status").asString()).isEqualTo("PAID");
    }

    @Test
    @DisplayName("Switching on non-cash records lets the till record own-MoMo/card/bank payments, ELEPAY stays off")
    void recordedPaymentsSwitchedOn() {
        toggle(KillSwitchService.POS_ELEPAY_TENDERS, false);
        toggle(KillSwitchService.POS_RECORDED_TENDERS, true);
        assertThat(available()).containsExactlyInAnyOrder("CASH", "BANK_TRANSFER", "EXTERNAL_MOMO", "EXTERNAL_CARD", "EXTERNAL_POS");

        UUID o = order();
        var own = api.call("POST", "/v1/pos/orders/" + o + "/payments", owner, UUID.randomUUID().toString(),
                Map.of("tenderType", "EXTERNAL_MOMO", "amountPesewas", 3000, "reference", "MTN-REF-" + UUID.randomUUID()));
        assertThat(own.status()).as(String.valueOf(own.body())).isEqualTo(200);
        assertThat(own.body().get("status").asString()).isEqualTo("PAID");
    }

    @Test
    @DisplayName("When licences arrive, admin switches ELEPAY payments on and the till offers them again")
    void elepayPaymentsSwitchedBackOn() {
        toggle(KillSwitchService.POS_ELEPAY_TENDERS, false);
        assertThat(available()).doesNotContain("MOMO", "GHQR", "CARD");
        toggle(KillSwitchService.POS_ELEPAY_TENDERS, true);
        assertThat(available()).contains("CASH", "MOMO", "GHQR", "CARD");
        UUID o = order();
        // MSISDN ending in 1 is declined at once by the simulated rail, so no pending charge is left for the
        // background rail-recovery job to settle later against the shared sandbox clearing account (which made
        // ClearingAccountStressIT flaky when it ran in the same JVM).
        var momo = api.call("POST", "/v1/pos/orders/" + o + "/tenders", owner, UUID.randomUUID().toString(),
                Map.of("tenderType", "MOMO", "network", "mtn", "phone", "233241000001", "amountPesewas", 3000));
        assertThat(momo.status()).as(String.valueOf(momo.body())).isEqualTo(200);
        assertThat(momo.body().get("paymentStatus").asString()).isNotIn("succeeded", "pending", "processing");
    }

    @Test
    @DisplayName("The switches are listed in the admin status so the Ops dashboard can show them")
    void switchesAppearInAdminStatus() {
        var status = api.call("GET", "/v1/ops/kill-switch/status", admin, null, null);
        assertThat(status.status()).isEqualTo(200);
        assertThat(status.body().get("modules").has(KillSwitchService.POS_ELEPAY_TENDERS)).isTrue();
        assertThat(status.body().get("modules").has(KillSwitchService.POS_RECORDED_TENDERS)).isTrue();
    }
}
