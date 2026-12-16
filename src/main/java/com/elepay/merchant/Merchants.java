package com.elepay.merchant;

import com.elepay.common.MomoNetworks;
import static com.elepay.merchant.MerchantAccess.Permission.*;

import com.elepay.common.ApiException;
import com.elepay.common.Audit;
import com.elepay.common.References;
import com.elepay.identity.Actor;
import com.elepay.identity.ApiKeys;
import com.elepay.ledger.Ledger;
import com.elepay.outbox.Webhooks;
import jakarta.validation.Valid;
import jakarta.validation.constraints.*;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.*;

/** Merchant onboarding, review, branches, roles, settlement destinations, marketplaces and developer access. */
@RestController
@RequestMapping("/v1")
class Merchants {
    private Set<String> momoNetworks = MomoNetworks.DEFAULTS;

    @org.springframework.beans.factory.annotation.Value(MomoNetworks.PAYOUT)
    void setMomoNetworks(String csv) {
        momoNetworks = MomoNetworks.parse(csv);
    }

    private static final List<String> BUCKETS = List.of("pending", "available", "reserved");

    private final org.springframework.context.ApplicationEventPublisher events;
    private final JdbcClient db;
    private final MerchantAccess access;
    private final Ledger ledger;
    private final Audit audit;
    private final ApiKeys apiKeys;
    private final Webhooks webhooks;
    private final com.elepay.rails.NameVerifications verifications;
    private final tools.jackson.databind.ObjectMapper json;
    private final com.elepay.outbox.Outbox outbox;
    private final com.elepay.security.DualControl dualControl;
    private final OobDelivery oobDelivery;
    private final com.elepay.common.SecretCodeHasher codeHasher;
    static final String OOB_PURPOSE = "destination-oob-code";

    @org.springframework.beans.factory.annotation.Value("${elepay.security.destination-cooling-off-hours:24}")
    private volatile int destinationCoolingOffHours = 24;

    @org.springframework.beans.factory.annotation.Value("${elepay.security.destination-oob-required:true}")
    private boolean destinationOobRequired = true;

    @org.springframework.beans.factory.annotation.Value("${elepay.security.destination-name-match-required:true}")
    private boolean destinationNameMatchRequired = true;

    @org.springframework.beans.factory.annotation.Value("${elepay.security.destination-name-match-min-score:70}")
    private int destinationNameMatchMinScore = 70;

    @org.springframework.beans.factory.annotation.Value("${elepay.security.destination-oob-ttl-minutes:15}")
    private int destinationOobTtlMinutes = 15;

    @org.springframework.beans.factory.annotation.Value("${elepay.security.destination-oob-max-attempts:5}")
    private int destinationOobMaxAttempts = 5;

    @org.springframework.beans.factory.annotation.Value("${elepay.security.destination-oob-max-resends:5}")
    private int destinationOobMaxResends = 5;

    @org.springframework.beans.factory.annotation.Value("${elepay.security.destination-oob-resend-cooldown-seconds:30}")
    private int destinationOobResendCooldownSeconds = 30;

    Merchants(JdbcClient db, MerchantAccess access, Ledger ledger, Audit audit, ApiKeys apiKeys, Webhooks webhooks,
              com.elepay.rails.NameVerifications verifications, tools.jackson.databind.ObjectMapper json,
              com.elepay.outbox.Outbox outbox, com.elepay.security.DualControl dualControl, OobDelivery oobDelivery,
              com.elepay.common.SecretCodeHasher codeHasher,
              @org.springframework.beans.factory.annotation.Autowired(required = false)
              org.springframework.context.ApplicationEventPublisher events) {
        this.events = events;
        this.codeHasher = java.util.Objects.requireNonNull(codeHasher, "codeHasher");
        this.outbox = outbox;
        this.dualControl = dualControl;
        this.oobDelivery = oobDelivery;
        this.db = db;
        this.access = access;
        this.ledger = ledger;
        this.audit = audit;
        this.apiKeys = apiKeys;
        this.webhooks = webhooks;
        this.verifications = verifications;
        this.json = json;
    }

    public void setDestinationCoolingOffHours(int hours) {
        this.destinationCoolingOffHours = hours;
    }

    public int getDestinationCoolingOffHours() {
        return this.destinationCoolingOffHours;
    }

    record Application(@NotBlank @Size(max = 200) String legalName, @NotBlank @Size(max = 100) String tradingName,
                       @NotBlank @Pattern(regexp = "merchant|delivery|marketplace") String kind,
                       @NotBlank @Size(max = 40) String contactPhone, @Email @Size(max = 200) String contactEmail,
                       @Size(max = 50) String registrationNumber) {}

    record MerchantView(UUID id, String legalName, String tradingName, String kind, String status, String merchantCode,
                        int feeBps, long feeFixed, int settlementDelayHours, String role) {}

    record Review(@NotBlank @Pattern(regexp = "approve|reject|suspend") String decision,
                  @Min(0) @Max(10000) Integer feeBps, @Min(0) Long feeFixed,
                  @Min(0) @Max(720) Integer settlementDelayHours, @Size(max = 1000) String note) {}

    record Branch(UUID id, String name, boolean active) {}

    record BranchRequest(@NotBlank @Size(max = 100) String name) {}

    record Member(@NotBlank @Pattern(regexp = "owner|admin|finance|cashier|waiter") String role, UUID branchId) {}

    record MemberView(String subject, String role, UUID branchId) {}

    record DestinationRequest(@NotBlank @Pattern(regexp = "momo|bank") String type, @NotBlank @Size(max = 20) String network,
                              @NotBlank @Size(max = 34) String accountNumber, @NotBlank @Size(max = 150) String accountName,
                              Integer coolingOffHours, Boolean requireOob) {
        DestinationRequest(String type, String network, String accountNumber, String accountName) {
            this(type, network, accountNumber, accountName, null, null);
        }
    }

