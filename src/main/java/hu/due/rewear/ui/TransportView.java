package hu.due.rewear.ui;

import hu.due.rewear.config.AppContext;
import hu.due.rewear.dao.InventoryPackageDao.AmbiguousQrCodeException;
import hu.due.rewear.config.ThemeManager;
import hu.due.rewear.i18n.I18nManager;
import hu.due.rewear.model.InventoryPackage;
import hu.due.rewear.model.LocationType;
import hu.due.rewear.model.WarehouseLocation;
import hu.due.rewear.service.LocalPutawayExchange;
import hu.due.rewear.service.TransportService;
import hu.due.rewear.util.FormatUtil;

import javax.swing.BorderFactory;
import javax.swing.JButton;
import javax.swing.JComboBox;
import javax.swing.JComponent;
import javax.swing.JLabel;
import javax.swing.JOptionPane;
import javax.swing.JPanel;
import javax.swing.JScrollPane;
import javax.swing.JTable;
import javax.swing.JTextArea;
import javax.swing.JTextField;
import javax.swing.ListSelectionModel;
import javax.swing.SwingConstants;
import javax.swing.table.DefaultTableCellRenderer;
import javax.swing.table.DefaultTableModel;
import java.awt.BorderLayout;
import java.awt.Component;
import java.awt.FlowLayout;
import java.awt.Font;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.UUID;

/**
 * Forklift Driver &amp; In-House Transporter workspace:
 * <ol>
 *     <li><b>Putaway Queue:</b> pick up newly sorted packages from {@link LocationType#OPERATOR_STATION}
 *     workstations and move them onto {@link LocationType#STORAGE} shelves.</li>
 *     <li><b>Order Staging Queue:</b> collect {@code RESERVED} packages for active orders from storage
 *     shelves and bring them to the {@link LocationType#DISPATCH_ZONE} connection dock.</li>
 * </ol>
 */
public final class TransportView extends JPanel implements NavigableView {

    public enum Mode {
        PUTAWAY,
        STAGING
    }

    private static final DateTimeFormatter DT_FMT = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm");

    private final AppContext ctx;
    private final Mode mode;

    // Putaway (OPERATOR_STATION -> STORAGE)
    private final JLabel packageScanLabel = new JLabel();
    private final JTextField packageScanField = new JTextField(22);
    private final JLabel shelfScanLabel = new JLabel();
    private final JTextField shelfScanField = new JTextField(12);
    private final JButton scanPutawayBtn = new JButton();
    private final JButton stationSetupBtn = new JButton();
    private final JButton stationTransferBtn = new JButton();
    private final JLabel putawayFeedbackLabel = new JLabel(" ");
    private final JLabel putawayTargetLabel = new JLabel();
    private final JComboBox<LocChoice> storageCombo = new JComboBox<>();
    private final JButton moveToStorageBtn = new JButton();
    private final DefaultTableModel putawayModel = BrutalistStyle.nonEditableTableModel();
    private final JTable putawayTable = new JTable(putawayModel);
    private final JLabel putawaySummaryLabel = new JLabel();

    // Tab 2: Order Collection (STORAGE -> DISPATCH_ZONE, with live QR/Barcode scan)
    private final JLabel scanCollectLabel = new JLabel();
    private final javax.swing.JTextField scanCollectField = new javax.swing.JTextField(24);
    private final JLabel scanFeedbackLabel = new JLabel(" ");
    private final JButton scanCollectBtn = new JButton();
    private final JLabel stagingTargetLabel = new JLabel();
    private final JComboBox<LocChoice> dispatchCombo = new JComboBox<>();
    private final JButton moveToDispatchBtn = new JButton();
    private final JButton loadOrderBtn = new JButton();
    private final JButton pickListBtn = new JButton();
    private final DefaultTableModel stagingModel = BrutalistStyle.nonEditableTableModel();
    private final JTable stagingTable = new JTable(stagingModel);
    private final JLabel stagingSummaryLabel = new JLabel();

