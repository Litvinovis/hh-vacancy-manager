package com.hh.gui.config;

import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.SerializationFeature;
import jakarta.annotation.PostConstruct;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.io.File;
import java.nio.file.Paths;
import java.util.*;

/**
 * Runtime-изменяемые настройки приложения.
 * Инициализируются из defaults / JSON-файла, затем могут меняться через API без ребута.
 * Все изменения сохраняются в JSON-файл и восстанавливаются при перезапуске.
 */
@Component
public class RuntimeConfig {

    private static final Logger log = LoggerFactory.getLogger(RuntimeConfig.class);
    // Jackson 3: ObjectMapper иммутабелен, конфигурация — через builder
    private static final ObjectMapper MAPPER = tools.jackson.databind.json.JsonMapper.builder()
            .enable(SerializationFeature.INDENT_OUTPUT)
            .build();

    private static final String CONFIG_FILE = "runtime-config.json";

    @Value("${app.data-dir:${user.dir}/data}")
    private String dataDir = System.getProperty("user.dir") + "/data";

    // ═══════ Старые @Value пропсы для seed-инициализации провайдеров ═══════
    @Value("${app.ai.api-url:https://openrouter.ai/api/v1/chat/completions}")
    private String seedPrimaryUrl;

    @Value("${app.ai.api-key:}")
    private String seedPrimaryKey;

    @Value("${app.ai.model:openrouter/auto}")
    private String seedPrimaryModel;

    @Value("${app.ai.fallback-url:https://api.x.ai/v1/chat/completions}")
    private String seedFallbackUrl;

    @Value("${app.ai.fallback-key:}")
    private String seedFallbackKey;

    @Value("${app.ai.fallback-model:grok-3-mini}")
    private String seedFallbackModel;

    // ═══════ Список AI провайдеров ═══════
    private volatile List<AiProviderConfig> aiProviders = new ArrayList<>();

    public List<AiProviderConfig> getAiProviders() {
        return List.copyOf(aiProviders);
    }

    public synchronized void setAiProviders(List<AiProviderConfig> providers) {
        this.aiProviders = new ArrayList<>(providers);
        saveToFile();
        log.info("Список AI провайдеров обновлён: {} провайдеров", providers.size());
    }

    @SuppressWarnings("unchecked")
    private synchronized void deserializeProviders(String json) {
        if (json == null || json.isBlank()) {
            aiProviders = new ArrayList<>();
            return;
        }
        try {
            aiProviders = ((List<Map<String, Object>>) MAPPER.readValue(json, List.class)).stream()
                .map(m -> {
                    Map<String, Object> map = (Map<String, Object>) m;
                    AiProviderConfig p = new AiProviderConfig();
                    p.setName((String) map.getOrDefault("name", ""));
                    p.setUrl((String) map.getOrDefault("url", ""));
                    p.setApiKey((String) map.getOrDefault("apiKey", ""));
                    p.setModel((String) map.getOrDefault("model", ""));
                    if (map.get("requestDelayMs") instanceof Number n) {
                        p.setRequestDelayMs(n.intValue());
                    }
                    return p;
                })
                .collect(java.util.stream.Collectors.toList());
        } catch (Exception e) {
            log.error("Ошибка десериализации провайдеров: {}", e.getMessage());
            aiProviders = new ArrayList<>();
        }
    }

    /** Инициализировать провайдеров из старых @Value пропсов. */
    private synchronized void seedFromLegacyProps() {
        List<AiProviderConfig> seed = new ArrayList<>();
        if (seedPrimaryKey != null && !seedPrimaryKey.isBlank()) {
            AiProviderConfig primary = new AiProviderConfig();
            String name = detectNameFromUrl(seedPrimaryUrl);
            primary.setName(name);
            primary.setUrl(seedPrimaryUrl);
            primary.setApiKey(seedPrimaryKey);
            primary.setModel(seedPrimaryModel);
            seed.add(primary);
            log.info("Seed AI провайдер: {} (из app.ai.*)", name);
        }
        if (seedFallbackKey != null && !seedFallbackKey.isBlank()) {
            AiProviderConfig fallback = new AiProviderConfig();
            String name = detectNameFromUrl(seedFallbackUrl);
            fallback.setName(name);
            fallback.setUrl(seedFallbackUrl);
            fallback.setApiKey(seedFallbackKey);
            fallback.setModel(seedFallbackModel);
            seed.add(fallback);
            log.info("Seed AI провайдер: {} (из app.ai.fallback-*)", name);
        }
        if (!seed.isEmpty()) {
            aiProviders = seed;
            saveToFile();
            log.info("Инициализировано {} AI провайдеров из legacy @Value пропсов", seed.size());
        }
    }

    private static String detectNameFromUrl(String url) {
        if (url == null) return "unknown";
        String u = url.toLowerCase();
        if (u.contains("github")) return "github-models";
        if (u.contains("azure.com")) return "github-models";
        if (u.contains("x.ai")) return "grok";
        if (u.contains("openrouter")) return "openrouter";
        if (u.contains("groq")) return "groq";
        return "custom";
    }

    // ═══════ Поля с defaults ═══════

