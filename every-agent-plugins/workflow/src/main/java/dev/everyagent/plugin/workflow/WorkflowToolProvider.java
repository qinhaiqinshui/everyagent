package dev.everyagent.plugin.workflow;

import java.util.List;

import org.springframework.ai.support.ToolCallbacks;
import org.springframework.ai.tool.ToolCallback;

import dev.everyagent.plugin.api.spi.ToolContext;
import dev.everyagent.plugin.api.spi.ToolProvider;
import dev.everyagent.plugin.workflow.engine.WorkflowEngine;
import dev.everyagent.plugin.workflow.engine.WorkflowSubject;
import dev.everyagent.plugin.workflow.store.WorkflowStore;

/**
 * workflow 工具提供者：定义 CRUD 五件 + 定义级 meta 增量更新一件（workflow_meta_update）+
 * 运行/查询/重开六件（workflow_run + workflow_rerun + instance_status/log/events/cancel）+
 * 节点/边维度增量编辑七件（node add/get/update/delete + edge add/update/delete，渐进构建
 * 免全量校验）一律走 <b>hidden 池</b>（createHiddenTools）
 * ——常驻可执行池，经「工作流编排」skill 知识包的 frontmatter {@code tools} 绑定；
 * 不进请求工具列表，模型经常驻桥接工具 run_tool 转发调用，按文档按名直调兜底同样
 * 可执行。
 *
 * <p><b>零 per-run 捕获</b>：本 provider 只持 store/engine（插件级单例）；
 * per-run 的 ToolContext 在 {@link #createHiddenTools} 调用时传入工具 POJO
 * （随工具回调同生命周期，契约允许的直接持有，同 subagent 先例）。
 *
 * <p><b>域隔离</b>：{@link #appliesTo} 排除工作流执行主体（WorkflowRuntime）——
 * 工作流自己的 agent 不携带 workflow 工具，防自我编辑/递归运行。hidden 池聚合与
 * 桥接工具（run_tool）装配在 worker 聚合层统一生效，本 provider 不感知。
 */
public final class WorkflowToolProvider implements ToolProvider {

    private final WorkflowStore store;
    private final WorkflowEngine engine;

    public WorkflowToolProvider(WorkflowStore store, WorkflowEngine engine) {
        this.store = store;
        this.engine = engine;
    }

    @Override
    public String pluginId() {
        return "workflow";
    }

    @Override
    public List<ToolCallback> createTools(ToolContext ctx) {
        return List.of();
    }

    @Override
    public List<ToolCallback> createHiddenTools(ToolContext ctx) {
        return List.of(ToolCallbacks.from(new WorkflowTools(store, engine, ctx)));
    }

    @Override
    public boolean appliesTo(ToolContext ctx) {
        return !WorkflowSubject.isWorkflowSubject(ctx);
    }
}
