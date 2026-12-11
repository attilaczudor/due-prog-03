package hu.due.rewear.ui;

import hu.due.rewear.i18n.I18nManager;
import hu.due.rewear.i18n.UserFacingException;
import hu.due.rewear.model.CurrencyDef;
import hu.due.rewear.model.Order;
import hu.due.rewear.service.OrderService.AgreedPrice;
import java.awt.BorderLayout;
import java.awt.Component;
import java.awt.Dimension;
import java.math.BigDecimal;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import javax.swing.JOptionPane;
import javax.swing.JPanel;
import javax.swing.JScrollPane;
import javax.swing.JTable;
import javax.swing.JTextArea;
import javax.swing.UIManager;
import javax.swing.table.DefaultTableModel;

/** Asks for the new price of every negotiated line before an order changes currency. */
final class AgreedPriceDialog {

    private AgreedPriceDialog() {
    }

    static JPanel panel(I18nManager i18n, Order order, String target, List<AgreedPrice> lines, JTable table) {
        DefaultTableModel model = new DefaultTableModel(new Object[]{
                i18n.t("orders.agreed.package"),
                i18n.t("orders.agreed.current", order.effectiveCurrencyCode()),
                i18n.t("orders.agreed.new", target)}, 0) {
            @Override
            public boolean isCellEditable(int row, int column) {
                return column == 2;
            }
        };
        for (AgreedPrice line : lines) {
            model.addRow(new Object[]{line.packageQrCode(),
                    CurrencyDef.formatNumeric(line.agreed(), order.currencyDecimals()),
                    line.listPrice() == null ? ""
                            : CurrencyDef.formatNumeric(line.listPrice(), CurrencyDef.defaultDecimalsFor(target))});
        }
        table.setModel(model);
        BrutalistStyle.styleTable(table);
        table.putClientProperty("terminateEditOnFocusLost", Boolean.TRUE);
        table.getColumnModel().getColumn(0).setPreferredWidth(280);
        table.getColumnModel().getColumn(1).setPreferredWidth(160);
        table.getColumnModel().getColumn(2).setPreferredWidth(160);

        JTextArea message = new JTextArea(i18n.t("orders.agreed.message", order.orderNumber(), target));
        message.setEditable(false);
        message.setFocusable(false);
        message.setOpaque(false);
        message.setLineWrap(true);
        message.setWrapStyleWord(true);
        message.setFont(UIManager.getFont("Label.font"));
        message.setSize(new Dimension(600, Short.MAX_VALUE));

        JPanel panel = new JPanel(new BorderLayout(0, 10));
        panel.add(message, BorderLayout.NORTH);
        JScrollPane scroll = new JScrollPane(table);
        scroll.setPreferredSize(new Dimension(600, 180));
        panel.add(scroll, BorderLayout.CENTER);
        return panel;
    }

    /** @return order item id to new price per kg, or empty when the change was called off */
    static Optional<Map<Long, BigDecimal>> ask(Component parent, I18nManager i18n, Order order, String target,
                                               List<AgreedPrice> lines) {
        JTable table = new JTable();
        JPanel panel = panel(i18n, order, target, lines, table);
        while (JOptionPane.showConfirmDialog(parent, panel, i18n.t("common.confirm"),
                JOptionPane.OK_CANCEL_OPTION, JOptionPane.PLAIN_MESSAGE) == JOptionPane.OK_OPTION) {
            if (table.isEditing()) {
                table.getCellEditor().stopCellEditing();
            }
            try {
                Map<Long, BigDecimal> prices = new LinkedHashMap<>();
                for (int row = 0; row < lines.size(); row++) {
                    // By model position: the table can be sorted, and a price must stay with its package.
                    BigDecimal price = UiParse.decimal(String.valueOf(table.getModel().getValueAt(row, 2)), i18n);
                    if (price.signum() < 0) {
                        throw UserFacingException.of("validation.prices_non_negative");
                    }
                    prices.put(lines.get(row).orderItemId(), price);
                }
                return Optional.of(prices);
            } catch (RuntimeException ex) {
                UiErrors.show(parent, ex, i18n);
            }
        }
        return Optional.empty();
    }
}
