package hu.due.rewear.ui;

import hu.due.rewear.config.AppContext;
import hu.due.rewear.i18n.I18nManager;
import hu.due.rewear.service.IdleTimer;

import javax.swing.JButton;
import javax.swing.JDialog;
import javax.swing.JFrame;
import javax.swing.JLabel;
import javax.swing.JPanel;
import javax.swing.JPasswordField;
import javax.swing.MenuSelectionManager;
import javax.swing.RootPaneContainer;
import javax.swing.Timer;
import javax.swing.WindowConstants;
import java.awt.AWTEvent;
import java.awt.BorderLayout;
import java.awt.Component;
import java.awt.Dialog;
import java.awt.FlowLayout;
import java.awt.GridBagConstraints;
import java.awt.GridBagLayout;
import java.awt.Insets;
import java.awt.Toolkit;
import java.awt.Window;
import java.awt.event.AWTEventListener;
import java.awt.event.InputEvent;
import java.awt.event.KeyEvent;
import java.awt.event.MouseEvent;
import java.util.ArrayList;
import java.util.List;

/**
 * Locks the signed-in application after a period without input. Open windows and dialogs are covered, not
 * closed, so half-typed work is still there after the password; signing out instead discards it.
 */
final class ScreenLock implements AutoCloseable {

    private final JFrame frame;
    private final AppContext ctx;
    private final Runnable signOut;
    private final IdleTimer idle = new IdleTimer(System::currentTimeMillis, IdleTimer.STATION_LIMIT);
    private final AWTEventListener listener = this::onEvent;
    private final Timer poll = new Timer(1000, e -> {
        if (idle.expired()) {
            lock();
        }
    });
    private boolean locked;
    private boolean closed;

    ScreenLock(JFrame frame, AppContext ctx, Runnable signOut) {
        this.frame = frame;
        this.ctx = ctx;
        this.signOut = signOut;
        Toolkit.getDefaultToolkit().addAWTEventListener(listener, AWTEvent.KEY_EVENT_MASK
                | AWTEvent.MOUSE_EVENT_MASK | AWTEvent.MOUSE_MOTION_EVENT_MASK | AWTEvent.MOUSE_WHEEL_EVENT_MASK);
        poll.start();
    }

    @Override
    public void close() {
        closed = true;
        poll.stop();
        Toolkit.getDefaultToolkit().removeAWTEventListener(listener);
    }

    private void onEvent(AWTEvent event) {
        // Entering and leaving a component happens when the screen changes under a still mouse.
        int id = event.getID();
        if (id == MouseEvent.MOUSE_ENTERED || id == MouseEvent.MOUSE_EXITED || id == KeyEvent.KEY_TYPED) {
            return;
        }
        if (!locked && !idle.input()) {
            if (event instanceof InputEvent input) {
                input.consume();
            }
            lock();
        }
    }

    private void lock() {
        if (locked || closed || !ctx.getSession().isAuthenticated()) {
            return;
        }
        locked = true;
        MenuSelectionManager.defaultManager().clearSelectedPath();
        List<Runnable> uncover = new ArrayList<>();
        Window top = frame;
        for (Window window : Window.getWindows()) {
            if (window.isShowing() && window instanceof RootPaneContainer container) {
                uncover.add(cover(container));
                if (window instanceof Dialog dialog && dialog.isModal() && depth(window) >= depth(top)) {
                    top = window;
                }
            }
        }
        I18nManager i18n = ctx.getI18n();
        JDialog dialog = new JDialog(top, i18n.t("lock.title"), Dialog.ModalityType.APPLICATION_MODAL);
        dialog.setDefaultCloseOperation(WindowConstants.DO_NOTHING_ON_CLOSE);
        JPasswordField password = new JPasswordField(22);
        JLabel error = new JLabel(" ");
        JButton unlock = new JButton(i18n.t("lock.unlock"));
        JButton leave = new JButton(i18n.t("lock.sign_out"));
        boolean[] signingOut = {false};
        unlock.addActionListener(e -> {
            if (ctx.getAuthService().unlock(password.getPassword())) {
                dialog.dispose();
            } else {
                password.setText("");
                error.setText(i18n.t("lock.wrong_password"));
            }
        });
        leave.addActionListener(e -> {
            signingOut[0] = true;
            dialog.dispose();
        });
        dialog.setContentPane(panel(i18n,
                ctx.getSession().requireCurrentUser().fullName(), password, error, unlock, leave));
        dialog.getRootPane().setDefaultButton(unlock);
        dialog.pack();
        dialog.setLocationRelativeTo(frame);
        dialog.setVisible(true);
        // Reached once the dialog is gone.
        if (signingOut[0]) {
            signOut.run();
            return;
        }
        uncover.forEach(Runnable::run);
        idle.restart();
        locked = false;
    }

    static JPanel panel(I18nManager i18n, String name, JPasswordField password, JLabel error,
                        JButton unlock, JButton leave) {
        BrutalistStyle.stylePrimaryButton(unlock);
        BrutalistStyle.styleSecondaryButtons(leave);
        JPanel form = new JPanel(new GridBagLayout());
        GridBagConstraints gbc = new GridBagConstraints();
        gbc.insets = new Insets(4, 4, 4, 4);
        gbc.fill = GridBagConstraints.HORIZONTAL;
        BrutalistStyle.addFormRow(form, gbc, 0, i18n.t("lock.password"), password);
        JPanel buttons = new JPanel(new FlowLayout(FlowLayout.RIGHT, 8, 0));
        buttons.add(leave);
        buttons.add(unlock);
        JPanel south = new JPanel(new BorderLayout(0, 8));
        south.add(error, BorderLayout.NORTH);
        south.add(buttons, BorderLayout.SOUTH);
        JPanel panel = new JPanel(new BorderLayout(0, 10));
        panel.setBorder(javax.swing.BorderFactory.createEmptyBorder(16, 16, 16, 16));
        panel.add(new JLabel(i18n.t("lock.message", name)), BorderLayout.NORTH);
        panel.add(form, BorderLayout.CENTER);
        panel.add(south, BorderLayout.SOUTH);
        return panel;
    }

    /** Puts a blank sheet over a window; the returned action takes it off again. */
    private static Runnable cover(RootPaneContainer window) {
        Component previous = window.getRootPane().getGlassPane();
        boolean wasVisible = previous.isVisible();
        JPanel sheet = new JPanel();
        sheet.setOpaque(true);
        window.getRootPane().setGlassPane(sheet);
        sheet.setVisible(true);
        return () -> {
            sheet.setVisible(false);
            window.getRootPane().setGlassPane(previous);
            previous.setVisible(wasVisible);
        };
    }

    private static int depth(Window window) {
        int depth = 0;
        for (Window owner = window.getOwner(); owner != null; owner = owner.getOwner()) {
            depth++;
        }
        return depth;
    }
}
