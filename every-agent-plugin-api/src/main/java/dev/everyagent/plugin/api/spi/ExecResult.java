package dev.everyagent.plugin.api.spi;

/**
 * 沙箱命令执行结果（stdout / stderr / exitCode / aborted / 归因 / 实际耗时）。
 *
 * <p>从 worker 的 {@code OsSandbox.ExecResult} 抽到 plugin-api，
 * 使 {@link SandboxBackend} 的方法签名不依赖 worker 实现类。
 *
 * <p><b>aborted 的归因契约（不变式）</b>：{@code aborted=true} 时 {@link #abortReason()}
 * 必须给出归因（TIMEOUT=看门狗预算耗尽 / CANCELLED=任务取消或级联停止打断执行等待），
 * {@link #durationMs()} 为进程启动到收口的实际耗时（未知记 -1）。回灌文本据此区分
 * 「超时中止」与「任务停止中止」并写明耗时——手动停止不得在结果里伪装成超时
 * （见 {@code ExecResults#abortNote}）。
 */
public record ExecResult(String stdout, String stderr, int exitCode, boolean aborted,
        AbortReason abortReason, long durationMs) {

    /** abort 归因。 */
    public enum AbortReason {
        /** 看门狗预算耗尽，进程树被强杀。 */
        TIMEOUT,
        /** 任务取消/级联停止的 cancel(true) 打断执行等待。 */
        CANCELLED
    }

    /**
     * 兼容旧 4 参形态：aborted 的历史构造点均为超时路径 → 归因 TIMEOUT；耗时未知记 -1
     * （回灌文本省略「已运行」段，其余口径不变）。
     */
    public ExecResult(String stdout, String stderr, int exitCode, boolean aborted) {
        this(stdout, stderr, exitCode, aborted,
                aborted ? AbortReason.TIMEOUT : null, -1);
    }
}
