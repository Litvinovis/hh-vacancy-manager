package com.hh.gui.service;

import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.slf4j.LoggerFactory;
import org.springframework.test.util.ReflectionTestUtils;

import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.atomic.AtomicReference;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Real local HttpServer, not a mock — same reasoning as TelegramNotifierTest: this
 * class's whole job is talking HTTP to the VK API, so what's worth verifying is the
 * actual request it sends and how it tells a VK-level error apart from success, both of
 * which arrive as HTTP 200 (see VkNotifier.hasError).
 */
class VkNotifierTest {

    private HttpServer server;
    private int port;
    private VkNotifier notifier;
    private final AtomicReference<String> lastRequestBody = new AtomicReference<>();
    private final AtomicReference<String> lastUploadServerBody = new AtomicReference<>();
    private final java.util.concurrent.atomic.AtomicInteger uploads = new java.util.concurrent.atomic.AtomicInteger();
    private final AtomicReference<String> lastSaveWallPhotoBody = new AtomicReference<>();
    /** Сколько первых загрузок PNG сервер VK «примет», но вернёт пустое photo. */
    private volatile int emptyPhotoUploads;
    private boolean disconnectFirstUploadServer;
    private int[] uploadHttpStatuses = {};
    private final java.util.List<Long> sleeps = new java.util.ArrayList<>();
    private final java.util.concurrent.atomic.AtomicInteger uploadServerRequests = new java.util.concurrent.atomic.AtomicInteger();
    private final AtomicReference<String> lastPollsCreateBody = new AtomicReference<>();
    @TempDir Path dir;

