package dev.everyagent.worker.task;

import dev.everyagent.plugin.api.agent.AgentContext;
import dev.everyagent.plugin.api.agent.AgentFactory;
import dev.everyagent.plugin.api.agent.CompressionSeed;
import dev.everyagent.plugin.api.event.EventLogReader;
import dev.everyagent.plugin.api.event.EventRecord;
import dev.everyagent.plugin.api.event.Events;
import dev.everyagent.plugin.api.interaction.InteractionService;
import dev.everyagent.plugin.api.task.TaskRuntime;
import dev.everyagent.contract.json.Json;
import dev.everyagent.plugin.api.model.EventEmitter;
import dev.everyagent.plugin.api.model.ModelConfig;
import dev.everyagent.worker.agent.AgentEntity;
import dev.everyagent.worker.agent.AgentFactoryImpl;
import dev.everyagent.worker.interaction.SubjectBoundInteractionService;
import dev.everyagent.worker.proto.TaskDtos.TaskStatus;
import dev.everyagent.worker.proto.TaskDtos.TaskSummary;
import dev.everyagent.plugin.api.event.Usage;
import dev.everyagent.worker.proto.TaskDtos.UsageSummary;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ObjectNode;

import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;
import dev.everyagent.plugin.api.config.WorkerConfig;

/**
 * 任务运行时(架构 §5.8):快照 + 事件日志 + 输入队列 + agent 集合。
 * 运行完成即销毁(finish 里 untrack + tasks.remove),磁盘是唯一真相源;
 * 再运行 = 同 taskId 新建本对象(冷启动,mainAgentId 沿用 → 同一 jsonl 文件续写)。
 *
 * <p>S2 起 implements {@link TaskRuntime}(extends ExecContext):预绑定端口
 * agentFactory()/interaction() 见下方懒加载实现;S3 授权链收编 ExecContext 后,
 * 原 permission {@code TaskInfo} 过渡实现已退役删除。
 */
public final class TaskEntry implements TaskRuntime {

    public final String taskId;
    public final String title;
    public final ModelConfig snapshot;
    /**
     * 工作区根(meta.workspace;挂靠关系,任务数据存 workspaces/&lt;workspaceId&gt;/tasks 不随之迁移)。
     * 非 final:workspaces.resolveMissing 纠正路径时整体改挂到新目录(见
     * {@link dev.everyagent.worker.task.TaskManager#redirectWorkspace})。
     */
    public String workspaceRoot;
    /**
     * 任务挂靠工作区的稳定 id(meta.workspaceId;磁盘存储维度,任务数据目录
     * workspaces/&lt;workspaceId&gt;/tasks/&lt;taskId&gt;/ 的定位键)。
     * 创建时定死,纠正路径/再运行均不变(root 改变不影响 id)。
     */
    public final String workspaceId;
    /** 主 agent 稳定 Id:任务生命周期内不变,即 &lt;mainAgentId&gt;.jsonl 文件名(Spring AI conversationId)。 */
    public final String mainAgentId;
    public final EventLog log;
    public final TaskEvents events;

    /**
     * 任务级上下文占用聚合(随 meta.json 持久化;无则 null)。
     * 由 usage 投影器从本主体事件流的 {@code usage} 事件维护——聚合任务下所有 agent
     * 的「最近一轮上下文占用」:Σ inputTokens / Σ contextWindowTokens(每 agent 取其
     * 最近一轮;已终局 agent 保留最后快照,截断不回滚,新事件自然覆盖)。
     * 与前端电池口径一致(任务上下文总压力,非单 agent 占用)。
     */
    private volatile Usage lastUsage;
    /** 聚合窗口上限:各 agent 最近一轮 contextWindowTokens 之和(usage 事件载荷)。 */
    private volatile Long contextWindowTokens;
    /** 最近一轮所用模型名(usage 事件载荷)。 */
    private volatile String usageModel = "";
    /**
     * 每条 usage 事件投影后触发:task.wires 节点注入的 task.updated 实时广播
     * (钩子自身判终态并吞异常)。弱引用语义:广播失败不阻塞任务线程。
     */
    public volatile Runnable onUsageBroadcast;

