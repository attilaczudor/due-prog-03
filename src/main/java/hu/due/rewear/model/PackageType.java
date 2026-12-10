package hu.due.rewear.model;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.List;
import java.util.TreeSet;
import java.util.stream.Collectors;

/**
 * Packaging container lookup ({@code PACKAGETYPE} QR segment, e.g. Compressed Bale, Clear Bag, Box, Pallet)
 * defining tare weight, maximum recommended weight capacity and the whole-kilogram weights a package of this
 * type is usually made up to (a clear bag at 15, 20 or 25 kg; a bale at 45 or 55 kg).
 *
 * <p>The common weights are offered first at intake. They are a convenience, not a limit: any whole number of
 * kilograms from one upwards can still be entered.
 */
public record PackageType(
        long id,
        String code,
        String nameEn,
        String nameHu,
        BigDecimal tareWeightKg,
        BigDecimal maxWeightKg,
        List<Integer> commonWeightsKg,
        boolean active
) {
    /** The largest weight one package can be recorded at, in kilograms. */
    public static final int MAX_COMMON_WEIGHT_KG = 100_000;

    public PackageType {
        commonWeightsKg = commonWeightsKg == null ? List.of() : List.copyOf(commonWeightsKg);
    }

    public PackageType(long id, String code, String nameEn, String nameHu,
                       BigDecimal tareWeightKg, BigDecimal maxWeightKg, boolean active) {
        this(id, code, nameEn, nameHu, tareWeightKg, maxWeightKg, List.of(), active);
    }

    public String localizedName(String lang) {
        return "hu".equalsIgnoreCase(lang) && nameHu != null && !nameHu.isBlank() ? nameHu : nameEn;
    }

    public String displayLabel(String lang) {
        return code + " — " + localizedName(lang);
    }

    /**
     * Reads a typed list such as {@code "15, 20, 25"} or {@code "45 55"}: whole kilograms from one upwards,
     * separated by commas, semicolons or spaces. The result is sorted and has no repeats; an empty text is
     * an empty list.
     *
     * @throws IllegalArgumentException if any entry is not a whole number of kilograms in range
     */
    public static List<Integer> parseCommonWeights(String text) {
        if (text == null || text.isBlank()) {
            return List.of();
        }
        TreeSet<Integer> weights = new TreeSet<>();
        for (String part : text.trim().split("[\\s,;]+")) {
            if (part.isEmpty()) {
                continue;
            }
            if (!part.matches("\\d{1,6}")) {
                throw new IllegalArgumentException("Not a whole number of kilograms: " + part);
            }
            int kg = Integer.parseInt(part);
            if (kg < 1 || kg > MAX_COMMON_WEIGHT_KG) {
                throw new IllegalArgumentException("Out of range: " + part);
            }
            weights.add(kg);
        }
        return List.copyOf(weights);
    }

    /** The stored form: ascending, comma-separated, no spaces ({@code "15,20,25"}); empty for none. */
    public static String formatCommonWeights(List<Integer> weights) {
        if (weights == null || weights.isEmpty()) {
            return "";
        }
        return weights.stream().map(String::valueOf).collect(Collectors.joining(","));
    }

    /** Reads the stored form back. Anything that is not a positive whole number is skipped rather than fatal. */
    public static List<Integer> readStoredCommonWeights(String stored) {
        List<Integer> weights = new ArrayList<>();
        if (stored != null) {
            for (String part : stored.split(",")) {
                if (part.matches("\\d{1,6}") && Integer.parseInt(part) >= 1) {
                    weights.add(Integer.parseInt(part));
                }
            }
        }
        return List.copyOf(new TreeSet<>(weights));
    }
}
