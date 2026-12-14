package dev.everyagent.plugin.workflow.model;

import java.util.List;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonInclude;

/**
 * 节点定义（v1 支持 开始/命令/AI/询问用户 四种）。
 *
 * <ul>
 *   <li>{@code start}：开始节点，全图唯一，先行执行（x/y 画布坐标）；</li>
 *   <li>{@code command}：命令节点——{@code command} 经 shell 执行（Windows cmd.exe /c、
 *       Unix /bin/sh -c），{@code timeoutMs} 仅命令节点有效，超时 destroyForcibly；</li>
 *   <li>{@code ai}：AI 节点——{@code agent} 指定命名会话线（缺省=一次性会话），
 *       {@code modelConfigId} 指定本节点的模型配置（null=回退定义级主 agent 配置
 *       {@code Definition.agentConfigId}，仍空=系统默认模型），
 *       {@code systemPrompt} 为本节点装配 AI 的系统提示（可空；同会话线的各节点
 *       各自生效，编辑器候选名扫描自上游 AI 节点），
 *       {@code input} 为输入模板（{@code {{var}}} 渲染），
 *       {@code inheritAgent} 为<b>会话分叉（fork）</b>来源——上游已有会话线名
 *       （见「会话继承（fork）」专节）：本节点新建自己的会话线，首次运行时把源线
 *       当前会话<b>物化</b>为自己档案（逐条 inherited 事件），此后独立增长、互不回流
 *       ——继承节点不携带 {@code systemPrompt}/{@code modelConfigId}（强制随源线根，
 *       保前缀缓存；校验拒绝自带）；</li>
 *   <li>{@code askUser}：询问用户节点——实例挂起 waiting-user 等用户作答（参考
 *       ask_user 工具的问答形态）：{@code input} 为问题模板（{@code {{var}}} 渲染），
 *       {@code options} 为候选选项（≥1，前端渲染时自动追加「其他」自由输入），
 *       {@code answerVar} 为可选答案变量名（作答后答案写入运行时变量，下游
 *       command/input 可 {@code {{var}}} 消费）；节点输出=回答文本（exitCode 恒 0，
 *       出边可用 outputEquals/outputContains 按回答路由）；{@code timeoutMs} 为等待
 *       回答预算（可选，缺省无限等待；超时=节点失败走 onError 策略）；</li>
 *   <li>{@code maxRuns}：循环上限（调度时 runCount+1 &gt; maxRuns 触发错误策略），∈[1,10]；
 *       joinMode=all 时按<b>触发执行次数</b>计——等齐触发一次=消耗一次，并行分支→汇总
 *       不再需要按入边数手算 maxRuns；</li>
 *   <li>{@code joinMode}：节点级汇合屏障（String）——{@code none}（缺省，含 null/空串）
 *       每条激活入边到达即触发一次执行；{@code all} 等齐全部入边各激活一次才触发一次
 *       （触发后到达记账清零，回指循环每轮重新等齐；环内同一条边重复到达按边 id 去重
 *       记一条）。仅对有入边的 command/ai/askUser 节点有意义：start 无入边、入边数≤1
 *       的节点 all 等价 none（校验与引擎均宽松等价处理，不报错）；</li>
 *   <li>{@code enabled}：启用/禁用开关（Boolean，null/缺省/true=启用）——<b>禁用的节点
 *       运行时不执行</b>：调度到即置 skipped 并激活贯通出边继续下游（与用户 skip 决策
 *       同款贯通语义，流程不断）。贯通路径必须唯一：禁用节点的<b>启用出边至多一条</b>
 *       ——出边同样带 {@code enabled} 开关，禁用节点有多条启用的出边时须先禁用/删除
 *       多余出边仅留一条（校验 {@code DefinitionValidator#disabledNodeEdgeConflicts}）；
 *       其输出（启用出边的 assigns 变量 / askUser 的 answerVar / 启用出边 input 模板
 *       写入的派生变量）随之缺失——因此禁用还受校验约束：若输出变量被某个<b>未禁用</b>
 *       下游节点 {@code {{var}}} 引用，保存/禁用动作即被拒（提示先禁用下游节点，
 *       见 {@code DefinitionValidator#disabledNodeConflicts}）；start 节点不可禁用。</li>
 * </ul>
 */
