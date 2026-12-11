package hu.due.rewear.nav;

import javax.xml.XMLConstants;
import javax.xml.transform.Source;
import javax.xml.transform.stream.StreamSource;
import javax.xml.validation.SchemaFactory;
import java.io.IOException;
import java.io.StringReader;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * NAV's own published schema, applied to what the application would send.
 *
 * <p>The files are NAV's and are not part of this repository. Put {@code common.xsd}, {@code invoiceBase.xsd}
 * and {@code invoiceData.xsd} in {@code docs/nav-xsd/} to run these checks; without them they are skipped.
 */
final class NavSchema {

    private static final Path FOLDER = Path.of("docs", "nav-xsd");

    private NavSchema() { }

    static void assertValid(String invoiceData) {
        Path[] files = {FOLDER.resolve("common.xsd"), FOLDER.resolve("invoiceBase.xsd"),
                FOLDER.resolve("invoiceData.xsd")};
        for (Path file : files) {
            assumeTrue(Files.isRegularFile(file), () -> "NAV schema not present: " + file);
        }
        assertDoesNotThrow(() -> validate(files, invoiceData), invoiceData);
    }

    private static void validate(Path[] files, String xml) throws org.xml.sax.SAXException, IOException {
        SchemaFactory factory = SchemaFactory.newInstance(XMLConstants.W3C_XML_SCHEMA_NS_URI);
        factory.setProperty(XMLConstants.ACCESS_EXTERNAL_DTD, "");
        factory.setProperty(XMLConstants.ACCESS_EXTERNAL_SCHEMA, "");
        Source[] sources = new Source[files.length];
        for (int i = 0; i < files.length; i++) {
            sources[i] = new StreamSource(files[i].toFile());
        }
        factory.newSchema(sources).newValidator().validate(new StreamSource(new StringReader(xml)));
    }
}