    private List<InventoryPackage> putawayRows = List.of();
    private List<TransportService.StagingTask> stagingRows = List.of();

    private record StagingKey(long orderId, long packageId) { }

    private static StagingKey stagingKey(TransportService.StagingTask row) {
        return new StagingKey(row.orderId(), row.packageId());
    }

    private record LocChoice(WarehouseLocation location, String label) {
        @Override
        public String toString() {
            return label;
        }
    }

    public TransportView(AppContext ctx) {
        this(ctx, Mode.PUTAWAY);
    }

    public TransportView(AppContext ctx, Mode mode) {
        this.ctx = ctx;
        this.mode = mode;
        setLayout(new BorderLayout(0, 10));
        setBorder(BorderFactory.createEmptyBorder(16, 20, 16, 20));
        buildUi();
        wireEvents();
        applyTranslations();
        applyTheme();
    }

    private void buildUi() {
        if (mode == Mode.PUTAWAY) {
            JPanel putawayPanel = new JPanel(new BorderLayout(0, 8));
            JPanel putawayBar = new JPanel(new WrapLayout(FlowLayout.LEFT, 8, 4));
            putawayBar.add(putawayTargetLabel);
            putawayBar.add(storageCombo);
            putawayBar.add(moveToStorageBtn);
            putawayBar.add(stationSetupBtn);
            putawayBar.add(stationTransferBtn);
            JPanel scanBar = new JPanel(new WrapLayout(FlowLayout.LEFT, 8, 4));
            packageScanLabel.setLabelFor(packageScanField);
            shelfScanLabel.setLabelFor(shelfScanField);
            scanBar.add(packageScanLabel);
            scanBar.add(packageScanField);
            scanBar.add(shelfScanLabel);
            scanBar.add(shelfScanField);
            scanBar.add(scanPutawayBtn);
            JPanel putawayHeader = new JPanel(new BorderLayout());
            putawayHeader.add(scanBar, BorderLayout.NORTH);
            putawayHeader.add(putawayBar, BorderLayout.CENTER);
            putawayHeader.add(putawayFeedbackLabel, BorderLayout.SOUTH);
            putawayPanel.add(putawayHeader, BorderLayout.NORTH);

            BrutalistStyle.styleTable(putawayTable);
            putawayTable.setSelectionMode(ListSelectionModel.MULTIPLE_INTERVAL_SELECTION);
            putawayPanel.add(new JScrollPane(putawayTable), BorderLayout.CENTER);
            putawaySummaryLabel.setFont(ThemeManager.monoFont(Font.BOLD, 12f));
            putawayPanel.add(putawaySummaryLabel, BorderLayout.SOUTH);
            add(putawayPanel, BorderLayout.CENTER);
        } else {
            JPanel stagingPanel = new JPanel(new BorderLayout(0, 8));
            JPanel stagingBar = new JPanel(new WrapLayout(FlowLayout.LEFT, 8, 4));
            stagingBar.add(scanCollectLabel);
            scanCollectField.setFont(ThemeManager.monoFont(Font.PLAIN, 12.5f));
            stagingBar.add(scanCollectField);
            stagingBar.add(scanCollectBtn);
            stagingBar.add(stagingTargetLabel);
            stagingBar.add(dispatchCombo);
            stagingBar.add(moveToDispatchBtn);
            stagingBar.add(loadOrderBtn);
            stagingBar.add(pickListBtn);
            JPanel stagingHeader = new JPanel(new BorderLayout());
            stagingHeader.add(stagingBar, BorderLayout.NORTH);
            stagingHeader.add(scanFeedbackLabel, BorderLayout.SOUTH);
            stagingPanel.add(stagingHeader, BorderLayout.NORTH);

            BrutalistStyle.styleTable(stagingTable);
            stagingTable.setSelectionMode(ListSelectionModel.MULTIPLE_INTERVAL_SELECTION);
            stagingPanel.add(new JScrollPane(stagingTable), BorderLayout.CENTER);
            stagingSummaryLabel.setFont(ThemeManager.monoFont(Font.BOLD, 12f));
            stagingPanel.add(stagingSummaryLabel, BorderLayout.SOUTH);
            add(stagingPanel, BorderLayout.CENTER);
        }
    }

