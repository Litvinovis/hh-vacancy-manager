package com.hh.gui.service;

import com.hh.gui.ai.AiMetrics;
import com.hh.gui.ai.VacancyAiAnalyzer;
import com.hh.gui.client.ScraperClient;
import com.hh.gui.client.ScraperClient.ScrapeResult;
import com.hh.gui.client.TelegramClient;
import com.hh.gui.config.FeatureFlags;
import com.hh.gui.config.RuntimeConfig;
import com.hh.gui.model.SearchConfig;
import com.hh.gui.model.SearchJob;
import com.hh.gui.model.Vacancy;
import com.hh.gui.repository.SearchRepository;
import com.hh.gui.repository.VacancyRepository;
import com.hh.gui.util.DedupKeys;
import com.hh.gui.util.SalaryFormatter;
import com.hh.gui.util.TelegramPostParser;
import com.hh.gui.util.VacancyPostFormatter;
import com.hh.gui.util.TextSimilarity;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Duration;
import java.time.Instant;
import java.util.*;
import java.util.stream.Collectors;

/**
 * Pipeline for a single (person, search) job: discover new vacancies (delegated to
 * {@link VacancyDiscovery} — RSS, a saved hh.ru search URL, or public Telegram
 * channels) → scrape full content for pending ones (via the headless-browser
 * sidecar, see ScraperClient) → AI-analyze scraped-but-unanalyzed ones → notify,
 * with the actual channel/queue delivery delegated to {@link ChannelPublisher}.
 *
 * Each method takes one SearchJob at a time; iterating over all configured
 * jobs is the caller's job (PipelineScheduler for the scheduled run,
 * PipelineController for manual triggers) since different jobs can't be
 * batched together — their AI scoring criteria differ.
 */
@Service
public class VacancyPipelineService {

    private static final Logger log = LoggerFactory.getLogger(VacancyPipelineService.class);

    // Ufa's administrative districts + well-known microdistricts — best-effort text
    // match; the scraped page has no single structured "district" field, only
    // city + street, so we still need to look for these in the free text.
    private static final List<String> DISTRICTS = List.of(
        "Шакша", "Калининский", "Орджоникидзевский", "Кировский", "Ленинский",
        "Октябрьский", "Советский", "Демский");

    private final ScraperClient scraperClient;
    private final VacancyAiAnalyzer aiAnalyzer;
    private final VacancyRepository vacancyRepo;
    private final TelegramNotifier telegramNotifier;
    private final RuntimeConfig runtimeConfig;
    private final AiMetrics metrics;
    private final TelegramMetrics telegramMetrics;
    private final ChannelPublisher channelPublisher;
    private final VacancyDiscovery discovery;
    private final ScrapeCooldown scrapeCooldown;
    private final FeatureFlags featureFlags;
    private final SubscriptionService subscriptionService;
    private final ModerationService moderationService;

    // Used by getBatchSize() below, at actual call time — by then this bean is fully
    // constructed and this field-injected @Value is populated, unlike the constructor
    // (see the removed pipelineBatchSize/notificationsEnabled/channelNotificationsEnabled
    // seeding that used to live here: @Value fields aren't injected until AFTER the
    // constructor runs, so reading them there silently read Java's default (0/false),
    // clobbering whatever RuntimeConfig.loadFromFile() had already restored from
    // runtime-config.json moments earlier in the SAME boot — confirmed live: a
    // channelNotificationsEnabled=true saved via the settings API reverted to false on
    // every restart. RuntimeConfig's own persistence (load on @PostConstruct, save on
    // every settings-API update) is the single source of truth for these now.
    @Value("${app.pipeline.batch-size:10}")
    private int batchSizeDefault;

    public VacancyPipelineService(ScraperClient scraperClient, VacancyAiAnalyzer aiAnalyzer,
                                   VacancyRepository vacancyRepo, TelegramNotifier telegramNotifier,
                                   RuntimeConfig runtimeConfig, AiMetrics metrics, FeatureFlags featureFlags,
                                   SubscriptionService subscriptionService,
                                   TelegramMetrics telegramMetrics, ChannelPublisher channelPublisher,
                                   VacancyDiscovery discovery, ScrapeCooldown scrapeCooldown,
                                   ModerationService moderationService) {
        this.scraperClient = scraperClient;
        this.aiAnalyzer = aiAnalyzer;
        this.vacancyRepo = vacancyRepo;
        this.telegramNotifier = telegramNotifier;
        this.runtimeConfig = runtimeConfig;
        this.metrics = metrics;
        this.subscriptionService = subscriptionService;
        this.featureFlags = featureFlags;
        this.telegramMetrics = telegramMetrics;
        this.channelPublisher = channelPublisher;
        this.discovery = discovery;
        this.scrapeCooldown = scrapeCooldown;
        this.moderationService = moderationService;
    }

    public boolean isNotificationsEnabled() { return runtimeConfig.isNotificationsEnabled(); }
    public void setNotificationsEnabled(boolean enabled) { runtimeConfig.setNotificationsEnabled(enabled); }

    public boolean isChannelNotificationsEnabled() { return runtimeConfig.isChannelNotificationsEnabled(); }
    public void setChannelNotificationsEnabled(boolean enabled) { runtimeConfig.setChannelNotificationsEnabled(enabled); }
    public boolean isAiRateLimited() { return aiAnalyzer.isRateLimited(); }
    public long getAiCooldownUntil() { return aiAnalyzer.getRateLimitCooldownUntil(); }

    private int getBatchSize() {
        return runtimeConfig.getPipelineBatchSize() > 0 ? runtimeConfig.getPipelineBatchSize() : batchSizeDefault;
    }

    /**
     * Сколько строк брать из БД на один шаг анализа — кратно размеру AI-пакета. При
     * pipelineBatchSize=10 и aiBatchSize=8 выборка из 10 уходила двумя вызовами, 8 + 2, и
     * второй платил полный набор инструкций (~1–1,5 тыс. токенов) ради двух вакансий —
     * в логах это пакеты «8-10». Теперь берётся 8, остаток ждёт следующего шага.
     */
    int analysisFetchSize() {
        int pipeline = getBatchSize();
        int ai = runtimeConfig.getAiBatchSize();
        if (ai <= 0 || pipeline <= ai) return pipeline;
        return pipeline - pipeline % ai;
    }

    /**
     * One lock per (person, search) job, so the same job can never run twice at once.
     *
     * PipelineJobRunner already serializes MANUAL runs against each other, but the
     * scheduler is a separate caller and overlaps them freely — and with virtual threads
     * enabled the scheduler itself runs its trigger tasks concurrently. Two runs of one
     * job both call findUnnotifiedApproved, both see the same notified=0 rows (the send
     * to Telegram happens between that SELECT and markNotified, and takes seconds), and
     * both publish them: duplicate posts in the channel that no dedup pass can catch,
     * since dedup works within one batch and these are two independent batches. The
     * wasted double scrape and double AI spend come free with it.
     *
     * The second caller skips rather than waits: a manual trigger blocking for the
     * minutes a scheduled run takes would look like a hung request, and the work is
     * about to be redone on the next tick anyway.
     */
    private final java.util.concurrent.ConcurrentMap<String, java.util.concurrent.locks.ReentrantLock> jobLocks =
        new java.util.concurrent.ConcurrentHashMap<>();

    private java.util.concurrent.locks.ReentrantLock lockFor(SearchJob job) {
        // \u0000 can't occur in a person or search name, so the composite key is unambiguous.
        String key = job.personName + "\u0000" + job.searchName;
        return jobLocks.computeIfAbsent(key, k -> new java.util.concurrent.locks.ReentrantLock());
    }

    /**
     * Full pipeline for one job: discover → scrape → AI-analyze → notify.
     * Manual-trigger entry point — analyzes whatever is pending immediately.
     */
    public PipelineResult runFullPipeline(SearchJob job) {
        return runFullPipeline(job, false);
    }

    /**
     * Same pipeline with the scheduler's batching behavior: with deferSmallAiBatches
     * the AI step lets a small fresh backlog accumulate instead of paying the fixed
     * prompt overhead (profile, rubric, format — ~500 tokens) for a 1-2-vacancy batch
     * on every 10-minute tick (see shouldDeferAnalysis).
     */
    public PipelineResult runFullPipeline(SearchJob job, boolean deferSmallAiBatches) {
        java.util.concurrent.locks.ReentrantLock lock = lockFor(job);
        if (!lock.tryLock()) {
            log.info("Пайплайн {} · {} уже выполняется — параллельный запуск пропущен", job.personName, job.searchName);
            PipelineResult skippedResult = new PipelineResult();
            skippedResult.skipped = true;
            return skippedResult;
        }
        try {
            return runFullPipelineLocked(job, deferSmallAiBatches);
        } finally {
            lock.unlock();
        }
    }

    /**
     * Длительность шага прогона в метрику pipeline_step_seconds{source,step}. Прогоны идут не
     * через @Scheduled, а через SchedulingConfigurer, и Spring их не замеряет — сколько
     * длится скрейп или анализ, раньше было видно только по разнице меток времени в логе.
     */
    private int timed(String source, String step, java.util.function.IntSupplier body) {
        long start = System.nanoTime();
        try {
            return body.getAsInt();
        } finally {
            metrics.recordPipelineStep(source, step, System.nanoTime() - start);
        }
    }

