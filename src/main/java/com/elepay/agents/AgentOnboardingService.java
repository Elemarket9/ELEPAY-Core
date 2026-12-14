package com.elepay.agents;

import java.time.OffsetDateTime;
import java.util.Optional;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
public class AgentOnboardingService {

    private final JdbcClient db;
    private final BCryptPasswordEncoder passwordEncoder = new BCryptPasswordEncoder();
    private final long tier1MaxSinglePesewas;
    private final long tier1DailyLimitPesewas;
    private final long tier2MaxSinglePesewas;
    private final long tier2DailyLimitPesewas;
    private final long tier3MaxSinglePesewas;
    private final long tier3DailyLimitPesewas;
    private final String defaultCurrency;

    private com.elepay.common.SettingValues liveSettings;

    /** Business thresholds are console settings (maker-checker), not environment variables. */
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    void setPlatformSettings(com.elepay.common.PlatformSettings platformSettings) {
        this.liveSettings = platformSettings;
    }

    private long tier1MaxSinglePesewas() {
        return liveSettings != null ? liveSettings.getLong(AgentSettings.TIER1_SINGLE) : tier1MaxSinglePesewas;
    }

    private long tier1DailyLimitPesewas() {
        return liveSettings != null ? liveSettings.getLong(AgentSettings.TIER1_DAILY) : tier1DailyLimitPesewas;
    }

    private long tier2MaxSinglePesewas() {
        return liveSettings != null ? liveSettings.getLong(AgentSettings.TIER2_SINGLE) : tier2MaxSinglePesewas;
    }

    private long tier2DailyLimitPesewas() {
        return liveSettings != null ? liveSettings.getLong(AgentSettings.TIER2_DAILY) : tier2DailyLimitPesewas;
    }

    private long tier3MaxSinglePesewas() {
        return liveSettings != null ? liveSettings.getLong(AgentSettings.TIER3_SINGLE) : tier3MaxSinglePesewas;
    }

    private long tier3DailyLimitPesewas() {
        return liveSettings != null ? liveSettings.getLong(AgentSettings.TIER3_DAILY) : tier3DailyLimitPesewas;
    }

    @org.springframework.beans.factory.annotation.Autowired
    public AgentOnboardingService(JdbcClient db) {
        this(db, 100_000L, 1_000_000L, 500_000L, 5_000_000L, 2_000_000L, 20_000_000L, "GHS");
    }

    public AgentOnboardingService(
            JdbcClient db,
            long tier1MaxSinglePesewas,
            long tier1DailyLimitPesewas,
            long tier2MaxSinglePesewas,
            long tier2DailyLimitPesewas,
            long tier3MaxSinglePesewas,
            long tier3DailyLimitPesewas,
            String defaultCurrency) {
        this.db = db;
        this.tier1MaxSinglePesewas = tier1MaxSinglePesewas > 0 ? tier1MaxSinglePesewas : 100_000L;
        this.tier1DailyLimitPesewas = tier1DailyLimitPesewas > 0 ? tier1DailyLimitPesewas : 1_000_000L;
        this.tier2MaxSinglePesewas = tier2MaxSinglePesewas > 0 ? tier2MaxSinglePesewas : 500_000L;
        this.tier2DailyLimitPesewas = tier2DailyLimitPesewas > 0 ? tier2DailyLimitPesewas : 5_000_000L;
        this.tier3MaxSinglePesewas = tier3MaxSinglePesewas > 0 ? tier3MaxSinglePesewas : 2_000_000L;
        this.tier3DailyLimitPesewas = tier3DailyLimitPesewas > 0 ? tier3DailyLimitPesewas : 20_000_000L;
        this.defaultCurrency = (defaultCurrency == null || defaultCurrency.isBlank())
                ? "GHS" : defaultCurrency.trim().toUpperCase(java.util.Locale.ROOT);
    }

    public record AgentRegistration(
            String businessName,
            String proprietorName,
            String nationalId,
            String phone,
            String address,
            String city,
            String region,
            Double latitude,
            Double longitude,
            String initialPin,
            String kycTier
    ) {}

    public record AgentProfile(
            UUID id,
            String agentCode,
            String businessName,
            String proprietorName,
            String nationalId,
            String phone,
            String address,
            String city,
            String region,
            Double latitude,
            Double longitude,
            String kycTier,
            long maxSingleCashInPesewas,
            long maxSingleCashOutPesewas,
            long dailyVolumeLimitPesewas,
            String status,
            OffsetDateTime createdAt
    ) {}

