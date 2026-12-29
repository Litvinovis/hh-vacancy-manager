package com.hh.gui.content;

import com.hh.gui.ai.VacancyAiAnalyzer;
import com.hh.gui.model.VkArticle;
import com.hh.gui.repository.VacancyRepository;
import com.hh.gui.repository.VkArticleRepository;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

import java.time.Instant;
import java.util.List;
import java.util.Map;

/**
 * Пишет текст статьи по теме из плана. Для тем «на данных» сначала собирает факты из базы
 * (причины fraud-вердиктов, топ профессий, зарплаты, воронка) и отдаёт их модели как
 * материал — иначе она выдумает цифры, а именно реальные цифры и есть наше отличие.
 *
 * Требования к тексту заданы в промпте и повторяют план продвижения: хук первой строкой,
 * живой язык, конкретика, без стен эмодзи и без внешних ссылок, вопрос читателю в конце
 * (повод для комментария) и ровно два хэштега.
 */
@Service
public class ArticleGenerator {

    private static final Logger log = LoggerFactory.getLogger(ArticleGenerator.class);
    private static final int MAX_TOKENS = 1800;
    /**
     * Допустимая длина статьи. Просьба в промпте — 800–1400, границы проверки шире: из 26
     * опубликованных статей 14 попали в 700–1300, 6 в 1301–1800, 4 короче 700 и 2 длиннее 1800
     * (замер 21.12.2026), самая короткая — 593 знака с хэштегами. Отбраковываем только выбросы,
     * иначе модель будет крутиться в повторах.
     */
    static final int MIN_ARTICLE_CHARS = 400;
    static final int MAX_ARTICLE_CHARS = 2000;
    /** Так помечены отказы прескрина (VacancyDiscovery); в статье пометка ни к чему. */
    private static final String PRESCREEN_PREFIX = "Прескрининг: ";

    private final VkArticleRepository articles;
    private final VacancyRepository vacancies;
    private final VacancyAiAnalyzer analyzer;

    /** Positive id сообщества (app.vk.group-id) — для ссылок перелинковки vk.com/club<id>. */
    @org.springframework.beans.factory.annotation.Value("${app.vk.group-id:}")
    private String groupId;

    public ArticleGenerator(VkArticleRepository articles, VacancyRepository vacancies, VacancyAiAnalyzer analyzer) {
        this.articles = articles;
        this.vacancies = vacancies;
        this.analyzer = analyzer;
    }

