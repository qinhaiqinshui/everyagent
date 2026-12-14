package dev.everyagent.plugin.workflow;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

import dev.everyagent.contract.json.Json;
import dev.everyagent.plugin.api.exception.AgentCancelledException;
import dev.everyagent.plugin.api.exception.BadParamsException;
import dev.everyagent.plugin.api.exception.NotFoundException;
import dev.everyagent.plugin.api.proto.ShortIds;
import dev.everyagent.plugin.api.spi.ToolContext;
import dev.everyagent.plugin.api.spi.WorkspaceManager;
import dev.everyagent.plugin.api.tool.PlainTextToolCallResultConverter;
import dev.everyagent.plugin.workflow.engine.WorkflowEngine;
import dev.everyagent.plugin.workflow.model.Definition;
import dev.everyagent.plugin.workflow.model.DefinitionJson;
import dev.everyagent.plugin.workflow.model.EdgeDef;
import dev.everyagent.plugin.workflow.model.EventLine;
import dev.everyagent.plugin.workflow.model.InstanceMeta;
import dev.everyagent.plugin.workflow.model.InstanceStatus;
import dev.everyagent.plugin.workflow.model.NodeDef;
import dev.everyagent.plugin.workflow.model.OnError;
import dev.everyagent.plugin.workflow.model.RunRecord;
import dev.everyagent.plugin.workflow.store.WorkflowStore;
import dev.everyagent.plugin.workflow.validate.DefinitionValidator;
import org.springframework.ai.tool.annotation.Tool;
import org.springframework.ai.tool.annotation.ToolParam;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

/**
 * workflow 工具集（hidden 池：不进请求 tool 定义，经「工作流编排」skill
 * 知识包 frontmatter 绑定 + 常驻桥接工具 run_tool 调用）——定义 CRUD 五件 +
 * 定义级 meta 增量更新一件（workflow_meta_update，只动顶层元信息不动图）+
 * 运行/查询/重开六件（workflow_run + instance_status/log/events/cancel + workflow_rerun，
 * §7.20）+ 节点/边维度增量编辑七件（node add/get/update/delete + edge add/update/delete，
 * 渐进构建）。
 *
 * <p><b>节点/边维度增量编辑（免全量校验）</b>：对已存在定义做单节点/单边粒度的
 * 增删改查，编辑过程中图允许是<b>不完整中间态</b>（悬空边、暂缺 start、先建节点后
 * 连线）——只做单节点/单边局部校验（{@link DefinitionValidator#validateNodeLocal} /
 * {@link DefinitionValidator#validateEdgeLocal}），经
 * {@code WorkflowStore.saveDefinitionUnchecked} 落盘；图级问题（缺 start、悬空边）
 * 与节点内容缺失以<b>非阻断 warnings</b> 随返回回带，全量校验留给
 * workflow_create/update 与运行入口。
 *
 * <p>绑定 createHiddenTools 传入的 {@link ToolContext}（随工具回调同生命周期）——
 * <b>零 per-run 捕获</b>，且 ToolContext 本身即 origin 任务的 ExecContext（subjectId=
 * taskId、emitter、agentFactory），workflow_run 直接以它作 {@code engine.start} 的任务
 * 绑定。需要工作区时：工具参数显式传 workspace（工作区根绝对路径，经注册表解析 id）
 * 优先，缺省回落当前任务工作区 {@code ctx.workspaceId()}。
 *
 * <p>全部返回<b>纯文本 JSON</b>（PlainTextToolCallResultConverter，防框架把 String 再
 * JSON 编码一层）。错误约定：{@code {"error": "...", "details": [...]}}（details 仅
 * 校验失败带，逐项错误供模型自纠）。
 *
 * <p><b>workflow_run 的阻塞语义（§7.20，workflow_rerun 同款复用）</b>：校验（与
 * workflow.run RPC 共用 {@link WorkflowEngine#validateForRun}）→ createInstance(
 * originTaskId=任务 ID) → engine.start(绑定任务) → 阻塞至终态/失败——可中断等待
 * （虚拟线程上阻塞合法）+ 任务 terminal() 轮询兜底；任务停止（中断到达或任务收口）→
 * 级联 engine.cancel 后抛 {@link AgentCancelledException}（穿透工具执行回栈，不被
 * 转成模型可读错误）。
 */
public final class WorkflowTools {

    /** 任务停止兜底轮询周期（任务 terminal() 检查；直接中断走 latch await 异常路径）。 */
    private static final long TASK_STOP_POLL_MS = 200;

    /** workflow_instance_log 的 stdout/stderr/text 截断上限（字符）。 */
    private static final int LOG_TEXT_TRUNCATE = 4000;

    /** workflow_instance_log 缺省尾巴条数。 */
    private static final int LOG_DEFAULT_TAIL = 10;

    /** workflow_instance_events 缺省/上限条数。 */
    private static final int EVENTS_DEFAULT_LIMIT = 50;
    private static final int EVENTS_MAX_LIMIT = 200;

    private final WorkflowStore store;
    private final WorkflowEngine engine;
    private final ToolContext ctx;

    public WorkflowTools(WorkflowStore store, WorkflowEngine engine, ToolContext ctx) {
        this.store = store;
        this.engine = engine;
        this.ctx = ctx;
    }

    @Tool(description = "创建一个可复用的工作流定义(多节点执行 DAG:开始/命令/AI/询问用户节点 + 条件边 + 运行变量 + 命名 agent,"
            + "由用户在工作流画布查看与运行)。AI 节点自带 agent(命名会话线)/modelConfigId/systemPrompt/input;"
            + "askUser 询问节点自带 input(问题模板)/options(候选选项数组)/answerVar(可选答案变量),运行时挂起等待用户作答;"
            + "入参是完整定义 JSON 文本(结构见「工作流编排」技能文档);"
            + "id/createdAt/updatedAt/workspaceId 等系统字段可省略,自动分配。返回 {id};"
            + "校验失败返回 {error, details[逐项原因]}。",
            resultConverter = PlainTextToolCallResultConverter.class)
    public String workflow_create(
            @ToolParam(description = "完整工作流定义 JSON 文本(结构见「工作流编排」技能;节点可选 joinMode:"
                    + " none(缺省,每条激活入边到达即执行一次)/all(等齐全部入边各激活一次才触发一次执行,"
                    + "多入边汇合场景用,maxRuns 按触发执行次数计))") String definition) {
        return saveDefinitionJson(null, definition);
    }

    @Tool(description = "按 definitionId 读取完整工作流定义 JSON(含节点/边/变量全图)。",
            resultConverter = PlainTextToolCallResultConverter.class)
    public String workflow_get(
            @ToolParam(description = "定义 id(definitionId,wf_ 前缀,来自 workflow_create 返回或 workflow_list)") String definitionId) {
        String defId = requireDefinitionId(definitionId);
        Optional<Definition> found = store.findDefinition(defId);
        if (found.isEmpty()) {
            return err("NOT_FOUND: " + defId);
        }
        return Json.write(found.get());
    }

    @Tool(description = "全量更新已存在的工作流定义(整体替换,非增量合并;未提及的字段会被覆盖删除,"
            + "须传完整定义)。definition(内联 JSON 文本)与 definitionFile(工作区相对路径的 UTF-8"
            + " JSON 文件)二选一,文件路径经工作区沙箱 jailed 解析,.. 越界/符号链接逃逸一律拒绝。"
            + "返回 {id};校验失败返回 {error, details[逐项原因]}(不落盘)。",
            resultConverter = PlainTextToolCallResultConverter.class)
    public String workflow_update(
            @ToolParam(description = "要更新的定义 id(definitionId,wf_ 前缀)") String definitionId,
            @ToolParam(description = "更新后的完整定义 JSON 文本(与 definitionFile 二选一;其 id 以参数"
                    + " definitionId 为准;节点可选 joinMode: none(缺省,每条激活入边到达即执行一次)/"
                    + "all(等齐全部入边各激活一次才触发一次执行,多入边汇合场景用,maxRuns 按触发执行次数计))",
                    required = false) String definition,
            @ToolParam(description = "完整定义 JSON 文件的工作区相对路径(UTF-8;与 definition 二选一;"
                    + "限当前任务工作区内,.. 越界/不存在/不可读均报错)", required = false) String definitionFile) {
        String defId = requireDefinitionId(definitionId);
        boolean inline = definition != null && !definition.isBlank();
        boolean fromFile = definitionFile != null && !definitionFile.isBlank();
        if (inline == fromFile) {
            return err("definition 与 definitionFile 必须二选一(恰好传其一)");
        }
        if (fromFile) {
            String text;
            try {
                text = readWorkspaceFileUtf8(definitionFile.trim());
            } catch (BadParamsException | NotFoundException | IOException e) {
                return err("definitionFile 读取失败: " + e.getMessage());
            } catch (RuntimeException e) {
                // 沙箱越界（worker SandboxViolationException 系 RuntimeException;插件不得依赖
                // worker 类型,按消息回带）——../ 越界与符号链接逃逸都被 jailed 沙箱拒绝
                return err("definitionFile 路径被拒绝: " + e.getMessage());
            }
            return saveDefinitionJson(defId, text);
        }
        return saveDefinitionJson(defId, definition);
    }

