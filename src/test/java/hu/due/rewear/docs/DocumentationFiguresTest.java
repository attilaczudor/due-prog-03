package hu.due.rewear.docs;

import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The figures the documents quote about this application have to be the figures the tree actually has.
 *
 * <p>Pass 29 went through five documents by hand and found the program design still claiming 220 sources
 * and 277 tests, the project plan a fifty-five table schema and 917 translation keys, and the stock-taking
 * document the figures of four passes earlier. Every one of those was true when it was written. That is
 * what makes a number in prose different from a sentence in prose: it has an expiry date nobody can see,
 * and a reader has no way to tell a current figure from a stale one.
 *
 * <p>So the numbers are asserted rather than proof-read. A document that says "60 tables" is making a claim
 * this test checks against {@code schema.sql}; if somebody adds a table and does not say so, the build says
 * so instead.
 *
 * <p>Pass 31 found that the first version of this test watched less than the documents said it did: it
 * counted {@code CREATE INDEX} and not {@code CREATE UNIQUE INDEX}, so the index figure it had "corrected"
 * was one short; it read "365 tests" but not "64 classes" beside it, nor a table row that puts the label
 * before the number, nor "64 JUnit 5 tesztosztály"; nothing at all checked how many passes the documents
 * said there had been, which goes stale with every pass; and the program design's test table — a graded
 * deliverable — had lost six classes and sixty-three tests without anything noticing. The project plan
 * still said twenty menu modules, one fewer than {@code AppModule} declares.
 *
 * <p>Two things are deliberately outside this. The optimization plan is a history — "131 tests" in the
 * record of pass 6 was true in pass 6 and must stay as it is — so it is not read at all. And a line in a
 * current document that is genuinely about the past is marked with an HTML comment, which renders as
 * nothing and reads as an exemption:
 *
 * <pre>- Brought the reports up to date (42 tables, 131 tests). &lt;!-- figures:historical --&gt;</pre>
 *
 * <p>{@code docs/} and the tool instruction files are the maintainer's local workspace and are not tracked, so
 * a fresh checkout has only the README. Everything that reads {@code docs/} runs when that folder is present and
 * is skipped, saying why, when it is not. Inside a present {@code docs/} folder a missing document still fails.
 */
class DocumentationFiguresTest {

    /** The local documentation folder. Not tracked: present in the maintainer's workspace, absent in a clone. */
    private static final Path LOCAL_DOCS = Path.of("docs");

    private static final String NO_LOCAL_DOCS =
            "docs/ is local workspace and is not in this checkout; only the tracked documents are checked";

    /** Tracked documents that describe the application as it is now. */
    private static final List<String> TRACKED_DOCUMENTS = List.of("README.md");

    /** Local files that tools read first. Not tracked, so each is checked only when present. */
    private static final List<String> TOOL_FILES = List.of("AGENTS.md", "CLAUDE.md");

    /** Local documents that describe the application as it is now. The pass history is not one of them. */
    private static final List<String> LOCAL_DOCUMENTS = List.of(
            "docs/HANDOVER.md",
            "docs/_assignment/Projektterv.md",
            "docs/_assignment/Programterv.md",
            "docs/_assignment/Adatbazisterv.md");

    private static boolean localDocsPresent() {
        return Files.isDirectory(LOCAL_DOCS);
    }

    /** The documents to read: the tracked ones always, the local ones when they are here. */
    private static List<String> currentDocuments() {
        List<String> documents = new ArrayList<>(TRACKED_DOCUMENTS);
        TOOL_FILES.stream().filter(name -> Files.isRegularFile(Path.of(name))).forEach(documents::add);
        if (localDocsPresent()) {
            documents.addAll(LOCAL_DOCUMENTS);
        }
        return documents;
    }

    /** A line saying so is about the past on purpose, and is left alone. */
    private static final String HISTORICAL = "<!-- figures:historical -->";

    /**
     * What a figure is called, in both languages, and which count it claims. Keys are lower case.
     *
     * <p>The phrasings are the ones the documents actually use. A new way of saying the same thing is not
     * checked until it is added here, which is the honest limit of a test like this one.
     */
    private static final Map<String, String> PHRASES = new LinkedHashMap<>();