    /** Сгенерировать тексты для всех запланированных на дату и раньше. Возвращает число готовых. */
    public int generateDue(String upToDate) {
        int done = 0;
        for (VkArticle a : articles.findToGenerate(upToDate)) {
            if (a.isPoll()) {
                // Опросу текст не нужен — вопрос и варианты уже в записи
                a.setStatus("generated");
                a.setGeneratedAt(Instant.now().toString());
                articles.update(a);
                done++;
                continue;
            }
            if (SeoTopics.KIND.equals(a.getKind())) {
                if (generateSeo(a)) done++;
                continue;
            }
            ContentTopics.Topic topic = ContentTopics.byKey(a.getTopicKey());
            if (topic == null) {
                log.warn("Статья id={}: тема «{}» не найдена в каталоге — помечена failed", a.getId(), a.getTopicKey());
                a.setStatus("failed");
                articles.update(a);
                continue;
            }
            String facts = topic.dataBacked() ? facts(topic.key()) : null;
            String text = analyzer.generateText(prompt(topic, facts), MAX_TOKENS);
            if (text == null || text.length() < 200) {
                // Не failed: следующий тик попробует снова, а провал модели на одной статье не
                // должен вычёркивать тему из плана
                log.warn("Статья id={} «{}»: модель не вернула текст, попробуем позже", a.getId(), topic.title());
                giveUpAfterRetries(a, "модель не ответила");
                continue;
            }
            // Та же проверка, что у обзоров: статьи шли в ВК как есть, и «полусRemote», «с periodic
            // выездом» вышли в посте 08.10.2026
            String raw = text;
            java.util.Set<String> allowed = allowedLatin(facts, topic.title(), topic.brief());
            text = com.hh.gui.util.AiText.clean(raw, allowed);
            if (text == null) {
                // Причина в логе обязательна: без неё не отличить английский мусор (его ловить) от
                // законного слова, которого нет в белом списке (его туда добавить). Статья id62
                // 22.12 отбраковывалась трижды подряд, и чем именно — в журнале видно не было.
                String why = com.hh.gui.util.AiText.defect(raw, allowed);
                log.warn("Статья id={} «{}»: модель вернула испорченный текст ({}), попробуем позже",
                    a.getId(), topic.title(), why);
                giveUpAfterRetries(a, "испорченный текст: " + why);
                continue;
            }
            // Длина: просьба в промпте сама по себе не работала (замеры 21.12.2026: из 26 статей
            // 6 длиннее 1300 знаков и 2 длиннее 1800 при прежней просьбе 700–1100; теперь в
            // промпте 800–1400). Границы широкие — ловим выбросы, а не каждое отклонение.
            if (text.length() < MIN_ARTICLE_CHARS || text.length() > MAX_ARTICLE_CHARS) {
                log.warn("Статья id={} «{}»: длина {} вне {}–{}, попробуем позже",
                    a.getId(), topic.title(), text.length(), MIN_ARTICLE_CHARS, MAX_ARTICLE_CHARS);
                giveUpAfterRetries(a, "длина " + text.length());
                continue;
            }
            List<Long> wrong = facts == null ? List.of() : unsupportedNumbers(text, facts);
            if (!wrong.isEmpty()) {
                log.warn("Статья id={} «{}»: в тексте суммы, которых нет в фактах ({}), попробуем позже", a.getId(), topic.title(), wrong);
                giveUpAfterRetries(a, "числа вне фактов " + wrong);
                continue;
            }
            a.setBody(articlePost(text));
            a.setStatus("generated");
            a.setGeneratedAt(Instant.now().toString());
            articles.update(a);
            log.info("Статья id={} «{}» сгенерирована ({} символов)", a.getId(), topic.title(), text.length());
            done++;
        }
        return done;
    }

    /**
     * Сколько раз просить модель по одной статье, прежде чем сдаться. Без потолка статья,
     * на которой модель упорно выдаёт английский мусор, остаётся в статусе planned вечно:
     * планировщик тем не повторяет только failed (см. VkArticleRepository.topicsUsedSince),
     * поэтому слот темы блокировался навсегда — при ужесточившейся проверке текста это
     * стало бы молчаливой дырой в контент-плане.
     */
    static final int MAX_GENERATION_ATTEMPTS = 4;

    /**
     * После {@link #MAX_GENERATION_ATTEMPTS} попыток статья помечается failed — иначе она
     * вечно занимает место в плане, которое планировщик больше не предложит.
     *
     * Оповещение владельца — потому что до сих пор такая статья просто молча не выходила:
     * строку «модель вернула испорченный текст» видно только в `journalctl`, а потерянная
     * неделя контента в ленте незаметна (в канале 5 подписчиков и никто не жалобится).
     */
    void giveUpAfterRetries(VkArticle a, String why) {
        int attempts = (a.getGenAttempts() == null ? 0 : a.getGenAttempts()) + 1;
        a.setGenAttempts(attempts);
        if (attempts < MAX_GENERATION_ATTEMPTS) {
            articles.update(a);
            return;
        }
        a.setStatus("failed");
        articles.update(a);
        log.warn("Статья id={} «{}»: {} попытки генерации не дали текста ({}), тема освобождена для плана",
            a.getId(), a.getTitle(), attempts, why);
        alertOwner("⚠️ Контент-план: статья «" + a.getTitle() + "» не сгенерирована за "
            + attempts + " попытки (" + why + "). Тема вернётся в план следующей, но слот дня пуст.");
    }

    /** Оповещение о молчаливых отказах; null в тестах и без Telegram-конфига. */
    private com.hh.gui.service.TelegramNotifier telegramNotifier;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    void setTelegramNotifier(com.hh.gui.service.TelegramNotifier telegramNotifier) {
        this.telegramNotifier = telegramNotifier;
    }