    /** 创建时间:新任务 = 当前时刻;再运行沿用 meta 原值(createdAt 不随续写重置)。 */
    public volatile long createdAt = System.currentTimeMillis();
    public volatile TaskStatus status = TaskStatus.CREATED;
    public volatile Long startedAt;
    public volatile Long endedAt;
    public volatile String error;

    /** 终态后的收尾工作是否已执行(finish 全程持本对象监视器,与再运行互斥)。 */
    public volatile boolean finalized;

    /**
     * 通用任务级持久化数据（随 meta.json 落盘）。
     * 插件用字符串 key 存取任意类型值（如 "attachments"→List&lt;Map&gt;），
     * 核心不感知具体 key/value 类型。
     * 任务级「开关」类状态（AI 审议/无人值守/禁用网络等）不再走 metadata，
     * 其真相源是 slash-tokens.json（经 {@code WorkerServices.slashTokens()} 查询）。
     * 随 {@link #summaryJson()} 落盘 meta.json、再运行仍保持。
     */
    public final java.util.Map<String, Object> metadata = new java.util.concurrent.ConcurrentHashMap<>();

    // ---- TaskRuntime 域中性槽位实现 ----

    @Override
    public String taskId() {
        return taskId;
    }

    @Override
    public String status() {
        return status.wire();
    }

    @Override
    public boolean terminal() {
        return status.terminal();
    }

    @Override
    public Map<String, Object> metadata() {
        return metadata;
    }

    /** 任务数据目录路径（由 TaskStore 定位，创建时注入）。 */
    private volatile Path taskDir;

    /** 注入任务数据目录路径（TaskEntryCreateNode 创建后调用）。 */
    public void taskDir(Path dir) {
        this.taskDir = dir;
    }

    @Override
    public Path taskDir() {
        return taskDir;
    }

    // ---- ExecContext 槽位显式实现(原 TaskRuntime default 桥接显式化,语义不变;§4.3) ----

    /** 执行主体 ID:任务域即 taskId。 */
    @Override
    public String subjectId() {
        return taskId;
    }

    /** 任务级事件口:桥接 {@link #events()}。 */
    @Override
    public EventEmitter emitter() {
        return events();
    }

    /** 数据目录:桥接 {@link #taskDir()}。 */
    @Override
    public Path dataDir() {
        return taskDir();
    }

    // ---- ExecContext 预绑定端口(agentFactory / interaction,§4.1;懒加载 + 裸依赖注入) ----

    /** 绑定 Agent 工厂的裸依赖(TaskManager → TaskEntryCreateNode 组装时注入)。 */
    private volatile AgentFactoryImpl agentFactoryImpl;
    /** 绑定交互口的裸依赖(TaskManager → TaskEntryCreateNode 组装时注入)。 */
    private volatile InteractionService interactionService;
    /** 懒加载缓存:agentFactoryImpl.bind(this)(TaskBoundAgentFactory,worker.agent 包内类型)。 */
    private volatile AgentFactory boundAgentFactory;
    /** 懒加载缓存:new SubjectBoundInteractionService(interactionService, taskId)。 */
    private volatile InteractionService boundInteraction;

    /**
     * 注入预绑定端口的裸依赖(TaskEntryCreateNode 创建本对象后调用,与 taskDir 注入同风格)。
     * 未注入时 agentFactory()/interaction() 返回 null(单测直构场景)。
     */
    public void bindExecPorts(AgentFactoryImpl agentFactory, InteractionService interaction) {
        this.agentFactoryImpl = agentFactory;
        this.interactionService = interaction;
    }

