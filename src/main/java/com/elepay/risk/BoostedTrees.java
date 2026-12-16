package com.elepay.risk;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/**
 * Gradient-boosted decision trees for yes/no outcomes, learned from data: each tree is fitted to what the trees before it
 * still get wrong (logistic loss, second-order gains, L2 regularisation), and learning stops when a separate validation
 * set no longer improves. Plain Java and deterministic: the same data always gives the same model.
 */
final class BoostedTrees {
    private static final int MAX_ROUNDS = 300, PATIENCE = 25, DEPTH = 3, BINS = 64;
    private static final double RATE = 0.1, LAMBDA = 1.0, MIN_HESSIAN = 1.0, MIN_GAIN = 1e-6;

    /** Nodes in arrays. {@code feature[n] < 0} is a leaf. {@code value[n]} is the node's own output, kept for explanations. */
    record Tree(int[] feature, double[] threshold, int[] left, int[] right, double[] value) {}

    record Model(double base, List<Tree> trees) {
        double probability(double[] x) {
            double margin = base;
            for (Tree t : trees) margin += t.value()[leaf(t, x, null)];
            return 1 / (1 + Math.exp(-margin));
        }

        /** How far each feature moved this one answer, up (towards fraud) or down. */
        double[] contributions(double[] x) {
            double[] moved = new double[x.length];
            for (Tree t : trees) leaf(t, x, moved);
            return moved;
        }

        private static int leaf(Tree t, double[] x, double[] moved) {
            int n = 0;
            while (t.feature()[n] >= 0) {
                int f = t.feature()[n], next = x[f] <= t.threshold()[n] ? t.left()[n] : t.right()[n];
                if (moved != null) moved[f] += t.value()[next] - t.value()[n];
                n = next;
            }
            return n;
        }
    }

    private BoostedTrees() {}

    static Model fit(double[][] x, boolean[] y, double[][] validX, boolean[] validY) {
        int rows = x.length, features = x[0].length;
        double[][] cuts = new double[features][];
        for (int f = 0; f < features; f++) cuts[f] = cuts(x, f);
        int[][] bin = new int[rows][features];
        for (int i = 0; i < rows; i++) for (int f = 0; f < features; f++) bin[i][f] = binOf(cuts[f], x[i][f]);

        double positives = 0;
        for (boolean b : y) if (b) positives++;
        double rate = Math.clamp(positives / rows, 1e-6, 1 - 1e-6), base = Math.log(rate / (1 - rate));
        double[] margin = new double[rows], validMargin = new double[validX.length];
        Arrays.fill(margin, base);
        Arrays.fill(validMargin, base);
        List<Tree> trees = new ArrayList<>();
        double best = loss(validMargin, validY);
        int keep = 0;
        for (int round = 1; round <= MAX_ROUNDS && round - keep <= PATIENCE; round++) {
            double[] g = new double[rows], h = new double[rows];
            for (int i = 0; i < rows; i++) {
                double p = 1 / (1 + Math.exp(-margin[i]));
                g[i] = p - (y[i] ? 1 : 0);
                h[i] = Math.max(p * (1 - p), 1e-12);
            }
            Tree tree = new Grower(bin, cuts, g, h).grow();
            if (tree.feature()[0] < 0) break; // Nothing left to learn.
            trees.add(tree);
            for (int i = 0; i < rows; i++) margin[i] += tree.value()[Model.leaf(tree, x[i], null)];
            for (int i = 0; i < validX.length; i++) validMargin[i] += tree.value()[Model.leaf(tree, validX[i], null)];
            double now = loss(validMargin, validY);
            if (now < best - 1e-7) {
                best = now;
                keep = round;
            }
        }
        return new Model(base, List.copyOf(trees.subList(0, keep)));
    }

    private static double loss(double[] margin, boolean[] y) {
        double sum = 0;
        for (int i = 0; i < y.length; i++) sum += Math.log1p(Math.exp(y[i] ? -margin[i] : margin[i]));
        return sum / Math.max(1, y.length);
    }

    /** Upper edges of up to {@value #BINS} groups of about equal size. */
    private static double[] cuts(double[][] x, int f) {
        double[] v = new double[x.length];
        for (int i = 0; i < v.length; i++) v[i] = x[i][f];
        Arrays.sort(v);
        double[] out = new double[BINS];
        int n = 0;
        for (int b = 1; b < BINS; b++) {
            double c = v[(int) ((long) b * (v.length - 1) / BINS)];
            if (c < v[v.length - 1] && (n == 0 || c > out[n - 1])) out[n++] = c;
        }
        return Arrays.copyOf(out, n);
    }

