package hu.due.rewear.ui;

import hu.due.rewear.config.AppContext;
import hu.due.rewear.config.AppPreferences;
import hu.due.rewear.config.DatabaseManager;
import hu.due.rewear.config.ThemeManager;
import hu.due.rewear.i18n.I18nManager;
import hu.due.rewear.model.AppModule;
import hu.due.rewear.model.LocationType;
import hu.due.rewear.model.RoleCode;
import hu.due.rewear.model.User;
import hu.due.rewear.service.LocalPutawayExchange;
import hu.due.rewear.util.BusinessClock;
import org.junit.jupiter.api.Test;

import javax.imageio.ImageIO;
import javax.swing.JButton;
import javax.swing.JDialog;
import javax.swing.JFrame;
import javax.swing.SwingUtilities;
import javax.swing.WindowConstants;
import java.awt.Dialog;
import java.awt.GraphicsEnvironment;
import java.awt.image.BufferedImage;
import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.stream.Stream;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;
import static org.junit.jupiter.api.Assumptions.assumeFalse;

/**
 * Opens every module screen each role can reach, through the real {@link MainFrame}, and checks that it is
 * actually drawn. This walks the same path a person does — lazy view creation, navigation, the refresh that
 * runs before the screen appears — so a screen that throws or comes up blank fails the build.
 * <p>
 * Pass {@code -Dshot.dir=/some/folder} to also write a PNG of each screen for a human to look at.
 */
class ScreenWalkthroughTest {

    private static final int WIDTH = 1400;
    private static final int HEIGHT = 900;

    /**
     * A workspace of its own, taken down afterwards without making a verdict of it.
     *
     * <p>This test opens eleven SQLite workspaces in one run, and whether the last journal file has gone by
     * the time the directory is removed is a question about the filesystem, not about whether every screen
     * came up. It failed a build once on exactly that, with every assertion passing.
     */
    private Path tempDir;

    @org.junit.jupiter.api.BeforeEach
    void makeWorkspaceDirectory() throws java.io.IOException {
        tempDir = Files.createTempDirectory("rewear-walkthrough");
    }

    @org.junit.jupiter.api.AfterEach
    void removeWorkspaceDirectory() {
        if (tempDir == null) {
            return;
        }
        try (Stream<Path> paths = Files.walk(tempDir)) {
            paths.sorted(java.util.Comparator.reverseOrder()).forEach(path -> {
                try {
                    Files.deleteIfExists(path);
                } catch (java.io.IOException ignored) {
                    // Scratch files are not what this test is about.
                }
            });
        } catch (java.io.IOException ignored) {
            // Nor is the directory itself.
        }
    }

    /** Share of sampled pixels that differ from the corner, i.e. how much was really painted. */
    private static double inkFraction(BufferedImage image) {
        int background = image.getRGB(0, 0);
        int different = 0;
        int sampled = 0;
        for (int y = 0; y < image.getHeight(); y += 3) {
            for (int x = 0; x < image.getWidth(); x += 3) {
                sampled++;
                if (image.getRGB(x, y) != background) {
                    different++;
                }
            }
        }
        return different / (double) sampled;
    }

    /** The i18n key of every navigation button in the window, however the sidebar happens to be built. */
    private static void collectNavKeys(java.awt.Container root, Set<String> into) {
        for (java.awt.Component child : root.getComponents()) {
            if (child instanceof javax.swing.JToggleButton button) {
                Object key = button.getClientProperty("i18nKey");
                if (key != null) {
                    into.add(key.toString());
                }
            }
            if (child instanceof java.awt.Container container) {
                collectNavKeys(container, into);
            }
        }
    }

    private static BufferedImage paint(MainFrame frame) {
        BufferedImage image = new BufferedImage(WIDTH, HEIGHT, BufferedImage.TYPE_INT_RGB);
        var g = image.createGraphics();
        try {
            frame.getContentPane().paint(g);
        } finally {
            g.dispose();
        }
        return image;
    }

    @Test
    void everyRoleHasAnActiveAccountInTheDemoWorkspace() {
        I18nManager i18n = I18nManager.getInstance();
        i18n.loadBundledDefault();
        AppContext ctx = new AppContext(new DatabaseManager(tempDir.resolve("roles-headless.db")),
                new AppPreferences(tempDir.resolve("roles-headless.properties")), i18n);
        List<String> missing = new ArrayList<>();
        for (RoleCode role : RoleCode.values()) {
            boolean hasActive = ctx.getUserDao().findAll().stream()
                    .anyMatch(candidate -> candidate.active() && candidate.roleCode() == role);
            if (!hasActive) {
                missing.add(role.name());
            }
        }
        assertTrue(missing.isEmpty(),
                "Every role must have an active demo account (checked headless too): " + missing);
    }

