package hu.due.rewear.ui;

import hu.due.rewear.config.AppContext;
import hu.due.rewear.i18n.I18nManager;
import hu.due.rewear.service.PutawayTransfer;
import hu.due.rewear.service.PutawayTransfer.Peer;

import javax.swing.JButton;
import javax.swing.JComboBox;
import javax.swing.JFileChooser;
import javax.swing.JLabel;
import javax.swing.JOptionPane;
import javax.swing.JPanel;
import javax.swing.JScrollPane;
import javax.swing.JTextArea;
import javax.swing.JTextField;
import javax.swing.filechooser.FileNameExtensionFilter;
import java.awt.BorderLayout;
import java.awt.FlowLayout;
import java.io.IOException;
import java.nio.file.Path;
import java.util.Objects;

final class PutawayTransferPanel extends JPanel {

    private final AppContext ctx;
    private final I18nManager i18n;
    private final PutawayTransfer transfer;
    private final JComboBox<Peer> peers = new JComboBox<>();
    private final JTextField after = new JTextField("0", 8);
    private final JButton export = new JButton();
    private final JTextArea status = new JTextArea(3, 60);

    PutawayTransferPanel(AppContext ctx) {
        this.ctx = ctx;
        i18n = ctx.getI18n();
        transfer = ctx.getPutawayTransfer();

        setLayout(new BorderLayout(0, 8));
        JPanel options = new JPanel(new BorderLayout());
        JPanel management = new JPanel(new FlowLayout(FlowLayout.LEADING));
        management.add(button(i18n.t("transport.transfer.my_code"), this::showCode));
        management.add(button(i18n.t("transport.transfer.trust"), this::trustStation));
        management.add(button(i18n.t("transport.transfer.import"), this::importBatch));
        management.add(button(i18n.t("transport.transfer.conflicts"), this::showConflicts));
        options.add(management, BorderLayout.NORTH);

        JPanel sending = new JPanel(new FlowLayout(FlowLayout.LEADING));
        JLabel peerLabel = new JLabel(i18n.t("transport.transfer.destination"));
        peerLabel.setLabelFor(peers);
        sending.add(peerLabel);
        peers.setPrototypeDisplayValue(new Peer(new java.util.UUID(0, 0), 0));
        sending.add(peers);
        JLabel afterLabel = new JLabel(i18n.t("transport.transfer.after"));
        afterLabel.setLabelFor(after);
        sending.add(afterLabel);
        sending.add(after);
        export.setText(i18n.t("transport.transfer.export"));
        BrutalistStyle.stylePrimaryButton(export);
        export.addActionListener(event -> exportBatch());
        sending.add(export);
        options.add(sending, BorderLayout.SOUTH);
        add(options, BorderLayout.NORTH);

        status.setEditable(false);
        status.setLineWrap(true);
        status.setWrapStyleWord(true);
        add(new JScrollPane(status), BorderLayout.CENTER);
        peers.addActionListener(event -> showPeerPosition());
        refreshPeers();
    }

    private JButton button(String label, Runnable action) {
        JButton button = new JButton(label);
        BrutalistStyle.styleSecondaryButton(button);
        button.addActionListener(event -> action.run());
        return button;
    }

    private void refreshPeers() {
        Peer selected = (Peer) peers.getSelectedItem();
        peers.removeAllItems();
        for (Peer peer : transfer.peers()) {
            peers.addItem(peer);
            if (selected != null && peer.stationId().equals(selected.stationId())) {
                peers.setSelectedItem(peer);
            }
        }
        showPeerPosition();
    }

    private void showPeerPosition() {
        Peer peer = (Peer) peers.getSelectedItem();
        export.setEnabled(peer != null);
        status.setText(peer == null ? i18n.t("transport.transfer.no_peer")
                : i18n.t("transport.transfer.position", Long.toString(peer.receivedCursor())));
    }

    private void showCode() {
        try {
            showText(i18n.t("transport.transfer.my_code"), transfer.stationCode());
        } catch (RuntimeException ex) {
            status.setText(i18n.t("transport.transfer.key_failed"));
        }
    }