    /** Protected only as the seam VacancyPipelineServiceTest uses to assert mutual exclusion. */
    protected PipelineResult runFullPipelineLocked(SearchJob job, boolean deferSmallAiBatches) {
        log.info("=== Пайплайн: {} · {} ===", job.personName, job.searchName);

        // Discovery — только сохранённая ссылка hh.ru (и Telegram-каналы, отдельным
        // расписанием): RSS-сбор удалён 24.10.2026 — узкий проход из 20 карточек без
        // текста, всё, что от него было нужно, давно покрывает поиск по ссылке. Без
        // ссылки manual "run" раньше молча не собирал ничего — оставляем явный лог.
        int discovered;
        if (job.sourceUrl != null && !job.sourceUrl.isBlank()) {
            discovered = timed("url", "discover", () -> discovery.fromUrl(job, job.sourceUrl, VacancyDiscovery.MAX_URL_SEARCH_PAGES, urlScrapeBacklogCap()));
            log.info("Шаг 1 по ссылке ({} · {}): {} новых вакансий", job.personName, job.searchName, discovered);
        } else {
            discovered = 0;
            log.info("Шаг 1 ({} · {}): нет сохранённой ссылки hh.ru — сбор пропущен", job.personName, job.searchName);
        }

        int scraped = timed("url", "scrape", () -> scrapePending(job));
        log.info("Шаг 2 ({} · {}): скрейпинг обработал {} записей", job.personName, job.searchName, scraped);

        int analyzed;
        if (deferSmallAiBatches && shouldDeferAnalysis(job)) {
            analyzed = 0;
        } else {
            analyzed = timed("url", "analyze", () -> analyzePending(job, runtimeConfig.getMaxPerRun()));
            log.info("Шаг 3 ({} · {}): {} вакансий проанализировано AI", job.personName, job.searchName, analyzed);
        }

        List<Vacancy> approved = vacancyRepo.findUnnotifiedApproved(
            job.personName, job.searchName, runtimeConfig.getMinScore(), runtimeConfig.getMaxApproved());
        log.info("Шаг 4 ({} · {}): {} одобренных неуведомлённых", job.personName, job.searchName, approved.size());

        if (!approved.isEmpty()) {
            sendReport(approved, job);
        }

        PipelineResult result = new PipelineResult();
        result.collected = discovered;
        result.newVacancies = discovered;
        result.analyzed = analyzed;
        result.approved = approved.size();
        return result;
    }

    // Scheduler-path batching: don't pay a full prompt's fixed overhead for a couple of
    // fresh rows — they'll be joined by more within the hour (the pipeline ticks every
    // ~10 minutes). Analysis proceeds once the backlog reaches a full AI batch OR the
    // oldest waiting row has waited this long, whichever comes first, so nothing can
    // starve. Manual triggers bypass this entirely.
    private static final long AI_ACCUMULATE_MAX_WAIT_MS = 60L * 60 * 1000;

    private boolean shouldDeferAnalysis(SearchJob job) {
        VacancyRepository.PendingStats stats = vacancyRepo.pendingStats(job.personName, job.searchName);
        if (stats.count() == 0 || stats.count() >= analysisFetchSize()) return false;
        try {
            Instant oldest = Instant.parse(stats.oldestWaitingSince());
            if (oldest.plusMillis(AI_ACCUMULATE_MAX_WAIT_MS).isBefore(Instant.now())) return false;
        } catch (Exception e) {
            return false; // unparsable timestamp — analyze rather than risk starving the row
        }
        log.info("Шаг 3 ({} · {}): отложен — копим пакет ({} из {} вакансий, старейшая ждёт < часа)",
            job.personName, job.searchName, stats.count(), analysisFetchSize());
        return true;
    }

    // Safety cap on how many search-result pages a single manual "discover from URL"
    // trigger will walk — each page is a real browser navigation through the sidecar's
    // MIN_DELAY_MS throttle, so an unbounded loop here could turn one click into a
    // multi-minute crawl. Callers can ask for fewer; they can't ask for more.
    

    /**
     * EXPERIMENTAL, manual-trigger only — discover-then-score a job's candidates
     * from an hh.ru search-results URL the user built themselves (via hh.ru's own
     * filter UI) instead of the job's configured RSS queries. Never called from
     * PipelineScheduler. See ScraperClient.searchByUrl for why: RSS caps at 20
     * results with no pagination, this gets ~50/page with real pagination.
     */
    public PipelineResult runFullPipelineFromUrl(SearchJob job, String url, int maxPages) {
        java.util.concurrent.locks.ReentrantLock lock = lockFor(job);
        if (!lock.tryLock()) {
            log.info("Поиск по ссылке {} · {} уже выполняется — параллельный запуск пропущен",
                job.personName, job.searchName);
            PipelineResult skippedResult = new PipelineResult();
            skippedResult.skipped = true;
            return skippedResult;
        }
        try {
            return runFullPipelineFromUrlLocked(job, url, maxPages);
        } finally {
            lock.unlock();
        }
    }

    private PipelineResult runFullPipelineFromUrlLocked(SearchJob job, String url, int maxPages) {
        log.info("=== Пайплайн по ссылке: {} · {} ({}) ===", job.personName, job.searchName, url);

        int discovered = timed("url", "discover", () -> discovery.fromUrl(job, url, maxPages, urlScrapeBacklogCap()));
        log.info("Шаг 1 по ссылке ({} · {}): {} новых вакансий", job.personName, job.searchName, discovered);

        int scraped = timed("url", "scrape", () -> scrapePending(job));
        log.info("Шаг 2 ({} · {}): скрейпинг обработал {} записей", job.personName, job.searchName, scraped);

        int analyzed = timed("url", "analyze", () -> analyzePending(job, runtimeConfig.getMaxPerRun()));
        log.info("Шаг 3 ({} · {}): {} вакансий проанализировано AI", job.personName, job.searchName, analyzed);

        List<Vacancy> approved = vacancyRepo.findUnnotifiedApproved(
            job.personName, job.searchName, runtimeConfig.getMinScore(), runtimeConfig.getMaxApproved());
        log.info("Шаг 4 ({} · {}): {} одобренных неуведомлённых", job.personName, job.searchName, approved.size());

        if (!approved.isEmpty()) {
            sendReport(approved, job);
        }

        PipelineResult result = new PipelineResult();
        result.collected = discovered;
        result.newVacancies = discovered;
        result.analyzed = analyzed;
        result.approved = approved.size();
        return result;
    }


    // Подпитка очереди канала: минимум один батч в час; на каждые TOP_UP_PER_BACKLOG
    // одобренных в хвосте — ещё по одной вакансии, но не больше TOP_UP_MAX_PER_HOUR
    // (пост каждые три минуты — предел, после которого лента канала превращается в шум).
    static final int TOP_UP_MIN_PER_HOUR = ChannelPublisher.PUBLISH_BATCH_SIZE;
    static final int TOP_UP_MAX_PER_HOUR = 20;
    static final int TOP_UP_PER_BACKLOG = 10;

    /**
     * Подпитка очереди публикации в канал между прогонами поиска. Сам прогон идёт раз в
     * несколько часов и ставит в очередь не больше maxApproved — очередь вычерпывается за
     * час, и канал молчит до следующего прогона (22.09.2026: посты в 07, 08, 09, потом
     * тишина до 13:27, при 194 одобренных 80+ в ожидании). Здесь — тот же «Шаг 4», но
     * только когда очередь пуста, и размер порции зависит от хвоста: чем больше одобренных
     * ждёт, тем больше уходит за час ({@link #adaptiveTopUpLimit}). Темп публикации внутри
     * часа задаёт {@link ChannelPublisher#enqueue} — батчи по 5 с паузой, которая сама
     * сжимается при глубокой очереди. Все фильтры sendReport (планка канала, качество,
     * дедуп) действуют как обычно.
     *
     * Возвращает число вакансий, отданных в sendReport; 0 — очередь не пуста, поиск не
     * канальный/без темпа, кандидатов нет или пайплайн этого поиска сейчас выполняется.
     */
    public int topUpChannelQueue(SearchJob job) {
        if (!job.publicFormat || job.publishPaceMinutes == null || job.publishPaceMinutes <= 0) return 0;
        if (vacancyRepo.countQueued(job.searchId) > 0) return 0;
        java.util.concurrent.locks.ReentrantLock lock = lockFor(job);
        if (!lock.tryLock()) return 0;
        try {
            int resolved = vacancyRepo.resolvePublishedDuplicates(job.personName, job.searchName);
            if (resolved > 0) {
                log.info("Подпитка очереди канала ({} · {}): закрыто {} дублей уже опубликованных вакансий",
                    job.personName, job.searchName, resolved);
            }
            int backlog = vacancyRepo.countApprovedBacklog(job.personName, job.searchName, runtimeConfig.getChannelMinScore());
            int limit = adaptiveTopUpLimit(backlog);
            List<Vacancy> approved = vacancyRepo.findUnnotifiedApproved(
                job.personName, job.searchName, runtimeConfig.getMinScore(), limit);
            if (approved.isEmpty()) return 0;
            log.info("Подпитка очереди канала ({} · {}): хвост {} → порция {}, взято {}",
                job.personName, job.searchName, backlog, limit, approved.size());
            sendReport(approved, job);
            return approved.size();
        } finally {
            lock.unlock();
        }
    }

    /** Сколько вакансий отдать в очередь за этот час при таком хвосте одобренных. */
    static int adaptiveTopUpLimit(int backlog) {
        int extra = Math.max(0, backlog) / TOP_UP_PER_BACKLOG;
        return Math.max(TOP_UP_MIN_PER_HOUR, Math.min(TOP_UP_MAX_PER_HOUR, TOP_UP_MIN_PER_HOUR + extra));
    }