    @Test
    void everyScreenEveryRoleCanOpenIsDrawnWithoutFailing() throws Exception {
        assumeFalse(GraphicsEnvironment.isHeadless(), "needs a display");
        I18nManager i18n = I18nManager.getInstance();
        i18n.loadBundledDefault();
        SwingUtilities.invokeAndWait(() -> ThemeManager.applyTheme(false));
        AppContext ctx = new AppContext(new DatabaseManager(tempDir.resolve("walkthrough.db")),
                new AppPreferences(tempDir.resolve("app.properties")), i18n);
        // Only the keys these screens ask for, not whatever ran before them in this JVM.
        i18n.forgetMissingKeys();

        String shotDir = System.getProperty("shot.dir");
        List<String> problems = new ArrayList<>();
        List<String> visited = new ArrayList<>();

        // One account per role rather than a list written by hand. The hand-written list was six names
        // covering six roles, and the five it left out are exactly the five whose screens nobody had
        // looked at: a role with no account cannot be shown to anybody, which is a defect in itself.
        List<String> usernames = new ArrayList<>();
        for (RoleCode role : RoleCode.values()) {
            ctx.getUserDao().findAll().stream()
                    .filter(candidate -> candidate.active() && candidate.roleCode() == role)
                    .min(java.util.Comparator.comparing(User::username))
                    .ifPresentOrElse(candidate -> usernames.add(candidate.username()),
                            () -> problems.add(role + " has no account in the demo workspace, so nobody"
                                    + " can open the screens it is given"));
        }

        for (String username : usernames) {
            User user = ctx.getUserDao().findByUsername(username).orElseThrow();
            ctx.getSession().login(user);

            AtomicReference<MainFrame> frameRef = new AtomicReference<>();
            SwingUtilities.invokeAndWait(() -> {
                MainFrame frame = new MainFrame(ctx, () -> { });
                frame.setSize(WIDTH, HEIGHT);
                frame.addNotify();
                frame.validate();
                frameRef.set(frame);
            });
            MainFrame frame = frameRef.get();
            try {
                // A screen that draws but has no way in is not reachable at all: the sidebar's groups are
                // written out by hand, so a module added to the registry and forgotten there is invisible to
                // everybody except a test that navigates by view key.
                Set<String> navKeys = new java.util.HashSet<>();
                collectNavKeys(frame.getContentPane(), navKeys);
                for (AppModule module : AppModule.values()) {
                    if (ctx.getSession().canAccessModule(module) && !navKeys.contains(module.navI18nKey())) {
                        problems.add(username + "/" + module.name().toLowerCase()
                                + " has no way into it from the sidebar");
                    }
                }
                for (AppModule module : AppModule.values()) {
                    if (!ctx.getSession().canAccessModule(module)) {
                        continue;
                    }
                    String label = username + "/" + module.name().toLowerCase();
                    AtomicReference<Double> ink = new AtomicReference<>(-1.0);
                    AtomicReference<String> actualView = new AtomicReference<>();
                    AtomicReference<Throwable> failure = new AtomicReference<>();
                    SwingUtilities.invokeAndWait(() -> {
                        try {
                            frame.navigateTo(module.viewKey());
                            actualView.set(frame.currentViewKey());
                        } catch (Throwable t) {
                            failure.set(t);
                        }
                    });
                    AsyncUiRunner.awaitPending();
                    SwingUtilities.invokeAndWait(() -> {
                        if (failure.get() != null) {
                            return;
                        }
                        try {
                            frame.validate();
                            BufferedImage image = paint(frame);
                            ink.set(inkFraction(image));
                            if (shotDir != null) {
                                ImageIO.write(image, "png", new File(shotDir, label.replace('/', '-') + ".png"));
                            }
                        } catch (Throwable t) {
                            failure.set(t);
                        }
                    });
                    visited.add(label);
                    if (failure.get() != null) {
                        problems.add(label + " threw " + failure.get());
                    } else if (!module.viewKey().equals(actualView.get())) {
                        problems.add(label + " did not activate view " + module.viewKey()
                                + " (current=" + actualView.get() + ")");
                    } else if (ink.get() < 0.02) {
                        problems.add(label + " drew almost nothing (" + ink.get() + ")");
                    }
                }
            } finally {
                AsyncUiRunner.awaitPending();
                SwingUtilities.invokeAndWait(frame::dispose);
            }
            ctx.getSession().logout();
        }

        assertTrue(visited.size() > 80, "Expected to walk most of the application: " + visited.size());
        // A missing translation key throws nothing: the header simply reads [role.FORKLIFT] and the build
        // stays green until somebody looks at that screen. Two of those survived several passes that way.
        assertTrue(i18n.missingKeys().isEmpty(),
                "Screens asked for translation keys the bundle does not have: " + i18n.missingKeys());
        if (!problems.isEmpty()) {
            fail("Screens that did not come up properly:\n" + String.join("\n", problems));
        }
    }

