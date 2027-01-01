package com.hh.gui.util;

import com.hh.gui.model.Vacancy;

import java.util.Map;

/**
 * Renders a vacancy as Telegram-ready HTML, in the two shapes this app sends:
 * a {@link #publicPost} for the public channel and subscriber feed, and a
 * {@link #reportEntry} line-item for the personal digest.
 *
 * The two used to be separate methods in VacancyPipelineService that prepared the
 * same four fields with the same magic limits, and they had already drifted: the
 * fix for the dead "link back to the post you're reading" destination landed only
 * in the public one, leaving the personal report to print a self-link forever. That
 * asymmetry is exactly what a shared field-prep step prevents, so both shapes now
 * derive from the same {@link Fields} and the same {@link #applyLine}.
 */
public final class VacancyPostFormatter {

    private VacancyPostFormatter() {}

    // Title/reason are scraped or AI-generated text with no hard length cap upstream —
    // truncated defensively so one unusually long entry can't alone blow past Telegram's
    // 4096-char message limit, regardless of how entries get grouped into a message.
    private static final int MAX_TITLE_CHARS = 150;
    private static final int MAX_REASON_CHARS = 300;

    // Package-private: VkPostFormatter reuses this too — same colour vocabulary, different
    // destination.
    static final Map<String, String> NOVELTY_EMOJI = Map.of("red", "🔴", "yellow", "🟡", "green", "🟢");

    /** The four fields both shapes need, prepared identically for both.
     *  Package-private: VkPostFormatter reuses this so title/reason truncation and the
     *  "@channel placeholder isn't a real company" fallback never drift between the two
     *  destinations' otherwise-independent renderers. */
    record Fields(String title, String company, String salary, String reason) {}

    static Fields fields(Vacancy v) {
        return new Fields(
            truncate(v.getTitle(), MAX_TITLE_CHARS),
            escapeHtml(companyName(v)),
            SalaryFormatter.forReport(v),
            truncate(AiText.clean(v.getAiReason(), allowedLatin(v)), MAX_REASON_CHARS));
    }

    /** Одинаковая заглушка в TG и VK: по ней форматтеры решают, стоит ли печатать строку. */
    public static final String NO_COMPANY = "компания не указана";

    /**
     * Латинские слова, законные в строках этой вакансии: всё, что модель могла встретить в самом
     * объявлении. Без этого «amoCRM» и «Notion» из описания, попавшие в reason, выглядели бы
     * английским мусором, а выдуманное моделью «salary» — легальным термином.
     */
    static java.util.Set<String> allowedLatin(Vacancy v) {
        String description = v.getDescription();
        // Описание доходит до сотен килобайт; достаточно первых строк — латиница в них и так вся
        String bounded = description == null || description.length() <= 6000
            ? description : description.substring(0, 6000);
        return AiText.latinTokens(v.getTitle(), v.getCompany(), v.getKeySkills(), bounded);
    }

    // A leading "@" means employer() (see TelegramPostParser) never found a real
    // employer and fell back to the source channel's own handle — verified live
    // that showing that handle as the "company" reads as a bug to a reader (an
    // @-handle isn't something you can apply to), so it's treated the same as no
    // company at all rather than printed as if it meant something.
    public static boolean hasRealCompany(Vacancy v) {
        String company = v.getCompany();
        return company != null && !company.isEmpty() && !company.startsWith("@");
    }

    /**
     * Работодатель как его видит читатель: настоящее название, «частный работодатель» вместо
     * ФИО или заглушка.
     *
     * ФИО (170 из 605 опубликованных карточек: «Серебрякова Лариса Сергеевна», «Морковин Дмитрий
     * Иванович») — это contact person из hh, а не компания: в ленте это выглядит как скам, а
     * публикации личных данных у нас нет. Статьи тот же случай уже называют «частный работодатель»
     * — теперь и карточки.
     */
    public static String companyName(Vacancy v) {
        if (!hasRealCompany(v)) return NO_COMPANY;
        String company = withoutPersonalData(v.getCompany().trim());
        // Пусто после среза = название состояло только из персональных скобок «(ИП ФИО)» —
        // это частный работодатель, а не «компания не указана».
        if (company.isEmpty()) return "частный работодатель";
        return isPersonalName(company) ? "частный работодатель" : company;
    }

