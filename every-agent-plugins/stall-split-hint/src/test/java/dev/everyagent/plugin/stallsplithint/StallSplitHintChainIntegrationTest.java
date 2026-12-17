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
import dev.everyagent.plugin.api.spi.TokenEstimator;
import dev.everyagent.plugin.modellengthguard.ModelLengthGuardAdvisor;
import dev.everyagent.worker.agent.FirstChunkWatchdogAdvisor;
import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.client.ChatClientRequest;
import org.springframework.ai.chat.client.ChatClientResponse;
import org.springframework.ai.chat.client.advisor.ToolCallingAdvisor;
import org.springframework.ai.chat.client.advisor.api.StreamAdvisor;
import org.springframework.ai.chat.client.advisor.api.StreamAdvisorChain;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.Message;
import org.springframework.ai.chat.messages.SystemMessage;
import org.springframework.ai.chat.messages.UserMessage;
import org.springframework.ai.chat.metadata.ChatGenerationMetadata;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.model.Generation;
import org.springframework.ai.chat.prompt.Prompt;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.test.StepVerifier;

import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 跨插件链路集成测试(§14.9 红线第 9 条唯一例外:插件以 test scope 依赖 worker 主 jar
 * 与 sibling 插件 jar,复用真实生产 advisor;test 依赖不进插件产物)。
 *
 * <p><b>复现的形态</b>(2026-12 事故):模型流连续 2+ 波零 chunk 哑死,瞬时错误重试原样重放,
 * 早期版本甚至因 length-guard 与首帧看门狗的 120s 定时器竞态让错误退化为裸英文
 * {@code TimeoutException ('peek')} 耗尽后任务失败。A2 用例覆盖第二种哑流形态——
 * 「有输出若干 chunk 后停顿」:guard 未达上限收口分支包装为 {@link StallTimeoutException}
 * (中文诊断交重试),hint 将其与零 chunk 形态计入同一连续哑流计数器。
 *
 * <p><b>组合顺序镜像生产 advisor order(外 → 内)</b>:
 * <pre>
 *   retry-stub(+200,模拟 transient-error-retry 插件 TransientErrorRetryAdvisor)
 *     → ModelLengthGuardAdvisor(+300,真实,model-length-guard 插件)
 *       → StallSplitHintAdvisor(+450,真实,本插件)
 *         → FirstChunkWatchdogAdvisor(+550,真实,worker)
 *           → 波次模型流桩(最内层「模型 HTTP 调用」)
 * </pre>
 * 生产链是 DefaultAroundAdvisorChain 按 order 外→内遍历 + Deque.pop 一次性消费;
 * 本测试手动按序嵌套 adviseStream 构造等价链(嵌套顺序即遍历顺序),{@code copy(advisor)}
 * 复刻「返回本 advisor 之后的 fresh 链」语义——桩链无成员列表,等价实现为新实例
 * (无状态,行为与 fresh Deque 相同)。retry 层取舍:真实 TransientErrorRetryAdvisor 在
 * sibling 插件 transient-error-retry 内,为避免插件间产品依赖扩散,本测试以
 * <b>简单重订 stub</b> 模拟其流式核心手法({@code original.copy(this)} fresh 链重订 +
 * TimeoutException 系可重试判定 + fixed 退避),其防重复护栏(已下发信号不重试)与本链路
 * 无关——首帧超时波恒为零信号——故不复刻;watchdog / length-guard / hint 三者均为真实类。
 *
 * <p>时序:看门狗首帧窗口 100ms、length-guard stall 100ms、退避 fixed 10ms——每波
 * ~110ms,两用例合计 &lt; 1s;{@code Flux.never()} 挂住的订阅由看门狗 timeout(100ms)
 * 取消收口,verify 另加 15s 上限兜底,测试自身不可能挂死。
 */
class StallSplitHintChainIntegrationTest {

    /** 提示文案锚点(与 StallSplitHintAdvisor 静态文案一致)。 */
    private static final String HINT_ANCHOR = "【系统提示·输出策略】";

