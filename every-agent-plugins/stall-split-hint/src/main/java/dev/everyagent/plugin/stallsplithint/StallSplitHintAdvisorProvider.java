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
 * <p>order = {@link ToolCallingAdvisor#DEFAULT_ORDER} + 450——位于上下文压缩(+400)的
 * <b>内侧</b>(注入的提示在压缩之后直达模型,不会被压缩视图裁掉)、模型限流(+500)的
 * <b>外侧</b>(排队等限流 permit 不影响本层)。
 *
 * <p><b>错误可见性</b>:本层在 {@code ModelLengthGuardAdvisor}(+300)内侧,advisor 链
 * 错误自内向外传播,因此本层 {@code doOnError} 看到的首帧超时是
 * {@code FirstChunkTimeoutException}(由最内层 TCA+550 的 {@code FirstChunkWatchdogAdvisor}
 * 抛出的原始类型)——发生在 ModelLengthGuard 将裸 {@code TimeoutException} 按
 * 「stall+预算耗尽」口径转换/透传<b>之前</b>,按类型精确计数不受其收口逻辑干扰。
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
        return ToolCallingAdvisor.DEFAULT_ORDER + 450;
    }

    @Override
    public Advisor create(AdvisorContext ctx) {
        // 每 run 新建实例:consecutiveStalls / hintActive / hintEventEmitted 均 per-run。
        return new StallSplitHintAdvisor(ctx.agentEntity(), config);
    }
}