    @Tool(description = "删除一个工作流定义。历史运行实例保留(实例持定义快照,不受影响)。",
            resultConverter = PlainTextToolCallResultConverter.class)
    public String workflow_delete(
            @ToolParam(description = "要删除的定义 id(definitionId,wf_ 前缀)") String definitionId) {
        String defId = requireDefinitionId(definitionId);
        Optional<Definition> found = store.findDefinition(defId);
        if (found.isEmpty()) {
            return err("NOT_FOUND: " + defId);
        }
        store.deleteDefinition(found.get().workspaceId(), defId);
        return Json.write(Map.of("ok", true));
    }

    @Tool(description = "列出工作流定义摘要 {defs:[{id,name,description,workspaceId,updatedAt,nodeCount}]},"
            + "按更新时间倒序。可选 workspace 传工作区根绝对路径只列该工作区;缺省列当前任务的工作区。",
            resultConverter = PlainTextToolCallResultConverter.class)
    public String workflow_list(
            @ToolParam(description = "工作区根绝对路径(可选,缺省=当前任务工作区)", required = false) String workspace) {
        String wsId;
        try {
            wsId = workspaceId(workspace);
        } catch (BadParamsException e) {
            return err(e.getMessage());
        }
        ObjectNode root = Json.obj();
        ArrayNode defs = Json.arr();
        for (Definition d : store.listDefinitions(wsId)) {
            defs.add(Json.obj()
                    .put("id", d.id())
                    .put("name", d.name())
                    .put("description", d.description() == null ? "" : d.description())
                    .put("workspaceId", d.workspaceId())
                    .put("updatedAt", d.updatedAt() == null ? 0L : d.updatedAt())
                    .put("nodeCount", d.nodes() == null ? 0 : d.nodes().size()));
        }
        root.set("defs", defs);
        return Json.write(root);
    }

    @Tool(description = "<b>增量更新</b>工作流定义的顶层元信息(不动 nodes/edges 图结构):patch JSON 文本"
            + "可含 name/description/variables/agentConfigId/onError/supervisor 任意子集,合并语义"
            + "(给出字段覆盖旧值,未提及保留,显式 null 清空;variables 数组整体替换不做逐项合并;"
            + "onError ∈ fail/supervisor/askUser)。patch 携带 nodes/edges 键直接报错(图结构走"
            + " workflow_node_*/workflow_edge_* 增量工具);id/schemaVersion/workspaceId/createdAt/"
            + "updatedAt 平台维护,出现即忽略。meta 变更连带全量校验(变量改名/删除影响 {{var}} 引用"
            + "可达性等),失败返回 {error, details[逐项原因]} 不落盘。"
            + "返回 {id, meta:{name,description,variables,agentConfigId,onError,supervisor}, warnings?}。",
            resultConverter = PlainTextToolCallResultConverter.class)
    public String workflow_meta_update(
            @ToolParam(description = "定义 id(definitionId,wf_ 前缀)") String definitionId,
            @ToolParam(description = "元信息 patch JSON 文本(可含 name/description/variables/"
                    + "agentConfigId/onError/supervisor;给出字段覆盖,未提及保留,显式 null 清空)") String patch) {
        Definition d = loadDefinition(definitionId);
        if (d == null) {
            return err("NOT_FOUND: " + requireDefinitionId(definitionId));
        }
        ObjectNode p;
        try {
            p = parseObject(patch, "patch");
        } catch (BadParamsException e) {
            return err(e.getMessage());
        }
        if (p.has("nodes") || p.has("edges")) {
            return err("patch 不允许携带 nodes/edges 键"
                    + "(图结构请走 workflow_node_*/workflow_edge_* 增量工具)");
        }
        Definition merged;
        try {
            ObjectNode tree = (ObjectNode) Json.toJson(d);
            applyPatch(tree, p);
            Definition converted = Json.convert(tree, Definition.class);
            // 平台维护字段(id/schemaVersion/workspaceId/createdAt/updatedAt——applyPatch 已忽略
            // id,其余同名键忽略)与图结构(nodes/edges)一律以现有定义为锚回填,patch 不可触碰
            merged = new Definition(d.schemaVersion(), d.id(), converted.name(), converted.description(),
                    d.workspaceId(), d.createdAt(), d.updatedAt(), converted.variables(),
                    converted.agentConfigId(), converted.onError(), converted.supervisor(),
                    d.nodesOrEmpty(), d.edgesOrEmpty());
        } catch (RuntimeException e) {
            return err("patch 字段取值无法解析为定义元信息(如 onError 非法取值): " + e.getMessage());
        }
        // 先跑一遍全量校验拿逐项错误(供模型自纠),再落盘(store 内会再校验一次,双保险)——
        // 复用与 workflow_create/update 同一 validator:meta 变更(变量改名/删除/onError 取值)
        // 会被现有全图规则连带校验,失败不落盘
        List<String> errors = DefinitionValidator.validate(merged);
        if (!errors.isEmpty()) {
            return Json.write(Map.of("error", "定义校验失败", "details", errors));
        }
        Definition saved;
        try {
            saved = store.saveDefinition(d.workspaceId(), merged);
        } catch (BadParamsException e) {
            return err(e.getMessage());
        }
        return Json.write(withWarnings(metaResponse(saved), metaWarnings(p, saved)));
    }

    // ══════════════════════ 节点/边维度增量编辑（渐进构建，免全量校验） ══════════════════════

    @Tool(description = "向工作流定义<b>增量添加一个节点</b>(节点/边维度渐进编辑:不做全量图校验,"
            + "允许编辑中间态——可先建节点后连线,缺 start/悬空边以 warnings 非阻断提示)。"
            + "参数 node 是单节点 JSON 文本(结构同完整定义的 nodes 元素;id 可省略,自动分配 wn_ 前缀;"
            + "type 必填 ∈ start/command/ai/askUser)。只做单节点局部校验(id 唯一/type 合法/"
            + "maxRuns∈[1,10]/timeoutMs>0/joinMode∈{none,all}/askUser 选项无空白项/answerVar 与 agent 名安全),"
            + "失败返回 {error, details};成功返回 {id, warnings?(缺 start/悬空边/内容未填齐清单)}。",
            resultConverter = PlainTextToolCallResultConverter.class)
    public String workflow_node_add(
            @ToolParam(description = "定义 id(definitionId,wf_ 前缀)") String definitionId,
            @ToolParam(description = "单节点 JSON 文本(id 可省略;type 必填 start/command/ai/askUser;"
                    + "command 节点带 command,ai 节点带 agent,input 支持 {{var}} 模板,"
                    + "askUser 节点带 input/options/answerVar)") String node) {
        Definition d = loadDefinition(definitionId);
        if (d == null) {
            return err("NOT_FOUND: " + requireDefinitionId(definitionId));
        }
        NodeDef n;
        try {
            n = Json.convert(parseObject(node, "node"), NodeDef.class);
        } catch (BadParamsException e) {
            return err(e.getMessage());
        }
        if (n.id() == null || n.id().isBlank()) {
            n = withNodeId(n, uniqueNodeId(d));
        }
        List<String> errors = DefinitionValidator.validateNodeLocal(n);
        if (!errors.isEmpty()) {
            return Json.write(Map.of("error", "节点局部校验失败", "details", errors));
        }
        if (nodeIdsOf(d).contains(n.id())) {
            return err("节点 id 已存在: " + n.id() + "(增量添加不覆盖已有节点;请改名或改用 workflow_node_update)");
        }
        List<NodeDef> nodes = new ArrayList<>(d.nodesOrEmpty());
        nodes.add(n);
        Definition saved = store.saveDefinitionUnchecked(d.workspaceId(), withNodes(d, nodes));
        List<String> warnings = new ArrayList<>(DefinitionValidator.nodeSemanticWarnings(n));
        warnings.addAll(graphWarnings(saved));
        return Json.write(withWarnings(Json.obj().put("id", n.id()), warnings));
    }

    @Tool(description = "读取工作流定义中的<b>单个节点</b>(含该节点的入边/出边摘要,便于连线决策)。"
            + "返回 {node(节点 JSON), incomingEdges:[{id,from,condition?}], outgoingEdges:[{id,to,condition?}]};"
            + "节点不存在返回 {error}。全图请用 workflow_get。",
            resultConverter = PlainTextToolCallResultConverter.class)
    public String workflow_node_get(
            @ToolParam(description = "定义 id(definitionId,wf_ 前缀)") String definitionId,
            @ToolParam(description = "节点 id") String nodeId) {
        Definition d = loadDefinition(definitionId);
        if (d == null) {
            return err("NOT_FOUND: " + requireDefinitionId(definitionId));
        }
        NodeDef n = findNode(d, nodeId);
        if (n == null) {
            return err("NOT_FOUND: 节点 " + requireNodeId(nodeId) + " @" + d.id());
        }
        ArrayNode incoming = Json.arr();
        ArrayNode outgoing = Json.arr();
        for (EdgeDef e : d.edgesOrEmpty()) {
            if (e == null) {
                continue;
            }
            if (nodeId.trim().equals(e.to())) {
                incoming.add(edgeBrief(e));
            }
            if (nodeId.trim().equals(e.from())) {
                outgoing.add(edgeBrief(e));
            }
        }
        return Json.write(Json.obj().set("node", Json.toJson(n))
                .set("incomingEdges", incoming).set("outgoingEdges", outgoing));
    }