    /** verify 整体上限(秒级;正常路径 ~0.3s,兜底防挂死)。 */
    private static final Duration VERIFY_TIMEOUT = Duration.ofSeconds(15);

    // ================================================================
    // A. 自愈路径:两波零 chunk 哑死 → 计数激活 → 第 3 波注入提示后正常完成
    // ================================================================

    /**
     * 波次脚本:第 1-2 波 {@code Flux.never()}(零 chunk 永挂,看门狗 100ms 判首帧超时),
     * 第 3 波起捕获请求并返回一个正常 chunk 后 complete。
     * <ul>
     *   <li><b>回归哨兵(180f9c6d)</b>:到达 retry 层的两波错误类型必须是
     *       {@link FirstChunkTimeoutException} 子类实例而非裸 {@link TimeoutException}——
     *       若 length-guard 与看门狗的定时器竞态复活(外层 120s 单参 timeout 先炸),
     *       本断言立即失败;</li>
     *   <li>第 3 波请求被捕获,最后一条 instruction 是含锚点的 SystemMessage;</li>
     *   <li>恰好落盘一条持久 stall_hint 事件,内容含「连续 2 次」;</li>
     *   <li>整链 complete,无未处理错误。</li>
     * </ul>
     */
    @Test
    void twoSilentWavesThenHintInjectedWaveSucceeds() {
        List<EmitEvent> events = new ArrayList<>();
        List<ChatClientResponse> received = new ArrayList<>();

        WaveModelStub model = WaveModelStub.stallFirstWaves(2);
        SimpleRetryStub retry = new SimpleRetryStub(2, 10);
        StreamAdvisorChain chain = buildChain(agentContextWithEvents(events), model, retry);

        StepVerifier.create(chain.nextStream(request()))
                .thenConsumeWhile(r -> {
                    received.add(r);
                    return true;
                })
                .verifyComplete();

        // --- 波次与错误类型哨兵 ---
        assertEquals(3, model.waves(), "共 3 波:两波哑死 + 一波成功");
        assertEquals(2, model.waveErrors.size(), "两波错误到达 retry 层并被消费");
        for (Throwable e : model.waveErrors) {
            FirstChunkTimeoutException fct = assertInstanceOf(FirstChunkTimeoutException.class, e,
                    "180f9c6d 回归哨兵:零 chunk 静默必须以 FirstChunkTimeoutException 告终"
                            + "(裸 TimeoutException = 看门狗与 length-guard 定时器竞态复活)");
            assertNotEquals(TimeoutException.class, fct.getClass(), "不得是裸 TimeoutException");
            assertTrue(fct.getMessage().contains("首帧超时"), "错误消息可读中文");
        }

        // --- 注入断言:第 3 波请求末尾是锚点 SystemMessage,前两波未注入 ---
        assertEquals(3, model.captured.size(), "三波请求均到达最内层模型桩");
        assertNoHint(model.captured.get(0), "第 1 波未注入");
        assertNoHint(model.captured.get(1), "第 2 波未注入");
        Message last = model.captured.get(2).prompt().getInstructions()
                .get(model.captured.get(2).prompt().getInstructions().size() - 1);
        SystemMessage hint = assertInstanceOf(SystemMessage.class, last,
                "提示必须是 instructions 末尾一条 SystemMessage");
        assertTrue(hint.getText().contains(HINT_ANCHOR), "提示文案锚点");
        assertInstanceOf(UserMessage.class, model.captured.get(2).prompt().getInstructions().get(0),
                "原有消息保留在前(提示只追加)");

        // --- 持久事件:恰好一条 stall_hint ---
        assertEquals(1, events.size(), "激活迁移恰好落盘一条持久 stall_hint");
        EmitEvent hint0 = events.get(0);
        assertEquals("stall_hint", hint0.kind(), "事件 kind 契约");
        assertTrue(hint0.persist(), "必须是持久事件(落盘)");
        assertTrue(hint0.summary().contains("连续 2 次"), "内容含实际连续超时波数");

        assertEquals(1, received.size(), "第 3 波一个正常 chunk 后 complete");
    }

    // ================================================================
    // A2. stall 自愈路径:两波「有输出后停顿」→ StallTimeoutException 计数激活
    //     → 第 3 波注入提示后正常完成
    // ================================================================

