package hu.due.rewear.ui;

import org.junit.jupiter.api.Test;

import javax.swing.JTextField;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.regex.Pattern;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Tests and architectural guard for retrying UI input forms on validation errors (audit finding C30). */
class UiFormDialogTest {

    private static final Pattern SINGLE_SHOT_FORM =
            Pattern.compile("showConfirmDialog\\s*\\([^,]+,\\s*(?:form|panel)\\b");

    @Test
    void runLoopRetriesAfterValidationErrorPreservingFieldInputUntilSuccess() {
        JTextField companyField = new JTextField("");
        JTextField emailField = new JTextField("buyer@example.com");
        List<String> errors = new ArrayList<>();
        List<String> saved = new ArrayList<>();
        AtomicInteger prompts = new AtomicInteger();

        boolean outcome = UiFormDialog.runLoop(
                () -> {
                    int attempt = prompts.incrementAndGet();
                    if (attempt == 2) {
                        assertEquals("buyer@example.com", emailField.getText(),
                                "Typed fields must stay intact across retries");
                        companyField.setText("Danube Textiles Kft.");
                    }
                    return attempt <= 2;
                },
                () -> {
                    if (companyField.getText().isBlank()) {
                        throw new IllegalArgumentException("Company name is required.");
                    }
                    saved.add(companyField.getText() + " <" + emailField.getText() + ">");
                },
                errors::add);

        assertTrue(outcome);
        assertEquals(2, prompts.get());
        assertEquals(List.of("Company name is required."), errors);
        assertEquals(List.of("Danube Textiles Kft. <buyer@example.com>"), saved);
    }

    @Test
    void runLoopStopsAndReturnsFalseWhenUserCancelsAfterAnError() {
        List<String> errors = new ArrayList<>();
        AtomicInteger prompts = new AtomicInteger();
        AtomicInteger attempts = new AtomicInteger();

        boolean outcome = UiFormDialog.runLoop(
                () -> prompts.incrementAndGet() == 1,
                () -> {
                    attempts.incrementAndGet();
                    throw new IllegalStateException("Duplicate code");
                },
                errors::add);

        assertFalse(outcome);
        assertEquals(2, prompts.get());
        assertEquals(1, attempts.get());
        assertEquals(List.of("Duplicate code"), errors);
    }

    @Test
    void runLoopFallsBackToExceptionClassNameWhenMessageIsBlank() {
        List<String> errors = new ArrayList<>();
        AtomicInteger prompts = new AtomicInteger();

        boolean outcome = UiFormDialog.runLoop(
                () -> prompts.incrementAndGet() == 1,
                () -> { throw new IllegalStateException("   "); },
                errors::add);

        assertFalse(outcome);
        assertEquals(List.of("IllegalStateException"), errors);
    }

    @Test
    void runLoopReturnsFalseImmediatelyWhenUserCancelsOnFirstPrompt() {
        List<String> errors = new ArrayList<>();
        AtomicInteger attempts = new AtomicInteger();

        boolean outcome = UiFormDialog.runLoop(
                () -> false,
                attempts::incrementAndGet,
                errors::add);

        assertFalse(outcome);
        assertEquals(0, attempts.get());
        assertEquals(List.of(), errors);
    }

    @Test
    void noUiSourceUsesSingleShotShowConfirmDialogForFormPanels() throws IOException {
        Path uiDir = Path.of("src/main/java/hu/due/rewear/ui");
        assertTrue(Files.isDirectory(uiDir), "Expected UI source directory at " + uiDir);

        List<String> violations = new ArrayList<>();
        try (var files = Files.list(uiDir)) {
            for (Path file : files.filter(p -> p.toString().endsWith(".java")).sorted().toList()) {
                String name = file.getFileName().toString();
                List<String> lines = Files.readAllLines(file, StandardCharsets.UTF_8);
                for (int i = 0; i < lines.size(); i++) {
                    String trimmed = lines.get(i).trim();
                    if (trimmed.startsWith("//") || trimmed.startsWith("*") || trimmed.startsWith("/*")) {
                        continue;
                    }
                    if (SINGLE_SHOT_FORM.matcher(trimmed).find()) {
                        violations.add(name + ":" + (i + 1) + " single-shot form dialog: " + trimmed);
                    }
                }
            }
        }

        assertEquals(List.of(), violations,
                "UI form panels must use UiFormDialog.run (or a retry loop) rather than single-shot showConfirmDialog: "
                        + violations);
    }
}