    @Test
    void adminDatabaseTransferKeepsSwingResponsiveAndRejectsAnOverlap() throws Exception {
        assumeFalse(GraphicsEnvironment.isHeadless(), "needs a display");
        I18nManager i18n = I18nManager.getInstance();
        i18n.loadBundledDefault();
        i18n.setLanguage("en");
        SwingUtilities.invokeAndWait(() -> ThemeManager.applyTheme(false));
        var ctx = new AppContext(new DatabaseManager(tempDir.resolve("admin.db")),
                new AppPreferences(tempDir.resolve("admin.properties")), i18n,
                step -> { }, AppContext.InitialData.AWAIT_SETUP);
        var frameRef = new AtomicReference<JFrame>();
        var verification = new CompletableFuture<Void>();
        var transferDone = new CompletableFuture<Void>();
        var recoveredFromFailure = new CompletableFuture<Void>();
        var overlap = new AtomicBoolean();
        var releaseTransfer = new CountDownLatch(1);
        String progressTitle = i18n.t("admin.db.restore_running");

        try {
            SwingUtilities.invokeLater(() -> {
                try {
                    var admin = new AdminView(ctx);
                    var frame = new JFrame();
                    frameRef.set(frame);
                    frame.setContentPane(admin);
                    frame.setSize(760, 600);
                    frame.setVisible(true);
                    JButton backupButton = transferButton(admin, "backupDbBtn");
                    JButton restoreButton = transferButton(admin, "restoreDbBtn");
                    admin.runDatabaseTransfer(progressTitle, () -> {
                        assertFalse(SwingUtilities.isEventDispatchThread(), "Database work must leave the EDT");
                        SwingUtilities.invokeLater(() -> {
                            try {
                                assertFalse(backupButton.isEnabled());
                                assertFalse(restoreButton.isEnabled());
                                var progress = (JDialog) frame.getOwnedWindows()[0];
                                assertTrue(progress.isShowing());
                                assertEquals(Dialog.ModalityType.APPLICATION_MODAL, progress.getModalityType());
                                assertEquals(WindowConstants.DO_NOTHING_ON_CLOSE, progress.getDefaultCloseOperation());
                                admin.runDatabaseTransfer(progressTitle, () -> {
                                    overlap.set(true);
                                    return null;
                                }, result -> { }, verification::completeExceptionally);
                                assertFalse(overlap.get());
                                String shotDir = System.getProperty("shot.dir");
                                if (shotDir != null) {
                                    BufferedImage image = new BufferedImage(progress.getWidth(),
                                            progress.getHeight(), BufferedImage.TYPE_INT_RGB);
                                    var graphics = image.createGraphics();
                                    progress.printAll(graphics);
                                    graphics.dispose();
                                    ImageIO.write(image, "png", Path.of(shotDir, "admin-restore-progress.png").toFile());
                                }
                                verification.complete(null);
                            } catch (Throwable failure) {
                                verification.completeExceptionally(failure);
                            } finally {
                                releaseTransfer.countDown();
                            }
                        });
                        assertTrue(releaseTransfer.await(10, TimeUnit.SECONDS), "Swing stopped processing events");
                        return null;
                    }, result -> {
                        try {
                            assertTrue(backupButton.isEnabled());
                            assertTrue(restoreButton.isEnabled());
                            transferDone.complete(null);
                        } catch (Throwable failure) {
                            transferDone.completeExceptionally(failure);
                        }
                    }, transferDone::completeExceptionally);
                    var forcedFailure = new IOException("disposable restore failure");
                    admin.runDatabaseTransfer(progressTitle, () -> {
                        throw forcedFailure;
                    }, result -> recoveredFromFailure.completeExceptionally(new AssertionError("Unexpected successful restore")),
                            failure -> {
                                try {
                                    assertEquals(forcedFailure, failure);
                                    assertTrue(backupButton.isEnabled());
                                    assertTrue(restoreButton.isEnabled());
                                    recoveredFromFailure.complete(null);
                                } catch (Throwable assertion) {
                                    recoveredFromFailure.completeExceptionally(assertion);
                                }
                            });
                } catch (Throwable failure) {
                    transferDone.completeExceptionally(failure);
                }
            });
            transferDone.get(20, TimeUnit.SECONDS);
            verification.get(2, TimeUnit.SECONDS);
            recoveredFromFailure.get(5, TimeUnit.SECONDS);
        } finally {
            releaseTransfer.countDown();
            SwingUtilities.invokeAndWait(() -> {
                if (frameRef.get() != null) frameRef.get().dispose();
            });
        }
    }