    /**
     * Убирает скобки с персональными данными, оставляя бренд: «Polza Agency (ИП Ерхов Никита
     * Владимирович)» → «Polza Agency». isPersonalName ловит только чистое ФИО, а встроенное
     * «(ИП ФИО)» проскальзывало в публикацию (живой пост VK 3299, 29.12.2026; 3 из 182 карточек).
     * Скобка снимается, если внутри «ИП» или ФИО; прочие скобки («(маркетплейсы)») остаются.
     */
    static String withoutPersonalData(String company) {
        java.util.regex.Matcher m = java.util.regex.Pattern.compile("\\(([^)]*)\\)").matcher(company);
        StringBuilder sb = new StringBuilder();
        int last = 0;
        while (m.find()) {
            String inner = m.group(1).trim();
            boolean personal = inner.toUpperCase(java.util.Locale.ROOT).contains("ИП") || isPersonalName(inner);
            if (personal) {
                sb.append(company, last, m.start());
                last = m.end();
            }
        }
        sb.append(company.substring(last));
        return sb.toString().replaceAll("\\s{2,}", " ").trim();
    }

    /** «Фамилия Имя Отчество» или «Фамилия И. О.» — типовой вид ИП и самозанятых в hh. */
    static boolean isPersonalName(String company) {
        String[] words = company.split(" ");
        // Отчество в конце — самый сильный признак человека, он перевешивает организационные
        // слова в начале: «Компанеец Виктория Александровна» — ФИО (фамилия начинается на
        // «компан»), а «Арбитражный Управляющий Лаптова Ирина Сергеевна» — частная практика.
        if (endsWithPatronymic(words)) return true;
        // Организационные слова вычёркивают название из ФИО: в базе «Академия Виктора Лапина»,
        // «Московская Служба Кадров», «Клиника Золотое Правило», «Ювелирная Мастерская Дасаева» —
        // три слова с заглавных, но это компании, а не люди.
        for (String w : words) {
            String lower = w.toLowerCase(java.util.Locale.ROOT);
            for (String stem : ORGANIZATION_STEMS) {
                if (lower.startsWith(stem)) return false;
            }
        }
        if (company.matches("(?u)[А-ЯЁ][а-яё]+(?: [А-ЯЁ][а-яё]+){2}")) return true;
        if (company.matches("(?u)[А-ЯЁ][а-яё]+(?: [А-ЯЁ]\\.){2}")) return true;
        // Четыре и более слов без отчества в конце — только с родовым окончанием:
        // «Абдуллаев Фархад Вагиф Оглы» (живой пост VK 3142).
        if (words.length < 4) return false;
        for (String w : words) {
            if (!w.matches("(?u)[А-ЯЁ][а-яё]+")) return false;
        }
        String last = words[words.length - 1].toLowerCase(java.util.Locale.ROOT);
        for (String suffix : LINEAGE_SUFFIXES) {
            if (last.endsWith(suffix)) return true;
        }
        return false;
    }

    /** Последнее слово — отчество («Сергеевич», «Владимировна»). */
    private static boolean endsWithPatronymic(String[] words) {
        if (words.length < 3) return false;
        String last = words[words.length - 1].toLowerCase(java.util.Locale.ROOT);
        if (!last.matches("(?u)[а-яё]+")) return false;
        for (String suffix : PATRONYMIC_SUFFIXES) {
            if (last.endsWith(suffix) && last.length() - suffix.length() >= 3) return true;
        }
        return false;
    }

    /** Отчества: «Сергеевич», «Владимировна», «Ильинична». */
    private static final String[] PATRONYMIC_SUFFIXES = {
        "ович", "евич", "ич", "овна", "евна", "ична", "вна"};

    /** Родовые окончания нерусских отчеств/имён: «Оглы», «Кызы», «улы». */
    private static final String[] LINEAGE_SUFFIXES = {"оглы", "огли", "кызы", "улы", "ули"};

    /** Слова-признаки организации: с ними название не может быть ФИО. */
    private static final String[] ORGANIZATION_STEMS = {
        "компан", "академ", "клиник", "служб", "центр", "студ", "бюро", "агентств", "групп",
        "холдинг", "школ", "университет", "институт", "фонд", "клуб", "сообществ", "сеть",
        "торгов", "образовательн", "услуг", "аутсорс", "консалтинг", "рекрут", "кадр",
        "логист", "медиа", "техно", "трейд", "инвест", "строй", "дизайн", "маркетинг",
        "производствен", "научн", "медицинск", "юридическ", "бухгалтер", "правил", "улыбк",
        // добавлено по проверке на всех 798 живых названиях работодателей (21.12.2026):
        // «Московские Системы Безопасности», «Агрохолдинг Белая Дача», «Туроператор Невские Сезоны»,
        // «Реабилитационный Центр Дерево Гинкго», «Первая Экспертная Бухгалтерия»
        "мастерск", "ювелирн", "ателье", "салон", "лавка", "магазин", "ресторан", "кафе",
        "аптеч", "ломбард", "страхов", "банк", "биржа", "кооператив", "товарищ", "предприят",
        "организ", "учрежден", "управлен", "реабилитац", "здрав", "лаборатор", "администрац",
        "систем", "безопасн", "агро", "туроператор", "турагентств", "неруд"};

