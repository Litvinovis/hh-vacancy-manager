package com.hh.gui.config;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.*;

import static org.junit.jupiter.api.Assertions.*;

class RuntimeConfigTest {

    private RuntimeConfig config;

    @BeforeEach
    void setUp() {
        config = new RuntimeConfig();
    }

    // ═══════ Defaults ═══════

    @Test
    void defaultValues() {
        assertEquals(30, config.getMaxPerRun());
        assertEquals("0 0 12 * * *", config.getDailyCron());
        assertEquals(3, config.getMaxRetries());
        assertEquals(3000, config.getScrapeDelayMs());
        // 0 и 24 — «окна нет», поведение по умолчанию не меняется
        assertEquals(0, config.getScrapeWindowStartHour());
        assertEquals(24, config.getScrapeWindowEndHour());
        assertEquals(12000, config.getAiRequestDelayMs());
        assertEquals(30000, config.getHttpConnectTimeoutMs());
        assertEquals(120000, config.getHttpReadTimeoutMs());
        assertEquals(50, config.getMinScore());
        assertEquals(10, config.getMaxApproved());
        assertEquals(2, config.getCooldownHours(), "по умолчанию 2 ч, а не до 06:00 следующего дня");
        assertEquals(10, config.getPipelineBatchSize());
        assertFalse(config.isNotificationsEnabled());
        assertEquals(5, config.getAiBatchSize());
        assertTrue(config.isPipelineEnabled());
        assertEquals("auto", config.getModerationMode());
        assertTrue(config.isModerationAuto());
        assertFalse(config.isVkRadarEnabled());
        assertEquals("", config.getVkRadarSourceGroups());
    }

    // ═══════ toMap ═══════

    @Test
    void toMapContainsAllKeys() {
        Map<String, Object> m = config.toMap();
        assertTrue(m.containsKey("aiProviders"));
        assertTrue(m.containsKey("maxPerRun"));
        assertTrue(m.containsKey("dailyCron"));
        assertTrue(m.containsKey("maxRetries"));
        assertTrue(m.containsKey("scrapeDelayMs"));
        assertTrue(m.containsKey("scrapeWindowStartHour"));
        assertTrue(m.containsKey("scrapeWindowEndHour"));
        assertTrue(m.containsKey("aiRequestDelayMs"));
        assertTrue(m.containsKey("httpConnectTimeoutMs"));
        assertTrue(m.containsKey("httpReadTimeoutMs"));
        assertTrue(m.containsKey("scraperReadTimeoutMs"));
        assertTrue(m.containsKey("minScore"));
        assertTrue(m.containsKey("autoApproveScoreThreshold"));
        assertTrue(m.containsKey("maxApproved"));
        assertTrue(m.containsKey("cooldownHours"));
        assertTrue(m.containsKey("pipelineBatchSize"));
        assertTrue(m.containsKey("notificationsEnabled"));
        assertTrue(m.containsKey("channelNotificationsEnabled"));
        assertTrue(m.containsKey("aiBatchSize"));
        assertTrue(m.containsKey("pipelineEnabled"));
        assertTrue(m.containsKey("cardPrescreenBatchSize"));
        assertTrue(m.containsKey("moderationMode"));
        assertTrue(m.containsKey("vkEnabled"));
        assertTrue(m.containsKey("vkRadarEnabled"));
        assertTrue(m.containsKey("vkRadarSourceGroups"));
        assertTrue(m.containsKey("vkCommentModerationEnabled"));
        assertTrue(m.containsKey("vkCommentModerationDryRun"));
        assertTrue(m.containsKey("vkCommentModerationWhitelist"));
        assertTrue(m.containsKey("vkCommentModerationAutoThreshold"));
        assertTrue(m.containsKey("scrapeMaxPerRun"));
        assertTrue(m.containsKey("channelMinScore"));
        assertTrue(m.containsKey("vkDigestMaxSize"));
        assertTrue(m.containsKey("vkQueueMaxAgeHours"));
        assertTrue(m.containsKey("vkSeoTime"));
        assertTrue(m.containsKey("channelRequireSalary"));
        assertTrue(m.containsKey("vkCommentModerationNotify"));
        assertEquals(48, m.size());
    }

    // ═══════ Descriptors ═══════

