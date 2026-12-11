package hu.due.rewear.service;

import hu.due.rewear.config.DatabaseManager;
import hu.due.rewear.dao.InventoryPackageDao;
import hu.due.rewear.dao.InvoiceDao;
import hu.due.rewear.dao.OrderDao;
import hu.due.rewear.dao.OrderDemandDao;
import hu.due.rewear.dao.OrderDemandDao.Product;
import hu.due.rewear.dao.OrderItemDao;
import hu.due.rewear.dao.StockMovementDao;
import hu.due.rewear.i18n.LocalizedError;
import hu.due.rewear.i18n.UserFacingException;
import hu.due.rewear.model.CurrencyCode;
import hu.due.rewear.model.CurrencyDef;
import hu.due.rewear.model.InventoryPackage;
import hu.due.rewear.model.MovementType;
import hu.due.rewear.model.Order;
import hu.due.rewear.model.OrderItem;
import hu.due.rewear.model.OrderStatus;
import hu.due.rewear.model.PackageStatus;
import hu.due.rewear.util.BusinessClock;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.sql.Connection;
import java.sql.SQLException;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Map;
import java.util.Objects;
import java.util.List;
import java.util.Locale;
import java.util.function.Consumer;
import java.util.function.Supplier;

/**
 * Coordinates B2B customer order lifecycle and atomic, reversible stock reservation/dispatch transitions.
 */
public final class OrderService {

    private static final Logger LOG = LoggerFactory.getLogger(OrderService.class);

    private final DatabaseManager db;
    private final OrderDao orderDao;
    private final OrderItemDao orderItemDao;
    private final InventoryPackageDao packageDao;
    private final StockMovementDao movementDao;
    private final InvoiceDao invoiceDao;
    private final OrderDemandDao demand = new OrderDemandDao();
    private ExchangeRates exchangeRates;

    /**
     * A negotiated price that a currency change would otherwise lose.
     *
     * @param listPrice the list price in the new currency, or {@code null} when it cannot be worked out now
     */
    public record AgreedPrice(long orderItemId, String packageQrCode, BigDecimal agreed, BigDecimal listPrice) {
    }

    /** Needed for currencies that have no list price of their own. */
    public void setExchangeRates(ExchangeRates exchangeRates) {
        this.exchangeRates = exchangeRates;
    }

    /**
     * Forints and euros have their own list prices. Any other currency is priced from the euro list price at
     * today's MNB rates. Fetched before a transaction opens: the rate service records what it fetched.
     *
     * @return how many units of {@code currency} one euro is worth, one for a currency with its own list
     *         price, or {@code null} when no rate is available
     */
    private BigDecimal perEuro(String currency) {
        if ("HUF".equalsIgnoreCase(currency) || "EUR".equalsIgnoreCase(currency)) {
            return BigDecimal.ONE;
        }
        if (exchangeRates == null) {
            return null;
        }
        try {
            LocalDate today = BusinessClock.today();
            return exchangeRates.forInvoice("EUR", today, null)
                    .divide(exchangeRates.forInvoice(currency, today, null), 10, RoundingMode.HALF_UP);
        } catch (ExchangeRates.Unavailable ex) {
            LOG.warn("No list price in {} without an exchange rate", currency, ex);
            return null;
        }
    }

    private static BigDecimal listPrice(InventoryPackage pkg, String currency, BigDecimal perEuro) {
        if (perEuro == null) {
            return null;
        }
        if ("HUF".equalsIgnoreCase(currency) || "EUR".equalsIgnoreCase(currency)) {
            return pkg.effectivePricePerKg(currency);
        }
        return CurrencyDef.priceRounded(pkg.effectivePricePerKg("EUR").multiply(perEuro),
                CurrencyDef.defaultDecimalsFor(currency));
    }

    private static IllegalStateException noListPrice(String currency) {
        return UserFacingException.invalidState("error.order.no_list_price",
                "There is no list price in " + currency + " without today's exchange rate.", currency);
    }

    private String currencyOf(long orderId) {
        return orderDao.findById(orderId).map(Order::effectiveCurrencyCode).orElse("EUR");
    }

    public record Availability(OrderDemandDao.Line line, int reserved, int available) {
        public int shortage() { return Math.max(0, line.quantity() - reserved - available); }
    }

    public static final class ActiveInvoiceException extends IllegalStateException
            implements LocalizedError {
        public ActiveInvoiceException() {
            super("Credit the linked invoice before changing the order.");
        }

        @Override
        public String messageKey() {
            return "orders.active_invoice";
        }

        @Override
        public Object[] messageArgs() {
            return new Object[0];
        }
    }

    public OrderService(DatabaseManager db,
                        OrderDao orderDao,
                        OrderItemDao orderItemDao,
                        InventoryPackageDao packageDao,
                        StockMovementDao movementDao,
                        InvoiceDao invoiceDao) {
        this.db = db;
        this.orderDao = orderDao;
        this.orderItemDao = orderItemDao;
        this.packageDao = packageDao;
        this.movementDao = movementDao;
        this.invoiceDao = invoiceDao;
    }

    private SessionContext session;

    /** Wired by the application; without it (direct construction) no signed-in user is checked. */
    public void setSession(SessionContext session) {
        this.session = session;
    }

    /** Price, currency, cancelling and reopening belong to management. */
    private void requireOrderManager() {
        if (session != null && !session.canManageOrders()) {
            throw UserFacingException.invalidState("error.permission.order_terms",
                    "Only management may change prices or currency, or cancel or reopen an order.");
        }
    }

    private NotificationService notificationService;

    public void setNotificationService(NotificationService notificationService) {
        this.notificationService = notificationService;
    }

    public Order createOrder(long customerId, String notes, long userId) {
        return createOrder(customerId, "EUR", notes, userId);
    }

    public Order createOrder(long customerId, CurrencyCode currency, String notes, long userId) {
        return createOrder(customerId, currency != null ? currency.name() : "EUR", notes, userId);
    }

