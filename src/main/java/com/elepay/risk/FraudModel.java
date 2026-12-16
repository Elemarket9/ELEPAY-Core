package com.elepay.risk;

import com.elepay.common.ApiException;
import com.elepay.common.Audit;
import com.elepay.common.OpsQueue;
import com.elepay.common.ScheduledJobLock;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.ObjectMapper;

/**
 * Learns what fraud looks like on this platform from payments people have judged, and points out similar ones.
 *
 * <p>It works from the records left by payments that already happened. Nothing in the payment path calls it or waits for
 * it, so it cannot refuse, delay or break a payment; its only effect is an alert for the risk team.
 */
@Service
public class FraudModel {
    private static final Logger log = LoggerFactory.getLogger(FraudModel.class);
    static final String NAME = "elepay-fraud-trees";
    /** Fewer examples than this and a good test result would be luck. */
    static final int MIN_FRAUD = 100, MIN_GENUINE = 2_000, MIN_TEST_FRAUD = 15;
    /** A payment nobody has questioned for this long counts as genuine. */
    static final int SETTLED_DAYS = 45;
    private static final int MAX_ROWS = 100_000;
    static final double MIN_AUC = 0.75;
    /** Alerts for about one payment in a hundred, so people can look at each one; more where fraud is more common than that. */
    private static final double MIN_ALERT_SHARE = 0.01, MAX_ALERT_SHARE = 0.05;

    /** What the model looks at: behaviour only, never a name, number, place or anything about who someone is. */
    static final List<String> FEATURES = List.of("the amount", "the amount compared with this payer's usual",
            "payments by this payer in the last hour", "payments by this payer in the last day",
            "money sent by this payer in the last day", "time since this payer's last payment",
            "how long we have known this payer", "first payment to this receiver",
            "other payers paying this receiver in the last day", "how long we have known this receiver",
            "stopped payments by this payer in the last day", "the hour of the day", "the day of the week",
            "wallet transfer", "payout", "earlier confirmed fraud by this payer", "earlier confirmed fraud with this receiver");

    /** Everything is counted strictly before the payment, so training never sees what was not known at the time. */
    private static final String FEATURE_SQL = """
            SELECT e.id, e.reference_id, e.action_type, e.amount_minor_units, e.created_at, l.fraud,
                   ln(1 + e.amount_minor_units) f0,
                   ln((1 + e.amount_minor_units) / (1 + coalesce(p.avg_30d, e.amount_minor_units))) f1,
                   p.n_1h f2, p.n_24h f3, ln(1 + p.sum_24h) f4,
                   ln(1 + coalesce(extract(epoch FROM e.created_at - p.last_at) / 3600, 8760)) f5,
                   ln(1 + coalesce(extract(epoch FROM e.created_at - p.first_at) / 3600, 0)) f6,
                   CASE WHEN p.same_target = 0 THEN 1 ELSE 0 END f7,
                   t.payers_24h f8, ln(1 + coalesce(extract(epoch FROM e.created_at - t.first_at) / 3600, 0)) f9,
                   p.stopped_24h f10,
                   extract(hour FROM e.created_at AT TIME ZONE 'Africa/Accra') f11,
                   extract(isodow FROM e.created_at AT TIME ZONE 'Africa/Accra') f12,
                   CASE WHEN e.action_type = 'WALLET_TRANSFER' THEN 1 ELSE 0 END f13,
                   CASE WHEN e.action_type = 'PAYOUT' THEN 1 ELSE 0 END f14,
                   p.fraud_before f15, t.fraud_before f16
            FROM risk_evaluations e
            LEFT JOIN fraud_label l ON l.evaluation_id = e.id
            CROSS JOIN LATERAL (
                SELECT avg(b.amount_minor_units) FILTER (WHERE b.created_at > e.created_at - interval '30 days') avg_30d,
                       count(*) FILTER (WHERE b.created_at > e.created_at - interval '1 hour') n_1h,
                       count(*) FILTER (WHERE b.created_at > e.created_at - interval '1 day') n_24h,
                       coalesce(sum(b.amount_minor_units) FILTER (WHERE b.created_at > e.created_at - interval '1 day'), 0) sum_24h,
                       max(b.created_at) last_at, min(b.created_at) first_at,
                       count(*) FILTER (WHERE b.target = e.target) same_target,
                       count(*) FILTER (WHERE b.stopped AND b.created_at > e.created_at - interval '1 day') stopped_24h,
                       count(*) FILTER (WHERE bl.fraud AND bl.labelled_at < e.created_at) fraud_before
                FROM risk_evaluations b LEFT JOIN fraud_label bl ON bl.evaluation_id = b.id
                WHERE b.actor_id = e.actor_id AND b.created_at < e.created_at
                  AND b.created_at > e.created_at - interval '180 days') p
            CROSS JOIN LATERAL (
                SELECT count(DISTINCT b.actor_id) FILTER (WHERE b.actor_id <> e.actor_id
                           AND b.created_at > e.created_at - interval '1 day') payers_24h,
                       min(b.created_at) first_at,
                       count(*) FILTER (WHERE bl.fraud AND bl.labelled_at < e.created_at) fraud_before
                FROM risk_evaluations b LEFT JOIN fraud_label bl ON bl.evaluation_id = b.id
                WHERE b.target = e.target AND b.created_at < e.created_at
                  AND b.created_at > e.created_at - interval '180 days') t
            """;

