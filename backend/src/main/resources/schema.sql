-- HH Vacancy Manager — Schema
-- Compatible with SQLite

CREATE TABLE IF NOT EXISTS users (
    id INTEGER PRIMARY KEY AUTOINCREMENT,
    username TEXT NOT NULL UNIQUE,
    password_hash TEXT NOT NULL,
    display_name TEXT NOT NULL,
    role TEXT NOT NULL DEFAULT 'user',
    city TEXT DEFAULT '',
    experience_summary TEXT DEFAULT '',
    active INTEGER NOT NULL DEFAULT 1,
    created_at TEXT NOT NULL
);

CREATE TABLE IF NOT EXISTS searches (
    id INTEGER PRIMARY KEY AUTOINCREMENT,
    user_id INTEGER NOT NULL REFERENCES users(id) ON DELETE CASCADE,
    name TEXT NOT NULL,
    queries TEXT NOT NULL DEFAULT '[]',
    area INTEGER NOT NULL DEFAULT 113,
    schedule TEXT DEFAULT '',
    salary_min INTEGER DEFAULT 0,
    priority_districts TEXT DEFAULT '[]',
    skills TEXT DEFAULT '[]',
    not_suitable TEXT DEFAULT '[]',
    exclude_words TEXT DEFAULT '[]',
    ai_notes TEXT DEFAULT '',
    enabled INTEGER NOT NULL DEFAULT 1,
    created_at TEXT NOT NULL,
    updated_at TEXT NOT NULL,
    -- is_global: search created by an admin, visible to every user (not just user_id,
    -- who is just the admin that manages it) and exempt from the per-user search cap.
    is_global INTEGER NOT NULL DEFAULT 0,
    -- source_url/run_interval_hours: persisted hh.ru search-results URL + how often
    -- (in hours) to run it automatically; NULL interval = manual-trigger only, as before.
    source_url TEXT DEFAULT '',
    run_interval_hours INTEGER DEFAULT NULL,
    last_run_at TEXT DEFAULT NULL,
    telegram_last_run_at TEXT DEFAULT NULL,
    -- chat_id: overrides app.telegram.chat-id for this search's reports (e.g. a
    -- public channel search posting separately from personal notifications).
    -- NULL = use the default chat.
    chat_id TEXT DEFAULT NULL,
    -- Public-channel posting (all admin-only, gated by FeatureFlags — inert while their
    -- toggle is off): public_format switches chat_id's own send from the personal-report
    -- template to the public one-vacancy-per-message template. delayed_chat_id/
    -- delayed_publish_minutes add a SECOND destination fed by the same AI evaluation
    -- (no duplicate analysis), always in the public template, sent N minutes later —
    -- the "free channel gets it after paid subscribers" mechanic. subscriber_feed marks
    -- this search's approvals for the instant paid-subscriber broadcast (see subscriptions
    -- table) — independent of chat_id/delayed_chat_id.
    public_format INTEGER NOT NULL DEFAULT 0,
    delayed_chat_id TEXT DEFAULT NULL,
    delayed_publish_minutes INTEGER DEFAULT NULL,
    subscriber_feed INTEGER NOT NULL DEFAULT 0,
    -- Publish pacing for chat_id's own public-format posts (independent of the
    -- delayed_chat_id mechanic above): when set, an approved batch isn't sent as a
    -- burst — each vacancy is queued with a staggered vacancies.queued_publish_at
    -- (first ~immediately, then +N minutes apart) and drained by the scheduler.
    -- NULL/0 = send immediately, as before.
    publish_pace_minutes INTEGER DEFAULT NULL,
    -- Run order within a pipeline tick (see SearchRepository.findAllEnabled's ORDER BY):
    -- higher runs first. Admin-only, like the Telegram overrides above. Default 0 means
    -- "no opinion" — existing behavior (user_id, id order) is the tiebreak among equals.
    run_priority INTEGER NOT NULL DEFAULT 0,
    UNIQUE(user_id, name)
);

