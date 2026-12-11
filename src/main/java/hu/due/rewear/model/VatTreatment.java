package hu.due.rewear.model;

/**
 * How the company charges VAT on its sales. The choice sets the VAT type a sales invoice starts with; a
 * single invoice may use another.
 */
public enum VatTreatment {

    /** VAT by the buyer's country, as configured in the tax types. */
    NORMAL(null),
    /** Margin scheme for second-hand goods: VAT is not shown to the buyer. */
    MARGIN_SCHEME("MARGIN-0"),
    /** Small-business exemption (alanyi adómentesség). */
    SMALL_BUSINESS("AAM-0");

    private final String taxCode;

    VatTreatment(String taxCode) {
        this.taxCode = taxCode;
    }

    /** The tax type this treatment puts on a sales invoice, or {@code null} for {@link #NORMAL}. */
    public String taxCode() {
        return taxCode;
    }

    /** The treatment that a tax code stands for; any other code is ordinary VAT. */
    public static VatTreatment ofTaxCode(String code) {
        for (VatTreatment treatment : values()) {
            if (treatment.taxCode != null && treatment.taxCode.equalsIgnoreCase(code)) {
                return treatment;
            }
        }
        return NORMAL;
    }
}