    @Test
    void descriptorsCoversAllKeys() {
        List<RuntimeConfig.SettingDescriptor> descs = config.getDescriptors();
        assertEquals(47, descs.size());
        Set<String> keys = new HashSet<>();
        for (var d : descs) {
            assertNotNull(d.key);
            assertNotNull(d.label);
            assertNotNull(d.description);
            assertNotNull(d.type);
            keys.add(d.key);
        }
        // aiProviders is intentionally excluded from the generic descriptor-driven
        // settings form — it's a list edited through its own dedicated UI section
        // and /api/settings/providers endpoint, not a single scalar value.
        Set<String> mapKeysExcludingProviders = new HashSet<>(config.toMap().keySet());
        mapKeysExcludingProviders.remove("aiProviders");
        assertEquals(mapKeysExcludingProviders, keys);
    }

    @Test
    void descriptorLabelsAreShort() {
        for (var d : config.getDescriptors()) {
            // Label should be ≤ 4 words (Russian words separated by spaces/hyphens)
            String[] words = d.label.split("[\\s-]+");
            assertTrue(words.length <= 4,
                d.key + " label '" + d.label + "' has " + words.length + " words (max 4)");
        }
    }

    @Test
    void numberFieldsHaveMinMax() {
        for (var d : config.getDescriptors()) {
            if ("number".equals(d.type)) {
                assertNotNull(d.min, d.key + " number field missing min");
                assertNotNull(d.max, d.key + " number field missing max");
                assertTrue(d.min < d.max, d.key + " min >= max");
            }
        }
    }

    // ═══════ apply: valid updates ═══════

    @Test
    void applyValidIntValues() {
        Map<String, Object> updates = Map.of(
            "maxPerRun", 50,
            "maxRetries", 5,
            "scrapeDelayMs", 5000,
            "scrapeWindowStartHour", 22,
            "scrapeWindowEndHour", 6,
            "minScore", 70,
            "maxApproved", 20,
            "cooldownHours", 5
        );
        Map<String, String> errors = config.apply(updates);
        assertTrue(errors.isEmpty());
        assertEquals(50, config.getMaxPerRun());
        assertEquals(5, config.getMaxRetries());
        assertEquals(5000, config.getScrapeDelayMs());
        assertEquals(22, config.getScrapeWindowStartHour());
        assertEquals(6, config.getScrapeWindowEndHour());
        assertEquals(70, config.getMinScore());
        assertEquals(20, config.getMaxApproved());
        assertEquals(5, config.getCooldownHours());
    }

    @Test
    void applyValidBooleanValues() {
        Map<String, Object> updates = Map.of(
            "notificationsEnabled", true,
            "pipelineEnabled", false
        );
        Map<String, String> errors = config.apply(updates);
        assertTrue(errors.isEmpty());
        assertTrue(config.isNotificationsEnabled());
        assertFalse(config.isPipelineEnabled());
    }

    @Test
    void applyValidCronValue() {
        Map<String, Object> updates = Map.of("dailyCron", "0 0 8 * * *");
        Map<String, String> errors = config.apply(updates);
        assertTrue(errors.isEmpty());
        assertEquals("0 0 8 * * *", config.getDailyCron());
    }

    @Test
    void applyValidModerationMode() {
        Map<String, Object> updates = Map.of("moderationMode", "single");
        Map<String, String> errors = config.apply(updates);
        assertTrue(errors.isEmpty());
        assertEquals("single", config.getModerationMode());
        assertFalse(config.isModerationAuto());
    }

    @Test
    void applyRejectsUnknownModerationMode() {
        Map<String, Object> updates = Map.of("moderationMode", "yolo");
        Map<String, String> errors = config.apply(updates);
        assertTrue(errors.containsKey("moderationMode"));
        assertEquals("auto", config.getModerationMode(), "невалидное значение не должно применяться");
    }

    @Test
    void applyRejectsModerationModeWrongCase() {
        // toEnum matches exactly — "AUTO"/"Single" aren't silently normalized.
        Map<String, Object> updates = Map.of("moderationMode", "SINGLE");
        Map<String, String> errors = config.apply(updates);
        assertTrue(errors.containsKey("moderationMode"));
        assertEquals("auto", config.getModerationMode());
    }

    @Test
    void applyRejectsModerationModeNonStringType() {
        Map<String, Object> updates = Map.of("moderationMode", 42);
        Map<String, String> errors = config.apply(updates);
        assertTrue(errors.containsKey("moderationMode"));
        assertEquals("auto", config.getModerationMode());
    }

    @Test
    void applyValidVkRadarSourceGroups() {
        Map<String, Object> updates = Map.of("vkRadarSourceGroups", "123456, 789");
        Map<String, String> errors = config.apply(updates);
        assertTrue(errors.isEmpty());
        assertEquals("123456, 789", config.getVkRadarSourceGroups());
    }

