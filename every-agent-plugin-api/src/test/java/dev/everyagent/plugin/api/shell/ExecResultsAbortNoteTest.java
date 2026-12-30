package dev.everyagent.plugin.api.shell;

import dev.everyagent.plugin.api.spi.ExecResult;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * abort 尾注归因与耗时单测：超时/取消文案分家（取消不得误标「沙箱超时中止」），
 * 实际耗时必写进尾注（durationMs&lt;0 = 耗时未知,历史口径省略该段）。
 */
class ExecResultsAbortNoteTest {

    @Test
    void 超时附实际耗时() {
        String s = ExecResults.format(new ExecResult("", "超时", -1, true,
                ExecResult.AbortReason.TIMEOUT, 65_432));
        // 超时沿用历史口径:占位码 -1 仍附 [exit code: -1];新增「已运行」段
        assertEquals("[stderr]\n超时\n[命令被沙箱超时中止(已运行 1分5秒)]\n[exit code: -1]", s);
    }

    @Test
    void 取消用取消文案且不附exit_code() {
        String s = ExecResults.format(new ExecResult("", "exec 被中断", -1, true,
                ExecResult.AbortReason.CANCELLED, 1_500));
        assertEquals("[stderr]\nexec 被中断\n[命令已随任务停止而中止(已运行 1.5秒)]", s);
    }

    @Test
    void 耗时未知省略已运行段() {
        assertEquals(ExecResults.TIMEOUT_NOTE,
                ExecResults.abortNote(ExecResult.AbortReason.TIMEOUT, -1));
        assertEquals(ExecResults.CANCEL_NOTE,
                ExecResults.abortNote(ExecResult.AbortReason.CANCELLED, -1));
        // 历史 4 参构造:归因 null 按超时口径
        assertEquals(ExecResults.TIMEOUT_NOTE,
                ExecResults.abortNote(new ExecResult("", "", 0, true).abortReason(), -1));
    }

    @Test
    void 非aborted结果不产生abort尾注() {
        assertEquals("[命令执行完成(无输出)]",
                ExecResults.format(new ExecResult("", "", 0, false, null, 12)));
        // 正常完成携带耗时但不进结果文本(仅 aborted 时写)
        assertEquals("ok",
                ExecResults.format(new ExecResult("ok", "", 0, false, null, 3_456)));
    }

    @Test
    void formatElapsed人类可读分段() {
        assertEquals("0ms", ExecResults.formatElapsed(0));
        assertEquals("999ms", ExecResults.formatElapsed(999));
        assertEquals("5.3秒", ExecResults.formatElapsed(5_321));
        assertEquals("1分5秒", ExecResults.formatElapsed(65_000));
        assertEquals("59分59秒", ExecResults.formatElapsed(59 * 60_000 + 59_999 - 999));
        assertEquals("2小时3分4秒", ExecResults.formatElapsed(2 * 3_600_000 + 3 * 60_000 + 4_000));
    }
}