    private void wireEvents() {
        moveToStorageBtn.addActionListener(e -> handleMoveToStorage());
        packageScanField.addActionListener(e -> {
            if (!packageScanField.getText().isBlank()) {
                shelfScanField.requestFocusInWindow();
            }
        });
        shelfScanField.addActionListener(e -> handleScanPutaway());
        scanPutawayBtn.addActionListener(e -> handleScanPutaway());
        stationSetupBtn.addActionListener(e -> showStationSetup());
        stationTransferBtn.addActionListener(e -> showStationTransfer());
        moveToDispatchBtn.addActionListener(e -> handleMoveToDispatch());
        loadOrderBtn.setEnabled(false);
        loadOrderBtn.addActionListener(e -> verifyVehicleLoading());
        pickListBtn.addActionListener(e -> showPickList());
        stagingTable.getSelectionModel().addListSelectionListener(e -> {
            int row = TableSorting.selectedModelRow(stagingTable);
            loadOrderBtn.setEnabled(row >= 0 && row < stagingRows.size() && stagingRows.get(row).customerArrived());
        });
        scanCollectField.addActionListener(e -> handleScanCollect());
        scanCollectBtn.addActionListener(e -> handleScanCollect());
    }

    /**
     * Opens the pick list for the selected rows' orders, or for everything this user may see when nothing
     * is selected. A forklift driver only ever sees the orders assigned to them.
     */
    /** Package-private so a UI test can open the pick list without driving the table selection. */
    void showPickList() {
        I18nManager i18n = ctx.getI18n();
        var selected = new java.util.LinkedHashSet<Long>();
        for (int viewRow : stagingTable.getSelectedRows()) {
            int row = stagingTable.convertRowIndexToModel(viewRow);
            if (row >= 0 && row < stagingRows.size()) {
                selected.add(stagingRows.get(row).orderId());
            }
        }
        Long driverFilter = ctx.getSession().isDeliveryDriver() ? ctx.getSession().requireCurrentUser().id() : null;
        var list = selected.isEmpty()
                ? ctx.getPickListService().forDriver(driverFilter)
                : ctx.getPickListService().forOrders(selected);
        if (list.isEmpty()) {
            JOptionPane.showMessageDialog(this, i18n.t("picklist.nothing"),
                    i18n.t("common.warning"), JOptionPane.WARNING_MESSAGE);
            return;
        }
        DocumentPreviewDialog.showDocuments(javax.swing.SwingUtilities.getWindowAncestor(this), ctx,
                List.of(ctx.getPickListPdfExporter().createPageSource(list)), "", i18n.t("picklist.title"));
    }

    private void verifyVehicleLoading() {
        int row = TableSorting.selectedModelRow(stagingTable);
        if (row < 0 || row >= stagingRows.size()) return;
        ctx.getOrderDao().findById(stagingRows.get(row).orderId()).ifPresent(order -> {
            if (order.isCustomerArrived()) {
                OrderHandoverDialog.showDialog(javax.swing.SwingUtilities.getWindowAncestor(this), ctx, order);
                refreshData();
            }
        });
    }