    @Tool(description = "<b>增量更新</b>工作流定义中的一个节点(合并语义:patch JSON 里给出的字段覆盖旧值,"
            + "未提及的字段保留;显式传 null 清空该字段;patch 里的 id 字段被忽略,以 nodeId 参数为准;"
            + "type 可改;enabled 可置 false 禁用节点/null 或 true 恢复启用——禁用节点运行时不执行,"
            + "调度即跳过并沿贯通出边继续下游;start 节点不可禁用)。不做全量图校验,内容缺失"
            + "(如 command 清空)以 warnings 提示。禁用动作带增量校验:①该节点启用的出边必须"
            + "至多一条(多条时返回 {error, details} 提示先用 workflow_edge_update 把多余出边"
            + "置 enabled:false 或删除,仅留一条贯通边);②该节点的输出变量(启用出边 assigns 变量/"
            + "askUser 的 answerVar/派生的边 input 变量)被某个未禁用下游节点引用时拒绝,"
            + "返回 {error, details}(逐项提示先禁用下游节点),不落盘。"
            + "返回 {id, node(更新后完整节点), warnings?}。",
            resultConverter = PlainTextToolCallResultConverter.class)
    public String workflow_node_update(
            @ToolParam(description = "定义 id(definitionId,wf_ 前缀)") String definitionId,
            @ToolParam(description = "要更新的节点 id") String nodeId,
            @ToolParam(description = "节点 patch JSON 文本(合并语义:给出字段覆盖/新增,未提及保留,"
                    + "显式 null 清空;id 字段被忽略)") String patch) {
        Definition d = loadDefinition(definitionId);
        if (d == null) {
            return err("NOT_FOUND: " + requireDefinitionId(definitionId));
        }
        String id = requireNodeId(nodeId);
        NodeDef existing = findNode(d, id);
        if (existing == null) {
            return err("NOT_FOUND: 节点 " + id + " @" + d.id());
        }
        NodeDef merged;
        try {
            merged = withNodeId(mergeNode(existing, parseObject(patch, "patch")), id);
        } catch (BadParamsException e) {
            return err(e.getMessage());
        }
        List<String> errors = DefinitionValidator.validateNodeLocal(merged);
        if (!errors.isEmpty()) {
            return Json.write(Map.of("error", "节点局部校验失败", "details", errors));
        }
        // 禁用动作的增量阻断（本次 patch 把节点置为 disabled 时才检查）：①贯通出边
        // 唯一性——禁用节点只允许一条启用的出边，多条时先禁用/删除多余出边（提示见
        // DefinitionValidator#disabledNodeEdgeConflicts）；②禁用节点的输出变量若被
        // 未禁用下游节点引用，运行时会渲染为空值——逐项回带冲突文案，不落盘（提示
        // 先禁用下游节点或恢复启用；文案见 DefinitionValidator#disabledNodeConflicts）
        if (merged.isDisabled() && !existing.isDisabled()) {
            List<String> conflicts = new ArrayList<>(
                    DefinitionValidator.disabledNodeEdgeConflicts(d, id));
            conflicts.addAll(DefinitionValidator.disabledNodeConflicts(d, id));
            if (!conflicts.isEmpty()) {
                return Json.write(Map.of("error", "节点禁用校验失败", "details", conflicts));
            }
        }
        List<NodeDef> nodes = new ArrayList<>();
        for (NodeDef n : d.nodesOrEmpty()) {
            nodes.add(n != null && id.equals(n.id()) ? merged : n);
        }
        Definition saved = store.saveDefinitionUnchecked(d.workspaceId(), withNodes(d, nodes));
        List<String> warnings = new ArrayList<>(DefinitionValidator.nodeSemanticWarnings(merged));
        warnings.addAll(graphWarnings(saved));
        return Json.write(withWarnings(Json.obj().put("id", id).set("node", Json.toJson(merged)), warnings));
    }

    @Tool(description = "删除工作流定义中的一个节点,<b>级联删除</b>引用它的全部入边/出边"
            + "(返回 removedEdges 列表)。不做全量图校验;删掉唯一 start 节点会以 warnings 提示"
            + "(增量编辑允许中间态,运行前需补)。返回 {ok, removedEdges:[边 id...], warnings?}。",
            resultConverter = PlainTextToolCallResultConverter.class)
    public String workflow_node_delete(
            @ToolParam(description = "定义 id(definitionId,wf_ 前缀)") String definitionId,
            @ToolParam(description = "要删除的节点 id") String nodeId) {
        Definition d = loadDefinition(definitionId);
        if (d == null) {
            return err("NOT_FOUND: " + requireDefinitionId(definitionId));
        }
        String id = requireNodeId(nodeId);
        NodeDef existing = findNode(d, id);
        if (existing == null) {
            return err("NOT_FOUND: 节点 " + id + " @" + d.id());
        }
        List<NodeDef> nodes = new ArrayList<>();
        for (NodeDef n : d.nodesOrEmpty()) {
            if (n == null || !id.equals(n.id())) {
                nodes.add(n);
            }
        }
        List<String> removedEdges = new ArrayList<>();
        List<EdgeDef> edges = new ArrayList<>();
        for (EdgeDef e : d.edgesOrEmpty()) {
            if (e != null && (id.equals(e.from()) || id.equals(e.to()))) {
                removedEdges.add(e.id());
            } else {
                edges.add(e);
            }
        }
        Definition saved = store.saveDefinitionUnchecked(d.workspaceId(),
                withEdges(withNodes(d, nodes), edges));
        return Json.write(withWarnings(Json.obj().put("ok", true).set("removedEdges",
                Json.toJson(removedEdges)), graphWarnings(saved)));
    }

    @Tool(description = "向工作流定义<b>增量添加一条边</b>(连线:源节点完成时按 condition 求值,满足则激活)。"
            + "参数 edge 是单边 JSON 文本({id?,from,to,condition?,assigns?,input?,enabled?};"
            + "id 可省略自动分配 we_ 前缀;enabled=false 禁用该边——运行时不激活,典型用途是给"
            + "禁用节点收敛贯通路径:禁用节点的启用出边至多一条)。"
            + "<b>不要求 from/to 引用的节点已存在</b>(先连线后补节点,悬空以 warnings 提示);"
            + "只做单边局部校验(id 唯一/from 非空/to 非空/condition 类型与参数合法/正则可编译/"
            + "assigns 与边 input 结构合法),失败返回 {error, details};成功返回 {id, warnings?}"
            + "(图级问题以 warnings 提示,如给禁用节点加出第二条启用出边)。",
            resultConverter = PlainTextToolCallResultConverter.class)
    public String workflow_edge_add(
            @ToolParam(description = "定义 id(definitionId,wf_ 前缀)") String definitionId,
            @ToolParam(description = "单边 JSON 文本(id 可省略;from/to 必填;condition.type ∈ always/"
                    + "onSuccess/onError/exitCode(带 value)/outputContains/outputNotContains/"
                    + "outputEquals/outputMatches(带 pattern),缺省 always)") String edge) {
        Definition d = loadDefinition(definitionId);
        if (d == null) {
            return err("NOT_FOUND: " + requireDefinitionId(definitionId));
        }
        EdgeDef e;
        try {
            e = Json.convert(parseObject(edge, "edge"), EdgeDef.class);
        } catch (BadParamsException ex) {
            return err(ex.getMessage());
        }
        if (e.id() == null || e.id().isBlank()) {
            e = withEdgeId(e, uniqueEdgeId(d));
        }
        List<String> errors = DefinitionValidator.validateEdgeLocal(e);
        if (!errors.isEmpty()) {
            return Json.write(Map.of("error", "边局部校验失败", "details", errors));
        }
        if (edgeIdsOf(d).contains(e.id())) {
            return err("边 id 已存在: " + e.id() + "(增量添加不覆盖已有边;请改名或改用 workflow_edge_update)");
        }
        List<EdgeDef> edges = new ArrayList<>(d.edgesOrEmpty());
        edges.add(e);
        Definition saved = store.saveDefinitionUnchecked(d.workspaceId(), withEdges(d, edges));
        return Json.write(withWarnings(Json.obj().put("id", e.id()), graphWarnings(saved)));
    }