    private volatile int maxPerRun = 30;
    /**
     * Отдельный лимит на скрейп описаний за прогон (18.09.2026). Раньше maxPerRun был общим
     * на скрейп и анализ, а описан — как лимит анализа: из-за этого казалось, что пайплайн
     * встал, хотя он штатно брал по 30 карточек за прогон. Стоимость у шагов разная: скрейп
     * упирается в сайдкар и защиту hh, анализ — в квоту модели, поэтому и крутить их надо врозь.
     */
    private volatile int scrapeMaxPerRun = 30;
    // RSS-сбор и его настройки (rssEnabled/requestDelayMs/pipelineIntervalMs) удалены
    // 24.10.2026 вместе с HhApiClient и RSS-циклом шедулера: узкий проход из 20 карточек
    // без текста, полностью покрываемый поиском по ссылке. Старые ключи в существующем
    // runtime-config.json вычищаются при загрузке (см. loadFromFile).
    private volatile String dailyCron = "0 0 12 * * *"; // ежедневно 12:00
    private volatile int maxRetries = 3;
    // Пауза между обращениями к сайдкару-скрейперу внутри одного прогона (см.
    // VacancyPipelineService.scrapePending). Раньше страницы грузились вплотную друг к
    // другу, и почти каждый прогон обрывался по MAX_HTTP_403_PER_RUN: DDoS-Guard на hh.ru
    // отдавал 403 на восьмой запрос, после чего ScrapeCooldown замораживал скрейпинг на
    // полчаса. Замер за 30.08-02.09: 12 прогонов из 14 обрывались именно так, из ~800
    // найденных за сутки вакансий обрабатывалось 150-290.
    private volatile int scrapeDelayMs = 3000;
    // Часы (по локальному времени сервера), в которые разрешён автозапуск поисков по
    // ссылке — самой тяжёлой для hh.ru работы (обход страниц выдачи + скрейпинг сотен
    // вакансий). start == end (в т.ч. дефолтные 0 и 24) означает «ограничения нет».
    // Мотив тот же, что у scrapeDelayMs: единственный прогон, дошедший до лимита в 150
    // вакансий без единого 403, был ночным (02.09, 03:10), все дневные обрывались.
    private volatile int scrapeWindowStartHour = 0;
    private volatile int scrapeWindowEndHour = 24;
    private volatile int aiRequestDelayMs = 12000; // Задержка между AI-запросами (free-tier rate limit)
    private volatile int httpConnectTimeoutMs = 30000;
    private volatile int httpReadTimeoutMs = 120000;
    private volatile int scraperReadTimeoutMs = 240000;
    private volatile int minScore = 50;
    /**
     * Порог для публичного канала. 0 = использовать minScore (поведение до 18.09.2026).
     * Отдельный порог нужен потому, что читателю канала показывают только лучшее, а в личный
     * дайджест владельцу полезно видеть и пограничные вакансии.
     */
    private volatile int channelMinScore = 0;
    /**
     * Очередь VK (20.09.2026). Окна — время начала по vkTimezone; в каждое окно уходит не
     * больше vkPostsPerWindow постов с паузой vkMinGapMinutes между ними. Значения по
     * умолчанию — пики активности в ВК по замерам 2026 (утро, обед, вечер, МСК).
     */
    private volatile String vkPublishWindows = "09:00,12:30,18:30";
    private volatile int vkPostsPerWindow = 2;
    private volatile int vkMinGapMinutes = 10;
    private volatile String vkTimezone = "Europe/Moscow";
    /** Контент-план VK (20.09.2026): статей в неделю, опросов в неделю, дни недели, антиповтор тем. */
    private volatile int vkArticlesPerWeek = 2;
    private volatile int vkPollsPerWeek = 1;
    private volatile String vkContentDays = "TUE,THU,SAT";
    // Обзоры по профессиям под поиск ВК (SeoTopics) — отдельный поток: свои дни и время
    // вне окон подборок, чтобы не занимать место постов с вакансиями.
    private volatile int vkSeoArticlesPerWeek = 3;
    private volatile String vkSeoDays = "MON,WED,FRI";
    private volatile String vkSeoTime = "14:45";
    // Статьи и обзоры, вышедшие в VK, дублируются в Telegram-канал без хэштегов (TelegramArticleMirror)
    private volatile boolean tgArticlesEnabled = true;
    private volatile int vkTopicCooldownDays = 60;
    /** Карточки-картинки к постам VK (рисуются на сервере, CardImageRenderer). */
    private volatile boolean vkCardsEnabled = true;
    /**
     * Публичный канал публикует только вакансии с названной зарплатой (19.12.2026). Статья
     * «Почему вакансия не попадает в канал» называет «нет зарплаты» типовой причиной отказа, но
     * 27 опубликованных карточек шли с «💰 з/п не указана» — читатель видит противоречие в нашем
     * же правиле. Личные отчёты и ручная постановка в очередь не затронуты: там решение за людьми.
     */
    private volatile boolean channelRequireSalary = true;
    /**
     * Подборки VK (23.09.2026). Очередь росла втрое быстрее выпуска: ~70 одобренных в сутки
     * против 6 постов, и 220 вакансий стояли без шанса выйти. Теперь при хвосте больше, чем
     * осталось постов на сегодня, вакансии уходят подборкой — до vkDigestMaxSize в одном
     * посте (1 = только одиночные посты). Что простояло дольше vkQueueMaxAgeHours, снимается
     * с очереди: недельная вакансия на удалёнку читателю уже не поможет.
     */
    private volatile int vkDigestMaxSize = 7;
    private volatile int vkQueueMaxAgeHours = 72;
    // 0 = disabled (default) — same "0 means off" convention as cooldownHours below.
    // A vacancy scoring at or above this on an EDITORIAL search skips human moderation
    // entirely and publishes straight away. Off by default: ships alongside
    // RejectionReportService (see AdminController's /api/admin/rejection-report) so a
    // sane value can be picked from actual rejection data, not a guess.
    private volatile int autoApproveScoreThreshold = 0;
    private volatile int maxApproved = 10;
    // 2 ч по умолчанию (24.09.2026): «0 = до 06:00» при исчерпании провайдеров днём
    // останавливало анализ почти на сутки (18.09: пауза с 11:56 до 06:00).
    private volatile int cooldownHours = 2;
    private volatile int pipelineBatchSize = 10;
    private volatile boolean notificationsEnabled = false;
    // Separate master switch for public-channel sends (public-format posts, delayed
    // publish, subscriber broadcast) — independent of notificationsEnabled above, which
    // now covers only personal (family) reports. Added so one can be paused without
    // the other (e.g. keep testing the channel while personal alerts stay off, or vice
    // versa) — see VacancyPipelineService.sendReport.
    private volatile boolean channelNotificationsEnabled = false;
    // Mirrors every public-channel Telegram post (send/doPublishDueQueued/publishDueDelayed
    // in ChannelPublisher) into the VK community configured via app.vk.* — see VkNotifier.
    // Independent master switch, same reasoning as channelNotificationsEnabled: the VK
    // token/group id can be wired in application.yml well before this is flipped on.
    private volatile boolean vkEnabled = false;
    private volatile int aiBatchSize = 5;
    private volatile boolean pipelineEnabled = true;
    private volatile int cardPrescreenBatchSize = 30;
    // "auto" = EDITORIAL vacancies publish straight to the channel, no human gate at all
    // (current default — manual review paused). "single"/"batch" restore ModerationService's
    // human ✅/❌ gate, one card at a time or grouped up to MODERATION_BATCH_SIZE respectively —
    // see ModerationService.effectiveBatchSize(). Only takes effect when
    // FeatureFlags.moderationEnabled is also true (that flag gates the subsystem's existence,
    // this one picks its behavior).
    private volatile String moderationMode = "auto";
    // Master switch for the VK "comment radar" scan (PipelineScheduler.runVkRadarScan) —
    // off by default, same reasoning as vkEnabled: the source list below and the personal
    // read token (app.vk.user-read-token) can be wired up well before this flips on.
    private volatile boolean vkRadarEnabled = false;
    // Comma-separated NUMERIC VK community ids (same bare-number format as VK_GROUP_ID,
    // no leading "-") to scan for candidate posts — empty means the scan has nothing to
    // do yet. Deliberately a flat setting, not its own CRUD table: a handful of curated
    // sources is the whole point (see the radar's plan doc for why this isn't a global
    // VK search), same "no separate table for a short list" call as radarSourceChats in
    // the sibling Telegram design.
    private volatile String vkRadarSourceGroups = "";
    // Master switch for VK comment spam moderation in OUR OWN community
    // (PipelineScheduler.runVkCommentModeration) — off by default like vkRadarEnabled.
    private volatile boolean vkCommentModerationEnabled = false;
    // Dry-run: findings are only classified and shown to the admin; delete/ban actions
    // (future GUI sidecar) stay off until the detection quality is reviewed.
    private volatile boolean vkCommentModerationDryRun = true;
    // Comma-separated numeric VK user ids never classified as spam (admins, regulars).
    private volatile String vkCommentModerationWhitelist = "";
    // Confidence percent (0..100) above which a spam verdict triggers the GUI action
    // automatically — only when dry-run is off.
    private volatile int vkCommentModerationAutoThreshold = 90;
    // Telegram-уведомления о КАЖДОМ автодействии модерации; выключаются не отключая
    // сами действия (владелец попросил тишину 08.12.2026).
    private volatile boolean vkCommentModerationNotify = true;

