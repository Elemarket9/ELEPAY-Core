package com.elepay.identity;

import com.elepay.common.ApiException;
import com.elepay.common.PaymentCustody;
import com.elepay.common.Audit;
import com.elepay.common.OpsQueue;
import com.elepay.common.RedisBreaker;
import java.time.OffsetDateTime;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.ApplicationContext;
import org.springframework.context.annotation.DependsOn;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * Stage 1 Kill-Switch Matrix & <1s Global/Merchant/Module Kill Switches.
 *
 * <p>Provides:
 * <ul>
 *   <li>Route-level non-Stage-1 module kill switches (default-off for lending, virtual-cards,
 *       bill-payments, agent-banking, fx-trading; runtime-togglable for pos, fx, consumer-wallet,
 *       consumer-w2w, ussd, mandates).</li>
 *   <li>Global Payout Kill Switch ({@code elepay:killswitch:global} in Redis + atomic in-memory
 *       {@link AtomicBoolean} + {@code payout_safety_control.emergency_frozen}), stopping all
 *       outbound payouts/withdrawals/transfers in < 1 second.</li>
 *   <li>Merchant Payout Kill Switch ({@code elepay:killswitch:merchants} in Redis + in-memory set
 *       + {@code merchant.payouts_frozen}), stopping payouts for 1 merchant only in < 1 second.</li>
 * </ul>
 */
@Service
@DependsOn("flywayInitializer")
public class KillSwitchService {
    public static final String REDIS_GLOBAL_KEY = "elepay:killswitch:global";
    public static final String REDIS_MERCHANTS_KEY = "elepay:killswitch:merchants";
    public static final String REDIS_MODULE_PREFIX = "elepay:killswitch:module:";

    public static final String CARD_PAYMENTS = "card-payments";
    /**
     * Every mobile money network, whatever it is called. The stored IDs predate network neutrality and are kept so
     * that a switch someone turned off stays off across an upgrade.
     */
    public static final String MOBILE_MONEY_COLLECTIONS = "mtn-collections";
    public static final String MOBILE_MONEY_PAYOUTS = "mtn-payouts";
    public static final String CHECKOUT = "checkout";
    public static final String RESTAURANT = "restaurant";
    /** ELEPAY-processed payments at the till: mobile money prompts, GhQR, card and tap-to-pay. Needs a payments licence. */
    public static final String POS_ELEPAY_TENDERS = "pos-elepay-tenders";
    /** Non-cash payments the restaurant receives directly (own mobile money, own card machine, bank) recorded at the till. */
    public static final String POS_RECORDED_TENDERS = "pos-recorded-tenders";

    /**
     * Switches that move or hold customer funds through ELEPAY. In a non-custodial deployment they are
     * permanently off: {@link #isModuleEnabled} reports false and {@link #setModuleEnabled} refuses to turn
     * them on, whatever Redis or the database says.
     */
    public static final Set<String> CUSTODIAL_ONLY_SWITCHES = Set.of(
            CARD_PAYMENTS, MOBILE_MONEY_COLLECTIONS, MOBILE_MONEY_PAYOUTS, CHECKOUT,
            "consumer-wallet", "consumer-w2w", "ussd", "mandates", "fx", "fx-trading",
            "lending", "virtual-cards", "bill-payments", "agent-banking");

    /**
     * The switch that governs NEW money movement on a rail, or null when none applies. Refunds are never
     * blocked: returning a customer's money must keep working while a rail is switched off.
     */
    public static String railSwitch(String direction, String rail) {
        if (rail == null || direction == null || "refund".equals(direction)) return null;
        return switch (rail.toLowerCase(Locale.ROOT)) {
            case "card" -> CARD_PAYMENTS;
            case "bank", "custodian", "ghqr", "sandbox", "none" -> null;
            // Any other connection is a mobile money network, so one added later is covered from its first payment.
            default -> "charge".equals(direction) ? MOBILE_MONEY_COLLECTIONS
                    : "payout".equals(direction) ? MOBILE_MONEY_PAYOUTS : null;
        };
    }

    /** True unless the rail switch for this direction is off. */
    public boolean isRailAllowed(String direction, String rail) {
        // Non-custodial: no NEW collection or payout on any ELEPAY rail. Refunds of past payments stay open.
        if (isNonCustodialDeployment() && direction != null && !"refund".equals(direction)) {
            return false;
        }
        String key = railSwitch(direction, rail);
        return key == null || isModuleEnabled(key);
    }

    public static final Map<String, String> OPTIONAL_MODULE_CONFIG_BEANS = Map.of(
            "merchanttools", "MerchantToolsModuleConfiguration",
            "lending", "LendingModuleConfiguration",
            "credit", "CreditModuleConfiguration",
            "ussd", "UssdModuleConfiguration",
            "growth", "GrowthModuleConfiguration",
            "bills", "BillsModuleConfiguration",
            "agents", "AgentsModuleConfiguration"
    );

