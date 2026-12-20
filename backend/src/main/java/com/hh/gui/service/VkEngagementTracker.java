package com.hh.gui.service;

import com.hh.gui.repository.VacancyRepository;
import com.hh.gui.repository.VkArticleRepository;
import com.hh.gui.util.HttpUtil;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.MultiGauge;
import io.micrometer.core.instrument.Tags;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URI;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Вовлечённость сообщества VK для Grafana (24.09.2026): участники и реакции на посты.
 *
 * До этого о VK было известно только, сколько постов отправлено, — дошли ли они до людей,
 * видно не было. Главный вопрос, на который отвечают эти метрики: что заходит лучше —
 * одиночная вакансия с карточкой, подборка, статья или опрос (VkPublishQueue решает, чем
 * выпускать очередь, и без обратной связи это решение вслепую).
 *
 * Метрики:
 * <ul>
 *   <li>vk_community_members — участников сообщества (групповой токен, groups.getById);</li>
 *   <li>vk_posts_recent{type} — постов за 7 дней по типу: vacancy, digest, article, poll, other;</li>
 *   <li>vk_posts_engagement{type,metric} — сумма views/likes/comments/reposts этих постов.</li>
 * </ul>
 * Стену групповой токен читать не может (error 27), поэтому wall.get — пользовательским
 * токеном VK ID. Раз в 2 часа — два вызова API, ~720 в месяц при лимите 10 тыс.
 */
@Component
public class VkEngagementTracker {

    private static final Logger log = LoggerFactory.getLogger(VkEngagementTracker.class);
    static final Duration WINDOW = Duration.ofDays(7);
    private static final List<String> METRICS = List.of("views", "likes", "comments", "reposts");

    @Value("${app.vk.api-base-url:https://api.vk.com}")
    private String apiBaseUrl;
    @Value("${app.vk.access-token:}")
    private String groupToken;
    @Value("${app.vk.group-id:}")
    private String groupId;
    @Value("${app.vk.api-version:5.199}")
    private String apiVersion;

    @Autowired(required = false)
    private VkIdTokenService vkIdTokens;

    private final VacancyRepository vacancyRepo;
    private final VkArticleRepository articleRepo;
    private final AtomicInteger members = new AtomicInteger(-1);
    private final MeterRegistry registry;
    /**
     * Гауга участников регистрируется после первого ответа VK: до него значения нет, а NaN
     * после каждого рестарта портил delta() за неделю на дашборде (28.09.2026).
     */
    private volatile boolean membersRegistered;
    private final MultiGauge posts;
    private final MultiGauge engagement;
    private final tools.jackson.databind.ObjectMapper mapper = new tools.jackson.databind.ObjectMapper();

    public VkEngagementTracker(VacancyRepository vacancyRepo, VkArticleRepository articleRepo, MeterRegistry registry) {
        this.vacancyRepo = vacancyRepo;
        this.articleRepo = articleRepo;
        this.registry = registry;
        this.posts = MultiGauge.builder("vk_posts_recent").tag("application", "hh-gui")
            .description("Постов сообщества VK за 7 дней по типу").register(registry);
        this.engagement = MultiGauge.builder("vk_posts_engagement").tag("application", "hh-gui")
            .description("Просмотры/лайки/комментарии/репосты постов VK за 7 дней по типу").register(registry);
    }

    @Scheduled(initialDelayString = "PT3M", fixedDelayString = "PT2H")
    public void refresh() {
        if (groupId == null || groupId.isBlank()) return;
        refreshMembers();
        refreshPosts();
    }

    private void refreshMembers() {
        if (groupToken == null || groupToken.isBlank()) return;
        try {
            Map<?, ?> resp = call("groups.getById", Map.of("group_id", groupId, "fields", "members_count"), groupToken);
            Object r = resp.get("response");
            Object groups = r instanceof Map<?, ?> m ? m.get("groups") : r;
            Map<?, ?> g = (Map<?, ?>) ((List<?>) groups).get(0);
            if (g.get("members_count") instanceof Number n) {
                members.set(n.intValue());
                registerMembersGauge();
            }
        } catch (Exception e) {
            log.warn("VK: число участников не получено: {}", e.getMessage());
        }
    }