    // ═══════ Persistence ═══════

    @PostConstruct
    void loadFromFile() {
        if (dataDir == null) return;
        File file = getConfigFile();
        if (!file.exists()) {
            log.info("Runtime config file не найден ({}), используем defaults", file.getAbsolutePath());
            seedFromLegacyProps(); // всё равно пытаемся инициализировать провайдеров
            return;
        }
        try {
            Map<String, Object> saved = MAPPER.readValue(file, new TypeReference<>() {});
            // Десериализуем список провайдеров отдельно
            Object providersRaw = saved.remove("aiProviders");
            if (providersRaw instanceof String providersJson) {
                deserializeProviders(providersJson);
            } else if (providersRaw instanceof List) {
                try {
                    String json = MAPPER.writeValueAsString(providersRaw);
                    deserializeProviders(json);
                } catch (Exception e) {
                    log.warn("Не удалось разобрать aiProviders: {}", e.getMessage());
                }
            }
            // Ключи удалённого 24.10.2026 RSS-сбора: строгий default в apply() честно
            // ругнулся бы «неизвестный параметр» на каждый файл, созданный до удаления.
            saved.remove("rssEnabled");
            saved.remove("requestDelayMs");
            saved.remove("pipelineIntervalMs");
            apply(saved, true); // silent = true — не пишем лог и не триггерим save
            log.info("Runtime config загружен из {} ({} параметров, {} провайдеров)", file.getAbsolutePath(), saved.size(), aiProviders.size());

            // Если провайдеров нет — инициализируем из старых @Value пропсов
            if (aiProviders.isEmpty()) {
                seedFromLegacyProps();
            }
        } catch (Exception e) {
            log.warn("Не удалось загрузить runtime config из {}: {}", file.getAbsolutePath(), e.getMessage());
        }
    }

    private synchronized void saveToFile() {
        File file = getConfigFile();
        if (file == null) return;
        try {
            // Создаём родительскую директорию если нужно
            file.getParentFile().mkdirs();
            MAPPER.writeValue(file, toMap());
            log.debug("Runtime config сохранён в {}", file.getAbsolutePath());
        } catch (Exception e) {
            log.error("Не удалось сохранить runtime config в {}: {}", file.getAbsolutePath(), e.getMessage());
        }
    }

    private File getConfigFile() {
        if (dataDir == null) return null;
        return Paths.get(dataDir, CONFIG_FILE).toFile();
    }

    // ═══════ Метода-дескрипторы для UI ═══════