    record OobConfirmRequest(String token) {}

    record Destination(UUID id, String type, String network, String accountNumber, String accountName,
                       String status, String verification, String verifiedName,
                       java.time.OffsetDateTime coolingOffUntil, String oobVerificationStatus) {
        Destination(UUID id, String type, String network, String accountNumber, String accountName,
                    String status, String verification, String verifiedName) {
            this(id, type, network, accountNumber, accountName, status, verification, verifiedName, null, "confirmed");
        }
    }

    record SellerInvite(@NotBlank @Pattern(regexp = "[0-9]{6}") String merchantCode) {}

    record Seller(UUID merchantId, String tradingName, String kind, String status) {}

    record Balances(UUID merchantId, String currency, long pending, long available, long reserved) {}

    record KeyRequest(@Size(max = 100) String label,
                      List<@Pattern(regexp = "view|collect|refund|withdraw|payouts|seller_sync") String> scopes,
                      String keyType,
                      List<String> allowedIps) {
        KeyRequest(String label, List<String> scopes) {
            this(label, scopes, null, null);
        }
    }

    record Delegation(@NotEmpty List<@Pattern(regexp = "view|collect|refund|withdraw|payouts") String> permissions) {}

    record DelegationView(UUID merchantId, UUID delegateId, String delegateName, List<String> permissions) {}

    record Event(UUID eventId, long sequence, String type, String aggregateId, java.time.OffsetDateTime createdAt,
                 tools.jackson.databind.JsonNode payload) {}

    record WebhookRequest(@NotBlank @Pattern(regexp = "https?://.+") @Size(max = 500) String url) {}

    // ---- onboarding -----------------------------------------------------------------------

    @PostMapping("/merchants")
    @Transactional
    public MerchantView apply(@Valid @RequestBody Application request) {
        Actor actor = Actor.current();
        actor.requireUser();
        UUID id = provision(request, actor.subject());
        db.sql("INSERT INTO merchant_member (merchant_id, subject, role) VALUES (:m, :s, 'owner')")
                .param("m", id).param("s", actor.subject()).update();
        return view(id, "owner");
    }

    UUID provision(Application request, String subject) {
        UUID id = UUID.randomUUID();
        String phone = References.msisdn(request.contactPhone());
        for (int attempt = 0; ; attempt++) {
            int inserted = db.sql("""
                        INSERT INTO merchant (id, legal_name, trading_name, kind, contact_phone, contact_email,
                            registration_number, merchant_code, created_by)
                        VALUES (:id, :legal, :trading, :kind, :phone, :email, :reg, :code, :by)
                        ON CONFLICT (merchant_code) DO NOTHING""")
                        .param("id", id).param("legal", request.legalName()).param("trading", request.tradingName())
                        .param("kind", request.kind()).param("phone", phone).param("email", request.contactEmail())
                        .param("reg", request.registrationNumber()).param("code", References.digits(6))
                        .param("by", subject).update();
            if (inserted == 1) break;
            if (attempt > 5) throw ApiException.conflict("retry", "Could not allocate a merchant code; retry");
        }
        for (String bucket : BUCKETS) ledger.open("merchant", id, bucket, Ledger.GHS);
        audit.record(subject, "merchant.applied", "merchant:" + id, Map.of("kind", request.kind()));
        // Every merchant is PEP-screened, whether its owner applied or a marketplace provisioned it.
        if (events != null) {
            events.publishEvent(new com.elepay.common.SubjectOnboarded("merchant", id, request.legalName()));
        }
        return id;
    }

    @GetMapping("/merchants")
    public List<MerchantView> mine() {
        Actor actor = Actor.current();
        if (actor.isApiKey()) return List.of(view(actor.apiKeyMerchant(), "api_key"));
        return db.sql("""
                SELECT m.id, m.legal_name, m.trading_name, m.kind, m.status, m.merchant_code,
                       m.fee_bps, m.fee_fixed, m.settlement_delay_hours, mm.role
                FROM merchant_member mm
                JOIN merchant m ON m.id = mm.merchant_id
                WHERE mm.subject = :s
                ORDER BY mm.created_at""")
                .param("s", actor.subject())
                .query((rs, i) -> new MerchantView(rs.getObject(1, UUID.class), rs.getString(2), rs.getString(3),
                        rs.getString(4), rs.getString(5), rs.getString(6), rs.getInt(7), rs.getLong(8),
                        rs.getInt(9), rs.getString(10))).list();
    }

    @GetMapping("/merchants/{id}")
    public MerchantView get(@PathVariable UUID id) {
        var a = access.require(id, VIEW);
        return view(id, a.role());
    }

    private MerchantView view(UUID id, String role) {
        return db.sql("""
                SELECT id, legal_name, trading_name, kind, status, merchant_code, fee_bps, fee_fixed, settlement_delay_hours
                FROM merchant WHERE id = :id""").param("id", id)
                .query((rs, i) -> new MerchantView(rs.getObject(1, UUID.class), rs.getString(2), rs.getString(3),
                        rs.getString(4), rs.getString(5), rs.getString(6), rs.getInt(7), rs.getLong(8), rs.getInt(9), role))
                .single();
    }

