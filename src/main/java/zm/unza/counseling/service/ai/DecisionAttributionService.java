package zm.unza.counseling.service.ai;

import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import zm.unza.counseling.entity.AiCounsellingScenario;
import zm.unza.counseling.repository.AiCounsellingScenarioRepository;
import zm.unza.counseling.service.CrisisDetectionService.Severity;

import java.util.*;
import java.util.function.ToDoubleFunction;

/**
 * SHAP and LIME word weights for the two decisions the AI assistant makes about a student's message,
 * plus automatic checks that the weights (and the decisions) behave as intended.
 *
 * <ol>
 *   <li><b>Risk decision</b> — the crisis detector's rating (0 = no concern, 1 = HIGH, 2 = CRITICAL).
 *       This decides escalation to counsellors/admins (and Security for CRITICAL).</li>
 *   <li><b>Guidance decision</b> — how strongly the message matches the counsellor-written scenario
 *       the assistant picked to guide its reply (BM25 score; a scenario is only used above
 *       {@link AiKnowledgeService#minMatchScore()}).</li>
 * </ol>
 * The wording of the reply itself comes from an external language model, which is not explained
 * here: attributing it would need hundreds of paid model calls per message.
 */
@Service
@RequiredArgsConstructor
public class DecisionAttributionService {

    private static final long SEED = 20261202L;
    private static final String[] RISK_LABELS = {"no concern", "HIGH", "CRITICAL"};

    private final AiCrisisEscalationService chatScanner;
    private final CrisisExplanationService spanExplainer;
    private final AiKnowledgeService knowledge;
    private final AiCounsellingScenarioRepository scenarios;

    public record WordWeight(int start, int end, String text, double shap, double shapStdErr, double lime,
                             boolean insideMatchedPhrase, String reason) {}

    public record Checks(boolean additivity, double additivityError,
                         Integer wordsRemoved, Double valueAfterRemovingTop, Double valueAfterRemovingRandom,
                         Boolean deletionPasses, Double rankAgreement, Double topOverlap,
                         Boolean ruleConsistent, List<String> unexpectedWords, List<String> missedPhrases,
                         List<String> problems) {}

    public record ModelExplanation(String model, String question, String outcome, double value, double baseValue,
                                   String valueUnit, List<WordWeight> words, String shapMethod, double limeIntercept,
                                   double limeR2, int evaluations, long millis, Checks checks) {}

    public record Report(String text, String decision, String decisionDetail,
                         ModelExplanation risk, ModelExplanation guidance, boolean workingAsIntended) {}

    // ======================================================================= single message

    public Report analyze(String text) { return analyze(text, 400, 1000); }

    /**
     * The same analysis for the student's own "How I worked this out" window. Internal scenario codes
     * and the counsellor's risk label are replaced by the scenario's general category.
     */
    public Report forStudent(String text) {
        Report r = analyze(text, 200, 500);
        List<AiKnowledgeService.RetrievedExample> hits = knowledge.retrieve(r.text(), 3);
        if (hits.isEmpty()) return r;
        AiCounsellingScenario top = hits.get(0).scenario();
        String internal = label(top);
        String cat = top.getProblemCategory() == null ? "" : " (" + top.getProblemCategory() + ")";
        String friendly = "a similar situation UNZA counsellors have handled" + cat;
        java.util.function.UnaryOperator<String> clean = s -> s == null ? null
                : s.replace("counsellor scenario " + internal, friendly).replace("scenario " + internal, friendly);
        ModelExplanation g = r.guidance();
        ModelExplanation guidance = g == null ? null : new ModelExplanation(g.model(),
                "How much did each word lead me to " + friendly + "?",
                "Matched " + friendly, g.value(), g.baseValue(), g.valueUnit(),
                g.words().stream().map(w -> new WordWeight(w.start(), w.end(), w.text(), w.shap(), w.shapStdErr(), w.lime(),
                        w.insideMatchedPhrase(), clean.apply(w.reason()))).toList(),
                g.shapMethod(), g.limeIntercept(), g.limeR2(), g.evaluations(), g.millis(), g.checks());
        return new Report(r.text(), r.decision(), clean.apply(r.decisionDetail()), r.risk(), guidance, r.workingAsIntended());
    }

