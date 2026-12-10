package hu.due.rewear.ui;

import hu.due.rewear.i18n.I18nManager;
import hu.due.rewear.i18n.UserFacingException;
import hu.due.rewear.model.CurrencyCode;

import javax.swing.JTextField;
import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;
import java.time.format.ResolverStyle;
import java.util.Objects;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Unified localized parsing helpers for dates, wall-clock date-times, decimal numbers, and whole integers
 * entered in Swing views and dialogs.
 */
public final class UiParse {

    private static final DateTimeFormatter ISO_DATE =
            DateTimeFormatter.ofPattern("uuuu-M-d").withResolverStyle(ResolverStyle.STRICT);
    private static final DateTimeFormatter DOTTED_DATE =
            DateTimeFormatter.ofPattern("uuuu.M.d").withResolverStyle(ResolverStyle.STRICT);
    private static final DateTimeFormatter SLASH_DATE =
            DateTimeFormatter.ofPattern("uuuu/M/d").withResolverStyle(ResolverStyle.STRICT);
    private static final DateTimeFormatter WALL_TIME =
            DateTimeFormatter.ofPattern("H:mm[:ss]").withResolverStyle(ResolverStyle.STRICT);

    private static final Pattern DATE_TIME_SPLIT =
            Pattern.compile("^(.+?)(?:[Tt]|\\s+)(\\d{1,2}:\\d{2}(?::\\d{2})?)$");
    private static final Pattern DOT_SPACES = Pattern.compile("\\s*\\.\\s*");
    private static final Pattern ASCII_DIGITS = Pattern.compile("\\d+");
    private static final Pattern GROUPED_DOT = Pattern.compile("\\d{1,3}(?:\\.\\d{3})+");
    private static final Pattern GROUPED_COMMA = Pattern.compile("\\d{1,3}(?:,\\d{3})+");

    private UiParse() {
    }

    public static LocalDate date(JTextField field, I18nManager i18n) {
        Objects.requireNonNull(field, "field");
        return date(field.getText(), i18n);
    }

    public static LocalDate date(String raw, I18nManager i18n) {
        Objects.requireNonNull(i18n, "i18n");
        String cleaned = normalizeSpaces(raw);
        if (cleaned.isEmpty()) {
            throw UserFacingException.invalidInput("validation.date_invalid", i18n.t("validation.date_invalid"));
        }
        try {
            return parseStrictDate(cleaned);
        } catch (DateTimeParseException | IllegalArgumentException ex) {
            throw UserFacingException.invalidInput("validation.date_invalid", i18n.t("validation.date_invalid"));
        }
    }

    public static LocalDate optionalDate(JTextField field, I18nManager i18n) {
        Objects.requireNonNull(field, "field");
        return optionalDate(field.getText(), i18n);
    }

    public static LocalDate optionalDate(String raw, I18nManager i18n) {
        Objects.requireNonNull(i18n, "i18n");
        String cleaned = normalizeSpaces(raw);
        if (cleaned.isEmpty()) {
            return null;
        }
        return date(cleaned, i18n);
    }

    public static LocalDateTime dateTime(JTextField field, I18nManager i18n) {
        Objects.requireNonNull(field, "field");
        return dateTime(field.getText(), i18n);
    }

    public static LocalDateTime dateTime(String raw, I18nManager i18n) {
        Objects.requireNonNull(i18n, "i18n");
        String cleaned = normalizeSpaces(raw);
        if (cleaned.isEmpty()) {
            throw UserFacingException.invalidInput("validation.datetime_invalid",
                    i18n.t("validation.datetime_invalid"));
        }
        Matcher matcher = DATE_TIME_SPLIT.matcher(cleaned);
        if (!matcher.matches()) {
            throw UserFacingException.invalidInput("validation.datetime_invalid",
                    i18n.t("validation.datetime_invalid"));
        }
        try {
            LocalDate datePart = parseStrictDate(matcher.group(1).strip());
            LocalTime timePart = LocalTime.parse(matcher.group(2), WALL_TIME);
            return LocalDateTime.of(datePart, timePart);
        } catch (DateTimeParseException | IllegalArgumentException ex) {
            throw UserFacingException.invalidInput("validation.datetime_invalid",
                    i18n.t("validation.datetime_invalid"));
        }
    }

