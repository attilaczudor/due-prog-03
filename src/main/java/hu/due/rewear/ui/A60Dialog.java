package hu.due.rewear.ui;

import hu.due.rewear.config.AppContext;
import hu.due.rewear.i18n.I18nManager;
import hu.due.rewear.model.CurrencyDef;
import hu.due.rewear.service.A60Service;
import hu.due.rewear.util.BusinessClock;

import javax.swing.BorderFactory;
import javax.swing.JButton;
import javax.swing.JComboBox;
import javax.swing.JDialog;
import javax.swing.JFileChooser;
import javax.swing.JLabel;
import javax.swing.JOptionPane;
import javax.swing.JPanel;
import javax.swing.JScrollPane;
import javax.swing.JTable;
import javax.swing.JTextArea;
import javax.swing.filechooser.FileNameExtensionFilter;
import javax.swing.table.DefaultTableModel;
import java.awt.BorderLayout;
import java.awt.FlowLayout;
import java.awt.Window;
import java.io.File;
import java.math.BigDecimal;
import java.nio.file.Path;
import java.time.YearMonth;
import java.util.Locale;

/** One month's tax-free EU sales by buyer, with the document-level detail as a CSV file. */
final class A60Dialog extends JDialog {

    private static final int MONTHS_OFFERED = 24;

    private final AppContext ctx;
    private final JComboBox<YearMonth> month = new JComboBox<>();
    private final DefaultTableModel model = BrutalistStyle.nonEditableTableModel();
    private final JTable table = new JTable(model);
    private final JLabel total = new JLabel();
    private final JButton export = new JButton();
    private A60Service.Report report;

    static void open(Window owner, AppContext ctx) {
        A60Dialog dialog = new A60Dialog(owner, ctx);
        dialog.setVisible(true);
    }

    A60Dialog(Window owner, AppContext ctx) {
        super(owner, ctx.getI18n().t("a60.title"), ModalityType.APPLICATION_MODAL);
        this.ctx = ctx;
        I18nManager i18n = ctx.getI18n();
        setDefaultCloseOperation(DISPOSE_ON_CLOSE);

        YearMonth current = YearMonth.from(BusinessClock.today());
        for (int back = 0; back < MONTHS_OFFERED; back++) {
            month.addItem(current.minusMonths(back));
        }
        // The statement is filed for the month that has just ended.
        month.setSelectedItem(current.minusMonths(1));

        JPanel top = new JPanel(new FlowLayout(FlowLayout.LEFT, 8, 4));
        top.add(new JLabel(i18n.t("a60.month")));
        top.add(month);

        model.setColumnIdentifiers(new Object[]{
                i18n.t("a60.vat_number").toUpperCase(Locale.ROOT),
                i18n.t("a60.partner").toUpperCase(Locale.ROOT),
                i18n.t("a60.documents").toUpperCase(Locale.ROOT),
                i18n.t("a60.forints").toUpperCase(Locale.ROOT),
                i18n.t("a60.check").toUpperCase(Locale.ROOT)
        });
        BrutalistStyle.styleTable(table);
        int[] widths = {150, 240, 90, 130, 200};
        for (int column = 0; column < widths.length; column++) {
            table.getColumnModel().getColumn(column).setPreferredWidth(widths[column]);
        }

        JTextArea note = new JTextArea(i18n.t("a60.note"), 3, 60);
        note.setLineWrap(true);
        note.setWrapStyleWord(true);
        note.setEditable(false);
        note.setFocusable(false);
        note.setOpaque(false);

        export.setText(i18n.t("common.export.csv").toUpperCase(Locale.ROOT));
        BrutalistStyle.stylePrimaryButton(export);
        JButton close = new JButton(i18n.t("common.close"));
        BrutalistStyle.styleSecondaryButtons(close);

        JPanel buttons = new JPanel(new FlowLayout(FlowLayout.RIGHT, 8, 0));
        buttons.add(export);
        buttons.add(close);
        JPanel totals = new JPanel(new BorderLayout());
        totals.add(total, BorderLayout.WEST);
        totals.add(buttons, BorderLayout.EAST);
        JPanel bottom = new JPanel(new BorderLayout(0, 8));
        bottom.add(note, BorderLayout.CENTER);
        bottom.add(totals, BorderLayout.SOUTH);

        JPanel content = new JPanel(new BorderLayout(0, 10));
        content.setBorder(BorderFactory.createEmptyBorder(14, 16, 14, 16));
        content.add(top, BorderLayout.NORTH);
        content.add(new JScrollPane(table), BorderLayout.CENTER);
        content.add(bottom, BorderLayout.SOUTH);
        setContentPane(content);

        month.addActionListener(e -> load());
        export.addActionListener(e -> exportCsv());
        close.addActionListener(e -> dispose());
        load();
        setSize(860, 480);
        setLocationRelativeTo(owner);
    }

    private void load() {
        I18nManager i18n = ctx.getI18n();
        report = ctx.getA60Service().report((YearMonth) month.getSelectedItem());
        model.setRowCount(0);
        for (A60Service.Buyer buyer : report.buyers()) {
            model.addRow(new Object[]{
                    buyer.vatNumber().isEmpty() ? i18n.t("a60.no_number") : buyer.vatNumber(),
                    buyer.partnerName(),
                    buyer.documents(),
                    forints(buyer.forints()),
                    ctx.getCsvExportService().describe(buyer.check())
            });
        }
        total.setText(report.entries().isEmpty()
                ? i18n.t("a60.empty")
                : i18n.t("a60.total", forints(report.forints())));
        export.setEnabled(!report.entries().isEmpty());
    }

    private static String forints(BigDecimal value) {
        // Grouped like every other amount on screen; the CSV keeps the exact figure.
        return CurrencyDef.formatNumeric(value, 0);
    }

    private void exportCsv() {
        I18nManager i18n = ctx.getI18n();
        JFileChooser chooser = new JFileChooser();
        chooser.setDialogTitle(i18n.t("common.export.csv"));
        chooser.setFileFilter(new FileNameExtensionFilter(i18n.t("file.filter.csv"), "csv"));
        chooser.setSelectedFile(new File("rewear-a60-" + report.month() + ".csv"));
        if (chooser.showSaveDialog(this) != JFileChooser.APPROVE_OPTION) {
            return;
        }
        File file = chooser.getSelectedFile();
        Path target = file.getName().toLowerCase(Locale.ROOT).endsWith(".csv")
                ? file.toPath() : Path.of(file.getAbsolutePath() + ".csv");
        A60Service.Report shown = report;
        AsyncUiRunner.run(this,
                () -> {
                    ctx.getCsvExportService().exportA60(shown, target);
                    return target;
                },
                saved -> JOptionPane.showMessageDialog(this, i18n.t("print.exported", saved.toAbsolutePath()),
                        i18n.t("common.success"), JOptionPane.INFORMATION_MESSAGE),
                ex -> UiErrors.show(this, ex, i18n));
    }
}