    private record Example(UUID id, String reference, String action, long amount, Boolean fraud, double[] x) {}

    record Results(int fraud, int genuine, int testPayments, int testFraud, double auc, double averagePrecision,
                   double amountOnlyAveragePrecision, Double currentModelAveragePrecision, double alertsPerThousand,
                   double alertsThatWereFraud, double fraudFound, String verdict) {}

    record ModelView(UUID id, int version, String status, String trainedBy, OffsetDateTime trainedAt, String activatedBy,
                     OffsetDateTime activatedAt, Results results) {}

    record Readiness(long fraud, long genuine, int fraudNeeded, int genuineNeeded) {}

    record Review(UUID id, String action, long amount, OffsetDateTime at, String reference, boolean stopped, String reason,
                  Double score, List<String> because, Boolean fraud, String labelledBy) {}

    private record Loaded(UUID id, int version, BoostedTrees.Model trees, double threshold) {}

    private final JdbcClient db;
    private final ObjectMapper json;
    private final OpsQueue ops;
    private final Audit audit;
    private final ScheduledJobLock jobs;

    FraudModel(JdbcClient db, ObjectMapper json, OpsQueue ops, Audit audit, ScheduledJobLock jobs) {
        this.db = db;
        this.json = json;
        this.ops = ops;
        this.audit = audit;
        this.jobs = jobs;
    }

    // ---- learning ----------------------------------------------------------------------------------------------

    @Transactional(readOnly = true)
    public Readiness readiness() {
        return db.sql("""
                SELECT count(*) FILTER (WHERE l.fraud), count(*) FILTER (WHERE NOT coalesce(l.fraud, false))
                FROM risk_evaluations e LEFT JOIN fraud_label l ON l.evaluation_id = e.id WHERE\s""" + USABLE)
                .param("days", SETTLED_DAYS)
                .query((rs, i) -> new Readiness(rs.getLong(1), rs.getLong(2), MIN_FRAUD, MIN_GENUINE)).single();
    }

    /** Judged by a person, or left unquestioned long enough. A stopped payment nobody judged teaches nothing. */
    private static final String USABLE =
            "e.target IS NOT NULL AND (l.evaluation_id IS NOT NULL OR (NOT e.stopped AND e.created_at < now() - make_interval(days => :days)))";

