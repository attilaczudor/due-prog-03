package hu.due.rewear.service;

import com.sun.net.httpserver.HttpServer;
import hu.due.rewear.config.AppContext;
import hu.due.rewear.config.AppPreferences;
import hu.due.rewear.config.DatabaseManager;
import hu.due.rewear.dao.VatCheckDao;
import hu.due.rewear.i18n.I18nManager;
import hu.due.rewear.i18n.LocalizedError;
import hu.due.rewear.model.EuVatNumber;
import hu.due.rewear.model.PartnerType;
import hu.due.rewear.model.VatCheck;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.function.UnaryOperator;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class VatCheckTest {

    private static final EuVatNumber BUYER = new EuVatNumber("SK", "2020123456");
    private static final EuVatNumber OWN = new EuVatNumber("HU", "27891042");

    @TempDir
    Path temp;

    private HttpServer server;
    private final List<String> asked = new ArrayList<>();

    @BeforeEach
    void loadTexts() {
        I18nManager.getInstance().loadBundledDefault();
    }

    @AfterEach
    void stopServer() {
        if (server != null) {
            server.stop(0);
        }
    }

    @Test
    void numbersAreReadTheWayPeopleTypeThem() {
        assertEquals(Optional.of(BUYER), EuVatNumber.parse("sk 2020 123456", "SK"));
        assertEquals(Optional.of(BUYER), EuVatNumber.parse("2020123456", "SK"));
        assertEquals("EL123456789", EuVatNumber.parse("123456789", "GR").orElseThrow().full());
        assertEquals("HU12345678", EuVatNumber.parse("HU12345678-2-42", "HU").orElseThrow().full());
        assertEquals(Optional.empty(), EuVatNumber.parse("12345678-2-42", "HU"), "a domestic tax number");
        assertEquals(Optional.empty(), EuVatNumber.parse("12345", "US"));
        assertEquals(Optional.of(OWN), EuVatNumber.ownNumber("HU-27891042-2-07"));
        assertEquals(Optional.of(OWN), EuVatNumber.ownNumber("27891042-2-07"));
    }

    @Test
    void theRegistersYesCarriesNameAddressAndConsultationNumber() throws IOException {
        ViesRegistry registry = registry(body -> reply("checkVatApproxResponse", """
                <valid>true</valid><traderName>GreenLoop S.R.O.</traderName>
                <traderAddress>Main 1, Bratislava</traderAddress><requestIdentifier>WAPIAAAA1</requestIdentifier>
                """));

        VatCheckService.Answer answer = registry.ask(BUYER, OWN);

        assertTrue(answer.valid());
        assertEquals("GreenLoop S.R.O.", answer.registeredName());
        assertEquals("Main 1, Bratislava", answer.registeredAddress());
        assertEquals("WAPIAAAA1", answer.consultationNumber());
        assertTrue(asked.get(0).contains("<requesterVatNumber>27891042</requesterVatNumber>"), asked.get(0));
        assertTrue(asked.get(0).contains("<countryCode>SK</countryCode><vatNumber>2020123456</vatNumber>"));
    }

    @Test
    void aRefusedRequesterNumberIsAskedAgainWithoutIt() throws IOException {
        ViesRegistry registry = registry(body -> body.contains("checkVatApprox")
                ? fault("INVALID_REQUESTER_INFO")
                : reply("checkVatResponse", "<valid>false</valid><name>---</name><address>---</address>"));

        VatCheckService.Answer answer = registry.ask(BUYER, OWN);

        assertEquals(false, answer.valid());
        assertNull(answer.registeredName(), "dashes mean the member state does not say");
        assertNull(answer.consultationNumber());
        assertEquals(2, asked.size());
    }

    @Test
    void aRegisterThatCannotAnswerIsNotANo() throws IOException {
        ViesRegistry registry = registry(body -> fault("MS_UNAVAILABLE"));

        assertThrows(IOException.class, () -> registry.ask(BUYER, OWN));
        assertThrows(IOException.class, () -> ViesRegistry.parse(
                reply("checkVatResponse", "").getBytes(StandardCharsets.UTF_8)));
    }

    @Test
    void everyAnswerIsKeptAndASilentRegisterRecordsNothing() {
        AppContext ctx = new AppContext(new DatabaseManager(temp.resolve("vies.db")),
                new AppPreferences(temp.resolve("vies.properties")), I18nManager.getInstance());
        ctx.getSession().login(ctx.getUserDao().findByUsername("manager").orElseThrow());
        long id = ctx.getCustomerDao().insert("Check Buyer", PartnerType.CUSTOMER, "", "", "", "Bratislava",
                "SK2020123456", "SK", "EUR");
        VatCheckDao dao = new VatCheckDao(ctx.getDatabaseManager());
        List<EuVatNumber> requesters = new ArrayList<>();
        VatCheckService service = new VatCheckService(dao, ctx.getCustomerDao(), ctx.getSettingsDao(),
                ctx.getSession(), (buyer, requester) -> {
            requesters.add(requester);
            return new VatCheckService.Answer(true, "Check Buyer", null, "REF-1");
        });

        service.check(id);

        VatCheck kept = service.latestByNumber().get("SK2020123456");
        assertTrue(kept.valid());
        assertEquals("REF-1", kept.consultationNumber());
        assertEquals(Long.valueOf(id), kept.customerId());
        assertEquals(List.of(OWN), requesters);

        VatCheckService silent = new VatCheckService(dao, ctx.getCustomerDao(), ctx.getSettingsDao(),
                ctx.getSession(), (buyer, requester) -> {
            throw new IOException("down");
        });
        IllegalStateException refused = assertThrows(IllegalStateException.class, () -> silent.check(id));
        assertEquals("error.vat.unavailable", ((LocalizedError) refused).messageKey());
        assertEquals(kept.id(), service.latestByNumber().get("SK2020123456").id());

        long domestic = ctx.getCustomerDao().insert("Home Buyer", PartnerType.CUSTOMER, "", "", "", "Pécs",
                "12345678-2-42", "HU", "HUF");
        IllegalArgumentException none = assertThrows(IllegalArgumentException.class, () -> service.check(domestic));
        assertEquals("error.vat.no_number", ((LocalizedError) none).messageKey());
        assertEquals(List.of(OWN), requesters, "nothing was sent for a domestic number");
    }

    private ViesRegistry registry(UnaryOperator<String> answer) throws IOException {
        server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        server.createContext("/vies", exchange -> {
            String body = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
            asked.add(body);
            String text = answer.apply(body);
            byte[] bytes = text.getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(text.contains("Fault") ? 500 : 200, bytes.length);
            exchange.getResponseBody().write(bytes);
            exchange.close();
        });
        server.start();
        URI address = URI.create("http://" + server.getAddress().getHostString() + ":"
                + server.getAddress().getPort() + "/vies");
        return new ViesRegistry(address);
    }

    private static String reply(String operation, String fields) {
        return "<env:Envelope xmlns:env=\"http://schemas.xmlsoap.org/soap/envelope/\"><env:Body>"
                + "<ns2:" + operation + " xmlns:ns2=\"urn:ec.europa.eu:taxud:vies:services:checkVat:types\">"
                + fields.replaceAll("<(/?)(\\w)", "<$1ns2:$2")
                + "</ns2:" + operation + "></env:Body></env:Envelope>";
    }

    private static String fault(String code) {
        return "<env:Envelope xmlns:env=\"http://schemas.xmlsoap.org/soap/envelope/\"><env:Body><env:Fault>"
                + "<faultcode>env:Server</faultcode><faultstring>" + code + "</faultstring>"
                + "</env:Fault></env:Body></env:Envelope>";
    }
}
