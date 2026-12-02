package zm.unza.counseling.controller;

import lombok.RequiredArgsConstructor;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.*;
import zm.unza.counseling.dto.response.ApiResponse;
import zm.unza.counseling.entity.AiAssistantSettings;
import zm.unza.counseling.entity.SupportContactSettings;
import zm.unza.counseling.repository.AiAssistantSettingsRepository;
import zm.unza.counseling.service.SupportContactService;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Support and emergency contacts.
 * <ul>
 *   <li>{@code GET /public/support-contacts}: unauthenticated, so someone in distress sees where to
 *   get help before (or without) signing in. Information meant to be public.</li>
 *   <li>{@code GET/PUT /admin/support-contacts}: admins and super admins edit the numbers and email.</li>
 * </ul>
 */
@RestController
@RequiredArgsConstructor
public class PublicSupportController {

    private final AiAssistantSettingsRepository aiSettingsRepository;
    private final SupportContactService contacts;

    @GetMapping({"/api/public/support-contacts", "/public/support-contacts"})
    public ResponseEntity<ApiResponse<Map<String, Object>>> supportContacts() {
        SupportContactSettings c = contacts.current();
        // Free-text crisis contacts from the AI settings win if a super admin wrote them;
        // otherwise the structured contacts are listed.
        String text = aiSettingsRepository.findById(AiAssistantSettings.SINGLETON_ID)
                .map(AiAssistantSettings::getCrisisContacts)
                .filter(s -> !s.isBlank())
                .orElse(c.asText());
        Map<String, Object> body = view(c);
        body.put("crisisContacts", text.isBlank() ? null : text);
        return ResponseEntity.ok(ApiResponse.success(body));
    }

    @GetMapping("/admin/support-contacts")
    @PreAuthorize("hasAnyRole('ADMIN','SUPER_ADMIN')")
    public ResponseEntity<ApiResponse<Map<String, Object>>> get() {
        return ResponseEntity.ok(ApiResponse.success(adminView(contacts.current())));
    }

    @PutMapping("/admin/support-contacts")
    @PreAuthorize("hasAnyRole('ADMIN','SUPER_ADMIN')")
    public ResponseEntity<ApiResponse<Map<String, Object>>> update(@RequestBody Map<String, Object> body, Authentication auth) {
        SupportContactSettings saved = contacts.update(body, auth == null ? null : auth.getName());
        return ResponseEntity.ok(ApiResponse.success(adminView(saved), "Support contacts saved"));
    }

    private static Map<String, Object> view(SupportContactSettings c) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("securityPhone", c.getSecurityPhone());
        m.put("clinicPhone", c.getClinicPhone());
        m.put("crisisHotline", c.getCrisisHotline());
        m.put("counsellingPhone", c.getCounsellingPhone());
        m.put("supportEmail", c.getSupportEmail());
        return m;
    }

    private static Map<String, Object> adminView(SupportContactSettings c) {
        Map<String, Object> m = view(c);
        m.put("updatedBy", c.getUpdatedBy());
        m.put("updatedAt", c.getUpdatedAt());
        return m;
    }
}