    private void alertOwner(String text) {
        if (telegramNotifier == null) return;
        try {
            telegramNotifier.send(text);
        } catch (Exception e) {
            log.warn("Оповещение о отказе генерации не отправлено: {}", e.getMessage());
        }
    }

    /**
     * Латинские слова, которым место в статье: названия компаний, сервисов и профессий из
     * фактов и из темы. Придуманное моделью английское слово в список не попадает — именно
     * так в посте 2742 осталось «Some positions offer a fixed remote salary of 80 000 rubles».
     */
    static java.util.Set<String> allowedLatin(String facts, String... extra) {
        if (facts == null && extra.length == 0) return java.util.Set.of();
        String[] sources = new String[extra.length + (facts == null ? 0 : 1)];
        int i = 0;
        if (facts != null) sources[i++] = facts;
        System.arraycopy(extra, 0, sources, i, extra.length);
        return com.hh.gui.util.AiText.latinTokens(sources);
    }

    /** Названия и работодатели вакансий темы — они легальны в тексте обзора как примеры. */
    private static String vacancyNames(List<com.hh.gui.model.Vacancy> matched) {
        StringBuilder sb = new StringBuilder();
        for (com.hh.gui.model.Vacancy v : matched) {
            sb.append(v.getTitle()).append(' ').append(v.getCompany()).append('\n');
        }
        return sb.toString();
    }

    String prompt(ContentTopics.Topic topic) {
        return prompt(topic, topic.dataBacked() ? facts(topic.key()) : null);
    }

    /** @param facts материал из базы для темы на данных; null — тема общая, фактов нет */
    String prompt(ContentTopics.Topic topic, String facts) {
        StringBuilder sb = new StringBuilder();
        sb.append("Ты ведёшь сообщество ВКонтакте «Интересная удалёнка» — подборку удалённых вакансий без сложных ")
          .append("технических требований (ассистенты, поддержка, контент, координация). Напиши пост для сообщества.\n\n");
        sb.append("ТЕМА: ").append(topic.title()).append("\n");
        sb.append("О ЧЁМ: ").append(topic.brief()).append("\n\n");
        sb.append(ABOUT_US).append("\n");
        if (facts != null) {
            sb.append("ФАКТЫ ИЗ НАШЕЙ БАЗЫ (используй только их, ничего не выдумывай; суммы и количества пиши ровно ")
              .append("как здесь, не пересчитывай и не округляй):\n")
              .append(facts).append("\n\n");
        }
        sb.append("ТРЕБОВАНИЯ К ТЕКСТУ:\n")
          .append("- 800–1400 символов, обычный текст без разметки.\n")
          .append("- Пиши по-русски. Иностранное слово уместно только если это название компании, ")
          .append("сервиса или инструмента из фактов; «salary», «employer», «some positions» и подобное — ошибка.\n")
          .append("- Первая строка — цепляющая, по делу, без кликбейта; она видна в ленте до «Показать полностью».\n")
          .append("- Живой разговорный язык, короткие абзацы, конкретика вместо общих слов.\n")
          .append("- Никаких списков из эмодзи, максимум один эмодзи на весь текст или ни одного.\n")
          .append("- Без внешних ссылок и без упоминания других площадок.\n")
          .append("- В конце — один вопрос читателю, на который хочется ответить в комментариях.\n")
          .append("- Без хэштегов — их добавим сами.\n")
          .append("- Только текст поста: без вступлений («Вот вариант поста…»), без заголовка «Тема:», без пояснений от себя.\n");
        return sb.toString();
    }

    /**
     * Что мы на самом деле делаем — в промпт каждой статьи. Без этого модель додумывала процесс:
     * «я и мои коллеги читаем каждое оставшееся объявление», «мониторим биржи, чаты, рекомендации
     * подписчиков» (статья «Как мы отбираем вакансии», ВК, 08.10.2026). Ни ручной проверки, ни
     * рекомендаций у нас нет, а пост с выдуманным процессом читатель вправе считать враньём.
     */
    static final String ABOUT_US = "О НАС (это правда; другого о себе не придумывай — ни людей, которые вручную читают "
        + "объявления, ни других источников, ни партнёров):\n"
        + "- вакансии собираются автоматически: поиск hh.ru по удалённой работе и несколько открытых Telegram-каналов с вакансиями;\n"
        + "- сначала отсев по краткой карточке, потом языковая модель читает полное описание и решает по нашим правилам: "
        + "понятные задачи, живая работа, есть куда откликнуться;\n"
        + "- обман не публикуем: оплата обучения или доступа, MLM, завышенная зарплата для простой работы;\n"
        + "- повторы одной вакансии склеиваем, закрытые на hh в публикацию не идут;\n"
        + "- публикуем здесь, ВКонтакте, и в нашем Telegram-канале.\n";