    /** 已绑定本任务的 Agent 工厂(TaskBoundAgentFactory 静态代理;唯一获取口,§4.5)。 */
    @Override
    public AgentFactory agentFactory() {
        AgentFactory bound = boundAgentFactory;
        if (bound != null) {
            return bound;
        }
        AgentFactoryImpl impl = agentFactoryImpl;
        if (impl == null) {
            return null;
        }
        bound = impl.bind(this);
        boundAgentFactory = bound;
        return bound;
    }

    /** 已绑定本任务的交互口(SubjectBoundInteractionService:ask 自动填 taskId,§4.1)。 */
    @Override
    public InteractionService interaction() {
        InteractionService bound = boundInteraction;
        if (bound != null) {
            return bound;
        }
        InteractionService raw = interactionService;
        if (raw == null) {
            return null;
        }
        bound = new SubjectBoundInteractionService(raw, taskId);
        boundInteraction = bound;
        return bound;
    }

    /** 会话档案口裸依赖(TaskManager → TaskEntryCreateNode 组装时注入;单测直构场景可缺)。 */
    private volatile dev.everyagent.plugin.api.agent.ConversationArchive conversationArchive;

    /**
     * 已绑定本主体的会话档案口(角色中性,§5.3):按 agentId 经 TaskStore +
     * ConversationLoader 从 {@code <agentId>.jsonl} 重建会话内存——主/子/审议 agent
     * 一视同仁。未注入时返回 null(单测直构场景)。
     */
    @Override
    public dev.everyagent.plugin.api.agent.ConversationArchive conversationArchive() {
        return conversationArchive;
    }

    /** 注入会话档案口(TaskEntryCreateNode 创建本对象后调用)。 */
    public void conversationArchive(dev.everyagent.plugin.api.agent.ConversationArchive archive) {
        this.conversationArchive = archive;
    }

    // ---- AgentContext 接口已删除，以下为 TaskEntry 自身方法 ----

    /** 工作区根路径。 */
    public String workspaceRoot() {
        return workspaceRoot;
    }

    // ---- TaskRuntime 接口方法 ----

    @Override
    public String workspaceId() {
        return workspaceId;
    }

    @Override
    public String mainAgentId() {
        return mainAgentId;
    }

    @Override
    public ModelConfig snapshot() {
        return snapshot;
    }

    @Override
    public EventEmitter events() {
        return events;
    }

    @Override
    @SuppressWarnings("unchecked")
    public Map<String, AgentContext> agents() {
        return (Map<String, AgentContext>) (Map) agents;
    }

    @Override
    public AgentContext main() {
        return main;
    }

    @Override
    public EventLogReader log() {
        return log;
    }

    @Override
    public long startedAt() {
        Long v = startedAt;
        return v != null ? v : 0;
    }

    @Override
    public long endedAt() {
        Long v = endedAt;
        return v != null ? v : 0;
    }

    @Override
    public void touch() {
        lastActivityMs.set(System.currentTimeMillis());
    }

    // summaryJson() 已存在，自然满足 TaskRuntime.summaryJson() 接口方法

    @Override
    public void truncateLogAfter(long targetSeq) {
        log.truncateAfter(targetSeq);
    }

    /** 指定 agent 的压缩冷启动校准种子(再运行回灌;供上下文压缩 advisor 首个请求比率折算,§7.5)。 */
    @Override
    public CompressionSeed compressionSeed(String agentId) {
        synchronized (usageProjectionLock) {
            return usageSeedByAgent.get(agentId);
        }
    }

    public final Map<String, AgentEntity> agents = new ConcurrentHashMap<>();
    public volatile java.util.concurrent.Future<?> runFuture;

    private final java.util.concurrent.atomic.AtomicLong lastActivityMs;

    public TaskEntry(String taskId, String title,
            ModelConfig snapshot, String workspaceRoot, String workspaceId, String mainAgentId,
            long maxEvents) {
        this.taskId = taskId;
        this.title = title;
        this.snapshot = snapshot;
        this.workspaceRoot = workspaceRoot;
        this.workspaceId = workspaceId;
        this.mainAgentId = mainAgentId;
        this.lastActivityMs = new java.util.concurrent.atomic.AtomicLong(createdAt);
        this.log = new EventLog(maxEvents);
        this.events = new TaskEvents(log, mainAgentId);
        // usage 投影:订阅自身事件流(构造期日志必为空,首条事件必然晚于订阅;§5.2 事件先行)。
        this.log.addListener(new EventLogReader.Listener() {
            @Override
            public void onAppend() {
                projectUsage();
            }
        });
    }

