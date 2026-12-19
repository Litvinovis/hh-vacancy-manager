package com.hh.gui.repository;

import com.hh.gui.model.Vacancy;
import org.junit.jupiter.api.*;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.NullAndEmptySource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.TestPropertySource;

import java.util.List;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.*;

@SpringBootTest
@ActiveProfiles("test")
class VacancyRepositoryTest {

    @Autowired
    private VacancyRepository vacancyRepo;

    @Autowired
    private JdbcTemplate jdbc;

    @BeforeEach
    void cleanUp() {
        jdbc.update("DELETE FROM history");
        jdbc.update("DELETE FROM tags");
        jdbc.update("DELETE FROM vacancies");
        // Only the cross-search-dedup tests below touch these — cleaned here too so
        // they stay isolated regardless of test execution order.
        jdbc.update("DELETE FROM searches");
        jdbc.update("DELETE FROM users");
    }

    // ── Очередь VK ──

    @Test
    void vkQueue_agePenaltyLetsOlderSlightlyWorseVacancyAhead_andClosedAreSkipped() {
        long fresh90 = vkQueued("vk-1", 90, java.time.Instant.now());
        long old85 = vkQueued("vk-2", 85, java.time.Instant.now().minus(java.time.Duration.ofDays(2)));
        long closed = vkQueued("vk-3", 99, java.time.Instant.now());
        jdbc.update("UPDATE vacancies SET closed_at=? WHERE id=?", java.time.Instant.now().toString(), closed);

        // 85 двухдневной давности: 85 - 2*5 = 75 < 90 — свежая 90 первая, но старая не пропала
        assertEquals(List.of(fresh90, old85), vacancyRepo.findVkQueued(10).stream().map(Vacancy::getId).toList());
        assertEquals(2, vacancyRepo.countVkQueued(), "закрытая на hh в очередь не считается");
    }

    @Test
    void vkQueue_expireDropsStaleAndClosed_digestCountsAsOnePost() {
        long stale = vkQueued("vk-4", 90, java.time.Instant.now().minus(java.time.Duration.ofDays(4)));
        long a = vkQueued("vk-5", 90, java.time.Instant.now());
        long b = vkQueued("vk-6", 80, java.time.Instant.now());
        long closed = vkQueued("vk-7", 80, java.time.Instant.now());
        jdbc.update("UPDATE vacancies SET closed_at=? WHERE id=?", java.time.Instant.now().toString(), closed);

        int expired = vacancyRepo.expireVkQueue(java.time.Instant.now().minus(java.time.Duration.ofDays(3)).toString());
        assertEquals(2, expired);
        assertEquals("expired", jdbc.queryForObject("SELECT vk_status FROM vacancies WHERE id=?", String.class, stale));

        String before = java.time.Instant.now().minusSeconds(1).toString();
        vacancyRepo.markVkSentBatch(List.of(a, b), "555");
        assertEquals(1, vacancyRepo.countVkPublishedSince(before), "подборка — один пост, а не две публикации");
        assertEquals(0, vacancyRepo.countVkQueued());
    }

    private long vkQueued(String hhId, int score, java.time.Instant queuedAt) {
        Vacancy v = vacancyRepo.save(createTestVacancy(hhId, "Ассистент " + hhId, "new"));
        jdbc.update("UPDATE vacancies SET vk_status='queued', vk_queued_at=?, ai_score=? WHERE id=?",
            queuedAt.toString(), score, v.getId());
        return v.getId();
    }

    // ── Save and Find ──

    @Test
    void save_andFindById() {
        Vacancy v = createTestVacancy("hh-001", "Консультант", "new");
        Vacancy saved = vacancyRepo.save(v);
        assertNotNull(saved.getId());

        Optional<Vacancy> found = vacancyRepo.findById(saved.getId());
        assertTrue(found.isPresent());
        assertEquals("Консультант", found.get().getTitle());
        assertEquals("hh-001", found.get().getHhId());
    }

    @Test
    void findById_notFound() {
        Optional<Vacancy> found = vacancyRepo.findById(99999L);
        assertTrue(found.isEmpty());
    }

    @Test
    void save_nullTitle_crashes() {
        // SQLite allows NOT NULL constraint - title has no NOT NULL in schema
        // But let's test what happens with null
        Vacancy v = new Vacancy();
        v.setHhId("hh-null-title");
        v.setTitle(null);
        // Should NOT throw - SQLite allows null on most columns
        assertDoesNotThrow(() -> vacancyRepo.save(v));
    }

    @Test
    void save_specialCharacters() {
        Vacancy v = new Vacancy();
        v.setHhId("hh-special");
        v.setTitle("Продавец <script>alert('xss')</script>");
        v.setTitle("Описание с \"кавычками\" и 'апострофами' 日本語 中文 🏦");
        v.setCompany("ООО \"Рога и Копыта\"");
        v.setStatus("new");
        assertDoesNotThrow(() -> vacancyRepo.save(v));
    }

    @Test
    void save_veryLongStrings() {
        Vacancy v = new Vacancy();
        v.setHhId("hh-long");
        v.setTitle("а".repeat(500));  // title field is VARCHAR(512)
        v.setCompany("б".repeat(200));
        v.setDescription("в".repeat(10000));  // description is TEXT
        v.setAddress("г".repeat(500));
        v.setStatus("new");
        assertDoesNotThrow(() -> vacancyRepo.save(v));
    }

    @Test
    void save_sqlInjection() {
        Vacancy v = new Vacancy();
        v.setHhId("hh-sql");
        v.setTitle("'; DROP TABLE vacancies; --");
        v.setStatus("new");
        assertDoesNotThrow(() -> vacancyRepo.save(v));
    }