    /** Общие хэштеги статьи. Без «ё»: в поиске ВК пишут «удаленная», а не «удалённая». */
    static final String ARTICLE_HASHTAGS = "#удаленнаяработа #работанадому";

    /**
     * Текст модели + наши хэштеги. Свои она придумывала сама и не те, что ищут: «#удалёнкаНеделя»,
     * «#удалёнкаБезОпыта», с «ё» — и дописывала их и отдельной строкой, и в хвост последней фразы.
     */
    static String articlePost(String modelText) {
        return withoutHashtags(withoutPreamble(stripMarkup(modelText))) + "\n\n" + ARTICLE_HASHTAGS;
    }

    /**
     * Живой случай 19.11.2026: обзор «Кто нужен в контенте» (пост 2673) ушёл на стену ВК с
     * нумерованным списком и 16 звёздочками `**` — стена печатает их как есть, и вместо
     * жирного названия читатель видит мусор. Стены ВК и Telegram-статьи (после escapeHtml)
     * разметки не знают, поэтому срезаем маркёры, оставляя текст.
     */
    static String stripMarkup(String text) {
        if (text == null) return null;
        return text
            .replaceAll("(?s)\\*\\*(.+?)\\*\\*", "$1")
            .replaceAll("(?s)__(.+?)__", "$1")
            .replaceAll("(?s)~~(.+?)~~", "$1")
            // Заголовок в markdown — это «# » с пробелом; наши хэштеги («#удаленнаяработа»)
            // добавляются после среза и не попадают под этот шаг
            .replaceAll("#\\s+", "")
            .replaceAll("\\[([^\\]]+)]\\((?:https?|ftp)://[^)]*\\)", "$1")
            .replaceAll("(?m)^(\\s*)[*/\\u2022][ \\t]+", "$1")
            .replaceAll("(?m)^[ \\t]+", "");
    }

    /**
     * Служебное вступление модели перед текстом поста. Живой случай 08.12.2026: «Вот вариант поста,
     * соответствующий всем требованиям:» ушло первой строкой в пост, а в Telegram первая строка
     * становится жирным заголовком. Промпт запрещает пояснения, но бесплатные модели их всё равно
     * пишут — срезаем сами. Настоящий хук не трогаем: требуется мета-слово («пост», «вариант»,
     * «текст»…) и двоеточие, а «Вот сколько платят на удалёнке:» без мета-слова остаётся.
     */
    // Флаг U обязателен: без него \b в Java не видит кириллицу и границы слов не срабатывают.
    private static final java.util.regex.Pattern PREAMBLE = java.util.regex.Pattern.compile(
        "(?iuU)\\A(?:(?:конечно|разумеется|хорошо|отлично|готово)[!,.]?\\s*)?"
            + "(?:(?:вот|ниже|держи|предлагаю|подготовил)\\b[^\\n:]{0,40}?)?"
            + "(?:вариант|текст|пост|статья|обзор|заголовок|тема)\\b[^\\n:]{0,160}:\\s*");

    static String withoutPreamble(String text) {
        String rest = text.strip();
        java.util.regex.Matcher m = PREAMBLE.matcher(rest);
        while (m.find()) {
            rest = rest.substring(m.end()).strip();
            m = PREAMBLE.matcher(rest);
        }
        return rest;
    }

    /** Без строк из одних хэштегов и без хэштегов в хвосте текста. */
    static String withoutHashtags(String text) {
        return text.strip()
            .replaceAll("(?m)^\\s*(#\\S+\\s*)+$", "")
            .replaceAll("(?U)(\\s*#\\w+)+\\s*$", "")
            .strip();
    }