    private void handleScanCollect() {
        I18nManager i18n = ctx.getI18n();
        String code = scanCollectField.getText().trim();
        if (code.isEmpty()) {
            return;
        }
        Long fallbackDockId = (dispatchCombo.getSelectedItem() instanceof LocChoice c) ? c.location().id() : null;
        try {
            var me = ctx.getSession().requireCurrentUser();
            boolean driverOnly = ctx.getSession().isDeliveryDriver();
            TransportService.StagingTask done = ctx.getTransportService()
                    .scanAndCollectForOrder(code, fallbackDockId, me.id(), driverOnly);
            scanCollectField.setText("");
            refreshData();
            scanFeedbackLabel.setText(i18n.t("transport.scan_collected_ok", done.qrCode(),
                    done.orderNumber(), done.currentLocationCode()));
        } catch (AmbiguousQrCodeException ex) {
            scanFeedbackLabel.setText(i18n.t("scanner.status.ambiguous"));
            scanCollectField.selectAll();
        } catch (Exception ex) {
            scanFeedbackLabel.setText(UiErrors.warning(ex, i18n));
            scanCollectField.selectAll();
        } finally {
            scanCollectField.requestFocusInWindow();
        }
    }

    private void handleScanPutaway() {
        I18nManager i18n = ctx.getI18n();
        if (packageScanField.getText().isBlank() || shelfScanField.getText().isBlank()) {
            putawayFeedbackLabel.setText(i18n.t("transport.putaway.scan_required"));
            (packageScanField.getText().isBlank() ? packageScanField : shelfScanField).requestFocusInWindow();
            return;
        }
        try {
            String shelf = ctx.getLocalPutawayExchange().scanPutaway(packageScanField.getText(), shelfScanField.getText());
            packageScanField.setText("");
            shelfScanField.setText("");
            putawayFeedbackLabel.setText(i18n.t("transport.moved_success", 1, shelf));
        } catch (AmbiguousQrCodeException ex) {
            putawayFeedbackLabel.setText(i18n.t("scanner.status.ambiguous"));
            packageScanField.selectAll();
            packageScanField.requestFocusInWindow();
            return;
        } catch (IllegalArgumentException | IllegalStateException ex) {
            putawayFeedbackLabel.setText(i18n.t("transport.putaway.scan_invalid"));
            return;
        } catch (RuntimeException ex) {
            putawayFeedbackLabel.setText(i18n.t("transport.putaway.scan_failed"));
            return;
        }
        packageScanField.requestFocusInWindow();
        refreshData();
    }

    private void showStationSetup() {
        I18nManager i18n = ctx.getI18n();
        var exchange = ctx.getLocalPutawayExchange();
        try {
            var existing = exchange.stationIdentity();
            LocalPutawayExchange.Station station;
            if (existing.isEmpty()) {
                String site = (String) JOptionPane.showInputDialog(this, i18n.t("transport.putaway.site_prompt"),
                        i18n.t("transport.putaway.station_setup"), JOptionPane.QUESTION_MESSAGE, null, null,
                        UUID.randomUUID().toString());
                if (site == null) {
                    return;
                }
                station = exchange.enrol(new LocalPutawayExchange.Station(
                        UUID.fromString(site.strip()), UUID.randomUUID()));
            } else {
                station = existing.get();
            }
            var labels = new JTextArea(i18n.t("transport.putaway.station_identity", station.siteId(), station.stationId()));
            labels.setEditable(false);
            labels.setCaretPosition(0);
            JOptionPane.showMessageDialog(this, labels,
                    i18n.t("transport.putaway.station_setup"), JOptionPane.INFORMATION_MESSAGE);
        } catch (IllegalArgumentException ex) {
            JOptionPane.showMessageDialog(this, i18n.t("transport.putaway.site_invalid"),
                    i18n.t("common.warning"), JOptionPane.WARNING_MESSAGE);
        } catch (RuntimeException ex) {
            JOptionPane.showMessageDialog(this, i18n.t("transport.putaway.setup_failed"),
                    i18n.t("common.error"), JOptionPane.ERROR_MESSAGE);
        }
    }