    /** 再运行时保留原创建时间。 */
    public void createdAt(long ms) {
        if (ms > 0) {
            createdAt = ms;
        }
    }

    public long lastActivityMs() {
        return lastActivityMs.get();
    }

    /** 主 + 子 agent 的 usage 合计。 */
    public Usage totalUsage() {
        Usage total = Usage.zero();
        if (main != null) {
            total = total.plus(main.usage());
        }
        for (AgentEntity a : agents.values()) {
            total = total.plus(a.usage());
        }
        return total;
    }

    /** 主 agent 当前实体(runTask 建好后置;运行期 agent 状态/用量供持久化与恢复)。 */
    public volatile AgentEntity main;

    /**
     * 记录最近一轮实测 usage(上下文窗口占用口径)。
     * 由 usage 投影器内部调用(见 {@link #projectUsage()};再运行冷启动基线由
     * {@link #seedUsageMeta} 从 meta.usage 恢复,新事件到达后自然接续覆盖)。
     */
    private void recordUsage(Usage round, Long ctxWindow, String model) {
        if (round == null) {
            return;
        }
        lastUsage = round;
        if (ctxWindow != null && ctxWindow > 0) {
            contextWindowTokens = ctxWindow;
        }
        if (model != null && !model.isEmpty()) {
            usageModel = model;
        }
    }

    // ---- usage 事件投影(事件三条出路对 task 层同构,§5.2;原 advisor 主动下探迁此) ----

    private static final org.slf4j.Logger LOG =
            org.slf4j.LoggerFactory.getLogger(TaskEntry.class);

    /** 投影串行锁:并发 agent 轮的 onAppend 信号排队处理,保证投影与广播恰好一次。 */
    private final Object usageProjectionLock = new Object();
    /** 已投影到的最后一条事件 seq(readAfterSeq 游标;usage 事件为独立雪花 seq,无共享组)。 */
    private long usageCursor;
    /** 各 agent 最近一轮 usage(聚合口径数据基;空串键 = 主 agent)。 */
    private final Map<String, Usage> usageRoundByAgent = new LinkedHashMap<>();
    /** 各 agent 生命周期累计 usage(Σ 该 agent 全部 round,永不重置;空串键 = 主 agent)。 */
    private final Map<String, Usage> usageLifetimeByAgent = new LinkedHashMap<>();
    /** 各 agent 最近一轮上下文窗口(与 usageRoundByAgent 同步维护)。 */
    private final Map<String, Long> usageWindowByAgent = new LinkedHashMap<>();
    /**
     * 各 agent 的压缩冷启动校准种子(§7.5;与 usageRoundByAgent 同锁维护)。
     * <b>粘性</b>:仅携带 {@code fullViewEstTokens} 的轮次(= 全量未压缩发送视图)覆盖,
     * 压缩视图轮次不更新——种子必须表征全量历史的估算偏差,才供再运行首个请求比率折算。
     */
    private final Map<String, CompressionSeed> usageSeedByAgent = new LinkedHashMap<>();

    /**
     * 订阅本主体事件流,把新增事件中的 {@code usage} 投影为任务级最近一轮占用。
     * EventLog 的 onAppend 在发射线程内联触发(与 AgentLedger 同机制),投影时序与
     * 原 advisor 内联调用等价;游标只进不退,编辑重发截断后新事件(新雪花 seq)天然续读。
     */
    private void projectUsage() {
        synchronized (usageProjectionLock) {
            while (true) {
                List<EventRecord> batch = log.readAfterSeq(usageCursor, 100);
                if (batch.isEmpty()) {
                    return;
                }
                for (EventRecord r : batch) {
                    if (Events.USAGE.equals(r.event())) {
                        try {
                            onUsageEvent(r);
                        } catch (RuntimeException e) {
                            LOG.debug("usage 事件投影失败 task={} seq={}", taskId, r.seq(), e);
                        }
                    }
                    usageCursor = r.seq();
                }
                if (batch.size() < 100) {
                    return;
                }
            }
        }
    }