CREATE TABLE IF NOT EXISTS vacancies (
    id INTEGER PRIMARY KEY AUTOINCREMENT,
    hh_id TEXT,
    person TEXT DEFAULT '',
    search_name TEXT DEFAULT '',
    user_id INTEGER DEFAULT NULL,
    search_id INTEGER DEFAULT NULL,
    criteria_hash TEXT DEFAULT '',
    title TEXT NOT NULL DEFAULT '',
    company TEXT DEFAULT '',
    employer_name TEXT DEFAULT '',
    salary_from INTEGER DEFAULT 0,
    salary_to INTEGER DEFAULT 0,
    currency TEXT DEFAULT 'RUR',
    salary_gross INTEGER DEFAULT 0,
    address TEXT DEFAULT '',
    district TEXT DEFAULT '',
    url TEXT DEFAULT '',
    experience TEXT DEFAULT '',
    employment TEXT DEFAULT '',
    key_skills TEXT DEFAULT '',
    trusted_employer INTEGER DEFAULT 0,
    valid_through TEXT DEFAULT '',
    scrape_status TEXT NOT NULL DEFAULT 'pending',
    -- scrape_attempts: failed per-vacancy scrape attempts (page loads that returned
    -- no JobPosting data). Rows past the retry cap stop being re-queued every run.
    scrape_attempts INTEGER DEFAULT 0,
    ai_score INTEGER DEFAULT 0,
    ai_verdict TEXT DEFAULT 'pending',
    ai_reason TEXT DEFAULT '',
    -- How routine vs. unusual the work itself is, independent of ai_score (which is
    -- fit-for-this-search) — 'red'/'yellow'/'green', see VacancyAiAnalyzer's prompt.
    -- novelty_note is the short human-readable reason, shown with the color in posts.
    novelty_color TEXT DEFAULT '',
    novelty_note TEXT DEFAULT '',
    -- none | queued | sent | approved | rejected — see ModerationService. Only
    -- touched for EDITORIAL (public-channel) searches when app.moderation.enabled.
    moderation_status TEXT NOT NULL DEFAULT 'none',
    -- ai_attempts: how many times this row was sent to the LLM while staying
    -- 'pending' (model silently omitted it from the answer). Past the cap the
    -- row is marked ai_verdict='error' instead of burning tokens forever.
    ai_attempts INTEGER DEFAULT 0,
    description TEXT DEFAULT '',
    status TEXT NOT NULL DEFAULT 'new',
    rejection_reason TEXT DEFAULT '',
    notes TEXT DEFAULT '',
    applied_at TEXT DEFAULT '',
    created_at TEXT NOT NULL DEFAULT '',
    updated_at TEXT NOT NULL DEFAULT '',
    source TEXT DEFAULT 'hh',
    source_query TEXT DEFAULT '',
    is_remote INTEGER DEFAULT 0,
    notified INTEGER DEFAULT 0,
    hh_published_at TEXT DEFAULT '',
    -- id и время нашей публикации в публичный канал (не путать с hh_published_at выше,
    -- которое приходит от hh.ru) — нужны, чтобы пост можно было найти, удалить или дополнить
    channel_message_id TEXT DEFAULT NULL,
    channel_published_at TEXT DEFAULT NULL,
    -- очередь VK: queued / sent / failed; id поста и время — чтобы пост можно было найти
    vk_status TEXT DEFAULT NULL,
    vk_queued_at TEXT DEFAULT NULL,
    vk_post_id TEXT DEFAULT NULL,
    vk_published_at TEXT DEFAULT NULL,
    ai_model TEXT DEFAULT NULL,
    found_by_scan INTEGER DEFAULT 0,
    -- dedup_key: normalized title+employer (city-independent) — lets the pipeline
    -- recognize "same real posting, different city" (e.g. the same remote support
    -- role listed separately for Moscow and Ufa) even though hh_id differs.
    dedup_key TEXT DEFAULT '',
    -- Freshness re-check: when the posting was last confirmed live on hh.ru,
    -- and when it was found closed/archived (NULL = considered active).
    last_checked_at TEXT DEFAULT NULL,
    closed_at TEXT DEFAULT NULL,
    -- Delayed dual-publish (see searches.delayed_chat_id): set once, when this row's
    -- primary notification fires, to now + delayed_publish_minutes. delayed_notified
    -- flips to 1 once the scheduler has actually sent it to the delayed destination.
    delayed_publish_at TEXT DEFAULT NULL,
    delayed_notified INTEGER DEFAULT 0,
    -- Publish queue (see searches.publish_pace_minutes): when set, this row's own
    -- primary send is due at this time instead of immediately; the scheduler marks
    -- the regular `notified` flag once actually sent — this isn't a second
    -- destination like delayed_publish_at, just a paced primary one.
    queued_publish_at TEXT DEFAULT NULL,
    -- Opaque per-row token for the /go/{token} click-tracking redirect (see
    -- ClickTrackingController) — NOT the row's own id, so a reader can't infer
    -- table size / row count from a link they were sent. Generated lazily by
    -- ClickTrackingService only once app.public-base-url is actually configured;
    -- most rows never get one.
    click_token TEXT DEFAULT NULL,
    UNIQUE(hh_id, person, search_name)
);

