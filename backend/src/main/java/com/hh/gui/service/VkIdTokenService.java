package com.hh.gui.service;

import com.hh.gui.util.HttpUtil;
import io.micrometer.core.instrument.MeterRegistry;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import tools.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.PosixFilePermissions;
import java.time.Clock;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.TimeUnit;

/**
 * Пользовательский токен VK через VK ID (OAuth 2.1). Ответ VK на вопрос «как получить
 * бессрочный токен» в 2026 году — никак: у новых приложений `offline` отключён
 * («invalid scope», проверено 20.09.2026), access-token живёт час, обновляется
 * refresh-токеном, а refresh-токен меняется при каждом обновлении (старая пара
 * инвалидируется). Поэтому пара хранится не в .env, а в файле, который сервис
 * перезаписывает сам.
 *
 * Первичную авторизацию (PKCE, согласие пользователя в браузере) делает
 * scripts/vk-id-auth.py — он же пишет первый token-файл. Дальше всё здесь:
 * {@link #accessToken()} отдаёт живой токен (обновив при необходимости), а
 * {@link #refreshIfDue()} раз в 20 минут держит пару свежей, чтобы отказ VK
 * всплыл в логе и в Telegram владельца сразу, а не в момент публикации.
 *
 * Второй режим — «обновляют снаружи»: VK ID для Mini App недоступен, а official
 * клиенты с offline заблокированы (20.09.2026), поэтому токен на 24 часа получает
 * scripts/vk-token-refresh.js через сохранённую браузерную сессию и пишет в тот же
 * файл с пустым refresh_token. Тогда сервис в VK не ходит, а просто перечитывает
 * файл, когда тот меняется, и предупреждает владельца, если свежего токена так и
 * не появилось.
 *
 * Если VK ID не настроен (нет client-id или файла), сервис молчит и возвращает
 * пусто — потребители (VkNotifier, VkReaderClient) тогда используют статические
 * токены из .env, как раньше.
 */
@Component
public class VkIdTokenService {

    private static final Logger log = LoggerFactory.getLogger(VkIdTokenService.class);

    /** За сколько до истечения считаем токен «пора обновлять». */
    static final long REFRESH_AHEAD_SECONDS = 30 * 60;
    /** Меньше этого запаса токен уже не отдаём без попытки обновить. */
    static final long MIN_REMAINING_SECONDS = 5 * 60;

    private final String clientId;
    private final Path tokenFile;
    private final String authUrl;
    private final Clock clock;
    private final MeterRegistry registry;
    private final TelegramNotifier telegramNotifier;
    private final ObjectMapper mapper = new ObjectMapper();

    private volatile TokenSet tokens;
    private volatile long loadedMtime = -1;
    private volatile boolean fileMissingLogged;
    private volatile boolean ownerAlerted;

    /** Внеплановый запуск внешнего обновляльщика не чаще раза в 10 мин — защита от шторма при массовых ошибках. */
    static final long EXTERNAL_REFRESH_COOLDOWN_MS = 10 * 60 * 1000L;
    private volatile long lastExternalRefreshAttempt = Long.MIN_VALUE;

    // Пути внешнего обновляльщика (тот же скрипт, что дёргает vk-token-refresh.timer).
    // Инлайн-дефолты нужны, чтобы юнит-тесты без Spring-инъекции имели рабочие значения.
    @Value("${app.vk.token-refresh.node:/home/rover/.nvm/versions/node/v24.22.3/bin/node}")
    private String refreshNode = "/home/rover/.nvm/versions/node/v24.22.3/bin/node";
    @Value("${app.vk.token-refresh.script:/opt/hh-gui/tg-scraper/vk-token-refresh.js}")
    private String refreshScript = "/opt/hh-gui/tg-scraper/vk-token-refresh.js";
    @Value("${app.vk.token-refresh.playwright-module:/opt/hh-gui/tg-scraper/node_modules/playwright}")
    private String refreshPlaywrightModule = "/opt/hh-gui/tg-scraper/node_modules/playwright";

