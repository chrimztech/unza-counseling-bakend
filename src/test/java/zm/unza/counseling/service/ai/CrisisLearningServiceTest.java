package zm.unza.counseling.service.ai;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.transaction.PlatformTransactionManager;
import zm.unza.counseling.entity.AiCounsellingScenario;
import zm.unza.counseling.entity.AiLearnedPhrase;
import zm.unza.counseling.entity.CrisisAlert;
import zm.unza.counseling.repository.AiAssistantSettingsRepository;
import zm.unza.counseling.repository.AiCounsellingScenarioRepository;
import zm.unza.counseling.repository.AiLearnedPhraseRepository;
import zm.unza.counseling.repository.CrisisAlertRepository;
import zm.unza.counseling.service.CrisisDetectionService;

import java.util.*;
import java.util.concurrent.atomic.AtomicLong;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

class CrisisLearningServiceTest {

    private final List<AiCounsellingScenario> scenarios = new ArrayList<>();
    private final List<CrisisAlert> alerts = new ArrayList<>();
    private final Map<Long, AiLearnedPhrase> store = new LinkedHashMap<>();
    private final CrisisDetectionService detector = new CrisisDetectionService();
    private final AiCrisisEscalationService chat = new AiCrisisEscalationService(detector, null, null, null, null, null);
    private CrisisLearningService learner;

    @BeforeEach
    void setUp() {
        AiCounsellingScenarioRepository scenRepo = mock(AiCounsellingScenarioRepository.class);
        when(scenRepo.findAll()).thenReturn(scenarios);
        CrisisAlertRepository alertRepo = mock(CrisisAlertRepository.class);
        when(alertRepo.findAll()).thenReturn(alerts);
        AiAssistantSettingsRepository settings = mock(AiAssistantSettingsRepository.class);
        when(settings.findById(any())).thenReturn(Optional.empty());

        AiLearnedPhraseRepository phrases = mock(AiLearnedPhraseRepository.class);
        AtomicLong ids = new AtomicLong();
        when(phrases.findAll()).thenAnswer(i -> new ArrayList<>(store.values()));
        when(phrases.save(any())).thenAnswer(i -> {
            AiLearnedPhrase p = i.getArgument(0);
            if (p.getId() == null) p.setId(ids.incrementAndGet());
            store.put(p.getId(), p);
            return p;
        });
        doAnswer(i -> store.remove(((AiLearnedPhrase) i.getArgument(0)).getId())).when(phrases).delete(any());
        when(phrases.findByStatus(any())).thenAnswer(i -> store.values().stream()
                .filter(p -> p.getStatus().equals(i.getArgument(0))).toList());
        when(phrases.findById(any())).thenAnswer(i -> Optional.ofNullable(store.get((Long) i.getArgument(0))));

        learner = new CrisisLearningService(scenRepo, alertRepo, phrases, settings, detector, chat,
                mock(PlatformTransactionManager.class));
    }

    private void scenario(String code, String risk, String message) {
        AiCounsellingScenario s = new AiCounsellingScenario();
        s.setScenarioCode(code);
        s.setRiskLevel(risk);
        s.setProblemCategory("Crisis/Suicidal");
        s.setStudentMessage(message);
        s.setEnabled(true);
        scenarios.add(s);
    }

    private AiLearnedPhrase phrase(String text) {
        return store.values().stream().filter(p -> p.getPhrase().equals(text)).findFirst().orElse(null);
    }

    @Test
    void learnsPhraseSharedByMissedCriticalCasesAndStartsAlerting() {
        // Bemba for "I want to die": not on any built-in list.
        String msg = "Sister, ndefwaya ukufwa, I cannot carry on like this.";
        assertFalse(chat.scan(msg).isCrisis(), "built-in rules miss this wording");

        scenario("S1", "CRITICAL", "Ndefwaya ukufwa, everything at home is falling apart.");
        scenario("S2", "CRITICAL", "Since the results came out ndefwaya ukufwa every night.");
        scenario("S3", "CRITICAL", "I told my roommate ndefwaya ukufwa and she laughed.");
        scenario("L1", "LOW", "Everything at home is fine, results came out well.");
        scenario("L2", "LOW", "My roommate laughed at my cooking every night.");

        Map<String, Object> report = learner.retrain("test");

        AiLearnedPhrase p = phrase("ndefwaya ukufwa");
        assertNotNull(p, "learned the shared phrase: " + store.values());
        assertEquals(AiLearnedPhrase.ACTIVE, p.getStatus());
        assertTrue(p.isAutoActivated());
        assertEquals("CRITICAL", p.getSeverity());
        assertNull(phrase("ukufwa"), "redundant shorter phrase is not added");
        assertNull(phrase("every night"), "phrases also common in low-risk cases are not learned");
        assertEquals(1, store.size(), store.values().toString());

        // The live detector now flags new messages with the learned wording.
        assertEquals(CrisisDetectionService.Severity.CRITICAL, chat.scan(msg).severity());
        assertFalse(chat.scan("My roommate laughed every night").isCrisis());
        @SuppressWarnings("unchecked") Map<String, Object> before = (Map<String, Object>) report.get("builtInOnly");
        @SuppressWarnings("unchecked") Map<String, Object> after = (Map<String, Object>) report.get("withLearned");
        assertEquals(0.0, before.get("criticalCaughtAsCritical"));
        assertEquals(1.0, after.get("criticalCaughtAsCritical"));
        assertEquals(0.0, after.get("lowRiskFlagged"));
    }

