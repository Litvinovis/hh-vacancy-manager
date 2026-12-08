package com.hh.gui.client;

import com.hh.gui.util.HttpUtil;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import tools.jackson.databind.ObjectMapper;

import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.Map;

/**
 * HTTP client of the vk-moderator GUI sidecar (delete comment / temporary ban via the
 * saved admin browser session). VK write API methods are blocked for this app, so the
 * sidecar is the only action path — see vk-moderator/server.js for why.
 *
 * Never throws: a failed action returns ok=false with the step/error (and a DOM dump
 * when selectors missed) so the finding keeps its audit trail and a human can retry.
 */
@Component
public class VkModeratorClient {

    private static final Logger log = LoggerFactory.getLogger(VkModeratorClient.class);

    /** Браузер запускается на каждое действие — до 90 с плюс очередь sidecar'а. */
    private static final int READ_TIMEOUT_MS = 150000;

    @Value("${app.vk-moderator.url:http://127.0.0.1:8097}")
    private String baseUrl;

    private final ObjectMapper mapper = new ObjectMapper();

    public record ActionResult(boolean ok, String step, String error, String dom) {
        static ActionResult failure(String step, String error) {
            return new ActionResult(false, step, error, null);
        }
    }

    /** @param type delete_comment | ban_user | delete_and_ban */
    public ActionResult action(String type, String groupId, long postId, long commentId, long userId, int banDays) {
        try {
            String payload = mapper.writeValueAsString(Map.of(
                "type", type, "groupId", groupId, "postId", postId,
                "commentId", commentId, "userId", userId, "banDays", banDays));
            HttpURLConnection conn = (HttpURLConnection) new URL(baseUrl + "/action").openConnection();
            conn.setRequestMethod("POST");
            conn.setDoOutput(true);
            conn.setConnectTimeout(5000);
            conn.setReadTimeout(READ_TIMEOUT_MS);
            conn.setRequestProperty("Content-Type", "application/json; charset=utf-8");
            conn.getOutputStream().write(payload.getBytes(StandardCharsets.UTF_8));
            int code = conn.getResponseCode();
            String body = HttpUtil.readBody(conn, code);
            if (code != 200) {
                return ActionResult.failure("http_" + code, body.length() > 300 ? body.substring(0, 300) : body);
            }
            @SuppressWarnings("unchecked")
            Map<String, Object> json = mapper.readValue(body, Map.class);
            boolean ok = Boolean.TRUE.equals(json.get("ok"));
            String step = json.get("step") instanceof String s ? s : "";
            String error = json.get("error") instanceof String s ? s : null;
            String dom = json.get("dom") instanceof String s ? s : null;
            if (!ok) log.warn("vk-moderator: действие {} не выполнено (step={}): {}", type, step, error);
            return new ActionResult(ok, step, error, dom);
        } catch (Exception e) {
            log.error("vk-moderator недоступен: {}", e.getMessage());
            return ActionResult.failure("transport", e.getMessage());
        }
    }
}