    @GetMapping("/ops/merchants")
    public List<MerchantView> queue(@RequestParam(required = false) String status) {
        Actor.current().require(com.elepay.identity.Duty.VIEW_MERCHANTS);
        if (status == null || status.isBlank() || "all".equalsIgnoreCase(status)) {
            return db.sql("""
                    SELECT id, legal_name, trading_name, kind, status, merchant_code, fee_bps, fee_fixed, settlement_delay_hours
                    FROM merchant ORDER BY created_at DESC LIMIT 200""")
                    .query((rs, i) -> new MerchantView(rs.getObject(1, UUID.class), rs.getString(2), rs.getString(3),
                            rs.getString(4), rs.getString(5), rs.getString(6), rs.getInt(7), rs.getLong(8),
                            rs.getInt(9), "ops")).list();
        }
        return db.sql("""
                SELECT id, legal_name, trading_name, kind, status, merchant_code, fee_bps, fee_fixed, settlement_delay_hours
                FROM merchant WHERE status = :s ORDER BY created_at DESC LIMIT 200""").param("s", status)
                .query((rs, i) -> new MerchantView(rs.getObject(1, UUID.class), rs.getString(2), rs.getString(3),
                        rs.getString(4), rs.getString(5), rs.getString(6), rs.getInt(7), rs.getLong(8),
                        rs.getInt(9), "ops")).list();
    }

    @PostMapping("/ops/merchants/{id}/review")
    @Transactional
    public MerchantView review(@PathVariable UUID id, @Valid @RequestBody Review request) {
        Actor actor = Actor.current();
        actor.requireOnboarding();
        String createdBy = db.sql("SELECT created_by FROM merchant WHERE id = :id").param("id", id)
                .query(String.class).optional().orElseThrow(() -> ApiException.notFound("Merchant not found"));
        if (createdBy.equals(actor.subject())) {
            throw ApiException.forbidden("The person who created the merchant cannot review it");
        }
        String currentStatus = db.sql("SELECT status FROM merchant WHERE id = :id").param("id", id).query(String.class).single();
        if (!"pending_review".equals(currentStatus)) {
            dualControl.hold("FEE_SCHEDULE_CHANGE", "merchant", id.toString(), id,
                    Map.of("decision", request.decision(), "feeBps", String.valueOf(request.feeBps()),
                            "feeFixed", String.valueOf(request.feeFixed()),
                            "settlementDelayHours", String.valueOf(request.settlementDelayHours())),
                    request.note(), actor);
        }
        String status = switch (request.decision()) {
            case "approve" -> "active";
            case "reject" -> "rejected";
            default -> "suspended";
        };
        int updated = db.sql("""
                UPDATE merchant SET status = :status, reviewed_by = :by, reviewed_at = now(), review_note = :note,
                       fee_bps = coalesce(:bps, fee_bps), fee_fixed = coalesce(:fixed, fee_fixed),
                       settlement_delay_hours = coalesce(:delay, settlement_delay_hours)
                WHERE id = :id""")
                .param("status", status).param("by", actor.subject()).param("note", request.note())
                .param("bps", request.feeBps()).param("fixed", request.feeFixed())
                .param("delay", request.settlementDelayHours()).param("id", id).update();
        if (updated == 0) throw ApiException.notFound("Merchant not found");
        audit.record(actor.subject(), "merchant.reviewed", "merchant:" + id, Map.of("decision", request.decision(),
                "feeBps", String.valueOf(request.feeBps()), "feeFixed", String.valueOf(request.feeFixed())));
        return view(id, "ops");
    }

    // ---- branches and members ---------------------------------------------------------------

    @PostMapping("/merchants/{id}/branches")
    @Transactional
    public Branch addBranch(@PathVariable UUID id, @Valid @RequestBody BranchRequest request) {
        var a = access.require(id, MANAGE);
        UUID branch = UUID.randomUUID();
        db.sql("INSERT INTO merchant_branch (id, merchant_id, name) VALUES (:id, :m, :n)")
                .param("id", branch).param("m", id).param("n", request.name()).update();
        audit.record(a.actor().subject(), "merchant.branch_added", "merchant:" + id, Map.of("branch", branch.toString()));
        return new Branch(branch, request.name(), true);
    }

    public record Locality(@jakarta.validation.constraints.NotBlank @jakarta.validation.constraints.Size(max = 80) String city,
                           @jakarta.validation.constraints.Size(max = 10) String region,
                           @jakarta.validation.constraints.NotBlank @jakarta.validation.constraints.Pattern(regexp = "[A-Z]{2}") String country) {}

    @PutMapping("/merchants/{id}/locality")
    @Transactional
    public Map<String, String> merchantLocality(@PathVariable UUID id, @Valid @RequestBody Locality request) {
        access.require(id, MANAGE);
        db.sql("UPDATE merchant SET city = :city, region = :region, country = :country WHERE id = :id")
                .param("city", request.city()).param("region", request.region()).param("country", request.country())
                .param("id", id).update();
        return Map.of("status", "saved");
    }

    @PutMapping("/merchants/{id}/branches/{branchId}/locality")
    @Transactional
    public Map<String, String> branchLocality(@PathVariable UUID id, @PathVariable UUID branchId,
                                              @Valid @RequestBody Locality request) {
        access.require(id, MANAGE);
        if (!access.branchBelongs(id, branchId)) throw ApiException.notFound("Branch not found");
        db.sql("UPDATE merchant_branch SET city = :city, region = :region, country = :country WHERE id = :id")
                .param("city", request.city()).param("region", request.region()).param("country", request.country())
                .param("id", branchId).update();
        return Map.of("status", "saved");
    }

    @PutMapping("/merchants/{id}/settlement-destinations/{destination}/locality")
    @Transactional
    public Map<String, String> destinationLocality(@PathVariable UUID id, @PathVariable UUID destination,
                                                   @Valid @RequestBody Locality request) {
        access.require(id, MANAGE);
        int updated = db.sql("""
                UPDATE settlement_destination SET city = :city, region = :region, country = :country
                WHERE id = :d AND owner_type = 'merchant' AND owner_id = :m""")
                .param("city", request.city()).param("region", request.region()).param("country", request.country())
                .param("d", destination).param("m", id).update();
        if (updated == 0) throw ApiException.notFound("Destination not found");
        return Map.of("status", "saved");
    }

