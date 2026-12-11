package hu.due.rewear.service;

import hu.due.rewear.config.AppContext;
import hu.due.rewear.config.AppPreferences;
import hu.due.rewear.config.DatabaseManager;
import hu.due.rewear.i18n.I18nManager;
import hu.due.rewear.model.Invoice;
import hu.due.rewear.model.InvoiceCategory;
import hu.due.rewear.model.InvoiceDirection;
import hu.due.rewear.model.InvoiceStatus;
import hu.due.rewear.model.Order;
import hu.due.rewear.model.OrderStatus;
import hu.due.rewear.model.PackageStatus;
import hu.due.rewear.util.BusinessClock;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.awt.Color;
import java.awt.image.BufferedImage;
import java.math.BigDecimal;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.TreeSet;
import java.util.concurrent.Callable;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertAll;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

class YearlyNumberingTest {
    @TempDir
    Path tempDir;

    private AppContext ctx;
    private long userId;
    private long buyerId;
    private int year;

    @BeforeEach
    void openDemo() {
        ctx = new AppContext(new DatabaseManager(tempDir.resolve("numbering.db")),
                new AppPreferences(tempDir.resolve("prefs.properties")), new I18nManager());
        var user = ctx.getUserDao().findByUsername("manager").orElseThrow();
        ctx.getSession().login(user);
        userId = user.id();
        buyerId = ctx.getCustomerDao().findBuyers(true).get(0).id();
        year = BusinessClock.today().getYear();
    }

    @Test
    void yearlyNumbersUseOnlyNumericSuffixesAndRespectTheirValue() {
        ctx.getDatabaseManager().runInTransaction(conn -> {
            for (String tail : new String[]{"09999", "10000", "99999X", "ZZ1", "000000000001"}) {
                ctx.getOrderDao().insert(conn, "ORD-" + year + "-" + tail, buyerId, OrderStatus.DRAFT,
                        BigDecimal.ZERO, BigDecimal.ZERO, null, userId, BusinessClock.now(), null);
            }
            ctx.getOrderDao().insert(conn, "ORD-" + (year + 1) + "-999999", buyerId, OrderStatus.DRAFT,
                    BigDecimal.ZERO, BigDecimal.ZERO, null, userId, BusinessClock.now(), null);
            for (String prefix : new String[]{"INV-OUT", "INV-IN", "CN"}) {
                List<String> tails = prefix.equals("CN")
                        ? List.of("9999", "10000", "0009223372036854775808", "999999Y", "A1")
                        : List.of("9999", "10000", "999999Y", "A1", "000000001");
                for (String tail : tails) {
                    InvoiceDirection direction = prefix.equals("INV-IN") ? InvoiceDirection.INCOMING : InvoiceDirection.OUTGOING;
                    InvoiceCategory category = prefix.equals("CN") ? InvoiceCategory.CREDIT_NOTE
                            : direction == InvoiceDirection.INCOMING ? InvoiceCategory.OTHER_EXPENSE : InvoiceCategory.WHOLESALE_SALES;
                    ctx.getInvoiceDao().insert(conn, prefix + "-" + year + "-" + tail, direction, category,
                            null, null, "Historical record", "", "", "", InvoiceStatus.ISSUED,
                            BusinessClock.today(), BusinessClock.today(), null, BigDecimal.ONE, BigDecimal.ZERO,
                            BigDecimal.ZERO, BigDecimal.ONE, "EUR", userId, BusinessClock.now());
                }
            }
        });

        assertAll(
                () -> assertEquals("ORD-" + year + "-10001", ctx.getOrderService().createOrder(buyerId, null, userId).orderNumber()),
                () -> assertEquals("INV-IN-" + year + "-10001", manualInvoice(InvoiceDirection.INCOMING).invoiceNumber()),
                () -> {
                    Invoice issued = manualInvoice(InvoiceDirection.OUTGOING);
                    assertEquals("INV-OUT-" + year + "-10001", issued.invoiceNumber());
                    var credit = ctx.getInvoiceService().issueCreditNote(issued.id(), userId);
                    assertEquals("CN-" + year + "-9223372036854775809", credit.invoiceNumber());
                    assertCreditCaptionStaysClearOfBuyerDetails(credit);
                });
    }

