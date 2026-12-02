package zm.unza.counseling.service;

import org.junit.jupiter.api.Test;
import zm.unza.counseling.entity.SupportContactSettings;
import zm.unza.counseling.exception.ValidationException;
import zm.unza.counseling.repository.SupportContactSettingsRepository;

import java.util.HashMap;
import java.util.Map;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

class SupportContactServiceTest {

    private final SupportContactSettingsRepository repo = mock(SupportContactSettingsRepository.class);
    private final SupportContactService service = new SupportContactService(repo);

    {
        when(repo.findById(SupportContactSettings.SINGLETON_ID)).thenReturn(Optional.empty());
        when(repo.save(any())).thenAnswer(i -> i.getArgument(0));
    }

    @Test
    void savesValidContactsAndListsThem() {
        SupportContactSettings s = service.update(Map.of(
                "securityPhone", " +260 211 000 001 ",
                "clinicPhone", "0211-000002",
                "supportEmail", "counselling@example.ac.zm"), "admin@example");
        assertEquals("+260 211 000 001", s.getSecurityPhone());
        assertEquals("UNZA Security: +260 211 000 001\nUNZA Clinic: 0211-000002\nCounselling Centre email: counselling@example.ac.zm",
                s.asText());
    }

    @Test
    void rejectsPlaceholderAndJunkNumbers() {
        assertThrows(ValidationException.class, () -> service.update(Map.of("securityPhone", "+260-XXX-XXXX"), "a"));
        assertThrows(ValidationException.class, () -> service.update(Map.of("clinicPhone", "call me"), "a"));
        assertThrows(ValidationException.class, () -> service.update(Map.of("supportEmail", "not-an-email"), "a"));
    }

    @Test
    void blankClearsAValue() {
        Map<String, Object> body = new HashMap<>();
        body.put("crisisHotline", "  ");
        assertNull(service.update(body, "a").getCrisisHotline());
        assertEquals("", new SupportContactSettings().asText());
    }
}