    private static JButton transferButton(AdminView admin, String fieldName) throws ReflectiveOperationException {
        var field = AdminView.class.getDeclaredField(fieldName);
        field.setAccessible(true);
        return (JButton) field.get(admin);
    }

    @Test
    void aSigningNotificationOpensTheExactSheetAndLetsTheIncomingSupervisorSign() throws Exception {
        assumeFalse(GraphicsEnvironment.isHeadless(), "needs a display");
        var i18n = I18nManager.getInstance();
        i18n.loadBundledDefault();
        i18n.setLanguage("en");
        SwingUtilities.invokeAndWait(() -> ThemeManager.applyTheme(false));
        var ctx = new AppContext(new DatabaseManager(tempDir.resolve("signing.db")),
                new AppPreferences(tempDir.resolve("signing.properties")), i18n);
        var author = ctx.getUserDao().findByUsername("manager").orElseThrow();
        var incoming = ctx.getUserDao().findByUsername("shiftlead").orElseThrow();
        ctx.getSession().login(author);
        var handovers = ctx.getShiftHandoverService();
        var day = hu.due.rewear.util.BusinessClock.today().minusDays(80);
        var morning = hu.due.rewear.model.RotaShift.ShiftCode.MORNING;
        long older = handovers.submit(new hu.due.rewear.service.ShiftHandoverService.NewHandover(
                day, morning, "Ready", "Full crew", "Clear", "Inspect batch 29", List.of()));
        handovers.submit(new hu.due.rewear.service.ShiftHandoverService.NewHandover(
                day.plusDays(1), morning, "Ready", "Full crew", "Clear", "Inspect batch 30", List.of()));

        ctx.getSession().login(incoming);
        var alert = ctx.getNotificationService().listForUser(incoming.id(), 150).stream()
                .filter(n -> hu.due.rewear.service.ShiftHandoverService.targetFor(older).equals(n.targetView()))
                .findFirst().orElseThrow();
        var frameRef = new AtomicReference<MainFrame>();
        try {
            SwingUtilities.invokeAndWait(() -> {
                var frame = new MainFrame(ctx, () -> { });
                frame.setSize(WIDTH, HEIGHT);
                frame.addNotify();
                frameRef.set(frame);
                frame.navigateTo(alert.targetView());
            });
            AsyncUiRunner.awaitPending();
            SwingUtilities.invokeAndWait(() -> {
                var frame = frameRef.get();
                assertFalse(handovers.findById(older).orElseThrow().acknowledged(), "Opening the alert does not sign");
                JButton sign = findSignButton(frame.getContentPane(), i18n.t("handover.pick_up"));
                assertTrue(sign != null && sign.isEnabled());
                sign.doClick();
                assertEquals(incoming.id(), handovers.findById(older).orElseThrow().acknowledgedBy());
            });
            AsyncUiRunner.awaitPending();
            SwingUtilities.invokeAndWait(() -> {
                var frame = frameRef.get();
                try {
                    JButton sign = findSignButton(frame.getContentPane(), i18n.t("handover.pick_up"));
                    assertTrue(sign != null && !sign.isEnabled(), "Signed sheet must disable the sign button after async refresh");
                    if (System.getProperty("shot.dir") != null) {
                        ImageIO.write(paint(frame), "png",
                                Path.of(System.getProperty("shot.dir"), "shift-handover-signed.png").toFile());
                    }
                } catch (IOException ex) {
                    throw new java.io.UncheckedIOException(ex);
                }
            });
        } finally {
            AsyncUiRunner.awaitPending();
            if (frameRef.get() != null) {
                SwingUtilities.invokeAndWait(() -> frameRef.get().dispose());
            }
        }
    }