    @GetMapping("/merchants/{id}/branches")
    public List<Branch> branches(@PathVariable UUID id) {
        access.require(id, VIEW);
        return db.sql("SELECT id, name, active FROM merchant_branch WHERE merchant_id = :m ORDER BY name").param("m", id)
                .query((rs, i) -> new Branch(rs.getObject(1, UUID.class), rs.getString(2), rs.getBoolean(3))).list();
    }

    @PutMapping("/merchants/{id}/members/{subject}")
    @Transactional
    public MemberView putMember(@PathVariable UUID id, @PathVariable String subject, @Valid @RequestBody Member request) {
        var a = access.require(id, MANAGE);
        boolean callerCanManageOwner = "owner".equals(a.role()) || a.actor().isOpsAdmin();
        if ("owner".equals(request.role()) && !callerCanManageOwner) {
            throw ApiException.forbidden("Only an owner or platform admin can add owners");
        }
        if ((request.role().equals("cashier") || request.role().equals("waiter")) == (request.branchId() == null)) {
            throw ApiException.badRequest("branch_required", "Cashiers and waiters need a branch; other roles cannot be branch-scoped");
        }
        if (request.branchId() != null && !access.branchBelongs(id, request.branchId())) {
            throw ApiException.badRequest("unknown_branch", "Branch not found");
        }
        if (subject.equals(a.actor().subject())) throw ApiException.badRequest("self_change", "You cannot change your own role");

        db.sql("SELECT id FROM merchant WHERE id = :m FOR UPDATE")
                .param("m", id).query(UUID.class).optional()
                .orElseThrow(() -> ApiException.notFound("Merchant not found"));
        String existingRole = db.sql("SELECT role FROM merchant_member WHERE merchant_id = :m AND subject = :s FOR UPDATE")
                .param("m", id).param("s", subject)
                .query(String.class).optional().orElse(null);
        if ("owner".equals(existingRole)) {
            if (!callerCanManageOwner) {
                throw ApiException.forbidden("Only an owner or platform admin can modify an owner's role");
            }
            if (!"owner".equals(request.role())) {
                Long ownerCount = db.sql("SELECT COUNT(*) FROM merchant_member WHERE merchant_id = :m AND role = 'owner'")
                        .param("m", id).query(Long.class).single();
                if (ownerCount != null && ownerCount <= 1) {
                    throw ApiException.conflict("last_owner", "Cannot demote the last owner of a merchant");
                }
            }
        }

        db.sql("""
                INSERT INTO merchant_member (merchant_id, subject, role, branch_id) VALUES (:m, :s, :r, :b)
                ON CONFLICT (merchant_id, subject) DO UPDATE SET role = EXCLUDED.role, branch_id = EXCLUDED.branch_id""")
                .param("m", id).param("s", subject).param("r", request.role()).param("b", request.branchId()).update();
        audit.record(a.actor().subject(), "merchant.member_set", "merchant:" + id,
                Map.of("member", subject, "role", request.role(), "branch", String.valueOf(request.branchId())));
        return new MemberView(subject, request.role(), request.branchId());
    }

    @DeleteMapping("/merchants/{id}/members/{subject}")
    @Transactional
    public Map<String, String> removeMember(@PathVariable UUID id, @PathVariable String subject) {
        var a = access.require(id, MANAGE);
        if (subject.equals(a.actor().subject())) throw ApiException.badRequest("self_change", "You cannot remove yourself");
        db.sql("SELECT id FROM merchant WHERE id = :m FOR UPDATE")
                .param("m", id).query(UUID.class).optional()
                .orElseThrow(() -> ApiException.notFound("Merchant not found"));
        String existingRole = db.sql("SELECT role FROM merchant_member WHERE merchant_id = :m AND subject = :s FOR UPDATE")
                .param("m", id).param("s", subject)
                .query(String.class).optional().orElse(null);
        if ("owner".equals(existingRole)) {
            boolean callerCanManageOwner = "owner".equals(a.role()) || a.actor().isOpsAdmin();
            if (!callerCanManageOwner) {
                throw ApiException.forbidden("Only an owner or platform admin can remove an owner");
            }
            Long ownerCount = db.sql("SELECT COUNT(*) FROM merchant_member WHERE merchant_id = :m AND role = 'owner'")
                    .param("m", id).query(Long.class).single();
            if (ownerCount != null && ownerCount <= 1) {
                throw ApiException.conflict("last_owner", "Cannot remove the last owner of a merchant");
            }
            db.sql("DELETE FROM merchant_member WHERE merchant_id = :m AND subject = :s")
                    .param("m", id).param("s", subject).update();
        } else {
            db.sql("DELETE FROM merchant_member WHERE merchant_id = :m AND subject = :s AND role <> 'owner'")
                    .param("m", id).param("s", subject).update();
        }
        audit.record(a.actor().subject(), "merchant.member_removed", "merchant:" + id, Map.of("member", subject));
        return Map.of("status", "removed");
    }

    @GetMapping("/merchants/{id}/members")
    public List<MemberView> members(@PathVariable UUID id) {
        access.require(id, MANAGE);
        return db.sql("SELECT subject, role, branch_id FROM merchant_member WHERE merchant_id = :m ORDER BY created_at")
                .param("m", id).query((rs, i) -> new MemberView(rs.getString(1), rs.getString(2),
                        rs.getObject(3, UUID.class))).list();
    }

    // ---- settlement destinations ----------------------------------------------------------

