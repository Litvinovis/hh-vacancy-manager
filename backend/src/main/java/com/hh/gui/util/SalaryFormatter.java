package com.hh.gui.util;

import com.hh.gui.model.Vacancy;
import com.hh.gui.client.CurrencyRateService;

import java.text.DecimalFormat;
import java.text.DecimalFormatSymbols;
import java.util.Locale;
import java.util.Map;

/** Formats a vacancy's salary range as human-readable Russian text. */
public final class SalaryFormatter {

    private SalaryFormatter() {}

    private static final DecimalFormat THOUSANDS = new DecimalFormat("#,###",
        new DecimalFormatSymbols(Locale.ROOT) {{ setGroupingSeparator(' '); }});

    // Символы, а не «Рублей»/«Долларов» с большой буквы посреди фразы: «от 60 000 до 80 000 ₽»
    // читается как принято в объявлениях и короче в посте, карточке и промпте.
    private static final Map<String, String> CURRENCY_NAMES = Map.of(
        "RUR", "₽", "RUB", "₽", "USD", "$", "EUR", "€", "KZT", "₸", "BYN", "бел. руб.");

    /** For AI prompts: notes when the salary is gross (pre-tax), since that affects how a floor should be judged. */
    public static String forPrompt(Vacancy v) {
        return forPrompt(v, null);
    }

    /**
     * Same as {@link #forPrompt(Vacancy)}, plus a "(≈ N ₽)" annotation for non-RUB
     * figures when {@code rates} has a rate for the currency — the original figure is
     * never replaced, only annotated, since the CBR feed can lag real market/crypto
     * rates. The model otherwise has to judge a $2000 offer against a rouble salary
     * floor entirely from prompt text, with no arithmetic done for it — this feeds it
     * a real number instead. {@code rates} may be null (no service wired at this call
     * site) or the currency may be missing from the feed — either way, silently falls
     * back to the unconverted figure.
     */
    public static String forPrompt(Vacancy v, CurrencyRateService rates) {
        String range = range(v, rates);
        if (range == null) return "не указана";
        if (v.isSalaryGross()) range += " (до вычета налогов)";
        return range;
    }

    /** For Telegram reports: gross/net distinction isn't worth the space in a compact notification. */
    public static String forReport(Vacancy v) {
        if (isPerUnit(v)) {
            String marker = periodMarker(v);
            // Сумма за час/смену/выпуск без названного периода в пост не идёт: «от 500 ₽»
            // читается как месячная зарплата, а это обман уже с нашей стороны.
            if (marker == null) return "з/п не указана";
            return range(v, null, false) + " " + marker;
        }
        String range = range(v, null, true);
        return range != null ? range : "з/п не указана";
    }

    /** Видно ли в публичном посте конкретную сумму — на это опирается фильтр канала. */
    public static boolean showsSalary(Vacancy v) {
        String text = forReport(v);
        return text != null && !text.contains("не указана");
    }

    /**
     * Рублёвая вилка, ниже которой месячная зарплата не бывает: «от 500 до 2 000 ₽» в посте 3135
     * (ВК, 19.12.2026) — ставка за выпуск ролика, напечатанная как зарплата месяца.
     */
    static final int MONTHLY_FLOOR_RUB = 10_000;

    /**
     * Ставка за единицу работы вместо месячной зарплаты. Единицу ищем в формулировке вида
     * «за выпуск», «за каждый ролик», «в смену», «/час»: объявление обязано назвать период само,
     * иначе цифра в пост не идёт.
     */
    private static final java.util.regex.Pattern PERIOD_UNIT = java.util.regex.Pattern.compile(
        "(?iu)(?:(?:за|в)\\s+(?:кажд(?:ый|ую|ое)?\\s+|\\d+\\s+|одн(?:ый|у|ая)\\s+)?|/\\s*)"
            + "(час|смен\\w*|выпуск\\w*|ролик\\w*|видео|проект\\w*|стать\\w*|текст\\w*|пост\\w*|сторис"
            + "|кадр\\w*|урок\\w*|занят\\w*|заявк\\w*|заказ\\w*|перевод\\w*|монтаж\\w*|съёмк\\w*|съемк\\w*)");

    /** Единица в том виде, в каком её принято писать в объявлении о зарплате. */
    private static String periodLabel(String unit) {
        String u = unit.toLowerCase(java.util.Locale.ROOT);
        if (u.startsWith("час")) return "в час";
        if (u.startsWith("смен")) return "за смену";
        if (u.startsWith("занят")) return "за занятие";
        if (u.startsWith("заявк")) return "за заявку";
        if (u.startsWith("стать")) return "за статью";
        if (u.startsWith("съёмк") || u.startsWith("съемк")) return "за съёмку";
        if (u.startsWith("монтаж")) return "за монтаж";
        return "за " + u;
    }