    @Tool(description = "<b>增量更新</b>工作流定义中的一条边(合并语义:patch JSON 给出的字段覆盖旧值,"
            + "未提及保留;显式 null 清空——condition 清空即恒激活 always、enabled 清空即恢复启用;"
            + "patch 里的 id 字段被忽略,以 edgeId 参数为准;from/to 可改,可指向尚未存在的节点,"
            + "悬空以 warnings 提示;enabled 可置 false 禁用该边/true 或 null 恢复启用——禁用的边"
            + "运行时不激活、其 assigns/input 变量不再写入,禁用节点的多余出边用它收敛贯通路径)。"
            + "返回 {id, edge(更新后完整边), warnings?}。",
            resultConverter = PlainTextToolCallResultConverter.class)
    public String workflow_edge_update(
            @ToolParam(description = "定义 id(definitionId,wf_ 前缀)") String definitionId,
            @ToolParam(description = "要更新的边 id") String edgeId,
            @ToolParam(description = "边 patch JSON 文本(合并语义;id 字段被忽略)") String patch) {
        Definition d = loadDefinition(definitionId);
        if (d == null) {
            return err("NOT_FOUND: " + requireDefinitionId(definitionId));
        }
        String id = requireEdgeId(edgeId);
        EdgeDef existing = findEdge(d, id);
        if (existing == null) {
            return err("NOT_FOUND: 边 " + id + " @" + d.id());
        }
        EdgeDef merged;
        try {
            merged = withEdgeId(mergeEdge(existing, parseObject(patch, "patch")), id);
        } catch (BadParamsException e) {
            return err(e.getMessage());
        }
        List<String> errors = DefinitionValidator.validateEdgeLocal(merged);
        if (!errors.isEmpty()) {
            return Json.write(Map.of("error", "边局部校验失败", "details", errors));
        }
        List<EdgeDef> edges = new ArrayList<>();
        for (EdgeDef e : d.edgesOrEmpty()) {
            edges.add(e != null && id.equals(e.id()) ? merged : e);
        }
        Definition saved = store.saveDefinitionUnchecked(d.workspaceId(), withEdges(d, edges));
        return Json.write(withWarnings(Json.obj().put("id", id).set("edge", Json.toJson(merged)),
                graphWarnings(saved)));
    }

    @Tool(description = "删除工作流定义中的一条边(按 edgeId;不动节点)。不做全量图校验,"
            + "删除导致的图级问题以 warnings 提示。返回 {ok, warnings?}。",
            resultConverter = PlainTextToolCallResultConverter.class)
    public String workflow_edge_delete(
            @ToolParam(description = "定义 id(definitionId,wf_ 前缀)") String definitionId,
            @ToolParam(description = "要删除的边 id") String edgeId) {
        Definition d = loadDefinition(definitionId);
        if (d == null) {
            return err("NOT_FOUND: " + requireDefinitionId(definitionId));
        }
        String id = requireEdgeId(edgeId);
        EdgeDef existing = findEdge(d, id);
        if (existing == null) {
            return err("NOT_FOUND: 边 " + id + " @" + d.id());
        }
        List<EdgeDef> edges = new ArrayList<>();
        for (EdgeDef e : d.edgesOrEmpty()) {
            if (e == null || !id.equals(e.id())) {
                edges.add(e);
            }
        }
        Definition saved = store.saveDefinitionUnchecked(d.workspaceId(), withEdges(d, edges));
        return Json.write(withWarnings(Json.obj().put("ok", true), graphWarnings(saved)));
    }

    // ── 增量编辑内部 ──────────────────────────────────────

    /** 按 id 全局取定义（与 workflow_get/workflow_delete 同口径;id 全局唯一键;NOT_FOUND = null）。 */
    private Definition loadDefinition(String definitionId) {
        String defId = requireDefinitionId(definitionId);
        return store.findDefinition(defId).orElse(null);
    }

    private static NodeDef findNode(Definition d, String nodeId) {
        String id = requireNodeId(nodeId);
        for (NodeDef n : d.nodesOrEmpty()) {
            if (n != null && id.equals(n.id())) {
                return n;
            }
        }
        return null;
    }

    private static EdgeDef findEdge(Definition d, String edgeId) {
        String id = requireEdgeId(edgeId);
        for (EdgeDef e : d.edgesOrEmpty()) {
            if (e != null && id.equals(e.id())) {
                return e;
            }
        }
        return null;
    }

    /** 节点 patch JSON 解析（JSON 对象文本 → 树;解析失败抛 BadParamsException）。 */
    private static ObjectNode parseObject(String text, String what) {
        if (text == null || text.isBlank()) {
            throw new BadParamsException(what + " 参数不能为空(JSON 文本)");
        }
        JsonNode tree;
        try {
            tree = Json.parse(text);
        } catch (RuntimeException e) {
            throw new BadParamsException(what + " JSON 解析失败: " + e.getMessage());
        }
        if (!(tree instanceof ObjectNode obj)) {
            throw new BadParamsException(what + " 必须是 JSON 对象文本");
        }
        return obj;
    }

    /**
     * 合并语义的节点 patch：现有节点序列化树 + patch 覆盖（patch 的 id 忽略——定位以
     * 参数为准;显式 null 清空字段;嵌套对象/数组整体替换）。返回未定 id 的合并节点,
     * 由调用方 withNodeId 回填定位 id。
     */
    private static NodeDef mergeNode(NodeDef existing, ObjectNode patch) {
        ObjectNode tree = (ObjectNode) Json.toJson(existing);
        applyPatch(tree, patch);
        return Json.convert(tree, NodeDef.class);
    }

    /** 合并语义的边 patch（同 {@link #mergeNode};condition/assigns/input 整体替换）。 */
    private static EdgeDef mergeEdge(EdgeDef existing, ObjectNode patch) {
        ObjectNode tree = (ObjectNode) Json.toJson(existing);
        applyPatch(tree, patch);
        return Json.convert(tree, EdgeDef.class);
    }

    /** patch 应用：id 键忽略;显式 null = 删除键(清空);其余 set(嵌套结构整体替换)。 */
    private static void applyPatch(ObjectNode tree, ObjectNode patch) {
        for (Map.Entry<String, JsonNode> e : patch.properties()) {
            if ("id".equals(e.getKey())) {
                continue;
            }
            if (e.getValue() == null || e.getValue().isNull()) {
                tree.remove(e.getKey());
            } else {
                tree.set(e.getKey(), e.getValue());
            }
        }
    }

    /** 节点 record 同构换 id（record 不可变,增量编辑的定位 id 回填用）。 */
    private static NodeDef withNodeId(NodeDef n, String id) {
        return new NodeDef(id, n.type(), n.name(), n.x(), n.y(), n.command(), n.timeoutMs(),
                n.maxRuns(), n.agent(), n.modelConfigId(), n.input(), n.systemPrompt(),
                n.joinMode(), n.options(), n.answerVar(), n.enabled(), n.inheritAgent());
    }

    /** 边 record 同构换 id（record 不可变,增量编辑的定位 id 回填用）。 */
    private static EdgeDef withEdgeId(EdgeDef e, String id) {
        return new EdgeDef(id, e.from(), e.to(), e.condition(), e.assigns(), e.input(),
                e.enabled());
    }

    /** 定义 record 同构换节点列表（其余字段逐项保留）。 */
    private static Definition withNodes(Definition d, List<NodeDef> nodes) {
        return new Definition(d.schemaVersion(), d.id(), d.name(), d.description(), d.workspaceId(),
                d.createdAt(), d.updatedAt(), d.variables(), d.agentConfigId(), d.onError(),
                d.supervisor(), nodes, d.edges());
    }

    /** 定义 record 同构换边列表。 */
    private static Definition withEdges(Definition d, List<EdgeDef> edges) {
        return new Definition(d.schemaVersion(), d.id(), d.name(), d.description(), d.workspaceId(),
                d.createdAt(), d.updatedAt(), d.variables(), d.agentConfigId(), d.onError(),
                d.supervisor(), d.nodes(), edges);
    }

    /** 定义内未占用节点 id（wn_ 前缀短 id,与画布前端本地 id 同族）。 */
    private static String uniqueNodeId(Definition d) {
        Set<String> ids = nodeIdsOf(d);
        while (true) {
            String id = ShortIds.next("wn");
            if (!ids.contains(id)) {
                return id;
            }
        }
    }

    /** 定义内未占用边 id（we_ 前缀短 id）。 */
    private static String uniqueEdgeId(Definition d) {
        Set<String> ids = edgeIdsOf(d);
        while (true) {
            String id = ShortIds.next("we");
            if (!ids.contains(id)) {
                return id;
            }
        }
    }

    private static Set<String> nodeIdsOf(Definition d) {
        Set<String> ids = new LinkedHashSet<>();
        for (NodeDef n : d.nodesOrEmpty()) {
            if (n != null && n.id() != null) {
                ids.add(n.id());
            }
        }
        return ids;
    }

    private static Set<String> edgeIdsOf(Definition d) {
        Set<String> ids = new LinkedHashSet<>();
        for (EdgeDef e : d.edgesOrEmpty()) {
            if (e != null && e.id() != null) {
                ids.add(e.id());
            }
        }
        return ids;
    }

