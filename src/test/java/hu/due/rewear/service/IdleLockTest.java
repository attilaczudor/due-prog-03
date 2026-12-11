package hu.due.rewear.service;

import hu.due.rewear.config.AppContext;
import hu.due.rewear.config.AppPreferences;
import hu.due.rewear.config.DatabaseManager;
import hu.due.rewear.i18n.I18nManager;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.time.Duration;
import java.util.concurrent.atomic.AtomicLong;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class IdleLockTest {

    @TempDir
    Path temp;

    @Test
    void theStationLocksAfterFifteenMinutesWithoutInput() {
        AtomicLong now = new AtomicLong(1_000_000);
        IdleTimer idle = new IdleTimer(now::get, IdleTimer.STATION_LIMIT);
        assertEquals(Duration.ofMinutes(15), IdleTimer.STATION_LIMIT);

        now.addAndGet(Duration.ofMinutes(14).toMillis());
        assertTrue(idle.input());
        now.addAndGet(Duration.ofMinutes(14).toMillis());
        assertFalse(idle.expired(), "input restarts the countdown");

        now.addAndGet(Duration.ofMinutes(1).toMillis());
        assertTrue(idle.expired());
        assertFalse(idle.input(), "the first key after the limit must not restart it");
        assertTrue(idle.expired());

        idle.restart();
        assertFalse(idle.expired());
    }

    @Test
    void onlyTheSignedInPersonsOwnPasswordUnlocks() {
        I18nManager i18n = I18nManager.getInstance();
        i18n.loadBundledDefault();
        AppContext ctx = new AppContext(new DatabaseManager(temp.resolve("lock.db")),
                new AppPreferences(temp.resolve("lock.properties")), i18n);
        AuthService auth = ctx.getAuthService();
        assertFalse(auth.unlock("manager123".toCharArray()), "nobody is signed in");

        auth.login("manager", "manager123".toCharArray());
        char[] typed = "admin123".toCharArray();
        assertFalse(auth.unlock(typed));
        assertEquals('\0', typed[0], "the typed password is wiped");
        assertFalse(auth.unlock(new char[0]));
        assertTrue(auth.unlock("manager123".toCharArray()));
        assertEquals("manager", ctx.getSession().requireCurrentUser().username());
    }
}
