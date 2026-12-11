package hu.due.rewear.service;

import java.util.ArrayList;
import hu.due.rewear.config.DatabaseManager;
import hu.due.rewear.dao.CustomerDao;
import hu.due.rewear.dao.FinanceConfigDao;
import hu.due.rewear.dao.InvoiceDao;
import hu.due.rewear.dao.OrderDao;
import hu.due.rewear.dao.OrderItemDao;
import hu.due.rewear.i18n.I18nManager;
import hu.due.rewear.i18n.LocalizedError;
import hu.due.rewear.i18n.UserFacingException;
import hu.due.rewear.model.CompanyProfile;
import hu.due.rewear.model.CurrencyCode;
import hu.due.rewear.model.CurrencyDef;
import hu.due.rewear.model.Customer;
import hu.due.rewear.model.FinancialSummary;
import hu.due.rewear.model.Invoice;
import hu.due.rewear.model.InvoiceCategory;
import hu.due.rewear.model.InvoiceDirection;
import hu.due.rewear.model.InvoiceEvent;
import hu.due.rewear.model.InvoiceItem;
import hu.due.rewear.model.InvoiceStatus;
import hu.due.rewear.model.Order;
import hu.due.rewear.model.OrderItem;
import hu.due.rewear.model.OrderStatus;
import hu.due.rewear.model.PartnerType;
import hu.due.rewear.model.TaxType;
import hu.due.rewear.util.BusinessClock;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.SQLException;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Set;
import java.util.Map;
import java.util.Optional;
import java.util.Locale;

/**
 * Manages multi-currency Outgoing (revenue) and Incoming (expense) invoices with country-aware
 * configurable VAT/Tax types and strictly separated per-currency financial summaries (no forced FX conversion).
 */
public final class InvoiceService {

    private static final Logger LOG = LoggerFactory.getLogger(InvoiceService.class);
    public static final BigDecimal DEFAULT_VAT_RATE = new BigDecimal("27.00");

    private static final java.util.regex.Pattern GENERATED_OUTGOING_NUMBER =
            java.util.regex.Pattern.compile("(?:INV-OUT|CN)-[0-9]{4}-", java.util.regex.Pattern.CASE_INSENSITIVE);

    /**
     * Where issued documents are announced for tax reporting. It starts as a no-op so that invoicing works on
     * its own, and the application context replaces it with the NAV integration once that is built.
     */
    private InvoiceReportingHook reportingHook = InvoiceReportingHook.NONE;
    private final ExchangeRates exchangeRates;

    /** Immutable line item input for multi-line manual invoice creation. */
    public record InvoiceLineInput(String description, BigDecimal quantity, String unit, BigDecimal unitPrice) {
    }

    public record ReviewedOrder(Order order, Customer customer, List<OrderItem> items) {
        public ReviewedOrder {
            items = List.copyOf(items);
        }
    }

    public static final class OrderChangedException extends IllegalStateException
            implements LocalizedError {
        public OrderChangedException() {
            super("The order changed while the invoice was open.");
        }

        @Override
        public String messageKey() {
            return "error.invoice.order_changed";
        }

        @Override
        public Object[] messageArgs() {
            return new Object[0];
        }
    }

    public static final class InvalidVatException extends IllegalArgumentException
            implements LocalizedError {
        private final String messageKey;

        private InvalidVatException(String messageKey, String message) {
            super(message);
            this.messageKey = messageKey;
        }

        @Override
        public String messageKey() {
            return messageKey;
        }

        @Override
        public Object[] messageArgs() {
            return new Object[0];
        }
    }

    public record ManualPartner(Long id, String name, String taxNumber, String address, String email,
                                String country, boolean allowBoth) { }

    public record ManualEntry(InvoiceDirection direction, InvoiceCategory category, String invoiceNumber,
                              ManualPartner partner, List<InvoiceLineInput> lines, BigDecimal totalNet,
                              TaxType tax, String currency, LocalDate issueDate, LocalDate dueDate,
                              InvoiceStatus status, long userId, Path attachment) { }

    private final DatabaseManager db;
    private final InvoiceDao invoiceDao;
    private final OrderDao orderDao;
    private final OrderItemDao orderItemDao;
    private final CustomerDao customerDao;
    private final FinanceConfigDao financeConfigDao;
    private final InvoiceArchiveService archive;
    private final SessionContext session;
    private final Access access;

    /**
     * Decides whether a user may carry out money actions on invoices. The application wires this to the
     * Invoices module of the role matrix, so the service enforces exactly what the screen shows rather
     * than trusting that only the right people can open it.
     */
    @FunctionalInterface
    public interface Access {
        boolean mayManage(long userId);
    }

    public InvoiceService(DatabaseManager db,
                          InvoiceDao invoiceDao,
                          OrderDao orderDao,
                          OrderItemDao orderItemDao,
                          CustomerDao customerDao,
                          FinanceConfigDao financeConfigDao,
                          InvoiceArchiveService archive,
                          SessionContext session,
                          Access access,
                          ExchangeRates exchangeRates) {
        this.db = db;
        this.invoiceDao = invoiceDao;
        this.orderDao = orderDao;
        this.orderItemDao = orderItemDao;
        this.customerDao = customerDao;
        this.financeConfigDao = financeConfigDao;
        this.archive = archive;
        this.session = java.util.Objects.requireNonNull(session, "session");
        this.access = java.util.Objects.requireNonNull(access, "access");
        this.exchangeRates = java.util.Objects.requireNonNull(exchangeRates, "exchangeRates");
    }

    /** Whether this user may change invoice statuses and issue credit notes. */
    public boolean mayManage(long userId) {
        return access.mayManage(userId);
    }

    private long requireAccess(long userId) {
        return session.requireAuthorizedActor(userId, access::mayManage, "You do not have access to invoice actions.");
    }

    /**
     * Resolves the automatic tax type for a partner's country:
     * Hungary (HU) -> HU-27 (27%), other EU countries (AT, SK, DE, ...) -> EU-0 (0%), Non-EU -> EXPORT-0 (0%).
     */
    public TaxType resolveDefaultTaxForCustomer(Customer customer) {
        String country = customer != null ? customer.effectiveCountryCode() : "HU";
        return financeConfigDao.resolveSalesTaxType(country);
    }

    /** Changing how the whole company charges VAT is the Super Admin's decision alone. */
    public void setVatTreatment(hu.due.rewear.model.VatTreatment treatment) {
        if (!session.isSuperAdmin()) {
            throw UserFacingException.invalidState("error.invoice.vat_treatment_denied",
                    "Only a Super Admin may change the company VAT treatment.");
        }
        financeConfigDao.saveVatTreatment(java.util.Objects.requireNonNull(treatment, "treatment"));
    }