    private void refreshPosts() {
        String userToken = vkIdTokens != null ? vkIdTokens.accessToken().orElse(null) : null;
        if (userToken == null) return;   // без пользовательского токена стену не прочитать
        try {
            pruneForeignCache();
            List<?> items = wallWindow(userToken);
            Map<String, Integer> sizes = vacancyRepo.vkPostSizes();
            Map<String, String> kinds = articleRepo.publishedPostKinds();
            long since = Instant.now().minus(WINDOW).getEpochSecond();

            Map<String, int[]> byType = new LinkedHashMap<>();   // [posts, views, likes, comments, reposts]
            for (String t : List.of("vacancy", "digest", "article", "poll", "other")) byType.put(t, new int[5]);
            commentBudget = COMMENT_AUDIT_LIMIT;
            budgetExhaustedLogged = false;
            for (Object raw : items) {
                if (!(raw instanceof Map<?, ?> post)) continue;
                if (!(post.get("date") instanceof Number date) || date.longValue() < since) continue;
                if (Integer.valueOf(1).equals(post.get("is_pinned"))) continue;   // закреп старше окна искажал бы суммы
                String type = typeOf(String.valueOf(post.get("id")), sizes, kinds);
                int[] acc = byType.get(type);
                acc[0]++;
                acc[1] += count(post, "views");
                acc[2] += count(post, "likes");
                acc[3] += foreignComments(post, userToken, count(post, "comments"));
                acc[4] += count(post, "reposts");
            }
            List<MultiGauge.Row<?>> postRows = new ArrayList<>();
            List<MultiGauge.Row<?>> engagementRows = new ArrayList<>();
            byType.forEach((type, acc) -> {
                postRows.add(MultiGauge.Row.of(Tags.of("type", type), acc[0]));
                for (int i = 0; i < METRICS.size(); i++) {
                    engagementRows.add(MultiGauge.Row.of(Tags.of("type", type, "metric", METRICS.get(i)), acc[i + 1]));
                }
            });
            posts.register(postRows, true);
            engagement.register(engagementRows, true);
        } catch (Exception e) {
            log.warn("VK: реакции на посты не получены: {}", e.getMessage());
        }
    }

    /**
     * Посты окна метрик.
     *
     * `wall.get` отдаёт не больше 100 постов за запрос, а за 7 дней их накапливается ~180
     * (26.09–19.12.2026: 2453 поста в ленте). С одним запросом метрики «за 7 дней» на самом
     * деле считались по ~4 последним дням — и это искало сравнение форматов постов между собой.
     * Страницы берутся, пока встречи с постами старше окна не было.
     */
    static final int WALL_PAGE = 100;
    static final int WALL_MAX_PAGES = 5;

    private List<Object> wallWindow(String userToken) throws Exception {
        long since = Instant.now().minus(WINDOW).getEpochSecond();
        List<Object> out = new ArrayList<>();
        for (int page = 0; page < WALL_MAX_PAGES; page++) {
            Map<?, ?> resp = call("wall.get", Map.of(
                "owner_id", "-" + groupId,
                "count", String.valueOf(WALL_PAGE),
                "offset", String.valueOf(page * WALL_PAGE)), userToken);
            Object r = resp.get("response");
            if (!(r instanceof Map<?, ?> m) || !(m.get("items") instanceof List<?> items) || items.isEmpty()) break;
            out.addAll(items);
            Object total = m.get("count");
            boolean olderThanWindow = items.stream().anyMatch(p ->
                !(p instanceof Map<?, ?> post) || !(post.get("date") instanceof Number d) || d.longValue() < since);
            if (olderThanWindow) break;
            if (!(total instanceof Number n) || out.size() >= n.intValue()) break;
        }
        return out;
    }

    /** Тип поста по нашим записям: сколько вакансий в нём и не статья ли это. */
    static String typeOf(String postId, Map<String, Integer> sizes, Map<String, String> kinds) {
        String kind = kinds.get(postId);
        if (kind != null) return "poll".equals(kind) ? "poll" : "article";
        Integer n = sizes.get(postId);
        if (n == null) return "other";
        return n > 1 ? "digest" : "vacancy";
    }

    private static int count(Map<?, ?> post, String field) {
        return post.get(field) instanceof Map<?, ?> m && m.get("count") instanceof Number n ? n.intValue() : 0;
    }

    /**
     * Комментариев под постом написано не нами — см. {@link #foreignComments}.
     *
     * Бюджет на прогон ({@link #COMMENT_AUDIT_LIMIT}) нужен, чтобы раз в 2 часа не гонять
     * wall.getComments по всем постам окна: посчитанное кэшируется, и за прогон проверяются
     * только новые посты.
     */
    static final int COMMENT_AUDIT_LIMIT = 40;
    private int commentBudget;
    private volatile boolean budgetExhaustedLogged;

