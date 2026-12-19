package com.hh.gui.repository;

import com.hh.gui.model.Vacancy;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.jdbc.support.GeneratedKeyHolder;
import org.springframework.jdbc.support.KeyHolder;
import org.springframework.stereotype.Repository;

import java.sql.PreparedStatement;
import java.sql.Statement;
import java.sql.Types;
import java.time.Instant;
import java.util.*;

@Repository
public class VacancyRepository {

    // Non-admin's own vacancies, plus every vacancy from a shared (is_global) search —
    // those are visible to all users, not scoped to whoever's admin account manages them.
    private static final String USER_SCOPE_CLAUSE =
        "(user_id = ? OR search_id IN (SELECT id FROM searches WHERE is_global = TRUE))";
    // Same clause, aliased for queries that join against vacancies as "v".
    private static final String USER_SCOPE_CLAUSE_ALIASED =
        "(v.user_id = ? OR v.search_id IN (SELECT id FROM searches WHERE is_global = TRUE))";

    private final JdbcTemplate jdbc;
    private final RowMapper<Vacancy> rowMapper;

    @Autowired
    public VacancyRepository(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
        this.rowMapper = (rs, rowNum) -> {
            Vacancy v = new Vacancy();
            v.setId(rs.getLong("id"));
            v.setHhId(rs.getString("hh_id"));
            v.setPerson(rs.getString("person"));
            v.setSearchName(rs.getString("search_name"));
            v.setTitle(rs.getString("title"));
            v.setCompany(rs.getString("company"));
            v.setEmployerName(rs.getString("employer_name"));
            v.setSalaryFrom(rs.getInt("salary_from"));
            v.setSalaryTo(rs.getInt("salary_to"));
            v.setCurrency(rs.getString("currency"));
            v.setSalaryGross(rs.getInt("salary_gross") == 1);
            v.setAddress(rs.getString("address"));
            v.setDistrict(rs.getString("district"));
            v.setUrl(rs.getString("url"));
            v.setExperience(rs.getString("experience"));
            v.setEmployment(rs.getString("employment"));
            v.setKeySkills(rs.getString("key_skills"));
            v.setTrustedEmployer(rs.getInt("trusted_employer") == 1);
            v.setValidThrough(rs.getString("valid_through"));
            v.setScrapeStatus(rs.getString("scrape_status"));
            v.setAiScore(rs.getInt("ai_score"));
            v.setAiVerdict(rs.getString("ai_verdict"));
            v.setAiReason(rs.getString("ai_reason"));
            v.setNoveltyColor(rs.getString("novelty_color"));
            v.setNoveltyNote(rs.getString("novelty_note"));
            v.setAiModel(columnOrNull(rs, "ai_model"));
            v.setModerationStatus(rs.getString("moderation_status"));
            v.setClickToken(rs.getString("click_token"));
            v.setDescription(rs.getString("description"));
            v.setStatus(rs.getString("status"));
            v.setRejectionReason(rs.getString("rejection_reason"));
            v.setNotes(rs.getString("notes"));
            v.setAppliedAt(rs.getString("applied_at"));
            v.setCreatedAt(rs.getString("created_at"));
            v.setUpdatedAt(rs.getString("updated_at"));
            v.setSource(rs.getString("source"));
            v.setSourceQuery(rs.getString("source_query"));
            v.setRemote(rs.getInt("is_remote") == 1);
            v.setNotified(rs.getInt("notified") == 1);
            v.setHhPublishedAt(rs.getString("hh_published_at"));
            v.setChannelMessageId(rs.getString("channel_message_id"));
            v.setChannelPublishedAt(rs.getString("channel_published_at"));
            v.setVkStatus(rs.getString("vk_status"));
            v.setVkQueuedAt(rs.getString("vk_queued_at"));
            v.setVkPostId(rs.getString("vk_post_id"));
            v.setVkPublishedAt(rs.getString("vk_published_at"));
            v.setFoundByScan(rs.getInt("found_by_scan"));
            long userId = rs.getLong("user_id");
            v.setUserId(rs.wasNull() ? null : userId);
            long searchId = rs.getLong("search_id");
            v.setSearchId(rs.wasNull() ? null : searchId);
            v.setCriteriaHash(rs.getString("criteria_hash"));
            v.setDedupKey(rs.getString("dedup_key"));
            v.setLastCheckedAt(rs.getString("last_checked_at"));
            v.setClosedAt(rs.getString("closed_at"));
            v.setQueuedPublishAt(rs.getString("queued_publish_at"));
            return v;
        };
    }

    public List<Vacancy> findAll(String status, String district, Integer minSalary,
                                  Integer minScore, String search, String tag,
                                  Boolean remote, String person, String searchName, Long userId,
                                  String sort, int offset, int limit) {
        return findAll(status, district, minSalary, minScore, search, tag, remote, person, searchName, userId,
            null, sort, offset, limit);
    }

    /** @param verdict вердикт модели: yes / no / fraud / pending; null — любой. */
    public List<Vacancy> findAll(String status, String district, Integer minSalary,
                                  Integer minScore, String search, String tag,
                                  Boolean remote, String person, String searchName, Long userId,
                                  String verdict, String sort, int offset, int limit) {
        StringBuilder sql = new StringBuilder("SELECT v.* FROM vacancies v");
        List<Object> params = new ArrayList<>();

        if (tag != null && !tag.isEmpty()) {
            sql.append(" INNER JOIN tags t ON t.vacancy_id = v.id");
            sql.append(" AND t.name = ?");
            params.add(tag);
        }

        List<String> conditions = new ArrayList<>();
        // Postings found closed/archived on hh.ru are hidden everywhere by default —
        // they're kept in the DB for dedup history, and reachable via status='closed'.
        if ("closed".equals(status)) {
            conditions.add("v.closed_at IS NOT NULL");
        } else {
            conditions.add("v.closed_at IS NULL");
        }
        if (status != null && !status.isEmpty() && !"all".equals(status) && !"closed".equals(status)) {
            if ("pending".equals(status)) {
                conditions.add("v.ai_verdict = 'pending'");
            } else if ("fraud".equals(status)) {
                conditions.add("v.ai_verdict = 'fraud'");
            } else {
                conditions.add("v.status = ?");
                params.add(status);
            }
        }
        if (district != null && !district.isEmpty()) {
            conditions.add("v.district LIKE ?");
            params.add("%" + district + "%");
        }
        if (minSalary != null && minSalary > 0) {
            conditions.add("(v.salary_to >= ? OR (v.salary_to = 0 AND v.salary_from >= ?))");
            params.add(minSalary);
            params.add(minSalary);
        }
        if (minScore != null && minScore > 0) {
            conditions.add("v.ai_score >= ?");
            params.add(minScore);
        }
        addVerdictCondition(verdict, conditions, params);
        if (search != null && !search.isEmpty()) {
            conditions.add("(v.title LIKE ? OR v.company LIKE ? OR v.address LIKE ?)");
            String s = "%" + search + "%";
            params.add(s);
            params.add(s);
            params.add(s);
        }
        if (remote != null) {
            conditions.add("v.is_remote = ?");
            params.add(remote ? 1 : 0);
        }
        if (person != null && !person.isEmpty()) {
            conditions.add("v.person = ?");
            params.add(person);
        }
        if (searchName != null && !searchName.isEmpty()) {
            conditions.add("v.search_name = ?");
            params.add(searchName);
        }
        if (userId != null) {
            conditions.add(USER_SCOPE_CLAUSE_ALIASED);
            params.add(userId);
        }

        sql.append(" WHERE ").append(String.join(" AND ", conditions));

        // Sort
        String orderBy = switch (sort != null ? sort : "score_desc") {
            case "score_asc" -> "v.ai_score ASC";
            case "salary_desc" -> "v.salary_to DESC";
            case "salary_asc" -> "v.salary_from ASC";
            case "date_desc" -> "v.created_at DESC";
            case "date_asc" -> "v.created_at ASC";
            case "title_asc" -> "v.title ASC";
            case "id_desc" -> "v.id DESC";
            default -> "v.ai_score DESC";
        };
        sql.append(" ORDER BY ").append(orderBy);
        sql.append(" LIMIT ? OFFSET ?");
        params.add(limit);
        params.add(offset);

        return jdbc.query(sql.toString(), rowMapper, params.toArray());
    }

    public int countAll(String status, String district, Integer minSalary,
                         Integer minScore, String search, String tag, Boolean remote,
                         String person, String searchName, Long userId) {
        return countAll(status, district, minSalary, minScore, search, tag, remote, person, searchName, userId, null);
    }

    public int countAll(String status, String district, Integer minSalary,
                         Integer minScore, String search, String tag, Boolean remote,
                         String person, String searchName, Long userId, String verdict) {
        StringBuilder sql = new StringBuilder("SELECT COUNT(*) FROM vacancies v");
        List<Object> params = new ArrayList<>();

        if (tag != null && !tag.isEmpty()) {
            sql.append(" INNER JOIN tags t ON t.vacancy_id = v.id");
            sql.append(" AND t.name = ?");
            params.add(tag);
        }

        List<String> conditions = new ArrayList<>();
        // Mirrors findAll: closed postings are hidden unless explicitly requested.
        if ("closed".equals(status)) {
            conditions.add("v.closed_at IS NOT NULL");
        } else {
            conditions.add("v.closed_at IS NULL");
        }
        if (status != null && !status.isEmpty() && !"all".equals(status) && !"closed".equals(status)) {
            if ("pending".equals(status)) {
                conditions.add("v.ai_verdict = 'pending'");
            } else if ("fraud".equals(status)) {
                conditions.add("v.ai_verdict = 'fraud'");
            } else {
                conditions.add("v.status = ?");
                params.add(status);
            }
        }
        if (district != null && !district.isEmpty()) {
            conditions.add("v.district LIKE ?");
            params.add("%" + district + "%");
        }
        if (minSalary != null && minSalary > 0) {
            conditions.add("(v.salary_to >= ? OR (v.salary_to = 0 AND v.salary_from >= ?))");
            params.add(minSalary);
            params.add(minSalary);
        }
        if (minScore != null && minScore > 0) {
            conditions.add("v.ai_score >= ?");
            params.add(minScore);
        }
        addVerdictCondition(verdict, conditions, params);
        if (search != null && !search.isEmpty()) {
            conditions.add("(v.title LIKE ? OR v.company LIKE ? OR v.address LIKE ?)");
            String s = "%" + search + "%";
            params.add(s);
            params.add(s);
            params.add(s);
        }
        if (remote != null) {
            conditions.add("v.is_remote = ?");
            params.add(remote ? 1 : 0);
        }
        if (person != null && !person.isEmpty()) {
            conditions.add("v.person = ?");
            params.add(person);
        }
        if (searchName != null && !searchName.isEmpty()) {
            conditions.add("v.search_name = ?");
            params.add(searchName);
        }
        if (userId != null) {
            conditions.add(USER_SCOPE_CLAUSE_ALIASED);
            params.add(userId);
        }

        sql.append(" WHERE ").append(String.join(" AND ", conditions));

        Integer count = jdbc.queryForObject(sql.toString(), Integer.class, params.toArray());
        return count != null ? count : 0;
    }