    /** Auto-resolves tax type from the order customer's country. */
    public Invoice ensureInvoiceForOrder(long orderId, long userId) {
        return ensureInvoiceForOrder(orderId, (TaxType) null, userId);
    }

    /** Backwards-compatible overload accepting an explicit VAT rate. */
    public Invoice ensureInvoiceForOrder(long orderId, BigDecimal vatRate, long userId) {
        if (vatRate == null) {
            return ensureInvoiceForOrder(orderId, (TaxType) null, userId);
        }
        long actor = requireAccess(userId);
        return saveOrderInvoice(reviewOrder(orderId), configuredTaxForRate(normalizeVatRate(vatRate)), actor, null);
    }

    /**
     * Returns the existing outgoing invoice for an order (refreshing its lines, currency and tax type while in DRAFT),
     * or creates a new Outgoing invoice populated from the order and customer data in the order's currency.
     */
    public Invoice ensureInvoiceForOrder(long orderId, TaxType chosenTax, long userId) {
        long actor = requireAccess(userId);
        return saveOrderInvoice(reviewOrder(orderId), chosenTax, actor, null);
    }

    public ReviewedOrder reviewOrder(long orderId) {
        return db.executeInTransaction(conn -> reviewOrder(conn, orderId));
    }

    private ReviewedOrder reviewOrder(Connection conn, long orderId) throws SQLException {
        Order order = orderDao.findById(conn, orderId)
                .orElseThrow(() -> new IllegalArgumentException("Order not found: " + orderId));
        Customer customer = customerDao.findById(conn, order.customerId())
                .orElseThrow(() -> new IllegalArgumentException("Customer not found: " + order.customerId()));
        return new ReviewedOrder(order, customer, orderItemDao.findByOrderId(conn, orderId));
    }

    public Invoice saveReviewedOrder(ReviewedOrder reviewed, TaxType chosenTax, long userId) {
        return saveReviewedOrder(reviewed, chosenTax, userId, null);
    }

    /** @param rate the exchange rate chosen after {@link ExchangeRates.Unavailable}, otherwise {@code null} */
    public Invoice saveReviewedOrder(ReviewedOrder reviewed, TaxType chosenTax, long userId, BigDecimal rate) {
        return saveOrderInvoice(reviewed, chosenTax, requireAccess(userId), rate);
    }

    private Invoice saveOrderInvoice(ReviewedOrder reviewed, TaxType chosenTax, long actor, BigDecimal chosenRate) {
        Order order = reviewed.order();
        Customer customer = reviewed.customer();
        List<OrderItem> orderItems = reviewed.items();
        Invoice prior = invoiceDao.findActiveForOrder(order.id()).orElse(null);
        List<Invoice> advances = invoiceDao.findActiveAdvances(order.id());
        TaxType effectiveTax = chosenTax != null ? chosenTax
                : !advances.isEmpty() ? taxOf(advances.get(0), customer)
                        : prior != null ? taxOf(prior, customer) : resolveDefaultTaxForCustomer(customer);
        BigDecimal vatRate = normalizeVatRate(effectiveTax.ratePercent());
        String taxCode = effectiveTax.code();
        String cur = order.effectiveCurrencyCode();
        int decimals = CurrencyDef.invoicePlaces(financeConfigDao.decimalPlacesFor(cur));

        List<OrderLine> lines = orderLines(orderItems, advances, decimals);
        BigDecimal netTotal = lines.stream().map(OrderLine::net).reduce(BigDecimal.ZERO, BigDecimal::add);
        BigDecimal vatAmount = lines.stream().map(line -> CurrencyDef.lineVat(line.net(), vatRate))
                .reduce(BigDecimal.ZERO, BigDecimal::add);
        BigDecimal grossAmount = netTotal.add(vatAmount);

        LocalDate today = BusinessClock.today();
        LocalDate dueDate = today.plusDays(14);
        LocalDateTime now = BusinessClock.now();
        // Asked before the transaction, so a slow answer holds no database lock. An invoice that is already
        // issued is returned as it is and needs no rate.
        BigDecimal exchangeRate = prior != null && prior.status() != InvoiceStatus.DRAFT
                ? prior.exchangeRate()
                : exchangeRates.forInvoice(cur, today, chosenRate);

        return saveWithDocuments(conn -> {
            Invoice existing = invoiceDao.findActiveForOrder(conn, order.id()).orElse(null);
            if (existing != null && existing.status() != InvoiceStatus.DRAFT) return existing.id();
            if (!reviewed.equals(reviewOrder(conn, order.id()))
                    || !advances.equals(invoiceDao.findActiveAdvances(conn, order.id()))) {
                throw new OrderChangedException();
            }
            if (order.status() == OrderStatus.CANCELLED || orderItems.isEmpty()) {
                throw UserFacingException.invalidInput("error.invoice.order_lines_required",
                        "An active order with at least one line is required.");
            }
            requireShipped(order);
            requireSameTax(advances, taxCode);
            if (netTotal.signum() < 0) {
                throw advancesExceed(order, netTotal.negate(), cur);
            }
            validateConfiguredVatPair(conn, taxCode, vatRate);
            if (existing != null) {
                invoiceDao.deleteItemsByInvoiceId(conn, existing.id());
                insertOrderLines(conn, existing.id(), lines);
                invoiceDao.updateAmounts(conn, existing.id(), netTotal, vatRate, taxCode, vatAmount, grossAmount,
                        cur, exchangeRate);
                return existing.id();
            }
            // Nothing is left to collect when the prepayments cover the whole order.
            boolean settled = !advances.isEmpty() && grossAmount.signum() == 0;
            String invNo = invoiceDao.generateNextInvoiceNumber(conn, InvoiceDirection.OUTGOING);
            long id = invoiceDao.insert(conn, invNo, InvoiceDirection.OUTGOING, InvoiceCategory.WHOLESALE_SALES,
                    order.id(), customer.id(), customer.name(), customer.taxNumber(), customer.address(),
                    customer.email(), settled ? InvoiceStatus.PAID : InvoiceStatus.ISSUED, today, dueDate,
                    settled ? today : null, netTotal, vatRate, taxCode, vatAmount, grossAmount, cur,
                    exchangeRate, actor, now);
            insertOrderLines(conn, id, lines);
            reportingHook.onInvoiceIssued(conn, id, actor);
            return id;
        }, true, null, null);
    }

    /** One line of an order invoice; {@code advance} is set on a line that takes an earlier prepayment off. */
    private record OrderLine(String description, BigDecimal quantity, String unit, BigDecimal unitPrice,
                             BigDecimal net, Long advance) {
    }

