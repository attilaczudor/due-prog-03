package hu.due.rewear.model;

import hu.due.rewear.i18n.UserFacingException;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.text.DecimalFormat;
import java.text.DecimalFormatSymbols;
import java.util.Locale;
import java.util.regex.Pattern;

/**
 * Supported operating currencies for pricing, customer orders, invoices, expenses, and P&L reporting.
 * EUR uses 2 decimal places; HUF uses whole Forints (0 decimal places) per Hungarian accounting practice.
 */
public enum CurrencyCode {
    EUR(2),
    HUF(0);

    public static final BigDecimal DEFAULT_EUR_HUF_RATE = new BigDecimal("400.00");

    private static final Pattern ASCII_DIGITS = Pattern.compile("\\d+");
    private static final Pattern GROUPED_DOT = Pattern.compile("\\d{1,3}(?:\\.\\d{3})+");
    private static final Pattern GROUPED_COMMA = Pattern.compile("\\d{1,3}(?:,\\d{3})+");

    private final int scale;

    CurrencyCode(int scale) {
        this.scale = scale;
    }

    public int scale() {
        return scale;
    }

    public static CurrencyCode parse(String raw) {
        if (raw == null || raw.isBlank()) {
            return EUR;
        }
        String normalized = raw.trim().toUpperCase(Locale.ROOT);
        if ("HUF".equals(normalized) || "FT".equals(normalized)) {
            return HUF;
        }
        return EUR;
    }

    public BigDecimal round(BigDecimal amount) {
        BigDecimal safe = amount != null ? amount : BigDecimal.ZERO;
        return safe.setScale(scale, RoundingMode.HALF_UP);
    }

    /** Formats amount with thousands spaces and currency suffix, e.g. "1 250.50 EUR" or "185 000 HUF". */
    public String format(BigDecimal amount) {
        return formatNumber(amount) + " " + name();
    }

    /** Formats signed amount with explicit + or - prefix and currency suffix. */
    public String formatSigned(BigDecimal amount) {
        BigDecimal rounded = round(amount);
        String prefix = rounded.signum() > 0 ? "+" : "";
        return prefix + formatNumber(rounded) + " " + name();
    }

    /** Formats numeric part with thousands spaces (no currency code), e.g. "1 250.50" or "185 000". */
    public String formatNumber(BigDecimal amount) {
        BigDecimal rounded = round(amount);
        DecimalFormatSymbols sym = new DecimalFormatSymbols(Locale.US);
        sym.setGroupingSeparator(' ');
        sym.setDecimalSeparator('.');
        String pattern = scale == 0 ? "#,##0" : "#,##0.00";
        DecimalFormat df = new DecimalFormat(pattern, sym);
        return df.format(rounded);
    }

    /** Plain machine-friendly string without grouping spaces (for CSV & text inputs). */
    public String formatPlain(BigDecimal amount) {
        return round(amount).toPlainString();
    }

    /** Converts an amount from this currency to the target currency using the supplied HUF-per-1-EUR rate. */
    public BigDecimal convertTo(BigDecimal amount, CurrencyCode target, BigDecimal eurToHufRate) {
        BigDecimal safe = amount != null ? amount : BigDecimal.ZERO;
        if (target == null || target == this) {
            return round(safe);
        }
        BigDecimal rate = (eurToHufRate != null && eurToHufRate.compareTo(BigDecimal.ZERO) > 0)
                ? eurToHufRate : DEFAULT_EUR_HUF_RATE;
        if (this == EUR && target == HUF) {
            return target.round(safe.multiply(rate));
        }
        // HUF -> EUR
        return target.round(safe.divide(rate, 4, RoundingMode.HALF_UP));
    }