    /**
     * 波次脚本:第 1-2 波「发 3 个含正文文本的 chunk 后 {@code Flux.never()}」(有输出后
     * 停顿;guard stall 计时 100ms / 看门狗首帧后间隔计时 100ms 谁先到,错误经 guard 未达
     * 上限分支一律包装为 {@link StallTimeoutException}),第 3 波正常。
     * <ul>
     *   <li>到达 retry 层的两波错误类型必须是 {@link StallTimeoutException}(不再裸透传英文
     *       {@code TimeoutException}),message 为含「输出停顿」的中文诊断,cause 保留原始
     *       超时异常;</li>
     *   <li>hint 按 StallTimeoutException 计数达阈值:第 3 波请求末尾是含锚点的 SystemMessage,
     *       前两波未注入;</li>
     *   <li>恰好落盘一条持久 stall_hint 事件(内容含「连续 2 次」);</li>
     *   <li>整链 complete,7 个 chunk 全部下发(两波各 3 + 第 3 波 1)。</li>
     * </ul>
     * <p><b>装配差异</b>:本用例链序为 retry → <b>hint → guard</b> → watchdog(其余用例镜像
     * 生产 order 为 retry → guard → hint → watchdog)。原因:生产链里 guard(+300)在
     * hint(+450)外侧,guard 自身 stall 计时产生的异常在 hint 内侧之后才生成、不再穿回
     * hint 位置;本用例为验证「hint 把 StallTimeoutException 计入同一连续哑流计数器」这一
     * 设计契约,把 hint 装配在 guard 外侧使 guard 包装出的 StallTimeoutException 向外传播时
     * 穿过 hint 的 doOnError——信号序等价于「STALL 异常产生于 hint 内侧」的链路。
     */
    @Test
    void twoOutputStallWavesThenHintInjectedWaveSucceeds() {
        List<EmitEvent> events = new ArrayList<>();
        List<ChatClientResponse> received = new ArrayList<>();

        WaveModelStub model = WaveModelStub.outputStallFirstWaves(2);
        SimpleRetryStub retry = new SimpleRetryStub(2, 10);
        StreamAdvisorChain chain = buildChain(agentContextWithEvents(events), model, retry, true);

        StepVerifier.create(chain.nextStream(request()))
                .thenConsumeWhile(r -> {
                    received.add(r);
                    return true;
                })
                .verifyComplete();

        // --- 波次与错误类型:StallTimeoutException 类型化 ---
        assertEquals(3, model.waves(), "共 3 波:两波有输出后停顿 + 一波成功");
        assertEquals(2, model.waveErrors.size(), "两波错误到达 retry 层并被消费");
        for (Throwable e : model.waveErrors) {
            StallTimeoutException ste = assertInstanceOf(StallTimeoutException.class, e,
                    "有输出后停顿必须以 StallTimeoutException 告终(不再裸透传英文 TimeoutException)");
            assertTrue(ste.getMessage().contains("输出停顿"), "错误消息为中文诊断(含「输出停顿」)");
            assertInstanceOf(TimeoutException.class, ste.getCause(), "cause 为原始 TimeoutException 同一实例");
            assertFalse(ste.getCause() instanceof StallTimeoutException, "cause 是被包装的原始异常,非同类壳");
            assertFalse(ste.getCause() instanceof FirstChunkTimeoutException, "与本类型互斥:cause 非 FirstChunkTimeoutException");
        }

        // --- 注入断言:第 3 波请求末尾是锚点 SystemMessage,前两波未注入 ---
        assertEquals(3, model.captured.size(), "三波请求均到达最内层模型桩");
        assertNoHint(model.captured.get(0), "第 1 波未注入");
        assertNoHint(model.captured.get(1), "第 2 波未注入");
        Message last = model.captured.get(2).prompt().getInstructions()
                .get(model.captured.get(2).prompt().getInstructions().size() - 1);
        SystemMessage hint = assertInstanceOf(SystemMessage.class, last,
                "提示必须是 instructions 末尾一条 SystemMessage");
        assertTrue(hint.getText().contains(HINT_ANCHOR), "提示文案锚点");

        // --- 持久事件:恰好一条 stall_hint ---
        assertEquals(1, events.size(), "激活迁移恰好落盘一条持久 stall_hint");
        EmitEvent hint0 = events.get(0);
        assertEquals("stall_hint", hint0.kind(), "事件 kind 契约");
        assertTrue(hint0.persist(), "必须是持久事件(落盘)");
        assertTrue(hint0.summary().contains("连续 2 次"), "内容含实际连续哑流波数");

        assertEquals(7, received.size(), "两波各 3 个停顿前 chunk + 第 3 波 1 个正常 chunk");
    }

