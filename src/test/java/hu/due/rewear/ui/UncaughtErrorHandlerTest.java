package hu.due.rewear.ui;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import hu.due.rewear.config.AppContext;
import hu.due.rewear.config.AppPreferences;
import hu.due.rewear.config.DatabaseManager;
import hu.due.rewear.i18n.I18nManager;
import hu.due.rewear.i18n.UserFacingException;
import hu.due.rewear.model.AppModule;
import hu.due.rewear.model.RoleCode;
import hu.due.rewear.service.NotificationService;
import hu.due.rewear.service.RoleModuleService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.slf4j.LoggerFactory;

import javax.swing.SwingUtilities;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * An exception nothing caught is written to the log and shown to the user (review finding R2), and a listener
 * that throws is written to the log instead of vanishing, without stopping the other listeners (R4).
 */
class UncaughtErrorHandlerTest {

    @TempDir
    Path tempDir;

    private I18nManager i18n;

    @BeforeEach
    void setUp() {
        i18n = I18nManager.getInstance();
        i18n.loadBundledDefault();
        i18n.setLanguage("en");
    }

    @Test
    void anExceptionThrownOnTheEventThreadIsLoggedAndShownInWords() throws Exception {
        List<String> shown = new CopyOnWriteArrayList<>();
        CountDownLatch presented = new CountDownLatch(2);
        UncaughtErrorHandler handler = new UncaughtErrorHandler(i18n, message -> {
            shown.add(message);
            presented.countDown();
        });
        Thread.UncaughtExceptionHandler previous = Thread.getDefaultUncaughtExceptionHandler();
        ListAppender<ILoggingEvent> log = capture(UncaughtErrorHandler.class);
        Thread.setDefaultUncaughtExceptionHandler(handler);
        try {
            SwingUtilities.invokeLater(() -> {
                throw new IllegalStateException("renderer broke");
            });
            SwingUtilities.invokeLater(() -> {
                throw UserFacingException.invalidInput("error.inventory.weight_whole_kg", "whole kg");
            });
            assertTrue(presented.await(5, TimeUnit.SECONDS), "Both failures should reach the user");
        } finally {
            Thread.setDefaultUncaughtExceptionHandler(previous);
            release(UncaughtErrorHandler.class, log);
        }

        assertEquals(List.of(i18n.t("common.unexpected_error"), i18n.t("error.inventory.weight_whole_kg")), shown,
                "Unexpected text stays out of sight; a user-facing failure is shown translated");
        assertTrue(log.list.stream().anyMatch(e -> e.getLevel() == Level.ERROR
                        && e.getFormattedMessage().contains("AWT-EventQueue")
                        && e.getThrowableProxy() != null
                        && e.getThrowableProxy().getMessage().equals("renderer broke")),
                "The log names the thread and keeps the exception");
    }

    @Test
    void aFailureThatComesBackIsLoggedEachTimeButShownOnce() throws Exception {
        AtomicInteger shown = new AtomicInteger();
        UncaughtErrorHandler handler = new UncaughtErrorHandler(i18n, message -> shown.incrementAndGet());
        ListAppender<ILoggingEvent> log = capture(UncaughtErrorHandler.class);
        try {
            SwingUtilities.invokeAndWait(() -> {
                for (int repaint = 0; repaint < 3; repaint++) {
                    handler.uncaughtException(Thread.currentThread(), paintFailure());
                }
            });
        } finally {
            release(UncaughtErrorHandler.class, log);
        }
        assertEquals(1, shown.get(), "A failure in painting would otherwise open a dialog on every repaint");
        assertEquals(3, log.list.stream().filter(e -> e.getLevel() == Level.ERROR).count());
    }

    private static RuntimeException paintFailure() {
        return new IllegalStateException("cell renderer");
    }

    @Test
    void theApplicationInstallsTheHandlerBeforeTheFirstWindow() throws Exception {
        String app = Files.readString(Path.of("src/main/java/hu/due/rewear/App.java"));
        int install = app.indexOf("UncaughtErrorHandler.install(i18n);");
        assertTrue(install > 0, "App.main must install the uncaught-exception handler");
        assertTrue(install < app.indexOf("SwingUtilities.invokeLater(() -> initialize("),
                "It must be in place before the first window opens");
    }

    @Test
    void aListenerThatThrowsIsLoggedAndTheOthersStillHearTheChange() {
        AppContext ctx = new AppContext(new DatabaseManager(tempDir.resolve("listeners.db")),
                new AppPreferences(tempDir.resolve("listeners.properties")), i18n);
        ctx.getSession().login(ctx.getUserDao().findByUsername("superadmin").orElseThrow());

        AtomicInteger roleHeard = new AtomicInteger();
        RoleModuleService roles = ctx.getRoleModuleService();
        roles.addChangeListener(() -> {
            throw new IllegalStateException("badge broke");
        });
        roles.addChangeListener(roleHeard::incrementAndGet);

        AtomicInteger notificationHeard = new AtomicInteger();
        NotificationService notifications = ctx.getNotificationService();
        notifications.addChangeListener(() -> {
            throw new IllegalStateException("bell broke");
        });
        notifications.addChangeListener(notificationHeard::incrementAndGet);

        ListAppender<ILoggingEvent> roleLog = capture(RoleModuleService.class);
        ListAppender<ILoggingEvent> notificationLog = capture(NotificationService.class);
        try {
            roles.setModuleEnabled(RoleCode.OPERATOR, AppModule.SCANNER,
                    !roles.isModuleEnabled(RoleCode.OPERATOR, AppModule.SCANNER));
            notifications.notifyUser(ctx.getSession().getCurrentUser().orElseThrow().id(), "INFO", "t", "m", null);
        } finally {
            release(RoleModuleService.class, roleLog);
            release(NotificationService.class, notificationLog);
        }

        assertEquals(1, roleHeard.get());
        assertEquals(1, notificationHeard.get());
        assertTrue(warned(roleLog, "badge broke"), "The broken role listener is in the log");
        assertTrue(warned(notificationLog, "bell broke"), "The broken notification listener is in the log");
    }

    private static boolean warned(ListAppender<ILoggingEvent> log, String message) {
        return log.list.stream().anyMatch(e -> e.getLevel() == Level.WARN
                && e.getThrowableProxy() != null && message.equals(e.getThrowableProxy().getMessage()));
    }

    /** Listens to {@code type}'s log from WARN up; the test configuration otherwise passes only ERROR. */
    private static ListAppender<ILoggingEvent> capture(Class<?> type) {
        var logger = (ch.qos.logback.classic.Logger) LoggerFactory.getLogger(type);
        ListAppender<ILoggingEvent> appender = new ListAppender<>();
        appender.start();
        logger.setLevel(Level.WARN);
        logger.addAppender(appender);
        return appender;
    }

    private static void release(Class<?> type, ListAppender<ILoggingEvent> appender) {
        var logger = (ch.qos.logback.classic.Logger) LoggerFactory.getLogger(type);
        logger.detachAppender(appender);
        logger.setLevel(null);
    }
}