    /** Материал из базы для тем на данных. Формат — строки «факт: значение», модели так проще. */
    String facts(String topicKey) {
        try {
            switch (topicKey) {
                case "fraud_signs" -> {
                    List<String> reasons = vacancies.recentFraudReasons(12).stream()
                        .map(ArticleGenerator::prettyNumbers).distinct().limit(REJECT_REASONS_MAX).toList();
                    return reasons.isEmpty() ? "мошеннических вакансий за период не было"
                        : "причины, по которым модель отметила вакансии как обман (перескажи своими словами):\n- "
                          + String.join("\n- ", reasons);
                }
                case "top_professions_week" -> {
                    Map<String, Integer> top = vacancies.topTitlesSince(daysAgo(7), 10);
                    // Без «(название: сколько раз)»: служебная пометка формата копировалась моделью в пост
                    StringBuilder sb = new StringBuilder("самые частые названия вакансий за 7 дней:\n");
                    top.forEach((k, v) -> sb.append("- ").append(k).append(": ").append(v).append("\n"));
                    return sb.toString();
                }
                case "salary_snapshot" -> {
                    Map<String, Integer> med = vacancies.medianSalaryByKind(daysAgo(30));
                    StringBuilder sb = new StringBuilder("медианная зарплата «от» по типам работ за 30 дней, рубли:\n");
                    med.forEach((k, v) -> sb.append("- ").append(k).append(": ").append(num(v)).append("\n"));
                    return sb.toString();
                }
                case "week_digest", "rejected_reasons", "how_we_select" -> {
                    // Заголовок без служебной пометки формата. Живые случаи 10.12 и 15.12.2026:
                    // модель скопировала «за последние 7 дней (что: сколько):» дословно, и строка
                    // вышла в канале (TG 2109, 2143) и на стене ВК (id53, id58) как часть текста.
                    StringBuilder sb = new StringBuilder("за последние 7 дней:\n");
                    vacancies.weekFacts(daysAgo(7)).forEach((k, v) -> sb.append("- ").append(k).append(": ").append(num(v)).append("\n"));
                    sb.append("опубликовано меньше, чем одобрено: в канал идут лучшие по оценке и только с контактом для отклика\n");
                    List<String> reasons = vacancies.recentRejectReasons(15).stream()
                        .map(r -> r.startsWith(PRESCREEN_PREFIX) ? r.substring(PRESCREEN_PREFIX.length()) : r)
                        .map(ArticleGenerator::prettyNumbers)
                        .filter(r -> !r.isBlank()).distinct().limit(REJECT_REASONS_MAX).toList();
                    if (!reasons.isEmpty()) {
                        sb.append("типичные причины отказа (перескажи их своими словами, коротко, без кавычек):\n- ")
                          .append(String.join("\n- ", reasons));
                    }
                    return sb.toString();
                }
                default -> { return "данных нет"; }
            }
        } catch (Exception e) {
            log.warn("Не удалось собрать факты для темы {}: {}", topicKey, e.getMessage());
            return "данных нет";
        }
    }

    // ── обзоры по профессиям (SeoTopics) ──

    /** Меньше — обзор не пишем: по трём вакансиям это не обзор, а подборка. */
    static final int SEO_MIN_VACANCIES = 5;
    static final int SEO_WINDOW_DAYS = 14;

    /**
     * Призыв вступить пишет код, а не модель: так он есть в каждом обзоре и без искажений.
     * Хэштеги — без «ё»: в поиске пишут «удаленная», а не «удалённая».
     */
    static final String SEO_CALL_TO_ACTION =
        "Каждый день публикуем проверенные удалённые вакансии без скама и сомнительных схем — " +
        "вступайте в «Интересную удалёнку», чтобы не пропустить новые.";