    // ================================================================
    // B. 耗尽路径:全部波次永挂,重试耗尽后错误对外传播且可读
    // ================================================================

    /**
     * 波次脚本:所有波 {@code Flux.never()},maxRetries=2 → 共 3 波,耗尽后原错误上抛。
     * 断言:错误类型 {@link FirstChunkTimeoutException}、message 含可读中文「首帧超时」
     * (用户可见错误不再是裸英文 {@code TimeoutException ('peek')});激活期内 stall_hint
     * 事件仍恰好一条(不因第 3 波错误重发)。
     */
    @Test
    void allWavesStallExhaustsRetriesWithReadableError() {
        List<EmitEvent> events = new ArrayList<>();

        WaveModelStub model = WaveModelStub.alwaysStall();
        SimpleRetryStub retry = new SimpleRetryStub(2, 10);
        StreamAdvisorChain chain = buildChain(agentContextWithEvents(events), model, retry);

        StepVerifier.create(chain.nextStream(request()))
                .verifyErrorSatisfies(e -> {
                    FirstChunkTimeoutException fct = assertInstanceOf(FirstChunkTimeoutException.class, e,
                            "耗尽后对外传播的必须是 FirstChunkTimeoutException");
                    assertNotEquals(TimeoutException.class, fct.getClass(), "不得是裸 TimeoutException");
                    assertTrue(fct.getMessage().contains("首帧超时"),
                            "用户可见错误含可读中文,而非裸英文 'peek'");
                });

        assertEquals(3, model.waves(), "1 次原始 + 2 次重试 = 3 波");
        assertEquals(3, model.waveErrors.size(), "每波错误都被 retry 层消费后耗尽");
        assertEquals(1, events.size(), "激活期内恰好一条持久 stall_hint(不重发)");
        assertEquals("stall_hint", events.get(0).kind());
    }

    // ================================================================
    // 链装配(镜像生产 order 的手动嵌套)
    // ================================================================

    /**
     * 从内向外包裹,得到等价于生产 DefaultAroundAdvisorChain 遍历顺序的顶层链:
     * retry-stub(+200) → length-guard(+300) → hint(+450) → watchdog(+550) → 模型流桩。
     * 每层的 LayerChain.nextStream 委托内层 advisor.adviseStream——嵌套结构即生产遍历顺序。
     */
    private static StreamAdvisorChain buildChain(AgentContext a, WaveModelStub model,
            SimpleRetryStub retry) {
        return buildChain(a, model, retry, false);
    }

