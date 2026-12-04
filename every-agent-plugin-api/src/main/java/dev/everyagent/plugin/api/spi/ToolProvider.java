package dev.everyagent.plugin.api.spi;

import org.springframework.ai.tool.ToolCallback;

import java.util.List;

/**
 * AI 工具提供者 SPI —— 插件实现此接口向 agent 注入工具。
 *
 * <p>核心只做聚合——从注册表遍历所有 provider，按 appliesTo() 筛选。
 * AgentBuilder 调用方可通过 .tools(list, ModifyMode) 按需增删改。
 */
public interface ToolProvider {

    /** 插件 id。 */
    String pluginId();

    /**
     * 为指定任务创建工具回调列表。
     *
     * @param ctx 工具创建上下文（含 subjectId、workspaceRoot、sandbox 等，extends ExecContext）
     * @return 该 provider 贡献的工具回调列表
     */
    List<ToolCallback> createTools(ToolContext ctx);

    /**
     * 为指定任务创建<b>hidden 工具</b>：常驻下行的可执行工具池——默认不进请求的 tool
     * 定义，绑定于 skill.md frontmatter {@code tools} 的工具经常驻桥接工具
     * {@code run_tool} 转发调用；模型按 skill 文档按名直调兜底同样可执行。执行链
     * （拦截链/事件/授权）与常规工具完全一致。
     *
     * <p>契约要点：
     * <ul>
     *   <li><b>hidden 语义</b>：工具名与 schema 不随请求下发，但工具<b>始终可执行</b>——
     *       模型按 skill 文档硬调即命中；不进请求定义只是可见性形态，
     *       不是执行开关；</li>
     *   <li><b>桥接调用</b>：skill.md frontmatter {@code tools:} 声明本知识包绑定的工具名，
     *       模型经常驻桥接工具 {@code run_tool(tool, arguments)}（worker 内置，从第一轮起
     *       常驻请求 tools 数组）转发调用本池工具；参数的唯一真源即池内工具定义，skill
     *       文档只写绑定声明与方法论、不再写参数细节（双源必漂移）；</li>
     *   <li><b>per-run 池</b>：worker 聚合各 provider 的返回为 {@code Map<工具名, ToolCallback>}
     *       随 prompt options 的框架 ToolContext map 独立键下行（与 RunContext 同 map 共存、
     *       互不可见），生命周期 = 本 run，跨任务/跨 run 天然隔离；桥接器在 worker 装配期
     *       闭包捕获本池定型快照（REMOVE 修改先于捕获生效，被删工具不可再被桥接）；</li>
     *   <li><b>不得捕获 per-run ctx</b>：本方法每次 run 调用一次，回调若需 per-run 数据
     *       （RunContext 等）应在工具被调用时从框架 ToolContext map 按键取，不得把 per-run
     *       上下文存进可跨 run 存活的对象字段；本方法入参 ctx 本身随工具回调同生命周期，
     *       直接持有是允许的；</li>
     *   <li>provider 侧无须感知可见性与调用形态，只管产出本池。</li>
     * </ul>
     *
     * @param ctx 工具创建上下文（同 {@link #createTools}）
     * @return 该 provider 贡献的 hidden 工具回调列表；无则返回空表（本默认实现）
     */
    default List<ToolCallback> createHiddenTools(ToolContext ctx) {
        return List.of();
    }

    /**
     * 可选：工具是否适用于此任务。
     */
    default boolean appliesTo(ToolContext ctx) {
        return true;
    }
}