-- Per-user overlay for shared (is_global) search results: each user tracks their own
-- status/notes/response for a vacancy that everyone sees, without duplicating the
-- vacancy row itself. Vacancies from personal searches never get a row here — their
-- status lives directly on vacancies, unchanged.
CREATE TABLE IF NOT EXISTS user_vacancy_status (
    id INTEGER PRIMARY KEY AUTOINCREMENT,
    user_id INTEGER NOT NULL REFERENCES users(id) ON DELETE CASCADE,
    vacancy_id INTEGER NOT NULL REFERENCES vacancies(id) ON DELETE CASCADE,
    status TEXT NOT NULL DEFAULT 'new',
    rejection_reason TEXT DEFAULT '',
    notes TEXT DEFAULT '',
    applied_at TEXT DEFAULT '',
    updated_at TEXT NOT NULL,
    UNIQUE(user_id, vacancy_id)
);

CREATE TABLE IF NOT EXISTS tags (
    id INTEGER PRIMARY KEY AUTOINCREMENT,
    vacancy_id INTEGER NOT NULL REFERENCES vacancies(id) ON DELETE CASCADE,
    name TEXT NOT NULL
);

CREATE TABLE IF NOT EXISTS history (
    id INTEGER PRIMARY KEY AUTOINCREMENT,
    vacancy_id INTEGER NOT NULL REFERENCES vacancies(id) ON DELETE CASCADE,
    action TEXT NOT NULL,
    details TEXT DEFAULT '',
    created_at TEXT NOT NULL DEFAULT ''
);

-- One row per click through /go/{token} (see ClickTrackingController) — a table,
-- not just a counter column, so "did today's post get clicked today" can actually
-- be answered later, the same way this app's own daily log/publication audits work.
CREATE TABLE IF NOT EXISTS vacancy_clicks (
    id INTEGER PRIMARY KEY AUTOINCREMENT,
    vacancy_id INTEGER NOT NULL REFERENCES vacancies(id) ON DELETE CASCADE,
    clicked_at TEXT NOT NULL
);

-- Paid early-access subscribers of the Telegram bot (see FeatureFlags.subscriptionsEnabled
-- and TelegramBotPoller). One row per Telegram user; telegram_chat_id is their private
-- chat with the bot, used to broadcast approved vacancies instantly (searches.subscriber_feed).
CREATE TABLE IF NOT EXISTS subscriptions (
    id INTEGER PRIMARY KEY AUTOINCREMENT,
    telegram_user_id INTEGER NOT NULL,
    telegram_chat_id INTEGER NOT NULL,
    -- pending: /subscribe seen, no confirmed payment yet. active: paid, current
    -- (may still be cancel_requested — see below). expired: past expires_at, never
    -- cancelled. cancelled: past expires_at AND the user had asked to stop.
    status TEXT NOT NULL DEFAULT 'pending',
    plan_price_rub INTEGER NOT NULL DEFAULT 200,
    started_at TEXT DEFAULT NULL,
    expires_at TEXT DEFAULT NULL,
    payment_provider TEXT DEFAULT 'stub',
    external_payment_id TEXT DEFAULT NULL,
    -- /cancel on an active subscription does NOT cut access early — it sets this
    -- instead and status stays 'active' until expires_at, same as before. expireDue
    -- reads it once at expiry to decide expired vs cancelled; the renewal-reminder
    -- job skips rows with this set, since sending "продлите" to someone who just
    -- told you to stop would be the wrong message. /subscribe on an active row with
    -- this set just clears it — resuming needs no new payment, nothing lapsed.
    cancel_requested INTEGER NOT NULL DEFAULT 0,
    -- Set once a renewal reminder has actually been sent, so the daily check doesn't
    -- re-notify the same person every time it runs during the reminder window.
    renewal_reminder_sent_at TEXT DEFAULT NULL,
    created_at TEXT NOT NULL,
    updated_at TEXT NOT NULL,
    UNIQUE(telegram_user_id)
);
-- subscriptions is a new table (unlike the columns above, added via CREATE TABLE IF NOT
-- EXISTS on every boot) so an index on it is safe directly here — no risk of referencing
-- a column that doesn't exist yet on an existing DB.
CREATE INDEX IF NOT EXISTS idx_sub_status ON subscriptions(status);

