package dev.everyagent.plugin.contextcompression;

import dev.everyagent.plugin.api.agent.AgentContext;
import dev.everyagent.plugin.api.config.WorkerConfig.Limits;
import dev.everyagent.plugin.api.execution.ExecContext;
import dev.everyagent.plugin.api.model.EventEmitter;
import dev.everyagent.plugin.api.model.ModelConfig;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.ai.chat.client.ChatClientRequest;
import org.springframework.ai.chat.client.advisor.api.CallAdvisorChain;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.Message;
import org.springframework.ai.chat.messages.SystemMessage;
import org.springframework.ai.chat.messages.ToolResponseMessage;
import org.springframework.ai.chat.messages.UserMessage;
import org.springframework.ai.chat.prompt.Prompt;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * 压缩基线跨 run 存续(修复 t_rpbb:压缩后下一条消息上下文弹回全量)集成单测。
 *
 * <p>模拟真实时序:run1 手动压缩并落盘 → run1 advisor 实例废弃(每 run 新建)→
 * run2 全新 advisor 实例 + 同一 store,会话经"ConversationLoader 全量重建 + 追加一条
 * 新输入"模拟 → run2 首个模型请求应恢复基线,以「基线 + 新增 delta」发送,而非全量。
 */
class CompressionBaselineCrossRunTest {

    @TempDir
    Path tempDir;

    /** 与 ContextCompressionAdvisorManualTest 同构的上下文:历史轮含工具调用 + 本轮。 */
    private static List<Message> buildContext(String systemText) {
        List<Message> msgs = new ArrayList<>();
        msgs.add(new SystemMessage(systemText));
        msgs.add(new UserMessage("历史问题 " + "x".repeat(600)));
        msgs.add(AssistantMessage.builder().content("")
                .toolCalls(List.of(new AssistantMessage.ToolCall("c1", "function", "read_file", "{}")))
                .build());
        msgs.add(ToolResponseMessage.builder()
                .responses(List.of(new ToolResponseMessage.ToolResponse("c1", "read_file", "y".repeat(600))))
                .build());
        msgs.add(AssistantMessage.builder().content("历史最终回复 " + "x".repeat(600)).build());
        msgs.add(new UserMessage("本轮问题 " + "x".repeat(300)));
        msgs.add(AssistantMessage.builder().content("本轮回复 " + "x".repeat(300)).build());
        return msgs;
    }

    private static ChatClientRequest buildRequest(List<Message> messages) {
        return ChatClientRequest.builder()
                .prompt(new Prompt(messages))
                .context(Map.of())
                .build();
    }

    private static ExecContext mockExec(String taskId, long window) {
        ExecContext exec = mock(ExecContext.class);
        when(exec.subjectId()).thenReturn(taskId);
        ModelConfig snapshot = mock(ModelConfig.class);
        when(snapshot.contextWindowTokens()).thenReturn(window);
        when(exec.snapshot()).thenReturn(snapshot);
        return exec;
    }

    private static AgentContext mockAgent(ExecContext exec) {
        AgentContext a = mock(AgentContext.class);
        when(a.execution()).thenReturn(exec);
        when(a.agentId()).thenReturn("main");
        when(a.currentModel()).thenReturn("test-model");
        when(a.lastModel()).thenReturn(null);
        when(a.lastRound()).thenReturn(null);
        when(a.fullViewEstTokens()).thenReturn(0L);
        when(a.emitter()).thenReturn(mock(EventEmitter.class));
        return a;
    }

    private static Limits mockLimits(boolean enabled) {
        Limits limits = mock(Limits.class);
        when(limits.contextCompressionEnabled()).thenReturn(enabled);
        when(limits.contextTriggerRatio()).thenReturn(0.95);
        when(limits.contextTargetRatio()).thenReturn(0.50);
        when(limits.contextSafetyRatio()).thenReturn(1.0);
        when(limits.contextToolReserveTokens()).thenReturn(1024L);
        when(limits.contextMaxToolResultChars()).thenReturn(40000);
        when(limits.contextOffsetEnabled()).thenReturn(false);
        when(limits.contextSummaryEnabled()).thenReturn(false);
        return limits;
    }