    private static JButton findSignButton(java.awt.Container root, String text) {
        for (var child : root.getComponents()) {
            if (child instanceof JButton button && text.equals(button.getText())) return button;
            if (child instanceof java.awt.Container nested) {
                JButton found = findSignButton(nested, text);
                if (found != null) return found;
            }
        }
        return null;
    }

    @Test
    void stationTransferControlsAreDrawnInBothLanguages() throws Exception {
        assumeFalse(GraphicsEnvironment.isHeadless(), "needs a display");
        I18nManager i18n = I18nManager.getInstance();
        i18n.loadBundledDefault();
        SwingUtilities.invokeAndWait(() -> ThemeManager.applyTheme(false));
        var ctx = new AppContext(new DatabaseManager(tempDir.resolve("station.db")),
                new AppPreferences(tempDir.resolve("station.properties")), i18n);
        ctx.getSession().login(ctx.getUserDao().findByUsername("prodlead").orElseThrow());
        var site = java.util.UUID.randomUUID();
        var station = new hu.due.rewear.service.LocalPutawayExchange.Station(site, java.util.UUID.randomUUID());
        ctx.getLocalPutawayExchange().enrol(station);
        var peerKey = java.security.KeyPairGenerator.getInstance("Ed25519").generateKeyPair().getPublic();
        ctx.getPutawayTransfer().trust(site + ":" + java.util.UUID.randomUUID() + ":"
                + java.util.Base64.getEncoder().encodeToString(peerKey.getEncoded()));

        for (String language : List.of("en", "hu")) {
            i18n.setLanguage(language);
            SwingUtilities.invokeAndWait(() -> {
                var panel = new PutawayTransferPanel(ctx);
                var dialog = new javax.swing.JDialog();
                dialog.setContentPane(panel);
                dialog.pack();
                dialog.addNotify();
                dialog.validate();
                try {
                    var export = findSignButton(panel, i18n.t("transport.transfer.export"));
                    assertTrue(export != null && export.isEnabled());
                    var image = new BufferedImage(panel.getWidth(), panel.getHeight(), BufferedImage.TYPE_INT_RGB);
                    var graphics = image.createGraphics();
                    try {
                        panel.paint(graphics);
                    } finally {
                        graphics.dispose();
                    }
                    assertTrue(inkFraction(image) > 0.02);
                    if (System.getProperty("shot.dir") != null) {
                        ImageIO.write(image, "png", Path.of(System.getProperty("shot.dir"),
                                "station-transfer-" + language + ".png").toFile());
                    }
                } catch (IOException ex) {
                    throw new java.io.UncheckedIOException(ex);
                } finally {
                    dialog.dispose();
                }
            });
        }
        i18n.setLanguage("en");
    }

    @Test
    void putawayReviewShowsBothOptionsAndRetainsReadOnlyHistoryInBothLanguages() throws Exception {
        assumeFalse(GraphicsEnvironment.isHeadless(), "needs a display");
        var i18n = I18nManager.getInstance();
        i18n.loadBundledDefault();
        SwingUtilities.invokeAndWait(() -> ThemeManager.applyTheme(false));
        var ctx = new AppContext(new DatabaseManager(tempDir.resolve("held.db")),
                new AppPreferences(tempDir.resolve("held.properties")), i18n);
        var reviewer = ctx.getUserDao().findByUsername("prodlead").orElseThrow();
        ctx.getSession().login(reviewer);
        var exchange = ctx.getLocalPutawayExchange();
        var site = java.util.UUID.randomUUID();
        exchange.enrol(new LocalPutawayExchange.Station(site, java.util.UUID.randomUUID()));
        var source = new LocalPutawayExchange.Station(site, java.util.UUID.randomUUID());
        var station = ctx.getLocationDao().findByType(LocationType.OPERATOR_STATION, true).get(0);
        var shelves = ctx.getLocationDao().findByType(LocationType.STORAGE, true);
        var dictionary = ctx.getDictionaryDao();
        var item = ctx.getInventoryService().createPackages(dictionary.findTargetGroups(true).get(0),
                dictionary.findGarmentTypes(true).get(0), dictionary.findQualityGrades(true).get(0),
                dictionary.findPackageTypes(true).get(0), station, java.math.BigDecimal.TEN, 1, null, null,
                reviewer.id()).get(0);
        exchange.putaway(item.qrCode(), shelves.get(0).code());
        var incoming = new LocalPutawayExchange.Move(source, java.util.UUID.randomUUID(), item.qrCode(), station.code(),
                shelves.get(1).code(), "driver", 1, BusinessClock.clock().instant().truncatedTo(java.time.temporal.ChronoUnit.SECONDS));
        assertEquals(LocalPutawayExchange.Outcome.HELD, exchange.receive(source.stationId(), incoming).outcome());

        for (boolean open : List.of(true, false)) {
            for (String language : List.of("en", "hu")) {
                i18n.setLanguage(language);
                SwingUtilities.invokeAndWait(() -> drawPutawayReview(exchange, i18n, open, language));
            }
            if (open) exchange.resolve(exchange.previewReview(exchange.reviews().get(0).id()),
                    LocalPutawayExchange.Decision.KEEP_LOCAL, "Verified the local shelf.");
        }
        i18n.setLanguage("en");
    }