    /**
     * 同上,{@code hintOutsideGuard=true} 时装配为 retry → hint → guard → watchdog → 模型流桩:
     * guard 在 hint 内侧,guard 包装出的 StallTimeoutException 向外传播时穿过 hint 的
     * doOnError(供 stall 自愈路径用例验证 hint 对该类型的计数——见其 javadoc 装配差异说明)。
     */
    private static StreamAdvisorChain buildChain(AgentContext a, WaveModelStub model,
            SimpleRetryStub retry, boolean hintOutsideGuard) {
        // 最内层:watchdog(+550) 紧贴模型流桩
        FirstChunkWatchdogAdvisor watchdog = new FirstChunkWatchdogAdvisor(100, 100);
        StreamAdvisorChain chain = new LayerChain(
                (req, inner) -> watchdog.adviseStream(req, inner), model);
        StallSplitHintAdvisor hint = new StallSplitHintAdvisor(a, new StubWorkerConfig(2));
        ModelLengthGuardAdvisor guard = new ModelLengthGuardAdvisor(
                a, new StubWorkerConfig(2), STUB_ESTIMATOR);
        // guard(+300):stallMs=100(只对首帧之后计时,180f9c6d 语义)
        if (hintOutsideGuard) {
            chain = new LayerChain((req, inner) -> guard.adviseStream(req, inner), chain);
            // hint(+450):装配在 guard 之外(装配差异理由见 stall 自愈用例 javadoc)
            chain = new LayerChain((req, inner) -> hint.adviseStream(req, inner), chain);
        } else {
            // hint(+450):压缩之内、限流之外(生产序)
            chain = new LayerChain((req, inner) -> hint.adviseStream(req, inner), chain);
            chain = new LayerChain((req, inner) -> guard.adviseStream(req, inner), chain);
        }
        // retry-stub(+200):最外层;每波错误回填到模型桩的哨兵列表供断言
        model.waveErrors = retry.waveErrors;
        chain = new LayerChain((req, inner) -> retry.adviseStream(req, inner), chain);
        return chain;
    }

    /**
     * 单层链:nextStream 委托内层逻辑;copy 复刻 DefaultAroundAdvisorChain.copy(advisor)
     * 「返回本 advisor 之后的 fresh 链」语义——本桩无成员列表,等价实现 = 新实例
     * (advisors 各自持有 per-run/per-subscription 状态,链对象本身无状态,fresh 与重放等价)。
     * 链底 terminal(模型流桩)的 copy 亦返回自身等价新实例,每次 nextStream 记新一波。
     */
    private record LayerChain(
            java.util.function.BiFunction<ChatClientRequest, StreamAdvisorChain,
                    Flux<ChatClientResponse>> next,
            StreamAdvisorChain terminal) implements StreamAdvisorChain {

        @Override
        public Flux<ChatClientResponse> nextStream(ChatClientRequest request) {
            return next.apply(request, terminal);
        }

        @Override
        public List<StreamAdvisor> getStreamAdvisors() {
            return List.of(); // 桩:链成员不被读取
        }

        @Override
        public StreamAdvisorChain copy(StreamAdvisor after) {
            return new LayerChain(next, terminal); // fresh 等价链(生产语义:advisor 之后的全新链)
        }
    }

    // ================================================================
    // 波次模型流桩(最内层「模型 HTTP 调用」)与 retry-stub(+200)
    // ================================================================

    /**
     * 波次可编程模型流桩:terminal 链每次 nextStream = 一波(一次模型调用订阅)。
     * 第 ≤ stallWaves 波返回哑死流——{@code chunksBeforeStall}>0 时先发该数量的正文 chunk
     * 再接 {@code Flux.never()}(有输出后停顿;0 = 纯 {@code Flux.never()} 零 chunk 永挂,
     * 由看门狗 100ms timeout 取消收口),之后捕获请求并返回一个正常 chunk 后 complete。
     * alwaysStall 时全部哑死。
     * 每波到达本层前已被 length-guard/hint/watchdog 处理——捕获的请求即注入后的最终请求;
     * 波次错误经 length-guard/hint 透传、被 retry-stub 消费重订时记录到 waveErrors
     * (A 用例的类型哨兵数据源)。
     */
    private static final class WaveModelStub implements StreamAdvisorChain {
        final List<ChatClientRequest> captured = new CopyOnWriteArrayList<>();
        final AtomicInteger wave = new AtomicInteger();
        /** 每波到达 retry-stub 的错误(retry-stub 列表经 buildChain 回填引用;A 用例类型哨兵)。 */
        List<Throwable> waveErrors = new CopyOnWriteArrayList<>();
        final int stallWaves;
        final boolean alwaysStall;
        /** 哑死波先发的正文 chunk 数(0=纯 Flux.never() 零 chunk;>0=有输出后停顿形态)。 */
        final int chunksBeforeStall;

        private WaveModelStub(int stallWaves, boolean alwaysStall, int chunksBeforeStall) {
            this.stallWaves = stallWaves;
            this.alwaysStall = alwaysStall;
            this.chunksBeforeStall = chunksBeforeStall;
        }