    /**
     * Уже посчитанный состав комментариев: post_id → {чужих, когда посчитано}. Без кэша каждый
     * прогон тратил бюджет 40 запросов на одни и те же свежие посты, а остальное окно
     * считалось по счётчику стены, где лежит и наш «Откликнуться»: за сутки после деплоя #303
     * метрика показала 26 + 10 «комментариев» при нуле настоящих (проверено `wall.getComments`
     * постов 3140–3148 — под каждым ровно один наш комментарий).
     */
    private final java.util.concurrent.ConcurrentHashMap<String, long[]> foreignCache =
        new java.util.concurrent.ConcurrentHashMap<>();
    private static final long CACHE_TTL_MS = 10 * 24 * 3600_000L;

    /** Посты старше окна метрикам уже не нужны — кэш не должен расти бесконечно. */
    void pruneForeignCache() {
        long cutoff = System.currentTimeMillis() - CACHE_TTL_MS;
        foreignCache.values().removeIf(v -> v[1] < cutoff);
    }

    /** Сколько комментариев под постом написали не мы (свой «Откликнуться…» не считается). */
    private int foreignComments(Map<?, ?> post, String userToken, int declared) {
        if (declared == 0) return 0;
        String key = String.valueOf(post.get("id"));
        long[] cached = foreignCache.get(key);
        if (cached != null) return (int) cached[0];
        if (commentBudget <= 0) {
            if (!budgetExhaustedLogged) {
                budgetExhaustedLogged = true;
                log.info("VK: аудит комментариев остановлен на {} постах за прогон — остаток окна досчитаем в следующих",
                    COMMENT_AUDIT_LIMIT);
            }
            return declared;
        }
        commentBudget--;
        try {
            Map<?, ?> resp = call("wall.getComments", Map.of(
                "owner_id", "-" + groupId,
                "post_id", key,
                "count", "100",
                "sort", "desc",
                "need_likes", "0",
                "thread_items_count", "10"), userToken);
            Object r = resp.get("response");
            if (!(r instanceof Map<?, ?> m) || !(m.get("items") instanceof List<?> list)) return declared;
            int foreign = countForeign(list, -Long.parseLong(groupId));
            foreignCache.put(key, new long[]{foreign, System.currentTimeMillis()});
            return foreign;
        } catch (Exception e) {
            log.debug("VK: состав комментариев поста {} не получен ({}), берём счётчик стены", key, e.getMessage());
            return declared;
        }
    }

    /**
     * Комментариев написали не мы. Треды (`thread.items`) считаем тоже чужими — свои там
     * только «Откликнуться: …» от группы.
     */
    static int countForeign(List<?> comments, long groupOwnerId) {
        int foreign = 0;
        for (Object raw : comments) {
            if (!(raw instanceof Map<?, ?> c)) continue;
            if (c.get("from_id") instanceof Number from && from.longValue() != groupOwnerId) foreign++;
            if (c.get("thread") instanceof Map<?, ?> th && th.get("items") instanceof List<?> replies) {
                for (Object rr : replies) {
                    if (rr instanceof Map<?, ?> rc && rc.get("from_id") instanceof Number from
                        && from.longValue() != groupOwnerId) foreign++;
                }
            }
        }
        return foreign;
    }

    private Map<?, ?> call(String method, Map<String, String> params, String token) throws Exception {
        StringBuilder body = new StringBuilder();
        for (var e : params.entrySet()) {
            body.append(URLEncoder.encode(e.getKey(), StandardCharsets.UTF_8)).append('=')
                .append(URLEncoder.encode(e.getValue(), StandardCharsets.UTF_8)).append('&');
        }
        body.append("access_token=").append(URLEncoder.encode(token, StandardCharsets.UTF_8))
            .append("&v=").append(URLEncoder.encode(apiVersion, StandardCharsets.UTF_8));
        HttpURLConnection conn = (HttpURLConnection) URI.create(apiBaseUrl + "/method/" + method).toURL().openConnection();
        conn.setRequestMethod("POST");
        conn.setConnectTimeout(15000);
        conn.setReadTimeout(30000);
        conn.setDoOutput(true);
        conn.setRequestProperty("Content-Type", "application/x-www-form-urlencoded");
        try (OutputStream os = conn.getOutputStream()) {
            os.write(body.toString().getBytes(StandardCharsets.UTF_8));
        }
        int code = conn.getResponseCode();
        String resp = HttpUtil.readBody(conn, code);
        Map<?, ?> parsed = mapper.readValue(resp, Map.class);
        if (code != 200 || parsed.containsKey("error")) {
            throw new IllegalStateException(method + ": " + (parsed.containsKey("error") ? parsed.get("error") : "HTTP " + code));
        }
        return parsed;
    }

    private synchronized void registerMembersGauge() {
        if (membersRegistered) return;
        Gauge.builder("vk_community_members", members, AtomicInteger::get)
            .tag("application", "hh-gui").description("Участников сообщества VK").register(registry);
        membersRegistered = true;
    }
}
