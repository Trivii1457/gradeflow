package com.autograder.identity;

import com.autograder.shared.BusinessException;
import com.autograder.shared.UserRole;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.time.Instant;
import java.util.HexFormat;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.regex.Pattern;
import org.springframework.boot.autoconfigure.condition.ConditionalOnBean;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
@ConditionalOnBean({PasswordEncoder.class, JwtTokenService.class})
public class AuthService {

    private static final Pattern SLUG = Pattern.compile("[a-z0-9][a-z0-9-]{1,38}[a-z0-9]");
    private static final Set<String> RESERVED_SLUGS = Set.of("admin", "api", "app", "platform", "www");
    private static final SecureRandom RANDOM = new SecureRandom();
    /** BCrypt of a throwaway password, same cost as real hashes: unknown accounts take as long to reject. */
    static final String DUMMY_HASH = "$2a$10$PLD66jD6x/iWXJeLkUr3xu8YxaNuY73f1lO1QQ5Z/doI3kswbNJ3C";

    private final UserRepository users;
    private final OrganizationRepository organizations;
    private final PasswordEncoder passwordEncoder;
    private final JwtTokenService tokens;

    public AuthService(UserRepository users, OrganizationRepository organizations, PasswordEncoder passwordEncoder,
                       JwtTokenService tokens) {
        this.users = users;
        this.organizations = organizations;
        this.passwordEncoder = passwordEncoder;
        this.tokens = tokens;
    }

    /** Creates an organization and its first ADMIN. */
    @Transactional
    public AuthResult signup(String organizationName, String slug, Plan plan, String email, String password,
                             String fullName) {
        String cleanSlug = normalizeSlug(slug);
        if (!SLUG.matcher(cleanSlug).matches() || RESERVED_SLUGS.contains(cleanSlug)) {
            throw new BusinessException(400, "Invalid organization slug");
        }
        requirePasswordFits(password);
        String normalizedEmail = normalizeEmail(email);
        if (organizations.existsBySlug(cleanSlug)) {
            throw slugTaken();
        }
        // Pro is paid offline and granted by the platform owner, so choosing it only records the request.
        Organization organization = new Organization(UUID.randomUUID(), organizationName.trim(), cleanSlug, Plan.BASIC,
                plan == Plan.PRO ? Plan.PRO : null, newTeacherCode(), Instant.now());
        try {
            organizations.saveAndFlush(organization); // the unique slug settles two simultaneous signups
        } catch (DataIntegrityViolationException e) {
            throw slugTaken();
        }
        User admin = users.save(new User(UUID.randomUUID(), organization.getId(), normalizedEmail,
                passwordEncoder.encode(password), fullName.trim(), UserRole.ADMIN, Instant.now()));
        return result(admin, organization);
    }

    @Transactional
    public AuthResult register(String slug, String email, String password, String fullName, UserRole role,
                               String teacherCode) {
        if (role == UserRole.ADMIN || role == UserRole.PLATFORM_ADMIN) {
            throw new BusinessException(400, role + " registration is not allowed");
        }
        Organization organization = organizations.findBySlug(normalizeSlug(slug))
                .orElseThrow(() -> new BusinessException(404, "Organization not found"));
        requireActive(organization);
        // A blank code never matches, so nobody can register as a teacher with it.
        byte[] expected = organization.getTeacherCode().getBytes(StandardCharsets.UTF_8);
        if (role == UserRole.TEACHER && (expected.length == 0 || teacherCode == null
                || !MessageDigest.isEqual(expected, teacherCode.getBytes(StandardCharsets.UTF_8)))) {
            throw new BusinessException(403, "Invalid teacher signup code");
        }
        requirePasswordFits(password);
        String normalizedEmail = normalizeEmail(email);
        if (users.existsByOrganizationIdAndEmail(organization.getId(), normalizedEmail)) {
            throw new BusinessException(409, "Email already registered");
        }
        User user = users.save(new User(UUID.randomUUID(), organization.getId(), normalizedEmail,
                passwordEncoder.encode(password), fullName.trim(), role, Instant.now()));
        return result(user, organization);
    }

    @Transactional(readOnly = true)
    public AuthResult login(String slug, String email, String password) {
        String normalizedEmail = normalizeEmail(email);
        Optional<User> account;
        if (slug == null || slug.isBlank()) {
            // Without an organization: the account whose password matches; the same email and password in two organizations is ambiguous.
            List<User> matching = users.findByEmailAndOrganizationIdIsNotNull(normalizedEmail).stream()
                    .filter(u -> passwordEncoder.matches(password, u.getPasswordHash())).toList();
            if (matching.size() > 1) {
                throw new BusinessException(409, "This account exists in several organizations; sign in with the organization");
            }
            account = matching.stream().findFirst();
        } else {
            account = organizations.findBySlug(normalizeSlug(slug))
                    .flatMap(o -> users.findByOrganizationIdAndEmail(o.getId(), normalizedEmail));
        }
        User user = authenticate(account, password);
        Organization organization = organizations.findById(user.getOrganizationId()).orElseThrow();
        requireActive(organization); // after the password, so only the account holder learns of the suspension
        return result(user, organization);
    }

    /** Signs in the platform owner, who belongs to no organization; organization users never match here. */
    @Transactional(readOnly = true)
    public AuthResult platformLogin(String email, String password) {
        return result(authenticate(users.findByOrganizationIdIsNullAndEmail(normalizeEmail(email)), password), null);
    }

    /** Always runs BCrypt, so response time does not reveal whether the account exists. */
    private User authenticate(Optional<User> account, String password) {
        boolean matches = passwordEncoder.matches(password, account.map(User::getPasswordHash).orElse(DUMMY_HASH));
        if (account.isEmpty() || !matches) {
            throw new BusinessException(401, "Invalid credentials");
        }
        return account.get();
    }

    private AuthResult result(User user, Organization organization) {
        return new AuthResult(new UserView(user.getId(), user.getEmail(), user.getFullName(), user.getRole()),
                organization == null ? null : new OrganizationView(organization.getId(), organization.getName(),
                        organization.getSlug(), organization.getPlan(), organization.getRequestedPlan()),
                tokens.generate(user, organization == null ? null : organization.getSlug()), tokens.getExpirationMs());
    }

    static String newTeacherCode() {
        byte[] bytes = new byte[6];
        RANDOM.nextBytes(bytes);
        return HexFormat.of().withUpperCase().formatHex(bytes); // same format as the database default
    }

    private static void requireActive(Organization organization) {
        if (!organization.isActive()) {
            throw new BusinessException(403, "Organization is suspended");
        }
    }

    private static BusinessException slugTaken() {
        return new BusinessException(409, "Organization slug already taken");
    }

    private static void requirePasswordFits(String password) {
        if (password.getBytes(StandardCharsets.UTF_8).length > 72) { // BCrypt limit, in bytes
            throw new BusinessException(400, "Password exceeds 72 bytes");
        }
    }

    private static String normalizeSlug(String slug) {
        return slug == null ? "" : slug.trim().toLowerCase(Locale.ROOT);
    }

    private String normalizeEmail(String email) {
        if (email == null || email.isBlank()) {
            throw new BusinessException(400, "Email must not be empty");
        }
        return email.trim().toLowerCase(Locale.ROOT);
    }

    public record UserView(UUID id, String email, String fullName, UserRole role) {
    }

    public record OrganizationView(UUID id, String name, String slug, Plan plan, Plan requestedPlan) {
    }

    public record AuthResult(UserView user, OrganizationView organization, String accessToken, long expiresIn) {
    }
}