    public List<SettingDescriptor> getDescriptors() {
        return List.of(
            SettingDescriptor.of("scrapeMaxPerRun", "Лимит скрейпа",
                "Сколько описаний вакансий скачивается за один запуск пайплайна. Ограничивает нагрузку " +
                "на сайдкар-скрейпер и частоту обращений к hh.ru; непрочитанные остаются на следующий запуск.",
                "number", 1, 500, scrapeMaxPerRun),

            SettingDescriptor.of("maxPerRun", "Лимит AI-анализа",
                "Максимальное количество вакансий, отправляемых на AI-анализ за один запуск пайплайна. " +
                "Слишком большое значение расходует квоту API и создаёт нагрузку на БД.",
                "number", 1, 500, maxPerRun),

            SettingDescriptor.of("dailyCron", "Расписание дневного анализа",
                "Расписание полного AI-анализа всех необработанных вакансий. " +
                "Формат: cron-выражение (секунды минуты часы день месяц день_недели). " +
                "Пример: '0 0 12 * * *' = каждый день в 12:00.",
                "cron", null, null, dailyCron),

            SettingDescriptor.of("maxRetries", "Повторных попыток AI",
                "Количество повторных попыток при ошибке AI-запроса (таймаут, 5xx). " +
                "Каждая попытка ждёт дольше предыдущей (экспоненциальная задержка).",
                "number", 1, 10, maxRetries),

            SettingDescriptor.of("scrapeDelayMs", "Задержка скрейпинга",
                "Пауза в миллисекундах между загрузками страниц вакансий через сайдкар-скрейпер. " +
                "Без паузы hh.ru начинает отдавать 403 и прогон обрывается на восьмой блокировке, " +
                "после чего скрейпинг замораживается на 30 минут. 3000 = 3 секунды.",
                "number", 0, 60000, scrapeDelayMs),

            SettingDescriptor.of("scrapeWindowStartHour", "Начало окна скрейпинга",
                "Час (0-23, локальное время сервера), с которого разрешён автозапуск поисков по ссылке. " +
                "Ночью hh.ru блокирует заметно реже. Равные начало и конец = ограничения нет.",
                "number", 0, 23, scrapeWindowStartHour),

            SettingDescriptor.of("scrapeWindowEndHour", "Конец окна скрейпинга",
                "Час (0-24), до которого разрешён автозапуск поисков по ссылке; сам этот час уже не входит. " +
                "Если конец меньше начала, окно переходит через полночь (например 22 - 6).",
                "number", 0, 24, scrapeWindowEndHour),

            SettingDescriptor.of("aiRequestDelayMs", "Задержка AI-запросов",
                "Задержка в миллисекундах между запросами к AI (LLM). " +
                "Бесплатные модели (free-tier) требуют паузу, иначе 429 rate limit. " +
                "12000 = 12 секунд.",
                "number", 5000, 60000, aiRequestDelayMs),

            SettingDescriptor.of("httpConnectTimeoutMs", "Таймаут соединения",
                "Таймаут подключения (в миллисекундах) для HTTP-запросов. " +
                "Применяется к AI API и HH RSS. " +
                "30000 = 30 секунд.",
                "number", 5000, 120000, httpConnectTimeoutMs),

            SettingDescriptor.of("httpReadTimeoutMs", "Таймаут чтения",
                "Таймаут чтения ответа (в миллисекундах) для HTTP-запросов. " +
                "Для AI API нужен большой таймаут, т.к. LLM может отвечать до 2 минут. " +
                "120000 = 2 минуты.",
                "number", 10000, 300000, httpReadTimeoutMs),

            SettingDescriptor.of("scraperReadTimeoutMs", "Таймаут скрейпера",
                "Таймаут ожидания ответа scraper-сервиса (в миллисекундах). " +
                "Скрейпер сериализует запросы в одну очередь с анти-бот задержками, " +
                "поэтому в пиках ответ может идти дольше 2 минут. " +
                "240000 = 4 минуты.",
                "number", 30000, 600000, scraperReadTimeoutMs),

            SettingDescriptor.of("vkPublishWindows", "Окна публикации VK",
                "Время начала окон по часовому поясу VK через запятую, например 09:00,12:30,18:30. " +
                "Посты в VK уходят только в эти окна — пачки вне окон умная лента режет.",
                "text", null, null, vkPublishWindows),

            SettingDescriptor.of("vkPostsPerWindow", "Постов VK в окно",
                "Сколько вакансий публиковать в VK за одно окно. Дневной лимит = окна × это число.",
                "number", 1, 10, vkPostsPerWindow),

            SettingDescriptor.of("vkMinGapMinutes", "Пауза между постами VK",
                "Минимум минут между двумя постами в VK внутри окна.",
                "number", 1, 120, vkMinGapMinutes),

            SettingDescriptor.of("vkTimezone", "Часовой пояс VK",
                "Часовой пояс окон публикации VK. Аудитория — вся Россия, ориентир Москва.",
                "text", null, null, vkTimezone),

            SettingDescriptor.of("vkArticlesPerWeek", "Статей VK в неделю",
                "Сколько статей генерировать и публиковать в сообществе VK за неделю (тексты пишет модель " +
                "по каталогу тем, часть — на данных из базы).", "number", 0, 7, vkArticlesPerWeek),

            SettingDescriptor.of("vkPollsPerWeek", "Опросов VK в неделю",
                "Сколько опросов публиковать в VK за неделю. Опрос — реакция в один клик, лента такое любит.",
                "number", 0, 7, vkPollsPerWeek),

            SettingDescriptor.of("vkContentDays", "Дни контента VK",
                "Дни недели для статей и опросов через запятую (MON..SUN), например TUE,THU,SAT.",
                "text", null, null, vkContentDays),

            SettingDescriptor.of("vkSeoArticlesPerWeek", "Обзоров VK в неделю",
                "Статьи под поиск ВК: «удалённая работа ассистентом» и т.п. на свежих вакансиях из базы, " +
                "с призывом вступить в сообщество. Выходят в своё время и не занимают окна подборок.",
                "number", 0, 7, vkSeoArticlesPerWeek),

            SettingDescriptor.of("vkSeoDays", "Дни обзоров VK",
                "Дни недели для обзоров по профессиям через запятую (MON..SUN).",
                "text", null, null, vkSeoDays),

            SettingDescriptor.of("vkSeoTime", "Время обзоров VK",
                "Время выхода обзора (ЧЧ:ММ по часовому поясу VK) — лучше между окнами подборок.",
                "text", null, null, vkSeoTime),

            SettingDescriptor.of("tgArticlesEnabled", "Статьи в Telegram",
                "Дублировать статьи и обзоры из VK в Telegram-канал — без хэштегов и призыва вступить в VK. " +
                "Опросы остаются только в VK.",
                "boolean", null, null, tgArticlesEnabled),

            SettingDescriptor.of("vkTopicCooldownDays", "Антиповтор тем, дней",
                "Тема не берётся в план повторно, пока не пройдёт столько дней с прошлой публикации.",
                "number", 7, 365, vkTopicCooldownDays),

            SettingDescriptor.of("vkCardsEnabled", "Карточки к постам VK",
                "Прикреплять к каждому посту в VK сгенерированную карточку (название, зарплата, формат). " +
                "Пост с картинкой в ленте ВК обгоняет голый текст; при сбое загрузки пост уйдёт без неё.",
                "boolean", null, null, vkCardsEnabled),

            SettingDescriptor.of("channelRequireSalary", "Только вакансии с зарплатой",
                "Не публиковать в публичном канале вакансии без названной зарплаты: карточка «з/п не указана» " +
                "противоречит нашей же статье о причинах отказа. В личные отчёты и при ручной постановке " +
                "в очередь вакансия проходит и дальше.",
                "boolean", null, null, channelRequireSalary),

            SettingDescriptor.of("vkDigestMaxSize", "Вакансий в подборке VK",
                "Когда в очереди больше вакансий, чем осталось постов на сегодня, они уходят подборкой — " +
                "несколько вакансий в одном посте, первый пост окна остаётся одиночным с карточкой. " +
                "Это максимум вакансий в подборке; 1 — подборки выключены, только одиночные посты.",
                "number", 1, 10, vkDigestMaxSize),

            SettingDescriptor.of("vkQueueMaxAgeHours", "Срок очереди VK, ч",
                "Вакансия, простоявшая в очереди VK дольше, снимается с неё без публикации — " +
                "устаревшее в ленте только отнимает охват у свежего.",
                "number", 12, 336, vkQueueMaxAgeHours),

            SettingDescriptor.of("channelMinScore", "Мин. скор для канала",
                "Порог AI-скора для публикации в публичный канал и рассылку подписчикам. " +
                "0 — использовать общий «Мин. скор уведомлений». Обычно выше него: в канал идёт " +
                "только лучшее, а в личный отчёт полезны и пограничные вакансии.",
                "number", 0, 100, channelMinScore),

            SettingDescriptor.of("minScore", "Мин. скор уведомлений",
                "Минимальный AI-скор (0-100) для отправки уведомления в Telegram. " +
                "Вакансии с меньшим скором не попадают в отчёт.",
                "number", 0, 100, minScore),

            SettingDescriptor.of("autoApproveScoreThreshold", "Порог автоапрува",
                "AI-скор (0-100), при достижении которого вакансия из редакционного поиска " +
                "публикуется в канал МИНУЯ модерацию человеком. 0 = выключено (по умолчанию) — " +
                "все редакционные вакансии всегда идут через модератора.",
                "number", 0, 100, autoApproveScoreThreshold),

            SettingDescriptor.of("maxApproved", "Лимит уведомлений",
                "Максимальное количество одобренных вакансий в одном Telegram-уведомлении. " +
                "Ограничивает размер одного сообщения.",
                "number", 1, 50, maxApproved),

            SettingDescriptor.of("cooldownHours", "Охлаждение после 429",
                "На сколько часов остановить AI-запросы, когда все провайдеры исчерпаны. " +
                "По умолчанию 2. 0 — до 06:00 следующего дня (при сбое днём это почти сутки простоя).",
                "number", 0, 72, cooldownHours),

            SettingDescriptor.of("pipelineBatchSize", "Размер пачки пайплайна",
                "Количество вакансий в одном пакете пайплайна. " +
                "Влияет на размер выборки из БД и количество вакансий за один AI-запрос.",
                "number", 1, 100, pipelineBatchSize),

            SettingDescriptor.of("notificationsEnabled", "Личные уведомления Telegram",
                "Включить/выключить отправку личных отчётов о новых вакансиях в Telegram (не влияет на публичный канал).",
                "boolean", null, null, notificationsEnabled),

            SettingDescriptor.of("channelNotificationsEnabled", "Публикация в канал Telegram",
                "Включить/выключить публикацию вакансий в публичный канал/подписчикам (не влияет на личные уведомления).",
                "boolean", null, null, channelNotificationsEnabled),

            SettingDescriptor.of("vkEnabled", "Кросс-пост в VK",
                "Дублировать каждый публичный пост (канал Telegram) в сообщество VK. Требует настроенных " +
                "app.vk.access-token и app.vk.group-id — без них посты просто не уходят и пишутся в лог.",
                "boolean", null, null, vkEnabled),

            SettingDescriptor.of("aiBatchSize", "Размер пачки AI",
                "Количество вакансий, отправляемых в одном AI-запросе. " +
                "Большие пачки экономят токены промпта, но увеличивают риск таймаута.",
                "number", 1, 50, aiBatchSize),

            SettingDescriptor.of("pipelineEnabled", "Автозапуск пайплайна",
                "Включить/выключить автоматический запуск пайплайна по расписанию. " +
                "При выключении можно запускать только вручную через кнопку.",
                "boolean", null, null, pipelineEnabled),

            SettingDescriptor.of("cardPrescreenBatchSize", "Размер пачки прескрининга карточек",
                "Сколько карточек из выдачи (без полного скрейпинга) отправляется за один AI-запрос " +
                "на предварительную фильтрацию \"похоже/не похоже на интересную вакансию\".",
                "number", 1, 100, cardPrescreenBatchSize),

            SettingDescriptor.of("moderationMode", "Режим модерации",
                "auto — редакционные вакансии публикуются в канал сразу, без ручного одобрения. " +
                "single — карточка на одну вакансию за раз (ручное одобрение). " +
                "batch — карточка сразу на несколько вакансий (текущий батч-режим). " +
                "Применяется только для редакционных (EDITORIAL) поисков.",
                "select", null, null, moderationMode),

            SettingDescriptor.of("vkRadarEnabled", "Радар комментариев VK",
                "Периодически искать в указанных ниже VK-сообществах посты про поиск удалённой работы и " +
                "готовить черновик комментария через AI. Отправка — всегда вручную человеком, автопостинга нет. " +
                "Требует настроенного app.vk.user-read-token и непустого списка источников.",
                "boolean", null, null, vkRadarEnabled),

            SettingDescriptor.of("vkRadarSourceGroups", "Источники для радара VK",
                "Числовые ID сообществ VK для сканирования (через запятую, без минуса — тот же формат, " +
                "что ID сообщества в настройках кросс-поста). Пусто — радару нечего сканировать.",
                "text", null, null, vkRadarSourceGroups),

            SettingDescriptor.of("vkCommentModerationEnabled", "Модерация комментариев VK",
                "Периодически читать комментарии под свежими постами СВОЕГО сообщества и классифицировать " +
                "их на спам через AI. Находки — в панели «Модерация VK». Требует app.vk.group-id и " +
                "пользовательский read-токен (VK ID).",
                "boolean", null, null, vkCommentModerationEnabled),

            SettingDescriptor.of("vkCommentModerationDryRun", "Модерация VK: dry-run",
                "true — только детекция и ручные решения админа, ничего не удаляется и не банится. " +
                "Автодействия (удаление комментария, бан на неделю через GUI-сессию) появятся отдельным " +
                "этапом и будут включаться только после проверки качества детекции.",
                "boolean", null, null, vkCommentModerationDryRun),

            SettingDescriptor.of("vkCommentModerationWhitelist", "Модерация VK: белый список",
                "Числовые ID пользователей VK через запятую (админы, постоянные участники) — их комментарии " +
                "не классифицируются и никогда не попадают в находки.",
                "text", null, null, vkCommentModerationWhitelist),

            SettingDescriptor.of("vkCommentModerationAutoThreshold", "Модерация VK: автопорог, %",
                "Уверенность LLM (0–100), при которой спам-находка автоматически удаляется и автор банится " +
                "на 7 дней через GUI-сессию. Работает только когда dry-run выключен.",
                "number", 0, 100, vkCommentModerationAutoThreshold),

            SettingDescriptor.of("vkCommentModerationNotify", "Модерация VK: уведомления",
                "Присылать в Telegram итог каждого автодействия (успех/отказ). Не влияет на сами " +
                "действия — только на сообщения.",
                "boolean", null, null, vkCommentModerationNotify)
        );
    }

