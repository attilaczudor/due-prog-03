package hu.due.rewear.ui;

import hu.due.rewear.config.AppContext;
import hu.due.rewear.i18n.I18nManager;
import hu.due.rewear.model.CollectionContainer;
import hu.due.rewear.model.User;
import hu.due.rewear.model.Van;
import hu.due.rewear.service.CollectionService;
import hu.due.rewear.util.FormatUtil;

import javax.swing.BorderFactory;
import javax.swing.JButton;
import javax.swing.JCheckBox;
import javax.swing.JComboBox;
import javax.swing.JComponent;
import javax.swing.JFileChooser;
import javax.swing.JLabel;
import javax.swing.JOptionPane;
import javax.swing.JPanel;
import javax.swing.JScrollPane;
import javax.swing.JTable;
import javax.swing.JTextField;
import javax.swing.ListSelectionModel;
import javax.swing.filechooser.FileNameExtensionFilter;
import javax.swing.table.DefaultTableModel;
import java.awt.BorderLayout;
import java.awt.FlowLayout;
import java.awt.GridBagConstraints;
import java.awt.GridBagLayout;
import java.awt.Insets;
import java.math.BigDecimal;
import java.nio.file.Path;
import java.util.List;
import java.util.Locale;
import java.util.Objects;

/** Street containers and vans. A collection driver sees only the containers that are theirs. */
public final class CollectionView extends JPanel implements NavigableView {

    private record DriverOption(Long id, String label) {
        @Override public String toString() { return label; }
    }

    private final AppContext ctx;
    private final boolean manages;

    private final JButton containersTab = new JButton();
    private final JButton vansTab = new JButton();
    private final JButton addBtn = new JButton();
    private final JButton editBtn = new JButton();
    private final JButton importBtn = new JButton();
    private final JLabel hint = new JLabel();
    private final DefaultTableModel model = BrutalistStyle.nonEditableTableModel();
    private final JTable table = new JTable(model);

    private boolean showingVans;
    private List<CollectionContainer> containers = List.of();
    private List<Van> vans = List.of();

    public CollectionView(AppContext ctx) {
        this.ctx = ctx;
        this.manages = ctx.getCollectionService().mayManage();

        setLayout(new BorderLayout(0, 10));
        setBorder(BorderFactory.createEmptyBorder(16, 20, 16, 20));

        if (manages) {
            JPanel toolbar = new JPanel(new WrapLayout(FlowLayout.LEFT, 8, 4));
            toolbar.add(addBtn);
            toolbar.add(editBtn);
            toolbar.add(importBtn);
            toolbar.add(new JLabel("   |   "));
            toolbar.add(containersTab);
            toolbar.add(vansTab);
            add(toolbar, BorderLayout.NORTH);
        }
        table.setSelectionMode(ListSelectionModel.SINGLE_SELECTION);
        add(new JScrollPane(table), BorderLayout.CENTER);
        add(hint, BorderLayout.SOUTH);

        addBtn.addActionListener(e -> {
            if (showingVans) {
                openVanDialog(null);
            } else {
                openContainerDialog(null);
            }
        });
        editBtn.addActionListener(e -> editSelected());
        importBtn.addActionListener(e -> importAddressList());
        containersTab.addActionListener(e -> showList(false));
        vansTab.addActionListener(e -> showList(true));
        applyTranslations();
    }

    private void showList(boolean vanList) {
        showingVans = vanList;
        applyTranslations();
    }

    private void editSelected() {
        int row = TableSorting.selectedModelRow(table);
        if (row < 0) {
            return;
        }
        if (showingVans) {
            openVanDialog(vans.get(row));
        } else {
            openContainerDialog(containers.get(row));
        }
    }