    public static BigDecimal decimal(JTextField field, I18nManager i18n) {
        Objects.requireNonNull(field, "field");
        return decimal(field.getText(), i18n);
    }

    public static BigDecimal decimal(String raw, I18nManager i18n) {
        Objects.requireNonNull(i18n, "i18n");
        try {
            return CurrencyCode.parseAmount(raw);
        } catch (IllegalArgumentException ex) {
            throw UserFacingException.invalidInput("validation.decimal_invalid",
                    i18n.t("validation.decimal_invalid"));
        }
    }

    public static BigDecimal optionalDecimal(JTextField field, I18nManager i18n) {
        Objects.requireNonNull(field, "field");
        return optionalDecimal(field.getText(), i18n);
    }

    public static BigDecimal optionalDecimal(String raw, I18nManager i18n) {
        Objects.requireNonNull(i18n, "i18n");
        String cleaned = normalizeSpaces(raw);
        if (cleaned.isEmpty()) {
            return null;
        }
        return decimal(cleaned, i18n);
    }

    /**
     * A package weight as typed: a whole number of kilograms, at least one, written without a decimal point.
     * Null when the text is blank or is not such a number, so the caller can show its own message.
     */
    public static BigDecimal wholeKilogramsOrNull(String raw, I18nManager i18n) {
        Objects.requireNonNull(i18n, "i18n");
        String cleaned = normalizeSpaces(raw);
        if (cleaned.isEmpty()) {
            return null;
        }
        try {
            BigDecimal value = decimal(cleaned, i18n);
            if (value.compareTo(BigDecimal.ONE) < 0 || value.stripTrailingZeros().scale() > 0) {
                return null;
            }
            return value.setScale(0, java.math.RoundingMode.UNNECESSARY);
        } catch (UserFacingException ex) {
            return null;
        }
    }

    public static long wholeLong(JTextField field, I18nManager i18n) {
        Objects.requireNonNull(field, "field");
        return wholeLong(field.getText(), i18n);
    }

    public static long wholeLong(String raw, I18nManager i18n) {
        Objects.requireNonNull(i18n, "i18n");
        String cleaned = normalizeSpaces(raw)
                .replace('\u2212', '-')
                .replace(" ", "");
        if (cleaned.isEmpty()) {
            throw UserFacingException.invalidInput("validation.integer_invalid",
                    i18n.t("validation.integer_invalid"));
        }
        String sign = "";
        String body = cleaned;
        if (cleaned.charAt(0) == '+' || cleaned.charAt(0) == '-') {
            sign = cleaned.charAt(0) == '-' ? "-" : "";
            body = cleaned.substring(1);
        }
        String normalized;
        if (ASCII_DIGITS.matcher(body).matches()) {
            normalized = body;
        } else if (GROUPED_DOT.matcher(body).matches()) {
            normalized = body.replace(".", "");
        } else if (GROUPED_COMMA.matcher(body).matches()) {
            normalized = body.replace(",", "");
        } else {
            throw UserFacingException.invalidInput("validation.integer_invalid",
                    i18n.t("validation.integer_invalid"));
        }
        try {
            return Long.parseLong(sign + normalized);
        } catch (NumberFormatException ex) {
            throw UserFacingException.invalidInput("validation.integer_invalid",
                    i18n.t("validation.integer_invalid"));
        }
    }

    private static String normalizeSpaces(String raw) {
        if (raw == null) {
            return "";
        }
        return raw.replace('\u00A0', ' ')
                .replace('\u202F', ' ')
                .replace('\u2009', ' ')
                .strip();
    }

    private static LocalDate parseStrictDate(String normalized) {
        if (normalized.indexOf('-') >= 0) {
            return LocalDate.parse(normalized, ISO_DATE);
        }
        if (normalized.indexOf('/') >= 0) {
            return LocalDate.parse(normalized, SLASH_DATE);
        }
        if (normalized.indexOf('.') >= 0) {
            String dotted = DOT_SPACES.matcher(normalized).replaceAll(".");
            if (dotted.endsWith("..")) {
                throw UserFacingException.invalidInput("validation.date_invalid", "Trailing double dot");
            }
            if (dotted.endsWith(".")) {
                dotted = dotted.substring(0, dotted.length() - 1);
            }
            return LocalDate.parse(dotted, DOTTED_DATE);
        }
        throw UserFacingException.invalidInput("validation.date_invalid", "Unsupported date format");
    }
}