    @Transactional
    public AgentProfile registerAgent(AgentRegistration reg) {
        if (reg.initialPin() == null || reg.initialPin().length() < 4) {
            throw new IllegalArgumentException("Agent PIN must be at least 4 digits");
        }

        String tier = (reg.kycTier() != null && !reg.kycTier().isBlank()) ? reg.kycTier().toUpperCase() : "TIER_1";

        long maxCashIn;
        long maxCashOut;
        long dailyLimit;

        switch (tier) {
            case "TIER_3" -> {
                maxCashIn = tier3MaxSinglePesewas();
                maxCashOut = tier3MaxSinglePesewas();
                dailyLimit = tier3DailyLimitPesewas();
            }
            case "TIER_2" -> {
                maxCashIn = tier2MaxSinglePesewas();
                maxCashOut = tier2MaxSinglePesewas();
                dailyLimit = tier2DailyLimitPesewas();
            }
            default -> { // TIER_1
                maxCashIn = tier1MaxSinglePesewas();
                maxCashOut = tier1MaxSinglePesewas();
                dailyLimit = tier1DailyLimitPesewas();
            }
        }

        UUID agentId = UUID.randomUUID();
        String agentCode = "AGT-" + agentId.toString().substring(0, 8).toUpperCase();
        String pinHash = passwordEncoder.encode(reg.initialPin());

        db.sql("""
            INSERT INTO agent_profile
            (id, agent_code, business_name, proprietor_name, national_id, phone,
             address, city, region, latitude, longitude, kyc_tier,
             max_single_cash_in_pesewas, max_single_cash_out_pesewas,
             daily_volume_limit_pesewas, pin_hash, status)
            VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, 'ACTIVE')
        """).params(agentId, agentCode, reg.businessName(), reg.proprietorName(),
                reg.nationalId(), reg.phone(), reg.address(), reg.city(), reg.region(),
                reg.latitude(), reg.longitude(), tier, maxCashIn, maxCashOut, dailyLimit, pinHash)
        .update();

        // Create initial agent float account
        UUID floatId = UUID.randomUUID();
        db.sql("""
            INSERT INTO agent_float_account
            (id, agent_id, available_float_pesewas, reserved_float_pesewas,
             accrued_commission_pesewas, total_lifetime_commission_pesewas, currency)
            VALUES (?, ?, 0, 0, 0, 0, ?)
        """).params(floatId, agentId, defaultCurrency)
        .update();

        return getAgentById(agentId).orElseThrow();
    }

    public boolean verifyPin(UUID agentId, String rawPin) {
        String pinHash = db.sql("SELECT pin_hash FROM agent_profile WHERE id = ?")
                .param(agentId)
                .query(String.class)
                .optional()
                .orElse(null);
        if (pinHash == null) return false;
        return passwordEncoder.matches(rawPin, pinHash);
    }

    public Optional<AgentProfile> getAgentById(UUID agentId) {
        return db.sql("""
            SELECT id, agent_code, business_name, proprietor_name, national_id, phone,
                   address, city, region, latitude, longitude, kyc_tier,
                   max_single_cash_in_pesewas, max_single_cash_out_pesewas,
                   daily_volume_limit_pesewas, status, created_at
            FROM agent_profile
            WHERE id = ?
        """).param(agentId)
        .query((rs, rowNum) -> new AgentProfile(
                rs.getObject("id", UUID.class),
                rs.getString("agent_code"),
                rs.getString("business_name"),
                rs.getString("proprietor_name"),
                rs.getString("national_id"),
                rs.getString("phone"),
                rs.getString("address"),
                rs.getString("city"),
                rs.getString("region"),
                rs.getBigDecimal("latitude") != null ? rs.getBigDecimal("latitude").doubleValue() : null,
                rs.getBigDecimal("longitude") != null ? rs.getBigDecimal("longitude").doubleValue() : null,
                rs.getString("kyc_tier"),
                rs.getLong("max_single_cash_in_pesewas"),
                rs.getLong("max_single_cash_out_pesewas"),
                rs.getLong("daily_volume_limit_pesewas"),
                rs.getString("status"),
                rs.getObject("created_at", OffsetDateTime.class)
        )).optional();
    }

    public Optional<AgentProfile> getAgentByCode(String code) {
        return db.sql("""
            SELECT id, agent_code, business_name, proprietor_name, national_id, phone,
                   address, city, region, latitude, longitude, kyc_tier,
                   max_single_cash_in_pesewas, max_single_cash_out_pesewas,
                   daily_volume_limit_pesewas, status, created_at
            FROM agent_profile
            WHERE agent_code = ?
        """).param(code)
        .query((rs, rowNum) -> new AgentProfile(
                rs.getObject("id", UUID.class),
                rs.getString("agent_code"),
                rs.getString("business_name"),
                rs.getString("proprietor_name"),
                rs.getString("national_id"),
                rs.getString("phone"),
                rs.getString("address"),
                rs.getString("city"),
                rs.getString("region"),
                rs.getBigDecimal("latitude") != null ? rs.getBigDecimal("latitude").doubleValue() : null,
                rs.getBigDecimal("longitude") != null ? rs.getBigDecimal("longitude").doubleValue() : null,
                rs.getString("kyc_tier"),
                rs.getLong("max_single_cash_in_pesewas"),
                rs.getLong("max_single_cash_out_pesewas"),
                rs.getLong("daily_volume_limit_pesewas"),
                rs.getString("status"),
                rs.getObject("created_at", OffsetDateTime.class)
        )).optional();
    }
}