    /**
     * Строка «почему интересно» в печатном виде или «» — если она ничего не добавляет.
     *
     * Половина опубликованных карточек (315 из 604) несёт «Стандартная … работа», «Стандартная
     * бухгалтерия», «Стандартная офисная работа»: цвет-эмодзи 🟡 уже говорит «обычная работа», а
     * остальное — пересказ заголовка. Сплошные одинаковые блоки лента считает «повторяющимся
     * форматом» (см. javadoc VkPostFormatter), и та же претензия была к TG-ленте.
     */
    public static String noveltyNote(Vacancy v) {
        String note = AiText.clean(v.getNoveltyNote(), allowedLatin(v));
        if (note == null || note.isBlank()) return "";
        String title = v.getTitle() == null ? "" : v.getTitle().toLowerCase(java.util.Locale.ROOT);
        String[] titleWords = title.split("[^\\p{L}\\p{N}]+");
        // Цифры в токене сохраняем: «1С» — содержательное слово, а не мусор
        for (String word : note.toLowerCase(java.util.Locale.ROOT).split("[^\\p{L}\\p{N}]+")) {
            if (word.isEmpty() || SHORT_STOPWORDS.contains(word)) continue;
            if (isFiller(word)) continue;
            if (saidInTitle(title, titleWords, word)) continue;
            return note.trim();                          // нашлось содержательное слово
        }
        return "";
    }

    /**
     * Короткие служебные слова. Раньше вместо этого списка стоял порог «длина ≥ 4», и он
     * выбрасывал содержательные короткие токены: «работа с ИИ» и «работа с 1С и CRM» под
     * заголовками без ИИ/1С/CRM теряли строку целиком (проверено 21.12.2026 на живых карточках).
     */
    private static final java.util.Set<String> SHORT_STOPWORDS = java.util.Set.of(
        "и", "а", "но", "или", "же", "бы", "то", "не", "ни", "в", "во", "с", "со", "по", "на",
        "за", "из", "у", "о", "об", "от", "до", "для", "без", "под", "над", "при", "про",
        "как", "так", "что", "это", "через", "между", "только", "очень");

    /**
     * Слово уже названо в заголовке.
     *
     * Длинное сравниваем по корню (окончания всё равно разные: «бухгалтер» — «бухгалтерия»).
     * Короткое — только по началу слова в заголовке: подстрокой «ии» попадало внутрь «линии»
     * и содержательная строка считается пересказом, а целословное сравнение, наоборот,
     * пропускало сокращения — «ассистент ком директора» под заголовком «Ассистент
     * коммерческого директора» это тот же пересказ (замер 22.12.2026).
     */
    private static boolean saidInTitle(String title, String[] titleWords, String word) {
        if (word.length() >= 5) return title.contains(stem(word));
        for (String tw : titleWords) {
            if (tw.startsWith(word)) return true;
        }
        return false;
    }

    /** Слова, которые не несут информации о работе, а только называют её «обычной». */
    private static final String[] FILLER_STEMS = {
        "стандарт", "обычн", "типичн", "рутин", "работа", "занят", "функци", "процесс",
        "офисн", "организационн", "задач", "прост"};

    private static boolean isFiller(String word) {
        for (String stem : FILLER_STEMS) if (word.startsWith(stem)) return true;
        return false;
    }

    /** Грубый корень: первые 5 букв — «бухгалтер» и «бухгалтерия» сводятся к одному. */
    private static String stem(String word) {
        return word.length() <= 5 ? word : word.substring(0, 5);
    }

    /** Public channel / subscriber post: no internal scoring, just what a reader needs. */
    public static String publicPost(Vacancy v) {
        Fields f = fields(v);
        StringBuilder sb = new StringBuilder();
        sb.append(String.format("📌 <b>%s</b>\n", escapeHtml(f.title())));
        sb.append(String.format("🏢 %s · 💰 %s\n", f.company(), f.salary()));
        if (f.reason() != null && !f.reason().isBlank()) {
            sb.append(String.format("💡 %s\n", escapeHtml(f.reason())));
        }
        String noveltyEmoji = v.getNoveltyColor() != null ? NOVELTY_EMOJI.get(v.getNoveltyColor()) : null;
        String noveltyNote = noveltyNote(v);
        if (noveltyEmoji != null && !noveltyNote.isEmpty()) {
            sb.append(String.format("%s %s\n", noveltyEmoji, escapeHtml(capitalize(noveltyNote))));
        }
        sb.append(applyLine(v, "👉", ""));
        return sb.toString();
    }