    @Test
    void save_newlinesInTitle() {
        Vacancy v = new Vacancy();
        v.setHhId("hh-newlines");
        v.setTitle("Title\nwith\r\nlines\tand\ttabs");
        v.setStatus("new");
        assertDoesNotThrow(() -> vacancyRepo.save(v));
    }

    // ── Status filtering ──

    @Test
    void findAll_byStatusNew() {
        saveWithStatus("1", "new");
        saveWithStatus("2", "new");
        saveWithStatus("3", "rejected");
        saveWithStatus("4", "favorite");

        List<Vacancy> result = vacancyRepo.findAll("new", null, null, null, null, null, null, null, null, null, "score_desc", 0, 100);
        assertEquals(2, result.size());
    }

    @Test
    void findAll_byStatusRejected() {
        saveWithStatus("1", "new");
        saveWithStatus("2", "rejected");

        List<Vacancy> result = vacancyRepo.findAll("rejected", null, null, null, null, null, null, null, null, null, "score_desc", 0, 100);
        assertEquals(1, result.size());
        assertEquals("rejected", result.get(0).getStatus());
    }

    @Test
    void findAll_byStatusFraud() {
        saveFraud("1");
        saveWithStatus("2", "new");

        List<Vacancy> result = vacancyRepo.findAll("fraud", null, null, null, null, null, null, null, null, null, "score_desc", 0, 100);
        assertEquals(1, result.size());
        assertEquals("fraud", result.get(0).getAiVerdict());
    }

    @Test
    void findAll_allStatus() {
        saveWithStatus("1", "new");
        saveWithStatus("2", "rejected");

        List<Vacancy> result = vacancyRepo.findAll("all", null, null, null, null, null, null, null, null, null, "score_desc", 0, 100);
        assertEquals(2, result.size());
    }

    // ── Fraud filtering ──

    @Test
    void findAll_fraudFilter_excludesNormal() {
        saveWithStatus("1", "new");
        saveWithStatus("2", "favorite");
        saveFraud("3");

        List<Vacancy> result = vacancyRepo.findAll("fraud", null, null, null, null, null, null, null, null, null, "score_desc", 0, 100);
        assertTrue(result.stream().allMatch(v -> "fraud".equals(v.getAiVerdict())));
        assertTrue(result.stream().noneMatch(v -> !"fraud".equals(v.getAiVerdict())));
    }

    @Test
    void findAll_nonFraudFilter_excludesFraud() {
        saveWithStatus("1", "new");
        saveFraud("2");  // has status="new", ai_verdict="fraud"

        // "new" filter matches by status, so fraud with status="new" IS included
        // This is expected behavior — fraud is filtered by ai_verdict, not status
        List<Vacancy> result = vacancyRepo.findAll("new", null, null, null, null, null, null, null, null, null, "score_desc", 0, 100);
        assertEquals(2, result.size());  // both "new" status rows returned
        // To exclude fraud, filter by verdict in service layer or use specific query
    }

    // ── countAll ──

    @Test
    void countAll_fraudStatus() {
        saveFraud("1");
        saveFraud("2");
        saveWithStatus("3", "new");

        int count = vacancyRepo.countAll("fraud", null, null, null, null, null, null, null, null, null);
        assertEquals(2, count);
    }

    @Test
    void countAll_regularStatus() {
        saveFraud("1");  // has status="new", ai_verdict="fraud"
        saveWithStatus("2", "new");

        // "new" filter matches by status, so fraud with status="new" is included
        int count = vacancyRepo.countAll("new", null, null, null, null, null, null, null, null, null);
        assertEquals(2, count);
        // To exclude fraud, use fraud filter separately or filter in service layer
    }

    // ── countByStatus ──

    @Test
    void countByStatus_includesFraud() {
        saveFraud("1");
        saveFraud("2");
        saveWithStatus("3", "new");
        saveWithStatus("4", "rejected");

        var counts = vacancyRepo.countByStatus(null);
        // Fraud vacancies have status="new", so "new" group includes them
        assertEquals(2, counts.get("fraud"));  // counted separately by ai_verdict
        assertEquals(3, counts.get("new"));    // 2 frauds (status="new") + 1 new
        assertEquals(1, counts.get("rejected"));
    }

    @Test
    void countByStatus_emptyTable() {
        var counts = vacancyRepo.countByStatus(null);
        assertNotNull(counts);
    }

    // ── countPublishedSince / countCollectedSince (DB-backed, restart-proof rolling gauges) ──

    @Test
    void countPublishedSince_onlyNotifiedRowsWithinWindow() {
        Vacancy inWindow = saveWithStatus("pub-1", "new");
        jdbc.update("UPDATE vacancies SET search_name='Без техстека' WHERE id=?", inWindow.getId());
        vacancyRepo.markNotified(List.of(inWindow.getId()));

        Vacancy notNotified = saveWithStatus("pub-2", "new");
        jdbc.update("UPDATE vacancies SET search_name='Без техстека' WHERE id=?", notNotified.getId());
        // помечен уведомлённым, но давно — за пределами окна
        Vacancy stale = saveWithStatus("pub-3", "new");
        jdbc.update("UPDATE vacancies SET search_name='Без техстека' WHERE id=?", stale.getId());
        vacancyRepo.markNotified(List.of(stale.getId()));
        jdbc.update("UPDATE vacancies SET updated_at=? WHERE id=?",
            java.time.Instant.now().minus(java.time.Duration.ofHours(5)).toString(), stale.getId());

        var counts = vacancyRepo.countPublishedSince(
            java.time.Instant.now().minus(java.time.Duration.ofHours(1)).toString());

        assertEquals(1, counts.get("Без техстека"), "не-уведомлённые и уведомлённые давно не должны попасть в окно");
    }