    private void bembaCriticalCases() {
        scenario("S1", "CRITICAL", "Ndefwaya ukufwa, everything at home is falling apart.");
        scenario("S2", "CRITICAL", "Since the results came out ndefwaya ukufwa every night.");
        scenario("S3", "CRITICAL", "I told my roommate ndefwaya ukufwa and she laughed.");
    }

    private void lowRiskCases(int n) {
        for (int i = 0; i < n; i++) scenario("L" + i, "LOW", "Exams are close and I need a study timetable, week " + i + ".");
    }

    @Test
    void topicWordsAreOnlySuggestedEvenWithStrongCounts() {
        // "office" in every risky case and no safe one: significant, but it names a place, not a danger.
        for (int i = 0; i < 6; i++) scenario("H" + i, "HIGH", "The bursary office has ignored my appeal number " + i + ".");
        lowRiskCases(30);
        learner.retrain("test");
        assertTrue(store.values().stream().noneMatch(p -> AiLearnedPhrase.ACTIVE.equals(p.getStatus())), store.values().toString());
        assertFalse(store.isEmpty(), "offered for review instead");
        assertEquals(0, detector.learnedCount(), "suggestions do not alert");
    }

    @Test
    void chanceCoOccurrenceIsNotLearned() {
        scenario("S1", "HIGH", "My uncle keeps shouting about the belt at home.");
        scenario("S2", "HIGH", "He shouted about the belt again last night.");
        learner.retrain("test");
        assertTrue(store.isEmpty(), "2 cases with nothing to compare against prove nothing: " + store.values());
    }

    @Test
    void autoActivatedPhraseIsSwitchedOffWhenItCausesFalseAlarms() {
        bembaCriticalCases();
        learner.retrain("test");
        assertTrue(detector.isLearned("ndefwaya ukufwa"));

        // Counsellors mark several alerts raised by it as false alarms (a song lyric, say).
        for (int i = 0; i < 4; i++) {
            CrisisAlert a = new CrisisAlert();
            a.setStatus(CrisisAlert.AlertStatus.FALSE_POSITIVE);
            a.setSeverity(CrisisAlert.Severity.CRITICAL);
            a.setSourceExcerpt("Singing the chorus ndefwaya ukufwa with friends, verse " + i);
            alerts.add(a);
        }
        Map<String, Object> report = learner.retrain("test");
        assertFalse(detector.isLearned("ndefwaya ukufwa"));
        AiLearnedPhrase p = phrase("ndefwaya ukufwa");
        assertTrue(p == null || !AiLearnedPhrase.ACTIVE.equals(p.getStatus()));
        assertEquals(1, report.get("switchedOff"));
    }

    @Test
    void rejectedPhrasesAreNeverRelearned() {
        bembaCriticalCases();
        learner.retrain("test");
        AiLearnedPhrase p = phrase("ndefwaya ukufwa");
        learner.review(p.getId(), "REJECTED", null, "admin@unza.zm");
        assertFalse(detector.isLearned("ndefwaya ukufwa"));
        learner.retrain("test");
        assertEquals(AiLearnedPhrase.REJECTED, phrase("ndefwaya ukufwa").getStatus());
        assertEquals(0, detector.learnedCount(), "no variant of a rejected phrase comes back: " + store.values());
    }

    @Test
    void approvedPhrasesStayOnWhateverTheLearnerThinks() {
        bembaCriticalCases();
        learner.retrain("test");
        learner.review(phrase("ndefwaya ukufwa").getId(), "ACTIVE", "HIGH", "admin@unza.zm");
        scenarios.clear();
        learner.retrain("test");
        assertTrue(detector.isLearned("ndefwaya ukufwa"));
        assertEquals("HIGH", phrase("ndefwaya ukufwa").getSeverity());
    }

    @Test
    void binomialTail() {
        assertEquals(0.125, CrisisLearningService.binomialTail(3, 3, 0.5), 1e-9);
        assertEquals(0.5, CrisisLearningService.binomialTail(1, 2, 0.5) - 0.25, 1e-9);
    }

    @Test
    void ngramsStayWithinASentence() {
        Set<String> g = CrisisLearningService.grams("I am done. Nobody cares");
        assertTrue(g.contains("nobody cares"));
        assertFalse(g.contains("done nobody"));
    }
}
