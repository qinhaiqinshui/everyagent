package dev.everyagent.plugin.stallsplithint;

import dev.everyagent.plugin.api.agent.AgentContext;
import dev.everyagent.plugin.api.config.WorkerConfig;
import dev.everyagent.plugin.api.spi.AdvisorContext;
import dev.everyagent.plugin.api.spi.AdvisorProvider;
import org.springframework.ai.chat.client.advisor.ToolCallingAdvisor;
import org.springframework.ai.chat.client.advisor.api.Advisor;

/**
 * {@link StallSplitHintAdvisor} 适配器。
 *
 * <p>order = {@link ToolCallingAdvisor#DEFAULT_ORDER} + 250——位于瞬时错误重试(+200)的
 * <b>内侧</b>(重试重订 original.copy 后仍穿过本层,注入持续有效)、
 * {@code ModelLengthGuardAdvisor}(+300)的<b>外侧</b>。
 *
 * <p><b>错误可见性(位置正确性关键,方向语义:低 order = 外层,异常自内向外传播)</b>:
 * 本层必须位于两种哑流异常产生位置的更外层才能看到它们:
 * <ul>
 *   <li>{@code FirstChunkTimeoutException}——TCA+550 {@code FirstChunkWatchdogAdvisor}
 *       首帧窗口抛出(零 chunk),传播路径 550→…→250 穿过本层;</li>
 *   <li>{@code StallTimeoutException}——TCA+300 {@code ModelLengthGuardAdvisor} 的 stall
 *       计时抛出(首帧后输出停顿、未达预算上限),传播路径 300→250 穿过本层。</li>
 * </ul>
 * 若本层位于 guard 内侧(如 +350/+450),guard 自身产生的 STE 在向外路径上不再经过本层,
 * 计数静默失效。guard 的达上限收口({@code ModelLengthExhaustedException})同样穿本层,
 * 但类型不匹配、不计数(预算耗尽归 adaptive-max-tokens 领地)。
 *
 * <p><b>注入与压缩的共存(+250 安全性)</b>:本层先于压缩(+400)执行,hint 注入后压缩看到
 * 的是含提示的完整 instructions;压缩的三个阶段(历史轮占位化/本轮前 50% 工具对裁剪/
 * 最旧历史轮删除)的对象均不含尾部独立 SystemMessage——注入不被裁掉,仅参与 lastSent
 * token 记账(正确性无碍)。
 *
 * <p>per-run 物化:每 run 新建 advisor 实例(计数与激活状态是 advisor 体内字段),
 * 对齐 {@code ModelLengthGuardAdvisorProvider} 的注入方式——构造期持有
 * {@link WorkerConfig},{@link #create} 时经 {@code ctx.agentEntity()} 取 {@link AgentContext}。
 */
public class StallSplitHintAdvisorProvider implements AdvisorProvider {

    /** worker 配置(读 {@code limits().stallHintThreshold()},构造期固化:配置 per-worker 静态)。 */
    private final WorkerConfig config;

    public StallSplitHintAdvisorProvider(WorkerConfig config) {
        this.config = config;
    }

    @Override
    public String pluginId() {
        return "builtin.stall-split-hint";
    }

    @Override
    public int order() {
        // 必须与 StallSplitHintAdvisor.getOrder() 同值(AgentBuilder 按 provider order 聚合、
        // Spring AI 链又按 advisor getOrder() 重排——两个值不一致会被重排错位)。
        return ToolCallingAdvisor.DEFAULT_ORDER + 250;
    }

    @Override
    public Advisor create(AdvisorContext ctx) {
        // 每 run 新建实例:consecutiveStalls / hintActive / hintEventEmitted 均 per-run。
        return new StallSplitHintAdvisor(ctx.agentEntity(), config);
    }
}