    public Optional<Vacancy> findById(Long id) {
        List<Vacancy> results = jdbc.query(
            "SELECT * FROM vacancies WHERE id = ?", rowMapper, id);
        return results.isEmpty() ? Optional.empty() : Optional.of(results.get(0));
    }

    public Vacancy save(Vacancy v) {
        String now = Instant.now().toString();
        if (v.getCreatedAt() == null || v.getCreatedAt().isEmpty()) {
            v.setCreatedAt(now);
        }
        v.setUpdatedAt(now);

        String sql = """
            INSERT INTO vacancies (hh_id, person, search_name, user_id, search_id, criteria_hash,
                title, company, employer_name,
                salary_from, salary_to, currency, salary_gross, address, district, url,
                experience, employment, key_skills, trusted_employer, valid_through, scrape_status,
                ai_score, ai_verdict, ai_reason, description, status,
                rejection_reason, notes, applied_at, created_at, updated_at,
                source, source_query, is_remote, notified, hh_published_at, found_by_scan, dedup_key)
            VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
            """;

        KeyHolder keyHolder = new GeneratedKeyHolder();
        jdbc.update(con -> {
            PreparedStatement ps = con.prepareStatement(sql, Statement.RETURN_GENERATED_KEYS);
            int i = 1;
            ps.setString(i++, v.getHhId());
            ps.setString(i++, v.getPerson());
            ps.setString(i++, v.getSearchName());
            ps.setObject(i++, v.getUserId(), Types.BIGINT);
            ps.setObject(i++, v.getSearchId(), Types.BIGINT);
            ps.setString(i++, v.getCriteriaHash());
            ps.setString(i++, v.getTitle());
            ps.setString(i++, v.getCompany());
            ps.setString(i++, v.getEmployerName());
            ps.setInt(i++, v.getSalaryFrom() != null ? v.getSalaryFrom() : 0);
            ps.setInt(i++, v.getSalaryTo() != null ? v.getSalaryTo() : 0);
            ps.setString(i++, v.getCurrency());
            ps.setInt(i++, v.isSalaryGross() ? 1 : 0);
            ps.setString(i++, v.getAddress());
            ps.setString(i++, v.getDistrict());
            ps.setString(i++, v.getUrl());
            ps.setString(i++, v.getExperience());
            ps.setString(i++, v.getEmployment());
            ps.setString(i++, v.getKeySkills());
            ps.setInt(i++, v.isTrustedEmployer() ? 1 : 0);
            ps.setString(i++, v.getValidThrough());
            ps.setString(i++, v.getScrapeStatus() != null ? v.getScrapeStatus() : "pending");
            ps.setInt(i++, v.getAiScore() != null ? v.getAiScore() : 0);
            ps.setString(i++, v.getAiVerdict());
            ps.setString(i++, v.getAiReason());
            ps.setString(i++, v.getDescription());
            ps.setString(i++, v.getStatus());
            ps.setString(i++, v.getRejectionReason());
            ps.setString(i++, v.getNotes());
            ps.setString(i++, v.getAppliedAt());
            ps.setString(i++, v.getCreatedAt());
            ps.setString(i++, v.getUpdatedAt());
            ps.setString(i++, v.getSource());
            ps.setString(i++, v.getSourceQuery());
            ps.setInt(i++, v.isRemote() ? 1 : 0);
            ps.setInt(i++, v.isNotified() ? 1 : 0);
            ps.setString(i++, v.getHhPublishedAt());
            ps.setInt(i++, v.getFoundByScan());
            ps.setString(i, v.getDedupKey());
            return ps;
        }, keyHolder);

        v.setId(keyHolder.getKey().longValue());
        return v;
    }

    public void update(Vacancy v) {
        String now = Instant.now().toString();
        v.setUpdatedAt(now);

        String sql = """
            UPDATE vacancies SET hh_id=?, person=?, search_name=?, user_id=?, search_id=?, criteria_hash=?,
                title=?, company=?, employer_name=?,
                salary_from=?, salary_to=?, currency=?, salary_gross=?, address=?, district=?, url=?,
                experience=?, employment=?, key_skills=?, trusted_employer=?, valid_through=?, scrape_status=?,
                ai_score=?, ai_verdict=?, ai_reason=?, description=?, status=?, rejection_reason=?, notes=?,
                applied_at=?, updated_at=?, source=?, source_query=?, is_remote=?,
                notified=?, hh_published_at=?, found_by_scan=?
            WHERE id=?
            """;

        jdbc.update(con -> {
            PreparedStatement ps = con.prepareStatement(sql);
            int i = 1;
            ps.setString(i++, v.getHhId());
            ps.setString(i++, v.getPerson());
            ps.setString(i++, v.getSearchName());
            ps.setObject(i++, v.getUserId(), Types.BIGINT);
            ps.setObject(i++, v.getSearchId(), Types.BIGINT);
            ps.setString(i++, v.getCriteriaHash());
            ps.setString(i++, v.getTitle());
            ps.setString(i++, v.getCompany());
            ps.setString(i++, v.getEmployerName());
            ps.setInt(i++, v.getSalaryFrom() != null ? v.getSalaryFrom() : 0);
            ps.setInt(i++, v.getSalaryTo() != null ? v.getSalaryTo() : 0);
            ps.setString(i++, v.getCurrency());
            ps.setInt(i++, v.isSalaryGross() ? 1 : 0);
            ps.setString(i++, v.getAddress());
            ps.setString(i++, v.getDistrict());
            ps.setString(i++, v.getUrl());
            ps.setString(i++, v.getExperience());
            ps.setString(i++, v.getEmployment());
            ps.setString(i++, v.getKeySkills());
            ps.setInt(i++, v.isTrustedEmployer() ? 1 : 0);
            ps.setString(i++, v.getValidThrough());
            ps.setString(i++, v.getScrapeStatus());
            ps.setInt(i++, v.getAiScore() != null ? v.getAiScore() : 0);
            ps.setString(i++, v.getAiVerdict());
            ps.setString(i++, v.getAiReason());
            ps.setString(i++, v.getDescription());
            ps.setString(i++, v.getStatus());
            ps.setString(i++, v.getRejectionReason());
            ps.setString(i++, v.getNotes());
            ps.setString(i++, v.getAppliedAt());
            ps.setString(i++, v.getUpdatedAt());
            ps.setString(i++, v.getSource());
            ps.setString(i++, v.getSourceQuery());
            ps.setInt(i++, v.isRemote() ? 1 : 0);
            ps.setInt(i++, v.isNotified() ? 1 : 0);
            ps.setString(i++, v.getHhPublishedAt());
            ps.setInt(i++, v.getFoundByScan());
            ps.setLong(i, v.getId());
            return ps;
        });
    }

    /**
     * Rows discovered via RSS but not yet (successfully) scraped for full content.
     * 'failed' rows are retried on the next pipeline run — but only up to
     * maxAttempts per-vacancy failures (see incrementScrapeAttempts); without that
     * cap a permanently broken page sat at the FRONT of this created_at-ordered
     * queue and burned scraper time on every single run, forever. 'not_found' is
     * terminal (archived/removed vacancy) and excluded here.
     */
    public List<Vacancy> findScrapePending(String person, String searchName, int limit, int maxAttempts) {
        return jdbc.query(
            "SELECT * FROM vacancies WHERE person=? AND search_name=? " +
            "AND scrape_status IN ('pending', 'failed') AND scrape_attempts < ? " +
            "ORDER BY created_at ASC LIMIT ?",
            rowMapper, person, searchName, maxAttempts, limit);
    }

    /**
     * Count one more failed scrape attempt for this row. Only called for
     * per-vacancy failures (page loaded but had no JobPosting data) — site-wide
     * failures (sidecar down, hh.ru blocking the session) say nothing about this
     * particular vacancy and must not use up its retry budget.
     */
    public void incrementScrapeAttempts(Long id) {
        jdbc.update("UPDATE vacancies SET scrape_attempts = scrape_attempts + 1 WHERE id=?", id);
    }

    /**
     * Persist the result of scraping a vacancy's full page (or a failed attempt) for an existing row.
     */
    public void updateScraped(Vacancy v) {
        String now = Instant.now().toString();
        jdbc.update("""
            UPDATE vacancies SET title=?, company=?, employer_name=?, description=?,
                salary_from=?, salary_to=?, currency=?, salary_gross=?,
                address=?, district=?, experience=?, employment=?, key_skills=?,
                trusted_employer=?, valid_through=?, scrape_status=?, is_remote=?,
                hh_published_at=?, dedup_key=?, updated_at=?
            WHERE id=?
            """,
            v.getTitle(), v.getCompany(), v.getEmployerName(), v.getDescription(),
            v.getSalaryFrom() != null ? v.getSalaryFrom() : 0,
            v.getSalaryTo() != null ? v.getSalaryTo() : 0,
            v.getCurrency(), v.isSalaryGross() ? 1 : 0,
            v.getAddress(), v.getDistrict(), v.getExperience(), v.getEmployment(), v.getKeySkills(),
            v.isTrustedEmployer() ? 1 : 0, v.getValidThrough(), v.getScrapeStatus(),
            v.isRemote() ? 1 : 0, v.getHhPublishedAt(), v.getDedupKey(), now, v.getId());
    }

    /**
     * Update AI analysis result for a specific (hh_id, person, search) row.
     * Scoped by person+search since the same hh_id can legitimately have one
     * row per (person, search) that discovered it, each with its own verdict.
     */
    public void updateAiResult(String hhId, String person, String searchName, int score, String verdict, String reason) {
        updateAiResult(hhId, person, searchName, score, verdict, reason, "", "");
    }

    /** @param noveltyColor/noveltyNote red/yellow/green + why — see Vacancy's javadoc. Blank when not judged (e.g. auto-rejected before AI). */
    public void updateAiResult(String hhId, String person, String searchName, int score, String verdict, String reason,
                                String noveltyColor, String noveltyNote) {
        String now = Instant.now().toString();
        jdbc.update(
            "UPDATE vacancies SET ai_score=?, ai_verdict=?, ai_reason=?, novelty_color=?, novelty_note=?, updated_at=? " +
            "WHERE hh_id=? AND person=? AND search_name=?",
            score, verdict, reason, noveltyColor, noveltyNote, now, hhId, person, searchName);
    }

