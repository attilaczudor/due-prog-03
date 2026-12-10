package hu.due.rewear.ui;

import hu.due.rewear.config.AppContext;
import hu.due.rewear.config.AppPreferences;
import hu.due.rewear.config.DatabaseManager;
import hu.due.rewear.i18n.I18nManager;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import javax.swing.JLabel;
import javax.swing.JTable;
import javax.swing.JTextArea;
import javax.swing.SwingUtilities;
import javax.swing.plaf.basic.BasicHTML;
import java.awt.Component;
import java.awt.Container;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertAll;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class EmailViewTest {
    @TempDir
    Path tempDir;

    @Test
    void displaysSubjectAndAddressAsLiteralTextInTheMailboxAndReader() throws Exception {
        var ctx = new AppContext(new DatabaseManager(tempDir.resolve("mail-view.db")),
                new AppPreferences(tempDir.resolve("prefs.properties")), new I18nManager());
        var user = ctx.getUserDao().findByUsername("manager").orElseThrow();
        ctx.getSession().login(user);
        String address = "<html><b>Supplier & Co</b> <supplier@example.test>";
        String subject = "<html><b>Plain subject & details</b>";
        ctx.getEmailService().simulateIncomingExternalEmail(user, address, subject, "Message body");

        var viewRef = new AtomicReference<EmailView>();
        SwingUtilities.invokeAndWait(() -> {
            var view = new EmailView(ctx);
            viewRef.set(view);
            view.refreshData();
        });
        AsyncUiRunner.awaitPending();
        SwingUtilities.invokeAndWait(() -> {
            var view = viewRef.get();
            var components = componentsIn(view);
            var table = components.stream().filter(JTable.class::isInstance)
                    .map(JTable.class::cast).findFirst().orElseThrow();
            int row = -1;
            for (int index = 0; index < table.getRowCount(); index++) {
                if (subject.equals(table.getValueAt(index, 2))) {
                    row = index;
                    break;
                }
            }
            assertTrue(row >= 0);
            table.setRowSelectionInterval(row, row);
            int selected = row;
            var subjectLabel = components.stream().filter(JLabel.class::isInstance).map(JLabel.class::cast)
                    .filter(label -> subject.equals(label.getText())).findFirst().orElseThrow();
            assertAll(
                    () -> assertNull(subjectLabel.getClientProperty(BasicHTML.propertyKey)),
                    () -> assertPlainCell(table, selected, 1, address),
                    () -> assertPlainCell(table, selected, 2, subject),
                    () -> assertTrue(components.stream().filter(JTextArea.class::isInstance).map(JTextArea.class::cast)
                            .anyMatch(area -> area.getText().contains(address))));
        });
    }

    private static void assertPlainCell(JTable table, int row, int column, String expected) {
        var cell = (JLabel) table.prepareRenderer(table.getCellRenderer(row, column), row, column);
        assertEquals(expected, cell.getText());
        assertNull(cell.getClientProperty(BasicHTML.propertyKey));
    }

    private static List<Component> componentsIn(Component root) {
        var components = new ArrayList<Component>();
        components.add(root);
        if (root instanceof Container container) {
            for (Component child : container.getComponents()) {
                components.addAll(componentsIn(child));
            }
        }
        return components;
    }
}