    private void openContainerDialog(CollectionContainer existing) {
        I18nManager i18n = ctx.getI18n();
        CollectionService service = ctx.getCollectionService();
        JTextField code = new JTextField(existing == null ? "" : existing.code(), 14);
        JTextField address = new JTextField(existing == null ? "" : existing.address(), 32);
        JTextField latitude = new JTextField(coordinate(existing == null ? null : existing.latitude()), 12);
        JTextField longitude = new JTextField(coordinate(existing == null ? null : existing.longitude()), 12);
        JTextField note = new JTextField(existing == null ? "" : FormatUtil.safe(existing.note()), 32);
        JComboBox<DriverOption> driver = new JComboBox<>();
        driver.addItem(new DriverOption(null, i18n.t("collection.no_driver")));
        for (User user : service.drivers()) {
            DriverOption option = new DriverOption(user.id(), user.fullName() + " (" + user.username() + ")");
            driver.addItem(option);
            if (existing != null && Objects.equals(existing.driverId(), user.id())) {
                driver.setSelectedItem(option);
            }
        }
        // Someone who has since left the job is still shown, so that saving cannot unassign them unnoticed.
        if (existing != null && existing.driverId() != null && driver.getSelectedIndex() == 0) {
            DriverOption former = new DriverOption(existing.driverId(), existing.driverName());
            driver.addItem(former);
            driver.setSelectedItem(former);
        }
        JCheckBox active = new JCheckBox(i18n.t("common.activate"), existing == null || existing.active());

        JPanel form = new JPanel(new GridBagLayout());
        GridBagConstraints gbc = formConstraints();
        int r = 0;
        BrutalistStyle.addFormRow(form, gbc, r++, i18n.t("collection.code") + " *", code);
        BrutalistStyle.addFormRow(form, gbc, r++, i18n.t("collection.address") + " *", address);
        BrutalistStyle.addFormRow(form, gbc, r++, i18n.t("collection.driver"), driver);
        BrutalistStyle.addFormRow(form, gbc, r++, i18n.t("collection.latitude"), latitude);
        BrutalistStyle.addFormRow(form, gbc, r++, i18n.t("collection.longitude"), longitude);
        BrutalistStyle.addFormRow(form, gbc, r++, i18n.t("collection.note"), note);
        gbc.gridx = 1;
        gbc.gridy = r;
        form.add(active, gbc);

        String title = i18n.t(existing == null ? "collection.add_container" : "collection.edit_container");
        if (UiFormDialog.run(this, form, title, i18n, () -> service.saveContainer(
                existing == null ? null : existing.id(), code.getText(), address.getText(),
                optionalCoordinate(latitude), optionalCoordinate(longitude),
                ((DriverOption) driver.getSelectedItem()).id(), active.isSelected(), note.getText()))) {
            refreshData();
        }
    }

    private void openVanDialog(Van existing) {
        I18nManager i18n = ctx.getI18n();
        JTextField plate = new JTextField(existing == null ? "" : existing.plate(), 12);
        JTextField name = new JTextField(existing == null ? "" : existing.name(), 20);
        JTextField payload = new JTextField(existing == null ? "" : String.valueOf(existing.payloadKg()), 8);
        JCheckBox active = new JCheckBox(i18n.t("common.activate"), existing == null || existing.active());

        JPanel form = new JPanel(new GridBagLayout());
        GridBagConstraints gbc = formConstraints();
        int r = 0;
        BrutalistStyle.addFormRow(form, gbc, r++, i18n.t("collection.plate") + " *", plate);
        BrutalistStyle.addFormRow(form, gbc, r++, i18n.t("collection.van_name") + " *", name);
        BrutalistStyle.addFormRow(form, gbc, r++, i18n.t("collection.payload") + " *", payload);
        gbc.gridx = 1;
        gbc.gridy = r;
        form.add(active, gbc);

        String title = i18n.t(existing == null ? "collection.add_van" : "collection.edit_van");
        if (UiFormDialog.run(this, form, title, i18n, () -> ctx.getCollectionService().saveVan(
                existing == null ? null : existing.id(), plate.getText(), name.getText(),
                wholeKilograms(payload, i18n), active.isSelected()))) {
            refreshData();
        }
    }

    /** Anything that is not a whole number of kilograms becomes the service's "above zero" refusal. */
    private static int wholeKilograms(JTextField field, I18nManager i18n) {
        BigDecimal value = UiParse.decimal(field, i18n);
        return value.stripTrailingZeros().scale() > 0 || value.precision() - value.scale() > 6 ? 0 : value.intValue();
    }

    private static BigDecimal optionalCoordinate(JTextField field) {
        String raw = field.getText().strip().replace(',', '.');
        if (raw.isEmpty()) {
            return null;
        }
        try {
            return new BigDecimal(raw);
        } catch (NumberFormatException ex) {
            // Out of range, so the service answers with the message about positions.
            return BigDecimal.valueOf(1000);
        }
    }

    private static String coordinate(BigDecimal value) {
        return value == null ? "" : value.toPlainString();
    }

    private static GridBagConstraints formConstraints() {
        GridBagConstraints gbc = new GridBagConstraints();
        gbc.insets = new Insets(4, 4, 4, 4);
        gbc.fill = GridBagConstraints.HORIZONTAL;
        return gbc;
    }