    /**
     * EXPERIMENTAL, manual-trigger only (see runFullPipelineFromUrl for the analogous
     * hh.ru-URL feature) — reads configured public Telegram channels via the tg-scraper
     * sidecar and turns their posts into candidates through one of two paths:
     *
     * Path A: the post links to an hh.ru vacancy — extract the hh_id and save a normal
     * scrape-pending stub, exactly like RSS/URL discovery. Reuses the whole existing
     * scrape+AI pipeline unchanged; the Telegram post was just how this hh_id was found.
     *
     * Path B: no first-party link — the channel post IS the only source. Save it with
     * scrape_status='ok' straight away (there's nothing to scrape) and let the normal
     * AI analysis step pick it up next. source="telegram" distinguishes these from hh.
     *
     * Only hh.ru links are recognized for Path A today — a superjob.ru or avito.ru link
     * in a post falls through to Path B (treated as original content) since neither has
     * a scraper wired up yet.
     */
    public PipelineResult runFullPipelineFromTelegram(SearchJob job, List<String> channels) {
        java.util.concurrent.locks.ReentrantLock lock = lockFor(job);
        if (!lock.tryLock()) {
            log.info("Telegram-поиск {} · {} уже выполняется — параллельный запуск пропущен",
                job.personName, job.searchName);
            PipelineResult skippedResult = new PipelineResult();
            skippedResult.skipped = true;
            return skippedResult;
        }
        try {
            int discovered = timed("telegram", "discover", () -> discovery.fromTelegram(job, channels));
            log.info("Шаг 1 Telegram ({} · {}): {} новых кандидатов", job.personName, job.searchName, discovered);

            int scraped = timed("telegram", "scrape", () -> scrapePending(job));
            log.info("Шаг 2 ({} · {}): скрейпинг обработал {} записей", job.personName, job.searchName, scraped);

            int analyzed = timed("telegram", "analyze", () -> analyzePending(job, runtimeConfig.getMaxPerRun()));
            log.info("Шаг 3 ({} · {}): {} вакансий проанализировано AI", job.personName, job.searchName, analyzed);

            List<Vacancy> approved = vacancyRepo.findUnnotifiedApproved(
                job.personName, job.searchName, runtimeConfig.getMinScore(), runtimeConfig.getMaxApproved());
            log.info("Шаг 4 ({} · {}): {} одобренных неуведомлённых", job.personName, job.searchName, approved.size());

            if (!approved.isEmpty()) {
                sendReport(approved, job);
            }

            PipelineResult result = new PipelineResult();
            result.collected = discovered;
            result.newVacancies = discovered;
            result.analyzed = analyzed;
            result.approved = approved.size();
            return result;
        } finally {
            lock.unlock();
        }
    }


    // Failure reasons about just THAT one vacancy, not the rest of the batch: "not_found"/
    // "archived" (posting gone), "no_job_posting_data" (page didn't render as expected),
    // "http_403" (hh.ru's per-vacancy access restriction — verified live: some hh_ids 403
    // consistently while neighbours in the same session scraped fine). A DDoS-Guard session
    // block is reported separately as "blocked" (site-wide). Everything else is site-wide —
    // the next attempt is just as likely to fail. Backstop: a burst of 403s still bails out
    // (guards against a rate-limit that doesn't carry the DDoS-Guard signature) — but only
    // 'hh' (freshly discovered) rows count toward that trip wire (see LEGACY_SOURCE below):
    // a live incident (2026-07-20/21) showed the v1 archive re-import routinely surfaces
    // clusters of genuinely dead, months-old postings that tripped this backstop 7 times in
    // one morning for no real reason. A true rate limit still shows up on fresh postings,
    // which this catches at full sensitivity.
    // bad_hh_id — неверный идентификатор конкретной записи, а не блокировка сайта:
    // будучи «общей» ошибкой, он останавливал актуализацию целиком.
    private static final Set<String> PER_VACANCY_FAILURE_REASONS = Set.of("not_found", "no_job_posting_data", "http_403", "archived", "bad_hh_id");
    private static final String LEGACY_SOURCE = "hh-legacy";
    // CONSECUTIVE 403s, not a per-run total. It used to be a flat 8 anywhere in the run,
    // which was a sane anomaly threshold back when a run was 30 rows — but roughly one
    // posting in five 403s as a matter of course (measured 06-08.09: 216 distinct vacancies
    // out of ~1140 scraped), so once maxPerRun went to 150 the counter filled up from the
    // base rate alone and the guard fired on healthy runs. Live example, run of 08.09 04:00:
    // three 403s at 04:03, three more at 04:04, one at 04:14, one at 04:34 — the eighth
    // arrived after 31 minutes and 132 successfully scraped vacancies, dropped the remaining
    // 18 rows and froze all scraping for the next half hour, killing the 05:00 run too.
    // A real block doesn't look like that: it refuses everything, back to back. Longest
    // natural streak in those three days was 3-4; a genuine rate-limit ran to the old cap.
    private static final int MAX_CONSECUTIVE_HTTP_403 = 6;
    private static final int MAX_CONSECUTIVE_SCRAPE_FAILURES = 3;
    // Per-vacancy failed attempts (page loads with no JobPosting data) before a row
    // stops being re-queued — without a cap, permanently broken rows sat at the front
    // of the created_at-ordered scrape queue and ate scraper time on every run.
    private static final int MAX_SCRAPE_ATTEMPTS = 5;

    // After a site-wide bail-out (hh.ru blocking / sidecar down), freeze ALL scraping
    // for a while instead of hammering again on the very next 10-minute run — from an
    // anti-bot's perspective, retrying a blocked session on a fixed short interval is
    // exactly what a bot does. Backoff doubles per consecutive bail-out, capped.

    private static boolean isSiteWideFailure(String reason) {
        return reason != null && !PER_VACANCY_FAILURE_REASONS.contains(reason);
    }




    /**
     * Scrape full content for rows still pending (or previously failed) for this job.
     * Reuses already-scraped content for the same hh_id if a different (person,
     * search) already fetched it, instead of hitting the scraper sidecar again.
     *
     * Bails out early after several consecutive site-wide failures (see isSiteWideFailure)
     * instead of grinding through the rest of the batch — each scrape can block for up to
     * the configured HTTP read timeout, so a genuinely down/hung sidecar, or hh.ru itself
     * blocking/rate-limiting the scraping session, could otherwise stall this step for
     * maxPerRun × timeout (worst case, well over an hour), failing every single attempt.
     * Unscraped rows are simply left 'pending' and picked up on the next run.
     */
    private int scrapePending(SearchJob job) {
        if (scrapeCooldown.isCoolingDown()) {
            log.info("Скрейпинг ({} · {}) пропущен — заморожен после блокировки ещё {} мин",
                job.personName, job.searchName, scrapeCooldown.remainingMinutes());
            return 0;
        }
        int count = 0;
        int consecutiveFailures = 0;
        int consecutive403 = 0;
        int sidecarCalls = 0;
        boolean anyAttemptIncrement = false;
        List<Vacancy> pending = vacancyRepo.findScrapePending(job.personName, job.searchName,
            scrapeLimitForThisRun(), MAX_SCRAPE_ATTEMPTS);
        for (Vacancy v : pending) {
            // The cooldown may have been engaged by a PARALLEL run (scheduler vs manual
            // trigger) after this loop already started — the entry check above won't
            // catch that, and this thread would keep hammering a blocked session.
            if (scrapeCooldown.isCoolingDown()) {
                log.info("Скрейпинг ({} · {}) прерван — другой запуск словил блокировку, осталось {} вакансий",
                    job.personName, job.searchName, pending.size() - count);
                break;
            }
            Optional<Vacancy> existing = vacancyRepo.findFirstScrapedByHhId(v.getHhId());
            if (existing.isEmpty()) {
                // Cross-city fallback — same real posting, different hh_id per city listing.
                existing = vacancyRepo.findFirstScrapedByDedupKey(v.getDedupKey());
            }
            if (existing.isPresent() && !existing.get().getId().equals(v.getId())) {
                copyScraped(existing.get(), v);
                vacancyRepo.updateScraped(v);
                count++;
                consecutiveFailures = 0;
                continue;
            }

            // Пейсинг (scrapeDelayMs): страницы грузились вплотную друг к другу, и почти
            // каждый прогон обрывался на восьмом 403 (см. MAX_HTTP_403_PER_RUN) с получасовой
            // заморозкой следом. Пауза стоит только перед реальным обращением к сайдкару —
            // ветка переиспользования выше до hh.ru не доходит, тормозить её незачем.
            int delayMs = runtimeConfig.getScrapeDelayMs();
            if (sidecarCalls > 0 && delayMs > 0) {
                try {
                    Thread.sleep(delayMs);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    log.warn("Скрейпинг ({} · {}) прерван во время паузы — осталось {} вакансий",
                        job.personName, job.searchName, pending.size() - count);
                    break;
                }
            }
            sidecarCalls++;
            ScrapeResult r = scraperClient.scrape(v.getHhId());
            if (r.ok()) {
                applyScrapeResult(v, r);
                v.setScrapeStatus("ok");
                consecutiveFailures = 0;
                consecutive403 = 0;
                scrapeCooldown.onSuccess();
            } else {
                // archived is terminal like not_found — the posting exists but is closed;
                // retrying the scrape will never make it analyzable.
                v.setScrapeStatus("not_found".equals(r.reason()) || "archived".equals(r.reason()) ? "not_found" : "failed");
                log.warn("Скрейпинг {} ({} · {}) не удался: {}", v.getHhId(), job.personName, job.searchName, r.reason());
                if (isSiteWideFailure(r.reason())) {
                    consecutiveFailures++;
                } else {
                    consecutiveFailures = 0;
                    // Uses up this row's own retry budget only for failures that are
                    // about THIS page (see findScrapePending) — a blocked session or
                    // a downed sidecar shouldn't burn any vacancy's attempts.
                    if (!"not_found".equals(r.reason())) {
                        vacancyRepo.incrementScrapeAttempts(v.getId());
                        anyAttemptIncrement = true;
                    }
                }
                // Backstop (see PER_VACANCY_FAILURE_REASONS): individually a 403 is that
                // one posting restricted, but an unbroken run of them smells like a
                // rate-limit the sidecar couldn't attribute to DDoS-Guard. Any other
                // outcome proves the page still loads for us and clears the streak;
                // legacy-sourced rows leave it untouched rather than clearing it (see
                // LEGACY_SOURCE) — months-old archived postings 403 in clusters, and a
                // batch mixing them with fresh rows must not keep resetting the guard.
                if ("http_403".equals(r.reason())) {
                    if (!LEGACY_SOURCE.equals(v.getSource()) && ++consecutive403 >= MAX_CONSECUTIVE_HTTP_403) {
                        vacancyRepo.updateScraped(v);
                        count++;
                        scrapeCooldown.enter();
                        log.warn("Скрейпинг ({} · {}) остановлен: {} http_403 подряд — похоже на блокировку, оставшиеся {} вакансий останутся в очереди",
                            job.personName, job.searchName, consecutive403, pending.size() - count);
                        break;
                    }
                } else {
                    consecutive403 = 0;
                }
            }
            vacancyRepo.updateScraped(v);
            count++;

            if (consecutiveFailures >= MAX_CONSECUTIVE_SCRAPE_FAILURES) {
                scrapeCooldown.enter();
                log.warn("Скрейпинг ({} · {}) остановлен после {} подряд ошибок — сайдкар недоступен или hh.ru блокирует запросы, оставшиеся {} вакансий останутся в очереди",
                    job.personName, job.searchName, consecutiveFailures, pending.size() - count);
                break;
            }
        }
        if (anyAttemptIncrement) {
            int exhausted = vacancyRepo.markScrapeExhausted(job.personName, job.searchName, MAX_SCRAPE_ATTEMPTS);
            if (exhausted > 0) {
                log.warn("Скрейпинг ({} · {}): {} вакансий помечено 'error' — исчерпан лимит попыток скрейпинга",
                    job.personName, job.searchName, exhausted);
            }
        }
        return count;
    }