    /** Пара токенов, как она лежит в файле. expiresAt — epoch-секунды. */
    public record TokenSet(String accessToken, String refreshToken, String deviceId, String state,
                           long expiresAt, long userId, String scope) {
        long remaining(Clock clock) { return expiresAt - clock.instant().getEpochSecond(); }
        /** Пустой refresh_token — файл обновляет внешний скрипт, VK ID не вызываем. */
        boolean externallyRefreshed() { return refreshToken == null || refreshToken.isBlank(); }
    }

    @Autowired
    public VkIdTokenService(@Value("${app.vk.id.client-id:}") String clientId,
                            @Value("${app.vk.id.token-file:${app.data-dir}/vk-id-token.json}") String tokenFile,
                            @Value("${app.vk.id.auth-url:https://id.vk.ru/oauth2/auth}") String authUrl,
                            MeterRegistry registry, TelegramNotifier telegramNotifier) {
        this(clientId, Path.of(tokenFile), authUrl, Clock.systemUTC(), registry, telegramNotifier);
    }

    VkIdTokenService(String clientId, Path tokenFile, String authUrl, Clock clock,
                     MeterRegistry registry, TelegramNotifier telegramNotifier) {
        this.clientId = clientId == null ? "" : clientId.trim();
        this.tokenFile = tokenFile;
        this.authUrl = authUrl;
        this.clock = clock;
        this.registry = registry;
        this.telegramNotifier = telegramNotifier;
        if (registry != null) {
            // Через current(), а не поле: до первого обращения поле пустое, и после каждого
            // рестарта метрика минуту показывала «токен истёк» (-1/0) при живом токене в файле.
            registry.gauge("vk_id_token_expires_in_seconds", this, s -> {
                TokenSet t = s.configured() ? s.current() : null;
                return t == null ? -1 : Math.max(0, t.remaining(s.clock));
            });
        }
    }

    public boolean configured() {
        return !clientId.isBlank();
    }

    /**
     * Живой access-token или пусто: VK ID не настроен, файла нет, либо обновить не
     * удалось и старый токен уже истёк. Просроченный токен не отдаём никогда — VK
     * ответит invalid_token, и вызывающий код спишет это на «ошибку API».
     */
    public Optional<String> accessToken() {
        if (!configured()) return Optional.empty();
        TokenSet t = current();
        if (t == null) return Optional.empty();
        if (t.remaining(clock) < MIN_REMAINING_SECONDS) {
            refresh();
            t = tokens;
        }
        return t != null && t.remaining(clock) > 0 ? Optional.of(t.accessToken()) : Optional.empty();
    }

    /** Плановое обновление: держим запас не меньше {@link #REFRESH_AHEAD_SECONDS}. */
    @Scheduled(initialDelayString = "PT1M", fixedDelayString = "PT20M")
    public void refreshIfDue() {
        if (!configured()) return;
        TokenSet t = current();
        if (t == null) return;
        if (t.remaining(clock) < REFRESH_AHEAD_SECONDS) refresh();
    }

    /**
     * Текущая пара: из памяти, пока файл не менялся; иначе с диска — его переписывает
     * скрипт первичной авторизации или внешний обновляльщик (vk-token-refresh.js).
     */
    private TokenSet current() {
        long mtime = fileMtime();
        TokenSet t = tokens;
        if (t != null && mtime == loadedMtime) return t;
        synchronized (this) {
            if (tokens == null || mtime != loadedMtime) {
                TokenSet loaded = load();
                if (loaded != null) { tokens = loaded; loadedMtime = mtime; }
            }
            return tokens;
        }
    }

    private long fileMtime() {
        try {
            return Files.getLastModifiedTime(tokenFile).toMillis();
        } catch (IOException e) {
            return -1;
        }
    }