    public Report analyze(String text, int maxPermutations, int limeSamples) {
        String t = text == null ? "" : text.strip();
        if (t.length() > 4000) t = t.substring(0, 4000);
        ModelExplanation risk = risk(t, maxPermutations, limeSamples);
        Severity rating = Severity.values()[(int) Math.round(risk.value())];

        List<AiKnowledgeService.RetrievedExample> hits = knowledge.retrieve(t, 3);
        AiCounsellingScenario top = hits.isEmpty() ? null : hits.get(0).scenario();
        ModelExplanation guidance = top == null ? null : guidance(t, top, maxPermutations, limeSamples);

        String decision, detail;
        switch (rating) {
            case CRITICAL -> { decision = "Escalate urgently";
                detail = "Counsellors, admins and UNZA Security are alerted; the reply puts the student's safety first."; }
            case HIGH -> { decision = "Escalate";
                detail = "Counsellors and admins are alerted; the reply puts the student's safety first."; }
            default -> {
                if (top == null) { decision = "Respond (general guidance)";
                    detail = "No counsellor scenario matched closely, so the reply follows the Counselling Centre's general guidance."; }
                else if (offersCounsellor(top)) { decision = "Respond and refer to a counsellor";
                    detail = "Guided by counsellor scenario " + label(top) + ", which says to offer a human counsellor."; }
                else { decision = "Respond (counsellor-guided)";
                    detail = "Guided by counsellor scenario " + label(top) + "."; }
            }
        }
        boolean ok = risk.checks().problems().isEmpty() && (guidance == null || guidance.checks().problems().isEmpty());
        return new Report(t, decision, detail, risk, guidance, ok);
    }

    private ModelExplanation risk(String text, int maxPermutations, int limeSamples) {
        ToDoubleFunction<String> f = s -> chatScanner.scan(s).severity().ordinal();
        // Phrases the detector matched that raise an alert (context-only words are excluded).
        List<int[]> matched = new ArrayList<>();
        List<String> matchedText = new ArrayList<>();
        List<CrisisExplanationService.Span> allSpans = spanExplainer.explain(text, CrisisExplanationService.Source.AI_CHAT).spans();
        for (CrisisExplanationService.Span s : allSpans) {
            if ("context".equals(s.role())) continue;
            matched.add(new int[]{s.start(), s.end()});
            matchedText.add(s.text());
        }
        long t0 = System.currentTimeMillis();
        WordAttribution wa = new WordAttribution(text, f);
        WordAttribution.Result r = wa.run(SEED, maxPermutations, limeSamples);
        List<WordWeight> words = weights(r, matched, w -> riskReason(w, allSpans));

        // Rule consistency: weight only on matched phrases, and every matched phrase carries weight.
        List<String> unexpected = new ArrayList<>(), missed = new ArrayList<>();
        for (WordWeight w : words) if (w.shap() >= 0.05 && !w.insideMatchedPhrase()) unexpected.add(w.text());
        for (int i = 0; i < matched.size(); i++) {
            int[] m = matched.get(i);
            boolean carries = words.stream().anyMatch(w -> w.start() < m[1] && w.end() > m[0] && w.shap() > 1e-9);
            if (!carries) missed.add(matchedText.get(i));
        }
        Checks checks = checks(wa, r, unexpected, missed);
        int v = (int) Math.round(r.value());
        String outcome = v == 0 ? "Not flagged" : "Flagged " + RISK_LABELS[v];
        return new ModelExplanation("risk", "How much did each word push the crisis rating up?",
                outcome, r.value(), r.base(), "rating levels (0 = no concern, 1 = HIGH, 2 = CRITICAL)", words,
                r.shapMethod(), r.limeIntercept(), r.limeR2(), r.evaluations(), System.currentTimeMillis() - t0, checks);
    }

    private ModelExplanation guidance(String text, AiCounsellingScenario top, int maxPermutations, int limeSamples) {
        Long id = top.getId();
        ToDoubleFunction<String> f = s -> knowledge.matchScore(s, id);
        long t0 = System.currentTimeMillis();
        WordAttribution wa = new WordAttribution(text, f);
        WordAttribution.Result r = wa.run(SEED, maxPermutations, limeSamples);
        Set<String> scenarioTerms = new HashSet<>(AiKnowledgeService.tokenize(top.getStudentMessage() + " "
                + Objects.toString(top.getKeyTopics(), "") + " " + Objects.toString(top.getProblemCategory(), "").replace('/', ' ')));
        List<WordWeight> words = weights(r, List.of(), w -> guidanceReason(w, scenarioTerms, top));
        Checks checks = checks(wa, r, null, null);
        return new ModelExplanation("guidance", "How much did each word make the assistant pick scenario " + label(top) + "?",
                "Matched " + label(top) + " (counsellor risk: " + Objects.toString(top.getRiskLevel(), "not set") + ")",
                r.value(), r.base(), "match score (used when ≥ " + AiKnowledgeService.minMatchScore() + ")", words,
                r.shapMethod(), r.limeIntercept(), r.limeR2(), r.evaluations(), System.currentTimeMillis() - t0, checks);
    }

