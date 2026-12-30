package dev.everyagent.plugin.contextcompression;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.Message;
import org.springframework.ai.chat.messages.SystemMessage;
import org.springframework.ai.chat.messages.ToolResponseMessage;
import org.springframework.ai.chat.messages.UserMessage;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * {@link CompressionBaselineStore} 单测:落盘/恢复往返、头部 system 剥离、
 * 会话截断失效清除、不可序列化类型与头部不符的放弃语义。
 */
class CompressionBaselineStoreTest {

    @TempDir
    Path tempDir;

    private static List<Message> buildBaseline() {
        List<Message> msgs = new ArrayList<>();
        msgs.add(new SystemMessage("system prompt"));
        msgs.add(new UserMessage("历史问题"));
        msgs.add(AssistantMessage.builder().content("")
                .toolCalls(List.of(new AssistantMessage.ToolCall("c1", "function", "read_file", "{\"p\":1}")))
                .build());
        msgs.add(ToolResponseMessage.builder()
                .responses(List.of(new ToolResponseMessage.ToolResponse("c1", "read_file", "工具结果")))
                .build());
        msgs.add(AssistantMessage.builder().content("历史最终回复").build());
        msgs.add(new UserMessage("本轮问题"));
        msgs.add(AssistantMessage.builder().content("本轮回复").build());
        return msgs;
    }

    @Test
    void saveStripsLeadingSystemAndLoadRoundTrips() {
        CompressionBaselineStore store = new CompressionBaselineStore(tempDir);
        List<Message> baseline = buildBaseline(); // 7 条,头部 1 条 system
        store.save("agent-1", 42, 1, baseline);

        assertTrue(Files.isRegularFile(tempDir.resolve("compression").resolve("agent-1.json")),
                "基线文件应落盘");

        // 往返:fullSize=50, leading=1 → 非截断
        CompressionBaselineStore.Snapshot snap = store.load("agent-1", 50, 1);
        assertNotNull(snap);
        assertEquals(42, snap.absorbed());
        assertEquals(1, snap.systemCount());
        assertEquals(41, snap.conversationCount(), "会话条数 = absorbed − systemCount");
        assertEquals(6, snap.messages().size(), "头部 system 应被剥离,只存尾部");

        // 尾部消息逐条还原(类型 + 内容 + 工具调用/结果配对)
        assertTrue(snap.messages().get(0) instanceof UserMessage);
        assertEquals("历史问题", snap.messages().get(0).getText());
        AssistantMessage asst = (AssistantMessage) snap.messages().get(1);
        assertEquals(1, asst.getToolCalls().size());
        assertEquals("c1", asst.getToolCalls().get(0).id());
        assertEquals("read_file", asst.getToolCalls().get(0).name());
        assertEquals("{\"p\":1}", asst.getToolCalls().get(0).arguments());
        ToolResponseMessage trm = (ToolResponseMessage) snap.messages().get(2);
        assertEquals("工具结果", trm.getResponses().get(0).responseData());
        assertEquals("历史最终回复", snap.messages().get(3).getText());
        assertEquals("本轮回复", snap.messages().get(5).getText());
    }

    @Test
    void loadReturnsNullWhenNoFile() {
        CompressionBaselineStore store = new CompressionBaselineStore(tempDir);
        assertNull(store.load("ghost", 100, 0));
    }

    @Test
    void staleBaselineClearedWhenConversationTruncated() {
        CompressionBaselineStore store = new CompressionBaselineStore(tempDir);
        store.save("agent-1", 42, 1, buildBaseline());

        // 会话被截断:非 system 部分只剩 3 条 < 落盘时的 6 条 → 失效
        assertNull(store.load("agent-1", 4, 1));
        assertNull(store.load("agent-1", 100, 1), "失效后文件应已清除");
        assertFalse(Files.isRegularFile(tempDir.resolve("compression").resolve("agent-1.json")));
    }

    @Test
    void validWhenConversationGrew() {
        CompressionBaselineStore store = new CompressionBaselineStore(tempDir);
        store.save("agent-1", 42, 1, buildBaseline());
        // 会话追加增长(50-1=49 ≥ 6)且 system 头变化(2 ≠ 1)→ 仍有效(头部由调用方重建)
        CompressionBaselineStore.Snapshot snap = store.load("agent-1", 50, 2);
        assertNotNull(snap);
        assertEquals(1, snap.systemCount(), "systemCount 应为落盘时口径,与当前头部数无关");
    }

    @Test
    void saveAbortsOnUnknownMessageType() {
        CompressionBaselineStore store = new CompressionBaselineStore(tempDir);
        List<Message> baseline = new ArrayList<>(buildBaseline());
        baseline.add(new Message() {
            @Override
            public String getText() {
                return "weird";
            }

            @Override
            public java.util.Map<String, Object> getMetadata() {
                return java.util.Map.of();
            }

            @Override
            public org.springframework.ai.chat.messages.MessageType getMessageType() {
                return org.springframework.ai.chat.messages.MessageType.SYSTEM;
            }
        });
        store.save("agent-1", 42, 1, baseline);
        assertFalse(Files.isRegularFile(tempDir.resolve("compression").resolve("agent-1.json")),
                "含不可序列化类型时应放弃本次落盘");
    }

    @Test
    void saveAbortsWhenHeadMismatch() {
        CompressionBaselineStore store = new CompressionBaselineStore(tempDir);
        // 声称头部 1 条 system,实际头部是 user → 放弃落盘
        store.save("agent-1", 42, 1, List.of(new UserMessage("不是system"), new AssistantMessage("x")));
        assertFalse(Files.isRegularFile(tempDir.resolve("compression").resolve("agent-1.json")));
    }

    @Test
    void nullDataDirIsNoOp() {
        CompressionBaselineStore store = new CompressionBaselineStore(null);
        store.save("agent-1", 42, 1, buildBaseline());
        assertNull(store.load("agent-1", 100, 1));
        store.clear("agent-1"); // 不抛错
    }

    @Test
    void clearRemovesFile() {
        CompressionBaselineStore store = new CompressionBaselineStore(tempDir);
        store.save("agent-1", 42, 1, buildBaseline());
        assertTrue(Files.isRegularFile(tempDir.resolve("compression").resolve("agent-1.json")));
        store.clear("agent-1");
        assertFalse(Files.isRegularFile(tempDir.resolve("compression").resolve("agent-1.json")));
    }
}