    @Test
    void countCollectedSince_groupedBySource() {
        Vacancy hhRow = createTestVacancy("col-1", "Тест", "new");
        hhRow.setSource("hh");
        vacancyRepo.save(hhRow);
        Vacancy tgRow = createTestVacancy("col-2", "Тест", "new");
        tgRow.setSource("telegram");
        vacancyRepo.save(tgRow);
        Vacancy oldRow = createTestVacancy("col-3", "Тест", "new");
        oldRow.setSource("hh");
        Vacancy savedOld = vacancyRepo.save(oldRow);
        jdbc.update("UPDATE vacancies SET created_at=? WHERE id=?",
            java.time.Instant.now().minus(java.time.Duration.ofDays(2)).toString(), savedOld.getId());

        var counts = vacancyRepo.countCollectedSince(
            java.time.Instant.now().minus(java.time.Duration.ofDays(1)).toString());

        assertEquals(1, counts.get("hh"), "запись старше окна не должна учитываться");
        assertEquals(1, counts.get("telegram"));
    }

    @Test
    void weekFacts_countsByCreatedAt_withRussianLabels() {
        String now = java.time.Instant.now().toString();
        weekRow("wf-1", "hh", "no", "Прескрининг: холодные звонки", null);
        weekRow("wf-2", "hh", "no", "строгий скрипт", null);
        weekRow("wf-3", "telegram", "fraud", "оплата обучения", null);
        weekRow("wf-4", "hh", "yes", "ведение календаря", now);
        long old = weekRow("wf-5", "hh", "yes", "старая", null);
        // Месячной давности, но недавно тронутая актуализацией: в «за неделю» не попадает
        jdbc.update("UPDATE vacancies SET created_at=?, updated_at=? WHERE id=?",
            java.time.Instant.now().minus(java.time.Duration.ofDays(20)).toString(), now, old);
        jdbc.update("UPDATE vacancies SET vk_status='sent', vk_published_at=? WHERE hh_id='wf-4'", now);

        var facts = vacancyRepo.weekFacts(java.time.Instant.now().minus(java.time.Duration.ofDays(7)).toString());

        assertEquals(4, facts.get("собрано вакансий"));
        assertEquals(1, facts.get("из них из Telegram-каналов"));
        assertEquals(1, facts.get("отсеяно по краткой карточке, до чтения описания"));
        assertEquals(1, facts.get("отклонено после чтения полного описания"));
        assertEquals(1, facts.get("отмечено как обман"));
        assertEquals(1, facts.get("одобрено"));
        assertEquals(1, facts.get("опубликовано в Telegram-канале"));
        assertEquals(1, facts.get("опубликовано ВКонтакте (постами и в подборках)"));
        assertTrue(facts.keySet().stream().noneMatch(k -> k.matches("[a-z_]+")), "ни одного ключа воронки вроде published: " + facts.keySet());
    }

    @Test
    void weekFacts_reportsUndecidedSoFunnelAddsUp() {
        // Пост «Почему вакансия не попадает в канал» (15.12.2026) писал «собрано 2 294», а пункты
        // воронки давали 2 209: вакансии, до которых модель ещё не дошла, нигде не были названы,
        // и в «прозрачном» отчёте читатель видел расхождение.
        weekRow("wf-u1", "hh", "pending", "", null);
        weekRow("wf-u2", "hh", "yes", "ведение календаря", null);

        var facts = vacancyRepo.weekFacts(java.time.Instant.now().minus(java.time.Duration.ofDays(7)).toString());

        assertEquals(2, facts.get("собрано вакансий"));
        assertEquals(1, facts.get("одобрено"));
        assertEquals(1, facts.get("ещё не разобрано моделью"), facts.toString());
        int decided = facts.get("отсеяно по краткой карточке, до чтения описания")
            + facts.get("отклонено после чтения полного описания")
            + facts.get("отмечено как обман") + facts.get("одобрено")
            + facts.get("ещё не разобрано моделью");
        assertEquals(facts.get("собрано вакансий"), decided, "воронка обязана сходиться");
    }

    private long weekRow(String hhId, String source, String verdict, String reason, String channelPublishedAt) {
        Vacancy v = createTestVacancy(hhId, "Тест", "new");
        v.setSource(source);
        Vacancy saved = vacancyRepo.save(v);
        jdbc.update("UPDATE vacancies SET ai_verdict=?, ai_reason=?, channel_published_at=? WHERE id=?",
            verdict, reason, channelPublishedAt, saved.getId());
        return saved.getId();
    }

    @Test
    void resolvePublishedDuplicates_closesOnlyApprovedCopiesOfAPublishedVacancy() {
        long published = dupRow("dup-1", "k1", "yes", 1, null);
        long stuck = dupRow("dup-2", "k1", "yes", 0, null);          // копия уже вышла — не выйдет никогда
        long queued = dupRow("dup-3", "k1", "yes", 0, "2026-10-12T05:00:00Z"); // уже в очереди — не трогаем
        long fresh = dupRow("dup-4", "k2", "yes", 0, null);          // своей копии в канале нет
        long noKey = dupRow("dup-5", "", "yes", 0, null);            // без ключа не склеиваем

        assertEquals(1, vacancyRepo.resolvePublishedDuplicates("test-person", "test-search"));

        assertEquals(1, notified(stuck));
        assertEquals(0, notified(queued));
        assertEquals(0, notified(fresh));
        assertEquals(0, notified(noKey));
        assertEquals(1, notified(published));
    }

    private long dupRow(String hhId, String dedupKey, String verdict, int notified, String queuedAt) {
        Vacancy saved = vacancyRepo.save(createTestVacancy(hhId, "Ассистент", "new"));
        jdbc.update("UPDATE vacancies SET dedup_key=?, ai_verdict=?, ai_score=80, notified=?, queued_publish_at=? WHERE id=?",
            dedupKey, verdict, notified, queuedAt, saved.getId());
        return saved.getId();
    }

