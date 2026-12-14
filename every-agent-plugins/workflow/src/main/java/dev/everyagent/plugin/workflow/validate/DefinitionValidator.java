package dev.everyagent.plugin.workflow.validate;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;
import java.util.regex.PatternSyntaxException;

import dev.everyagent.plugin.workflow.engine.NodeRunners;
import dev.everyagent.plugin.workflow.model.ConditionDef;
import dev.everyagent.plugin.workflow.model.Definition;
import dev.everyagent.plugin.workflow.model.EdgeDef;
import dev.everyagent.plugin.workflow.model.NodeDef;
import dev.everyagent.plugin.workflow.model.OnError;
import dev.everyagent.plugin.workflow.model.VariableDef;

/**
 * 工作流定义全量校验（保存/导入前必过；错误列表供 BAD_PARAMS 逐项回显）。
 *
 * <p>规则清单：
 * <ol>
 *   <li>name 非空；node id / edge id 非空且唯一；node type ∈ {start, command, ai, askUser}；</li>
 *   <li>start 节点唯一且必须存在；</li>
 *   <li>边引用的节点（from/to）必须存在；</li>
 *   <li>maxRuns ∈ [1,10]（缺省合法，引擎按 1 处理）；timeoutMs &gt; 0；命令节点 command 非空；</li>
 *   <li>joinMode ∈ {null, "", "none", "all"}（未知取值逐项报错带节点定位；start 节点携带
 *       all 宽松忽略——无入边等价 none，入边数≤1 时 all 亦等价 none，均不报错）；</li>
 *   <li>command / input 中 {@code {{var}}} 引用的变量必须已声明（渲染范围仅此两字段）；</li>
 *   <li>AI 节点引用的 agent 名安全（文件名安全字符集）且不撞保留名
 *       meta/events/runs/agents/supervisor——supervisor 保留给督导会话线；</li>
 *   <li>AI 引用节点（上游已有同名会话线持有者）不允许携带 systemPrompt——定义节点
 *       （拓扑序最早持有者）是唯一事实源，逐项报错并给出定义节点定位；判定复用运行时
 *       同一实现 {@link NodeRunners#upstreamAgentDefinitions}（环上解析到自身时视为
 *       定义节点，携带合法）；</li>
 *   <li><b>会话继承（fork，inheritAgent）</b>：仅 AI 节点可配、名字安全、不得与自身
 *       agent 名同名（同名=引用上游线而非新建分叉线）；继承节点禁配 systemPrompt
 *       （强制随源线根，保前缀缓存）；inheritAgent 必须解析为该节点上游闭包内的会话线名
 *       （禁用边不连通）；继承链无环——单节点结构规则在 {@link #validateNodeLocal}，
 *       图级规则（上游可达 + 链无环）在 {@link #validateInheritance}；</li>
 *   <li>循环允许（不校验环——maxRuns 是运行期兜底）；</li>
 *   <li>outputMatches 正则可编译；exitCode/outputContains 等条件带齐各自参数；</li>
 *   <li>变量名唯一且为 [A-Za-z0-9_-]+（渲染替换的键安全）；</li>
 *   <li><b>边数据传递（assigns/input）</b>：变量名安全；边 input 模板非空；assigns 的
 *       from ∈ {output}；边写入变量（assigns var ∪ 边 input 变量）不得与用户输入变量
 *       同名；<b>assigns 变量禁跨源</b>（具名输出=实例级载体，不同源竞写无静态时序；
 *       同源多边按边列表序后写覆盖合法；边 input 变量=到达即写的路径指令，允许跨源）；
 *       {@code {{var}}} 引用（command/input/边 input 模板三处扫描）必须已声明（用户
 *       变量或某条边的写入变量）且来源可达——节点引用边写入变量要求写入边源节点在
 *       其上游闭包内（环上含自身）、边 input 模板要求写入边源节点在 {@code from}
 *       节点的上游闭包或就是 {@code from} 自身（模板渲染发生在 from 完成时，值须已
 *       就绪；不可达 = 运行时序不确定的空值，创建期即拒）；</li>
 *   <li><b>askUser 询问节点</b>：问题模板 input 非空；候选选项 options ≥1 且无空白项；
 *       answerVar（可选）名安全且不与用户输入变量同名、不与任何边写入变量同名、
 *       不被多个询问节点共写——answerVar 注册为运行时写入源（源=询问节点本身），
 *       下游 {@code {{var}}} 引用经同一「已声明 + 可达」检查。</li>
 *   <li><b>禁用节点（enabled=false）</b>：start 不可禁用（流程起点唯一）；<b>贯通出边
 *       必须唯一</b>——禁用节点运行时调度即 skipped、沿启用的出边贯通下游，启用的出边
 *       多于一条会同时贯通多条分支，故禁用节点的启用出边至多一条，超限逐项报错并提示
 *       先禁用（{@code workflow_edge_update} 置 {@code enabled:false}）或删除多余出边
 *       （单节点维度入口 {@link #disabledNodeEdgeConflicts}）；禁用节点运行时不执行，
 *       其<b>输出变量</b>随之缺失——输出变量集 = 启用出边 assigns 变量 ∪ askUser 的
 *       answerVar ∪ 启用出边 input 模板写入的派生变量（仅当模板引用了前述源头变量时
 *       级联计入）。若某变量被<b>未禁用</b>节点（command/input 模板或其入边的 input
 *       模板）引用，且该变量不存在其他未禁用写入源（派生变量允许跨源——仍有启用源在
 *       写即豁免），逐项报错并提示先禁用下游节点；单节点维度入口
 *       {@link #disabledNodeConflicts}（workflow_node_update 禁用动作的增量阻断）。</li>
 *   <li><b>禁用边（enabled=false）</b>：运行时从图上摘除——不参与激活与 join 等齐，
 *       其 assigns/边 input 写入变量不作为有效写入源（下游 {@code {{var}}} 引用按
 *       「未声明」拒绝——声明放行会变成运行时静默空串）；禁用边本身合法（零出边约束，
 *       收敛禁用节点的贯通路径是其主要用途）。</li>
 * </ol>
 *
 * <p><b>局部校验入口（节点/边维度增量编辑）</b>：{@link #validateNodeLocal} 与
 * {@link #validateEdgeLocal} 只查「无论何时都错」的单节点/单边结构规则（id 引用存在、
 * start 唯一、变量可达等图级规则一律不碰）——渐进编辑的中间态（先建节点后连线、
 * 悬空边、暂缺 start）合法，全量校验留给 create/update/运行入口。
 * {@link #nodeSemanticWarnings} 是 warning 级的「内容未填齐」清单（command/agent/
 * 问题模板/候选选项——先建骨架后补内容的合法空缺），全量路径把它们并入错误列表。
 *
 * <p>{@link #normalize} 在校验通过后调用：onError 缺省 supervisor、schemaVersion 归一、
 * null 列表归空表。<b>不分配 id/时间戳</b>——那是 WorkflowStore 的职责。
 */
