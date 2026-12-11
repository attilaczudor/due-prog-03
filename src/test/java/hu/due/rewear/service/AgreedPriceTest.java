package hu.due.rewear.service;

import hu.due.rewear.config.AppContext;
import hu.due.rewear.config.AppPreferences;
import hu.due.rewear.config.DatabaseManager;
import hu.due.rewear.dao.SettingsDao;
import hu.due.rewear.i18n.I18nManager;
import hu.due.rewear.model.InventoryPackage;
import hu.due.rewear.model.Order;
import hu.due.rewear.model.OrderItem;
import hu.due.rewear.model.PackageStatus;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.math.BigDecimal;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

/** A change of currency never replaces a price somebody agreed, and every price rounds the same way. */
class AgreedPriceTest {

    @TempDir
    Path tempDir;

    private AppContext ctx;
    private OrderService orders;
    private long userId;
    private long buyerId;
    private List<InventoryPackage> stock;

    @BeforeEach
    void setUp() {
        I18nManager i18n = I18nManager.getInstance();
        i18n.loadBundledDefault();
        ctx = new AppContext(new DatabaseManager(tempDir.resolve("agreed.db")),
                new AppPreferences(tempDir.resolve("agreed.properties")), i18n);
        ctx.getSession().login(ctx.getUserDao().findByUsername("admin").orElseThrow());
        userId = ctx.getSession().requireCurrentUser().id();
        orders = ctx.getOrderService();
        buyerId = ctx.getCustomerDao().findBuyers(true).get(0).id();
        stock = ctx.getPackageDao().findByFilter(null).stream()
                .filter(p -> p.status() == PackageStatus.IN_STOCK).limit(2).toList();
    }

    @Test
    void aNegotiatedPriceIsAskedForAndAListPriceFollowsTheCurrency() {
        long orderId = orders.createOrder(buyerId, "EUR", null, userId).id();
        orders.addPackageToOrder(orderId, stock.get(0).id(), null, userId);
        orders.addPackageToOrder(orderId, stock.get(1).id(), new BigDecimal("3.33"), userId);
        OrderItem agreed = item(orderId, stock.get(1));

        assertThrows(IllegalStateException.class, () -> orders.changeOrderCurrency(orderId, "HUF"));
        assertEquals("EUR", ctx.getOrderDao().findById(orderId).orElseThrow().effectiveCurrencyCode());
        assertEquals(0, new BigDecimal("3.33").compareTo(item(orderId, stock.get(1)).pricePerKg()));

        List<OrderService.AgreedPrice> asked = orders.agreedPrices(orderId, "HUF");
        assertEquals(1, asked.size());
        assertEquals(agreed.id(), asked.get(0).orderItemId());
        assertEquals(0, stock.get(1).effectivePricePerKg("HUF").compareTo(asked.get(0).listPrice()));

        Order changed = orders.changeOrderCurrency(orderId, "HUF", Map.of(agreed.id(), new BigDecimal("1234.567")));
        assertEquals("HUF", changed.effectiveCurrencyCode());
        assertEquals(0, new BigDecimal("1234.57").compareTo(item(orderId, stock.get(1)).pricePerKg()),
                "forint prices keep two decimals, like the invoice");
        assertEquals(0, stock.get(0).effectivePricePerKg("HUF").compareTo(item(orderId, stock.get(0)).pricePerKg()));
        assertEquals(0, stock.get(1).weightKg().multiply(new BigDecimal("1234.57"))
                .compareTo(item(orderId, stock.get(1)).lineTotal()));
    }

    @Test
    void aCurrencyWithoutAListPriceTakesTheEuroOneAtTheBanksRates() {
        Map<String, BigDecimal> forints = Map.of("EUR", new BigDecimal("400"), "USD", new BigDecimal("320"));
        orders.setExchangeRates(new ExchangeRates(
                (currency, date) -> Optional.of(new ExchangeRates.Rate(forints.get(currency), date)),
                new SettingsDao(ctx.getDatabaseManager())));
        long orderId = orders.createOrder(buyerId, "USD", null, userId).id();
        orders.addPackageToOrder(orderId, stock.get(0).id(), null, userId);

        assertEquals(0, stock.get(0).effectivePricePerKg("EUR").multiply(new BigDecimal("1.25"))
                .compareTo(item(orderId, stock.get(0)).pricePerKg()));
        assertEquals(List.of(), orders.agreedPrices(orderId, "EUR"), "a list price is not a negotiated one");
    }

    @Test
    void withoutARateNoPriceIsInvented() {
        orders.setExchangeRates(new ExchangeRates((currency, date) -> {
            throw new IOException("offline");
        }, new SettingsDao(ctx.getDatabaseManager())));
        long orderId = orders.createOrder(buyerId, "EUR", null, userId).id();
        orders.addPackageToOrder(orderId, stock.get(0).id(), null, userId);

        assertThrows(IllegalStateException.class, () -> orders.changeOrderCurrency(orderId, "USD"));
        long dollars = orders.createOrder(buyerId, "USD", null, userId).id();
        assertThrows(IllegalStateException.class,
                () -> orders.addPackageToOrder(dollars, stock.get(1).id(), null, userId));
        orders.addPackageToOrder(dollars, stock.get(1).id(), new BigDecimal("5"), userId);
        List<OrderService.AgreedPrice> asked = orders.agreedPrices(dollars, "EUR");
        assertEquals(1, asked.size(), "a price that cannot be checked against a list price is asked about");
        assertEquals(0, new BigDecimal("5").compareTo(asked.get(0).agreed()));
    }

    private OrderItem item(long orderId, InventoryPackage pkg) {
        return ctx.getOrderItemDao().findByOrderId(orderId).stream()
                .filter(line -> line.packageId() == pkg.id()).findFirst().orElseThrow();
    }
}
