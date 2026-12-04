package zm.unza.counseling.controller;

import lombok.RequiredArgsConstructor;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Sort;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.core.userdetails.UserDetails;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.*;
import zm.unza.counseling.dto.response.CrisisAlertResponse;
import zm.unza.counseling.entity.CrisisAlert;
import zm.unza.counseling.entity.User;
import zm.unza.counseling.repository.CrisisAlertRepository;
import zm.unza.counseling.repository.UserRepository;

import java.time.LocalDateTime;
import java.util.Map;
import java.util.NoSuchElementException;

// Class-level readOnly transaction keeps the Hibernate session open long enough for
// CrisisAlertResponse.from() to touch the lazy client/reviewedBy associations — without
// it (and with open-in-view: false), that throws LazyInitializationException -> 500 for
// any alert that actually has a client or reviewer set, since each repository call gets
// its own transaction that closes before the mapping code runs. Write methods below
// override this with a read-write @Transactional.
@RestController
@RequestMapping("/crisis-alerts")
@RequiredArgsConstructor
@PreAuthorize("hasAnyRole('COUNSELOR','ADMIN','SUPER_ADMIN')")
@Transactional(readOnly = true)
public class CrisisAlertController {

    private final CrisisAlertRepository crisisAlertRepository;
    private final UserRepository userRepository;
    private final org.springframework.context.ApplicationEventPublisher events;

    /** A reviewed alert is a new labelled example for the crisis learner (it retrains after the commit). */
    private CrisisAlert reviewed(CrisisAlert alert) {
        CrisisAlert saved = crisisAlertRepository.save(alert);
        events.publishEvent(new zm.unza.counseling.service.ai.CrisisLearningService.TrainingDataChanged(
                "alert " + saved.getId() + " marked " + saved.getStatus()));
        return saved;
    }

    @GetMapping
    public Page<CrisisAlertResponse> listAlerts(
            @RequestParam(defaultValue = "0") int page,
            @RequestParam(defaultValue = "20") int size,
            @RequestParam(required = false) String status) {

        PageRequest pageable = PageRequest.of(page, size, Sort.by(Sort.Direction.DESC, "createdAt"));

        if (status != null && !status.isBlank()) {
            CrisisAlert.AlertStatus alertStatus = CrisisAlert.AlertStatus.valueOf(status.toUpperCase());
            return crisisAlertRepository.findByStatusOrderByCreatedAtDesc(alertStatus, pageable)
                    .map(CrisisAlertResponse::from);
        }
        return crisisAlertRepository.findAllByOrderByCreatedAtDesc(pageable)
                .map(CrisisAlertResponse::from);
    }

    @GetMapping("/pending-count")
    public ResponseEntity<Map<String, Long>> pendingCount() {
        long count = crisisAlertRepository.countByStatus(CrisisAlert.AlertStatus.PENDING);
        return ResponseEntity.ok(Map.of("count", count));
    }

    @GetMapping("/{id}")
    public CrisisAlertResponse getAlert(@PathVariable Long id) {
        return CrisisAlertResponse.from(
                crisisAlertRepository.findById(id)
                        .orElseThrow(() -> new NoSuchElementException("Alert not found")));
    }

    @Transactional
    @PatchMapping("/{id}/acknowledge")
    public CrisisAlertResponse acknowledge(
            @PathVariable Long id,
            @AuthenticationPrincipal UserDetails userDetails,
            @RequestBody(required = false) Map<String, String> body) {

        CrisisAlert alert = crisisAlertRepository.findById(id)
                .orElseThrow(() -> new NoSuchElementException("Alert not found"));
        User reviewer = resolveReviewer(userDetails);

        alert.setStatus(CrisisAlert.AlertStatus.ACKNOWLEDGED);
        alert.setReviewedBy(reviewer);
        alert.setReviewedAt(LocalDateTime.now());
        if (body != null && body.get("notes") != null) alert.setCounselorNotes(body.get("notes"));

        return CrisisAlertResponse.from(reviewed(alert));
    }

    @Transactional
    @PatchMapping("/{id}/resolve")
    public CrisisAlertResponse resolve(
            @PathVariable Long id,
            @AuthenticationPrincipal UserDetails userDetails,
            @RequestBody(required = false) Map<String, String> body) {

        CrisisAlert alert = crisisAlertRepository.findById(id)
                .orElseThrow(() -> new NoSuchElementException("Alert not found"));
        User reviewer = resolveReviewer(userDetails);

        alert.setStatus(CrisisAlert.AlertStatus.RESOLVED);
        alert.setReviewedBy(reviewer);
        alert.setReviewedAt(LocalDateTime.now());
        if (body != null && body.get("notes") != null) alert.setCounselorNotes(body.get("notes"));

        return CrisisAlertResponse.from(reviewed(alert));
    }

    @Transactional
    @PatchMapping("/{id}/false-positive")
    public CrisisAlertResponse markFalsePositive(
            @PathVariable Long id,
            @AuthenticationPrincipal UserDetails userDetails,
            @RequestBody(required = false) Map<String, String> body) {

        CrisisAlert alert = crisisAlertRepository.findById(id)
                .orElseThrow(() -> new NoSuchElementException("Alert not found"));
        User reviewer = resolveReviewer(userDetails);

        alert.setStatus(CrisisAlert.AlertStatus.FALSE_POSITIVE);
        alert.setReviewedBy(reviewer);
        alert.setReviewedAt(LocalDateTime.now());
        if (body != null && body.get("notes") != null) alert.setCounselorNotes(body.get("notes"));

        return CrisisAlertResponse.from(reviewed(alert));
    }

    // UserDetailsServiceImpl sets the security principal's "username" to the
    // user's email, not the DB `username` column — those two can differ (e.g.
    // legacy seeded accounts), so email must be tried too, not just username.
    private User resolveReviewer(UserDetails userDetails) {
        return userRepository.findByUsername(userDetails.getUsername())
                .or(() -> userRepository.findByEmail(userDetails.getUsername()))
                .orElseThrow(() -> new NoSuchElementException("User not found: " + userDetails.getUsername()));
    }
}
