package com.hh.gui.util;

import com.hh.gui.model.Vacancy;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class VacancyPostFormatterTest {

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

    // ── the drift this class exists to prevent ──

    @Test
    void reportEntry_selfLink_usesContactToo_notJustPublicPost() {
        // The regression that motivated merging the two formatters: the dead-self-link
        // fix had landed only in the public post, so the personal digest kept printing
        // "🔗 https://t.me/<channel>/<id>" — a link back to the post the reader is
        // already looking at. Both shapes must now resolve it the same way.
        Vacancy v = telegramSelfLinked("Фонд ищет специалиста.\n\nОтклик:\n sasha@fond-igra.ru");

        String entry = VacancyPostFormatter.reportEntry(v);
        assertTrue(entry.contains("📧 sasha@fond-igra.ru"), entry);
        assertFalse(entry.contains("t.me/freelancce/15611"), entry);

        String post = VacancyPostFormatter.publicPost(v);
        assertTrue(post.contains("📧 sasha@fond-igra.ru"), post);
        assertFalse(post.contains("t.me/freelancce/15611"), post);
    }

    @Test
    void bothShapes_shareIdenticalFieldPreparation() {
        Vacancy v = hhLinked();
        String entry = VacancyPostFormatter.reportEntry(v);
        String post = VacancyPostFormatter.publicPost(v);
        for (String shared : new String[]{"Менеджер по закупкам", "KURSOVA RECRUIT", "анализ поставщиков"}) {
            assertTrue(entry.contains(shared), "нет в отчёте: " + shared);
            assertTrue(post.contains(shared), "нет в публичном посте: " + shared);
        }
    }

    // ── shape-specific behaviour that must NOT be unified away ──

    @Test
    void reportEntry_carriesScore_publicPostNeverDoes() {
        Vacancy v = hhLinked();
        assertTrue(VacancyPostFormatter.reportEntry(v).contains("[75%]"));
        assertFalse(VacancyPostFormatter.publicPost(v).contains("75%"),
            "внутренний скоринг не должен утекать в публичный канал");
    }

    @Test
    void reportEntry_realUrl_keepsLinkMarker_wrappedAsAnchor() {
        String entry = VacancyPostFormatter.reportEntry(hhLinked());
        assertTrue(entry.contains("🔗 <a href=\"https://hh.ru/vacancy/136268015\">Откликнуться</a>"), entry);
    }

    @Test
    void publicPost_realUrl_keepsArrowMarker_wrappedAsAnchor() {
        String post = VacancyPostFormatter.publicPost(hhLinked());
        assertTrue(post.contains("👉 <a href=\"https://hh.ru/vacancy/136268015\">Откликнуться</a>"), post);
    }

    @Test
    void publicPost_longCyrillicUrl_hiddenInsideAnchorNotShownAsText() {
        // Live bug: kadrout.ru links with percent-encoded Cyrillic slugs ran past 300
        // characters — printed inline, that's a wall of "%D0%9A..." instead of a clean
        // line. The raw URL now only appears inside the href, never as visible text.
        Vacancy v = hhLinked();
        String uglyUrl = "https://kadrout.ru/vacancies/38030/%D0%BC%D0%B0%D1%80%D0%BA%D0%B5%D1%82%D0%BE%D0%BB%D0%BE%D0%B3?utm_source=tg";
        v.setUrl(uglyUrl);

        String post = VacancyPostFormatter.publicPost(v);
        assertTrue(post.contains("href=\"" + uglyUrl + "\""), post);
        assertTrue(post.contains("👉 <a href="), post);
        assertFalse(post.replaceAll("href=\"[^\"]*\"", "").contains("%D0"),
            "сырой URL не должен встречаться нигде, кроме href");
    }

    @Test
    void publicPost_noveltyLineRenderedWhenColourAndNoteBothPresent() {
        Vacancy v = hhLinked();
        v.setNoveltyColor("green");
        v.setNoveltyNote("нестандартный формат");
        assertTrue(VacancyPostFormatter.publicPost(v).contains("🟢 Нестандартный формат"));
    }

    @Test
    void publicPost_noveltyColourWithoutNote_lineOmitted() {
        Vacancy v = hhLinked();
        v.setNoveltyColor("green");
        assertFalse(VacancyPostFormatter.publicPost(v).contains("🟢"));
    }

    // ── shared edge cases ──

    @Test
    void missingCompany_fallsBackToPlaceholderInBothShapes() {
        Vacancy v = hhLinked();
        v.setCompany(null);
        assertTrue(VacancyPostFormatter.reportEntry(v).contains("компания не указана"));
        assertTrue(VacancyPostFormatter.publicPost(v).contains("компания не указана"));
    }

    @Test
    void channelHandlePlaceholderCompany_treatedAsMissingNotShownVerbatim() {
        // Live bug: TelegramPostParser.employer() falls back to "@channel" when no real
        // employer is found — printed as-is, a reader sees "🏢 @vacancysmm" as if that
        // were the hiring company, which reads as a bug (you can't apply to an
        // @-handle). Same placeholder text as a genuinely missing company.
        Vacancy v = hhLinked();
        v.setCompany("@vacancysmm");

        String post = VacancyPostFormatter.publicPost(v);
        assertTrue(post.contains("компания не указана"), post);
        assertFalse(post.contains("@vacancysmm"), post);
    }

    @Test
    void htmlInFieldsEscaped_soTelegramParseModeCannotBreak() {
        Vacancy v = hhLinked();
        v.setTitle("Разработчик <script>alert(1)</script>");
        v.setCompany("Рога & Копыта");
        String post = VacancyPostFormatter.publicPost(v);
        assertTrue(post.contains("&lt;script&gt;"), post);
        assertTrue(post.contains("Рога &amp; Копыта"), post);
    }

    @Test
    void blankUrlAndNoContact_producesNoApplyLineRatherThanDanglingMarker() {
        Vacancy v = telegramSelfLinked("Описание без контактов");
        v.setUrl("");
        assertFalse(VacancyPostFormatter.publicPost(v).contains("👉"));
        assertFalse(VacancyPostFormatter.reportEntry(v).contains("🔗"));
    }

    @Test
    void selfLinkUrlAndNoContact_alsoProducesNoApplyLine_notTheDeadSelfLink() {
        // Found live: 65 of 359 sent Telegram-sourced posts had this exact shape (a
        // t.me self-link url, description with no extractable contact — e.g. "Исполнитель
        // найден в этом канале"). Unlike the blank-url case above, a non-blank self-link
        // url fell through past the contact check to the plain-url branch, printing
        // "Откликнуться" pointing at another channel's post — precisely the "links to
        // other channels" the self-link check exists to prevent in the first place.
        Vacancy v = telegramSelfLinked("Исполнитель найден в этом канале");
        String post = VacancyPostFormatter.publicPost(v);
        assertFalse(post.contains("t.me/freelancce"), post);
        assertFalse(post.contains("👉"), post);
        assertFalse(VacancyPostFormatter.reportEntry(v).contains("🔗"));
    }

    @Test
    void personalUsernameContact_alsoWrappedAsAnchor_notRawTMeLink() {
        Vacancy v = telegramSelfLinked("Для связи пишите: @some_recruiter");
        String post = VacancyPostFormatter.publicPost(v);
        assertTrue(post.contains("💬 <a href=\"https://t.me/some_recruiter\">Откликнуться</a>"), post);
    }

    @Test
    void overlongTitleTruncated() {
        Vacancy v = hhLinked();
        v.setTitle("Оператор ".repeat(40));
        assertTrue(VacancyPostFormatter.publicPost(v).contains("…"));
    }

    // ── мусор от модели и пост без отклика ──

    @Test
    void publicPost_dropsGarbledAiLines_keepsTheRest() {
        Vacancy v = hhLinked();
        v.setAiReason("анализ и数字-управление");
        v.setNoveltyColor("yellow");
        v.setNoveltyNote("Rutинные задачи");

        String post = VacancyPostFormatter.publicPost(v);

        assertFalse(post.contains("💡"), post);
        assertFalse(post.contains("🟡"), post);
        assertTrue(post.contains("Менеджер по закупкам"), post);
        assertTrue(post.contains("Откликнуться"), post);
    }

    @Test
    void hasApplyLine_selfLinkWithoutContact_isFalse() {
        // Пост 1320, 26.09.2026: Telegram-вакансия без ссылки и без почты ушла в канал
        assertFalse(VacancyPostFormatter.hasApplyLine(telegramSelfLinked("Ищем motion-дизайнера, пишите.")));
        assertTrue(VacancyPostFormatter.hasApplyLine(telegramSelfLinked("Отклик: hr@studio.ru")));
        assertTrue(VacancyPostFormatter.hasApplyLine(hhLinked()));
    }

    // ═══════ добавлено 19.12.2026 по итогам аудита ленты ═══════

    @Test
    void publicPost_personalEmployer_shownAsPrivateEmployerNotFio() {
        // 170 из 605 опубликованных карточек называли работодателем ФИО («Серебрякова Лариса
        // Сергеевна») — это контактное лицо из hh, а не компания: в ленте выглядит как скам,
        // а статьи тот же случай уже называют «частный работодатель».
        Vacancy v = hhLinked();
        v.setCompany("Серебрякова Лариса Сергеевна");
        String post = VacancyPostFormatter.publicPost(v);
        assertTrue(post.contains("частный работодатель"), post);
        assertFalse(post.contains("Серебрякова"), post);

        v.setCompany("Морковин Д. И.");
        assertTrue(VacancyPostFormatter.publicPost(v).contains("частный работодатель"), VacancyPostFormatter.publicPost(v));

        v.setCompany("Голасо - детский футбольный клуб");
        assertTrue(VacancyPostFormatter.publicPost(v).contains("Голасо"), VacancyPostFormatter.publicPost(v));
    }

    @Test
    void publicPost_noveltyRestatingTitle_dropsTheLine() {
        // «🟡 Стандартная бухгалтерия» под заголовком «Бухгалтер по расчёту заработной платы»:
        // цвет уже говорит «обычная», строка только множит одинаковые блоки (315 из 604 карточек)
        Vacancy v = hhLinked();
        v.setTitle("Бухгалтер по расчёту заработной платы");
        v.setNoveltyColor("yellow");
        v.setNoveltyNote("стандартная бухгалтерия");
        assertFalse(VacancyPostFormatter.publicPost(v).contains("🟡"), VacancyPostFormatter.publicPost(v));

        v.setNoveltyNote("работа с маркированными товарами");
        assertTrue(VacancyPostFormatter.publicPost(v).contains("🟡 Работа с маркированными товарами"),
            VacancyPostFormatter.publicPost(v));
    }

    @Test
    void publicPost_englishWordFromDescription_survives() {
        Vacancy v = hhLinked();
        v.setDescription("Ведение клиентов в amoCRM, отчётность в Excel");
        v.setAiReason("вести клиентов в amoCRM");
        assertTrue(VacancyPostFormatter.publicPost(v).contains("вести клиентов в amoCRM"),
            VacancyPostFormatter.publicPost(v));
    }

    @Test
    void publicPost_inventedEnglishWord_dropsReasonLine() {
        Vacancy v = hhLinked();
        v.setDescription("Отклик: hr@kursova.ru");
        v.setAiReason("analyze suppliers and salary growth");
        assertFalse(VacancyPostFormatter.publicPost(v).contains("💡"), VacancyPostFormatter.publicPost(v));
    }

    @Test
    void publicPost_hhUrl_isCleanedOfRegionAndTrackingParam() {
        // Ссылки в канале были живые: https://ufa.hh.ru/vacancy/140520678?hhtmFrom=vacancy_search_list
        Vacancy v = hhLinked();
        v.setUrl("https://ufa.hh.ru/vacancy/140520678?hhtmFrom=vacancy_search_list");

        String post = VacancyPostFormatter.publicPost(v);
        assertTrue(post.contains("href=\"https://hh.ru/vacancy/140520678\""), post);
        assertFalse(post.contains("hhtmFrom"), post);
        assertFalse(post.contains("ufa."), post);
    }

    @Test
    void reportEntry_rejectedReason_hasNoEmptyMarkerLine() {
        // В личном дайджесте при отбракованном reason оставалась строка «💡» без текста
        Vacancy v = hhLinked();
        v.setAiReason("анализ и数字-управление");
        assertFalse(VacancyPostFormatter.reportEntry(v).contains("💡"), VacancyPostFormatter.reportEntry(v));
    }

    // ═══════ добавлено 21.12.2026: короткие значимые слова и ФИО из 4 слов ═══════

    private Vacancy withNote(String title, String note) {
        Vacancy v = hhLinked();
        v.setTitle(title);
        v.setNoveltyColor("yellow");
        v.setNoveltyNote(note);
        return v;
    }

    @Test
    void noveltyNote_shortMeaningfulTokens_areContent() {
        // Порог «длина ≥ 4» выбрасывал ИИ/1С/CRM: строка «работа с ИИ» под заголовком без ИИ
        // терялась целиком (проверено на живых карточках 21.12.2026).
        assertEquals("работа с ИИ",
            VacancyPostFormatter.noveltyNote(withNote("Графический дизайнер промокампаний", "работа с ИИ")));
        assertEquals("работа с 1С и CRM",
            VacancyPostFormatter.noveltyNote(withNote("Менеджер по закупкам", "работа с 1С и CRM")));
        assertEquals("работа с ИИ и графикой",
            VacancyPostFormatter.noveltyNote(withNote("Графический дизайнер промокампаний для криптобиржи", "работа с ИИ и графикой")));
    }

    @Test
    void noveltyNote_shortTokenMatchesTitleOnlyAsWholeWord() {
        // Подстрокой «ии» находилось внутри «линии» — строка считалась пересказом заголовка
        assertEquals("работа с ИИ",
            VacancyPostFormatter.noveltyNote(withNote("Линии поддержки клиентов", "работа с ИИ")));
        // а настоящее совпадение по-прежнему считается пересказом
        assertEquals("", VacancyPostFormatter.noveltyNote(withNote("Работа с ИИ в дизайне", "работа с ИИ")));
    }

    @Test
    void noveltyNote_abbreviationOfTitleWordIsRestating() {
        // Замер 22.12.2026: целословное сравнение пропускало сокращения — «ассистент ком директора»
        // под заголовком «Ассистент коммерческого директора» это тот же пересказ
        assertEquals("", VacancyPostFormatter.noveltyNote(
            withNote("Ассистент коммерческого директора", "ассистент ком директора")));
        assertEquals("", VacancyPostFormatter.noveltyNote(
            withNote("ИИ-иллюстратор для бренда", "работа с ИИ")));
        // сокращение другой темы остаётся: «smm» не начинается ни с одного слова заголовка
        assertEquals("работа smm в бьюти-нише",
            VacancyPostFormatter.noveltyNote(withNote("Контент-менеджер в бьюти-нише", "работа smm в бьюти-нише")));
    }

    @Test
    void noveltyNote_fillerStillDropped() {
        assertEquals("", VacancyPostFormatter.noveltyNote(withNote("SMM-специалист", "стандартная SMM-работа")));
        assertEquals("", VacancyPostFormatter.noveltyNote(withNote("Бухгалтер", "стандартная офисная работа")));
        assertEquals("", VacancyPostFormatter.noveltyNote(withNote("Монтажёр Reels", "стандартная монтажная рутина")));
        // содержательное остаётся
        assertEquals("ведение календаря и переписки",
            VacancyPostFormatter.noveltyNote(withNote("Ассистент руководителя", "ведение календаря и переписки")));
    }

    @Test
    void companyName_fourWordPersonalName_withPatronymicSuffix() {
        // Живой пост VK 3142: «Абдуллаев Фархад Вагиф Оглы» — правило на три слова его пропускало
        Vacancy v = hhLinked();
        v.setCompany("Абдуллаев Фархад Вагиф Оглы");
        assertTrue(VacancyPostFormatter.publicPost(v).contains("частный работодатель"), VacancyPostFormatter.publicPost(v));
        v.setCompany("Иванов Иван Иванович");
        assertTrue(VacancyPostFormatter.publicPost(v).contains("частный работодатель"));
    }

    @Test
    void companyName_multiWordCompanyNames_areNotPersonal() {
        // Живые работодатели из базы: правило «три слова с заглавной» считало их людьми.
        Vacancy v = hhLinked();
        for (String company : new String[]{"Академия Виктора Лапина", "Московская Служба Кадров",
                "Клиника Золотое Правило", "Ювелирная Мастерская Дасаева", "Глобал Эстейт Групп",
                "Реабилитационный Центр Дерево Гинкго", "Голасо детский футбольный клуб",
                "Школа Блокси"}) {
            v.setCompany(company);
            assertTrue(VacancyPostFormatter.publicPost(v).contains(company),
                company + " → " + VacancyPostFormatter.publicPost(v));
        }
    }

    @Test
    void companyName_realPersonalNames_stillRecognized() {
        // Живые ФИО из базы, включая нестандартное отчество («Зайфулин»), вьетнамское имя
        // и инициалы
        Vacancy v = hhLinked();
        for (String fio : new String[]{"Сохин Олег Сергеевич", "Гайбудинов Ренат Зайфулин",
                "Салихов Рестям Самиуллович", "Морковин Д. И.", "Абдуллаев Фархад Вагиф Оглы",
                "Чинь Хоанг Хиеп"}) {
            v.setCompany(fio);
            assertTrue(VacancyPostFormatter.publicPost(v).contains("частный работодатель"), fio);
            assertFalse(VacancyPostFormatter.publicPost(v).contains(fio.split(" ")[0]), fio);
        }
    }

    @Test
    void companyName_embeddedIpFioInParentheses_strippedToBrand() {
        // Живой пост VK 3299 (29.12.2026): «Polza Agency (ИП Ерхов Никита Владимирович)» —
        // isPersonalName ловил только чистое ФИО, встроенное «(ИП ФИО)» утекало в публикацию.
        Vacancy v = hhLinked();
        v.setCompany("Polza Agency (ИП Ерхов Никита Владимирович)");
        String post = VacancyPostFormatter.publicPost(v);
        assertTrue(post.contains("Polza Agency"), post);
        assertFalse(post.contains("Ерхов"), "ФИО ИП не публикуем: " + post);
        v.setCompany("Персонатика (ИП Добрусина Марина Валерьевна)");
        assertTrue(VacancyPostFormatter.publicPost(v).contains("Персонатика"));
        assertFalse(VacancyPostFormatter.publicPost(v).contains("Добрусина"));
    }

    @Test
    void companyName_onlyIpFioInParentheses_fallsBackToPrivate() {
        Vacancy v = hhLinked();
        v.setCompany("(ИП Ерхов Никита Владимирович)");
        assertTrue(VacancyPostFormatter.publicPost(v).contains("частный работодатель"));
    }

    @Test
    void companyName_nonPersonalParentheses_kept() {
        Vacancy v = hhLinked();
        v.setCompany("Ромашка (маркетплейсы)");
        assertTrue(VacancyPostFormatter.publicPost(v).contains("Ромашка (маркетплейсы)"),
            VacancyPostFormatter.publicPost(v));
    }
}