    private final JdbcClient db;
    private final Audit audit;
    private final OpsQueue ops;
    private final StringRedisTemplate redis;
    private final RedisBreaker redisBreaker;
    private volatile ApplicationContext applicationContext;

    private final AtomicBoolean globalFrozen = new AtomicBoolean(false);
    private volatile String globalFreezeReason = null;
    private volatile String globalFrozenBy = null;
    private final Set<UUID> frozenMerchants = ConcurrentHashMap.newKeySet();
    private final Map<UUID, String> merchantFrozenBy = new ConcurrentHashMap<>();
    private final Map<String, Boolean> configuredDefaults;
    private final Map<String, Boolean> moduleStates = new ConcurrentHashMap<>();
    private final Map<String, String> moduleChangedBy = new ConcurrentHashMap<>();
    private final Map<String, String> moduleDisabledBy = new ConcurrentHashMap<>();
    private volatile boolean controlsUnreadable = false;
    private volatile boolean redisObservedHealthy = false;

    private volatile PaymentCustody custody;

    @Autowired(required = false)
    public void setPaymentCustody(PaymentCustody custody) {
        this.custody = custody;
    }

    /** True when this deployment may not move customer funds through ELEPAY at all. */
    public boolean isNonCustodialDeployment() {
        PaymentCustody c = custody;
        return c != null && !c.isDeploymentCustodial();
    }

    private boolean forcedOffByCustody(String key) {
        return key != null && CUSTODIAL_ONLY_SWITCHES.contains(key) && isNonCustodialDeployment();
    }

    /** True when this switch moves or holds funds and the deployment is non-custodial, so it cannot be turned on. */
    public boolean isLockedOffByCustody(String moduleKey) {
        return moduleKey != null && forcedOffByCustody(moduleKey.toLowerCase(Locale.ROOT));
    }

    @Autowired(required = false)
    public void setApplicationContext(ApplicationContext applicationContext) {
        this.applicationContext = applicationContext;
    }

    /** Returns true if the given optional product module's Spring configuration is loaded in the context. */
    public boolean isOptionalModuleLoaded(String optionalModule) {
        if (optionalModule == null) return true;
        String key = optionalModule.toLowerCase(Locale.ROOT);
        String simpleClassName = OPTIONAL_MODULE_CONFIG_BEANS.get(key);
        if (simpleClassName == null) return true;
        ApplicationContext ctx = this.applicationContext;
        if (ctx == null) return true;
        String shortBeanName = Character.toLowerCase(simpleClassName.charAt(0)) + simpleClassName.substring(1);
        String fqnBeanName = "com.elepay." + key + "." + simpleClassName;
        return ctx.containsBean(fqnBeanName) || ctx.containsBean(shortBeanName);
    }

    /** Returns true if the kill-switch module key maps to a loaded module (or core module). */
    public boolean isModuleLoadedForKillSwitch(String moduleKey) {
        if (moduleKey == null) return false;
        String optionalModule = switch (moduleKey.toLowerCase(Locale.ROOT)) {
            case "pos", "restaurant", "merchanttools", POS_ELEPAY_TENDERS, POS_RECORDED_TENDERS -> "merchanttools";
            case "lending" -> "lending";
            case "credit" -> "credit";
            case "ussd" -> "ussd";
            case "growth" -> "growth";
            case "bill-payments", "bills" -> "bills";
            case "agent-banking", "agents" -> "agents";
            default -> null;
        };
        return optionalModule == null || isOptionalModuleLoaded(optionalModule);
    }

    /** Returns true if the optional product module is both loaded in Spring context and enabled via kill switches. */
    public boolean isOptionalModuleActive(String optionalModule) {
        String key = optionalModule.toLowerCase(Locale.ROOT);
        if (!isOptionalModuleLoaded(key)) {
            return false;
        }
        return switch (key) {
            case "merchanttools" -> isModuleEnabled("merchanttools") && isModuleEnabled("pos");
            case "lending" -> isModuleEnabled("lending");
            case "credit" -> isModuleEnabled("lending") && isModuleEnabled("credit");
            case "ussd" -> isModuleEnabled("ussd") && isConsumerWalletEnabled();
            case "growth" -> isConsumerWalletEnabled();
            case "bills" -> isModuleEnabled("bill-payments");
            case "agents" -> isModuleEnabled("agent-banking");
            default -> true;
        };
    }

