package zm.unza.counseling.service;

import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.GrantedAuthority;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.stereotype.Component;
import zm.unza.counseling.entity.Role;

import java.util.EnumSet;
import java.util.LinkedHashSet;
import java.util.Set;

/**
 * Who may hand out which access.
 *
 * <ul>
 *   <li>Student, Client and Counsellor accounts can be created by any administrator.</li>
 *   <li>Administrator, Super administrator and Security access can only be created or
 *       granted by a super administrator: these roles see sensitive data or control
 *       other people's access.</li>
 *   <li>A super administrator always also holds the administrator role, so every
 *       admin-only screen works for them.</li>
 * </ul>
 */
@Component
public class RoleAccessPolicy {

    public static final Set<Role.ERole> PRIVILEGED =
            EnumSet.of(Role.ERole.ROLE_ADMIN, Role.ERole.ROLE_SUPER_ADMIN, Role.ERole.ROLE_SECURITY);

    public boolean currentUserIsSuperAdmin() {
        Authentication auth = SecurityContextHolder.getContext().getAuthentication();
        if (auth == null) return false;
        for (GrantedAuthority a : auth.getAuthorities()) {
            if ("ROLE_SUPER_ADMIN".equals(a.getAuthority())) return true;
        }
        return false;
    }

    /** Throws 403 unless the signed-in user may create or grant {@code role}. */
    public void requireMayGrant(Role.ERole role) {
        if (PRIVILEGED.contains(role) && !currentUserIsSuperAdmin()) {
            throw new AccessDeniedException(
                    "Only a super administrator can create or grant " + label(role) + " access.");
        }
    }

    /** Throws 403 unless the signed-in user is a super administrator. */
    public void requireSuperAdmin(String action) {
        if (!currentUserIsSuperAdmin()) {
            throw new AccessDeniedException("Only a super administrator can " + action + ".");
        }
    }

    /** The full set of roles a user with this primary role should hold. */
    public static Set<Role.ERole> rolesFor(Role.ERole primary) {
        Set<Role.ERole> roles = new LinkedHashSet<>();
        roles.add(primary);
        if (primary == Role.ERole.ROLE_SUPER_ADMIN) roles.add(Role.ERole.ROLE_ADMIN);
        return roles;
    }

    /** The users.admin_level value that matches the role, or null for non-admins. */
    public static String adminLevelFor(Role.ERole primary) {
        return switch (primary) {
            case ROLE_SUPER_ADMIN -> "SUPER_ADMIN";
            case ROLE_ADMIN -> "STANDARD_ADMIN";
            default -> null;
        };
    }

    public static Role.ERole parse(String roleName) {
        if (roleName == null || roleName.isBlank()) return null;
        String n = roleName.trim().toUpperCase();
        return Role.ERole.valueOf(n.startsWith("ROLE_") ? n : "ROLE_" + n);
    }

    public static String label(Role.ERole role) {
        return switch (role) {
            case ROLE_STUDENT -> "Student";
            case ROLE_CLIENT -> "Client";
            case ROLE_COUNSELOR -> "Counsellor";
            case ROLE_SECURITY -> "Security officer";
            case ROLE_ADMIN -> "Administrator";
            case ROLE_SUPER_ADMIN -> "Super administrator";
        };
    }
}