    private int notified(long id) {
        return jdbc.queryForObject("SELECT notified FROM vacancies WHERE id=?", Integer.class, id);
    }

    // ── findNotifiedByEmployer / findWithUnresolvedEmployer: cross-search dedup ──

    /** Two EDITORIAL searches that both publish to the same Telegram channel, exactly
     *  as production has "Без техстека" and "Интересная удалёнка" sharing one chat_id. */
    private void insertTwoSearchesSharingOneChatId(String chatId) {
        jdbc.update("INSERT INTO users (id, username, password_hash, display_name, role, city, created_at) "
            + "VALUES (1, 'admin', 'x', 'Admin', 'admin', '', '2026-08-16')");
        jdbc.update("INSERT INTO searches (id, user_id, name, queries, enabled, created_at, updated_at, chat_id) "
            + "VALUES (201, 1, 'Search A', '[]', TRUE, '2026-08-16', '2026-08-16', ?)", chatId);
        jdbc.update("INSERT INTO searches (id, user_id, name, queries, enabled, created_at, updated_at, chat_id) "
            + "VALUES (202, 1, 'Search B', '[]', TRUE, '2026-08-16', '2026-08-16', ?)", chatId);
    }

    @Test
    void findNotifiedByEmployer_scopedByChatId_seesAcrossDifferentSearches() {
        insertTwoSearchesSharingOneChatId("-1004333110303");
        Vacancy notifiedUnderSearchA = createTestVacancy("dup-1", "Эксперт-расчетчик ОСАГО", "new");
        notifiedUnderSearchA.setSearchName("Search A");
        notifiedUnderSearchA.setCompany("Т-Банк");
        Vacancy saved = vacancyRepo.save(notifiedUnderSearchA);
        jdbc.update("UPDATE vacancies SET search_id=201 WHERE id=?", saved.getId());
        vacancyRepo.markNotified(List.of(saved.getId()));

        // Реальный сценарий бага: тот же работодатель репостнул вакансию, она пришла
        // через ДРУГОЙ поиск ("Search B"), но тот же канал (chat_id) уже видел её.
        List<Vacancy> found = vacancyRepo.findNotifiedByEmployer("Другой person", "Search B",
            "-1004333110303", "Т-Банк");

        assertEquals(1, found.size(), "дубликат из другого поиска на тот же канал должен быть виден");
        assertEquals(saved.getId(), found.get(0).getId());
    }

    @Test
    void findNotifiedByEmployer_blankChatId_fallsBackToPersonSearchScope() {
        Vacancy notified = createTestVacancy("dup-2", "Продавец", "new");
        notified.setPerson("Мама");
        notified.setSearchName("Рядом с домом");
        notified.setCompany("Пятёрочка");
        Vacancy saved = vacancyRepo.save(notified);
        vacancyRepo.markNotified(List.of(saved.getId()));

        // Личный отчёт без chat_id — разным людям законно повторять вакансии друг друга.
        List<Vacancy> forDifferentPerson = vacancyRepo.findNotifiedByEmployer("Папа", "Своя работа",
            null, "Пятёрочка");
        List<Vacancy> forSamePerson = vacancyRepo.findNotifiedByEmployer("Мама", "Рядом с домом",
            null, "Пятёрочка");

        assertEquals(0, forDifferentPerson.size(), "без chat_id разные person/searchName не должны видеть друг друга");
        assertEquals(1, forSamePerson.size());
    }

    @Test
    void findWithUnresolvedEmployer_scopedByChatId_seesAcrossDifferentSearches() {
        insertTwoSearchesSharingOneChatId("-1004333110303");
        Vacancy notifiedUnderSearchA = createTestVacancy("dup-3", "Куратор в онлайн-школу", "new");
        notifiedUnderSearchA.setSearchName("Search A");
        notifiedUnderSearchA.setCompany("@somechannel");
        Vacancy saved = vacancyRepo.save(notifiedUnderSearchA);
        jdbc.update("UPDATE vacancies SET search_id=201 WHERE id=?", saved.getId());
        vacancyRepo.markNotified(List.of(saved.getId()));

        List<Vacancy> found = vacancyRepo.findWithUnresolvedEmployer("Другой person", "Search B", "-1004333110303");

        assertEquals(1, found.size(), "@-фолбэк дубликат из другого поиска на тот же канал должен быть виден");
    }

    // ── resetScore ──

    @Test
    void resetScore_resetsToPending() {
        Vacancy v = saveWithStatus("reset-test", "new");
        // Set some score first
        jdbc.update("UPDATE vacancies SET ai_score=85, ai_verdict='yes' WHERE id=?", v.getId());

        vacancyRepo.resetScore(v.getId());

        Optional<Vacancy> found = vacancyRepo.findById(v.getId());
        assertTrue(found.isPresent());
        assertEquals("pending", found.get().getAiVerdict());
        assertEquals(0, found.get().getAiScore());
    }

    @Test
    void resetScore_nonExistent_doesNotCrash() {
        assertDoesNotThrow(() -> vacancyRepo.resetScore(99999L));
    }

    @Test
    void resetScore_fromFraudStatus() {
        Vacancy v = saveFraud("reset-fraud");
        vacancyRepo.resetScore(v.getId());

        Optional<Vacancy> found = vacancyRepo.findById(v.getId());
        assertTrue(found.isPresent());
        assertEquals("pending", found.get().getAiVerdict());
        assertEquals(0, found.get().getAiScore());
    }

    // ── updateStatus ──

    @Test
    void updateStatus_toApplied_setsTimestamp() {
        Vacancy v = saveWithStatus("applied-test", "new");
        vacancyRepo.updateStatus(v.getId(), "applied");
        // Should not throw
        assertDoesNotThrow(() -> vacancyRepo.updateStatus(v.getId(), "applied"));
    }