    /**
     * 单条 usage 事件 → 任务级聚合占用 + task.updated 广播。
     * 聚合口径:任务电池 = 任务下所有 agent「最近一轮上下文占用」之和——
     * Σ inputTokens / Σ contextWindowTokens,每 agent 取其最近一轮(新轮覆盖旧轮;
     * 已终局 agent 保留最后快照;截断不回滚,后续新事件自然覆盖)。model 取最近写者。
     * 载荷形态:{@code {data: {model, contextWindowTokens, round: {inputTokens,
     * outputTokens, totalTokens}}}}(EmitEvent.data → payload.data)。
     */
    private void onUsageEvent(EventRecord r) {
        JsonNode data = r.payload() == null ? null : r.payload().path("data");
        if (data == null || !data.isObject()) {
            return;
        }
        JsonNode round = data.path("round");
        long in = round.path("inputTokens").asLong(0);
        long out = round.path("outputTokens").asLong(0);
        if (in == 0 && out == 0) {
            return; // 防御:发射侧保证 round 非零,异常形态直接丢弃
        }
        long total = round.path("totalTokens").asLong(0);
        long cacheRead = round.path("cacheReadTokens").asLong(0);
        long ctxWindow = data.path("contextWindowTokens").asLong(0);
        String model = data.path("model").asString("");
        String agentId = r.agentId() == null ? "" : r.agentId();
        // 每 agent 最近一轮 → 任务级聚合(锁内单线程维护,投影串行)
        Usage roundUsage = new Usage(in, out, total > 0 ? total : in + out, cacheRead);
        usageRoundByAgent.put(agentId, roundUsage);
        // 生命周期累计:Σ 该 agent 全部 round,永不重置(usage.total 只是本次派发内累计——
        // 命名 agent 跨派发复用时 per-run 实体每轮从零起算,不可作为累计口径;跨运行续账
        // 由 meta.usageByAgent[agentId].lifetime ↔ seedUsageRounds 成对回灌)。
        usageLifetimeByAgent.merge(agentId, roundUsage, Usage::plus);
        usageWindowByAgent.put(agentId,
                ctxWindow > 0 ? ctxWindow : WorkerConfig.DEFAULT_CONTEXT_WINDOW_TOKENS);
        // 压缩冷启动种子(§7.5):仅携带 fullViewEstTokens 的轮次(= 全量未压缩发送视图)更新;
        // 压缩视图轮次不覆盖——其估算/实测比率不表征全量历史的估算偏差。
        long fullViewEst = data.path("fullViewEstTokens").asLong(0);
        if (fullViewEst > 0) {
            usageSeedByAgent.put(agentId, new CompressionSeed(in, fullViewEst, model));
        }
        recomputeAggregate(model.isEmpty() ? null : model);
        // 先更新后广播:钩子内组装 runtimeSummaryJson(此刻已含本轮占用)再 fanout tasks 频道。
        Runnable broadcast = onUsageBroadcast;
        if (broadcast != null) {
            try {
                broadcast.run();
            } catch (RuntimeException e) {
                LOG.debug("usage 广播失败 task={} seq={}", taskId, r.seq(), e);
            }
        }
    }

