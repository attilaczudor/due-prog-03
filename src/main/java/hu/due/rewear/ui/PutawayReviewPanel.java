package hu.due.rewear.ui;

import hu.due.rewear.i18n.I18nManager;
import hu.due.rewear.service.LocalPutawayExchange;
import hu.due.rewear.service.LocalPutawayExchange.Decision;
import hu.due.rewear.service.LocalPutawayExchange.ReviewChangedException;
import hu.due.rewear.service.LocalPutawayExchange.ReviewPreview;
import hu.due.rewear.util.BusinessClock;

import javax.swing.DefaultComboBoxModel;
import javax.swing.JButton;
import javax.swing.JComboBox;
import javax.swing.JLabel;
import javax.swing.JOptionPane;
import javax.swing.JPanel;
import javax.swing.JScrollPane;
import javax.swing.JTextArea;
import java.awt.BorderLayout;
import java.awt.FlowLayout;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.Objects;

final class PutawayReviewPanel extends JPanel {
    private static final DateTimeFormatter WALL_TIME = DateTimeFormatter.ofPattern("uuuu-MM-dd HH:mm:ss");

    private record Choice(long receiptId, String label) {
        @Override public String toString() { return label; }
    }

    private final LocalPutawayExchange exchange;
    private final I18nManager i18n;
    private final JComboBox<Choice> choices = new JComboBox<>();
    private final JTextArea details = new JTextArea(12, 68);
    private final JTextArea reason = new JTextArea(2, 68);
    private final JLabel feedback = new JLabel(" ");
    private final JButton keep = new JButton();
    private final JButton useIncoming = new JButton();
    private ReviewPreview preview;

    PutawayReviewPanel(LocalPutawayExchange exchange, I18nManager i18n) {
        this.exchange = exchange;
        this.i18n = i18n;
        setLayout(new BorderLayout(0, 8));

        JLabel moveLabel = new JLabel(i18n.t("transport.review.select"));
        moveLabel.setLabelFor(choices);
        JPanel selection = new JPanel(new BorderLayout(8, 0));
        selection.add(moveLabel, BorderLayout.LINE_START);
        selection.add(choices, BorderLayout.CENTER);
        add(selection, BorderLayout.NORTH);

        details.setEditable(false);
        details.setLineWrap(true);
        details.setWrapStyleWord(true);
        add(new JScrollPane(details), BorderLayout.CENTER);

        JLabel reasonLabel = new JLabel(i18n.t("transport.review.reason"));
        reasonLabel.setLabelFor(reason);
        reason.setLineWrap(true);
        reason.setWrapStyleWord(true);
        JPanel decision = new JPanel(new BorderLayout(0, 4));
        decision.add(reasonLabel, BorderLayout.NORTH);
        decision.add(new JScrollPane(reason), BorderLayout.CENTER);

        keep.setText(decisionLabel(Decision.KEEP_LOCAL));
        useIncoming.setText(decisionLabel(Decision.USE_INCOMING));
        BrutalistStyle.styleSecondaryButtons(keep, useIncoming);
        keep.addActionListener(event -> resolve(Decision.KEEP_LOCAL));
        useIncoming.addActionListener(event -> resolve(Decision.USE_INCOMING));
        JPanel actions = new JPanel(new FlowLayout(FlowLayout.LEADING));
        actions.add(keep);
        actions.add(useIncoming);
        JPanel controls = new JPanel(new BorderLayout());
        controls.add(actions, BorderLayout.NORTH);
        controls.add(feedback, BorderLayout.SOUTH);
        decision.add(controls, BorderLayout.SOUTH);
        add(decision, BorderLayout.SOUTH);

        choices.addActionListener(event -> showSelection());
        refresh();
    }

    private void refresh() {
        Choice previous = (Choice) choices.getSelectedItem();
        var model = new DefaultComboBoxModel<Choice>();
        for (var review : exchange.reviews()) {
            var move = review.receipt().move();
            String state = review.resolution() == null ? i18n.t("transport.review.open") : i18n.t("transport.review.closed");
            var choice = new Choice(review.id(), i18n.t("transport.review.option", state, move.packageQr(), move.toLocation()));
            model.addElement(choice);
            if (previous != null && previous.receiptId() == review.id()) model.setSelectedItem(choice);
        }
        choices.setModel(model);
        choices.setEnabled(model.getSize() > 0);
        showSelection();
    }