-- Semi-automatic "comment radar" findings — a post in some OTHER community that looks
-- like someone asking about remote-work job search. The app only finds candidates and
-- drafts a reply via AI; a human always posts the actual comment from their own VK
-- profile (see CommentRadarService/VkReaderClient) — nothing here is ever auto-sent.
CREATE TABLE IF NOT EXISTS comment_radar_findings (
    id INTEGER PRIMARY KEY AUTOINCREMENT,
    -- 'vk' is the only implemented source right now; 'telegram' is reserved for a
    -- previously-planned but unimplemented sibling feature, so this column exists to
    -- avoid a schema migration if that gets built later.
    platform TEXT NOT NULL DEFAULT 'vk',
    source_ref TEXT NOT NULL,
    post_id TEXT NOT NULL,
    post_link TEXT NOT NULL,
    author_hint TEXT DEFAULT '',
    post_text TEXT NOT NULL,
    matched_keyword TEXT DEFAULT '',
    draft_reply TEXT DEFAULT '',
    status TEXT NOT NULL DEFAULT 'new',
    created_at TEXT NOT NULL,
    updated_at TEXT NOT NULL,
    UNIQUE(platform, post_id)
);
CREATE INDEX IF NOT EXISTS idx_radar_status ON comment_radar_findings(status);

-- VK comment spam moderation findings in OUR OWN community (VkCommentModerationService).
-- Dry-run phase: detection + LLM verdict + admin decision only, no delete/ban actions.
-- Ham rows are kept for dedup so a comment never burns AI tokens twice.
CREATE TABLE IF NOT EXISTS vk_comment_findings (
    id INTEGER PRIMARY KEY AUTOINCREMENT,
    comment_id INTEGER NOT NULL,
    post_id TEXT NOT NULL,
    post_link TEXT NOT NULL,
    comment_link TEXT NOT NULL,
    author_id INTEGER NOT NULL,
    author_link TEXT NOT NULL,
    text TEXT NOT NULL,
    verdict TEXT NOT NULL DEFAULT 'unknown',
    confidence REAL NOT NULL DEFAULT 0,
    reason TEXT DEFAULT '',
    status TEXT NOT NULL DEFAULT 'new',
    action_status TEXT DEFAULT NULL,
    action_error TEXT DEFAULT NULL,
    acted_at TEXT DEFAULT NULL,
    created_at TEXT NOT NULL,
    updated_at TEXT NOT NULL,
    UNIQUE(comment_id)
);
CREATE INDEX IF NOT EXISTS idx_vkcomment_status ON vk_comment_findings(status);

