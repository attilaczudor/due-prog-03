package hu.due.rewear.service;

import org.w3c.dom.Document;
import org.w3c.dom.Element;
import org.w3c.dom.NodeList;
import org.xml.sax.SAXException;

import javax.xml.XMLConstants;
import javax.xml.parsers.DocumentBuilderFactory;
import javax.xml.parsers.ParserConfigurationException;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InterruptedIOException;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.LocalDate;
import java.time.format.DateTimeParseException;
import java.util.Optional;
import java.util.regex.Pattern;

/** The official rates of the Magyar Nemzeti Bank, from its public SOAP service. */
public final class MnbRateSource implements ExchangeRates.Source {

    /** The bank publishes this service over plain HTTP only; the HTTPS address answers "not found". */
    private static final URI SERVICE = URI.create("http://www.mnb.hu/arfolyamok.asmx");
    private static final String NAMESPACE = "http://www.mnb.hu/webservices/";
    /** The save button waits for the answer, so a silent server must not hold it for long. */
    private static final Duration CONNECT_TIMEOUT = Duration.ofSeconds(3);
    private static final Duration REQUEST_TIMEOUT = Duration.ofSeconds(5);
    /** Longer than any run of days without a published rate. */
    private static final int LOOK_BACK_DAYS = 14;
    private static final Pattern CURRENCY = Pattern.compile("[A-Z]{3}");

    @Override
    public Optional<ExchangeRates.Rate> onOrBefore(String currency, LocalDate date) throws IOException {
        if (!CURRENCY.matcher(currency).matches()) {
            return Optional.empty();
        }
        String body = "<soap:Envelope xmlns:soap=\"http://schemas.xmlsoap.org/soap/envelope/\"><soap:Body>"
                + "<GetExchangeRates xmlns=\"" + NAMESPACE + "\">"
                + "<startDate>" + date.minusDays(LOOK_BACK_DAYS) + "</startDate>"
                + "<endDate>" + date + "</endDate>"
                + "<currencyNames>" + currency + "</currencyNames>"
                + "</GetExchangeRates></soap:Body></soap:Envelope>";
        HttpRequest request = HttpRequest.newBuilder(SERVICE)
                .timeout(REQUEST_TIMEOUT)
                .header("Content-Type", "text/xml; charset=utf-8")
                .header("SOAPAction", "\"" + NAMESPACE + "MNBArfolyamServiceSoap/GetExchangeRates\"")
                .POST(HttpRequest.BodyPublishers.ofString(body, StandardCharsets.UTF_8))
                .build();
        try {
            HttpResponse<byte[]> response = HttpClient.newBuilder().connectTimeout(CONNECT_TIMEOUT).build()
                    .send(request, HttpResponse.BodyHandlers.ofByteArray());
            if (response.statusCode() != 200) {
                throw new IOException("MNB answered with HTTP " + response.statusCode());
            }
            return parse(response.body(), currency, date);
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            throw new InterruptedIOException("Interrupted while asking MNB for a rate");
        }
    }

    /** The newest rate on or before {@code date} in a service response. */
    static Optional<ExchangeRates.Rate> parse(byte[] response, String currency, LocalDate date) throws IOException {
        // The rates arrive as a second XML document, escaped inside the SOAP result element.
        NodeList result = xml(response).getElementsByTagNameNS(NAMESPACE, "GetExchangeRatesResult");
        if (result.getLength() != 1) {
            throw new IOException("MNB's answer holds no result");
        }
        NodeList days = xml(result.item(0).getTextContent().getBytes(StandardCharsets.UTF_8))
                .getElementsByTagName("Day");
        ExchangeRates.Rate newest = null;
        try {
            for (int i = 0; i < days.getLength(); i++) {
                Element day = (Element) days.item(i);
                LocalDate published = LocalDate.parse(day.getAttribute("date"));
                if (published.isAfter(date) || (newest != null && !published.isAfter(newest.date()))) {
                    continue;
                }
                NodeList rates = day.getElementsByTagName("Rate");
                for (int j = 0; j < rates.getLength(); j++) {
                    Element rate = (Element) rates.item(j);
                    if (currency.equals(rate.getAttribute("curr"))) {
                        BigDecimal forints = new BigDecimal(rate.getTextContent().trim().replace(',', '.'))
                                .divide(new BigDecimal(rate.getAttribute("unit")), 6, RoundingMode.HALF_UP)
                                .stripTrailingZeros();
                        if (forints.signum() > 0) {
                            newest = new ExchangeRates.Rate(forints, published);
                        }
                    }
                }
            }
        } catch (DateTimeParseException | NumberFormatException | ArithmeticException ex) {
            throw new IOException("MNB's answer could not be read", ex);
        }
        return Optional.ofNullable(newest);
    }

    private static Document xml(byte[] bytes) throws IOException {
        try {
            DocumentBuilderFactory factory = DocumentBuilderFactory.newInstance();
            factory.setNamespaceAware(true);
            factory.setFeature("http://apache.org/xml/features/disallow-doctype-decl", true);
            factory.setFeature(XMLConstants.FEATURE_SECURE_PROCESSING, true);
            return factory.newDocumentBuilder().parse(new ByteArrayInputStream(bytes));
        } catch (ParserConfigurationException | SAXException ex) {
            throw new IOException("MNB's answer could not be read", ex);
        }
    }
}