    @BeforeEach
    void setUp() throws Exception {
        server = HttpServer.create(new InetSocketAddress(0), 0);
        port = server.getAddress().getPort();
        server.createContext("/method/wall.post", ex -> {
            lastRequestBody.set(new String(ex.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
            String requestBody = lastRequestBody.get();
            if (requestBody.contains("access_token=SERVERERRORTOKEN")) {
                ex.sendResponseHeaders(500, -1);
                ex.close();
                return;
            }
            byte[] body;
            if (requestBody.contains("access_token=BADTOKEN")) {
                body = "{\"error\":{\"error_code\":5,\"error_msg\":\"User authorization failed\"}}".getBytes(StandardCharsets.UTF_8);
            } else if (requestBody.contains("access_token=NOWALLACCESS")) {
                body = "{\"error\":{\"error_code\":15,\"error_msg\":\"Access denied\"}}".getBytes(StandardCharsets.UTF_8);
            } else {
                body = "{\"response\":{\"post_id\":123}}".getBytes(StandardCharsets.UTF_8);
            }
            ex.sendResponseHeaders(200, body.length);
            ex.getResponseBody().write(body);
            ex.close();
        });
        server.createContext("/method/photos.getWallUploadServer", ex -> {
            lastUploadServerBody.set(new String(ex.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
            int attempt = uploadServerRequests.incrementAndGet();
            String uploadPath = disconnectFirstUploadServer && attempt == 1 ? "/disconnect" : "/upload";
            byte[] body = ("{\"response\":{\"upload_url\":\"http://127.0.0.1:" + port + uploadPath + "\"}}")
                .getBytes(StandardCharsets.UTF_8);
            ex.sendResponseHeaders(200, body.length);
            ex.getResponseBody().write(body);
            ex.close();
        });
        server.createContext("/disconnect", ex -> {
            ex.getRequestBody().readAllBytes();
            ex.close();
        });
        server.createContext("/upload", ex -> {
            ex.getRequestBody().readAllBytes();
            int attempt = uploads.incrementAndGet();
            if (attempt <= uploadHttpStatuses.length && uploadHttpStatuses[attempt - 1] != 200) {
                ex.sendResponseHeaders(uploadHttpStatuses[attempt - 1], -1);
                ex.close();
                return;
            }
            boolean empty = attempt <= emptyPhotoUploads;
            byte[] body = ("{\"server\":906618,\"photo\":" + (empty ? "\"\"" : "\"[{\\\"photo\\\":\\\"abc\\\"}]\"")
                + ",\"hash\":\"h\"}").getBytes(StandardCharsets.UTF_8);
            ex.sendResponseHeaders(200, body.length);
            ex.getResponseBody().write(body);
            ex.close();
        });
        server.createContext("/method/photos.saveWallPhoto", ex -> {
            lastSaveWallPhotoBody.set(new String(ex.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
            byte[] body = "{\"response\":[{\"owner_id\":-123456789,\"id\":42}]}".getBytes(StandardCharsets.UTF_8);
            ex.sendResponseHeaders(200, body.length);
            ex.getResponseBody().write(body);
            ex.close();
        });
        server.createContext("/method/polls.create", ex -> {
            lastPollsCreateBody.set(new String(ex.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
            byte[] body = (lastPollsCreateBody.get().contains("access_token=GOODTOKEN")
                ? "{\"error\":{\"error_code\":27,\"error_msg\":\"Group authorization failed\"}}"
                : "{\"response\":{\"id\":77,\"owner_id\":-123456789}}").getBytes(StandardCharsets.UTF_8);
            ex.sendResponseHeaders(200, body.length);
            ex.getResponseBody().write(body);
            ex.close();
        });
        server.createContext("/method/wall.createComment", ex -> {
            ex.getRequestBody().readAllBytes();
            byte[] body = """
                {"error":{"error_code":40,"request_params":[{"key":"message","value":"comment-marker"}]}}
                """.getBytes(StandardCharsets.UTF_8);
            ex.sendResponseHeaders(200, body.length);
            ex.getResponseBody().write(body);
            ex.close();
        });
        server.start();

        notifier = new VkNotifier();
        ReflectionTestUtils.setField(notifier, "apiBaseUrl", "http://127.0.0.1:" + port);
        ReflectionTestUtils.setField(notifier, "accessToken", "GOODTOKEN");
        ReflectionTestUtils.setField(notifier, "groupId", "123456789");
        ReflectionTestUtils.setField(notifier, "apiVersion", "5.199");
        notifier.setSleeper(ms -> sleeps.add(ms));
    }

    @AfterEach
    void tearDown() {
        if (server != null) server.stop(0);
    }

    @Test
    void comment_rejected_logsCodeWithoutEchoedRequestParameters() {
        Logger logger = (Logger) LoggerFactory.getLogger(VkNotifier.class);
        ListAppender<ILoggingEvent> captured = new ListAppender<>();
        captured.start();
        logger.addAppender(captured);

        try {
            assertFalse(notifier.comment(123L, "comment-marker"));

            assertEquals(1, captured.list.size());
            String message = captured.list.getFirst().getFormattedMessage();
            assertTrue(message.contains("wall.createComment"));
            assertTrue(message.contains("код 40"));
            assertFalse(message.contains("comment-marker"));
            assertFalse(message.contains("request_params"));
        } finally {
            logger.detachAppender(captured);
            captured.stop();
        }
    }

    @Test
    void post_success_returnsTrue() {
        assertTrue(notifier.post("hello"));
    }

    @Test
    void post_negatesGroupIdForOwnerIdAndPostsAsCommunity() {
        notifier.post("hello");

        assertTrue(lastRequestBody.get().contains("owner_id=-123456789"),
            "wall.post's owner_id must be the NEGATED community id, not the raw configured one");
        assertTrue(lastRequestBody.get().contains("from_group=1"),
            "must post as the community itself, not whichever admin owns the token");
    }

    @Test
    void post_urlEncodesCyrillicMessage() {
        notifier.post("привет мир");

        assertFalse(lastRequestBody.get().contains("привет"), "кириллица должна быть URL-encoded, не сырой");
    }

    @Test
    void post_vkApiErrorObjectInHttp200Body_returnsFalse() {
        ReflectionTestUtils.setField(notifier, "accessToken", "NOWALLACCESS");

        assertFalse(notifier.post("hello"), "VK отвечает 200 даже на ошибку API — тело нужно парсить в любом случае");
    }

    @Test
    void post_badToken_returnsFalse() {
        ReflectionTestUtils.setField(notifier, "accessToken", "BADTOKEN");

        assertFalse(notifier.post("hello"));
    }

    @Test
    void post_httpErrorStatus_returnsFalse() {
        // A different failure shape than the JSON-error-object case above — a real
        // HTTP-level failure (5xx), no VK-shaped body to parse at all.
        ReflectionTestUtils.setField(notifier, "accessToken", "SERVERERRORTOKEN");

        assertFalse(notifier.post("hello"));
    }

    @Test
    void post_missingAccessToken_returnsFalseWithoutRequest() {
        ReflectionTestUtils.setField(notifier, "accessToken", "");

        assertFalse(notifier.post("hello"));
        assertNull(lastRequestBody.get(), "без токена запрос вообще не должен уйти");
    }

    @Test
    void post_missingGroupId_returnsFalseWithoutRequest() {
        ReflectionTestUtils.setField(notifier, "groupId", "");

        assertFalse(notifier.post("hello"));
        assertNull(lastRequestBody.get(), "без group id запрос вообще не должен уйти");
    }

    // ── пользовательский токен для картинок ──

    private VkIdTokenService vkIdWithToken(String accessToken) throws Exception {
        Path f = dir.resolve("vk-id-token.json");
        Files.writeString(f, new tools.jackson.databind.ObjectMapper().writeValueAsString(Map.of(
            "access_token", accessToken, "refresh_token", "RT", "device_id", "DEV", "state", "st",
            "expires_at", Clock.systemUTC().instant().getEpochSecond() + 3600, "user_id", 1, "scope", "wall photos")));
        return new VkIdTokenService("1", f, "http://127.0.0.1:" + port + "/oauth2/auth", Clock.systemUTC(), null, null);
    }

    @Test
    void uploadWallPhoto_prefersLiveVkIdTokenOverStaticOne() throws Exception {
        ReflectionTestUtils.setField(notifier, "photoUploadToken", "STATIC_USER_TOKEN");
        notifier.setVkIdTokens(vkIdWithToken("VKID_LIVE_TOKEN"));

        notifier.uploadWallPhoto(new byte[]{1, 2, 3}, "card.png");

        assertNotNull(lastUploadServerBody.get(), "photos.getWallUploadServer должен быть вызван");
        assertTrue(lastUploadServerBody.get().contains("access_token=VKID_LIVE_TOKEN"), lastUploadServerBody.get());
        assertTrue(lastUploadServerBody.get().contains("group_id=123456789"), lastUploadServerBody.get());
    }

    @Test
    void uploadWallPhoto_fallsBackToStaticTokenWhenVkIdHasNothing() throws Exception {
        ReflectionTestUtils.setField(notifier, "photoUploadToken", "STATIC_USER_TOKEN");
        notifier.setVkIdTokens(new VkIdTokenService("1", dir.resolve("absent.json"),
            "http://127.0.0.1:" + port + "/oauth2/auth", Clock.systemUTC(), null, null));

        notifier.uploadWallPhoto(new byte[]{1}, "card.png");

        assertTrue(lastUploadServerBody.get().contains("access_token=STATIC_USER_TOKEN"), lastUploadServerBody.get());
    }

    @Test
    void uploadWallPhoto_noUserTokenAtAll_returnsNullWithoutCallingVk() {
        assertNull(notifier.uploadWallPhoto(new byte[]{1}, "card.png"));
        assertNull(lastUploadServerBody.get(), "без пользовательского токена в VK ходить незачем");
    }

    @Test
    void uploadWallPhoto_happyPath_returnsAttachmentFromSaveWallPhoto() throws Exception {
        ReflectionTestUtils.setField(notifier, "photoUploadToken", "STATIC_USER_TOKEN");

        assertEquals("photo-123456789_42", notifier.uploadWallPhoto(new byte[]{1, 2, 3}, "card.png"));
        assertEquals(1, uploads.get());
        assertTrue(lastSaveWallPhotoBody.get().contains("server=906618"), lastSaveWallPhotoBody.get());
    }

    @Test
    void uploadWallPhoto_emptyPhotoFromUploadServer_isRetriedOnFreshUploadUrlAfterPause() throws Exception {
        // Живой случай 21–22.09.2026: upload_url отвечает 200 с photo="" — сбой узла загрузки
        // в этот момент, а не картинки. Мгновенный повтор на тот же узел не помогал.
        ReflectionTestUtils.setField(notifier, "photoUploadToken", "STATIC_USER_TOKEN");
        emptyPhotoUploads = 2;

        assertEquals("photo-123456789_42", notifier.uploadWallPhoto(new byte[]{1, 2, 3}, "card.png"));
        assertEquals(3, uploads.get(), "две пустые загрузки, третья — рабочая");
        assertEquals(3, uploadServerRequests.get(), "на каждую попытку — свежий upload_url");
        assertEquals(java.util.List.of(1500L, 3000L), sleeps, "пауза перед повтором растёт");
        assertFalse(lastSaveWallPhotoBody.get().contains("photo=&"), "в saveWallPhoto не должно уходить пустое photo");
    }

    @Test
    void uploadWallPhoto_happyPath_doesNotSleep() throws Exception {
        ReflectionTestUtils.setField(notifier, "photoUploadToken", "STATIC_USER_TOKEN");

        notifier.uploadWallPhoto(new byte[]{1, 2, 3}, "card.png");
        assertTrue(sleeps.isEmpty(), "без сбоя ждать нечего");
    }

    @Test
    void uploadWallPhoto_persistentlyEmptyPhoto_givesUpWithoutCallingSaveWallPhoto() throws Exception {
        ReflectionTestUtils.setField(notifier, "photoUploadToken", "STATIC_USER_TOKEN");
        emptyPhotoUploads = Integer.MAX_VALUE;

        assertNull(notifier.uploadWallPhoto(new byte[]{1, 2, 3}, "card.png"));
        assertEquals(4, uploads.get(), "четыре попытки — и хватит, пост уйдёт текстом");
        assertNull(lastSaveWallPhotoBody.get(), "с пустым photo в saveWallPhoto ходить бессмысленно");
    }

    @Test
    void uploadWallPhoto_transientHttpErrors_retryWithFreshUploadUrl() {
        ReflectionTestUtils.setField(notifier, "photoUploadToken", "STATIC_USER_TOKEN");
        uploadHttpStatuses = new int[]{405, 500, 429, 200};

        assertEquals("photo-123456789_42", notifier.uploadWallPhoto(new byte[]{1}, "card.png"));
        assertEquals(4, uploads.get());
        assertEquals(4, uploadServerRequests.get());
        assertEquals(java.util.List.of(1500L, 3000L, 6000L), sleeps);
        assertNotNull(lastSaveWallPhotoBody.get());
        assertNull(lastRequestBody.get(), "загрузка картинки не должна публиковать пост");
    }

    @Test
    void uploadWallPhoto_http404_isTransientNotFatal() {
        // Живой случай 16.12.2026: подряд «пустое photo → 500 → 404» на трёх разных узлах
        // за 5 с; 404 как фатальный обрывал ещё не использованные попытки с новым upload_url.
        ReflectionTestUtils.setField(notifier, "photoUploadToken", "STATIC_USER_TOKEN");
        uploadHttpStatuses = new int[]{404, 200};

        assertEquals("photo-123456789_42", notifier.uploadWallPhoto(new byte[]{1}, "card.png"));
        assertEquals(2, uploads.get(), "404 — сбой узла, следующая попытка на свежем url");
        assertEquals(java.util.List.of(1500L), sleeps);
        assertNotNull(lastSaveWallPhotoBody.get());
    }

    @Test
    void uploadWallPhoto_disconnectedUpload_retriesWithFreshUploadUrl() {
        ReflectionTestUtils.setField(notifier, "photoUploadToken", "STATIC_USER_TOKEN");
        disconnectFirstUploadServer = true;

        assertEquals("photo-123456789_42", notifier.uploadWallPhoto(new byte[]{1}, "card.png"));
        assertEquals(2, uploadServerRequests.get());
        assertEquals(1, uploads.get());
        assertEquals(java.util.List.of(1500L), sleeps);
        assertNull(lastRequestBody.get());
    }

    @Test
    void uploadWallPhoto_persistentHttpError_stopsAfterFourAttempts() {
        ReflectionTestUtils.setField(notifier, "photoUploadToken", "STATIC_USER_TOKEN");
        uploadHttpStatuses = new int[]{503, 503, 503, 503};

        assertNull(notifier.uploadWallPhoto(new byte[]{1}, "card.png"));
        assertEquals(4, uploads.get());
        assertEquals(4, uploadServerRequests.get());
        assertEquals(java.util.List.of(1500L, 3000L, 6000L), sleeps);
        assertNull(lastSaveWallPhotoBody.get());
    }

    @Test
    void uploadWallPhoto_permanentHttpError_doesNotRetry() {
        ReflectionTestUtils.setField(notifier, "photoUploadToken", "STATIC_USER_TOKEN");
        uploadHttpStatuses = new int[]{403};

        assertNull(notifier.uploadWallPhoto(new byte[]{1}, "card.png"));
        assertEquals(1, uploads.get());
        assertEquals(1, uploadServerRequests.get());
        assertTrue(sleeps.isEmpty());
        assertNull(lastSaveWallPhotoBody.get());
    }

    // ── опросы ──

    @Test
    void postPoll_createsPollWithUserTokenAndPostsItAsCommunity() {
        // Живой случай 26.09.2026: polls.create с групповым токеном — error 27.
        ReflectionTestUtils.setField(notifier, "photoUploadToken", "STATIC_USER_TOKEN");

        assertEquals(123L, notifier.postPoll("текст", "Вопрос?", java.util.List.of("да", "нет")));
        assertTrue(lastPollsCreateBody.get().contains("access_token=STATIC_USER_TOKEN"), lastPollsCreateBody.get());
        assertTrue(lastPollsCreateBody.get().contains("owner_id=-123456789"), lastPollsCreateBody.get());
        assertTrue(lastRequestBody.get().contains("access_token=GOODTOKEN"), "на стену ставит сообщество");
        assertTrue(lastRequestBody.get().contains("poll-123456789_77"), lastRequestBody.get());
    }

    @Test
    void postPoll_noUserToken_returnsNullWithoutCallingVk() {
        assertNull(notifier.postPoll("текст", "Вопрос?", java.util.List.of("да", "нет")));
        assertNull(lastPollsCreateBody.get(), "групповым токеном polls.create всё равно не работает");
        assertNull(lastRequestBody.get());
    }
}