    private static List<OrderLine> orderLines(List<OrderItem> items, List<Invoice> advances, int decimals) {
        List<OrderLine> lines = new ArrayList<>();
        for (OrderItem item : items) {
            lines.add(new OrderLine(item.packageQrCode() + " (" + item.summaryEn() + ")", item.weightKg(), "kg",
                    CurrencyDef.roundForScale(item.pricePerKg(), decimals),
                    CurrencyDef.roundForScale(item.lineTotal(), decimals), null));
        }
        for (Invoice advance : advances) {
            lines.add(new OrderLine(advanceDeductionText(advance.invoiceNumber()), BigDecimal.ONE.negate(), "db",
                    advance.netAmount(), advance.netAmount().negate(), advance.id()));
        }
        return lines;
    }

    private static String advanceDeductionText(String advanceNumber) {
        return "Levont előleg / Advance: " + advanceNumber;
    }

    private void insertOrderLines(Connection conn, long id, List<OrderLine> lines) throws SQLException {
        for (OrderLine line : lines) {
            invoiceDao.insertItem(conn, id, line.description(), line.quantity(), line.unit(), line.unitPrice(),
                    line.net(), line.advance());
        }
    }

    private TaxType taxOf(Invoice invoice, Customer customer) {
        return financeConfigDao.findTaxTypeByCode(invoice.effectiveTaxTypeCode())
                .orElseGet(() -> resolveDefaultTaxForCustomer(customer));
    }

    private static void requireShipped(Order order) {
        if (order.status() != OrderStatus.SHIPPED) {
            throw UserFacingException.invalidState("error.invoice.not_shipped",
                    "A normal invoice can be issued only after the order has shipped.");
        }
    }

    /** One invoice has one VAT type, so a prepayment and the invoice that takes it off share it. */
    private static void requireSameTax(List<Invoice> advances, String taxCode) {
        for (Invoice advance : advances) {
            if (!advance.effectiveTaxTypeCode().equalsIgnoreCase(taxCode)) {
                throw UserFacingException.invalidInput("error.invoice.advance_tax",
                        "Use the VAT type of the prepayment invoice.", advance.effectiveTaxTypeCode());
            }
        }
    }

    private static IllegalStateException advancesExceed(Order order, BigDecimal over, String currency) {
        return UserFacingException.invalidState("error.invoice.advance_exceeds",
                "The prepayments are more than order " + order.orderNumber() + " is worth.",
                CurrencyDef.formatAmount(over, currency));
    }

    /**
     * Records money received for an order that has not shipped, as a prepayment invoice. To ask for money
     * before it arrives there is the {@linkplain #proForma pro forma}.
     *
     * @param rate the exchange rate chosen after {@link ExchangeRates.Unavailable}, otherwise {@code null}
     */
    public Invoice issueAdvanceInvoice(long orderId, BigDecimal netReceived, TaxType chosenTax, LocalDate receivedOn,
                                       long userId, BigDecimal rate) {
        long actor = requireAccess(userId);
        ReviewedOrder reviewed = reviewOrder(orderId);
        Order order = reviewed.order();
        Customer customer = reviewed.customer();
        String cur = order.effectiveCurrencyCode();
        int decimals = CurrencyDef.invoicePlaces(financeConfigDao.decimalPlacesFor(cur));
        if (netReceived == null || CurrencyDef.roundForScale(netReceived, decimals).signum() <= 0) {
            throw UserFacingException.invalidInput("error.invoice.advance_positive",
                    "The prepayment must be greater than zero.");
        }
        LocalDate today = BusinessClock.today();
        if (receivedOn == null || receivedOn.isAfter(today)) {
            throw UserFacingException.invalidInput("error.invoice.advance_date",
                    "The date received cannot be in the future.");
        }
        BigDecimal net = CurrencyDef.roundForScale(netReceived, decimals);
        TaxType tax = chosenTax != null ? chosenTax : resolveDefaultTaxForCustomer(customer);
        BigDecimal vatRate = normalizeVatRate(tax.ratePercent());
        BigDecimal vat = CurrencyDef.lineVat(net, vatRate);
        BigDecimal exchangeRate = exchangeRates.forInvoice(cur, today, rate);

        return saveWithDocuments(conn -> {
            Order current = reviewOrder(conn, orderId).order();
            if (current.status() != OrderStatus.DRAFT && current.status() != OrderStatus.PACKING
                    || invoiceDao.findActiveForOrder(conn, orderId).isPresent()) {
                throw UserFacingException.invalidState("error.invoice.advance_order_status",
                        "A prepayment invoice is for an order that has not shipped or been invoiced.");
            }
            if (!current.effectiveCurrencyCode().equals(cur)) {
                throw new OrderChangedException();
            }
            List<Invoice> advances = invoiceDao.findActiveAdvances(conn, orderId);
            requireSameTax(advances, tax.code());
            // An order may be paid for in part before anything has been packed for it.
            if (!reviewed.items().isEmpty()) {
                BigDecimal worth = orderLines(reviewed.items(), advances, decimals).stream()
                        .map(OrderLine::net).reduce(BigDecimal.ZERO, BigDecimal::add);
                if (net.compareTo(worth) > 0) {
                    throw advancesExceed(order, net.subtract(worth), cur);
                }
            }
            validateConfiguredVatPair(conn, tax.code(), vatRate);
            String invNo = invoiceDao.generateNextInvoiceNumber(conn, InvoiceDirection.OUTGOING);
            long id = invoiceDao.insert(conn, invNo, InvoiceDirection.OUTGOING, InvoiceCategory.ADVANCE_PAYMENT,
                    orderId, customer.id(), customer.name(), customer.taxNumber(), customer.address(),
                    customer.email(), InvoiceStatus.PAID, today, today, receivedOn,
                    net, vatRate, tax.code(), vat, net.add(vat), cur, exchangeRate, actor, BusinessClock.now());
            invoiceDao.insertItem(conn, id, "Előleg / Prepayment: " + order.orderNumber(), BigDecimal.ONE, "db",
                    net, net);
            reportingHook.onInvoiceIssued(conn, id, actor);
            return id;
        }, true, null, null);
    }

    /** What a pro forma shows: the order as it would be invoiced now. It is not an invoice and is not stored. */
    public record ProForma(Invoice invoice, List<InvoiceItem> items) {
    }

