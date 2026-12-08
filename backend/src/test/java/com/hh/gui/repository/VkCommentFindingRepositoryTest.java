package com.hh.gui.repository;

import com.hh.gui.model.VkCommentFinding;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;

import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/** H2 (test profile) — SQL must stay SQLite-compatible, same style as SubscriptionRepositoryTest. */
@SpringBootTest
@ActiveProfiles("test")
class VkCommentFindingRepositoryTest {

    @Autowired
    private VkCommentFindingRepository repo;

    @Autowired
    private JdbcTemplate jdbc;

    @BeforeEach
    void cleanUp() {
        jdbc.update("DELETE FROM vk_comment_findings");
    }

    private VkCommentFinding save(long commentId, String verdict, String status) {
        VkCommentFinding f = new VkCommentFinding();
        f.setCommentId(commentId);
        f.setPostId("wall-1_100");
        f.setPostLink("https://vk.com/wall-1_100");
        f.setCommentLink("https://vk.com/wall-1_100?reply=" + commentId);
        f.setAuthorId(42);
        f.setAuthorLink("https://vk.com/id42");
        f.setText("текст комментария " + commentId);
        f.setVerdict(verdict);
        f.setConfidence(0.9);
        f.setReason("причина");
        f.setStatus(status);
        return repo.save(f);
    }

    @Test
    void save_assignsIdAndTimestamps() {
        VkCommentFinding f = save(500, VkCommentFinding.VERDICT_SPAM, VkCommentFinding.STATUS_NEW);
        assertNotNull(f.getId());
        assertNotNull(f.getCreatedAt());
        assertNotNull(f.getUpdatedAt());
    }

    @Test
    void existsByCommentId_deduplicates() {
        assertFalse(repo.existsByCommentId(501));
        save(501, VkCommentFinding.VERDICT_HAM, VkCommentFinding.STATUS_NEW);
        assertTrue(repo.existsByCommentId(501));
    }

    @Test
    void findPending_excludesHamAndDecided() {
        save(510, VkCommentFinding.VERDICT_SPAM, VkCommentFinding.STATUS_NEW);
        save(511, VkCommentFinding.VERDICT_UNKNOWN, VkCommentFinding.STATUS_NEW);
        save(512, VkCommentFinding.VERDICT_HAM, VkCommentFinding.STATUS_NEW);
        save(513, VkCommentFinding.VERDICT_SPAM, VkCommentFinding.STATUS_CONFIRMED_SPAM);

        List<VkCommentFinding> pending = repo.findPending(50);

        assertEquals(2, pending.size());
        assertTrue(pending.stream().allMatch(f -> "new".equals(f.getStatus())));
        assertTrue(pending.stream().noneMatch(f -> "ham".equals(f.getVerdict())));
    }

    @Test
    void updateStatus_changesStatusAndUpdatedAt() {
        VkCommentFinding f = save(520, VkCommentFinding.VERDICT_SPAM, VkCommentFinding.STATUS_NEW);
        int updated = repo.updateStatus(f.getId(), VkCommentFinding.STATUS_NOT_SPAM);
        assertEquals(1, updated);
        List<VkCommentFinding> found = repo.findByStatus(VkCommentFinding.STATUS_NOT_SPAM, 10);
        assertEquals(1, found.size());
        assertEquals(520, found.get(0).getCommentId());
    }

    @Test
    void updateStatus_missingId_returnsZero() {
        assertEquals(0, repo.updateStatus(999999, VkCommentFinding.STATUS_NOT_SPAM));
    }

    @Test
    void findAll_returnsEverythingIncludingHam() {
        save(530, VkCommentFinding.VERDICT_HAM, VkCommentFinding.STATUS_NEW);
        save(531, VkCommentFinding.VERDICT_SPAM, VkCommentFinding.STATUS_NEW);
        assertEquals(2, repo.findAll(50).size());
    }

    @Test
    void findById_returnsSavedFinding() {
        VkCommentFinding f = save(540, VkCommentFinding.VERDICT_SPAM, VkCommentFinding.STATUS_NEW);
        VkCommentFinding found = repo.findById(f.getId());
        assertNotNull(found);
        assertEquals(540, found.getCommentId());
        assertNull(found.getActionStatus());
        assertNull(repo.findById(999999));
    }

    @Test
    void updateAction_recordsStatusErrorAndTimestamp() {
        VkCommentFinding f = save(541, VkCommentFinding.VERDICT_SPAM, VkCommentFinding.STATUS_NEW);
        int updated = repo.updateAction(f.getId(), "failed", "пункт не найден\nDOM: <div>");
        assertEquals(1, updated);
        VkCommentFinding found = repo.findById(f.getId());
        assertEquals("failed", found.getActionStatus());
        assertTrue(found.getActionError().contains("DOM:"));
        assertNotNull(found.getActedAt());
    }
}