    /**
     * 编辑后的图级问题清单（非阻断 warnings,逐项可自纠）：缺 start、悬空边（from/to
     * 引用的节点不存在）、禁用节点的输出变量下游引用冲突（保存会被全量校验拒——
     * {@link DefinitionValidator#disabledNodeConflicts} 同口径文案,提示先禁用下游
     * 节点或恢复启用）。全量校验在运行入口强制——这里的清单只提示「当前中间态离
     * 可运行还差什么」。
     */
    private static List<String> graphWarnings(Definition d) {
        List<String> w = new ArrayList<>();
        boolean hasStart = false;
        for (NodeDef n : d.nodesOrEmpty()) {
            if (n != null && NodeDef.TYPE_START.equals(n.type())) {
                hasStart = true;
                break;
            }
        }
        if (!hasStart) {
            w.add("定义当前没有 start 节点(全量校验要求有且仅有一个;增量编辑允许中间态,运行前需补)");
        }
        Set<String> ids = nodeIdsOf(d);
        for (EdgeDef e : d.edgesOrEmpty()) {
            if (e == null) {
                continue;
            }
            if (e.from() != null && !e.from().isBlank() && !ids.contains(e.from())) {
                w.add("边 " + e.id() + " 的 from 引用的节点不存在: " + e.from()
                        + "(悬空边;增量编辑允许,运行前需补节点)");
            }
            if (e.to() != null && !e.to().isBlank() && !ids.contains(e.to())) {
                w.add("边 " + e.id() + " 的 to 引用的节点不存在: " + e.to()
                        + "(悬空边;增量编辑允许,运行前需补节点)");
            }
        }
        // 禁用节点：start 禁用 = 无可运行图；其余禁用节点跑贯通出边唯一性
        // （启用的出边至多一条——workflow_edge_update 置 enabled:false 或删除多余边）
        // 与输出变量下游引用冲突（增量编辑中间态非阻断提示;保存/运行入口硬拒）
        for (NodeDef n : d.nodesOrEmpty()) {
            if (n == null || n.id() == null || !n.isDisabled()) {
                continue;
            }
            if (NodeDef.TYPE_START.equals(n.type())) {
                w.add("start 节点不可禁用(流程起点唯一,禁用即无可运行图;全量校验会拒绝保存)");
            } else {
                w.addAll(DefinitionValidator.disabledNodeEdgeConflicts(d, n.id()));
                w.addAll(DefinitionValidator.disabledNodeConflicts(d, n.id()));
            }
        }
        return w;
    }

    /** meta 响应投影（save 后读回——normalize 可能已把显式清空的 onError 回落 supervisor）。 */
    private static ObjectNode metaResponse(Definition saved) {
        ObjectNode meta = Json.obj()
                .put("name", orEmpty(saved.name()))
                .put("description", orEmpty(saved.description()))
                .put("agentConfigId", orEmpty(saved.agentConfigId()));
        meta.set("variables", Json.toJson(saved.variablesOrEmpty()));
        meta.set("onError", Json.toJson(saved.onError()));
        meta.set("supervisor",
                saved.supervisor() == null ? Json.obj() : Json.toJson(saved.supervisor()));
        return Json.obj().put("id", saved.id()).set("meta", meta);
    }

    /**
     * meta 更新的按需提示：patch <b>显式 null 清空</b>了回落型字段时提醒生效值变化
     * （onError 缺省 supervisor、agentConfigId 缺省系统默认模型、supervisor 缺省默认模板）
     * ——无清空动作则不带 warnings（与模型约定:无 warnings = 无需关注）。
     */
    private static List<String> metaWarnings(ObjectNode patch, Definition saved) {
        List<String> w = new ArrayList<>();
        if (isNullKey(patch, "onError")) {
            w.add("onError 已显式清空,保存时回落缺省 supervisor 策略(当前生效: "
                    + onErrorWire(saved.onError()) + ")");
        }
        if (isNullKey(patch, "agentConfigId")) {
            w.add("agentConfigId 已显式清空: AI 节点未配 modelConfigId 时将使用系统默认模型");
        }
        if (isNullKey(patch, "supervisor") && saved.onError() == OnError.SUPERVISOR) {
            w.add("supervisor 配置已显式清空(onError=supervisor):督导将使用默认模板");
        }
        return w;
    }

    private static boolean isNullKey(ObjectNode n, String key) {
        return n.has(key) && n.get(key).isNull();
    }

    /** OnError → wire 名（与 @JsonProperty 序列化值一致）。 */
    private static String onErrorWire(OnError e) {
        if (e == null) {
            return "";
        }
        return switch (e) {
            case FAIL -> "fail";
            case SUPERVISOR -> "supervisor";
            case ASK_USER -> "askUser";
        };
    }

    /** 响应组装：warnings 非空才带键（与模型约定:无 warnings = 当前图无图级问题）。 */
    private static ObjectNode withWarnings(ObjectNode resp, List<String> warnings) {
        if (warnings != null && !warnings.isEmpty()) {
            ArrayNode arr = Json.arr();
            for (String w : warnings) {
                arr.add(w);
            }
            resp.set("warnings", arr);
        }
        return resp;
    }

    /** 节点关联边摘要（node_get 投影:id + 对端 + 条件;禁用边带 enabled:false 标记）。 */
    private static ObjectNode edgeBrief(EdgeDef e) {
        ObjectNode n = Json.obj()
                .put("id", orEmpty(e.id()))
                .put("from", orEmpty(e.from()))
                .put("to", orEmpty(e.to()));
        if (e.condition() != null) {
            n.set("condition", Json.toJson(e.condition()));
        }
        if (e.isDisabled()) {
            n.put("enabled", false);
        }
        return n;
    }

    private static String requireNodeId(String nodeId) {
        if (nodeId == null || nodeId.isBlank()) {
            throw new BadParamsException("nodeId 不能为空");
        }
        return nodeId.trim();
    }

    private static String requireEdgeId(String edgeId) {
        if (edgeId == null || edgeId.isBlank()) {
            throw new BadParamsException("edgeId 不能为空");
        }
        return edgeId.trim();
    }

    // ══════════════════════════ 运行与实例查询（§7.20） ══════════════════════════

    @Tool(description = "在当前任务内运行一个工作流并<b>阻塞至终态</b>(实例运行期间本工具不返回,节点过程以子 agent 会话"
            + "与 wf.node 轨迹形式实时呈现在任务页)。参数:definitionId 必填;variables 可选(JSON 文本 {k:v});"
            + "workspace 可选(缺省=当前任务工作区)。运行前做全量校验兜底(经节点/边维度增量编辑的中间态"
            + "定义会被逐项拒绝,返回 {error,details},修复后再运行)。返回:done → {instanceId,status:'done',durationMs,nodes:[节点摘要]"
            + ",warning+pendingNodes/failedNodes?(存在真断链候选时携带——pending=入边激活过却没跑成,failed=失败被条件出边接住;"
            + "带节点 id 便于定位;分支未激活的节点已置 dormant(未激活)不进告警,成功路径零告警,done 且无 warning 即干净完成)};"
            + "failed → {error,nodeId,runNo,message,context(失败节点历史输出摘要),hint:可用 workflow_rerun 从中断节点续跑}"
            + "(节点失败不自动重试:首败即分流——有满足条件的出边则分支接管,无人接住才走定义级 onError 策略);"
            + "cancelled → 结构化说明。询问用户节点挂起<b>不返回</b>:工作流直接向用户发起弹窗,本工具阻塞至用户作答、"
            + "实例续跑到终态才返回,主 agent 无需介入也无需轮询(waiting-user 仅在 onError=askUser 错误决策挂起时返回)。"
            + "校验失败返回 {error,details[逐项原因]}。",
            resultConverter = PlainTextToolCallResultConverter.class)
    public String workflow_run(
            @ToolParam(description = "定义 id(wf_ 前缀,来自 workflow_create 返回或 workflow_list)") String definitionId,
            @ToolParam(description = "运行变量 JSON 文本 {k:v}(可选,必填变量缺失会报错)", required = false) String variables,
            @ToolParam(description = "工作区根绝对路径(可选,缺省=当前任务工作区)", required = false) String workspace) {
        if (definitionId == null || definitionId.isBlank()) {
            return err("definitionId 不能为空");
        }
        Map<String, String> vars;
        try {
            vars = variablesOf(variables);
        } catch (BadParamsException e) {
            return err(e.getMessage());
        }
        String wsId;
        try {
            wsId = workspaceId(workspace);
        } catch (BadParamsException e) {
            return err(e.getMessage());
        }
        Optional<Definition> found = store.getDefinition(wsId, definitionId.trim());
        if (found.isEmpty()) {
            return err("NOT_FOUND: " + definitionId.trim() + " @工作区 " + wsId);
        }
        // 全量校验兜底：定义可能经节点/边维度增量编辑处于中间态（悬空边/缺 start/
        // 内容缺失——saveDefinitionUnchecked 免全量校验落盘），运行是显式意图，此处
        // 必须过全量校验（逐项 details 供模型回到增量编辑工具修复后再运行）
        List<String> defErrors = DefinitionValidator.validate(found.get());
        if (!defErrors.isEmpty()) {
            return Json.write(Map.of("error",
                    "定义校验失败(增量编辑中间态未修复,请用 workflow_node_update/"
                            + "workflow_edge_add/update/delete 修复后重试)",
                    "details", defErrors));
        }
        try {
            engine.validateForRun(found.get(), vars);
        } catch (BadParamsException e) {
            return err(e.getMessage());
        }
        // 任务内运行:ToolContext 本身即 origin 任务 ExecContext(subjectId=taskId)
        InstanceMeta meta = store.createInstance(found.get(), vars, ctx.subjectId());
        InstanceMeta terminal;
        try {
            engine.start(meta, ctx);
            terminal = awaitTerminalInterruptible(meta.id());
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            cascadeCancel(meta.id());
            throw new AgentCancelledException("task cancelled");
        }
        return runResult(terminal);
    }

