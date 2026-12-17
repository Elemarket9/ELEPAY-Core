package com.elepay.identity;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.elepay.PostgresTestBase;
import com.elepay.TestApi;
import com.elepay.security.MakerCheckerService;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.oauth2.jwt.JwtDecoder;
import org.springframework.security.oauth2.server.resource.authentication.JwtAuthenticationToken;

/** Each department reaches its own controls over HTTP and is refused everyone else's. */
class StaffRolesIT extends PostgresTestBase {
    @LocalServerPort int port;
    @Autowired JdbcClient db;
    @Autowired MakerCheckerService makerChecker;
    @Autowired NativeAuthService accounts;
    @Autowired JwtDecoder jwtDecoder;

    private TestApi api;
    private final Map<String, String> tokens = new HashMap<>();

    @BeforeEach
    void setUp() {
        api = new TestApi(port);
        for (StaffRole role : StaffRole.values()) tokens.put(role.code(), api.token(role.code() + "-it", role.code()));
    }

    private int get(String role, String path) {
        return api.call("GET", path, tokens.get(role), null, null).status();
    }

    /** Who may open each screen's data. Every staff role not listed must get 403. */
    @Test
    void eachDepartmentSeesOnlyItsOwnInformation() {
        var expected = Map.ofEntries(
                Map.entry("/v1/ops/revenue-sweeps/operating-accounts", List.of("finance_ops", "auditor")),
                Map.entry("/v1/ops/custodian/config", List.of("finance_ops", "auditor")),
                Map.entry("/v1/ops/custodian/safeguard-report", List.of("finance_ops", "auditor")),
                Map.entry("/v1/ops/reconciliation/runs", List.of("finance_ops", "auditor")),
                Map.entry("/v1/ops/suspense", List.of("finance_ops", "auditor")),
                Map.entry("/v1/ops/compliance/cases", List.of("risk_compliance", "auditor")),
                Map.entry("/v1/ops/audit?subject=x", List.of("risk_compliance", "auditor")),
                Map.entry("/v1/ops/settings", List.of("finance_ops", "risk_compliance", "auditor")),
                Map.entry("/v1/ops/traction", List.of("finance_ops", "risk_compliance", "auditor")),
                Map.entry("/v1/ops/payment-routes", List.of("finance_ops", "risk_compliance", "technical_ops", "auditor")),
                Map.entry("/v1/ops/ledger/integrity", List.of("finance_ops", "risk_compliance", "technical_ops", "auditor")),
                Map.entry("/v1/ops/cells", List.of("technical_ops")),
                Map.entry("/v1/ops/merchants/search?q=zzz", List.of("support_agent", "support_supervisor",
                        "disputes_officer", "onboarding_officer", "technical_ops", "finance_ops", "risk_compliance", "auditor")),
                Map.entry("/v1/ops/complaints", List.of("support_agent", "support_supervisor", "disputes_officer",
                        "risk_compliance", "auditor")),
                Map.entry("/v1/auth/admin/accounts", List.<String>of()));
        expected.forEach((path, allowed) -> {
            for (StaffRole role : StaffRole.values()) {
                if (role == StaffRole.OPS || role == StaffRole.MAIN_ADMIN) continue;
                boolean may = role == StaffRole.OPS_ADMIN || allowed.contains(role.code());
                assertThat(get(role.code(), path)).as(role.code() + " " + path).isEqualTo(may ? 200 : 403);
            }
        });
    }

    @Test
    void salesTotalsAreNotShownToTheFrontLine() {
        assertThat(api.call("GET", "/v1/ops/overview", tokens.get("support_agent"), null, null).body().has("paid_24h")).isFalse();
        assertThat(api.call("GET", "/v1/ops/overview", tokens.get("finance_ops"), null, null).body().has("paid_24h")).isTrue();
    }