    private void showStationTransfer() {
        I18nManager i18n = ctx.getI18n();
        try {
            if (ctx.getLocalPutawayExchange().stationIdentity().isEmpty()) {
                putawayFeedbackLabel.setText(i18n.t("transport.transfer.enrol_first"));
                return;
            }
            JOptionPane.showMessageDialog(this, new PutawayTransferPanel(ctx),
                    i18n.t("transport.transfer.title"), JOptionPane.PLAIN_MESSAGE);
            refreshData();
        } catch (RuntimeException ex) {
            putawayFeedbackLabel.setText(i18n.t("transport.transfer.review_failed"));
        }
    }

    private void handleMoveToStorage() {
        I18nManager i18n = ctx.getI18n();
        int[] selectedRows = putawayTable.getSelectedRows();
        if (selectedRows.length == 0) {
            JOptionPane.showMessageDialog(this, i18n.t("transport.select_packages"),
                    i18n.t("common.warning"), JOptionPane.WARNING_MESSAGE);
            return;
        }
        if (!(storageCombo.getSelectedItem() instanceof LocChoice choice)) {
            return;
        }
        List<Long> ids = new ArrayList<>();
        for (int vr : selectedRows) {
            int mr = putawayTable.convertRowIndexToModel(vr);
            if (mr >= 0 && mr < putawayRows.size()) {
                ids.add(putawayRows.get(mr).id());
            }
        }
        try {
            int moved = ctx.getLocalPutawayExchange().putawaySelected(ids, choice.location().id());
            refreshData();
            JOptionPane.showMessageDialog(this,
                    i18n.t("transport.moved_success", moved, choice.location().code()),
                    i18n.t("common.success"), JOptionPane.INFORMATION_MESSAGE);
        } catch (Exception ex) {
            UiErrors.show(this, ex, i18n);
        }
    }

    private void handleMoveToDispatch() {
        I18nManager i18n = ctx.getI18n();
        int[] selectedRows = stagingTable.getSelectedRows();
        if (selectedRows.length == 0) {
            JOptionPane.showMessageDialog(this, i18n.t("transport.select_packages"),
                    i18n.t("common.warning"), JOptionPane.WARNING_MESSAGE);
            return;
        }
        if (!(dispatchCombo.getSelectedItem() instanceof LocChoice choice)) {
            return;
        }
        List<Long> ids = new ArrayList<>();
        for (int vr : selectedRows) {
            int mr = stagingTable.convertRowIndexToModel(vr);
            if (mr >= 0 && mr < stagingRows.size()) {
                TransportService.StagingTask task = stagingRows.get(mr);
                if (!task.isAtDispatchZone()) {
                    ids.add(task.packageId());
                }
            }
        }
        if (ids.isEmpty()) {
            JOptionPane.showMessageDialog(this, i18n.t("transport.already_staged"),
                    i18n.t("common.warning"), JOptionPane.WARNING_MESSAGE);
            return;
        }
        try {
            long driverId = ctx.getSession().requireCurrentUser().id();
            int moved = ctx.getTransportService().stageToDispatchZone(ids, choice.location().id(), driverId,
                    ctx.getSession().isDeliveryDriver());
            refreshData();
            JOptionPane.showMessageDialog(this,
                    i18n.t("transport.moved_success", moved, choice.location().code()),
                    i18n.t("common.success"), JOptionPane.INFORMATION_MESSAGE);
        } catch (Exception ex) {
            UiErrors.show(this, ex, i18n);
        }
    }

    @Override
    public String getViewKey() {
        return mode == Mode.PUTAWAY ? MainFrame.VIEW_PUTAWAY : MainFrame.VIEW_STAGING;
    }

    @Override
    public String getTitleI18nKey() {
        return mode == Mode.PUTAWAY ? "transport.tab.putaway" : "transport.tab.staging";
    }

    @Override
    public JComponent getComponent() {
        return this;
    }

    private record TransportSnapshot(
            List<WarehouseLocation> locations,
            List<InventoryPackage> putaway,
            List<TransportService.StagingTask> staging) {
    }

    @Override
    public void refreshData() {
        loadAsync(false);
    }

    @Override
    public void refreshDataInBackground() {
        loadAsync(true);
    }

