package hu.due.rewear.ui;

import hu.due.rewear.config.AppContext;
import hu.due.rewear.i18n.I18nManager;
import hu.due.rewear.model.CollectionRun;
import hu.due.rewear.model.CollectionStop;
import hu.due.rewear.model.RunPayment;
import hu.due.rewear.model.RunState;
import hu.due.rewear.model.StopOutcome;
import hu.due.rewear.service.CollectionService;
import hu.due.rewear.util.FormatUtil;

import javax.swing.BorderFactory;
import javax.swing.BoxLayout;
import javax.swing.JButton;
import javax.swing.JComboBox;
import javax.swing.JDialog;
import javax.swing.JLabel;
import javax.swing.JOptionPane;
import javax.swing.JPanel;
import javax.swing.JScrollPane;
import javax.swing.JTable;
import javax.swing.JTextField;
import javax.swing.ListSelectionModel;
import javax.swing.table.DefaultTableModel;
import java.awt.BorderLayout;
import java.awt.Dimension;
import java.awt.FlowLayout;
import java.awt.GridBagConstraints;
import java.awt.GridBagLayout;
import java.awt.Insets;
import java.awt.Window;
import java.math.BigDecimal;
import java.time.format.DateTimeFormatter;
import java.util.List;
import java.util.Locale;

/** One collection run: its stops, the money paid on it, and the actions its state allows. */
final class RunDetailDialog extends JDialog {

    private record OutcomeOption(StopOutcome outcome, String label) {
        @Override public String toString() { return label; }
    }

    private static final DateTimeFormatter TIME = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm");

    private final AppContext ctx;
    private final I18nManager i18n;
    private final boolean manages;
    private final long runId;

    private final JLabel header = new JLabel();
    private final DefaultTableModel stopModel = BrutalistStyle.nonEditableTableModel();
    private final JTable stopTable = new JTable(stopModel);
    private final DefaultTableModel payModel = BrutalistStyle.nonEditableTableModel();
    private final JTable payTable = new JTable(payModel);
    private final JPanel actions = new JPanel(new WrapLayout(FlowLayout.LEFT, 8, 4));

    private CollectionService.RunDetail detail;

    static void showDialog(Window owner, AppContext ctx, long runId) {
        RunDetailDialog dialog = new RunDetailDialog(owner, ctx, runId);
        dialog.setVisible(true);
    }

    private RunDetailDialog(Window owner, AppContext ctx, long runId) {
        super(owner, ModalityType.APPLICATION_MODAL);
        this.ctx = ctx;
        this.i18n = ctx.getI18n();
        this.manages = ctx.getCollectionService().mayManage();
        this.runId = runId;
        setDefaultCloseOperation(DISPOSE_ON_CLOSE);

        JPanel content = new JPanel(new BorderLayout(0, 8));
        content.setBorder(BorderFactory.createEmptyBorder(14, 16, 14, 16));
        header.setBorder(BorderFactory.createEmptyBorder(0, 0, 6, 0));
        content.add(header, BorderLayout.NORTH);

        stopTable.setSelectionMode(ListSelectionModel.SINGLE_SELECTION);
        payTable.setSelectionMode(ListSelectionModel.SINGLE_SELECTION);
        JPanel tables = new JPanel();
        tables.setLayout(new BoxLayout(tables, BoxLayout.Y_AXIS));
        JScrollPane stops = new JScrollPane(stopTable);
        stops.setPreferredSize(new Dimension(760, 280));
        JScrollPane pays = new JScrollPane(payTable);
        pays.setPreferredSize(new Dimension(760, 120));
        JLabel paysTitle = new JLabel(i18n.t("run.payments").toUpperCase(Locale.ROOT));
        paysTitle.setBorder(BorderFactory.createEmptyBorder(8, 0, 2, 0));
        tables.add(stops);
        tables.add(paysTitle);
        tables.add(pays);
        content.add(tables, BorderLayout.CENTER);
        content.add(actions, BorderLayout.SOUTH);

        setContentPane(content);
        load();
        pack();
        setLocationRelativeTo(owner);
    }