    /**
     * Same as the 8-arg overload, plus the AI's own best-effort salary/employer read
     * (see VacancyAiAnalyzer.AiResult javadoc) — a FALLBACK layer under whatever
     * scraping/regex extraction already found, never overriding it:
     * - salary_from/salary_to: only replaced while currently 0 (unset — see Vacancy's
     *   convention, checked via NULLIF/COALESCE rather than in Java, so a concurrent
     *   scrape landing between SELECT and this UPDATE can't get clobbered).
     * - company: only replaced while empty or still the "@channel" placeholder
     *   discoverFromTelegram falls back to when no real employer was extractable.
     * - title: only replaced when the model decided the existing title needed rewriting
     *   (see VacancyAiAnalyzer.AiResult#title) — aiTitle is null otherwise, so COALESCE
     *   is a no-op and the regex-extracted title is left alone.
     * Any of aiSalaryFrom/aiSalaryTo/aiCurrency/aiCompany/aiTitle may be null (nothing to add).
     */
    public void updateAiResult(String hhId, String person, String searchName, int score, String verdict, String reason,
                                String noveltyColor, String noveltyNote,
                                Integer aiSalaryFrom, Integer aiSalaryTo, String aiCurrency, String aiCompany, String aiTitle) {
        String now = Instant.now().toString();
        jdbc.update(
            "UPDATE vacancies SET ai_score=?, ai_verdict=?, ai_reason=?, novelty_color=?, novelty_note=?, updated_at=?, " +
            "salary_from = COALESCE(NULLIF(salary_from, 0), ?), " +
            "salary_to = COALESCE(NULLIF(salary_to, 0), ?), " +
            "currency = COALESCE(NULLIF(currency, ''), ?), " +
            "company = CASE WHEN company IS NULL OR company = '' OR company LIKE '@%' THEN COALESCE(?, company) ELSE company END, " +
            "title = COALESCE(?, title) " +
            "WHERE hh_id=? AND person=? AND search_name=?",
            score, verdict, reason, noveltyColor, noveltyNote, now,
            aiSalaryFrom, aiSalaryTo, aiCurrency, aiCompany, aiTitle,
            hhId, person, searchName);
    }

    /**
     * Reset AI score for a specific vacancy (mark for re-analysis).
     */
    public void resetScore(Long id) {
        String now = Instant.now().toString();
        jdbc.update("UPDATE vacancies SET ai_verdict='pending', ai_score=0, ai_reason='', " +
            "novelty_color='', novelty_note='', ai_attempts=0, updated_at=? WHERE id=?",
            now, id);
    }

    /**
     * Mark vacancies as notified (sent to Telegram) — or, from VacancyPipelineService's
     * similarity dedup, resolved as a near-duplicate that will never be sent. Either way
     * the row is done: it stops being returned by findUnnotifiedApproved. By primary
     * key, not hh_id — the same hh_id can appear as multiple rows (one per
     * person/search) and only the specific rows just reported on should be marked.
     */
    public void markNotified(List<Long> ids) {
        String now = Instant.now().toString();
        for (Long id : ids) {
            jdbc.update("UPDATE vacancies SET notified=1, updated_at=? WHERE id=?", now, id);
        }
    }

    /**
     * Same as {@link #markNotified}, plus where and when the post actually landed in the
     * public channel. Kept separate because a personal report has no message to point at:
     * it goes out as one digest to one chat, not one message per vacancy.
     *
     * messageId may be null when the send succeeded but Telegram's answer carried no id —
     * the row is still marked notified (it WAS published), we just cannot address the post
     * later.
     */
    public void markPublishedToChannel(Long id, String messageId) {
        String now = Instant.now().toString();
        jdbc.update("UPDATE vacancies SET notified=1, channel_message_id=?, channel_published_at=?, updated_at=? WHERE id=?",
            messageId, now, now, id);
    }

    /**
     * Get unnotified approved vacancies for a specific (person, search) Telegram report.
     * Excludes a candidate whose dedup_key sibling was already notified in an earlier
     * run — same real posting, different hh_id (see DedupKeys) — so a clone that shows
     * up as newly-approved after its twin already went out doesn't get sent again.
     * Same-batch duplicates (both siblings approved together, neither notified yet)
     * aren't caught by this SQL guard — see the in-batch dedupeByKey in sendReport.
     */
    public List<Vacancy> findUnnotifiedApproved(String person, String searchName, int minScore, int limit) {
        return jdbc.query(
            "SELECT * FROM vacancies v1 WHERE person=? AND search_name=? " +
            "AND ai_verdict='yes' AND ai_score >= ? AND notified = 0 AND closed_at IS NULL " +
            // Already-queued rows (queued_publish_at set) are on their way out via
            // publishDueQueued regardless of being picked up here again — without this,
            // every call re-selects the SAME top-`limit` rows by score once they're queued
            // (queuing doesn't touch notified), so with a large approved backlog and a
            // small maxApproved, nothing past the first `limit` ever got queued at all:
            // verified live, 487 approved sat invisible behind the same already-queued 10.
            "AND queued_publish_at IS NULL " +
            // A row already sitting in the moderation queue/awaiting the admin's tap
            // must not be re-offered here — sendReport would queue a SECOND card for
            // the exact same vacancy on the next pipeline tick otherwise (queuing
            // doesn't touch notified, same reason queued_publish_at is excluded above).
            "AND moderation_status = 'none' " +
            "AND NOT EXISTS (SELECT 1 FROM vacancies v2 WHERE v2.dedup_key = v1.dedup_key " +
            "AND v2.dedup_key != '' AND v2.person = v1.person AND v2.search_name = v1.search_name " +
            "AND v2.notified = 1) " +
            "ORDER BY ai_score DESC, hh_published_at DESC LIMIT ?",
            rowMapper, person, searchName, minScore, limit);
    }

    /**
     * Закрывает одобренные дубли, которые уже не выйдут никогда: копия той же вакансии (тот же
     * dedup_key в этом поиске) опубликована, и findUnnotifiedApproved их больше не предлагает. Без
     * этого они висели неотправленными неделями — 43 строки с 18.09 по 10.10.2026 — и завышали хвост
     * для подпитки очереди канала и этап воронки «ждут публикации». Закрываются так же, как другие
     * отсеянные дубли (notified=1). Возвращает число закрытых.
     */
    public int resolvePublishedDuplicates(String person, String searchName) {
        return jdbc.update(
            "UPDATE vacancies SET notified = 1, updated_at = ? WHERE person = ? AND search_name = ? " +
            "AND ai_verdict = 'yes' AND notified = 0 AND queued_publish_at IS NULL AND moderation_status = 'none' " +
            "AND dedup_key != '' AND EXISTS (SELECT 1 FROM vacancies v2 WHERE v2.dedup_key = vacancies.dedup_key " +
            "AND v2.person = vacancies.person AND v2.search_name = vacancies.search_name AND v2.notified = 1 AND v2.id != vacancies.id)",
            Instant.now().toString(), person, searchName);
    }

    /**
     * Хвост канала: одобренные со скором не ниже планки, которые ещё никуда не ушли и не
     * стоят в очереди. Те же условия, что у {@link #findUnnotifiedApproved}, без
     * dedup-защиты — для размера порции подпитки точность до клона не нужна.
     */
    public int countApprovedBacklog(String person, String searchName, int minScore) {
        Integer n = jdbc.queryForObject(
            "SELECT COUNT(*) FROM vacancies WHERE person=? AND search_name=? " +
            "AND ai_verdict='yes' AND ai_score >= ? AND notified = 0 AND closed_at IS NULL " +
            "AND queued_publish_at IS NULL AND moderation_status = 'none'",
            Integer.class, person, searchName, minScore);
        return n == null ? 0 : n;
    }

    // ── Manual moderation (see ModerationService) ──

    /** Approved-but-unsent vacancies enter the queue here instead of going straight to
     *  ChannelPublisher — see sendReport's moderation branch. */
    public void markModerationQueued(List<Long> ids) {
        String now = Instant.now().toString();
        for (Long id : ids) {
            jdbc.update("UPDATE vacancies SET moderation_status='queued', updated_at=? WHERE id=?", now, id);
        }
    }

    /** Every vacancy in the ONE batch card currently awaiting the admin's taps — at
     *  most one batch in flight at a time by design (ModerationService.advanceQueue
     *  only sends the next batch once this is empty). Order matches the numbering the
     *  card itself was rendered with (see ModerationService.formatBatchCard). */
    public List<Vacancy> findAllSentForModeration() {
        return jdbc.query("SELECT * FROM vacancies WHERE moderation_status='sent' ORDER BY id", rowMapper);
    }

    /** Oldest still-waiting vacancies, up to {@code limit} — FIFO, so nothing queued
     *  early gets stuck behind newer arrivals indefinitely. */
    public List<Vacancy> findNextQueuedBatchForModeration(int limit) {
        return jdbc.query("SELECT * FROM vacancies WHERE moderation_status='queued' ORDER BY id LIMIT ?", rowMapper, limit);
    }

    public void markModerationSent(List<Long> ids) {
        String now = Instant.now().toString();
        for (Long id : ids) {
            jdbc.update("UPDATE vacancies SET moderation_status='sent', updated_at=? WHERE id=?", now, id);
        }
    }

    public void markModerationApproved(Long id) {
        jdbc.update("UPDATE vacancies SET moderation_status='approved', updated_at=? WHERE id=?", Instant.now().toString(), id);
    }

    /** Rejected vacancies are also marked notified — resolved, never published, same
     *  "stops coming back" treatment sendReport already gives a similarity-dedup drop. */
    public void markModerationRejected(Long id) {
        jdbc.update("UPDATE vacancies SET moderation_status='rejected', notified=1, updated_at=? WHERE id=?",
            Instant.now().toString(), id);
    }

    /**
     * Stamps the delayed public-channel publish time for a batch of vacancies (see
     * searches.delayed_chat_id / FeatureFlags.delayedPublishEnabled) — the free channel's
     * copy of the same AI evaluation already sent instantly elsewhere, just deferred.
     * Guarded by "delayed_publish_at IS NULL" so a vacancy already scheduled (still
     * waiting on the scheduler tick) never gets its due time pushed forward by a
     * later, unrelated call with the same id.
     */
    public void scheduleDelayedPublish(List<Long> ids, String publishAt) {
        for (Long id : ids) {
            jdbc.update(
                "UPDATE vacancies SET delayed_publish_at=? WHERE id=? AND delayed_publish_at IS NULL",
                publishAt, id);
        }
    }

    /** Approved vacancies whose delayed-publish time has arrived and haven't been sent yet. */
    public List<Vacancy> findDueDelayedPublications(String nowIso, int limit) {
        return jdbc.query(
            "SELECT * FROM vacancies WHERE delayed_publish_at IS NOT NULL AND delayed_publish_at <= ? " +
            "AND delayed_notified = 0 AND closed_at IS NULL ORDER BY delayed_publish_at LIMIT ?",
            rowMapper, nowIso, limit);
    }

