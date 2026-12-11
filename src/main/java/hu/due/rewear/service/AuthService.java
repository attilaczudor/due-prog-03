package hu.due.rewear.service;

import hu.due.rewear.dao.UserDao;
import hu.due.rewear.i18n.UserFacingException;
import hu.due.rewear.model.Role;
import hu.due.rewear.model.RoleCode;
import hu.due.rewear.model.User;
import org.mindrot.jbcrypt.BCrypt;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.Arrays;
import java.util.Optional;

/**
 * Handles BCrypt authentication, password management, and session lifecycle.
 */
public final class AuthService {

    private static final Logger LOG = LoggerFactory.getLogger(AuthService.class);

    public enum AuthStatus {
        SUCCESS,
        INVALID_CREDENTIALS,
        INACTIVE_USER
    }

    public record AuthResult(AuthStatus status, User user) {
        public boolean isSuccess() {
            return status == AuthStatus.SUCCESS && user != null;
        }
    }

    private final UserDao userDao;
    private final SessionContext session;
    private final hu.due.rewear.dao.RoleDao roleDao;

    public AuthService(UserDao userDao, SessionContext session, hu.due.rewear.dao.RoleDao roleDao) {
        this.userDao = userDao;
        this.session = session;
        this.roleDao = roleDao;
    }

    public AuthResult login(String username, char[] password) {
        if (username == null || username.isBlank() || password == null || password.length == 0) {
            return new AuthResult(AuthStatus.INVALID_CREDENTIALS, null);
        }
        String plain = new String(password);
        try {
            Optional<User> userOpt = userDao.findByUsername(username.trim());
            if (userOpt.isEmpty()) {
                LOG.warn("Login failed: invalid credentials");
                return new AuthResult(AuthStatus.INVALID_CREDENTIALS, null);
            }
            User user = userOpt.get();
            if (!BCrypt.checkpw(plain, user.passwordHash())) {
                LOG.warn("Login failed: invalid credentials");
                return new AuthResult(AuthStatus.INVALID_CREDENTIALS, null);
            }
            if (!user.active()) {
                LOG.warn("Login blocked: inactive account");
                return new AuthResult(AuthStatus.INACTIVE_USER, null);
            }
            session.login(user);
            LOG.info("User '{}' logged in with role {}", user.username(), user.roleCode());
            return new AuthResult(AuthStatus.SUCCESS, user);
        } finally {
            Arrays.fill(password, '\0');
        }
    }

    /** Checks the signed-in user's own password again, to open a locked screen. The array is wiped. */
    public boolean unlock(char[] password) {
        try {
            if (password == null || password.length == 0) {
                return false;
            }
            String plain = new String(password);
            return session.getCurrentUser()
                    .flatMap(current -> userDao.findById(current.id()))
                    .filter(user -> user.active() && BCrypt.checkpw(plain, user.passwordHash()))
                    .isPresent();
        } finally {
            if (password != null) {
                Arrays.fill(password, '\0');
            }
        }
    }

    public void logout() {
        session.getCurrentUser().ifPresent(u -> LOG.info("User '{}' logged out", u.username()));
        session.logout();
    }

    public String hashPassword(String plainPassword) {
        if (plainPassword == null || plainPassword.length() < 6) {
            throw UserFacingException.invalidInput("profile.error.password_short",
                    "Password must be at least 6 characters long.");
        }
        return BCrypt.hashpw(plainPassword, BCrypt.gensalt(10));
    }

    public boolean changePassword(long userId, String currentPassword, String newPassword) {
        User user = userDao.findById(userId)
                .orElseThrow(() -> new IllegalArgumentException("User not found: " + userId));
        if (currentPassword == null || !BCrypt.checkpw(currentPassword, user.passwordHash())) {
            return false;
        }
        userDao.updatePasswordHash(userId, hashPassword(newPassword));
        LOG.info("Password changed for user '{}'", user.username());
        return true;
    }

    public long createUser(String username, String plainPassword, String fullName, long roleId, boolean active) {
        // The service decides who may create accounts, not the screen: an account is the key to every other
        // check in the application, and the Admin module can be granted to roles that should not hand them out.
        if (!session.canManageUsersAndMaintenance()) {
            throw UserFacingException.invalidInput("admin.user.edit_denied", "ADMIN_USER_EDIT_DENIED");
        }
        if (isSuperAdminRole(roleId) && !session.isSuperAdmin()) {
            throw UserFacingException.invalidInput("admin.user.edit_denied", "ADMIN_USER_EDIT_DENIED");
        }
        if (username == null || username.isBlank()) {
            throw UserFacingException.invalidInput("error.auth.username_required", "Username is required.");
        }
        if (fullName == null || fullName.isBlank()) {
            throw UserFacingException.invalidInput("error.auth.full_name_required", "Full name is required.");
        }
        return userDao.insert(username.trim(), hashPassword(plainPassword), fullName.trim(), roleId, active);
    }

