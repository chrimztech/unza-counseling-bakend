package zm.unza.counseling.controller;

import lombok.RequiredArgsConstructor;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.*;
import zm.unza.counseling.entity.AiAssistantSettings;
import zm.unza.counseling.service.ai.AiKnowledgeService;
import zm.unza.counseling.service.ai.DecisionAttributionService;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * On/off switches for AI explanations, for admins and super admins:
 * the student "How I worked this out" panel and the counsellor word-level escalation highlights.
 */
@RestController
@RequestMapping("/admin/ai-explainability")
@RequiredArgsConstructor
@PreAuthorize("hasAnyRole('ADMIN','SUPER_ADMIN')")
public class AiExplainabilityController {

    private final AiKnowledgeService knowledge;
    private final DecisionAttributionService attribution;

    /** SHAP + LIME word weights for a test message (nothing is sent to the AI model, nobody is alerted). */
    @PostMapping("/analyze")
    public DecisionAttributionService.Report analyze(@RequestBody Map<String, Object> body) {
        Object text = body.get("text");
        if (text == null || String.valueOf(text).isBlank()) throw new IllegalArgumentException("Type a message to analyse.");
        return attribution.analyze(String.valueOf(text));
    }

    /** Runs the checks over the counsellor-written scenarios (no alerts, no AI calls). */
    @GetMapping("/validate")
    public Map<String, Object> validate(@RequestParam(defaultValue = "150") int limit) {
        return attribution.validate(Math.max(10, Math.min(limit, 1000)));
    }

    @GetMapping
    public Map<String, Object> get() {
        return view(knowledge.settings());
    }

    @PutMapping
    public Map<String, Object> update(@RequestBody Map<String, Object> body, Authentication auth) {
        return view(knowledge.updateExplainability(body, auth == null ? null : auth.getName()));
    }

    private static Map<String, Object> view(AiAssistantSettings s) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("studentExplanationsEnabled", s.studentExplanationsOn());
        m.put("counsellorExplanationsEnabled", s.counsellorExplanationsOn());
        m.put("updatedBy", s.getUpdatedBy());
        m.put("updatedAt", s.getUpdatedAt());
        return m;
    }
}