    public Order createOrder(long customerId, String currencyCode, String notes, long userId) {
        LocalDateTime now = BusinessClock.now();
        String cur = (currencyCode != null && !currencyCode.isBlank()) ? currencyCode.trim().toUpperCase(Locale.ROOT) : "EUR";
        String cleanNotes = notes != null && !notes.isBlank() ? notes.trim() : null;
        long orderId = db.executeInImmediateTransaction(conn -> {
            String orderNumber = orderDao.generateNextOrderNumber(conn);
            return orderDao.insert(conn, orderNumber, customerId, OrderStatus.DRAFT, cur,
                    BigDecimal.ZERO, BigDecimal.ZERO, cleanNotes, userId, now, null);
        });
        Order created = orderDao.findById(orderId).orElseThrow();
        LOG.info("Created order {} ({}) for customerId={} by userId={}", created.orderNumber(), cur, customerId, userId);
        if (notificationService != null) {
            notificationService.notifyRoles(
                    java.util.Set.of(hu.due.rewear.model.RoleCode.DELIVERY_DRIVER),
                    hu.due.rewear.model.AppNotification.CAT_ORDER_STAGING,
                    "New Order: " + created.orderNumber(),
                    "Order " + created.orderNumber() + " (" + created.customerName() + ") created — prepare for dispatch collection.",
                    hu.due.rewear.ui.MainFrame.VIEW_STAGING);
        }
        return created;
    }

    public Order createScheduledOrder(long customerId, String currency, LocalDate deliveryDate, long userId) {
        return createScheduled(customerId, currency, deliveryDate, null, null, Map.of(), userId);
    }

    public Order importWebshopOrder(String source, String externalId, long customerId, String currency,
                                    LocalDate deliveryDate, Map<Product, Integer> products, long userId) {
        if (source == null || source.isBlank() || externalId == null || externalId.isBlank()
                || source.strip().length() > 80 || externalId.strip().length() > 120 || products.isEmpty()) {
            throw UserFacingException.invalidInput("error.order.webshop_required",
                    "Webshop source, external order ID and ordered products are required.");
        }
        return createScheduled(customerId, currency, deliveryDate, source.strip(), externalId.strip(), products, userId);
    }

    private Order createScheduled(long customerId, String currency, LocalDate date, String source, String externalId,
                                  Map<Product, Integer> products, long userId) {
        Objects.requireNonNull(date, "Select a delivery date.");
        String code = Objects.requireNonNull(currency, "Select an order currency.").strip().toUpperCase(Locale.ROOT);
        return db.executeInImmediateTransaction(conn -> {
            if (source != null) {
                var existing = demand.bySource(conn, source, externalId);
                if (existing.isPresent()) return orderDao.findById(conn, existing.getAsLong()).orElseThrow();
            }
            try (var ps = conn.prepareStatement("""
                    SELECT 1 FROM customers c JOIN currencies cur ON cur.code=? AND cur.active=1
                    WHERE c.id=? AND c.active=1 AND c.partner_type IN ('CUSTOMER','BOTH')
                    """)) {
                ps.setString(1, code);
                ps.setLong(2, customerId);
                try (var rows = ps.executeQuery()) {
                    if (!rows.next()) {
                        throw UserFacingException.invalidInput("error.order.buyer_currency_required",
                                "Select an active buyer and currency.");
                    }
                }
            }
            long id = orderDao.insert(conn, orderDao.generateNextOrderNumber(conn), customerId, OrderStatus.DRAFT, code,
                    BigDecimal.ZERO, BigDecimal.ZERO, null, userId, BusinessClock.now(), null);
            orderDao.updateDeliveryDate(conn, id, date);
            if (source != null) demand.setSource(conn, id, source, externalId);
            for (var entry : products.entrySet()) {
                validateQuantity(entry.getValue());
                demand.setQuantity(conn, id, entry.getKey(), entry.getValue());
            }
            return orderDao.findById(conn, id).orElseThrow();
        });
    }

    public List<Availability> checkAvailability(long orderId) {
        return db.executeInTransaction(conn -> availability(conn, orderId));
    }

    private List<Availability> availability(Connection conn, long orderId) throws SQLException {
        List<Availability> result = new ArrayList<>();
        for (var line : demand.lines(conn, orderId)) {
            int reserved = demand.reservedCount(conn, orderId, line.product());
            int available = demand.availableCount(conn, line.product());
            result.add(new Availability(line, reserved, available));
        }
        return List.copyOf(result);
    }

    public void setRequestedProduct(long orderId, Product product, int quantity) {
        validateQuantity(quantity);
        db.executeInImmediateTransaction(conn -> {
            requireEditableDemand(conn, orderId);
            demand.setQuantity(conn, orderId, product, quantity);
            return null;
        });
    }

    public void removeRequestedProduct(long orderId, long lineId) {
        db.executeInImmediateTransaction(conn -> {
            requireEditableDemand(conn, orderId);
            demand.remove(conn, orderId, lineId);
            return null;
        });
    }

    private static void validateQuantity(int quantity) {
        if (quantity < 1 || quantity > 10_000) {
            throw UserFacingException.invalidInput("error.order.quantity_range",
                    "Enter a package quantity from 1 to 10000.");
        }
    }

    private void requireEditableDemand(Connection conn, long orderId) throws SQLException {
        Order order = requireOrder(conn, orderId);
        if (order.deliveryDate() == null || order.status() != OrderStatus.DRAFT || !orderItemDao.findByOrderId(conn, orderId).isEmpty()) {
            throw UserFacingException.invalidState("error.order.edit_products_draft_only",
                    "Products can be edited on a scheduled draft before allocation.");
        }
    }