    @Test
    void applyEmptyVkRadarSourceGroups_allowed() {
        Map<String, Object> updates = Map.of("vkRadarSourceGroups", "");
        Map<String, String> errors = config.apply(updates);
        assertTrue(errors.isEmpty(), "пустой список источников — валидное состояние (радару нечего сканировать)");
    }

    @Test
    void applyRejectsVkRadarSourceGroupsWithMinus() {
        // owner_id negation happens in code — the setting itself must be the bare
        // positive id, same convention as VK_GROUP_ID, or VkReaderClient would double-negate.
        Map<String, Object> updates = Map.of("vkRadarSourceGroups", "-123456");
        Map<String, String> errors = config.apply(updates);
        assertTrue(errors.containsKey("vkRadarSourceGroups"));
    }

    @Test
    void applyRejectsVkRadarSourceGroupsNonNumeric() {
        Map<String, Object> updates = Map.of("vkRadarSourceGroups", "remotevibe");
        Map<String, String> errors = config.apply(updates);
        assertTrue(errors.containsKey("vkRadarSourceGroups"));
    }

    @Test
    void applyValidVkRadarEnabled() {
        Map<String, Object> updates = Map.of("vkRadarEnabled", true);
        Map<String, String> errors = config.apply(updates);
        assertTrue(errors.isEmpty());
        assertTrue(config.isVkRadarEnabled());
    }

    @Test
    void applyVkCommentModerationDefaults_dryRunOn() {
        assertTrue(config.isVkCommentModerationDryRun(), "dry-run должен быть включён по умолчанию");
        assertFalse(config.isVkCommentModerationEnabled());
        Map<String, Object> updates = Map.of("vkCommentModerationEnabled", true);
        Map<String, String> errors = config.apply(updates);
        assertTrue(errors.isEmpty());
        assertTrue(config.isVkCommentModerationEnabled());
        assertTrue(config.isVkCommentModerationDryRun(), "включение модерации не должно снимать dry-run");
    }

    @Test
    void applyValidVkCommentModerationWhitelist() {
        Map<String, Object> updates = Map.of("vkCommentModerationWhitelist", "42, 43");
        Map<String, String> errors = config.apply(updates);
        assertTrue(errors.isEmpty());
        assertEquals("42, 43", config.getVkCommentModerationWhitelist());
    }

    @Test
    void applyRejectsVkCommentModerationWhitelistNonNumeric() {
        Map<String, Object> updates = Map.of("vkCommentModerationWhitelist", "durov");
        Map<String, String> errors = config.apply(updates);
        assertTrue(errors.containsKey("vkCommentModerationWhitelist"));
    }

    @Test
    void applyVkCommentModerationAutoThreshold() {
        assertEquals(90, config.getVkCommentModerationAutoThreshold(), "порог по умолчанию 90%");
        Map<String, String> errors = config.apply(Map.of("vkCommentModerationAutoThreshold", 80));
        assertTrue(errors.isEmpty());
        assertEquals(80, config.getVkCommentModerationAutoThreshold());
        assertTrue(config.apply(Map.of("vkCommentModerationAutoThreshold", 150))
            .containsKey("vkCommentModerationAutoThreshold"));
    }

    @Test
    void applyStringValueAsInt() {
        Map<String, Object> updates = Map.of("maxPerRun", "100");
        Map<String, String> errors = config.apply(updates);
        assertTrue(errors.isEmpty());
        assertEquals(100, config.getMaxPerRun());
    }

    @Test
    void applyBooleanAsString() {
        Map<String, Object> updates = Map.of(
            "notificationsEnabled", "true",
            "pipelineEnabled", "false"
        );
        Map<String, String> errors = config.apply(updates);
        assertTrue(errors.isEmpty());
        assertTrue(config.isNotificationsEnabled());
        assertFalse(config.isPipelineEnabled());
    }

    // ═══════ apply: validation errors ═══════

    @Test
    void applyRejectsNegativeInt() {
        Map<String, Object> updates = Map.of("maxPerRun", -1);
        Map<String, String> errors = config.apply(updates);
        assertFalse(errors.isEmpty());
        assertTrue(errors.containsKey("maxPerRun"));
    }

    @Test
    void applyRejectsZeroWhereMinIsOne() {
        Map<String, Object> updates = Map.of("maxPerRun", 0);
        Map<String, String> errors = config.apply(updates);
        assertFalse(errors.isEmpty());
        assertTrue(errors.containsKey("maxPerRun"));
    }