    public KillSwitchService(
            JdbcClient db,
            Audit audit,
            OpsQueue ops,
            StringRedisTemplate redis,
            boolean strictStage1,
            boolean posEnabled,
            boolean fxEnabled,
            boolean consumerWalletEnabled,
            boolean ussdEnabled,
            boolean mandatesEnabled
    ) {
        this(db, audit, ops, redis, strictStage1, posEnabled, fxEnabled,
                consumerWalletEnabled, ussdEnabled, mandatesEnabled, true, true, true);
    }

    public KillSwitchService(
            JdbcClient db,
            Audit audit,
            OpsQueue ops,
            StringRedisTemplate redis,
            boolean strictStage1,
            boolean posEnabled,
            boolean fxEnabled,
            boolean consumerWalletEnabled,
            boolean ussdEnabled,
            boolean mandatesEnabled,
            boolean restaurantEnabled
    ) {
        this(db, audit, ops, redis, strictStage1, posEnabled, fxEnabled,
                consumerWalletEnabled, ussdEnabled, mandatesEnabled, restaurantEnabled, true, true);
    }

    @Autowired
    public KillSwitchService(
            JdbcClient db,
            Audit audit,
            OpsQueue ops,
            @Autowired(required = false) StringRedisTemplate redis,
            @Value("${elepay.stage1.strict-kill-switch-enabled:true}") boolean strictStage1,
            @Value("${elepay.stage1.module.pos.enabled:true}") boolean posEnabled,
            @Value("${elepay.stage1.module.fx.enabled:true}") boolean fxEnabled,
            @Value("${elepay.stage1.module.consumer-wallet.enabled:true}") boolean consumerWalletEnabled,
            @Value("${elepay.stage1.module.ussd.enabled:true}") boolean ussdEnabled,
            @Value("${elepay.stage1.module.mandates.enabled:true}") boolean mandatesEnabled,
            @Value("${elepay.stage1.module.restaurant.enabled:true}") boolean restaurantEnabled,
            @Value("${elepay.pos.tenders.elepay.enabled:true}") boolean posElepayTendersEnabled,
            @Value("${elepay.pos.tenders.recorded.enabled:true}") boolean posRecordedTendersEnabled
    ) {
        this.db = db;
        this.audit = audit;
        this.ops = ops;
        this.redis = redis;
        this.redisBreaker = new RedisBreaker(5_000L);

        Map<String, Boolean> defaults = new LinkedHashMap<>();
        // Default-off non-Stage-1 modules
        defaults.put("lending", !strictStage1);
        defaults.put("virtual-cards", !strictStage1);
        defaults.put("bill-payments", !strictStage1);
        defaults.put("agent-banking", !strictStage1);
        defaults.put("fx-trading", !strictStage1);

        // Runtime-togglable modules
        defaults.put("pos", posEnabled);
        defaults.put("merchanttools", posEnabled);
        defaults.put("fx", fxEnabled);
        defaults.put("consumer-wallet", consumerWalletEnabled);
        defaults.put("consumer-w2w", consumerWalletEnabled);
        defaults.put("ussd", ussdEnabled);
        defaults.put("mandates", mandatesEnabled);

        // Launch payment switches (on by default; the admin dashboard turns them off and on at runtime).
        // Rail switches stop NEW payments only: status checks, recovery of in-flight payments and refunds go on.
        defaults.put(CARD_PAYMENTS, true);
        defaults.put(MOBILE_MONEY_COLLECTIONS, true);
        defaults.put(MOBILE_MONEY_PAYOUTS, true);
        defaults.put(CHECKOUT, true);
        defaults.put(RESTAURANT, restaurantEnabled);
        // Till payment-method switches (cash is always allowed). Admin turns these on once licences are in place.
        defaults.put(POS_ELEPAY_TENDERS, posElepayTendersEnabled);
        defaults.put(POS_RECORDED_TENDERS, posRecordedTendersEnabled);

        this.configuredDefaults = Map.copyOf(defaults);
        moduleStates.putAll(this.configuredDefaults);
        loadControls();
    }