    // ═══════ Валидация и обновление ═══════

    /**
     * Обновляет параметры из Map. Невалидные ключи игнорируются.
     * Невалидные значения отвергаются с возвратом ошибок.
     * При успешном обновлении — сохраняет в JSON-файл.
     *
     * @return Map с ошибками (пустой = всё ок)
     */
    public Map<String, String> apply(Map<String, Object> updates) {
        return apply(updates, false);
    }

    private Map<String, String> apply(Map<String, Object> updates, boolean silent) {
        Map<String, String> errors = new LinkedHashMap<>();

        for (Map.Entry<String, Object> entry : updates.entrySet()) {
            String key = entry.getKey();
            Object value = entry.getValue();
            try {
                switch (key) {
                    case "maxPerRun" -> setMaxPerRun(toInt(value, errors, key, 1, 500));
                    case "scrapeMaxPerRun" -> setScrapeMaxPerRun(toInt(value, errors, key, 1, 500));
                    case "dailyCron" -> setDailyCron(toCron(value, errors, key));
                    case "maxRetries" -> setMaxRetries(toInt(value, errors, key, 1, 10));
                    case "scrapeDelayMs" -> setScrapeDelayMs(toInt(value, errors, key, 0, 60000));
                    case "scrapeWindowStartHour" -> setScrapeWindowStartHour(toInt(value, errors, key, 0, 23));
                    case "scrapeWindowEndHour" -> setScrapeWindowEndHour(toInt(value, errors, key, 0, 24));
                    case "aiRequestDelayMs" -> setAiRequestDelayMs(toInt(value, errors, key, 5000, 60000));
                    case "httpConnectTimeoutMs" -> setHttpConnectTimeoutMs(toInt(value, errors, key, 5000, 120000));
                    case "httpReadTimeoutMs" -> setHttpReadTimeoutMs(toInt(value, errors, key, 10000, 300000));
                    case "scraperReadTimeoutMs" -> setScraperReadTimeoutMs(toInt(value, errors, key, 30000, 600000));
                    case "minScore" -> setMinScore(toInt(value, errors, key, 0, 100));
                    case "channelMinScore" -> setChannelMinScore(toInt(value, errors, key, 0, 100));
                    case "vkPublishWindows" -> setVkPublishWindows(String.valueOf(value));
                    case "vkPostsPerWindow" -> setVkPostsPerWindow(toInt(value, errors, key, 1, 10));
                    case "vkMinGapMinutes" -> setVkMinGapMinutes(toInt(value, errors, key, 1, 120));
                    case "vkTimezone" -> setVkTimezone(String.valueOf(value));
                    case "vkArticlesPerWeek" -> setVkArticlesPerWeek(toInt(value, errors, key, 0, 7));
                    case "vkPollsPerWeek" -> setVkPollsPerWeek(toInt(value, errors, key, 0, 7));
                    case "vkContentDays" -> setVkContentDays(String.valueOf(value));
                    case "vkSeoArticlesPerWeek" -> setVkSeoArticlesPerWeek(toInt(value, errors, key, 0, 7));
                    case "vkSeoDays" -> setVkSeoDays(String.valueOf(value));
                    case "tgArticlesEnabled" -> setTgArticlesEnabled(toBool(value, errors, key));
                    case "vkSeoTime" -> {
                        String t = String.valueOf(value).trim();
                        try {
                            java.time.LocalTime.parse(t);
                            setVkSeoTime(t);
                        } catch (Exception e) {
                            errors.put(key, "время в формате ЧЧ:ММ");
                        }
                    }
                    case "vkTopicCooldownDays" -> setVkTopicCooldownDays(toInt(value, errors, key, 7, 365));
                    case "vkCardsEnabled" -> setVkCardsEnabled(toBool(value, errors, key));
                    case "channelRequireSalary" -> setChannelRequireSalary(toBool(value, errors, key));
                    case "vkDigestMaxSize" -> setVkDigestMaxSize(toInt(value, errors, key, 1, 10));
                    case "vkQueueMaxAgeHours" -> setVkQueueMaxAgeHours(toInt(value, errors, key, 12, 336));
                    case "autoApproveScoreThreshold" -> setAutoApproveScoreThreshold(toInt(value, errors, key, 0, 100));
                    case "maxApproved" -> setMaxApproved(toInt(value, errors, key, 1, 50));
                    case "cooldownHours" -> setCooldownHours(toInt(value, errors, key, 0, 72));
                    case "pipelineBatchSize" -> setPipelineBatchSize(toInt(value, errors, key, 1, 100));
                    case "notificationsEnabled" -> setNotificationsEnabled(toBool(value, errors, key));
                    case "channelNotificationsEnabled" -> setChannelNotificationsEnabled(toBool(value, errors, key));
                    case "vkEnabled" -> setVkEnabled(toBool(value, errors, key));
                    case "aiBatchSize" -> setAiBatchSize(toInt(value, errors, key, 1, 50));
                    case "pipelineEnabled" -> setPipelineEnabled(toBool(value, errors, key));
                    case "cardPrescreenBatchSize" -> setCardPrescreenBatchSize(toInt(value, errors, key, 1, 100));
                    case "moderationMode" -> setModerationMode(toEnum(value, errors, key, "auto", "single", "batch"));
                    case "vkRadarEnabled" -> setVkRadarEnabled(toBool(value, errors, key));
                    case "vkRadarSourceGroups" -> setVkRadarSourceGroups(toCommunityIdList(value, errors, key));
                    case "vkCommentModerationEnabled" -> setVkCommentModerationEnabled(toBool(value, errors, key));
                    case "vkCommentModerationDryRun" -> setVkCommentModerationDryRun(toBool(value, errors, key));
                    case "vkCommentModerationWhitelist" -> setVkCommentModerationWhitelist(toUserIdList(value, errors, key));
                    case "vkCommentModerationAutoThreshold" -> setVkCommentModerationAutoThreshold(toInt(value, errors, key, 0, 100));
                    case "vkCommentModerationNotify" -> setVkCommentModerationNotify(toBool(value, errors, key));
                    default -> errors.put(key, "Неизвестный параметр: " + key);
                }
            } catch (IllegalArgumentException e) {
                errors.put(key, e.getMessage());
            }
        }

        if (errors.isEmpty()) {
            if (!silent) {
                log.info("Настройки обновлены: {}", updates.keySet());
            }
            // Сохраняем в файл если были реальные изменения
            if (!updates.isEmpty()) {
                saveToFile();
            }
        } else if (!silent) {
            log.warn("Ошибки обновления настроек: {}", errors);
        }
        return errors;
    }

