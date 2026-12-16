package com.elepay.rails;

import com.elepay.common.ApiException;
import com.elepay.identity.Actor;
import com.elepay.security.DualControl;
import java.util.*;
import org.springframework.web.bind.annotation.*;

/**
 * Public and internal endpoints for partner rails:
 * - Card BIN lookups (Algorithm 017)
 * - Card tokenization (Algorithm 019)
 * - Smart routing resolution (Algorithm 014)
 * - Network health indicators (Algorithm 016)
 */
@RestController
public class RailEndpoints {
    private final CardBinLookupService binService;
    private final CardTokenVault vault;
    private final SmartPaymentRouter router;
    private final NetworkHealthDetector health;
    private final CustodianBankBackstopService custodianBackstop;
    private final DualControl dualControl;
    private final RailRegistry railRegistry;
    private com.elepay.common.SettingValues settings = com.elepay.common.SettingValues.DEFAULTS;

    /** Business values (fees, limits) come from the console, never the environment. */
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    void setPlatformSettings(com.elepay.common.PlatformSettings platformSettings) {
        this.settings = com.elepay.common.SettingValues.orDefaults(platformSettings);
    }
    private final int maxCardholderNameLength;

    @org.springframework.beans.factory.annotation.Autowired
    public RailEndpoints(
            CardBinLookupService binService,
            CardTokenVault vault,
            SmartPaymentRouter router,
            NetworkHealthDetector health,
            DualControl dualControl,
            @org.springframework.beans.factory.annotation.Autowired(required = false) CustodianBankBackstopService custodianBackstop,
            @org.springframework.beans.factory.annotation.Autowired(required = false) RailRegistry railRegistry,
            @org.springframework.beans.factory.annotation.Value("${elepay.rails.card.max-cardholder-name-length:200}") int maxCardholderNameLength
    ) {
        this.binService = binService;
        this.vault = vault;
        this.router = router;
        this.health = health;
        this.dualControl = dualControl;
        this.custodianBackstop = custodianBackstop;
        this.railRegistry = railRegistry;
        this.maxCardholderNameLength = Math.max(1, maxCardholderNameLength);
    }

    // --- Card BIN Lookup (017) ---
    @GetMapping("/v1/rails/card/bins/{bin}")
    public CardBinLookupService.CardBin lookupBin(@PathVariable String bin) {
        return binService.lookup(bin)
                .orElseThrow(() -> ApiException.notFound("bin_not_found", "Card BIN not recognized in versioned database"));
    }

    // --- Card Tokenization (019) ---
    public record TokenizeRequest(
            String pan,
            int expiryMonth,
            int expiryYear,
            String cardholderName,
            String cvv
    ) {}

    @PostMapping("/v1/rails/card/tokens")
    public CardTokenVault.TokenizedCard tokenizeCard(@RequestBody TokenizeRequest req) {
        Actor actor = Actor.optional().orElse(null);
        UUID customerId = null;
        if (actor != null && actor.isCustomer()) {
            try {
                customerId = UUID.fromString(actor.subject());
            } catch (Exception ignored) {}
        }
        if (actor == null) throw ApiException.forbidden("Sign in to save a card");
        if (req == null) throw ApiException.badRequest("invalid_request", "Card tokenization payload is required");
        if (req.cardholderName() != null && req.cardholderName().length() > maxCardholderNameLength) {
            throw ApiException.badRequest("invalid_cardholder_name",
                    "Cardholder name must be at most " + maxCardholderNameLength + " characters");
        }
        return vault.tokenize(new CardTokenVault.CardInput(
                req.pan(), req.expiryMonth(), req.expiryYear(), req.cardholderName(), req.cvv(), customerId,
                ownerKey(actor)
        ));
    }

    /** Who owns a card token: the signed-in user, or the merchant behind an API key. */
    static String ownerKey(Actor actor) {
        return actor.isApiKey() ? "merchant:" + actor.apiKeyMerchant() : actor.subject();
    }

    /**
     * Only the owner (or authorised operations) can see or revoke a card token; others get 404, not a
     * hint it exists. Reads need a support-capable ops role; revocation needs risk/compliance.
     */
    private void requireOwner(String token, boolean revoke) {
        Actor actor = Actor.current();
        if (actor.isOps()) {
            if (revoke) actor.requireFreezeRisk();
            else actor.requireSupport();
            return;
        }
        String owner = vault.ownerOf(token).orElse(null);
        if (owner == null || !owner.equals(ownerKey(actor))) {
            throw ApiException.notFound("token_not_found", "Card token not found");
        }
    }

    @GetMapping("/v1/rails/card/tokens/{token}")
    public CardTokenVault.TokenizedCard getToken(@PathVariable String token) {
        requireOwner(token, false);
        return vault.findByToken(token)
                .orElseThrow(() -> ApiException.notFound("token_not_found", "Card token not found"));
    }

    @DeleteMapping("/v1/rails/card/tokens/{token}")
    public Map<String, String> revokeToken(@PathVariable String token) {
        requireOwner(token, true);
        vault.revoke(token);
        return Map.of("status", "revoked", "token", token);
    }