public final class DefinitionValidator {

    /** 循环上限界（含）。 */
    public static final int MIN_MAX_RUNS = 1;
    public static final int MAX_MAX_RUNS = 10;

    /** 保留 agent 名：supervisor=督导会话线专用；其余为实例目录保留名（防误用自创格式）。 */
    public static final Set<String> RESERVED_AGENT_NAMES =
            Set.of("meta", "events", "runs", "agents", "supervisor");

    /** 变量名字符集（{{varName}} 渲染键）。 */
    private static final Pattern SAFE_VAR_NAME = Pattern.compile("[A-Za-z0-9_-]{1,64}");

    /** 模板变量引用（仅 command/input 两字段扫描）。 */
    private static final Pattern VAR_REF = Pattern.compile("\\{\\{\\s*([A-Za-z0-9_-]+)\\s*\\}\\}");

    private DefinitionValidator() {
    }

    /** 全量校验；返回逐项错误列表（空=通过）。 */
    public static List<String> validate(Definition d) {
        List<String> errors = new ArrayList<>();
        if (d == null) {
            errors.add("定义为空");
            return errors;
        }
        if (d.name() == null || d.name().isBlank()) {
            errors.add("name 不能为空");
        }
        validateVariables(d, errors);
        Set<String> nodeIds = validateNodes(d, errors);
        Map<String, Set<String>> writeSources = validateEdgeData(d, errors);
        validateEdges(d, nodeIds, errors);
        validateVarRefs(d, writeSources, errors);
        validateInheritance(d, errors);
        validateDisabled(d, errors);
        return errors;
    }

    private static void validateVariables(Definition d, List<String> errors) {
        Set<String> seen = new LinkedHashSet<>();
        for (VariableDef v : d.variablesOrEmpty()) {
            if (v == null) {
                errors.add("variables 含空项");
                continue;
            }
            if (v.name() == null || v.name().isBlank()) {
                errors.add("变量 name 不能为空: " + v.label());
                continue;
            }
            if (!SAFE_VAR_NAME.matcher(v.name()).matches()) {
                errors.add("变量名只能含字母/数字/下划线/连字符(≤64): " + v.name());
                continue;
            }
            if (!seen.add(v.name())) {
                errors.add("变量名重复: " + v.name());
            }
        }
    }

    /** 校验节点，返回合法 node id 集合。 */
    private static Set<String> validateNodes(Definition d, List<String> errors) {
        Set<String> nodeIds = new LinkedHashSet<>();
        int startCount = 0;
        for (NodeDef n : d.nodesOrEmpty()) {
            if (n == null) {
                errors.add("nodes 含空项");
                continue;
            }
            String where = n.id() == null ? "(无 id 节点)" : n.id();
            if (n.id() == null || n.id().isBlank()) {
                errors.add("节点 id 不能为空: " + n.name());
                continue;
            }
            if (!nodeIds.add(n.id())) {
                errors.add("节点 id 重复: " + n.id());
                continue;
            }
            // 单节点结构硬错 + 内容缺失（全量口径下两者都是错误;局部校验只取前者）
            errors.addAll(validateNodeLocal(n));
            errors.addAll(nodeSemanticWarnings(n));
            if (NodeDef.TYPE_START.equals(n.type())) {
                startCount++;
            }
            if (NodeDef.TYPE_AI.equals(n.type()) && n.agent() != null && !n.agent().isBlank()
                    && n.systemPrompt() != null && !n.systemPrompt().isBlank()) {
                // 引用节点不得携带 systemPrompt：运行时 effectiveSystemPrompt 是节点自带值
                // 优先，API 直改 JSON 塞进来的副本会覆盖定义节点（与「定义节点是唯一事实源」
                // 契约相悖），故创建/更新期直接拒绝该形态。判定与运行时同一实现
                // （upstreamAgentDefinitions），环近似下回边会把节点自身带回其上游集合，
                // 此时解析出的定义节点即本节点——视为定义节点，携带合法，不误报。
                // 图级检查（依赖上游闭包）,不进 validateNodeLocal
                NodeDef defining = NodeRunners.upstreamAgentDefinitions(d, n.id()).get(n.agent());
                if (defining != null && !n.id().equals(defining.id())) {
                    errors.add("节点「" + nodeLabel(n) + "」是会话线「" + n.agent()
                            + "」的引用节点,不允许携带 systemPrompt(定义节点是唯一事实源;"
                            + "请改上游定义节点「" + nodeLabel(defining)
                            + "」或清空本节点 systemPrompt) @" + where);
                }
            }
        }
        if (startCount == 0) {
            errors.add("缺少 start 节点(有且仅允许一个)");
        } else if (startCount > 1) {
            errors.add("start 节点必须唯一(发现 " + startCount + " 个)");
        }
        return nodeIds;
    }