    @Test
    void simultaneousOrderCreationAndInvoicingAllocateDistinctConsecutiveNumbers() throws Exception {
        String orderPrefix = "ORD-" + year + "-";
        int firstOrderSequence = ctx.getOrderDao().findAll().stream()
                .map(Order::orderNumber).filter(number -> number.startsWith(orderPrefix))
                .mapToInt(number -> Integer.parseInt(number.substring(orderPrefix.length()))).max().orElse(0) + 1;
        assertEquals(numbers("ORD", firstOrderSequence),
                parallel(() -> ctx.getOrderService().createOrder(buyerId, null, userId).orderNumber()));

        String prefix = "INV-OUT-" + year + "-";
        int firstInvoiceSequence = ctx.getInvoiceDao().findAll().stream()
                .map(Invoice::invoiceNumber).filter(number -> number.startsWith(prefix))
                .mapToInt(number -> Integer.parseInt(number.substring(prefix.length()))).max().orElse(0) + 1;
        assertEquals(numbers("INV-OUT", firstInvoiceSequence),
                parallel(() -> manualInvoice(InvoiceDirection.OUTGOING).invoiceNumber()));

        var stock = ctx.getPackageDao().findByFilter(null).stream()
                .filter(p -> p.status() == PackageStatus.IN_STOCK).findFirst().orElseThrow();
        long orderId = ctx.getOrderService().createOrder(buyerId, null, userId).id();
        ctx.getOrderService().addPackageToOrder(orderId, stock.id(), BigDecimal.TEN, userId);
        ctx.getOrderService().shipOrder(orderId, userId);
        assertEquals(Set.of(prefix + String.format(Locale.ROOT, "%04d", firstInvoiceSequence + 4)),
                parallel(() -> ctx.getInvoiceService().ensureInvoiceForOrder(orderId, userId).invoiceNumber()));
    }

    @Test
    void generatedPrefixesAreReservedForNewOutgoingInvoices() {
        String outgoingNumber = "inv-out-" + year + "-CUSTOM";
        String creditNumber = "CN-" + year + "-CUSTOM";
        assertThrows(IllegalArgumentException.class, () -> manualInvoice(InvoiceDirection.OUTGOING, outgoingNumber));
        assertThrows(IllegalArgumentException.class, () -> manualInvoice(InvoiceDirection.OUTGOING, creditNumber));
        assertEquals("ARCHIVE-500", manualInvoice(InvoiceDirection.OUTGOING, "ARCHIVE-500").invoiceNumber());
        assertEquals(outgoingNumber, manualInvoice(InvoiceDirection.INCOMING, outgoingNumber).invoiceNumber());
    }

    private Set<String> numbers(String prefix, int start) {
        Set<String> result = new TreeSet<>();
        for (int offset = 0; offset < 4; offset++) {
            result.add(String.format(Locale.ROOT, "%s-%d-%04d", prefix, year, start + offset));
        }
        return result;
    }

    private void assertCreditCaptionStaysClearOfBuyerDetails(Invoice credit) {
        var image = new BufferedImage(1190, 1684, BufferedImage.TYPE_INT_RGB);
        var graphics = image.createGraphics();
        try {
            graphics.scale(2, 2);
            ctx.getInvoicePdfExporter().createPageSource(credit, ctx.getInvoiceService().findItems(credit.id()))
                    .paintPage(graphics, 0, 595, 842);
        } finally {
            graphics.dispose();
        }
        // The narrow strip between the buyer box and the QR column must stay white at the caption height.
        for (int y = 350; y < 366; y++) {
            for (int x = 940; x < 960; x++) {
                assertEquals(Color.WHITE.getRGB(), image.getRGB(x, y), "QR caption touched the buyer box gutter");
            }
        }
    }

    private Set<String> parallel(Callable<String> action) throws Exception {
        var pool = Executors.newFixedThreadPool(4);
        var start = new CyclicBarrier(4);
        try {
            var results = new ArrayList<Future<String>>();
            for (int index = 0; index < 4; index++) {
                results.add(pool.submit(() -> {
                    start.await(5, TimeUnit.SECONDS);
                    return action.call();
                }));
            }
            Set<String> numbers = new TreeSet<>();
            for (Future<String> result : results) {
                numbers.add(result.get(25, TimeUnit.SECONDS));
            }
            return numbers;
        } finally {
            pool.shutdownNow();
        }
    }

    private Invoice manualInvoice(InvoiceDirection direction) {
        return manualInvoice(direction, null);
    }

    private Invoice manualInvoice(InvoiceDirection direction, String number) {
        var category = direction == InvoiceDirection.OUTGOING ? InvoiceCategory.WHOLESALE_SALES : InvoiceCategory.OTHER_EXPENSE;
        return ctx.getInvoiceService().createManualInvoice(direction, category, number, "Numbering fixture",
                "", "", "", "Bale", BigDecimal.ONE, "kg", BigDecimal.TEN, new BigDecimal("27"),
                BusinessClock.today(), BusinessClock.today(), InvoiceStatus.ISSUED, userId);
    }
}