    /** Mark vacancies as sent to their delayed (free-channel) destination. */
    public void markDelayedNotified(List<Long> ids) {
        for (Long id : ids) {
            jdbc.update("UPDATE vacancies SET delayed_notified=1 WHERE id=?", id);
        }
    }

    /**
     * Publish-pacing queue (see searches.publish_pace_minutes) — unlike
     * scheduleDelayedPublish (a second destination), this paces the PRIMARY send
     * itself: instead of a burst, each vacancy in the batch gets its own
     * queued_publish_at, and the scheduler drains them in order, marking the regular
     * `notified` flag once actually sent. ids/publishAts are parallel lists (each
     * vacancy gets its own timestamp, not one shared value) since the caller staggers
     * them by the search's pace. Guarded by "queued_publish_at IS NULL" — same
     * reasoning as scheduleDelayedPublish, a re-run can't push an already-queued
     * item's due time forward.
     */
    /**
     * Ручная публикация из веб-интерфейса: владелец не согласен с оценкой модели. Вердикт
     * становится yes, notified сбрасывается (его ставят отсеянным порогом канала), а время
     * публикации — «сейчас», чтобы вакансия ушла ближайшей пачкой, а не в хвост очереди.
     * Уже опубликованные и закрытые не трогает. Возвращает true, если строка обновлена.
     */
    public boolean queueManualPublication(Long id, String nowIso) {
        return jdbc.update(
            "UPDATE vacancies SET ai_verdict='yes', notified=0, queued_publish_at=?, updated_at=? " +
            "WHERE id=? AND channel_published_at IS NULL AND closed_at IS NULL",
            nowIso, nowIso, id) > 0;
    }

    public void enqueuePublish(List<Long> ids, List<String> publishAts) {
        for (int i = 0; i < ids.size(); i++) {
            jdbc.update(
                "UPDATE vacancies SET queued_publish_at=? WHERE id=? AND queued_publish_at IS NULL",
                publishAts.get(i), ids.get(i));
        }
    }

    /**
     * Latest queued_publish_at still waiting to be sent for this search, or empty if
     * nothing's queued — lets the caller chain a newly-approved batch onto the end of
     * whatever's already in the queue instead of overlapping it.
     */
    public Optional<String> findQueueTailTime(Long searchId) {
        String tail = jdbc.queryForObject(
            "SELECT MAX(queued_publish_at) FROM vacancies WHERE search_id = ? AND notified = 0 " +
            "AND queued_publish_at IS NOT NULL", String.class, searchId);
        return Optional.ofNullable(tail);
    }

    /** How many vacancies are currently queued (sent or not) for this search — feeds the
     *  dynamic publish-pace calculation (see ChannelPublisher.dynamicPaceMinutes). */
    public int countQueued(Long searchId) {
        Integer count = jdbc.queryForObject(
            "SELECT COUNT(*) FROM vacancies WHERE search_id = ? AND notified = 0 AND queued_publish_at IS NOT NULL",
            Integer.class, searchId);
        return count != null ? count : 0;
    }

    /** Queued vacancies whose turn has come and haven't been sent yet. */
    public List<Vacancy> findDueQueuedPublications(String nowIso, int limit) {
        return jdbc.query(
            "SELECT * FROM vacancies WHERE queued_publish_at IS NOT NULL AND queued_publish_at <= ? " +
            "AND notified = 0 AND closed_at IS NULL ORDER BY queued_publish_at LIMIT ?",
            rowMapper, nowIso, limit);
    }

    /**
     * Full upcoming queue for one search, due or not — lets a caller preview what's
     * about to be posted (and exactly when) without waiting for queued_publish_at to
     * actually elapse. findDueQueuedPublications above is scoped to "ready right now,
     * across all searches" (what the publish scheduler itself drains); this is scoped
     * to "everything queued for this search" (what an operator/admin wants to inspect).
     */
    public List<Vacancy> findQueuedForSearch(Long searchId, int limit) {
        return jdbc.query(
            "SELECT * FROM vacancies WHERE search_id = ? AND queued_publish_at IS NOT NULL " +
            "AND notified = 0 AND closed_at IS NULL ORDER BY queued_publish_at LIMIT ?",
            rowMapper, searchId, limit);
    }

    /** Most recently actually-sent public posts for one search — newest first. */
    public List<Vacancy> findRecentlyPublished(Long searchId, int limit) {
        return jdbc.query(
            "SELECT * FROM vacancies WHERE search_id = ? AND notified = 1 " +
            "ORDER BY updated_at DESC LIMIT ?",
            rowMapper, searchId, limit);
    }

    /**
     * Already-notified OR already-queued vacancies for this employer (person/search-
     * scoped) — feeds VacancyPipelineService.dedupeBySimilarity's cross-run near-
     * duplicate check (same employer, description differs by only a phrase or two —
     * DedupKeys' exact hash misses these). LOWER()-matched since employer_name/company
     * casing isn't normalized in storage; the caller does the real fuzzy comparison in
     * Java, this just bounds which rows are worth fetching. LIMIT 50: a prolific
     * employer could otherwise accumulate an unbounded backlog to compare against.
     * Queued-but-not-yet-sent rows are included, not just notified=1: with a small
     * maxApproved window and a large approved backlog, findUnnotifiedApproved's own
     * "skip already-queued" guard (see its javadoc) means two exact-duplicate postings
     * can land in two DIFFERENT calls' disjoint top-`limit` windows — dedupeBySimilarity
     * only compares within one call's batch plus whatever this method returns, so
     * without queued rows here, both copies get approved into the queue separately.
     * Verified live: two copies of "Куратор в онлайн-школу" (same channel, same
     * fallback employer) both sat notified=0 with nothing queued yet, invisible to
     * each other across two separate analyze/approve passes.
     *
     * Vacancies still awaiting a moderation DECISION (moderation_status 'queued' or
     * 'sent') are included too, for the same reason: a repost of the same employer's
     * job can arrive while an earlier copy is sitting in a moderator's Telegram queue,
     * not yet approved — so it has neither notified=1 nor queued_publish_at yet, and
     * was invisible here. Verified live: "Т-Банк. Бизнес и процессы. Страхование"
     * (Эксперт-расчетчик ОСАГО) was reposted and both copies got approved and
     * published to the channel three minutes apart.
     *
     * Scoped by DESTINATION (chat_id) when the search has one, not by (person,
     * searchName): two different EDITORIAL searches routinely share one output
     * channel (e.g. "Без техстека" and "Интересная удалёнка" both feed the same
     * chat_id) — a repost that lands in one search but not the other used to be
     * invisible to this check even though the SAME readers would see it twice.
     * Falls back to the old (person, searchName) scoping when chatId is blank —
     * a personal (non-EDITORIAL) report has no shared public destination to dedupe
     * against, and personal reports for different people are legitimately allowed
     * to repeat each other.
     */
    public List<Vacancy> findNotifiedByEmployer(String person, String searchName, String chatId, String employerName) {
        if (employerName == null || employerName.isBlank()) return List.of();
        if (chatId != null && !chatId.isBlank()) {
            return jdbc.query(
                "SELECT v.* FROM vacancies v JOIN searches s ON v.search_id = s.id " +
                "WHERE s.chat_id=? " +
                "AND (v.notified=1 OR v.queued_publish_at IS NOT NULL OR v.moderation_status IN ('queued','sent')) " +
                "AND LOWER(COALESCE(NULLIF(v.employer_name,''), v.company)) = LOWER(?) " +
                "ORDER BY v.updated_at DESC LIMIT 50",
                rowMapper, chatId, employerName);
        }
        return jdbc.query(
            "SELECT * FROM vacancies WHERE person=? AND search_name=? " +
            "AND (notified=1 OR queued_publish_at IS NOT NULL OR moderation_status IN ('queued','sent')) " +
            "AND LOWER(COALESCE(NULLIF(employer_name,''), company)) = LOWER(?) " +
            "ORDER BY updated_at DESC LIMIT 50",
            rowMapper, person, searchName, employerName);
    }

    /**
     * Notified or queued vacancies whose employer is still an unresolved "@channel"
     * placeholder (see discoverFromTelegram's fallback) — feeds
     * VacancyPipelineService.dedupeBySimilarity's cross-CHANNEL duplicate check: the
     * same posting repeated on two different channels, neither naming a real
     * employer, is invisible to findNotifiedByEmployer's per-employer-key scoping
     * since the two channels' fallback employer values differ. LIMIT 100: same
     * unbounded-backlog concern as findNotifiedByEmployer, just a wider pool since
     * this spans every channel instead of one employer. Also includes rows still
     * awaiting a moderation decision ('queued'/'sent'), same reasoning as
     * findNotifiedByEmployer's javadoc. Scoped by destination chat_id when available,
     * falling back to (person, searchName) — same cross-search reasoning as
     * findNotifiedByEmployer's javadoc.
     */
    public List<Vacancy> findWithUnresolvedEmployer(String person, String searchName, String chatId) {
        if (chatId != null && !chatId.isBlank()) {
            return jdbc.query(
                "SELECT v.* FROM vacancies v JOIN searches s ON v.search_id = s.id " +
                "WHERE s.chat_id=? " +
                "AND (v.notified=1 OR v.queued_publish_at IS NOT NULL OR v.moderation_status IN ('queued','sent')) " +
                "AND COALESCE(NULLIF(v.employer_name,''), v.company) LIKE '@%' " +
                "ORDER BY v.updated_at DESC LIMIT 100",
                rowMapper, chatId);
        }
        return jdbc.query(
            "SELECT * FROM vacancies WHERE person=? AND search_name=? " +
            "AND (notified=1 OR queued_publish_at IS NOT NULL OR moderation_status IN ('queued','sent')) " +
            "AND COALESCE(NULLIF(employer_name,''), company) LIKE '@%' " +
            "ORDER BY updated_at DESC LIMIT 100",
            rowMapper, person, searchName);
    }

    /**
     * Rows a moderator explicitly rejected, most recent first — feeds
     * RejectionReportService's weekly pattern surfacing (see its javadoc): the
     * grouping/counting by channel and employer happens in Java, not here, since
     * channel extraction from hh_id (TelegramPostParser.channelFromHhId) is a Java
     * function with no SQL equivalent worth duplicating.
     */
    public List<Vacancy> findRejectedSince(String since, int limit) {
        return jdbc.query(
            "SELECT * FROM vacancies WHERE moderation_status='rejected' AND updated_at >= ? " +
            "ORDER BY updated_at DESC LIMIT ?",
            rowMapper, since, limit);
    }

    /** Assigns a click-tracking token — see ClickTrackingService, the only caller.
     *  A no-op update on a row that already has one is harmless but avoided by the
     *  caller (it checks getClickToken() first). */
    public void setClickToken(Long id, String token) {
        jdbc.update("UPDATE vacancies SET click_token=? WHERE id=?", token, id);
    }