    // Freshness re-check pacing (see checkVacancyFreshness): a 7-day cadence over the
    // ~3.6k 'yes' postings needs ~520 checks/day; 5 per 10-minute scheduler tick caps
    // at ~720/day — enough headroom, spread perfectly evenly, and each page load still
    // goes through the sidecar's human-paced queue. No bursts an anti-bot could latch onto.
    static final int FRESHNESS_RECHECK_DAYS = 7;
    public static final int FRESHNESS_BATCH_PER_TICK = 5;
    private static final int FRESHNESS_CONNECTION_RETRIES = 2;

    /**
     * Re-verifies that approved ('yes') postings are still live on hh.ru — they get
     * archived and deleted all the time, and a dead posting in the UI or a Telegram
     * report wastes the reader's attention. Each posting is re-checked at most once
     * per FRESHNESS_RECHECK_DAYS, oldest-confirmation first (expired valid_through
     * jumps the queue — see findDueFreshnessCheck).
     *
     * Yields to a blocked/cooling-down scraper, but NOT to the size of the scrape
     * queue. It used to skip whenever more than a handful of rows still awaited their
     * first scrape — twice now that gate turned into permanent starvation, because it
     * assumed a backlog the sidecar drains "in minutes". It doesn't: a URL search that
     * discovers more rows per run than maxPerRun scrapes leaves a queue that only ever
     * grows (measured live: 1001 rows waiting, oldest 7 days old, and 0 of 29943
     * postings ever freshness-checked — every dead posting still showing as live).
     * FRESHNESS_BATCH_PER_TICK is the real throttle and is what keeps this cheap:
     * 5 page loads per 10-minute tick is a few percent of sidecar capacity, and
     * scrapePending still runs first within the same tick.
     */
    public FreshnessResult checkVacancyFreshness(int limit) {
        FreshnessResult result = new FreshnessResult();
        if (scrapeCooldown.isCoolingDown()) return result;

        List<Vacancy> due = vacancyRepo.findDueFreshnessCheck(FRESHNESS_RECHECK_DAYS, limit);
        for (Vacancy v : due) {
            if (scrapeCooldown.isCoolingDown()) break; // a parallel run may have hit a block mid-loop
            ScrapeResult r = scrapeFreshness(v.getHhId());
            if (r.ok()) {
                // Alive — refresh the content too: salary/description edits are common.
                applyScrapeResult(v, r);
                v.setScrapeStatus("ok");
                vacancyRepo.updateScraped(v);
                vacancyRepo.markFreshnessChecked(v.getId());
                vacancyRepo.clearFreshness403(v.getId());
                result.alive++;
                scrapeCooldown.onSuccess();
            } else if ("http_403".equals(r.reason())) {
                // Даже повторный 403 не подтверждает закрытие: hh.ru может отказать и для живой вакансии.
                // Сохраняем один такой исход до успешной проверки, чтобы не раздувать историю.
                if (vacancyRepo.hadFreshness403Before(v.getId(), Instant.now())) {
                    vacancyRepo.markFreshnessChecked(v.getId());
                } else {
                    vacancyRepo.recordFreshness403(v.getId());
                }
                result.inconclusive++;
            } else if ("archived".equals(r.reason()) || "not_found".equals(r.reason())) {
                vacancyRepo.markClosed(v.getId());
                result.closed++;
                log.info("Актуализация: вакансия {} ({} · {}) снята с hh.ru ({}) — скрыта",
                    v.getHhId(), v.getPerson(), v.getSearchName(), r.reason());
            } else if (isSiteWideFailure(r.reason())) {
                // Same signal scrapePending freezes on — don't grind a blocked session
                // for the sake of a background chore; the rows stay due for later.
                log.warn("Актуализация остановлена: {} — оставшиеся проверки подождут", r.reason());
                break;
            } else {
                // Per-vacancy hiccup (render glitch) — inconclusive, not proof of
                // death: stamp the check so this row waits its full interval again
                // instead of being retried every tick.
                vacancyRepo.markFreshnessChecked(v.getId());
                result.inconclusive++;
            }
        }
        if (result.alive + result.closed + result.inconclusive > 0) {
            log.info("Актуализация вакансий: живых {}, закрытых {}, неясных {}",
                result.alive, result.closed, result.inconclusive);
        }
        return result;
    }

    private ScrapeResult scrapeFreshness(String hhId) {
        ScrapeResult result = scraperClient.scrape(hhId);
        for (int attempt = 1; attempt <= FRESHNESS_CONNECTION_RETRIES
                && ScraperClient.CONNECTION_REFUSED.equals(result.reason()); attempt++) {
            // При отказе подключения запрос не дошёл до браузера. Повтор не дублирует загрузку страницы.
            try {
                Thread.sleep(Duration.ofSeconds(attempt));
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                break;
            }
            if (scrapeCooldown.isCoolingDown()) break;
            result = scraperClient.scrape(hhId);
        }
        return result;
    }

    public static class FreshnessResult {
        public int alive;
        public int closed;
        public int inconclusive;
    }

    private void copyScraped(Vacancy from, Vacancy to) {
        to.setTitle(from.getTitle());
        to.setCompany(from.getCompany());
        to.setEmployerName(from.getEmployerName());
        to.setDescription(from.getDescription());
        to.setSalaryFrom(from.getSalaryFrom());
        to.setSalaryTo(from.getSalaryTo());
        to.setCurrency(from.getCurrency());
        to.setSalaryGross(from.isSalaryGross());
        to.setAddress(from.getAddress());
        to.setDistrict(from.getDistrict());
        to.setExperience(from.getExperience());
        to.setEmployment(from.getEmployment());
        to.setKeySkills(from.getKeySkills());
        to.setTrustedEmployer(from.isTrustedEmployer());
        to.setValidThrough(from.getValidThrough());
        if (to.getHhPublishedAt() == null || to.getHhPublishedAt().isBlank()) {
            to.setHhPublishedAt(from.getHhPublishedAt());
        }
        to.setDedupKey(DedupKeys.compute(from.getTitle(), from.getEmployerName(), from.getDescription()));
        to.setScrapeStatus("ok");
    }

    private void applyScrapeResult(Vacancy v, ScrapeResult r) {
        String descriptionText = htmlToText(r.descriptionHtml());
        // title/employerName come from the scraper's JSON-LD extraction — JSON.parse
        // doesn't decode HTML entities embedded as literal text in a string value
        // (unlike descriptionHtml, run through htmlToText's jsoup unescape below), so
        // e.g. "Operations &amp; Executive Assistant" arrived un-decoded and then got
        // double-escaped on the way out to Telegram ("&amp;amp;"). Same decode here.
        if (r.title() != null && !r.title().isBlank()) v.setTitle(decodeEntities(r.title()));
        v.setCompany(decodeEntities(r.employerName()));
        v.setEmployerName(decodeEntities(r.employerName()));
        v.setDescription(descriptionText);
        if (r.salaryFrom() != null) v.setSalaryFrom(r.salaryFrom());
        if (r.salaryTo() != null) v.setSalaryTo(r.salaryTo());
        if (r.currency() != null) v.setCurrency(r.currency());
        v.setSalaryGross(Boolean.TRUE.equals(r.salaryGross()));
        v.setAddress(String.join(", ", nonBlank(r.city(), r.street())));
        v.setDistrict(extractDistrict(String.join(" ", nonBlank(r.city(), r.street(), descriptionText))));
        v.setExperience(r.experience());
        v.setEmployment(r.employment());
        v.setKeySkills(r.keySkills() != null ? String.join(", ", r.keySkills()) : "");
        v.setTrustedEmployer(r.trustedEmployer());
        v.setValidThrough(r.validThrough());
        // JSON-LD datePosted (ISO) is authoritative — URL-discovered rows have no
        // publish date at all otherwise, and findPending orders by hh_published_at.
        if (r.datePosted() != null && !r.datePosted().isBlank()) {
            v.setHhPublishedAt(r.datePosted());
        }
        // RSS-discovered rows carry a title only at save time, so their dedup key can
        // only be built here, once the scrape reveals the employer — without this the
        // cross-city clone reuse below never fires for the RSS path at all (measured
        // live: 6.7k of 7.6k rows had no key). Now description-based (see DedupKeys) —
        // descriptionText was just set on v two lines up.
        v.setDedupKey(DedupKeys.compute(v.getTitle(), v.getEmployerName(), descriptionText));
    }

