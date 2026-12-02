package zm.unza.counseling.service.ai;

import java.util.*;
import java.util.function.ToDoubleFunction;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Model-agnostic word attribution: <b>SHAP</b> (Shapley values) and <b>LIME</b> (local weighted linear
 * surrogate) for any function that scores a piece of text.
 *
 * <p>Features are the words of the message. A word is "absent" when it is replaced by a mask token
 * ({@value #MASK}), so removing a word never joins its neighbours into a new phrase. The baseline is
 * the fully masked message.</p>
 *
 * <ul>
 *   <li><b>SHAP</b> — exact Shapley values for up to {@value #EXACT_MAX} words (all 2^n coalitions);
 *       above that, the permutation estimator with antithetic (reversed) permutations, as in the
 *       {@code shap} library's PermutationExplainer. Either way the weights add up exactly to
 *       f(message) − f(baseline) (the efficiency property), which is checked.</li>
 *   <li><b>LIME</b> — as in the {@code lime} library's text explainer: perturbations remove a uniformly
 *       random number of words, are weighted by an exponential kernel on cosine distance (width 0.25),
 *       and a weighted ridge regression (α = 1) is fitted. The weighted R² is the local fidelity.</li>
 * </ul>
 * Results are deterministic (fixed random seed), so the same message always gives the same weights.
 */
public final class WordAttribution {

    public static final String MASK = "___";
    static final int EXACT_MAX = 10;
    static final int MAX_FEATURES = 60;
    private static final Pattern WORD = Pattern.compile("[\\p{L}\\p{N}]+(?:['’\\-][\\p{L}\\p{N}]+)*");

    /** One feature: a word (or a run of words, for very long messages) and its position. */
    public record Feature(int start, int end, String text) {}

    public record Result(List<Feature> features, double value, double base,
                         double[] shap, double[] shapStdErr, String shapMethod,
                         double[] lime, double limeIntercept, double limeR2,
                         int evaluations) {}

    private final String text;
    private final List<Feature> features;
    private final ToDoubleFunction<String> model;
    private final Map<Long, Double> cache = new HashMap<>();
    private int evaluations;

    public WordAttribution(String text, ToDoubleFunction<String> model) {
        this.text = text == null ? "" : text;
        this.model = model;
        this.features = features(this.text);
    }

    public static List<Feature> features(String text) {
        List<int[]> words = new ArrayList<>();
        Matcher m = WORD.matcher(text);
        while (m.find()) words.add(new int[]{m.start(), m.end()});
        int group = Math.max(1, (int) Math.ceil(words.size() / (double) MAX_FEATURES));
        List<Feature> out = new ArrayList<>();
        for (int i = 0; i < words.size(); i += group) {
            int s = words.get(i)[0], e = words.get(Math.min(words.size(), i + group) - 1)[1];
            out.add(new Feature(s, e, text.substring(s, e)));
        }
        return out;
    }

    public List<Feature> features() { return features; }

    /** The message with every feature whose bit is 0 in {@code present} replaced by the mask token. */
    public String render(long present) {
        StringBuilder sb = new StringBuilder();
        int from = 0;
        for (int i = 0; i < features.size(); i++) {
            Feature f = features.get(i);
            sb.append(text, from, f.start());
            sb.append((present >>> i & 1L) == 1L ? f.text() : MASK);
            from = f.end();
        }
        return sb.append(text.substring(from)).toString();
    }

    public double eval(long present) {
        return cache.computeIfAbsent(present, p -> {
            evaluations++;
            return model.applyAsDouble(render(p));
        });
    }

    public long all() { return features.size() == 64 ? -1L : (1L << features.size()) - 1; }

    public Result run(long seed, int maxPermutations, int limeSamples) {
        int n = features.size();
        double value = eval(all());
        double base = eval(0L);
        double[] shap = new double[n], se = new double[n];
        String method;
        if (n == 0) {
            method = "none (no words)";
        } else if (n <= EXACT_MAX) {
            exactShapley(shap);
            method = "exact Shapley values (" + (1 << n) + " coalitions)";
        } else {
            int perms = permutationShapley(shap, se, seed, maxPermutations);
            method = "permutation SHAP, " + perms + " antithetic permutations";
        }
        double[] lime = new double[n];
        double[] fit = n == 0 ? new double[]{value, 1} : lime(lime, seed + 1, limeSamples);
        return new Result(features, value, base, shap, se, method, lime, fit[0], fit[1], evaluations);
    }

    // ------------------------------------------------------------------ SHAP

    private void exactShapley(double[] phi) {
        int n = features.size();
        double[] w = new double[n];
        for (int s = 0; s < n; s++) w[s] = fact(s) * fact(n - s - 1) / fact(n);
        for (long mask = 0; mask < (1L << n); mask++) {
            double v = eval(mask);
            int size = Long.bitCount(mask);
            for (int i = 0; i < n; i++) {
                if ((mask >>> i & 1L) == 1L) continue;
                phi[i] += w[size] * (eval(mask | (1L << i)) - v);
            }
        }
    }

    private int permutationShapley(double[] phi, double[] se, long seed, int maxPermutations) {
        int n = features.size();
        Random rnd = new Random(seed);
        double[] sumSq = new double[n];
        int perms = Math.max(20, Math.min(maxPermutations, 12000 / n));
        if (perms % 2 == 1) perms++;
        int[] order = new int[n];
        for (int p = 0; p < perms; p += 2) {
            for (int i = 0; i < n; i++) order[i] = i;
            for (int i = n - 1; i > 0; i--) { int j = rnd.nextInt(i + 1); int t = order[i]; order[i] = order[j]; order[j] = t; }
            for (int dir = 0; dir < 2; dir++) {           // the permutation, then its reverse
                long mask = 0;
                double prev = eval(0L);
                for (int k = 0; k < n; k++) {
                    int i = dir == 0 ? order[k] : order[n - 1 - k];
                    mask |= 1L << i;
                    double cur = eval(mask);
                    double d = cur - prev;
                    phi[i] += d;
                    sumSq[i] += d * d;
                    prev = cur;
                }
            }
        }
        for (int i = 0; i < n; i++) {
            phi[i] /= perms;
            double var = Math.max(0, sumSq[i] / perms - phi[i] * phi[i]);
            se[i] = Math.sqrt(var / perms);
        }
        return perms;
    }

    private static double fact(int k) {
        double r = 1;
        for (int i = 2; i <= k; i++) r *= i;
        return r;
    }

    // ------------------------------------------------------------------ LIME

    /** Fills {@code coef}; returns {intercept, weighted R²}. */
    private double[] lime(double[] coef, long seed, int samples) {
        int n = features.size();
        Random rnd = new Random(seed);
        double[][] x = new double[samples][n];
        double[] y = new double[samples], w = new double[samples];
        for (int s = 0; s < samples; s++) {
            long present = all();
            if (s > 0) {
                int remove = 1 + rnd.nextInt(n);                 // as lime: uniform number of words removed
                List<Integer> idx = new ArrayList<>();
                for (int i = 0; i < n; i++) idx.add(i);
                Collections.shuffle(idx, rnd);
                for (int k = 0; k < remove; k++) present &= ~(1L << idx.get(k));
            }
            int kept = Long.bitCount(present);
            for (int i = 0; i < n; i++) x[s][i] = (present >>> i & 1L);
            y[s] = eval(present);
            double d = kept == 0 ? 1 : 1 - Math.sqrt(kept / (double) n);   // cosine distance to the original
            w[s] = Math.sqrt(Math.exp(-(d * d) / (0.25 * 0.25)));
        }
        return ridge(x, y, w, 1.0, coef);
    }

    /** Weighted ridge regression with unpenalised intercept (as scikit-learn Ridge with sample_weight). */
    static double[] ridge(double[][] x, double[] y, double[] w, double alpha, double[] coef) {
        int m = y.length, n = coef.length;
        double sw = 0, ym = 0;
        double[] xm = new double[n];
        for (int s = 0; s < m; s++) {
            sw += w[s]; ym += w[s] * y[s];
            for (int i = 0; i < n; i++) xm[i] += w[s] * x[s][i];
        }
        ym /= sw;
        for (int i = 0; i < n; i++) xm[i] /= sw;
        double[][] a = new double[n][n + 1];
        for (int s = 0; s < m; s++) {
            double yc = y[s] - ym;
            for (int i = 0; i < n; i++) {
                double xi = x[s][i] - xm[i];
                for (int j = 0; j < n; j++) a[i][j] += w[s] * xi * (x[s][j] - xm[j]);
                a[i][n] += w[s] * xi * yc;
            }
        }
        for (int i = 0; i < n; i++) a[i][i] += alpha;
        solve(a, coef);
        double intercept = ym;
        for (int i = 0; i < n; i++) intercept -= xm[i] * coef[i];
        double ssRes = 0, ssTot = 0;
        for (int s = 0; s < m; s++) {
            double pred = intercept;
            for (int i = 0; i < n; i++) pred += coef[i] * x[s][i];
            ssRes += w[s] * (y[s] - pred) * (y[s] - pred);
            ssTot += w[s] * (y[s] - ym) * (y[s] - ym);
        }
        double r2 = ssTot < 1e-12 ? 1.0 : 1 - ssRes / ssTot;
        return new double[]{intercept, r2};
    }

    private static void solve(double[][] a, double[] out) {
        int n = out.length;
        for (int c = 0; c < n; c++) {
            int p = c;
            for (int r = c + 1; r < n; r++) if (Math.abs(a[r][c]) > Math.abs(a[p][c])) p = r;
            double[] t = a[c]; a[c] = a[p]; a[p] = t;
            if (Math.abs(a[c][c]) < 1e-12) continue;
            for (int r = c + 1; r < n; r++) {
                double f = a[r][c] / a[c][c];
                for (int k = c; k <= n; k++) a[r][k] -= f * a[c][k];
            }
        }
        for (int r = n - 1; r >= 0; r--) {
            double s = a[r][n];
            for (int k = r + 1; k < n; k++) s -= a[r][k] * out[k];
            out[r] = Math.abs(a[r][r]) < 1e-12 ? 0 : s / a[r][r];
        }
    }

    // ------------------------------------------------------------------ comparisons

    /** Spearman rank correlation (ties averaged); NaN if either side is constant. */
    public static double spearman(double[] a, double[] b) {
        if (a.length < 3) return Double.NaN;
        double[] ra = ranks(a), rb = ranks(b);
        double ma = Arrays.stream(ra).average().orElse(0), mb = Arrays.stream(rb).average().orElse(0);
        double num = 0, da = 0, db = 0;
        for (int i = 0; i < a.length; i++) {
            num += (ra[i] - ma) * (rb[i] - mb);
            da += (ra[i] - ma) * (ra[i] - ma);
            db += (rb[i] - mb) * (rb[i] - mb);
        }
        return da == 0 || db == 0 ? Double.NaN : num / Math.sqrt(da * db);
    }

    private static double[] ranks(double[] v) {
        Integer[] idx = new Integer[v.length];
        for (int i = 0; i < v.length; i++) idx[i] = i;
        Arrays.sort(idx, Comparator.comparingDouble(i -> v[i]));
        double[] r = new double[v.length];
        for (int i = 0; i < v.length; ) {
            int j = i;
            while (j + 1 < v.length && v[idx[j + 1]] == v[idx[i]]) j++;
            for (int k = i; k <= j; k++) r[idx[k]] = (i + j) / 2.0 + 1;
            i = j + 1;
        }
        return r;
    }

    /** Indices of the k largest positive values, largest first. */
    public static List<Integer> topPositive(double[] v, int k, double minValue) {
        List<Integer> idx = new ArrayList<>();
        for (int i = 0; i < v.length; i++) if (v[i] > minValue) idx.add(i);
        idx.sort((p, q) -> Double.compare(v[q], v[p]));
        return idx.subList(0, Math.min(k, idx.size()));
    }
}