    private boolean generateSeo(VkArticle a) {
        SeoTopics.Topic topic = SeoTopics.byKey(a.getTopicKey());
        if (topic == null) {
            log.warn("Обзор id={}: тема «{}» не найдена в каталоге — помечен failed", a.getId(), a.getTopicKey());
            a.setStatus("failed");
            articles.update(a);
            return false;
        }
        List<com.hh.gui.model.Vacancy> matched = vacancies.approvedSince(daysAgo(SEO_WINDOW_DAYS), 3000).stream()
            .filter(topic::matches).toList();
        if (matched.size() < SEO_MIN_VACANCIES) {
            log.info("Обзор «{}»: за {} дней всего {} вакансий — пропущен", topic.key(), SEO_WINDOW_DAYS, matched.size());
            a.setStatus("failed");
            articles.update(a);
            return false;
        }
        String facts = seoFacts(matched);
        String text = analyzer.generateText(seoPrompt(topic, facts), MAX_TOKENS);
        if (text == null || text.length() < 300) {
            log.warn("Обзор id={} «{}»: модель не вернула текст, попробуем позже", a.getId(), topic.key());
            giveUpAfterRetries(a, "модель не ответила");
            return false;
        }
        // Работодателей и инструменты из фактов чистильщик должен узнавать: в обзоре поддержки
        // легальны «BetBoom» и «Bitrix24», а «salary» и «employer» — нет
        String material = facts + " " + topic.headline() + " " + topic.keywords() + " " + vacancyNames(matched);
        java.util.Set<String> allowed = allowedLatin(material);
        String rawSeo = text;
        text = com.hh.gui.util.AiText.clean(rawSeo, allowed);
        if (text == null) {
            // Испорченный ответ: не публикуем, следующий тик попросит модель заново
            String why = com.hh.gui.util.AiText.defect(rawSeo, allowed);
            log.warn("Обзор id={} «{}»: модель вернула испорченный текст ({}), попробуем позже", a.getId(), topic.key(), why);
            giveUpAfterRetries(a, "испорченный текст: " + why);
            return false;
        }
        List<Long> wrong = unsupportedNumbers(text, facts);
        if (!wrong.isEmpty()) {
            log.warn("Обзор id={} «{}»: в тексте суммы, которых нет в фактах ({}), попробуем позже", a.getId(), topic.key(), wrong);
            giveUpAfterRetries(a, "числа вне фактов " + wrong);
            return false;
        }
        a.setBody(seoPost(text, topic, seoLinksFooter(topic)));
        a.setStatus("generated");
        a.setGeneratedAt(Instant.now().toString());
        articles.update(a);
        log.info("Обзор id={} «{}» сгенерирован по {} вакансиям", a.getId(), topic.key(), matched.size());
        return true;
    }

    String seoPrompt(SeoTopics.Topic topic, String facts) {
        return "Ты ведёшь сообщество ВКонтакте «Интересная удалёнка» с проверенными удалёнными вакансиями. "
            + "Напиши пост-обзор, который найдут через поиск ВК люди, ищущие такую работу.\n\n"
            + "ПЕРВАЯ СТРОКА ПОСТА (дословно): " + topic.headline() + "\n"
            + "ПОИСКОВЫЕ ФРАЗЫ (употреби 2–3 из них естественно, в разных абзацах, без перечисления подряд): "
            + topic.keywords() + "\n\n"
            + "ФАКТЫ ИЗ НАШЕЙ БАЗЫ ЗА " + SEO_WINDOW_DAYS + " ДНЕЙ (используй только их, ничего не выдумывай; суммы пиши "
            + "ровно как здесь, не пересчитывай и не округляй):\n"
            + facts + "\n\n"
            + "ТРЕБОВАНИЯ:\n"
            // Просьба 900–1400 не соблюдалась ни разу: из 28 обзоров 23 попали в 1400–2000,
            // средняя длина 1787 (замер 21.12.2026). Просим то, что модель и так пишет, —
            // поисковый текст длиннее поста для подписчиков, и это нормально.
            + "- 1500–2100 символов, обычный текст без разметки, короткие абзацы.\n"
            + "- Что за работа, чем занимаются по этим вакансиям, какие зарплаты, кого ищут — по фактам.\n"
            + "- Названия компаний из фактов можно упомянуть как примеры; ФИО людей не упоминай.\n"
            + "- Без внешних ссылок, без эмодзи-списков (максимум один эмодзи), без хэштегов.\n"
            + "- Последний абзац — один вопрос читателю для комментариев.\n"
            + "- Только текст поста: без вступлений («Вот вариант поста…»), без пояснений от себя.\n";
    }