    /**
     * 由「各 agent 最近一轮」数据基重算任务级聚合占用:Σ inputTokens / Σ outputTokens /
     * Σ totalTokens / Σ contextWindowTokens(model 由调用方给:usage 事件取本事件模型,
     * 冷启动回灌不覆盖已恢复的模型名)。空基时各和为 0、窗口为 0(recordUsage 对 0 窗口不落值)。
     *
     * <p>只在 {@link #usageProjectionLock} 内被调用(投影串行;锁可重入,summaryJson 由投影
     * 线程经广播钩子回调时亦在本锁内)。
     */
    private void recomputeAggregate(String model) {
        long sumIn = 0;
        long sumOut = 0;
        long sumTotal = 0;
        long sumCacheRead = 0;
        for (Usage u : usageRoundByAgent.values()) {
            sumIn += u.inputTokens();
            sumOut += u.outputTokens();
            sumTotal += u.totalTokens();
            sumCacheRead += u.cacheReadTokens();
        }
        long sumWindow = 0;
        for (Long w : usageWindowByAgent.values()) {
            sumWindow += w;
        }
        recordUsage(new Usage(sumIn, sumOut, sumTotal, sumCacheRead), sumWindow, model);
    }

    /**
     * 各 agent 最近一轮用量快照(任务级聚合口径的数据基)→ 随 meta.json 落盘的
     * {@code usageByAgent} 字段;空基返回 null(不写字段)。
     *
     * <p>键 = worker 日志里的真实 agentId(主 agent = mainAgentId,子/审议 agent = 各自 id),
     * 与台账 agents.json 的 agentId 同口径;值 = 该 agent 最近一轮的 round 用量 + 窗口上限。
     */
    private ObjectNode usageByAgentJson() {
        synchronized (usageProjectionLock) {
            if (usageRoundByAgent.isEmpty()) {
                return null;
            }
            ObjectNode root = Json.obj();
            for (Map.Entry<String, Usage> e : usageRoundByAgent.entrySet()) {
                Usage u = e.getValue();
                ObjectNode item = root.putObject(e.getKey());
                item.put("inputTokens", u.inputTokens());
                item.put("outputTokens", u.outputTokens());
                item.put("totalTokens", u.totalTokens());
                if (u.cacheReadTokens() > 0) {
                    item.put("cacheReadTokens", u.cacheReadTokens());
                }
                Long w = usageWindowByAgent.get(e.getKey());
                if (w != null && w > 0) {
                    item.put("contextWindowTokens", w);
                }
                // 生命周期累计(Σ round,永不重置):随 usageByAgent 落盘,供续跑续账与
                // 任务真实用量消费方读取;与「最近一轮」字段并存,互不覆盖。
                Usage lt = usageLifetimeByAgent.get(e.getKey());
                if (lt != null && (lt.inputTokens() > 0 || lt.outputTokens() > 0 || lt.totalTokens() > 0)) {
                    ObjectNode lifetime = item.putObject("lifetime");
                    lifetime.put("inputTokens", lt.inputTokens());
                    lifetime.put("outputTokens", lt.outputTokens());
                    lifetime.put("totalTokens", lt.totalTokens());
                    if (lt.cacheReadTokens() > 0) {
                        lifetime.put("cacheReadTokens", lt.cacheReadTokens());
                    }
                }
                // 压缩冷启动种子(§7.5):随 usageByAgent 落盘,供再运行首个请求比率折算
                CompressionSeed seed = usageSeedByAgent.get(e.getKey());
                if (seed != null && seed.usable()) {
                    item.put("seedInputTokens", seed.measuredInputTokens());
                    item.put("seedEstTokens", seed.estimatedSentTokens());
                    if (seed.model() != null && !seed.model().isEmpty()) {
                        item.put("seedModel", seed.model());
                    }
                }
            }
            return root;
        }
    }

