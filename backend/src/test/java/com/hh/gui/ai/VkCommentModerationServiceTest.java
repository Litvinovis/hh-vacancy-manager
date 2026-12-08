package com.hh.gui.ai;

import com.hh.gui.client.VkReaderClient;
import com.hh.gui.config.RuntimeConfig;
import com.hh.gui.model.VkCommentFinding;
import com.hh.gui.repository.VkCommentFindingRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Hand-written fakes, no Mockito — same style as CommentRadarServiceTest: extend the
 * real class, override just the methods this service actually calls.
 */
class VkCommentModerationServiceTest {

    private static class FakeVkReaderClient extends VkReaderClient {
        final Map<String, List<VkPost>> postsBySource = new HashMap<>();
        final Map<Long, List<VkComment>> commentsByPost = new HashMap<>();
        @Override
        public List<VkPost> fetchWallPosts(String communityId, int count) {
            return postsBySource.getOrDefault(communityId, List.of());
        }
        @Override
        public List<VkComment> fetchComments(String communityId, long postId, int count) {
            return commentsByPost.getOrDefault(postId, List.of());
        }
    }

    private static class FakeRepo extends VkCommentFindingRepository {
        final List<VkCommentFinding> saved = new ArrayList<>();
        final Set<Long> existingCommentIds = new HashSet<>();
        FakeRepo() { super(null); }
        @Override
        public boolean existsByCommentId(long commentId) {
            return existingCommentIds.contains(commentId);
        }
        @Override
        public VkCommentFinding save(VkCommentFinding f) {
            saved.add(f);
            return f;
        }
    }

    private static class FakeAnalyzer extends VacancyAiAnalyzer {
        String lastPrompt;
        String verdictJson = "{\"spam\": true, \"confidence\": 0.95, \"reason\": \"реклама казино\"}";
        boolean throwOnCall = false;
        FakeAnalyzer() { super(new RuntimeConfig(), null, null, null); }
        @Override
        String callLlm(String prompt, int maxTokens, String modelOverride) throws Exception {
            lastPrompt = prompt;
            if (throwOnCall) throw new RuntimeException("boom");
            return "{\"choices\":[{\"message\":{\"content\":\"" + verdictJson.replace("\"", "\\\"") + "\"}}]}";
        }
    }

    private FakeVkReaderClient vk;
    private FakeRepo repo;
    private FakeAnalyzer analyzer;
    private RuntimeConfig config;
    private VkCommentModerationService service;

    @BeforeEach
    void setUp() {
        vk = new FakeVkReaderClient();
        repo = new FakeRepo();
        analyzer = new FakeAnalyzer();
        config = new RuntimeConfig();
        service = new VkCommentModerationService(vk, repo, analyzer, config, "1");
    }

    private void onePostWithComment(VkReaderClient.VkComment comment) {
        vk.postsBySource.put("1", List.of(
            new VkReaderClient.VkPost("wall-1_100", "Вакансии дня", 1700000000L, "https://vk.com/wall-1_100")));
        vk.commentsByPost.put(100L, List.of(comment));
    }

    private static VkReaderClient.VkComment comment(long id, long fromId, String text) {
        return new VkReaderClient.VkComment(id, fromId, text, 1700000000L, 100L);
    }

    @Test
    void scanAll_noGroupId_doesNothing() {
        service = new VkCommentModerationService(vk, repo, analyzer, config, "");
        assertEquals(0, service.scanAll());
        assertTrue(repo.saved.isEmpty());
    }

    @Test
    void scanAll_spamComment_savesFindingWithVerdictAndLinks() {
        onePostWithComment(comment(500, 42, "Казино! Заходи и выигрывай!"));

        assertEquals(1, service.scanAll());

        VkCommentFinding f = repo.saved.get(0);
        assertEquals(500, f.getCommentId());
        assertEquals("wall-1_100", f.getPostId());
        assertEquals("https://vk.com/wall-1_100?reply=500", f.getCommentLink());
        assertEquals(42, f.getAuthorId());
        assertEquals("https://vk.com/id42", f.getAuthorLink());
        assertEquals(VkCommentFinding.VERDICT_SPAM, f.getVerdict());
        assertEquals(0.95, f.getConfidence(), 1e-9);
        assertEquals("реклама казино", f.getReason());
        assertEquals(VkCommentFinding.STATUS_NEW, f.getStatus());
        assertNotNull(analyzer.lastPrompt);
    }

