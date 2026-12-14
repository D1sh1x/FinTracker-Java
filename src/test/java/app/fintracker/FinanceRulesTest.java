package app.fintracker;

import static org.assertj.core.api.Assertions.*;

import java.math.BigInteger;
import java.time.LocalDate;
import java.time.YearMonth;
import java.util.UUID;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;

class FinanceRulesTest {
    private final ObjectMapper json = new ObjectMapper();

    @Test
    void moneyPreservesExactMinorUnitsAndRejectsFloatingPoint() throws Exception {
        assertThat(Data.money(json.readTree("{\"amount_minor\":\"125050\"}"), "amount_minor", null, 1))
                .isEqualTo(125050);
        assertThatThrownBy(() -> Data.money(json.readTree("{\"amount_minor\":12.5}"), "amount_minor", null, 1))
                .isInstanceOf(ApiProblem.class);
        assertThatThrownBy(() -> Data.money(json.readTree("{\"amount_minor\":\"100000000000\"}"), "amount_minor", null, 1))
                .isInstanceOf(ApiProblem.class);
    }

    @Test
    void dailyBudgetIncludesTodayAndDoesNotSuggestNegativeSpending() {
        var result = BudgetApi.overview(BigInteger.valueOf(100000), BigInteger.valueOf(126000),
                YearMonth.of(2026, 12), LocalDate.of(2026, 12, 14));
        assertThat(result).containsEntry("remaining_minor", "-26000").containsEntry("used_percent", "126.0")
                .containsEntry("daily_available_minor", "0").containsEntry("days_remaining", 18);
    }

    @Test
    void csvProtectsUserSuppliedFormulaAndPreservesOrdinaryText() {
        assertThat(TransactionApi.safeCsv("  =1+1")).isEqualTo("'  =1+1");
        assertThat(TransactionApi.safeCsv("Покупка")).isEqualTo("Покупка");
    }

    @Test
    void readsOnlySupportedBankPurchaseAndUsesMerchantDescription() {
        var purchase = NotificationApi.parse("Покупка 1 257,50 ₽ по карте **1234 Магнит. Доступно 12 000 ₽");
        assertThat(purchase.amount()).isEqualTo(125750);
        assertThat(purchase.description()).isEqualTo("Магнит");
        assertThatThrownBy(() -> NotificationApi.parse("Перевод 500 рублей")).isInstanceOf(ApiProblem.class);
    }

    @Test
    void parsesScreenshotAmountsAndRelativeDatesAndFlagsAmbiguity() {
        var rows = ScreenshotWorker.parse("Сегодня\nМагнит -1 248,50 ₽\nВчера\n+500 RUB\nПокупки -3 ₽ или -9 ₽",
                LocalDate.of(2026, 12, 14));
        assertThat(rows).hasSize(3);
        assertThat(rows.get(0)).containsEntry("date", "2026-12-14").containsEntry("amount_minor", "124850")
                .containsEntry("type", "expense");
        assertThat(rows.get(1)).containsEntry("date", "2026-12-13").containsEntry("amount_minor", "50000")
                .containsEntry("type", "income");
        assertThat(rows.get(2)).containsEntry("amount_minor", null).containsEntry("type", "unknown");
        assertThatCode(() -> UUID.fromString(rows.getFirst().get("id").toString())).doesNotThrowAnyException();
    }
}