    public ProForma proForma(long orderId) {
        ReviewedOrder reviewed = reviewOrder(orderId);
        Order order = reviewed.order();
        Customer customer = reviewed.customer();
        String cur = order.effectiveCurrencyCode();
        int decimals = CurrencyDef.invoicePlaces(financeConfigDao.decimalPlacesFor(cur));
        List<Invoice> advances = invoiceDao.findActiveAdvances(orderId);
        TaxType tax = !advances.isEmpty() ? taxOf(advances.get(0), customer) : resolveDefaultTaxForCustomer(customer);
        BigDecimal vatRate = normalizeVatRate(tax.ratePercent());
        List<InvoiceItem> items = new ArrayList<>();
        BigDecimal net = BigDecimal.ZERO;
        BigDecimal vat = BigDecimal.ZERO;
        for (OrderLine line : orderLines(reviewed.items(), advances, decimals)) {
            items.add(new InvoiceItem(items.size() + 1L, 0, line.description(), line.quantity(), line.unit(),
                    line.unitPrice(), line.net()));
            net = net.add(line.net());
            vat = vat.add(CurrencyDef.lineVat(line.net(), vatRate));
        }
        LocalDate today = BusinessClock.today();
        Invoice invoice = new Invoice(0, "PF-" + order.orderNumber(), InvoiceDirection.OUTGOING,
                InvoiceCategory.WHOLESALE_SALES, null, order.orderNumber(), customer.id(), customer.name(),
                customer.taxNumber(), customer.address(), customer.email(), InvoiceStatus.DRAFT, today,
                today.plusDays(14), null, net, vatRate, tax.code(), vat, net.add(vat), cur, BigDecimal.ONE, null,
                order.createdBy(), null, BusinessClock.now());
        return new ProForma(invoice, items);
    }

    public Invoice createManualInvoice(InvoiceDirection direction,
                                       InvoiceCategory category,
                                       String optionalInvoiceNumber,
                                       String partnerName,
                                       String partnerTaxNumber,
                                       String partnerAddress,
                                       String partnerEmail,
                                       String itemDescription,
                                       BigDecimal quantity,
                                       String unit,
                                       BigDecimal unitPrice,
                                       BigDecimal vatRate,
                                       LocalDate issueDate,
                                       LocalDate dueDate,
                                       InvoiceStatus status,
                                       long userId) {
        return createManualInvoice(direction, category, optionalInvoiceNumber, null, partnerName,
                partnerTaxNumber, partnerAddress, partnerEmail, itemDescription, quantity, unit,
                unitPrice, vatRate, null,
                "EUR", issueDate, dueDate, status, userId);
    }

    public Invoice createManualInvoice(InvoiceDirection direction,
                                       InvoiceCategory category,
                                       String optionalInvoiceNumber,
                                       Long partnerId,
                                       String partnerName,
                                       String partnerTaxNumber,
                                       String partnerAddress,
                                       String partnerEmail,
                                       String itemDescription,
                                       BigDecimal quantity,
                                       String unit,
                                       BigDecimal unitPrice,
                                       TaxType taxType,
                                       String currencyCode,
                                       LocalDate issueDate,
                                       LocalDate dueDate,
                                       InvoiceStatus status,
                                       long userId) {
        BigDecimal vatRate = taxType != null ? taxType.ratePercent() : DEFAULT_VAT_RATE;
        String taxCode = taxType != null ? taxType.code() : "HU-27";
        return createManualInvoice(direction, category, optionalInvoiceNumber, partnerId, partnerName,
                partnerTaxNumber, partnerAddress, partnerEmail, itemDescription, quantity, unit,
                unitPrice, vatRate, taxCode, currencyCode, issueDate, dueDate, status, userId);
    }

    public Invoice createManualInvoice(InvoiceDirection direction,
                                       InvoiceCategory category,
                                       String optionalInvoiceNumber,
                                       Long partnerId,
                                       String partnerName,
                                       String partnerTaxNumber,
                                       String partnerAddress,
                                       String partnerEmail,
                                       String itemDescription,
                                       BigDecimal quantity,
                                       String unit,
                                       BigDecimal unitPrice,
                                       BigDecimal vatRate,
                                       String taxTypeCode,
                                       String currencyCode,
                                       LocalDate issueDate,
                                       LocalDate dueDate,
                                       InvoiceStatus status,
                                       long userId) {
        String desc = (itemDescription != null && !itemDescription.isBlank())
                ? itemDescription.trim() : category.name();
        return createMultiLineManualInvoice(direction, category, optionalInvoiceNumber, partnerId,
                partnerName, partnerTaxNumber, partnerAddress, partnerEmail,
                List.of(new InvoiceLineInput(desc, quantity, unit, unitPrice)),
                vatRate, taxTypeCode, currencyCode, issueDate, dueDate, status, userId);
    }

    /**
     * Atomically creates a manual invoice with one or more line items (e.g. product bales + freight + pallet fees),
     * computing native-currency Net, VAT, and Gross totals from the rounded sum of all lines.
     */
    public Invoice createMultiLineManualInvoice(InvoiceDirection direction,
                                                InvoiceCategory category,
                                                String optionalInvoiceNumber,
                                                Long partnerId,
                                                String partnerName,
                                                String partnerTaxNumber,
                                                String partnerAddress,
                                                String partnerEmail,
                                                List<InvoiceLineInput> lines,
                                                TaxType taxType,
                                                String currencyCode,
                                                LocalDate issueDate,
                                                LocalDate dueDate,
                                                InvoiceStatus status,
                                                long userId) {
        BigDecimal vatRate = taxType != null ? taxType.ratePercent() : DEFAULT_VAT_RATE;
        String taxCode = taxType != null ? taxType.code() : "HU-27";
        return createMultiLineManualInvoice(direction, category, optionalInvoiceNumber, partnerId,
                partnerName, partnerTaxNumber, partnerAddress, partnerEmail, lines,
                vatRate, taxCode, currencyCode, issueDate, dueDate, status, userId);
    }

    public Invoice createMultiLineManualInvoice(InvoiceDirection direction,
                                                InvoiceCategory category,
                                                String optionalInvoiceNumber,
                                                Long partnerId,
                                                String partnerName,
                                                String partnerTaxNumber,
                                                String partnerAddress,
                                                String partnerEmail,
                                                List<InvoiceLineInput> lines,
                                                BigDecimal vatRate,
                                                String taxTypeCode,
                                                String currencyCode,
                                                LocalDate issueDate,
                                                LocalDate dueDate,
                                                InvoiceStatus status,
                                                long userId) {
        long actor = requireAccess(userId);
        return saveManualInvoice(direction, category, optionalInvoiceNumber,
                new ManualPartner(partnerId, partnerName, partnerTaxNumber, partnerAddress, partnerEmail, null, false),
                lines, vatRate, taxTypeCode, currencyCode, issueDate, dueDate, status, actor, false, null, null, null);
    }

    public Invoice saveManualEntry(ManualEntry entry, ReceiptVaultService receipts) throws IOException {
        return saveManualEntry(entry, receipts, null);
    }

