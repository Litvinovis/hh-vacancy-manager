package com.hh.gui.util;

import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;

class AiTextTest {

    @Test
    void latinLookalikeInsideRussianWord_isFixed() {
        // Пост 1317 в канале, 26.09.2026: «свободa» с латинской a
        assertEquals("Творческая видеоработа, свобода подачи", AiText.clean("Творческая видеоработа, свободa подачи"));
    }

    @Test
    void chineseCharacters_rejectWholeText() {
        // Пост 1312: «Аналитика и数字-управление на площадках»
        assertNull(AiText.clean("Аналитика и数字-управление на площадках"));
    }

    @Test
    void wordFromTwoAlphabetsThatCannotBeFixed_rejectsText() {
        // Пост 1304: «Rutинные задачи»
        assertNull(AiText.clean("Rutинные задачи, но с ответственностью"));
    }

    @Test
    void normalMixOfRussianAndEnglishWords_untouched() {
        String s = "SEO, A/B-тесты, работа с Ozon и Wildberries, IT-компания, 1С";
        assertEquals(s, AiText.clean(s));
    }

    @Test
    void blankInput_returnedAsIs() {
        assertNull(AiText.clean(null));
        assertEquals("", AiText.clean(""));
    }

    // ═══════ английские слова в русском тексте (дыра до 19.12.2026) ═══════

    @Test
    void englishSentenceInRussianText_rejected() {
        // Пост 2742 на стене ВК (обзор маркетплейсов, 23.11.2026): модель выдала целое
        // английское предложение посреди русского текста, и прежняя проверка его пропустила
        assertNull(AiText.clean("Некоторые позиции предполагают управление прибылью. "
            + "Some positions offer a fixed remote salary of 80 000 rubles plus a percentage of profit."));
    }

    @Test
    void singleEnglishWordInRussianText_rejected() {
        // Те же посты: «выбрать employer из разных регионов», «Много обращений, little technical»
        assertNull(AiText.clean("Это позволяет выбрать employer из разных регионов и работать из дома."));
        assertNull(AiText.clean("Много обращений, little technical, но зарплаты редко растут."));
        // «хотим Someone, who will do everything» — пост 2673
        assertNull(AiText.clean("а не «хотим Someone, who will do everything»"));
    }

    @Test
    void englishWithNonBreakingHyphen_rejected() {
        // Пост 2562: «sick‑days» через U+2011 — дефис не склеивает, слова считаются по отдельности
        assertNull(AiText.clean("у вас фиксированная зарплата, sick‑days и четкие обязанности"));
    }

    @Test
    void employerNames_fromFacts_areAllowed() {
        // Работодатели из фактов легальны: отказывать на них — значит остановить контент-план
        String facts = "примеры работодателей: Garden Hotel & Spa, Appbooster Group, Bitrix24";
        String text = "Вакансии есть в Garden Hotel & Spa и Appbooster Group, работа в Bitrix24.";
        assertEquals(text, AiText.clean(text, AiText.latinTokens(facts)));
    }

    @Test
    void domainJargonAndHybrids_areAllowed() {
        String ok = "SMM-лид ведёт Reels и UGC в e-commerce, работает в Figma и Notion; "
            + "вакансии собраны на hh.ru, формат — digital-агентство.";
        assertEquals(ok, AiText.clean(ok));
    }

    @Test
    void allCapsAcronyms_areAllowed() {
        String ok = "Администратор каналов в Telegram и MAX, отчёт в KPI и OKR";
        assertEquals(ok, AiText.clean(ok));
    }

    @Test
    void lowercaseInitialBrands_areAllowed() {
        // «amoCRM» и «Tilda» пишутся с маленькой буквы — как имена собственные, а не как «salary»
        String ok = "вести клиентов в amoCRM, настройки в bitrix24, сборка лендинга на tilda";
        assertEquals(ok, AiText.clean(ok));
    }

    @Test
    void latinTokens_skipsShortWordsAndKeepsHyphenPrefix() {
        Set<String> tokens = AiText.latinTokens("SMM-лид, iGaming-студия, A/B-тест, amoCRM");
        assertTrue(tokens.contains("smm"), tokens.toString());
        assertTrue(tokens.contains("igaming"), tokens.toString());
        assertTrue(tokens.contains("amocrm"), tokens.toString());
        assertTrue(!tokens.contains("a"), "однобуквенные токены не нужны: «A/B-тест»");
    }

    // ═══════ причина отбраковки для логов (добавлено 22.12.2026) ═══════

    @Test
    void defect_namesTheReason() {
        assertEquals("иероглифы", AiText.defect("Аналитика и数字-управление", Set.of()));
        assertEquals("смешанные алфавиты в слове «полусRemote»",
            AiText.defect("стандартная полусRemote работа", Set.of()));
        String latin = AiText.defect("Это позволяет выбрать employer из регионов", Set.of());
        assertTrue(latin.startsWith("латиница вне белого списка"), latin);
        assertTrue(latin.contains("employer"), latin);
        assertNull(AiText.defect("обычная организационная работа без сложных требований", Set.of()));
        assertNull(AiText.defect(null, Set.of()));
    }

    @Test
    void defect_agreesWithClean() {
        // Проверка не должна расходиться с чистильщиком: если defect молчит — clean обязан вернуть текст
        String[] texts = {
            "Some positions offer a fixed remote salary of 80 000 rubles.",
            "Много обращений, little technical, но зарплаты редко",
            "Вакансии есть в Garden Hotel & Spa",
            "SMM-лид ведёт Reels и UGC, работает в Figma",
        };
        for (String t : texts) {
            assertEquals(AiText.clean(t, Set.of()) == null, AiText.defect(t, Set.of()) != null, t);
        }
    }

    @Test
    void latinLeaks_respectsWhitelist() {
        String facts = "работодатели: Garden Hotel & Spa, Appbooster Group";
        assertEquals(List.of(), AiText.latinLeaks("Вакансии есть в Garden Hotel & Spa и Appbooster Group",
            AiText.latinTokens(facts)));
        assertEquals(List.of("employer"),
            AiText.latinLeaks("выбрать employer из разных регионов", AiText.latinTokens(facts)));
    }
}
