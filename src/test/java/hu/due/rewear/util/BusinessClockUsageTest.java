package hu.due.rewear.util;

import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.MatchResult;
import java.util.regex.Pattern;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Keeps business records and fixtures independent of the workstation clock. */
class BusinessClockUsageTest {
    private static final Path CLOCK_PROVIDER = Path.of("src/main/java/hu/due/rewear/util/BusinessClock.java");
    private static final Pattern COMMENT_LINE = Pattern.compile("(?m)^\\h*(?://|/\\*|\\*|--)[^\\r\\n]*");
    private static final Pattern JAVA_CLOCK = Pattern.compile(
            "\\b(?:LocalDate|LocalDateTime|LocalTime|YearMonth|Year|MonthDay|ZonedDateTime|OffsetDateTime"
                    + "|OffsetTime|Instant)\\s*\\.\\s*now\\s*\\("
                    + "|\\bClock\\s*\\.\\s*(?:system|systemUTC|systemDefaultZone|tickMillis|tickSeconds|tickMinutes)\\s*\\("
                    + "|\\bSystem\\s*\\.\\s*currentTimeMillis\\s*\\("
                    + "|\\bCalendar\\s*\\.\\s*getInstance\\s*\\("
                    + "|\\bnew\\s+(?:java\\.util\\.)?(?:Date|GregorianCalendar)\\s*\\(\\s*\\)");
    private static final Pattern SQLITE_CLOCK = Pattern.compile(
            "\\bCURRENT_(?:TIMESTAMP|DATE|TIME)\\b"
                    + "|(?<!\\.)\\b(?:datetime|date|time|julianday|unixepoch)\\s*\\(\\s*(?:'now'|\\))"
                    + "|(?<!\\.)\\bstrftime\\s*\\(\\s*'[^']*'\\s*(?:,\\s*'now'|\\))",
            Pattern.CASE_INSENSITIVE);

    @Test
    void applicationAndTestCodeUseTheBusinessClock() throws IOException {
        var offenders = new ArrayList<String>();
        for (String root : List.of("src/main/java", "src/test/java")) {
            try (Stream<Path> files = Files.walk(Path.of(root))) {
                for (Path file : files.filter(f -> f.toString().endsWith(".java")).toList()) {
                    if (!file.equals(CLOCK_PROVIDER)) offenders.addAll(findClockCalls(file, JAVA_CLOCK));
                    offenders.addAll(findClockCalls(file, SQLITE_CLOCK));
                }
            }
        }
        assertTrue(offenders.isEmpty(), "Use the business clock for current timestamps:\n" + String.join("\n", offenders));
    }

    @Test
    void theBundledSchemaNeverReachesForSqlitesOwnClock() throws IOException {
        var offenders = findClockCalls(Path.of("src/main/resources/db/schema.sql"), SQLITE_CLOCK);
        assertTrue(offenders.isEmpty(),
                "The application supplies every timestamp from the business clock:\n" + String.join("\n", offenders));
    }

    @Test
    void recognisesTimeZoneArgumentsAndSqliteClockVariants() {
        for (String java : List.of("LocalDate" + ".now(zone)", "Instant" + ".\nnow()",
                "Clock" + ".tickSeconds(zone)", "System" + ".currentTimeMillis()", "new " + "java.util.Date()")) {
            assertTrue(JAVA_CLOCK.matcher(java).find(), java);
        }
        for (String sql : List.of("current_" + "timestamp", "DATE(" + "'now')", "strftime('%s'," + " 'now')",
                "unixepoch" + "()", "strftime" + "('%Y')")) {
            assertTrue(SQLITE_CLOCK.matcher(sql).find(), sql);
        }
        assertFalse(JAVA_CLOCK.matcher("Clock.fixed(someInstant, BusinessClock.ZONE)").find());
        assertFalse(SQLITE_CLOCK.matcher("date(last_seen_at)").find());
        assertFalse(SQLITE_CLOCK.matcher("rotaDay.date()").find());
    }

    private static List<String> findClockCalls(Path file, Pattern pattern) throws IOException {
        String source = COMMENT_LINE.matcher(Files.readString(file)).replaceAll("");
        return pattern.matcher(source).results()
                .map(MatchResult::start)
                .map(position -> file + ":" + (1 + source.substring(0, position).chars().filter(c -> c == '\n').count()))
                .toList();
    }
}