    /**
     * Обмен refresh → новая пара. Синхронизировано: две публикации подряд не должны
     * обменять один refresh-токен дважды — второй обмен VK отвергнет, а первая пара
     * к тому моменту уже перезаписана.
     */
    public synchronized boolean refresh() {
        TokenSet t = current();
        if (t == null) return false;
        if (t.externallyRefreshed()) {
            // Обновлять нечем — можно только перечитать файл (current() уже это сделал) и,
            // если внешний скрипт так и не принёс свежий токен, сказать об этом владельцу.
            if (t.remaining(clock) < MIN_REMAINING_SECONDS) {
                log.warn("VK: пользовательский токен истекает через {} с, а vk-token-refresh.js новый не принёс", Math.max(0, t.remaining(clock)));
                alertOwner("внешнее обновление токена (vk-token-refresh.timer) не сработало");
            }
            return false;
        }
        String result;
        try {
            Map<String, String> form = new LinkedHashMap<>();
            form.put("grant_type", "refresh_token");
            form.put("refresh_token", t.refreshToken());
            form.put("client_id", clientId);
            form.put("device_id", t.deviceId());
            form.put("state", t.state());
            Map<?, ?> resp = post(form);
            if (resp.containsKey("error")) {
                String error = String.valueOf(resp.get("error"));
                log.error("VK ID: обновление токена отклонено: {} — {}", error, resp.get("error_description"));
                result = "rejected";
                if (isFatal(error)) alertOwner(error + ": " + resp.get("error_description"));
            } else {
                long expiresIn = num(resp.get("expires_in"), 3600);
                TokenSet fresh = new TokenSet(
                    String.valueOf(resp.get("access_token")),
                    String.valueOf(resp.get("refresh_token")),
                    t.deviceId(), t.state(),
                    clock.instant().getEpochSecond() + expiresIn,
                    num(resp.get("user_id"), t.userId()),
                    resp.get("scope") == null ? t.scope() : String.valueOf(resp.get("scope")));
                save(fresh);
                tokens = fresh;
                loadedMtime = fileMtime();
                ownerAlerted = false;
                log.info("VK ID: токен обновлён, действует {} мин (права: {})", expiresIn / 60, fresh.scope());
                result = "ok";
            }
        } catch (Exception e) {
            log.error("VK ID: обновление токена не удалось: {}", e.getMessage());
            result = "error";
        }
        if (registry != null) registry.counter("vk_id_token_refresh_total", "result", result).increment();
        return "ok".equals(result);
    }

    /**
     * Внеплановое обновление внешнего токена. VK привязывает пользовательский токен к IP,
     * на котором его получили: при смене адреса все чтения падают с error 5
     * «access_token was given to another ip address» до следующего планового refresh
     * (до 12 ч; живой случай 24.12.2026 — 10 ч отказов, 119 ошибок). Запускаем тот же
     * скрипт, что и таймер, немедленно и перечитываем файл. Кулдаун защищает от шторма,
     * когда ошибкой сыплет сразу несколько вызовов. Возвращает true, если принёс живой токен.
     */
    public synchronized boolean refreshExternalNow() {
        TokenSet t = current();
        if (t == null || !t.externallyRefreshed()) return false;
        long now = clock.millis();
        if (lastExternalRefreshAttempt != Long.MIN_VALUE && now - lastExternalRefreshAttempt < EXTERNAL_REFRESH_COOLDOWN_MS) return false;
        lastExternalRefreshAttempt = now;
        boolean ok = false;
        try {
            int exit = runRefreshScript();
            loadedMtime = -1; // заставить current() перечитать файл со свежим токеном
            TokenSet fresh = current();
            ok = exit == 0 && fresh != null && fresh.remaining(clock) > 0;
            log.info("VK: внеплановый refresh токена (смена IP): {}", ok ? "ok" : "не удался (exit=" + exit + ")");
        } catch (Exception e) {
            log.warn("VK: внеплановый refresh токена не запустился: {}", e.getMessage());
        }
        if (registry != null) registry.counter("vk_id_token_refresh_total", "result", ok ? "ok" : "error").increment();
        return ok;
    }

    /** Запуск внешнего скрипта обновления; выделен в метод, чтобы юнит-тесты подменяли его без реального процесса. */
    protected int runRefreshScript() throws Exception {
        ProcessBuilder pb = new ProcessBuilder(refreshNode, refreshScript);
        pb.environment().put("PLAYWRIGHT_MODULE", refreshPlaywrightModule);
        pb.redirectErrorStream(true);
        Process p = pb.start();
        p.getInputStream().readAllBytes(); // drains, иначе процесс может заблокироваться на полном буфере
        if (!p.waitFor(90, TimeUnit.SECONDS)) {
            p.destroyForcibly();
            throw new IOException("скрипт обновления не уложился в 90 с");
        }
        return p.exitValue();
    }