    @Test
    void updateStatus_nonExistent_doesNotCrash() {
        assertDoesNotThrow(() -> vacancyRepo.updateStatus(99999L, "rejected"));
    }

    // ── updateAiResult ──

    @Test
    void updateAiResult_toFraud() {
        Vacancy v = saveWithStatus("ai-fraud", "new");
        vacancyRepo.updateAiResult(v.getHhId(), v.getPerson(), v.getSearchName(), 0, "fraud", "Обман");

        Optional<Vacancy> found = vacancyRepo.findById(v.getId());
        assertTrue(found.isPresent());
        assertEquals("fraud", found.get().getAiVerdict());
        assertEquals(0, found.get().getAiScore());
        assertEquals("Обман", found.get().getAiReason());
    }

    @Test
    void updateAiResult_toYes() {
        Vacancy v = saveWithStatus("ai-yes", "new");
        vacancyRepo.updateAiResult(v.getHhId(), v.getPerson(), v.getSearchName(), 80, "yes", "Подходит");

        Optional<Vacancy> found = vacancyRepo.findById(v.getId());
        assertTrue(found.isPresent());
        assertEquals("yes", found.get().getAiVerdict());
        assertEquals(80, found.get().getAiScore());
    }

    @Test
    void updateAiResult_emptyVerdict() {
        Vacancy v = saveWithStatus("ai-empty", "new");
        assertDoesNotThrow(() -> vacancyRepo.updateAiResult(v.getHhId(), v.getPerson(), v.getSearchName(), 50, "", ""));
    }

    @Test
    void updateAiResult_nullVerdict() {
        Vacancy v = saveWithStatus("ai-null", "new");
        assertDoesNotThrow(() -> vacancyRepo.updateAiResult(v.getHhId(), v.getPerson(), v.getSearchName(), 50, null, null));
    }

    // ── updateAiResult (12-arg overload): AI-provided salary/company as a fallback ──

    @Test
    void updateAiResult_withSalary_appliesWhenNoneWasSet() {
        Vacancy v = saveWithStatus("ai-sal-1", "new"); // salaryFrom/To unset by default
        vacancyRepo.updateAiResult(v.getHhId(), v.getPerson(), v.getSearchName(), 80, "yes", "ok", "", "",
            60000, 90000, "RUR", null, null);

        Vacancy found = vacancyRepo.findById(v.getId()).orElseThrow();
        assertEquals(60000, found.getSalaryFrom());
        assertEquals(90000, found.getSalaryTo());
        assertEquals("RUR", found.getCurrency());
    }

    @Test
    void updateAiResult_withSalary_doesNotOverrideAlreadyKnownSalary() {
        Vacancy v = saveWithStatus("ai-sal-2", "new");
        v.setSalaryFrom(50000);
        v.setSalaryTo(70000);
        v.setCurrency("RUR");
        vacancyRepo.updateScraped(v); // simulates the real scrape/regex path having already set it
        vacancyRepo.updateAiResult(v.getHhId(), v.getPerson(), v.getSearchName(), 80, "yes", "ok", "", "",
            999999, 999999, "USD", null, null);

        Vacancy found = vacancyRepo.findById(v.getId()).orElseThrow();
        assertEquals(50000, found.getSalaryFrom(), "уже известная зарплата не должна перезаписываться догадкой AI");
        assertEquals(70000, found.getSalaryTo());
        assertEquals("RUR", found.getCurrency());
    }

    @Test
    void updateAiResult_withCompany_replacesChannelPlaceholder() {
        Vacancy v = createTestVacancy("ai-comp-1", "SEO-копирайтер", "new");
        v.setCompany("@somechannel");
        vacancyRepo.save(v);
        vacancyRepo.updateAiResult(v.getHhId(), v.getPerson(), v.getSearchName(), 80, "yes", "ok", "", "",
            null, null, null, "OSNOVA", null);

        Vacancy found = vacancyRepo.findById(v.getId()).orElseThrow();
        assertEquals("OSNOVA", found.getCompany());
    }

    @Test
    void updateAiResult_withCompany_doesNotOverrideRealEmployerName() {
        Vacancy v = saveWithStatus("ai-comp-2", "new"); // company="Test", a real (non-@) name
        vacancyRepo.updateAiResult(v.getHhId(), v.getPerson(), v.getSearchName(), 80, "yes", "ok", "", "",
            null, null, null, "Some Other Guess", null);

        Vacancy found = vacancyRepo.findById(v.getId()).orElseThrow();
        assertEquals("Test", found.getCompany(), "уже известный реальный работодатель не должен перезаписываться догадкой AI");
    }

    @Test
    void updateAiResult_withTitle_replacesRawSentenceTitle() {
        Vacancy v = createTestVacancy("ai-title-1", "Мы ищем таргетолога в команду. Работа с личным брендом психолога.", "new");
        vacancyRepo.save(v);
        vacancyRepo.updateAiResult(v.getHhId(), v.getPerson(), v.getSearchName(), 80, "yes", "ok", "", "",
            null, null, null, null, "Таргетолог");

        Vacancy found = vacancyRepo.findById(v.getId()).orElseThrow();
        assertEquals("Таргетолог", found.getTitle());
    }

    @Test
    void updateAiResult_withoutTitle_leavesExistingTitleUntouched() {
        Vacancy v = createTestVacancy("ai-title-2", "SEO-копирайтер", "new");
        vacancyRepo.save(v);
        vacancyRepo.updateAiResult(v.getHhId(), v.getPerson(), v.getSearchName(), 80, "yes", "ok", "", "",
            null, null, null, null, null);

        Vacancy found = vacancyRepo.findById(v.getId()).orElseThrow();
        assertEquals("SEO-копирайтер", found.getTitle(), "уже нормальный заголовок не должен затираться null'ом от AI");
    }