    @Tool(description = "从<b>失败</b>的工作流实例中断节点续跑(介入修复:failed→running,runNo 延续,events/runs 继续追加;"
            + "已完成节点不重跑,只重跑指定节点及其下游;命名 agent 复用同一会话,上下文从任务档案原样恢复)。"
            + "参数:instanceId 必填(失败实例);nodeId 可选(缺省=失败节点,可指定任意节点重开该分支);"
            + "input 可选(替换该节点输入,retryWithInput 语义,AI 节点输入支持 {{var}} 模板)。"
            + "仅 failed 实例可重跑;再失败可再次调用(幂等链);实例关联的原任务已结束/删除时报错"
            + "(会话档案在原任务目录,只能重新 workflow_run 全新运行)。阻塞语义同 workflow_run"
            + "(运行至终态才返回,任务停止级联取消),返回形态同 workflow_run。",
            resultConverter = PlainTextToolCallResultConverter.class)
    public String workflow_rerun(
            @ToolParam(description = "失败实例 id(wi_ 前缀,来自 workflow_run 失败返回)") String instanceId,
            @ToolParam(description = "重开节点 id(可选,缺省=失败节点;可指定任意节点从头重开该分支)", required = false) String nodeId,
            @ToolParam(description = "替换该节点输入的文本(可选,retryWithInput 语义;AI 节点支持 {{var}} 变量模板)", required = false) String input) {
        String id = requireInstanceId(instanceId);
        Optional<InstanceMeta> found = store.findInstance(id);
        if (found.isEmpty()) {
            return err("NOT_FOUND: " + id);
        }
        InstanceMeta m = found.get();
        if (m.status() != InstanceStatus.FAILED) {
            return err("实例不可重跑(当前状态 " + statusWire(m.status()) + "): 仅 failed 实例可从中断节点续跑");
        }
        // origin 任务存活校验:实例关联任务须即当前任务且未收口(会话档案在任务目录,
        // 任务结束/换任务即不可复用——AI 节点上下文无法重建,只能全新运行);
        // 无 originTaskId(RPC 直启的纯命令流)允许无绑定重跑(无 AI 节点无需任务域)
        if (m.originTaskId() != null
                && (!m.originTaskId().equals(ctx.subjectId()) || ctx.terminal())) {
            return err("原任务已结束/删除,无法复用会话上下文,只能全新运行(重新 workflow_run):"
                    + " 实例关联任务 " + m.originTaskId() + ",当前任务 " + ctx.subjectId());
        }
        InstanceMeta terminal;
        try {
            engine.rerun(id, nodeId, input, ctx);
            terminal = awaitTerminalInterruptible(id);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            cascadeCancel(id);
            throw new AgentCancelledException("task cancelled");
        } catch (BadParamsException | dev.everyagent.plugin.api.exception.NotFoundException e) {
            return err(e.getMessage());
        }
        return runResult(terminal);
    }

    @Tool(description = "查询工作流实例状态摘要 {instanceId,definitionName,status,variables,nodeStates(节点进度;"
            + "节点 status 词表 pending/running/done/skipped/dormant(未激活——本次运行分支未走到,"
            + "不计告警)/failed/cancelled),"
            + "error?,pendingDecision?,durationMs,originTaskId?}。不含定义快照全图(需要定义用 workflow_get)。",
            resultConverter = PlainTextToolCallResultConverter.class)
    public String workflow_instance_status(
            @ToolParam(description = "实例 id(wi_ 前缀,来自 workflow_run 返回)") String instanceId) {
        String id = requireInstanceId(instanceId);
        Optional<InstanceMeta> found = store.findInstance(id);
        if (found.isEmpty()) {
            return err("NOT_FOUND: " + id);
        }
        InstanceMeta m = found.get();
        ObjectNode n = Json.obj()
                .put("instanceId", m.id())
                .put("definitionId", orEmpty(m.definitionId()))
                .put("definitionName", orEmpty(m.definitionName()))
                .put("workspaceId", orEmpty(m.workspaceId()))
                .put("status", statusWire(m.status()))
                .put("createdAt", m.createdAt() == null ? 0L : m.createdAt())
                .put("durationMs", m.durationMs() == null ? 0L : m.durationMs());
        if (m.originTaskId() != null) {
            n.put("originTaskId", m.originTaskId());
        }
        if (m.error() != null) {
            n.set("error", Json.toJson(m.error()));
        }
        if (m.pendingDecision() != null) {
            n.set("pendingDecision", Json.toJson(m.pendingDecision()));
        }
        if (!m.variablesOrEmpty().isEmpty()) {
            n.set("variables", Json.toJson(m.variablesOrEmpty()));
        }
        if (m.nodeStates() != null) {
            ArrayNode nodes = Json.arr();
            Definition snap = m.definitionSnapshot();
            m.nodeStates().forEach((nodeId, st) -> {
                nodes.add(Json.obj()
                        .put("nodeId", nodeId)
                        .put("nodeName", snap == null ? nodeId : displayNameOf(snap, nodeId))
                        .put("status", st.status() == null ? "" : st.status())
                        .put("runCount", st.runCount() == null ? 0 : st.runCount()));
            });
            n.set("nodeStates", nodes);
        }
        return Json.write(n);
    }

    @Tool(description = "查询工作流实例的节点运行日志(runs 记录,按 runNo 升序取末尾 tail 条,缺省 10)。"
            + "可选 nodeId 只看该节点。每条 {runNo,nodeId,nodeName,nodeType,startedAt,durationMs,"
            + "input?,output(stdout/stderr/text 各截断 4000 字符),exitCode?,error?}。",
            resultConverter = PlainTextToolCallResultConverter.class)
    public String workflow_instance_log(
            @ToolParam(description = "实例 id(wi_ 前缀)") String instanceId,
            @ToolParam(description = "节点 id(可选,只看该节点)", required = false) String nodeId,
            @ToolParam(description = "返回末尾条数(可选,缺省 10)", required = false) Integer tail) {
        String id = requireInstanceId(instanceId);
        Optional<InstanceMeta> found = store.findInstance(id);
        if (found.isEmpty()) {
            return err("NOT_FOUND: " + id);
        }
        InstanceMeta m = found.get();
        int t = tail != null && tail > 0 ? tail : LOG_DEFAULT_TAIL;
        List<RunRecord> records = store.listRunRecords(m.workspaceId(), m.id());
        List<RunRecord> filtered = new ArrayList<>();
        for (RunRecord r : records) {
            if (nodeId == null || nodeId.isBlank() || nodeId.trim().equals(r.nodeId())) {
                filtered.add(r);
            }
        }
        // attemptIndex = 该节点第几次尝试(1 起,按全量 runs 顺序;runNo 是实例级全局序号,
        // 二者并存防误读——BUG-06)
        Map<String, Integer> seq = new LinkedHashMap<>();
        int[] attemptOf = new int[filtered.size()];
        for (int i = 0; i < filtered.size(); i++) {
            String nid = filtered.get(i).nodeId();
            attemptOf[i] = nid == null ? 1 : seq.merge(nid, 1, Integer::sum);
        }
        int from = Math.max(0, filtered.size() - t);
        ArrayNode runs = Json.arr();
        for (int i = from; i < filtered.size(); i++) {
            RunRecord r = filtered.get(i);
            ObjectNode n = Json.obj()
                    .put("runNo", r.runNo() == null ? 0 : r.runNo())
                    .put("attemptIndex", attemptOf[i])
                    .put("nodeId", orEmpty(r.nodeId()))
                    .put("nodeName", orEmpty(r.nodeName()))
                    .put("nodeType", orEmpty(r.nodeType()))
                    .put("startedAt", r.startedAt() == null ? 0L : r.startedAt())
                    .put("durationMs", r.durationMs() == null ? 0L : r.durationMs());
            RunRecord.RunInput in = r.input();
            if (in != null && in.rendered() != null) {
                n.put("input", truncate(in.rendered(), LOG_TEXT_TRUNCATE));
            }
            RunRecord.RunOutput out = r.output();
            if (out != null) {
                ObjectNode o = Json.obj();
                if (out.exitCode() != null) {
                    o.put("exitCode", out.exitCode());
                }
                if (out.stdout() != null) {
                    o.put("stdout", truncate(out.stdout(), LOG_TEXT_TRUNCATE));
                }
                if (out.stderr() != null) {
                    o.put("stderr", truncate(out.stderr(), LOG_TEXT_TRUNCATE));
                }
                if (out.text() != null) {
                    o.put("text", truncate(out.text(), LOG_TEXT_TRUNCATE));
                }
                n.set("output", o);
            }
            if (r.error() != null) {
                ObjectNode e = Json.obj().put("message", orEmpty(r.error().message()));
                if (r.error().exitCode() != null) {
                    e.put("exitCode", r.error().exitCode());
                }
                n.set("error", e);
            }
            runs.add(n);
        }
        return Json.write(Json.obj()
                .put("instanceId", m.id())
                .put("total", filtered.size())
                .set("runs", runs));
    }

