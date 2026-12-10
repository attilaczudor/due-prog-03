package hu.due.rewear.ui;

import javax.swing.JComponent;

/**
 * Contract for modular workspace screens hosted inside {@link MainFrame}.
 */
public interface NavigableView {

    String getViewKey();

    String getTitleI18nKey();

    JComponent getComponent();

    default JComponent getHeaderActions() {
        return null;
    }

    default void refreshData() {
        // Optional hook called when the user navigates to this view.
    }

    /** Silent periodic refresh hook called by {@link MainFrame}'s auto-refresh timer. */
    default void refreshDataInBackground() {
        refreshData();
    }

    void applyTranslations();

    default void applyTheme() {
        // Optional hook called when Light/Dark Brutalist theme toggles.
    }
}
