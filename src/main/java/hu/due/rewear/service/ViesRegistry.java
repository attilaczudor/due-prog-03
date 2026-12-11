package hu.due.rewear.service;

import hu.due.rewear.model.EuVatNumber;
import org.w3c.dom.Document;
import org.w3c.dom.NodeList;
import org.xml.sax.SAXException;

import javax.xml.XMLConstants;
import javax.xml.parsers.DocumentBuilderFactory;
import javax.xml.parsers.ParserConfigurationException;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InterruptedIOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;

/** The European Commission's VAT number register (VIES), over its SOAP service. */
public final class ViesRegistry implements VatCheckService.Registry {

    private static final URI SERVICE = URI.create("https://ec.europa.eu/taxation_customs/vies/services/checkVatService");
    private static final String TYPES = "urn:ec.europa.eu:taxud:vies:services:checkVat:types";
    /** Member states answer slowly at times; the screen stays usable meanwhile. */
    private static final Duration CONNECT_TIMEOUT = Duration.ofSeconds(5);
    private static final Duration REQUEST_TIMEOUT = Duration.ofSeconds(20);
    /** The register refused the asking company's number, not the buyer's. */
    private static final String BAD_REQUESTER = "INVALID_REQUESTER_INFO";

    private final URI service;

    public ViesRegistry() {
        this(SERVICE);
    }

    ViesRegistry(URI service) {
        this.service = service;
    }

    /** The register answered with a fault instead of a yes or no. */
    static final class Fault extends IOException {
        private final String code;

        Fault(String code) {
            super("The VAT register answered " + code);
            this.code = code;
        }
    }

    /**
     * Naming the asking company earns a consultation number, which is the stronger evidence. If the register
     * does not accept that number, the question is asked again without it.
     */
    @Override
    public VatCheckService.Answer ask(EuVatNumber buyer, EuVatNumber requester) throws IOException {
        if (requester != null) {
            try {
                return parse(post(envelope("checkVatApprox", buyer,
                        element("requesterCountryCode", requester.country())
                                + element("requesterVatNumber", requester.number()))));
            } catch (Fault fault) {
                if (!BAD_REQUESTER.equals(fault.code)) {
                    throw fault;
                }
            }
        }
        return parse(post(envelope("checkVat", buyer, "")));
    }

    private static String envelope(String operation, EuVatNumber buyer, String extra) {
        return "<soap:Envelope xmlns:soap=\"http://schemas.xmlsoap.org/soap/envelope/\"><soap:Body>"
                + "<" + operation + " xmlns=\"" + TYPES + "\">"
                + element("countryCode", buyer.country())
                + element("vatNumber", buyer.number())
                + extra
                + "</" + operation + "></soap:Body></soap:Envelope>";
    }

    /** Values come from {@link EuVatNumber}, whose characters need no escaping. */
    private static String element(String name, String value) {
        return "<" + name + ">" + value + "</" + name + ">";
    }

    private byte[] post(String body) throws IOException {
        HttpRequest request = HttpRequest.newBuilder(service)
                .timeout(REQUEST_TIMEOUT)
                .header("Content-Type", "text/xml; charset=utf-8")
                .header("SOAPAction", "\"\"")
                .POST(HttpRequest.BodyPublishers.ofString(body, StandardCharsets.UTF_8))
                .build();
        try {
            HttpResponse<byte[]> response = HttpClient.newBuilder().connectTimeout(CONNECT_TIMEOUT).build()
                    .send(request, HttpResponse.BodyHandlers.ofByteArray());
            // A fault may come with status 500, so the body is read before the status is judged.
            if (response.statusCode() != 200 && response.statusCode() != 500) {
                throw new IOException("The VAT register answered with HTTP " + response.statusCode());
            }
            return response.body();
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            throw new InterruptedIOException("Interrupted while asking the VAT register");
        }
    }

    static VatCheckService.Answer parse(byte[] response) throws IOException {
        Document document = xml(response);
        String fault = text(document, "faultstring");
        if (fault != null) {
            throw new Fault(fault.trim());
        }
        String valid = text(document, "valid");
        if (!"true".equals(valid) && !"false".equals(valid)) {
            throw new IOException("The VAT register's answer says neither yes nor no");
        }
        // checkVat calls these name and address, checkVatApprox traderName and traderAddress.
        return new VatCheckService.Answer("true".equals(valid),
                disclosed(first(text(document, "name"), text(document, "traderName"))),
                disclosed(first(text(document, "address"), text(document, "traderAddress"))),
                disclosed(text(document, "requestIdentifier")));
    }

    private static String first(String one, String other) {
        return one != null ? one : other;
    }

    /** Several member states withhold the name and send dashes instead. */
    private static String disclosed(String value) {
        if (value == null || value.isBlank() || "---".equals(value.trim())) {
            return null;
        }
        return value.trim();
    }

    private static String text(Document document, String localName) {
        NodeList found = document.getElementsByTagNameNS("*", localName);
        return found.getLength() == 0 ? null : found.item(0).getTextContent();
    }

    private static Document xml(byte[] bytes) throws IOException {
        try {
            DocumentBuilderFactory factory = DocumentBuilderFactory.newInstance();
            factory.setNamespaceAware(true);
            factory.setFeature("http://apache.org/xml/features/disallow-doctype-decl", true);
            factory.setFeature(XMLConstants.FEATURE_SECURE_PROCESSING, true);
            return factory.newDocumentBuilder().parse(new ByteArrayInputStream(bytes));
        } catch (ParserConfigurationException | SAXException ex) {
            throw new IOException("The VAT register's answer could not be read", ex);
        }
    }
}