    private void load() {
        detail = ctx.getCollectionService().runDetail(runId);
        CollectionRun run = detail.run();
        header.setText("<html><b>" + run.day() + "</b> — " + FormatUtil.safe(run.driverName())
                + " · " + FormatUtil.safe(run.vanPlate()) + " · "
                + i18n.t("run.state." + run.state().name()) + timeSuffix(run) + "</html>");

        stopModel.setColumnIdentifiers(new Object[]{
                "#", i18n.t("collection.code").toUpperCase(Locale.ROOT),
                i18n.t("collection.address").toUpperCase(Locale.ROOT),
                i18n.t("runsheet.outcome").toUpperCase(Locale.ROOT),
                i18n.t("runsheet.bags").toUpperCase(Locale.ROOT),
                i18n.t("collection.note").toUpperCase(Locale.ROOT)});
        stopModel.setRowCount(0);
        for (CollectionStop stop : detail.stops()) {
            stopModel.addRow(new Object[]{
                    stop.order(), stop.containerCode(), stop.address(),
                    stop.outcome() == null ? "—" : i18n.t("stop.outcome." + stop.outcome().name()),
                    stop.bags() == null ? "" : stop.bags(),
                    FormatUtil.safe(stop.note())});
        }

        payModel.setColumnIdentifiers(new Object[]{
                i18n.t("collection.code").toUpperCase(Locale.ROOT),
                i18n.t("payment.amount").toUpperCase(Locale.ROOT),
                i18n.t("payment.paid_to").toUpperCase(Locale.ROOT),
                i18n.t("payment.receipt").toUpperCase(Locale.ROOT),
                i18n.t("common.time").toUpperCase(Locale.ROOT)});
        payModel.setRowCount(0);
        for (RunPayment payment : detail.payments()) {
            payModel.addRow(new Object[]{
                    payment.containerCode(),
                    payment.amount().toPlainString() + " " + payment.currency(),
                    payment.paidTo(), FormatUtil.safe(payment.receiptNumber()),
                    TIME.format(payment.createdAt())});
        }
        BrutalistStyle.styleTable(stopTable);
        BrutalistStyle.styleTable(payTable);
        buildActions(run.state());
    }

    private String timeSuffix(CollectionRun run) {
        StringBuilder sb = new StringBuilder();
        if (run.departedAt() != null) {
            sb.append(" · ").append(i18n.t("run.departed")).append(' ').append(TIME.format(run.departedAt()));
        }
        if (run.returnedAt() != null) {
            sb.append(" · ").append(i18n.t("run.returned")).append(' ').append(TIME.format(run.returnedAt()));
        }
        if (run.distanceKm() != null) {
            sb.append(" · ").append(run.distanceKm().toPlainString()).append(" km");
        }
        return sb.toString();
    }

    private void buildActions(RunState state) {
        actions.removeAll();
        JButton print = secondary("run.print", this::printSheet);
        if (manages && state == RunState.PLANNED) {
            actions.add(primary("run.start", this::startRun));
            actions.add(secondary("run.cancel", this::cancelRun));
        } else if (manages && state == RunState.OUT) {
            actions.add(primary("run.mark_stop", this::markStop));
            actions.add(secondary("run.add_payment", this::addPayment));
            actions.add(secondary("run.finish", this::finishRun));
        }
        actions.add(print);
        actions.add(secondary("common.close", this::dispose));
        actions.revalidate();
        actions.repaint();
    }

    private JButton primary(String key, Runnable action) {
        JButton button = new JButton(i18n.t(key).toUpperCase(Locale.ROOT));
        BrutalistStyle.stylePrimaryButton(button);
        button.addActionListener(e -> action.run());
        return button;
    }

    private JButton secondary(String key, Runnable action) {
        JButton button = new JButton(i18n.t(key).toUpperCase(Locale.ROOT));
        BrutalistStyle.styleSecondaryButton(button);
        button.addActionListener(e -> action.run());
        return button;
    }

    private CollectionStop selectedStop() {
        int row = TableSorting.selectedModelRow(stopTable);
        if (row < 0 || row >= detail.stops().size()) {
            JOptionPane.showMessageDialog(this, i18n.t("run.pick_stop"),
                    i18n.t("common.warning"), JOptionPane.WARNING_MESSAGE);
            return null;
        }
        return detail.stops().get(row);
    }

    private void startRun() {
        if (confirm("run.start_confirm")) {
            guard(() -> ctx.getCollectionService().startRun(runId));
        }
    }

    private void cancelRun() {
        if (confirm("run.cancel_confirm")) {
            guard(() -> ctx.getCollectionService().cancelRun(runId));
        }
    }

    private void finishRun() {
        JTextField distance = new JTextField(10);
        JPanel form = new JPanel(new GridBagLayout());
        GridBagConstraints gbc = formConstraints();
        BrutalistStyle.addFormRow(form, gbc, 0, i18n.t("run.distance"), distance);
        if (UiFormDialog.run(this, form, i18n.t("run.finish"), i18n,
                () -> ctx.getCollectionService().finishRun(runId, optionalDistance(distance)))) {
            load();
        }
    }

