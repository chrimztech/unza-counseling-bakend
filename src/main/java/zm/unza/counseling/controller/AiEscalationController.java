package zm.unza.counseling.controller;

import lombok.RequiredArgsConstructor;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Sort;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.*;
import zm.unza.counseling.entity.CrisisAlert;
import zm.unza.counseling.entity.AiAssistantSettings;
import zm.unza.counseling.repository.AiAssistantSettingsRepository;
import zm.unza.counseling.repository.AppointmentRepository;
import zm.unza.counseling.repository.ChatMessageRepository;
import zm.unza.counseling.repository.CrisisAlertRepository;
import zm.unza.counseling.repository.MessageRepository;
import zm.unza.counseling.service.AuditLogService;
import zm.unza.counseling.service.ai.CrisisExplanationService;
import zm.unza.counseling.service.ai.CrisisExplanationService.Source;

import java.util.*;

/**
 * The counsellor escalation queue: each crisis alert with the flagged text and a word-level
 * explanation of why it was flagged. Status changes reuse {@link CrisisAlertController}
 * (acknowledge / resolve / false-positive).
 */
@RestController
@RequestMapping("/crisis-alerts/queue")
@RequiredArgsConstructor
@PreAuthorize("hasAnyRole('COUNSELOR','ADMIN','SUPER_ADMIN')")
@Transactional(readOnly = true)
public class AiEscalationController {

    static final String AI_CHAT_TAG = "[AI wellness chat]";

    private final CrisisAlertRepository alerts;
    private final ChatMessageRepository chatMessages;
    private final MessageRepository messages;
    private final AppointmentRepository appointments;
    private final CrisisExplanationService explainer;
    private final AiAssistantSettingsRepository settingsRepository;
    private final AuditLogService auditLog;
    private final zm.unza.counseling.service.ai.DecisionAttributionService attribution;

    @GetMapping
    public Map<String, Object> queue(@RequestParam(defaultValue = "0") int page,
                                     @RequestParam(defaultValue = "20") int size,
                                     @RequestParam(required = false) String status) {
        PageRequest pageable = PageRequest.of(Math.max(page, 0), Math.min(Math.max(size, 1), 100),
                Sort.by(Sort.Direction.DESC, "createdAt"));
        Page<CrisisAlert> p = status == null || status.isBlank() || "ALL".equalsIgnoreCase(status)
                ? alerts.findAllByOrderByCreatedAtDesc(pageable)
                : alerts.findByStatusOrderByCreatedAtDesc(CrisisAlert.AlertStatus.valueOf(status.toUpperCase(Locale.ROOT)), pageable);

        Map<String, Object> counts = new LinkedHashMap<>();
        for (CrisisAlert.AlertStatus s : CrisisAlert.AlertStatus.values()) counts.put(s.name(), alerts.countByStatus(s));

        boolean explain = explanationsOn();
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("items", p.getContent().stream().map(a -> toItem(a, explain)).toList());
        out.put("explanationsEnabled", explain);
        out.put("page", p.getNumber());
        out.put("totalPages", p.getTotalPages());
        out.put("totalElements", p.getTotalElements());
        out.put("counts", counts);
        return out;
    }

    @GetMapping("/{id}")
    public Map<String, Object> one(@PathVariable Long id) {
        return toItem(alerts.findById(id).orElseThrow(() -> new NoSuchElementException("Alert not found")),
                explanationsOn());
    }

    /**
     * The AI-chat conversation an escalation came from: each student message with the AI's reply,
     * oldest first, the flagged message marked. Only for escalated AI-chat alerts (safeguarding);
     * every viewing is written to the audit log. Runs outside the class's read-only transaction so
     * the audit write commits on its own (and cannot roll back the counsellor's view).
     */
    @Transactional(propagation = org.springframework.transaction.annotation.Propagation.NOT_SUPPORTED)
    @GetMapping("/{id}/conversation")
    public Map<String, Object> conversation(@PathVariable Long id,
                                            org.springframework.security.core.Authentication auth,
                                            jakarta.servlet.http.HttpServletRequest request) {
        CrisisAlert a = alerts.findById(id).orElseThrow(() -> new NoSuchElementException("Alert not found"));
        boolean aiChat = a.getTriggeredKeywords() != null && a.getTriggeredKeywords().startsWith(AI_CHAT_TAG);

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("alertId", a.getId());
        out.put("available", false);
        List<Map<String, Object>> turns = new ArrayList<>();
        if (aiChat && a.getSourceId() != null) {
            chatMessages.findById(a.getSourceId()).ifPresent(flagged -> {
                String sid = flagged.getSessionId();
                List<zm.unza.counseling.entity.ChatMessage> rows = sid == null ? List.of(flagged)
                        : chatMessages.findTop200ByUserIdAndSessionIdOrderByIdAsc(flagged.getUserId(), sid);
                for (zm.unza.counseling.entity.ChatMessage m : rows) {
                    Map<String, Object> t = new LinkedHashMap<>();
                    t.put("id", m.getId());
                    t.put("at", m.getCreatedAt());
                    t.put("studentMessage", m.getMessage());
                    t.put("aiReply", m.getResponse());
                    t.put("flagged", m.getId().equals(flagged.getId()));
                    t.put("crisisLevel", m.getCrisisLevel());
                    turns.add(t);
                }
            });
        }
        out.put("turns", turns);
        if (!turns.isEmpty()) {
            out.put("available", true);
        } else {
            // The student cleared the chat (or the alert is not from the AI chat): show what the alert kept.
            out.put("reason", aiChat ? "The student has deleted this conversation. The flagged message kept with the alert is shown instead."
                                     : "This alert did not come from the AI chat.");
            out.put("flaggedText", a.getSourceExcerpt());
        }
        // SHAP/LIME word weights for the flagged message, only when an admin has explanations on.
        if (explanationsOn()) {
            String flaggedText = turns.stream().filter(t -> Boolean.TRUE.equals(t.get("flagged")))
                    .map(t -> (String) t.get("studentMessage")).findFirst().orElse(a.getSourceExcerpt());
            if (flaggedText != null && !flaggedText.isBlank()) {
                try { out.put("wordWeights", attribution.analyze(flaggedText)); }
                catch (Exception e) { org.slf4j.LoggerFactory.getLogger(AiEscalationController.class).warn("Word weights failed for alert {}", id, e); }
            }
        }
        try {
            String who = auth == null ? null : auth.getName();
            auditLog.logAction("VIEW_AI_CONVERSATION", "CrisisAlert", String.valueOf(id),
                    "Viewed AI chat conversation for escalation " + id + " (" + turns.size() + " messages)",
                    who, request == null ? null : request.getRemoteAddr(), true);
        } catch (Exception ignored) {
            // Never block a counsellor's safeguarding review because the audit write failed.
        }
        return out;
    }