    @Test
    void scanAll_hamComment_savedForDedupButNotPending() {
        analyzer.verdictJson = "{\"spam\": false, \"confidence\": 0.9, \"reason\": \"вопрос по вакансии\"}";
        onePostWithComment(comment(501, 43, "А какая вилка по этой вакансии?"));

        assertEquals(1, service.scanAll());
        assertEquals(VkCommentFinding.VERDICT_HAM, repo.saved.get(0).getVerdict());
    }

    @Test
    void scanAll_alreadyKnownComment_skippedWithoutCallingAi() {
        onePostWithComment(comment(502, 42, "спам"));
        repo.existingCommentIds.add(502L);

        assertEquals(0, service.scanAll());
        assertNull(analyzer.lastPrompt, "уже классифицированный комментарий не должен доходить до AI");
    }

    @Test
    void scanAll_whitelistedAuthor_skipped() {
        config.setVkCommentModerationWhitelist("42, 43");
        onePostWithComment(comment(503, 42, "Казино!"));

        assertEquals(0, service.scanAll());
        assertNull(analyzer.lastPrompt);
    }

    @Test
    void scanAll_groupOwnComment_skipped() {
        onePostWithComment(comment(504, -1, "Ссылки в первом комментарии"));

        assertEquals(0, service.scanAll());
        assertNull(analyzer.lastPrompt);
    }

    @Test
    void scanAll_blankText_skipped() {
        onePostWithComment(comment(505, 42, "   "));

        assertEquals(0, service.scanAll());
        assertNull(analyzer.lastPrompt);
    }

    @Test
    void scanAll_aiCallFails_stillSavesFindingAsUnknown() {
        onePostWithComment(comment(506, 42, "Подозрительный текст"));
        analyzer.throwOnCall = true;

        assertEquals(1, service.scanAll());
        VkCommentFinding f = repo.saved.get(0);
        assertEquals(VkCommentFinding.VERDICT_UNKNOWN, f.getVerdict());
        assertTrue(f.getReason().contains("LLM недоступен"));
    }

    @Test
    void applyVerdict_malformedJson_becomesUnknown() {
        VkCommentFinding f = new VkCommentFinding();
        service.applyVerdict(f, "это не json");
        assertEquals(VkCommentFinding.VERDICT_UNKNOWN, f.getVerdict());
    }

    @Test
    void applyVerdict_jsonInsideCodeFences_parsed() {
        VkCommentFinding f = new VkCommentFinding();
        service.applyVerdict(f, "```json\n{\"spam\": true, \"confidence\": 1.7, \"reason\": \"x\"}\n```");
        assertEquals(VkCommentFinding.VERDICT_SPAM, f.getVerdict());
        assertEquals(1.0, f.getConfidence(), 1e-9, "confidence должен обрезаться до 0..1");
    }

    @Test
    void numericPostId_parsesWallFormat() {
        assertEquals(100, VkCommentModerationService.numericPostId("wall-1_100"));
        assertEquals(-1, VkCommentModerationService.numericPostId("garbage"));
        assertEquals(-1, VkCommentModerationService.numericPostId(null));
    }

    @Test
    void parseWhitelist_ignoresGarbage() {
        Set<Long> ids = VkCommentModerationService.parseWhitelist("42, abc, 43");
        assertEquals(Set.of(42L, 43L), ids);
    }

    @Test
    void processComment_singleComment_savesFindingWithCorrectLinks() {
        assertTrue(service.processComment(100, comment(600, 42, "Казино!")));

        VkCommentFinding f = repo.saved.get(0);
        assertEquals("wall-1_100", f.getPostId());
        assertEquals("https://vk.com/wall-1_100?reply=600", f.getCommentLink());
        assertEquals(VkCommentFinding.VERDICT_SPAM, f.getVerdict());
    }

    @Test
    void processComment_knownComment_returnsFalseWithoutAi() {
        repo.existingCommentIds.add(601L);
        assertFalse(service.processComment(100, comment(601, 42, "дубль")));
        assertNull(analyzer.lastPrompt);
    }

    @Test
    void processComment_whitelistedAuthor_returnsFalse() {
        config.setVkCommentModerationWhitelist("42");
        assertFalse(service.processComment(100, comment(602, 42, "Казино!")));
        assertNull(analyzer.lastPrompt);
    }

    @Test
    void processComment_groupOwnComment_returnsFalse() {
        assertFalse(service.processComment(100, comment(603, -1, "ответ сообщества")));
    }
}