    /** Looks up the vacancy a /go/{token} redirect is for. Empty if the token is
     *  unknown — a stale/tampered link, not something to guess at. */
    public Optional<Vacancy> findByClickToken(String token) {
        return jdbc.query("SELECT * FROM vacancies WHERE click_token=?", rowMapper, token)
            .stream().findFirst();
    }

    /** Records one click through /go/{token} — see ClickTrackingController. */
    public void recordClick(Long vacancyId) {
        jdbc.update("INSERT INTO vacancy_clicks (vacancy_id, clicked_at) VALUES (?, ?)",
            vacancyId, Instant.now().toString());
    }

    /**
     * Approved postings due for a liveness re-check on hh.ru (see
     * VacancyPipelineService.checkVacancyFreshness): only 'yes' verdicts anyone
     * actually sees, not yet known closed, last confirmed (or first saved) more
     * than checkIntervalDays ago. Postings whose own valid_through has passed go
     * first — hh.ru extends postings routinely, so expiry alone never closes a
     * row, it only raises its check priority.
     */
    public List<Vacancy> findDueFreshnessCheck(int checkIntervalDays, int limit) {
        String threshold = Instant.now().minusSeconds(checkIntervalDays * 24L * 3600).toString();
        String today = Instant.now().toString().substring(0, 10);
        return jdbc.query(
            "SELECT * FROM vacancies WHERE ai_verdict='yes' AND closed_at IS NULL " +
            "AND (status IS NULL OR status != 'rejected') AND scrape_status='ok' " +
            "AND COALESCE(last_checked_at, created_at) < ? " +
            // Вакансии из Telegram (hh_id вида tg_канал_N) не живут на hh.ru — скрейпер отвечает
            // bad_hh_id. Раньше такая запись вставала первой в очередь и останавливала весь проход
            // каждые 10 минут: с 25.09 18:47 UTC актуализация не проверила ни одной вакансии.
            "AND hh_id NOT LIKE 'tg!_%' ESCAPE '!' " +
            "ORDER BY CASE WHEN valid_through != '' AND valid_through < ? THEN 0 ELSE 1 END, " +
            "COALESCE(last_checked_at, created_at) ASC LIMIT ?",
            rowMapper, threshold, today, limit);
    }

    /** The posting was confirmed still live (or the check was inconclusive) — next check in another interval. */
    public void markFreshnessChecked(Long id) {
        jdbc.update("UPDATE vacancies SET last_checked_at=? WHERE id=?", Instant.now().toString(), id);
    }

    static final String FRESHNESS_403_ACTION = "freshness_403";

    /**
     * Актуализация получила 403: отмечаем проверку и запоминаем, что статус
     * вакансии не удалось подтвердить. Успешная проверка удалит эту отметку.
     */
    public void recordFreshness403(Long id) {
        jdbc.update("INSERT INTO history (vacancy_id, action, details, created_at) VALUES (?, ?, ?, ?)",
            id, FRESHNESS_403_ACTION, "Актуализация: hh.ru закрыл доступ к вакансии (403)", Instant.now().toString());
        markFreshnessChecked(id);
    }

    /** Был ли 403 при актуализации раньше {@code before} — без успешной проверки после него. */
    public boolean hadFreshness403Before(Long id, Instant before) {
        Integer n = jdbc.queryForObject(
            "SELECT COUNT(*) FROM history WHERE vacancy_id=? AND action=? AND created_at<?",
            Integer.class, id, FRESHNESS_403_ACTION, before.toString());
        return n != null && n > 0;
    }

    /** Вакансия открылась — прежние 403 были сбоем, серия начинается заново. */
    public void clearFreshness403(Long id) {
        jdbc.update("DELETE FROM history WHERE vacancy_id=? AND action=?", id, FRESHNESS_403_ACTION);
    }

    /** The posting is gone from hh.ru (archived/deleted) — hide it from lists and reports, keep for dedup history. */
    public void markClosed(Long id) {
        String now = Instant.now().toString();
        jdbc.update("UPDATE vacancies SET closed_at=?, last_checked_at=?, updated_at=? WHERE id=?", now, now, now, id);
    }

    /**
     * Count pending (not yet AI-analyzed) vacancies, scoped to userId unless null (admin/global).
     */
    public int countPending(Long userId) {
        String sql = "SELECT COUNT(*) FROM vacancies WHERE ai_verdict = 'pending'" + (userId != null ? " AND " + USER_SCOPE_CLAUSE : "");
        Integer count = userId != null
            ? jdbc.queryForObject(sql, Integer.class, userId)
            : jdbc.queryForObject(sql, Integer.class);
        return count != null ? count : 0;
    }

    /** How many rows are waiting for AI analysis, and since when the oldest has been waiting (updated_at = scrape time). */
    public record PendingStats(int count, String oldestWaitingSince) {}

    /**
     * Сколько строк ждёт скрейпа описания — то есть ещё НЕ доступно анализу
     * (findPending берёт только scrape_status='ok'). Нужно, чтобы запуск анализа мог честно
     * ответить «анализировать нечего, узкое место в скрейпе» вместо молчаливого нуля:
     * 18.09.2026 на этом потерялось время, пока причину искали в самом анализе.
     */
    public int countAwaitingScrape(String person, String searchName) {
        Integer count = jdbc.queryForObject(
            "SELECT COUNT(*) FROM vacancies WHERE ai_verdict = 'pending' AND COALESCE(scrape_status,'pending') <> 'ok' " +
            "AND person=? AND search_name=?", Integer.class, person, searchName);
        return count != null ? count : 0;
    }

    /** See PendingStats — drives the scheduler-path decision to let small batches accumulate. */
    public PendingStats pendingStats(String person, String searchName) {
        return jdbc.queryForObject(
            "SELECT COUNT(*) AS cnt, MIN(updated_at) AS oldest FROM vacancies " +
            "WHERE ai_verdict = 'pending' AND scrape_status = 'ok' AND person=? AND search_name=?",
            (rs, rowNum) -> new PendingStats(rs.getInt("cnt"), rs.getString("oldest")),
            person, searchName);
    }

    /**
     * Find pending vacancies for AI analysis, scoped to a (person, search) —
     * different searches carry different scoring criteria and must not be batched together.
     */
    public List<Vacancy> findPending(String person, String searchName, int limit) {
        return jdbc.query(
            "SELECT * FROM vacancies WHERE ai_verdict = 'pending' AND scrape_status = 'ok' " +
            // В порядке поступления: сортировка по дате публикации исходника пропускала вперёд
            // свежие вакансии с hh, а у репостов из Telegram эта дата старая — они ждали AI
            // сутками (26.09: 33 из Telegram до 19 ч при пачке 24 за прогон).
            "AND person=? AND search_name=? ORDER BY created_at ASC, id ASC LIMIT ?",
            rowMapper, person, searchName, limit);
    }

    public void updateStatus(Long id, String status) {
        String now = Instant.now().toString();
        if ("applied".equals(status)) {
            jdbc.update("UPDATE vacancies SET status=?, applied_at=?, updated_at=? WHERE id=?",
                status, now, now, id);
        } else {
            jdbc.update("UPDATE vacancies SET status=?, updated_at=? WHERE id=?",
                status, now, id);
        }
    }

    public void updateStatusBulk(List<Long> ids, String status) {
        String now = Instant.now().toString();
        String sql = "applied".equals(status)
            ? "UPDATE vacancies SET status=?, applied_at=?, updated_at=? WHERE id=?"
            : "UPDATE vacancies SET status=?, updated_at=? WHERE id=?";

        jdbc.batchUpdate(sql, ids, 100, (ps, id) -> {
            if ("applied".equals(status)) {
                ps.setString(1, status);
                ps.setString(2, now);
                ps.setString(3, now);
                ps.setLong(4, id);
            } else {
                ps.setString(1, status);
                ps.setString(2, now);
                ps.setLong(3, id);
            }
        });
    }

    public void deleteById(Long id) {
        jdbc.update("DELETE FROM vacancies WHERE id = ?", id);
    }

    public boolean existsByHhIdPersonSearch(String hhId, String person, String searchName) {
        Integer count = jdbc.queryForObject(
            "SELECT COUNT(*) FROM vacancies WHERE hh_id = ? AND person = ? AND search_name = ?",
            Integer.class, hhId, person, searchName);
        return count != null && count > 0;
    }

    /**
     * Which of these hh_ids already have a row for this (person, search) — one IN
     * query per discovery page instead of one existsByHhIdPersonSearch round-trip
     * per candidate.
     */
    public Set<String> findExistingHhIds(Collection<String> hhIds, String person, String searchName) {
        if (hhIds == null || hhIds.isEmpty()) return Set.of();
        String placeholders = String.join(",", Collections.nCopies(hhIds.size(), "?"));
        List<Object> params = new ArrayList<>(hhIds);
        params.add(person);
        params.add(searchName);
        return new HashSet<>(jdbc.queryForList(
            "SELECT hh_id FROM vacancies WHERE hh_id IN (" + placeholders + ") AND person = ? AND search_name = ?",
            String.class, params.toArray()));
    }

    /**
     * Vacancies previously scraped for this exact hh_id (any person/search) whose
     * scrape succeeded — lets the pipeline reuse already-fetched content instead of
     * re-scraping when a second (person, search) also matches the same real posting.
     */
    public Optional<Vacancy> findFirstScrapedByHhId(String hhId) {
        List<Vacancy> results = jdbc.query(
            "SELECT * FROM vacancies WHERE hh_id = ? AND scrape_status = 'ok' LIMIT 1",
            rowMapper, hhId);
        return results.isEmpty() ? Optional.empty() : Optional.of(results.get(0));
    }

    /**
     * Mirrors findFirstScrapedByHhId one layer up: an already-AI-analyzed vacancy
     * for the same real hh_id whose scoring inputs (criteria_hash) exactly match —
     * lets the pipeline copy a verdict instead of spending another AI call when two
     * different users' searches are genuinely scoring-equivalent for this posting.
     */
    public Optional<Vacancy> findAnalyzedByHhIdAndCriteriaHash(String hhId, String criteriaHash) {
        if (criteriaHash == null || criteriaHash.isEmpty()) return Optional.empty();
        List<Vacancy> results = jdbc.query(
            "SELECT * FROM vacancies WHERE hh_id = ? AND criteria_hash = ? AND ai_verdict != 'pending' LIMIT 1",
            rowMapper, hhId, criteriaHash);
        return results.isEmpty() ? Optional.empty() : Optional.of(results.get(0));
    }

    /**
     * Cross-city counterpart of findFirstScrapedByHhId: the same real posting listed
     * separately per city has a different hh_id each time, so hh_id-based reuse never
     * matches across them — dedup_key (normalized title+employer) is what does.
     */
    public Optional<Vacancy> findFirstScrapedByDedupKey(String dedupKey) {
        if (dedupKey == null || dedupKey.isEmpty()) return Optional.empty();
        List<Vacancy> results = jdbc.query(
            "SELECT * FROM vacancies WHERE dedup_key = ? AND scrape_status = 'ok' LIMIT 1",
            rowMapper, dedupKey);
        return results.isEmpty() ? Optional.empty() : Optional.of(results.get(0));
    }

