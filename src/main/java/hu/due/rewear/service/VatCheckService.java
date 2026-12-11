package hu.due.rewear.service;

import hu.due.rewear.dao.CustomerDao;
import hu.due.rewear.dao.SettingsDao;
import hu.due.rewear.dao.VatCheckDao;
import hu.due.rewear.i18n.UserFacingException;
import hu.due.rewear.model.Customer;
import hu.due.rewear.model.EuVatNumber;
import hu.due.rewear.model.User;
import hu.due.rewear.model.VatCheck;
import hu.due.rewear.util.BusinessClock;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.util.Map;
import java.util.Optional;

/** Asks the EU register whether a partner's VAT number is valid, and keeps every answer. */
public final class VatCheckService {

    private static final Logger LOG = LoggerFactory.getLogger(VatCheckService.class);

    public record Answer(boolean valid, String registeredName, String registeredAddress, String consultationNumber) { }

    /** The register itself, so that a test can answer in its place. */
    @FunctionalInterface
    public interface Registry {
        /** @param requester the asking company's own number, or {@code null} if it has none */
        Answer ask(EuVatNumber buyer, EuVatNumber requester) throws IOException;
    }

    private final VatCheckDao checks;
    private final CustomerDao customers;
    private final SettingsDao settings;
    private final SessionContext session;
    private final Registry registry;

    public VatCheckService(VatCheckDao checks, CustomerDao customers, SettingsDao settings,
                           SessionContext session, Registry registry) {
        this.checks = checks;
        this.customers = customers;
        this.settings = settings;
        this.session = session;
        this.registry = registry;
    }

    /** The number that would be asked about, if the partner has one the EU register knows the shape of. */
    public static Optional<EuVatNumber> numberOf(Customer partner) {
        return EuVatNumber.parse(partner.taxNumber(), partner.effectiveCountryCode());
    }

    /** Waits for the register, so call it away from the event thread. */
    public VatCheck check(long customerId) {
        User user = session.requireCurrentUser();
        if (user.roleCode().isReadOnly()) {
            throw UserFacingException.accessDenied("error.read_only", "This user type can look but not change.");
        }
        Customer partner = customers.findById(customerId)
                .orElseThrow(() -> new IllegalArgumentException("Partner not found: " + customerId));
        EuVatNumber number = numberOf(partner).orElseThrow(() -> UserFacingException.invalidInput(
                "error.vat.no_number", "This partner has no EU VAT number to check."));
        EuVatNumber requester = EuVatNumber.ownNumber(settings.getCompanyProfile().taxNumber()).orElse(null);
        Answer answer;
        try {
            answer = registry.ask(number, requester);
        } catch (IOException ex) {
            LOG.warn("The VAT register did not answer", ex);
            throw UserFacingException.invalidState("error.vat.unavailable",
                    "The EU VAT register did not answer. Nothing was recorded; try again later.");
        }
        return checks.insert(partner.id(), number.full(), answer.valid(), answer.consultationNumber(),
                answer.registeredName(), answer.registeredAddress(), BusinessClock.now(), user.id());
    }

    public Map<String, VatCheck> latestByNumber() {
        return checks.latestByNumber();
    }
}