    /** @param rate the exchange rate chosen after {@link ExchangeRates.Unavailable}, otherwise {@code null} */
    public Invoice saveManualEntry(ManualEntry entry, ReceiptVaultService receipts, BigDecimal rate)
            throws IOException {
        long actor = requireAccess(entry.userId());
        if (entry.tax() == null || entry.tax().ratePercent() == null) {
            throw new InvalidVatException("error.invoice.vat_configured_required",
                    "Choose a VAT type with a configured rate.");
        }
        List<InvoiceLineInput> lines = entry.lines() == null ? List.of() : entry.lines();
        if (lines.isEmpty()) {
            if (entry.totalNet() == null || entry.totalNet().signum() < 0) {
                throw UserFacingException.invalidInput("error.invoice.net_or_lines_required",
                        "Enter a non-negative net total or add invoice lines.");
            }
            lines = List.of(new InvoiceLineInput(entry.category().name(), BigDecimal.ONE, "db", entry.totalNet()));
        }
        try {
            return saveManualInvoice(entry.direction(), entry.category(), entry.invoiceNumber(), entry.partner(), lines,
                    entry.tax().ratePercent(), entry.tax().code(), entry.currency(), entry.issueDate(), entry.dueDate(),
                    entry.status(), actor, true, receipts, entry.attachment(), rate);
        } catch (DocumentWriteException ex) {
            throw (IOException) ex.getCause();
        }
    }

    private Invoice saveManualInvoice(InvoiceDirection direction, InvoiceCategory category, String optionalInvoiceNumber,
                                   ManualPartner partner, List<InvoiceLineInput> lines, BigDecimal vatRate,
                                   String taxTypeCode, String currencyCode, LocalDate issueDate, LocalDate dueDate,
                                   InvoiceStatus status, long userId, boolean savePartner,
                                   ReceiptVaultService receipts, Path attachment, BigDecimal chosenRate) {
        String partnerName = partner.name();
        if (partnerName == null || partnerName.isBlank()) {
            throw UserFacingException.invalidInput("error.invoice.partner_required", "Partner name is required.");
        }
        if (lines == null || lines.isEmpty()) {
            throw UserFacingException.invalidInput("error.invoice.lines_required",
                    "At least one invoice line item is required.");
        }
        String cur = (currencyCode != null && !currencyCode.isBlank()) ? currencyCode.trim().toUpperCase(Locale.ROOT) : "EUR";
        int decimals = CurrencyDef.invoicePlaces(financeConfigDao.decimalPlacesFor(cur));
        BigDecimal effectiveVat = normalizeVatRate(vatRate != null ? vatRate : DEFAULT_VAT_RATE);
        String effectiveTaxCode = (taxTypeCode != null && !taxTypeCode.isBlank())
                ? taxTypeCode.trim().toUpperCase(Locale.ROOT)
                : configuredTaxForRate(effectiveVat).code();

        record ComputedLine(String desc, BigDecimal qty, String unit, BigDecimal unitPrice, BigDecimal lineNet) {}
        java.util.List<ComputedLine> computed = new java.util.ArrayList<>(lines.size());
        BigDecimal net = BigDecimal.ZERO;
        for (InvoiceLineInput line : lines) {
            if (line == null || line.quantity() == null || line.quantity().compareTo(BigDecimal.ZERO) <= 0) {
                throw UserFacingException.invalidInput("error.invoice.quantity_positive", "Quantity must be positive.");
            }
            if (line.unitPrice() == null || line.unitPrice().compareTo(BigDecimal.ZERO) < 0) {
                throw UserFacingException.invalidInput("error.invoice.unit_price_non_negative",
                        "Unit price must be >= 0.");
            }
            String desc = (line.description() != null && !line.description().isBlank())
                    ? line.description().trim() : category.name();
            String unit = (line.unit() != null && !line.unit().isBlank()) ? line.unit().trim() : "db";
            BigDecimal rUnit = CurrencyDef.roundForScale(line.unitPrice(), decimals);
            BigDecimal lineNet = CurrencyDef.roundForScale(line.quantity().multiply(rUnit), decimals);
            net = net.add(lineNet);
            computed.add(new ComputedLine(desc, line.quantity(), unit, rUnit, lineNet));
        }
        BigDecimal vat = computed.stream().map(line -> CurrencyDef.lineVat(line.lineNet(), effectiveVat))
                .reduce(BigDecimal.ZERO, BigDecimal::add);
        BigDecimal gross = net.add(vat);

        LocalDate effIssue = issueDate != null ? issueDate : BusinessClock.today();
        LocalDate effDue = dueDate != null ? dueDate : effIssue.plusDays(14);
        InvoiceStatus effStatus = status != null ? status : InvoiceStatus.ISSUED;
        LocalDate paidDate = effStatus == InvoiceStatus.PAID ? effIssue : null;

        String manualNumber = optionalInvoiceNumber == null ? "" : optionalInvoiceNumber.trim();
        if (direction == InvoiceDirection.OUTGOING && GENERATED_OUTGOING_NUMBER.matcher(manualNumber).lookingAt()) {
            throw UserFacingException.invalidInput("error.invoice.number_series_reserved",
                    "Only the application may assign numbers in the outgoing invoice and credit note series.");
        }

        final BigDecimal finalNet = net;
        BigDecimal exchangeRate = exchangeRates.forInvoice(cur, effIssue, chosenRate);
        return saveWithDocuments(conn -> {
            validateConfiguredVatPair(conn, effectiveTaxCode, effectiveVat);
            Long partnerId = partner.id();
            if (savePartner) partnerId = linkManualPartner(conn, partner, direction, cur);
            String invNo = manualNumber.isBlank() ? invoiceDao.generateNextInvoiceNumber(conn, direction) : manualNumber;
            long id = invoiceDao.insert(conn, invNo, direction, category, null, partnerId,
                    partnerName.trim(), partner.taxNumber(), partner.address(), partner.email(),
                    effStatus, effIssue, effDue, paidDate, finalNet, effectiveVat, effectiveTaxCode, vat, gross,
                    cur, exchangeRate, userId, BusinessClock.now());
            for (ComputedLine cl : computed) {
                invoiceDao.insertItem(conn, id, cl.desc(), cl.qty(), cl.unit(), cl.unitPrice(), cl.lineNet());
            }
            // An invoice can be created already issued, without ever being a draft, so the announcement
            // belongs here as well as in the status change. A draft is not reportable: it is not an invoice yet.
            if (effStatus != InvoiceStatus.DRAFT) {
                reportingHook.onInvoiceIssued(conn, id, userId);
            }
            return id;
        }, false, receipts, attachment);
    }

    private static BigDecimal normalizeVatRate(BigDecimal rate) {
        if (rate == null || rate.signum() < 0) {
            throw new InvalidVatException("error.invoice.vat_non_negative",
                    "VAT rates must be present and non-negative.");
        }
        return rate.setScale(2, RoundingMode.HALF_UP);
    }

