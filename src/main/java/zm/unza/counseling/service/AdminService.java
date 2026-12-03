package zm.unza.counseling.service;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import zm.unza.counseling.dto.request.CreateAdminRequest;
import zm.unza.counseling.dto.request.UpdateAdminRequest;
import zm.unza.counseling.entity.Admin;
import zm.unza.counseling.entity.Role;
import zm.unza.counseling.entity.User;
import zm.unza.counseling.exception.ResourceNotFoundException;
import zm.unza.counseling.exception.ValidationException;
import zm.unza.counseling.repository.AdminRepository;
import zm.unza.counseling.repository.RoleRepository;
import zm.unza.counseling.repository.UserRepository;
import zm.unza.counseling.security.AuthenticationSource;

import java.time.LocalDateTime;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.annotation.Lazy;

@Service
@RequiredArgsConstructor
@Slf4j
public class AdminService {

    @jakarta.persistence.PersistenceContext
    private jakarta.persistence.EntityManager entityManager;

    @Autowired
    private RoleAccessPolicy roleAccess;

    // Admins are rows in the users table, so they go through the full user delete.
    @Autowired @Lazy
    private UserService userService;
    
    private final AdminRepository adminRepository;
    private final RoleRepository roleRepository;
    private final PasswordEncoder passwordEncoder;
    private final UserRepository userRepository;
    private final AdminIdentityService adminIdentityService;

    public List<Admin> getAllAdmins() {
        return adminIdentityService.getAllAdmins();
    }

    public Admin getAdminById(Long id) {
        return adminIdentityService.getOrCreateAdmin(id);
    }

    @Transactional
    public Admin createAdmin(CreateAdminRequest request) {
        // Administrators control other people's access, so only a super administrator adds them.
        roleAccess.requireSuperAdmin("create administrator accounts");
        String email = request.getEmail().trim();
        validateNewAdmin(email);
        String adminLevel = normalizeAdminLevel(request.getAdminLevel());

        Admin admin = new Admin();
        admin.setEmail(email);
        admin.setUsername(email);
        admin.setPassword(passwordEncoder.encode(request.getPassword()));
        admin.setFirstName(request.getFirstName().trim());
        admin.setLastName(request.getLastName().trim());
        admin.setPhoneNumber(trimToNull(request.getPhoneNumber()));
        admin.setAdminLevel(adminLevel);
        admin.setDepartmentManaged(trimToNull(request.getDepartmentManaged()));
        admin.setGender(User.Gender.OTHER); // Required field
        admin.setActive(true);
        admin.setEmailVerified(true);
        admin.setAuthenticationSource(AuthenticationSource.INTERNAL);
        admin.setCreatedAt(LocalDateTime.now());
        admin.setUpdatedAt(LocalDateTime.now());

        // Set admin role
        Role adminRole = roleRepository.findByName(Role.ERole.ROLE_ADMIN)
                .orElseGet(() -> {
                    Role newRole = new Role();
                    newRole.setName(Role.ERole.ROLE_ADMIN);
                    newRole.setDescription("Administrator with system management capabilities");
                    return roleRepository.save(newRole);
                });

        Set<Role> roles = new HashSet<>();
        roles.add(adminRole);
        if ("SUPER_ADMIN".equals(adminLevel)) {
            roles.add(getOrCreateRole(
                    Role.ERole.ROLE_SUPER_ADMIN,
                    "Super administrator with complete system control"
            ));
        }
        admin.setRoles(roles);

        return adminRepository.save(admin);
    }