    private static List<String> nonBlank(String... parts) {
        List<String> out = new ArrayList<>();
        for (String p : parts) if (p != null && !p.isBlank()) out.add(p);
        return out;
    }

    private String extractDistrict(String text) {
        if (text == null) return "";
        for (String d : DISTRICTS) {
            if (text.contains(d)) return d;
        }
        return "";
    }

    /** Same entity-decoding htmlToText applies, for plain-text fields with no tags to strip. */
    private static String decodeEntities(String text) {
        if (text == null) return "";
        return org.jsoup.parser.Parser.unescapeEntities(text, false);
    }

    private static String htmlToText(String html) {
        if (html == null) return "";
        String withBreaks = html
            .replaceAll("(?i)</li>", "\n")
            .replaceAll("(?i)</p>", "\n\n")
            .replaceAll("(?i)<li>", "• ")
            .replaceAll("(?i)<br\\s*/?>", "\n");
        String stripped = withBreaks.replaceAll("<[^>]+>", "");
        // Full entity decoding (named and numeric) — the previous hand-picked list of
        // five entities left &mdash;/&quot;/&#8212;-style leftovers in AI prompts.
        String unescaped = org.jsoup.parser.Parser.unescapeEntities(stripped, false);
        return unescaped
            .replace('\u00A0', ' ') // &nbsp; decodes to a non-breaking space
            .replaceAll("[ \\t]{2,}", " ")
            .replaceAll("\n{3,}", "\n\n")
            .trim();
    }


    /**
     * Сколько описаний скачать за этот прогон. Обычно — настроенный scrapeMaxPerRun, но при
     * глубоком хвосте необработанных он растворяется: 480 накопленных при 24 за прогон — это
     * дни (18.09.2026, после первого сбора по ссылке). Поэтому, когда хвост заметно больше
     * лимита И модель отвечает (не идёт cooldown), лимит временно удваивается. Догон
     * отключается сам, как только хвост рассасывается, и никогда не включается, если анализ
     * всё равно стоит — скачивать быстрее, чем разбирать, бессмысленно.
     */
    private int scrapeLimitForThisRun() {
        int configured = runtimeConfig.getScrapeMaxPerRun();
        int waiting = vacancyRepo.countPending(null);
        if (waiting < configured * CATCHUP_BACKLOG_FACTOR) {
            return configured;
        }
        if (aiAnalyzer.isRateLimited()) {
            // Скачивать быстрее, чем разбирать, бессмысленно — хвост лишь переедет на другой шаг
            return configured;
        }
        int boosted = Math.min(configured * 2, CATCHUP_SCRAPE_CEILING);
        log.info("Режим догона: необработанных {}, лимит скрейпа поднят {} → {}", waiting, configured, boosted);
        return boosted;
    }

    /**
     * Сколько вакансий может ждать скрейпа, прежде чем поиск по ссылке перестанет листать (см.
     * VacancyDiscovery.fromUrl): два запуска скрейпа — этого и Telegram-поиска, который идёт
     * следом со своим шагом скрейпа. Так к следующему поиску по ссылке очередь успевает уйти, и
     * объём сбора растёт вместе с scrapeMaxPerRun без отдельной настройки.
     */
    int urlScrapeBacklogCap() {
        return Math.max(1, runtimeConfig.getScrapeMaxPerRun()) * URL_SCRAPE_BACKLOG_RUNS;
    }

    private static final int URL_SCRAPE_BACKLOG_RUNS = 2;

    /** Во сколько раз хвост должен превышать лимит, чтобы включить догон. */
    private static final int CATCHUP_BACKLOG_FACTOR = 5;
    /** Потолок догона: выше него скрейпер и защита hh становятся узким местом. */
    private static final int CATCHUP_SCRAPE_CEILING = 100;

    /** AI-analyze scraped-but-unanalyzed vacancies for this job, up to maxPerRun. */
    private int analyzePending(SearchJob job, int maxPerRun) {
        int totalAnalyzed = 0;
        int processed = 0;
        while (processed < maxPerRun) {
            int batchSize = Math.min(analysisFetchSize(), maxPerRun - processed);
            List<Vacancy> batch = vacancyRepo.findPending(job.personName, job.searchName, batchSize);
            if (batch.isEmpty()) break;

            int batchAnalyzed = analyzeBatchWithDedup(batch, job);
            totalAnalyzed += batchAnalyzed;
            processed += batch.size();
            if (batchAnalyzed == 0) {
                // Модель не ответила (cooldown, щит, сбой) — findPending вернёт те же строки, и
                // цикл отправил бы тот же пакет ещё раз-другой в этом же прогоне, каждый раз со
                // своими 4 попытками и полным промптом. Следующий прогон повторит сам.
                log.warn("Шаг 3 ({} · {}): пакет из {} вакансий не дал результата — остальное в следующий прогон",
                    job.personName, job.searchName, batch.size());
                break;
            }
        }
        return totalAnalyzed;
    }

    /**
     * Analyze ALL scraped-but-pending vacancies for this job (no cap).
     *
     * Берёт тот же per-job лок, что и runFullPipeline: дневной cron (PipelineScheduler)
     * вызывает это напрямую, и его пересечение с очередным 10-минутным тиком по тому же
     * поиску заставляло оба гонять один и тот же findPending-батч до апдейта — двойной
     * расход токенов LLM и лишние 429 из free-пула. ReentrantLock, поэтому вызов из
     * reanalyzeJob (уже под локом) проходит как раньше.
     */
    public int analyzeAllPending(SearchJob job) {
        java.util.concurrent.locks.ReentrantLock lock = lockFor(job);
        if (!lock.tryLock()) {
            log.info("analyzeAllPending ({} · {}) пропущен — пайплайн этого поиска уже выполняется",
                job.personName, job.searchName);
            return 0;
        }
        try {
            int totalAnalyzed = 0;
            int batchNum = 0;
            while (true) {
                if (aiAnalyzer.isRateLimited()) {
                    log.info("analyzeAllPending остановлен ({} · {}) — cooldown после {} пакетов",
                        job.personName, job.searchName, batchNum);
                    break;
                }
                List<Vacancy> batch = vacancyRepo.findPending(job.personName, job.searchName, analysisFetchSize());
                if (batch.isEmpty()) break;

                int batchAnalyzed = analyzeBatchWithDedup(batch, job);
                if (batchAnalyzed == 0) {
                    // Zero progress on a non-empty batch (provider down, or every response
                    // unusable) — findPending would return the exact same rows again, so
                    // looping on would just re-send the same batch until rate-limited.
                    log.warn("analyzeAllPending остановлен ({} · {}) — пакет из {} вакансий не дал прогресса",
                        job.personName, job.searchName, batch.size());
                    break;
                }
                totalAnalyzed += batchAnalyzed;
                batchNum++;
            }
            return totalAnalyzed;
        } finally {
            lock.unlock();
        }
    }

    /**
     * Stamps this job's criteria hash on every vacancy in the batch, copies a
     * verdict from any other (user, search) that already scored the exact same
     * real vacancy under scoring-equivalent criteria (mirrors the scrape-reuse
     * pattern in scrapePending, one layer up — see findAnalyzedByHhIdAndCriteriaHash),
     * and only sends the genuine misses to the real AI call.
     */
    // How many times a still-'pending' row may be sent to the LLM (and silently
    // omitted from its answer) before it's marked 'error' instead of being re-sent
    // in every future run — see VacancyRepository.markAiExhausted.
    private static final int MAX_AI_ATTEMPTS = 3;

