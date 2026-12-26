package com.hh.gui.client;

import tools.jackson.databind.ObjectMapper;
import com.hh.gui.util.HttpUtil;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.net.HttpURLConnection;
import java.net.URL;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * Read-only counterpart of VkNotifier — fetches wall posts from OTHER public VK
 * communities (see CommentRadarService) using a PERSONAL user access token, never the
 * group posting token configured for VkNotifier. The two must never be conflated: the
 * group token can't call wall.get at all, even on its own wall (verified live —
 * "Group authorization failed", error_code 27), so reading anyone else's wall needs a
 * real user token with read rights.
 */
@Component
public class VkReaderClient {

    private static final Logger log = LoggerFactory.getLogger(VkReaderClient.class);

    @Value("${app.vk.api-base-url:https://api.vk.com}")
    private String apiBaseUrl;

    @Value("${app.vk.user-read-token:}")
    private String userReadToken;
    /** Живой пользовательский токен VK ID имеет приоритет над статическим; null в тестах. */
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private com.hh.gui.service.VkIdTokenService vkIdTokens;

    @Value("${app.vk.api-version:5.199}")
    private String apiVersion;

    private final ObjectMapper mapper = new ObjectMapper();

    /** @param postId  "wall<owner_id>_<id>" — VK's own object-id format, also used as
     *                 the unique key in comment_radar_findings.
     *  @param link    https://vk.com/<postId>, ready to open directly. */
    public record VkPost(String postId, String text, long date, String link) {}

    /** A comment (or a threaded reply) under a post. fromId <= 0 means the community
     *  itself posted it — moderation skips those. */
    public record VkComment(long id, long fromId, String text, long date, long postId) {}

    private String readToken() {
        if (vkIdTokens != null) {
            var live = vkIdTokens.accessToken();
            if (live.isPresent()) return live.get();
        }
        return userReadToken == null || userReadToken.isEmpty() ? null : userReadToken;
    }

    /** error 5 «access_token was given to another ip address» — токен привязан к IP выдачи, лечится refresh'ем. */
    private static boolean isTokenIpError(Map<String, Object> json) {
        if (!(json.get("error") instanceof Map<?, ?> err)) return false;
        return err.get("error_code") instanceof Number n && n.intValue() == 5
            && String.valueOf(err.get("error_msg")).contains("another ip");
    }

    /**
     * Fetches up to {@code count} most recent wall posts from a public community.
     * Empty list (never an exception) on missing config, a transport failure, or a VK
     * API error — a scan loop over several source communities shouldn't die because one
     * of them is unreachable or the token expired.
     */
    public List<VkPost> fetchWallPosts(String communityId, int count) {
        String token = readToken();
        if (token == null) {
            log.warn("VK personal read token не настроен (VK ID или app.vk.user-read-token) — радар не может читать паблики");
            return List.of();
        }
        try {
            String url = apiBaseUrl + "/method/wall.get?owner_id=" + URLEncoder.encode("-" + communityId, StandardCharsets.UTF_8)
                + "&count=" + count
                + "&access_token=" + URLEncoder.encode(token, StandardCharsets.UTF_8)
                + "&v=" + URLEncoder.encode(apiVersion, StandardCharsets.UTF_8);
            HttpURLConnection conn = (HttpURLConnection) new URL(url).openConnection();
            conn.setRequestMethod("GET");
            conn.setConnectTimeout(15000);
            conn.setReadTimeout(30000);

            int code = conn.getResponseCode();
            String body = HttpUtil.readBody(conn, code);
            if (code != 200) {
                log.error("Ошибка VK API {} при чтении сообщества {}: {}", code, communityId, body);
                return List.of();
            }

            @SuppressWarnings("unchecked")
            Map<String, Object> json = mapper.readValue(body, Map.class);
            if (json.containsKey("error")) {
                // Токен привязан к IP выдачи; при смене адреса лечится внеплановым refresh.
                if (isTokenIpError(json) && vkIdTokens != null && vkIdTokens.refreshExternalNow()) {
                    return fetchWallPosts(communityId, count); // один повтор со свежим токеном
                }
                log.error("VK API вернул ошибку при чтении сообщества {}: {}", communityId, body);
                return List.of();
            }
            return parseItems(json, communityId);
        } catch (Exception e) {
            log.error("Не удалось прочитать стену VK-сообщества {}: {}", communityId, e.getMessage());
            return List.of();
        }
    }