    @PostMapping("/merchants/{id}/settlement-destinations")
    @Transactional
    public Destination addDestination(@PathVariable UUID id, @Valid @RequestBody DestinationRequest request) {
        var a = access.require(id, MANAGE);
        a.actor().requireUser();
        return registerDestination(id, request, a.actor().subject());
    }

    Destination registerDestination(UUID id, DestinationRequest request, String subject) {
        String account = request.accountNumber();
        if (request.type().equals("momo")) {
            if (request.network() == null || !momoNetworks.contains(request.network())) throw ApiException.badRequest("invalid_network", "Choose a network from " + String.join(", ", momoNetworks));
            account = References.msisdn(account);
        } else if (!account.matches("[0-9]{6,34}")) {
            throw ApiException.badRequest("invalid_account", "Enter the full bank account number");
        }
        var check = verifications.verify(request.type(), request.network(), account);
        if (check.outcome() == com.elepay.rails.NameVerification.Outcome.NOT_FOUND) {
            throw ApiException.unprocessable("account_not_found", "The receiving network did not find this account");
        }
        String legalName = db.sql("SELECT legal_name FROM merchant WHERE id = :id").param("id", id).query(String.class).single();
        int nameScore = NameMatch.score(legalName, check.name());
        boolean networkVerified = check.outcome() == com.elepay.rails.NameVerification.Outcome.VERIFIED;
        boolean nameOk = !destinationNameMatchRequired || nameScore >= destinationNameMatchMinScore;
        boolean verified = networkVerified && nameOk;
        UUID dest = UUID.randomUUID();
        // A client may only lengthen the hold. Zero or a shorter value cannot clear the server minimum.
        int requestedHours = request.coolingOffHours() == null ? destinationCoolingOffHours : request.coolingOffHours();
        int effectiveCoolingHours = Math.max(destinationCoolingOffHours, Math.max(requestedHours, 0));
        java.time.OffsetDateTime coolingOffUntil = effectiveCoolingHours > 0
                ? java.time.OffsetDateTime.now().plusHours(effectiveCoolingHours)
                : null;
        boolean requireOob = destinationOobRequired || Boolean.TRUE.equals(request.requireOob());
        String oobStatus = requireOob ? "pending_oob" : "confirmed";
        String oobToken = References.digits(6);
        String oobHash = codeHasher.hash(OOB_PURPOSE, dest.toString(), oobToken);
        java.time.OffsetDateTime oobExpires = requireOob ? java.time.OffsetDateTime.now().plusMinutes(destinationOobTtlMinutes) : null;
        if (requireOob) {
            String phone = access.contactPhone(id).orElse(null);
            String email = db.sql("SELECT contact_email FROM merchant WHERE id = :id").param("id", id)
                    .query(String.class).optional().orElse(null);
            oobDelivery.send(phone, email, oobToken);
        }

        db.sql("""
                INSERT INTO settlement_destination (id, owner_type, owner_id, type, network, account_number, account_name,
                    created_by, verification, verified_name, verified_by, cooling_off_until, oob_verification_status,
                    oob_token_hash, oob_confirmed_at, oob_expires_at, name_match_score, updated_at)
                VALUES (:id, 'merchant', :m, :type, :network, :account, :name, :by, :v, :vname, :vby,
                        :cooling, :oobStatus, :oobHash, :oobAt, :oobExp, :score, now())""")
                .param("id", dest).param("m", id).param("type", request.type()).param("network", request.network())
                .param("account", account).param("name", request.accountName()).param("by", subject)
                .param("v", verified ? "verified" : "unverified").param("vname", check.name())
                .param("vby", verified ? "network:" + check.source() : null)
                .param("cooling", coolingOffUntil)
                .param("oobStatus", oobStatus)
                .param("oobHash", oobHash)
                .param("oobAt", requireOob ? null : java.time.OffsetDateTime.now())
                .param("oobExp", oobExpires)
                .param("score", nameScore)
                .update();
        audit.record(subject, "merchant.destination_added", "merchant:" + id,
                Map.of("destination", dest.toString(), "type", request.type(), "network", request.network(),
                        "accountLast4", account.substring(account.length() - 4),
                        "coolingOffHours", String.valueOf(effectiveCoolingHours),
                        "nameMatchScore", String.valueOf(nameScore)));
        outbox.publish("merchant", id, "merchant.destination_added",
                Map.of("destination", dest.toString(), "network", request.network(), "oob", oobStatus),
                java.util.List.of(id));
        return new Destination(dest, request.type(), request.network(), account, request.accountName(), "active",
                verified ? "verified" : "unverified", check.name(), coolingOffUntil, oobStatus);
    }

    @PostMapping("/merchants/{id}/settlement-destinations/{destination}/confirm-oob")
    @Transactional(noRollbackFor = ApiException.class)
    public Map<String, Object> confirmOob(@PathVariable UUID id, @PathVariable UUID destination,
                                          @RequestBody(required = false) OobConfirmRequest request) {
        var a = access.require(id, MANAGE);
        a.actor().requireUser();
        return confirmDestination(id, destination, request, a.actor().subject());
    }

