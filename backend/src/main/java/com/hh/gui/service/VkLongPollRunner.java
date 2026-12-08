package com.hh.gui.service;

import com.hh.gui.ai.VkCommentModerationService;
import com.hh.gui.client.VkReaderClient;
import com.hh.gui.config.RuntimeConfig;
import com.hh.gui.util.HttpUtil;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import tools.jackson.databind.ObjectMapper;

import jakarta.annotation.PreDestroy;
import java.net.HttpURLConnection;
import java.net.URL;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * Instant spam detection via the community's Bots Long Poll API (wall_reply_new events).
 * Enabled in the community settings 08.12.2026; uses the GROUP token (Long Poll is a
 * group-auth method, unlike wall reads). The scheduled 5-minute scan stays as a backstop
 * for events missed while the connection was down — dedup in VkCommentModerationService
 * makes the overlap harmless.
 *
 * Actions (delete/ban) are NOT here: VK write methods stay blocked for this app
 * (non-standalone user token, error 27 group token — re-verified 08.12.2026 after the
 * token permissions were widened); the action half goes through the GUI session later.
 */
@Component
public class VkLongPollRunner {

    private static final Logger log = LoggerFactory.getLogger(VkLongPollRunner.class);

    private static final int WAIT_SECONDS = 25;
    private static final long DISABLED_SLEEP_MS = 30_000;
    private static final long ERROR_SLEEP_MS = 15_000;
    private static final long NO_SERVER_SLEEP_MS = 60_000;

    private final RuntimeConfig runtimeConfig;
    private final VkCommentModerationService moderationService;
    private final String groupToken;
    private final String groupId;
    private final String apiBaseUrl;
    private final String apiVersion;
    private final ObjectMapper mapper = new ObjectMapper();

    private volatile boolean running = true;
    private Thread worker;

    public VkLongPollRunner(RuntimeConfig runtimeConfig, VkCommentModerationService moderationService,
                             @Value("${app.vk.access-token:}") String groupToken,
                             @Value("${app.vk.group-id:}") String groupId,
                             @Value("${app.vk.api-base-url:https://api.vk.com}") String apiBaseUrl,
                             @Value("${app.vk.api-version:5.199}") String apiVersion) {
        this.runtimeConfig = runtimeConfig;
        this.moderationService = moderationService;
        this.groupToken = groupToken;
        this.groupId = groupId;
        this.apiBaseUrl = apiBaseUrl;
        this.apiVersion = apiVersion;
    }

    @jakarta.annotation.PostConstruct
    void start() {
        worker = new Thread(this::loop, "vk-longpoll");
        worker.setDaemon(true);
        worker.start();
    }

    @PreDestroy
    void stop() {
        running = false;
        if (worker != null) worker.interrupt();
    }

