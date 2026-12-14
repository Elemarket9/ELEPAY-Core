package com.elepay.fx;

import com.elepay.common.ApiException;
import java.math.BigDecimal;
import java.math.MathContext;
import java.math.RoundingMode;
import java.time.Duration;
import java.time.OffsetDateTime;
import java.util.*;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * Algorithm #059: Rate sourcing and blending.
 *
 * <p>Ingests FX rates from multiple external providers, validates rate freshness,
 * rejects statistical outliers based on deviation from the median, and synthesizes
 * an authoritative mid-market rate using source-quality weighted averaging.
 */
@Service
public class FxRateService {
    private static final MathContext MC = new MathContext(18, RoundingMode.HALF_UP);
    private static final BigDecimal DEFAULT_OUTLIER_THRESHOLD = new BigDecimal("0.0200");
    private static final Duration DEFAULT_MAX_AGE = Duration.ofMinutes(15);
    private static final Duration DEFAULT_TTL = Duration.ofMinutes(30);

    private final JdbcClient db;
    private final BigDecimal outlierThreshold;
    private final Duration maxAge;
    private final Duration ttl;

    private com.elepay.common.SettingValues liveSettings;

    /** Business values are console settings (maker-checker), not environment variables. */
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    void setPlatformSettings(com.elepay.common.PlatformSettings platformSettings) {
        this.liveSettings = platformSettings;
    }

    private BigDecimal outlierThreshold() {
        return liveSettings != null ? liveSettings.getDecimal(FxSettings.OUTLIER_THRESHOLD) : outlierThreshold;
    }

    private Duration maxAge() {
        return liveSettings != null ? Duration.ofMinutes(liveSettings.getLong(FxSettings.MAX_AGE_MINUTES)) : maxAge;
    }

    private Duration ttl() {
        return liveSettings != null ? Duration.ofMinutes(liveSettings.getLong(FxSettings.TTL_MINUTES)) : ttl;
    }

    @Autowired
    public FxRateService(JdbcClient db) {
        this(db, DEFAULT_OUTLIER_THRESHOLD, DEFAULT_MAX_AGE.toMinutes(), DEFAULT_TTL.toMinutes());
    }

    public FxRateService(
            JdbcClient db,
            BigDecimal outlierThreshold,
            long maxAgeMinutes,
            long ttlMinutes
    ) {
        this.db = db;
        this.outlierThreshold = (outlierThreshold != null && outlierThreshold.compareTo(BigDecimal.ZERO) > 0)
                ? outlierThreshold : DEFAULT_OUTLIER_THRESHOLD;
        this.maxAge = maxAgeMinutes > 0 ? Duration.ofMinutes(maxAgeMinutes) : DEFAULT_MAX_AGE;
        this.ttl = ttlMinutes > 0 ? Duration.ofMinutes(ttlMinutes) : DEFAULT_TTL;
    }

    public record RateSource(UUID id, String source, String sourceCurrency, String destinationCurrency,
                             BigDecimal bidRate, BigDecimal askRate, BigDecimal midRate,
                             BigDecimal weight, OffsetDateTime capturedAt, String status) {}

    public record BlendedRate(UUID id, String sourceCurrency, String destinationCurrency,
                              BigDecimal midRate, int spreadBps, int sourcesCount,
                              int outliersCount, OffsetDateTime calculatedAt, OffsetDateTime validUntil) {}

    /**
     * Ingests a raw rate quote from an external provider/market source.
     */
    @Transactional
    public RateSource ingestRate(String source, String sourceCurrency, String destinationCurrency,
                                 BigDecimal bidRate, BigDecimal askRate, double weight) {
        if (source == null || source.isBlank()) throw ApiException.badRequest("invalid_source", "Source provider name is required");
        if (sourceCurrency.equals(destinationCurrency)) throw ApiException.badRequest("invalid_currency_pair", "Source and destination currencies must differ");
        if (bidRate.compareTo(BigDecimal.ZERO) <= 0 || askRate.compareTo(bidRate) < 0) {
            throw ApiException.badRequest("invalid_rates", "Bid rate must be > 0 and ask rate >= bid rate");
        }
        BigDecimal midRate = bidRate.add(askRate).divide(BigDecimal.valueOf(2), MC);
        UUID id = UUID.randomUUID();
        OffsetDateTime now = OffsetDateTime.now();
        BigDecimal w = BigDecimal.valueOf(Math.max(0.1, weight)).setScale(2, RoundingMode.HALF_UP);

        db.sql("""
                INSERT INTO fx_rate_source (id, source, source_currency, destination_currency, bid_rate, ask_rate,
                    mid_rate, weight, captured_at, status)
                VALUES (:id, :s, :sc, :dc, :bid, :ask, :mid, :w, :now, 'active')""")
                .param("id", id).param("s", source).param("sc", sourceCurrency).param("dc", destinationCurrency)
                .param("bid", bidRate).param("ask", askRate).param("mid", midRate).param("w", w).param("now", now)
                .update();

        return new RateSource(id, source, sourceCurrency, destinationCurrency, bidRate, askRate, midRate, w, now, "active");
    }