    /**
     * Trains on the oldest 60% of payments, stops learning by the next 20%, and is judged on the newest 20%, which it has
     * never seen. It becomes a candidate only if it clearly beats guessing, beats looking at the amount alone, and beats
     * the model in use.
     */
    @Transactional
    public ModelView train(String by) {
        if (!jobs.tryLockInCurrentTx("fraud-model-train")) throw ApiException.conflict("already_training", "A model is being trained now");
        var ready = readiness();
        if (ready.fraud() < MIN_FRAUD || ready.genuine() < MIN_GENUINE) {
            throw ApiException.unprocessable("not_enough_examples", "The model needs at least " + MIN_FRAUD + " payments marked as fraud and "
                    + MIN_GENUINE + " genuine ones to learn from. There are " + ready.fraud() + " and " + ready.genuine() + ".");
        }
        List<Example> all = new ArrayList<>(db.sql(FEATURE_SQL + " WHERE " + USABLE + " ORDER BY e.created_at DESC, e.id LIMIT " + MAX_ROWS)
                .param("days", SETTLED_DAYS).query(FraudModel::example).list()).reversed();
        int a = all.size() * 6 / 10, b = all.size() * 8 / 10;
        var learn = all.subList(0, a);
        var check = all.subList(a, b);
        var test = all.subList(b, all.size());
        int testFraud = (int) test.stream().filter(FraudModel::isFraud).count();
        if (testFraud < MIN_TEST_FRAUD || check.stream().noneMatch(FraudModel::isFraud) || learn.stream().noneMatch(FraudModel::isFraud)) {
            throw ApiException.unprocessable("not_enough_recent_fraud", "Only " + testFraud + " of the newest payments are marked as fraud; "
                    + MIN_TEST_FRAUD + " are needed to test the model fairly.");
        }
        var trees = BoostedTrees.fit(xs(learn), ys(learn), xs(check), ys(check));
        double threshold = alertLine(scores(trees, check), ys(check));

        double[] scored = scores(trees, test);
        boolean[] truth = ys(test);
        double ap = BoostedTrees.averagePrecision(scored, truth), auc = BoostedTrees.auc(scored, truth);
        double byAmount = BoostedTrees.averagePrecision(test.stream().mapToDouble(Example::amount).toArray(), truth);
        Double current = active().map(m -> BoostedTrees.averagePrecision(scores(m.trees(), test), truth)).orElse(null);
        int alerts = 0, right = 0;
        for (int i = 0; i < scored.length; i++) if (scored[i] >= threshold) {
            alerts++;
            if (truth[i]) right++;
        }
        String verdict = auc < MIN_AUC ? "Not good enough: it barely beats guessing."
                : ap <= byAmount ? "Not good enough: looking at the amount alone does as well."
                : right == 0 ? "Not good enough: none of its alerts were fraud."
                : current != null && ap <= current ? "Not good enough: the model in use does as well." : "Good enough to use.";
        var results = new Results((int) all.stream().filter(FraudModel::isFraud).count(),
                (int) all.stream().filter(e -> !isFraud(e)).count(), test.size(), testFraud, auc, ap, byAmount, current,
                1000.0 * alerts / test.size(), alerts == 0 ? 0 : (double) right / alerts, (double) right / testFraud, verdict);
        UUID id = UUID.randomUUID();
        db.sql("""
                INSERT INTO fraud_model (id, status, trained_by, results, trees, threshold)
                VALUES (:id, :status, :by, CAST(:results AS jsonb), CAST(:trees AS jsonb), :threshold)""")
                .param("id", id).param("status", verdict.startsWith("Good") ? "candidate" : "not_good_enough").param("by", by)
                .param("results", json.writeValueAsString(results)).param("trees", json.writeValueAsString(trees))
                .param("threshold", threshold).update();
        audit.record(by, "fraud_model.trained", "fraud_model:" + id, Map.of("verdict", verdict, "auc", auc));
        return models().stream().filter(m -> m.id().equals(id)).findFirst().orElseThrow();
    }

    /**
     * The score from which to alert. Taking only the top hundredth when, say, one payment in twenty is fraud would put
     * the line among the very highest frauds, and the next month's frauds could all fall just under it.
     */
    static double alertLine(double[] scores, boolean[] fraud) {
        double frauds = 0;
        for (boolean f : fraud) if (f) frauds++;
        double share = Math.clamp(frauds / fraud.length, MIN_ALERT_SHARE, MAX_ALERT_SHARE);
        double[] sorted = scores.clone();
        Arrays.sort(sorted);
        return Math.max(sorted[sorted.length - Math.max(1, (int) Math.round(sorted.length * share))], 1e-9);
    }

    private static boolean isFraud(Example e) { return Boolean.TRUE.equals(e.fraud()); }

    private static double[][] xs(List<Example> list) { return list.stream().map(Example::x).toArray(double[][]::new); }