    /**
     * 任务级生命周期用量聚合(Σ 各 agent lifetime)→ meta/wire 的 {@code usageLifetime} 字段。
     * 与 {@code usage}(各 agent 最近一轮之和的电池口径)语义不同:前者是任务创建起的真实
     * 累计(统计/限额/成本口径),后者是「当前时刻任务同时打开的上下文占用」快照。
     * 空基/全零返回 null(不写字段)。
     */
    private ObjectNode usageLifetimeJson() {
        synchronized (usageProjectionLock) {
            if (usageLifetimeByAgent.isEmpty()) {
                return null;
            }
            Usage sum = Usage.zero();
            for (Usage u : usageLifetimeByAgent.values()) {
                sum = sum.plus(u);
            }
            if (sum.inputTokens() <= 0 && sum.outputTokens() <= 0 && sum.totalTokens() <= 0) {
                return null;
            }
            ObjectNode n = Json.obj();
            n.put("inputTokens", sum.inputTokens());
            n.put("outputTokens", sum.outputTokens());
            n.put("totalTokens", sum.totalTokens());
            if (sum.cacheReadTokens() > 0) {
                n.put("cacheReadTokens", sum.cacheReadTokens());
            }
            return n;
        }
    }

    /**
     * 再运行冷启动:从 meta.usageByAgent 恢复「各 agent 最近一轮上下文占用」数据基,
     * 并成对回灌各 agent 生命周期累计(usageByAgent[x].lifetime,与 usageLifetime 聚合值
     * 续账——无该字段的旧任务跳过,lifetime 从本运行重新起算)。
     *
     * <p>必须与 {@link #seedUsageMeta(JsonNode)} 成对恢复:{@code seedUsageMeta} 只回灌
     * **聚合值**,不带 per-agent 数据基时,续跑后第一条 usage 事件会经
     * {@link #recomputeAggregate} 把聚合重算成「仅本次运行出现过的 agent」——上一轮已终局的
     * 子 agent 快照被整段抹掉,电池从「Σ 任务下全部 agent」塌成「主 agent 自己」
     * (2026-10 修复:续跑后电池丢失其他子 agent 用量)。恢复后各 agent 仍由新 usage 事件
     * 逐条覆盖(新轮覆盖旧轮),口径与单次运行内一致。
     */
    public void seedUsageRounds(JsonNode byAgent) {
        if (byAgent == null || !byAgent.isObject()) {
            return;
        }
        synchronized (usageProjectionLock) {
            boolean seeded = false;
            for (Map.Entry<String, JsonNode> e : byAgent.properties()) {
                JsonNode item = e.getValue();
                if (item == null || !item.isObject()) {
                    continue;
                }
                // 生命周期累计成对回灌:meta.usageByAgent[x].lifetime → Σ lifetime 续账
                // (旧任务 meta 无该字段时自然跳过,lifetime 从本运行重新起算,优雅降级)
                JsonNode lt = item.path("lifetime");
                if (lt.isObject()) {
                    usageLifetimeByAgent.put(e.getKey(), new Usage(
                            lt.path("inputTokens").asLong(0),
                            lt.path("outputTokens").asLong(0),
                            lt.path("totalTokens").asLong(0),
                            lt.path("cacheReadTokens").asLong(0)));
                }
                long in = item.path("inputTokens").asLong(0);
                long out = item.path("outputTokens").asLong(0);
                if (in == 0 && out == 0) {
                    continue; // 防御:无用量快照的条目不入数据基
                }
                long total = item.path("totalTokens").asLong(0);
                long cacheRead = item.path("cacheReadTokens").asLong(0);
                long window = item.path("contextWindowTokens").asLong(0);
                usageRoundByAgent.put(e.getKey(), new Usage(in, out, total > 0 ? total : in + out, cacheRead));
                usageWindowByAgent.put(e.getKey(),
                        window > 0 ? window : WorkerConfig.DEFAULT_CONTEXT_WINDOW_TOKENS);
                // 压缩冷启动种子(§7.5)成对回灌:无种子字段的旧任务/压缩视图收尾的运行天然跳过
                long seedIn = item.path("seedInputTokens").asLong(0);
                long seedEst = item.path("seedEstTokens").asLong(0);
                if (seedIn > 0 && seedEst > 0) {
                    usageSeedByAgent.put(e.getKey(),
                            new CompressionSeed(seedIn, seedEst, item.path("seedModel").asString("")));
                }
                seeded = true;
            }
            // 一条都没恢复(旧任务 meta 无该字段/形状异常):保持 seedUsageMeta 的聚合基线原样,
            // 绝不把基线清零(空基重算会让电池塌回「暂无数据」)。
            if (seeded) {
                recomputeAggregate(null); // model 保持 seedUsageMeta 恢复值(本层不覆盖)
            }
        }
    }