    @Tool(description = "查询工作流实例事件流(events 直通,按 seq 升序)。参数 afterSeq 游标(可选,默认 0 从头)、"
            + "limit 条数(可选,缺省 50,上限 200)。返回 {events:[{seq(字符串),ts,event,payload}],nextSeq}——"
            + "seq 是雪花 ID 超精度数,一律字符串,续调用 afterSeq=<上次 nextSeq>。",
            resultConverter = PlainTextToolCallResultConverter.class)
    public String workflow_instance_events(
            @ToolParam(description = "实例 id(wi_ 前缀)") String instanceId,
            @ToolParam(description = "起始 seq 游标(可选,默认 0 从头;续调用传上次 nextSeq)", required = false) Long afterSeq,
            @ToolParam(description = "返回条数上限(可选,缺省 50,上限 200)", required = false) Integer limit) {
        String id = requireInstanceId(instanceId);
        Optional<InstanceMeta> found = store.findInstance(id);
        if (found.isEmpty()) {
            return err("NOT_FOUND: " + id);
        }
        InstanceMeta m = found.get();
        long after = afterSeq != null && afterSeq > 0 ? afterSeq : 0L;
        int lim = limit != null && limit > 0 ? Math.min(limit, EVENTS_MAX_LIMIT) : EVENTS_DEFAULT_LIMIT;
        List<EventLine> events = engine.queryEvents(m.id(), after, 0L, lim);
        ArrayNode arr = Json.arr();
        for (EventLine e : events) {
            arr.add(Json.obj()
                    .put("seq", e.seq() == null ? "0" : e.seq())
                    .put("ts", e.ts() == null ? 0L : e.ts())
                    .put("event", orEmpty(e.event()))
                    .set("payload", e.payload() == null ? Json.obj() : e.payload()));
        }
        String nextSeq = events.isEmpty() ? Long.toString(after)
                : events.get(events.size() - 1).seq();
        return Json.write(Json.obj().set("events", arr).put("nextSeq", nextSeq));
    }

    @Tool(description = "取消一个运行中的工作流实例(中断节点线程,挂起决策作废,实例转 cancelled)。"
            + "已终态返回 {error}。",
            resultConverter = PlainTextToolCallResultConverter.class)
    public String workflow_instance_cancel(
            @ToolParam(description = "实例 id(wi_ 前缀)") String instanceId) {
        String id = requireInstanceId(instanceId);
        if (store.findInstance(id).isEmpty()) {
            return err("NOT_FOUND: " + id);
        }
        try {
            engine.cancel(id, "agent");
        } catch (BadParamsException | dev.everyagent.plugin.api.exception.NotFoundException e) {
            return err(e.getMessage());
        }
        return Json.write(Map.of("instanceId", id, "status", "cancelled", "ok", true));
    }

    // ── 内部 ──────────────────────────────────────────────

    /** 解析 + 校验 + 保存；idOverride 非空时覆盖定义 id（update 语义）。 */
    private String saveDefinitionJson(String idOverride, String definitionText) {
        if (definitionText == null || definitionText.isBlank()) {
            return err("definition 参数不能为空(JSON 文本)");
        }
        Definition draft;
        try {
            draft = DefinitionJson.parseText(definitionText);
        } catch (RuntimeException e) {
            return err("定义 JSON 解析失败: " + e.getMessage());
        }
        if (idOverride != null) {
            draft = new Definition(draft.schemaVersion(), idOverride, draft.name(), draft.description(),
                    draft.workspaceId(), draft.createdAt(), draft.updatedAt(), draft.variables(),
                    draft.agentConfigId(), draft.onError(), draft.supervisor(), draft.nodes(), draft.edges());
        }
        // 先跑一遍校验拿逐项错误(供模型自纠),再落盘(store 内会再校验一次,双保险)
        List<String> errors = DefinitionValidator.validate(draft);
        if (!errors.isEmpty()) {
            return Json.write(Map.of("error", "定义校验失败", "details", errors));
        }
        try {
            String wsId = workspaceId(null);
            Definition saved = store.saveDefinition(wsId, draft);
            return Json.write(Map.of("id", saved.id()));
        } catch (BadParamsException e) {
            return err(e.getMessage());
        }
    }

    /**
     * definitionFile 读取（workflow_update 的文件入口）：工作区相对路径经
     * {@code WorkspaceSandbox.resolveExisting} jailed 解析——normalize + 词法前缀 +
     * realpath 双校验，{@code ../} 越界与符号链接逃逸一律拒绝；UTF-8 全文读入。
     * 绑定当前任务工作区根（ctx.workspaceRoot()）。
     */
    private String readWorkspaceFileUtf8(String rel) throws IOException, NotFoundException {
        WorkspaceManager workspaces = ctx.workspaces();
        String root = ctx.workspaceRoot();
        if (workspaces == null || root == null || root.isBlank()) {
            throw new BadParamsException("无法确定当前任务工作区(definitionFile 解析需要工作区根)");
        }
        Path file = workspaces.sandboxFor(root.trim()).resolveExisting(rel);
        return Files.readString(file, StandardCharsets.UTF_8);
    }

    /** 工作区解析：显式 workspace 参数(根路径→注册表 id)优先,缺省=当前任务工作区。 */
    private String workspaceId(String workspace) {
        if (workspace != null && !workspace.isBlank()) {
            String id = ctx.workspaces() == null ? null : ctx.workspaces().idOfRoot(workspace.trim());
            if (id == null) {
                throw new BadParamsException("workspace 未注册或不存在: " + workspace);
            }
            return id;
        }
        String id = ctx.workspaceId();
        if (id == null || id.isBlank()) {
            throw new BadParamsException("无法确定当前工作区(请显式传 workspace 参数)");
        }
        return id;
    }

    private static String requireDefinitionId(String definitionId) {
        if (definitionId == null || definitionId.isBlank()) {
            throw new BadParamsException("definitionId 不能为空");
        }
        return definitionId.trim();
    }

    private static String err(String message) {
        return Json.write(Map.of("error", message));
    }

    /** variables 参数解析（JSON 文本 {k:v} → 字符串表；缺省空表；非对象/非标量 → BAD_PARAMS）。 */
    private static Map<String, String> variablesOf(String variables) {
        if (variables == null || variables.isBlank()) {
            return Map.of();
        }
        JsonNode node;
        try {
            node = Json.parse(variables);
        } catch (RuntimeException e) {
            throw new BadParamsException("variables 必须是 JSON 对象文本 {k:v}: " + e.getMessage());
        }
        if (!node.isObject()) {
            throw new BadParamsException("variables 必须是 JSON 对象文本 {k:v}");
        }
        Map<String, String> out = new LinkedHashMap<>();
        for (Map.Entry<String, JsonNode> e : node.properties()) {
            JsonNode v = e.getValue();
            if (v == null || v.isNull()) {
                continue;
            }
            if (v.isObject() || v.isArray()) {
                throw new BadParamsException("变量 " + e.getKey() + " 的值必须是标量(字符串/数字/布尔)");
            }
            out.put(e.getKey(), v.asString());
        }
        return out;
    }

    /**
     * 阻塞至终态（可中断）：latch 等待窗口 + 任务 terminal() 兜底轮询——任务停止的中断
     * 直达 {@code engine.awaitTerminalMeta} 的 latch await（InterruptedException）；
     * 若中断未直达本线程（reactive 工具执行线程切换的场景），任务状态翻终态后由
     * terminal() 轮询兜住，两条路径都走级联取消 + AgentCancelledException。
     *
     * <p>询问用户节点挂起（pendingDecision.kind=ask）<b>不返回</b>：问题已由引擎弹窗
     * 直发用户，本方法阻塞至作答续跑后的终态——主 agent 零介入，任务保持运行态；
     * 错误决策挂起（onError=askUser，无 kind）无弹窗通道，仍按 waiting-user 结构化
     * 返回交主 agent 转述（决策在工作流实例页落地）。
     */
    private InstanceMeta awaitTerminalInterruptible(String instanceId) throws InterruptedException {
        while (true) {
            InstanceMeta m = engine.awaitTerminalMeta(instanceId, TASK_STOP_POLL_MS);
            if (m != null) {
                return m;
            }
            if (ctx.terminal()) {
                cascadeCancel(instanceId);
                throw new AgentCancelledException("task cancelled");
            }
            InstanceMeta current = store.findInstance(instanceId).orElse(null);
            if (current != null && current.status() == InstanceStatus.WAITING_USER) {
                if (current.pendingDecision() == null || !current.pendingDecision().isAsk()) {
                    return current; // 错误决策挂起：交主 agent 转述
                }
                continue; // 询问节点挂起：弹窗直发用户，阻塞等作答续跑
            }
            if (current == null && !engine.isAlive(instanceId)) {
                return null; // 实例已被删除（终态后）：交 runResult 报不可读
            }
        }
    }

