package dev.everyagent.plugin.stallsplithint;

import dev.everyagent.plugin.api.agent.AgentActivity;
import dev.everyagent.plugin.api.agent.AgentContext;
import dev.everyagent.plugin.api.config.WorkerConfig;
import dev.everyagent.plugin.api.event.Usage;
import dev.everyagent.plugin.api.exception.FirstChunkTimeoutException;
import dev.everyagent.plugin.api.exception.StallTimeoutException;
import dev.everyagent.plugin.api.execution.ExecContext;
import dev.everyagent.plugin.api.model.EmitEvent;
import dev.everyagent.plugin.api.model.EventEmitter;
import dev.everyagent.plugin.api.model.ModelConfig;
import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.client.ChatClientRequest;
import org.springframework.ai.chat.client.ChatClientResponse;
import org.springframework.ai.chat.client.advisor.ToolCallingAdvisor;
import org.springframework.ai.chat.client.advisor.api.Advisor;
import org.springframework.ai.chat.client.advisor.api.StreamAdvisor;
import org.springframework.ai.chat.client.advisor.api.StreamAdvisorChain;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.Message;
import org.springframework.ai.chat.messages.SystemMessage;
import org.springframework.ai.chat.messages.UserMessage;
import org.springframework.ai.chat.metadata.ChatGenerationMetadata;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.model.Generation;
import org.springframework.ai.chat.prompt.Prompt;
import reactor.core.publisher.Flux;
import reactor.test.StepVerifier;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeoutException;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * {@link StallSplitHintAdvisor} 单测:连续首帧超时计数、激活迁移与注入、完成复位、
 * 非目标错误不计数、阈值禁用、持久事件恰好一条、Provider 元数据(pluginId/order)。
 *
 * <p>约束(§14.9):插件对 worker 任何 scope 零依赖,测试桩在本类内自建
 * (实现 plugin-api 接口的等价类),不引用 worker 的 AgentEntity/TaskEntry/WorkerProperties。
 *
 * <p><b>桩链一次性消费语义</b>:生产链(DefaultAroundAdvisorChain)的 nextStream 基于
 * Deque.pop() 只能消费一次,advisor 若自己重订必抛异常——本插件的纪律是绝不自己重订
 * (重试归外层 TransientErrorRetryAdvisor),桩链用 consumed 标记复刻该语义防回归。
 */
class StallSplitHintAdvisorTest {

    /** 提示文案锚点(与 Advisor 静态文案一致,断言注入存在性与位置)。 */
    private static final String HINT_ANCHOR = "【系统提示·输出策略】";

    // ================================================================
    // Provider 元数据
    // ================================================================

    @Test
    void providerMetadata() {
        StallSplitHintAdvisorProvider provider =
                new StallSplitHintAdvisorProvider(new StubWorkerConfig(2));
        assertEquals("builtin.stall-split-hint", provider.pluginId(), "pluginId 契约");
        assertEquals(ToolCallingAdvisor.DEFAULT_ORDER + 250, provider.order(),
                "retry(+200)内侧、guard(+300)外侧——guard 产生的 StallTimeoutException 穿本层被计数");
        // advisor 自身 order 与 provider 同值(AgentBuilder 按 provider 聚合、链按 advisor 重排)。
        Advisor advisor = provider.create(ctx());
        assertEquals(ToolCallingAdvisor.DEFAULT_ORDER + 250, advisor.getOrder(),
                "provider.order() 与 advisor.getOrder() 必须同值");
        assertEquals("Stall Split Hint Advisor", advisor.getName());
    }

    // ================================================================
    // 计数与注入
    // ================================================================