    private TaxType configuredTaxForRate(BigDecimal rate) {
        String preferred = rate.signum() == 0 ? "EU-0" : "HU-27";
        return financeConfigDao.findTaxTypes(false).stream()
                .filter(tax -> tax.ratePercent().compareTo(rate) == 0)
                .min(java.util.Comparator.comparing(tax -> !preferred.equalsIgnoreCase(tax.code())))
                .orElseThrow(() -> new InvalidVatException("error.invoice.vat_configured_required",
                        "Choose a configured VAT rate."));
    }

    private void validateConfiguredVatPair(Connection conn, String code, BigDecimal rate) throws SQLException {
        var configured = financeConfigDao.findTaxTypeByCode(conn, code);
        if (configured.isPresent() && configured.get().ratePercent().compareTo(rate) != 0) {
            throw new InvalidVatException("error.invoice.vat_mismatch",
                    "The selected tax code and VAT rate do not match the configuration.");
        }
    }

    private static final class DocumentWriteException extends IllegalStateException {
        DocumentWriteException(IOException cause) {
            super(cause.getMessage(), cause);
        }
    }

    private static final class StoredDocuments {
        String pdf;
        String previousPdf;
        String receipt;
    }

    private record SavedInvoice(long id, boolean rewritePdf) { }

    private Invoice saveWithDocuments(DatabaseManager.SqlFunction<Long> save, boolean refreshDraft,
                                      ReceiptVaultService receipts, Path attachment) {
        return saveWithDocumentsResult(conn -> new SavedInvoice(save.apply(conn), false), refreshDraft, receipts, attachment);
    }

    private Invoice saveWithDocumentsResult(DatabaseManager.SqlFunction<SavedInvoice> save, boolean refreshDraft,
                                            ReceiptVaultService receipts, Path attachment) {
        var files = new StoredDocuments();
        Invoice result;
        try {
            result = db.executeInImmediateTransaction(conn -> {
                SavedInvoice saved = save.apply(conn);
                long id = saved.id();
                Invoice invoice = invoiceDao.findById(conn, id).orElseThrow();
                try {
                    if (attachment != null) {
                        files.receipt = receipts.storeReceipt(invoice, attachment);
                        if (!invoiceDao.replaceAttachmentPath(conn, id, null, files.receipt)) {
                            throw new IllegalStateException("Could not link invoice receipt.");
                        }
                    }
                    String previous = invoiceDao.findArchivedPdfPath(conn, id);
                    if (archive.resolve(previous).isEmpty() || saved.rewritePdf()
                            || (refreshDraft && invoice.status() == InvoiceStatus.DRAFT)) {
                        files.pdf = archive.store(invoice, invoiceDao.findItemsByInvoiceId(conn, id));
                        invoiceDao.setArchivedPdfPath(conn, id, files.pdf);
                        files.previousPdf = previous;
                    }
                } catch (IOException ex) {
                    throw new DocumentWriteException(ex);
                }
                return files.receipt == null ? invoice : invoiceDao.findById(conn, id).orElseThrow();
            });
        } catch (RuntimeException ex) {
            archive.delete(files.pdf);
            if (receipts != null) receipts.deleteStoredReceipt(files.receipt);
            throw ex;
        }
        archive.delete(files.previousPdf);
        return result;
    }

    private long linkManualPartner(Connection conn, ManualPartner partner, InvoiceDirection direction,
                                   String currency) throws SQLException {
        PartnerType needed = direction == InvoiceDirection.OUTGOING ? PartnerType.CUSTOMER : PartnerType.SUPPLIER;
        if (partner.id() == null) {
            if (!customerDao.findByTaxNumber(conn, partner.taxNumber()).isEmpty()) {
                throw UserFacingException.invalidInput("error.invoice.tax_number_duplicate",
                        "A partner already uses this tax number. Select that partner first.");
            }
            return customerDao.insert(conn, partner.name(), needed, null, partner.email(), null, partner.address(),
                    partner.taxNumber(), partner.country(), currency, BusinessClock.now());
        }
        Customer existing = customerDao.findById(conn, partner.id())
                .filter(Customer::active)
                .orElseThrow(() -> UserFacingException.invalidInput("error.invoice.partner_required",
                        "Select an active partner."));
        if (existing.partnerType() != needed && existing.partnerType() != PartnerType.BOTH) {
            if (!partner.allowBoth()) {
                throw UserFacingException.invalidInput("error.invoice.confirm_partner_role",
                        "Confirm the additional partner role.");
            }
            customerDao.enableBothRoles(conn, existing.id());
        }
        return existing.id();
    }