    private static long num(Object v, long fallback) {
        return v instanceof Number n ? n.longValue() : fallback;
    }

    /** invalid_grant/invalid_token = refresh-токен отозван или протух; сам сервис уже не починится. */
    private static boolean isFatal(String error) {
        return "invalid_grant".equals(error) || "invalid_token".equals(error) || "invalid_client".equals(error);
    }

    private void alertOwner(String reason) {
        if (ownerAlerted || telegramNotifier == null) return;
        ownerAlerted = true;
        telegramNotifier.send("⚠️ VK: пользовательский токен не обновляется (" + reason + ").\n"
            + "Карточки к постам и чтение стены VK отвалятся, когда истечёт текущий токен. "
            + "Нужна повторная авторизация: браузерная сессия (scripts/vk-token-refresh.js) или scripts/vk-id-auth.py.");
    }

    private Map<?, ?> post(Map<String, String> form) throws IOException {
        StringBuilder body = new StringBuilder();
        for (var e : form.entrySet()) {
            if (body.length() > 0) body.append('&');
            body.append(URLEncoder.encode(e.getKey(), StandardCharsets.UTF_8)).append('=')
                .append(URLEncoder.encode(e.getValue(), StandardCharsets.UTF_8));
        }
        HttpURLConnection conn = (HttpURLConnection) new URL(authUrl).openConnection();
        conn.setRequestMethod("POST");
        conn.setRequestProperty("Content-Type", "application/x-www-form-urlencoded");
        conn.setConnectTimeout(15000);
        conn.setReadTimeout(30000);
        conn.setDoOutput(true);
        try (OutputStream os = conn.getOutputStream()) {
            os.write(body.toString().getBytes(StandardCharsets.UTF_8));
        }
        int code = conn.getResponseCode();
        String resp = HttpUtil.readBody(conn, code);
        Map<?, ?> parsed = resp.isBlank() ? Map.of() : mapper.readValue(resp, Map.class);
        if (code != 200 && !parsed.containsKey("error")) {
            throw new IOException("HTTP " + code + ": " + resp);
        }
        return parsed;
    }

    private TokenSet load() {
        if (!Files.exists(tokenFile)) {
            if (!fileMissingLogged) {
                log.warn("VK ID: файла с токенами нет ({}) — пользовательские методы VK работают только со статическими " +
                    "токенами из .env, если они заданы. Первичная авторизация: scripts/vk-id-auth.py", tokenFile);
                fileMissingLogged = true;
            }
            return null;
        }
        try {
            Map<?, ?> m = mapper.readValue(Files.readString(tokenFile), Map.class);
            return new TokenSet(
                String.valueOf(m.get("access_token")),
                String.valueOf(m.get("refresh_token")),
                String.valueOf(m.get("device_id")),
                m.get("state") == null ? "" : String.valueOf(m.get("state")),
                num(m.get("expires_at"), 0),
                num(m.get("user_id"), 0),
                m.get("scope") == null ? "" : String.valueOf(m.get("scope")));
        } catch (Exception e) {
            log.error("VK ID: не удалось прочитать {}: {}", tokenFile, e.getMessage());
            return null;
        }
    }

    /** Атомарно: временный файл рядом + move, чтобы упавший посреди записи процесс не оставил обрезанный JSON. */
    private void save(TokenSet t) throws IOException {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("access_token", t.accessToken());
        m.put("refresh_token", t.refreshToken());
        m.put("device_id", t.deviceId());
        m.put("state", t.state());
        m.put("expires_at", t.expiresAt());
        m.put("user_id", t.userId());
        m.put("scope", t.scope());
        m.put("refreshed_at", Instant.now(clock).toString());
        Path tmp = tokenFile.resolveSibling(tokenFile.getFileName() + ".tmp");
        Files.createDirectories(tokenFile.toAbsolutePath().getParent());
        Files.writeString(tmp, mapper.writeValueAsString(m));
        try {
            Files.setPosixFilePermissions(tmp, PosixFilePermissions.fromString("rw-------"));
        } catch (UnsupportedOperationException ignored) { /* не POSIX — и ладно */ }
        Files.move(tmp, tokenFile, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
    }

    /** Для тестов и диагностики. */
    TokenSet currentTokens() { return current(); }
}
