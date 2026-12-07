package dev.everyagent.contract.ask;

import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * AskReply 载荷编解码单测:新协议 JSON 逐题展开 / 旧通道纯文本 verbatim 兜底 /
 * 异常形态(坏 JSON、缺 answers、空值)不抛。
 */
class AskReplyTest {

    @Test
    void parsesProtocolJsonPerQuestion() {
        String answer = "{\"answers\":["
                + "{\"questionId\":\"ask_x_0\",\"value\":\"砍描述（继续本管线）\"},"
                + "{\"questionId\":\"ask_x_1\",\"value\":\"自定义回答\"}]}";

        List<AskReply.Item> items = AskReply.parse(answer);

        assertEquals(2, items.size());
        assertEquals("ask_x_0", items.get(0).questionId());
        assertEquals("砍描述（继续本管线）", items.get(0).value());
        assertEquals("ask_x_1", items.get(1).questionId());
        assertEquals("自定义回答", items.get(1).value());
        assertEquals("砍描述（继续本管线）", AskReply.firstValue(answer));
    }

    @Test
    void plainTextFallsBackToVerbatim() {
        List<AskReply.Item> items = AskReply.parse("否决超限判定，按未超线继续检查");

        assertEquals(1, items.size());
        assertNull(items.get(0).questionId());
        assertEquals("否决超限判定，按未超线继续检查", items.get(0).value());
        assertEquals("否决超限判定，按未超线继续检查", AskReply.firstValue(items.get(0).value()));
    }

    @Test
    void legacyPrefixedTextStaysVerbatim() {
        // 旧前端「题干：答案」拼接体(无大括号开头)原样透出,由消费方既有兼容逻辑折取
        String answer = "是否授权?：本任务全程允许";

        assertEquals(1, AskReply.parse(answer).size());
        assertEquals(answer, AskReply.parse(answer).get(0).value());
    }

    @Test
    void malformedJsonFallsBackToVerbatim() {
        String broken = "{\"answers\":[{\"questionId\":\"ask_x_0\"";

        assertEquals(1, AskReply.parse(broken).size());
        assertEquals(broken, AskReply.parse(broken).get(0).value());
    }

    @Test
    void objectWithoutAnswersArrayFallsBackToVerbatim() {
        String notArray = "{\"questionId\":\"ask_x_0\",\"value\":\"v\"}";

        assertEquals(1, AskReply.parse(notArray).size());
        assertEquals(notArray, AskReply.parse(notArray).get(0).value());
    }

    @Test
    void blankAndNullProduceEmpty() {
        assertTrue(AskReply.parse(null).isEmpty());
        assertTrue(AskReply.parse("").isEmpty());
        assertTrue(AskReply.parse("   ").isEmpty());
        assertNull(AskReply.firstValue(null));
        assertNull(AskReply.firstValue(""));
        assertNull(AskReply.firstValue("{\"answers\":[]}"));
    }

    @Test
    void missingFieldsTolerated() {
        List<AskReply.Item> items = AskReply.parse("{\"answers\":[{}]}");

        assertEquals(1, items.size());
        assertNull(items.get(0).questionId());
        assertEquals("", items.get(0).value());
        assertNull(AskReply.firstValue("{\"answers\":[{}]}"));
    }
}
