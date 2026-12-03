package zm.unza.counseling.service;

import jakarta.persistence.EntityManager;
import jakarta.persistence.PersistenceContext;
import lombok.extern.slf4j.Slf4j;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.GrantedAuthority;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.regex.Pattern;

/**
 * Deletes a database row together with everything that still points at it, so a delete
 * never fails on a foreign key someone forgot to clean up (including tables added later).
 *
 * The foreign keys are read from PostgreSQL itself. For every row that references the
 * record being deleted:
 * <ul>
 *   <li>a nullable "who did it" column (created_by, reviewed_by, assigned_by, …) is set to
 *       NULL, so other people's records survive when a staff account is removed;</li>
 *   <li>for records other than users, any other nullable link is also set to NULL (for
 *       example a referral that mentions a deleted case keeps existing, without the case);</li>
 *   <li>everything else (a NOT NULL link, or a user's own clinical records) is deleted, after
 *       first clearing whatever points at it in turn.</li>
 * </ul>
 * Links the database already handles (ON DELETE CASCADE / SET NULL) are left to it, except
 * that rows it would cascade-delete are walked first so their own dependants don't block.
 */
@Slf4j
@Service
public class RecordDeletionService {

    private static final Pattern ACTOR_COLUMN =
            Pattern.compile(".*_(by|by_id|by_user_id)$|^reviewer_id$|^preferred_counselor_id$");
    private static final Pattern SAFE_NAME = Pattern.compile("^[a-z_][a-z0-9_]*$");
    private static final int MAX_DEPTH = 12;

    @PersistenceContext
    private EntityManager em;

    private record Ref(String table, String column, String parentColumn, char onDelete, boolean nullable) {}

    private final Map<String, List<Ref>> refsCache = new ConcurrentHashMap<>();

    /** True when the signed-in user is a super administrator. */
    public boolean currentUserIsSuperAdmin() {
        Authentication auth = SecurityContextHolder.getContext().getAuthentication();
        if (auth == null) return false;
        for (GrantedAuthority a : auth.getAuthorities()) {
            if ("ROLE_SUPER_ADMIN".equals(a.getAuthority())) return true;
        }
        return false;
    }

    /** Deletes the row {@code table.id = id} and everything that depends on it. */
    @Transactional(propagation = Propagation.REQUIRED)
    public void deleteWithDependents(String table, Long id) {
        em.flush();
        clear(table, "id = :id", id, false, 0);
        int n = em.createNativeQuery("DELETE FROM " + safe(table) + " WHERE id = :id")
                .setParameter("id", id).executeUpdate();
        em.clear();
        log.info("Deleted {} #{} ({} row) with its dependent records", table, id, n);
    }

    /**
     * Clears every remaining reference to user {@code userId} (deleting the user's own
     * records, and blanking "done by" columns on other people's records) without deleting
     * the user row itself.
     */
    @Transactional(propagation = Propagation.REQUIRED)
    public void clearReferencesToUser(Long userId) {
        em.flush();
        clear("users", "id = :id", userId, true, 0);
    }

    /** Sets {@code table.column} to NULL wherever it equals {@code id} (for links without a foreign key). */
    @Transactional(propagation = Propagation.REQUIRED)
    public void setNull(String table, String column, Long id) {
        em.flush();
        em.createNativeQuery("UPDATE " + safe(table) + " SET " + safe(column) + " = NULL WHERE " + safe(column) + " = :id")
                .setParameter("id", id).executeUpdate();
    }

    private void clear(String table, String where, Long id, boolean userMode, int depth) {
        if (depth > MAX_DEPTH) {
            throw new IllegalStateException("Record links are nested too deeply to delete safely: " + table);
        }
        for (Ref r : refsTo(table)) {
            if (r.onDelete() == 'n' || r.onDelete() == 'd') continue; // database sets NULL / default itself
            String parentIds = "SELECT " + safe(r.parentColumn()) + " FROM " + safe(table) + " WHERE " + where;
            String childWhere = safe(r.column()) + " IN (" + parentIds + ")";

            boolean selfReference = r.table().equals(table);
            boolean actorColumn = ACTOR_COLUMN.matcher(r.column()).matches();
            boolean setNull = r.nullable() && (selfReference || actorColumn || !userMode);
            if (r.onDelete() == 'c') setNull = false; // the database deletes these rows anyway

            if (setNull) {
                em.createNativeQuery("UPDATE " + safe(r.table()) + " SET " + safe(r.column()) + " = NULL WHERE " + childWhere)
                        .setParameter("id", id).executeUpdate();
            } else {
                clear(r.table(), childWhere, id, false, depth + 1);
                em.createNativeQuery("DELETE FROM " + safe(r.table()) + " WHERE " + childWhere)
                        .setParameter("id", id).executeUpdate();
            }
        }
    }

    private List<Ref> refsTo(String table) {
        return refsCache.computeIfAbsent(table, t -> {
            @SuppressWarnings("unchecked")
            List<Object[]> rows = em.createNativeQuery(
                    // CAST(...) rather than "::", which Hibernate would read as a named parameter.
                    "SELECT CAST(CAST(c.conrelid AS regclass) AS text), CAST(a.attname AS text), CAST(pa.attname AS text), " +
                            "CAST(c.confdeltype AS text), NOT a.attnotnull " +
                            "FROM pg_constraint c " +
                            "JOIN pg_attribute a ON a.attrelid = c.conrelid AND a.attnum = c.conkey[1] " +
                            "JOIN pg_attribute pa ON pa.attrelid = c.confrelid AND pa.attnum = c.confkey[1] " +
                            "WHERE c.contype = 'f' AND array_length(c.conkey, 1) = 1 AND c.confrelid = to_regclass(:t)")
                    .setParameter("t", t).getResultList();
            List<Ref> refs = new ArrayList<>();
            for (Object[] r : rows) {
                refs.add(new Ref((String) r[0], (String) r[1], (String) r[2], ((String) r[3]).charAt(0), (Boolean) r[4]));
            }
            return refs;
        });
    }

    private static String safe(String name) {
        if (!SAFE_NAME.matcher(name).matches()) {
            throw new IllegalArgumentException("Unexpected table or column name: " + name);
        }
        return name;
    }
}
