package hu.due.rewear.model;

import java.util.Locale;
import java.util.Optional;
import java.util.Set;
import java.util.regex.Pattern;

/** A community VAT number, split the way the EU's register asks for it. */
public record EuVatNumber(String country, String number) {

    /** Greece registers as EL, and Northern Ireland keeps XI for goods. */
    private static final Set<String> PREFIXES = Set.of("AT", "BE", "BG", "CY", "CZ", "DE", "DK", "EE", "EL", "ES",
            "FI", "FR", "HR", "HU", "IE", "IT", "LT", "LU", "LV", "MT", "NL", "PL", "PT", "RO", "SE", "SI", "SK", "XI");
    private static final Pattern SEPARATORS = Pattern.compile("[\\s./-]");
    private static final Pattern NUMBER = Pattern.compile("[0-9A-Z+*]{2,12}");

    /**
     * Reads a number as a person typed it. Without a prefix of its own it takes the partner's country, except
     * for Hungary, where the number on file is the domestic tax number and not a community one.
     */
    public static Optional<EuVatNumber> parse(String raw, String partnerCountry) {
        if (raw == null) {
            return Optional.empty();
        }
        String cleaned = SEPARATORS.matcher(raw).replaceAll("").toUpperCase(Locale.ROOT);
        String prefix;
        String number;
        if (cleaned.length() > 2 && PREFIXES.contains(cleaned.substring(0, 2))) {
            prefix = cleaned.substring(0, 2);
            number = cleaned.substring(2);
        } else {
            String country = partnerCountry == null ? "" : partnerCountry.trim().toUpperCase(Locale.ROOT);
            prefix = "GR".equals(country) ? "EL" : country;
            number = cleaned;
            if ("HU".equals(prefix) || !PREFIXES.contains(prefix)) {
                return Optional.empty();
            }
        }
        // The Hungarian community number is the first eight digits of the domestic one.
        if ("HU".equals(prefix) && number.matches("\\d{11}")) {
            number = number.substring(0, 8);
        }
        return NUMBER.matcher(number).matches() ? Optional.of(new EuVatNumber(prefix, number)) : Optional.empty();
    }

    /** The company's own number, whose country is Hungary whether or not it says so. */
    public static Optional<EuVatNumber> ownNumber(String companyTaxNumber) {
        if (companyTaxNumber == null) {
            return Optional.empty();
        }
        String cleaned = SEPARATORS.matcher(companyTaxNumber).replaceAll("").toUpperCase(Locale.ROOT);
        return parse(cleaned.matches("\\d.*") ? "HU" + cleaned : cleaned, "HU");
    }

    public String full() {
        return country + number;
    }
}