    /**
     * 场景:连续 2 波 FirstChunkTimeoutException(阈值 2)→ 第 2 波错误时激活;
     * 第 3 次订阅入口注入提示——请求 instructions 末尾出现【系统提示·输出策略】SystemMessage。
     */
    @Test
    void twoConsecutiveStallsActivateHintOnNextWave() {
        List<ChatClientRequest> captured = new ArrayList<>();
        AgentContext a = agentContextWithEvents(new ArrayList<>());

        StallSplitHintAdvisor advisor = new StallSplitHintAdvisor(a, new StubWorkerConfig(2));

        // 第 1 波:首帧超时(计数 1,未激活)
        waveError(advisor, captured, new FirstChunkTimeoutException("首帧超时 1"));
        assertEquals(0, injectedWaves(captured), "单波超时不注入");
        // 第 2 波:仍走原请求(首帧超时 2,激活迁移发生在此波错误回调)
        waveError(advisor, captured, new FirstChunkTimeoutException("首帧超时 2"));
        assertEquals(0, injectedWaves(captured), "激活发生在错误回调,本波入口已过,不注入");
        // 第 3 波(重试的下一波):入口注入提示
        waveError(advisor, captured, new FirstChunkTimeoutException("首帧超时 3"));
        assertEquals(1, injectedWaves(captured), "激活后的下一波入口应注入提示");

        // 注入位置:提示必须是 instructions 末尾一条 SystemMessage
        ChatClientRequest third = captured.get(2);
        List<Message> instructions = third.prompt().getInstructions();
        assertFalse(instructions.isEmpty(), "instructions 非空");
        Message last = instructions.get(instructions.size() - 1);
        assertInstanceOf(SystemMessage.class, last, "提示必须是 SystemMessage(不进会话内存)");
        assertTrue(((SystemMessage) last).getText().contains(HINT_ANCHOR), "提示文案锚点");
        assertTrue(((SystemMessage) last).getText().contains("此前已有 2 次"),
                "N 用实际计数值(激活时计数=2)");
        // 原有 instructions 保留在前(提示只追加,不裁剪)
        assertInstanceOf(UserMessage.class, instructions.get(0), "原有消息保留");
    }

    /** 场景:单波超时(计数 1 &lt; 阈值 2)→ 下一波不注入。 */
    @Test
    void singleStallDoesNotInject() {
        List<ChatClientRequest> captured = new ArrayList<>();
        StallSplitHintAdvisor advisor =
                new StallSplitHintAdvisor(agentContextWithEvents(new ArrayList<>()),
                        new StubWorkerConfig(2));
        waveError(advisor, captured, new FirstChunkTimeoutException("首帧超时 1"));
        waveOk(advisor, captured);
        assertEquals(0, injectedWaves(captured), "未达阈值不注入");
    }

    /**
     * 场景:成功 complete 复位——激活后一波 complete 归零;之后需重新连续达标才再激活
     * (重新走激活迁移、重新发事件)。
     */
    @Test
    void completeResetsCounterAndRequiresFreshStreak() {
        List<EmitEvent> events = new ArrayList<>();
        List<ChatClientRequest> captured = new ArrayList<>();
        StallSplitHintAdvisor advisor =
                new StallSplitHintAdvisor(agentContextWithEvents(events), new StubWorkerConfig(2));

        // 两波超时 → 激活(发事件 1)
        waveError(advisor, captured, new FirstChunkTimeoutException("1"));
        waveError(advisor, captured, new FirstChunkTimeoutException("2"));
        assertEquals(1, events.size());
        // 第三波 complete:复位
        waveOk(advisor, captured);
        // 第四波超时:计数从 0 重新起步(=1),不注入
        waveError(advisor, captured, new FirstChunkTimeoutException("4"));
        assertEquals(1, injectedWaves(captured), "复位后未重新达标,不注入");
        // 第五波超时:重新达标(=2),重新激活、重新发事件
        waveError(advisor, captured, new FirstChunkTimeoutException("5"));
        assertEquals(1, injectedWaves(captured), "本波入口未注入(激活在错误回调)");
        // 第六波:再次注入
        waveError(advisor, captured, new FirstChunkTimeoutException("6"));
        assertEquals(2, injectedWaves(captured), "重新激活后再次注入");
        // 两次激活各发一条事件:恰好 2 条持久 stall_hint
        assertEquals(2, events.size(), "每次激活期恰好一条持久事件");
    }