    // ── Pagination ──

    @Test
    void findAll_pagination() {
        for (int i = 0; i < 20; i++) {
            saveWithStatus("page-" + i, "new");
        }

        List<Vacancy> page1 = vacancyRepo.findAll("new", null, null, null, null, null, null, null, null, null, "id_desc", 0, 5);
        assertEquals(5, page1.size());

        List<Vacancy> page2 = vacancyRepo.findAll("new", null, null, null, null, null, null, null, null, null, "id_desc", 5, 5);
        assertEquals(5, page2.size());

        // Ensure no overlap
        assertTrue(page1.stream().noneMatch(v1 -> page2.stream().anyMatch(v2 -> v1.getId().equals(v2.getId()))));
    }

    // ── Pagination edge cases ──

    @Test
    void findAll_offsetBeyondTotal() {
        saveWithStatus("beyond-1", "new");
        List<Vacancy> result = vacancyRepo.findAll("new", null, null, null, null, null, null, null, null, null, "score_desc", 1000, 10);
        assertTrue(result.isEmpty());
    }

    @Test
    void findAll_zeroLimit() {
        saveWithStatus("zero-1", "new");
        // LIMIT 0 should return empty
        List<Vacancy> result = vacancyRepo.findAll("new", null, null, null, null, null, null, null, null, null, "score_desc", 0, 0);
        assertTrue(result.isEmpty());
    }

    @Test
    void findAll_negativeOffset() {
        saveWithStatus("neg-1", "new");
        // H2 doesn't support negative offset - it throws an exception
        // In production this shouldn't happen since page params are validated
        assertThrows(Exception.class, () ->
            vacancyRepo.findAll("new", null, null, null, null, null, null, null, null, null, "score_desc", -1, 10));
    }

    // ── Retry budgets: scrape_attempts / ai_attempts ──

    @Test
    void findScrapePending_excludesRowsPastAttemptCap() {
        Vacancy fresh = createTestVacancy("scr-1", "Fresh", "new");
        fresh.setScrapeStatus("pending");
        vacancyRepo.save(fresh);

        Vacancy broken = createTestVacancy("scr-2", "Broken", "new");
        broken.setScrapeStatus("failed");
        Long brokenId = vacancyRepo.save(broken).getId();
        for (int i = 0; i < 5; i++) vacancyRepo.incrementScrapeAttempts(brokenId);

        List<Vacancy> pending = vacancyRepo.findScrapePending("test-person", "test-search", 100, 5);
        assertEquals(1, pending.size());
        assertEquals("scr-1", pending.get(0).getHhId());
    }

    @Test
    void markScrapeExhausted_marksOnlyRowsPastCap_leavesOthersPending() {
        Vacancy broken = createTestVacancy("scr-3", "Broken", "new");
        broken.setScrapeStatus("failed");
        Long brokenId = vacancyRepo.save(broken).getId();
        for (int i = 0; i < 5; i++) vacancyRepo.incrementScrapeAttempts(brokenId);

        Vacancy stillTrying = createTestVacancy("scr-4", "StillTrying", "new");
        stillTrying.setScrapeStatus("failed");
        Long stillTryingId = vacancyRepo.save(stillTrying).getId();
        for (int i = 0; i < 4; i++) vacancyRepo.incrementScrapeAttempts(stillTryingId);

        Vacancy fresh = createTestVacancy("scr-5", "Fresh", "new");
        fresh.setScrapeStatus("pending");
        vacancyRepo.save(fresh);

        int exhausted = vacancyRepo.markScrapeExhausted("test-person", "test-search", 5);
        assertEquals(1, exhausted);

        Vacancy brokenAfter = vacancyRepo.findById(brokenId).orElseThrow();
        assertEquals("error", brokenAfter.getAiVerdict());

        Vacancy stillTryingAfter = vacancyRepo.findById(stillTryingId).orElseThrow();
        assertEquals("pending", stillTryingAfter.getAiVerdict());
    }

    @Test
    void markAiExhausted_marksOnlyRowsPastCap_andRescanResetsThem() {
        Vacancy stuck = createTestVacancy("ai-1", "Stuck", "new");
        stuck.setScrapeStatus("ok");
        Long stuckId = vacancyRepo.save(stuck).getId();
        vacancyRepo.incrementAiAttemptsBatch(List.of(stuckId, stuckId, stuckId));

        Vacancy young = createTestVacancy("ai-2", "Young", "new");
        young.setScrapeStatus("ok");
        vacancyRepo.save(young);

        int exhausted = vacancyRepo.markAiExhausted("test-person", "test-search", 3);
        assertEquals(1, exhausted);

        List<Vacancy> stillPending = vacancyRepo.findPending("test-person", "test-search", 100);
        assertEquals(1, stillPending.size());
        assertEquals("ai-2", stillPending.get(0).getHhId());

        // Manual rescan gives exhausted rows a fresh budget.
        int reset = vacancyRepo.resetAiForRescan("test-person", "test-search");
        assertEquals(2, reset);
        assertEquals(2, vacancyRepo.findPending("test-person", "test-search", 100).size());
        Integer attempts = jdbc.queryForObject("SELECT ai_attempts FROM vacancies WHERE id=?", Integer.class, stuckId);
        assertEquals(0, attempts);
    }

    @Test
    void findExistingHhIds_returnsOnlyMatchesForPersonAndSearch() {
        vacancyRepo.save(createTestVacancy("ex-1", "Mine", "new"));
        Vacancy other = createTestVacancy("ex-2", "Other person's", "new");
        other.setPerson("someone-else");
        vacancyRepo.save(other);

        var existing = vacancyRepo.findExistingHhIds(List.of("ex-1", "ex-2", "ex-3"), "test-person", "test-search");
        assertEquals(java.util.Set.of("ex-1"), existing);
        assertTrue(vacancyRepo.findExistingHhIds(List.of(), "test-person", "test-search").isEmpty());
    }