    private static boolean isPerUnit(Vacancy v) {
        String currency = v.getCurrency();
        boolean rub = currency == null || "RUR".equals(currency) || "RUB".equals(currency);
        long top = Math.max(orZero(v.getSalaryFrom()), orZero(v.getSalaryTo()));
        return rub && top > 0 && top < MONTHLY_FLOOR_RUB;
    }

    private static String periodMarker(Vacancy v) {
        String haystack = (v.getTitle() == null ? "" : v.getTitle()) + " "
            + (v.getDescription() == null ? "" : v.getDescription());
        java.util.regex.Matcher m = PERIOD_UNIT.matcher(haystack);
        return m.find() ? periodLabel(m.group(1)) : null;
    }

    private static long orZero(Integer value) {
        return value == null || value < 0 ? 0 : value;
    }

    public static boolean hasSalary(Vacancy v) {
        return (v.getSalaryFrom() != null && v.getSalaryFrom() > 0) || (v.getSalaryTo() != null && v.getSalaryTo() > 0);
    }

    private static String range(Vacancy v) {
        return range(v, null, false);
    }

    private static String range(Vacancy v, CurrencyRateService rates) {
        return range(v, rates, false);
    }

    /**
     * @param rounded округлить до тысяч вниз — для публичных постов. hh отдаёт вычисленные вилки
     *                («от 92 700 ₽», «до 103 050 ₽» — таких в опубликованных карточках 34): в ленте
     *                это выглядит как выдуманная моделью цифра, а округление вниз не обещает сумму
     *                выше реальной.
     */
    private static String range(Vacancy v, CurrencyRateService rates, boolean rounded) {
        boolean hasFrom = v.getSalaryFrom() != null && v.getSalaryFrom() > 0;
        boolean hasTo = v.getSalaryTo() != null && v.getSalaryTo() > 0;
        if (!hasFrom && !hasTo) return null;
        // Граница «нет» — это null, а не 0: hh и парсер Telegram кладут отсутствующую сторону
        // вилки нулём в 447 + 23 строках базы (salary_to=0 при salary_from>0). Первая версия
        // округления печатала их как «от 50 000 до 0 ₽» (живые посты VK 3142, 3148 от 19.12.2026).
        Integer from = hasFrom ? (rounded ? roundDown(v.getSalaryFrom()) : v.getSalaryFrom()) : null;
        Integer to = hasTo ? (rounded ? roundDown(v.getSalaryTo()) : v.getSalaryTo()) : null;
        StringBuilder sb = new StringBuilder();
        if (from != null && to != null && from.equals(to)) {
            // «от 1 500 до 1 500» — так hh и Telegram-посты передают фиксированную сумму
            sb.append(THOUSANDS.format(from));
        } else {
            if (from != null) sb.append("от ").append(THOUSANDS.format(from));
            if (to != null) sb.append(from != null ? " до " : "до ").append(THOUSANDS.format(to));
        }
        String currency = v.getCurrency();
        if (currency != null && !currency.isBlank()) {
            sb.append(" ").append(CURRENCY_NAMES.getOrDefault(currency, currency));
            appendRubEquivalent(sb, v, rates, currency, hasFrom, hasTo);
        }
        return sb.toString();
    }

    /** Округление вниз до 1000; суммы меньше 10 000 не трогаем (там важна точность ставки). */
    private static Integer roundDown(Integer value) {
        if (value == null || value <= 0 || value < 10_000 || value % 1000 == 0) return value;
        return value / 1000 * 1000;
    }

    private static void appendRubEquivalent(StringBuilder sb, Vacancy v, CurrencyRateService rates,
                                             String currency, boolean hasFrom, boolean hasTo) {
        if (rates == null || "RUR".equals(currency) || "RUB".equals(currency)) return;
        Double rate = rates.rubPerUnit(currency);
        if (rate == null) return;
        sb.append(" (≈ ");
        if (hasFrom) sb.append(THOUSANDS.format(Math.round(v.getSalaryFrom() * rate)));
        if (hasFrom && hasTo) sb.append("–");
        if (hasTo) sb.append(THOUSANDS.format(Math.round(v.getSalaryTo() * rate)));
        sb.append(" ₽)");
    }
}