    public Order allocateRequestedProducts(long orderId, long userId) {
        BigDecimal perEuro = perEuro(currencyOf(orderId));
        Order result = db.executeInImmediateTransaction(conn -> {
            Order order = requireOrder(conn, orderId);
            if (order.deliveryDate() == null || order.status() != OrderStatus.DRAFT) {
                throw UserFacingException.invalidState("error.order.allocate_draft_only",
                        "Only scheduled draft orders can be allocated.");
            }
            requireNoActiveInvoice(conn, orderId);
            requireAssignedCollection(order);
            var lines = demand.lines(conn, orderId);
            if (lines.isEmpty()) {
                throw UserFacingException.invalidState("error.order.demand_required",
                        "Add the customer's requested products first.");
            }
            var planned = new ArrayList<Long>();
            for (var line : lines) {
                int missing = line.quantity() - demand.reservedCount(conn, orderId, line.product());
                if (missing < 0) {
                    throw UserFacingException.invalidState("error.order.allocated_exceeds_requested",
                            "Allocated quantity exceeds the requested quantity.");
                }
                List<Long> available = demand.available(conn, line.product(), missing);
                if (available.size() != missing) {
                    throw UserFacingException.invalidState("error.order.insufficient_stock",
                            "Insufficient storage stock for " + line.description()
                                    + " (" + available.size() + "/" + missing + " packages available).",
                            line.description(), missing, available.size());
                }
                planned.addAll(available);
            }
            LocalDateTime now = BusinessClock.now();
            for (long packageId : planned) {
                reservePackage(conn, order, packageDao.findById(conn, packageId).orElseThrow(), null, perEuro, userId, now);
            }
            requireDemandComplete(conn, order);
            recalculateTotals(conn, orderId, order.currencyDecimals());
            orderDao.updateStatus(conn, orderId, OrderStatus.PACKING, null);
            recordScheduledCollection(conn, order);
            return requireOrder(conn, orderId);
        });
        if (notificationService != null) notificationService.publishCommitted();
        return result;
    }

    private void recordScheduledCollection(Connection conn, Order order) throws SQLException {
        if (notificationService != null) notificationService.record(conn, order.assignedForkliftId(),
                hu.due.rewear.model.AppNotification.CAT_ORDER_STAGING, "Collect " + order.orderNumber(),
                order.customerName() + " · " + order.deliveryDate() + " · " + order.dispatchLocationCode(),
                hu.due.rewear.ui.MainFrame.VIEW_STAGING);
    }

    private Order requireOrder(Connection conn, long orderId) throws SQLException {
        return orderDao.findById(conn, orderId)
                .orElseThrow(() -> new IllegalArgumentException("Order not found: " + orderId));
    }

    private void requireDemandComplete(Connection conn, Order order) throws SQLException {
        if (order.deliveryDate() == null) return;
        var lines = demand.lines(conn, order.id());
        if (lines.isEmpty()) {
            throw UserFacingException.invalidState("error.order.demand_required",
                    "Add the customer's requested products first.");
        }
        int allocated = 0;
        for (var line : lines) {
            int count = demand.reservedCount(conn, order.id(), line.product());
            if (count != line.quantity()) {
                throw UserFacingException.invalidState("error.order.complete_requested_quantity",
                        "Complete the requested quantity for " + line.description() + ".", line.description());
            }
            allocated += count;
        }
        if (allocated != orderItemDao.findByOrderId(conn, order.id()).size()) {
            throw UserFacingException.invalidState("error.order.extra_allocated_packages",
                    "The allocation contains additional packages.");
        }
    }

    private static void requireAssignedCollection(Order order) {
        if (order.assignedForkliftId() == null || order.dispatchLocationId() == null) {
            throw UserFacingException.invalidState("error.order.assign_driver_and_dock",
                    "Assign a fulfilment driver and collection dock first.");
        }
    }

    public Order addPackageToOrder(long orderId, long packageId, BigDecimal customPricePerKg, long userId) {
        BigDecimal perEuro = perEuro(currencyOf(orderId));
        LocalDateTime now = BusinessClock.now();
        InventoryPackage pkg = db.executeInImmediateTransaction(conn -> {
            Order order = orderDao.findById(conn, orderId)
                    .orElseThrow(() -> new IllegalArgumentException("Order not found: " + orderId));
            if (order.status() != OrderStatus.DRAFT && order.status() != OrderStatus.PACKING) {
                throw UserFacingException.invalidState("error.order.cannot_add_status",
                        "Cannot add packages to order in status: " + order.status(),
                        UserFacingException.key("status.order." + order.status().name()));
            }
            requireNoActiveInvoice(conn, orderId);
            InventoryPackage available = packageDao.findById(conn, packageId)
                    .orElseThrow(() -> new IllegalArgumentException("Package not found: " + packageId));
            if (available.status() != PackageStatus.IN_STOCK) {
                throw UserFacingException.invalidState("error.order.package_not_in_stock",
                        "Package " + available.qrCode() + " is not in stock.", available.qrCode());
            }
            if (order.deliveryDate() != null) {
                var product = new Product(available.targetGroupId(), available.garmentTypeId(),
                        available.qualityGradeId(), available.packageTypeId());
                var line = demand.lines(conn, order.id()).stream().filter(item -> item.product().equals(product)).findFirst()
                        .orElseThrow(() -> UserFacingException.invalidState("error.order.extra_allocated_packages",
                                "This product was not requested on this order."));
                if (demand.reservedCount(conn, orderId, product) >= line.quantity()
                        || !demand.isActiveStorage(conn, available.locationId())) {
                    throw UserFacingException.invalidState("error.order.allocation_complete_or_outside",
                            "The requested quantity is complete or the package is outside active storage.");
                }
            }
            reservePackage(conn, order, available, customPricePerKg, perEuro, userId, now);
            recalculateTotals(conn, orderId, order.currencyDecimals());
            return available;
        });

        Order order = orderDao.findById(orderId).orElseThrow();
        LOG.info("Added package {} to order {}", pkg.qrCode(), order.orderNumber());
        if (notificationService != null && order.deliveryDate() == null) {
            String title = "Collect for " + order.orderNumber();
            String msg = "Collect " + pkg.qrCode() + " from " + pkg.locationCode()
                    + " to " + (order.dispatchLocationCode() != null ? order.dispatchLocationCode() : "Dispatch Zone")
                    + " for " + order.customerName() + ".";
            if (order.assignedForkliftId() != null) {
                notificationService.notifyUser(order.assignedForkliftId(),
                        hu.due.rewear.model.AppNotification.CAT_ORDER_STAGING,
                        title, msg, hu.due.rewear.ui.MainFrame.VIEW_STAGING);
            } else {
                notificationService.notifyRoles(
                        java.util.Set.of(hu.due.rewear.model.RoleCode.DELIVERY_DRIVER),
                        hu.due.rewear.model.AppNotification.CAT_ORDER_STAGING,
                        title, msg, hu.due.rewear.ui.MainFrame.VIEW_STAGING);
            }
        }
        return order;
    }

