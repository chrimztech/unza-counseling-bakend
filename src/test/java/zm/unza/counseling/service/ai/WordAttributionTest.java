package zm.unza.counseling.service.ai;

import org.junit.jupiter.api.Test;

import java.util.Arrays;

import static org.junit.jupiter.api.Assertions.*;

class WordAttributionTest {

    /** A phrase that needs both words ("kill" AND "myself"): Shapley splits the credit equally. */
    @Test
    void exactShapleySplitsAPhraseBetweenItsWords() {
        var wa = new WordAttribution("I want to kill myself tonight",
                t -> t.toLowerCase().contains("kill myself") ? 2 : 0);
        var r = wa.run(1, 200, 500);
        assertEquals(6, r.features().size());
        assertEquals(1.0, r.shap()[3], 1e-9);  // kill
        assertEquals(1.0, r.shap()[4], 1e-9);  // myself
        assertEquals(0.0, r.shap()[0], 1e-9);
        assertEquals(r.value() - r.base(), Arrays.stream(r.shap()).sum(), 1e-9);
        assertTrue(r.shapMethod().startsWith("exact"));
    }

    /** Masking must not join neighbours into a new phrase. */
    @Test
    void removingAWordDoesNotCreateAPhrase() {
        var wa = new WordAttribution("kill not myself", t -> t.contains("kill myself") ? 1 : 0);
        assertEquals(0, wa.eval(0b101));   // "kill ___ myself"
    }

    /** Long messages use the permutation estimator, which still adds up exactly. */
    @Test
    void permutationShapIsAdditiveAndFindsTheTrigger() {
        String text = "today was long and the lectures were hard and honestly i feel hopeless about everything "
                + "this semester and i do not know what else to do now";
        var wa = new WordAttribution(text, t -> t.contains("hopeless") ? 1 : 0);
        var r = wa.run(42, 400, 800);
        assertTrue(r.features().size() > WordAttribution.EXACT_MAX);
        assertTrue(r.shapMethod().startsWith("permutation"));
        assertEquals(r.value() - r.base(), Arrays.stream(r.shap()).sum(), 1e-9);
        int hopeless = r.features().stream().map(WordAttribution.Feature::text).toList().indexOf("hopeless");
        assertEquals(1.0, r.shap()[hopeless], 1e-9);
        assertEquals(hopeless, WordAttribution.topPositive(r.lime(), 1, 0).get(0));
    }

    /** For an additive model, LIME recovers the per-word weights. */
    @Test
    void limeRecoversALinearModel() {
        var wa = new WordAttribution("alpha beta gamma delta", t ->
                (t.contains("alpha") ? 3 : 0) + (t.contains("gamma") ? 1 : 0));
        var r = wa.run(3, 100, 1000);
        assertEquals(3.0, r.shap()[0], 1e-9);
        assertEquals(1.0, r.shap()[2], 1e-9);
        assertTrue(r.lime()[0] > 2.5 && r.lime()[2] > 0.7, Arrays.toString(r.lime()));
        assertTrue(Math.abs(r.lime()[1]) < 0.1);
        assertTrue(r.limeR2() > 0.95);
        assertTrue(WordAttribution.spearman(r.shap(), r.lime()) > 0.7);
    }
}
