package dev.everyagent.worker.agent;

import dev.everyagent.contract.json.Json;
import dev.everyagent.plugin.api.shell.ExecResults;
import org.springframework.ai.chat.model.ToolContext;
import org.springframework.ai.tool.ToolCallback;
import org.springframework.ai.tool.definition.ToolDefinition;
import org.springframework.ai.tool.metadata.ToolMetadata;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ObjectNode;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 常驻桥接工具 {@code run_tool}(worker 内置,静态工厂形态,不是 ToolProvider 插件):
 * 模型经它转发调用 skill 知识包 frontmatter {@code tools} 绑定、但未出现在随请求
 * 工具列表中的工具(hidden 池,§7.3「工具全集默认不随请求下发」/ §7.14 per-call
 * 工具执行链)。
 *
 * <p><b>为什么常驻</b>(2026-12 run_tool 改造定稿):此前的「读取知识包后自动暴露」链路
 * (SkillToolExposeInterceptor → exposedTools → AgentRunner 组装期并入请求 tools)实测
 * 被模型厂商 prompt cache 挡住——中途新增进请求 tools 数组的工具定义不刷新缓存,模型
 * 不知道新工具存在、不会调用。改为第一轮起就常驻列表的桥接工具:每轮 tools 数组不变
 * (缓存稳定),模型经 {@code run_tool(tool, arguments)} 转发调用目标回调。
 *
 * <p><b>目标来源与捕获时序(决策:池来源选闭包捕获,方案 a)</b>:本工具构造于
 * {@link AgentBuilder} 的 {@code build()} 期——聚合循环与 {@code tools(list, REMOVE)}
 * 修改全部完成之后——闭包捕获<b>最终定型</b>的 hidden 池快照与常规池快照。不走执行期
 * 经 ToolContext 取池(方案 b)的理由:① 常规池回调本就无处经 ToolContext 取,选 b 会
 * 两类来源混合(池走 context、常规走闭包),查找语义割裂;② AgentRunner 池空时不放
 * HIDDEN_TOOLS_KEY 键,b 还得区分「池空」与「无上下文」;③ 闭包捕获自包含,单测可直接
 * 构造。REMOVE(子 agent 禁递归 / workflow 剔除)先于 build() 生效,被删工具不可再被
 * 桥接。无条件常驻:池空也在请求工具列表,模型误调时得到明确报错(附清单自纠)——
 * 这样 tools 数组跨轮稳定,缓存形态不抖动。
 *
 * <p><b>宽容转发</b>:目标先查 hidden 池、再查常规池(模型跑偏桥接一个常规工具也照常
 * 转发成功);漏嵌 arguments(真实参数平铺在顶层)时把除 {@code tool} 外的顶层键整体
 * 当参数对象;arguments 形态为 JSON 字符串时尝试二次解析;均不成则报错说明期望形状。
 * 自桥接({@code tool=run_tool})拒绝——防嵌套自递归(LoopRepeatGuard 只防重复调用,
 * 不防嵌套)。
 *
 * <p><b>转发语义边界</b>:直接 {@code target.call(json, toolContext)},ToolContext
 * <b>原样透传</b>(RUN_CONTEXT_KEY / HIDDEN_TOOLS_KEY 等随行)——权限门、沙箱路径翻译
 * 都在目标回调内部,不受桥接影响。目标执行<b>不经过</b> per-call 拦截链:链上切口
 * (事件发射、记账、参数改写)只覆盖 {@code run_tool} 这一次调用,内部转发按目标回调
 * 自含语义执行(定稿取舍:桥接器保持薄,拦截链不动)。执行异常冒泡交 TCM 统一异常
 * 处理(与常规工具同路),本类不自行 catch;查找/解析类失败返回
 * {@link ExecResults#TOOL_FAILURE_PREFIX} 前缀的错误文本(与 MissingToolCallbackResolver
 * 同源约定,tool.result status 判定即认此前缀)。
 */
public final class SkillBridgeTool implements ToolCallback {