    private void reservePackage(Connection conn, Order order, InventoryPackage pkg, BigDecimal customPricePerKg,
                                BigDecimal perEuro, long userId, LocalDateTime now) throws SQLException {
        int decimals = order.currencyDecimals();
        BigDecimal price = customPricePerKg != null ? customPricePerKg
                : listPrice(pkg, order.effectiveCurrencyCode(), perEuro);
        if (price == null && customPricePerKg == null) {
            throw noListPrice(order.effectiveCurrencyCode());
        }
        if (price.signum() < 0) {
            throw UserFacingException.invalidInput("error.order.price_non_negative", "Price per kg must be >= 0");
        }
        BigDecimal unitPrice = CurrencyDef.priceRounded(price, decimals);
        BigDecimal lineTotal = CurrencyDef.priceRounded(pkg.weightKg().multiply(unitPrice), decimals);
        if (!packageDao.transition(conn, pkg.id(), PackageStatus.IN_STOCK, PackageStatus.RESERVED, now)) {
            throw UserFacingException.invalidState("error.order.package_not_in_stock",
                    "Package " + pkg.qrCode() + " is no longer in stock.", pkg.qrCode());
        }
        orderItemDao.insert(conn, order.id(), pkg.id(), unitPrice, lineTotal);
        movementDao.insert(conn, pkg.id(), MovementType.RESERVE, pkg.locationId(), pkg.locationId(), userId,
                "Reserved for " + order.orderNumber(), now);
    }

    /** Assigns a Forklift Driver and target Collection/Dispatch Zone to an order and notifies that driver. */
    public Order assignForkliftAndDock(long orderId, Long forkliftUserId, Long dispatchLocationId) {
        Order updated = db.executeInImmediateTransaction(conn -> {
            Order order = requireOrder(conn, orderId);
            if (order.deliveryDate() != null && (order.status() != OrderStatus.DRAFT)) {
                throw UserFacingException.invalidState("error.order.collection_before_packing",
                        "Change collection assignment before the order starts packing.");
            }
            if (forkliftUserId != null) {
                try (var ps = conn.prepareStatement("""
                        SELECT 1 FROM users u JOIN roles r ON r.id=u.role_id WHERE u.id=? AND u.active=1 AND r.code='DELIVERY_DRIVER'
                        """)) {
                    ps.setLong(1, forkliftUserId);
                    try (var rows = ps.executeQuery()) {
                        if (!rows.next()) {
                            throw UserFacingException.invalidInput("error.order.driver_required",
                                    "Select an active forklift driver.");
                        }
                    }
                }
            }
            if (dispatchLocationId != null) {
                try (var ps = conn.prepareStatement("SELECT 1 FROM warehouse_locations WHERE id=? AND active=1 AND location_type='DISPATCH_ZONE'")) {
                    ps.setLong(1, dispatchLocationId);
                    try (var rows = ps.executeQuery()) {
                        if (!rows.next()) {
                            throw UserFacingException.invalidInput("error.order.dock_required",
                                    "Select an active collection dock.");
                        }
                    }
                }
            }
            orderDao.updateAssignment(conn, orderId, forkliftUserId, dispatchLocationId);
            return requireOrder(conn, orderId);
        });
        if (notificationService != null && forkliftUserId != null && updated.deliveryDate() == null) {
            String dock = updated.dispatchLocationCode() != null ? updated.dispatchLocationCode() : "Dispatch Zone";
            notificationService.notifyUser(forkliftUserId,
                    hu.due.rewear.model.AppNotification.CAT_ORDER_STAGING,
                    "Assigned Order: " + updated.orderNumber(),
                    "Collect packages for " + updated.orderNumber() + " (" + updated.customerName() + ") and stage at " + dock + ".",
                    hu.due.rewear.ui.MainFrame.VIEW_STAGING);
        }
        return updated;
    }

    /** Marks that the customer has arrived on site for pickup and alerts Managers &amp; the assigned Forklift Driver. */
    public Order markCustomerArrived(long orderId) {
        boolean recorded = orderDao.recordCustomerArrival(orderId, BusinessClock.now());
        Order updated = orderDao.findById(orderId)
                .orElseThrow(() -> new IllegalArgumentException("Order not found: " + orderId));
        if (!recorded && (updated.status() == OrderStatus.SHIPPED || updated.status() == OrderStatus.CANCELLED)) {
            throw UserFacingException.invalidState("error.order.cannot_arrive_status",
                    "Cannot mark customer arrived for order in status: " + updated.status(),
                    UserFacingException.key("status.order." + updated.status().name()));
        }
        if (recorded && notificationService != null) {
            String dock = updated.dispatchLocationCode() != null ? updated.dispatchLocationCode() : "DOCK-01";
            notificationService.notifyRoles(
                    java.util.Set.of(hu.due.rewear.model.RoleCode.MANAGER, hu.due.rewear.model.RoleCode.ADMIN, hu.due.rewear.model.RoleCode.SUPER_ADMIN),
                    hu.due.rewear.model.AppNotification.CAT_ORDER_READY,
                    "CUSTOMER ARRIVED: " + updated.orderNumber(),
                    updated.customerName() + " has arrived for pickup (" + updated.orderNumber() + " at " + dock + "). Scan all items to hand over.",
                    hu.due.rewear.ui.MainFrame.VIEW_ORDERS);
            if (updated.assignedForkliftId() != null) {
                notificationService.notifyUser(updated.assignedForkliftId(),
                        hu.due.rewear.model.AppNotification.CAT_ORDER_READY,
                        "CUSTOMER ARRIVED: " + updated.orderNumber(),
                        updated.customerName() + " is here! Ensure all packages for " + updated.orderNumber() + " are at " + dock + ".",
                        hu.due.rewear.ui.MainFrame.VIEW_STAGING);
            }
        }
        return updated;
    }