    private void trustStation() {
        String code = JOptionPane.showInputDialog(this, i18n.t("transport.transfer.trust_prompt"),
                i18n.t("transport.transfer.trust"), JOptionPane.QUESTION_MESSAGE);
        if (code == null) return;
        try {
            transfer.trust(code);
            refreshPeers();
            status.setText(i18n.t("transport.transfer.trusted"));
        } catch (RuntimeException ex) {
            status.setText(i18n.t("transport.transfer.trust_failed"));
        }
    }

    private void exportBatch() {
        Peer peer = Objects.requireNonNull((Peer) peers.getSelectedItem());
        long position;
        try {
            position = Long.parseLong(after.getText().strip());
            if (position < 0) throw new NumberFormatException();
        } catch (NumberFormatException ex) {
            status.setText(i18n.t("transport.transfer.position_invalid"));
            return;
        }
        Path path = chooseFile(true);
        if (path == null) return;
        try {
            var result = transfer.exportTo(path, peer.stationId(), position);
            status.setText(result.count() == 0 ? i18n.t("transport.transfer.empty")
                    : i18n.t("transport.transfer.exported", result.count(), Long.toString(result.lastCursor())));
        } catch (IOException | RuntimeException ex) {
            status.setText(i18n.t("transport.transfer.export_failed"));
        }
    }

    private void importBatch() {
        Path path = chooseFile(false);
        if (path == null) return;
        try {
            PutawayTransfer.Preview preview = transfer.preview(path);
            StringBuilder details = new StringBuilder(i18n.t("transport.transfer.source", preview.sender()))
                    .append("\n\n");
            for (var move : preview.moves()) {
                details.append(i18n.t("transport.transfer.move", move.packageQr(), move.fromLocation(),
                        move.toLocation(), move.actorUsername())).append('\n');
            }
            if (JOptionPane.showConfirmDialog(this, textPane(details.toString()),
                    i18n.t("transport.transfer.import"), JOptionPane.OK_CANCEL_OPTION,
                    JOptionPane.QUESTION_MESSAGE) != JOptionPane.OK_OPTION) {
                return;
            }
            var result = transfer.receive(preview);
            refreshPeers();
            status.setText(i18n.t("transport.transfer.imported", result.applied(), result.held(),
                    Long.toString(result.receivedCursor())));
        } catch (IOException | RuntimeException ex) {
            status.setText(i18n.t("transport.transfer.import_failed"));
        }
    }

    private void showConflicts() {
        try {
            StringBuilder details = new StringBuilder();
            for (var receipt : ctx.getLocalPutawayExchange().heldForReview()) {
                var move = receipt.move();
                details.append(i18n.t("transport.transfer.move", move.packageQr(), move.fromLocation(),
                        move.toLocation(), move.actorUsername())).append('\n')
                        .append(i18n.t("transport.transfer.observed",
                                receipt.observedLocation() == null ? "—" : receipt.observedLocation()))
                        .append("\n\n");
            }
            showText(i18n.t("transport.transfer.conflicts"),
                    details.isEmpty() ? i18n.t("transport.transfer.no_conflicts") : details.toString());
        } catch (RuntimeException ex) {
            status.setText(i18n.t("transport.transfer.review_failed"));
        }
    }

    private Path chooseFile(boolean save) {
        var chooser = new JFileChooser();
        chooser.setFileFilter(new FileNameExtensionFilter(i18n.t("transport.transfer.file"), "rwp"));
        int choice = save ? chooser.showSaveDialog(this) : chooser.showOpenDialog(this);
        if (choice != JFileChooser.APPROVE_OPTION) return null;
        Path path = chooser.getSelectedFile().toPath();
        if (save && !path.getFileName().toString().toLowerCase(java.util.Locale.ROOT).endsWith(".rwp")) {
            path = path.resolveSibling(path.getFileName() + ".rwp");
        }
        return path;
    }

    private void showText(String title, String value) {
        JOptionPane.showMessageDialog(this, textPane(value), title, JOptionPane.INFORMATION_MESSAGE);
    }

    private static JScrollPane textPane(String value) {
        JTextArea text = new JTextArea(value, 9, 60);
        text.setEditable(false);
        text.setLineWrap(true);
        text.setWrapStyleWord(true);
        text.setCaretPosition(0);
        return new JScrollPane(text);
    }
}
