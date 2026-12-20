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

    private static class FakeModeratorClient extends com.hh.gui.client.VkModeratorClient {
        int actionCalls = 0;
        String lastType;
        long lastCommentId;
        long lastUserId;
        int lastBanDays;
        boolean resultOk = true;
        @Override
        public ActionResult action(String type, String groupId, long postId, long commentId, long userId, int banDays) {
            actionCalls++;
            lastType = type;
            lastCommentId = commentId;
            lastUserId = userId;
            lastBanDays = banDays;
            return new ActionResult(resultOk, resultOk ? "banned_and_deleted" : "ban_menu_item",
                resultOk ? null : "пункт не найден", null);
        }
    }

    private static class ActionRepo extends FakeRepo {
        final Map<Long, VkCommentFinding> byId = new HashMap<>();
        final List<String> actionUpdates = new ArrayList<>();
        @Override
        public VkCommentFinding save(VkCommentFinding f) {
            super.save(f);
            f.setId((long) (byId.size() + 1));
            byId.put(f.getId(), f);
            return f;
        }
        @Override
        public VkCommentFinding findById(long id) { return byId.get(id); }
        @Override
        public int updateAction(long id, String actionStatus, String actionError) {
            actionUpdates.add(id + ":" + actionStatus);
            VkCommentFinding f = byId.get(id);
            if (f != null) f.setActionStatus(actionStatus);
            return f != null ? 1 : 0;
        }
        @Override
        public int updateStatus(long id, String status) {
            VkCommentFinding f = byId.get(id);
            if (f != null) f.setStatus(status);
            return f != null ? 1 : 0;
        }
    }

    private FakeVkReaderClient vk;
    private FakeRepo repo;
    private FakeAnalyzer analyzer;
    private FakeModeratorClient moderator;
    private RuntimeConfig config;
    private VkCommentModerationService service;

    @BeforeEach
    void setUp() {
        vk = new FakeVkReaderClient();
        repo = new FakeRepo();
        analyzer = new FakeAnalyzer();
        moderator = new FakeModeratorClient();
        config = new RuntimeConfig();
        service = new VkCommentModerationService(vk, repo, analyzer, config, moderator, "1");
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
        service = new VkCommentModerationService(vk, repo, analyzer, config, moderator, "");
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

    @Test
    void dryRunOn_spamDetected_noAction() {
        assertTrue(service.processComment(100, comment(700, 42, "Казино!")));
        assertEquals(0, moderator.actionCalls, "dry-run включён по умолчанию — действий быть не должно");
    }

    @Test
    void dryRunOff_confidentSpam_triggersDeleteAndBan() {
        ActionRepo actionRepo = new ActionRepo();
        service = new VkCommentModerationService(vk, actionRepo, analyzer, config, moderator, "1");
        config.setVkCommentModerationDryRun(false);

        assertTrue(service.processComment(100, comment(701, 42, "Казино!")));

        assertEquals(1, moderator.actionCalls);
        assertEquals("delete_and_ban", moderator.lastType);
        assertEquals(701, moderator.lastCommentId);
        assertEquals(42, moderator.lastUserId);
        assertEquals(7, moderator.lastBanDays);
        assertEquals(List.of("1:done"), actionRepo.actionUpdates);
        assertEquals(VkCommentFinding.STATUS_CONFIRMED_SPAM, actionRepo.byId.get(1L).getStatus());
    }

    private static class FakeNotifier extends com.hh.gui.service.TelegramNotifier {
        final List<String> sent = new ArrayList<>();
        @Override
        public boolean send(String message) {
            sent.add(message);
            return true;
        }
    }

    @Test
    void dryRunOff_autoActionSuccess_notifiesTelegram() {
        ActionRepo actionRepo = new ActionRepo();
        service = new VkCommentModerationService(vk, actionRepo, analyzer, config, moderator, "1");
        FakeNotifier notifier = new FakeNotifier();
        service.setTelegramNotifier(notifier);
        config.setVkCommentModerationDryRun(false);

        service.processComment(100, comment(706, 42, "Казино! Заходи"));

        assertEquals(1, notifier.sent.size());
        assertTrue(notifier.sent.get(0).contains("забанен на 7 дней"));
        assertTrue(notifier.sent.get(0).contains("wall-1_100?reply=706"));
    }

    @Test
    void dryRunOff_autoActionFailure_notifiesTelegramWithStep() {
        ActionRepo actionRepo = new ActionRepo();
        service = new VkCommentModerationService(vk, actionRepo, analyzer, config, moderator, "1");
        FakeNotifier notifier = new FakeNotifier();
        service.setTelegramNotifier(notifier);
        config.setVkCommentModerationDryRun(false);
        moderator.resultOk = false;

        service.processComment(100, comment(707, 42, "Казино!"));

        assertEquals(1, notifier.sent.size());
        assertTrue(notifier.sent.get(0).contains("автодействие не удалось"));
        assertTrue(notifier.sent.get(0).contains("ban_menu_item"));
    }

    @Test
    void dryRunOn_noTelegramNotification() {
        FakeNotifier notifier = new FakeNotifier();
        service.setTelegramNotifier(notifier);
        service.processComment(100, comment(708, 42, "Казино!"));
        assertTrue(notifier.sent.isEmpty(), "в dry-run действий нет — уведомлений тоже");
    }

    @Test
    void notifyOff_autoActionStillRuns_butSilent() {
        ActionRepo actionRepo = new ActionRepo();
        service = new VkCommentModerationService(vk, actionRepo, analyzer, config, moderator, "1");
        FakeNotifier notifier = new FakeNotifier();
        service.setTelegramNotifier(notifier);
        config.setVkCommentModerationDryRun(false);
        config.setVkCommentModerationNotify(false);

        service.processComment(100, comment(709, 42, "Казино!"));

        assertEquals(1, moderator.actionCalls, "выключение уведомлений не отключает автодействие");
        assertEquals(List.of("1:done"), actionRepo.actionUpdates);
        assertTrue(notifier.sent.isEmpty(), "notify=false — в Telegram тихо");
    }

    @Test
    void dryRunOff_lowConfidence_noAction() {
        analyzer.verdictJson = "{\"spam\": true, \"confidence\": 0.5, \"reason\": \"сомнительно\"}";
        config.setVkCommentModerationDryRun(false);
        assertTrue(service.processComment(100, comment(702, 42, "Подозрительно")));
        assertEquals(0, moderator.actionCalls, "уверенность ниже порога 90% — только находка");
    }

    @Test
    void dryRunOff_ham_noAction() {
        analyzer.verdictJson = "{\"spam\": false, \"confidence\": 0.99, \"reason\": \"вопрос\"}";
        config.setVkCommentModerationDryRun(false);
        assertTrue(service.processComment(100, comment(703, 42, "Какая вилка?")));
        assertEquals(0, moderator.actionCalls);
    }

    @Test
    void executeAction_failedSidecar_recordsFailedStatus() {
        ActionRepo actionRepo = new ActionRepo();
        service = new VkCommentModerationService(vk, actionRepo, analyzer, config, moderator, "1");
        service.processComment(100, comment(704, 42, "Казино!"));
        moderator.resultOk = false;

        var result = service.executeAction(1L);

        assertFalse(result.ok());
        assertEquals(List.of("1:failed"), actionRepo.actionUpdates);
    }

    @Test
    void executeAction_alreadyDone_skipsSidecar() {
        ActionRepo actionRepo = new ActionRepo();
        service = new VkCommentModerationService(vk, actionRepo, analyzer, config, moderator, "1");
        service.processComment(100, comment(705, 42, "Казино!"));
        actionRepo.byId.get(1L).setActionStatus("done");

        var result = service.executeAction(1L);

        assertTrue(result.ok());
        assertEquals(0, moderator.actionCalls);
    }

    @Test
    void executeAction_missingFinding_returnsNotFound() {
        // ActionRepo переопределяет findById (у базового FakeRepo jdbc=null); в byId пусто — находки нет.
        service = new VkCommentModerationService(vk, new ActionRepo(), analyzer, config, moderator, "1");
        var result = service.executeAction(999);
        assertFalse(result.ok());
        assertEquals("not_found", result.step());
    }
}