    // --- Smart Routing (014) ---
    @GetMapping("/v1/rails/routes/select")
    public SmartPaymentRouter.SelectedRoute selectRoute(
            @RequestParam(defaultValue = "momo") String channel,
            @RequestParam(defaultValue = "") String network,
            @RequestParam(defaultValue = "1000") long amount,
            @RequestParam(defaultValue = "GHS") String currency
    ) {
        if (amount <= 0) {
            throw com.elepay.common.ApiException.badRequest("invalid_amount", "Amount must be positive");
        }
        if (amount > settings.getLong(RailSettings.ROUTE_MAX_AMOUNT)) {
            throw com.elepay.common.ApiException.badRequest("amount_too_large", "Amount exceeds maximum routable limit");
        }
        return router.selectRoute(channel, network, amount, currency);
    }

    // --- Network Health & Circuit Breaker (016) ---
    @GetMapping("/v1/ops/rails/health")
    public java.util.List<NetworkHealthDetector.RailHealth> monitoredRailHealth() {
        Actor.current().requireOps();
        var names = new java.util.TreeSet<>(health.recordedRails());
        if (railRegistry != null) names.addAll(railRegistry.names());
        return names.stream().map(health::getHealth).toList();
    }

    @GetMapping("/v1/ops/rails/health/{rail}")
    public NetworkHealthDetector.RailHealth getHealth(@PathVariable String rail) {
        Actor.current().requireOps();
        if (rail == null || rail.isBlank()) {
            throw ApiException.badRequest("invalid_rail", "Rail name is required");
        }
        boolean known = health.hasRecordedRail(rail)
                || (railRegistry != null && railRegistry.names().contains(rail));
        if (!known) {
            throw ApiException.notFound("rail_not_found", "Unknown payment rail: " + rail);
        }
        return health.getHealth(rail);
    }

    // --- Custodian Bank Trust Safeguarding & Outflow Cap Backstop ---
    public record CustodianConfigRequest(
            Long dailyOutflowCapPesewas,
            Long perPayoutCapPesewas,
            Long minReserveFloorPesewas,
            Long lastReconciledBankBalancePesewas,
            Boolean outflowFrozen
    ) {}

    @GetMapping("/v1/ops/custodian/safeguard-report")
    public CustodianBankBackstopService.CustodianSafeguardReport safeguardReport(
            @RequestParam(defaultValue = "GHS") String currency
    ) {
        Actor.current().require(com.elepay.identity.Duty.VIEW_FINANCE);
        return custodianBackstop.verifyTrustSafeguarding(currency);
    }

    @GetMapping("/v1/ops/custodian/config")
    public CustodianBankBackstopService.TrustAccountConfig getCustodianConfig() {
        Actor.current().require(com.elepay.identity.Duty.VIEW_FINANCE);
        return custodianBackstop.getPrimaryConfig();
    }

    @PutMapping("/v1/ops/custodian/config")
    public CustodianBankBackstopService.TrustAccountConfig updateCustodianConfig(
            @RequestBody CustodianConfigRequest request
    ) {
        Actor actor = Actor.current();
        actor.requireFinance();
        validateCustodianConfig(request);
        dualControl.hold("CUSTODIAN_CONFIG", "custodian", "primary", null, Map.of(
                "dailyOutflowCapPesewas", String.valueOf(request.dailyOutflowCapPesewas()),
                "perPayoutCapPesewas", String.valueOf(request.perPayoutCapPesewas()),
                "minReserveFloorPesewas", String.valueOf(request.minReserveFloorPesewas()),
                "lastReconciledBankBalancePesewas", String.valueOf(request.lastReconciledBankBalancePesewas()),
                "outflowFrozen", String.valueOf(request.outflowFrozen())
        ), "custodian configuration", actor);
        return custodianBackstop.updateConfig(
                request.dailyOutflowCapPesewas(),
                request.perPayoutCapPesewas(),
                request.minReserveFloorPesewas(),
                request.lastReconciledBankBalancePesewas(),
                request.outflowFrozen(),
                actor.subject()
        );
    }

    /** Rejects negative caps/floors and a per-payout cap above the daily cap before any proposal is held. */
    static void validateCustodianConfig(CustodianConfigRequest request) {
        if (request == null) {
            throw ApiException.badRequest("invalid_custodian_config", "Configuration body is required");
        }
        for (Long v : new Long[] {request.dailyOutflowCapPesewas(), request.perPayoutCapPesewas(),
                request.minReserveFloorPesewas(), request.lastReconciledBankBalancePesewas()}) {
            if (v != null && v < 0) {
                throw ApiException.badRequest("invalid_custodian_config", "Caps, floors and balances cannot be negative");
            }
        }
        if (request.dailyOutflowCapPesewas() != null && request.perPayoutCapPesewas() != null
                && request.perPayoutCapPesewas() > request.dailyOutflowCapPesewas()) {
            throw ApiException.badRequest("invalid_custodian_config", "Per-payout cap cannot exceed the daily outflow cap");
        }
    }
}