    /**
     * 场景:StallTimeoutException(有输出后停顿形态)单独连续 2 波(阈值 2)→ 第 2 波错误时
     * 激活;第 3 波入口注入提示——两种哑流形态共用同一计数器,StallTimeoutException 独立
     * 成串同样可达阈值。
     */
    @Test
    void stallTimeoutExceptionAloneActivatesHintOnNextWave() {
        List<ChatClientRequest> captured = new ArrayList<>();
        List<EmitEvent> events = new ArrayList<>();
        StallSplitHintAdvisor advisor =
                new StallSplitHintAdvisor(agentContextWithEvents(events), new StubWorkerConfig(2));

        waveError(advisor, captured, new StallTimeoutException("输出停顿 1"));
        assertEquals(0, injectedWaves(captured), "单波停顿不注入");
        waveError(advisor, captured, new StallTimeoutException("输出停顿 2"));
        assertEquals(0, injectedWaves(captured), "激活发生在错误回调,本波入口已过,不注入");
        assertEquals(1, events.size(), "两波停顿达阈值,激活迁移发一条持久事件");
        waveError(advisor, captured, new StallTimeoutException("输出停顿 3"));
        assertEquals(1, injectedWaves(captured), "激活后的下一波入口应注入提示");
        ChatClientRequest third = captured.get(2);
        Message last = third.prompt().getInstructions()
                .get(third.prompt().getInstructions().size() - 1);
        SystemMessage hint = assertInstanceOf(SystemMessage.class, last, "提示必须是 SystemMessage");
        assertTrue(hint.getText().contains(HINT_ANCHOR), "提示文案锚点");
        assertTrue(hint.getText().contains("此前已有 2 次"), "N 用实际计数值");
    }

    /**
     * 场景:两种形态混合各 1 波(共 2 波,阈值 2)也激活——FirstChunkTimeoutException(零
     * chunk 首帧超时)与 StallTimeoutException(有输出后停顿)计入同一连续哑流计数器。
     */
    @Test
    void mixedFirstChunkAndStallTimeoutsShareOneCounter() {
        List<ChatClientRequest> captured = new ArrayList<>();
        List<EmitEvent> events = new ArrayList<>();
        StallSplitHintAdvisor advisor =
                new StallSplitHintAdvisor(agentContextWithEvents(events), new StubWorkerConfig(2));

        waveError(advisor, captured, new FirstChunkTimeoutException("首帧超时 1"));
        waveError(advisor, captured, new StallTimeoutException("输出停顿 2"));
        assertEquals(1, events.size(), "混合形态共 2 波,同一计数器达标激活");
        // 第 3 波(此处用不计数错误模拟)入口注入提示
        waveError(advisor, captured, new java.io.IOException("无关错误"));
        assertEquals(1, injectedWaves(captured), "混合达标后的下一波入口注入提示");
    }

    /**
     * 场景:StallTimeoutException 激活后一波 complete 复位;之后需重新连续达标才再激活
     * (重新走激活迁移、重新发事件)——与 FirstChunkTimeoutException 形态同一复位语义。
     */
    @Test
    void completeAfterStallActivationRequiresFreshStreak() {
        List<EmitEvent> events = new ArrayList<>();
        List<ChatClientRequest> captured = new ArrayList<>();
        StallSplitHintAdvisor advisor =
                new StallSplitHintAdvisor(agentContextWithEvents(events), new StubWorkerConfig(2));

        waveError(advisor, captured, new StallTimeoutException("停 1"));
        waveError(advisor, captured, new StallTimeoutException("停 2"));
        assertEquals(1, events.size(), "首次激活发一条事件");
        waveOk(advisor, captured);
        assertEquals(1, injectedWaves(captured), "complete 波在激活态入口注入(随后复位)");
        waveError(advisor, captured, new StallTimeoutException("停 3"));
        assertEquals(1, injectedWaves(captured), "复位后未重新达标,不注入");
        waveError(advisor, captured, new StallTimeoutException("停 4"));
        assertEquals(2, events.size(), "重新达标(2 波)重新激活、重新发事件");
        waveError(advisor, captured, new StallTimeoutException("停 5"));
        assertEquals(2, injectedWaves(captured), "重新激活后的下一波再次注入");
    }

    /**
     * 场景:裸 TimeoutException(首帧后间隔超时)与 IOException 等其余错误一律不计数——
     * 混入多波后紧跟的首帧超时只按真实连续波数累计。
     */
    @Test
    void otherErrorsAreNotCounted() {
        List<ChatClientRequest> captured = new ArrayList<>();
        StallSplitHintAdvisor advisor =
                new StallSplitHintAdvisor(agentContextWithEvents(new ArrayList<>()),
                        new StubWorkerConfig(2));

        // 裸 TimeoutException 与 IOException 混两波:不计
        waveError(advisor, captured, new TimeoutException("首帧后间隔超时"));
        waveError(advisor, captured, new java.io.IOException("网络抖动"));
        // 一波真实首帧超时:计数 1,不注入
        waveError(advisor, captured, new FirstChunkTimeoutException("1"));
        // 若其他错误被误计数,此处计数已是 4 → 会注入;正确行为:仍不注入
        waveOk(advisor, captured);
        assertEquals(0, injectedWaves(captured), "其余错误不计数");
    }