    private void showSelection() {
        Choice choice = (Choice) choices.getSelectedItem();
        preview = null;
        feedback.setText(" ");
        reason.setText("");
        try {
            if (choice == null) {
                details.setText(i18n.t("transport.transfer.no_conflicts"));
            } else {
                var selected = exchange.previewReview(choice.receiptId());
                details.setText(describe(selected));
                preview = selected;
            }
        } catch (RuntimeException ex) {
            details.setText(i18n.t("transport.transfer.review_failed"));
        }
        details.setCaretPosition(0);
        boolean open = preview != null && preview.review().resolution() == null;
        keep.setEnabled(open);
        reason.setEnabled(open);
        useIncoming.setEnabled(open && preview.canUseIncoming());
        if (open && !preview.canUseIncoming()) feedback.setText(i18n.t("transport.review.unavailable"));
    }

    private String describe(ReviewPreview selected) {
        var receipt = selected.review().receipt();
        var move = receipt.move();
        var stock = selected.current();
        StringBuilder text = new StringBuilder(i18n.t("transport.review.incoming", move.packageQr(), move.fromLocation(),
                move.toLocation(), move.actorUsername(), localTime(move.occurredAt())))
                .append('\n').append(i18n.t("transport.transfer.source", move.origin().stationId()))
                .append("\n\n").append(i18n.t("transport.review.observed", value(receipt.observedLocation()), status(receipt.observedStatus())))
                .append('\n');
        if (selected.ambiguousQr()) {
            text.append(i18n.t("scanner.status.ambiguous"));
        } else if (stock == null) {
            text.append(i18n.t("transport.review.missing"));
        } else {
            text.append(i18n.t("transport.review.current", stock.location(), status(stock.status().name())));
        }
        if (stock != null && stock.lastRelocation() != null) {
            var movement = stock.lastRelocation();
            text.append('\n').append(i18n.t("transport.review.last_move", value(movement.fromLocationCode()),
                    value(movement.toLocationCode()), movement.username(), WALL_TIME.format(movement.createdAt())));
        }
        var resolution = selected.review().resolution();
        if (resolution != null) {
            text.append("\n\n").append(i18n.t("transport.review.decision", decisionLabel(resolution.decision()),
                    resolution.reviewer(), localTime(resolution.resolvedAt())))
                    .append('\n').append(i18n.t("transport.review.result", value(resolution.priorLocation()),
                            status(resolution.priorStatus()), value(resolution.resultingLocation())))
                    .append('\n').append(i18n.t("transport.review.recorded_reason", resolution.reason()));
        }
        return text.toString();
    }

    private void resolve(Decision decision) {
        if (preview == null) return;
        String text = reason.getText().strip();
        if (text.isBlank() || text.length() > LocalPutawayExchange.MAX_REVIEW_REASON) {
            feedback.setText(i18n.t("transport.review.reason_required", LocalPutawayExchange.MAX_REVIEW_REASON));
            reason.requestFocusInWindow();
            return;
        }
        if (JOptionPane.showConfirmDialog(this, i18n.t("transport.review.confirm", decisionLabel(decision)),
                i18n.t("transport.transfer.conflicts"), JOptionPane.OK_CANCEL_OPTION) != JOptionPane.OK_OPTION) {
            return;
        }
        String message;
        try {
            exchange.resolve(preview, decision, text);
            message = i18n.t("transport.review.saved");
        } catch (ReviewChangedException ex) {
            message = i18n.t("transport.review.changed");
        } catch (RuntimeException ex) {
            feedback.setText(i18n.t("transport.review.save_failed"));
            return;
        }
        try {
            refresh();
        } catch (RuntimeException ex) {
            choices.setModel(new DefaultComboBoxModel<>());
            showSelection();
            details.setText(i18n.t("transport.transfer.review_failed"));
        }
        feedback.setText(message);
    }

    private String decisionLabel(Decision decision) {
        return decision == Decision.KEEP_LOCAL ? i18n.t("transport.review.keep") : i18n.t("transport.review.use");
    }

    private String status(String status) {
        return status == null ? value(null) : i18n.t("status.package." + status);
    }

    private static String value(String text) {
        return Objects.requireNonNullElse(text, "—");
    }

    private static String localTime(Instant instant) {
        return WALL_TIME.format(LocalDateTime.ofInstant(instant, BusinessClock.ZONE));
    }
}
