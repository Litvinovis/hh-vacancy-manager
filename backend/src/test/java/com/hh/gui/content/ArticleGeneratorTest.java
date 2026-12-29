package com.hh.gui.content;

import com.hh.gui.ai.VacancyAiAnalyzer;
import com.hh.gui.model.VkArticle;
import com.hh.gui.repository.VacancyRepository;
import com.hh.gui.repository.VkArticleRepository;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ArticleGeneratorTest {

    private static class FakeAnalyzer extends VacancyAiAnalyzer {
        String lastPrompt; String reply = "Первая строка-хук.\n\n" + "х".repeat(400) + "\n\nА вы как думаете?\n#удалённаяработа #обман";
        FakeAnalyzer() { super(null, null, null, null); }
        @Override public String generateText(String prompt, int maxTokens) { lastPrompt = prompt; return reply; }
    }
    private static class FakeVacancies extends VacancyRepository {
        FakeVacancies() { super(null); }
        @Override public List<String> recentFraudReasons(int limit) { return List.of("оплата обучения перед стартом", "работа под чужими аккаунтами"); }
        @Override public Map<String, Integer> topTitlesSince(String s, int l) { return Map.of("Ассистент", 12); }
        @Override public Map<String, Integer> weekFacts(String s) {
            Map<String, Integer> m = new java.util.LinkedHashMap<>();
            m.put("собрано вакансий", 1938); m.put("одобрено", 279); m.put("опубликовано в Telegram-канале", 412);
            return m;
        }
        @Override public List<String> recentRejectReasons(int limit) {
            return List.of("Прескрининг: холодные звонки", "строгий скрипт", "Прескрининг: холодные звонки");
        }
        List<com.hh.gui.model.Vacancy> approved = new ArrayList<>();
        @Override public List<com.hh.gui.model.Vacancy> approvedSince(String s, int l) { return approved; }
    }
    private static class FakeArticles extends VkArticleRepository {
        final List<VkArticle> toGenerate = new ArrayList<>(); final List<VkArticle> updated = new ArrayList<>();
        FakeArticles() { super(null); }
        @Override public List<VkArticle> findToGenerate(String upToDate) { return toGenerate; }
        @Override public void update(VkArticle a) { updated.add(a); }
    }

    private static VkArticle planned(String key, String kind) {
        VkArticle a = new VkArticle(); a.setId(1L); a.setTopicKey(key); a.setKind(kind); a.setPlannedFor("2026-09-22");
        a.setTitle(ContentTopics.byKey(key).title());
        return a;
    }

    /**
     * Провал генерации обновляет строку (счётчик попыток), поэтому проверяем не «запись не
     * тронута», а статус: статья обязана остаться planned, иначе тема потеряна для плана.
     */
    private static void assertStillPlanned(List<VkArticle> updated, String why) {
        assertTrue(updated.stream().allMatch(a -> "planned".equals(a.getStatus())), why);
    }

    @Test
    void dataBackedTopic_promptCarriesRealFacts_andBodyIsSaved() {
        FakeAnalyzer ai = new FakeAnalyzer(); FakeArticles arts = new FakeArticles();
        arts.toGenerate.add(planned("fraud_signs", "article"));
        int done = new ArticleGenerator(arts, new FakeVacancies(), ai).generateDue("2026-09-22");

        assertEquals(1, done);
        assertTrue(ai.lastPrompt.contains("оплата обучения перед стартом"), "факты из базы должны попасть в промпт");
        assertTrue(ai.lastPrompt.contains("ничего не выдумывай"));
        assertEquals("generated", arts.updated.get(0).getStatus());
        assertTrue(arts.updated.get(0).getBody().startsWith("Первая строка-хук."));
    }

    @Test
    void modelReturnsNothing_articleStaysPlannedForRetry() {
        FakeAnalyzer ai = new FakeAnalyzer(); ai.reply = null;
        FakeArticles arts = new FakeArticles(); arts.toGenerate.add(planned("resume_remote", "article"));
        int done = new ArticleGenerator(arts, new FakeVacancies(), ai).generateDue("2026-09-22");
        assertEquals(0, done);
        assertStillPlanned(arts.updated, "провал модели не должен помечать статью failed — попробуем позже");
    }

    @Test
    void poll_needsNoModel_becomesReadyImmediately() {
        FakeAnalyzer ai = new FakeAnalyzer(); FakeArticles arts = new FakeArticles();
        arts.toGenerate.add(planned("poll_sphere", "poll"));
        new ArticleGenerator(arts, new FakeVacancies(), ai).generateDue("2026-09-22");
        assertEquals("generated", arts.updated.get(0).getStatus());
        assertEquals(null, ai.lastPrompt, "опросу текст модели не нужен");
    }

    @Test
    void generalTopic_promptHasNoFactsBlock() {
        FakeAnalyzer ai = new FakeAnalyzer(); FakeArticles arts = new FakeArticles();
        arts.toGenerate.add(planned("resume_remote", "article"));
        new ArticleGenerator(arts, new FakeVacancies(), ai).generateDue("2026-09-22");
        assertTrue(!ai.lastPrompt.contains("ФАКТЫ ИЗ НАШЕЙ БАЗЫ"));
        assertTrue(ai.lastPrompt.contains("Без хэштегов"));
        assertTrue(ai.lastPrompt.contains(ArticleGenerator.ABOUT_US), "что мы делаем на самом деле — в каждой статье");
    }

    @Test
    void article_modelHashtagsReplacedWithOurs_evenWhenGluedToLastSentence() {
        FakeAnalyzer ai = new FakeAnalyzer();
        ai.reply = "Первая строка-хук.\n\n" + "х".repeat(400) + "\n\nЧто для вас важнее? #удалённаяработа #удалёнкаНеделя";
        FakeArticles arts = new FakeArticles(); arts.toGenerate.add(planned("resume_remote", "article"));
        new ArticleGenerator(arts, new FakeVacancies(), ai).generateDue("2026-09-22");

        String body = arts.updated.get(0).getBody();
        assertTrue(body.endsWith("Что для вас важнее?\n\n" + ArticleGenerator.ARTICLE_HASHTAGS), body);
        assertTrue(!body.contains("удалёнкаНеделя"), body);
    }

    @Test
    void article_garbledModelText_notSaved_retriedLater() {
        // Живой случай 08.10.2026: «полусRemote», «с periodic выездом» ушли в пост ВК.
        FakeAnalyzer ai = new FakeAnalyzer();
        ai.reply = "Бывает, что «удалёнка» оказывается полусRemote. " + "х".repeat(400);
        FakeArticles arts = new FakeArticles(); arts.toGenerate.add(planned("resume_remote", "article"));

        assertEquals(0, new ArticleGenerator(arts, new FakeVacancies(), ai).generateDue("2026-09-22"));
        assertStillPlanned(arts.updated, "испорченный текст не сохраняем — следующий тик попросит заново");
    }

    @Test
    void weekDigest_factsAreRussianLabeledWeekNumbers_withoutPrescreenMarker() {
        FakeAnalyzer ai = new FakeAnalyzer(); FakeArticles arts = new FakeArticles();
        arts.toGenerate.add(planned("week_digest", "article"));
        new ArticleGenerator(arts, new FakeVacancies(), ai).generateDue("2026-09-22");

        assertTrue(ai.lastPrompt.contains("- собрано вакансий: 1 938"), ai.lastPrompt);
        assertTrue(ai.lastPrompt.contains("- опубликовано в Telegram-канале: 412"), ai.lastPrompt);
        assertTrue(!ai.lastPrompt.contains("published"), "английский ключ воронки дошёл до поста как «Оpublished»");
        assertTrue(!ai.lastPrompt.contains("Прескрининг:"), ai.lastPrompt);
        assertEquals(1, ai.lastPrompt.split("холодные звонки", -1).length - 1, "причины без повторов");
    }

    @Test
    void howWeSelect_isDataBacked_andDoesNotPromiseManualReview() {
        FakeAnalyzer ai = new FakeAnalyzer(); FakeArticles arts = new FakeArticles();
        arts.toGenerate.add(planned("how_we_select", "article"));
        new ArticleGenerator(arts, new FakeVacancies(), ai).generateDue("2026-09-22");

        assertTrue(ai.lastPrompt.contains("ФАКТЫ ИЗ НАШЕЙ БАЗЫ"), ai.lastPrompt);
        assertTrue(!ContentTopics.byKey("how_we_select").brief().contains("ручн"), "ручной проверки нет — бриф её не обещает");
    }

    // ── служебные вступления модели (08.12.2026) ──

    @Test
    void withoutPreamble_stripsMetaIntros_keepsRealHooks() {
        assertEquals("Сколько платят на удалёнке", ArticleGenerator.withoutPreamble(
            "Вот вариант поста, соответствующий всем требованиям:\n\nСколько платят на удалёнке"));
        assertEquals("Текст поста", ArticleGenerator.withoutPreamble(
            "Конечно! Вот пост для сообщества:\n\nТекст поста"));
        assertEquals("Сколько платят", ArticleGenerator.withoutPreamble(
            "Вот вариант поста: Сколько платят"));
        assertEquals("Сколько платят на удалёнке: срез", ArticleGenerator.withoutPreamble(
            "Тема: Сколько платят на удалёнке: срез"));
        // Настоящий хук, а не вступление: мета-слова нет — не трогаем
        assertEquals("Вот сколько платят на удалёнке:", ArticleGenerator.withoutPreamble(
            "Вот сколько платят на удалёнке:"));
        assertEquals("Этот пост про зарплаты.", ArticleGenerator.withoutPreamble(
            "Этот пост про зарплаты."));
    }

    @Test
    void article_modelPreambleStripped_bodyStartsWithHook() {
        // Живой случай 08.12.2026: вступление ушло в Telegram-пост жирным заголовком.
        FakeAnalyzer ai = new FakeAnalyzer();
        ai.reply = "Вот вариант поста, соответствующий всем требованиям:\n\n"
            + "Сколько платят на удалёнке: срез по вакансиям\n\n" + "х".repeat(400) + "\n\nА вы бы согласились?";
        FakeArticles arts = new FakeArticles(); arts.toGenerate.add(planned("salary_snapshot", "article"));

        assertEquals(1, new ArticleGenerator(arts, new FakeVacancies(), ai).generateDue("2026-12-08"));
        String body = arts.updated.get(0).getBody();
        assertTrue(body.startsWith("Сколько платят на удалёнке"), body);
        assertTrue(!body.contains("Вот вариант поста"), body);
    }

    @Test
    void seo_modelPreambleStripped() {
        FakeAnalyzer ai = new FakeAnalyzer();
        ai.reply = "Вот пост-обзор, соответствующий требованиям:\n\nАссистент на удалёнке: кто нужен\n\n"
            + "х".repeat(400) + "\n\nА вы бы согласились?";
        FakeArticles arts = new FakeArticles(); FakeVacancies vac = new FakeVacancies();
        for (int i = 0; i < 5; i++) vac.approved.add(vacancy("Ассистент руководителя " + i, "Ромашка", 60000, "календарь"));
        arts.toGenerate.add(plannedSeo("seo_assistant"));

        assertEquals(1, new ArticleGenerator(arts, vac, ai).generateDue("2026-12-08"));
        String body = arts.updated.get(0).getBody();
        assertTrue(body.startsWith("Ассистент на удалёнке"), body);
        assertTrue(body.contains(ArticleGenerator.SEO_CALL_TO_ACTION), body);
    }

    // ── суммы в тексте — только из фактов (12.10.2026) ──

    @Test
    void num_groupsThousands() {
        assertEquals("12 000", ArticleGenerator.num(12000));
        assertEquals("250 000", ArticleGenerator.num(250000));
        assertEquals("1 938", ArticleGenerator.num(1938));
        assertEquals("412", ArticleGenerator.num(412));
    }

    @Test
    void unsupportedNumbers_catchesTheMisreadMinimum_ignoresYearsAndSmallCounts() {
        // Живой случай: в фактах «минимум 12000», в обзоре — «от 120 000 … медианная — 80 000»
        String facts = "зарплата «от», рубли: минимум 12 000, медиана 80 000, максимум 250 000 (по 65 вакансиям)";
        assertEquals(List.of(120000L), ArticleGenerator.unsupportedNumbers(
            "Зарплаты варьируются от 120 000 до 250 000 рублей, медианная — 80 000 рублей.", facts));
        assertEquals(List.of(), ArticleGenerator.unsupportedNumbers(
            "От 12 000 до 250000 рублей, медиана 80\u00A0000. В 2026 году за 14 дней — 105 вакансий.", facts));
    }

    @Test
    void dataArticle_withSumsNotInFacts_notSaved_retriedLater() {
        FakeAnalyzer ai = new FakeAnalyzer();
        ai.reply = "За неделю мы прошли через 1566 вакансий. " + "х".repeat(400);
        FakeArticles arts = new FakeArticles(); arts.toGenerate.add(planned("week_digest", "article"));

        assertEquals(0, new ArticleGenerator(arts, new FakeVacancies(), ai).generateDue("2026-09-22"));
        assertStillPlanned(arts.updated, "1566 в фактах нет — текст не сохраняем, следующий тик попросит заново");
    }

    @Test
    void dataArticle_withSumsFromFacts_saved() {
        FakeAnalyzer ai = new FakeAnalyzer();
        ai.reply = "За неделю собрали 1 938 вакансий, одобрили 279. " + "х".repeat(400);
        FakeArticles arts = new FakeArticles(); arts.toGenerate.add(planned("week_digest", "article"));

        assertEquals(1, new ArticleGenerator(arts, new FakeVacancies(), ai).generateDue("2026-09-22"));
    }

    @Test
    void generalArticle_numbersNotChecked() {
        // У общих тем фактов нет — сверять не с чем; цифры там — примеры, а не статистика базы
        FakeAnalyzer ai = new FakeAnalyzer();
        ai.reply = "Средняя вилка на рынке — около 70 000 рублей. " + "х".repeat(400);
        FakeArticles arts = new FakeArticles(); arts.toGenerate.add(planned("resume_remote", "article"));

        assertEquals(1, new ArticleGenerator(arts, new FakeVacancies(), ai).generateDue("2026-09-22"));
    }

    // ── обзоры по профессиям ──

    private static com.hh.gui.model.Vacancy vacancy(String title, String company, int salary, String reason) {
        com.hh.gui.model.Vacancy v = new com.hh.gui.model.Vacancy();
        v.setTitle(title); v.setCompany(company); v.setSalaryFrom(salary); v.setCurrency("RUR"); v.setAiReason(reason);
        return v;
    }

    private static VkArticle plannedSeo(String key) {
        VkArticle a = new VkArticle(); a.setId(7L); a.setTopicKey(key); a.setKind(SeoTopics.KIND); a.setPlannedFor("2026-09-28");
        a.setTitle(SeoTopics.byKey(key).headline());
        return a;
    }

    @Test
    void seo_promptHasHeadlineKeywordsAndFacts_postEndsWithCallToActionAndTags() {
        FakeAnalyzer ai = new FakeAnalyzer(); FakeArticles arts = new FakeArticles(); FakeVacancies vac = new FakeVacancies();
        for (int i = 0; i < 5; i++) vac.approved.add(vacancy("Ассистент руководителя " + i, "Ромашка", 60000 + i * 10000, "ведение календаря"));
        vac.approved.add(vacancy("Бухгалтер", "Счёт", 90000, "первичка"));   // не ассистент — в факты не идёт
        vac.approved.add(vacancy("Личный помощник", "Медведева Кристина Валерьевна", 50000, "переписка и звонки"));
        arts.toGenerate.add(plannedSeo("seo_assistant"));

        assertEquals(1, new ArticleGenerator(arts, vac, ai).generateDue("2026-09-28"));

        assertTrue(ai.lastPrompt.contains(SeoTopics.byKey("seo_assistant").headline()), ai.lastPrompt);
        assertTrue(ai.lastPrompt.contains("удаленная работа ассистентом"), ai.lastPrompt);
        assertTrue(ai.lastPrompt.contains("вакансий по этой профессии: 6"), ai.lastPrompt);
        assertTrue(ai.lastPrompt.contains("медиана"), ai.lastPrompt);
        assertTrue(ai.lastPrompt.matches("(?s).*минимум \\d{1,3} 000.*"), "суммы с пробелами между разрядами: " + ai.lastPrompt);
        assertTrue(!ai.lastPrompt.contains("Бухгалтер"), "чужая профессия в факты не попадает");
        assertTrue(!ai.lastPrompt.contains("Медведева"), "ФИО частного работодателя в промпт не несём");

        String body = arts.updated.get(0).getBody();
        assertTrue(body.contains(ArticleGenerator.SEO_CALL_TO_ACTION), body);
        assertTrue(body.endsWith("#удаленнаяработа #работанадому #вакансии #удаленка #ассистент"), body);
        assertTrue(!body.contains("#удалённаяработа"), "хэштеги модели срезаны, чтобы не было дублей: " + body);
    }

    @Test
    void seo_tooFewVacancies_markedFailedWithoutCallingModel() {
        FakeAnalyzer ai = new FakeAnalyzer(); FakeArticles arts = new FakeArticles(); FakeVacancies vac = new FakeVacancies();
        vac.approved.add(vacancy("Бухгалтер", "Счёт", 90000, "первичка"));
        arts.toGenerate.add(plannedSeo("seo_accountant"));

        assertEquals(0, new ArticleGenerator(arts, vac, ai).generateDue("2026-09-28"));
        assertEquals("failed", arts.updated.get(0).getStatus());
        assertEquals(null, ai.lastPrompt);
    }

    @Test
    void seo_sumNotInFacts_notSaved_retriedLater() {
        FakeAnalyzer ai = new FakeAnalyzer(); ai.reply = "Зарплаты от 120 000 рублей. " + "х".repeat(400);
        FakeArticles arts = new FakeArticles(); FakeVacancies vac = new FakeVacancies();
        for (int i = 0; i < 5; i++) vac.approved.add(vacancy("Ассистент руководителя " + i, "Ромашка", 12000 + i * 10000, "календарь"));
        arts.toGenerate.add(plannedSeo("seo_assistant"));

        assertEquals(0, new ArticleGenerator(arts, vac, ai).generateDue("2026-09-28"));
        assertStillPlanned(arts.updated, "сумма вне фактов — обзор остаётся planned, а не failed");
    }

    @Test
    void seo_garbledModelText_notSaved_retriedLater() {
        FakeAnalyzer ai = new FakeAnalyzer(); ai.reply = "Аналитика и数字-управление " + "х".repeat(400);
        FakeArticles arts = new FakeArticles(); FakeVacancies vac = new FakeVacancies();
        for (int i = 0; i < 5; i++) vac.approved.add(vacancy("Менеджер Wildberries", "Бренд", 80000, "реклама"));
        arts.toGenerate.add(plannedSeo("seo_marketplace"));

        assertEquals(0, new ArticleGenerator(arts, vac, ai).generateDue("2026-09-28"));
        assertStillPlanned(arts.updated, "испорченный обзор не помечаем failed — попробуем позже");
    }

    // ═══════ добавлено 19.12.2026 по итогам аудита опубликованных постов ═══════

    @Test
    void article_modelMarkup_strippedFromBody() {
        // Пост 2673 (19.11.2026) вышел на стену ВК с 16 звёздочками `**` и нумерованным
        // списком: стена печатает разметку как есть.
        FakeAnalyzer ai = new FakeAnalyzer();
        ai.reply = "Вакансии делятся на типы.\n\n1. **Контент-менеджер** — планирование и отчёты.\n"
            + "2. ## Видеограф — съёмка и монтаж.\n\n" + "х".repeat(400) + "\n\nА вы как думаете?";
        FakeArticles arts = new FakeArticles(); arts.toGenerate.add(planned("content_roles", "article"));

        new ArticleGenerator(arts, new FakeVacancies(), ai).generateDue("2026-09-22");
        String body = arts.updated.get(0).getBody();
        assertTrue(!body.contains("**"), body);
        assertTrue(!body.contains("##"), body);
        assertTrue(body.contains("Контент-менеджер — планирование"), body);
    }

    @Test
    void weekDigest_factsHeaderCarriesNoFormatInstruction() {
        // Живые посты TG 2109 (10.12) и TG 2143 (15.12): «За последние 7 дней (что: сколько):»
        // — служебная пометка формата ушла в канал дословно.
        FakeAnalyzer ai = new FakeAnalyzer(); FakeArticles arts = new FakeArticles();
        arts.toGenerate.add(planned("week_digest", "article"));
        new ArticleGenerator(arts, new FakeVacancies(), ai).generateDue("2026-09-22");

        assertTrue(!ai.lastPrompt.contains("(что: сколько)"), ai.lastPrompt);

        FakeAnalyzer ai2 = new FakeAnalyzer(); FakeArticles arts2 = new FakeArticles();
        arts2.toGenerate.add(planned("top_professions_week", "article"));
        new ArticleGenerator(arts2, new FakeVacancies(), ai2).generateDue("2026-09-22");
        assertTrue(!ai2.lastPrompt.contains("(название: сколько раз)"), ai2.lastPrompt);
    }

    @Test
    void rejectReason_bareSalary_shownSpacedInFacts() {
        // В посте 3012 (10.12) читатель видел «зарплата 40000 низкая для аналитика» — строку
        // внутреннего лога. В фактах сумма должна быть уже в печатном виде.
        FakeAnalyzer ai = new FakeAnalyzer(); FakeVacancies vac = new FakeVacancies() {
            @Override public List<String> recentRejectReasons(int limit) {
                return List.of("Прескрининг: зарплата 40000 низкая для аналитика");
            }
        };
        FakeArticles arts = new FakeArticles(); arts.toGenerate.add(planned("rejected_reasons", "article"));
        new ArticleGenerator(arts, vac, ai).generateDue("2026-09-22");

        assertTrue(ai.lastPrompt.contains("зарплата 40 000 низкая"), ai.lastPrompt);
    }

    @Test
    void rejectReasons_cappedAtSix() {
        FakeAnalyzer ai = new FakeAnalyzer(); FakeVacancies vac = new FakeVacancies() {
            @Override public List<String> recentRejectReasons(int limit) {
                return List.of("одна", "две", "три", "четыре", "пять", "шесть", "семь", "восемь");
            }
        };
        FakeArticles arts = new FakeArticles(); arts.toGenerate.add(planned("rejected_reasons", "article"));
        new ArticleGenerator(arts, vac, ai).generateDue("2026-09-22");
        for (String kept : List.of("одна", "две", "три", "четыре", "пять", "шесть")) {
            assertTrue(ai.lastPrompt.contains("- " + kept), kept + " пропала: " + ai.lastPrompt);
        }
        assertTrue(!ai.lastPrompt.contains("- семь"), "лишние причины не должны плодить простыню");
    }

    @Test
    void garbledTextAttempts_areCountedAndReleaseTopicAfterCap() {
        // Без потолка попыток тема, на которой модель упорно выдаёт английский мусор, оставалась
        // planned вечно: topicsUsedSince исключает из плана только failed.
        FakeAnalyzer ai = new FakeAnalyzer();
        ai.reply = "Некоторое время positions offer salary удалёнка интересна. " + "х".repeat(400);
        FakeArticles arts = new FakeArticles(); VkArticle article = planned("resume_remote", "article");
        arts.toGenerate.add(article);
        ArticleGenerator gen = new ArticleGenerator(arts, new FakeVacancies(), ai);

        for (int i = 1; i < ArticleGenerator.MAX_GENERATION_ATTEMPTS; i++) {
            assertEquals(0, gen.generateDue("2026-09-22"), "попытка " + i);
            assertEquals("planned", article.getStatus(), "попытка " + i + " не должна снимать тему с плана");
            assertEquals(i, article.getGenAttempts());
        }
        assertEquals(0, gen.generateDue("2026-09-22"));
        assertEquals("failed", article.getStatus(), "после потолка тема освобождается для переплана");
    }

    @Test
    void generationGiveUp_alertsOwner() {
        // Раньше такой отказ был виден только в journalctl: неделя ленты без статьи молча
        // пустовала. Теперь владельцу уходит строка в Telegram.
        FakeAnalyzer ai = new FakeAnalyzer();
        ai.reply = "Некоторое время positions offer salary удалёнка интересна. " + "х".repeat(400);
        FakeArticles arts = new FakeArticles(); VkArticle article = planned("resume_remote", "article");
        arts.toGenerate.add(article);
        List<String> alerts = new ArrayList<>();
        ArticleGenerator gen = new ArticleGenerator(arts, new FakeVacancies(), ai);
        gen.setTelegramNotifier(new com.hh.gui.service.TelegramNotifier() {
            @Override public boolean send(String message) { alerts.add(message); return true; }
        });

        for (int i = 0; i < ArticleGenerator.MAX_GENERATION_ATTEMPTS; i++) {
            gen.generateDue("2026-09-22");
        }
        assertEquals(1, alerts.size(), "одно оповещение на исчерпание попыток: " + alerts);
        assertTrue(alerts.get(0).contains(article.getTitle()), alerts.get(0));
    }

    @Test
    void employerNameFromFacts_survivesLatinCheck() {
        // «Garden Hotel & Spa» — работодатель из фактов; проверка латиницы не должна его убивать,
        // иначе обзоры с именами компаний перестанут генерироваться вовсе.
        FakeAnalyzer ai = new FakeAnalyzer(); FakeVacancies vac = new FakeVacancies();
        vac.approved.add(vacancy("Менеджер маркетплейсов", "Garden Hotel & Spa", 80000, "реклама в Google"));
        for (int i = 0; i < 4; i++) vac.approved.add(vacancy("Менеджер маркетплейсов " + i, "Ромашка", 70000 + i * 1000, "реклама"));
        FakeArticles arts = new FakeArticles(); arts.toGenerate.add(plannedSeo("seo_marketplace"));
        ai.reply = "Вакансии ведут менеджеры маркетплейсов: например, в Garden Hotel & Spa нужен специалист "
            + "с опытом рекламы в Google и знанием Wildberries. " + "х".repeat(400) + "\n\nА вы как думаете?";

        assertEquals(1, new ArticleGenerator(arts, vac, ai).generateDue("2026-09-28"));
        assertEquals("generated", arts.updated.get(0).getStatus());
    }

    // ═══════ добавлено 21.12.2026: длина текста и релевантность примеров ═══════

    @Test
    void giveUpAlert_carriesTheRejectionReason() {
        // Статья id62 22.12 отбраковывалась трижды, и по журналу нельзя было понять чем: теперь
        // причина (какие именно слова) идёт и в лог, и в оповещение владельцу.
        FakeAnalyzer ai = new FakeAnalyzer();
        ai.reply = "Собеседование в zoom и salary обсуждать рано. " + "х".repeat(600);
        FakeArticles arts = new FakeArticles(); VkArticle article = planned("resume_remote", "article");
        arts.toGenerate.add(article);
        List<String> alerts = new ArrayList<>();
        ArticleGenerator gen = new ArticleGenerator(arts, new FakeVacancies(), ai);
        gen.setTelegramNotifier(new com.hh.gui.service.TelegramNotifier() {
            @Override public boolean send(String message) { alerts.add(message); return true; }
        });

        for (int i = 0; i < ArticleGenerator.MAX_GENERATION_ATTEMPTS; i++) {
            gen.generateDue("2026-09-22");
        }
        assertEquals(1, alerts.size(), alerts.toString());
        assertTrue(alerts.get(0).contains("латиница вне белого списка"), alerts.get(0));
        assertTrue(alerts.get(0).contains("salary"), alerts.get(0));
    }

    @Test
    void article_runawayLength_retriedNotPublished() {
        // Просьба о длине в промпте сама по себе не работала: из 26 статей 2 были длиннее 1800
        // знаков при просьбе 700–1100. Выбросы отбраковываем, обычные отклонения — нет.
        FakeAnalyzer ai = new FakeAnalyzer();
        ai.reply = "Первая строка-хук.\n\n" + "х".repeat(ArticleGenerator.MAX_ARTICLE_CHARS + 500);
        FakeArticles arts = new FakeArticles(); arts.toGenerate.add(planned("resume_remote", "article"));

        assertEquals(0, new ArticleGenerator(arts, new FakeVacancies(), ai).generateDue("2026-09-22"));
        assertStillPlanned(arts.updated, "слишком длинный текст не публикуем, но и тему не снимаем");
        assertEquals(1, arts.updated.get(0).getGenAttempts());
    }

    @Test
    void article_tooShort_retriedNotPublished() {
        FakeAnalyzer ai = new FakeAnalyzer();
        ai.reply = "Совсем короткая заметка о удалёнке. " + "х".repeat(250);   // ~285 знаков
        FakeArticles arts = new FakeArticles(); arts.toGenerate.add(planned("resume_remote", "article"));

        assertEquals(0, new ArticleGenerator(arts, new FakeVacancies(), ai).generateDue("2026-09-22"));
        assertStillPlanned(arts.updated, "короче MIN_ARTICLE_CHARS — пробуем снова");
    }

    @Test
    void article_ordinaryLengthStillPublished() {
        // Границы широкие: текст на 1500 знаков при просьбе 800–1400 публиковать можно
        FakeAnalyzer ai = new FakeAnalyzer();
        ai.reply = "Первая строка-хук.\n\n" + "х".repeat(1500) + "\n\nА вы как думаете?";
        FakeArticles arts = new FakeArticles(); arts.toGenerate.add(planned("resume_remote", "article"));

        assertEquals(1, new ArticleGenerator(arts, new FakeVacancies(), ai).generateDue("2026-09-22"));
        assertEquals("generated", arts.updated.get(0).getStatus());
    }

    @Test
    void seoFacts_examplesAreBestScoredNotFirstFound() {
        // Раньше примеры брались как matched.limit(6) — в порядке репозитория, и в обзор
        // менеджеров маркетплейсов попал тренер Ozon Банка (id65).
        com.hh.gui.model.Vacancy low = vacancy("Менеджер маркетплейсов слабый", "Ромашка", 50000, "вести карточки");
        low.setAiScore(60);
        com.hh.gui.model.Vacancy high = vacancy("Менеджер маркетплейсов сильный", "Ромашка", 90000, "вести карточки");
        high.setAiScore(95);
        FakeVacancies vac = new FakeVacancies();
        vac.approved.add(low); vac.approved.add(high);

        String facts = new ArticleGenerator(new FakeArticles(), vac, new FakeAnalyzer())
            .seoFacts(java.util.List.of(low, high));

        assertTrue(facts.indexOf("сильный") < facts.indexOf("слабый"),
            "лучшая по оценке вакансия должна идти первой: " + facts);
    }

    @Test
    void seoPost_withLinksFooter_linksBetweenCallAndHashtags() {
        String body = ArticleGenerator.seoPost("Текст обзора.\n\nА вы пробовали?",
            SeoTopics.byKey("seo_analyst"), "Другие обзоры:\n• #hr — vk.com/wall-1_1\nСвежие вакансии: vk.com/club1");

        int cta = body.indexOf(ArticleGenerator.SEO_CALL_TO_ACTION);
        int links = body.indexOf("vk.com/wall-1_1");
        int tags = body.indexOf("#удаленнаяработа");
        assertTrue(cta >= 0 && links > cta && tags > links, "порядок: призыв → перелинковка → хэштеги:\n" + body);
        assertTrue(body.contains("#вакансии #удаленка #аналитик"), body);
    }

    @Test
    void seoLinksFooter_skipsCurrentTopicAndBuildsGroupLink() {
        VkArticle assistant = new VkArticle();
        assistant.setTopicKey("seo_assistant"); assistant.setVkPostId("3001");
        VkArticle designer = new VkArticle();
        designer.setTopicKey("seo_designer"); designer.setVkPostId("3002");
        VkArticle current = new VkArticle();
        current.setTopicKey("seo_analyst"); current.setVkPostId("3003");
        FakeArticles arts = new FakeArticles() {
            @Override public List<VkArticle> publishedSeoReviews() { return List.of(current, designer, assistant); }
        };
        ArticleGenerator gen = new ArticleGenerator(arts, new FakeVacancies(), new FakeAnalyzer());
        org.springframework.test.util.ReflectionTestUtils.setField(gen, "groupId", "241042323");

        String footer = gen.seoLinksFooter(SeoTopics.byKey("seo_analyst"));

        assertTrue(footer.contains("vk.com/wall-241042323_3002"), footer);
        assertTrue(footer.contains("vk.com/wall-241042323_3001"), footer);
        assertTrue(!footer.contains("_3003"), "текущий обзор не ссылается сам на себя: " + footer);
        assertTrue(footer.contains("vk.com/club241042323"), footer);
    }

    @Test
    void seoLinksFooter_noGroupId_returnsEmpty() {
        // В юнит-тестах и при пустом app.vk.group-id футер не строится и БД не трогается.
        assertEquals("", new ArticleGenerator(new FakeArticles(), new FakeVacancies(), new FakeAnalyzer())
            .seoLinksFooter(SeoTopics.byKey("seo_analyst")));
    }
}