    /** 场景:threshold=0 禁用——完全不注入、不计数、不发事件。 */
    @Test
    void thresholdZeroFullyDisabled() {
        List<EmitEvent> events = new ArrayList<>();
        List<ChatClientRequest> captured = new ArrayList<>();
        StallSplitHintAdvisor advisor =
                new StallSplitHintAdvisor(agentContextWithEvents(events), new StubWorkerConfig(0));
        for (int i = 0; i < 5; i++) {
            waveError(advisor, captured, new FirstChunkTimeoutException("波 " + i));
        }
        assertEquals(0, injectedWaves(captured), "禁用态不注入");
        assertEquals(0, events.size(), "禁用态不发事件");
    }

    /**
     * 场景:激活迁移恰好发一条持久 stall_hint 事件——后续波错误继续累计也不重发
     * (hintActive 已 true,compareAndSet 迁移失败),直至 complete 复位。
     */
    @Test
    void activationEmitsExactlyOnePersistentEvent() {
        List<EmitEvent> events = new ArrayList<>();
        StallSplitHintAdvisor advisor =
                new StallSplitHintAdvisor(agentContextWithEvents(events), new StubWorkerConfig(2));

        waveError(advisor, new ArrayList<>(), new FirstChunkTimeoutException("x"));
        assertEquals(0, events.size(), "未达标不发事件");
        waveError(advisor, new ArrayList<>(), new FirstChunkTimeoutException("x"));
        assertEquals(1, events.size(), "激活迁移恰好一条");
        waveError(advisor, new ArrayList<>(), new FirstChunkTimeoutException("x"));
        waveError(advisor, new ArrayList<>(), new FirstChunkTimeoutException("x"));
        waveError(advisor, new ArrayList<>(), new FirstChunkTimeoutException("x"));
        assertEquals(1, events.size(), "激活期内不重发");

        EmitEvent e = events.get(0);
        assertEquals("stall_hint", e.kind(), "事件 kind 契约");
        assertTrue(e.persist(), "必须是持久事件(落盘)");
        assertEquals(EmitEvent.Mode.REPLACE, e.mode());
        assertTrue(e.summary().contains("连续 2 次生成尝试长时间无任何输出"), "给用户看的中文描述含实际计数");
        assertTrue(e.summary().contains("已注入拆分写入提示"), "描述含动作说明");
        assertTrue(e.id() > 0, "SnowflakeId 由产生方分配");
    }

    // ================================================================
    // 波模拟(每个「波」= 一次 adviseStream 调用 + 新建一次性消费桩链)
    // ================================================================

    /** 错误波:错误必须原样上抛(同一实例,doOnError 不改变信号)。 */
    private static void waveError(StallSplitHintAdvisor advisor, List<ChatClientRequest> captured,
            Throwable error) {
        StepVerifier.create(advisor.adviseStream(request(), chain(Flux.error(error), captured)))
                .expectErrorMatches(e -> e == error)
                .verify();
    }

    /** 成功波:一帧正常下发后 complete(doOnComplete 复位逻辑触发)。 */
    private static void waveOk(StallSplitHintAdvisor advisor, List<ChatClientRequest> captured) {
        StepVerifier.create(advisor.adviseStream(request(), chain(Flux.just(okChunk()), captured)))
                .expectNextCount(1)
                .verifyComplete();
    }

    /** 注入了提示的波数(捕获请求中 instructions 末尾含提示锚点的个数)。 */
    private static int injectedWaves(List<ChatClientRequest> captured) {
        int n = 0;
        for (ChatClientRequest r : captured) {
            if (hasHint(r)) {
                n++;
            }
        }
        return n;
    }

    private static boolean hasHint(ChatClientRequest request) {
        if (request.prompt() == null) {
            return false;
        }
        List<Message> instructions = request.prompt().getInstructions();
        return !instructions.isEmpty()
                && instructions.get(instructions.size() - 1) instanceof SystemMessage sys
                && sys.getText().contains(HINT_ANCHOR);
    }

    // ================================================================
    // 测试脚手架(§14.9:自建桩,不依赖 worker)
    // ================================================================