    /**
     * Число с пробелами между разрядами. Голое «12000» модель прочла как «120 000»: в обзоре дизайнеров
     * 12.10.2026 вышло «от 120 000 до 250 000 рублей, медианная — 80 000» — минимум выше медианы.
     */
    static String num(long n) {
        return String.format(java.util.Locale.ROOT, "%,d", n).replace(',', ' ');
    }

    /**
     * Сырая причина отказа из `ai_reason` печаталась в посте как есть: «зарплата 40000 низкая для
     * аналитика», «работа в офисе Москве» — внутренний лог вместо текста для читателя. Числа
     * приводим к виду фактов («40 000»), остальное правит модель — просьба переписать добавлена
     * в заголовок блока.
     */
    static final int REJECT_REASONS_MAX = 6;

    static String prettyNumbers(String reason) {
        return BARE_NUMBER.matcher(reason).replaceAll(m -> num(Long.parseLong(m.group())));
    }

    /** Голые суммы из 4–6 цифр внутри текста (не дата и не часть большего числа). */
    private static final java.util.regex.Pattern BARE_NUMBER =
        java.util.regex.Pattern.compile("(?<![\\d.,])\\d{4,6}(?![\\d.,])");

    /** Число в тексте: «12 000» (обычный, неразрывный или узкий пробел между разрядами) или «12000». */
    private static final java.util.regex.Pattern NUMBER =
        java.util.regex.Pattern.compile("\\d{1,3}(?:[ \\u00A0\\u202F]\\d{3})+(?!\\d)|\\d+");

    static java.util.Set<Long> numbersIn(String text) {
        java.util.Set<Long> out = new java.util.HashSet<>();
        java.util.regex.Matcher m = NUMBER.matcher(text == null ? "" : text);
        while (m.find()) {
            String digits = m.group().replaceAll("\\D", "");
            if (digits.length() <= 15) out.add(Long.parseLong(digits));
        }
        return out;
    }

    /**
     * Суммы из текста модели, которых нет в фактах. Проверяются числа от 1000 — зарплаты и счётчики;
     * мелкие («14 дней», «5 вакансий») и годы (1990–2100) не проверяются: их в фактах может не быть,
     * а ошибка в них читателю не вредит так, как неверная зарплата.
     */
    static List<Long> unsupportedNumbers(String text, String facts) {
        java.util.Set<Long> known = numbersIn(facts);
        return numbersIn(text).stream()
            .filter(n -> n >= 1000 && !(n >= 1990 && n <= 2100))
            .filter(n -> !known.contains(n))
            .sorted().toList();
    }

    /** Материал для обзора: сколько вакансий, зарплаты, задачи, примеры работодателей. */
    String seoFacts(List<com.hh.gui.model.Vacancy> matched) {
        StringBuilder sb = new StringBuilder();
        sb.append("вакансий по этой профессии: ").append(matched.size()).append("\n");
        List<Integer> salaries = matched.stream()
            .filter(v -> v.getSalaryFrom() != null && v.getSalaryFrom() > 0)
            .filter(v -> v.getCurrency() == null || v.getCurrency().equals("RUR") || v.getCurrency().equals("RUB"))
            .map(com.hh.gui.model.Vacancy::getSalaryFrom).sorted().toList();
        if (salaries.size() >= 3) {
            sb.append("зарплата «от», рубли: минимум ").append(num(salaries.get(0)))
              .append(", медиана ").append(num(salaries.get(salaries.size() / 2)))
              .append(", максимум ").append(num(salaries.get(salaries.size() - 1)))
              .append(" (по ").append(salaries.size()).append(" вакансиям с указанной зарплатой)\n");
        }
        sb.append("примеры вакансий (название — работодатель — зарплата):\n");
        // Примеры — лучшие по оценке, а не первые попавшиеся из выборки: раньше в обзор
        // уходили первые шесть строк в порядке репозитория, и среди них оказывалась чужая
        // профессия (тренер Ozon Банка в обзоре менеджеров маркетплейсов, id65).
        matched.stream()
            .sorted(java.util.Comparator.comparingInt(
                (com.hh.gui.model.Vacancy v) -> v.getAiScore() == null ? 0 : v.getAiScore()).reversed())
            .limit(6)
            .forEach(v -> sb.append("- ").append(v.getTitle()).append(" — ")
                .append(employerForFacts(v)).append(" — ")
                .append(com.hh.gui.util.SalaryFormatter.forReport(v)).append("\n"));
        sb.append("чем предстоит заниматься (кратко по вакансиям):\n");
        // Белый список — латиница самой вакансии: иначе «вести клиентов в amoCRM» отбраковывалось
        // здесь, хотя это легальное слово из объявления, и материал для обзора терял строку
        matched.stream().map(v -> com.hh.gui.util.AiText.clean(v.getAiReason(),
                com.hh.gui.util.AiText.latinTokens(v.getTitle(), v.getCompany(), v.getKeySkills(), v.getDescription())))
            .filter(r -> r != null && !r.isBlank()).distinct().limit(10)
            .forEach(r -> sb.append("- ").append(r).append("\n"));
        return sb.toString();
    }