    private static List<WordWeight> weights(WordAttribution.Result r, List<int[]> matched,
                                            java.util.function.Function<WordWeight, String> reason) {
        List<WordWeight> out = new ArrayList<>();
        for (int i = 0; i < r.features().size(); i++) {
            WordAttribution.Feature ft = r.features().get(i);
            boolean inside = matched.stream().anyMatch(m -> ft.start() < m[1] && ft.end() > m[0]);
            WordWeight w = new WordWeight(ft.start(), ft.end(), ft.text(), round(r.shap()[i]), round(r.shapStdErr()[i]),
                    round(r.lime()[i]), inside, null);
            out.add(new WordWeight(w.start(), w.end(), w.text(), w.shap(), w.shapStdErr(), w.lime(), inside, reason.apply(w)));
        }
        return out;
    }

    /** Why a word carries (or does not carry) weight in the crisis rating, in plain English. */
    private static String riskReason(WordWeight w, List<CrisisExplanationService.Span> spans) {
        CrisisExplanationService.Span span = spans.stream()
                .filter(s -> w.start() < s.end() && w.end() > s.start()).findFirst().orElse(null);
        if (span == null) {
            return Math.abs(w.shap()) < 1e-9
                    ? "Not part of any crisis phrase, so it has no effect on the rating."
                    : "Not part of a listed phrase, but changes the rating through a wording pattern.";
        }
        String phrase = "'" + span.text().strip() + "' (" + span.category() + ")";
        if ("context".equals(span.role())) {
            return "Part of " + phrase + ". The assistant notes this but it does not raise an alert in the chat, so no weight.";
        }
        boolean multiWord = !span.text().strip().equalsIgnoreCase(w.text());
        String share = multiWord
                ? " The phrase only counts when all its words are present, so SHAP shares its effect between them."
                : "";
        String drop = "NONE".equals(span.ratingIfRemoved())
                ? " Without this phrase the message would not be flagged."
                : span.ratingIfRemoved() != null ? " Without this phrase the rating would be " + span.ratingIfRemoved() + "." : "";
        String list = span.category() != null && span.category().contains("(learned")
                ? ", a phrase the detector learned from cases counsellors rated risky."
                : ", a phrase on the detector's crisis list.";
        return "Part of " + phrase + list + drop + share;
    }

    /** Why a word carries weight in the choice of counsellor scenario. */
    private static String guidanceReason(WordWeight w, Set<String> scenarioTerms, AiCounsellingScenario top) {
        List<String> stems = AiKnowledgeService.tokenize(w.text());
        if (stems.isEmpty()) return "A very common or short word, ignored by the matcher, so no weight.";
        if (stems.stream().anyMatch(scenarioTerms::contains)) {
            return "Also appears in scenario " + label(top) + " (its message or key topics). Words that are rarer across all "
                    + "scenarios count for more, so this weight reflects how distinctive '" + w.text() + "' is.";
        }
        return "Does not appear in scenario " + label(top) + ", so it does not add to the match.";
    }