    @Test
    void aSupervisorApprovesSupportRequestsOfOthersAndNothingElse() {
        String phone = TestApi.uniquePhone();
        UUID customer = api.enroll(tokens.get("onboarding_officer"), "cust-" + phone, phone, "Support Case");
        String next = TestApi.uniquePhone();
        var ask = Map.<String, Object>of("actionType", "PHONE_CHANGE", "resourceType", "customer", "resourceId",
                customer.toString(), "payload", Map.of("customerId", customer.toString(), "phone", next), "reason", "lost SIM");
        String proposals = "/v1/ops/maker-checker/proposals";
        assertThat(api.call("POST", proposals, tokens.get("onboarding_officer"), null, ask).status()).isEqualTo(403);
        String id = api.call("POST", proposals, tokens.get("support_agent"), null, ask).body().get("id").asString();
        String own = api.call("POST", proposals, tokens.get("support_supervisor"), null, ask).body().get("id").asString();

        for (String role : List.of("support_agent", "finance_ops", "risk_compliance", "auditor", "technical_ops")) {
            assertThat(api.call("POST", proposals + "/" + id + "/approve", tokens.get(role), null, Map.of()).status())
                    .as(role).isEqualTo(403);
        }
        assertThat(api.call("POST", proposals + "/" + own + "/approve", tokens.get("support_supervisor"), null, Map.of())
                .status()).as("own request").isEqualTo(403);
        var fee = makerChecker.propose("FEE_SCHEDULE_CHANGE", "merchant", "m-1", null, Map.of("feeBps", 10), "x", "finance-a");
        assertThat(api.call("POST", proposals + "/" + fee.id() + "/approve", tokens.get("support_supervisor"), null, Map.of())
                .status()).isEqualTo(403);
        assertThat(get("support_supervisor", proposals + "/" + fee.id())).isEqualTo(403);
        assertThat(api.call("GET", proposals + "?status=PENDING", tokens.get("support_agent"), null, null).body().toString())
                .contains(id).doesNotContain(fee.id().toString()).doesNotContain(own);

        assertThat(api.call("POST", proposals + "/" + id + "/approve", tokens.get("support_supervisor"), null, Map.of())
                .status()).isEqualTo(200);
        assertThat(db.sql("SELECT phone FROM customer WHERE id = :id").param("id", customer).query(String.class).single())
                .isEqualTo(next);
        makerChecker.reject(UUID.fromString(own), "cleanup", "test");
        makerChecker.reject(fee.id(), "cleanup", "test");
    }

    @Test
    void supportFindsACustomerOnlyByFullNumberAndItIsRecorded() {
        String phone = TestApi.uniquePhone();
        UUID customer = api.enroll(tokens.get("onboarding_officer"), "cust-" + phone, phone, "On The Line");
        String find = "/v1/ops/customers/find?q=";
        var found = api.call("GET", find + phone, tokens.get("support_agent"), null, null);
        assertThat(found.body().get(0).get("id").asString()).isEqualTo(customer.toString());
        assertThat(get("support_agent", find + customer)).isEqualTo(200);
        assertThat(get("support_agent", find + "On%20The%20Line")).isEqualTo(400);
        assertThat(get("finance_ops", find + phone)).isEqualTo(403);
        assertThat(get("technical_ops", find + phone)).isEqualTo(403);
        assertThat(db.sql("SELECT count(*) FROM audit_log WHERE action = 'customer.looked_up' AND subject = :s")
                .param("s", "customer:" + customer).query(Long.class).single()).isEqualTo(2);
    }

    @Test
    void anAuditorChangesNothingEvenWithAnotherRole() {
        String both = api.token("audit-and-admin", "auditor", "ops_admin");
        for (String token : List.of(tokens.get("auditor"), both)) {
            assertThat(api.call("GET", "/v1/ops/audit?subject=x", token, null, null).status()).isEqualTo(200);
            assertThat(api.call("POST", "/v1/ops/settlements/run", token, null, Map.of()).status()).isEqualTo(403);
            assertThat(api.call("POST", "/v1/complaints", token, null, Map.of("type", "FRAUD", "description", "x")).status())
                    .isEqualTo(403);
            assertThat(api.call("PATCH", "/v1/auth/admin/accounts/" + UUID.randomUUID() + "/roles", token, null,
                    Map.of("roles", List.of("auditor"))).status()).isEqualTo(403);
        }
    }