    public void updateManagedUser(long userId, String lastName, String firstName, Role role, boolean active,
                                  Long stationId, String email, char[] newPassword) {
        try {
            User actor = session.requireCurrentUser();
            User target = userDao.findById(userId)
                    .orElseThrow(() -> new IllegalArgumentException("User not found: " + userId));
            boolean protectedAccount = target.roleCode() == RoleCode.SUPER_ADMIN;
            if (!session.canManageUsersAndMaintenance()
                    || (!session.isSuperAdmin() && (protectedAccount || email != null))
                    || (!protectedAccount && role.code() == RoleCode.SUPER_ADMIN)) {
                throw UserFacingException.invalidInput("admin.user.edit_denied", "ADMIN_USER_EDIT_DENIED");
            }
            if (actor.id() == userId && !active) {
                throw UserFacingException.invalidInput("admin.user.cannot_disable_self", "ADMIN_USER_CANNOT_DISABLE_SELF");
            }
            long roleId = protectedAccount ? target.roleId() : role.id();
            boolean enabled = protectedAccount ? target.active() : active;
            Long assignedStation = role.code() == RoleCode.OPERATOR && !protectedAccount ? stationId : null;
            String passwordHash = newPassword.length == 0 ? null : hashPassword(new String(newPassword));
            userDao.updateManagedAccount(userId, lastName, firstName, roleId, enabled, assignedStation, email, passwordHash);
            if (actor.id() == userId) {
                userDao.findById(userId).ifPresent(session::updateCurrentUser);
            }
            if (passwordHash != null) {
                LOG.info("Administrator reset password for userId={}", userId);
            }
        } finally {
            Arrays.fill(newPassword, '\0');
        }
    }

    private boolean isSuperAdminRole(long roleId) {
        if (roleDao == null) {
            // Without the role table the safe answer is that it might be: refuse rather than guess.
            return true;
        }
        return roleDao.findAll().stream()
                .anyMatch(role -> role.id() == roleId && role.code() == RoleCode.SUPER_ADMIN);
    }

    public User updateOwnProfile(long userId, String newHandle, String lastName, String firstName,
                                 String phone, byte[] avatarPng, Long newRoleId) {
        return updateOwnProfile(userId, newHandle, lastName, firstName, phone, avatarPng, newRoleId, null, null);
    }

    public User updateOwnProfile(long userId, String newHandle, String lastName, String firstName,
                                 String phone, byte[] avatarPng, Long newRoleId,
                                 String currentPassword, String newPassword) {
        if (session.requireCurrentUser().id() != userId) {
            throw UserFacingException.invalidInput("error.auth.own_profile_only",
                    "Only your own profile can be updated here.");
        }
        String ln = lastName == null ? "" : lastName.trim();
        String fn = firstName == null ? "" : firstName.trim();
        if (ln.isEmpty() || fn.isEmpty()) {
            throw UserFacingException.invalidInput("profile.error.name_required", "NAME_REQUIRED");
        }
        User existing = userDao.findById(userId)
                .orElseThrow(() -> new IllegalArgumentException("User not found: " + userId));

        String normalizedHandle = null;
        if (newHandle != null) {
            String cleaned = newHandle.trim();
            if (cleaned.startsWith("@")) {
                cleaned = cleaned.substring(1).trim();
            }
            if (!cleaned.matches("[A-Za-z0-9._-]{3,32}")) {
                throw UserFacingException.invalidInput("profile.error.handle_invalid", "INVALID_HANDLE");
            }
            Optional<User> clash = userDao.findByUsername(cleaned);
            if (clash.isPresent() && clash.get().id() != userId) {
                throw UserFacingException.invalidInput("profile.error.handle_taken", "HANDLE_TAKEN");
            }
            normalizedHandle = cleaned;
        }

        // Super Administrator role is strictly immutable and cannot be changed in settings
        Long effectiveRoleId = (existing.roleCode() == RoleCode.SUPER_ADMIN)
                ? null
                : (newRoleId != null && session.isAdmin() ? newRoleId : null);
        if (effectiveRoleId != null && isSuperAdminRole(effectiveRoleId)) {
            // An administrator editing their own profile may not make themselves the one account above them.
            throw UserFacingException.invalidInput("admin.user.edit_denied", "ADMIN_USER_EDIT_DENIED");
        }
        String newPasswordHash = null;
        if (newPassword != null) {
            if (currentPassword == null || !BCrypt.checkpw(currentPassword, existing.passwordHash())) {
                throw UserFacingException.invalidInput("profile.error.password_wrong", "WRONG_PASSWORD");
            }
            newPasswordHash = hashPassword(newPassword);
        }
        if (!userDao.updateAccountSettings(userId, normalizedHandle, ln, fn, phone, avatarPng, effectiveRoleId,
                existing.passwordHash(), newPasswordHash)) {
            if (newPasswordHash != null) {
                throw UserFacingException.invalidInput("profile.error.password_wrong", "WRONG_PASSWORD");
            }
            throw UserFacingException.invalidState("error.auth.profile_unavailable",
                    "Profile is no longer available.");
        }
        User updated = userDao.findById(userId)
                .orElseThrow(() -> new IllegalStateException("Updated user not found: " + userId));
        session.updateCurrentUser(updated);
        LOG.info("Updated profile settings for user '{}' (role={})", updated.username(), updated.roleCode());
        return updated;
    }
}
