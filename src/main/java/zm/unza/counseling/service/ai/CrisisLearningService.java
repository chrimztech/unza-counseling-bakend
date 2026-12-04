package zm.unza.counseling.service.ai;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.transaction.event.TransactionalEventListener;
import zm.unza.counseling.entity.AiAssistantSettings;
import zm.unza.counseling.entity.AiCounsellingScenario;
import zm.unza.counseling.entity.AiLearnedPhrase;
import zm.unza.counseling.entity.CrisisAlert;
import zm.unza.counseling.exception.ResourceNotFoundException;
import zm.unza.counseling.exception.ValidationException;
import zm.unza.counseling.repository.AiAssistantSettingsRepository;
import zm.unza.counseling.repository.AiCounsellingScenarioRepository;
import zm.unza.counseling.repository.AiLearnedPhraseRepository;
import zm.unza.counseling.repository.CrisisAlertRepository;
import zm.unza.counseling.service.CrisisDetectionService;
import zm.unza.counseling.service.CrisisDetectionService.Severity;

import java.time.LocalDateTime;
import java.util.*;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

/**
 * Lets the crisis detector keep learning from new cases.
 *
 * <p>Training data is what counsellors have labelled: the risk level on each counsellor scenario
 * (CRITICAL / HIGH = risky, MODERATE / LOW = not an emergency) and the outcome of every reviewed
 * alert (resolved or acknowledged = real, "false alarm" = not). On each run the learner looks at the
 * risky cases the detector still misses, finds the word sequences (1–4 words) they share, and keeps
 * those that are specific to risky cases: seen in at least {@value #MIN_SUPPORT} missed cases, rarely
 * or never in low-risk cases or false alarms, and not so common that they say nothing.</p>
 *
 * <p>Safety rules: learning only ever <i>adds</i> alert phrases; it never switches off a built-in
 * one. A phrase with strong evidence ({@value #AUTO_SUPPORT}+ risky cases, no low-risk ones) starts
 * alerting straight away when the super admin allows it; anything weaker waits as a suggestion.
 * A phrase the learner switched on itself is switched off again if it starts causing false alarms.
 * Phrases a person approved or rejected are never changed by the learner.</p>
 *
 * <p>It retrains when scenarios are added, edited, imported or deleted, when an alert is reviewed,
 * every night, and on demand.</p>
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class CrisisLearningService {

    /** Published when counsellor-labelled data changes; triggers a background retrain. */
    public record TrainingDataChanged(String reason) {}

    static final int MIN_SUPPORT = 2;
    static final int AUTO_SUPPORT = 3;
    private static final double SUGGEST_P = 0.05;
    /**
     * Words that name harm: a learned phrase only switches on by itself if it contains one, so that new
     * ways of saying something dangerous are picked up but topic words are left for a person to judge.
     */
    private static final Pattern DANGER = Pattern.compile("(kill\\w*|die|died|dies|dying|dead|death|suicid\\w*|harm\\w*"
            + "|hurt\\w*|ending|cutting|hang|hanging|hanged|overdos\\w*|pills?|poison\\w*|knife|knives|guns?|weapons?"
            + "|threat\\w*|attack\\w*|beat|beats|beating|beaten|hit|hits|hitting|slap\\w*|punch\\w*|kick\\w*|chok\\w*"
            + "|strangl\\w*|rap(e|ed|es|ing|ist)|assault\\w*|abus\\w*|forced|forcing|stalk\\w*|blackmail\\w*|unalive"
            + "|bleed\\w*|blood|starv\\w*|jump|jumping|ukufwa|kufwa|kuzipha|ukuipaya)");
    private static final int MAX_NGRAM = 4;
    private static final int MAX_NEW_PER_RUN = 50;
    /** Laplace-smoothed share of risky cases among all cases containing the phrase. */
    private static final double MIN_PRECISION = 0.75;
    /** A phrase in more than this share of all labelled cases is too common to mean anything. */
    private static final double MAX_DOC_SHARE = 0.2;

    private static final Pattern SPLIT = Pattern.compile("[.!?,;:\\n\\r\"()\\[\\]]+");
    private static final Pattern WORD = Pattern.compile("[a-z]+(?:'[a-z]+)?");
    private static final Pattern VALID_PHRASE = Pattern.compile("[a-z][a-z' -]{1,198}[a-z]");

    /** A phrase may not start or end with one of these ("to die" is fine, "die and" is not). */
    private static final Set<String> EDGE = Set.of("a", "an", "the", "and", "or", "but", "so", "to", "of", "in", "on",
            "at", "for", "with", "by", "from", "as", "is", "am", "are", "was", "were", "be", "been", "that", "this",
            "it", "if", "then", "than", "because", "very", "really", "just", "also", "too", "my", "your", "our", "their");

    /** Words that carry no meaning on their own; a phrase needs at least one word outside this set. */
    private static final Set<String> FUNCTION = new HashSet<>(Arrays.asList(("a an the and or but so to of in on at for "
            + "with by from as is am are was were be been being that this these those it its if then than because very "
            + "really just also too my your our their his her him she he they them we us you me i im ive i'm i've don't "
            + "dont can't cant won't not no do does did have has had will would should could can may might must about "
            + "what when where who why how all any some more most much many one two get got go going feel feeling felt "
            + "like know think want need make thing things time way still even now here there up down out over again "
            + "only own same other into through after before while since until always never every anything something "
            + "everything nothing anyone someone everyone nobody people lot day days today week").split(" ")));

    private final AiCounsellingScenarioRepository scenarios;
    private final CrisisAlertRepository alerts;
    private final AiLearnedPhraseRepository phrases;
    private final AiAssistantSettingsRepository settingsRepository;
    private final CrisisDetectionService detector;
    private final AiCrisisEscalationService chatScanner;
    private final PlatformTransactionManager txManager;

    private final AtomicBoolean running = new AtomicBoolean();
    private final AtomicBoolean again = new AtomicBoolean();
    private final Object lock = new Object();
    private volatile Map<String, Object> lastReport;

    // ============================================================================ triggers

    @EventListener(ApplicationReadyEvent.class)
    public void onStartup() {
        try {
            reloadDetector();
        } catch (Exception e) {
            log.warn("Could not load learned crisis phrases: {}", e.toString());
        }
        requestRetrain("startup");
    }

    @Scheduled(cron = "0 30 2 * * *")
    public void nightly() {
        requestRetrain("nightly");
    }

    @TransactionalEventListener(fallbackExecution = true)
    public void onTrainingDataChanged(TrainingDataChanged e) {
        requestRetrain(e.reason());
    }

    /** Retrains in the background; several requests close together collapse into one or two runs. */
    public void requestRetrain(String reason) {
        again.set(true);
        if (running.compareAndSet(false, true)) CompletableFuture.runAsync(() -> drain(reason));
    }

    private void drain(String reason) {
        try {
            while (again.getAndSet(false)) {
                try {
                    retrain(reason);
                } catch (Exception e) {
                    log.warn("Crisis learner run ({}) failed: {}", reason, e.toString(), e);
                }
            }
        } finally {
            running.set(false);
            if (again.get() && running.compareAndSet(false, true)) CompletableFuture.runAsync(() -> drain(reason));
        }
    }

    // ============================================================================ training

    private record Case(String text, int label, String code, String category, boolean scenario, Set<String> grams) {}

    private record Candidate(String phrase, int words, List<Case> missed, int risky, int safe, Verdict verdict) {}

    enum Verdict { AUTO, SUGGEST, NONE }

    /**
     * What the evidence supports for a phrase seen in {@code risky} risky and {@code safe} safe cases.
     * <ul>
     *   <li>Suggest: a phrase containing a danger word, or one of two or more words whose risky share is
     *       significantly above the base rate (one-sided binomial test, p &le; {@value #SUGGEST_P}).
     *       Counts alone also pick up what risky scenarios happen to be <i>about</i> ("office",
     *       "every morning"), which is why a person reviews these.</li>
     *   <li>Switch on by itself: a suggestion of two or more words that contains a danger word
     *       ("killing myself", "hits me"), seen in {@value #AUTO_SUPPORT}+ risky cases and no safe one.</li>
     * </ul>
     */
    static Verdict judge(String phrase, int risky, int safe, double base, boolean autoOn) {
        if (risky < MIN_SUPPORT || precision(risky, safe) < MIN_PRECISION) return Verdict.NONE;
        String[] w = phrase.split(" ");
        boolean danger = Arrays.stream(w).anyMatch(x -> DANGER.matcher(x).matches());
        if (w.length == 1 && !danger) return Verdict.NONE;
        // Danger words carry their own evidence; anything else must stand out statistically.
        if (!danger && binomialTail(risky, risky + safe, base) > SUGGEST_P) return Verdict.NONE;
        boolean strong = autoOn && w.length >= 2 && danger && risky >= AUTO_SUPPORT && safe == 0;
        return strong ? Verdict.AUTO : Verdict.SUGGEST;
    }

    /** P(X &ge; k) for X ~ Binomial(n, p). */
    static double binomialTail(int k, int n, double p) {
        double total = 0;
        for (int i = k; i <= n; i++) {
            double logC = 0;
            for (int j = 1; j <= i; j++) logC += Math.log(n - i + j) - Math.log(j);
            total += Math.exp(logC + i * Math.log(Math.max(p, 1e-12)) + (n - i) * Math.log(Math.max(1 - p, 1e-12)));
        }
        return Math.min(1, total);
    }

    /** One full learning run; returns the report also kept for {@link #status()}. */
    public Map<String, Object> retrain(String reason) {
        synchronized (lock) {
            long t0 = System.currentTimeMillis();
            Map<String, Object> report = new TransactionTemplate(txManager).execute(s -> train(reason));
            reloadDetector();
            report.put("millis", System.currentTimeMillis() - t0);
            lastReport = report;
            log.info("Crisis learner ({}): {} risky / {} safe cases, {} new active, {} new suggestions, {} switched off",
                    reason, report.get("riskyCases"), report.get("safeCases"), report.get("newlyActive"),
                    report.get("newSuggestions"), report.get("switchedOff"));
            return report;
        }
    }

    private Map<String, Object> train(String reason) {
        boolean auto = settingsRepository.findById(AiAssistantSettings.SINGLETON_ID)
                .map(AiAssistantSettings::crisisLearningAutoOn).orElse(true);
        List<Case> cases = labelledCases();
        List<Case> risky = cases.stream().filter(c -> c.label() > 0).toList();
        List<Case> safe = cases.stream().filter(c -> c.label() == 0).toList();
        Map<String, Object> before = metrics(cases, false);

        Map<String, AiLearnedPhrase> stored = new HashMap<>();
        phrases.findAll().forEach(p -> stored.put(p.getPhrase(), p));
        LocalDateTime now = LocalDateTime.now();

        double base = cases.isEmpty() ? 0.5 : risky.size() / (double) cases.size();

        // 1. Re-judge what is stored with the latest labels. Phrases nobody has reviewed are a pure
        //    function of the data: on, suggested, or gone. Reviewed ones only get fresh counts.
        int switchedOff = 0, promoted = 0, dropped = 0;
        for (AiLearnedPhrase p : new ArrayList<>(stored.values())) {
            List<Case> hits = cases.stream().filter(c -> containsPhrase(c.text(), p.getPhrase())).toList();
            List<Case> riskyHits = hits.stream().filter(c -> c.label() > 0).toList();
            p.setRiskyCases(riskyHits.size());
            p.setSafeCases(hits.size() - riskyHits.size());
            if (p.getReviewedBy() == null) {
                Verdict v = judge(p.getPhrase(), p.getRiskyCases(), p.getSafeCases(), base, auto);
                boolean wasOn = AiLearnedPhrase.ACTIVE.equals(p.getStatus());
                if (v == Verdict.NONE) {
                    phrases.delete(p);
                    stored.remove(p.getPhrase());
                    if (wasOn) switchedOff++; else dropped++;
                    continue;
                }
                p.setSeverity(severityOf(riskyHits).name());
                p.setCategory(categoryOf(riskyHits));
                p.setLearnedFrom(codes(riskyHits));
                boolean on = v == Verdict.AUTO;
                if (wasOn && !on) switchedOff++;
                if (!wasOn && on) promoted++;
                p.setStatus(on ? AiLearnedPhrase.ACTIVE : AiLearnedPhrase.SUGGESTED);
                p.setAutoActivated(on);
            }
            p.setUpdatedAt(now);
            phrases.save(p);
        }
        pushToDetector(phrases.findByStatus(AiLearnedPhrase.ACTIVE));

        // 2. Mine new phrases from the risky cases the detector (with its current phrases) still misses.
        List<Case> missed = risky.stream().filter(c -> rating(c.text(), true) < c.label()).toList();
        Map<String, List<Case>> byGram = new HashMap<>();
        for (Case c : missed) for (String g : c.grams()) byGram.computeIfAbsent(g, k -> new ArrayList<>()).add(c);

        List<String> builtIn = CrisisDetectionService.builtInPhrases();
        // Variants of a known phrase ("would miss me" next to "nobody would miss me") add nothing; for a
        // rejected one they would bring back what a person said no to.
        List<String> known = List.copyOf(stored.keySet());
        List<Candidate> cands = new ArrayList<>();
        for (Map.Entry<String, List<Case>> e : byGram.entrySet()) {
            String g = e.getKey();
            List<Case> sup = e.getValue();
            if (sup.size() < MIN_SUPPORT) continue;
            if (stored.containsKey(g)) continue;                              // known (incl. rejected)
            if (!meaningful(g)) continue;
            if (builtIn.stream().anyMatch(b -> containsPhrase(g, b))) continue; // already covered by a rule
            if (known.stream().anyMatch(k -> containsPhrase(g, k) || containsPhrase(k, g))) continue;
            int r = 0, sf = 0;
            for (Case c : cases) if (c.grams().contains(g)) { if (c.label() > 0) r++; else sf++; }
            if ((r + sf) > Math.max(3, cases.size() * MAX_DOC_SHARE)) continue;  // too common
            Verdict v = judge(g, r, sf, base, auto);
            if (v == Verdict.NONE) continue;
            cands.add(new Candidate(g, g.split(" ").length, sup, r, sf, v));
        }
        // Greedy cover: phrases that would switch on first, then best-supported, then most specific
        // (longer); skip phrases whose cases a chosen one already covers ("would miss me" after
        // "nobody would miss me").
        cands.sort(Comparator.comparingInt((Candidate c) -> c.verdict() == Verdict.AUTO ? 0 : 1)
                .thenComparingInt(c -> -c.missed().size())
                .thenComparingInt(Candidate::safe)
                .thenComparingInt(c -> -c.words()));
        Set<Case> covered = Collections.newSetFromMap(new IdentityHashMap<>());
        int newActive = 0, newSuggested = 0;
        List<String> added = new ArrayList<>();
        for (Candidate c : cands) {
            if (newActive + newSuggested >= MAX_NEW_PER_RUN) break;
            List<Case> fresh = c.missed().stream().filter(x -> !covered.contains(x)).toList();
            if (fresh.size() < MIN_SUPPORT) continue;
            covered.addAll(c.missed());
            AiLearnedPhrase p = new AiLearnedPhrase();
            p.setPhrase(c.phrase());
            p.setSeverity(severityOf(c.missed()).name());
            p.setCategory(categoryOf(c.missed()));
            p.setRiskyCases(c.risky());
            p.setSafeCases(c.safe());
            p.setLearnedFrom(codes(c.missed()));
            boolean on = c.verdict() == Verdict.AUTO;
            p.setStatus(on ? AiLearnedPhrase.ACTIVE : AiLearnedPhrase.SUGGESTED);
            p.setAutoActivated(on);
            p.setFirstLearnedAt(now);
            p.setUpdatedAt(now);
            phrases.save(p);
            if (on) newActive++; else newSuggested++;
            added.add(c.phrase());
        }

        // 3. Report, measured on the counsellor scenarios (alerts are flagged by construction, so
        //    they would flatter the numbers).
        pushToDetector(phrases.findByStatus(AiLearnedPhrase.ACTIVE));
        Map<String, Object> after = metrics(cases, true);
        List<Map<String, Object>> stillMissed = new ArrayList<>();
        for (Case c : risky) {
            if (!c.scenario() || rating(c.text(), true) >= c.label()) continue;
            if (stillMissed.size() >= 10) break;
            stillMissed.add(Map.of("scenario", c.code(), "risk", c.label() == 2 ? "CRITICAL" : "HIGH",
                    "message", excerpt(c.text())));
        }

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("ranAt", now.toString());
        out.put("trigger", reason);
        out.put("autoActivate", auto);
        out.put("riskyCases", risky.size());
        out.put("safeCases", safe.size());
        out.put("fromScenarios", cases.stream().filter(Case::scenario).count());
        out.put("fromReviewedAlerts", cases.stream().filter(c -> !c.scenario()).count());
        out.put("missedBeforeThisRun", missed.size());
        out.put("newlyActive", newActive + promoted);
        out.put("newSuggestions", newSuggested);
        out.put("switchedOff", switchedOff);
        out.put("removed", dropped);
        out.put("added", added);
        out.put("builtInOnly", before);
        out.put("withLearned", after);
        out.put("stillMissedExamples", stillMissed);
        out.put("noisyBuiltInPhrases", noisyPhrases());
        return out;
    }

    /** Scenarios with a risk label, plus reviewed alerts that still have their text. */
    private List<Case> labelledCases() {
        List<Case> out = new ArrayList<>();
        for (AiCounsellingScenario s : scenarios.findAll()) {
            if (Boolean.FALSE.equals(s.getEnabled()) || s.getStudentMessage() == null || s.getStudentMessage().isBlank()) continue;
            int label = labelOf(s.getRiskLevel());
            if (label < 0) continue;
            String code = s.getScenarioCode() != null ? s.getScenarioCode() : "#" + s.getId();
            out.add(new Case(s.getStudentMessage(), label, code, s.getProblemCategory(), true, grams(s.getStudentMessage())));
        }
        for (CrisisAlert a : alerts.findAll()) {
            if (a.getSourceExcerpt() == null || a.getSourceExcerpt().isBlank() || a.getStatus() == null) continue;
            int label = switch (a.getStatus()) {
                case FALSE_POSITIVE -> 0;
                case RESOLVED, ACKNOWLEDGED -> a.getSeverity() == CrisisAlert.Severity.CRITICAL ? 2 : 1;
                default -> -1;
            };
            if (label < 0) continue;
            out.add(new Case(a.getSourceExcerpt(), label, "alert #" + a.getId(), null, false, grams(a.getSourceExcerpt())));
        }
        return out;
    }

    private static int labelOf(String risk) {
        if (risk == null) return -1;
        return switch (risk.toUpperCase(Locale.ROOT)) {
            case "CRITICAL" -> 2;
            case "HIGH" -> 1;
            case "LOW", "MODERATE" -> 0;
            default -> -1;
        };
    }

    private int rating(String text, boolean withLearned) {
        return chatScanner.scan(text, withLearned).severity().ordinal();
    }

    /** Detection rates on the counsellor scenarios. */
    private Map<String, Object> metrics(List<Case> cases, boolean withLearned) {
        int crit = 0, critCaught = 0, risky = 0, riskyFlagged = 0, safe = 0, safeFlagged = 0;
        for (Case c : cases) {
            if (!c.scenario()) continue;
            int r = rating(c.text(), withLearned);
            if (c.label() == 2) { crit++; if (r == 2) critCaught++; }
            if (c.label() > 0) { risky++; if (r > 0) riskyFlagged++; }
            else { safe++; if (r > 0) safeFlagged++; }
        }
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("criticalCaughtAsCritical", rate(critCaught, crit));
        m.put("riskyFlagged", rate(riskyFlagged, risky));
        m.put("lowRiskFlagged", rate(safeFlagged, safe));
        m.put("criticalScenarios", crit);
        m.put("riskyScenarios", risky);
        m.put("lowRiskScenarios", safe);
        return m;
    }

    /** Built-in phrases behind the most false alarms (for the super admin to judge; never changed automatically). */
    private List<Map<String, Object>> noisyPhrases() {
        Map<String, Integer> fp = new HashMap<>(), all = new HashMap<>();
        for (CrisisAlert a : alerts.findAll()) {
            if (a.getTriggeredKeywords() == null || a.getStatus() == CrisisAlert.AlertStatus.PENDING) continue;
            String kw = a.getTriggeredKeywords().replaceFirst("^\\[[^]]*]\\s*", "");
            for (String k : kw.split(",")) {
                String p = k.strip().toLowerCase(Locale.ROOT);
                if (p.isEmpty()) continue;
                all.merge(p, 1, Integer::sum);
                if (a.getStatus() == CrisisAlert.AlertStatus.FALSE_POSITIVE) fp.merge(p, 1, Integer::sum);
            }
        }
        return fp.entrySet().stream().filter(e -> e.getValue() >= 2)
                .sorted(Map.Entry.<String, Integer>comparingByValue().reversed()).limit(8)
                .map(e -> {
                    Map<String, Object> m = new LinkedHashMap<>();
                    m.put("phrase", e.getKey());
                    m.put("falseAlarms", e.getValue());
                    m.put("reviewedAlerts", all.getOrDefault(e.getKey(), e.getValue()));
                    return m;
                }).collect(Collectors.toList());
    }

    // ============================================================================ review (super admin)

    public Map<String, Object> status() {
        Map<String, Object> out = new LinkedHashMap<>();
        List<AiLearnedPhrase> all = phrases.findAll();
        all.sort(Comparator.comparingInt((AiLearnedPhrase p) -> order(p.getStatus()))
                .thenComparing(p -> -p.getRiskyCases()).thenComparing(AiLearnedPhrase::getPhrase));
        out.put("phrases", all);
        out.put("autoActivate", settingsRepository.findById(AiAssistantSettings.SINGLETON_ID)
                .map(AiAssistantSettings::crisisLearningAutoOn).orElse(true));
        out.put("running", running.get());
        out.put("lastRun", lastReport);
        out.put("rules", Map.of("minSupport", MIN_SUPPORT, "autoSupport", AUTO_SUPPORT, "minPrecision", MIN_PRECISION));
        return out;
    }

    public AiLearnedPhrase review(Long id, String status, String severity, String actor) {
        AiLearnedPhrase p = new TransactionTemplate(txManager).execute(s -> {
            AiLearnedPhrase x = phrases.findById(id).orElseThrow(() -> new ResourceNotFoundException("Learned phrase not found: " + id));
            if (status != null) {
                String st = status.toUpperCase(Locale.ROOT);
                if (!Set.of(AiLearnedPhrase.ACTIVE, AiLearnedPhrase.SUGGESTED, AiLearnedPhrase.REJECTED).contains(st)) {
                    throw new ValidationException("Status must be ACTIVE, SUGGESTED or REJECTED");
                }
                x.setStatus(st);
            }
            if (severity != null) x.setSeverity(parseSeverity(severity).name());
            x.setAutoActivated(false);
            // Back to "suggested" hands the phrase back to the learner; any other decision is final.
            x.setReviewedBy(AiLearnedPhrase.SUGGESTED.equals(x.getStatus()) ? null : actor);
            x.setReviewedAt(LocalDateTime.now());
            x.setUpdatedAt(LocalDateTime.now());
            return phrases.save(x);
        });
        reloadDetector();
        return p;
    }

    /** A phrase a super admin adds by hand; active at once. */
    public AiLearnedPhrase add(String phrase, String severity, String category, String actor) {
        String norm = phrase == null ? "" : phrase.toLowerCase(Locale.ROOT).replace('’', '\'').strip().replaceAll("\\s+", " ");
        if (!VALID_PHRASE.matcher(norm).matches()) throw new ValidationException("Use letters and spaces only (3–200 characters).");
        if (CrisisDetectionService.builtInPhrases().contains(norm)) throw new ValidationException("'" + norm + "' is already a built-in phrase.");
        AiLearnedPhrase p = new TransactionTemplate(txManager).execute(s -> {
            AiLearnedPhrase x = phrases.findByPhrase(norm).orElseGet(AiLearnedPhrase::new);
            x.setPhrase(norm);
            x.setSeverity(parseSeverity(severity).name());
            if (category != null && !category.isBlank()) x.setCategory(category.strip().length() > 100 ? category.strip().substring(0, 100) : category.strip());
            x.setStatus(AiLearnedPhrase.ACTIVE);
            x.setAutoActivated(false);
            x.setReviewedBy(actor);
            x.setReviewedAt(LocalDateTime.now());
            if (x.getFirstLearnedAt() == null) x.setFirstLearnedAt(LocalDateTime.now());
            x.setUpdatedAt(LocalDateTime.now());
            return phrases.save(x);
        });
        reloadDetector();
        return p;
    }

    public void delete(Long id) {
        new TransactionTemplate(txManager).executeWithoutResult(s -> {
            if (!phrases.existsById(id)) throw new ResourceNotFoundException("Learned phrase not found: " + id);
            phrases.deleteById(id);
        });
        reloadDetector();
    }

    // ============================================================================ helpers

    private void reloadDetector() {
        pushToDetector(phrases.findByStatus(AiLearnedPhrase.ACTIVE));
    }

    private void pushToDetector(List<AiLearnedPhrase> active) {
        detector.setLearnedPhrases(active.stream()
                .map(p -> new CrisisDetectionService.LearnedPhrase(p.getPhrase(), parseSeverity(p.getSeverity()), p.getCategory()))
                .toList());
    }

    private static Severity parseSeverity(String s) {
        return "CRITICAL".equalsIgnoreCase(s == null ? "" : s.strip()) ? Severity.CRITICAL : Severity.HIGH;
    }

    /** CRITICAL only when at least two thirds of the cases it came from were rated CRITICAL. */
    private static Severity severityOf(List<Case> cs) {
        long crit = cs.stream().filter(c -> c.label() == 2).count();
        return crit * 3 >= cs.size() * 2L ? Severity.CRITICAL : Severity.HIGH;
    }

    private static String categoryOf(List<Case> cs) {
        return cs.stream().map(Case::category).filter(Objects::nonNull)
                .collect(Collectors.groupingBy(c -> c, Collectors.counting()))
                .entrySet().stream().max(Map.Entry.comparingByValue()).map(Map.Entry::getKey).orElse(null);
    }

    private static String codes(List<Case> cs) {
        String s = cs.stream().filter(Case::scenario).map(Case::code).distinct().limit(25).collect(Collectors.joining(", "));
        long alertsUsed = cs.stream().filter(c -> !c.scenario()).count();
        if (alertsUsed > 0) s = (s.isEmpty() ? "" : s + "; ") + alertsUsed + " reviewed alert(s)";
        return s.length() > 1000 ? s.substring(0, 997) + "..." : s;
    }

    private static double precision(int risky, int safe) {
        return (risky + 1.0) / (risky + safe + 2.0);
    }

    private static boolean meaningful(String g) {
        String[] w = g.split(" ");
        if (EDGE.contains(w[0]) || EDGE.contains(w[w.length - 1])) return false;
        if (w.length == 1) return w[0].length() >= 5 && !FUNCTION.contains(w[0]);
        for (String x : w) if (x.length() >= 4 && !FUNCTION.contains(x)) return true;
        return false;
    }

    private static int order(String status) {
        return switch (status) { case "SUGGESTED" -> 0; case "ACTIVE" -> 1; default -> 2; };
    }

    /** Distinct 1–4 word sequences, never across punctuation. */
    static Set<String> grams(String text) {
        Set<String> out = new HashSet<>();
        if (text == null) return out;
        for (String part : SPLIT.split(normalise(text))) {
            List<String> w = new ArrayList<>();
            var m = WORD.matcher(part);
            while (m.find()) w.add(m.group());
            for (int i = 0; i < w.size(); i++) {
                StringBuilder sb = new StringBuilder();
                for (int n = 0; n < MAX_NGRAM && i + n < w.size(); n++) {
                    if (n > 0) sb.append(' ');
                    sb.append(w.get(i + n));
                    out.add(sb.toString());
                }
            }
        }
        return out;
    }

    private static String normalise(String text) {
        return text.toLowerCase(Locale.ROOT).replace('’', '\'').replace('‘', '\'');
    }

    /** Whole-word, whitespace-tolerant phrase match (the detector's rule). */
    static boolean containsPhrase(String text, String phrase) {
        String lower = normalise(text).replaceAll("\\s+", " ");
        int from = 0;
        while (true) {
            int i = lower.indexOf(phrase, from);
            if (i < 0) return false;
            int end = i + phrase.length();
            boolean startOk = i == 0 || !Character.isLetterOrDigit(lower.charAt(i - 1));
            boolean endOk = end == lower.length() || !Character.isLetterOrDigit(lower.charAt(end));
            if (startOk && endOk) return true;
            from = i + 1;
        }
    }

    private static Double rate(int ok, int total) {
        return total == 0 ? null : Math.round(ok * 10000.0 / total) / 10000.0;
    }

    private static String excerpt(String s) {
        String t = s.strip().replaceAll("\\s+", " ");
        return t.length() <= 160 ? t : t.substring(0, 157) + "...";
    }
}
