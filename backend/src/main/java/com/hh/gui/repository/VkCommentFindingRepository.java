package com.hh.gui.repository;

import com.hh.gui.model.VkCommentFinding;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.jdbc.support.GeneratedKeyHolder;
import org.springframework.jdbc.support.KeyHolder;
import org.springframework.stereotype.Repository;

import java.sql.PreparedStatement;
import java.sql.Statement;
import java.time.Instant;
import java.util.List;

@Repository
public class VkCommentFindingRepository {

    private final JdbcTemplate jdbc;
    private final RowMapper<VkCommentFinding> rowMapper = (rs, rowNum) -> {
        VkCommentFinding f = new VkCommentFinding();
        f.setId(rs.getLong("id"));
        f.setCommentId(rs.getLong("comment_id"));
        f.setPostId(rs.getString("post_id"));
        f.setPostLink(rs.getString("post_link"));
        f.setCommentLink(rs.getString("comment_link"));
        f.setAuthorId(rs.getLong("author_id"));
        f.setAuthorLink(rs.getString("author_link"));
        f.setText(rs.getString("text"));
        f.setVerdict(rs.getString("verdict"));
        f.setConfidence(rs.getDouble("confidence"));
        f.setReason(rs.getString("reason"));
        f.setStatus(rs.getString("status"));
        f.setActionStatus(rs.getString("action_status"));
        f.setActionError(rs.getString("action_error"));
        f.setActedAt(rs.getString("acted_at"));
        f.setCreatedAt(rs.getString("created_at"));
        f.setUpdatedAt(rs.getString("updated_at"));
        return f;
    };

    public VkCommentFindingRepository(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    /** Checked BEFORE the AI call so an already-classified comment (spam or ham) never
     *  burns tokens twice — same reasoning as CommentRadarRepository.existsByPlatformAndPostId. */
    public boolean existsByCommentId(long commentId) {
        Integer count = jdbc.queryForObject(
            "SELECT COUNT(*) FROM vk_comment_findings WHERE comment_id = ?", Integer.class, commentId);
        return count != null && count > 0;
    }

    /** The admin queue: undecided findings the LLM flagged as spam or couldn't classify.
     *  Ham rows exist only for dedup and never surface here. */
    public List<VkCommentFinding> findPending(int limit) {
        return jdbc.query(
            "SELECT * FROM vk_comment_findings WHERE status = 'new' AND verdict <> 'ham' ORDER BY created_at DESC LIMIT ?",
            rowMapper, limit);
    }

    public List<VkCommentFinding> findByStatus(String status, int limit) {
        return jdbc.query(
            "SELECT * FROM vk_comment_findings WHERE status = ? ORDER BY created_at DESC LIMIT ?",
            rowMapper, status, limit);
    }

    public List<VkCommentFinding> findAll(int limit) {
        return jdbc.query(
            "SELECT * FROM vk_comment_findings ORDER BY created_at DESC LIMIT ?", rowMapper, limit);
    }

    public VkCommentFinding save(VkCommentFinding f) {
        String now = Instant.now().toString();
        f.setCreatedAt(now);
        f.setUpdatedAt(now);

        String sql = """
            INSERT INTO vk_comment_findings (comment_id, post_id, post_link, comment_link,
                author_id, author_link, text, verdict, confidence, reason, status, created_at, updated_at)
            VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
            """;
        KeyHolder keyHolder = new GeneratedKeyHolder();
        jdbc.update(con -> {
            PreparedStatement ps = con.prepareStatement(sql, Statement.RETURN_GENERATED_KEYS);
            int i = 1;
            ps.setLong(i++, f.getCommentId());
            ps.setString(i++, f.getPostId());
            ps.setString(i++, f.getPostLink());
            ps.setString(i++, f.getCommentLink());
            ps.setLong(i++, f.getAuthorId());
            ps.setString(i++, f.getAuthorLink());
            ps.setString(i++, f.getText());
            ps.setString(i++, f.getVerdict());
            ps.setDouble(i++, f.getConfidence());
            ps.setString(i++, f.getReason());
            ps.setString(i++, f.getStatus());
            ps.setString(i++, f.getCreatedAt());
            ps.setString(i, f.getUpdatedAt());
            return ps;
        }, keyHolder);
        f.setId(keyHolder.getKey().longValue());
        return f;
    }

    public int updateStatus(long id, String status) {
        return jdbc.update("UPDATE vk_comment_findings SET status=?, updated_at=? WHERE id=?",
            status, Instant.now().toString(), id);
    }

    public VkCommentFinding findById(long id) {
        List<VkCommentFinding> found = jdbc.query("SELECT * FROM vk_comment_findings WHERE id = ?", rowMapper, id);
        return found.isEmpty() ? null : found.get(0);
    }

    /** Итог GUI-действия: done/failed + ошибка сайдкара (с DOM-дампом при промахе селекторов). */
    public int updateAction(long id, String actionStatus, String actionError) {
        String now = Instant.now().toString();
        return jdbc.update("UPDATE vk_comment_findings SET action_status=?, action_error=?, acted_at=?, updated_at=? WHERE id=?",
            actionStatus, actionError, now, now, id);
    }
}