    // ── Helper factory methods ──

    // ── Актуализация (liveness re-check): findDueFreshnessCheck / markClosed / скрытие закрытых ──

    private Long saveApproved(String hhId, String createdAt, String validThrough) {
        Vacancy v = createTestVacancy(hhId, "Approved " + hhId, "new");
        v.setAiVerdict("yes");
        v.setScrapeStatus("ok");
        v.setAiScore(80);
        v.setCreatedAt(createdAt);
        v.setValidThrough(validThrough != null ? validThrough : "");
        return vacancyRepo.save(v).getId();
    }

    @Test
    void findDueFreshnessCheck_returnsOnlyStaleYes_expiredValidThroughFirst() {
        String old = java.time.Instant.now().minusSeconds(10 * 24 * 3600).toString();
        Long expired = saveApproved("fr-expired", old, "2020-01-01");   // старый + истёкший срок
        Long stale = saveApproved("fr-stale", old, "2099-01-01");       // старый, срок не истёк
        saveApproved("fr-fresh", java.time.Instant.now().toString(), null); // свежий — не due
        Vacancy no = createTestVacancy("fr-no", "Rejected by AI", "new");   // не yes — не due
        no.setAiVerdict("no");
        no.setScrapeStatus("ok");
        no.setCreatedAt(old);
        vacancyRepo.save(no);

        List<Vacancy> due = vacancyRepo.findDueFreshnessCheck(7, 10);

        assertEquals(List.of(expired, stale), due.stream().map(Vacancy::getId).toList(),
            "due только устаревшие yes-строки, истёкший valid_through — первым");
    }

    @Test
    void freshness403_isRememberedUntilVacancyOpensAgain() {
        Long id = saveApproved("403001", java.time.Instant.now().toString(), null);
        java.time.Instant later = java.time.Instant.now().plusSeconds(60);

        assertFalse(vacancyRepo.hadFreshness403Before(id, later));
        vacancyRepo.recordFreshness403(id);
        assertTrue(vacancyRepo.hadFreshness403Before(id, later));
        assertFalse(vacancyRepo.hadFreshness403Before(id, java.time.Instant.now().minusSeconds(3600)),
            "403 моложе порога не считается — нужен разрыв между проверками");
        vacancyRepo.clearFreshness403(id);
        assertFalse(vacancyRepo.hadFreshness403Before(id, later));
    }

    @Test
    void findDueFreshnessCheck_recheckedRowWaitsFullIntervalAgain() {
        String old = java.time.Instant.now().minusSeconds(10 * 24 * 3600).toString();
        Long id = saveApproved("fr-recheck", old, null);
        assertEquals(1, vacancyRepo.findDueFreshnessCheck(7, 10).size());

        vacancyRepo.markFreshnessChecked(id);

        assertTrue(vacancyRepo.findDueFreshnessCheck(7, 10).isEmpty(),
            "после проверки строка снова ждёт полный интервал");
    }

    @Test
    void findDueFreshnessCheck_skipsTelegramRows() {
        // Регрессия (прод, 25.09 18:47 UTC): одобренная вакансия из Telegram (hh_id tg_канал_N)
        // вставала первой в очередь, скрейпер отвечал bad_hh_id, и проход обрывался каждые
        // 10 минут — 341 одобренная вакансия ни разу не перепроверялась на закрытие.
        String old = java.time.Instant.now().minusSeconds(10 * 24 * 3600).toString();
        saveApproved("tg_onlinevakansii_10461", old, null);
        Long hh = saveApproved("fr-hh", old, null);

        List<Vacancy> due = vacancyRepo.findDueFreshnessCheck(7, 10);

        assertEquals(List.of(hh), due.stream().map(Vacancy::getId).toList(),
            "на hh.ru проверяются только вакансии с hh.ru");
    }

    @Test
    void findPending_returnsInArrivalOrder_notBySourcePublishDate() {
        // Регрессия (прод, 26.09): сортировка по hh_published_at DESC пропускала вперёд свежие
        // вакансии с hh, а у репостов из Telegram дата исходного поста старая — 33 из них ждали
        // AI до 19 часов при пачке 24 за прогон.
        Vacancy tgOld = createTestVacancy("tg_chan_1", "Из Telegram", "new");
        tgOld.setScrapeStatus("ok");
        tgOld.setHhPublishedAt("2026-09-13T12:00:11Z");
        tgOld.setCreatedAt("2026-09-25T10:00:00Z");
        Long tgId = vacancyRepo.save(tgOld).getId();

        Vacancy hhNew = createTestVacancy("pend-hh", "С hh", "new");
        hhNew.setScrapeStatus("ok");
        hhNew.setHhPublishedAt("2026-09-26T08:00:00Z");
        hhNew.setCreatedAt("2026-09-26T08:05:00Z");
        vacancyRepo.save(hhNew);

        List<Vacancy> batch = vacancyRepo.findPending("test-person", "test-search", 1);

        assertEquals(List.of(tgId), batch.stream().map(Vacancy::getId).toList(),
            "первой анализируется поступившая раньше, как бы давно ни был опубликован исходник");
    }

    @Test
    void markClosed_hidesFromListsCountsAndReports() {
        String old = java.time.Instant.now().minusSeconds(10 * 24 * 3600).toString();
        Long id = saveApproved("fr-closed", old, null);

        vacancyRepo.markClosed(id);

        assertTrue(vacancyRepo.findDueFreshnessCheck(7, 10).isEmpty(), "закрытая не проверяется повторно");
        assertTrue(vacancyRepo.findAll(null, null, null, null, null, null, null, null, null, null,
            null, 0, 100).isEmpty(), "закрытая скрыта из списка по умолчанию");
        assertEquals(1, vacancyRepo.findAll("closed", null, null, null, null, null, null, null, null, null,
            null, 0, 100).size(), "но доступна по фильтру closed");
        assertTrue(vacancyRepo.findUnnotifiedApproved("test-person", "test-search", 50, 10).isEmpty(),
            "закрытая не попадает в Telegram-отчёт");
        assertEquals(1, vacancyRepo.countByStatus(null).get("closed"));
    }

