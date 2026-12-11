package hu.due.rewear.ui;

import hu.due.rewear.config.DatabaseManager;
import hu.due.rewear.config.SchemaInitializer;
import hu.due.rewear.dao.SettingsDao;
import hu.due.rewear.service.ExchangeRates;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.math.BigDecimal;
import java.nio.file.Path;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;

/** Without the bank's rate the person decides, and "no" saves nothing. */
class ExchangeRateChoiceTest {

    private static final LocalDate DAY = LocalDate.of(2026, 6, 15);

    @Test
    void thePersonTypesARateReusesTheLastOneOrCreatesNothing(@TempDir Path tempDir) throws IOException {
        DatabaseManager db = new DatabaseManager(tempDir.resolve("fx.db"));
        new SchemaInitializer(db).initialize();
        SettingsDao settings = new SettingsDao(db);
        new ExchangeRates((currency, date) -> Optional.of(new ExchangeRates.Rate(new BigDecimal("352.82"), date)),
                settings).forInvoice("EUR", DAY.minusDays(1), null);
        ExchangeRates down = new ExchangeRates((currency, date) -> {
            throw new IOException("down");
        }, settings);

        assertEquals(List.of(new BigDecimal("361.500000")),
                saved(down, ExchangeRateChoice.Answer.TYPE, Optional.of(new BigDecimal("361.5"))));
        assertEquals(List.of(new BigDecimal("352.820000")),
                saved(down, ExchangeRateChoice.Answer.USE_LAST, Optional.empty()));
        assertEquals(List.of(), saved(down, ExchangeRateChoice.Answer.CANCEL, Optional.empty()));
        assertEquals(List.of(), saved(down, ExchangeRateChoice.Answer.TYPE, Optional.empty()));
    }

    /** The rates with which an invoice was actually saved under one answer. */
    private static List<BigDecimal> saved(ExchangeRates rates, ExchangeRateChoice.Answer answer,
                                          Optional<BigDecimal> typed) throws IOException {
        List<BigDecimal> saved = new ArrayList<>();
        ExchangeRateChoice.save(chosen -> {
            saved.add(rates.forInvoice("EUR", DAY, chosen));
            return "saved";
        }, new ExchangeRateChoice.Questions() {
            @Override
            public ExchangeRateChoice.Answer choose(ExchangeRates.Unavailable missing) {
                return answer;
            }

            @Override
            public Optional<BigDecimal> typeRate(String currency) {
                return typed;
            }
        });
        return saved;
    }
}