    // Profile fields can be edited by any administrator. Changing the admin level
    // changes the role, so that part is super-admin only and goes through assignRole.
    @Transactional
    public Admin updateAdmin(Long id, UpdateAdminRequest request) {
        Admin admin = adminIdentityService.getOrCreateAdmin(id);
        String requestedLevel = request.getAdminLevel() == null ? null : normalizeAdminLevel(request.getAdminLevel());
        // Compare with the real role, not the stored label, so a profile edit never changes access by accident.
        String currentLevel = admin.hasRole("ROLE_SUPER_ADMIN") ? "SUPER_ADMIN" : "STANDARD_ADMIN";
        boolean levelChanges = requestedLevel != null && !requestedLevel.equals(currentLevel);
        if (levelChanges) {
            roleAccess.requireSuperAdmin("change an administrator's level");
        }

        if (request.getEmail() != null && !request.getEmail().trim().isEmpty()) {
            String email = request.getEmail().trim();
            if (!email.equalsIgnoreCase(admin.getEmail())) {
                if (userRepository.existsByEmail(email)) {
                    throw new ValidationException("A user with this email already exists");
                }
                admin.setEmail(email);
                admin.setUsername(email);
            }
        }
        if (request.getFirstName() != null && !request.getFirstName().trim().isEmpty()) {
            admin.setFirstName(request.getFirstName().trim());
        }
        if (request.getLastName() != null && !request.getLastName().trim().isEmpty()) {
            admin.setLastName(request.getLastName().trim());
        }
        if (request.getPhoneNumber() != null) {
            admin.setPhoneNumber(trimToNull(request.getPhoneNumber()));
        }
        if (request.getDepartmentManaged() != null) {
            admin.setDepartmentManaged(trimToNull(request.getDepartmentManaged()));
        }
        admin.setUpdatedAt(LocalDateTime.now());
        Admin saved = adminRepository.save(admin);

        // The level is the role: change it through the guarded role change, which also
        // grants/removes ROLE_SUPER_ADMIN and keeps admin_level in step.
        if (levelChanges) {
            adminRepository.flush();
            userService.assignRole(id, "SUPER_ADMIN".equals(requestedLevel) ? "SUPER_ADMIN" : "ADMIN");
            return adminIdentityService.getOrCreateAdmin(id);
        }
        return saved;
    }

    /** On start-up, make every stored admin level match the person's real role. */
    @org.springframework.context.event.EventListener(org.springframework.boot.context.event.ApplicationReadyEvent.class)
    @Transactional
    public void syncAdminLevelsWithRoles() {
        int n = entityManager.createNativeQuery("""
                UPDATE users u
                SET admin_level = CASE WHEN EXISTS (SELECT 1 FROM user_roles ur JOIN roles r ON r.id = ur.role_id
                                                    WHERE ur.user_id = u.id AND r.name = 'ROLE_SUPER_ADMIN')
                                       THEN 'SUPER_ADMIN' ELSE 'STANDARD_ADMIN' END
                WHERE EXISTS (SELECT 1 FROM user_roles ur JOIN roles r ON r.id = ur.role_id
                              WHERE ur.user_id = u.id AND r.name IN ('ROLE_ADMIN', 'ROLE_SUPER_ADMIN'))
                  AND admin_level IS DISTINCT FROM CASE WHEN EXISTS (SELECT 1 FROM user_roles ur JOIN roles r ON r.id = ur.role_id
                                                    WHERE ur.user_id = u.id AND r.name = 'ROLE_SUPER_ADMIN')
                                       THEN 'SUPER_ADMIN' ELSE 'STANDARD_ADMIN' END
                """).executeUpdate();
        if (n > 0) log.info("Synced admin level with role for {} administrator(s)", n);
    }

    private void validateNewAdmin(String email) {
        if (userRepository.existsByEmail(email)) {
            throw new ValidationException("A user with this email already exists");
        }
        if (userRepository.existsByUsername(email)) {
            throw new ValidationException("A user with this username already exists");
        }
    }

    private Role getOrCreateRole(Role.ERole roleName, String description) {
        return roleRepository.findByName(roleName)
                .orElseGet(() -> {
                    Role newRole = new Role();
                    newRole.setName(roleName);
                    newRole.setDescription(description);
                    return roleRepository.save(newRole);
                });
    }

    private String normalizeAdminLevel(String adminLevel) {
        if (adminLevel == null || adminLevel.isBlank()) {
            return "STANDARD_ADMIN";
        }

        return switch (adminLevel.trim().toUpperCase()) {
            // "Senior" never carried any extra permission, so it is treated as standard.
            case "STANDARD", "STANDARD_ADMIN", "ADMIN", "DEPARTMENT_ADMIN", "SENIOR", "SENIOR_ADMIN" -> "STANDARD_ADMIN";
            case "SUPER", "SUPER_ADMIN", "SYSTEM_ADMIN" -> "SUPER_ADMIN";
            default -> throw new ValidationException("Unsupported admin level: " + adminLevel);
        };
    }

    private String trimToNull(String value) {
        if (value == null) {
            return null;
        }

        String trimmed = value.trim();
        return trimmed.isEmpty() ? null : trimmed;
    }

    @Transactional
    public void deleteAdmin(Long id) {
        Admin admin = adminIdentityService.getOrCreateAdmin(id);
        userService.deleteUser(admin.getId(), true);
    }
}