    /** Database is the source of truth so a restart or another instance sees the same switches. */
    private void loadControls() {
        if (db == null) {
            controlsUnreadable = true;
            return;
        }
        try {
            db.sql("SELECT module_key, enabled, updated_by FROM module_kill_switch")
                    .query((rs, i) -> {
                        String key = rs.getString(1);
                        boolean enabled = rs.getBoolean(2);
                        String updatedBy = rs.getString(3);
                        boolean isSeedRow = updatedBy == null || "system".equalsIgnoreCase(updatedBy.trim());
                        if (!isSeedRow || !configuredDefaults.containsKey(key)) {
                            moduleStates.put(key, enabled);
                        }
                        if (updatedBy != null) {
                            moduleChangedBy.put(key, updatedBy);
                            if (!enabled) {
                                moduleDisabledBy.put(key, updatedBy);
                            }
                        }
                        return 1;
                    }).list();
            var global = db.sql("""
                    SELECT emergency_frozen, freeze_reason, frozen_by FROM payout_safety_control WHERE id = 1""")
                    .query((rs, i) -> new Object[]{rs.getBoolean(1), rs.getString(2), rs.getString(3)}).optional();
            if (global.isPresent() && Boolean.TRUE.equals(global.get()[0])) {
                globalFrozen.set(true);
                globalFreezeReason = (String) global.get()[1];
                globalFrozenBy = (String) global.get()[2];
            }
            db.sql("SELECT merchant_id, payouts_frozen, updated_by FROM merchant_kill_switch")
                    .query((rs, i) -> {
                        if (rs.getBoolean(2)) {
                            UUID id = rs.getObject(1, UUID.class);
                            frozenMerchants.add(id);
                            merchantFrozenBy.put(id, rs.getString(3));
                        }
                        return 1;
                    }).list();
            controlsUnreadable = false;
        } catch (RuntimeException e) {
            controlsUnreadable = true;
        }
    }

    void reload() {
        moduleStates.clear();
        moduleStates.putAll(configuredDefaults);
        moduleChangedBy.clear();
        moduleDisabledBy.clear();
        loadControls();
    }

    public String globalFrozenBy() { return globalFrozenBy; }

    public String merchantFrozenBy(UUID merchantId) { return merchantFrozenBy.get(merchantId); }

    public String moduleDisabledBy(String moduleKey) {
        if (moduleKey == null) return null;
        String key = moduleKey.toLowerCase(Locale.ROOT);
        String inMem = moduleDisabledBy.get(key);
        if (inMem != null) return inMem;
        if (db != null) {
            return db.sql("SELECT updated_by FROM module_kill_switch WHERE module_key = :k AND enabled = false")
                    .param("k", key)
                    .query(String.class)
                    .optional()
                    .orElse(null);
        }
        return null;
    }

    public record KillSwitchStatus(
            boolean globalFrozen,
            String globalFreezeReason,
            Set<UUID> frozenMerchants,
            Map<String, Boolean> modules
    ) {}

    // ---- Module Route Kill Switch (<1ms zero-DB check) --------------------------------------

    public boolean isModuleEnabled(String moduleKey) {
        if (controlsUnreadable) return false;
        if (moduleKey == null) return true;
        String key = moduleKey.toLowerCase(Locale.ROOT);
        if (forcedOffByCustody(key)) return false;
        if (redis != null) {
            if (!redisBreaker.allow()) {
                return moduleStates.getOrDefault(key, true);
            }
            try {
                String redisVal = redis.opsForValue().get(REDIS_MODULE_PREFIX + key);
                redisObservedHealthy = true;
                if (redisVal != null) {
                    boolean enabled = Boolean.parseBoolean(redisVal);
                    moduleStates.put(key, enabled);
                    return enabled;
                }
            } catch (Exception e) {
                redisBreaker.failure();
                return moduleStates.getOrDefault(key, true);
            }
        }
        return moduleStates.getOrDefault(key, true);
    }

    public boolean isConsumerWalletEnabled() {
        return isModuleEnabled("consumer-wallet") && isModuleEnabled("consumer-w2w");
    }

