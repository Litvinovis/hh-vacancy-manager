package com.hh.gui.controller;

import com.hh.gui.ai.VkCommentModerationService;
import com.hh.gui.model.User;
import com.hh.gui.model.VkCommentFinding;
import com.hh.gui.repository.VkCommentFindingRepository;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Admin-only surface for VK comment spam moderation findings — see VkCommentModerationService.
 * Dry-run phase: endpoints only read findings and record the admin's manual verdict;
 * nothing is deleted or banned on VK. Same per-method isAdmin() style as CommentRadarController.
 */
@RestController
@RequestMapping("/api/vk-comments")
public class VkCommentModerationController {

    private static final Logger log = LoggerFactory.getLogger(VkCommentModerationController.class);

    private final VkCommentFindingRepository repo;
    private final VkCommentModerationService service;

    public VkCommentModerationController(VkCommentFindingRepository repo, VkCommentModerationService service) {
        this.repo = repo;
        this.service = service;
    }

    /** GET /api/vk-comments/findings?status=new&limit=50 — status=new shows the pending
     *  queue (spam/unknown verdicts only), 'all' shows everything including ham. */
    @GetMapping("/findings")
    public ResponseEntity<?> findings(@RequestParam(defaultValue = "new") String status,
                                       @RequestParam(defaultValue = "50") int limit,
                                       @RequestAttribute("currentUser") User currentUser) {
        if (!currentUser.isAdmin()) return forbidden();
        List<VkCommentFinding> findings = switch (status) {
            case "new" -> repo.findPending(limit);
            case "all" -> repo.findAll(limit);
            default -> repo.findByStatus(status, limit);
        };
        Map<String, Object> response = new LinkedHashMap<>();
        response.put("findings", findings);
        return ResponseEntity.ok(response);
    }

    /** POST /api/vk-comments/{id}/status  body: {status: "confirmed_spam"|"not_spam"} —
     *  the admin's manual decision on a finding; no VK-side action in the dry-run phase. */
    @PostMapping("/{id}/status")
    public ResponseEntity<?> updateStatus(@PathVariable long id, @RequestBody Map<String, Object> body,
                                           @RequestAttribute("currentUser") User currentUser) {
        if (!currentUser.isAdmin()) return forbidden();
        Object statusVal = body.get("status");
        if (!(statusVal instanceof String status)
                || !(VkCommentFinding.STATUS_CONFIRMED_SPAM.equals(status) || VkCommentFinding.STATUS_NOT_SPAM.equals(status))) {
            return ResponseEntity.badRequest().body(Map.of("error", "status должен быть 'confirmed_spam' или 'not_spam'"));
        }
        int updated = repo.updateStatus(id, status);
        if (updated == 0) return ResponseEntity.status(404).body(Map.of("error", "Находка не найдена"));
        return ResponseEntity.ok(Map.of("status", "ok"));
    }

    /** POST /api/vk-comments/scan-now — manual trigger, same reasoning as radar's scan-now. */
    @PostMapping("/scan-now")
    public ResponseEntity<?> scanNow(@RequestAttribute("currentUser") User currentUser) {
        if (!currentUser.isAdmin()) return forbidden();
        try {
            int saved = service.scanAll();
            return ResponseEntity.ok(Map.of("status", "ok", "saved", saved));
        } catch (Exception e) {
            log.error("Ручной скан модерации комментариев VK завершился ошибкой: {}", e.getMessage(), e);
            return ResponseEntity.internalServerError().body(Map.of("error", e.getMessage()));
        }
    }

    /** POST /api/vk-comments/{id}/action — ручное GUI-действие (удалить + бан 7 дней).
     *  Доступно независимо от dry-run: это явное решение админа по конкретной находке. */
    @PostMapping("/{id}/action")
    public ResponseEntity<?> action(@PathVariable long id, @RequestAttribute("currentUser") User currentUser) {
        if (!currentUser.isAdmin()) return forbidden();
        try {
            var result = service.executeAction(id);
            Map<String, Object> body = new LinkedHashMap<>();
            body.put("ok", result.ok());
            body.put("step", result.step());
            if (result.error() != null) body.put("error", result.error());
            return ResponseEntity.ok(body);
        } catch (Exception e) {
            log.error("GUI-действие по находке {} завершилось ошибкой: {}", id, e.getMessage(), e);
            return ResponseEntity.internalServerError().body(Map.of("error", e.getMessage()));
        }
    }

    private ResponseEntity<?> forbidden() {
        return ResponseEntity.status(403).body(Map.of("error", "Требуются права администратора"));
    }
}