    /** 工具名(常驻,从第一轮起在请求 tools 数组)。 */
    public static final String TOOL_NAME = "run_tool";

    /**
     * 入参 schema(紧凑单行,合法 JSON Schema;不含 {@code $schema}——
     * AgentRunner 出口的 SchemaStrippedToolCallback 本就要剥它省 token)。
     */
    private static final String INPUT_SCHEMA =
            "{\"type\":\"object\","
            + "\"properties\":{"
            + "\"tool\":{\"type\":\"string\",\"description\":\"要调用的工具名(取自 skill/知识包文档)\"},"
            + "\"arguments\":{\"type\":\"object\",\"description\":\"透传给目标工具的参数对象,"
            + "键值按对应 skill 文档的参数定义给出;可省略\"}"
            + "},\"required\":[\"tool\"]}";

    private static final ToolDefinition DEFINITION = ToolDefinition.builder()
            .name(TOOL_NAME)
            .description("转发调用一个工具:适用于 skill/知识包文档中提到、但未出现在本请求"
                    + "工具列表中的工具(此类工具不经本工具转发则模型不可见)。tool=要调用的工具名;"
                    + "arguments=按对应 skill 文档给出的参数对象(可省略)。工具名查不到时返回错误"
                    + "并附当前可桥接的工具清单。")
            .inputSchema(INPUT_SCHEMA)
            .build();

    /** 本 run 的 hidden 工具池快照(键=工具名,不可变;build() 期定型,REMOVE 已生效)。 */
    private final Map<String, ToolCallback> hiddenTools;

    /** 常规工具池快照(键=工具名,不可变;不含 run_tool 自身——自桥接保护)。 */
    private final Map<String, ToolCallback> regularTools;

    private SkillBridgeTool(Map<String, ToolCallback> hiddenTools, Map<String, ToolCallback> regularTools) {
        this.hiddenTools = hiddenTools;
        this.regularTools = regularTools;
    }

    /**
     * 静态工厂:由 {@link AgentBuilder#build()} 在聚合与 REMOVE 修改全部完成后调用——
     * {@code hiddenTools} 传 Build 内最终定型池(此处再取不可变快照),{@code regularTools}
     * 传当前工具列表(桥接器自身此时尚未加入,天然排除自桥接)。
     */
    public static SkillBridgeTool create(Map<String, ToolCallback> hiddenTools,
            List<ToolCallback> regularTools) {
        Map<String, ToolCallback> regular = new LinkedHashMap<>();
        for (ToolCallback tc : regularTools) {
            String name = nameOf(tc);
            if (TOOL_NAME.equals(name)) {
                continue; // 防自桥接:run_tool 不进可桥接集合(嵌套自递归保护)
            }
            regular.putIfAbsent(name, tc); // 同名先到先得,与 hidden 池聚合口径一致
        }
        return new SkillBridgeTool(Map.copyOf(hiddenTools), Map.copyOf(regular));
    }

    @Override
    public ToolDefinition getToolDefinition() {
        return DEFINITION;
    }

    @Override
    public ToolMetadata getToolMetadata() {
        return ToolMetadata.builder().build();
    }

    /** 单参形态仅接口完备性:框架主路径恒走双参版(TCM 传 ToolContext),此处给空上下文。 */
    @Override
    public String call(String toolInput) {
        return call(toolInput, new ToolContext(Map.of()));
    }

