package com.hh.gui.service;

import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;

class VkEngagementTrackerTest {

    @Test
    void postType_comesFromOurOwnRecords() {
        Map<String, Integer> sizes = Map.of("100", 1, "101", 6);
        Map<String, String> kinds = Map.of("200", "article", "201", "poll");
        assertEquals("vacancy", VkEngagementTracker.typeOf("100", sizes, kinds));
        assertEquals("digest", VkEngagementTracker.typeOf("101", sizes, kinds), "несколько вакансий под одним post_id — подборка");
        assertEquals("article", VkEngagementTracker.typeOf("200", sizes, kinds));
        assertEquals("poll", VkEngagementTracker.typeOf("201", sizes, kinds));
        assertEquals("other", VkEngagementTracker.typeOf("999", sizes, kinds), "пост не из очереди — например, ручной или старый");
    }

    @Test
    void ownCommentsAreNotEngagement() {
        // Метрика «комментарии» до 19.12.2026 была почти целиком из бота: под каждой вакансией
        // и подборкой группа оставляет «Откликнуться: …», и счётчик wall.get считает это как
        // реакцию читателя (34 «комментария» у подборок и 19 у вакансий при нуле чужих).
        List<Object> comments = List.of(
            Map.of("from_id", -241042323L, "text", "Откликнуться:\n1) https://hh.ru/vacancy/1"),
            Map.of("from_id", 123456L, "text", "А куда обращаться по региону?"));
        assertEquals(1, VkEngagementTracker.countForeign(comments, -241042323L));
    }

    @Test
    void foreignThreadRepliesCounted_ownIgnored() {
        List<Object> comments = List.of(Map.of(
            "from_id", -241042323L,
            "thread", Map.of("count", 3, "items", List.of(
                Map.of("from_id", -241042323L),   // свой ответ группы
                Map.of("from_id", 777L),          // чужой вопрос в треде
                Map.of("from_id", 888L)))));      // и ещё один
        assertEquals(2, VkEngagementTracker.countForeign(comments, -241042323L));
    }
}
