package com.hh.gui.controller;

import com.hh.gui.ai.VkCommentModerationService;
import com.hh.gui.client.VkReaderClient;
import com.hh.gui.config.RuntimeConfig;
import com.hh.gui.model.User;
import com.hh.gui.model.VkCommentFinding;
import com.hh.gui.repository.VkCommentFindingRepository;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

/** Hand-written fakes, no Mockito, no Spring context — same style as CommentRadarControllerTest. */
class VkCommentModerationControllerTest {

    private static User admin() {
        User u = new User();
        u.setId(1L);
        u.setRole("admin");
        return u;
    }

    private static User regular() {
        User u = new User();
        u.setId(2L);
        u.setRole("user");
        return u;
    }

    private static VkCommentFinding finding(long id, String status) {
        VkCommentFinding f = new VkCommentFinding();
        f.setId(id);
        f.setCommentId(500 + id);
        f.setPostId("wall-1_100");
        f.setPostLink("https://vk.com/wall-1_100");
        f.setCommentLink("https://vk.com/wall-1_100?reply=" + (500 + id));
        f.setAuthorId(42);
        f.setAuthorLink("https://vk.com/id42");
        f.setText("Казино! Заходи!");
        f.setVerdict(VkCommentFinding.VERDICT_SPAM);
        f.setConfidence(0.95);
        f.setReason("реклама казино");
        f.setStatus(status);
        return f;
    }

    private static class FakeRepo extends VkCommentFindingRepository {
        List<VkCommentFinding> findings = new ArrayList<>();
        String lastFindByStatusArg;
        int pendingCalls = 0;
        int allCalls = 0;
        Long lastUpdateId;
        String lastUpdateStatus;
        int updateReturnValue = 1;

        FakeRepo() { super(null); }

        @Override
        public List<VkCommentFinding> findPending(int limit) {
            pendingCalls++;
            return findings;
        }

        @Override
        public List<VkCommentFinding> findAll(int limit) {
            allCalls++;
            return findings;
        }

        @Override
        public List<VkCommentFinding> findByStatus(String status, int limit) {
            lastFindByStatusArg = status;
            return findings;
        }

        @Override
        public int updateStatus(long id, String status) {
            lastUpdateId = id;
            lastUpdateStatus = status;
            return updateReturnValue;
        }
    }

    private static class FakeService extends VkCommentModerationService {
        int scanCalls = 0;
        int scanResult = 0;
        boolean throwOnScan = false;
        int actionCalls = 0;
        Long lastActionId;
        boolean actionOk = true;
        FakeService() { super(new VkReaderClient(), null, null, new RuntimeConfig(), new com.hh.gui.client.VkModeratorClient(), ""); }
        @Override
        public int scanAll() {
            scanCalls++;
            if (throwOnScan) throw new RuntimeException("boom");
            return scanResult;
        }
        @Override
        public com.hh.gui.client.VkModeratorClient.ActionResult executeAction(long findingId) {
            actionCalls++;
            lastActionId = findingId;
            return new com.hh.gui.client.VkModeratorClient.ActionResult(actionOk,
                actionOk ? "banned_and_deleted" : "ban_menu_item", actionOk ? null : "пункт не найден", null);
        }
    }

    private FakeRepo repo;
    private FakeService service;
    private VkCommentModerationController controller;

    private void init() {
        repo = new FakeRepo();
        service = new FakeService();
        controller = new VkCommentModerationController(repo, service);
    }

    @Test
    void findings_nonAdmin_returns403() {
        init();
        var response = controller.findings("new", 50, regular());
        assertEquals(403, response.getStatusCode().value());
    }

    @Test
    void findings_statusNew_usesPendingQueue() {
        init();
        repo.findings = List.of(finding(1, "new"));

        var response = controller.findings("new", 50, admin());

        assertEquals(200, response.getStatusCode().value());
        assertEquals(1, repo.pendingCalls);
        @SuppressWarnings("unchecked")
        Map<String, Object> body = (Map<String, Object>) response.getBody();
        @SuppressWarnings("unchecked")
        List<VkCommentFinding> found = (List<VkCommentFinding>) body.get("findings");
        assertEquals(1, found.size());
    }