    /** Cross-city counterpart of findAnalyzedByHhIdAndCriteriaHash — see findFirstScrapedByDedupKey. */
    public Optional<Vacancy> findAnalyzedByDedupKeyAndCriteriaHash(String dedupKey, String criteriaHash) {
        if (dedupKey == null || dedupKey.isEmpty() || criteriaHash == null || criteriaHash.isEmpty()) return Optional.empty();
        List<Vacancy> results = jdbc.query(
            "SELECT * FROM vacancies WHERE dedup_key = ? AND criteria_hash = ? AND ai_verdict != 'pending' LIMIT 1",
            rowMapper, dedupKey, criteriaHash);
        return results.isEmpty() ? Optional.empty() : Optional.of(results.get(0));
    }

    /** Same hash for every id — the whole point being one round-trip instead of one UPDATE per vacancy in a batch. */
    public void updateCriteriaHashBatch(List<Long> ids, String criteriaHash) {
        if (ids == null || ids.isEmpty()) return;
        jdbc.batchUpdate("UPDATE vacancies SET criteria_hash=? WHERE id=?", ids, ids.size(),
            (ps, id) -> {
                ps.setString(1, criteriaHash);
                ps.setLong(2, id);
            });
    }

    /** Count one more LLM round-trip for each row about to be sent for analysis. */
    public void incrementAiAttemptsBatch(List<Long> ids) {
        if (ids == null || ids.isEmpty()) return;
        jdbc.batchUpdate("UPDATE vacancies SET ai_attempts = ai_attempts + 1 WHERE id=?", ids, ids.size(),
            (ps, id) -> ps.setLong(1, id));
    }

    /**
     * Terminal state for rows the model keeps silently omitting from its answers:
     * still 'pending' after maxAttempts round-trips → marked 'error' so findPending
     * stops returning them. Without this, analyzeAllPending's "repeat until no
     * pending rows remain" loop re-sent the exact same stuck batch every ~12s until
     * the provider rate-limited — pure token burn with zero progress. A manual
     * rescan (resetAiForRescan) clears the state and gives them a fresh budget.
     * Returns the number of rows given up on.
     */
    public int markAiExhausted(String person, String searchName, int maxAttempts) {
        String now = Instant.now().toString();
        return jdbc.update(
            "UPDATE vacancies SET ai_verdict='error', ai_reason='AI не вернул результат после ' || ai_attempts || ' попыток', updated_at=? " +
            "WHERE person=? AND search_name=? AND ai_verdict='pending' AND scrape_status='ok' AND ai_attempts >= ?",
            now, person, searchName, maxAttempts);
    }

    /**
     * Terminal state for rows that used up their scrape retry budget (see
     * incrementScrapeAttempts/MAX_SCRAPE_ATTEMPTS): findScrapePending already stops
     * re-queuing them (scrape_attempts < maxAttempts filter), but they stayed
     * ai_verdict='pending' forever with no way to ever become 'ok' — silently
     * inflating the "pending" count in admin stats (countByStatus) with rows that
     * will never resolve. Mirrors markAiExhausted's terminal-state pattern.
     * Returns the number of rows given up on.
     */
    public int markScrapeExhausted(String person, String searchName, int maxAttempts) {
        String now = Instant.now().toString();
        return jdbc.update(
            "UPDATE vacancies SET ai_verdict='error', ai_reason='Скрейпинг недоступен после ' || scrape_attempts || ' попыток', updated_at=? " +
            "WHERE person=? AND search_name=? AND ai_verdict='pending' AND scrape_status='failed' AND scrape_attempts >= ?",
            now, person, searchName, maxAttempts);
    }

    // Stats — every method below is scoped to userId unless null (admin sees everything)
    public Map<String, Integer> countByStatus(Long userId) {
        String scope = userId != null ? " AND " + USER_SCOPE_CLAUSE : "";
        Map<String, Integer> result = new LinkedHashMap<>();
        if (userId != null) {
            jdbc.query("SELECT status, COUNT(*) as cnt FROM vacancies " +
                "WHERE " + USER_SCOPE_CLAUSE + " GROUP BY status",
                (rs) -> { result.put(rs.getString("status"), rs.getInt("cnt")); }, userId);
        } else {
            jdbc.query("SELECT status, COUNT(*) as cnt FROM vacancies GROUP BY status",
                (rs) -> { result.put(rs.getString("status"), rs.getInt("cnt")); });
        }

        Integer pending = queryCount("SELECT COUNT(*) FROM vacancies WHERE ai_verdict = 'pending'" + scope, userId);
        result.put("pending", pending);
        Integer fraud = queryCount("SELECT COUNT(*) FROM vacancies WHERE ai_verdict = 'fraud'" + scope, userId);
        result.put("fraud", fraud);
        Integer newPending = queryCount("SELECT COUNT(*) FROM vacancies WHERE status = 'new' AND ai_verdict = 'pending'" + scope, userId);
        result.put("newPending", newPending);
        Integer closed = queryCount("SELECT COUNT(*) FROM vacancies WHERE closed_at IS NOT NULL" + scope, userId);
        result.put("closed", closed);
        return result;
    }

    /**
     * Vacancies actually sent to a public destination since sinceIso, grouped by
     * search_name — the source of truth for the "publications per hour" Grafana
     * gauge. DB-backed and recomputed fresh on every poll (see
     * TelegramMetrics.refreshPublishedRolling), unlike an in-memory Micrometer
     * Counter: this app redeploys many times a day during active development, and a
     * Counter resets to zero on every restart — verified live, that lost ~88% of a
     * day's real publish volume. updated_at is stamped by markNotified() at the
     * moment of a successful send, so it's a reliable "when published" proxy.
     */
    public Map<String, Integer> countPublishedSince(String sinceIso) {
        Map<String, Integer> result = new LinkedHashMap<>();
        jdbc.query("SELECT search_name, COUNT(*) as cnt FROM vacancies WHERE notified = 1 AND updated_at >= ? GROUP BY search_name",
            (rs) -> { result.put(rs.getString("search_name"), rs.getInt("cnt")); }, sinceIso);
        return result;
    }

    /**
     * Срез воронки: сколько строк сейчас на каждом этапе. Именно срез, а не счётчик событий —
     * счётчики после рестарта начинаются с нуля и не отвечают на вопрос «где сейчас затор»
     * (18.09.2026: хвост в 480 необработанных был виден только запросом в БД руками).
     *
     * Этапы не пересекаются и покрывают все строки:
     *   awaiting_scrape — собрано, описание ещё не скачано
     *   scrape_failed   — скрейп не удался, анализ невозможен
     *   awaiting_ai     — описание есть, вердикта нет
     *   rejected        — AI отклонил
     *   fraud           — AI признал обманом
     *   approved_queued — одобрено, ещё не опубликовано
     *   published       — ушло в канал или личный отчёт
     */
    /** Все этапы воронки в порядке прохождения — чтобы метрика существовала и для пустого этапа. */
    public static final List<String> FUNNEL_STAGES = List.of(
        "awaiting_scrape", "scrape_failed", "awaiting_ai", "rejected", "fraud",
        "approved_below_channel", "approved_queued", "published");

    /**
     * Срез воронки: сколько строк сейчас на каждом этапе. Именно срез, а не счётчик событий —
     * счётчики после рестарта начинаются с нуля и не отвечают на вопрос «где сейчас затор»
     * (18.09.2026: хвост в 480 необработанных был виден только запросом в БД руками).
     *
     * Этапы не пересекаются и покрывают все строки:
     *   awaiting_scrape        — собрано, описание ещё не скачано
     *   scrape_failed          — скрейп не удался, анализ невозможен
     *   awaiting_ai            — описание есть, вердикта нет
     *   rejected               — AI отклонил
     *   fraud                  — AI признал обманом
     *   approved_below_channel — одобрено, но скор ниже планки канала: в канал не пойдёт,
     *                            останется в личных отчётах и веб-интерфейсе
     *   approved_queued        — одобрено со скором не ниже планки, ещё не опубликовано
     *   published              — ушло в канал или личный отчёт
     *
     * Планка — {@code channelFloor}: без неё в «ждут публикации» попадали и те, кому ждать
     * нечего — канал берёт топ по скору, и 60–79 никогда не всплывали (22.09.2026: 752
     * «ждущих», из них реальных кандидатов ~200).
     */
    public Map<String, Integer> funnelSnapshot(int channelFloor) {
        // Пустой этап — тоже значение: без явного нуля ряд для него не появлялся в Prometheus
        // до первой вакансии на этом этапе после рестарта, и панель «Ждут анализа» показывала
        // «No data» вместо 0 (22.09.2026).
        Map<String, Integer> stages = new LinkedHashMap<>();
        for (String stage : FUNNEL_STAGES) stages.put(stage, 0);
        for (Map<String, Object> row : jdbc.queryForList(
                "SELECT CASE " +
                "  WHEN ai_verdict = 'pending' AND COALESCE(scrape_status,'pending') = 'failed' THEN 'scrape_failed' " +
                "  WHEN ai_verdict = 'pending' AND COALESCE(scrape_status,'pending') <> 'ok' THEN 'awaiting_scrape' " +
                "  WHEN ai_verdict = 'pending' THEN 'awaiting_ai' " +
                "  WHEN ai_verdict = 'fraud' THEN 'fraud' " +
                "  WHEN ai_verdict = 'no' THEN 'rejected' " +
                "  WHEN notified = 1 THEN 'published' " +
                "  WHEN COALESCE(ai_score, 0) < ? THEN 'approved_below_channel' " +
                "  ELSE 'approved_queued' END AS stage, COUNT(*) AS cnt " +
                "FROM vacancies GROUP BY stage", channelFloor)) {
            stages.put(String.valueOf(row.get("stage")), ((Number) row.get("cnt")).intValue());
        }
        return stages;
    }

    // ── факты для статей сообщества (ArticleGenerator) ─────────────────────────

    /** Причины fraud-вердиктов, свежие первыми, без дублей. Материал для статьи про обман. */
    public List<String> recentFraudReasons(int limit) {
        return jdbc.queryForList(
            "SELECT DISTINCT ai_reason FROM vacancies WHERE ai_verdict='fraud' AND ai_reason <> '' " +
            "ORDER BY updated_at DESC LIMIT ?", String.class, limit);
    }

    /** Причины отказа модели (verdict=no), свежие первыми, без дублей. */
    public List<String> recentRejectReasons(int limit) {
        return jdbc.queryForList(
            "SELECT DISTINCT ai_reason FROM vacancies WHERE ai_verdict='no' AND ai_reason <> '' " +
            "ORDER BY updated_at DESC LIMIT ?", String.class, limit);
    }