    /**
     * Возвращает текущие значения всех параметров как Map.
     */
    public Map<String, Object> toMap() {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("aiProviders", aiProviders); // сохраняем как список, не строку
        m.put("maxPerRun", maxPerRun);
        m.put("scrapeMaxPerRun", scrapeMaxPerRun);
        m.put("dailyCron", dailyCron);
        m.put("maxRetries", maxRetries);
        m.put("scrapeDelayMs", scrapeDelayMs);
        m.put("scrapeWindowStartHour", scrapeWindowStartHour);
        m.put("scrapeWindowEndHour", scrapeWindowEndHour);
        m.put("aiRequestDelayMs", aiRequestDelayMs);
        m.put("httpConnectTimeoutMs", httpConnectTimeoutMs);
        m.put("httpReadTimeoutMs", httpReadTimeoutMs);
        m.put("scraperReadTimeoutMs", scraperReadTimeoutMs);
        m.put("minScore", minScore);
        m.put("channelMinScore", channelMinScore);
        m.put("vkPublishWindows", vkPublishWindows);
        m.put("vkPostsPerWindow", vkPostsPerWindow);
        m.put("vkMinGapMinutes", vkMinGapMinutes);
        m.put("vkTimezone", vkTimezone);
        m.put("vkArticlesPerWeek", vkArticlesPerWeek);
        m.put("vkPollsPerWeek", vkPollsPerWeek);
        m.put("vkContentDays", vkContentDays);
        m.put("vkSeoArticlesPerWeek", vkSeoArticlesPerWeek);
        m.put("vkSeoDays", vkSeoDays);
        m.put("vkSeoTime", vkSeoTime);
        m.put("tgArticlesEnabled", tgArticlesEnabled);
        m.put("vkTopicCooldownDays", vkTopicCooldownDays);
        m.put("vkCardsEnabled", vkCardsEnabled);
        m.put("channelRequireSalary", channelRequireSalary);
        m.put("vkDigestMaxSize", vkDigestMaxSize);
        m.put("vkQueueMaxAgeHours", vkQueueMaxAgeHours);
        m.put("autoApproveScoreThreshold", autoApproveScoreThreshold);
        m.put("maxApproved", maxApproved);
        m.put("cooldownHours", cooldownHours);
        m.put("pipelineBatchSize", pipelineBatchSize);
        m.put("notificationsEnabled", notificationsEnabled);
        m.put("channelNotificationsEnabled", channelNotificationsEnabled);
        m.put("vkEnabled", vkEnabled);
        m.put("vkRadarEnabled", vkRadarEnabled);
        m.put("vkRadarSourceGroups", vkRadarSourceGroups);
        m.put("vkCommentModerationEnabled", vkCommentModerationEnabled);
        m.put("vkCommentModerationDryRun", vkCommentModerationDryRun);
        m.put("vkCommentModerationWhitelist", vkCommentModerationWhitelist);
        m.put("vkCommentModerationAutoThreshold", vkCommentModerationAutoThreshold);
        m.put("vkCommentModerationNotify", vkCommentModerationNotify);
        m.put("aiBatchSize", aiBatchSize);
        m.put("pipelineEnabled", pipelineEnabled);
        m.put("cardPrescreenBatchSize", cardPrescreenBatchSize);
        m.put("moderationMode", moderationMode);
        return m;
    }