    /**
     * 单节点局部校验（节点维度增量编辑用；全量路径亦复用）：只查「无论何时都错」的
     * 单节点结构性规则——type 白名单、maxRuns/timeoutMs 范围、joinMode 白名单、
     * askUser 选项空白项与 answerVar 名安全、agent 名安全与保留名。<b>不含</b>图级规则
     * （id 列表内唯一、start 唯一、会话线定义节点 systemPrompt 冲突、变量可达性——
     * 它们分别依赖节点集合与图结构,中间态合法）。返回逐项错误（空=通过）。
     */
    public static List<String> validateNodeLocal(NodeDef n) {
        List<String> errors = new ArrayList<>();
        String where = n.id() == null ? "(无 id 节点)" : n.id();
        if (n.type() == null || n.type().isBlank()) {
            errors.add("节点 type 不能为空: " + where);
        } else if (!NodeDef.TYPE_START.equals(n.type()) && !NodeDef.TYPE_COMMAND.equals(n.type())
                && !NodeDef.TYPE_AI.equals(n.type())
                && !NodeDef.TYPE_ASK_USER.equals(n.type())) {
            errors.add("节点 type 未知(仅 start/command/ai/askUser): " + n.type() + " @" + where);
        }
        if (NodeDef.TYPE_ASK_USER.equals(n.type())) {
            // 候选选项空白项无论何时都错;「一个都没有」是骨架空缺（nodeSemanticWarnings）
            if (n.options() != null) {
                for (int i = 0; i < n.options().size(); i++) {
                    String opt = n.options().get(i);
                    if (opt == null || opt.isBlank()) {
                        errors.add("askUser 节点选项含空白项: options[" + i + "] @" + where);
                    }
                }
            }
            if (n.answerVar() != null && !n.answerVar().isBlank()
                    && !SAFE_VAR_NAME.matcher(n.answerVar().trim()).matches()) {
                errors.add("answerVar 变量名只能含字母/数字/下划线/连字符(≤64): "
                        + n.answerVar() + " @" + where);
            }
        }
        if (n.maxRuns() != null && (n.maxRuns() < MIN_MAX_RUNS || n.maxRuns() > MAX_MAX_RUNS)) {
            errors.add("maxRuns 必须在 [1,10]: " + n.maxRuns() + " @" + where);
        }
        // joinMode 取值白名单；start/单入边节点携带 all 等价 none（宽松不报错——见 NodeDef javadoc）
        if (n.joinMode() != null && !n.joinMode().isEmpty()
                && !NodeDef.JOIN_NONE.equals(n.joinMode()) && !NodeDef.JOIN_ALL.equals(n.joinMode())) {
            errors.add("joinMode 取值未知(允许 none/all): " + n.joinMode() + " @" + where);
        }
        if (n.timeoutMs() != null && n.timeoutMs() <= 0) {
            errors.add("timeoutMs 必须 > 0: " + n.timeoutMs() + " @" + where);
        }
        if (n.agent() != null && !n.agent().isBlank()) {
            // 会话线名即节点自带引用：不要求别处声明，但名字本身要安全且不撞保留名
            if (!safeAgentName(n.agent())) {
                errors.add("节点引用的 agent 名不安全: " + n.agent() + " @" + where);
            } else if (isReserved(n.agent())) {
                errors.add("节点引用的 agent 名撞保留名(supervisor 为督导专用): " + n.agent() + " @" + where);
            }
        }
        // 会话继承（fork）的单节点结构规则（无论何时都错；图级规则见 validateInheritance）：
        // 仅 AI 节点可配；名字安全；不继承「自己的线名」（同名 = 变成引用上游已有线，
        // fork 语义无从谈起）；继承节点禁配 systemPrompt（强制随源线根——system 在请求
        // 第 0 位，换 system 即前缀缓存全断，角色指令应写进 input）。
        String inherit = n.effectiveInheritAgent();
        if (inherit != null) {
            if (!NodeDef.TYPE_AI.equals(n.type())) {
                errors.add("inheritAgent 仅 AI 节点可配置 @" + where);
            } else {
                if (!safeAgentName(inherit)) {
                    errors.add("inheritAgent 会话线名不安全: " + inherit + " @" + where);
                }
                if (n.agent() != null && !n.agent().isBlank() && inherit.equals(n.agent().trim())) {
                    errors.add("节点「" + nodeLabel(n) + "」的 inheritAgent 与自身 agent 名同名(\""
                            + inherit + "\")——同名即引用上游已有线而非新建分叉线,请改用 agent 直接引用或换新线名 @"
                            + where);
                }
                if (n.systemPrompt() != null && !n.systemPrompt().isBlank()) {
                    errors.add("继承节点「" + nodeLabel(n) + "」不允许携带 systemPrompt(强制随源线根"
                            + "定义节点,保前缀缓存;本节点的角色/任务指令请写进 input) @" + where);
                }
            }
        }
        return errors;
    }

    /**
     * 单节点内容缺失清单（warning 级，渐进编辑可先建骨架后补内容）：command 节点的
     * command、AI 节点的 agent、askUser 节点的问题模板与候选选项——增量编辑把它们以
     * warnings 非阻断提示，全量校验把它们并入错误列表（运行前必须补齐）。文案与全量
     * 错误逐字一致（同一清单双用）。返回逐项文案（空=内容齐全）。
     */
    public static List<String> nodeSemanticWarnings(NodeDef n) {
        List<String> warnings = new ArrayList<>();
        String where = n.id() == null ? "(无 id 节点)" : n.id();
        if (NodeDef.TYPE_ASK_USER.equals(n.type())) {
            // 问题模板必填（{{var}} 引用由通用 input 扫描覆盖）；
            // 候选选项 ≥1（前端横幅按 options 渲染作答按钮 + 「其他」自由输入）
            if (n.input() == null || n.input().isBlank()) {
                warnings.add("askUser 节点缺少问题模板(input): " + where);
            }
            if (n.options() == null || n.options().isEmpty()) {
                warnings.add("askUser 节点至少需要一个候选选项(options): " + where);
            }
        }
        if (NodeDef.TYPE_COMMAND.equals(n.type()) && (n.command() == null || n.command().isBlank())) {
            warnings.add("command 节点缺少 command: " + where);
        }
        if (NodeDef.TYPE_AI.equals(n.type()) && (n.agent() == null || n.agent().isBlank())) {
            // 会话线必选：不再有「一次性会话」——要么在本节点新建（agent 名 + systemPrompt），
            // 要么选择上游已有的会话线名（编辑器下拉候选）
            warnings.add("AI 节点必须指定 agent 名(新建或选择上游已有会话线): " + where);
        }
        return warnings;
    }

