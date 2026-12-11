package hu.due.rewear.service;

import hu.due.rewear.dao.SettingsDao;
import hu.due.rewear.i18n.UserFacingException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.LocalDate;
import java.time.format.DateTimeParseException;
import java.util.Objects;
import java.util.Optional;

/**
 * The forint exchange rate a new foreign-currency invoice records: the Hungarian National Bank's rate
 * for the issue date, or the last one it published before that day.
 *
 * <p>When no rate can be had the invoice is not saved with a made-up figure. {@link Unavailable} carries
 * what the person needs to decide: they type a rate, reuse the last one fetched, or give up.
 */
public final class ExchangeRates {

    private static final Logger log = LoggerFactory.getLogger(ExchangeRates.class);
    private static final String LAST_FETCHED = "fx.mnb.last.";

    /** Forints per one unit of a currency, and the day the rate was published for. */
    public record Rate(BigDecimal forints, LocalDate date) {
    }

    /** Where published rates come from. */
    @FunctionalInterface
    public interface Source {

        Optional<Rate> onOrBefore(String currency, LocalDate date) throws IOException;

        /** The National Bank, unless {@code rewear.fx.fixed} pins one rate (tests and offline rehearsals). */
        static Source configured() {
            String fixed = System.getProperty("rewear.fx.fixed");
            if (fixed == null || fixed.isBlank()) {
                return new MnbRateSource();
            }
            BigDecimal rate = new BigDecimal(fixed.trim());
            return (currency, date) -> Optional.of(new Rate(rate, date));
        }
    }

    /** No rate could be had for this currency and day. */
    public static final class Unavailable extends UserFacingException {
        private final String currency;
        private final transient Rate lastFetched;

        private Unavailable(String currency, LocalDate date, Rate lastFetched, Throwable cause) {
            super("error.fx.rate_unavailable", cause, currency, date.toString());
            this.currency = currency;
            this.lastFetched = lastFetched;
        }

        public String currency() {
            return currency;
        }

        /** The newest rate an earlier invoice got from the bank, if there was one. */
        public Optional<Rate> lastFetched() {
            return Optional.ofNullable(lastFetched);
        }
    }

    private final Source source;
    private final SettingsDao settings;

    public ExchangeRates(Source source, SettingsDao settings) {
        this.source = Objects.requireNonNull(source, "source");
        this.settings = Objects.requireNonNull(settings, "settings");
    }

    /**
     * @param chosen the rate the person decided on after {@link Unavailable}, or {@code null} to ask the source
     */
    public BigDecimal forInvoice(String currency, LocalDate issueDate, BigDecimal chosen) {
        if ("HUF".equalsIgnoreCase(currency)) {
            return BigDecimal.ONE;
        }
        if (chosen != null) {
            if (chosen.signum() <= 0) {
                throw UserFacingException.invalidInput("error.fx.rate_positive",
                        "The exchange rate must be greater than zero.");
            }
            return chosen.setScale(6, RoundingMode.HALF_UP);
        }
        Throwable cause = null;
        try {
            Optional<Rate> published = source.onOrBefore(currency, issueDate);
            if (published.isPresent()) {
                remember(currency, published.get());
                return published.get().forints();
            }
        } catch (IOException ex) {
            log.warn("No exchange rate for {} on {}", currency, issueDate, ex);
            cause = ex;
        }
        throw new Unavailable(currency, issueDate, lastFetched(currency).orElse(null), cause);
    }

    private void remember(String currency, Rate rate) {
        Optional<Rate> known = lastFetched(currency);
        if (known.isEmpty() || !rate.date().isBefore(known.get().date())) {
            settings.set(LAST_FETCHED + currency, rate.date() + "|" + rate.forints().toPlainString());
        }
    }

    private Optional<Rate> lastFetched(String currency) {
        return settings.get(LAST_FETCHED + currency).flatMap(stored -> {
            String[] parts = stored.split("\\|", 2);
            try {
                return Optional.of(new Rate(new BigDecimal(parts[1]), LocalDate.parse(parts[0])));
            } catch (ArrayIndexOutOfBoundsException | NumberFormatException | DateTimeParseException ex) {
                log.warn("Ignoring an unreadable stored exchange rate for {}", currency);
                return Optional.empty();
            }
        });
    }
}