    @Transactional
    public void setModuleEnabled(String moduleKey, boolean enabled, String reason, String actor) {
        String key = moduleKey.toLowerCase(Locale.ROOT);
        if (enabled && forcedOffByCustody(key)) {
            throw ApiException.conflict(PaymentCustody.ERROR_CODE,
                    "Module '" + key + "' moves or holds customer funds and cannot be enabled while "
                            + PaymentCustody.PROPERTY + " is NON_CUSTODIAL");
        }
        moduleStates.put(key, enabled);
        writeRedisSafely(REDIS_MODULE_PREFIX + key, Boolean.toString(enabled), "true");
        if ("consumer-wallet".equals(key) || "consumer-w2w".equals(key)) {
            moduleStates.put("consumer-wallet", enabled);
            moduleStates.put("consumer-w2w", enabled);
            writeRedisSafely(REDIS_MODULE_PREFIX + "consumer-wallet", Boolean.toString(enabled), "true");
            writeRedisSafely(REDIS_MODULE_PREFIX + "consumer-w2w", Boolean.toString(enabled), "true");
        }
        if (actor != null) {
            moduleChangedBy.put(key, actor);
            if ("consumer-wallet".equals(key) || "consumer-w2w".equals(key)) {
                moduleChangedBy.put("consumer-wallet", actor);
                moduleChangedBy.put("consumer-w2w", actor);
            }
        }
        if (!enabled) {
            if (actor != null) {
                moduleDisabledBy.put(key, actor);
                if ("consumer-wallet".equals(key) || "consumer-w2w".equals(key)) {
                    moduleDisabledBy.put("consumer-wallet", actor);
                    moduleDisabledBy.put("consumer-w2w", actor);
                }
            }
        } else {
            moduleDisabledBy.remove(key);
            if ("consumer-wallet".equals(key) || "consumer-w2w".equals(key)) {
                moduleDisabledBy.remove("consumer-wallet");
                moduleDisabledBy.remove("consumer-w2w");
            }
        }
        if (db != null) {
            String dbActor = actor != null ? actor : "runtime-system";
            List<String> dbKeys = ("consumer-wallet".equals(key) || "consumer-w2w".equals(key))
                    ? List.of("consumer-wallet", "consumer-w2w")
                    : List.of(key);
            for (String dbKey : dbKeys) {
                db.sql("""
                        INSERT INTO module_kill_switch (module_key, enabled, stage, reason, updated_by, updated_at)
                        VALUES (:k, :e, :s, :r, :by, now())
                        ON CONFLICT (module_key) DO UPDATE SET
                            enabled = :e, reason = :r, updated_by = :by, updated_at = now()""")
                        .param("k", dbKey).param("e", enabled).param("s", enabled ? 1 : 2)
                        .param("r", reason).param("by", dbActor).update();
            }
        }
        if (audit != null && actor != null) {
            audit.record(actor, enabled ? "kill_switch.module_enabled" : "kill_switch.module_disabled",
                    "module:" + key, Map.of("enabled", enabled, "reason", String.valueOf(reason)));
        }
    }

    /**
     * Resolves whether a request path belongs to a disabled Stage 1 OFF module.
     * Returns the disabled module name if blocked, or {@code null} if allowed.
     */
    public String resolveDisabledModuleForPath(String path) {
        return resolveDisabledModuleForPath(null, path);
    }