    @Test
    void eachDepartmentAsksForItsOwnSettings() {
        var change = Map.of("value", "not-a-number", "reason", "test"); // 400 means allowed to ask; nothing is changed.
        String fees = "/v1/ops/settings/checkout.fee.customer.momo_bps/changes", risk = "/v1/ops/settings/risk.ato.reject_score/changes";
        assertThat(api.call("POST", fees, tokens.get("finance_ops"), null, change).status()).isEqualTo(400);
        assertThat(api.call("POST", risk, tokens.get("finance_ops"), null, change).status()).isEqualTo(403);
        assertThat(api.call("POST", risk, tokens.get("risk_compliance"), null, change).status()).isEqualTo(400);
        assertThat(api.call("POST", fees, tokens.get("risk_compliance"), null, change).status()).isEqualTo(403);
        assertThat(api.call("POST", fees, tokens.get("support_supervisor"), null, change).status()).isEqualTo(403);
    }

    @Test
    void complaintsAreLoggedByTheFrontLineAndDecidedByTheComplaintsTeam() {
        var logged = api.call("POST", "/v1/complaints", tokens.get("support_agent"), null,
                Map.of("type", "HARDSHIP", "description", "Lost work, cannot repay this month"));
        assertThat(logged.status()).as(logged.body().toString()).isEqualTo(200);
        String id = logged.body().get("id").asString(), path = "/v1/complaints/" + id + "/status";
        assertThat(api.call("GET", "/v1/ops/complaints", tokens.get("disputes_officer"), null, null).body().toString()).contains(id);
        var decide = Map.of("status", "RESOLVED", "resolution", "New repayment plan agreed");
        for (String role : List.of("support_agent", "finance_ops", "technical_ops", "help_editor", "auditor")) {
            assertThat(api.call("POST", path, tokens.get(role), null, decide).status()).as(role).isEqualTo(403);
        }
        assertThat(api.call("POST", path, tokens.get("disputes_officer"), null, Map.of("status", "RESOLVED")).status()).isEqualTo(400);
        assertThat(api.call("POST", path, tokens.get("disputes_officer"), null, decide).status()).isEqualTo(200);
        assertThat(api.call("GET", "/v1/ops/complaints", tokens.get("disputes_officer"), null, null).body().toString()).doesNotContain(id);
        assertThat(db.sql("SELECT count(*) FROM audit_log WHERE subject = :s").param("s", "complaint:" + id)
                .query(Long.class).single()).isEqualTo(1);
    }

    @Test
    void aCustomerCanReopenOrWithdrawTheirComplaintButNotDecideIt() {
        String phone = TestApi.uniquePhone();
        api.enroll(tokens.get("onboarding_officer"), "cust-" + phone, phone, "Complaining Customer");
        String customer = api.token("cust-" + phone);
        var opened = api.call("POST", "/v1/complaints", customer, null, Map.of("type", "FRAUD", "description", "Unknown debit"));
        assertThat(opened.status()).as(opened.body().toString()).isEqualTo(200);
        String path = "/v1/complaints/" + opened.body().get("id").asString() + "/status";

        for (String status : List.of("RESOLVED", "PENDING_RESOLUTION")) {
            var refused = api.call("POST", path, customer, null, Map.of("status", status, "resolution", "sorted it myself"));
            assertThat(refused.status()).as(status).isEqualTo(403);
        }
        assertThat(api.call("POST", path, customer, null, Map.of("status", "CLOSED")).status()).isEqualTo(400);
        assertThat(api.call("GET", "/v1/ops/complaints", tokens.get("disputes_officer"), null, null).body().toString())
                .contains(opened.body().get("id").asString());

        assertThat(api.call("POST", path, customer, null, Map.of("status", "CLOSED", "resolution", "Bank refunded me"))
                .status()).isEqualTo(200);
        assertThat(api.call("POST", path, customer, null, Map.of("status", "REOPENED")).status()).isEqualTo(200);
        assertThat(api.call("POST", path, tokens.get("disputes_officer"), null,
                Map.of("status", "RESOLVED", "resolution", "Debit reversed")).status()).isEqualTo(200);
    }