    /** One entry of the personal digest: carries the AI score, which public posts never expose. */
    public static String reportEntry(Vacancy v) {
        Fields f = fields(v);
        int score = v.getAiScore() != null ? v.getAiScore() : 0;
        String emoji = score >= 80 ? "🟢" : score >= 60 ? "🟡" : "🟠";

        StringBuilder sb = new StringBuilder();
        sb.append(String.format("%s <b>[%d%%]</b> %s\n", emoji, score, escapeHtml(f.title())));
        sb.append(String.format("   🏢 %s | 💰 %s\n", f.company(), f.salary()));
        // Пустая строка с маркером: reason мог быть отбракован AiText (null), а publicPost такую
        // строку и не печатает — в личном дайджесте оставалось «💡» на отдельной строке.
        if (f.reason() != null && !f.reason().isBlank()) {
            sb.append(String.format("   💡 %s\n", escapeHtml(f.reason())));
        }
        sb.append(applyLine(v, "🔗", "   "));
        sb.append("\n");
        return sb.toString();
    }

    /**
     * The "where to apply" line. When the stored url is nothing but a link to the
     * Telegram post itself — a dead end, since the reader is already looking at that
     * post — falls back to an email/phone/personal contact pulled out of the description
     * (see TelegramPostParser.contact). Path A and externally-linked posts keep their
     * real destination and never reach the fallback.
     *
     * @param urlEmoji marker used when the destination is a plain URL; a contact brings its own.
     * @param indent   leading whitespace, since the personal digest indents its detail lines.
     */
    /** Есть ли читателю канала куда откликнуться — ссылка или контакт, а не ссылка на сам пост. */
    public static boolean hasApplyLine(Vacancy v) {
        return !applyLine(v, "", "").isEmpty();
    }

    private static String applyLine(Vacancy v, String urlEmoji, String indent) {
        String url = v.getUrl();
        if (TelegramPostParser.isDeadEndLink(url)) {
            TelegramPostParser.Contact contact = TelegramPostParser.contact(v.getDescription());
            if (contact != null) {
                // A t.me link (💬) is a raw URL exactly like the plain case below —
                // wrap it the same way. Email/phone (📧/📞) are already short and
                // self-explanatory, and Telegram auto-linkifies them from plain text
                // on its own, so those are left as-is.
                String shown = "💬".equals(contact.emoji())
                    ? String.format("<a href=\"%s\">Откликнуться</a>", escapeHtml(contact.display()))
                    : contact.display();
                return String.format("%s%s %s\n", indent, contact.emoji(), shown);
            }
            // Self-link with no extractable contact either — found live (18% of sent
            // Telegram-sourced posts): falling through below would print the exact
            // dead self-link this check exists to avoid, right back as "Откликнуться".
            // Genuinely nothing worth pointing the reader to, same as a blank url.
            return "";
        }
        if (url == null || url.isBlank()) return "";
        // Ссылка canonical (тот же cleanUrl, что в ВК): в TG-канале живые посты вели на
        // «https://ufa.hh.ru/vacancy/140520678?hhtmFrom=vacancy_search_list» — региональная
        // поддоменка и внутренний параметр выдачи hh в публичном посте не нужны.
        url = cleanUrl(url);
        // Verified live (kadrout.ru): percent-encoded Cyrillic slugs push some URLs past
        // 300 characters — printed as plain text, that's a wall of "%D0%9A..." inline
        // instead of a clean line. HTML parse_mode is already in use for this message
        // (see TelegramNotifier), so the ugly part becomes the anchor's href instead of
        // the visible text.
        return String.format("%s%s <a href=\"%s\">Откликнуться</a>\n", indent, urlEmoji, escapeHtml(url));
    }

    /**
     * Ссылка на вакансию hh без трекинга выдачи (?hhtmFrom=…) и без региональной поддоменки:
     * короче и не выдаёт, откуда пришли. Общая для TG и VK — раньше была только в VK-форматере,
     * и канал показывал «https://ufa.hh.ru/vacancy/140520678?hhtmFrom=vacancy_search_list».
     */
    public static String cleanUrl(String url) {
        if (url == null) return null;
        java.util.regex.Matcher m = HH_VACANCY.matcher(url);
        return m.find() ? "https://hh.ru/vacancy/" + m.group(1) : url;
    }

    private static final java.util.regex.Pattern HH_VACANCY =
        java.util.regex.Pattern.compile("^https?://(?:[\\w-]+\\.)?hh\\.ru/vacancy/(\\d+)", java.util.regex.Pattern.CASE_INSENSITIVE);

    public static String truncate(String s, int maxChars) {
        if (s == null) return "";
        return s.length() > maxChars ? s.substring(0, maxChars) + "…" : s;
    }

    public static String escapeHtml(String text) {
        if (text == null) return "";
        return text.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;").replace("\"", "&quot;");
    }

    static String capitalize(String s) {
        if (s == null || s.isEmpty()) return s;
        return Character.toUpperCase(s.charAt(0)) + s.substring(1);
    }
}