    /**
     * Resolves whether a request (HTTP method + normalized path) belongs to a disabled module.
     * Returns the disabled module name if blocked, or {@code null} if allowed.
     */
    public String resolveDisabledModuleForPath(String method, String path) {
        if (path == null) return null;

        // 1. Lending & Credit
        if (path.startsWith("/v1/credit") || path.startsWith("/v1/ops/credit")) {
            return (isOptionalModuleLoaded("credit") && isModuleEnabled("lending")) ? null : "lending";
        }
        if (path.startsWith("/v1/lending") || path.startsWith("/v1/loans")
                || path.startsWith("/v1/ops/lending")) {
            return (isOptionalModuleLoaded("lending") && isModuleEnabled("lending")) ? null : "lending";
        }
        // 2. Virtual Cards & Card Issuing (Note: /v1/rails/card/** acquiring tokenization remains ON)
        if (path.startsWith("/v1/cards") || path.startsWith("/v1/virtual-cards") || path.startsWith("/v1/ops/cards")) {
            return isModuleEnabled("virtual-cards") ? null : "virtual-cards";
        }
        // 3. Bill Payments, Airtime & Utilities
        if (path.startsWith("/v1/bills") || path.startsWith("/v1/bill-payments")
                || path.startsWith("/v1/airtime") || path.startsWith("/v1/utilities")) {
            return (isOptionalModuleLoaded("bills") && isModuleEnabled("bill-payments")) ? null : "bill-payments";
        }
        // 4. Agent Banking
        if (path.startsWith("/v1/agents") || path.startsWith("/v1/agent-banking") || path.startsWith("/v1/ops/agents")) {
            return (isOptionalModuleLoaded("agents") && isModuleEnabled("agent-banking")) ? null : "agent-banking";
        }
        // 5. FX Trading (explicitly disabled route prefix /v1/fx-trading/**, plus /v1/fx/** when fx or fx-trading off)
        if (path.startsWith("/v1/fx-trading")) {
            return isModuleEnabled("fx-trading") ? null : "fx-trading";
        }
        if (path.startsWith("/v1/fx") || path.startsWith("/v1/ops/fx")) {
            return isModuleEnabled("fx") ? null : "fx-trading";
        }
        // 6. Physical POS Terminals
        if (path.startsWith("/v1/pos") || path.startsWith("/v1/public/tap/")) {
            return (isOptionalModuleLoaded("merchanttools") && isModuleEnabled("pos")) ? null : "pos";
        }
        // 6a. Card payments: new card tokenisation (charges are also stopped at the rail by isRailAllowed)
        if (path.startsWith("/v1/rails/card/tokens")) {
            return isModuleEnabled(CARD_PAYMENTS) ? null : CARD_PAYMENTS;
        }
        // 6b. Checkout: creating checkouts (merchant API sync/async/batch, public links, merchant codes) and paying them.
        // Order lookups and status pages (GET/HEAD/OPTIONS) stay up so customers and merchants who already paid can still see orders.
        boolean isReadMethod = "GET".equalsIgnoreCase(method)
                || "HEAD".equalsIgnoreCase(method)
                || "OPTIONS".equalsIgnoreCase(method);
        if (!isReadMethod && (path.matches("/v1/merchants/[^/]+/checkouts(?:/(?:async|batch))?/?")
                || path.matches("/v1/public/checkouts/[^/]+/pay(/.*)?")
                || path.matches("/v1/public/links/[^/]+/checkouts/?")
                || path.matches("/v1/public/merchant-codes/[^/]+/checkouts/?")
                || path.matches("/v1/public/merchants/[^/]+/checkouts/?")
                || (path.startsWith("/v1/checkouts/") && path.endsWith("/pay/wallet")))) {
            if (!isModuleEnabled(CHECKOUT)) {
                return CHECKOUT;
            }
        }
        // 6c. Restaurant ordering and kitchen screens (waiter orders also respect the POS kill switch)
        if ((path.startsWith("/v1/restaurant/waiter/") || path.startsWith("/v1/public/tables/")) && (!isOptionalModuleLoaded("merchanttools") || !isModuleEnabled("pos"))) {
            return "pos";
        }
        if (path.startsWith("/v1/restaurant") || path.startsWith("/v1/public/kitchen")
                || path.startsWith("/v1/public/tables/")) {
            return (isOptionalModuleLoaded("merchanttools") && isModuleEnabled(RESTAURANT)) ? null : RESTAURANT;
        }
        // 6d. MerchantTools sub-modules: Inventory, Invoicing, Accounting, Payroll, CRM Customers (excluding /v1/customers/mandates)
        if (path.startsWith("/v1/inventory")
                || path.startsWith("/v1/invoicing")
                || path.startsWith("/v1/accounting")
                || path.startsWith("/v1/payroll")
                || (path.startsWith("/v1/customers") && !path.startsWith("/v1/customers/mandates"))) {
            return (isOptionalModuleLoaded("merchanttools") && isModuleEnabled("merchanttools") && isModuleEnabled("pos"))
                    ? null : "merchanttools";
        }
        // 7. Consumer Wallet / W2W / Growth
        if (path.startsWith("/v1/growth") || path.startsWith("/v1/savings")) {
            return (isOptionalModuleLoaded("growth") && isConsumerWalletEnabled()) ? null : "consumer-w2w";
        }
        if (path.startsWith("/v1/wallet") || path.startsWith("/v1/ops/customers")
                || (path.startsWith("/v1/checkouts/") && path.endsWith("/pay/wallet"))) {
            return isConsumerWalletEnabled() ? null : "consumer-w2w";
        }
        // 8. Consumer USSD
        if (path.startsWith("/v1/ussd")) {
            return (isOptionalModuleLoaded("ussd") && isModuleEnabled("ussd") && isConsumerWalletEnabled()) ? null : "ussd";
        }
        // 9. Consumer Recurring Mandates
        if (path.startsWith("/v1/customers/mandates")
                || (path.startsWith("/v1/merchants/") && path.contains("/mandates"))) {
            return (isModuleEnabled("mandates") && isConsumerWalletEnabled()) ? null : "mandates";
        }

        return null;
    }

    // ---- Global Payout Kill Switch (<1s Redis + Atomic Memory + DB) -------------------------

    public boolean isGlobalFrozen() {
        if (controlsUnreadable) return true;
        if (redis != null) {
            if (!redisBreaker.allow()) {
                return redisObservedHealthy || globalFrozen.get();
            }
            try {
                String redisVal = redis.opsForValue().get(REDIS_GLOBAL_KEY);
                redisObservedHealthy = true;
                if (redisVal != null) {
                    boolean frozen = "true".equalsIgnoreCase(redisVal);
                    globalFrozen.set(frozen);
                    return frozen;
                }
            } catch (Exception e) {
                redisBreaker.failure();
                if (redisObservedHealthy) {
                    return true;
                }
            }
        }
        return globalFrozen.get();
    }

    public void requirePayoutsAllowed(UUID merchantId) {
        if (isGlobalFrozen()) {
            throw new ApiException(HttpStatus.FORBIDDEN, "GLOBAL_KILL_SWITCH_ACTIVE",
                    "All outbound payouts, withdrawals, and transfers are halted by the global kill switch");
        }
        if (merchantId != null && isMerchantFrozen(merchantId)) {
            throw new ApiException(HttpStatus.FORBIDDEN, "MERCHANT_KILL_SWITCH_ACTIVE",
                    "Outbound payouts and withdrawals are frozen for merchant " + merchantId);
        }
    }