    static {
        PHRASES.put("tables", "tables");
        PHRASES.put("táblás", "tables");
        PHRASES.put("alkalmazástábla", "tables");
        PHRASES.put("indexes", "indexes");
        PHRASES.put("deklarált index", "indexes");
        PHRASES.put("név szerint deklarált index", "indexes");
        PHRASES.put("indexes in a running database", "runningIndexes");
        PHRASES.put("index a futó adatbázisban", "runningIndexes");
        PHRASES.put("tests", "tests");
        PHRASES.put("teszt", "tests");
        PHRASES.put("automatizált egység- és integrációs teszt", "tests");
        PHRASES.put("test classes", "testClasses");
        PHRASES.put("tesztosztály", "testClasses");
        PHRASES.put("tesztosztályban", "testClasses");
        PHRASES.put("main sources", "mainSources");
        PHRASES.put("main classes", "mainSources");
        PHRASES.put("fő java forrásfájl", "mainSources");
        PHRASES.put("lines of main source", "mainLines");
        PHRASES.put("lines of test source", "testLines");
        PHRASES.put("daos", "daos");
        PHRASES.put("dao-osztály", "daos");
        PHRASES.put("service-osztály", "services");
        PHRASES.put("modelltípus", "modelTypes");
        PHRASES.put("services", "services");
        PHRASES.put("model types", "modelTypes");
        PHRASES.put("modules", "modules");
        PHRASES.put("menümodult", "modules");
        PHRASES.put("menümodul", "modules");
        PHRASES.put("translation keys", "translationKeys");
        PHRASES.put("kulcs", "translationKeys");
        PHRASES.put("en/hu kulcs", "translationKeys");
    }

    /**
     * A number, then optionally the words the Hungarian reports put between a number and its noun, then
     * the noun. The longest phrase is tried first, so "40 indexes in a running database" is not read as
     * "40 indexes".
     */
    private static final Pattern FIGURE = Pattern.compile(
            "(?<![\\w.])(\\d[\\d,. ]{0,7}?)\\s*\\**\\s*(?:(?:automatizált|JUnit\\s*5)\\s+)*("
                    + PHRASES.keySet().stream()
                            .sorted(Comparator.comparingInt(String::length).reversed())
                            .map(Pattern::quote)
                            .collect(Collectors.joining("|"))
                    + ")\\b",
            Pattern.CASE_INSENSITIVE);

    /**
     * A table row that puts the label first and the number second, as in {@code | Tests | 362, of which 1
     * skipped |}. Only labels listed in {@link #ROW_LABELS} are read; "| Roles | 11 |" is a figure this
     * test has nothing to check against.
     */
    private static final Pattern ROW = Pattern.compile("^\\|\\s*\\**([^|*]+?)\\**\\s*\\|\\s*\\**(\\d[\\d,]*)");

    private static final Map<String, String> ROW_LABELS = Map.of(
            "tests", "tests",
            "tesztek", "tests");

    /**
     * "thirty passes", "31 passes". Smaller spelled-out numbers are left alone: "the last five passes" is a
     * sentence about a few of them, not a claim about all of them, and so is anything after "last", "first"
     * or "next".
     */
    private static final Pattern PASSES = Pattern.compile(
            "(?<![\\w-])(\\d+|(?:twenty|thirty|forty|fifty|sixty|seventy|eighty|ninety)"
                    + "(?:-(?:one|two|three|four|five|six|seven|eight|nine))?)\\s+passes\\b",
            Pattern.CASE_INSENSITIVE);

    /** "after pass 29", "through pass 29", "after optimization pass 29": a document saying how current it is. */
    private static final Pattern AFTER_PASS = Pattern.compile(
            "\\b(?:after|through)\\s+(?:optimization\\s+)?pass\\s+(\\d+)\\b", Pattern.CASE_INSENSITIVE);

