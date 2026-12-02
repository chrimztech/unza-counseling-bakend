package zm.unza.counseling.service;

import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import zm.unza.counseling.entity.SupportContactSettings;
import zm.unza.counseling.exception.ValidationException;
import zm.unza.counseling.repository.SupportContactSettingsRepository;

import java.util.Map;
import java.util.regex.Pattern;

/** Reads and updates the admin-configured support and emergency contacts. */
@Service
@RequiredArgsConstructor
public class SupportContactService {

    private static final Pattern PHONE = Pattern.compile("^[+0-9][0-9 ()\\-/]{3,38}$");
    private static final Pattern EMAIL = Pattern.compile("^[^@\\s]+@[^@\\s]+\\.[^@\\s]+$");

    private final SupportContactSettingsRepository repository;

    /** Current contacts; an empty (all blank) record if none saved yet. Never writes. */
    @Transactional(readOnly = true)
    public SupportContactSettings current() {
        return repository.findById(SupportContactSettings.SINGLETON_ID).orElseGet(SupportContactSettings::new);
    }

    @Transactional
    public SupportContactSettings update(Map<String, Object> body, String actor) {
        SupportContactSettings s = repository.findById(SupportContactSettings.SINGLETON_ID)
                .orElseGet(SupportContactSettings::new);
        if (body.containsKey("securityPhone")) s.setSecurityPhone(phone(body.get("securityPhone"), "UNZA Security"));
        if (body.containsKey("clinicPhone")) s.setClinicPhone(phone(body.get("clinicPhone"), "UNZA Clinic"));
        if (body.containsKey("crisisHotline")) s.setCrisisHotline(phone(body.get("crisisHotline"), "Crisis line"));
        if (body.containsKey("counsellingPhone")) s.setCounsellingPhone(phone(body.get("counsellingPhone"), "Counselling Centre"));
        if (body.containsKey("supportEmail")) {
            String e = clean(body.get("supportEmail"));
            if (e != null && (e.length() > 150 || !EMAIL.matcher(e).matches())) {
                throw new ValidationException("Support email is not a valid email address");
            }
            s.setSupportEmail(e);
        }
        s.setUpdatedBy(actor);
        return repository.save(s);
    }

    private static String phone(Object raw, String label) {
        String p = clean(raw);
        if (p == null) return null;
        if (!PHONE.matcher(p).matches() || p.toUpperCase().contains("X")) {
            throw new ValidationException(label + " number must contain only digits, spaces, +, -, ( ) or /");
        }
        return p;
    }

    private static String clean(Object raw) {
        if (raw == null) return null;
        String s = String.valueOf(raw).strip();
        return s.isEmpty() ? null : s;
    }
}