    private static boolean[] ys(List<Example> list) {
        boolean[] y = new boolean[list.size()];
        for (int i = 0; i < y.length; i++) y[i] = isFraud(list.get(i));
        return y;
    }

    private static double[] scores(BoostedTrees.Model m, List<Example> list) {
        return list.stream().mapToDouble(e -> m.probability(e.x())).toArray();
    }

    private static Example example(java.sql.ResultSet rs, int row) throws java.sql.SQLException {
        double[] x = new double[FEATURES.size()];
        for (int f = 0; f < x.length; f++) x[f] = rs.getDouble("f" + f);
        return new Example(rs.getObject("id", UUID.class), rs.getString("reference_id"), rs.getString("action_type"),
                rs.getLong("amount_minor_units"), (Boolean) rs.getObject("fraud"), x);
    }

    // ---- which model is in use ---------------------------------------------------------------------------------

    @Transactional(readOnly = true)
    public List<ModelView> models() {
        return db.sql("""
                SELECT id, version, status, trained_by, trained_at, activated_by, activated_at, results::text AS results
                FROM fraud_model ORDER BY version DESC LIMIT 20""")
                .query((rs, i) -> new ModelView(rs.getObject("id", UUID.class), rs.getInt("version"), rs.getString("status"),
                        rs.getString("trained_by"), rs.getObject("trained_at", OffsetDateTime.class), rs.getString("activated_by"),
                        rs.getObject("activated_at", OffsetDateTime.class), json.readValue(rs.getString("results"), Results.class))).list();
    }

    private Optional<Loaded> active() {
        return db.sql("SELECT id, version, trees::text AS trees, threshold FROM fraud_model WHERE status = 'active'")
                .query((rs, i) -> new Loaded(rs.getObject("id", UUID.class), rs.getInt("version"),
                        json.readValue(rs.getString("trees"), BoostedTrees.Model.class), rs.getDouble("threshold"))).optional();
    }

    void requireUsable(UUID id) {
        boolean usable = db.sql("SELECT count(*) FROM fraud_model WHERE id = :id AND status IN ('candidate', 'retired')")
                .param("id", id).query(Long.class).single() == 1;
        if (!usable) throw ApiException.conflict("model_not_usable", "Only a model that passed its test, or was used before, can be switched on");
    }

    @Transactional
    void activate(UUID id, String by) {
        requireUsable(id);
        db.sql("UPDATE fraud_model SET status = 'retired' WHERE status = 'active'").update();
        db.sql("UPDATE fraud_model SET status = 'active', activated_by = :by, activated_at = now() WHERE id = :id")
                .param("by", by).param("id", id).update();
        audit.record(by, "fraud_model.activated", "fraud_model:" + id, Map.of());
    }

    @Transactional
    void switchOff(String by) {
        db.sql("UPDATE fraud_model SET status = 'retired' WHERE status = 'active'").update();
        audit.record(by, "fraud_model.switched_off", "fraud_model", Map.of());
    }

    // ---- watching ----------------------------------------------------------------------------------------------

    @Scheduled(fixedDelayString = "${elepay.risk.fraud-model.interval-ms:60000}")
    void watch() {
        jobs.runIfLeader("fraud-model-watch", () -> {
            try {
                scoreRecent();
            } catch (RuntimeException e) {
                log.warn("Fraud model could not look at recent payments; payments are not affected: {}", e.toString());
            }
        });
    }