    /**
     * Manager scans a package barcode/QR code during customer handover to verify it belongs to this order.
     */
    public OrderItem scanOrderItemForHandover(long orderId, String rawQrCode, long managerUserId) {
        if (rawQrCode == null || rawQrCode.isBlank()) {
            throw UserFacingException.invalidInput("error.order.scan_qr_required", "Scan or enter a package QR code.");
        }
        String code = rawQrCode.trim();
        return db.executeInImmediateTransaction(conn -> {
            Order order = orderDao.findById(conn, orderId)
                    .orElseThrow(() -> new IllegalArgumentException("Order not found: " + orderId));
            if (order.status() != OrderStatus.DRAFT && order.status() != OrderStatus.PACKING) {
                throw UserFacingException.invalidState("error.order.not_open_handover",
                        "Order is not open for handover (status: " + order.status() + ").",
                        UserFacingException.key("status.order." + order.status().name()));
            }
            if (!order.isCustomerArrived()) {
                throw UserFacingException.invalidState("error.order.arrive_before_scan",
                        "Mark the customer as arrived before scanning packages.");
            }
            if (order.deliveryDate() != null) {
                requireAssignedCollection(order);
                requireDemandComplete(conn, order);
            }
            verifyHandoverActor(conn, order, managerUserId);
            Supplier<IllegalArgumentException> outsideOrder = () -> new IllegalArgumentException(
                    "Package " + code + " does not belong to order " + order.orderNumber() + ".");
            InventoryPackage pkg = packageDao.findByQrCode(conn, code).orElseThrow(outsideOrder);
            OrderItem match = orderItemDao.findByOrderId(conn, orderId).stream()
                    .filter(item -> item.packageId() == pkg.id())
                    .findFirst()
                    .orElseThrow(outsideOrder);
            validatePickupPackage(order, pkg);
            if (match.handoverScanned()) {
                return match;
            }
            orderItemDao.markHandoverScanned(conn, match.id(), true);
            movementDao.insert(conn, match.packageId(), MovementType.SCAN_VERIFY,
                    pkg.locationId(), pkg.locationId(), managerUserId,
                    "Customer handover scan verified for " + order.orderNumber(), BusinessClock.now());
            return orderItemDao.findByOrderId(conn, orderId).stream()
                    .filter(item -> item.id() == match.id()).findFirst().orElseThrow();
        });
    }

    /**
     * Completes customer handover and ships the order ONLY after 100% of allocated packages have been scanned.
     */
    public Order completeVerifiedHandover(long orderId, long managerUserId) {
        return changeOrderStatus(orderId, OrderStatus.SHIPPED, managerUserId, true);
    }

    private static void verifyHandoverActor(Connection conn, Order order, long userId) throws SQLException {
        try (var ps = conn.prepareStatement("""
                SELECT r.code FROM users u JOIN roles r ON r.id=u.role_id WHERE u.id=? AND u.active=1
                """)) {
            ps.setLong(1, userId);
            try (var rows = ps.executeQuery()) {
                if (rows.next()) {
                    String role = rows.getString(1);
                    if (role.equals("ADMIN") || role.equals("SUPER_ADMIN") || role.equals("MANAGER")
                            || (role.equals("DELIVERY_DRIVER") && Objects.equals(order.assignedForkliftId(), userId))) return;
                }
            }
        }
        throw UserFacingException.invalidState("error.order.verify_loading_permission",
                "Only warehouse management and the assigned fulfilment driver can verify loading.");
    }

    private static void validatePickupPackage(Order order, InventoryPackage pkg) {
        if (pkg.status() != PackageStatus.RESERVED) {
            throw UserFacingException.invalidState("error.order.package_not_reserved",
                    "Package " + pkg.qrCode() + " is no longer reserved.", pkg.qrCode());
        }
        if (order.dispatchLocationId() != null && pkg.locationId() != order.dispatchLocationId()) {
            throw UserFacingException.invalidState("error.order.package_wrong_dock",
                    "Package " + pkg.qrCode() + " must be at " + order.dispatchLocationCode() + ".",
                    pkg.qrCode(), order.dispatchLocationCode());
        }
    }

    public Order changeOrderCurrency(long orderId, CurrencyCode targetCurrency) {
        return changeOrderCurrency(orderId, targetCurrency != null ? targetCurrency.name() : "EUR");
    }

    /**
     * The lines whose price is not the list price: someone agreed them, so a change of currency must not
     * replace them without asking.
     */
    public List<AgreedPrice> agreedPrices(long orderId, String targetCurrencyCode) {
        String target = targetCurrencyCode.trim().toUpperCase(Locale.ROOT);
        String current = currencyOf(orderId);
        BigDecimal oldPerEuro = perEuro(current);
        BigDecimal newPerEuro = perEuro(target);
        return db.executeInTransaction(conn -> {
            List<AgreedPrice> agreed = new ArrayList<>();
            for (OrderItem item : orderItemDao.findByOrderId(conn, orderId)) {
                InventoryPackage pkg = packageDao.findById(conn, item.packageId()).orElseThrow();
                if (isAgreed(item, listPrice(pkg, current, oldPerEuro))) {
                    agreed.add(new AgreedPrice(item.id(), item.packageQrCode(), item.pricePerKg(),
                            listPrice(pkg, target, newPerEuro)));
                }
            }
            return agreed;
        });
    }

    /** A price that cannot be shown to be the list price is treated as agreed. */
    private static boolean isAgreed(OrderItem item, BigDecimal listPrice) {
        return listPrice == null || item.pricePerKg().compareTo(listPrice) != 0;
    }

    public Order changeOrderCurrency(long orderId, String targetCurrencyCode) {
        return changeOrderCurrency(orderId, targetCurrencyCode, Map.of());
    }