    private static final List<String> UNITS = List.of("zero", "one", "two", "three", "four", "five", "six",
            "seven", "eight", "nine");
    private static final List<String> TENS = List.of("", "", "twenty", "thirty", "forty", "fifty", "sixty",
            "seventy", "eighty", "ninety");

    // ---------------------------------------------------------------- what is actually there

    private static long count(Path file, String needle) throws IOException {
        return Files.readString(file, StandardCharsets.UTF_8).split(Pattern.quote(needle), -1).length - 1;
    }

    /**
     * Test methods in one file.
     *
     * <p>Counted as the annotation on its own line rather than as the word anywhere, because this file
     * mentions the word while counting it, and a test that cannot count itself correctly is not in a
     * position to correct anybody else's arithmetic.
     */
    private static final Pattern TEST_ANNOTATION = Pattern.compile("(?m)^\\s*@Test\\s*$");

    private static long testMethods(Path file) throws IOException {
        return TEST_ANNOTATION.matcher(Files.readString(file, StandardCharsets.UTF_8)).results().count();
    }

    /** Both kinds: the first version of this test counted only the plain one and was one short. */
    private static final Pattern INDEX = Pattern.compile(
            "CREATE\\s+(?:UNIQUE\\s+)?INDEX\\s+(?:IF\\s+NOT\\s+EXISTS\\s+)?(\\w+)", Pattern.CASE_INSENSITIVE);

    private static Set<String> indexNames(String sql) {
        Set<String> names = new HashSet<>();
        Matcher matcher = INDEX.matcher(sql);
        while (matcher.find()) {
            names.add(matcher.group(1).toLowerCase(Locale.ROOT));
        }
        return names;
    }

    private static List<Path> javaFiles(String root) throws IOException {
        try (Stream<Path> files = Files.walk(Path.of(root))) {
            return files.filter(f -> f.toString().endsWith(".java")).sorted().toList();
        }
    }

    private static long lines(List<Path> files) throws IOException {
        long lines = 0;
        for (Path file : files) {
            for (byte b : Files.readAllBytes(file)) {
                if (b == '\n') {
                    lines++;
                }
            }
        }
        return lines;
    }

    private static long inPackage(List<Path> files, String segment) {
        String marker = Path.of("hu", "due", "rewear", segment).toString();
        return files.stream().filter(f -> f.toString().contains(marker + java.io.File.separator)).count();
    }

    /** Test methods per class, for every class that has any. */
    private static Map<String, Long> testsByClass() throws IOException {
        Map<String, Long> byClass = new TreeMap<>();
        for (Path file : javaFiles("src/test/java")) {
            long inThisFile = testMethods(file);
            if (inThisFile > 0) {
                byClass.put(file.getFileName().toString().replace(".java", ""), inThisFile);
            }
        }
        return byClass;
    }

    private static Map<String, Long> truth() throws IOException {
        Map<String, Long> truth = new LinkedHashMap<>();
        Path schema = Path.of("src/main/resources/db/schema.sql");
        String schemaSql = Files.readString(schema, StandardCharsets.UTF_8);
        truth.put("tables", count(schema, "CREATE TABLE"));
        truth.put("indexes", INDEX.matcher(schemaSql).results().count());

        List<Path> mainFiles = javaFiles("src/main/java");
        List<Path> testFiles = javaFiles("src/test/java");

        // What a database that has run every upgrade step holds: the schema's own indexes and the ones the
        // upgrade steps create, counted by name, because some steps re-create an index the schema declares.
        Set<String> running = indexNames(schemaSql);
        for (Path file : mainFiles) {
            running.addAll(indexNames(Files.readString(file, StandardCharsets.UTF_8)));
        }
        truth.put("runningIndexes", (long) running.size());

        Map<String, Long> byClass = testsByClass();
        truth.put("tests", byClass.values().stream().mapToLong(Long::longValue).sum());
        truth.put("testClasses", (long) byClass.size());

        truth.put("mainSources", (long) mainFiles.size());
        truth.put("mainLines", lines(mainFiles));
        truth.put("testLines", lines(testFiles));
        truth.put("daos", inPackage(mainFiles, "dao"));
        truth.put("services", inPackage(mainFiles, "service"));
        truth.put("modelTypes", inPackage(mainFiles, "model"));

        // The sidebar modules are the constants of AppModule, each declared with its view key and its
        // navigation label; the nested Category constants have neither and are not counted.
        truth.put("modules", Pattern.compile("(?m)^\\s+[A-Z_]+\\(\"\\w+\",\\s*\"nav\\.").matcher(Files.readString(
                Path.of("src/main/java/hu/due/rewear/model/AppModule.java"), StandardCharsets.UTF_8)).results().count());

        List<String> lines = Files.readAllLines(Path.of("src/main/resources/i18n/translations.csv"),
                StandardCharsets.UTF_8);
        truth.put("translationKeys", lines.stream().filter(l -> !l.isBlank()).count() - 1);

        // The pass history is a local document; without it there is no latest pass to hold anyone to.
        if (localDocsPresent()) {
            Matcher pass = Pattern.compile("(?m)^## Pass (\\d+)\\b")
                    .matcher(Files.readString(Path.of("docs/Optimization-Plan.md"), StandardCharsets.UTF_8));
            long latest = 0;
            while (pass.find()) {
                latest = Math.max(latest, Long.parseLong(pass.group(1)));
            }
            truth.put("latestPass", latest);
        }
        return truth;
    }