    /** 捕获 advisor 发给下游(模型)的 instructions。 */
    private static List<Message> send(ContextCompressionAdvisor advisor, ChatClientRequest request) {
        AtomicReference<ChatClientRequest> captured = new AtomicReference<>();
        CallAdvisorChain chain = mock(CallAdvisorChain.class);
        when(chain.nextCall(any(ChatClientRequest.class))).thenAnswer(inv -> {
            captured.set(inv.getArgument(0));
            return mock(org.springframework.ai.chat.client.ChatClientResponse.class);
        });
        advisor.adviseCall(request, chain);
        ChatClientRequest sent = captured.get();
        assertNotNull(sent, "请求应传给下游");
        return sent.prompt().getInstructions();
    }

    @Test
    void baselineSurvivesIntoNextRun() {
        CompressionBaselineStore store = new CompressionBaselineStore(tempDir);

        // ---- run1:手动压缩(inline 胶囊登记),基线落盘 ----
        ManualCompressRegistry registry = new ManualCompressRegistry();
        registry.mark("task-1");
        AgentContext a1 = mockAgent(mockExec("task-1", 1_000_000));
        ContextCompressionAdvisor advisor1 = new ContextCompressionAdvisor(
                a1, mockLimits(true), null, null, null, registry, store);
        List<Message> context1 = buildContext("system prompt");
        List<Message> sent1 = send(advisor1, buildRequest(context1));
        assertFalse(registry.has("task-1"), "手动请求一次性消费");
        assertTrue(sent1.toString().contains(ContextCompressor.PLACEHOLDER), "run1 应压缩");
        assertTrue(Files.isRegularFile(tempDir.resolve("compression").resolve("main.json")),
                "压缩后基线应落盘");

        // ---- run2:全新 advisor 实例(模拟每 run 重建链),会话全量重建 + 追加新输入 ----
        AgentContext a2 = mockAgent(mockExec("task-1", 1_000_000));
        ContextCompressionAdvisor advisor2 = new ContextCompressionAdvisor(
                a2, mockLimits(true), null, null, null, null, store);
        List<Message> context2 = new ArrayList<>(context1);
        context2.add(new UserMessage("下一条新消息"));
        List<Message> sent2 = send(advisor2, buildRequest(context2));

        // 恢复生效:发送视图是「基线 + delta」,不是全量
        assertTrue(sent2.toString().contains(ContextCompressor.PLACEHOLDER),
                "run2 首个请求应恢复持久基线(历史工具调用仍被占位)");
        assertTrue(sent2.stream().noneMatch(m -> m instanceof ToolResponseMessage),
                "已压缩的历史工具结果不应回传");
        assertTrue(sent2.toString().contains("下一条新消息"), "新增 delta 应拼接在基线之后");
        assertTrue(sent2.get(0).getText().contains("早期上下文已被压缩"), "压缩提示每轮注入");
        assertTrue(sent2.size() < context2.size() + 1,
                "发送视图应远小于全量(" + context2.size() + "+hint):实际 " + sent2.size());
    }

    @Test
    void staleBaselineFallsBackToFullView() {
        CompressionBaselineStore store = new CompressionBaselineStore(tempDir);

        // run1:压缩落盘(absorbed=7, system=1)
        ManualCompressRegistry registry = new ManualCompressRegistry();
        registry.mark("task-2");
        ContextCompressionAdvisor advisor1 = new ContextCompressionAdvisor(
                mockAgent(mockExec("task-2", 1_000_000)), mockLimits(true), null, null, null, registry, store);
        send(advisor1, buildRequest(buildContext("system prompt")));
        assertTrue(Files.isRegularFile(tempDir.resolve("compression").resolve("main.json")));

        // run2:会话被编辑截断(全量缩到 4 条)→ 基线失效,退回全量(宁全勿错),文件清除
        ContextCompressionAdvisor advisor2 = new ContextCompressionAdvisor(
                mockAgent(mockExec("task-2", 1_000_000)), mockLimits(true), null, null, null, null, store);
        List<Message> truncated = new ArrayList<>();
        truncated.add(new SystemMessage("system prompt"));
        truncated.add(new UserMessage("编辑后的消息"));
        truncated.add(AssistantMessage.builder().content("回复").build());
        List<Message> sent2 = send(advisor2, buildRequest(truncated));

        assertFalse(sent2.toString().contains(ContextCompressor.PLACEHOLDER), "失效基线不应恢复");
        assertEquals(truncated.size(), sent2.size(), "退回全量发送");
        assertFalse(Files.isRegularFile(tempDir.resolve("compression").resolve("main.json")),
                "失效基线文件应被清除");
    }