    private void loop() {
        String server = null, key = null, ts = null;
        while (running) {
            try {
                if (!runtimeConfig.isVkCommentModerationEnabled() || groupToken.isBlank() || groupId.isBlank()) {
                    Thread.sleep(DISABLED_SLEEP_MS);
                    continue;
                }
                if (server == null) {
                    String[] info = getServer();
                    if (info == null) {
                        Thread.sleep(NO_SERVER_SLEEP_MS);
                        continue;
                    }
                    server = info[0]; key = info[1]; ts = info[2];
                }
                String body = check(server, key, ts);
                if (body == null) {
                    Thread.sleep(ERROR_SLEEP_MS);
                    continue;
                }
                @SuppressWarnings("unchecked")
                Map<String, Object> json = mapper.readValue(body, Map.class);
                if (json.get("failed") instanceof Number failed) {
                    int code = failed.intValue();
                    if (code == 1 && json.get("ts") instanceof String newTs) {
                        ts = newTs; // история устарела — продолжаем с новой точки
                    } else {
                        server = null; // key протух или информация потеряна — переподключение
                    }
                    continue;
                }
                if (json.get("ts") instanceof String newTs) ts = newTs;
                for (VkReaderClient.VkComment comment : extractComments(body)) {
                    try {
                        moderationService.processComment(comment.postId(), comment);
                    } catch (Exception e) {
                        log.error("Long Poll: не удалось обработать комментарий {}: {}", comment.id(), e.getMessage());
                    }
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return;
            } catch (Exception e) {
                log.error("Long Poll VK: ошибка цикла: {}", e.getMessage());
                server = null;
                try {
                    Thread.sleep(ERROR_SLEEP_MS);
                } catch (InterruptedException ie) {
                    Thread.currentThread().interrupt();
                    return;
                }
            }
        }
    }

    /** @return {server, key, ts} or null when Long Poll is unavailable/disabled. */
    private String[] getServer() {
        try {
            String url = apiBaseUrl + "/method/groups.getLongPollServer?group_id=" + URLEncoder.encode(groupId, StandardCharsets.UTF_8)
                + "&access_token=" + URLEncoder.encode(groupToken, StandardCharsets.UTF_8)
                + "&v=" + URLEncoder.encode(apiVersion, StandardCharsets.UTF_8);
            HttpURLConnection conn = (HttpURLConnection) new URL(url).openConnection();
            conn.setConnectTimeout(15000);
            conn.setReadTimeout(30000);
            int code = conn.getResponseCode();
            String body = HttpUtil.readBody(conn, code);
            @SuppressWarnings("unchecked")
            Map<String, Object> json = mapper.readValue(body, Map.class);
            if (!(json.get("response") instanceof Map<?, ?> resp)) {
                log.warn("Long Poll VK недоступен (getLongPollServer): {}", body.length() > 200 ? body.substring(0, 200) : body);
                return null;
            }
            return new String[]{(String) resp.get("server"), (String) resp.get("key"), String.valueOf(resp.get("ts"))};
        } catch (Exception e) {
            log.warn("Long Poll VK: не удалось получить сервер: {}", e.getMessage());
            return null;
        }
    }

    private String check(String server, String key, String ts) {
        try {
            String url = server + "?act=a_check&key=" + URLEncoder.encode(key, StandardCharsets.UTF_8)
                + "&ts=" + URLEncoder.encode(ts, StandardCharsets.UTF_8)
                + "&wait=" + WAIT_SECONDS;
            HttpURLConnection conn = (HttpURLConnection) new URL(url).openConnection();
            conn.setConnectTimeout(15000);
            conn.setReadTimeout((WAIT_SECONDS + 10) * 1000);
            int code = conn.getResponseCode();
            if (code != 200) return null;
            return HttpUtil.readBody(conn, code);
        } catch (Exception e) {
            log.warn("Long Poll VK: ошибка a_check: {}", e.getMessage());
            return null;
        }
    }

    /** wall_reply_new events → comments. Static and package-visible for unit tests;
     *  malformed events are skipped, never thrown — one bad event must not kill the loop. */
    static List<VkReaderClient.VkComment> extractComments(String body) {
        List<VkReaderClient.VkComment> comments = new ArrayList<>();
        try {
            @SuppressWarnings("unchecked")
            Map<String, Object> json = new ObjectMapper().readValue(body, Map.class);
            if (!(json.get("updates") instanceof List<?> updates)) return comments;
            for (Object raw : updates) {
                if (!(raw instanceof Map<?, ?> update)) continue;
                if (!"wall_reply_new".equals(update.get("type"))) continue;
                if (!(update.get("object") instanceof Map<?, ?> obj)) continue;
                if (!(obj.get("id") instanceof Number id)) continue;
                long fromId = obj.get("from_id") instanceof Number n ? n.longValue() : 0L;
                long postId = obj.get("post_id") instanceof Number n ? n.longValue() : 0L;
                String text = obj.get("text") instanceof String s ? s : "";
                long date = obj.get("date") instanceof Number n ? n.longValue() : 0L;
                comments.add(new VkReaderClient.VkComment(id.longValue(), fromId, text, date, postId));
            }
        } catch (Exception ignored) {
            // битый JSON не должен ронять поток событий
        }
        return comments;
    }
}