    Map<String, Object> confirmDestination(UUID id, UUID destination, OobConfirmRequest request, String subject) {
        var rowOpt = db.sql("""
                SELECT oob_token_hash, cooling_off_until, COALESCE(oob_attempts, 0), oob_expires_at
                FROM settlement_destination
                WHERE id = :d AND owner_type = 'merchant' AND owner_id = :m AND status = 'active'
                FOR UPDATE""")
                .param("d", destination).param("m", id)
                .query((rs, i) -> new Object[]{rs.getString(1), rs.getObject(2, java.time.OffsetDateTime.class),
                        rs.getInt(3), rs.getObject(4, java.time.OffsetDateTime.class)})
                .optional();
        if (rowOpt.isEmpty()) throw ApiException.notFound("Destination not found");
        String storedHash = (String) rowOpt.get()[0];
        int attempts = (Integer) rowOpt.get()[2];
        java.time.OffsetDateTime oobExpires = (java.time.OffsetDateTime) rowOpt.get()[3];
        if (attempts >= destinationOobMaxAttempts) throw ApiException.forbidden("Out-of-band confirmation is locked");
        if (request == null || request.token() == null || request.token().isBlank() || storedHash == null) {
            throw ApiException.badRequest("oob_token_required", "Enter the confirmation code sent to the merchant contact");
        }
        if (oobExpires != null && oobExpires.isBefore(java.time.OffsetDateTime.now())) {
            throw ApiException.forbidden("The confirmation code has expired");
        }
        String presented = request.token().trim();
        // Legacy unkeyed hashes are accepted only for codes sent before keyed hashing; they expire within the OOB TTL.
        String legacy = com.elepay.common.SecretCodeHasher.isKeyedFormat(storedHash)
                ? null : com.elepay.common.Idempotency.sha256(presented);
        if (!codeHasher.matches(storedHash, OOB_PURPOSE, destination.toString(), presented, legacy)) {
            db.sql("UPDATE settlement_destination SET oob_attempts = oob_attempts + 1, updated_at = now() WHERE id = :d")
                    .param("d", destination).update();
            throw ApiException.forbidden("Invalid out-of-band confirmation token");
        }
        int effectiveCoolingHours = destinationCoolingOffHours;
        java.time.OffsetDateTime existingCooling = (java.time.OffsetDateTime) rowOpt.get()[1];
        java.time.OffsetDateTime minCooling = effectiveCoolingHours > 0
                ? java.time.OffsetDateTime.now().plusHours(effectiveCoolingHours)
                : existingCooling;
        java.time.OffsetDateTime coolingOffUntil = (existingCooling != null && minCooling != null && existingCooling.isAfter(minCooling))
                ? existingCooling
                : minCooling;
        db.sql("""
                UPDATE settlement_destination
                SET oob_verification_status = 'confirmed',
                    oob_confirmed_at = now(),
                    cooling_off_until = :cooling,
                    updated_at = now()
                WHERE id = :d AND owner_type = 'merchant' AND owner_id = :m""")
                .param("cooling", coolingOffUntil).param("d", destination).param("m", id).update();
        audit.record(subject, "merchant.destination_oob_confirmed", "merchant:" + id,
                Map.of("destination", destination.toString()));
        return Map.of("destinationId", destination, "oobVerificationStatus", "confirmed",
                "coolingOffUntil", String.valueOf(coolingOffUntil));
    }

    @PostMapping("/merchants/{id}/settlement-destinations/{destination}/resend-oob")
    @Transactional
    public Map<String, Object> resendOob(@PathVariable UUID id, @PathVariable UUID destination) {
        var a = access.require(id, MANAGE);
        a.actor().requireUser();
        return resendDestination(id, destination, a.actor().subject());
    }

    Map<String, Object> resendDestination(UUID id, UUID destination, String subject) {
        var rowOpt = db.sql("""
                SELECT oob_verification_status, COALESCE(oob_attempts, 0), updated_at, COALESCE(oob_resend_count, 0)
                FROM settlement_destination
                WHERE id = :d AND owner_type = 'merchant' AND owner_id = :m AND status = 'active'
                FOR UPDATE""")
                .param("d", destination).param("m", id)
                .query((rs, i) -> new Object[]{
                        rs.getString(1),
                        rs.getInt(2),
                        rs.getObject(3, java.time.OffsetDateTime.class),
                        rs.getInt(4)})
                .optional();
        if (rowOpt.isEmpty()) throw ApiException.notFound("Destination not found");
        String status = (String) rowOpt.get()[0];
        int attempts = (Integer) rowOpt.get()[1];
        java.time.OffsetDateTime updatedAt = (java.time.OffsetDateTime) rowOpt.get()[2];
        int resendCount = (Integer) rowOpt.get()[3];
        if ("confirmed".equals(status)) {
            return Map.of("destinationId", destination, "oobVerificationStatus", "confirmed", "resent", false);
        }
        if (attempts >= destinationOobMaxAttempts || resendCount >= destinationOobMaxResends) {
            throw ApiException.forbidden("Out-of-band confirmation is locked; remove and re-add the destination");
        }
        java.time.OffsetDateTime now = java.time.OffsetDateTime.now();
        if (updatedAt != null && updatedAt.plusSeconds(destinationOobResendCooldownSeconds).isAfter(now)) {
            throw ApiException.tooManyRequests("Please wait " + destinationOobResendCooldownSeconds + " seconds before requesting another confirmation code");
        }
        String oobToken = References.digits(6);
        String oobHash = codeHasher.hash(OOB_PURPOSE, destination.toString(), oobToken);
        java.time.OffsetDateTime oobExpires = now.plusMinutes(destinationOobTtlMinutes);
        String phone = access.contactPhone(id).orElse(null);
        String email = db.sql("SELECT contact_email FROM merchant WHERE id = :id").param("id", id)
                .query(String.class).optional().orElse(null);
        var receipt = oobDelivery.send(phone, email, oobToken);
        db.sql("""
                UPDATE settlement_destination
                SET oob_token_hash = :oobHash,
                    oob_expires_at = :oobExp,
                    oob_resend_count = COALESCE(oob_resend_count, 0) + 1,
                    updated_at = now()
                WHERE id = :d AND owner_type = 'merchant' AND owner_id = :m""")
                .param("oobHash", oobHash).param("oobExp", oobExpires)
                .param("d", destination).param("m", id).update();
        audit.record(subject, "merchant.destination_oob_resent", "merchant:" + id,
                Map.of("destination", destination.toString(),
                        "emailSent", String.valueOf(receipt.emailSent()),
                        "smsSent", String.valueOf(receipt.smsSent())));
        return Map.of(
                "destinationId", destination,
                "oobVerificationStatus", "pending_oob",
                "resent", true,
                "emailSent", receipt.emailSent(),
                "smsSent", receipt.smsSent(),
                "maskedEmail", receipt.maskedEmail() == null ? "" : receipt.maskedEmail(),
                "maskedPhone", receipt.maskedPhone() == null ? "" : receipt.maskedPhone()
        );
    }

