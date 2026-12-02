package zm.unza.counseling.controller;

import lombok.RequiredArgsConstructor;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.*;
import zm.unza.counseling.entity.AiAssistantSettings;
import zm.unza.counseling.service.ai.AiKnowledgeService;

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