    /**
     * Switches an open (DRAFT / PACKING) order to any active currency. Lines at list price move to the list
     * price in the new currency.
     *
     * @param agreedInNewCurrency order item id to price per kg, one for every line of {@link #agreedPrices}
     */
    public Order changeOrderCurrency(long orderId, String targetCurrencyCode,
                                     Map<Long, BigDecimal> agreedInNewCurrency) {
        requireOrderManager();
        String cur = (targetCurrencyCode != null && !targetCurrencyCode.isBlank())
                ? targetCurrencyCode.trim().toUpperCase(Locale.ROOT) : "EUR";
        int decimals = CurrencyDef.defaultDecimalsFor(cur);
        String current = currencyOf(orderId);
        BigDecimal oldPerEuro = perEuro(current);
        BigDecimal newPerEuro = perEuro(cur);
        return db.executeInImmediateTransaction(conn -> {
            Order order = requireOrder(conn, orderId);
            if (order.status() != OrderStatus.DRAFT && order.status() != OrderStatus.PACKING) {
                throw UserFacingException.invalidState("error.order.cannot_change_currency_status",
                        "Cannot change currency for order in status: " + order.status(),
                        UserFacingException.key("status.order." + order.status().name()));
            }
            if (order.effectiveCurrencyCode().equalsIgnoreCase(cur)) {
                return order;
            }
            requireNoActiveInvoice(conn, orderId);
            requireNoActiveAdvance(conn, orderId);
            orderDao.updateCurrency(conn, orderId, cur);
            for (OrderItem item : orderItemDao.findByOrderId(conn, orderId)) {
                InventoryPackage pkg = packageDao.findById(conn, item.packageId()).orElseThrow();
                BigDecimal unitPrice = agreedInNewCurrency.get(item.id());
                if (unitPrice == null) {
                    boolean sameCurrency = order.effectiveCurrencyCode().equalsIgnoreCase(current);
                    if (!sameCurrency || isAgreed(item, listPrice(pkg, current, oldPerEuro))) {
                        throw UserFacingException.invalidState("error.order.agreed_price_needed",
                                "Enter the new price for " + item.packageQrCode() + ".", item.packageQrCode());
                    }
                    unitPrice = listPrice(pkg, cur, newPerEuro);
                    if (unitPrice == null) {
                        throw noListPrice(cur);
                    }
                } else if (unitPrice.signum() < 0) {
                    throw UserFacingException.invalidInput("error.order.price_non_negative", "Price per kg must be >= 0");
                }
                BigDecimal rounded = CurrencyDef.priceRounded(unitPrice, decimals);
                orderItemDao.updateItemPricing(conn, item.id(), rounded,
                        CurrencyDef.priceRounded(pkg.weightKg().multiply(rounded), decimals));
            }
            recalculateTotals(conn, orderId, decimals);
            LOG.info("Changed order {} currency to {}", order.orderNumber(), cur);
            return requireOrder(conn, orderId);
        });
    }

    /**
     * Updates the negotiated unit price per kg for a single allocated package on an open
     * ({@code DRAFT} / {@code PACKING}) order and atomically recalculates the line &amp; order totals.
     */
    public Order updateOrderItemPrice(long orderId, long orderItemId, BigDecimal newPricePerKg) {
        requireOrderManager();
        if (newPricePerKg == null || newPricePerKg.compareTo(BigDecimal.ZERO) < 0) {
            throw UserFacingException.invalidInput("error.order.price_non_negative", "Price per kg must be >= 0");
        }
        return db.executeInImmediateTransaction(conn -> {
            Order order = requireOrder(conn, orderId);
            if (order.status() != OrderStatus.DRAFT && order.status() != OrderStatus.PACKING) {
                throw UserFacingException.invalidState("error.order.cannot_edit_prices_status",
                        "Cannot edit prices on order in status: " + order.status(),
                        UserFacingException.key("status.order." + order.status().name()));
            }
            requireNoActiveInvoice(conn, orderId);
            OrderItem target = orderItemDao.findByOrderId(conn, orderId).stream()
                    .filter(i -> i.id() == orderItemId)
                    .findFirst()
                    .orElseThrow(() -> new IllegalArgumentException("Order item not found: " + orderItemId));
            int decimals = order.currencyDecimals();
            BigDecimal roundedUnit = CurrencyDef.priceRounded(newPricePerKg, decimals);
            BigDecimal lineTotal = CurrencyDef.priceRounded(target.weightKg().multiply(roundedUnit), decimals);
            orderItemDao.updateItemPricing(conn, orderItemId, roundedUnit, lineTotal);
            recalculateTotals(conn, orderId, decimals);
            LOG.info("Updated item {} on order {} to {} {}/kg", target.packageQrCode(),
                    order.orderNumber(), roundedUnit, order.effectiveCurrencyCode());
            return requireOrder(conn, orderId);
        });
    }

    public Order removeItemFromOrder(long orderId, long orderItemId, long userId) {
        LocalDateTime now = BusinessClock.now();
        // Read and write in one writer transaction: the order may have shipped, or the package been quarantined by a
        // stocktake, between the screen showing the line and this click.
        return db.executeInImmediateTransaction(conn -> {
            Order order = orderDao.findById(conn, orderId)
                    .orElseThrow(() -> new IllegalArgumentException("Order not found: " + orderId));
            if (order.status() != OrderStatus.DRAFT && order.status() != OrderStatus.PACKING) {
                throw UserFacingException.invalidState("error.order.cannot_modify_status",
                        "Cannot modify order in status: " + order.status(),
                        UserFacingException.key("status.order." + order.status().name()));
            }
            requireNoActiveInvoice(conn, orderId);
            OrderItem target = orderItemDao.findByOrderId(conn, orderId).stream()
                    .filter(i -> i.id() == orderItemId)
                    .findFirst()
                    .orElseThrow(() -> new IllegalArgumentException("Order item not found: " + orderItemId));
            InventoryPackage pkg = packageDao.findById(conn, target.packageId()).orElseThrow();
            orderItemDao.deleteById(conn, orderItemId);
            // Only a package the order was holding goes back on sale. One the stocktake set aside stays aside
            // until somebody decides about it.
            if (packageDao.transition(conn, pkg.id(), PackageStatus.RESERVED, PackageStatus.IN_STOCK, now)) {
                movementDao.insert(conn, pkg.id(), MovementType.RELEASE, pkg.locationId(), pkg.locationId(),
                        userId, "Released from " + order.orderNumber(), now);
            }
            recalculateTotals(conn, orderId, order.currencyDecimals());
            return orderDao.findById(conn, orderId).orElseThrow();
        });
    }