    /** Read-only lookup (this controller is read-only, so it must not create the settings row). */
    private boolean explanationsOn() {
        return settingsRepository.findById(AiAssistantSettings.SINGLETON_ID)
                .map(AiAssistantSettings::counsellorExplanationsOn).orElse(true);
    }

    private Map<String, Object> toItem(CrisisAlert a, boolean explain) {
        String raw = a.getTriggeredKeywords() == null ? "" : a.getTriggeredKeywords();
        boolean aiChat = raw.startsWith(AI_CHAT_TAG);
        Source source = aiChat ? Source.AI_CHAT
                : a.getSourceType() == CrisisAlert.SourceType.APPOINTMENT ? Source.APPOINTMENT : Source.MESSAGE;
        List<String> keywords = Arrays.stream(raw.replace(AI_CHAT_TAG, "").split(","))
                .map(String::strip).filter(k -> !k.isEmpty()).toList();

        String text = a.getSourceExcerpt() != null ? a.getSourceExcerpt() : lookupText(a, source);
        CrisisExplanationService.Explanation ex;
        if (!explain) {
            // Explanations switched off by an admin: counsellors still see the flagged text, just
            // without highlights, phrase table or "why flagged" sentence.
            ex = new CrisisExplanationService.Explanation(text, a.getSeverity().name(), List.of(), List.of(), null, text != null);
        } else {
            ex = text != null ? explainer.explain(text, source) : explainer.fromKeywords(keywords, a.getSeverity().name());
        }

        Map<String, Object> m = new LinkedHashMap<>();
        m.put("id", a.getId());
        m.put("severity", a.getSeverity().name());
        m.put("status", a.getStatus().name());
        m.put("source", switch (source) {
            case AI_CHAT -> "AI wellness chat";
            case MESSAGE -> "Direct message";
            case APPOINTMENT -> "Appointment request";
        });
        m.put("sourceId", a.getSourceId());
        m.put("createdAt", a.getCreatedAt());
        if (a.getClient() != null) {
            m.put("clientId", a.getClient().getId());
            m.put("clientName", (Objects.toString(a.getClient().getFirstName(), "") + " "
                    + Objects.toString(a.getClient().getLastName(), "")).strip());
        }
        m.put("triggeredKeywords", keywords);
        m.put("counselorNotes", a.getCounselorNotes());
        if (a.getReviewedBy() != null) {
            m.put("reviewedByName", (Objects.toString(a.getReviewedBy().getFirstName(), "") + " "
                    + Objects.toString(a.getReviewedBy().getLastName(), "")).strip());
        }
        m.put("reviewedAt", a.getReviewedAt());
        m.put("explanation", ex);
        return m;
    }

    private String lookupText(CrisisAlert a, Source source) {
        if (a.getSourceId() == null) return null;
        try {
            return switch (source) {
                case AI_CHAT -> chatMessages.findById(a.getSourceId()).map(c -> c.getMessage()).orElse(null);
                case MESSAGE -> messages.findById(a.getSourceId())
                        .map(msg -> CrisisAlert.excerpt(msg.getSubject(), msg.getContent())).orElse(null);
                case APPOINTMENT -> appointments.findById(a.getSourceId())
                        .map(ap -> CrisisAlert.excerpt(ap.getTitle(), ap.getDescription(), ap.getPresentingConcern())).orElse(null);
            };
        } catch (Exception e) {
            return null;
        }
    }
}
