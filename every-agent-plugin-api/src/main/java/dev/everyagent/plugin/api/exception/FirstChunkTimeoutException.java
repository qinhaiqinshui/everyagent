package dev.everyagent.plugin.api.exception;

import java.util.concurrent.TimeoutException;

/**
 * 模型流「首帧超时」:流订阅成功后模型一个 chunk 都没发出(连接静默),首个 chunk
 * 超时窗口({@code worker.model-first-chunk-timeout-ms},默认 120s)到期时由 worker 的
 * {@code FirstChunkWatchdogAdvisor} 抛出;message 为可读中文,initCause 保留底层
 * reactor 原始异常。语义契约:
 * <ol>
 *   <li><b>是 {@link TimeoutException} 子类</b>——{@code TransientErrorRetryAdvisor} 的
 *       可重试判定与 {@code ModelLengthGuardAdvisor} 的 stall/网络错误判定均按
 *       {@code instanceof TimeoutException} 匹配,子类化后重试/收口行为不变
 *       (本类型只是更精确的分类,不改变任何既有路径);</li>
 *   <li><b>供 stall-split-hint 插件精确计数</b>——按本类型统计「连续首帧超时波数」,
 *       达阈值({@code WorkerConfig.Limits.stallHintThreshold()})后注入拆分写入提示;</li>
 *   <li><b>首帧后的 chunk 间隔超时不使用本类型</b>(保留裸 {@link TimeoutException}),
 *       不参与该计数——本类型严格等价「订阅后零 chunk」的首帧超时语义。</li>
 * </ol>
 */
public class FirstChunkTimeoutException extends TimeoutException {

    public FirstChunkTimeoutException() {
        super();
    }

    public FirstChunkTimeoutException(String message) {
        super(message);
    }

    public FirstChunkTimeoutException(String message, Throwable cause) {
        super(message);
        initCause(cause);
    }
}