    /** ИП и физлиц в текст не несём — это ФИО конкретных людей, а не бренд. */
    private static String employerForFacts(com.hh.gui.model.Vacancy v) {
        String c = v.getCompany();
        if (c == null || c.isBlank() || c.startsWith("@")) return "компания не указана";
        if (c.matches("(?U)^\\p{Lu}\\p{Ll}+ \\p{Lu}\\p{Ll}+ \\p{Lu}\\p{Ll}+(вич|вна|ична|ич)$") || c.contains("ИП ")) {
            return "частный работодатель";
        }
        return c;
    }

    /** Текст модели + призыв вступить + хэштеги; хэштеги модели срезаются, чтобы не было дублей. */
    static String seoPost(String modelText, SeoTopics.Topic topic) {
        return seoPost(modelText, topic, "");
    }

    /**
     * Футер обзора: призыв + перелинковка + хэштеги. Хэштеги без «ё» (в поиске пишут
     * «удаленная») и шире, чем раньше: #вакансии/#удаленка — частотные поисковые теги ВК,
     * по ним обзор находят не только по тегу профессии. Перелинковка (linksFooter) ведёт
     * на другие обзоры и на стену сообщества — тематический кластер, который поиск любит.
     */
    static String seoPost(String modelText, SeoTopics.Topic topic, String linksFooter) {
        String body = withoutHashtags(withoutPreamble(stripMarkup(modelText)));
        String links = linksFooter == null || linksFooter.isBlank() ? "" : "\n\n" + linksFooter.strip();
        return body + "\n\n" + SEO_CALL_TO_ACTION + links + "\n\n"
            + "#удаленнаяработа #работанадому #вакансии #удаленка " + topic.hashtag();
    }

    /**
     * Перелинковка: до трёх свежих опубликованных обзоров других профессий + ссылка на стену.
     * Ссылки внутренние (vk.com/wall-… и vk.com/club…), не «внешние» из запрета промпта.
     * Пусто, если id сообщества не настроен или других опубликованных обзоров ещё нет.
     */
    String seoLinksFooter(SeoTopics.Topic current) {
        if (groupId == null || groupId.isBlank()) return "";
        java.util.List<String> links = new java.util.ArrayList<>();
        for (VkArticle pa : articles.publishedSeoReviews()) {
            if (pa.getTopicKey() == null || pa.getTopicKey().equals(current.key())) continue;
            if (pa.getVkPostId() == null || pa.getVkPostId().isBlank()) continue;
            SeoTopics.Topic t = SeoTopics.byKey(pa.getTopicKey());
            if (t == null) continue;
            links.add("• " + t.hashtag() + " — vk.com/wall-" + groupId + "_" + pa.getVkPostId());
            if (links.size() >= 3) break;
        }
        StringBuilder sb = new StringBuilder();
        if (!links.isEmpty()) sb.append("Другие обзоры удалённой работы:\n").append(String.join("\n", links)).append("\n");
        sb.append("Свежие вакансии каждый день: vk.com/club").append(groupId);
        return sb.toString();
    }

    private static String daysAgo(int days) {
        return Instant.now().minusSeconds(days * 86400L).toString();
    }
}