    private void importAddressList() {
        I18nManager i18n = ctx.getI18n();
        JFileChooser chooser = new JFileChooser();
        chooser.setDialogTitle(i18n.t("collection.import"));
        chooser.setFileFilter(new FileNameExtensionFilter(i18n.t("file.filter.csv"), "csv"));
        if (chooser.showOpenDialog(this) != JFileChooser.APPROVE_OPTION) {
            return;
        }
        Path file = chooser.getSelectedFile().toPath();
        AsyncUiRunner.run(this,
                () -> ctx.getCollectionService().importContainers(file),
                result -> {
                    refreshData();
                    JOptionPane.showMessageDialog(this,
                            i18n.t("collection.import_done", result.added(), result.updated()),
                            i18n.t("common.success"), JOptionPane.INFORMATION_MESSAGE);
                },
                ex -> UiErrors.show(this, ex, i18n));
    }

    @Override
    public void refreshData() {
        I18nManager i18n = ctx.getI18n();
        model.setRowCount(0);
        if (showingVans) {
            vans = ctx.getCollectionService().vans();
            for (Van van : vans) {
                model.addRow(new Object[]{van.plate(), van.name(), van.payloadKg(), yesNo(van.active())});
            }
            return;
        }
        containers = ctx.getCollectionService().containers();
        for (CollectionContainer container : containers) {
            String position = container.latitude() == null ? ""
                    : container.latitude().toPlainString() + ", " + container.longitude().toPlainString();
            model.addRow(new Object[]{
                    container.code(),
                    container.address(),
                    container.driverName() == null ? i18n.t("collection.no_driver") : container.driverName(),
                    position,
                    FormatUtil.safe(container.note()),
                    yesNo(container.active())
            });
        }
    }

    private String yesNo(boolean value) {
        return ctx.getI18n().t(value ? "common.yes" : "common.no").toUpperCase(Locale.ROOT);
    }

    @Override
    public void applyTranslations() {
        I18nManager i18n = ctx.getI18n();
        addBtn.setText("+ " + i18n.t("common.add").toUpperCase(Locale.ROOT));
        editBtn.setText(i18n.t("common.edit").toUpperCase(Locale.ROOT));
        importBtn.setText(i18n.t("collection.import").toUpperCase(Locale.ROOT));
        importBtn.setToolTipText(i18n.t("collection.import_hint"));
        importBtn.setVisible(!showingVans);
        containersTab.setText(i18n.t("collection.containers").toUpperCase(Locale.ROOT));
        vansTab.setText(i18n.t("collection.vans").toUpperCase(Locale.ROOT));
        hint.setText(i18n.t(manages ? "collection.import_hint" : "collection.mine"));
        hint.setVisible(!showingVans);

        String[] columns = showingVans
                ? new String[]{"collection.plate", "collection.van_name", "collection.payload", "collection.in_use"}
                : new String[]{"collection.code", "collection.address", "collection.driver", "collection.position",
                        "collection.note", "collection.in_use"};
        Object[] headings = new Object[columns.length];
        for (int i = 0; i < columns.length; i++) {
            headings[i] = i18n.t(columns[i]).toUpperCase(Locale.ROOT);
        }
        model.setRowCount(0);
        model.setColumnIdentifiers(headings);
        BrutalistStyle.styleTable(table);
        if (!showingVans) {
            // The address is what the driver reads, so it gets the room.
            int[] widths = {100, 380, 140, 160, 130, 120};
            for (int i = 0; i < widths.length; i++) {
                table.getColumnModel().getColumn(i).setPreferredWidth(widths[i]);
            }
        }
        applyTheme();
        refreshData();
    }

    @Override
    public void applyTheme() {
        BrutalistStyle.stylePrimaryButton(addBtn);
        BrutalistStyle.styleSecondaryButtons(editBtn, importBtn);
        if (showingVans) {
            BrutalistStyle.stylePrimaryButton(vansTab);
            BrutalistStyle.styleSecondaryButtons(containersTab);
        } else {
            BrutalistStyle.stylePrimaryButton(containersTab);
            BrutalistStyle.styleSecondaryButtons(vansTab);
        }
    }

    @Override
    public String getViewKey() {
        return MainFrame.VIEW_COLLECTION;
    }

    @Override
    public String getTitleI18nKey() {
        return "nav.collection";
    }

    @Override
    public JComponent getComponent() {
        return this;
    }
}
