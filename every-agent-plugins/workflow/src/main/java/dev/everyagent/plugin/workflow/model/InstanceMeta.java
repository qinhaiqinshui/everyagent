package dev.everyagent.plugin.workflow.model;

import java.util.List;
import java.util.Map;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonInclude;

/**
 * 实例元数据（instances/&lt;wi_id&gt;/meta.json；仅状态迁移点原子重写，≈task meta.json）。
 *
 * <p>节点运行态<b>不进</b> meta.json：前端实例页从 events.jsonl 投影重建；
 * nodeStates 仅终态一次性投影（列表页不读 events 也能出「12/15 节点完成」）。
 */
@JsonIgnoreProperties(ignoreUnknown = true)
@JsonInclude(JsonInclude.Include.NON_NULL)
public record InstanceMeta(
        Integer schemaVersion,
        String id,
        String definitionId,
        String definitionName,
        String workspaceId,
        /**
         * 关联的 origin 任务 ID（任务内运行时非 null；RPC 直启/独立运行为 null）。
         * AI 节点会话/呈现的唯一载体在任务域（tasks/&lt;taskId&gt;/&lt;agentId&gt;.jsonl），
         * 本字段是 rerun/桥接的锚点；wf.created 事件 payload 同步携带。
         */
        String originTaskId,
        /** 定义深拷贝快照（定义后续修改/删除不影响本实例）。 */
        Definition definitionSnapshot,
        /** 运行时用户实输入（name → value）。 */
        Map<String, String> variables,
        InstanceStatus status,
        Long createdAt,
        Long startedAt,
        Long endedAt,
        /** 实例总时长（首次运行 → 终态，含 rerun 间的人工间隔——跨 run 的累计墙钟）。 */
        Long durationMs,
        /** rerun 后终态时非 null：本次续跑段时长（终态时刻 − 最近一次 rerun 时刻）。 */
        Long resumedDurationMs,
        /** 终态失败时非 null。 */
        Error error,
        /** askUser 挂起时非 null（与 supervisor 决策同构，前端同一组决策按钮）。 */
        PendingDecision pendingDecision,
        /** 运行中=null（权威在内存+events）；终态时投影快照，供列表页显示进度。 */
        Map<String, NodeState> nodeStates,
        /** 已分配的节点运行序号（runs 文件名前缀）。 */
        Integer runCounter) {

    public static final int SCHEMA_VERSION = 1;

    /** 实例级失败信息（终态 failed 时）。 */
    @JsonIgnoreProperties(ignoreUnknown = true)
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record Error(
            String message,
            String nodeId,
            Integer runNo) {
    }

    /**
     * 挂起决策（askUser 挂起的唤醒锚点）。两种形态由 {@code kind} 判别：
     * <ul>
     *   <li>{@code kind=null（即 KIND_DECISION 语义，错误决策挂起）}：onError=askUser 的
     *       节点失败决策，options 固定四 action（retry/skip/fail/retryWithInput），
     *       decide 用同名 action 唤醒；</li>
     *   <li>{@code kind=KIND_ASK（"ask"，询问节点挂起）}：askUser 节点等待用户回答，
     *       options=节点配置的候选选项，decide 用 {@code decision=answer} + input=所选
     *       选项/自定义回答唤醒。</li>
     * </ul>
     * 旧 meta.json 无 kind 字段 → 反序列化为 null = 错误决策挂起（向后兼容）。
     */
    @JsonIgnoreProperties(ignoreUnknown = true)
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record PendingDecision(
            String nodeId,
            Integer runNo,
            String question,
            List<String> options,
            String context,
            Long createdAt,
            String kind) {

        /** kind：错误决策挂起（旧 JSON 缺省即此形态）。 */
        public static final String KIND_DECISION = "decision";
        /** kind：askUser 询问节点等待回答。 */
        public static final String KIND_ASK = "ask";

        /** 兼容构造器：错误决策挂起（kind=null；既有调用点原样可用）。 */
        public PendingDecision(String nodeId, Integer runNo, String question,
                List<String> options, String context, Long createdAt) {
            this(nodeId, runNo, question, options, context, createdAt, null);
        }

        /** 是否询问节点挂起（kind=ask）。 */
        public boolean isAsk() {
            return KIND_ASK.equals(kind);
        }
    }

    /** 终态节点投影（列表页进度显示用；运行中权威在内存+events）。 */
    @JsonIgnoreProperties(ignoreUnknown = true)
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record NodeState(
            Integer runCount,
            String status,
            Integer lastRunNo) {
    }

    /** null 安全：运行变量（无输入=空表）。 */
    public Map<String, String> variablesOrEmpty() {
        return variables == null ? Map.of() : variables;
    }
}