    // ═══════ Валидаторы ═══════

    private int toInt(Object value, Map<String, String> errors, String key, int min, int max) {
        if (value instanceof Number n) {
            int v = n.intValue();
            if (v < min || v > max) {
                errors.put(key, String.format("Значение %d вне диапазона [%d, %d]", v, min, max));
                throw new IllegalArgumentException(errors.get(key));
            }
            return v;
        }
        if (value instanceof String s) {
            try {
                int v = Integer.parseInt(s.trim());
                if (v < min || v > max) {
                    errors.put(key, String.format("Значение %d вне диапазона [%d, %d]", v, min, max));
                    throw new IllegalArgumentException(errors.get(key));
                }
                return v;
            } catch (NumberFormatException e) {
                errors.put(key, "Нецелое число: " + s);
                throw new IllegalArgumentException(errors.get(key));
            }
        }
        errors.put(key, "Неверный тип: ожидается число");
        throw new IllegalArgumentException(errors.get(key));
    }

    private boolean toBool(Object value, Map<String, String> errors, String key) {
        if (value instanceof Boolean b) return b;
        if (value instanceof String s) {
            if ("true".equalsIgnoreCase(s)) return true;
            if ("false".equalsIgnoreCase(s)) return false;
        }
        errors.put(key, "Неверный тип: ожидается true/false");
        throw new IllegalArgumentException(errors.get(key));
    }

    private String toEnum(Object value, Map<String, String> errors, String key, String... allowed) {
        if (value instanceof String s) {
            String trimmed = s.trim();
            for (String a : allowed) {
                if (a.equals(trimmed)) return trimmed;
            }
        }
        errors.put(key, "Значение должно быть одним из: " + String.join(", ", allowed));
        throw new IllegalArgumentException(errors.get(key));
    }

    private String toCron(Object value, Map<String, String> errors, String key) {
        if (value instanceof String s) {
            String trimmed = s.trim();
            String[] parts = trimmed.split("\\s+");
            if (parts.length != 6) {
                errors.put(key, "Cron должен содержать 6 полей (сек мин час день месяц день_недели)");
                throw new IllegalArgumentException(errors.get(key));
            }
            return trimmed;
        }
        errors.put(key, "Неверный тип: ожидается строка cron");
        throw new IllegalArgumentException(errors.get(key));
    }

    /** Comma-separated numeric VK community ids, same bare-number format as VK_GROUP_ID
     *  (no leading "-") — empty is valid (radar has nothing to scan yet). */
    private String toCommunityIdList(Object value, Map<String, String> errors, String key) {
        if (value instanceof String s) {
            String trimmed = s.trim();
            if (trimmed.isEmpty()) return trimmed;
            for (String part : trimmed.split(",")) {
                if (!part.trim().matches("\\d+")) {
                    errors.put(key, "Ожидаются числовые ID сообществ через запятую, без минуса");
                    throw new IllegalArgumentException(errors.get(key));
                }
            }
            return trimmed;
        }
        errors.put(key, "Неверный тип: ожидается строка");
        throw new IllegalArgumentException(errors.get(key));
    }

    /** Comma-separated numeric VK user ids for the moderation whitelist — same format
     *  as toCommunityIdList, empty is valid (nobody whitelisted yet). */
    private String toUserIdList(Object value, Map<String, String> errors, String key) {
        if (value instanceof String s) {
            String trimmed = s.trim();
            if (trimmed.isEmpty()) return trimmed;
            for (String part : trimmed.split(",")) {
                if (!part.trim().matches("\\d+")) {
                    errors.put(key, "Ожидаются числовые ID пользователей через запятую");
                    throw new IllegalArgumentException(errors.get(key));
                }
            }
            return trimmed;
        }
        errors.put(key, "Неверный тип: ожидается строка");
        throw new IllegalArgumentException(errors.get(key));
    }

    // ═══════ Геттеры/сеттеры ═══════

    public int getMaxPerRun() { return maxPerRun; }
    public void setMaxPerRun(int v) { this.maxPerRun = v; }
    public int getScrapeMaxPerRun() { return scrapeMaxPerRun; }
    public void setScrapeMaxPerRun(int v) { this.scrapeMaxPerRun = v; }

    public String getDailyCron() { return dailyCron; }
    public void setDailyCron(String v) { this.dailyCron = v; }

    public int getMaxRetries() { return maxRetries; }
    public void setMaxRetries(int v) { this.maxRetries = v; }

    public int getScrapeDelayMs() { return scrapeDelayMs; }
    public void setScrapeDelayMs(int v) { this.scrapeDelayMs = v; }

    public int getScrapeWindowStartHour() { return scrapeWindowStartHour; }
    public void setScrapeWindowStartHour(int v) { this.scrapeWindowStartHour = v; }

    public int getScrapeWindowEndHour() { return scrapeWindowEndHour; }
    public void setScrapeWindowEndHour(int v) { this.scrapeWindowEndHour = v; }

    public int getAiRequestDelayMs() { return aiRequestDelayMs; }
    public void setAiRequestDelayMs(int v) { this.aiRequestDelayMs = v; }

    public int getHttpConnectTimeoutMs() { return httpConnectTimeoutMs; }
    public void setHttpConnectTimeoutMs(int v) { this.httpConnectTimeoutMs = v; }

    public int getHttpReadTimeoutMs() { return httpReadTimeoutMs; }
    public void setHttpReadTimeoutMs(int v) { this.httpReadTimeoutMs = v; }

