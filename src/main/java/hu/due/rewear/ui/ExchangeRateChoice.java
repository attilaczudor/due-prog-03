package hu.due.rewear.ui;

import hu.due.rewear.i18n.I18nManager;
import hu.due.rewear.service.ExchangeRates;

import javax.swing.JOptionPane;
import javax.swing.JTextField;
import java.awt.Component;
import java.awt.Cursor;
import java.io.IOException;
import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

/**
 * Saves an invoice and, when the National Bank's rate cannot be had, lets the person decide: type a
 * rate, reuse the last one fetched, or not create the invoice.
 */
final class ExchangeRateChoice {

    /** A save that takes the rate the person chose, or {@code null} to use the bank's. */
    @FunctionalInterface
    interface Save<T> {
        T with(BigDecimal rate) throws IOException;
    }

    enum Answer { TYPE, USE_LAST, CANCEL }

    /** The two questions, so the flow can be driven without a screen. */
    interface Questions {
        Answer choose(ExchangeRates.Unavailable missing);

        /** The typed rate; empty when the person backs out. */
        Optional<BigDecimal> typeRate(String currency);
    }

    private ExchangeRateChoice() {
    }

    /** Empty when the person chose not to create the invoice. */
    static <T> Optional<T> save(Component owner, I18nManager i18n, Save<T> save) throws IOException {
        // The first attempt may wait a few seconds for the bank.
        showCursor(owner, Cursor.WAIT_CURSOR);
        try {
            return save(save, new Dialogs(owner, i18n));
        } finally {
            showCursor(owner, Cursor.DEFAULT_CURSOR);
        }
    }

    private static void showCursor(Component owner, int type) {
        if (owner != null) {
            owner.setCursor(Cursor.getPredefinedCursor(type));
        }
    }

    static <T> Optional<T> save(Save<T> save, Questions questions) throws IOException {
        try {
            return Optional.of(save.with(null));
        } catch (ExchangeRates.Unavailable missing) {
            Answer answer = questions.choose(missing);
            if (answer == Answer.USE_LAST) {
                return Optional.of(save.with(missing.lastFetched().orElseThrow().forints()));
            }
            if (answer == Answer.TYPE) {
                Optional<BigDecimal> typed = questions.typeRate(missing.currency());
                if (typed.isPresent()) {
                    return Optional.of(save.with(typed.get()));
                }
            }
            return Optional.empty();
        }
    }

    private record Dialogs(Component owner, I18nManager i18n) implements Questions {

        @Override
        public Answer choose(ExchangeRates.Unavailable missing) {
            showCursor(owner, Cursor.DEFAULT_CURSOR);
            StringBuilder message = new StringBuilder(UiErrors.format(missing, i18n));
            List<String> labels = new ArrayList<>();
            List<Answer> answers = new ArrayList<>();
            labels.add(i18n.t("invoice.fx.enter"));
            answers.add(Answer.TYPE);
            missing.lastFetched().ifPresent(last -> {
                message.append('\n').append(i18n.t("invoice.fx.last",
                        last.forints().toPlainString(), last.date().toString()));
                labels.add(i18n.t("invoice.fx.use_last"));
                answers.add(Answer.USE_LAST);
            });
            labels.add(i18n.t("common.cancel"));
            answers.add(Answer.CANCEL);
            int picked = JOptionPane.showOptionDialog(owner, message.toString(), i18n.t("invoice.fx.title"),
                    JOptionPane.DEFAULT_OPTION, JOptionPane.WARNING_MESSAGE, null, labels.toArray(), labels.get(0));
            return picked < 0 ? Answer.CANCEL : answers.get(picked);
        }

        @Override
        public Optional<BigDecimal> typeRate(String currency) {
            JTextField field = new JTextField(10);
            BigDecimal[] typed = new BigDecimal[1];
            boolean accepted = UiFormDialog.run(owner, new Object[]{i18n.t("invoice.fx.prompt", currency), field},
                    i18n.t("invoice.fx.title"), i18n, () -> typed[0] = UiParse.decimal(field, i18n));
            return accepted ? Optional.of(typed[0]) : Optional.empty();
        }
    }
}