    @Test
    void systemHeadRefreshedOnRestore() {
        CompressionBaselineStore store = new CompressionBaselineStore(tempDir);

        // run1:头部 system "skill 清单 v1",压缩落盘(头部不入基线)
        ManualCompressRegistry registry = new ManualCompressRegistry();
        registry.mark("task-3");
        ContextCompressionAdvisor advisor1 = new ContextCompressionAdvisor(
                mockAgent(mockExec("task-3", 1_000_000)), mockLimits(true), null, null, null, registry, store);
        send(advisor1, buildRequest(buildContext("skill 清单 v1")));

        // run2:skill 清单已变化("v2")→ 恢复时头部应取本次 run 最新文本
        ContextCompressionAdvisor advisor2 = new ContextCompressionAdvisor(
                mockAgent(mockExec("task-3", 1_000_000)), mockLimits(true), null, null, null, null, store);
        List<Message> context2 = new ArrayList<>(buildContext("skill 清单 v2"));
        context2.add(new UserMessage("下一条新消息"));
        List<Message> sent2 = send(advisor2, buildRequest(context2));

        assertEquals("skill 清单 v2", sent2.get(1).getText(),
                "头部 system 应为本次 run 最新注入,而非基线冻结的旧文本");
        assertTrue(sent2.toString().contains(ContextCompressor.PLACEHOLDER), "基线尾部照常恢复");
        assertTrue(sent2.toString().contains("下一条新消息"), "delta 边界换算正确,新消息拼接");
    }

    @Test
    void autoCompressionAlsoPersistsBaseline() {
        CompressionBaselineStore store = new CompressionBaselineStore(tempDir);

        // 大历史(3×3000 字符)保证 bytes/3 粗估必超小窗口触发阈值
        List<Message> bigContext = new ArrayList<>();
        bigContext.add(new SystemMessage("system prompt"));
        bigContext.add(new UserMessage("历史问题 " + "x".repeat(3000)));
        bigContext.add(AssistantMessage.builder().content("")
                .toolCalls(List.of(new AssistantMessage.ToolCall("c1", "function", "read_file", "{}")))
                .build());
        bigContext.add(ToolResponseMessage.builder()
                .responses(List.of(new ToolResponseMessage.ToolResponse("c1", "read_file", "y".repeat(3000))))
                .build());
        bigContext.add(AssistantMessage.builder().content("历史最终回复 " + "x".repeat(3000)).build());
        bigContext.add(new UserMessage("本轮问题 " + "x".repeat(300)));
        bigContext.add(AssistantMessage.builder().content("本轮回复 " + "x".repeat(300)).build());

        // run1:自动压缩(窗口 2000 → 触发阈值 ~1900)
        ContextCompressionAdvisor advisor1 = new ContextCompressionAdvisor(
                mockAgent(mockExec("task-4", 2_000)), mockLimits(true), null, null, null, null, store);
        List<Message> sent1 = send(advisor1, buildRequest(bigContext));
        assertTrue(sent1.stream().noneMatch(m -> m instanceof ToolResponseMessage),
                "超阈值应自动压缩(工具结果不回传)");
        assertTrue(Files.isRegularFile(tempDir.resolve("compression").resolve("main.json")),
                "自动压缩同样落盘");

        // run2:恢复 + 增长的新消息(仍在阈值内)→ 以压缩视图发送
        ContextCompressionAdvisor advisor2 = new ContextCompressionAdvisor(
                mockAgent(mockExec("task-4", 2_000)), mockLimits(true), null, null, null, null, store);
        List<Message> context2 = new ArrayList<>(bigContext);
        context2.add(new UserMessage("下一条新消息"));
        List<Message> sent2 = send(advisor2, buildRequest(context2));
        assertTrue(sent2.stream().noneMatch(m -> m instanceof ToolResponseMessage),
                "run2 应以恢复的压缩视图发送,不回传全量");
        assertTrue(sent2.toString().contains("下一条新消息"), "新增消息照常拼接");
    }
}