    /**
     * 边写入变量收集与跨边冲突检查，返回「边写入变量 → 写入源节点集合」（含
     * assigns 与边 input 两类写入端）供引用/可达性检查消费。单边结构错误（变量名
     * 不安全/模板空/from 未知等）由 {@link #validateEdgeLocal} 报——本方法只收集
     * <b>有效</b>写入端（无效形态不收集,与旧口径一致）。跨边规则：边写入变量不与
     * 用户输入变量同名（解析优先级固定为边写入值优先，同名只剩歧义）；<b>assigns
     * 变量禁跨源</b>——具名输出是实例级长生命周期载体（任意距离消费），不同源节点
     * 竞写无静态时序（同源多边按边列表序后写覆盖合法）；边 input 变量<b>允许跨源</b>
     * ——「边激活即写」与目标触发耦合（e0/e1/e2 式路径指令：多条不同源入边共写缺省
     * {@code input}），同名后写覆盖。
     */
    private static Map<String, Set<String>> validateEdgeData(Definition d, List<String> errors) {
        Set<String> userVars = new LinkedHashSet<>();
        for (VariableDef v : d.variablesOrEmpty()) {
            if (v != null && v.name() != null) {
                userVars.add(v.name());
            }
        }
        Map<String, Set<String>> writeSources = new LinkedHashMap<>();
        Map<String, Set<String>> assignSources = new LinkedHashMap<>();
        // askUser 的 answerVar 注册为运行时写入源（源=询问节点本身）：下游 {{var}} 引用
        // 的已声明性/可达性检查与边写入变量同口径；同名冲突（用户变量/边写入/多询问
        // 节点共写）在下方边遍历收齐证据后逐项报错
        Map<String, Set<String>> answerVarSources = new LinkedHashMap<>();
        for (NodeDef n : d.nodesOrEmpty()) {
            if (n == null || !NodeDef.TYPE_ASK_USER.equals(n.type())) {
                continue;
            }
            String var = n.effectiveAnswerVar();
            if (var == null) {
                continue;
            }
            answerVarSources.computeIfAbsent(var, k -> new LinkedHashSet<>()).add(n.id());
            writeSources.computeIfAbsent(var, k -> new LinkedHashSet<>()).add(n.id());
        }
        for (EdgeDef e : d.edgesOrEmpty()) {
            if (e == null) {
                continue;
            }
            // from/to 缺失的边由 validateEdgeLocal 报错；此处跳过数据面收集（源集合不收 null 键）
            if (e.from() == null || e.from().isBlank() || e.to() == null || e.to().isBlank()) {
                continue;
            }
            // 禁用边运行时从图上摘除（不激活即不写入）——其写入端不作为有效写入源：
            // 下游 {{var}} 引用会按「未声明」被拒（否则声明放行、运行时静默渲染空串）
            if (e.isDisabled()) {
                continue;
            }
            if (e.assigns() != null) {
                for (EdgeDef.EdgeAssign a : e.assigns()) {
                    if (a == null || a.var() == null || a.var().isBlank()
                            || !SAFE_VAR_NAME.matcher(a.var()).matches()
                            || (a.from() != null && !a.from().isBlank()
                                    && !EdgeDef.EdgeAssign.KNOWN_FROMS.contains(a.from()))) {
                        continue; // 结构错误由 validateEdgeLocal 报;无效形态不收集
                    }
                    writeSources.computeIfAbsent(a.var(), k -> new LinkedHashSet<>()).add(e.from());
                    assignSources.computeIfAbsent(a.var(), k -> new LinkedHashSet<>()).add(e.from());
                }
            }
            if (e.input() != null) {
                EdgeDef.EdgeInput in = e.input();
                if (in.template() == null || in.template().isBlank()
                        || (in.var() != null && !in.var().isBlank()
                                && !SAFE_VAR_NAME.matcher(in.var()).matches())) {
                    continue; // 结构错误由 validateEdgeLocal 报;无效形态不收集
                }
                writeSources.computeIfAbsent(in.effectiveVar(), k -> new LinkedHashSet<>()).add(e.from());
            }
        }
        for (String var : writeSources.keySet()) {
            if (userVars.contains(var)) {
                if (answerVarSources.containsKey(var)) {
                    continue; // answerVar 同名冲突由下方专属检查报错（避免同变量双条报错）
                }
                errors.add("边写入变量与用户输入变量同名: " + var + "(请改名其一,解析优先级为边写入值优先)");
            }
        }
        for (Map.Entry<String, Set<String>> en : assignSources.entrySet()) {
            if (en.getValue().size() > 1) {
                errors.add("assigns 变量 " + en.getKey() + " 被多个不同源节点的出边写入("
                        + String.join(",", en.getValue())
                        + "),并行竞写无静态时序——请收敛到同一源节点或拆分变量名");
            }
        }
        for (Map.Entry<String, Set<String>> en : answerVarSources.entrySet()) {
            String var = en.getKey();
            Set<String> askNodes = en.getValue();
            if (userVars.contains(var)) {
                errors.add("answerVar 变量与用户输入变量同名: " + var + "(请改名其一)");
            }
            if (askNodes.size() > 1) {
                errors.add("answerVar 变量 " + var + " 被多个询问节点写入("
                        + String.join(",", askNodes)
                        + "),并行竞写无静态时序——请拆分变量名");
            }
            Set<String> edgeSources = new LinkedHashSet<>(writeSources.getOrDefault(var, Set.of()));
            edgeSources.removeAll(askNodes);
            if (!edgeSources.isEmpty()) {
                errors.add("answerVar 变量 " + var + " 与边写入变量同名(写入源: "
                        + String.join(",", edgeSources)
                        + "),运行时写入顺序不定——请改名其一");
            }
        }
        return writeSources;
    }

    private static void validateEdges(Definition d, Set<String> nodeIds, List<String> errors) {
        Set<String> edgeIds = new LinkedHashSet<>();
        for (EdgeDef e : d.edgesOrEmpty()) {
            if (e == null) {
                errors.add("edges 含空项");
                continue;
            }
            // 单边结构硬错（id/from/to 非空 + condition + assigns/input 数据面）——
            // 引用节点存在是图级规则,留在本方法（依赖节点集合）
            errors.addAll(validateEdgeLocal(e));
            if (e.id() == null || e.id().isBlank()) {
                continue; // id 缺失已由 local 报;引用检查无从做起
            }
            if (!edgeIds.add(e.id())) {
                errors.add("边 id 重复: " + e.id());
                continue; // 引用检查跳过
            }
            if (e.from() != null && !e.from().isBlank() && !nodeIds.contains(e.from())) {
                errors.add("边引用的节点不存在(from): " + e.from() + " @" + e.id());
            }
            if (e.to() != null && !e.to().isBlank() && !nodeIds.contains(e.to())) {
                errors.add("边引用的节点不存在(to): " + e.to() + " @" + e.id());
            }
        }
    }