    private static long spelled(String number) {
        if (number.chars().allMatch(Character::isDigit)) {
            return Long.parseLong(number);
        }
        String[] parts = number.toLowerCase(Locale.ROOT).split("-");
        long value = TENS.indexOf(parts[0]) * 10L;
        return parts.length > 1 ? value + UNITS.indexOf(parts[1]) : value;
    }

    // ---------------------------------------------------------------- the check

    @Test
    void everyFigureTheDocumentsQuoteIsTheFigureTheTreeHas() throws IOException {
        Map<String, Long> truth = truth();
        List<String> wrong = new ArrayList<>();
        int checked = 0;

        for (String name : currentDocuments()) {
            Path document = Path.of(name);
            assertTrue(Files.exists(document), name + " is listed as a current document and is not there");
            String[] lines = Files.readString(document, StandardCharsets.UTF_8).split("\n");
            for (int i = 0; i < lines.length; i++) {
                String line = lines[i];
                if (line.contains(HISTORICAL)) {
                    continue;
                }
                String where = name + ":" + (i + 1);
                Set<Integer> numbersRead = new HashSet<>();

                Matcher matcher = FIGURE.matcher(line);
                while (matcher.find()) {
                    // "JUnit 5 teszt" is a version followed by a word, not five tests.
                    String before = line.substring(0, matcher.start()).stripTrailing();
                    if (before.toLowerCase(Locale.ROOT).endsWith("junit")) {
                        continue;
                    }
                    String phrase = matcher.group(2).toLowerCase(Locale.ROOT);
                    long claimed;
                    try {
                        claimed = Long.parseLong(matcher.group(1).replaceAll("[,. ]", ""));
                    } catch (NumberFormatException ex) {
                        continue;
                    }
                    numbersRead.add(matcher.start(1));
                    String kind = PHRASES.get(phrase);
                    if (kind == null) {
                        wrong.add(where + "  matched the phrase \"" + matcher.group(2)
                                + "\", which this test knows no figure for");
                        continue;
                    }
                    checked++;
                    compare(wrong, where, line, claimed, matcher.group(2), truth.get(kind));
                }

                Matcher row = ROW.matcher(line);
                if (row.find() && !numbersRead.contains(row.start(2))) {
                    String kind = ROW_LABELS.get(row.group(1).strip().toLowerCase(Locale.ROOT));
                    if (kind != null) {
                        checked++;
                        compare(wrong, where, line, Long.parseLong(row.group(2).replace(",", "")),
                                "under the label " + row.group(1).strip(), truth.get(kind));
                    }
                }

                Matcher passes = PASSES.matcher(line);
                while (truth.containsKey("latestPass") && passes.find()) {
                    String before = line.substring(0, passes.start()).stripTrailing().toLowerCase(Locale.ROOT);
                    if (before.endsWith("last") || before.endsWith("first") || before.endsWith("next")) {
                        continue;
                    }
                    checked++;
                    compare(wrong, where, line, spelled(passes.group(1)), "passes", truth.get("latestPass"));
                }

                Matcher afterPass = AFTER_PASS.matcher(line);
                while (truth.containsKey("latestPass") && afterPass.find()) {
                    checked++;
                    compare(wrong, where, line, Long.parseLong(afterPass.group(1)), "as the latest pass",
                            truth.get("latestPass"));
                }
            }
        }

        // The tracked documents alone quote only a handful of figures; with the local ones there are dozens.
        int expected = localDocsPresent() ? 15 : 0;
        assertTrue(checked > expected, "Expected the documents to be full of figures, found " + checked);
        assertTrue(wrong.isEmpty(), wrong.size() + " figure(s) in the documents no longer match the tree."
                + " Correct the document, or mark the line " + HISTORICAL + " if it is about the past:\n  "
                + String.join("\n  ", wrong));
    }