CREATE INDEX IF NOT EXISTS idx_vac_hh_id ON vacancies(hh_id);
CREATE INDEX IF NOT EXISTS idx_vac_status ON vacancies(status);
CREATE INDEX IF NOT EXISTS idx_vac_score ON vacancies(ai_score);
CREATE INDEX IF NOT EXISTS idx_vac_district ON vacancies(district);
CREATE INDEX IF NOT EXISTS idx_vac_verdict ON vacancies(ai_verdict);
CREATE INDEX IF NOT EXISTS idx_vac_remote ON vacancies(is_remote);
CREATE INDEX IF NOT EXISTS idx_vac_notified ON vacancies(notified);
CREATE INDEX IF NOT EXISTS idx_vac_source ON vacancies(source);
CREATE INDEX IF NOT EXISTS idx_vac_person ON vacancies(person);
CREATE INDEX IF NOT EXISTS idx_vac_search_name ON vacancies(search_name);
CREATE INDEX IF NOT EXISTS idx_vac_scrape_status ON vacancies(scrape_status);
CREATE INDEX IF NOT EXISTS idx_vac_user_id ON vacancies(user_id);
CREATE INDEX IF NOT EXISTS idx_vac_criteria_hash ON vacancies(hh_id, criteria_hash);
-- Covers findScrapePending/findPending's "WHERE person=? AND search_name=? AND ..."
-- shape directly, instead of relying on SQLite intersecting the single-column
-- person/search_name/scrape_status/verdict indexes above for every pipeline run.
CREATE INDEX IF NOT EXISTS idx_vac_person_search ON vacancies(person, search_name);
-- findUnnotifiedApproved runs for every job on every pipeline tick. Without this the
-- planner picked idx_vac_notified — an index over a two-value column, under which
-- ~20k rows sit at notified=0 — and scanned them all, then ran the dedup_key NOT EXISTS
-- subquery over that same index for each. Measured on the live 48k-row database:
-- 205 ms before, 3 ms with this index, 1 ms once sqlite_stat1 exists (see ANALYZE in
-- SchemaMigrator). The cost grows with the unnotified backlog, which only ever grows.
CREATE INDEX IF NOT EXISTS idx_vac_approved_unnotified
    ON vacancies(person, search_name, ai_verdict, notified, ai_score DESC);
CREATE INDEX IF NOT EXISTS idx_tags_vid ON tags(vacancy_id);
CREATE INDEX IF NOT EXISTS idx_hist_vid ON history(vacancy_id);
CREATE INDEX IF NOT EXISTS idx_searches_user_id ON searches(user_id);
-- Indexes on columns added after the initial release (dedup_key, is_global, and the
-- user_vacancy_status table) are NOT here: this script runs unconditionally on every
-- boot (mode: always), including against an existing pre-upgrade DB where those
-- columns don't exist yet on the *first* boot after upgrading — an index statement
-- referencing a missing column fails immediately and prevents the app from starting
-- at all, before SchemaMigrator ever gets a chance to add the column. SchemaMigrator
-- creates these same indexes itself, right after it adds the column.

-- Статьи и опросы для сообщества VK (20.09.2026). Контент-план на неделю составляется по
-- каталогу тем (ContentTopics) с защитой от повторов по topic_key; текст генерирует модель
-- (ArticleGenerator) на основе реальных данных из этой же базы; публикует VkPublishQueue в
-- свой слот. status: planned → generated → published | failed.
CREATE TABLE IF NOT EXISTS vk_articles (
    id INTEGER PRIMARY KEY AUTOINCREMENT,
    topic_key TEXT NOT NULL,
    kind TEXT NOT NULL DEFAULT 'article',      -- article | poll
    title TEXT DEFAULT '',
    body TEXT DEFAULT '',
    poll_options TEXT DEFAULT '',               -- JSON-массив вариантов для kind=poll
    status TEXT NOT NULL DEFAULT 'planned',
    planned_for TEXT NOT NULL,                  -- дата YYYY-MM-DD по часовому поясу VK
    generated_at TEXT DEFAULT NULL,
    published_at TEXT DEFAULT NULL,
    vk_post_id TEXT DEFAULT NULL,
    created_at TEXT NOT NULL,
    tg_status TEXT DEFAULT NULL,                -- дубль в Telegram: pending | sent
    gen_attempts INTEGER DEFAULT 0,             -- сколько раз модель не дала годный текст
    publish_attempts INTEGER DEFAULT 0          -- сколько раз стену VK не удалось постить
);
CREATE INDEX IF NOT EXISTS idx_vk_articles_topic ON vk_articles(topic_key, published_at);