    /** 最近一轮上下文用量快照(无数据返回 null,summaryJson 据此省略 usage 字段)。 */
    public UsageSummary usageSummary() {
        Usage u = lastUsage;
        if (u == null || (u.inputTokens() <= 0 && u.outputTokens() <= 0 && u.totalTokens() <= 0)) {
            return null;
        }
        return new UsageSummary(u.inputTokens(), u.outputTokens(), u.totalTokens(),
                u.cacheReadTokens(),
                contextWindowTokens, usageModel.isEmpty() ? null : usageModel);
    }

    /** 再运行冷启动时从 meta.usage 恢复最近一轮用量(续跑后列表/电池数据不丢)。 */
    public void seedUsageMeta(JsonNode usage) {
        if (usage == null || !usage.isObject()) {
            return;
        }
        long in = usage.path("inputTokens").asLong(0);
        long out = usage.path("outputTokens").asLong(0);
        long total = usage.path("totalTokens").asLong(0);
        long cacheRead = usage.path("cacheReadTokens").asLong(0);
        if (in > 0 || out > 0 || total > 0) {
            lastUsage = new Usage(in, out, total > 0 ? total : in + out, cacheRead);
        }
        long ctx = usage.path("contextWindowTokens").asLong(0);
        if (ctx > 0) {
            contextWindowTokens = ctx;
        }
        String m = usage.path("model").asString("");
        if (!m.isEmpty()) {
            usageModel = m;
        }
    }

    public ObjectNode summaryJson() {
        long first = log.firstSeq();
        long last = log.lastSeq();
        TaskSummary s = new TaskSummary(taskId, title, status.wire(), createdAt,
                startedAt, endedAt,
                last > 0 ? first : null,
                last > 0 ? last : null,
                null, null, error, workspaceRoot, mainAgentId,
                snapshot.configId(),
                usageSummary());
        ObjectNode n = (ObjectNode) Json.toJson(s);
        // 稳定工作区 id(磁盘存储维度;TaskSummary record 保持不动,wire/meta 上额外携带)。
        n.put("workspaceId", workspaceId);
        // 任务级聚合口径的 per-agent 数据基(再运行冷启动回灌,见 seedUsageRounds):
        // 只随 meta 落盘(供续跑延续「Σ 全部 agent」),aggregate 值本身仍在 usage 字段。
        ObjectNode byAgent = usageByAgentJson();
        if (byAgent != null) {
            n.set("usageByAgent", byAgent);
        }
        // 任务级生命周期用量(Σ 各 agent lifetime,永不重置):与 usage(最近一轮电池口径)
        // 并存,供任务真实用量消费方(统计/限额/成本)读取;空基不写字段。
        ObjectNode lifetime = usageLifetimeJson();
        if (lifetime != null) {
            n.set("usageLifetime", lifetime);
        }
        // 任务级持久化数据随 meta 落盘:metadata Map 序列化(缺失 = 空 map,再运行据此保持)。
        if (!metadata.isEmpty()) {
            var metaObj = n.putObject("metadata");
            metadata.forEach((k, v) -> metaObj.set(k, Json.toJson(v)));
        }
        return n;
    }

    /**
     * wire 专用组装:summary（无 pendingInputs —— 队列概念已插件化，核心不持有）。
     * 队列插件经 task.updated 广播时自行在 payload 中补充 pendingInputs。
     */
    public ObjectNode runtimeSummaryJson() {
        return summaryJson();
    }

    /** 当前挂起的所有 agent 实体列表。 */
    public List<AgentEntity> agentList() {
        return List.copyOf(agents.values());
    }
}
