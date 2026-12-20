package com.hh.gui.util;

import com.hh.gui.client.CurrencyRateService;
import com.hh.gui.model.Vacancy;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class SalaryFormatterTest {

    /** Canned rates, no network — mirrors this codebase's FakeFreeModelUpdater-style overrides. */
    static class FakeRates extends CurrencyRateService {
        @Override
        public Double rubPerUnit(String currencyCode) {
            if ("RUR".equals(currencyCode) || "RUB".equals(currencyCode)) return 1.0;
            if ("USD".equals(currencyCode)) return 92.5;
            return null; // валюта не в фиде
        }
    }

    private Vacancy vacancy(Integer from, Integer to, String currency) {
        Vacancy v = new Vacancy();
        v.setSalaryFrom(from);
        v.setSalaryTo(to);
        v.setCurrency(currency);
        return v;
    }

    @Test
    void forPrompt_withRates_appendsRubEquivalent_forRange() {
        String result = SalaryFormatter.forPrompt(vacancy(2000, 3000, "USD"), new FakeRates());

        assertTrue(result.contains("от 2 000 до 3 000 $"), result);
        assertTrue(result.contains("(≈ 185 000–277 500 ₽)"), result);
    }

    @Test
    void forPrompt_withRates_appendsRubEquivalent_forSingleBound() {
        String result = SalaryFormatter.forPrompt(vacancy(2000, null, "USD"), new FakeRates());

        assertTrue(result.contains("(≈ 185 000 ₽)"), result);
        assertFalse(result.contains("–"), "одна граница не должна рисовать диапазон в скобках");
    }

    @Test
    void forPrompt_withoutRatesService_doesNotAppendAnything() {
        String result = SalaryFormatter.forPrompt(vacancy(2000, 3000, "USD"), null);

        assertFalse(result.contains("≈"), "без сервиса курсов — как раньше, без конвертации");
    }

    @Test
    void forPrompt_currencyMissingFromFeed_doesNotAppendAnything() {
        String result = SalaryFormatter.forPrompt(vacancy(1000, null, "EUR"), new FakeRates());

        assertFalse(result.contains("≈"), "валюта отсутствует в кэше курсов — не должно быть пустого/сломанного (≈)");
    }

    @Test
    void forPrompt_rurCurrency_neverAppendsEquivalent() {
        String result = SalaryFormatter.forPrompt(vacancy(100000, null, "RUR"), new FakeRates());

        assertFalse(result.contains("≈"), "рубли не нужно конвертировать сами в себя");
    }

    @Test
    void forPrompt_noArgOverload_stillWorksWithoutConversion() {
        String result = SalaryFormatter.forPrompt(vacancy(2000, 3000, "USD"));

        assertTrue(result.contains("от 2 000 до 3 000 $"), result);
        assertFalse(result.contains("≈"));
    }

    @Test
    void forReport_equalBounds_showSingleFigure_andOnlyUpperHasNoLeadingSpace() {
        assertEquals("1 500 $", SalaryFormatter.forReport(vacancy(1500, 1500, "USD")));
        assertEquals("до 50 000 ₽", SalaryFormatter.forReport(vacancy(null, 50000, "RUR")));
    }

    // ═══════ добавлено 19.12.2026 по итогам аудита ленты ═══════

    @Test
    void forReport_rubleRange_roundedDownToThousands() {
        // 34 опубликованные карточки с «от 92 700 ₽» и «до 103 050 ₽»: hh отдаёт вычисленные
        // вилки, и в ленте они выглядят как выдуманная моделью цифра. Округление вниз ничего
        // не обещает сверх реального минимума.
        assertEquals("от 92 000 до 250 000 ₽", SalaryFormatter.forReport(vacancy(92700, 250650, "RUR")));
        assertEquals("до 103 000 ₽", SalaryFormatter.forReport(vacancy(null, 103050, "RUR")));
        assertEquals("от 80 000 ₽", SalaryFormatter.forReport(vacancy(80000, null, "RUR")), "круглое не трогаем");
    }

    @Test
    void forPrompt_staysExact_roundingIsPublicPostsOnly() {
        // Модель обязана видеть точную вилку: на ней держится вердикт «завышенная зарплата»
        assertEquals("от 92 700 до 250 650 ₽", SalaryFormatter.forPrompt(vacancy(92700, 250650, "RUR")));
    }

    @Test
    void forReport_ratePerUnit_labelsPeriodFromVacancyText() {
        // Пост 3135 (ВК, 19.12): «Видеомонтажёр Reels — от 500 до 2 000 ₽» — ставка за выпуск,
        // напечатанная как месячная зарплата
        Vacancy v = vacancy(500, 2000, "RUR");
        v.setTitle("Видеомонтажёр Reels");
        v.setDescription("Оплата за каждый выпуск, 2–3 ролика в неделю");
        assertEquals("от 500 до 2 000 ₽ за выпуск", SalaryFormatter.forReport(v));
    }

    @Test
    void forReport_smallRateWithoutPeriod_notPublishedAsSalary() {
        Vacancy v = vacancy(500, 2000, "RUR");
        v.setTitle("Монтажёр");
        v.setDescription("Монтаж коротких видео");
        assertEquals("з/п не указана", SalaryFormatter.forReport(v));
        assertFalse(SalaryFormatter.showsSalary(v), "фильтр канала не должен пропустить такую карточку");
    }

    @Test
    void showsSalary_distinguishesOrdinaryRangeFromHiddenRate() {
        assertTrue(SalaryFormatter.showsSalary(vacancy(80000, 120000, "RUR")));
        assertFalse(SalaryFormatter.showsSalary(vacancy(null, null, "RUR")));
    }

    @Test
    void zeroBound_isAbsentNotZero() {
        // Регрессия собственного округления (19.12.2026): в базе 447 строк с salary_to=0 при
        // salary_from>0 и 23 обратных — на стене ВК прочиталось «от 50 000 до 0 ₽» (пост 3142)
        // и «от 0 до 120 000 ₽» (пост 3148).
        assertEquals("от 50 000 ₽", SalaryFormatter.forReport(vacancy(50000, 0, "RUR")));
        assertEquals("до 120 000 ₽", SalaryFormatter.forReport(vacancy(0, 120000, "RUR")));
        assertEquals("от 50 000 ₽", SalaryFormatter.forPrompt(vacancy(50000, 0, "RUR")));
        assertEquals("з/п не указана", SalaryFormatter.forReport(vacancy(0, 0, "RUR")));
        assertFalse(SalaryFormatter.showsSalary(vacancy(0, 0, "RUR")));
    }

    @Test
    void roundingDoesNotInventTheMissingBound() {
        assertEquals("от 92 000 ₽", SalaryFormatter.forReport(vacancy(92700, 0, "RUR")));
        assertEquals("до 250 000 ₽", SalaryFormatter.forReport(vacancy(0, 250650, "RUR")));
    }
}