    private void loadAsync(boolean background) {
        if (!ctx.getSession().isAuthenticated()) {
            return;
        }
        I18nManager i18n = ctx.getI18n();
        String lang = i18n.getActiveLanguage();
        boolean putawayMode = mode == Mode.PUTAWAY;
        Long driverFilter = !putawayMode && ctx.getSession().isDeliveryDriver()
                ? ctx.getSession().requireCurrentUser().id()
                : null;
        String key = putawayMode ? "async:putaway" : "async:staging";

        AsyncUiRunner.runLatest(key, background ? null : this, () -> {
            if (putawayMode) {
                return new TransportSnapshot(
                        ctx.getLocationDao().findByType(LocationType.STORAGE, true),
                        ctx.getTransportService().findPutawayQueue(),
                        List.of());
            }
            return new TransportSnapshot(
                    ctx.getLocationDao().findByType(LocationType.DISPATCH_ZONE, true),
                    List.of(),
                    ctx.getTransportService().findOrderStagingTasksForDriver(driverFilter));
        }, snap -> {
            if (!ctx.getSession().isAuthenticated()) {
                return;
            }
            if (putawayMode) {
                stationSetupBtn.setVisible(ctx.getSession().getCurrentUser()
                        .filter(user -> user.roleCode().runsProduction()).isPresent());
                stationTransferBtn.setVisible(stationSetupBtn.isVisible());
                applyLocationChoices(storageCombo, snap.locations());

                var selected = TableSorting.selectedKeys(putawayTable, putawayRows, InventoryPackage::id);
                putawayRows = snap.putaway();
                putawayModel.setRowCount(0);
                for (InventoryPackage p : putawayRows) {
                    putawayModel.addRow(new Object[]{
                            p.locationCode(),
                            p.qrCode(),
                            p.targetGroupCode() + " / " + p.localizedGarmentType(lang) + " (" + p.qualityGradeCode() + ")",
                            FormatUtil.stripZeros(p.weightKg()) + " kg",
                            p.createdAt() != null ? DT_FMT.format(p.createdAt()) : ""
                    });
                }
                TableSorting.restoreSelection(putawayTable, putawayRows, InventoryPackage::id, selected);
                putawaySummaryLabel.setText(i18n.t("transport.putaway.summary", putawayRows.size()));
            } else {
                applyLocationChoices(dispatchCombo, snap.locations());

                var selected = TableSorting.selectedKeys(stagingTable, stagingRows, TransportView::stagingKey);
                stagingRows = snap.staging();
                stagingModel.setRowCount(0);
                int pending = 0;
                for (TransportService.StagingTask t : stagingRows) {
                    if (!t.isAtDispatchZone()) pending++;
                    String custCol = (t.customerArrived() ? "[!] " : "") + t.customerName();
                    String dockCol = t.targetDispatchLocationCode() != null ? t.targetDispatchLocationCode() : "DOCK-01";
                    stagingModel.addRow(new Object[]{
                            t.orderNumber(),
                            custCol,
                            t.qrCode(),
                            FormatUtil.stripZeros(t.weightKg()) + " kg",
                            t.currentLocationCode() + " -> " + dockCol,
                            t.isAtDispatchZone() ? i18n.t("transport.status.staged") : i18n.t("transport.status.pickup")
                    });
                }
                TableSorting.restoreSelection(stagingTable, stagingRows, TransportView::stagingKey, selected);
                stagingSummaryLabel.setText(i18n.t("transport.staging.summary", pending, stagingRows.size()));
            }
        }, ex -> {
            if (!background) {
                UiErrors.show(this, ex, i18n);
            }
        });
    }