@JsonIgnoreProperties(ignoreUnknown = true)
@JsonInclude(JsonInclude.Include.NON_NULL)
public record NodeDef(
        String id,
        String type,
        String name,
        Double x,
        Double y,
        String command,
        Long timeoutMs,
        Integer maxRuns,
        String agent,
        String modelConfigId,
        String input,
        String systemPrompt,
        String joinMode,
        List<String> options,
        String answerVar,
        Boolean enabled,
        String inheritAgent) {

    public static final String TYPE_START = "start";
    public static final String TYPE_COMMAND = "command";
    public static final String TYPE_AI = "ai";
    public static final String TYPE_ASK_USER = "askUser";

    /** 汇合屏障：无屏障（每条激活入边到达即触发一次执行；null/空串同义）。 */
    public static final String JOIN_NONE = "none";
    /** 汇合屏障：等齐全部入边各激活一次才触发一次执行。 */
    public static final String JOIN_ALL = "all";

    /**
     * 兼容构造器：不带 options/answerVar 的 13 参形态（既有调用点/旧测试原样可用，
     * 两者均视为未配置）。
     */
    public NodeDef(String id, String type, String name, Double x, Double y, String command,
            Long timeoutMs, Integer maxRuns, String agent, String modelConfigId, String input,
            String systemPrompt, String joinMode) {
        this(id, type, name, x, y, command, timeoutMs, maxRuns, agent, modelConfigId, input,
                systemPrompt, joinMode, null, null, null, null);
    }

    /**
     * 兼容构造器：不带 enabled/inheritAgent 的 15 参形态（enabled=null=启用、
     * inheritAgent=null=不继承；既有调用点/旧测试原样可用，序列化 NON_NULL 不落盘键）。
     */
    public NodeDef(String id, String type, String name, Double x, Double y, String command,
            Long timeoutMs, Integer maxRuns, String agent, String modelConfigId, String input,
            String systemPrompt, String joinMode, List<String> options, String answerVar) {
        this(id, type, name, x, y, command, timeoutMs, maxRuns, agent, modelConfigId, input,
                systemPrompt, joinMode, options, answerVar, null, null);
    }

    /**
     * 兼容构造器：不带 inheritAgent 的 16 参形态（节点/边增量编辑的 record 同构重建用，
     * inheritAgent=null=不继承）。
     */
    public NodeDef(String id, String type, String name, Double x, Double y, String command,
            Long timeoutMs, Integer maxRuns, String agent, String modelConfigId, String input,
            String systemPrompt, String joinMode, List<String> options, String answerVar,
            Boolean enabled) {
        this(id, type, name, x, y, command, timeoutMs, maxRuns, agent, modelConfigId, input,
                systemPrompt, joinMode, options, answerVar, enabled, null);
    }

    /** joinMode=all 判定（null/""/none → false；引擎侧宽松等价，未知值由校验器拦截）。 */
    public boolean isJoinAll() {
        return JOIN_ALL.equals(joinMode());
    }

    /** 禁用判定（null/缺省/true=启用；仅 FALSE 视为禁用——Boolean 三态只有一个是禁用）。 */
    public boolean isDisabled() {
        return Boolean.FALSE.equals(enabled);
    }

    /** askUser 节点的候选选项（null 安全空表；空白项由校验器拦截）。 */
    public List<String> optionsOrEmpty() {
        return options == null ? List.of() : options;
    }

    /** askUser 节点的答案变量名（null/空白=不写变量，答案仅经节点输出/出边条件传递）。 */
    public String effectiveAnswerVar() {
        return answerVar == null || answerVar.isBlank() ? null : answerVar.trim();
    }

    /** 会话分叉（fork）来源线名（null/空白=不继承，直接分叉语义见 NodeDef javadoc）。 */
    public String effectiveInheritAgent() {
        return inheritAgent == null || inheritAgent.isBlank() ? null : inheritAgent.trim();
    }
}