    @Transactional
    public void setGlobalFrozen(boolean frozen, String reason, String actor) {
        globalFrozen.set(frozen);
        globalFreezeReason = frozen ? (reason != null ? reason : "Emergency global kill switch activated") : null;
        globalFrozenBy = frozen ? actor : null;
        writeRedisSafely(REDIS_GLOBAL_KEY, Boolean.toString(frozen), "false");
        if (db != null) {
            db.sql("""
                    UPDATE payout_safety_control
                    SET emergency_frozen = :f,
                        freeze_reason = :r,
                        frozen_by = :by,
                        frozen_at = CASE WHEN :f THEN now() ELSE NULL END,
                        updated_by = :by,
                        updated_at = now()
                    WHERE id = 1""")
                    .param("f", frozen)
                    .param("r", globalFreezeReason)
                    .param("by", actor != null ? actor : "system")
                    .update();
        }
        if (frozen && ops != null) {
            ops.raise("global_kill_switch_activated", "critical", "kill-switch:global",
                    Map.of("actor", String.valueOf(actor), "reason", String.valueOf(globalFreezeReason)));
        }
        if (audit != null && actor != null) {
            audit.record(actor, frozen ? "kill_switch.global_frozen" : "kill_switch.global_unfrozen",
                    "kill-switch:global", Map.of("frozen", frozen, "reason", String.valueOf(reason)));
        }
    }

    // ---- Merchant Payout Kill Switch (<1s Redis + Atomic Memory + DB) -----------------------

    public boolean isMerchantFrozen(UUID merchantId) {
        if (merchantId == null) return false;
        if (controlsUnreadable) return true;
        if (redis != null) {
            if (!redisBreaker.allow()) {
                return redisObservedHealthy || frozenMerchants.contains(merchantId);
            }
            try {
                Boolean res = redis.opsForSet().isMember(REDIS_MERCHANTS_KEY, merchantId.toString());
                redisObservedHealthy = true;
                if (Boolean.TRUE.equals(res)) {
                    frozenMerchants.add(merchantId);
                    return true;
                } else {
                    frozenMerchants.remove(merchantId);
                    return false;
                }
            } catch (Exception e) {
                redisBreaker.failure();
                if (redisObservedHealthy) {
                    return true;
                }
            }
        }
        return frozenMerchants.contains(merchantId);
    }

    @Transactional
    public void setMerchantFrozen(UUID merchantId, boolean frozen, String reason, String actor) {
        Objects.requireNonNull(merchantId, "merchantId is required");
        if (frozen) {
            frozenMerchants.add(merchantId);
            merchantFrozenBy.put(merchantId, actor);
            addSetRedis(REDIS_MERCHANTS_KEY, merchantId.toString());
        } else {
            frozenMerchants.remove(merchantId);
            merchantFrozenBy.remove(merchantId);
            afterCommit(() -> removeSetRedis(REDIS_MERCHANTS_KEY, merchantId.toString()));
        }
        if (db != null) {
            db.sql("""
                    INSERT INTO merchant_kill_switch (merchant_id, payouts_frozen, reason, updated_by, updated_at)
                    VALUES (:id, :f, :r, :by, now())
                    ON CONFLICT (merchant_id) DO UPDATE SET
                        payouts_frozen = :f, reason = :r, updated_by = :by, updated_at = now()""")
                    .param("id", merchantId).param("f", frozen).param("r", reason)
                    .param("by", actor != null ? actor : "system").update();
        }
        if (audit != null && actor != null) {
            audit.record(actor, frozen ? "kill_switch.merchant_frozen" : "kill_switch.merchant_unfrozen",
                    "merchant:" + merchantId, Map.of("frozen", frozen, "reason", String.valueOf(reason)));
        }
    }

    public KillSwitchStatus status() {
        return new KillSwitchStatus(
                isGlobalFrozen(),
                globalFreezeReason,
                Set.copyOf(frozenMerchants),
                effectiveModuleStates()
        );
    }

    /** Stored module states, with custodial-only switches shown off in a non-custodial deployment. */
    private Map<String, Boolean> effectiveModuleStates() {
        Map<String, Boolean> states = new TreeMap<>(moduleStates);
        if (isNonCustodialDeployment()) {
            for (String key : CUSTODIAL_ONLY_SWITCHES) {
                states.put(key, false);
            }
        }
        return states;
    }