    @DeleteMapping("/merchants/{id}/settlement-destinations/{destination}")
    @Transactional
    public Map<String, String> removeDestination(@PathVariable UUID id, @PathVariable UUID destination) {
        var a = access.require(id, MANAGE);
        a.actor().requireUser();
        int updated = db.sql("""
                UPDATE settlement_destination SET status = 'removed', updated_at = now()
                WHERE id = :d AND owner_type = 'merchant' AND owner_id = :m AND status = 'active'""")
                .param("d", destination).param("m", id).update();
        if (updated == 0) throw ApiException.notFound("Destination not found");
        audit.record(a.actor().subject(), "merchant.destination_removed", "merchant:" + id,
                Map.of("destination", destination.toString()));
        return Map.of("status", "removed");
    }

    @GetMapping("/merchants/{id}/settlement-destinations")
    public List<Destination> destinations(@PathVariable UUID id) {
        access.require(id, FINANCE_VIEW);
        return db.sql("""
                SELECT id, type, network, account_number, account_name, status, verification, verified_name,
                       cooling_off_until, COALESCE(oob_verification_status, 'confirmed')
                FROM settlement_destination
                WHERE owner_type = 'merchant' AND owner_id = :m AND status = 'active' ORDER BY created_at""")
                .param("m", id).query((rs, i) -> new Destination(rs.getObject(1, UUID.class), rs.getString(2),
                        rs.getString(3), rs.getString(4), rs.getString(5), rs.getString(6), rs.getString(7),
                        rs.getString(8), rs.getObject(9, java.time.OffsetDateTime.class), rs.getString(10))).list();
    }

    /** Operations verify a destination from documents when no network name enquiry is available. */
    @PostMapping("/ops/merchants/{id}/settlement-destinations/{destination}/verify")
    @Transactional
    public Map<String, String> verifyDestination(@PathVariable UUID id, @PathVariable UUID destination) {
        Actor actor = Actor.current();
        actor.requireOnboarding();
        dualControl.hold("DESTINATION_OPS_VERIFY", "settlement_destination", destination.toString(), id,
                Map.of("merchantId", id.toString(), "destinationId", destination.toString()),
                "verify settlement destination", actor);
        int updated = db.sql("""
                UPDATE settlement_destination SET verification = 'verified', verified_by = :by,
                       verified_name = coalesce(verified_name, account_name),
                       oob_verification_status = 'confirmed',
                       updated_at = now()
                WHERE id = :d AND owner_type = 'merchant' AND owner_id = :m AND status = 'active'""")
                .param("by", "ops:" + actor.subject()).param("d", destination).param("m", id).update();
        if (updated == 0) throw ApiException.notFound("Destination not found");
        audit.record(actor.subject(), "merchant.destination_verified", "merchant:" + id, Map.of("destination", destination.toString()));
        return Map.of("verification", "verified");
    }

    // ---- marketplaces ---------------------------------------------------------------------

    @PostMapping("/merchants/{id}/sellers")
    @Transactional
    public Seller invite(@PathVariable UUID id, @Valid @RequestBody SellerInvite request) {
        var a = access.require(id, MANAGE);
        var marketplace = access.find(id).orElseThrow();
        if (!marketplace.kind().equals("marketplace")) throw ApiException.conflict("not_marketplace", "Only marketplaces add sellers");
        var seller = access.findByCode(request.merchantCode())
                .orElseThrow(() -> ApiException.notFound("No merchant uses this code"));
        if (seller.id().equals(id)) throw ApiException.badRequest("self", "A marketplace cannot sell to itself");
        db.sql("INSERT INTO marketplace_seller (marketplace_id, seller_id) VALUES (:m, :s) ON CONFLICT DO NOTHING")
                .param("m", id).param("s", seller.id()).update();
        audit.record(a.actor().subject(), "marketplace.seller_invited", "merchant:" + id, Map.of("seller", seller.id().toString()));
        return sellers(id).stream().filter(s -> s.merchantId().equals(seller.id())).findFirst().orElseThrow();
    }

    @PostMapping("/merchants/{id}/marketplaces/{marketplace}/accept")
    @Transactional
    public Map<String, String> accept(@PathVariable UUID id, @PathVariable UUID marketplace) {
        var a = access.require(id, MANAGE);
        int updated = db.sql("""
                UPDATE marketplace_seller SET status = 'active'
                WHERE marketplace_id = :m AND seller_id = :s AND status = 'invited'""")
                .param("m", marketplace).param("s", id).update();
        if (updated == 0) throw ApiException.notFound("No pending invitation");
        audit.record(a.actor().subject(), "marketplace.seller_accepted", "merchant:" + id, Map.of("marketplace", marketplace.toString()));
        return Map.of("status", "active");
    }

    @GetMapping("/merchants/{id}/sellers")
    public List<Seller> listSellers(@PathVariable UUID id) {
        access.require(id, VIEW);
        return sellers(id);
    }