    @Override
    public String call(String toolInput, ToolContext toolContext) {
        // ── 1. 解析入参 JSON ──
        JsonNode root;
        try {
            root = Json.parse(toolInput == null || toolInput.isBlank() ? "{}" : toolInput);
        } catch (RuntimeException e) {
            return failure("入参不是合法 JSON(" + e.getMessage() + "),期望 {\"tool\":\"工具名\","
                    + "\"arguments\":{...}}");
        }
        if (!(root instanceof ObjectNode obj)) {
            return failure("入参须为 JSON object,期望 {\"tool\":\"工具名\",\"arguments\":{...}}");
        }
        String toolName = obj.path("tool").isTextual() ? obj.path("tool").asText() : null;
        if (toolName == null || toolName.isBlank()) {
            return failure("缺少必填参数 tool(要调用的工具名)。" + availableHint());
        }
        if (TOOL_NAME.equals(toolName)) {
            return failure("不能经 run_tool 桥接 run_tool 自身。" + availableHint());
        }

        // ── 2. 目标回调解析:hidden 池优先 → 常规池(宽容:桥接常规工具也照常转发) ──
        ToolCallback target = hiddenTools.get(toolName);
        if (target == null) {
            target = regularTools.get(toolName);
        }
        if (target == null) {
            return failure("未找到可桥接工具 '" + toolName + "'(不在 hidden 池与常规工具中)。"
                    + availableHint());
        }

        // ── 3. 参数形状解析(宽容) ──
        String argsJson = resolveArguments(obj);
        if (argsJson == null) {
            return failure("arguments 须为 JSON object(按对应 skill 文档给出的参数对象);"
                    + "收到非对象形态且宽容解析未果,请改为对象形态重试。");
        }

        // ── 4. 转发执行:ToolContext 原样透传(RUN_CONTEXT_KEY 等随行),异常交 TCM 统一处理 ──
        return target.call(argsJson, toolContext);
    }

    /**
     * 参数形状解析(宽容):
     * <ul>
     *   <li>arguments 缺失 / null / 空对象 → 顶层平铺宽容:除 {@code tool}/{@code arguments}
     *       外还有顶层键则整体当参数对象转发,否则空对象 {@code {}};</li>
     *   <li>arguments 是 object → 原样转发;</li>
     *   <li>arguments 是 JSON 字符串形态(模型把参数对象多序列化一层)→ 二次解析为 object;</li>
     *   <li>其余(数组/数值/布尔/解析不成 object)→ null(调用方报错说明期望形状)。</li>
     * </ul>
     */
    private String resolveArguments(ObjectNode obj) {
        JsonNode args = obj.get("arguments");
        if (args == null || args.isNull() || (args.isObject() && args.isEmpty())) {
            ObjectNode flat = Json.obj();
            for (Map.Entry<String, JsonNode> e : obj.properties()) {
                if (!"tool".equals(e.getKey()) && !"arguments".equals(e.getKey())) {
                    flat.set(e.getKey(), e.getValue());
                }
            }
            return flat.isEmpty() ? "{}" : Json.write(flat);
        }
        if (args.isObject()) {
            return Json.write(args);
        }
        if (args.isTextual()) {
            try {
                JsonNode inner = Json.parse(args.asText());
                if (inner instanceof ObjectNode innerObj) {
                    return Json.write(innerObj);
                }
            } catch (RuntimeException ignored) {
                // 落入调用方统一报错
            }
        }
        return null;
    }

    /** 错误文本统一形态:{@link ExecResults#TOOL_FAILURE_PREFIX} 前缀 + run_tool 归因。 */
    private String failure(String message) {
        return ExecResults.TOOL_FAILURE_PREFIX + " " + TOOL_NAME + ": " + message;
    }

    /** 自纠提示:附 hidden 池当前可用工具名清单;池空时明说无可用桥接目标。 */
    private String availableHint() {
        if (hiddenTools.isEmpty()) {
            return "当前 hidden 池为空,无可用桥接目标——本请求没有「知识包绑定但未列入"
                    + "工具列表」的工具,请改用随请求下发的工具。";
        }
        return "当前 hidden 池可用工具: [" + String.join(", ", hiddenTools.keySet()) + "]。"
                + "目标工具名与参数形状以对应 skill 文档为准。";
    }

    /** 工具回调名(定义异常时跳过该回调,不阻断工厂构造;与 AgentBuilder.toolNameOf 同口径)。 */
    private static String nameOf(ToolCallback tc) {
        try {
            return tc.getToolDefinition().name();
        } catch (Exception e) {
            return tc.getClass().getSimpleName();
        }
    }
}
