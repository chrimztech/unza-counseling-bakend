package zm.unza.counseling.config;

import jakarta.persistence.EntityManager;
import jakarta.persistence.PersistenceContext;
import lombok.extern.slf4j.Slf4j;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

/**
 * One-time-per-start repair: accounts given the counsellor role before role changes also updated
 * the account type were left stored as USER/CLIENT, so counsellor lists, case and intake
 * assignment, and client lists treated them as students. Promotes them to COUNSELOR, which is
 * what CounselorIdentityService already does lazily on some paths. Admins are left alone.
 * Idempotent: does nothing once every counsellor has the right type.
 */
@Slf4j
@Component
public class CounselorTypeRepair {

    @PersistenceContext
    private EntityManager em;

    @Transactional
    @EventListener(ApplicationReadyEvent.class)
    public void repair() {
        try {
            int n = em.createNativeQuery("""
                    UPDATE users u SET user_type = 'COUNSELOR',
                        available_for_appointments = COALESCE(u.available_for_appointments, true)
                    WHERE COALESCE(u.user_type, '') NOT IN ('COUNSELOR', 'ADMIN')
                      AND EXISTS (SELECT 1 FROM user_roles ur JOIN roles r ON r.id = ur.role_id
                                  WHERE ur.user_id = u.id AND r.name = 'ROLE_COUNSELOR')
                      AND NOT EXISTS (SELECT 1 FROM user_roles ur JOIN roles r ON r.id = ur.role_id
                                      WHERE ur.user_id = u.id AND r.name IN ('ROLE_ADMIN', 'ROLE_SUPER_ADMIN'))
                    """).executeUpdate();
            if (n > 0) log.info("Counsellor type repair: promoted {} account(s) with the counsellor role to COUNSELOR", n);
        } catch (Exception e) {
            log.warn("Counsellor type repair skipped: {}", e.getMessage());
        }
    }
}