    /** Самые частые названия вакансий, собранных после даты — «кого искали». */
    public Map<String, Integer> topTitlesSince(String sinceIso, int limit) {
        Map<String, Integer> out = new LinkedHashMap<>();
        for (Map<String, Object> row : jdbc.queryForList(
                "SELECT title, COUNT(*) AS cnt FROM vacancies WHERE created_at >= ? " +
                "GROUP BY title ORDER BY cnt DESC LIMIT ?", sinceIso, limit)) {
            out.put(String.valueOf(row.get("title")), ((Number) row.get("cnt")).intValue());
        }
        return out;
    }

    /** Одобренные моделью вакансии после даты — материал для обзоров по профессиям (SeoTopics). */
    public List<Vacancy> approvedSince(String sinceIso, int limit) {
        return jdbc.query("SELECT * FROM vacancies WHERE ai_verdict='yes' AND created_at >= ? " +
            "ORDER BY created_at DESC LIMIT ?", rowMapper, sinceIso, limit);
    }

    /**
     * Медиана зарплаты «от» по грубым типам работ (по ключевым словам названия) среди
     * вакансий с указанной зарплатой в рублях. Медиана, а не среднее: одна вакансия с
     * зарплатой «от 300 000» не должна тянуть картину.
     */
    public Map<String, Integer> medianSalaryByKind(String sinceIso) {
        Map<String, List<Integer>> buckets = new LinkedHashMap<>();
        String[][] kinds = {
            {"ассистент|помощник|секретар", "ассистенты и помощники"},
            {"поддержк|оператор чат|чат", "поддержка и чаты"},
            {"smm|смм|контент|копирайт|редактор", "контент и SMM"},
            {"маркетплейс|wildberries|ozon|озон", "маркетплейсы"},
            {"менеджер по продаж|продаж", "продажи"},
            {"дизайн", "дизайн"},
        };
        for (Map<String, Object> row : jdbc.queryForList(
                "SELECT title, salary_from FROM vacancies WHERE created_at >= ? AND salary_from IS NOT NULL " +
                "AND salary_from > 0 AND (currency IS NULL OR currency IN ('RUR','RUB'))", sinceIso)) {
            String title = String.valueOf(row.get("title")).toLowerCase();
            int salary = ((Number) row.get("salary_from")).intValue();
            for (String[] k : kinds) {
                if (java.util.regex.Pattern.compile(k[0]).matcher(title).find()) {
                    buckets.computeIfAbsent(k[1], x -> new ArrayList<>()).add(salary);
                    break;
                }
            }
        }
        Map<String, Integer> out = new LinkedHashMap<>();
        buckets.forEach((kind, list) -> {
            if (list.size() < 3) return;   // по двум вакансиям медиана — это шум
            java.util.Collections.sort(list);
            out.put(kind + " (по " + list.size() + " вакансиям)", list.get(list.size() / 2));
        });
        return out;
    }

    /**
     * Неделя в цифрах для статей сообщества (ArticleGenerator): сколько собрано с даты и что с этим
     * стало. Считается по created_at: updated_at сдвигают актуализация и переоценка, и в «за неделю»
     * попадали вакансии месячной давности. Подписи по-русски, потому что модель переносит в текст
     * то, что видит, — английский ключ воронки дошёл до поста ВК как «Оpublished — 1566» (01.10.2026).
     */
    public Map<String, Integer> weekFacts(String sinceIso) {
        Map<String, Object> row = jdbc.queryForMap(
            "SELECT COUNT(*) AS collected, " +
            "SUM(CASE WHEN source = 'telegram' THEN 1 ELSE 0 END) AS from_tg, " +
            "SUM(CASE WHEN ai_verdict = 'no' AND COALESCE(ai_reason, '') LIKE 'Прескрининг%' THEN 1 ELSE 0 END) AS prescreen_no, " +
            "SUM(CASE WHEN ai_verdict = 'no' AND COALESCE(ai_reason, '') NOT LIKE 'Прескрининг%' THEN 1 ELSE 0 END) AS ai_no, " +
            "SUM(CASE WHEN ai_verdict = 'fraud' THEN 1 ELSE 0 END) AS fraud, " +
            "SUM(CASE WHEN ai_verdict = 'yes' THEN 1 ELSE 0 END) AS approved " +
            "FROM vacancies WHERE created_at >= ?", sinceIso);
        Integer telegram = jdbc.queryForObject(
            "SELECT COUNT(*) FROM vacancies WHERE channel_published_at >= ?", Integer.class, sinceIso);
        Integer vk = jdbc.queryForObject(
            "SELECT COUNT(*) FROM vacancies WHERE vk_status = 'sent' AND vk_published_at >= ?", Integer.class, sinceIso);
        Map<String, Integer> out = new LinkedHashMap<>();
        out.put("собрано вакансий", intOf(row.get("collected")));
        out.put("из них из Telegram-каналов", intOf(row.get("from_tg")));
        out.put("отсеяно по краткой карточке, до чтения описания", intOf(row.get("prescreen_no")));
        out.put("отклонено после чтения полного описания", intOf(row.get("ai_no")));
        out.put("отмечено как обман", intOf(row.get("fraud")));
        out.put("одобрено", intOf(row.get("approved")));
        // Разница «собрано» и суммы исходов (живой пост 15.12.2026: 2 294 против 1320+267+622+67)
        // — вакансии, до которых модель ещё не дошла. Без этой строки «прозрачная» цифра в статье
        // не сходится, и читатель, который сложил пункты, видит ошибку в нашем же отчёте.
        int decided = intOf(row.get("prescreen_no")) + intOf(row.get("ai_no"))
            + intOf(row.get("fraud")) + intOf(row.get("approved"));
        out.put("ещё не разобрано моделью", Math.max(0, intOf(row.get("collected")) - decided));
        out.put("опубликовано в Telegram-канале", telegram == null ? 0 : telegram);
        out.put("опубликовано ВКонтакте (постами и в подборках)", vk == null ? 0 : vk);
        return out;
    }

    private static int intOf(Object value) {
        return value instanceof Number n ? n.intValue() : 0;
    }

    // ── очередь VK ─────────────────────────────────────────────────────────────

    /** Поставить в очередь VK; уже стоящие в ней или отправленные не трогаем. */
    public void enqueueForVk(List<Long> ids) {
        String now = Instant.now().toString();
        for (Long id : ids) {
            jdbc.update("UPDATE vacancies SET vk_status='queued', vk_queued_at=?, updated_at=? " +
                "WHERE id=? AND (vk_status IS NULL OR vk_status='failed')", now, now, id);
        }
    }

    /**
     * Следующие кандидаты на публикацию в VK: лучшие по скору с поправкой на возраст в
     * очереди — минус VK_AGE_PENALTY_PER_DAY баллов за сутки ожидания. Раньше порядок был
     * чисто по скору, и при очереди, растущей быстрее выпуска (23.09.2026: 220 в очереди,
     * 6 постов в день), вакансия на 80 баллов не выходила никогда — её всё время обгоняли
     * свежие 85+. Закрытые на hh (closed_at) не предлагаются вовсе.
     */
    public List<Vacancy> findVkQueued(int limit) {
        // Сортировка в Java, а не в SQL: julianday() есть только в SQLite, а тесты идут на H2.
        // Очередь после expireVkQueue — сотни строк, а выбирают из неё несколько раз в день.
        List<Vacancy> queued = jdbc.query("SELECT * FROM vacancies WHERE vk_status='queued' AND closed_at IS NULL",
            rowMapper);
        Instant now = Instant.now();
        Comparator<Vacancy> byPriority = Comparator.comparingDouble((Vacancy v) -> vkPriority(v, now)).reversed()
            .thenComparing(v -> v.getVkQueuedAt() == null ? "" : v.getVkQueuedAt());
        return queued.stream().sorted(byPriority).limit(Math.max(0, limit)).toList();
    }

    static double vkPriority(Vacancy v, Instant now) {
        double score = v.getAiScore() != null ? v.getAiScore() : 0;
        Instant queuedAt = parseInstantOr(v.getVkQueuedAt(), now);
        double days = Math.max(0, java.time.Duration.between(queuedAt, now).toMinutes() / 1440.0);
        return score - days * VK_AGE_PENALTY_PER_DAY;
    }

    private static Instant parseInstantOr(String iso, Instant fallback) {
        if (iso == null || iso.isBlank()) return fallback;
        try {
            return Instant.parse(iso);
        } catch (Exception e) {
            try {
                // формат SQLite datetime('now'): «2026-09-18 05:23:57», UTC
                return java.time.LocalDateTime.parse(iso.replace(' ', 'T')).toInstant(java.time.ZoneOffset.UTC);
            } catch (Exception ignored) {
                return fallback;
            }
        }
    }

    /** Штраф очереди VK за сутки ожидания, баллов скора (см. findVkQueued). */
    static final int VK_AGE_PENALTY_PER_DAY = 5;

    public int countVkQueued() {
        Integer n = jdbc.queryForObject("SELECT COUNT(*) FROM vacancies WHERE vk_status='queued' AND closed_at IS NULL",
            Integer.class);
        return n != null ? n : 0;
    }

    /**
     * Снимает с очереди VK то, что публиковать уже поздно: стоит дольше cutoff (вакансию
     * недельной давности на удалёнку уже разобрали) или закрыта на hh. Статус 'expired', а
     * не удаление — чтобы enqueueForVk не поставил её обратно.
     */
    /** Снимает с очереди VK конкретные вакансии (например, без ссылки и контакта для отклика). */
    public int expireVkQueued(List<Long> ids) {
        if (ids == null || ids.isEmpty()) return 0;
        String now = Instant.now().toString();
        int n = 0;
        for (Long id : ids) {
            n += jdbc.update("UPDATE vacancies SET vk_status='expired', updated_at=? WHERE id=? AND vk_status='queued'", now, id);
        }
        return n;
    }

    public int expireVkQueue(String cutoffIso) {
        return jdbc.update("UPDATE vacancies SET vk_status='expired', updated_at=? " +
            "WHERE vk_status='queued' AND (vk_queued_at < ? OR closed_at IS NOT NULL)",
            Instant.now().toString(), cutoffIso);
    }

    /**
     * Сколько ПОСТОВ ушло в VK начиная с момента (ISO) — для оконных лимитов. Считаются
     * посты, а не вакансии: подборка — один пост на несколько вакансий с общим vk_post_id.
     */
    public int countVkPublishedSince(String sinceIso) {
        Integer n = jdbc.queryForObject("SELECT COUNT(DISTINCT vk_post_id) FROM vacancies " +
                "WHERE vk_status='sent' AND vk_published_at >= ?",
            Integer.class, sinceIso);
        return n != null ? n : 0;
    }