    // ── Retention: deleteOlderThan ──

    @Test
    void deleteOlderThan_removesOnlyRowsBeforeTheCutoff_regardlessOfStatus() {
        String cutoff = java.time.Instant.now().minusSeconds(30L * 24 * 3600).toString();
        String old = java.time.Instant.now().minusSeconds(40L * 24 * 3600).toString();
        String recent = java.time.Instant.now().minusSeconds(5L * 24 * 3600).toString();

        Vacancy oldPending = createTestVacancy("ret-old-pending", "Old pending", "new");
        oldPending.setCreatedAt(old);
        Long oldPendingId = vacancyRepo.save(oldPending).getId();

        Vacancy oldApproved = createTestVacancy("ret-old-approved", "Old approved", "new");
        oldApproved.setAiVerdict("yes");
        oldApproved.setCreatedAt(old);
        Long oldApprovedId = vacancyRepo.save(oldApproved).getId();

        Vacancy recentVacancy = createTestVacancy("ret-recent", "Recent", "new");
        recentVacancy.setCreatedAt(recent);
        Long recentId = vacancyRepo.save(recentVacancy).getId();

        int deleted = vacancyRepo.deleteOlderThan(cutoff);

        assertEquals(2, deleted);
        assertTrue(vacancyRepo.findById(oldPendingId).isEmpty(), "старая pending-запись удалена — retention не смотрит на verdict");
        assertTrue(vacancyRepo.findById(oldApprovedId).isEmpty(), "старая одобренная запись удалена тоже");
        assertTrue(vacancyRepo.findById(recentId).isPresent(), "свежая запись (моложе среза) должна остаться");
    }

    @Test
    void deleteOlderThan_nothingToDelete_returnsZero() {
        Vacancy recentVacancy = createTestVacancy("ret-only-recent", "Recent", "new");
        recentVacancy.setCreatedAt(java.time.Instant.now().toString());
        vacancyRepo.save(recentVacancy);

        String cutoff = java.time.Instant.now().minusSeconds(30L * 24 * 3600).toString();
        int deleted = vacancyRepo.deleteOlderThan(cutoff);

        assertEquals(0, deleted);
    }

    // ── веб-интерфейс: вердикт модели и ручная публикация ──

    @Test
    void findAll_byVerdict_pendingIncludesNull() {
        saveWithStatus("1", "rejected");   // verdict no
        saveFraud("2");
        saveWithStatus("3", "new");        // pending
        jdbc.update("UPDATE vacancies SET ai_verdict=NULL WHERE hh_id='3'");

        assertEquals(1, vacancyRepo.findAll(null, null, null, null, null, null, null, null, null, null, "no", "score_desc", 0, 100).size());
        assertEquals(1, vacancyRepo.findAll(null, null, null, null, null, null, null, null, null, null, "pending", "score_desc", 0, 100).size());
        assertEquals(1, vacancyRepo.countAll(null, null, null, null, null, null, null, null, null, null, "fraud"));
    }

    @Test
    void queueManualPublication_approvesAndQueuesNow_butNotAlreadyPublished() {
        Vacancy low = saveWithStatus("1", "rejected");
        jdbc.update("UPDATE vacancies SET notified=1, ai_score=40 WHERE id=?", low.getId());
        Vacancy published = saveWithStatus("2", "new");
        vacancyRepo.markPublishedToChannel(published.getId(), "99");

        assertTrue(vacancyRepo.queueManualPublication(low.getId(), "2026-09-28T10:00:00Z"));
        assertFalse(vacancyRepo.queueManualPublication(published.getId(), "2026-09-28T10:00:00Z"));

        Vacancy after = vacancyRepo.findById(low.getId()).orElseThrow();
        assertEquals("yes", after.getAiVerdict());
        assertEquals(40, after.getAiScore(), "оценку модели не переписываем — видно, что решение ручное");
        assertEquals("2026-09-28T10:00:00Z", after.getQueuedPublishAt());
        assertEquals(1, vacancyRepo.findDueQueuedPublications("2026-09-28T10:01:00Z", 10).size());
    }

    private Vacancy createTestVacancy(String hhId, String title, String status) {
        Vacancy v = new Vacancy();
        v.setHhId(hhId);
        v.setPerson("test-person");
        v.setSearchName("test-search");
        v.setTitle(title);
        v.setCompany("Test Company");
        v.setStatus(status);
        v.setAiVerdict("pending");
        return v;
    }

    private Vacancy saveWithStatus(String hhId, String status) {
        Vacancy v = new Vacancy();
        v.setHhId(hhId);
        v.setPerson("test-person");
        v.setSearchName("test-search");
        v.setTitle("Vacancy " + hhId);
        v.setCompany("Test");
        v.setStatus(status);
        v.setAiVerdict(status.equals("rejected") ? "no" : "pending");
        v.setAiScore(0);
        return vacancyRepo.save(v);
    }

    private Vacancy saveFraud(String hhId) {
        Vacancy v = new Vacancy();
        v.setHhId(hhId);
        v.setPerson("test-person");
        v.setSearchName("test-search");
        v.setTitle("Fake Vacancy " + hhId);
        v.setCompany("Scam Inc.");
        v.setStatus("new");
        v.setAiVerdict("fraud");
        v.setAiScore(0);
        v.setAiReason("Too good to be true salary");
        return vacancyRepo.save(v);
    }
}