    @Test
    void findings_statusAll_usesFindAll() {
        init();
        controller.findings("all", 50, admin());
        assertEquals(1, repo.allCalls);
    }

    @Test
    void findings_otherStatus_passesThroughToFindByStatus() {
        init();
        controller.findings("confirmed_spam", 50, admin());
        assertEquals("confirmed_spam", repo.lastFindByStatusArg);
    }

    @Test
    void updateStatus_nonAdmin_returns403WithoutTouchingRepo() {
        init();
        var response = controller.updateStatus(1, Map.of("status", "confirmed_spam"), regular());
        assertEquals(403, response.getStatusCode().value());
        assertNull(repo.lastUpdateId);
    }

    @Test
    void updateStatus_confirmedSpam_updatesRepo() {
        init();
        var response = controller.updateStatus(5, Map.of("status", "confirmed_spam"), admin());
        assertEquals(200, response.getStatusCode().value());
        assertEquals(5L, repo.lastUpdateId);
        assertEquals("confirmed_spam", repo.lastUpdateStatus);
    }

    @Test
    void updateStatus_notSpam_updatesRepo() {
        init();
        controller.updateStatus(5, Map.of("status", "not_spam"), admin());
        assertEquals("not_spam", repo.lastUpdateStatus);
    }

    @Test
    void updateStatus_invalidStatus_returns400WithoutTouchingRepo() {
        init();
        var response = controller.updateStatus(5, Map.of("status", "deleted"), admin());
        assertEquals(400, response.getStatusCode().value());
        assertNull(repo.lastUpdateId);
    }

    @Test
    void updateStatus_missingStatus_returns400() {
        init();
        var response = controller.updateStatus(5, Map.of(), admin());
        assertEquals(400, response.getStatusCode().value());
    }

    @Test
    void updateStatus_findingNotFound_returns404() {
        init();
        repo.updateReturnValue = 0;
        var response = controller.updateStatus(999, Map.of("status", "not_spam"), admin());
        assertEquals(404, response.getStatusCode().value());
    }

    @Test
    void scanNow_nonAdmin_returns403WithoutScanning() {
        init();
        var response = controller.scanNow(regular());
        assertEquals(403, response.getStatusCode().value());
        assertEquals(0, service.scanCalls);
    }

    @Test
    void scanNow_admin_triggersScanAndReturnsSavedCount() {
        init();
        service.scanResult = 3;

        var response = controller.scanNow(admin());

        assertEquals(200, response.getStatusCode().value());
        assertEquals(1, service.scanCalls);
        @SuppressWarnings("unchecked")
        Map<String, Object> body = (Map<String, Object>) response.getBody();
        assertEquals(3, body.get("saved"));
    }

    @Test
    void scanNow_serviceThrows_returns500WithoutPropagating() {
        init();
        service.throwOnScan = true;

        var response = assertDoesNotThrow(() -> controller.scanNow(admin()));

        assertEquals(500, response.getStatusCode().value());
    }

    @Test
    void action_nonAdmin_returns403WithoutExecuting() {
        init();
        var response = controller.action(1, regular());
        assertEquals(403, response.getStatusCode().value());
        assertEquals(0, service.actionCalls);
    }

    @Test
    void action_admin_executesAndReturnsResult() {
        init();
        var response = controller.action(5, admin());
        assertEquals(200, response.getStatusCode().value());
        assertEquals(1, service.actionCalls);
        assertEquals(5L, service.lastActionId);
        @SuppressWarnings("unchecked")
        Map<String, Object> body = (Map<String, Object>) response.getBody();
        assertEquals(true, body.get("ok"));
    }

    @Test
    void action_failedSidecar_returnsOkFalseWithError() {
        init();
        service.actionOk = false;
        var response = controller.action(5, admin());
        assertEquals(200, response.getStatusCode().value());
        @SuppressWarnings("unchecked")
        Map<String, Object> body = (Map<String, Object>) response.getBody();
        assertEquals(false, body.get("ok"));
        assertEquals("пункт не найден", body.get("error"));
    }
}