    /**
     * Модель, давшая вердикт. Только у вакансии, которую модель оценивала сама: клоны,
     * получившие вердикт копированием, в статистику по моделям не идут.
     */
    public void setAiModel(String hhId, String person, String searchName, String model) {
        jdbc.update("UPDATE vacancies SET ai_model=? WHERE hh_id=? AND person=? AND search_name=?",
            model, hhId, person, searchName);
    }

    /** Сводка по моделям: сколько оценила, средний скор, доля одобренных. */
    public record ModelScoreStats(String model, int analyzed, double avgScore, double approvedShare) {}

    public List<ModelScoreStats> modelScoreStats(String sinceIso) {
        return jdbc.query("SELECT ai_model, COUNT(*) AS n, AVG(ai_score) AS avg_score, " +
                "AVG(CASE WHEN ai_verdict='yes' THEN 1.0 ELSE 0.0 END) AS approved " +
                "FROM vacancies WHERE ai_model IS NOT NULL AND ai_verdict IN ('yes','no','fraud') AND updated_at >= ? " +
                "GROUP BY ai_model",
            (rs, i) -> new ModelScoreStats(rs.getString("ai_model"), rs.getInt("n"),
                rs.getDouble("avg_score"), rs.getDouble("approved")),
            sinceIso);
    }

    /** Прошлое решение по карточке — для памяти прескрина (см. VacancyDiscovery.fromUrl). */
    public record PrescreenMemo(String title, String employer, String verdict, String reason, boolean hasSalary) {}

    /**
     * Решения этого поиска по карточкам, принятые не раньше criteriaSince (последней правки
     * настроек поиска): вердикты полного анализа и отказы прескрина. Одна и та же вакансия
     * работодателя перевыкладывается под новыми hh_id постоянно (замер 23.09.2026: 532 отказа
     * прескрина на 393 разных названия), и каждый раз её заново отдавали модели.
     */
    public List<PrescreenMemo> findPrescreenMemory(String person, String searchName, String criteriaSince) {
        // updated_at поиска и created_at вакансий записаны в разных форматах (datetime('now')
        // против ISO с «T» и «Z») — строковое сравнение между ними врёт, поэтому граница
        // сравнивается после разбора, в Java.
        Instant since = parseInstantOr(criteriaSince, Instant.EPOCH);
        List<Object[]> rows = jdbc.query("SELECT title, COALESCE(NULLIF(employer_name, ''), company) AS employer, ai_verdict, " +
                "ai_reason, salary_from, salary_to, created_at " +
                "FROM vacancies WHERE person=? AND search_name=? AND ai_verdict IN ('yes','no','fraud') ORDER BY created_at DESC",
            (rs, i) -> new Object[]{new PrescreenMemo(rs.getString("title"), rs.getString("employer"),
                rs.getString("ai_verdict"), rs.getString("ai_reason"),
                rs.getInt("salary_from") > 0 || rs.getInt("salary_to") > 0), rs.getString("created_at")},
            person, searchName);
        List<PrescreenMemo> result = new ArrayList<>();
        for (Object[] row : rows) {
            if (!parseInstantOr((String) row[1], Instant.EPOCH).isBefore(since)) result.add((PrescreenMemo) row[0]);
        }
        return result;
    }

    /** Сколько вакансий в каждом посте VK: 1 — одиночный пост, больше — подборка. */
    public Map<String, Integer> vkPostSizes() {
        Map<String, Integer> sizes = new HashMap<>();
        jdbc.query("SELECT vk_post_id, COUNT(*) AS n FROM vacancies WHERE vk_status='sent' AND vk_post_id IS NOT NULL " +
                "GROUP BY vk_post_id",
            rs -> { sizes.put(rs.getString("vk_post_id"), rs.getInt("n")); });
        return sizes;
    }

    /** Отметить вакансии подборки отправленными — один пост, общий post_id. */
    public void markVkSentBatch(List<Long> ids, String postId) {
        String now = Instant.now().toString();
        for (Long id : ids) {
            jdbc.update("UPDATE vacancies SET vk_status='sent', vk_post_id=?, vk_published_at=?, updated_at=? WHERE id=?",
                postId, now, now, id);
        }
    }

    public String lastVkPublishedAt() {
        return jdbc.query("SELECT MAX(vk_published_at) AS t FROM vacancies WHERE vk_status='sent'",
            rs -> rs.next() ? rs.getString("t") : null);
    }

    public void markVkSent(Long id, String postId) {
        String now = Instant.now().toString();
        jdbc.update("UPDATE vacancies SET vk_status='sent', vk_post_id=?, vk_published_at=?, updated_at=? WHERE id=?",
            postId, now, now, id);
    }

    public void markVkFailed(Long id) {
        jdbc.update("UPDATE vacancies SET vk_status='failed', updated_at=? WHERE id=?", Instant.now().toString(), id);
    }

    /** Same reasoning as {@link #countPublishedSince} — collection volume by source, DB-backed. */
    public Map<String, Integer> countCollectedSince(String sinceIso) {
        Map<String, Integer> result = new LinkedHashMap<>();
        jdbc.query("SELECT source, COUNT(*) as cnt FROM vacancies WHERE created_at >= ? GROUP BY source",
            (rs) -> { result.put(rs.getString("source"), rs.getInt("cnt")); }, sinceIso);
        return result;
    }

    private int queryCount(String sql, Long userId) {
        Integer count = userId != null
            ? jdbc.queryForObject(sql, Integer.class, userId)
            : jdbc.queryForObject(sql, Integer.class);
        return count != null ? count : 0;
    }

    public int countTotal(Long userId) {
        String sql = "SELECT COUNT(*) FROM vacancies" +
            (userId != null ? " WHERE " + USER_SCOPE_CLAUSE : "");
        return queryCount(sql, userId);
    }

    public Double avgScoreNew(Long userId) {
        String sql = "SELECT AVG(ai_score) FROM vacancies WHERE status='new'" + (userId != null ? " AND " + USER_SCOPE_CLAUSE : "");
        return userId != null
            ? jdbc.queryForObject(sql, Double.class, userId)
            : jdbc.queryForObject(sql, Double.class);
    }

    public Double avgSalaryNew(Long userId) {
        String sql = "SELECT AVG(CASE WHEN salary_to > 0 THEN salary_to ELSE salary_from END) " +
            "FROM vacancies WHERE (salary_to > 0 OR salary_from > 0) AND status='new'" + (userId != null ? " AND " + USER_SCOPE_CLAUSE : "");
        return userId != null
            ? jdbc.queryForObject(sql, Double.class, userId)
            : jdbc.queryForObject(sql, Double.class);
    }

    public int countAppliedLast7Days(Long userId) {
        String sevenDaysAgo = Instant.now().minusSeconds(7 * 24 * 3600).toString();
        String sql = "SELECT COUNT(*) FROM vacancies WHERE status='applied' AND applied_at > ?" + (userId != null ? " AND " + USER_SCOPE_CLAUSE : "");
        Integer count = userId != null
            ? jdbc.queryForObject(sql, Integer.class, sevenDaysAgo, userId)
            : jdbc.queryForObject(sql, Integer.class, sevenDaysAgo);
        return count != null ? count : 0;
    }

    /**
     * Count vacancies eligible for re-analysis.
     */
    public int countRescanable(Long userId) {
        String sql = "SELECT COUNT(*) FROM vacancies WHERE ai_verdict NOT IN ('no', 'fraud') AND (status IS NULL OR status != 'rejected')"
            + (userId != null ? " AND " + USER_SCOPE_CLAUSE : "");
        return queryCount(sql, userId);
    }

    /**
     * Reset AI results for re-analysis (set to pending), scoped to one (person, search)
     * job — different jobs score against different criteria, so a rescan for one
     * shouldn't touch another's already-analyzed rows.
     * Only for vacancies where ai_verdict != 'no'/'fraud' AND status != 'rejected'.
     * Returns number of reset vacancies.
     */
    public int resetAiForRescan(String person, String searchName) {
        String now = Instant.now().toString();
        return jdbc.update(
            "UPDATE vacancies SET ai_verdict='pending', ai_score=0, ai_reason='', novelty_color='', novelty_note='', " +
            "ai_attempts=0, updated_at=? " +
            "WHERE person=? AND search_name=? AND ai_verdict NOT IN ('no', 'fraud') AND (status IS NULL OR status != 'rejected')",
            now, person, searchName);
    }

    /**
     * Deletes every vacancy created before the given cutoff, regardless of status —
     * daily retention sweep (see PipelineScheduler.runRetentionCleanup). Returns the
     * number of rows removed.
     */
    public int deleteOlderThan(String cutoffCreatedAt) {
        return jdbc.update("DELETE FROM vacancies WHERE created_at < ?", cutoffCreatedAt);
    }

    public List<Map<String, Object>> topDistricts(int limit, Long userId) {
        String sql = "SELECT district, COUNT(*) as cnt FROM vacancies WHERE district != ''"
            + (userId != null ? " AND " + USER_SCOPE_CLAUSE : "") + " GROUP BY district ORDER BY cnt DESC LIMIT ?";
        return userId != null
            ? jdbc.queryForList(sql, userId, limit)
            : jdbc.queryForList(sql, limit);
    }

    public List<Map<String, Object>> listPeople(Long userId) {
        String sql = "SELECT person, COUNT(*) as cnt FROM vacancies WHERE person != ''"
            + (userId != null ? " AND " + USER_SCOPE_CLAUSE : "") + " GROUP BY person ORDER BY person";
        return userId != null ? jdbc.queryForList(sql, userId) : jdbc.queryForList(sql);
    }

    public List<Map<String, Object>> listSearches(String person, Long userId) {
        List<String> conditions = new ArrayList<>();
        List<Object> params = new ArrayList<>();
        conditions.add("search_name != ''");
        if (person != null && !person.isEmpty()) {
            conditions.add("person = ?");
            params.add(person);
        }
        if (userId != null) {
            conditions.add(USER_SCOPE_CLAUSE);
            params.add(userId);
        }
        String sql = "SELECT search_name, COUNT(*) as cnt FROM vacancies WHERE "
            + String.join(" AND ", conditions) + " GROUP BY search_name ORDER BY search_name";
        return jdbc.queryForList(sql, params.toArray());
    }

    /** Фильтр по вердикту модели; «pending» — ещё не оценена (NULL тоже сюда). */
    private static void addVerdictCondition(String verdict, List<String> conditions, List<Object> params) {
        if (verdict == null || verdict.isBlank()) return;
        if ("pending".equals(verdict)) {
            conditions.add("(v.ai_verdict IS NULL OR v.ai_verdict = 'pending')");
        } else {
            conditions.add("v.ai_verdict = ?");
            params.add(verdict);
        }
    }

    /** ai_model добавлен миграцией (24.09.2026) — в старых схемах тестов колонки может не быть. */
    private static String columnOrNull(java.sql.ResultSet rs, String column) {
        try {
            return rs.getString(column);
        } catch (java.sql.SQLException e) {
            return null;
        }
    }
}
