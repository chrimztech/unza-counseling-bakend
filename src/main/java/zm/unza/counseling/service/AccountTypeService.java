package zm.unza.counseling.service;

import jakarta.persistence.EntityManager;
import jakarta.persistence.PersistenceContext;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * Keeps users.user_type (the single-table discriminator: USER / CLIENT / COUNSELOR / ADMIN) in line
 * with each account's roles. Several features load people by type: the client list returns only
 * CLIENT rows and counsellor lists only COUNSELOR rows. Students who sign in through SIS were
 * created as plain USER rows, and role changes never touched the type, so students were missing
 * from the client list and promoted counsellors were still treated as clients.
 * JPA cannot change an entity's type, hence native SQL.
 */
@Service
public class AccountTypeService {

    @PersistenceContext
    private EntityManager em;

    private static final String HAS_ROLE = """
            EXISTS (SELECT 1 FROM user_roles ur JOIN roles r ON r.id = ur.role_id
                    WHERE ur.user_id = u.id AND r.name IN (%s))""";
    private static final String STAFF = "'ROLE_COUNSELOR','ROLE_ADMIN','ROLE_SUPER_ADMIN','ROLE_SECURITY'";

    /** Students/clients (not anonymous, no staff role) stored as USER become CLIENT. */
    private static final String PROMOTE_CLIENTS = """
            UPDATE users u SET user_type = 'CLIENT',
                client_status = COALESCE(u.client_status, 'ACTIVE'),
                risk_level = COALESCE(u.risk_level, 'LOW'),
                risk_score = COALESCE(u.risk_score, 0),
                total_sessions = COALESCE(u.total_sessions, 0),
                consent_to_treatment = COALESCE(u.consent_to_treatment, false),
                registration_date = COALESCE(u.registration_date, u.created_at)
            WHERE COALESCE(u.user_type, 'USER') = 'USER' AND u.is_anonymous = false
              AND %s AND NOT %s""".formatted(
            HAS_ROLE.formatted("'ROLE_STUDENT','ROLE_CLIENT'"), HAS_ROLE.formatted(STAFF));

    /** Counsellors (not admins) stored as anything else become COUNSELOR. */
    private static final String PROMOTE_COUNSELLORS = """
            UPDATE users u SET user_type = 'COUNSELOR',
                available_for_appointments = COALESCE(u.available_for_appointments, true)
            WHERE COALESCE(u.user_type, '') NOT IN ('COUNSELOR', 'ADMIN')
              AND %s AND NOT %s""".formatted(
            HAS_ROLE.formatted("'ROLE_COUNSELOR'"), HAS_ROLE.formatted("'ROLE_ADMIN','ROLE_SUPER_ADMIN'"));

    /** Whole-table repair. Returns {clients promoted, counsellors promoted}. Idempotent. */
    @Transactional
    public int[] repairAll() {
        int clients = em.createNativeQuery(PROMOTE_CLIENTS).executeUpdate();
        int counsellors = em.createNativeQuery(PROMOTE_COUNSELLORS).executeUpdate();
        return new int[]{clients, counsellors};
    }

    /** After sign-in or sign-up: client and counsellor rules only (existing admins are left as they are). */
    @Transactional
    public void syncOne(Long userId) {
        syncOne(userId, false);
    }

    /**
     * Same rules for one account. {@code includeAdmin} (an admin's explicit role change) also gives
     * admin-role accounts the ADMIN type.
     */
    @Transactional
    public void syncOne(Long userId, boolean includeAdmin) {
        if (userId == null) return;
        em.flush();
        // A staff account must not keep a CLIENT/USER type, and a demoted one must not keep a staff type.
        if (includeAdmin) em.createNativeQuery("""
                UPDATE users u SET user_type = 'ADMIN' WHERE u.id = :id
                  AND COALESCE(u.user_type, '') <> 'ADMIN' AND %s""".formatted(HAS_ROLE.formatted("'ROLE_ADMIN','ROLE_SUPER_ADMIN'")))
                .setParameter("id", userId).executeUpdate();
        em.createNativeQuery(PROMOTE_COUNSELLORS + " AND u.id = :id").setParameter("id", userId).executeUpdate();
        em.createNativeQuery("""
                UPDATE users u SET user_type = 'USER' WHERE u.id = :id
                  AND u.user_type IN ('COUNSELOR', 'ADMIN') AND NOT %s""".formatted(HAS_ROLE.formatted(STAFF)))
                .setParameter("id", userId).executeUpdate();
        em.createNativeQuery(PROMOTE_CLIENTS + " AND u.id = :id").setParameter("id", userId).executeUpdate();
        // No em.clear(): callers on the sign-in path keep using their managed User instance (Hibernate
        // never rewrites the discriminator on update). Callers that must reload clear themselves.
    }
}