    /**
     * 单边局部校验（边维度增量编辑用；全量路径亦复用）：id/from/to 非空、condition
     * 结构（类型白名单 + 参数齐备 + 正则可编译）、assigns/input 数据面结构（变量名
     * 安全、from ∈ {output}、模板非空）。<b>不要求</b> from/to 引用的节点已存在、
     * 不做跨边冲突与变量可达性（图级规则,中间态合法——先连线后补节点）。id 缺失时
     * 只报该错即返回（后续文案依赖 id 定位）。返回逐项错误（空=通过）。
     */
    public static List<String> validateEdgeLocal(EdgeDef e) {
        List<String> errors = new ArrayList<>();
        if (e.id() == null || e.id().isBlank()) {
            errors.add("边 id 不能为空: " + e.from() + "->" + e.to());
            return errors;
        }
        if (e.from() == null || e.from().isBlank()) {
            errors.add("边 from 不能为空: " + e.id());
        }
        if (e.to() == null || e.to().isBlank()) {
            errors.add("边 to 不能为空: " + e.id());
        }
        validateCondition(e, errors);
        String where = "边 " + e.id();
        if (e.assigns() != null) {
            for (EdgeDef.EdgeAssign a : e.assigns()) {
                if (a == null) {
                    errors.add("assigns 含空项: " + where);
                    continue;
                }
                if (a.var() == null || a.var().isBlank()) {
                    errors.add("assigns 的 var 不能为空: " + where);
                    continue;
                }
                if (!SAFE_VAR_NAME.matcher(a.var()).matches()) {
                    errors.add("assigns 变量名只能含字母/数字/下划线/连字符(≤64): "
                            + a.var() + " @" + where);
                    continue;
                }
                if (a.from() != null && !a.from().isBlank()
                        && !EdgeDef.EdgeAssign.KNOWN_FROMS.contains(a.from())) {
                    errors.add("assigns 的 from 未知(允许 output): " + a.from() + " @" + where);
                }
            }
        }
        if (e.input() != null) {
            EdgeDef.EdgeInput in = e.input();
            if (in.template() == null || in.template().isBlank()) {
                errors.add("边 input 模板不能为空: " + where);
            } else if (in.var() != null && !in.var().isBlank()
                    && !SAFE_VAR_NAME.matcher(in.var()).matches()) {
                errors.add("边 input 变量名只能含字母/数字/下划线/连字符(≤64): "
                        + in.var() + " @" + where);
            }
        }
        return errors;
    }

    private static void validateCondition(EdgeDef e, List<String> errors) {
        ConditionDef c = e.condition();
        if (c == null) {
            return; // 缺省 = always
        }
        if (c.type() == null || c.type().isBlank()) {
            errors.add("condition.type 不能为空: " + e.id());
            return;
        }
        if (!ConditionDef.KNOWN_TYPES.contains(c.type())) {
            errors.add("condition.type 未知(允许 " + ConditionDef.KNOWN_TYPES + "): " + c.type() + " @" + e.id());
            return;
        }
        switch (c.type()) {
            case ConditionDef.EXIT_CODE -> {
                if (c.value() == null) {
                    errors.add("exitCode 条件缺少 value: @" + e.id());
                }
            }
            case ConditionDef.OUTPUT_CONTAINS, ConditionDef.OUTPUT_NOT_CONTAINS, ConditionDef.OUTPUT_EQUALS -> {
                if (c.text() == null || c.text().isEmpty()) {
                    errors.add(c.type() + " 条件缺少 text: @" + e.id());
                }
            }
            case ConditionDef.OUTPUT_MATCHES -> {
                if (c.pattern() == null || c.pattern().isEmpty()) {
                    errors.add("outputMatches 条件缺少 pattern: @" + e.id());
                } else {
                    try {
                        Pattern.compile(c.pattern());
                    } catch (PatternSyntaxException pse) {
                        errors.add("outputMatches 正则不可编译: " + pse.getDescription() + " @" + e.id());
                    }
                }
            }
            default -> {
                // always / onSuccess / onError：无参数要求
            }
        }
    }

    /**
     * {@code {{var}}} 引用校验（command / input / 边 input 模板三处扫描）：
     * 引用必须「已声明」——用户输入变量或某条边的写入变量（assigns var ∪ 边 input
     * 变量；<b>禁用边的写入端不算声明</b>，见 {@link #validateEdgeData}）；花括号配对
     * lint 同口径。边写入变量另加<b>可达性</b>：写入边源节点须在引用方上游闭包内
     * （节点模板：该节点的上游；边模板：from 节点的上游 ∪ from 自身——模板在 from
     * 完成时渲染，值须已就绪）。不可达 = 运行时序不确定的空值（并行分支竞速），
     * 创建期即拒而非静默空串。
     *
     * <p><b>禁用即摘除（引用豁免）</b>：禁用节点的 command/input 与禁用边的 input
     * 模板<b>不扫描</b>——运行时不执行/不激活，模板永不渲染。豁免与写入端过滤配套：
     * 否则禁用边模板引用自身 assigns 变量（回指修复边的标准形态）会因写入端已从
     * 声明集过滤而误报「未声明」，用户在界面上禁用一条边即被存量引用卡死无法保存。
     * 恢复启用后保存/运行会重新全量校验，届时未修的坏引用照常拦截。
     */
    private static void validateVarRefs(Definition d, Map<String, Set<String>> writeSources,
            List<String> errors) {
        Set<String> declared = new LinkedHashSet<>();
        for (VariableDef v : d.variablesOrEmpty()) {
            if (v != null && v.name() != null) {
                declared.add(v.name());
            }
        }
        declared.addAll(writeSources.keySet());
        for (NodeDef n : d.nodesOrEmpty()) {
            if (n == null || n.isDisabled()) {
                continue; // 禁用节点不执行,command/input 模板不渲染——引用不查
            }
            Set<String> upstream = NodeRunners.upstreamNodeIds(d, n.id());
            checkRefs(n.command(), n.id(), "command", declared, writeSources, upstream, errors);
            checkRefs(n.input(), n.id(), "input", declared, writeSources, upstream, errors);
        }
        for (EdgeDef e : d.edgesOrEmpty()) {
            if (e == null || e.isDisabled() || e.input() == null || e.input().template() == null
                    || e.from() == null || e.from().isBlank()) {
                continue; // 禁用边不激活,模板永不渲染——引用不查(写入端同样不声明)
            }
            // 边模板的可达集 = from 的上游 ∪ {from}（from 自身的出边 assigns 先于模板渲染）
            Set<String> allowed = new LinkedHashSet<>(NodeRunners.upstreamNodeIds(d, e.from()));
            allowed.add(e.from());
            checkRefs(e.input().template(), e.id(), "边 input 模板", declared, writeSources,
                    allowed, errors);
        }
    }