    private static void compare(List<String> wrong, String where, String line, long claimed, String what,
                                long actual) {
        if (claimed != actual) {
            wrong.add(where + "  says " + claimed + " " + what + ", the tree has " + actual
                    + "\n      " + line.strip());
        }
    }

    /**
     * The program design's test table names every test class once, with the number of tests it has.
     *
     * <p>That table is a university deliverable and the handover says it is kept current. By pass 30 it
     * listed fifty-eight of sixty-four classes and added up to 302 of 365 tests, and two of its rows were
     * wrong, while the sentence above it quoted the right total — which is all the figure check could see.
     */
    @Test
    void theProgramDesignTestTableHasEveryTestClassWithItsCount() throws IOException {
        Assumptions.assumeTrue(localDocsPresent(), NO_LOCAL_DOCS);
        Map<String, Long> actual = testsByClass();
        Matcher row = Pattern.compile("(?m)^\\|\\s*`(\\w+Test)`\\s*\\|\\s*(\\d+)\\s*\\|")
                .matcher(Files.readString(Path.of("docs/_assignment/Programterv.md"), StandardCharsets.UTF_8));
        Map<String, Long> listed = new TreeMap<>();
        List<String> wrong = new ArrayList<>();
        while (row.find()) {
            if (listed.put(row.group(1), Long.parseLong(row.group(2))) != null) {
                wrong.add(row.group(1) + " is listed twice");
            }
        }
        for (Map.Entry<String, Long> entry : listed.entrySet()) {
            Long has = actual.get(entry.getKey());
            if (has == null) {
                wrong.add(entry.getKey() + " is listed and has no tests in the tree");
            } else if (!has.equals(entry.getValue())) {
                wrong.add(entry.getKey() + " is listed with " + entry.getValue() + " tests and has " + has);
            }
        }
        Set<String> missing = new TreeSet<>(actual.keySet());
        missing.removeAll(listed.keySet());
        for (String name : missing) {
            wrong.add(name + " (" + actual.get(name) + " tests) is not in the table");
        }
        assertTrue(wrong.isEmpty(), "docs/_assignment/Programterv.md's test table does not match the tree:\n  "
                + String.join("\n  ", wrong));
        assertEquals(actual.values().stream().mapToLong(Long::longValue).sum(),
                listed.values().stream().mapToLong(Long::longValue).sum(),
                "The test table's rows add up to the suite");
    }