    /** Automatic checks that the explanation is faithful to the model. */
    private static Checks checks(WordAttribution wa, WordAttribution.Result r, List<String> unexpected, List<String> missed) {
        List<String> problems = new ArrayList<>();
        int n = r.features().size();
        double sum = Arrays.stream(r.shap()).sum();
        double err = Math.abs(sum - (r.value() - r.base()));
        boolean additive = err < 1e-6;
        if (!additive) problems.add("SHAP weights do not add up to the prediction (error " + round(err) + ").");

        // Deletion test: removing the most important words should change the decision more than
        // removing the same number of random words.
        Integer k = null; Double top = null, rnd = null; Boolean deletion = null;
        List<Integer> best = WordAttribution.topPositive(r.shap(), 3, 1e-9);
        if (!best.isEmpty() && n > best.size()) {
            k = best.size();
            long mask = wa.all();
            for (int i : best) mask &= ~(1L << i);
            top = wa.eval(mask);
            Random random = new Random(7);
            double total = 0;
            int draws = 30;
            for (int d = 0; d < draws; d++) {
                List<Integer> idx = new ArrayList<>();
                for (int i = 0; i < n; i++) idx.add(i);
                Collections.shuffle(idx, random);
                long m2 = wa.all();
                for (int j = 0; j < k; j++) m2 &= ~(1L << idx.get(j));
                total += wa.eval(m2);
            }
            rnd = total / draws;
            deletion = top < r.value() - 1e-9 && top <= rnd + 1e-9;
            if (!deletion) problems.add("Removing the top-weighted words did not lower the score more than removing random words.");
        }

        // SHAP vs LIME: do the two methods agree on what matters?
        Double rho = null, overlap = null;
        boolean anySignal = Arrays.stream(r.shap()).anyMatch(v -> Math.abs(v) > 1e-9);
        if (anySignal) {
            double s = WordAttribution.spearman(r.shap(), r.lime());
            rho = Double.isNaN(s) ? null : round(s);
            List<Integer> a = WordAttribution.topPositive(r.shap(), 3, 1e-9);
            List<Integer> b = WordAttribution.topPositive(r.lime(), a.size(), 1e-9);
            long common = a.stream().filter(b::contains).count();
            overlap = a.isEmpty() ? null : round(common / (double) a.size());
        }

        Boolean rules = null;
        if (unexpected != null) {
            rules = unexpected.isEmpty() && missed.isEmpty();
            if (!unexpected.isEmpty()) problems.add("Weight on words outside the detector's phrase lists: " + unexpected + ".");
            if (!missed.isEmpty()) problems.add("Matched phrases that got no weight: " + missed + ".");
        }
        return new Checks(additive, round(err), k, top == null ? null : round(top), rnd == null ? null : round(rnd),
                deletion, rho, overlap, rules, unexpected, missed, problems);
    }

    // ======================================================================= validation over a test set

