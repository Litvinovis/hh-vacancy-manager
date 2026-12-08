package com.hh.gui.service;

import com.hh.gui.client.VkReaderClient;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class VkLongPollRunnerTest {

    @Test
    void extractComments_wallReplyNew_parsed() {
        String body = """
            {"ts":"123","updates":[
              {"type":"wall_reply_new","object":{"id":500,"from_id":42,"post_id":100,"text":"Казино!","date":1700000000}},
              {"type":"wall_post_new","object":{"id":101}},
              {"type":"wall_reply_new","object":{"id":501,"from_id":-241042323,"post_id":100,"text":"ответ сообщества","date":1700000001}}
            ]}""";

        List<VkReaderClient.VkComment> comments = VkLongPollRunner.extractComments(body);

        assertEquals(2, comments.size());
        assertEquals(500, comments.get(0).id());
        assertEquals(42, comments.get(0).fromId());
        assertEquals(100, comments.get(0).postId());
        assertEquals("Казино!", comments.get(0).text());
        assertEquals(-241042323, comments.get(1).fromId());
    }

    @Test
    void extractComments_malformedEvent_skippedWithoutThrowing() {
        String body = """
            {"ts":"124","updates":[
              {"type":"wall_reply_new","object":{"from_id":42}},
              {"type":"wall_reply_new"},
              {"type":"wall_reply_new","object":{"id":502,"from_id":43,"post_id":100,"text":"ok","date":1}}
            ]}""";

        List<VkReaderClient.VkComment> comments = VkLongPollRunner.extractComments(body);

        assertEquals(1, comments.size());
        assertEquals(502, comments.get(0).id());
    }

    @Test
    void extractComments_brokenJson_emptyList() {
        assertTrue(VkLongPollRunner.extractComments("not json").isEmpty());
        assertTrue(VkLongPollRunner.extractComments("{}").isEmpty());
    }

    @Test
    void extractComments_failedResponse_emptyList() {
        assertTrue(VkLongPollRunner.extractComments("{\"failed\":2}").isEmpty());
    }
}