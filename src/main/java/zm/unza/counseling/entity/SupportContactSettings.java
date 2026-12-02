package zm.unza.counseling.entity;

import jakarta.persistence.*;
import lombok.Data;
import org.springframework.data.annotation.LastModifiedDate;
import org.springframework.data.jpa.domain.support.AuditingEntityListener;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;

/**
 * Singleton (id = 1) support and emergency contacts, set by an admin under Settings. Used by the
 * SOS button, self-assessment screens, the AI chat crisis banner, the login crisis strip, the
 * mobile app and the AI's crisis instructions. Blank means "not set": screens then show safe
 * wording with no number, never a placeholder.
 */
@Entity
@Table(name = "support_contact_settings")
@EntityListeners(AuditingEntityListener.class)
@Data
public class SupportContactSettings {

    public static final long SINGLETON_ID = 1L;

    @Id
    private Long id = SINGLETON_ID;

    @Column(name = "security_phone", length = 40)
    private String securityPhone;

    @Column(name = "clinic_phone", length = 40)
    private String clinicPhone;

    @Column(name = "crisis_hotline", length = 40)
    private String crisisHotline;

    @Column(name = "counselling_phone", length = 40)
    private String counsellingPhone;

    @Column(name = "support_email", length = 150)
    private String supportEmail;

    @Column(name = "updated_by", length = 150)
    private String updatedBy;

    @LastModifiedDate
    @Column(name = "updated_at")
    private LocalDateTime updatedAt;

    /** Plain-text list of the contacts that are set, one per line (for the AI and fallbacks). */
    public String asText() {
        List<String> lines = new ArrayList<>();
        if (notBlank(securityPhone)) lines.add("UNZA Security: " + securityPhone);
        if (notBlank(clinicPhone)) lines.add("UNZA Clinic: " + clinicPhone);
        if (notBlank(crisisHotline)) lines.add("Crisis line: " + crisisHotline);
        if (notBlank(counsellingPhone)) lines.add("UNZA Counselling Centre: " + counsellingPhone);
        if (notBlank(supportEmail)) lines.add("Counselling Centre email: " + supportEmail);
        return String.join("\n", lines);
    }

    private static boolean notBlank(String s) { return s != null && !s.isBlank(); }
}