    private static void checkRefs(String text, String nodeId, String field, Set<String> declared,
            Map<String, Set<String>> writeSources, Set<String> reachableSources, List<String> errors) {
        if (text == null || text.isEmpty()) {
            return;
        }
        java.util.regex.Matcher m = VAR_REF.matcher(text);
        while (m.find()) {
            String ref = m.group(1);
            if (!declared.contains(ref)) {
                errors.add("{{" + ref + "}} 引用了未声明的变量 @" + nodeId + " " + field);
                continue;
            }
            Set<String> sources = writeSources.get(ref);
            if (sources != null && reachableSources.stream().noneMatch(sources::contains)) {
                errors.add("{{" + ref + "}} 的写入边不在引用方上游(写入源: "
                        + String.join(",", sources) + ",引用 @" + nodeId + " " + field
                        + ")——运行时序不定会渲染为空,请调整图结构或改用用户输入变量");
            }
        }
        // 花括号配对 lint：挖掉合法 {{name}} 引用后仍残留 {{ = 引用写法不完整
        // (如 {{topic} 缺右花括号)——旧实现静默按字面量输出,拼错只能靠读产物文件发现
        if (m.replaceAll("").contains("{{")) {
            errors.add(field + " 含未配对的 {{ (变量引用须写全 {{name}};不配对会按字面量输出)"
                    + " @" + nodeId);
        }
    }

    // ══════════════════════════ 会话继承（inheritAgent / fork） ══════════════════════════

    /**
     * 会话继承（fork）图级校验（全量口径，{@link #validate} 调用；单节点结构规则在
     * {@link #validateNodeLocal}）：①{@code inheritAgent} 必须解析为该节点<b>上游闭包</b>
     * 内 AI 节点的会话线名（判定复用运行时 {@link NodeRunners#upstreamAgentDefinitions}
     * ——禁用边同样不连通，经禁用边「可达」的源线运行时实际到不了）；②继承链沿定义边
     * 构成，须<b>无环</b>（环图上 A/B 互为上下游时允许互相引用线名，fork 链却不能打结
     * ——链根解析会打转）。无继承配置的节点零开销跳过。
     */
    private static void validateInheritance(Definition d, List<String> errors) {
        boolean anyInherit = false;
        for (NodeDef n : d.nodesOrEmpty()) {
            if (n != null && NodeDef.TYPE_AI.equals(n.type()) && n.effectiveInheritAgent() != null) {
                anyInherit = true;
                break;
            }
        }
        if (!anyInherit) {
            return;
        }
        for (NodeDef n : d.nodesOrEmpty()) {
            if (n == null || !NodeDef.TYPE_AI.equals(n.type())) {
                continue;
            }
            String inherit = n.effectiveInheritAgent();
            if (inherit == null) {
                continue;
            }
            String where = n.id();
            NodeDef source = NodeRunners.upstreamAgentDefinitions(d, n.id()).get(inherit);
            if (source == null) {
                errors.add("节点「" + nodeLabel(n) + "」的 inheritAgent「" + inherit
                        + "」不是该节点上游的会话线(会话分叉只能继承图上游已有的线;"
                        + "候选=上游 AI 节点已用的 agent 名) @" + where);
                continue; // 上游解析失败时链走不动,环检查跳过(已报)
            }
            // 链环检查：沿 inheritAgent 链走定义节点，节点重复出现即环
            Set<String> seen = new LinkedHashSet<>();
            NodeDef cur = n;
            boolean loop = false;
            while (true) {
                String step = cur.effectiveInheritAgent();
                if (step == null) {
                    break;
                }
                if (!seen.add(cur.id())) {
                    loop = true;
                    break;
                }
                NodeDef next = NodeRunners.upstreamAgentDefinitions(d, cur.id()).get(step);
                if (next == null) {
                    break; // 链中断(上游校验已单独报,防御不抛)
                }
                cur = next;
            }
            if (loop) {
                errors.add("会话继承链成环(节点: " + String.join(" → ", seen)
                        + ")——继承链必须终止于无 inheritAgent 的源线根节点 @" + where);
            }
        }
    }

    // ══════════════════════════ 禁用节点（enabled=false） ══════════════════════════

    /**
     * 禁用节点图级校验（全量口径，{@link #validate} 调用）：start 不可禁用 + 每个禁用
     * 节点的贯通出边检查（{@link #disabledNodeEdgeConflicts}）与输出变量下游引用检查
     * （{@link #disabledNodeConflicts}）。无禁用节点时零开销直接返回——存量定义与
     * 不使用该功能的图完全不受影响。
     */
    private static void validateDisabled(Definition d, List<String> errors) {
        boolean anyDisabled = false;
        for (NodeDef n : d.nodesOrEmpty()) {
            if (n != null && n.isDisabled()) {
                anyDisabled = true;
                if (NodeDef.TYPE_START.equals(n.type())) {
                    errors.add("start 节点不可禁用(流程起点唯一,禁用即无可运行图): "
                            + nodeLabel(n));
                }
            }
        }
        if (!anyDisabled) {
            return;
        }
        for (NodeDef n : d.nodesOrEmpty()) {
            if (n != null && n.id() != null && n.isDisabled()
                    && !NodeDef.TYPE_START.equals(n.type())) {
                errors.addAll(disabledNodeEdgeConflicts(d, n.id()));
                errors.addAll(disabledNodeConflicts(d, n.id()));
            }
        }
    }