    /**
     * Synthesizes mid-market rate by fetching recent rates within {@code maxAge},
     * keeping the latest observation per normalized provider, identifying and marking
     * outliers (deviation > 2% from median), and computing a weighted average of valid rates.
     * Published validity never extends beyond the oldest contributing observation's freshness.
     */
    @Transactional
    public BlendedRate synthesizeRate(String sourceCurrency, String destinationCurrency, Duration maxAge) {
        Duration configuredMaxAge = maxAge();
        Duration requestedAge = (maxAge != null && !maxAge.isNegative() && !maxAge.isZero()) ? maxAge : configuredMaxAge;
        Duration age = requestedAge.compareTo(configuredMaxAge) > 0 ? configuredMaxAge : requestedAge;
        OffsetDateTime observedAt = OffsetDateTime.now();
        OffsetDateTime cutoff = observedAt.minus(age);

        List<RateSource> raw = db.sql("""
                SELECT id, source, source_currency, destination_currency, bid_rate, ask_rate, mid_rate, weight,
                       captured_at, status
                FROM (
                    SELECT DISTINCT ON (lower(btrim(source))) *
                    FROM fx_rate_source
                    WHERE source_currency = :sc AND destination_currency = :dc
                      AND captured_at > :cutoff AND captured_at <= :observedAt
                    ORDER BY lower(btrim(source)), captured_at DESC, id DESC
                ) latest
                WHERE status = 'active'
                ORDER BY captured_at DESC, id DESC""")
                .param("sc", sourceCurrency).param("dc", destinationCurrency)
                .param("cutoff", cutoff).param("observedAt", observedAt)
                .query((rs, i) -> new RateSource(rs.getObject(1, UUID.class), rs.getString(2), rs.getString(3),
                        rs.getString(4), rs.getBigDecimal(5), rs.getBigDecimal(6), rs.getBigDecimal(7),
                        rs.getBigDecimal(8), rs.getObject(9, OffsetDateTime.class), rs.getString(10)))
                .list();

        if (raw.isEmpty()) {
            throw ApiException.notFound("No active rates found for " + sourceCurrency + "/" + destinationCurrency + " within " + age.toMinutes() + " minutes");
        }

        // Calculate median mid rate
        List<BigDecimal> sortedMids = raw.stream().map(RateSource::midRate).sorted().toList();
        BigDecimal median;
        int size = sortedMids.size();
        if (size % 2 == 1) {
            median = sortedMids.get(size / 2);
        } else {
            median = sortedMids.get((size / 2) - 1).add(sortedMids.get(size / 2)).divide(BigDecimal.valueOf(2), MC);
        }

        // Identify outliers (for 2 sources, require consensus within outlierThreshold)
        List<RateSource> validSources = new ArrayList<>();
        int outlierCount = 0;
        for (RateSource r : raw) {
            BigDecimal diff = r.midRate().subtract(median).abs();
            BigDecimal relativeDiff = diff.divide(median, MC);
            if (size >= 3 && relativeDiff.compareTo(outlierThreshold()) > 0) {
                // Outlier detected
                db.sql("UPDATE fx_rate_source SET status = 'outlier' WHERE id = :id").param("id", r.id()).update();
                outlierCount++;
            } else if (size == 2 && relativeDiff.compareTo(outlierThreshold()) > 0) {
                throw ApiException.conflict("fx_rate_no_consensus",
                        "Two market observations diverge beyond allowed tolerance");
            } else {
                validSources.add(r);
            }
        }

        // Do not publish a blended rate when no observations passed validation.
        if (validSources.isEmpty()) {
            throw ApiException.conflict("fx_rate_no_consensus", "No market observations passed rate quality checks");
        }

        // Weighted mid, bid, and ask rate synthesis (consistent weights across all legs)
        BigDecimal totalWeight = BigDecimal.ZERO;
        BigDecimal weightedSum = BigDecimal.ZERO;
        BigDecimal weightedBidSum = BigDecimal.ZERO;
        BigDecimal weightedAskSum = BigDecimal.ZERO;

        for (RateSource r : validSources) {
            totalWeight = totalWeight.add(r.weight());
            weightedSum = weightedSum.add(r.midRate().multiply(r.weight(), MC));
            weightedBidSum = weightedBidSum.add(r.bidRate().multiply(r.weight(), MC));
            weightedAskSum = weightedAskSum.add(r.askRate().multiply(r.weight(), MC));
        }

        BigDecimal blendedMid = weightedSum.divide(totalWeight, MC);
        BigDecimal avgBid = weightedBidSum.divide(totalWeight, MC);
        BigDecimal avgAsk = weightedAskSum.divide(totalWeight, MC);

        int spreadBps = 0;
        if (avgBid.compareTo(BigDecimal.ZERO) > 0 && blendedMid.compareTo(BigDecimal.ZERO) > 0) {
            BigDecimal spread = avgAsk.subtract(avgBid).divide(blendedMid, MC)
                    .multiply(BigDecimal.valueOf(10_000))
                    .setScale(0, RoundingMode.HALF_UP);
            if (spread.compareTo(BigDecimal.ZERO) < 0) {
                spreadBps = 0;
            } else if (spread.compareTo(BigDecimal.valueOf(Integer.MAX_VALUE)) > 0) {
                throw ApiException.conflict("fx_spread_overflow", "Computed FX spread exceeds supported range");
            } else {
                spreadBps = spread.intValueExact();
            }
        }

        UUID blendedId = UUID.randomUUID();
        OffsetDateTime now = OffsetDateTime.now();
        OffsetDateTime sourceExpiry = validSources.stream()
                .map(r -> r.capturedAt().plus(age))
                .min(Comparator.naturalOrder()).orElseThrow();
        OffsetDateTime ttlExpiry = now.plus(ttl());
        OffsetDateTime validUntil = sourceExpiry.isBefore(ttlExpiry) ? sourceExpiry : ttlExpiry;
        if (!validUntil.isAfter(now)) {
            throw ApiException.conflict("fx_rate_stale", "Market observations expired during synthesis");
        }

        db.sql("""
                INSERT INTO fx_blended_rate (id, source_currency, destination_currency, mid_rate, spread_bps,
                    sources_count, outliers_count, calculated_at, valid_until)
                VALUES (:id, :sc, :dc, :mid, :bps, :scount, :ocount, :now, :exp)""")
                .param("id", blendedId).param("sc", sourceCurrency).param("dc", destinationCurrency)
                .param("mid", blendedMid).param("bps", spreadBps).param("scount", validSources.size())
                .param("ocount", outlierCount).param("now", now).param("exp", validUntil).update();

        return new BlendedRate(blendedId, sourceCurrency, destinationCurrency, blendedMid, spreadBps,
                validSources.size(), outlierCount, now, validUntil);
    }

    /**
     * Returns the latest valid blended mid-market rate. If expired or missing, synthesizes a fresh one.
     */
    public BlendedRate latestBlendedRate(String sourceCurrency, String destinationCurrency) {
        var existing = db.sql("""
                SELECT id, source_currency, destination_currency, mid_rate, spread_bps, sources_count,
                       outliers_count, calculated_at, valid_until
                FROM fx_blended_rate
                WHERE source_currency = :sc AND destination_currency = :dc AND valid_until > now()
                ORDER BY calculated_at DESC LIMIT 1""")
                .param("sc", sourceCurrency).param("dc", destinationCurrency)
                .query((rs, i) -> new BlendedRate(rs.getObject(1, UUID.class), rs.getString(2), rs.getString(3),
                        rs.getBigDecimal(4), rs.getInt(5), rs.getInt(6), rs.getInt(7),
                        rs.getObject(8, OffsetDateTime.class), rs.getObject(9, OffsetDateTime.class)))
                .optional();

        return existing.orElseGet(() -> synthesizeRate(sourceCurrency, destinationCurrency, maxAge()));
    }
}