    private void markStop() {
        CollectionStop stop = selectedStop();
        if (stop == null) {
            return;
        }
        JComboBox<OutcomeOption> outcome = new JComboBox<>();
        for (StopOutcome value : StopOutcome.values()) {
            OutcomeOption option = new OutcomeOption(value, i18n.t("stop.outcome." + value.name()));
            outcome.addItem(option);
            if (value == stop.outcome()) {
                outcome.setSelectedItem(option);
            }
        }
        JTextField bags = new JTextField(stop.bags() == null ? "" : stop.bags().toString(), 6);
        JTextField note = new JTextField(FormatUtil.safe(stop.note()), 28);
        JPanel form = new JPanel(new GridBagLayout());
        GridBagConstraints gbc = formConstraints();
        int r = 0;
        BrutalistStyle.addFormRow(form, gbc, r++, i18n.t("runsheet.outcome") + " *", outcome);
        BrutalistStyle.addFormRow(form, gbc, r++, i18n.t("runsheet.bags"), bags);
        BrutalistStyle.addFormRow(form, gbc, r++, i18n.t("collection.note"), note);
        if (UiFormDialog.run(this, form, stop.containerCode(), i18n,
                () -> ctx.getCollectionService().markStop(stop.id(),
                        ((OutcomeOption) outcome.getSelectedItem()).outcome(),
                        optionalCount(bags), note.getText()))) {
            load();
        }
    }

    private void addPayment() {
        CollectionStop stop = selectedStop();
        if (stop == null) {
            return;
        }
        JTextField amount = new JTextField(10);
        JTextField currency = new JTextField("HUF", 6);
        JTextField paidTo = new JTextField(24);
        JTextField receipt = new JTextField(16);
        JPanel form = new JPanel(new GridBagLayout());
        GridBagConstraints gbc = formConstraints();
        int r = 0;
        BrutalistStyle.addFormRow(form, gbc, r++, i18n.t("payment.amount") + " *", amount);
        BrutalistStyle.addFormRow(form, gbc, r++, i18n.t("payment.currency") + " *", currency);
        BrutalistStyle.addFormRow(form, gbc, r++, i18n.t("payment.paid_to") + " *", paidTo);
        BrutalistStyle.addFormRow(form, gbc, r++, i18n.t("payment.receipt"), receipt);
        if (UiFormDialog.run(this, form, i18n.t("run.add_payment"), i18n,
                () -> ctx.getCollectionService().addPayment(stop.id(), optionalDecimal(amount),
                        currency.getText(), paidTo.getText(), receipt.getText()))) {
            load();
        }
    }

    private void printSheet() {
        DocumentPreviewDialog.showDocuments(this, ctx,
                List.of(ctx.getRunSheetPdfExporter().createPageSource(detail.run(), detail.stops())),
                "", i18n.t("runsheet.title"));
    }

    private boolean confirm(String key) {
        return JOptionPane.showConfirmDialog(this, i18n.t(key), i18n.t("common.confirm"),
                JOptionPane.YES_NO_OPTION, JOptionPane.QUESTION_MESSAGE) == JOptionPane.YES_OPTION;
    }

    private void guard(Runnable action) {
        try {
            action.run();
            load();
        } catch (RuntimeException ex) {
            UiErrors.show(this, ex, i18n);
        }
    }

    private BigDecimal optionalDecimal(JTextField field) {
        String raw = field.getText().strip().replace(',', '.');
        if (raw.isEmpty()) {
            return BigDecimal.ZERO;
        }
        try {
            return new BigDecimal(raw);
        } catch (NumberFormatException ex) {
            return BigDecimal.ZERO;
        }
    }

    private BigDecimal optionalDistance(JTextField field) {
        String raw = field.getText().strip().replace(',', '.');
        if (raw.isEmpty()) {
            return null;
        }
        try {
            return new BigDecimal(raw);
        } catch (NumberFormatException ex) {
            // A negative value makes the service answer with its own message about the distance.
            return BigDecimal.valueOf(-1);
        }
    }

    private Integer optionalCount(JTextField field) {
        String raw = field.getText().strip();
        if (raw.isEmpty()) {
            return null;
        }
        try {
            return Integer.valueOf(raw);
        } catch (NumberFormatException ex) {
            return -1;
        }
    }

    private static GridBagConstraints formConstraints() {
        GridBagConstraints gbc = new GridBagConstraints();
        gbc.insets = new Insets(4, 4, 4, 4);
        gbc.fill = GridBagConstraints.HORIZONTAL;
        return gbc;
    }
}
