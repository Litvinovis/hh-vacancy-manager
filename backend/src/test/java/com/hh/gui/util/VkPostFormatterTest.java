package com.hh.gui.util;

import com.hh.gui.model.Vacancy;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class VkPostFormatterTest {

    private Vacancy telegramSelfLinked(String description) {
        Vacancy v = new Vacancy();
        v.setHhId("tg_freelancce_15611");
        v.setTitle("Креатор в фонд «Игра»");
        v.setCompany("@freelancce");
        v.setAiScore(85);
        v.setAiReason("разрабатывает креативные кампании");
        v.setUrl("https://t.me/freelancce/15611");
        v.setDescription(description);
        return v;
    }

    private Vacancy hhLinked() {
        Vacancy v = new Vacancy();
        v.setHhId("136268015");
        v.setTitle("Менеджер по закупкам");
        v.setCompany("KURSOVA RECRUIT");
        v.setAiScore(75);
        v.setAiReason("анализ поставщиков");
        v.setUrl("https://hh.ru/vacancy/136268015");
        v.setDescription("Отклик: hr@kursova.ru");
        return v;
    }

    private Vacancy telegramImageOnly() {
        Vacancy v = new Vacancy();
        v.setHhId("tg_onlinevakansii_1");
        v.setTitle("Монтажёр Reels");
        v.setAiReason("монтировать ролики");
        v.setUrl("https://hooks.pro/media/2026/09/09/bot1/photos/HX7q/file_4562.jpg");
        v.setDescription("Монтаж роликов, оплата сдельная. Подробности позже.");
        return v;
    }

    @Test
    void hasApplyTarget_hhLinkYes_imageWithoutContactNo() {
        assertTrue(VkPostFormatter.hasApplyTarget(hhLinked()));
        assertFalse(VkPostFormatter.hasApplyTarget(telegramImageOnly()),
            "картинка из поста и ни одного контакта — откликнуться некуда");
    }

    @Test
    void truncateAtWord_cutsOnSpaceNotMidWord() {
        String cut = VkPostFormatter.truncateAtWord("Понятные задачи UGC-креатора для beauty-брендов, есть зарплата и условия, известный работодатель", 90);
        assertTrue(cut.endsWith("…"), cut);
        assertFalse(cut.contains("работо…"), "не рвём слово: " + cut);
        assertTrue(cut.length() <= 91, cut);
        assertFalse(cut.matches(".*[,\\s]…$"), "без висящей запятой перед многоточием: " + cut);
        assertEquals("коротко", VkPostFormatter.truncateAtWord("коротко", 90));
    }

    @Test
    void publicPost_containsCoreFields_sharedWithTelegramFormatter() {
        String post = VkPostFormatter.publicPost(hhLinked());
        for (String expected : new String[]{"Менеджер по закупкам", "KURSOVA RECRUIT", "анализ поставщиков"}) {
            assertTrue(post.toLowerCase().contains(expected.toLowerCase()), "нет в посте: " + expected);
        }
    }

    @Test
    void publicPost_neverContainsHtmlMarkup() {
        // VK wall.post has no HTML/Markdown rendering — a literal "<b>"/"<a href" would
        // show up verbatim in the post text instead of being rendered as markup.
        String post = VkPostFormatter.publicPost(hhLinked());
        assertFalse(post.contains("<"), post);
        assertFalse(post.contains(">"), post);
    }

    @Test
    void publicPost_realUrl_goesToFirstComment_notIntoPostBody() {
        // Внешняя ссылка в тексте режет охват в умной ленте — она уходит в первый комментарий
        String post = VkPostFormatter.publicPost(hhLinked());
        assertFalse(post.contains("https://hh.ru"), post);
        assertTrue(post.contains("в первом комментарии"), post);
        assertEquals("Откликнуться: https://hh.ru/vacancy/136268015", VkPostFormatter.applyComment(hhLinked()));
    }

    @Test
    void publicPost_selfLink_resolvesToContact_notDeadTelegramLink() {
        Vacancy v = telegramSelfLinked("Фонд ищет специалиста.\n\nОтклик:\n sasha@fond-igra.ru");

        String post = VkPostFormatter.publicPost(v);
        assertTrue(post.contains("sasha@fond-igra.ru"), post);
        assertFalse(post.contains("t.me/freelancce/15611"), post);
        assertTrue(VkPostFormatter.applyComment(v).contains("sasha@fond-igra.ru"));
    }

    @Test
    void publicPost_selfLinkWithNoExtractableContact_printsNoApplyLineAtAll() {
        Vacancy v = telegramSelfLinked("Просто описание без каких-либо контактов внутри.");

        String post = VkPostFormatter.publicPost(v);
        assertFalse(post.contains("t.me/freelancce/15611"), post);
        assertNull(VkPostFormatter.applyComment(v), "без контакта комментарий не нужен");
    }

    @Test
    void publicPost_placeholderCompany_lineIsOmitted_handleNeverLeaks() {
        // Заглушка «компания не указана» читателю ничего не даёт и делает пост похожим на
        // шаблон — строку компании просто не печатаем; @-хендл канала-источника тоже не утекает.
        Vacancy v = hhLinked();
        v.setCompany("@freelancce");

        String post = VkPostFormatter.publicPost(v);
        assertFalse(post.contains("компания не указана"), post);
        assertFalse(post.contains("@freelancce"), post);
    }

    @Test
    void publicPost_noveltyColor_rendersEmojiAndCapitalizedNote() {
        Vacancy v = hhLinked();
        v.setNoveltyColor("green");
        v.setNoveltyNote("нестандартный формат работы");

        String post = VkPostFormatter.publicPost(v);
        assertTrue(post.contains("Почему интересно: Нестандартный формат работы"), post);
        assertFalse(post.contains("🟢"), "эмодзи-маркеры убраны: умная лента считает их шаблонностью");
    }

    @Test
    void publicPost_neverExposesAiScore() {
        String post = VkPostFormatter.publicPost(hhLinked());
        assertFalse(post.contains("75%"), "внутренний скоринг не должен утекать в публичный пост VK");
    }

    @Test
    void publicPost_firstLineIsHook_withSalaryAndRemote() {
        Vacancy v = hhLinked();
        v.setSalaryFrom(80000); v.setSalaryTo(null); v.setCurrency("RUR");
        String first = VkPostFormatter.publicPost(v).split("\n")[0];
        assertTrue(first.startsWith("Менеджер по закупкам — "), first);
        assertTrue(first.contains("80 000"), "зарплата в первой строке — её видно в ленте до «Показать полностью»: " + first);
        assertTrue(first.endsWith("удалённо"), first);
    }

    @Test
    void publicPost_hashtags_generalPlusKindPlusCommunity_neverMoreThanThree() {
        Vacancy v = hhLinked();
        v.setTitle("Ассистент руководителя");
        String post = VkPostFormatter.publicPost(v, "remotevibe");
        String last = post.substring(post.lastIndexOf('\n') + 1);
        assertEquals("#удаленнаяработа #ассистент #вакансии@remotevibe", last);
        assertEquals(3, last.split(" ").length, "в ВК больше трёх хэштегов не работают");
    }

    @Test
    void publicPost_unknownKind_noKindTag_noCommunity_noGuessing() {
        Vacancy v = hhLinked();
        v.setTitle("Космонавт");
        String post = VkPostFormatter.publicPost(v, null);
        assertTrue(post.endsWith("#удаленнаяработа"), post);
    }

    @Test
    void kindTag_recognisesCommonRemoteRoles() {
        assertEquals("#поддержка", VkPostFormatter.kindTag("Оператор чата поддержки"));
        assertEquals("#контент", VkPostFormatter.kindTag("SMM-менеджер / контент-креатор"));
        assertEquals("#маркетплейсы", VkPostFormatter.kindTag("Менеджер Wildberries"));
        assertNull(VkPostFormatter.kindTag("Инженер-проектировщик"));
    }

    @Test
    void cleanTitle_dropsLeadingEmojiLeftovers() {
        assertEquals("Менеджер маркетплейсов", VkPostFormatter.cleanTitle("\uFE0FМенеджер маркетплейсов"));
        assertEquals("🔥", VkPostFormatter.cleanTitle("🔥"), "из одних символов — оставляем как есть");
    }

    @Test
    void cleanUrl_stripsHhSearchTracking() {
        assertEquals("https://hh.ru/vacancy/137540921",
            VkPostFormatter.cleanUrl("https://ufa.hh.ru/vacancy/137540921?hhtmFrom=vacancy_search_list"));
        assertEquals("https://forms.gle/x", VkPostFormatter.cleanUrl("https://forms.gle/x"));
    }

    @Test
    void kindTag_latinKeywordsMatchWholeWordsOnly() {
        assertEquals("#hr", VkPostFormatter.kindTag("HR-менеджер"));
        assertNull(VkPostFormatter.kindTag("Chrome extension tester"), "«hr» внутри слова — не тег");
    }

    @Test
    void publicPost_companyIsPlainText_notHtmlEscaped() {
        Vacancy v = new Vacancy();
        v.setTitle("Ассистент"); v.setCompany("Джони & Клайд"); v.setUrl("https://hh.ru/vacancy/1");
        String post = VkPostFormatter.publicPost(v, null);
        assertTrue(post.contains("Джони & Клайд"), post);
        assertFalse(post.contains("&amp;"), post);
    }

    @Test
    void digestHook_pluralizesAndNamesTimeOfDay() {
        assertEquals("Утренняя подборка: 3 удалённые вакансии", VkPostFormatter.digestHook(3, 9));
        assertEquals("Вечерняя подборка: 5 удалённых вакансий", VkPostFormatter.digestHook(5, 18));
        assertEquals("Дневная подборка: 21 удалённая вакансия", VkPostFormatter.digestHook(21, 13));
    }

    @Test
    void digestPost_previewsTwoMostCommonTopicsWithoutChangingNumbering() {
        Vacancy designer = hhLinked();
        designer.setTitle("Графический дизайнер");
        Vacancy assistant = hhLinked();
        assistant.setTitle("Ассистент руководителя");
        Vacancy support = hhLinked();
        support.setTitle("Специалист поддержки");
        Vacancy operator = hhLinked();
        operator.setTitle("Оператор чата");

        String post = VkPostFormatter.digestPost(List.of(designer, assistant, support, operator), "remotevibe", 18);

        assertEquals("Вечерняя подборка: 4 удалённые вакансии · поддержка, дизайн",
            post.lines().findFirst().orElseThrow());
        assertTrue(post.contains("\n\n1) Графический дизайнер"), post);
        assertTrue(post.contains("\n4) Оператор чата"), post);
        assertTrue(post.endsWith("#удаленнаяработа #поддержка #вакансии@remotevibe"), post);
    }

    @Test
    void digestPost_usesPlainHeadlineWhenNoTopicMatches() {
        Vacancy vacancy = hhLinked();
        vacancy.setTitle("Космонавт");

        String post = VkPostFormatter.digestPost(List.of(vacancy), null, 9);

        assertEquals("Утренняя подборка: 1 удалённая вакансия", post.lines().findFirst().orElseThrow());
    }

    // ═══════ добавлено 19.12.2026: тон одинаковый на обеих площадках ═══════

    @Test
    void publicPost_personalEmployer_matchesTelegramWording() {
        // В TG-статьях ИП уже назывался «частный работодатель», а в карточках обеих площадок
        // стояло ФИО («170 из 605 опубликованных»)
        Vacancy v = hhLinked();
        v.setCompany("Морковин Дмитрий Иванович");

        String post = VkPostFormatter.publicPost(v, "remotevibe");
        assertTrue(post.contains("частный работодатель"), post);
        assertFalse(post.contains("Морковин"), post);
        assertFalse(post.contains("&amp;"), "стена ВК — plain text, HTML-сущности в неё писать нельзя");
    }

    @Test
    void publicPost_emptyNoveltyLine_isOmittedNotDanglingLabel() {
        Vacancy v = hhLinked();
        v.setTitle("Бухгалтер по расчёту заработной платы");
        v.setNoveltyColor("yellow");
        v.setNoveltyNote("стандартная бухгалтерия");

        assertFalse(VkPostFormatter.publicPost(v, "remotevibe").contains("Почему интересно"),
            VkPostFormatter.publicPost(v, "remotevibe"));
    }

    @Test
    void digestPost_fioEmployer_shownAsPrivateEmployerInList() {
        Vacancy v = hhLinked();
        v.setCompany("Серебрякова Лариса Сергеевна");
        v.setTitle("Видеомонтажёр Reels");

        String post = VkPostFormatter.digestPost(List.of(v), "remotevibe", 9);
        assertTrue(post.contains("частный работодатель"), post);
        assertFalse(post.contains("Серебрякова"), post);
    }

    @Test
    void digestPost_topicTagPresentEvenWhenEachTopicOccursOnce() {
        // Живой пост VK 3168: заголовок обещал «ассистенты, контент», а тега профессии не было —
        // порог «тема ≥ 2 раз» не пускал его в хэштеги, и поиск ВК не видел обещанного.
        Vacancy assistant = hhLinked(); assistant.setTitle("Бизнес-ассистент руководителя");
        Vacancy pm = hhLinked(); pm.setTitle("Project Manager (YouTube, вебинары)");
        Vacancy content = hhLinked(); content.setTitle("Контент-менеджер / Content Marketing Manager");

        String post = VkPostFormatter.digestPost(List.of(assistant, pm, content), "remotevibe", 9);
        assertTrue(post.contains("#ассистент") || post.contains("#контент"),
            "тег доминирующей темы должен быть: " + post);
        assertTrue(post.endsWith("#вакансии@remotevibe"), post);
    }

    @Test
    void hook_titleWithTrailingSalary_notDoubled() {
        // Живой пост VK 3299: «Маркетолог в NOVO agency — 90 000–100 000 ₽ — от 90 000 до 100 000 ₽».
        var f = new VacancyPostFormatter.Fields("Маркетолог в NOVO agency — 90 000–100 000 ₽",
            "NOVO", "от 90 000 до 100 000 ₽", null);
        assertEquals("Маркетолог в NOVO agency — от 90 000 до 100 000 ₽, удалённо", VkPostFormatter.hook(f));
    }

    @Test
    void hook_titleWithOtSalary_notDoubled() {
        var f = new VacancyPostFormatter.Fields("Копирайтер в школу «Профиматика» — от 50 000 ₽",
            "X", "от 50 000 ₽", null);
        assertEquals("Копирайтер в школу «Профиматика» — от 50 000 ₽, удалённо", VkPostFormatter.hook(f));
    }

    @Test
    void hook_titleWithoutSalary_unchanged() {
        var f = new VacancyPostFormatter.Fields("Маркетолог", "X", "от 90 000 ₽", null);
        assertEquals("Маркетолог — от 90 000 ₽, удалённо", VkPostFormatter.hook(f));
    }

    @Test
    void hook_noSalaryField_keepsTitleSalary() {
        // Нет отдельной вилки — з/п в заголовке единственная, не срезаем.
        var f = new VacancyPostFormatter.Fields("Маркетолог — 90 000 ₽", "X", "з/п не указана", null);
        assertEquals("Маркетолог — 90 000 ₽ — удалённо", VkPostFormatter.hook(f));
    }
}