    /**
     * Atomically transitions an order between any linear lifecycle status (DRAFT, PACKING, SHIPPED, CANCELLED),
     * including reversing SHIPPED -> PACKING/DRAFT (re-reserving packages) and restoring CANCELLED -> DRAFT/PACKING
     * when all allocated packages are still IN_STOCK.
     */
    public Order changeOrderStatus(long orderId, OrderStatus targetStatus, long userId) {
        Order result = changeOrderStatus(orderId, targetStatus, userId, false);
        if (notificationService != null && result.deliveryDate() != null && targetStatus == OrderStatus.PACKING) {
            notificationService.publishCommitted();
        }
        return result;
    }

    private Order changeOrderStatus(long orderId, OrderStatus targetStatus, long userId, boolean verifiedHandover) {
        return changeOrderStatus(orderId, targetStatus, userId, verifiedHandover, null);
    }

    private Order changeOrderStatus(long orderId, OrderStatus targetStatus, Long actorUserId,
                                    boolean verifiedHandover, Consumer<Order> precheck) {
        LocalDateTime now = BusinessClock.now();
        return db.executeInImmediateTransaction(conn -> {
            Order order = orderDao.findById(conn, orderId)
                    .orElseThrow(() -> new IllegalArgumentException("Order not found: " + orderId));
            if (precheck != null) {
                precheck.accept(order);
            }
            long userId = actorUserId != null ? actorUserId : order.createdBy();
            OrderStatus current = order.status();
            if (current == targetStatus) {
                return order;
            }
            // Cancelling, and bringing back an order that was shipped or cancelled.
            if (targetStatus == OrderStatus.CANCELLED || current == OrderStatus.CANCELLED
                    || current == OrderStatus.SHIPPED) {
                requireOrderManager();
            }
            if (current == OrderStatus.SHIPPED || targetStatus == OrderStatus.CANCELLED) {
                requireNoActiveInvoice(conn, orderId);
            }
            if (targetStatus == OrderStatus.CANCELLED) {
                requireNoActiveAdvance(conn, orderId);
            }
            if (current == OrderStatus.SHIPPED && targetStatus == OrderStatus.CANCELLED) {
                // The packages are on a lorry. Cancelling would put them back on sale; reopening the shipment
                // first brings them back as reserved, and only then can the order be cancelled.
                throw UserFacingException.invalidState("error.order.reopen_before_cancel",
                        "A shipped order is reopened before it is cancelled.");
            }
            List<OrderItem> items = orderItemDao.findByOrderId(conn, orderId);
            if ((targetStatus == OrderStatus.PACKING || targetStatus == OrderStatus.SHIPPED) && items.isEmpty()) {
                throw UserFacingException.invalidState("error.order.empty_transition",
                        "Cannot transition an empty order to " + targetStatus,
                        UserFacingException.key("status.order." + targetStatus.name()));
            }
            if (order.deliveryDate() != null && (targetStatus == OrderStatus.PACKING || targetStatus == OrderStatus.SHIPPED)) {
                requireAssignedCollection(order);
                requireDemandComplete(conn, order);
            }
            if (targetStatus == OrderStatus.SHIPPED && (verifiedHandover || order.deliveryDate() != null)) {
                verifyHandoverActor(conn, order, userId);
                if (!order.isCustomerArrived()) {
                    throw UserFacingException.invalidState("error.order.arrive_before_ship",
                            "Mark the customer as arrived before shipping.");
                }
            }
            boolean requiresScans = verifiedHandover || order.deliveryDate() != null || order.assignedForkliftId() != null
                    || order.dispatchLocationId() != null || order.isCustomerArrived();
            if (targetStatus == OrderStatus.SHIPPED && requiresScans
                    && (current == OrderStatus.CANCELLED || items.stream().anyMatch(item -> !item.handoverScanned()))) {
                throw UserFacingException.invalidState("error.order.handover_scan_incomplete",
                        "Complete the QR scan for every package in the pickup handover before shipping.");
            }
            // If restoring from CANCELLED, verify all allocated packages are still IN_STOCK atomically inside the write tx
            if (current == OrderStatus.CANCELLED) {
                for (OrderItem item : items) {
                    InventoryPackage pkg = packageDao.findById(conn, item.packageId()).orElseThrow();
                    if (pkg.status() != PackageStatus.IN_STOCK) {
                        throw UserFacingException.invalidState("error.order.cannot_restore_package",
                                "Cannot restore order: package " + pkg.qrCode()
                                        + " is currently " + pkg.status(), pkg.qrCode());
                    }
                }
            }

            if (targetStatus == OrderStatus.SHIPPED) {
                for (OrderItem item : items) {
                    InventoryPackage pkg = packageDao.findById(conn, item.packageId()).orElseThrow();
                    if (requiresScans) {
                        validatePickupPackage(order, pkg);
                    } else if (current != OrderStatus.CANCELLED && pkg.status() != PackageStatus.RESERVED) {
                        throw UserFacingException.invalidState("error.order.package_not_reserved",
                                "Package " + pkg.qrCode() + " is no longer reserved.", pkg.qrCode());
                    }
                    PackageStatus from = current == OrderStatus.CANCELLED ? PackageStatus.IN_STOCK : PackageStatus.RESERVED;
                    if (!packageDao.transition(conn, pkg.id(), from, PackageStatus.SHIPPED, now)) {
                        throw UserFacingException.invalidState("error.order.package_status_conflict",
                                "Package " + pkg.qrCode() + " is " + pkg.status()
                                        + ", not " + from + ", and cannot be shipped.",
                                pkg.qrCode(), UserFacingException.key("status.package." + pkg.status().name()));
                    }
                    movementDao.insert(conn, pkg.id(), MovementType.SHIP, pkg.locationId(), null,
                            userId, "Shipped on " + order.orderNumber(), now);
                }
                orderDao.updateStatus(conn, orderId, OrderStatus.SHIPPED, now);
            } else if (targetStatus == OrderStatus.CANCELLED) {
                orderItemDao.clearHandoverScans(conn, orderId);
                for (OrderItem item : items) {
                    InventoryPackage pkg = packageDao.findById(conn, item.packageId()).orElseThrow();
                    // Only what the order held goes back on sale; a package the stocktake quarantined stays put.
                    if (packageDao.transition(conn, pkg.id(), PackageStatus.RESERVED, PackageStatus.IN_STOCK, now)) {
                        movementDao.insert(conn, pkg.id(), MovementType.RELEASE, pkg.locationId(), pkg.locationId(),
                                userId, "Order " + order.orderNumber() + " cancelled", now);
                    }
                }
                orderDao.updateStatus(conn, orderId, OrderStatus.CANCELLED, null);
            } else {
                // Target is DRAFT or PACKING
                if (current == OrderStatus.SHIPPED || current == OrderStatus.CANCELLED) {
                    orderItemDao.clearHandoverScans(conn, orderId);
                    String reason = current == OrderStatus.SHIPPED
                            ? "Shipment reverted on " + order.orderNumber()
                            : "Order " + order.orderNumber() + " restored";
                    for (OrderItem item : items) {
                        InventoryPackage pkg = packageDao.findById(conn, item.packageId()).orElseThrow();
                        PackageStatus from = current == OrderStatus.SHIPPED ? PackageStatus.SHIPPED : PackageStatus.IN_STOCK;
                        if (!packageDao.transition(conn, pkg.id(), from, PackageStatus.RESERVED, now)) {
                            throw UserFacingException.invalidState("error.order.package_status_conflict",
                                    "Package " + pkg.qrCode() + " is " + pkg.status()
                                            + ", not " + from + ", so the order cannot be reopened.",
                                    pkg.qrCode(), UserFacingException.key("status.package." + pkg.status().name()));
                        }
                        movementDao.insert(conn, pkg.id(), MovementType.RESERVE, pkg.locationId(), pkg.locationId(),
                                userId, reason, now);
                    }
                }
                orderDao.updateStatus(conn, orderId, targetStatus, null);
                if (order.deliveryDate() != null && targetStatus == OrderStatus.PACKING) recordScheduledCollection(conn, order);
            }
            LOG.info("Order {} status changed {} -> {} by userId={}", order.orderNumber(), current, targetStatus, userId);
            return orderDao.findById(conn, orderId).orElseThrow();
        });
    }

