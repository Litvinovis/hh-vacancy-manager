package com.hh.gui.content;

import com.hh.gui.model.Vacancy;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class SeoTopicsTest {

    private static Vacancy v(String title, String description) {
        Vacancy v = new Vacancy(); v.setTitle(title); v.setDescription(description); return v;
    }

    @Test
    void marketplace_matchesWbAsWholeWordOnly() {
        SeoTopics.Topic t = SeoTopics.byKey("seo_marketplace");
        assertTrue(t.matches(v("Ассистент менеджера ВБ", "")));
        assertTrue(t.matches(v("Менеджер Ozon", "")));
        assertFalse(t.matches(v("Вбивание данных в таблицы", "")), "«вб» внутри слова — не Wildberries");
    }

    @Test
    void noExperience_looksAtDescription() {
        SeoTopics.Topic t = SeoTopics.byKey("seo_no_experience");
        assertTrue(t.matches(v("Оператор", "Опыт не обязателен, всему научим")));
        assertFalse(t.matches(v("Без опыта", "Нужен опыт от 3 лет")), "название не смотрим — только описание");
    }

    @Test
    void keysAreUnique() {
        assertEquals(SeoTopics.ALL.size(), SeoTopics.ALL.stream().map(SeoTopics.Topic::key).distinct().count());
    }

    // ═══════ добавлено 21.12.2026: обзор не должен цитировать чужую профессию ═══════

    @Test
    void marketplace_excludesOtherProfessionsAndBrandEmployer() {
        // Живой случай: в обзор «Менеджер маркетплейсов» (id65) попала вакансия
        // «Ведущий тренер по обучению Ozon Банк» и была приведена читателю как пример профессии.
        SeoTopics.Topic t = SeoTopics.byKey("seo_marketplace");
        assertFalse(t.matches(v("Ведущий тренер по обучению Ozon Банк", "")));
        assertFalse(t.matches(v("Бухгалтер маркетплейсов 1С УНФ", "")));
        assertFalse(t.matches(v("Дизайнер карточек Wildberries и Ozon", "")));
        // свои остаются
        assertTrue(t.matches(v("Менеджер маркетплейсов WB", "")));
        assertTrue(t.matches(v("Менеджер по работе с Wildberries", "")));
        assertTrue(t.matches(v("Ассистент менеджера маркетплейсов", "")));
        assertTrue(t.matches(v("Аналитик по работе с маркетплейсами (Wildberries, Ozon)", "")));
    }

    @Test
    void support_excludesNonCustomerOperators() {
        // «Оператор» без уточнения тянул операторов ФГИС «Меркурий» (2 из 46 в живой выборке)
        SeoTopics.Topic t = SeoTopics.byKey("seo_support");
        assertFalse(t.matches(v("Оператор ФГИС \"Меркурий\"", "")));
        assertFalse(t.matches(v("Оператор станков с ЧПУ", "")));
        assertTrue(t.matches(v("Специалист Чат-поддержки", "")));
        assertTrue(t.matches(v("Оператор службы поддержки (звонки|чаты)", "")));
    }

    // ═══════ добавлено 27.12.2026: расширение поискового охвата ═══════

    @Test
    void video_excludesInstallersNotVideoEditors() {
        SeoTopics.Topic t = SeoTopics.byKey("seo_video");
        assertTrue(t.matches(v("Видеомонтажёр / motion-дизайнер", "")));
        assertTrue(t.matches(v("Монтажер видео (YouTube)", "")));
        assertFalse(t.matches(v("Монтажник металлоконструкций", "")), "монтажник — не видеомонтажёр");
        assertFalse(t.matches(v("Монтажник оборудования", "")));
    }

    @Test
    void project_excludesDesignEngineers() {
        SeoTopics.Topic t = SeoTopics.byKey("seo_project");
        assertTrue(t.matches(v("Project manager / Менеджер проектов", "")));
        assertTrue(t.matches(v("Senior product manager", "")));
        assertFalse(t.matches(v("Инженер-проектировщик", "")), "проектировщик — не IT project manager");
        assertFalse(t.matches(v("Архитектор-проектировщик", "")));
    }

    @Test
    void illustrator_excludesInteriorAndLandscape() {
        SeoTopics.Topic t = SeoTopics.byKey("seo_illustrator");
        assertTrue(t.matches(v("2D-художник / иллюстратор", "")));
        assertTrue(t.matches(v("Концепт-художник персонажей", "")));
        assertFalse(t.matches(v("Художник-дизайнер интерьера", "")));
        assertFalse(t.matches(v("Ландшафтный художник", "")));
    }

    @Test
    void analyst_target_tutor_matchTheirProfessions() {
        assertTrue(SeoTopics.byKey("seo_analyst").matches(v("Аналитик данных (BI)", "")));
        assertTrue(SeoTopics.byKey("seo_target").matches(v("Таргетолог / трафик-менеджер", "")));
        assertTrue(SeoTopics.byKey("seo_tutor").matches(v("Репетитор по математике онлайн", "")));
        assertTrue(SeoTopics.byKey("seo_tutor").matches(v("Преподаватель английского удалённо", "")));
    }
}
