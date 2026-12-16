package com.elepay.risk;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.Random;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.ObjectMapper;

/** The learner must find a pattern that is there, and must not invent one that is not. */
class BoostedTreesTest {
    private record Data(double[][] x, boolean[] y) {}

    /** Positive only where two features combine; neither says anything alone beyond that. Features 2 to 4 are noise. */
    private static Data data(long seed, int n, boolean pattern) {
        var r = new Random(seed);
        var d = new Data(new double[n][5], new boolean[n]);
        for (int i = 0; i < n; i++) {
            for (int f = 0; f < 5; f++) d.x()[i][f] = r.nextDouble();
            boolean hit = d.x()[i][0] > 0.7 && d.x()[i][1] < 0.4;
            d.y()[i] = r.nextDouble() < (pattern ? (hit ? 0.6 : 0.01) : 0.05);
        }
        return d;
    }

    private static double[] score(BoostedTrees.Model m, double[][] x) {
        double[] s = new double[x.length];
        for (int i = 0; i < s.length; i++) s[i] = m.probability(x[i]);
        return s;
    }

    @Test
    void findsACombinationOnDataItHasNeverSeen() {
        Data learn = data(1, 6_000, true), check = data(2, 2_000, true), test = data(3, 4_000, true);
        var m = BoostedTrees.fit(learn.x(), learn.y(), check.x(), check.y());
        double[] s = score(m, test.x());
        assertThat(BoostedTrees.auc(s, test.y())).isGreaterThan(0.85);
        assertThat(BoostedTrees.averagePrecision(s, test.y())).isGreaterThan(0.45);
        // Its percentages mean what they say: about 60% where the pattern holds, about 1% where it does not.
        assertThat(m.probability(new double[] {0.9, 0.1, 0.5, 0.5, 0.5})).isBetween(0.45, 0.75);
        assertThat(m.probability(new double[] {0.2, 0.8, 0.5, 0.5, 0.5})).isLessThan(0.04);
        double[] moved = m.contributions(new double[] {0.9, 0.1, 0.5, 0.5, 0.5});
        assertThat(moved[0]).isGreaterThan(1);
        assertThat(Math.abs(moved[3])).isLessThan(0.5);
    }

    @Test
    void doesNotClaimToFindAnythingInNoise() {
        Data learn = data(4, 6_000, false), check = data(5, 2_000, false), test = data(6, 4_000, false);
        var m = BoostedTrees.fit(learn.x(), learn.y(), check.x(), check.y());
        assertThat(BoostedTrees.auc(score(m, test.x()), test.y())).isBetween(0.42, 0.58);
    }

    @Test
    void givesTheSameModelAgainAndSurvivesBeingSaved() {
        Data learn = data(7, 3_000, true), check = data(8, 1_000, true);
        var json = new ObjectMapper();
        String one = json.writeValueAsString(BoostedTrees.fit(learn.x(), learn.y(), check.x(), check.y()));
        assertThat(json.writeValueAsString(BoostedTrees.fit(learn.x(), learn.y(), check.x(), check.y()))).isEqualTo(one);
        var back = json.readValue(one, BoostedTrees.Model.class);
        var m = BoostedTrees.fit(learn.x(), learn.y(), check.x(), check.y());
        assertThat(score(back, check.x())).containsExactly(score(m, check.x()));
    }

    @Test
    void measuresRankingsCorrectly() {
        boolean[] y = {true, false, true, false};
        assertThat(BoostedTrees.auc(new double[] {4, 3, 2, 1}, y)).isEqualTo(0.75);
        assertThat(BoostedTrees.auc(new double[] {1, 1, 1, 1}, y)).isEqualTo(0.5);
        assertThat(BoostedTrees.averagePrecision(new double[] {4, 3, 2, 1}, y)).isEqualTo((1 + 2 / 3.0) / 2);
        assertThat(BoostedTrees.averagePrecision(new double[] {1, 1, 1, 1}, y)).isEqualTo(0.5);
    }

    /** One payment in twenty is fraud and all of it ranks highest: the line must sit under the frauds, not inside them. */
    @Test
    void alertsReachDownToTheFraudWhenFraudIsCommon() {
        double[] scores = new double[1_000];
        boolean[] fraud = new boolean[1_000];
        for (int i = 0; i < 1_000; i++) {
            fraud[i] = i < 50;
            scores[i] = fraud[i] ? 0.90 + i * 0.001 : 0.01;
        }
        assertThat(FraudModel.alertLine(scores, fraud)).isEqualTo(0.90);
        // Rare fraud still gives the team about one payment in a hundred to look at, and never more than one in twenty.
        assertThat(alertsWithFraud(2)).isEqualTo(10);
        assertThat(alertsWithFraud(400)).isEqualTo(50);
    }

    private static long alertsWithFraud(int frauds) {
        double[] scores = new double[1_000];
        boolean[] fraud = new boolean[1_000];
        for (int i = 0; i < 1_000; i++) {
            scores[i] = 1 - i / 1_000.0;
            fraud[i] = i < frauds;
        }
        double line = FraudModel.alertLine(scores, fraud);
        return java.util.Arrays.stream(scores).filter(s -> s >= line).count();
    }
}
