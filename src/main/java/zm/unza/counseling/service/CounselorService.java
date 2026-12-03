package zm.unza.counseling.service;

import lombok.RequiredArgsConstructor;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import zm.unza.counseling.dto.request.CreateCounselorRequest;
import zm.unza.counseling.dto.request.UpdateCounselorRequest;
import zm.unza.counseling.entity.Counselor;
import zm.unza.counseling.entity.Role;
import zm.unza.counseling.entity.User;
import zm.unza.counseling.exception.ResourceNotFoundException;
import zm.unza.counseling.exception.ValidationException;
import zm.unza.counseling.repository.CounselorRepository;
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
public class CounselorService {

    // Counsellors are rows in the users table, so they go through the full user delete.
    @Autowired @Lazy
    private UserService userService;
    
    private final CounselorRepository counselorRepository;
    private final RoleRepository roleRepository;
    private final PasswordEncoder passwordEncoder;
    private final UserRepository userRepository;
    private final CounselorIdentityService counselorIdentityService;

    public List<Counselor> getAllCounselors() {
        // Sync first: a user can gain ROLE_COUNSELOR via role assignment (UserController)
        // without ever going through POST /counselors, which leaves them with the right
        // role but the wrong single-table discriminator (user_type='USER' instead of
        // 'COUNSELOR') until something individually promotes them. Without this sync step
        // such counselors are invisible here even though they function as counselors
        // everywhere else in the app.
        return counselorIdentityService.syncAndGetAllCounselors();
    }

    public Counselor getCounselorById(Long id) {
        return counselorIdentityService.getOrCreateCounselor(id);
    }

    @Transactional
    public Counselor createCounselor(CreateCounselorRequest request) {
        String email = request.getEmail().trim();
        validateNewCounselor(email);

        Counselor counselor = new Counselor();
        counselor.setEmail(email);
        counselor.setUsername(email);
        counselor.setPassword(passwordEncoder.encode(request.getPassword()));
        counselor.setFirstName(request.getFirstName().trim());
        counselor.setLastName(request.getLastName().trim());
        counselor.setPhoneNumber(trimToNull(request.getPhoneNumber()));
        counselor.setSpecialization(trimToNull(request.getSpecialization()));
        counselor.setBio(trimToNull(request.getBio()));
        counselor.setOfficeLocation(trimToNull(request.getOfficeLocation()));
        counselor.setDepartment(trimToNull(request.getDepartment()));
        counselor.setGender(User.Gender.OTHER); // Required field
        counselor.setActive(true);
        counselor.setEmailVerified(true);
        counselor.setAuthenticationSource(AuthenticationSource.INTERNAL);
        counselor.setCreatedAt(LocalDateTime.now());
        counselor.setUpdatedAt(LocalDateTime.now());

        // Set counselor role
        Role counselorRole = roleRepository.findByName(Role.ERole.ROLE_COUNSELOR)
                .orElseGet(() -> {
                    Role newRole = new Role();
                    newRole.setName(Role.ERole.ROLE_COUNSELOR);
                    newRole.setDescription("Counselor role for counseling staff");
                    return roleRepository.save(newRole);
                });

        Set<Role> roles = new HashSet<>();
        roles.add(counselorRole);
        counselor.setRoles(roles);

        return counselorRepository.save(counselor);
    }

    @Transactional
    public Counselor updateCounselor(Long id, UpdateCounselorRequest request) {
        Counselor counselor = counselorRepository.findById(id)
                .orElseThrow(() -> new ResourceNotFoundException("Counselor not found with id: " + id));

        if (request.getEmail() != null && !request.getEmail().trim().isEmpty()) {
            String email = request.getEmail().trim();
            if (!email.equalsIgnoreCase(counselor.getEmail())) {
                if (userRepository.existsByEmail(email)) {
                    throw new ValidationException("A user with this email already exists");
                }
                counselor.setEmail(email);
                counselor.setUsername(email);
            }
        }
        if (request.getFirstName() != null && !request.getFirstName().trim().isEmpty()) {
            counselor.setFirstName(request.getFirstName().trim());
        }
        if (request.getLastName() != null && !request.getLastName().trim().isEmpty()) {
            counselor.setLastName(request.getLastName().trim());
        }
        if (request.getPhoneNumber() != null) {
            counselor.setPhoneNumber(trimToNull(request.getPhoneNumber()));
        }
        if (request.getSpecialization() != null) {
            counselor.setSpecialization(trimToNull(request.getSpecialization()));
        }
        if (request.getBio() != null) {
            counselor.setBio(trimToNull(request.getBio()));
        }
        if (request.getOfficeLocation() != null) {
            counselor.setOfficeLocation(trimToNull(request.getOfficeLocation()));
        }
        if (request.getDepartment() != null) {
            counselor.setDepartment(trimToNull(request.getDepartment()));
        }
        if (request.getAvailable() != null) {
            counselor.setAvailable(request.getAvailable());
        }
        counselor.setUpdatedAt(LocalDateTime.now());

        return counselorRepository.save(counselor);
    }

    private void validateNewCounselor(String email) {
        if (userRepository.existsByEmail(email)) {
            throw new ValidationException("A user with this email already exists");
        }
        if (userRepository.existsByUsername(email)) {
            throw new ValidationException("A user with this username already exists");
        }
    }

    private String trimToNull(String value) {
        if (value == null) {
            return null;
        }

        String trimmed = value.trim();
        return trimmed.isEmpty() ? null : trimmed;
    }

    @Transactional
    public void deleteCounselor(Long id) {
        if (!counselorRepository.existsById(id)) {
            throw new ResourceNotFoundException("Counselor not found with id: " + id);
        }
        userService.deleteUser(id, true);
    }
}