    /**
     * Parses user-typed decimal amounts forgiving spaces (including NBSP and narrow NBSP), Unicode minus,
     * and European or US thousands grouping (e.g. {@code "1 850,50"}, {@code "1.250,50"}, {@code "1,250.50"}).
     */
    public static BigDecimal parseAmount(String raw) {
        if (raw == null || raw.isBlank()) {
            throw UserFacingException.invalidInput("error.amount_required", "Amount is required.");
        }
        String cleaned = raw.trim()
                .replace('\u2212', '-')
                .replace(" ", "")
                .replace("\u00A0", "")
                .replace("\u202F", "")
                .replace("\u2009", "");
        if (cleaned.isEmpty()) {
            throw UserFacingException.invalidInput("error.amount_required", "Amount is required.");
        }
        String sign = "";
        String body = cleaned;
        if (cleaned.charAt(0) == '+' || cleaned.charAt(0) == '-') {
            sign = cleaned.charAt(0) == '-' ? "-" : "";
            body = cleaned.substring(1);
        }
        if (body.isEmpty()) {
            throw UserFacingException.invalidInput("error.number_invalid", "Invalid number: " + raw, raw);
        }

        int firstDot = body.indexOf('.');
        int lastDot = body.lastIndexOf('.');
        int firstComma = body.indexOf(',');
        int lastComma = body.lastIndexOf(',');
        boolean hasDot = firstDot >= 0;
        boolean hasComma = firstComma >= 0;

        String normalized;
        if (hasDot && hasComma) {
            boolean dotIsDecimal = lastDot > lastComma;
            int decIdx = dotIsDecimal ? lastDot : lastComma;
            int firstDecIdx = dotIsDecimal ? firstDot : firstComma;
            if (firstDecIdx != decIdx) {
                throw UserFacingException.invalidInput("error.number_invalid", "Invalid number: " + raw, raw);
            }
            String intPart = body.substring(0, decIdx);
            String fracPart = body.substring(decIdx + 1);
            Pattern expectedGrouping = dotIsDecimal ? GROUPED_COMMA : GROUPED_DOT;
            if (!expectedGrouping.matcher(intPart).matches() || !ASCII_DIGITS.matcher(fracPart).matches()) {
                throw UserFacingException.invalidInput("error.number_invalid", "Invalid number: " + raw, raw);
            }
            String groupSep = dotIsDecimal ? "," : ".";
            normalized = intPart.replace(groupSep, "") + "." + fracPart;
        } else if (hasComma) {
            if (firstComma == lastComma) {
                String intPart = body.substring(0, firstComma);
                String fracPart = body.substring(firstComma + 1);
                if (!ASCII_DIGITS.matcher(intPart).matches() || !ASCII_DIGITS.matcher(fracPart).matches()) {
                    throw UserFacingException.invalidInput("error.number_invalid", "Invalid number: " + raw, raw);
                }
                normalized = intPart + "." + fracPart;
            } else {
                if (!GROUPED_COMMA.matcher(body).matches()) {
                    throw UserFacingException.invalidInput("error.number_invalid", "Invalid number: " + raw, raw);
                }
                normalized = body.replace(",", "");
            }
        } else if (hasDot) {
            if (firstDot == lastDot) {
                String intPart = body.substring(0, firstDot);
                String fracPart = body.substring(firstDot + 1);
                if (!ASCII_DIGITS.matcher(intPart).matches() || !ASCII_DIGITS.matcher(fracPart).matches()) {
                    throw UserFacingException.invalidInput("error.number_invalid", "Invalid number: " + raw, raw);
                }
                normalized = body;
            } else {
                if (!GROUPED_DOT.matcher(body).matches()) {
                    throw UserFacingException.invalidInput("error.number_invalid", "Invalid number: " + raw, raw);
                }
                normalized = body.replace(".", "");
            }
        } else {
            if (!ASCII_DIGITS.matcher(body).matches()) {
                throw UserFacingException.invalidInput("error.number_invalid", "Invalid number: " + raw, raw);
            }
            normalized = body;
        }
        return new BigDecimal(sign + normalized);
    }
}