    /** Looks at payments of the last day it has not seen. Returns how many alerts it raised. */
    @Transactional
    int scoreRecent() {
        var model = active().orElse(null);
        if (model == null) return 0;
        var fresh = db.sql(FEATURE_SQL + """
                 WHERE e.target IS NOT NULL AND e.created_at > now() - interval '1 day'
                   AND NOT EXISTS (SELECT 1 FROM risk_model_predictions m WHERE m.evaluation_id = e.id)
                 ORDER BY e.created_at LIMIT 500""").query(FraudModel::example).list();
        int alerts = 0;
        for (Example e : fresh) {
            double p = model.trees().probability(e.x());
            List<String> because = because(model.trees(), e.x());
            db.sql("""
                    INSERT INTO risk_model_predictions (id, evaluation_id, transaction_id, model_name, model_version, raw_score,
                        fraud_probability, feature_vector_json, top_features_json, is_experimental)
                    VALUES (:id, :e, :ref, :name, :version, :p, :p, :x, :because, false) ON CONFLICT (evaluation_id) DO NOTHING""")
                    .param("id", UUID.randomUUID()).param("e", e.id()).param("ref", e.reference() == null ? e.id().toString() : e.reference())
                    .param("name", NAME).param("version", String.valueOf(model.version())).param("p", p)
                    .param("x", json.writeValueAsString(e.x())).param("because", json.writeValueAsString(because)).update();
            if (p >= model.threshold()) {
                alerts++;
                Map<String, Object> details = new LinkedHashMap<>();
                details.put("amount", e.amount());
                details.put("action", e.action());
                details.put("because", because);
                details.put("reviewUnder", "Fraud");
                ops.raise("fraud_model_alert", "medium", "payment:" + e.id(), details);
            }
        }
        return alerts;
    }

    /** The three things that most raised this score. */
    private static List<String> because(BoostedTrees.Model trees, double[] x) {
        double[] moved = trees.contributions(x);
        return java.util.stream.IntStream.range(0, moved.length).boxed().filter(f -> moved[f] > 0.05)
                .sorted((a, b) -> Double.compare(moved[b], moved[a])).limit(3).map(FEATURES::get).toList();
    }

    // ---- what people decide ------------------------------------------------------------------------------------

    /** Payments worth a look: model alerts and stopped payments nobody has judged, riskiest first. */
    @Transactional(readOnly = true)
    public List<Review> toReview() {
        return reviews("""
                WHERE l.evaluation_id IS NULL AND e.created_at > now() - interval '60 days' AND e.target IS NOT NULL
                  AND (e.stopped AND e.decision = 'REJECT' OR m.fraud_probability >= (SELECT threshold FROM fraud_model WHERE status = 'active'))
                ORDER BY m.fraud_probability DESC NULLS LAST, e.created_at DESC LIMIT 100""", null);
    }

    /** One payment by its reference, so staff can also mark a fraud the model and the rules both missed. */
    @Transactional(readOnly = true)
    public List<Review> find(String reference) {
        return reviews("WHERE e.reference_id = :ref AND e.target IS NOT NULL ORDER BY e.created_at DESC LIMIT 10", reference);
    }

    private List<Review> reviews(String where, String reference) {
        var sql = db.sql("""
                SELECT e.id, e.action_type, e.amount_minor_units, e.created_at, e.reference_id, e.stopped, e.reason,
                       m.fraud_probability, m.top_features_json, l.fraud, l.labelled_by
                FROM risk_evaluations e LEFT JOIN fraud_label l ON l.evaluation_id = e.id
                LEFT JOIN risk_model_predictions m ON m.evaluation_id = e.id\s""" + where);
        if (reference != null) sql = sql.param("ref", reference);
        return sql.query((rs, i) -> new Review(rs.getObject(1, UUID.class), rs.getString(2), rs.getLong(3),
                rs.getObject(4, OffsetDateTime.class), rs.getString(5), rs.getBoolean(6), rs.getString(7),
                (Double) rs.getObject(8), rs.getString(9) == null ? List.of() : List.of(json.readValue(rs.getString(9), String[].class)),
                (Boolean) rs.getObject(10), rs.getString(11))).list();
    }

    @Transactional
    public void judge(UUID evaluation, boolean fraud, String note, String by) {
        if (db.sql("SELECT count(*) FROM risk_evaluations WHERE id = :id").param("id", evaluation).query(Long.class).single() == 0) {
            throw ApiException.notFound("Payment not found");
        }
        db.sql("""
                INSERT INTO fraud_label (evaluation_id, fraud, note, labelled_by) VALUES (:id, :fraud, :note, :by)
                ON CONFLICT (evaluation_id) DO UPDATE SET fraud = EXCLUDED.fraud, note = EXCLUDED.note,
                    labelled_by = EXCLUDED.labelled_by, labelled_at = now()""")
                .param("id", evaluation).param("fraud", fraud).param("note", note).param("by", by).update();
        audit.record(by, "fraud.judged", "payment:" + evaluation, Map.of("fraud", fraud, "note", String.valueOf(note)));
    }
}
