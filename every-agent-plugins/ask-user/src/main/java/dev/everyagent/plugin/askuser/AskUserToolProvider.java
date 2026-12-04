package dev.everyagent.plugin.askuser;

import dev.everyagent.plugin.api.spi.ToolContext;
import dev.everyagent.plugin.api.spi.ToolProvider;
import org.springframework.ai.support.ToolCallbacks;
import org.springframework.ai.tool.ToolCallback;

import java.util.List;
import java.util.Map;

/**
 * ask_user 工具提供者 —— 包装 {@link AskUserTool}。
 *
 * <p>主/子 agent 均注册 ask_user（{@code ToolProvider.appliesTo} 默认 true），
 * 提问不限于主 agent 发起。
 *
 * <p><b>工具级超时声明</b>：ask_user 等待回答的预算以
 * {@link #ASK_USER_TIMEOUT_MS}（30 分钟）在 provider 声明
 * （{@link ToolProvider#declaredToolTimeoutsMs}），由工具实现自取自用
 * （传给 {@code interaction().ask}）——不再读全局 {@code worker.limits.ask-timeout-ms}；
 * worker 不做外部强杀（挂起的问答由超时调度自行收口）。
 *
 * <p>createTools: {@code ToolCallbacks.from(new AskUserTool(ctx, ctx.agentId(), 声明超时))}
 * （ToolContext 本身即 ExecContext），直接返回裸 ToolCallback——无人值守拦截在
 * ToolExecutionInterceptor 责任链按工具名 {@code ask_user} 拦截，与本插件解耦。
 */
public class AskUserToolProvider implements ToolProvider {

    /** ask_user 工具声明超时：30 分钟（工具级声明，取代全局 limits.ask-timeout-ms）。 */
    public static final long ASK_USER_TIMEOUT_MS = 1_800_000L;

    @Override
    public String pluginId() {
        return "ask-user";
    }

    @Override
    public Map<String, Long> declaredToolTimeoutsMs() {
        return Map.of("ask_user", ASK_USER_TIMEOUT_MS);
    }

    @Override
    public List<ToolCallback> createTools(ToolContext ctx) {
        return List.of(ToolCallbacks.from(
                new AskUserTool(ctx, ctx.agentId(), ASK_USER_TIMEOUT_MS)));
    }
}
