package dev.everyagent.plugin.stallsplithint;

import dev.everyagent.plugin.api.EveryAgentPlugin;
import dev.everyagent.plugin.api.WorkerPluginContext;
import dev.everyagent.plugin.api.config.WorkerConfig;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * stall-split-hint —— 连续首帧超时拆分写入提示插件。
 *
 * <p>解决的问题:模型在单次输出/单个工具调用参数过大的场景下会长时间静默规划,
 * 流订阅成功后零 chunk,直到首帧看门狗({@code FirstChunkWatchdogAdvisor},链最内层
 * TCA+550)抛 {@code FirstChunkTimeoutException} 中断;外层瞬时错误重试<b>原样重放</b>
 * 同一请求,模型再次静默规划再次哑死——形成「重试-哑死」死循环,直到重试耗尽任务失败。
 *
 * <p>本插件的破局手段(语义定稿,勿改设计):统计<b>连续</b>首帧超时波数,达到阈值
 * ({@code WorkerConfig.Limits.stallHintThreshold()},默认 2,0=禁用)后,在重试的
 * 下一波模型调用请求的 instructions 末尾注入一条 SystemMessage「拆分写入」提示
 * (骨架 + 分次追加),引导模型快速开始输出、拆小工具调用参数;任何一次正常完成的
 * 尝试(流 complete)复位计数与激活状态——下次连续超时重新走激活迁移、重新发事件。
 *
 * <p>注册面:仅 {@link dev.everyagent.plugin.api.spi.AdvisorProvider}(见
 * {@link StallSplitHintAdvisorProvider});插件无工具、无 RPC、无前端。
 */
public class StallSplitHintPlugin implements EveryAgentPlugin {

    private static final Logger log = LoggerFactory.getLogger(StallSplitHintPlugin.class);

    /** 插件 id,必须与 plugin.json 的 id 字段一致。 */
    @Override
    public String id() {
        return "stall-split-hint";
    }

    /**
     * 激活:注册 AdvisorProvider。
     *
     * <p>注入方式对齐 {@code model-length-guard}(构造期拿 {@link WorkerConfig},
     * per-run 物化时经 {@code ctx.agentEntity()} 取 {@code AgentContext})。
     */
    @Override
    public void activate(WorkerPluginContext ctx) throws Exception {
        WorkerConfig config = ctx.services().config();
        ctx.registerAdvisorProvider(new StallSplitHintAdvisorProvider(config));
        log.info("[stall-split-hint] 已注册 StallSplitHintAdvisorProvider");
    }
}
