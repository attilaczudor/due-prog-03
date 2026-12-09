package hu.due.rewear.config;

import hu.due.rewear.i18n.I18nManager;

import java.util.List;

/** Outcome of checking an older workspace's timestamp convention. */
public record TimestampUpgradeReport(int converted, int invalidCount, List<Cell> locations, boolean alreadyCurrent) {
    public record Cell(String table, String column, long rowId) { }

    public TimestampUpgradeReport {
        locations = List.copyOf(locations);
    }

    public boolean needsReview() {
        return invalidCount > 0;
    }

    public String notice(I18nManager i18n) {
        var text = new StringBuilder(i18n.t("startup.timestamp_review", invalidCount, locations.size()).replace("\\n", "\n"));
        for (Cell location : locations) {
            text.append('\n').append(i18n.t(
                    "startup.timestamp_location", location.table(), location.column(), Long.toString(location.rowId())));
        }
        return text.toString();
    }
}