    /** 任务停止的级联取消（尽力而为：实例已终态/不存在时吞掉，取消语义由任务收口兜底）。 */
    private void cascadeCancel(String instanceId) {
        try {
            engine.cancel(instanceId, "task-stopped");
        } catch (RuntimeException e) {
            // 已终态竞态：取消意图已达,不再抛
        }
    }

    /** workflow_run 终态结果投影（done/failed/cancelled/waiting-user 四形）。 */
    private String runResult(InstanceMeta m) {
        if (m == null) {
            return err("实例终态 meta 不可读(实例可能已被删除)");
        }
        ObjectNode n = Json.obj()
                .put("instanceId", m.id())
                .put("definitionName", orEmpty(m.definitionName()))
                .put("status", statusWire(m.status()))
                .put("durationMs", m.durationMs() == null ? 0L : m.durationMs());
        if (m.resumedDurationMs() != null) {
            // durationMs 是实例累计墙钟(含 rerun 前的人工间隔),续跑段单列防误读(BUG-06)
            n.put("resumedDurationMs", m.resumedDurationMs());
        }
        switch (m.status() == null ? InstanceStatus.CREATED : m.status()) {
            case DONE -> {
                n.set("nodes", nodeSummaries(m));
                List<String> pendingIds = nodeIdsOfStatus(m, "pending");
                List<String> failedIds = nodeIdsOfStatus(m, "failed");
                if (!pendingIds.isEmpty() || !failedIds.isEmpty()) {
                    n.put("warning", unreconciledWarning(pendingIds, failedIds));
                    // 三键同现契约:warning 存在时 pendingNodes/failedNodes 恒在(可为空数组)
                    n.set("pendingNodes", Json.toJson(pendingIds));
                    n.set("failedNodes", Json.toJson(failedIds));
                }
            }
            case FAILED -> {
                InstanceMeta.Error err = m.error();
                String nodeId = err == null ? null : err.nodeId();
                int runNo = err != null && err.runNo() != null ? err.runNo() : 0;
                n.put("error", err == null || err.message() == null ? "" : err.message());
                if (nodeId != null) {
                    n.put("nodeId", nodeId);
                }
                n.put("runNo", runNo);
                n.put("message", err == null || err.message() == null ? "" : err.message());
                n.set("context", failureContext(m, nodeId, runNo));
                n.put("hint", "可用 workflow_rerun 从中断节点续跑(修正原因后重试该节点,已完成节点不重跑)");
            }
            case CANCELLED -> n.put("note", "实例在运行中被取消(用户取消或任务停止级联取消),可重新 workflow_run 全新运行");
            case WAITING_USER -> {
                boolean ask = m.pendingDecision() != null && m.pendingDecision().isAsk();
                if (m.pendingDecision() != null) {
                    n.set("pendingDecision", Json.toJson(m.pendingDecision()));
                }
                n.put("note", ask
                        ? "实例挂起等待用户回答(询问用户节点):问题已由工作流直接弹窗给用户,作答后自动续跑,"
                                + "工作流实例页横幅亦可作答。workflow.instance.decide RPC 仅面向前端实例页,"
                                + "主 agent 无代答通道、无需轮询(workflow_run 会阻塞至作答续跑后的终态)"
                        : "实例挂起等待人工决策(onError=askUser):请把 pendingDecision.question 呈现给用户,"
                                + "决策在工作流实例页横幅落地(retry/skip/fail/retryWithInput 四选一)。"
                                + "workflow.instance.decide RPC 仅面向前端实例页,主 agent 无代答通道,"
                                + "之后用 workflow_instance_status 查询后续");
            }
            default -> n.put("note", "实例状态: " + statusWire(m.status()));
        }
        return Json.write(n);
    }

    /** 终态节点摘要（nodeStates 投影 + 展示名）。 */
    private ArrayNode nodeSummaries(InstanceMeta m) {
        ArrayNode nodes = Json.arr();
        if (m.nodeStates() == null) {
            return nodes;
        }
        Definition snap = m.definitionSnapshot();
        m.nodeStates().forEach((nodeId, st) -> nodes.add(Json.obj()
                .put("nodeId", nodeId)
                .put("nodeName", snap == null ? nodeId : displayNameOf(snap, nodeId))
                .put("status", st.status() == null ? "" : st.status())
                .put("runCount", st.runCount() == null ? 0 : st.runCount())));
        return nodes;
    }

    /**
     * done 态的未收净告警（BUG-01c）：实例完成但仍有 pending（真断链候选——入边激活过
     * 却没跑成）或 failed（被 onError 分支接住的失败）节点时，返回体不得是裸 done——
     * 计数 + 节点 id 定位引导核对。分支未激活的节点已由引擎置 dormant（未激活）终态、
     * 不进本告警——成功路径的失败兜底分支零告警，「不要忽略该告警」重新可执行。
     */
    private static String unreconciledWarning(List<String> pendingIds, List<String> failedIds) {
        return "实例已完成,但存在未执行/失败节点(pending=" + shortIdList(pendingIds)
                + ", failed=" + shortIdList(failedIds)
                + ")——真断链候选,请核对 nodes 状态与 workflow_instance_log"
                + "(分支未激活的节点已置 dormant,不属此类)";
    }

    /** 状态词表过滤的节点 id 列表（保持 meta 投影顺序）。 */
    private static List<String> nodeIdsOfStatus(InstanceMeta m, String status) {
        List<String> out = new ArrayList<>();
        if (m.nodeStates() == null) {
            return out;
        }
        for (Map.Entry<String, InstanceMeta.NodeState> e : m.nodeStates().entrySet()) {
            if (status.equals(e.getValue().status())) {
                out.add(e.getKey());
            }
        }
        return out;
    }

    /** 告警文案里的节点定位：N 个以内列 id（"1(stop-pre)"），超出截断（"5(a,b,c,d,…)"）。 */
    private static String shortIdList(List<String> ids) {
        if (ids.isEmpty()) {
            return "0";
        }
        String shown = ids.stream().limit(4).reduce((a, b) -> a + "," + b).orElse("");
        return ids.size() + "(" + shown + (ids.size() > 4 ? ",…" : "") + ")";
    }

    /** 失败节点历史运行输出摘要（该节点全部 runs 的输出裁剪；主 agent 诊断用）。 */
    private ArrayNode failureContext(InstanceMeta m, String nodeId, int failedRunNo) {
        ArrayNode out = Json.arr();
        for (RunRecord r : store.listRunRecords(m.workspaceId(), m.id())) {
            if (nodeId != null && !nodeId.equals(r.nodeId())) {
                continue;
            }
            RunRecord.RunOutput o = r.output();
            String text = o == null ? "" : (o.text() != null ? o.text()
                    : (o.stdout() == null ? "" : o.stdout()) + (o.stderr() == null ? "" : o.stderr()));
            ObjectNode line = Json.obj()
                    .put("runNo", r.runNo() == null ? 0 : r.runNo())
                    .put("status", r.error() == null ? "done" : "failed")
                    .put("output", truncate(text, 400));
            if (r.error() != null) {
                line.put("error", truncate(r.error().message(), 400));
            }
            out.add(line);
        }
        return out;
    }

    private static String requireInstanceId(String instanceId) {
        if (instanceId == null || instanceId.isBlank()) {
            throw new BadParamsException("instanceId 不能为空");
        }
        return instanceId.trim();
    }

    /** 定义快照里节点展示名（缺省回 nodeId；无快照回 nodeId）。 */
    private static String displayNameOf(Definition snap, String nodeId) {
        for (dev.everyagent.plugin.workflow.model.NodeDef n : snap.nodesOrEmpty()) {
            if (n != null && nodeId.equals(n.id())) {
                return n.name() == null || n.name().isBlank() ? nodeId : n.name();
            }
        }
        return nodeId;
    }

    private static String truncate(String s, int max) {
        if (s == null) {
            return "";
        }
        return s.length() <= max ? s : s.substring(0, max) + "…(截断)";
    }

    private static String orEmpty(String s) {
        return s == null ? "" : s;
    }

    /** 状态 → wire 名（与 InstanceStatus @JsonProperty 序列化值一致）。 */
    private static String statusWire(InstanceStatus s) {
        if (s == null) {
            return "";
        }
        return switch (s) {
            case CREATED -> "created";
            case RUNNING -> "running";
            case WAITING_USER -> "waiting-user";
            case DONE -> "done";
            case FAILED -> "failed";
            case CANCELLED -> "cancelled";
        };
    }
}