        int waves() { return wave.get(); }

        /** 零 chunk 哑死形态:前 n 波 {@code Flux.never()} 永挂。 */
        static WaveModelStub stallFirstWaves(int n) { return new WaveModelStub(n, false, 0); }
        /** 全部波零 chunk 哑死。 */
        static WaveModelStub alwaysStall() { return new WaveModelStub(Integer.MAX_VALUE, true, 0); }
        /** 有输出后停顿形态:前 n 波各发 3 个正文 chunk 后挂起(guard stall 计时收口)。 */
        static WaveModelStub outputStallFirstWaves(int n) { return new WaveModelStub(n, false, 3); }

        @Override
        public Flux<ChatClientResponse> nextStream(ChatClientRequest request) {
            int w = wave.incrementAndGet();
            captured.add(request); // 每波(含哑死波)到达最内层的请求均捕获,供注入断言
            boolean stallWave = alwaysStall || w <= stallWaves;
            System.out.printf("[wave %d] 订阅模型流桩(%s)%n", w,
                    stallWave ? (chunksBeforeStall > 0
                            ? chunksBeforeStall + " 个正文 chunk 后停顿"
                            : "Flux.never 零 chunk 永挂") : "一个 chunk 后 complete");
            if (stallWave) {
                if (chunksBeforeStall > 0) {
                    List<ChatClientResponse> chunks = new ArrayList<>();
                    for (int i = 0; i < chunksBeforeStall; i++) {
                        chunks.add(textChunk("正文片段-" + i));
                    }
                    return Flux.fromIterable(chunks).concatWith(Flux.never());
                }
                return Flux.never(); // 订阅由看门狗 timeout(100ms) 取消,不留悬挂
            }
            return Flux.just(okChunk());
        }

        @Override
        public List<StreamAdvisor> getStreamAdvisors() { return List.of(); }

        @Override
        public StreamAdvisorChain copy(StreamAdvisor after) { return this; }
    }

    /**
     * 简单重订 stub(模拟 transient-error-retry 插件 TransientErrorRetryAdvisor 的流式核心):
     * TimeoutException 系错误(FirstChunkTimeoutException 是其子类,生产可重试判定同口径)
     * 按固定退避后经 {@code original.copy(this)} fresh 链重订;超过 maxRetries 原错误上抛
     * (耗尽路径)。每波错误记录到 {@code recordTo}(A 用例类型哨兵)。
     * 取舍:不复刻其防重复护栏与逐秒读秒——见类 javadoc。
     */
    private static final class SimpleRetryStub implements StreamAdvisor {
        private final int maxRetries;
        private final long backoffMs;
        /** 每波消费的错误(包内可见,buildChain 回填引用到模型桩哨兵列表)。 */
        final List<Throwable> waveErrors = new CopyOnWriteArrayList<>();

        SimpleRetryStub(int maxRetries, long backoffMs) {
            this.maxRetries = maxRetries;
            this.backoffMs = backoffMs;
        }

        @Override
        public String getName() { return "Simple Retry Stub"; }

        @Override
        public int getOrder() { return ToolCallingAdvisor.DEFAULT_ORDER + 200; }

        @Override
        public Flux<ChatClientResponse> adviseStream(ChatClientRequest request,
                StreamAdvisorChain chain) {
            StreamAdvisorChain original = chain;
            return attempt(request, original, new AtomicInteger(0));
        }

        private Flux<ChatClientResponse> attempt(ChatClientRequest request,
                StreamAdvisorChain original, AtomicInteger attempt) {
            return original.nextStream(request)
                    .onErrorResume(e -> {
                        if (!(e instanceof TimeoutException)) {
                            return Flux.error(e); // 与生产判定同口径:仅超时系重试
                        }
                        waveErrors.add(e);
                        int n = attempt.incrementAndGet();
                        if (n > maxRetries) {
                            System.out.printf("[retry] 第 %d 波仍超时,重试耗尽(%d/%d),原错误上抛%n",
                                    n, n - 1, maxRetries);
                            return Flux.error(e);
                        }
                        System.out.printf("[retry] 第 %d 波超时(%s),%dms 后 fresh 链重订(%d/%d)%n",
                                n, e.getClass().getSimpleName(), backoffMs, n, maxRetries);
                        return Mono.delay(Duration.ofMillis(backoffMs))
                                .flatMapMany(i -> attempt(request, original.copy(this), attempt));
                    });
        }
    }