    /**
     * 手写桩链:一次性消费语义(DefaultAroundAdvisorChain 的 Deque.pop() 复刻)——
     * 同一链实例第二次 nextStream 直接抛异常,advisor 若自己重订立即暴露;
     * 并捕获 advisor 实际传给链的请求(注入断言用)。
     */
    private static StreamAdvisorChain chain(Flux<ChatClientResponse> flux,
            List<ChatClientRequest> captured) {
        return new StreamAdvisorChain() {
            private boolean consumed = false;

            @Override
            public Flux<ChatClientResponse> nextStream(ChatClientRequest request) {
                if (consumed) {
                    throw new IllegalStateException(
                            "链一次性消费语义:advisor 不得二次 nextStream(重订归外层重试 advisor)");
                }
                consumed = true;
                captured.add(request);
                return flux;
            }

            @Override
            public List<StreamAdvisor> getStreamAdvisors() {
                return List.of(); // 桩:本 advisor 不读链成员
            }

            @Override
            public StreamAdvisorChain copy(StreamAdvisor advisor) {
                throw new IllegalStateException("桩链不支持 copy:本 advisor 不应重订");
            }
        };
    }

    /** 构造带一条用户消息的请求(生产链上 instructions 恒非空)。 */
    private static ChatClientRequest request() {
        return new ChatClientRequest(new Prompt(List.of(new UserMessage("写一个大文件"))), Map.of());
    }

    /** 构造一个正常正文 chunk(成功波用)。 */
    private static ChatClientResponse okChunk() {
        AssistantMessage msg = AssistantMessage.builder().content("ok").build();
        Generation gen = new Generation(msg,
                ChatGenerationMetadata.builder().finishReason("STOP").build());
        return new ChatClientResponse(new ChatResponse(List.of(gen)), Map.of());
    }

    /** 构造带事件收集 emitter 的 AgentContext 桩(事件进传入列表)。 */
    private static AgentContext agentContextWithEvents(List<EmitEvent> events) {
        return new StubAgentContext("a_test", "t_test", events);
    }

    /** AdvisorContext 最小桩(Provider.create 用;本测试直接 new advisor,仅元数据测试触达)。 */
    private static dev.everyagent.plugin.api.spi.AdvisorContext ctx() {
        AgentContext a = agentContextWithEvents(new ArrayList<>());
        return new StubAdvisorContext(a);
    }

    /** WorkerConfig 等价桩:只读 limits().stallHintThreshold(),其余域不触达。 */
    private static final class StubWorkerConfig implements WorkerConfig {
        private final int threshold;

        StubWorkerConfig(int threshold) {
            this.threshold = threshold;
        }

        @Override public Limits limits() { return new StubLimits(threshold); }
        @Override public Retry retry() { return null; }
        @Override public Sandbox sandbox() { return null; }
        @Override public Permissions permissions() { return null; }
        @Override public Git git() { return null; }
        @Override public Path resolveHomeDir() { return null; }
        @Override public Path resolveSandboxPersistentRoot() { return null; }
        @Override public Path resolveSkillsDir() { return null; }
        @Override public Path resolveRuntimeDir() { return null; }
    }

    /** Limits 桩:threshold 可配,其余取既有测试桩同款缺省。 */
    private static final class StubLimits implements WorkerConfig.Limits {
        private final int stallHintThreshold;

        StubLimits(int stallHintThreshold) {
            this.stallHintThreshold = stallHintThreshold;
        }

        @Override public AdaptiveMaxTokens adaptiveMaxTokens() { return null; }
        @Override public int maxConcurrentTasks() { return 20; }
        @Override public long askTimeoutMs() { return 1_800_000; }
        @Override public long modelLengthStallMs() { return 120_000; }
        @Override public long lengthDisconnectMinTokens() { return 32_768; }
        @Override public int stallHintThreshold() { return stallHintThreshold; }
        @Override public ModelRate modelRate() { return null; }
        @Override public boolean contextCompressionEnabled() { return true; }
        @Override public double contextTriggerRatio() { return 0.9; }
        @Override public double contextTargetRatio() { return 0.6; }
        @Override public double contextSafetyRatio() { return 0.1; }
        @Override public long contextToolReserveTokens() { return 16_384; }
        @Override public int contextMaxToolResultChars() { return 20_000; }
        @Override public boolean contextOffsetEnabled() { return true; }
        @Override public boolean contextSummaryEnabled() { return true; }
        @Override public int contextSummaryMaxTokens() { return 8_192; }
        @Override public double tokenEstimatorConvergenceThreshold() { return 0.05; }
        @Override public int tokenEstimatorConvergenceSamples() { return 20; }
        @Override public double tokenEstimatorDriftThreshold() { return 0.3; }
    }