    /**
     * 禁用节点的<b>贯通出边唯一性</b>检查（workflow_node_update 禁用动作的增量阻断入口；
     * 全量校验经 {@link #validateDisabled} 复用）：禁用节点运行时不执行、调度即 skipped
     * 并沿<b>启用的出边</b>贯通下游——若启用的出边多于一条，跳过将同时贯通多条分支
     * （并行扇出到语义不明的下游组合），因此禁用节点的启用出边<b>至多一条</b>：超限
     * 时返回一条冲突文案列出全部启用出边，提示先禁用（workflow_edge_update 置
     * {@code enabled:false}）或删除多余出边、仅留一条贯通边。<b>守卫只要求节点存在</b>
     * ——workflow_node_update 在 patch 生效前调用，此刻定义中该节点可能尚未置禁用。
     * 启用出边为 0 条（出边全禁用/本就无出边）不在此拦——下游整体不可达是显式建模
     * 的合法意图（分支停用），运行时实例正常收束。
     *
     * @return 逐项冲突文案（空=可安全禁用；节点不存在返回空表）
     */
    public static List<String> disabledNodeEdgeConflicts(Definition d, String disabledNodeId) {
        List<String> conflicts = new ArrayList<>();
        NodeDef target = null;
        for (NodeDef n : d.nodesOrEmpty()) {
            if (n != null && n.id() != null && n.id().equals(disabledNodeId)) {
                target = n;
                break;
            }
        }
        if (target == null) {
            return conflicts;
        }
        List<String> enabledOut = new ArrayList<>();
        for (EdgeDef e : d.edgesOrEmpty()) {
            if (e != null && e.id() != null && disabledNodeId.equals(e.from()) && !e.isDisabled()) {
                enabledOut.add(e.id() + "(→" + e.to() + ")");
            }
        }
        if (enabledOut.size() > 1) {
            conflicts.add("禁用节点「" + nodeLabel(target) + "」有 " + enabledOut.size()
                    + " 条启用的出边(" + String.join(", ", enabledOut)
                    + ")——禁用节点只允许保留一条贯通出边,请先把多余出边禁用"
                    + "(workflow_edge_update 置 enabled:false)或删除,仅留一条");
        }
        return conflicts;
    }

    /**
     * 单节点维度的禁用冲突检查（workflow_node_update 禁用动作的增量阻断入口；全量
     * 校验经 {@link #validateDisabled} 复用）：返回「未禁用下游节点仍引用该节点输出
     * 变量」的逐项冲突文案（空=可以安全禁用）。<b>守卫只要求节点存在</b>——
     * workflow_node_update 在 patch 生效前调用，此刻定义中该节点可能尚未置禁用。
     *
     * <p><b>输出变量集</b>（禁用即缺失）：①出边 assigns 变量；②askUser 的 answerVar；
     * ③出边 input 模板写入的派生变量——仅当模板引用了 ①②（同边 assigns 先于模板
     * 渲染，源头缺失模板即渲染出空/残缺值）时级联计入；模板只引用用户变量/其他启用
     * 上游变量的不涉及。<b>豁免</b>：变量存在其他<b>未禁用</b>写入源时不报（assigns
     * 与 answerVar 由全量校验保证唯一源，实际必报；派生的边 input 变量允许跨源——
     * 例：多条入边共写缺省 {@code input}，其余分支启用时该变量仍会被有效写入，禁用
     * 本节点不构成缺失）。引用点：未禁用节点的 command/input 模板，及该节点入边的
     * input 模板——<b>排除 from 即本节点的边</b>（那是派生变量的产生地，其模板对
     * 源头变量的引用已由级联计入 outputVars，按入边引用点再报一次属重复）；目标
     * 节点自身也不作引用方（它正在被禁用，不再消费任何输出）。
     *
     * @return 逐项冲突文案（空=无冲突；节点不存在返回空表）
     */
    public static List<String> disabledNodeConflicts(Definition d, String disabledNodeId) {
        List<String> conflicts = new ArrayList<>();
        NodeDef target = null;
        for (NodeDef n : d.nodesOrEmpty()) {
            if (n != null && n.id() != null && n.id().equals(disabledNodeId)) {
                target = n;
                break;
            }
        }
        if (target == null) {
            return conflicts;
        }
        // ① 输出变量集（源头 + 派生级联一层）——只统计启用的出边（禁用边运行时摘除,
        //    其 assigns/派生变量不属本节点输出:下游引用由「未声明」检查统一报）
        Set<String> ownOutputs = new LinkedHashSet<>();
        for (EdgeDef e : d.edgesOrEmpty()) {
            if (e == null || !disabledNodeId.equals(e.from()) || e.isDisabled()
                    || e.assigns() == null) {
                continue;
            }
            for (EdgeDef.EdgeAssign a : e.assigns()) {
                if (a != null && a.var() != null && !a.var().isBlank()) {
                    ownOutputs.add(a.var().trim());
                }
            }
        }
        String answerVar = target.effectiveAnswerVar();
        if (answerVar != null) {
            ownOutputs.add(answerVar);
        }
        Set<String> outputVars = new LinkedHashSet<>(ownOutputs);
        for (EdgeDef e : d.edgesOrEmpty()) {
            if (e == null || !disabledNodeId.equals(e.from()) || e.isDisabled()
                    || e.input() == null || e.input().template() == null) {
                continue;
            }
            // 同边 assigns 先写后渲染：模板引用了源头变量 → 该派生变量随禁用失效
            if (referencedVars(e.input().template()).stream().anyMatch(ownOutputs::contains)) {
                outputVars.add(e.input().effectiveVar());
            }
        }
        if (outputVars.isEmpty()) {
            return conflicts;
        }
        // ② 全图写入源表（var → 写入源节点；口径与 validateEdgeData 的 writeSources
        //    一致：assigns=边 from、边 input=边 from、answerVar=询问节点自身）
        Map<String, Set<String>> writeSources = new LinkedHashMap<>();
        for (NodeDef n : d.nodesOrEmpty()) {
            if (n == null || n.id() == null || !NodeDef.TYPE_ASK_USER.equals(n.type())) {
                continue;
            }
            String av = n.effectiveAnswerVar();
            if (av != null) {
                writeSources.computeIfAbsent(av, k -> new LinkedHashSet<>()).add(n.id());
            }
        }
        for (EdgeDef e : d.edgesOrEmpty()) {
            if (e == null || e.from() == null || e.from().isBlank() || e.isDisabled()) {
                continue;
            }
            if (e.assigns() != null) {
                for (EdgeDef.EdgeAssign a : e.assigns()) {
                    if (a != null && a.var() != null && !a.var().isBlank()) {
                        writeSources.computeIfAbsent(a.var().trim(), k -> new LinkedHashSet<>())
                                .add(e.from());
                    }
                }
            }
            if (e.input() != null) {
                writeSources.computeIfAbsent(e.input().effectiveVar(), k -> new LinkedHashSet<>())
                        .add(e.from());
            }
        }
        // ③ 引用方扫描：未禁用节点的 command/input + 其入边的 input 模板。
        //    排除目标节点自身（正在禁用,不再消费任何输出）、from 即目标的边
        //    （派生变量产生地,级联已计入——按入边引用点再报一次属重复）与
        //    禁用边（运行时不激活,其模板永不渲染——引用点不存在）。
        //    存在其他未禁用写入源 → 豁免（该变量运行时仍会被有效写入）
        for (NodeDef n : d.nodesOrEmpty()) {
            if (n == null || n.id() == null || n.isDisabled() || n.id().equals(disabledNodeId)) {
                continue;
            }
            for (String v : referencedVars(n.command())) {
                addConflictIfMissing(conflicts, d, n, "command", v, outputVars,
                        writeSources, disabledNodeId, target);
            }
            for (String v : referencedVars(n.input())) {
                addConflictIfMissing(conflicts, d, n, "input", v, outputVars,
                        writeSources, disabledNodeId, target);
            }
            for (EdgeDef e : d.edgesOrEmpty()) {
                if (e == null || e.isDisabled() || !n.id().equals(e.to())
                        || disabledNodeId.equals(e.from())
                        || e.input() == null || e.input().template() == null) {
                    continue;
                }
                for (String v : referencedVars(e.input().template())) {
                    addConflictIfMissing(conflicts, d, n, "入边 " + e.id() + " 的输入模板", v,
                            outputVars, writeSources, disabledNodeId, target);
                }
            }
        }
        return conflicts;
    }