    private List<Seller> sellers(UUID marketplace) {
        return db.sql("""
                SELECT m.id, m.trading_name, m.kind, s.status FROM marketplace_seller s JOIN merchant m ON m.id = s.seller_id
                WHERE s.marketplace_id = :m ORDER BY m.trading_name""").param("m", marketplace)
                .query((rs, i) -> new Seller(rs.getObject(1, UUID.class), rs.getString(2), rs.getString(3),
                        rs.getString(4))).list();
    }

    // ---- balances, keys, webhooks ---------------------------------------------------------

    @GetMapping("/merchants/{id}/balances")
    public Balances balances(@PathVariable UUID id) {
        access.require(id, FINANCE_VIEW);
        return new Balances(id, Ledger.GHS,
                ledger.balance(Ledger.code("merchant", id, "pending", Ledger.GHS)),
                ledger.balance(Ledger.code("merchant", id, "available", Ledger.GHS)),
                ledger.balance(Ledger.code("merchant", id, "reserved", Ledger.GHS)));
    }

    @PostMapping("/merchants/{id}/api-keys")
    public ApiKeys.Created createKey(@PathVariable UUID id, @Valid @RequestBody KeyRequest request) {
        var a = access.require(id, MANAGE);
        a.actor().requireUser();
        var created = apiKeys.create(id, request.label(), request.scopes(), request.keyType(),
                request.allowedIps(), a.actor().subject());
        audit.record(a.actor().subject(), "merchant.api_key_created", "merchant:" + id,
                Map.of("prefix", created.prefix(), "scopes", String.join(",", created.scopes()),
                        "keyType", created.keyType()));
        return created;
    }

    @GetMapping("/merchants/{id}/api-keys")
    public List<ApiKeys.Listed> keys(@PathVariable UUID id) {
        access.require(id, MANAGE);
        return apiKeys.list(id);
    }

    @DeleteMapping("/merchants/{id}/api-keys/{key}")
    public Map<String, String> revokeKey(@PathVariable UUID id, @PathVariable UUID key) {
        var a = access.require(id, MANAGE);
        if (!apiKeys.revoke(id, key)) throw ApiException.notFound("API key not found");
        audit.record(a.actor().subject(), "merchant.api_key_revoked", "merchant:" + id, Map.of("key", key.toString()));
        return Map.of("status", "revoked");
    }

    @PostMapping("/merchants/{id}/webhooks")
    public Webhooks.Endpoint addWebhook(@PathVariable UUID id, @Valid @RequestBody WebhookRequest request) {
        var a = access.require(id, MANAGE);
        a.actor().requireUser();
        var endpoint = webhooks.register(id, request.url());
        audit.record(a.actor().subject(), "merchant.webhook_added", "merchant:" + id, Map.of("url", request.url()));
        return endpoint;
    }

    @GetMapping("/merchants/{id}/webhooks")
    public List<Webhooks.Endpoint> listWebhooks(@PathVariable UUID id) {
        access.require(id, MANAGE);
        return webhooks.list(id);
    }

    // ---- delegation and event recovery ------------------------------------------------------

    @PutMapping("/merchants/{id}/delegations/{delegate}")
    @Transactional
    public DelegationView delegate(@PathVariable UUID id, @PathVariable UUID delegate, @Valid @RequestBody Delegation request) {
        var a = access.require(id, MANAGE);
        a.actor().requireUser();
        var target = access.find(delegate).orElseThrow(() -> ApiException.notFound("Delegate merchant not found"));
        if (delegate.equals(id)) throw ApiException.badRequest("self", "A merchant cannot delegate to itself");
        db.sql("DELETE FROM merchant_delegation WHERE merchant_id = :m AND delegate_id = :d").param("m", id).param("d", delegate).update();
        for (String permission : request.permissions().stream().distinct().toList()) {
            db.sql("INSERT INTO merchant_delegation (merchant_id, delegate_id, permission, granted_by) VALUES (:m, :d, :p, :by)")
                    .param("m", id).param("d", delegate).param("p", permission).param("by", a.actor().subject()).update();
        }
        audit.record(a.actor().subject(), "merchant.delegation_set", "merchant:" + id,
                Map.of("delegate", delegate.toString(), "permissions", String.join(",", request.permissions())));
        return new DelegationView(id, delegate, target.tradingName(), request.permissions().stream().distinct().sorted().toList());
    }

    @DeleteMapping("/merchants/{id}/delegations/{delegate}")
    @Transactional
    public Map<String, String> revokeDelegation(@PathVariable UUID id, @PathVariable UUID delegate) {
        var a = access.require(id, MANAGE);
        db.sql("DELETE FROM merchant_delegation WHERE merchant_id = :m AND delegate_id = :d").param("m", id).param("d", delegate).update();
        audit.record(a.actor().subject(), "merchant.delegation_revoked", "merchant:" + id, Map.of("delegate", delegate.toString()));
        return Map.of("status", "revoked");
    }

    /**
     * Event recovery: every outbox event that concerns this merchant, in
     * delivery order, after {@code after} (a sequence number). Integrations
     * page through this to recover missed webhooks.
     */
    @GetMapping("/merchants/{id}/events")
    public List<Event> events(@PathVariable UUID id, @RequestParam(defaultValue = "0") long after,
                              @RequestParam(defaultValue = "100") int limit) {
        var a = access.require(id, VIEW);
        if (a.branchScoped()) {
            throw ApiException.forbidden("Merchant-wide event recovery is not available to branch-scoped staff");
        }
        return outbox.eventsFor(id, after, limit).stream().map(e -> new Event(e.id(), e.sequence(), e.type(),
                e.aggregateId(), e.createdAt(), json.readTree(e.payload()))).toList();
    }
}
