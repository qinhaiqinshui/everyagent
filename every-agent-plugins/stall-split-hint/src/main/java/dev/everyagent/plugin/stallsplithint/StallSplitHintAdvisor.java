package dev.everyagent.plugin.stallsplithint;

import dev.everyagent.plugin.api.agent.AgentContext;
import dev.everyagent.plugin.api.config.WorkerConfig;
import dev.everyagent.plugin.api.exception.FirstChunkTimeoutException;
import dev.everyagent.plugin.api.exception.StallTimeoutException;
import dev.everyagent.plugin.api.model.EmitEvent;
import dev.everyagent.plugin.api.proto.SnowflakeId;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.ai.chat.client.ChatClientRequest;
import org.springframework.ai.chat.client.ChatClientResponse;
import org.springframework.ai.chat.client.advisor.ToolCallingAdvisor;
import org.springframework.ai.chat.client.advisor.api.StreamAdvisor;
import org.springframework.ai.chat.client.advisor.api.StreamAdvisorChain;
import org.springframework.ai.chat.messages.Message;
import org.springframework.ai.chat.messages.SystemMessage;
import org.springframework.ai.chat.prompt.Prompt;
import reactor.core.publisher.Flux;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * 连续首帧超时拆分写入提示 advisor(红线:一个 advisor 只负责一个功能;语义定稿勿改设计)。
 *
 * <p>职责(单一):统计「连续哑流波数」,含两种形态——{@link FirstChunkTimeoutException}
 * (流订阅成功后零 chunk 哑死)与 {@link StallTimeoutException}(首帧后有输出、随后停顿,
 * model-length-guard 未达上限收口分支包装上抛),两者计入同一连续哑流计数器;达阈值后在
 * 重试的下一波请求 instructions 末尾注入一条
 * SystemMessage「拆分写入」提示,引导模型快速开始输出、把超大工具调用参数拆成
 * create_file 骨架 + update_file 分次追加——打破瞬时错误重试「原样重放-再哑死」的
 * 死循环。任何一次正常完成的尝试(流 complete)复位计数与激活状态。
 *
 * <p>只实现流式({@link StreamAdvisor}):agent 执行只走流式(参照 DialogInsertAdvisor
 * 先例,不实现 adviseCall)。
 *
 * <p>位置:order = {@link ToolCallingAdvisor#DEFAULT_ORDER} + 250——瞬时错误重试(+200)
 * 内侧、ModelLengthGuardAdvisor(+300)外侧。方向语义:低 order = 外层,异常自内向外传播。
 * 两种哑流异常源头均在更内层,传播时穿过本层被计数:{@code FirstChunkTimeoutException}
 * (TCA+550 看门狗,零 chunk)、{@code StallTimeoutException}(TCA+300 guard 的 stall 计时,
 * 有输出后停顿)。若本层位于 guard 内侧(如 +350/+450),guard 自身产生的 STE 在向外路径
 * 上不再经过本层,计数静默失效。guard 达上限收口的
 * {@code ModelLengthExhaustedException} 同样穿过本层但类型不匹配、不计数(预算耗尽归
 * adaptive-max-tokens 领地)。注入与压缩共存:+250 时本层先于压缩(+400)执行,压缩三阶段
 * (历史轮占位化/本轮前 50% 工具对裁剪/最旧历史轮删除)的对象均不含尾部独立
 * SystemMessage——注入不被裁掉。
 *
 * <p>状态机(per-run 实例字段,非 per-subscription——计数跨重试波持续):
 * <ul>
 *   <li><b>错误路径</b>:仅 {@code FirstChunkTimeoutException}/{@code StallTimeoutException}
 *       计数 +1(同一连续哑流计数器,两种哑流形态);达到阈值且
 *       {@code hintActive} 从 false→true(激活迁移)时发一条持久 {@code stall_hint}
 *       事件。其余错误(裸 {@code TimeoutException}、
 *       {@code ModelLengthExhaustedException}、网络/服务端错误等)一律不计数原样透传。
 *       错误必须继续向外传播(doOnError 不改变信号),重试由外层
 *       TransientErrorRetryAdvisor(+200)负责——本 advisor 绝不自己重订
 *       (Spring AI 2.0.1 的 advisor 链是一次性消费,重订只能走 original.copy,
 *       那是重试 advisor 的职责,不是本层的)。</li>
 *   <li><b>完成路径</b>:doOnComplete 归零计数、复位激活与事件标记——下次连续超时
 *       重新走激活迁移、重新发事件。</li>
 *   <li><b>注入</b>:入口(订阅前)若 {@code hintActive}(等价
 *       {@code consecutiveStalls>=threshold}),把提示 SystemMessage 追加到
 *       instructions 末尾并 mutate 新请求;提示<b>不进会话内存</b>(不调
 *       {@code conversation().add},与 DialogInsertAdvisor 的用户插入消息不同,
 *       本提示是单波策略指令,不是对话内容)。</li>
 * </ul>
 */
public class StallSplitHintAdvisor implements StreamAdvisor {

    private static final Logger log = LoggerFactory.getLogger(StallSplitHintAdvisor.class);

    /** 日志归属 + 事件发射(emit 走 {@code a.emitter()})。 */
    private final AgentContext a;
    /** worker 配置(读 {@code limits().stallHintThreshold()})。 */
    private final WorkerConfig props;

    /** 连续哑流波数(FirstChunkTimeoutException 与 StallTimeoutException 同一计数器;complete 归零)。 */
    private final AtomicInteger consecutiveStalls = new AtomicInteger(0);
    /** 激活标记:true = 提示已激活(等价 consecutiveStalls>=threshold),入口注入提示。 */
    private final AtomicBoolean hintActive = new AtomicBoolean(false);
    /** 持久事件已发标记:每次激活期恰好发一条 stall_hint(defensive,与激活迁移双闸)。 */
    private final AtomicBoolean hintEventEmitted = new AtomicBoolean(false);

    public StallSplitHintAdvisor(AgentContext a, WorkerConfig props) {
        this.a = a;
        this.props = props;
    }

    @Override
    public String getName() {
        return "Stall Split Hint Advisor";
    }

    @Override
    public int getOrder() {
        // retry(+200)内侧、guard(+300)外侧;Provider.order() 同值(见其 javadoc)。
        return ToolCallingAdvisor.DEFAULT_ORDER + 250;
    }

    @Override
    public Flux<ChatClientResponse> adviseStream(ChatClientRequest request, StreamAdvisorChain chain) {
        int threshold = props.limits().stallHintThreshold();
        if (threshold <= 0) {
            // 0 = 禁用:完全透传——不注入、不计数、不发事件(连 doOn* 钩子都不挂)。
            return chain.nextStream(request);
        }
        ChatClientRequest effective = request;
        if (hintActive.get()) {
            // 已激活:入口(订阅前)把提示追加到 instructions 末尾并 mutate 新请求。
            effective = injectHint(request, consecutiveStalls.get());
        }
        return chain.nextStream(effective)
                .doOnComplete(this::onComplete)
                .doOnError(error -> onError(error, threshold));
    }

    /**
     * 完成路径:任何一次正常完成的尝试都复位全部状态——计数归零、激活复位、事件标记复位。
     * 下次连续超时重新走激活迁移、重新发事件。
     */
    private void onComplete() {
        consecutiveStalls.set(0);
        hintActive.set(false);
        hintEventEmitted.set(false);
    }

    /**
     * 错误路径:{@code FirstChunkTimeoutException}/{@code StallTimeoutException} 计数 +1
     * (同一连续哑流计数器,两种形态:零 chunk 首帧超时 / 有输出后停顿透传);达到阈值且
     * 激活迁移 false→true 时发一条持久 {@code stall_hint} 事件。其余错误不计数。
     * <p>doOnError 是旁路观测,<b>不改变信号</b>——错误原样继续向外传播
     * (透传给 +400/+300/+200 各层),重试由外层 TransientErrorRetryAdvisor 负责。
     */
    private void onError(Throwable error, int threshold) {
        if (!(error instanceof FirstChunkTimeoutException)
                && !(error instanceof StallTimeoutException)) {
            // 裸 TimeoutException、ModelLengthExhaustedException、网络/服务端错误等:
            // 一律原样透传不计数。
            return;
        }
        int count = consecutiveStalls.incrementAndGet();
        boolean activated = count >= threshold
                && hintActive.compareAndSet(false, true)
                && hintEventEmitted.compareAndSet(false, true);
        if (activated) {
            // 激活迁移恰好一次:发一条持久事件(给用户看的中文描述)。
            String content = "连续 " + count + " 次生成尝试长时间无任何输出,"
                    + "已注入拆分写入提示(骨架+分次追加)";
            a.emitter().emit(EmitEvent.of(SnowflakeId.next(), "stall_hint", null, null,
                    content, null, null, null, EmitEvent.Mode.REPLACE));
            log.warn("任务 {} agent {} 连续 {} 波哑流达阈值 {},已激活拆分写入提示",
                    a.execution().subjectId(), a.agentId(), count, threshold);
        } else {
            log.debug("任务 {} agent {} 哑流计数 {}/{}",
                    a.execution().subjectId(), a.agentId(), count, threshold);
        }
    }

    /**
     * 注入手法(参照 DialogInsertAdvisor.inject):拷贝 instructions 列表,末尾追加
     * SystemMessage,再 mutate 新请求。提示只进本波请求,<b>不进会话内存</b>——
     * 不调 {@code conversation().add}。
     *
     * @param n 实际连续超时波数(提示文案里的 N 用实际计数值)
     */
    private ChatClientRequest injectHint(ChatClientRequest request, int n) {
        if (request.prompt() == null) {
            return request;
        }
        List<Message> instructions = new ArrayList<>(request.prompt().getInstructions());
        instructions.add(new SystemMessage(hintText(n)));
        return request.mutate()
                .prompt(new Prompt(instructions, request.prompt().getOptions()))
                .build();
    }

    /** 提示文案(静态中文,N 用实际计数值)。 */
    private static String hintText(int n) {
        return """
                【系统提示·输出策略】此前已有 %d 次生成尝试长时间无任何输出(疑似单次输出或单个工具调用参数过大所致)。请立即调整策略:
                1. 快速开始输出,避免长时间静默规划;
                2. 禁止在单次工具调用中生成超大内容:先用 create_file 写骨架或首段,再用 update_file 分多次追加,每次控制在百行以内;
                3. 大段代码/文本宁可拆成多次小步骤,不要一次性输出。""".formatted(n);
    }
}