    private int analyzeBatchWithDedup(List<Vacancy> batch, SearchJob job) {
        String criteriaHash = aiAnalyzer.computeCriteriaHash(job);
        // Every vacancy in this batch gets the same hash (it's a property of the job, not
        // the vacancy) — one batched UPDATE instead of one round-trip per vacancy.
        vacancyRepo.updateCriteriaHashBatch(batch.stream().map(Vacancy::getId).toList(), criteriaHash);

        List<Vacancy> needsAi = new ArrayList<>();
        int deduped = 0;
        int autoRejected = 0;

        for (Vacancy v : batch) {
            // Deterministic zero-token reject: an explicit salary ceiling below the
            // job's floor can't become a "yes" no matter what the description says.
            if (isBelowSalaryFloor(v, job)) {
                vacancyRepo.updateAiResult(v.getHhId(), job.personName, job.searchName, 0, "no",
                    "Зарплата до " + v.getSalaryTo() + "₽ ниже минимума " + job.salaryMin + "₽");
                metrics.recordVerdict("no");
                autoRejected++;
                continue;
            }
            Optional<Vacancy> match = vacancyRepo.findAnalyzedByHhIdAndCriteriaHash(v.getHhId(), criteriaHash);
            if (match.isEmpty()) {
                // Cross-city fallback — same real posting, different hh_id per city listing.
                match = vacancyRepo.findAnalyzedByDedupKeyAndCriteriaHash(v.getDedupKey(), criteriaHash);
            }
            if (match.isPresent()) {
                Vacancy m = match.get();
                vacancyRepo.updateAiResult(v.getHhId(), job.personName, job.searchName,
                    m.getAiScore() != null ? m.getAiScore() : 0, m.getAiVerdict(), m.getAiReason(),
                    m.getNoveltyColor(), m.getNoveltyNote());
                deduped++;
            } else {
                needsAi.add(v);
            }
        }
        if (autoRejected > 0) {
            log.info("Зарплатный фильтр ({} · {}): {} вакансий отклонено без AI-вызова", job.personName, job.searchName, autoRejected);
        }
        if (deduped > 0) {
            log.info("AI-дедуп ({} · {}): {} вакансий переиспользовано без вызова AI", job.personName, job.searchName, deduped);
            metrics.recordVacanciesDeduped(deduped);
        }

        // Clone collapsing within the batch itself: the DB lookups above only reuse
        // verdicts that ALREADY exist, so a batch containing N copies of the same real
        // posting (same dedup_key, different hh_id per city) still sent all N to the
        // LLM. Send one representative per clone group; fan its verdict out to the rest.
        Map<String, List<Vacancy>> cloneGroups = new LinkedHashMap<>();
        List<Vacancy> representatives = new ArrayList<>();
        for (Vacancy v : needsAi) {
            String key = v.getDedupKey();
            if (key == null || key.isEmpty()) {
                representatives.add(v); // no key — never collapse, judge individually
                continue;
            }
            List<Vacancy> group = cloneGroups.computeIfAbsent(key, k -> new ArrayList<>());
            if (group.isEmpty()) representatives.add(v);
            group.add(v);
        }
        if (representatives.size() < needsAi.size()) {
            log.info("AI-анализ ({} · {}): {} вакансий схлопнуто в {} уникальных по dedup_key внутри пакета",
                job.personName, job.searchName, needsAi.size(), representatives.size());
        }

        int aiAnalyzed = 0;
        if (!representatives.isEmpty()) {
            Map<String, String> keyByHhId = new HashMap<>();
            for (Vacancy v : representatives) {
                if (v.getDedupKey() != null && !v.getDedupKey().isEmpty()) keyByHhId.put(v.getHhId(), v.getDedupKey());
            }
            List<VacancyAiAnalyzer.AiResult> results = aiAnalyzer.analyzeBatch(representatives, job);
            Set<String> returnedIds = new HashSet<>();
            for (var r : results) {
                vacancyRepo.updateAiResult(r.hhId(), job.personName, job.searchName, r.score(), r.verdict(), r.reason(),
                    r.noveltyColor(), r.noveltyNote(), r.salaryFrom(), r.salaryTo(), r.currency(), r.company(), r.title());
                if (r.model() != null) vacancyRepo.setAiModel(r.hhId(), job.personName, job.searchName, r.model());
                telegramMetrics.recordVerdict(TelegramPostParser.channelFromHhId(r.hhId()), r.verdict());
                metrics.recordVerdict(r.verdict());
                returnedIds.add(r.hhId());
                aiAnalyzed++;
                // Fan the verdict out to this representative's clone group members.
                List<Vacancy> group = cloneGroups.getOrDefault(keyByHhId.get(r.hhId()), List.of());
                for (Vacancy member : group) {
                    if (member.getHhId().equals(r.hhId())) continue;
                    vacancyRepo.updateAiResult(member.getHhId(), job.personName, job.searchName,
                        r.score(), r.verdict(), r.reason(), r.noveltyColor(), r.noveltyNote(),
                        r.salaryFrom(), r.salaryTo(), r.currency(), r.company(), r.title());
                    telegramMetrics.recordVerdict(TelegramPostParser.channelFromHhId(member.getHhId()), r.verdict());
                    metrics.recordVerdict(r.verdict());
                    deduped++;
                    metrics.recordVacanciesDeduped(1);
                }
            }
            metrics.recordVacanciesAnalyzed(aiAnalyzed);

            // The model DID answer but silently omitted some rows — count the wasted
            // round-trip against them, and give up on rows that keep being omitted.
            // An empty result (provider down/cooldown) deliberately doesn't count:
            // it says nothing about these particular vacancies. Clone-group members of
            // an omitted representative stay pending untouched — one of them simply
            // becomes the representative on a later run.
            if (!results.isEmpty()) {
                List<Long> omitted = representatives.stream()
                    .filter(v -> !returnedIds.contains(v.getHhId()))
                    .map(Vacancy::getId)
                    .toList();
                if (!omitted.isEmpty()) {
                    vacancyRepo.incrementAiAttemptsBatch(omitted);
                    int exhausted = vacancyRepo.markAiExhausted(job.personName, job.searchName, MAX_AI_ATTEMPTS);
                    if (exhausted > 0) {
                        log.warn("AI-анализ ({} · {}): {} вакансий помечено 'error' — модель стабильно пропускает их в ответе",
                            job.personName, job.searchName, exhausted);
                    }
                }
            }
        }
        return autoRejected + deduped + aiAnalyzed;
    }

    private static boolean isBelowSalaryFloor(Vacancy v, SearchJob job) {
        if (job.salaryMin <= 0) return false;
        if (v.getSalaryTo() == null || v.getSalaryTo() <= 0) return false;
        String currency = v.getCurrency();
        // Only rubles are comparable to the configured floor; anything else goes to AI.
        if (currency != null && !currency.isBlank()
            && !"RUR".equalsIgnoreCase(currency) && !"RUB".equalsIgnoreCase(currency)) return false;
        return v.getSalaryTo() < job.salaryMin;
    }

    /**
     * Re-analyze eligible vacancies for this job (ai_verdict not in 'no'/'fraud',
     * status != 'rejected'): reset to pending, re-run AI, send a report.
     */
    @Transactional
    public ReanalyzeResult reanalyzeJob(SearchJob job) {
        // Same guard as runFullPipeline: this path also ends in findUnnotifiedApproved →
        // sendReport, so running it alongside a scheduled pipeline for the same job would
        // publish the same approvals twice.
        java.util.concurrent.locks.ReentrantLock lock = lockFor(job);
        if (!lock.tryLock()) {
            log.info("Переоценка {} · {} пропущена — по этому поиску уже идёт прогон", job.personName, job.searchName);
            return new ReanalyzeResult();
        }
        try {
            return reanalyzeJobLocked(job);
        } finally {
            lock.unlock();
        }
    }

    private ReanalyzeResult reanalyzeJobLocked(SearchJob job) {
        int resetCount = vacancyRepo.resetAiForRescan(job.personName, job.searchName);
        log.info("Переоценка ({} · {}): сброшено {}", job.personName, job.searchName, resetCount);

        ReanalyzeResult result = new ReanalyzeResult();
        if (resetCount == 0) {
            return result;
        }

        result.reset = resetCount;
        result.analyzed = analyzeAllPending(job);

        List<Vacancy> approved = vacancyRepo.findUnnotifiedApproved(
            job.personName, job.searchName, runtimeConfig.getMinScore(), runtimeConfig.getMaxApproved());
        if (!approved.isEmpty()) {
            sendReport(approved, job);
        }
        result.approved = approved.size();
        return result;
    }

    // Telegram's sendMessage hard-caps text at 4096 chars; stay under that with margin.
    // A single unbounded-size report (maxApproved goes up to 50 in settings) can easily
    // exceed it, and a rejected too-long message previously meant NONE of the batch got
    // marked notified — the same (now even larger) batch would be rebuilt and rejected
    // again on every future run, forever. Chunking into multiple messages and marking
    // each chunk's vacancies notified independently avoids that stuck state.
    private static final int TELEGRAM_MAX_MESSAGE_CHARS = 4000;

    // Default delay for a search that has delayed_chat_id set but no explicit
    // delayed_publish_minutes — matches the "5 minutes earlier" pitch this was built for.
    private static final int DEFAULT_DELAYED_PUBLISH_MINUTES = 5;