    private void applyLocationChoices(JComboBox<LocChoice> combo, List<WarehouseLocation> locations) {
        Long selection = combo.getSelectedItem() instanceof LocChoice choice ? choice.location().id() : null;
        combo.removeAllItems();
        for (WarehouseLocation location : locations) {
            String label = location.code() + " (" + FormatUtil.stripZeros(location.usedWeightKg()) + " / "
                    + FormatUtil.stripZeros(location.maxCapacityKg()) + " kg)";
            LocChoice choice = new LocChoice(location, label);
            combo.addItem(choice);
            if (selection != null && selection == location.id()) {
                combo.setSelectedItem(choice);
            }
        }
    }

    @Override
    public void applyTranslations() {
        I18nManager i18n = ctx.getI18n();

        packageScanLabel.setText(i18n.t("transport.putaway.package_scan"));
        shelfScanLabel.setText(i18n.t("transport.putaway.shelf_scan"));
        scanPutawayBtn.setText(i18n.t("transport.putaway.move_scan"));
        stationSetupBtn.setText(i18n.t("transport.putaway.station_setup"));
        stationTransferBtn.setText(i18n.t("transport.transfer.title"));
        putawayTargetLabel.setText(i18n.t("transport.target_shelf") + ":");
        moveToStorageBtn.setText(i18n.t("transport.btn.move_storage"));
        putawayModel.setColumnIdentifiers(new Object[]{
                i18n.t("location.type.OPERATOR_STATION"),
                i18n.t("intake.generated_code"),
                i18n.t("intake.garment_type"),
                i18n.t("intake.weight_kg"),
                i18n.t("common.created_at")
        });

        scanCollectLabel.setText(i18n.t("transport.scan_collect_label") + ":");
        scanCollectBtn.setText(i18n.t("transport.scan_collect_btn"));
        stagingTargetLabel.setText(i18n.t("transport.target_dock") + ":");
        moveToDispatchBtn.setText(i18n.t("transport.btn.move_dock"));
        loadOrderBtn.setText(i18n.t("orders.load_order"));
        pickListBtn.setText(i18n.t("picklist.btn"));
        stagingModel.setColumnIdentifiers(new Object[]{
                i18n.t("orders.order_number"),
                i18n.t("orders.customer"),
                i18n.t("intake.generated_code"),
                i18n.t("intake.weight_kg"),
                i18n.t("intake.location"),
                i18n.t("common.status")
        });
        stagingTable.getColumnModel().getColumn(5).setCellRenderer(new StagingStatusRenderer());
        applyTheme();
    }

    @Override
    public void applyTheme() {
        BrutalistStyle.stylePrimaryButton(scanPutawayBtn);
        BrutalistStyle.styleSecondaryButtons(moveToStorageBtn, stationSetupBtn, stationTransferBtn);
        BrutalistStyle.stylePrimaryButton(scanCollectBtn);
        BrutalistStyle.styleSecondaryButtons(moveToDispatchBtn, loadOrderBtn, pickListBtn);
        BrutalistStyle.styleTable(putawayTable);
        BrutalistStyle.styleTable(stagingTable);
    }

    private final class StagingStatusRenderer extends DefaultTableCellRenderer {
        @Override
        public Component getTableCellRendererComponent(JTable table, Object value, boolean isSelected,
                                                       boolean hasFocus, int row, int col) {
            JLabel lbl = (JLabel) super.getTableCellRendererComponent(table, value, isSelected, hasFocus, row, col);
            lbl.setHorizontalAlignment(SwingConstants.CENTER);
            lbl.setFont(ThemeManager.monoFont(Font.BOLD, 11f));
            String text = value != null ? value.toString() : "";
            lbl.setText("[ " + text.toUpperCase(Locale.ROOT) + " ]");
            if (!isSelected) {
                int mr = table.convertRowIndexToModel(row);
                boolean staged = mr >= 0 && mr < stagingRows.size() && stagingRows.get(mr).isAtDispatchZone();
                lbl.setBackground(staged ? ThemeManager.surface() : ThemeManager.fg());
                lbl.setForeground(staged ? ThemeManager.muted() : ThemeManager.bg());
            }
            return lbl;
        }
    }
}