    private static void drawPutawayReview(LocalPutawayExchange exchange, I18nManager i18n, boolean open, String language) {
        var panel = new PutawayReviewPanel(exchange, i18n);
        var dialog = new JDialog();
        dialog.setContentPane(panel);
        dialog.pack();
        dialog.addNotify();
        dialog.validate();
        try {
            var keep = findSignButton(panel, i18n.t("transport.review.keep"));
            var useIncoming = findSignButton(panel, i18n.t("transport.review.use"));
            assertTrue(keep != null && useIncoming != null);
            assertEquals(open, keep.isEnabled());
            assertEquals(open, useIncoming.isEnabled());
            var image = new BufferedImage(panel.getWidth(), panel.getHeight(), BufferedImage.TYPE_INT_RGB);
            var graphics = image.createGraphics();
            try {
                panel.paint(graphics);
            } finally {
                graphics.dispose();
            }
            assertTrue(inkFraction(image) > 0.02);
            if (System.getProperty("shot.dir") != null) {
                String state = open ? "pending" : "resolved";
                ImageIO.write(image, "png", Path.of(System.getProperty("shot.dir"),
                        "putaway-review-" + state + "-" + language + ".png").toFile());
            }
        } catch (IOException ex) {
            throw new java.io.UncheckedIOException(ex);
        } finally {
            dialog.dispose();
        }
    }

    @Test
    void theFirstRunSetupScreenIsDrawnInBothLanguages() throws Exception {
        assumeFalse(GraphicsEnvironment.isHeadless(), "needs a display");
        I18nManager i18n = I18nManager.getInstance();
        i18n.loadBundledDefault();
        SwingUtilities.invokeAndWait(() -> ThemeManager.applyTheme(false));
        AppContext ctx = new AppContext(new DatabaseManager(tempDir.resolve("fresh.db")),
                new AppPreferences(tempDir.resolve("fresh.properties")), i18n,
                step -> { }, AppContext.InitialData.AWAIT_SETUP);
        String shotDir = System.getProperty("shot.dir");

        for (String language : List.of("en", "hu")) {
            i18n.setLanguage(language);
            AtomicReference<Double> ink = new AtomicReference<>(-1.0);
            SwingUtilities.invokeAndWait(() -> {
                SetupWizardDialog dialog = new SetupWizardDialog(ctx);
                try {
                    dialog.addNotify();
                    dialog.validate();
                    BufferedImage image = new BufferedImage(dialog.getWidth(), dialog.getHeight(),
                            BufferedImage.TYPE_INT_RGB);
                    var g = image.createGraphics();
                    try {
                        dialog.getContentPane().paint(g);
                    } finally {
                        g.dispose();
                    }
                    ink.set(inkFraction(image));
                    if (shotDir != null) {
                        ImageIO.write(image, "png", new File(shotDir, "setup-" + language + ".png"));
                    }
                } catch (IOException e) {
                    throw new IllegalStateException(e);
                } finally {
                    dialog.dispose();
                }
            });
            assertTrue(ink.get() > 0.02, "The setup screen should be drawn (" + language + "): " + ink.get());
        }
        i18n.setLanguage("en");
    }
}