    @Test
    void applyRejectsExceedsMax() {
        Map<String, Object> updates = Map.of("maxPerRun", 999);
        Map<String, String> errors = config.apply(updates);
        assertFalse(errors.isEmpty());
        assertTrue(errors.containsKey("maxPerRun"));
    }

    @Test
    void applyRejectsNonNumericString() {
        Map<String, Object> updates = Map.of("maxPerRun", "abc");
        Map<String, String> errors = config.apply(updates);
        assertFalse(errors.isEmpty());
        assertTrue(errors.containsKey("maxPerRun"));
    }

    @Test
    void applyRejectsInvalidBoolean() {
        Map<String, Object> updates = Map.of("notificationsEnabled", "yes");
        Map<String, String> errors = config.apply(updates);
        assertFalse(errors.isEmpty());
        assertTrue(errors.containsKey("notificationsEnabled"));
    }

    @Test
    void applyRejectsInvalidCron() {
        Map<String, Object> updates = Map.of("dailyCron", "invalid");
        Map<String, String> errors = config.apply(updates);
        assertFalse(errors.isEmpty());
        assertTrue(errors.containsKey("dailyCron"));
    }

    @Test
    void applyRejectsCronWithWrongFieldCount() {
        Map<String, Object> updates = Map.of("dailyCron", "0 0 12 * *");
        Map<String, String> errors = config.apply(updates);
        assertFalse(errors.isEmpty());
        assertTrue(errors.containsKey("dailyCron"));
    }

    @Test
    void applyRejectsUnknownKey() {
        Map<String, Object> updates = Map.of("unknownParam", 42);
        Map<String, String> errors = config.apply(updates);
        assertFalse(errors.isEmpty());
        assertTrue(errors.containsKey("unknownParam"));
    }

    @Test
    void applyRejectsNonNumberTypeForInt() {
        Map<String, Object> updates = Map.of("maxPerRun", List.of(1, 2, 3));
        Map<String, String> errors = config.apply(updates);
        assertFalse(errors.isEmpty());
        assertTrue(errors.containsKey("maxPerRun"));
    }

    // ═══════ apply: partial updates ═══════

    @Test
    void applyPartialUpdateOnlyChangesSpecifiedKeys() {
        int origMaxPerRun = config.getMaxPerRun();
        Map<String, Object> updates = Map.of("maxRetries", 7);
        Map<String, String> errors = config.apply(updates);
        assertTrue(errors.isEmpty());
        assertEquals(7, config.getMaxRetries());
        assertEquals(origMaxPerRun, config.getMaxPerRun()); // unchanged
    }

    @Test
    void applyMixedValidAndInvalid() {
        Map<String, Object> updates = new LinkedHashMap<>();
        updates.put("maxRetries", 5); // valid
        updates.put("maxPerRun", -10); // invalid
        Map<String, String> errors = config.apply(updates);
        assertTrue(errors.containsKey("maxPerRun"));
        assertFalse(errors.containsKey("maxRetries"));
        assertEquals(5, config.getMaxRetries());
        // maxPerRun should remain at default since the update was rejected
        assertEquals(30, config.getMaxPerRun());
    }

    // ═══════ Boundary values ═══════

    @Test
    void applyMinBoundaryValues() {
        Map<String, Object> updates = Map.of(
            "maxPerRun", 1,
            "maxRetries", 1,
            "minScore", 0
        );
        Map<String, String> errors = config.apply(updates);
        assertTrue(errors.isEmpty());
        assertEquals(1, config.getMaxPerRun());
        assertEquals(0, config.getMinScore());
    }

    @Test
    void applyMaxBoundaryValues() {
        Map<String, Object> updates = Map.of(
            "maxPerRun", 500,
            "maxRetries", 10,
            "minScore", 100,
            "httpReadTimeoutMs", 300000
        );
        Map<String, String> errors = config.apply(updates);
        assertTrue(errors.isEmpty());
        assertEquals(500, config.getMaxPerRun());
        assertEquals(10, config.getMaxRetries());
    }

    // ═══════ Thread safety (volatile) ═══════

    @Test
    void concurrentUpdatesDontCrash() throws InterruptedException {
        Thread t1 = new Thread(() -> {
            for (int i = 0; i < 1000; i++) {
                config.setMaxPerRun(30 + (i % 10));
            }
        });
        Thread t2 = new Thread(() -> {
            for (int i = 0; i < 1000; i++) {
                config.getMaxPerRun();
            }
        });
        t1.start();
        t2.start();
        t1.join();
        t2.join();
        // No exception = pass
    }
}