    /**
     * Issues an auditable Credit Note ({@code CN-YYYY-NNNN} / Sztornó számla) reversing {@code originalInvoiceId}.
     * <ul>
     *   <li>If the original invoice was already {@code PAID}, it stays {@code PAID} for cashflow audit history and
     *       the credit note is booked in the opposite cashflow direction ({@code PAID}) so the currency ledger nets to zero.</li>
     *   <li>If the original invoice was unpaid ({@code DRAFT}/{@code ISSUED}/{@code OVERDUE}), the original is marked
     *       {@code CANCELLED} and the credit note is stored as {@code CANCELLED} (printable/emailable without distorting P&amp;L).</li>
     * </ul>
     */
    public Invoice issueCreditNote(long originalInvoiceId, long userId) {
        long actor = requireAccess(userId);
        Invoice created = saveWithDocuments(conn -> {
            Invoice orig = invoiceDao.findById(conn, originalInvoiceId)
                    .orElseThrow(() -> new IllegalArgumentException("Invoice not found: " + originalInvoiceId));
            if (orig.category() == InvoiceCategory.CREDIT_NOTE) {
                throw UserFacingException.invalidState("error.invoice.credit_note_on_credit_note",
                        "Cannot issue a credit note for an existing credit note.");
            }
            if (orig.status() == InvoiceStatus.CANCELLED) {
                throw UserFacingException.invalidState("error.invoice.already_cancelled",
                        "Invoice " + orig.invoiceNumber() + " is already cancelled.", orig.invoiceNumber());
            }
            String refPrefix = creditNoteReference(orig);
            if (invoiceDao.hasCreditNoteFor(conn, originalInvoiceId, refPrefix)) {
                throw UserFacingException.invalidState("error.invoice.already_credited",
                        "Invoice " + orig.invoiceNumber() + " already has a credit note.", orig.invoiceNumber());
            }
            if (orig.category() == InvoiceCategory.ADVANCE_PAYMENT && orig.orderId() != null
                    && invoiceDao.findActiveForOrder(conn, orig.orderId()).isPresent()) {
                throw UserFacingException.invalidState("error.invoice.advance_used",
                        "Reverse the order's final invoice with a credit note first.");
            }
            List<InvoiceItem> origItems = invoiceDao.findItemsByInvoiceId(conn, originalInvoiceId);
            Map<Long, Long> deductions = invoiceDao.findAdvanceDeductions(conn, originalInvoiceId);
            boolean wasPaid = orig.status() == InvoiceStatus.PAID;
            InvoiceDirection cnDir = wasPaid
                    ? (orig.direction() == InvoiceDirection.OUTGOING ? InvoiceDirection.INCOMING : InvoiceDirection.OUTGOING)
                    : orig.direction();
            InvoiceStatus cnStatus = wasPaid ? InvoiceStatus.PAID : InvoiceStatus.CANCELLED;
            LocalDate today = BusinessClock.today();
            LocalDate paidDate = wasPaid ? today : null;
            if (!wasPaid) {
                invoiceDao.updateStatus(conn, originalInvoiceId, InvoiceStatus.CANCELLED, null);
            }
            String cnNo = invoiceDao.generateNextCreditNoteNumber(conn);
            long id = invoiceDao.insert(conn, cnNo, cnDir, InvoiceCategory.CREDIT_NOTE,
                    orig.orderId(), orig.customerId(),
                    orig.partnerName(), orig.partnerTaxNumber(), orig.partnerAddress(), orig.partnerEmail(),
                    cnStatus, today, today, paidDate,
                    orig.netAmount(), orig.vatRate(), orig.effectiveTaxTypeCode(),
                    orig.vatAmount(), orig.grossAmount(), orig.effectiveCurrencyCode(),
                    orig.exchangeRate(), actor, BusinessClock.now());
            invoiceDao.setCreditFor(conn, id, originalInvoiceId);
            invoiceDao.insertEvent(conn, originalInvoiceId, "CREDIT_NOTE_ISSUED", orig.status(),
                    wasPaid ? orig.status() : InvoiceStatus.CANCELLED, cnNo, actor, BusinessClock.now());
            invoiceDao.insertEvent(conn, id, "CREDIT_NOTE_FOR", null, cnStatus, orig.invoiceNumber(), actor,
                    BusinessClock.now());
            if (origItems.isEmpty()) {
                invoiceDao.insertItem(conn, id, refPrefix + orig.category().name(),
                        BigDecimal.ONE, "db", orig.netAmount(), orig.netAmount());
            } else {
                for (InvoiceItem item : origItems) {
                    invoiceDao.insertItem(conn, id, refPrefix + item.description(),
                            item.quantity(), item.unit(), item.unitPrice(), item.lineNet(), deductions.get(item.id()));
                }
            }
            reportingHook.onCreditNoteIssued(conn, id, originalInvoiceId, actor);
            return id;
        }, false, null, null);
        LOG.info("Issued credit note {} reversing invoice id={}", created.invoiceNumber(), originalInvoiceId);
        return created;
    }

    /**
     * Moves an invoice along its lifecycle (see {@link InvoiceLifecycle}) and records who did it.
     * <p>
     * Issuing a draft sets its issue date to today and keeps its payment terms (the number of days between
     * issue and due date), then refreshes the archived PDF so the stored document shows the real issue date.
     */
    /** Registers the tax-reporting integration. The application context calls this once at start-up. */
    public void setReportingHook(InvoiceReportingHook hook) {
        this.reportingHook = hook == null ? InvoiceReportingHook.NONE : hook;
    }

    public Invoice changeStatus(long invoiceId, InvoiceStatus targetStatus, long userId) {
        long actor = requireAccess(userId);
        // Only a draft's stored PDF is rewritten (to carry its real issue date); an issued invoice's archive is never touched.
        Invoice changed = saveWithDocumentsResult(conn -> {
            Invoice existing = invoiceDao.findById(conn, invoiceId)
                    .orElseThrow(() -> new IllegalArgumentException("Invoice not found: " + invoiceId));
            boolean wasDraft = existing.status() == InvoiceStatus.DRAFT;
            boolean reversed = invoiceDao.hasCreditNoteFor(conn, invoiceId, creditNoteReference(existing));
            InvoiceLifecycle.require(existing, targetStatus, reversed);
            if (existing.status() == InvoiceStatus.DRAFT && existing.direction() == InvoiceDirection.OUTGOING
                    && existing.orderId() != null) {
                requireShipped(orderDao.findById(conn, existing.orderId()).orElseThrow());
            }

            LocalDate today = BusinessClock.today();
            LocalDate paidDate = targetStatus == InvoiceStatus.PAID
                    ? (existing.paidDate() != null ? existing.paidDate() : today)
                    : null;
            String event = targetStatus == InvoiceStatus.PAID ? "PAID"
                    : targetStatus == InvoiceStatus.ISSUED && existing.status() == InvoiceStatus.PAID ? "PAYMENT_WITHDRAWN"
                    : "ISSUED";
            if (wasDraft) {
                long termDays = Math.max(0, java.time.temporal.ChronoUnit.DAYS.between(existing.issueDate(), existing.dueDate()));
                invoiceDao.updateIssueDates(conn, invoiceId, today, today.plusDays(termDays));
            }
            invoiceDao.updateStatus(conn, invoiceId, targetStatus, paidDate);
            invoiceDao.insertEvent(conn, invoiceId, event, existing.status(), targetStatus, null, actor,
                    BusinessClock.now());
            if (targetStatus == InvoiceStatus.ISSUED && wasDraft) {
                reportingHook.onInvoiceIssued(conn, invoiceId, actor);
            }
            return new SavedInvoice(invoiceId, wasDraft);
        }, false, null, null);
        LOG.info("Invoice {} status changed to {} by user {}", changed.invoiceNumber(), targetStatus, actor);
        return changed;
    }

    /** The invoice's lifecycle events, oldest first. */
    public List<InvoiceEvent> history(long invoiceId) {
        return invoiceDao.findEvents(invoiceId);
    }

    /** Statuses the invoice may be moved to by hand right now, current one excluded. */
    public Set<InvoiceStatus> allowedStatusChanges(Invoice invoice) {
        boolean reversed = db.executeInTransaction(conn ->
                invoiceDao.hasCreditNoteFor(conn, invoice.id(), creditNoteReference(invoice)));
        return InvoiceLifecycle.allowedTargets(invoice, reversed);
    }

    private static String creditNoteReference(Invoice original) {
        return "CREDIT NOTE [Ref: " + original.invoiceNumber() + "] — ";
    }

    /** Automatically flags all past-due {@code ISSUED} invoices as {@code OVERDUE} relative to today. */
    public int syncOverdueStatuses() {
        return syncOverdueStatuses(BusinessClock.today());
    }