    /** Money already invoiced as a prepayment is in the order's currency and belongs to the order. */
    private void requireNoActiveAdvance(Connection conn, long orderId) throws SQLException {
        if (!invoiceDao.findActiveAdvances(conn, orderId).isEmpty()) {
            throw UserFacingException.invalidState("error.order.active_advance",
                    "This order has a prepayment invoice. Reverse it with a credit note first.");
        }
    }

    private void requireNoActiveInvoice(Connection conn, long orderId) throws SQLException {
        if (invoiceDao.findActiveForOrder(conn, orderId).isPresent()) {
            throw new ActiveInvoiceException();
        }
    }

    public Order startPacking(long orderId) {
        Order result = changeOrderStatus(orderId, OrderStatus.PACKING, null, false, order -> {
            if (order.status() != OrderStatus.DRAFT) {
                throw UserFacingException.invalidState("error.order.draft_to_packing_only",
                        "Only DRAFT orders can transition to PACKING.");
            }
        });
        if (notificationService != null && result.deliveryDate() != null) {
            notificationService.publishCommitted();
        }
        return result;
    }

    public Order shipOrder(long orderId, long userId) {
        return changeOrderStatus(orderId, OrderStatus.SHIPPED, userId, false, order -> {
            if (order.status() != OrderStatus.DRAFT && order.status() != OrderStatus.PACKING) {
                throw UserFacingException.invalidState("error.order.cannot_ship_status",
                        "Cannot ship order in status: " + order.status(),
                        UserFacingException.key("status.order." + order.status().name()));
            }
        });
    }

    public Order cancelOrder(long orderId, long userId) {
        return changeOrderStatus(orderId, OrderStatus.CANCELLED, userId, false, order -> {
            if (order.status() != OrderStatus.DRAFT && order.status() != OrderStatus.PACKING) {
                throw UserFacingException.invalidState("error.order.cannot_cancel_status",
                        "Cannot cancel order in status: " + order.status(),
                        UserFacingException.key("status.order." + order.status().name()));
            }
        });
    }

    /**
     * Recomputes an order's totals. The weight is a measurement and SQL may add it up, but the money is
     * summed here with exact decimals: SQLite would add the line totals as floating point numbers.
     */
    private void recalculateTotals(Connection conn, long orderId, int decimals) throws SQLException {
        String sql = """
                SELECT ip.weight_kg AS weight, oi.line_total AS line_total
                FROM order_items oi
                JOIN inventory_packages ip ON ip.id = oi.package_id
                WHERE oi.order_id = ?
                """;
        BigDecimal totalW = BigDecimal.ZERO;
        BigDecimal totalP = BigDecimal.ZERO;
        try (var ps = conn.prepareStatement(sql)) {
            ps.setLong(1, orderId);
            try (var rs = ps.executeQuery()) {
                while (rs.next()) {
                    totalW = totalW.add(hu.due.rewear.dao.ExactDecimal.get(rs, "weight"));
                    totalP = totalP.add(hu.due.rewear.dao.ExactDecimal.get(rs, "line_total"));
                }
            }
        }
        orderDao.updateTotals(conn, orderId, totalW, CurrencyDef.priceRounded(totalP, decimals));
    }
}