    /**
     * Every link between documents resolves.
     *
     * <p>A dangling link is the other way a document rots: it survives a file being renamed and points at
     * nothing, which a reader only discovers at the moment they need the thing it promised.
     */
    @Test
    void everyLinkBetweenDocumentsLeadsSomewhere() throws IOException {
        Pattern link = Pattern.compile("\\[[^\\]]+\\]\\(([^)\\s]+)\\)");
        List<String> broken = new ArrayList<>();
        List<Path> documents = new ArrayList<>(List.of(Path.of("README.md")));
        TOOL_FILES.stream().map(Path::of).filter(Files::isRegularFile).forEach(documents::add);
        if (localDocsPresent()) {
            try (Stream<Path> files = Files.walk(LOCAL_DOCS)) {
                documents.addAll(files.filter(Files::isRegularFile)
                        .filter(f -> f.toString().endsWith(".md")).sorted().toList());
            }
        }

        for (Path document : documents) {
            String[] lines = Files.readString(document, StandardCharsets.UTF_8).split("\n");
            for (int i = 0; i < lines.length; i++) {
                Matcher matcher = link.matcher(lines[i]);
                while (matcher.find()) {
                    String target = matcher.group(1);
                    if (target.startsWith("http") || target.startsWith("mailto:")) {
                        continue;
                    }
                    String[] parts = target.split("#", 2);
                    Path resolved = parts[0].isEmpty() ? document : document.resolveSibling(decode(parts[0]));
                    boolean markdownAnchor = parts.length == 2 && !parts[1].isEmpty()
                            && resolved.toString().endsWith(".md");
                    if (!Files.exists(resolved) || (markdownAnchor && !headingAnchors(resolved).contains(decode(parts[1])))) {
                        broken.add(document + ":" + (i + 1) + "  → " + target);
                    }
                }
            }
        }

        assertTrue(broken.isEmpty(), "Links that lead nowhere:\n  " + String.join("\n  ", broken));
    }

    private static String decode(String target) {
        return java.net.URLDecoder.decode(target, StandardCharsets.UTF_8);
    }

    private static Set<String> headingAnchors(Path document) throws IOException {
        Pattern heading = Pattern.compile("^ {0,3}#{1,6}[ \\t]+(.+)$");
        Set<String> anchors = new HashSet<>();
        for (String line : Files.readAllLines(document, StandardCharsets.UTF_8)) {
            Matcher match = heading.matcher(line);
            if (match.matches()) {
                String base = match.group(1).strip().toLowerCase(Locale.ROOT)
                        .replaceAll("[^\\p{L}\\p{M}\\p{N}_ -]", "").replace(' ', '-');
                String anchor = base;
                for (int suffix = 1; !anchors.add(anchor); suffix++) {
                    anchor = base + "-" + suffix;
                }
            }
        }
        return anchors;
    }

    /**
     * The documents a new session is told to read first have to exist and say something.
     *
     * <p>Cheap, and it has a point: the handover is referenced from the README, the task board and the
     * stock-taking document, and a handover that quietly became an empty file would be discovered by the
     * one person least able to do anything about it.
     */
    @Test
    void theDocumentsANewSessionStartsFromAreThere() throws IOException {
        assertSubstantial(Path.of("README.md"));
        assertTrue(Files.readString(Path.of("README.md"), StandardCharsets.UTF_8)
                        .contains("docs/HANDOVER.md"),
                "The README points a newcomer at the handover");

        Assumptions.assumeTrue(localDocsPresent(), NO_LOCAL_DOCS);
        for (String name : List.of("AGENTS.md", "docs/HANDOVER.md", "docs/Optimization-Plan.md")) {
            assertSubstantial(Path.of(name));
        }
        Path handoversDir = Path.of("docs/handovers");
        assertTrue(Files.isDirectory(handoversDir), "docs/handovers directory is missing");
        try (Stream<Path> files = Files.list(handoversDir)) {
            List<String> names = files.filter(Files::isRegularFile).map(p -> p.getFileName().toString()).toList();
            assertTrue(names.stream().anyMatch(n -> n.matches("\\d{4}-\\d{2}-\\d{2}-[a-z]-handover-\\d{2}\\.md")),
                    "Expected at least one numbered handover document in docs/handovers: " + names);
            assertTrue(names.stream().anyMatch(n -> n.matches("\\d{4}-\\d{2}-\\d{2}-[a-z]-working-\\d{2}\\.md")),
                    "Expected at least one active working document in docs/handovers: " + names);
        }
    }

    private static void assertSubstantial(Path document) throws IOException {
        assertTrue(Files.exists(document), document + " is missing");
        assertTrue(Files.readString(document, StandardCharsets.UTF_8).strip().length() > 500,
                document + " is too short to be the document it claims to be");
    }
}