    /**
     * Personal (family) reports and public-channel sends are gated by two independent
     * master switches — notificationsEnabled / channelNotificationsEnabled — so one can
     * be paused without the other (e.g. testing the channel while personal alerts stay
     * off). Everything below "public" in nature (delayed publish, subscriber broadcast)
     * follows the channel switch, not the personal one.
     */
    private void sendReport(List<Vacancy> rawApproved, SearchJob job) {
        boolean usePublicFormat = featureFlags.isPublicFormatEnabled() && job.publicFormat;
        boolean channelEnabled = runtimeConfig.isChannelNotificationsEnabled();
        boolean primaryWillSend = usePublicFormat ? channelEnabled : runtimeConfig.isNotificationsEnabled();
        boolean delayedWillSchedule = channelEnabled && featureFlags.isDelayedPublishEnabled()
            && job.delayedChatId != null && !job.delayedChatId.isBlank();
        boolean subscribersWillGet = channelEnabled && featureFlags.isSubscriptionsEnabled() && job.subscriberFeed;

        // Nothing downstream will consume the deduped list, so don't build it. This is
        // not a micro-optimization: approved-but-unnotified rows are never marked
        // notified while their destination is off, so findUnnotifiedApproved returns
        // the SAME rows on every pipeline tick — forever. Deduping them each time meant
        // re-running per-employer DB lookups and full-description similarity comparisons
        // (see dedupeBySimilarity) against a backlog of ~20k rows, every ~10 minutes,
        // and throwing the result away. Live logs showed the identical
        // "10 схлопнуто в 9" line repeating run after run.
        if (!primaryWillSend && !delayedWillSchedule && !subscribersWillGet) {
            log.info("Доставка отключена — отчёт ({} · {}, {} одобренных) пропущен без дедупа",
                job.personName, job.searchName, rawApproved.size());
            return;
        }

        List<Vacancy> approved = dedupeByKey(rawApproved);
        if (approved.size() < rawApproved.size()) {
            log.info("Дедуп перед отправкой ({} · {}): {} вакансий схлопнуто в {} (клоны той же вакансии в одном пакете)",
                job.personName, job.searchName, rawApproved.size(), approved.size());
        }
        List<Vacancy> beforeSimilarity = approved;
        List<Vacancy> afterSimilarity = dedupeBySimilarity(approved, job);
        approved = afterSimilarity;
        if (afterSimilarity.size() < beforeSimilarity.size()) {
            log.info("Дедуп по схожести описания ({} · {}): {} вакансий схлопнуто в {}",
                job.personName, job.searchName, beforeSimilarity.size(), afterSimilarity.size());
            // Unlike dedupeByKey's exact-match drops (self-resolved later by
            // findUnnotifiedApproved's dedup_key guard once the kept twin is sent), a
            // similarity-matched drop has a different dedup_key — nothing ever marks it
            // notified, so without this it comes back from findUnnotifiedApproved and
            // gets re-compared against every notified vacancy again on every single
            // pipeline tick, forever. It will never be sent, so resolve it now the same
            // way sending would have.
            List<Long> droppedIds = beforeSimilarity.stream()
                .filter(v -> !afterSimilarity.contains(v))
                .map(Vacancy::getId)
                .toList();
            vacancyRepo.markNotified(droppedIds);
        }

        // Quality floor for public-facing posts only (channel, delayed channel, subscriber
        // broadcast — all three render via VacancyPostFormatter.publicPost/formatPublicPost):
        // a reader can't act on a posting that names neither an employer nor a salary, so
        // those are dropped here rather than shown as "компания не указана · з/п не указана".
        // Personal reports (usePublicFormat=false) skip this — a job seeker doing their own
        // search still wants to see everything, even sparse listings. Resolved the same way
        // as the similarity-dedup drops above: markNotified so findUnnotifiedApproved doesn't
        // keep re-offering them forever.
        if (usePublicFormat) {
            // Планка канала может быть выше общей: читателю показывают только лучшее, тогда как
            // в личный отчёт владельцу полезны и пограничные вакансии (18.09.2026). Отсеянные
            // помечаем notified по тем же причинам, что и фильтр качества ниже, — иначе
            // findUnnotifiedApproved будет предлагать их вечно.
            int channelFloor = runtimeConfig.getChannelMinScore();
            if (channelFloor > runtimeConfig.getMinScore()) {
                List<Vacancy> beforeFloor = approved;
                List<Vacancy> afterFloor = beforeFloor.stream()
                    .filter(v -> v.getAiScore() != null && v.getAiScore() >= channelFloor)
                    .toList();
                approved = afterFloor;
                if (afterFloor.size() < beforeFloor.size()) {
                    List<Long> droppedIds = beforeFloor.stream()
                        .filter(v -> !afterFloor.contains(v))
                        .map(Vacancy::getId)
                        .toList();
                    vacancyRepo.markNotified(droppedIds);
                    metrics.recordDropped("channel_floor", droppedIds.size());
                    log.info("Порог канала {} ({} · {}): отсеяно {} из {} одобренных",
                        channelFloor, job.personName, job.searchName, droppedIds.size(), beforeFloor.size());
                }
            }
            List<Vacancy> beforeQualityFilter = approved;
            List<Vacancy> afterQualityFilter = beforeQualityFilter.stream()
                .filter(v -> VacancyPostFormatter.hasRealCompany(v) || SalaryFormatter.hasSalary(v))
                .toList();
            approved = afterQualityFilter;
            if (afterQualityFilter.size() < beforeQualityFilter.size()) {
                List<Long> droppedIds = beforeQualityFilter.stream()
                    .filter(v -> !afterQualityFilter.contains(v))
                    .map(Vacancy::getId)
                    .toList();
                vacancyRepo.markNotified(droppedIds);
                metrics.recordDropped("quality", droppedIds.size());
                log.info("Фильтр качества (нет ни компании, ни зарплаты) ({} · {}): {} вакансий отброшено из {}",
                    job.personName, job.searchName, droppedIds.size(), beforeQualityFilter.size());
            }
            // Канал обещает зарплату и удалёнку — см. ChannelPublisher.requiresPresence и
            // RuntimeConfig.channelRequireSalary: статьи называют «нет зарплаты» и «есть офис»
            // причинами отказа, а такие карточки выходили (27 и несколько штук в выборке за декабрь).
            List<Vacancy> beforeSalaryFilter = approved;
            List<Vacancy> afterSalaryFilter = runtimeConfig.isChannelRequireSalary()
                ? beforeSalaryFilter.stream().filter(SalaryFormatter::showsSalary).toList()
                : beforeSalaryFilter;
            approved = afterSalaryFilter;
            if (afterSalaryFilter.size() < beforeSalaryFilter.size()) {
                List<Long> droppedIds = beforeSalaryFilter.stream()
                    .filter(v -> !afterSalaryFilter.contains(v))
                    .map(Vacancy::getId)
                    .toList();
                vacancyRepo.markNotified(droppedIds);
                metrics.recordDropped("no_salary", droppedIds.size());
                log.info("Без зарплаты в канале ({} · {}): {} вакансий отброшено из {}",
                    job.personName, job.searchName, droppedIds.size(), beforeSalaryFilter.size());
            }
            List<Vacancy> beforeRemoteFilter = approved;
            List<Vacancy> afterRemoteFilter = beforeRemoteFilter.stream()
                .filter(v -> !ChannelPublisher.requiresPresence(v))
                .toList();
            approved = afterRemoteFilter;
            if (afterRemoteFilter.size() < beforeRemoteFilter.size()) {
                List<Long> droppedIds = beforeRemoteFilter.stream()
                    .filter(v -> !afterRemoteFilter.contains(v))
                    .map(Vacancy::getId)
                    .toList();
                vacancyRepo.markNotified(droppedIds);
                metrics.recordDropped("office_presence", droppedIds.size());
                log.info("Требуется присутствие (модель сама это написала в оценке) ({} · {}): {} вакансий отброшено из {}",
                    job.personName, job.searchName, droppedIds.size(), beforeRemoteFilter.size());
            }
            // Пост без ссылки и контакта читателю бесполезен (канал, 26.09.2026: Telegram-вакансия,
            // у которой в исходном посте не было ни ссылки, ни почты). В ВК такие отсекает
            // VkPublishQueue; здесь — до канала, помечая notified по той же причине, что выше.
            List<Vacancy> beforeApplyFilter = approved;
            List<Vacancy> afterApplyFilter = beforeApplyFilter.stream()
                .filter(VacancyPostFormatter::hasApplyLine)
                .toList();
            approved = afterApplyFilter;
            if (afterApplyFilter.size() < beforeApplyFilter.size()) {
                List<Long> droppedIds = beforeApplyFilter.stream()
                    .filter(v -> !afterApplyFilter.contains(v))
                    .map(Vacancy::getId)
                    .toList();
                vacancyRepo.markNotified(droppedIds);
                metrics.recordDropped("no_apply", droppedIds.size());
                log.info("Нет ссылки для отклика ({} · {}): {} вакансий отброшено из {}",
                    job.personName, job.searchName, droppedIds.size(), beforeApplyFilter.size());
            }
        }

        if (primaryWillSend) {
            if (usePublicFormat) {
                // Manual gate for the public channel: an EDITORIAL job holds here for a
                // human ✅/❌ instead of going straight out (see ModerationService). Scoped
                // to EDITORIAL specifically, not just usePublicFormat, since that's what
                // "публичный канал" was scoped to when this was requested — a PERSONAL job
                // that happens to use the public template (if that combination is ever
                // used) still publishes automatically, unmoderated. Also bypassed entirely
                // when RuntimeConfig.moderationMode is "auto" — a live switch independent of
                // FeatureFlags.moderationEnabled (which gates whether the subsystem exists at
                // all), so the human gate can be paused/resumed without a redeploy.
                if (featureFlags.isModerationEnabled() && job.kind != null && job.kind.isEditorial()
                        && !runtimeConfig.isModerationAuto()) {
                    queueForModerationWithAutoApprove(approved, job);
                } else {
                    channelPublisher.send(approved, job);
                }
            } else {
                sendPersonalReport(approved, job);
            }
        } else {
            log.info("Основная доставка отключена — отчёт ({} · {}, {} одобренных) не отправлен",
                job.personName, job.searchName, approved.size());
        }

        // Same AI evaluation, deferred second destination — never re-analyzed, just
        // scheduled here and picked up later by publishDueDelayed(). Independent of
        // whether the primary send above (chatId) succeeded, ran at all, or used the
        // personal template: the free channel is its own delivery, not a retry of it.
        if (delayedWillSchedule) {
            int minutes = job.delayedPublishMinutes != null ? job.delayedPublishMinutes : DEFAULT_DELAYED_PUBLISH_MINUTES;
            String publishAt = Instant.now().plusSeconds(minutes * 60L).toString();
            vacancyRepo.scheduleDelayedPublish(approved.stream().map(Vacancy::getId).toList(), publishAt);
            log.info("Отложенная публикация запланирована ({} · {}, {} вакансий, через {} мин)",
                job.personName, job.searchName, approved.size(), minutes);
        }

        // Instant paid-subscriber broadcast — the "early access" half of the delayed
        // dual-publish: same approvals, no separate AI pass, sent right now instead of
        // waiting for the scheduler. Independent of chatId/delayedChatId above.
        if (subscribersWillGet) {
            broadcastToSubscribers(approved, job);
        }
    }