    /**
     * Fetches up to {@code count} newest comments (plus threaded replies) under one post
     * of a community. Same best-effort contract as fetchWallPosts: empty list on missing
     * config, transport failure or VK API error — one unreachable post must not abort a
     * moderation scan. Uses the same personal read token: wall.getComments is unavailable
     * with group auth (error 27, verified live 08.12.2026).
     */
    public List<VkComment> fetchComments(String communityId, long postId, int count) {
        String token = readToken();
        if (token == null) {
            log.warn("VK personal read token не настроен — модерация комментариев не может читать стену");
            return List.of();
        }
        try {
            String url = apiBaseUrl + "/method/wall.getComments?owner_id=" + URLEncoder.encode("-" + communityId, StandardCharsets.UTF_8)
                + "&post_id=" + postId
                + "&count=" + count
                + "&sort=desc"
                + "&need_likes=0"
                + "&thread_items_count=5"
                + "&access_token=" + URLEncoder.encode(token, StandardCharsets.UTF_8)
                + "&v=" + URLEncoder.encode(apiVersion, StandardCharsets.UTF_8);
            HttpURLConnection conn = (HttpURLConnection) new URL(url).openConnection();
            conn.setRequestMethod("GET");
            conn.setConnectTimeout(15000);
            conn.setReadTimeout(30000);

            int code = conn.getResponseCode();
            String body = HttpUtil.readBody(conn, code);
            if (code != 200) {
                log.error("Ошибка VK API {} при чтении комментариев поста {}_{}: {}", code, communityId, postId, body);
                return List.of();
            }

            @SuppressWarnings("unchecked")
            Map<String, Object> json = mapper.readValue(body, Map.class);
            if (json.containsKey("error")) {
                if (isTokenIpError(json) && vkIdTokens != null && vkIdTokens.refreshExternalNow()) {
                    return fetchComments(communityId, postId, count); // один повтор со свежим токеном
                }
                log.error("VK API вернул ошибку при чтении комментариев поста {}_{}: {}", communityId, postId, body);
                return List.of();
            }
            return parseComments(json, postId);
        } catch (Exception e) {
            log.error("Не удалось прочитать комментарии поста {}_{}: {}", communityId, postId, e.getMessage());
            return List.of();
        }
    }

    @SuppressWarnings("unchecked")
    private List<VkComment> parseComments(Map<String, Object> json, long postId) {
        Object responseObj = json.get("response");
        if (!(responseObj instanceof Map)) return List.of();
        Object itemsObj = ((Map<String, Object>) responseObj).get("items");
        if (!(itemsObj instanceof List)) return List.of();

        List<VkComment> comments = new ArrayList<>();
        for (Object raw : (List<Object>) itemsObj) {
            if (!(raw instanceof Map<?, ?> item)) continue;
            addComment(comments, item, postId);
            // Ответы в ветках — спам там встречается не реже, чем под самим постом.
            if (item.get("thread") instanceof Map<?, ?> thread
                    && thread.get("items") instanceof List<?> replies) {
                for (Object reply : replies) {
                    if (reply instanceof Map<?, ?> replyItem) addComment(comments, replyItem, postId);
                }
            }
        }
        return comments;
    }

    private void addComment(List<VkComment> comments, Map<?, ?> item, long postId) {
        if (!(item.get("id") instanceof Number idVal)) return;
        long fromId = item.get("from_id") instanceof Number n ? n.longValue() : 0L;
        String text = item.get("text") instanceof String s ? s : "";
        long date = item.get("date") instanceof Number n ? n.longValue() : 0L;
        comments.add(new VkComment(idVal.longValue(), fromId, text, date, postId));
    }

    @SuppressWarnings("unchecked")
    private List<VkPost> parseItems(Map<String, Object> json, String communityId) {
        Object responseObj = json.get("response");
        if (!(responseObj instanceof Map)) return List.of();
        Object itemsObj = ((Map<String, Object>) responseObj).get("items");
        if (!(itemsObj instanceof List)) return List.of();

        List<VkPost> posts = new ArrayList<>();
        for (Object raw : (List<Object>) itemsObj) {
            if (!(raw instanceof Map<?, ?> item)) continue;
            Object idVal = item.get("id");
            Object ownerVal = item.get("owner_id");
            if (!(idVal instanceof Number) || !(ownerVal instanceof Number)) {
                log.warn("Пост без id/owner_id в сообществе {}, пропускаем: {}", communityId, item);
                continue;
            }
            long id = ((Number) idVal).longValue();
            long ownerId = ((Number) ownerVal).longValue();
            String text = item.get("text") instanceof String s ? s : "";
            long date = item.get("date") instanceof Number n ? n.longValue() : 0L;
            String postId = "wall" + ownerId + "_" + id;
            posts.add(new VkPost(postId, text, date, "https://vk.com/" + postId));
        }
        return posts;
    }
}
