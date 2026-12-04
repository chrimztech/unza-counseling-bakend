package zm.unza.counseling.entity;

import jakarta.persistence.*;
import lombok.Data;

import java.time.LocalDateTime;

/**
 * A crisis phrase the detector learned from counsellor-labelled data (HIGH/CRITICAL scenarios the
 * built-in phrase lists missed, and reviewed alerts). ACTIVE phrases raise alerts like the built-in
 * ones; SUGGESTED ones wait for a super admin; REJECTED ones are never proposed again.
 */
@Entity
@Table(name = "ai_learned_phrases", uniqueConstraints = @UniqueConstraint(columnNames = "phrase"))
@Data
public class AiLearnedPhrase {

    public static final String ACTIVE = "ACTIVE", SUGGESTED = "SUGGESTED", REJECTED = "REJECTED";

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    /** Lower-case, whole-word phrase. */
    @Column(nullable = false, length = 200)
    private String phrase;

    /** HIGH or CRITICAL. */
    @Column(nullable = false, length = 10)
    private String severity;

    /** Most common problem category of the cases it was learned from. */
    @Column(length = 100)
    private String category;

    @Column(nullable = false, length = 12)
    private String status = SUGGESTED;

    /** Turned on by the learner itself (not by a person); such phrases are switched off again if they start causing false alarms. */
    @Column(name = "auto_activated", nullable = false)
    private boolean autoActivated;

    /** Risky labelled cases containing the phrase. */
    @Column(name = "risky_cases", nullable = false)
    private int riskyCases;

    /** Low-risk cases and false alarms containing the phrase. */
    @Column(name = "safe_cases", nullable = false)
    private int safeCases;

    /** Scenario codes it was learned from (no student text from real chats). */
    @Column(name = "learned_from", length = 1000)
    private String learnedFrom;

    @Column(name = "reviewed_by", length = 255)
    private String reviewedBy;

    @Column(name = "reviewed_at")
    private LocalDateTime reviewedAt;

    @Column(name = "first_learned_at")
    private LocalDateTime firstLearnedAt;

    @Column(name = "updated_at")
    private LocalDateTime updatedAt;
}