    /** ExecContext 最小桩(仅日志读 subjectId)。 */
    private static final class StubExecContext implements ExecContext {
        @Override public String subjectId() { return "t_test"; }
        @Override public String workspaceRoot() { return "/tmp"; }
        @Override public String workspaceId() { return "w_1"; }
        @Override public ModelConfig snapshot() {
            return new ModelConfig("cfg", "openai", "http://localhost", "test-model", null);
        }
        @Override public EventEmitter emitter() { return e -> e.id(); }
        @Override public dev.everyagent.plugin.api.agent.AgentFactory agentFactory() { return null; }
        @Override public Map<String, Object> metadata() { return new HashMap<>(); }
        @Override public Path dataDir() { return Path.of("/tmp", "t_test"); }
        @Override public boolean terminal() { return false; }
        @Override public dev.everyagent.plugin.api.interaction.InteractionService interaction() { return null; }
        @Override public Map<String, dev.everyagent.plugin.api.agent.AgentContext> agents() { return new HashMap<>(); }
    }

    /** AgentContext 最小桩:emitter 收集事件供断言(与生产「agent 层包装 emitter」同形)。 */
    private static final class StubAgentContext implements AgentContext {
        private final String agentId;
        private final String title;
        private final List<EmitEvent> events;
        private final ExecContext task = new StubExecContext();

        StubAgentContext(String agentId, String title, List<EmitEvent> events) {
            this.agentId = agentId;
            this.title = title;
            this.events = events;
        }

        @Override public String agentId() { return agentId; }
        @Override public String title() { return title; }
        @Override public long createdAt() { return 0; }
        @Override public ExecContext execution() { return task; }
        @Override public EventEmitter emitter() {
            return event -> {
                events.add(event);
                return event.id();
            };
        }
        @Override public String status() { return "running"; }
        @Override public boolean finished() { return false; }
        @Override public void finished(boolean finished) { }
        @Override public String lastText() { return ""; }
        @Override public List<Message> conversation() { return new ArrayList<>(); }
        @Override public ChatModel chatModel() { return null; }
        @Override public String currentModel() { return null; }
        @Override public Usage lastRound() { return null; }
        @Override public String lastModel() { return ""; }
        @Override public Usage usage() { return null; }
        @Override public AgentActivity activity() { return null; }
        @Override public void updateActivity(String reasoning, String content, String error) { }
        @Override public void resetForRerun() { }
        @Override public boolean claimTerminal(String status) { return true; }
    }

    /** AdvisorContext 最小桩(仅 agentEntity() 槽位被 Provider.create 使用)。 */
    private static final class StubAdvisorContext implements dev.everyagent.plugin.api.spi.AdvisorContext {
        private final AgentContext agent;

        StubAdvisorContext(AgentContext agent) {
            this.agent = agent;
        }

        @Override public AgentContext agentEntity() { return agent; }
        @Override public String agentId() { return agent.agentId(); }
        @Override public String configId() { return "cfg"; }
        @Override public org.springframework.ai.model.tool.ToolCallingManager toolCallingManager() { return null; }
        @Override public String subjectId() { return "t_test"; }
        @Override public String workspaceRoot() { return "/tmp"; }
        @Override public String workspaceId() { return "w_1"; }
        @Override public ModelConfig snapshot() {
            return new ModelConfig("cfg", "openai", "http://localhost", "test-model", null);
        }
        @Override public EventEmitter emitter() { return e -> e.id(); }
        @Override public dev.everyagent.plugin.api.agent.AgentFactory agentFactory() { return null; }
        @Override public Map<String, Object> metadata() { return new HashMap<>(); }
        @Override public Path dataDir() { return Path.of("/tmp", "t_test"); }
        @Override public boolean terminal() { return false; }
        @Override public dev.everyagent.plugin.api.interaction.InteractionService interaction() { return null; }
        @Override public Map<String, dev.everyagent.plugin.api.agent.AgentContext> agents() { return new HashMap<>(); }
    }
}