    // ================================================================
    // 断言辅助与测试脚手架(实现 plugin-api 接口的等价桩,§14.9 纪律)
    // ================================================================

    private static void assertNoHint(ChatClientRequest request, String msg) {
        List<Message> instructions = request.prompt().getInstructions();
        assertTrue(instructions.stream().noneMatch(m ->
                        m instanceof SystemMessage s && s.getText().contains(HINT_ANCHOR)), msg);
    }

    private static ChatClientRequest request() {
        return new ChatClientRequest(new Prompt(List.of(new UserMessage("写一个超大文件"))), Map.of());
    }

    /** 正常正文 chunk(成功波)。 */
    private static ChatClientResponse okChunk() {
        AssistantMessage msg = AssistantMessage.builder().content("ok").build();
        Generation gen = new Generation(msg,
                ChatGenerationMetadata.builder().finishReason("STOP").build());
        return new ChatClientResponse(new ChatResponse(List.of(gen)), Map.of());
    }

    /** 含正文文本的 chunk(有输出后停顿形态用;tokens 计入 guard 自估但远未达预算上限)。 */
    private static ChatClientResponse textChunk(String content) {
        AssistantMessage msg = AssistantMessage.builder().content(content).build();
        Generation gen = new Generation(msg,
                ChatGenerationMetadata.builder().finishReason("STOP").build());
        return new ChatClientResponse(new ChatResponse(List.of(gen)), Map.of());
    }

    /** TokenEstimator 桩(参考 model-length-guard 测试桩的口径,4 字符 ≈ 1 token 简化式)。 */
    private static final TokenEstimator STUB_ESTIMATOR = new TokenEstimator() {
        @Override
        public long estimate(String text, String configId) {
            return text == null ? 0 : text.length() / 4;
        }
    };

    private static AgentContext agentContextWithEvents(List<EmitEvent> events) {
        return new StubAgentContext("a_test", "t_test", events);
    }

    /** WorkerConfig 等价桩:threshold=2、length-guard stallMs=100、lengthDisconnectMinTokens 兜底。 */
    private static final class StubWorkerConfig implements WorkerConfig {
        private final int threshold;

        StubWorkerConfig(int threshold) { this.threshold = threshold; }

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

    /** Limits 桩:看门狗窗口无关本桩(构造参数直传);length-guard 相关取集成时序值。 */
    private static final class StubLimits implements WorkerConfig.Limits {
        private final int stallHintThreshold;

        StubLimits(int stallHintThreshold) { this.stallHintThreshold = stallHintThreshold; }

        @Override public AdaptiveMaxTokens adaptiveMaxTokens() { return null; }
        @Override public int maxConcurrentTasks() { return 20; }
        @Override public long askTimeoutMs() { return 1_800_000; }
        @Override public long modelLengthStallMs() { return 100; }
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

    /** ExecContext 最小桩(仅日志/构造读 subjectId 与 snapshot().configId())。 */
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
            return event -> { events.add(event); return event.id(); };
        }
        @Override public String status() { return "running"; }
        @Override public boolean finished() { return false; }
        @Override public void finished(boolean finished) { }
        @Override public String lastText() { return ""; }
        @Override public List<Message> conversation() { return new ArrayList<>(); }
        @Override public org.springframework.ai.chat.model.ChatModel chatModel() { return null; }
        @Override public String currentModel() { return null; }
        @Override public Usage lastRound() { return null; }
        @Override public String lastModel() { return ""; }
        @Override public Usage usage() { return null; }
        @Override public AgentActivity activity() { return null; }
        @Override public void updateActivity(String reasoning, String content, String error) { }
        @Override public void resetForRerun() { }
        @Override public boolean claimTerminal(String status) { return true; }
    }
}