    @Test
    void helpIsPublicOnlyOncePublished() {
        String question = "Question " + UUID.randomUUID();
        var draft = Map.of("audience", "payer", "question", question, "answer", "An answer", "published", false);
        assertThat(api.call("POST", "/v1/ops/help-articles", tokens.get("support_agent"), null, draft).status()).isEqualTo(403);
        var saved = api.call("POST", "/v1/ops/help-articles", tokens.get("help_editor"), null, draft);
        assertThat(saved.status()).isEqualTo(200);
        var before = api.call("GET", "/v1/public/help", null, null, null);
        assertThat(before.status()).isEqualTo(200);
        assertThat(before.body().get("articles").toString()).doesNotContain(question);
        var live = new HashMap<String, Object>(draft);
        live.put("published", true);
        assertThat(api.call("PUT", "/v1/ops/help-articles/" + saved.body().get("id").asString(), tokens.get("help_editor"), null, live)
                .status()).isEqualTo(200);
        var after = api.call("GET", "/v1/public/help", null, null, null).body();
        assertThat(after.get("articles").toString()).contains(question);
        assertThat(after.get("services").toString()).doesNotContain("sandbox");
        assertThat(after.get("services").size()).isPositive();
        // Other tests simulate timeouts on the shared connection, so either answer can be the true one here.
        after.get("services").forEach(service -> assertThat(service.get("state").asString()).isIn("working", "disrupted"));
    }

    @Test
    void technicalSupportSeesAMerchantsSetupButNotItsMoney() {
        String owner = api.token("owner-" + UUID.randomUUID());
        String id = api.call("POST", "/v1/merchants", owner, null, Map.of("legalName", "Shop", "tradingName", "Shop",
                "kind", "merchant", "contactPhone", "0241234567")).body().get("id").asString();
        String controls = "/v1/ops/merchants/" + id + "/controls";
        assertThat(api.call("GET", controls, tokens.get("finance_ops"), null, null).body().get("balances").size()).isPositive();
        var tech = api.call("GET", controls, tokens.get("technical_ops"), null, null);
        assertThat(tech.status()).isEqualTo(200);
        assertThat(tech.body().get("balances").size()).isZero();
        assertThat(get("help_editor", controls)).isEqualTo(403);
    }

    @Test
    void rolesThatDefeatTheSplitCannotBeGivenOut() {
        UUID id = UUID.randomUUID();
        String email = "staff-" + id + "@example.test";
        db.sql("""
                INSERT INTO auth_account (id, email, phone, full_name, password_hash, roles, status)
                VALUES (:id, :e, :p, 'New Staff', 'x', 'user', 'active')""")
                .param("id", id).param("e", email).param("p", TestApi.uniquePhone()).update();
        var admin = new Actor("admin-x", java.util.Set.of("ops_admin"), null, java.util.Set.of());
        // Staff changes need a fresh security-key sign-in; a test token stands in for one here.
        SecurityContextHolder.getContext().setAuthentication(new JwtAuthenticationToken(
                jwtDecoder.decode(api.token("admin-x", "ops_admin"))));
        assertThat(accounts.updateAccountRolesAndStatus(admin, id, List.of("support_supervisor"), null).roles())
                .containsExactly("support_supervisor");
        assertThat(accounts.listAccounts(admin, email)).hasSize(1);
        assertThatThrownBy(() -> accounts.updateAccountRolesAndStatus(admin, id, List.of("ops"), null))
                .hasMessageContaining("no longer given out");
        assertThatThrownBy(() -> accounts.updateAccountRolesAndStatus(admin, id, List.of("auditor", "finance_ops"), null))
                .hasMessageContaining("auditor cannot also");
        db.sql("UPDATE auth_account SET roles = roles || ',main_admin' WHERE id = :id").param("id", id).update();
        UUID other = UUID.randomUUID();
        try {
            db.sql("""
                    INSERT INTO auth_account (id, email, phone, full_name, password_hash, roles, status)
                    VALUES (:id, :e, :p, 'Friend', 'x', 'user', 'active')""")
                    .param("id", other).param("e", "f-" + email).param("p", TestApi.uniquePhone()).update();
            assertThatThrownBy(() -> accounts.updateAccountRolesAndStatus(admin, other, List.of("ops_admin"), null))
                    .hasMessageContaining("Only the main administrator");
        } finally {
            db.sql("UPDATE auth_account SET roles = 'user' WHERE id IN (:id, :other)").param("id", id).param("other", other).update();
            SecurityContextHolder.clearContext();
        }
    }
}