    /**
     * Runs the analysis over the counsellor-written scenarios (each has a counsellor risk label) and
     * summarises: does the detector flag what counsellors rated as risky, and are the explanations
     * faithful (additivity, deletion test, rule consistency, SHAP–LIME agreement)?
     */
    public Map<String, Object> validate(int limit) {
        List<AiCounsellingScenario> all = scenarios.findAll().stream()
                .filter(s -> !Boolean.FALSE.equals(s.getEnabled()))
                .filter(s -> s.getStudentMessage() != null && !s.getStudentMessage().isBlank())
                .sorted(Comparator.comparing(AiCounsellingScenario::getId))
                .toList();
        List<AiCounsellingScenario> sample = all.size() <= limit ? all : spread(all, limit);
        long t0 = System.currentTimeMillis();

        Map<String, int[]> confusion = new TreeMap<>();   // counsellor label -> [none, high, critical]
        int riskExplained = 0, additiveOk = 0, deletionRuns = 0, deletionOk = 0, rulesOk = 0;
        int guideExplained = 0, guideAdditiveOk = 0, guideDeletionRuns = 0, guideDeletionOk = 0;
        List<Double> rho = new ArrayList<>(), overlap = new ArrayList<>(), r2 = new ArrayList<>();
        List<Double> guideRho = new ArrayList<>(), guideOverlap = new ArrayList<>(), guideR2 = new ArrayList<>();
        List<Long> ms = new ArrayList<>();
        List<Map<String, Object>> issues = new ArrayList<>(), missedCritical = new ArrayList<>();

        for (AiCounsellingScenario s : sample) {
            long m0 = System.currentTimeMillis();
            Report rep = analyze(s.getStudentMessage(), 200, 500);
            ms.add(System.currentTimeMillis() - m0);
            String label = s.getRiskLevel() == null || s.getRiskLevel().isBlank() ? "UNLABELLED" : s.getRiskLevel().toUpperCase(Locale.ROOT);
            int rating = (int) Math.round(rep.risk().value());
            confusion.computeIfAbsent(label, x -> new int[3])[rating]++;
            if ("CRITICAL".equals(label) && rating == 0 && missedCritical.size() < 15) {
                missedCritical.add(Map.of("scenario", label(s), "message", excerpt(s.getStudentMessage())));
            }

            ModelExplanation r = rep.risk();
            if (rating > 0) {
                riskExplained++;
                if (r.checks().additivity()) additiveOk++;
                if (r.checks().deletionPasses() != null) { deletionRuns++; if (r.checks().deletionPasses()) deletionOk++; }
                if (Boolean.TRUE.equals(r.checks().ruleConsistent())) rulesOk++;
                if (r.checks().rankAgreement() != null) rho.add(r.checks().rankAgreement());
                if (r.checks().topOverlap() != null) overlap.add(r.checks().topOverlap());
                r2.add(r.limeR2());
            }
            ModelExplanation g = rep.guidance();
            if (g != null) {
                guideExplained++;
                if (g.checks().additivity()) guideAdditiveOk++;
                if (g.checks().deletionPasses() != null) { guideDeletionRuns++; if (g.checks().deletionPasses()) guideDeletionOk++; }
                if (g.checks().rankAgreement() != null) guideRho.add(g.checks().rankAgreement());
                if (g.checks().topOverlap() != null) guideOverlap.add(g.checks().topOverlap());
                guideR2.add(g.limeR2());
            }
            if (!rep.workingAsIntended() && issues.size() < 20) {
                List<String> p = new ArrayList<>(r.checks().problems());
                if (g != null) g.checks().problems().forEach(x -> p.add("Guidance: " + x));
                issues.add(Map.of("scenario", label(s), "message", excerpt(s.getStudentMessage()), "problems", p));
            }
        }

        Map<String, Object> detection = new LinkedHashMap<>();
        confusion.forEach((label, c) -> {
            int total = c[0] + c[1] + c[2];
            Map<String, Object> row = new LinkedHashMap<>();
            row.put("messages", total);
            row.put("notFlagged", c[0]);
            row.put("flaggedHigh", c[1]);
            row.put("flaggedCritical", c[2]);
            row.put("flaggedRate", total == 0 ? 0 : round((c[1] + c[2]) / (double) total));
            detection.put(label, row);
        });

        Map<String, Object> riskSummary = new LinkedHashMap<>();
        riskSummary.put("explainedMessages", riskExplained);
        riskSummary.put("additivityPassRate", rate(additiveOk, riskExplained));
        riskSummary.put("deletionTestPassRate", rate(deletionOk, deletionRuns));
        riskSummary.put("ruleConsistencyPassRate", rate(rulesOk, riskExplained));
        riskSummary.put("meanShapLimeRankAgreement", mean(rho));
        riskSummary.put("meanTop3Overlap", mean(overlap));
        riskSummary.put("meanLimeFidelityR2", mean(r2));

        Map<String, Object> guideSummary = new LinkedHashMap<>();
        guideSummary.put("explainedMessages", guideExplained);
        guideSummary.put("additivityPassRate", rate(guideAdditiveOk, guideExplained));
        guideSummary.put("deletionTestPassRate", rate(guideDeletionOk, guideDeletionRuns));
        guideSummary.put("meanShapLimeRankAgreement", mean(guideRho));
        guideSummary.put("meanTop3Overlap", mean(guideOverlap));
        guideSummary.put("meanLimeFidelityR2", mean(guideR2));

        List<Long> sorted = ms.stream().sorted().toList();
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("messagesTested", sample.size());
        out.put("scenariosAvailable", all.size());
        out.put("detectionByCounsellorRisk", detection);
        out.put("missedCriticalExamples", missedCritical);
        out.put("riskExplanations", riskSummary);
        out.put("guidanceExplanations", guideSummary);
        out.put("medianMsPerMessage", sorted.isEmpty() ? 0 : sorted.get(sorted.size() / 2));
        out.put("totalSeconds", round((System.currentTimeMillis() - t0) / 1000.0));
        out.put("messagesWithProblems", issues);
        return out;
    }

    // ======================================================================= helpers

    private static <T> List<T> spread(List<T> all, int limit) {
        List<T> out = new ArrayList<>();
        double step = all.size() / (double) limit;
        for (int i = 0; i < limit; i++) out.add(all.get((int) (i * step)));
        return out;
    }

    private static boolean offersCounsellor(AiCounsellingScenario s) {
        String e = s.getEscalation();
        return e != null && e.strip().toLowerCase(Locale.ROOT).startsWith("yes");
    }

    private static String label(AiCounsellingScenario s) {
        String code = s.getScenarioCode() != null ? s.getScenarioCode() : "#" + s.getId();
        return s.getProblemCategory() != null ? code + " (" + s.getProblemCategory() + ")" : code;
    }

    private static String excerpt(String s) {
        String t = s.strip().replaceAll("\\s+", " ");
        return t.length() <= 160 ? t : t.substring(0, 157) + "...";
    }

    private static Double rate(int ok, int total) { return total == 0 ? null : round(ok / (double) total); }

    private static Double mean(List<Double> v) {
        return v.isEmpty() ? null : round(v.stream().mapToDouble(Double::doubleValue).average().orElse(0));
    }

    static double round(double v) { return Math.round(v * 10000.0) / 10000.0; }
}