    public int getScraperReadTimeoutMs() { return scraperReadTimeoutMs; }
    public void setScraperReadTimeoutMs(int v) { this.scraperReadTimeoutMs = v; }

    public int getMinScore() { return minScore; }
    /** Порог для канала; 0 означает «как у уведомлений» — разворачиваем здесь, чтобы вызывающие не гадали. */
    public int getChannelMinScore() { return channelMinScore > 0 ? channelMinScore : minScore; }
    public int getChannelMinScoreRaw() { return channelMinScore; }
    public void setChannelMinScore(int v) { this.channelMinScore = v; }
    public String getVkPublishWindows() { return vkPublishWindows; }
    public void setVkPublishWindows(String v) { this.vkPublishWindows = v; }
    public int getVkPostsPerWindow() { return vkPostsPerWindow; }
    public void setVkPostsPerWindow(int v) { this.vkPostsPerWindow = v; }
    public int getVkMinGapMinutes() { return vkMinGapMinutes; }
    public void setVkMinGapMinutes(int v) { this.vkMinGapMinutes = v; }
    public String getVkTimezone() { return vkTimezone; }
    public void setVkTimezone(String v) { this.vkTimezone = v; }
    public int getVkArticlesPerWeek() { return vkArticlesPerWeek; }
    public void setVkArticlesPerWeek(int v) { this.vkArticlesPerWeek = v; }
    public int getVkPollsPerWeek() { return vkPollsPerWeek; }
    public void setVkPollsPerWeek(int v) { this.vkPollsPerWeek = v; }
    public String getVkContentDays() { return vkContentDays; }
    public void setVkContentDays(String v) { this.vkContentDays = v; }
    public int getVkSeoArticlesPerWeek() { return vkSeoArticlesPerWeek; }
    public void setVkSeoArticlesPerWeek(int v) { this.vkSeoArticlesPerWeek = v; }
    public String getVkSeoDays() { return vkSeoDays; }
    public void setVkSeoDays(String v) { this.vkSeoDays = v; }
    public String getVkSeoTime() { return vkSeoTime; }
    public void setVkSeoTime(String v) { this.vkSeoTime = v; }
    public boolean isTgArticlesEnabled() { return tgArticlesEnabled; }
    public void setTgArticlesEnabled(boolean v) { this.tgArticlesEnabled = v; }
    public int getVkTopicCooldownDays() { return vkTopicCooldownDays; }
    public void setVkTopicCooldownDays(int v) { this.vkTopicCooldownDays = v; }
    public boolean isVkCardsEnabled() { return vkCardsEnabled; }
    public void setVkCardsEnabled(boolean v) { this.vkCardsEnabled = v; }
    public boolean isChannelRequireSalary() { return channelRequireSalary; }
    public void setChannelRequireSalary(boolean v) { this.channelRequireSalary = v; }
    public int getVkDigestMaxSize() { return vkDigestMaxSize; }
    public void setVkDigestMaxSize(int v) { this.vkDigestMaxSize = v; }
    public int getVkQueueMaxAgeHours() { return vkQueueMaxAgeHours; }
    public void setVkQueueMaxAgeHours(int v) { this.vkQueueMaxAgeHours = v; }
    public void setMinScore(int v) { this.minScore = v; }

    public int getAutoApproveScoreThreshold() { return autoApproveScoreThreshold; }
    public void setAutoApproveScoreThreshold(int v) { this.autoApproveScoreThreshold = v; }

    public int getMaxApproved() { return maxApproved; }
    public void setMaxApproved(int v) { this.maxApproved = v; }

    public int getCooldownHours() { return cooldownHours; }
    public void setCooldownHours(int v) { this.cooldownHours = v; }

    public int getPipelineBatchSize() { return pipelineBatchSize; }
    public void setPipelineBatchSize(int v) { this.pipelineBatchSize = v; }

    public boolean isNotificationsEnabled() { return notificationsEnabled; }
    public void setNotificationsEnabled(boolean v) { this.notificationsEnabled = v; }

    public boolean isChannelNotificationsEnabled() { return channelNotificationsEnabled; }
    public void setChannelNotificationsEnabled(boolean v) { this.channelNotificationsEnabled = v; }

    public boolean isVkEnabled() { return vkEnabled; }
    public void setVkEnabled(boolean v) { this.vkEnabled = v; }

    public boolean isVkRadarEnabled() { return vkRadarEnabled; }
    public void setVkRadarEnabled(boolean v) { this.vkRadarEnabled = v; }

    public String getVkRadarSourceGroups() { return vkRadarSourceGroups; }
    public void setVkRadarSourceGroups(String v) { this.vkRadarSourceGroups = v; }

    public boolean isVkCommentModerationEnabled() { return vkCommentModerationEnabled; }
    public void setVkCommentModerationEnabled(boolean v) { this.vkCommentModerationEnabled = v; }

    public boolean isVkCommentModerationDryRun() { return vkCommentModerationDryRun; }
    public void setVkCommentModerationDryRun(boolean v) { this.vkCommentModerationDryRun = v; }

    public String getVkCommentModerationWhitelist() { return vkCommentModerationWhitelist; }
    public void setVkCommentModerationWhitelist(String v) { this.vkCommentModerationWhitelist = v; }

    public int getVkCommentModerationAutoThreshold() { return vkCommentModerationAutoThreshold; }
    public void setVkCommentModerationAutoThreshold(int v) { this.vkCommentModerationAutoThreshold = v; }

    public boolean isVkCommentModerationNotify() { return vkCommentModerationNotify; }
    public void setVkCommentModerationNotify(boolean v) { this.vkCommentModerationNotify = v; }

    public int getAiBatchSize() { return aiBatchSize; }
    public void setAiBatchSize(int v) { this.aiBatchSize = v; }

    public boolean isPipelineEnabled() { return pipelineEnabled; }
    public void setPipelineEnabled(boolean v) { this.pipelineEnabled = v; }

    public int getCardPrescreenBatchSize() { return cardPrescreenBatchSize; }
    public void setCardPrescreenBatchSize(int v) { this.cardPrescreenBatchSize = v; }

    public String getModerationMode() { return moderationMode; }
    public void setModerationMode(String v) { this.moderationMode = v; }
    public boolean isModerationAuto() { return "auto".equals(moderationMode); }

    // ═══════ Дескриптор для UI ═══════

    public static class SettingDescriptor {
        public String key;
        public String label;
        public String description;
        public String type; // "number", "boolean", "cron"
        public Integer min;
        public Integer max;
        public Object currentValue;

        public static SettingDescriptor of(String key, String label, String description,
                                            String type, Integer min, Integer max, Object currentValue) {
            SettingDescriptor d = new SettingDescriptor();
            d.key = key;
            d.label = label;
            d.description = description;
            d.type = type;
            d.min = min;
            d.max = max;
            d.currentValue = currentValue;
            return d;
        }
    }
}