    /** Reset helper for test isolation so global/merchant kill switches don't leak across tests. */
    @Transactional
    public void resetForTesting() {
        com.elepay.common.RuntimeMode.requireTestClasspath("resetForTesting");
        globalFrozen.set(false);
        globalFreezeReason = null;
        globalFrozenBy = null;
        frozenMerchants.clear();
        merchantFrozenBy.clear();
        moduleDisabledBy.clear();
        moduleChangedBy.clear();
        controlsUnreadable = false;
        writeRedis(REDIS_GLOBAL_KEY, "false");
        deleteRedis(REDIS_MERCHANTS_KEY);
        moduleStates.put("lending", false);
        moduleStates.put("virtual-cards", false);
        moduleStates.put("bill-payments", false);
        moduleStates.put("agent-banking", false);
        moduleStates.put("fx-trading", false);
        moduleStates.put("pos", true);
        moduleStates.put("fx", true);
        moduleStates.put("consumer-wallet", true);
        moduleStates.put("consumer-w2w", true);
        moduleStates.put("ussd", true);
        moduleStates.put("mandates", true);
        moduleStates.put(CARD_PAYMENTS, true);
        moduleStates.put(MOBILE_MONEY_COLLECTIONS, true);
        moduleStates.put(MOBILE_MONEY_PAYOUTS, true);
        moduleStates.put(CHECKOUT, true);
        moduleStates.put(RESTAURANT, true);
        moduleStates.put(POS_ELEPAY_TENDERS, true);
        moduleStates.put(POS_RECORDED_TENDERS, true);
        for (var entry : moduleStates.entrySet()) {
            writeRedis(REDIS_MODULE_PREFIX + entry.getKey(), Boolean.toString(entry.getValue()));
        }
        if (db != null) {
            db.sql("UPDATE payout_safety_control SET emergency_frozen = false, freeze_reason = NULL, frozen_by = NULL WHERE id = 1").update();
            db.sql("DELETE FROM merchant_kill_switch").update();
            for (var entry : moduleStates.entrySet()) {
                db.sql("""
                        INSERT INTO module_kill_switch (module_key, enabled, stage, reason, updated_by, updated_at)
                        VALUES (:k, :e, 1, 'test reset', 'test-reset', now())
                        ON CONFLICT (module_key) DO UPDATE SET enabled = :e, updated_by = 'test-reset', updated_at = now()""")
                        .param("k", entry.getKey()).param("e", entry.getValue()).update();
            }
        }
    }

    // ---- Redis helpers ----------------------------------------------------------------------

    /**
     * Bug-hunt C2: other instances read Redis first, so a change that makes payouts or modules MORE permissive
     * (unfreeze, enable, remove a merchant freeze) must only reach Redis once the database change has
     * committed. A rolled-back unfreeze would otherwise leave every instance unfrozen while the database of
     * record says frozen. Restrictive changes (freeze, disable) are written at once: the safe direction.
     */
    private void afterCommit(Runnable write) {
        if (org.springframework.transaction.support.TransactionSynchronizationManager.isSynchronizationActive()) {
            org.springframework.transaction.support.TransactionSynchronizationManager.registerSynchronization(
                    new org.springframework.transaction.support.TransactionSynchronization() {
                        @Override
                        public void afterCommit() {
                            write.run();
                        }
                    });
        } else {
            write.run();
        }
    }

    /** Writes a flag whose permissive value is {@code permissiveValue} with the ordering described above. */
    private void writeRedisSafely(String key, String value, String permissiveValue) {
        if (permissiveValue.equals(value)) {
            afterCommit(() -> writeRedis(key, value));
        } else {
            writeRedis(key, value);
        }
    }

    private void writeRedis(String key, String value) {
        if (redis == null || !redisBreaker.allow()) return;
        try {
            redis.opsForValue().set(key, value);
        } catch (Exception e) {
            redisBreaker.failure();
        }
    }

    private String readRedis(String key) {
        if (redis == null || !redisBreaker.allow()) return null;
        try {
            return redis.opsForValue().get(key);
        } catch (Exception e) {
            redisBreaker.failure();
            return null;
        }
    }

    private void addSetRedis(String key, String member) {
        if (redis == null || !redisBreaker.allow()) return;
        try {
            redis.opsForSet().add(key, member);
        } catch (Exception e) {
            redisBreaker.failure();
        }
    }

    private void removeSetRedis(String key, String member) {
        if (redis == null || !redisBreaker.allow()) return;
        try {
            redis.opsForSet().remove(key, member);
        } catch (Exception e) {
            redisBreaker.failure();
        }
    }

    private boolean isMemberRedis(String key, String member) {
        if (redis == null || !redisBreaker.allow()) return false;
        try {
            Boolean res = redis.opsForSet().isMember(key, member);
            return Boolean.TRUE.equals(res);
        } catch (Exception e) {
            redisBreaker.failure();
            return false;
        }
    }

    private void deleteRedis(String key) {
        if (redis == null || !redisBreaker.allow()) return;
        try {
            redis.delete(key);
        } catch (Exception e) {
            redisBreaker.failure();
        }
    }
}
