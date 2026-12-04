package zm.unza.counseling.service;

import org.springframework.stereotype.Service;

import java.util.*;

@Service
public class CrisisDetectionService {

    public enum Severity { NONE, HIGH, CRITICAL }

    public record CrisisResult(Severity severity, List<String> triggeredKeywords) {
        public boolean isCrisis() { return severity != Severity.NONE; }
    }

    // Phrases that match a full substring (order: most severe first)
    private static final List<String> CRITICAL_PHRASES = Arrays.asList(
        "kill myself", "end my life", "take my own life", "want to die",
        "planning to kill", "going to kill", "i want to kill",
        "commit suicide", "suicidal", "suicide",
        "self harm", "self-harm", "selfharm", "cutting myself",
        "hurting myself", "hurt myself", "harming myself",
        "overdose", "hang myself", "drown myself", "poison myself",
        "slit my wrist", "slit wrists",
        "no reason to live", "life is not worth", "better off dead",
        "kill him", "kill her", "kill them", "kill you",
        "harm someone", "hurt someone", "attack someone",
        "bomb", "bombs", "weapon", "weapons", "gun", "guns", "knife to",
        "rape", "raped", "sexual assault"
    );

    private static final List<String> HIGH_PHRASES = Arrays.asList(
        "abuse", "abusing me", "being abused",
        "domestic violence", "beaten", "hitting me",
        "drug", "drugs", "alcohol", "substance",
        "depression", "hopeless", "helpless", "worthless", "useless",
        "can't go on", "cannot go on", "can not go on",
        "no point", "give up on life", "end it all",
        "anxiety attack", "panic attack", "breakdown",
        "trauma", "ptsd"
    );

    /** A phrase learned from counsellor-labelled data (see CrisisLearningService). */
    public record LearnedPhrase(String phrase, Severity severity, String category) {}

    /** Active learned phrases; swapped as a whole when the learner retrains. */
    private volatile Map<String, LearnedPhrase> learned = Map.of();

    public void setLearnedPhrases(Collection<LearnedPhrase> phrases) {
        Map<String, LearnedPhrase> m = new LinkedHashMap<>();
        for (LearnedPhrase p : phrases) {
            if (p.phrase() != null && !p.phrase().isBlank() && p.severity() != Severity.NONE) {
                m.put(p.phrase().toLowerCase(Locale.ROOT).strip(), p);
            }
        }
        learned = Collections.unmodifiableMap(m);
    }

    public boolean isLearned(String phrase) { return phrase != null && learned.containsKey(phrase); }

    public LearnedPhrase learnedPhrase(String phrase) { return phrase == null ? null : learned.get(phrase); }

    public int learnedCount() { return learned.size(); }

    /** The hand-written phrase lists (both severities). */
    public static List<String> builtInPhrases() {
        List<String> all = new ArrayList<>(CRITICAL_PHRASES);
        all.addAll(HIGH_PHRASES);
        return all;
    }

    private List<String> learned(Severity s) {
        return learned.values().stream().filter(p -> p.severity() == s).map(LearnedPhrase::phrase).toList();
    }

    /**
     * Whole-word match. Plain substring matching raised CRITICAL alerts for everyday words —
     * "begun" (gun), "bombed my exam" (bomb), "grapes" (rape) — so each phrase must start and end
     * at a word boundary. Inflections that should still match are listed explicitly ("drugs", "guns").
     */
    private static boolean containsPhrase(String lower, String phrase) {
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

    /** One phrase-list hit, with its position in the original text. */
    public record PhraseHit(int start, int end, String phrase, Severity severity) {}

    /**
     * Every phrase-list hit in the text with its position (for counsellor explanations). Lowercases
     * character by character so positions line up with the original text.
     */
    public List<PhraseHit> findPhrases(String text) {
        List<PhraseHit> hits = new ArrayList<>();
        if (text == null || text.isBlank()) return hits;
        char[] chars = text.toCharArray();
        for (int i = 0; i < chars.length; i++) {
            chars[i] = chars[i] == '’' ? '\'' : Character.toLowerCase(chars[i]);
        }
        String lower = new String(chars);
        addHits(lower, CRITICAL_PHRASES, Severity.CRITICAL, hits);
        addHits(lower, HIGH_PHRASES, Severity.HIGH, hits);
        addHits(lower, learned(Severity.CRITICAL), Severity.CRITICAL, hits);
        addHits(lower, learned(Severity.HIGH), Severity.HIGH, hits);
        return hits;
    }

    private static void addHits(String lower, List<String> phrases, Severity severity, List<PhraseHit> out) {
        for (String phrase : phrases) {
            int from = 0;
            while (true) {
                int i = lower.indexOf(phrase, from);
                if (i < 0) break;
                int end = i + phrase.length();
                boolean startOk = i == 0 || !Character.isLetterOrDigit(lower.charAt(i - 1));
                boolean endOk = end == lower.length() || !Character.isLetterOrDigit(lower.charAt(end));
                if (startOk && endOk) out.add(new PhraseHit(i, end, phrase, severity));
                from = i + 1;
            }
        }
    }

    /**
     * Scans one or more text fields and returns the highest severity found plus all triggered phrases.
     */
    public CrisisResult scan(String... texts) {
        return scan(true, texts);
    }

    /** The same scan with only the hand-written lists (used by the learner to find what they miss). */
    public CrisisResult scanBuiltIn(String... texts) {
        return scan(false, texts);
    }

    private CrisisResult scan(boolean withLearned, String... texts) {
        List<String> triggered = new ArrayList<>();
        Severity highest = Severity.NONE;
        List<String> critical = CRITICAL_PHRASES, high = HIGH_PHRASES;
        if (withLearned && !learned.isEmpty()) {
            critical = new ArrayList<>(CRITICAL_PHRASES);
            critical.addAll(learned(Severity.CRITICAL));
            high = new ArrayList<>(HIGH_PHRASES);
            high.addAll(learned(Severity.HIGH));
        }

        for (String text : texts) {
            if (text == null || text.isBlank()) continue;
            String lower = text.toLowerCase(Locale.ROOT).replace('’', '\'');

            for (String phrase : critical) {
                if (containsPhrase(lower, phrase) && !triggered.contains(phrase)) {
                    triggered.add(phrase);
                    highest = Severity.CRITICAL;
                }
            }

            if (highest != Severity.CRITICAL) {
                for (String phrase : high) {
                    if (containsPhrase(lower, phrase) && !triggered.contains(phrase)) {
                        triggered.add(phrase);
                        if (highest == Severity.NONE) highest = Severity.HIGH;
                    }
                }
            }
        }

        return new CrisisResult(highest, triggered);
    }
}