    private void broadcastToSubscribers(List<Vacancy> approved, SearchJob job) {
        List<Long> chatIds = subscriptionService.listActiveChatIds();
        if (chatIds.isEmpty()) return;
        for (Vacancy v : approved) {
            String post = formatPublicPost(v);
            for (Long chatId : chatIds) {
                telegramNotifier.sendViaChannelBot(post, String.valueOf(chatId));
            }
            telegramMetrics.recordChannelPost(job.searchName);
        }
        log.info("Рассылка подписчикам ({} · {}, {} вакансий × {} подписчиков)",
            job.personName, job.searchName, approved.size(), chatIds.size());
    }

    /**
     * Splits an EDITORIAL batch by RuntimeConfig.autoApproveScoreThreshold (0 = disabled,
     * the default — everything goes to moderation as before): vacancies scoring at or
     * above the threshold skip the human ✅/❌ and publish immediately, the rest queue for
     * moderation exactly as always. A per-vacancy split, not all-or-nothing — a batch
     * routinely mixes scores. Deliberately still logs the auto-approved count at INFO:
     * the manual flow gives that visibility for free, and this shouldn't quietly cost it.
     */
    private void queueForModerationWithAutoApprove(List<Vacancy> approved, SearchJob job) {
        int threshold = runtimeConfig.getAutoApproveScoreThreshold();
        if (threshold <= 0) {
            moderationService.queueForModeration(approved, job);
            return;
        }
        List<Vacancy> autoApproved = approved.stream()
            .filter(v -> v.getAiScore() != null && v.getAiScore() >= threshold)
            .toList();
        if (autoApproved.isEmpty()) {
            moderationService.queueForModeration(approved, job);
            return;
        }
        List<Vacancy> needsModeration = approved.stream().filter(v -> !autoApproved.contains(v)).toList();
        log.info("Автоапрув (score >= {}) ({} · {}): {} вакансий опубликовано без модерации",
            threshold, job.personName, job.searchName, autoApproved.size());
        channelPublisher.send(autoApproved, job);
        if (!needsModeration.isEmpty()) {
            moderationService.queueForModeration(needsModeration, job);
        }
    }

    /**
     * Keeps the first (highest ai_score, per findUnnotifiedApproved's ORDER BY) vacancy
     * per dedup_key and drops the rest — a batch can contain multiple hh_ids for the
     * same real posting (see DedupKeys) that all became "approved and unnotified"
     * together, before either one had a chance to be marked notified (the SQL guard
     * in findUnnotifiedApproved only catches this across separate runs, not within one).
     * Rows with no key (blank) are never collapsed — judged individually, as before.
     */
    private List<Vacancy> dedupeByKey(List<Vacancy> vacancies) {
        Set<String> seenKeys = new HashSet<>();
        List<Vacancy> result = new ArrayList<>();
        for (Vacancy v : vacancies) {
            String key = v.getDedupKey();
            if (key == null || key.isEmpty() || seenKeys.add(key)) {
                result.add(v);
            }
        }
        return result;
    }

    // Two postings from the same employer whose descriptions overlap this much (by
    // normalized line) are treated as the same real vacancy re-titled/re-posted, even
    // with no exact-key match — see TextSimilarity. Calibrated against two live pairs:
    // a byte-identical one (1.0) and the motivating near-duplicate — same posting,
    // one extra "полный день" in the schedule line — which scored 0.89. 90% would
    // have missed exactly the case this exists to catch.
    private static final double SIMILAR_DESCRIPTION_THRESHOLD = 0.85;

    /**
     * Catches near-duplicates dedupeByKey's exact hash misses (same employer,
     * description differs by a phrase or two — e.g. one extra "полный день" in an
     * otherwise-identical schedule line). Greedy: compares each candidate against
     * ones already kept from this same batch, then against vacancies already
     * notified for that employer in earlier runs (findNotifiedByEmployer) — a later,
     * lower-scoring near-clone is dropped either way. No AI-cost savings here (this
     * runs after AI analysis, unlike DedupKeys) — purely a publish-time gate.
     */
    private List<Vacancy> dedupeBySimilarity(List<Vacancy> vacancies, SearchJob job) {
        List<Vacancy> kept = new ArrayList<>();
        Map<String, List<Vacancy>> notifiedByEmployerKey = new HashMap<>();
        List<Vacancy> unresolvedEmployerPool = null; // lazy: only fetched if an unresolved case actually shows up

        for (Vacancy v : vacancies) {
            String key = employerKey(v);
            if (key.isEmpty()) {
                kept.add(v);
                continue;
            }

            boolean duplicate = kept.stream().anyMatch(k -> key.equals(employerKey(k))
                && TextSimilarity.lineSimilarity(v.getDescription(), k.getDescription()) >= SIMILAR_DESCRIPTION_THRESHOLD);

            if (!duplicate) {
                List<Vacancy> notified = notifiedByEmployerKey.computeIfAbsent(key,
                    k -> vacancyRepo.findNotifiedByEmployer(job.personName, job.searchName, job.chatId, v.employerOrCompany()));
                duplicate = notified.stream().anyMatch(n ->
                    TextSimilarity.lineSimilarity(v.getDescription(), n.getDescription()) >= SIMILAR_DESCRIPTION_THRESHOLD);
            }

            // Cross-channel duplicate check: employerKey is per-channel when neither
            // regex extraction NOR the AI fallback (see AiResult.company) could name a
            // real employer — Path B's fallback is literally "@channel" (see
            // discoverFromTelegram). The comparisons above are scoped to ONE channel's
            // key and miss the same posting repeated on a DIFFERENT channel. Verified
            // live: "Удаленный оператор ЕГАИС / Товаровед Saby" posted on two different
            // channels, neither naming its employer — invisible to each other under the
            // per-channel key. Same conservative similarity bar, just not fenced to one
            // @channel — only engaged for this specific unresolved-employer case, so it
            // can't misfire on two different real companies that both merely lack a key.
            if (!duplicate && v.employerOrCompany().startsWith("@")) {
                if (unresolvedEmployerPool == null) {
                    unresolvedEmployerPool = vacancyRepo.findWithUnresolvedEmployer(job.personName, job.searchName, job.chatId);
                }
                List<Vacancy> pool = unresolvedEmployerPool;
                duplicate = kept.stream().anyMatch(k -> k.employerOrCompany().startsWith("@")
                        && TextSimilarity.lineSimilarity(v.getDescription(), k.getDescription()) >= SIMILAR_DESCRIPTION_THRESHOLD)
                    || pool.stream().anyMatch(n ->
                        TextSimilarity.lineSimilarity(v.getDescription(), n.getDescription()) >= SIMILAR_DESCRIPTION_THRESHOLD);
            }

            if (!duplicate) kept.add(v);
        }
        return kept;
    }

    private static String employerKey(Vacancy v) {
        return DedupKeys.normalize(v.employerOrCompany());
    }

    private void sendPersonalReport(List<Vacancy> approved, SearchJob job) {
        String header = "🔍 <b>" + VacancyPostFormatter.escapeHtml(job.personName) + " · "
            + VacancyPostFormatter.escapeHtml(job.searchName) + "</b>\n\n";
        List<List<Vacancy>> chunks = chunkReport(approved, header);

        int notifiedCount = 0;
        for (List<Vacancy> chunk : chunks) {
            String message = formatReport(chunk, header);
            if (telegramNotifier.send(message, job.chatId)) {
                vacancyRepo.markNotified(chunk.stream().map(Vacancy::getId).collect(Collectors.toList()));
                notifiedCount += chunk.size();
            } else {
                log.warn("Не удалось отправить часть отчёта ({} · {}, {} вакансий) — останутся неуведомлёнными",
                    job.personName, job.searchName, chunk.size());
            }
        }
        log.info("Отчёт отправлен ({} · {}, {}/{} вакансий, {} сообщени{})",
            job.personName, job.searchName, notifiedCount, approved.size(), chunks.size(),
            chunks.size() == 1 ? "е" : "я");
    }


    /** Exposed for PipelineController's publish-queue preview endpoint — renders exactly
     *  what sendPublicPosts/publishDueQueued would actually send, so a queued item can be
     *  inspected before its queued_publish_at elapses instead of waiting for it. */
    public String formatPublicPost(Vacancy v) {
        return VacancyPostFormatter.publicPost(v);
    }


    /** Splits vacancies into groups that each fit under TELEGRAM_MAX_MESSAGE_CHARS once formatted. */
    private List<List<Vacancy>> chunkReport(List<Vacancy> vacancies, String header) {
        List<List<Vacancy>> chunks = new ArrayList<>();
        List<Vacancy> current = new ArrayList<>();
        int currentLen = header.length();

        for (Vacancy v : vacancies) {
            int entryLen = formatVacancyEntry(v).length();
            if (!current.isEmpty() && currentLen + entryLen > TELEGRAM_MAX_MESSAGE_CHARS) {
                chunks.add(current);
                current = new ArrayList<>();
                currentLen = header.length();
            }
            current.add(v);
            currentLen += entryLen;
        }
        if (!current.isEmpty()) chunks.add(current);
        return chunks;
    }

    private String formatReport(List<Vacancy> vacancies, String header) {
        StringBuilder sb = new StringBuilder(header);
        for (int i = 0; i < vacancies.size(); i++) {
            sb.append(formatVacancyEntry(vacancies.get(i)));
        }
        return sb.toString();
    }

    private String formatVacancyEntry(Vacancy v) {
        return VacancyPostFormatter.reportEntry(v);
    }


    public static class PipelineResult {
        public int collected;
        public int newVacancies;
        public int analyzed;
        public int approved;
        // True when this call didn't run at all — another run for the same job held the
        // lock. Callers that stamp a "last attempted at" timestamp (see PipelineScheduler's
        // due-search checks) need this to avoid stamping a run that never happened, which
        // would otherwise delay the real retry until the next full scheduling interval.
        public boolean skipped;
    }

    public static class ReanalyzeResult {
        public int reset;
        public int analyzed;
        public int approved;
    }
}