    private static int binOf(double[] cuts, double v) {
        int at = Arrays.binarySearch(cuts, v);
        return at >= 0 ? at : -at - 1;
    }

    private static final class Grower {
        private final int[][] bin;
        private final double[][] cuts;
        private final double[] g, h;
        private final int[] feature, left, right;
        private final double[] threshold, value;
        private int nodes;

        Grower(int[][] bin, double[][] cuts, double[] g, double[] h) {
            this.bin = bin;
            this.cuts = cuts;
            this.g = g;
            this.h = h;
            int max = (1 << (DEPTH + 1)) - 1;
            feature = new int[max];
            left = new int[max];
            right = new int[max];
            threshold = new double[max];
            value = new double[max];
        }

        Tree grow() {
            int[] all = new int[bin.length];
            for (int i = 0; i < all.length; i++) all[i] = i;
            node(all, 0);
            return new Tree(Arrays.copyOf(feature, nodes), Arrays.copyOf(threshold, nodes), Arrays.copyOf(left, nodes),
                    Arrays.copyOf(right, nodes), Arrays.copyOf(value, nodes));
        }

        private int node(int[] rows, int depth) {
            int id = nodes++;
            double sumG = 0, sumH = 0;
            for (int i : rows) {
                sumG += g[i];
                sumH += h[i];
            }
            value[id] = -RATE * sumG / (sumH + LAMBDA);
            feature[id] = -1;
            if (depth == DEPTH) return id;
            double bestGain = MIN_GAIN;
            int bestF = -1, bestB = -1;
            for (int f = 0; f < cuts.length; f++) {
                double[] bg = new double[cuts[f].length + 1], bh = new double[cuts[f].length + 1];
                for (int i : rows) {
                    bg[bin[i][f]] += g[i];
                    bh[bin[i][f]] += h[i];
                }
                double lg = 0, lh = 0;
                for (int b = 0; b < cuts[f].length; b++) {
                    lg += bg[b];
                    lh += bh[b];
                    double rg = sumG - lg, rh = sumH - lh;
                    if (lh < MIN_HESSIAN || rh < MIN_HESSIAN) continue;
                    double gain = lg * lg / (lh + LAMBDA) + rg * rg / (rh + LAMBDA) - sumG * sumG / (sumH + LAMBDA);
                    if (gain > bestGain) {
                        bestGain = gain;
                        bestF = f;
                        bestB = b;
                    }
                }
            }
            if (bestF < 0) return id;
            int f = bestF, b = bestB;
            feature[id] = f;
            threshold[id] = cuts[f][b];
            left[id] = node(Arrays.stream(rows).filter(i -> bin[i][f] <= b).toArray(), depth + 1);
            right[id] = node(Arrays.stream(rows).filter(i -> bin[i][f] > b).toArray(), depth + 1);
            return id;
        }
    }

    // ---- how good is a ranking? --------------------------------------------------------------------------------

    /** Chance that a random fraud scores above a random genuine payment. 0.5 is guessing. */
    static double auc(double[] score, boolean[] y) {
        Integer[] order = order(score, false);
        double rankSum = 0, pos = 0;
        for (int i = 0; i < order.length; ) {
            int j = i;
            while (j < order.length && score[order[j]] == score[order[i]]) j++;
            double rank = (i + 1 + j) / 2.0;
            for (int k = i; k < j; k++) if (y[order[k]]) {
                rankSum += rank;
                pos++;
            }
            i = j;
        }
        double neg = order.length - pos;
        return pos == 0 || neg == 0 ? 0.5 : (rankSum - pos * (pos + 1) / 2) / (pos * neg);
    }

    /** Average precision: how clean the top of the list is, which is what a small review team works from. */
    static double averagePrecision(double[] score, boolean[] y) {
        Integer[] order = order(score, true);
        double hits = 0, sum = 0, seen = 0, pos = 0;
        for (boolean b : y) if (b) pos++;
        for (int i = 0; i < order.length; ) {
            int j = i, group = 0;
            while (j < order.length && score[order[j]] == score[order[i]]) if (y[order[j++]]) group++;
            seen += j - i;
            hits += group;
            sum += group * hits / seen;
            i = j;
        }
        return pos == 0 ? 0 : sum / pos;
    }

    private static Integer[] order(double[] score, boolean descending) {
        Integer[] o = new Integer[score.length];
        for (int i = 0; i < o.length; i++) o[i] = i;
        Arrays.sort(o, (a, b) -> descending ? Double.compare(score[b], score[a]) : Double.compare(score[a], score[b]));
        return o;
    }
}
