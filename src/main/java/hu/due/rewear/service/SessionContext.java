package hu.due.rewear.service;

import hu.due.rewear.model.AppModule;
import hu.due.rewear.model.RoleCode;
import hu.due.rewear.model.User;

import java.util.Optional;
import java.util.function.LongPredicate;

/**
 * Holds the currently authenticated user and centralizes role-based access control (RBAC)
 * and Super-Admin-managed module permission checks.
 */
public final class SessionContext {

    /**
     * Told whenever the person at the keyboard changes.
     *
     * <p>It exists so that the change log can record who made a change as well as which machine it was
     * made on. A trigger cannot be told anything; it can only read, so the person has to be written down
     * somewhere it can look.
     */
    public interface SignedInListener {
        void signedIn(Long userId);
    }

    private User currentUser;
    private RoleModuleService roleModuleService;
    private SignedInListener signedInListener;

    public synchronized void setRoleModuleService(RoleModuleService roleModuleService) {
        this.roleModuleService = roleModuleService;
    }

    public synchronized boolean canAccessModule(AppModule module) {
        if (currentUser == null || module == null || !module.allowsRole(currentUser.roleCode())) {
            return false;
        }
        if (currentUser.roleCode() == RoleCode.SUPER_ADMIN || module.isAlwaysEnabled()) {
            return true;
        }
        if (roleModuleService != null) {
            return roleModuleService.isModuleEnabled(currentUser.roleCode(), module);
        }
        return module.defaultEnabledFor(currentUser.roleCode());
    }

    public synchronized void setSignedInListener(SignedInListener listener) {
        this.signedInListener = listener;
        announce();
    }

    public synchronized void login(User user) {
        this.currentUser = user;
        announce();
    }

    public synchronized void updateCurrentUser(User user) {
        if (user != null && this.currentUser != null && this.currentUser.id() == user.id()) {
            this.currentUser = user;
        }
    }

    public synchronized void logout() {
        this.currentUser = null;
        announce();
    }

    private void announce() {
        if (signedInListener != null) {
            signedInListener.signedIn(currentUser == null ? null : currentUser.id());
        }
    }

    public synchronized Optional<User> getCurrentUser() {
        return Optional.ofNullable(currentUser);
    }

    public synchronized User requireCurrentUser() {
        if (currentUser == null) {
            throw new IllegalStateException("No authenticated user in session.");
        }
        return currentUser;
    }

    synchronized long requireAuthorizedActor(long expectedUserId, LongPredicate allowed, String message) {
        if (currentUser == null || currentUser.id() != expectedUserId || !allowed.test(currentUser.id())) {
            throw new SecurityException(message);
        }
        return currentUser.id();
    }

    public synchronized boolean isAuthenticated() {
        return currentUser != null;
    }

    public synchronized boolean hasRole(RoleCode roleCode) {
        return currentUser != null && currentUser.roleCode() == roleCode;
    }

    /** An outside adviser who may look but not change anything. */
    public synchronized boolean isReadOnly() {
        return currentUser != null && currentUser.roleCode().isReadOnly();
    }

    public synchronized boolean isSuperAdmin() {
        return hasRole(RoleCode.SUPER_ADMIN);
    }

    public synchronized boolean isAdmin() {
        return hasRole(RoleCode.SUPER_ADMIN) || hasRole(RoleCode.ADMIN);
    }

    public synchronized boolean isManagerOrAdmin() {
        return isAdmin() || hasRole(RoleCode.MANAGER);
    }

    public synchronized boolean isStationManager() {
        return hasRole(RoleCode.OPERATOR);
    }

    public synchronized boolean isSupplyDriver() {
        return hasRole(RoleCode.SUPPLY_DRIVER);
    }

    public synchronized boolean isDeliveryDriver() {
        return hasRole(RoleCode.DELIVERY_DRIVER);
    }

    /** Either kind of forklift driver. */
    public synchronized boolean isDriver() {
        return isSupplyDriver() || isDeliveryDriver();
    }

    public boolean canUseIntake() {
        return isManagerOrAdmin() || isStationManager();
    }

    /** Only Management/Admins may send or receive external emails; Operators &amp; Forklift Drivers are internal-only. */
    public boolean canUseExternalEmail() {
        return isManagerOrAdmin();
    }

    /** Only Super Admin, Admin, and Manager may create group chat rooms or manage room memberships. */
    public boolean canManageChatRooms() {
        return isManagerOrAdmin();
    }

    public boolean canManageOrders() {
        return isManagerOrAdmin();
    }

    /** Who may move a package by hand: Warehouse Manager, Station Manager and Supply Driver. */
    public synchronized boolean canMoveStock() {
        return hasRole(RoleCode.MANAGER) || isStationManager() || isSupplyDriver();
    }

    public boolean canManageLocationsAndDictionaries() {
        return isManagerOrAdmin();
    }

    public boolean canExportReports() {
        return isManagerOrAdmin();
    }

    public boolean canManageUsersAndMaintenance() {
        return isAdmin();
    }
}
