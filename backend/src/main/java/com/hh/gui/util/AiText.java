package com.hh.gui.util;

import java.util.ArrayList;
import java.util.Collection;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Проверка коротких текстов от бесплатных моделей перед публикацией. Живые случаи 25–27.09.2026
 * (dots-3-note-preview) ушли в канал как есть: «Rutинные задачи», «Аналитика и数字-управление»,
 * «свободa» с латинской a. Похожие латинские буквы внутри русского слова чиним, а текст с
 * иероглифами или словом из двух алфавитов, которое не чинится, выбрасываем целиком —
 * строка 💡/🟢 необязательная, пост без неё лучше поста с мусором.
 *
 * <p>Английские слова этой проверкой не ловились: «employer»/«positions»/«little» — не смесь
 * алфавитов в одном слове, поэтому в постах 2742 (23.11) и 2673 (19.11) на стене ВК остались
 * «Some positions offer a fixed remote salary of 80 000 rubles…», «выбрать employer из разных
 * регионов» и «хотим Someone, who will do everything», а в 1849 — «Много обращений, little
 * technical». Отсюда вторая проверка: латинские слова вне белого списка. Список передаёт
 * вызывающий код ({@link #clean(String, Collection)}) — названия компаний и инструментов из
 * фактов и из самой вакансии легальны, а придуманное моделью английское слово нет.
 */
public final class AiText {

    private AiText() {}

    // Латиница, которая выглядит как кириллица, — модель путает их внутри слова.
    private static final Map<Character, Character> HOMOGLYPHS = Map.ofEntries(
        Map.entry('a', 'а'), Map.entry('e', 'е'), Map.entry('o', 'о'), Map.entry('p', 'р'),
        Map.entry('c', 'с'), Map.entry('x', 'х'), Map.entry('y', 'у'), Map.entry('k', 'к'),
        Map.entry('A', 'А'), Map.entry('E', 'Е'), Map.entry('O', 'О'), Map.entry('P', 'Р'),
        Map.entry('C', 'С'), Map.entry('X', 'Х'), Map.entry('H', 'Н'), Map.entry('K', 'К'),
        Map.entry('M', 'М'), Map.entry('T', 'Т'), Map.entry('B', 'В'));

    /** Иероглифы и хангыль: в русскоязычном тексте про вакансии их не бывает вовсе. */
    private static final Pattern CJK = Pattern.compile("[\\p{IsHan}\\p{IsHiragana}\\p{IsKatakana}\\p{IsHangul}]");
    /** Сплошная последовательность букв — «IT-компания» и «SEO/ASO» дают по два отдельных слова. */
    private static final Pattern WORD = Pattern.compile("\\p{L}+");
    private static final Pattern CYRILLIC = Pattern.compile("\\p{IsCyrillic}");
    private static final Pattern LATIN = Pattern.compile("\\p{IsLatin}");

    /** Текст, пригодный к публикации, или null, если он испорчен. Пустой вход возвращается как есть. */
    public static String clean(String text) {
        return clean(text, Set.of());
    }

    /**
     * @param allowed латинские слова, которые в этом тексте законны: названия компаний, сервисов и
     *                инструментов из фактов (для статей) или из полей вакансии (для строк 💡/🟡).
     *                Без них проверка отбраковывала бы «Garden Hotel & Spa» и «Bitrix24» наравне с
     *                выдуманным «salary».
     */
    public static String clean(String text, Collection<String> allowed) {
        if (text == null || text.isBlank()) return text;
        if (CJK.matcher(text).find()) return null;
        StringBuilder out = new StringBuilder(text.length());
        Matcher m = WORD.matcher(text);
        int last = 0;
        while (m.find()) {
            out.append(text, last, m.start());
            String word = m.group();
            if (isMixed(word)) {
                word = fixHomoglyphs(word);
                if (isMixed(word)) return null;
            }
            out.append(word);
            last = m.end();
        }
        String cleaned = out.append(text.substring(last)).toString();
        return hasLatinLeak(cleaned, allowed) ? null : cleaned;
    }

    /**
     * Латинские слова, законные в русском тексте о нерыночной удалёнке сами по себе: профессии,
     * метрики, сервисы, площадки. Модель пишет по-английски обычно не их, а связные слова фразы
     * («offer», «salary», «who will») — они и должны отбраковываться.
     */
    private static final Set<String> DOMAIN_WORDS = Set.of(
        // профессии, метрики и процессы — пишутся латиницей и в русских постах
        "it", "hr", "pr", "seo", "smm", "ppc", "ugc", "crm", "erp", "bpm", "ai", "ml", "iot", "qa",
        "ux", "ui", "kpi", "okr", "ctr", "roi", "arpu", "sql", "html", "css", "js", "php", "api",
        "scrum", "kanban", "sprint", "freelance", "e-commerce", "ecommerce", "digital",
        "reel", "reels", "stories",
        // «hh.ru» в тексте статей обязателен (закрытые вакансии, источники), иначе проверка
        // отбраковывала бы почти каждую статью на служебном домене
        "hh", "ru",
        // инструменты и площадки, которые встретишь в описании любой удалённой вакансии
        "figma", "notion", "trello", "jira", "confluence", "asana", "miro", "calendly", "photoshop",
        "illustrator", "premiere", "canva", "excel", "powerpoint", "mysql", "postgres",
        "linux", "windows", "macos", "android", "iphone", "pdf", "docx", "xlsx", "csv", "sms",
        "google", "telegram", "whatsapp", "viber", "skype", "zoom", "discord", "youtube", "tiktok",
        "instagram", "pinterest", "behance", "dribbble", "ozon", "wildberries", "avito", "yandex",
        "aliexpress", "amazon", "shopify", "wordpress",
        // бренды, которые пишутся с маленькой буквы и без них ломались бы посты о поддержка/продажах
        "amocrm", "bitrix", "bitrix24", "tilda", "taplink");

    /**
     * Беглый латинский токен вместе с приклеенным дефисом русским словом: «digital-агентство»,
     * «fashion-бренд» — так в русском тексте пишут заимствованное определение, а не английскую
     * фразу. Без этого правила половина постов об SMM не проходила бы проверку.
     */
    private static final Pattern LATIN_RUN = Pattern.compile("[A-Za-z][A-Za-z'’]*(?:-\\p{L}+)*");

    /** Есть ли в тексте латинские слова, которым не место в русском посте. */
    static boolean hasLatinLeak(String text, Collection<String> allowed) {
        return !latinLeaks(text, allowed).isEmpty();
    }

    /**
     * Латинские слова, из-за которых текст не пройдёт проверку (пусто = текст годен).
     *
     * Нужно для логов: `clean()` возвращает null без причины, и по записи «модель вернула
     * испорченный текст» нельзя было понять, что именно отбраковать — английский мусор
     * (его надо ловить) или законное слово, которого не хватает в белом списке (его надо
     * туда добавить). Живой случай 22.12.2026: статья id62 отбраковывалась трижды подряд и
     * прошла с четвёртой попытки, а чем именно — в журнале видно не было.
     */
    public static List<String> latinLeaks(String text, Collection<String> allowed) {
        if (text == null || text.isBlank()) return List.of();
        Set<String> known = new HashSet<>(allowed.size() + 8);
        for (String s : allowed) known.add(s.toLowerCase(java.util.Locale.ROOT));
        List<String> lowercase = new ArrayList<>();
        List<String> capitalized = new ArrayList<>();
        Matcher m = LATIN_RUN.matcher(text);
        while (m.find()) {
            String token = m.group();
            if (token.indexOf('-') >= 0 && hasCyrillic(token)) continue;   // «beauty-студия»
            if (token.length() < 2) continue;                              // «A/B-тесты»
            String lower = token.toLowerCase(java.util.Locale.ROOT);
            if (DOMAIN_WORDS.contains(lower) || known.contains(lower)) continue;
            if (isAllCaps(token)) continue;                                 // «MAX», «WB», «SEO»
            if (!Character.isUpperCase(token.charAt(0))) lowercase.add(token);
            else capitalized.add(token);
        }
        // То же решение, что и раньше: строчное неизвестное слово — мусор; неизвестных слов
        // с заглавной три и больше — это английская фраза, а не название.
        if (!lowercase.isEmpty()) return cap(lowercase);
        if (capitalized.size() >= 3) return cap(capitalized);
        return List.of();
    }

    /** В лог достаточно нескольких слов, иначе строка разрастётся на весь текст. */
    private static List<String> cap(List<String> tokens) {
        return tokens.size() <= 6 ? tokens : tokens.subList(0, 6);
    }

    /**
     * Почему текст не годен: человекочитаемая причина для журнала, null — годен.
     * Проверяет то же, что {@link #clean(String, Collection)}, в том же порядке.
     */
    public static String defect(String text, Collection<String> allowed) {
        if (text == null || text.isBlank()) return null;
        if (CJK.matcher(text).find()) return "иероглифы";
        Matcher w = WORD.matcher(text);
        while (w.find()) {
            String word = w.group();
            if (isMixed(word) && isMixed(fixHomoglyphs(word))) return "смешанные алфавиты в слове «" + word + "»";
        }
        List<String> leaks = latinLeaks(text, allowed);
        return leaks.isEmpty() ? null : "латиница вне белого списка: " + leaks;
    }

    private static boolean hasCyrillic(String s) {
        return CYRILLIC.matcher(s).find();
    }

    private static boolean isAllCaps(String token) {
        for (int i = 0; i < token.length(); i++) {
            char ch = token.charAt(i);
            if (Character.isLetter(ch) && !Character.isUpperCase(ch)) return false;
        }
        return true;
    }

    /** Латинские слова из исходника — в белый список для {@link #clean(String, Collection)}. */
    public static Set<String> latinTokens(String... sources) {
        Set<String> out = new HashSet<>();
        for (String src : sources) {
            if (src == null) continue;
            Matcher m = LATIN_RUN.matcher(src);
            while (m.find()) {
                String token = m.group();
                if (token.indexOf('-') >= 0) {
                    // «fashion-бренд» → берём только латинскую часть: в тексте она может встречаться и одна
                    token = token.substring(0, token.indexOf('-'));
                }
                if (token.length() >= 2) out.add(token.toLowerCase(java.util.Locale.ROOT));
            }
        }
        return out;
    }

    private static boolean isMixed(String word) {
        return CYRILLIC.matcher(word).find() && LATIN.matcher(word).find();
    }

    private static String fixHomoglyphs(String word) {
        return foldToCyrillic(word);
    }

    /** Обратное направление: кириллические двойники — в латиницу (у→y, е→e, о→o, ...).
     *  Нужно enum-полям ответа модели (verdict/noveltyColor), чьи допустимые значения
     *  латинские: «yеs» с кириллической «е» чинится только так. */
    private static final Map<Character, Character> CYRILLIC_TO_LATIN = Map.ofEntries(
        Map.entry('а', 'a'), Map.entry('е', 'e'), Map.entry('о', 'o'), Map.entry('р', 'p'),
        Map.entry('с', 'c'), Map.entry('х', 'x'), Map.entry('у', 'y'), Map.entry('к', 'k'));

    /** Все латинские двойники — в кириллицу. Публично: нормализация verdict/noveltyColor в
     *  VacancyAiAnalyzer прогоняет значение через это и таблицу синонимов («да»→yes), а у
     *  синонимов ключи кириллические. */
    public static String foldToCyrillic(String s) {
        StringBuilder sb = new StringBuilder(s.length());
        for (char ch : s.toCharArray()) sb.append(HOMOGLYPHS.getOrDefault(ch, ch));
        return sb.toString();
    }

    /** Все кириллические двойники — в латиницу (см. CYRILLIC_TO_LATIN). */
    public static String foldToLatin(String s) {
        StringBuilder sb = new StringBuilder(s.length());
        for (char ch : s.toCharArray()) sb.append(CYRILLIC_TO_LATIN.getOrDefault(ch, ch));
        return sb.toString();
    }
}
