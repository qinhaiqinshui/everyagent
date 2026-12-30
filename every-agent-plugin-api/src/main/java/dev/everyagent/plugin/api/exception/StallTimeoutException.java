package dev.everyagent.plugin.api.exception;

import java.util.concurrent.TimeoutException;

/**
 * 模型流「输出停顿」超时:流已产生若干 chunk 后中途停顿(首帧之后的 chunk 间隔超
 * {@code worker.limits.length-stall-ms}),且自估累计输出<b>未达</b>「预算上限」判定时,
 * 由 {@code ModelLengthGuardAdvisor}(model-length-guard 插件)包装原始
 * {@link TimeoutException} 抛出;message 为可读中文(停顿阈值/自估已输出 tokens/未达上限
 * 判定依据/用户建议),initCause 保留底层原始超时异常。语义契约:
 * <ol>
 *   <li><b>抛出条件唯一</b>——「首帧之后的 chunk 间隔超 length-stall-ms 且自估输出未达
 *       预算上限判定」;自估输出已达上限时收口为
 *       {@code ModelLengthExhaustedException}(非重试的确定性失败),不走本类型;</li>
 *   <li><b>是 {@link TimeoutException} 子类</b>——{@code TransientErrorRetryAdvisor} 的
 *       瞬时错误可重试判定与既有 stall 判定均按 {@code instanceof TimeoutException} 匹配,
 *       子类化后重试分类不变(本类型只是更精确的分类,不改变任何既有路径);</li>
 *   <li><b>与 {@link FirstChunkTimeoutException} 互斥</b>——零 chunk 静默=看门狗首帧窗口
 *       (FirstChunkTimeoutException);首帧之后停顿=本类型;stall-split-hint 插件把两者
 *       计入同一「连续哑流」计数器,达阈值后在重试的下一波注入拆分写入提示。</li>
 * </ol>
 */
public class StallTimeoutException extends TimeoutException {

    public StallTimeoutException() {
        super();
    }

    public StallTimeoutException(String message) {
        super(message);
    }

    public StallTimeoutException(String message, Throwable cause) {
        super(message);
        initCause(cause);
    }
}