    /** Deterministic overload flagging {@code ISSUED} invoices with {@code due_date < asOfDate} as {@code OVERDUE}. */
    public int syncOverdueStatuses(LocalDate asOfDate) {
        int updated = invoiceDao.markPastDueAsOverdue(asOfDate);
        if (updated > 0) {
            LOG.info("Marked {} past-due invoice(s) as OVERDUE (as of {})", updated, asOfDate);
        }
        return updated;
    }

    /**
     * Builds an RFC-6068 {@code mailto:} URI pre-filled with a localized payment reminder containing
     * the invoice number, native-currency gross amount, due date, and the seller's matching currency IBAN.
     */
    public String buildPaymentReminderMailtoUri(Invoice inv, CompanyProfile company, I18nManager i18n) {
        String cur = inv.effectiveCurrencyCode();
        int dec = financeConfigDao.decimalPlacesFor(cur);
        String amountStr = CurrencyDef.formatAmount(inv.grossAmount(), cur, dec);
        CompanyProfile effectiveCompany = company != null ? company : CompanyProfile.defaults();
        String iban = effectiveCompany.ibanForCurrency(cur);
        String recipient = inv.partnerEmail() != null ? inv.partnerEmail().trim() : "";

        String subject = i18n.t("invoice.reminder.subject", inv.invoiceNumber(), amountStr);
        String body = i18n.t(iban.isBlank() ? "invoice.reminder.body_no_iban" : "invoice.reminder.body",
                inv.partnerName(),
                inv.invoiceNumber(),
                amountStr,
                inv.dueDate().toString(),
                cur,
                iban,
                effectiveCompany.name());

        return "mailto:" + encodeMailtoRecipient(recipient)
                + "?subject=" + encodeMailParam(subject)
                + "&body=" + encodeMailParam(body);
    }

    private static String encodeMailtoRecipient(String raw) {
        if (raw == null || raw.isBlank()) {
            return "";
        }
        String cleaned = raw.trim().replace("\r", "").replace("\n", "");
        StringBuilder out = new StringBuilder(cleaned.length());
        for (byte b : cleaned.getBytes(StandardCharsets.UTF_8)) {
            int ch = b & 0xFF;
            if ((ch >= 'A' && ch <= 'Z') || (ch >= 'a' && ch <= 'z') || (ch >= '0' && ch <= '9')
                    || ch == '@' || ch == '.' || ch == '_' || ch == '+' || ch == '-') {
                out.append((char) ch);
            } else {
                out.append(String.format(Locale.ROOT, "%%%02X", ch));
            }
        }
        return out.toString();
    }

    private static String encodeMailParam(String raw) {
        return URLEncoder.encode(raw != null ? raw : "", StandardCharsets.UTF_8).replace("+", "%20");
    }

    public List<InvoiceItem> findItems(long invoiceId) {
        return invoiceDao.findItemsByInvoiceId(invoiceId);
    }

    /**
     * Computes strictly separated per-currency P&L totals (HUF, EUR, USD, ...) with zero FX conversion.
     */
    public FinancialSummary computeSummary(List<Invoice> invoices) {
        Map<String, MutableTotals> acc = new LinkedHashMap<>();

        // Single query loads all configured currencies (active + inactive) to avoid N+1 decimal lookups
        List<CurrencyDef> allCurrencies = financeConfigDao.findCurrencies(false);
        Map<String, Integer> configuredDecimals = new LinkedHashMap<>();
        for (CurrencyDef c : allCurrencies) {
            configuredDecimals.put(c.code(), c.decimalPlaces());
            if (c.active()) {
                acc.put(c.code(), new MutableTotals(c.code(), c.decimalPlaces()));
            }
        }

        for (Invoice inv : invoices) {
            // A draft is not income or expense yet: it may never be issued, and counting it made the
            // profit-and-loss figure move every time somebody started typing an invoice.
            if (inv.status() == InvoiceStatus.CANCELLED || inv.status() == InvoiceStatus.DRAFT) {
                continue;
            }
            String cur = inv.effectiveCurrencyCode();
            MutableTotals bucket = acc.computeIfAbsent(cur,
                    k -> new MutableTotals(k, configuredDecimals.getOrDefault(k, CurrencyDef.defaultDecimalsFor(k))));
            BigDecimal amt = CurrencyDef.roundForScale(
                    inv.grossAmount() != null ? inv.grossAmount() : BigDecimal.ZERO, bucket.decimals);
            if (inv.direction() == InvoiceDirection.OUTGOING) {
                bucket.totalIncome = bucket.totalIncome.add(amt);
                if (inv.status() == InvoiceStatus.PAID) {
                    bucket.paidIncome = bucket.paidIncome.add(amt);
                }
            } else {
                bucket.totalExpenses = bucket.totalExpenses.add(amt);
                if (inv.status() == InvoiceStatus.PAID) {
                    bucket.paidExpenses = bucket.paidExpenses.add(amt);
                }
            }
            if (inv.status() == InvoiceStatus.ISSUED || inv.status() == InvoiceStatus.OVERDUE) {
                bucket.unpaidCount++;
                bucket.unpaidAmount = bucket.unpaidAmount.add(amt);
            }
        }

        Map<String, FinancialSummary.CurrencyTotals> result = new LinkedHashMap<>();
        for (MutableTotals m : acc.values()) {
            BigDecimal net = CurrencyDef.roundForScale(m.totalIncome.subtract(m.totalExpenses), m.decimals);
            result.put(m.currency, new FinancialSummary.CurrencyTotals(
                    m.currency,
                    m.decimals,
                    CurrencyDef.roundForScale(m.totalIncome, m.decimals),
                    CurrencyDef.roundForScale(m.paidIncome, m.decimals),
                    CurrencyDef.roundForScale(m.totalExpenses, m.decimals),
                    CurrencyDef.roundForScale(m.paidExpenses, m.decimals),
                    net,
                    m.unpaidCount,
                    CurrencyDef.roundForScale(m.unpaidAmount, m.decimals)
            ));
        }
        return new FinancialSummary(result);
    }

    private static final class MutableTotals {
        final String currency;
        final int decimals;
        BigDecimal totalIncome = BigDecimal.ZERO;
        BigDecimal paidIncome = BigDecimal.ZERO;
        BigDecimal totalExpenses = BigDecimal.ZERO;
        BigDecimal paidExpenses = BigDecimal.ZERO;
        int unpaidCount = 0;
        BigDecimal unpaidAmount = BigDecimal.ZERO;

        MutableTotals(String currency, int decimals) {
            this.currency = currency;
            this.decimals = decimals;
        }
    }
}