    /** 引用变量 v 若属禁用节点输出且无其他启用写入源 → 记一条冲突文案。 */
    private static void addConflictIfMissing(List<String> conflicts, Definition d, NodeDef n,
            String field, String var, Set<String> outputVars, Map<String, Set<String>> writeSources,
            String disabledNodeId, NodeDef target) {
        if (!outputVars.contains(var)) {
            return;
        }
        Set<String> sources = writeSources.getOrDefault(var, Set.of());
        boolean otherEnabledSource = false;
        for (String s : sources) {
            if (!disabledNodeId.equals(s) && !isNodeDisabled(d, s)) {
                otherEnabledSource = true;
                break;
            }
        }
        if (otherEnabledSource) {
            return;
        }
        conflicts.add("节点「" + nodeLabel(n) + "」的 " + field + " 引用了已禁用节点「"
                + nodeLabel(target) + "」的输出变量 {{" + var + "}}——请先禁用该下游节点，"
                + "或恢复启用「" + nodeLabel(target) + "」");
    }

    /** 节点是否禁用（id 在定义中不存在=未禁用——悬空 id 不参与禁用语义）。 */
    private static boolean isNodeDisabled(Definition d, String nodeId) {
        for (NodeDef n : d.nodesOrEmpty()) {
            if (n != null && n.id() != null && n.id().equals(nodeId)) {
                return n.isDisabled();
            }
        }
        return false;
    }

    /** 模板文本中的 {@code {{var}}} 引用名集合（VAR_REF 同款正则；null/空=空集）。 */
    private static Set<String> referencedVars(String text) {
        Set<String> refs = new LinkedHashSet<>();
        if (text == null || text.isEmpty()) {
            return refs;
        }
        java.util.regex.Matcher m = VAR_REF.matcher(text);
        while (m.find()) {
            refs.add(m.group(1));
        }
        return refs;
    }

    /** 节点显示名（错误定位用）：name 缺省回退 id；name 与 id 不同时并注 id。 */
    private static String nodeLabel(NodeDef n) {
        String name = n.name() == null || n.name().isBlank() ? n.id() : n.name();
        return name.equals(n.id()) ? name : name + "(" + n.id() + ")";
    }

    /** 大小写不敏感判保留名（Windows 文件系统大小写不敏感，同名异体同样有冲突风险）。 */
    public static boolean isReserved(String agentName) {
        for (String r : RESERVED_AGENT_NAMES) {
            if (r.equalsIgnoreCase(agentName)) {
                return true;
            }
        }
        return false;
    }

    /** agent 名文件名安全（ASCII 字母/数字/_-.，不以点开头/结尾，长度 ≤64，非空）。 */
    private static boolean safeAgentName(String name) {
        if (name == null || name.isEmpty() || name.length() > 64) {
            return false;
        }
        char first = name.charAt(0);
        char last = name.charAt(name.length() - 1);
        if (!isNameChar(first) || first == '.' || !isNameChar(last) || last == '.') {
            return false;
        }
        for (int i = 1; i < name.length() - 1; i++) {
            if (!isNameChar(name.charAt(i))) {
                return false;
            }
        }
        return true;
    }

    private static boolean isNameChar(char c) {
        return (c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z') || (c >= '0' && c <= '9')
                || c == '_' || c == '-' || c == '.';
    }

    /**
     * 保存前规范化（校验通过后调用）：onError 缺省 supervisor；schemaVersion 归一为
     * 当前版本；null 列表归空表；agentConfigId 空白归 null。不改动 id/时间戳/工作区。
     */
    public static Definition normalize(Definition d) {
        OnError onError = d.onError() == null ? OnError.SUPERVISOR : d.onError();
        return new Definition(
                Definition.SCHEMA_VERSION,
                d.id(),
                d.name(),
                d.description(),
                d.workspaceId(),
                d.createdAt(),
                d.updatedAt(),
                d.variables() == null ? List.of() : List.copyOf(d.variables()),
                d.agentConfigId() == null || d.agentConfigId().isBlank() ? null : d.agentConfigId().trim(),
                onError,
                d.supervisor(),
                d.nodes() == null ? List.of() : List.copyOf(d.nodes()),
                d.edges() == null ? List.of() : List.copyOf(d.edges()));
    }
}
