// ea: 引擎集成测试（假 AgentFactory 经 agentFactoryFor 注入点伪造模型行为；命令节点真执行）
package dev.everyagent.plugin.workflow;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BooleanSupplier;
import java.util.function.Function;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.ai.chat.messages.Message;

import dev.everyagent.plugin.api.exception.BadParamsException;
import dev.everyagent.plugin.api.model.ModelConfig;
import dev.everyagent.plugin.api.spi.ExecResult;
import dev.everyagent.plugin.api.spi.NativeExec;
import dev.everyagent.plugin.workflow.engine.WorkflowEngine;
import dev.everyagent.plugin.workflow.model.ConditionDef;
import dev.everyagent.plugin.workflow.model.Definition;
import dev.everyagent.plugin.workflow.model.EdgeDef;
import dev.everyagent.plugin.workflow.model.EventLine;
import dev.everyagent.plugin.workflow.model.InstanceMeta;
import dev.everyagent.plugin.workflow.model.InstanceStatus;
import dev.everyagent.plugin.workflow.model.NodeDef;
import dev.everyagent.plugin.workflow.model.OnError;
import dev.everyagent.plugin.workflow.model.RunRecord;
import dev.everyagent.plugin.workflow.model.VariableDef;
import dev.everyagent.plugin.workflow.store.WorkflowStore;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.fail;

/**
 * 引擎端到端：并行+同 agent 互斥（含锁排队读到上游完整事件流）、循环上限、八种条件路由
 * （含多路激活/无匹配收束）、错误三策略、取消、匿名 vs 命名 agent、变量渲染、事件/记录留档。
 */
class WorkflowEngineTest {

    @TempDir
    Path home;

    FakeWorkspaces workspaces;
    WorkflowStore store;
    Fakes.FakeAgentFactory factory;
    Fakes.FakeWorkerServices services;
    WorkflowEngine engine;
    private final java.util.concurrent.atomic.AtomicInteger taskSeq = new java.util.concurrent.atomic.AtomicInteger();

    @BeforeEach
    void setUp() throws Exception {
        workspaces = new FakeWorkspaces(home);
        // 命令节点 cwd=工作区根：目录须真实存在（真实 worker 注册的工作区必有实体目录）
        java.nio.file.Files.createDirectories(home.resolve("proj"));
        workspaces.register(home.resolve("proj"), "ws_run");
        factory = new Fakes.FakeAgentFactory();
        services = new Fakes.FakeWorkerServices(workspaces, new Fakes.RealNativeExec(), factory,
                List.of(new ModelConfig("gpt5", "openai", "http://localhost", null, "gpt-5", null)));
        store = new WorkflowStore(workspaces);
        engine = new WorkflowEngine(store, services);
    }

    // ── 构造工具 ──

    private Definition save(Object... parts) {
        Definition d = withOnError(DefinitionValidatorTest.def(parts), null);
        return store.saveDefinition("ws_run", d);
    }

    private Definition saveOnError(OnError onError, Object... parts) {
        return store.saveDefinition("ws_run", withOnError(DefinitionValidatorTest.def(parts), onError));
    }

    private static Definition withOnError(Definition d, OnError onError) {
        return new Definition(d.schemaVersion(), d.id(), d.name(), d.description(), d.workspaceId(),
                d.createdAt(), d.updatedAt(), d.variables(), d.agentConfigId(), onError, d.supervisor(),
                d.nodes(), d.edges());
    }

    /** 携带声明变量（askUser 问题模板 {{var}} 等场景）。 */
    private static Definition withVariables(Definition d, VariableDef... vars) {
        return new Definition(d.schemaVersion(), d.id(), d.name(), d.description(), d.workspaceId(),
                d.createdAt(), d.updatedAt(), List.of(vars), d.agentConfigId(), d.onError(),
                d.supervisor(), d.nodes(), d.edges());
    }

    /** 替换定义中的同名节点（N 构造器无 timeoutMs 槽位，慢命令节点直接换 NodeDef）。 */
    private static Definition withNode(Definition d, NodeDef replacement) {
        List<NodeDef> nodes = new java.util.ArrayList<>();
        for (NodeDef n : d.nodesOrEmpty()) {
            nodes.add(n.id().equals(replacement.id()) ? replacement : n);
        }
        return new Definition(d.schemaVersion(), d.id(), d.name(), d.description(), d.workspaceId(),
                d.createdAt(), d.updatedAt(), d.variables(), d.agentConfigId(), d.onError(), d.supervisor(), nodes, d.edges());
    }

    private InstanceMeta start(Definition d) {
        return start(d, Map.of());
    }

    private InstanceMeta start(Definition d, Map<String, String> vars) {
        task = taskExec();
        return engine.start(store.createInstance(d, vars, task.subjectId()), task);
    }

    /** 新建任务 ExecContext 桩（每实例一个 origin 任务，任务 ID 全局递增）。 */
    private Fakes.FakeTaskExec taskExec() {
        return new Fakes.FakeTaskExec(home.resolve("workspaces"), "ws_run",
                "task_" + taskSeq.incrementAndGet(), factory);
    }

    /** 最近一次 start() 绑定的任务桩（AI 节点事件断言用）。 */
    private Fakes.FakeTaskExec task;

    private List<EventLine> events(String instanceId) {
        return store.readEvents("ws_run", instanceId, 0, 0);
    }

    private List<String> eventNames(String instanceId) {
        return events(instanceId).stream().map(EventLine::event).toList();
    }

    private List<RunRecord> runs(String instanceId) {
        return store.listRunRecords("ws_run", instanceId);
    }

    private InstanceMeta meta(String instanceId) {
        return store.findInstance(instanceId).orElseThrow();
    }

    private void await(BooleanSupplier cond, String what) throws InterruptedException {
        long deadline = System.currentTimeMillis() + 20_000;
        while (!cond.getAsBoolean()) {
            if (System.currentTimeMillis() > deadline) {
                fail("超时等待: " + what + "；事件=" + eventNames(latest));
            }
            Thread.sleep(20);
        }
    }

    private String latest;

    private void awaitTerminal(String instanceId) throws InterruptedException {
        latest = instanceId;
        assertThat(engine.awaitTerminal(instanceId, 20_000)).as("实例终态").isTrue();
    }

    private void awaitStatus(String instanceId, InstanceStatus status) throws InterruptedException {
        latest = instanceId;
        await(() -> meta(instanceId).status() == status, "状态 " + status);
    }

    // ══════════════════════════ 基础流转 ══════════════════════════

    @Test
    void startOnlyDefinitionCompletes() throws Exception {
        Definition d = save(DefinitionValidatorTest.node("s", "start"));
        InstanceMeta m = start(d);
        awaitTerminal(m.id());

        assertThat(meta(m.id()).status()).isEqualTo(InstanceStatus.DONE);
        assertThat(meta(m.id()).startedAt()).isNotNull();
        assertThat(meta(m.id()).endedAt()).isNotNull();
        assertThat(meta(m.id()).nodeStates()).isNotNull();
        assertThat(meta(m.id()).nodeStates()).containsKey("s");

        List<String> names = eventNames(m.id());
        assertThat(names).containsSubsequence("wf.created", "wf.status", "node.started",
                "node.output", "wf.done", "wf.status");
        assertThat(names).doesNotContain("node.error");
        // 终态 nodeStates 投影
        assertThat(meta(m.id()).nodeStates().get("s").status()).isEqualTo("done");
        assertThat(meta(m.id()).nodeStates().get("s").runCount()).isEqualTo(1);
        assertThat(meta(m.id()).runCounter()).isEqualTo(1);
    }

    @Test
    void startRejectsNonCreatedOrMissingWorkspace() throws Exception {
        Definition d = save(DefinitionValidatorTest.node("s", "start"));
        InstanceMeta m = start(d);
        awaitTerminal(m.id());
        // 已终态不可再启动
        assertThatThrownBy(() -> engine.start(meta(m.id())))
                .isInstanceOf(BadParamsException.class);
        // 工作区不在注册表 → 拒绝启动
        Definition orphan = store.saveDefinition("ws_run", DefinitionValidatorTest.def(
                DefinitionValidatorTest.node("s", "start")));
        InstanceMeta created = store.createInstance(
                new Definition(orphan.schemaVersion(), orphan.id(), orphan.name(),
                        orphan.description(), "ws_missing", orphan.createdAt(), orphan.updatedAt(),
                        orphan.variables(), orphan.agentConfigId(), orphan.onError(), orphan.supervisor(), orphan.nodes(), orphan.edges()), Map.of());
        assertThatThrownBy(() -> engine.start(created)).isInstanceOf(BadParamsException.class);
    }

    // ══════════════════════════ 任务绑定（§7.20.8） ══════════════════════════

    @Test
    void aiDefinitionRejectedWithoutUsableTaskBinding() throws InterruptedException {
        Definition d = save(
                DefinitionValidatorTest.node("s", "start"),
                DefinitionValidatorTest.node("n", "ai").agent("writer"),
                DefinitionValidatorTest.edge("e1", "s", "n"));
        // 无绑定 → 拒绝（引导经任务运行）
        assertThatThrownBy(() -> engine.start(store.createInstance(d, Map.of())))
                .isInstanceOf(BadParamsException.class)
                .hasMessageContaining("AI")
                .hasMessageContaining("任务");
        // 绑定任务已收口（emitter 失效语义）→ 同样拒绝
        Fakes.FakeTaskExec dead = taskExec();
        dead.terminal = true;
        assertThatThrownBy(() -> engine.start(store.createInstance(d, Map.of(), dead.subjectId()), dead))
                .isInstanceOf(BadParamsException.class)
                .hasMessageContaining("AI");
        // 绑定与 meta.originTaskId 不一致 → 拒绝
        Fakes.FakeTaskExec bound = taskExec();
        Fakes.FakeTaskExec other = taskExec();
        assertThatThrownBy(() -> engine.start(
                store.createInstance(d, Map.of(), other.subjectId()), bound))
                .isInstanceOf(BadParamsException.class)
                .hasMessageContaining("不一致");
        // 无 AI 节点定义无绑定照常可跑（RPC 直启兼容通道）；等终态后再收测试——
        // 否则引擎线程仍在写 @TempDir，Windows 上目录清理间歇性失败（flaky）
        Definition cmdOnly = save(
                DefinitionValidatorTest.node("s", "start"),
                DefinitionValidatorTest.node("c", "command").command("echo ok"),
                DefinitionValidatorTest.edge("e2", "s", "c"));
        InstanceMeta unbound = engine.start(store.createInstance(cmdOnly, Map.of()));
        assertThat(unbound.status()).isEqualTo(InstanceStatus.RUNNING);
        assertThat(engine.awaitTerminal(unbound.id(), 20_000)).isTrue();
    }

    @Test
    void aiNodeEventsLandInTaskDomainOnly() throws Exception {
        // 任务绑定后：AI 节点事件（指令轮/回复/usage）全走任务 emitter，实例域不落 agent 事件
        factory.script("writer", key -> Fakes.Script.echo("产出"));
        Definition d = save(
                DefinitionValidatorTest.node("s", "start"),
                DefinitionValidatorTest.node("n", "ai").agent("writer").input("做点事"),
                DefinitionValidatorTest.edge("e1", "s", "n"));
        InstanceMeta m = start(d);
        awaitTerminal(m.id());
        assertThat(meta(m.id()).status()).isEqualTo(InstanceStatus.DONE);

        // 任务档案：完整轮次（user.message → message → usage）
        assertThat(task.agentLines("writer#" + m.id()).stream().map(l -> l.event()).toList())
                .containsExactly("user.message", "message", "usage");
        // agent 经任务 ExecContext 的 agentFactory 装配（绑定主体=任务）
        assertThat(factory.bound).isSameAs(task);
        // 实例 events.jsonl 只含实例域事件（无 user.message/message/usage）
        assertThat(eventNames(m.id()))
                .doesNotContain("user.message", "message", "usage", "tool.result");
        // 实例目录无 agents/
        assertThat(instanceAgentsDir(m.id())).doesNotExist();
    }

    // ══════════════════════════ 命令节点 + 变量渲染 ══════════════════════════

    @Test
    void commandNodeExecutesWithRenderedVariable() throws Exception {
        Definition base = DefinitionValidatorTest.def(
                DefinitionValidatorTest.node("s", "start"),
                DefinitionValidatorTest.node("cmd", "command").command("echo hello-{{name}}"),
                DefinitionValidatorTest.edge("e1", "s", "cmd"));
        Definition withVars = DefinitionValidatorTest.withVariables(base,
                new VariableDef("name", null, true, null, null));
        Definition saved = store.saveDefinition("ws_run", withVars);

        InstanceMeta m = start(saved, Map.of("name", "starship"));
        awaitTerminal(m.id());
        assertThat(meta(m.id()).status()).as(eventNames(m.id()) + "/" + runs(m.id())).isEqualTo(InstanceStatus.DONE);

        RunRecord cmdRun = runs(m.id()).stream()
                .filter(r -> "cmd".equals(r.nodeId())).findFirst().orElseThrow();
        // 连字符单 token:cmd 与 PowerShell 均输出单行(PS 下多参数 echo 会按参数分行)
        assertThat(cmdRun.output().stdout()).contains("hello-starship");
        assertThat(cmdRun.output().exitCode()).isZero();
        assertThat(cmdRun.input().rendered()).isEqualTo("echo hello-starship");
        assertThat(cmdRun.input().raw()).isEqualTo("echo hello-{{name}}");
        assertThat(cmdRun.input().visibleToAi()).isNull(); // 命令节点无 token 拍平视图
    }

    @Test
    void windowsCommandNodeFallsBackToCmdWhenPowerShellUnresolvable() throws Exception {
        // Windows 默认经 PowerShell（spawnPowerShell）；宿主无法解析 PowerShell 可执行文件
        // （共享实现抛 IllegalStateException）→ 回退 cmd.exe /c 旧路径（argv/cwd/timeout 语义不变）
        org.junit.jupiter.api.Assumptions.assumeTrue(
                System.getProperty("os.name").toLowerCase().contains("win"),
                "仅 Windows 走 PowerShell 路径");
        NoPowerShellExec exec = new NoPowerShellExec();
        services = new Fakes.FakeWorkerServices(workspaces, exec, factory, List.of());
        engine = new WorkflowEngine(store, services);
        Definition d = save(
                DefinitionValidatorTest.node("s", "start"),
                DefinitionValidatorTest.node("c", "command").command("echo ok"),
                DefinitionValidatorTest.edge("e1", "s", "c"));
        InstanceMeta m = start(d);
        awaitTerminal(m.id());
        assertThat(meta(m.id()).status()).isEqualTo(InstanceStatus.DONE);
        assertThat(exec.psCalls).isEqualTo(1); // 先尝试 PowerShell
        assertThat(exec.fallbackArgv).containsExactly("cmd.exe", "/c", "echo ok");
        assertThat(exec.fallbackCwd).isEqualTo(home.resolve("proj")); // cwd=工作区根
        assertThat(exec.fallbackTimeoutMs)
                .isEqualTo(dev.everyagent.plugin.workflow.engine.NodeRunners.DEFAULT_COMMAND_TIMEOUT_MS);
        RunRecord rec = runs(m.id()).stream().filter(r -> "c".equals(r.nodeId()))
                .findFirst().orElseThrow();
        assertThat(rec.output().exitCode()).isZero();
    }

    /** spawnPowerShell 恒抛 IllegalStateException 的桩：记录回退 spawnNative 的入参。 */
    private static final class NoPowerShellExec implements NativeExec {

        int psCalls;
        String[] fallbackArgv;
        Path fallbackCwd;
        long fallbackTimeoutMs;

        @Override
        public ExecResult spawnNative(String[] argv, Path cwd, Map<String, String> env,
                long timeoutMs) {
            this.fallbackArgv = argv;
            this.fallbackCwd = cwd;
            this.fallbackTimeoutMs = timeoutMs;
            return new ExecResult("ok", "", 0, false);
        }

        @Override
        public ExecResult spawnPowerShell(String command, Path cwd, Map<String, String> env,
                long timeoutMs) {
            psCalls++;
            throw new IllegalStateException("宿主无法解析 PowerShell 可执行文件");
        }
    }

    @Test
    void aiNodeInputRenderedAndTokenFlattened() throws Exception {
        String token = dev.everyagent.plugin.api.slash.SlashTokenEncoder.buildToken(
                "file.ref", "a.png", null, dev.everyagent.contract.json.Json.obj().put("path", "a.png"));
        Definition base = DefinitionValidatorTest.def(
                DefinitionValidatorTest.node("s", "start"),
                DefinitionValidatorTest.node("ai", "ai").agent("writer").modelConfigId("gpt5").systemPrompt("你是作者").input("引用 {{ref}} 写作"),
                DefinitionValidatorTest.edge("e1", "s", "ai"));
        Definition withVars = DefinitionValidatorTest.withVariables(base,
                new VariableDef("ref", null, true, null, null));
        Definition saved = store.saveDefinition("ws_run", withVars);
        factory.script("writer", key -> Fakes.Script.echo("写作完成"));

        InstanceMeta m = start(saved, Map.of("ref", token));
        awaitTerminal(m.id());
        assertThat(meta(m.id()).status()).isEqualTo(InstanceStatus.DONE);

        RunRecord aiRun = runs(m.id()).stream().filter(r -> "ai".equals(r.nodeId()))
                .findFirst().orElseThrow();
        // rendered 留档 opaque token 原串；visibleToAi 拍平为 label
        assertThat(aiRun.input().rendered()).contains(token);
        assertThat(aiRun.input().visibleToAi()).isEqualTo("引用 a.png 写作");
        // 指令轮 user.message：content=拍平文本，data.rawContent=原串（任务档案为唯一会话载体）
        var lines = task.agentLines("writer#" + m.id());
        assertThat(lines).isNotEmpty();
        var instruction = lines.stream()
                .filter(l -> "user.message".equals(l.event())).findFirst().orElseThrow();
        assertThat(instruction.payload().path("content").asString()).isEqualTo("引用 a.png 写作");
        assertThat(instruction.payload().path("data").path("rawContent").asString()).contains(token);
        assertThat(instruction.agentId()).isEqualTo("writer#" + m.id());
        // agent 观测：seed 0 轮、结果轮 > 0、usage 落档
        assertThat(aiRun.agent().name()).isEqualTo("writer");
        assertThat(aiRun.agent().modelConfigId()).isEqualTo("gpt5");
        assertThat(aiRun.agent().seedTurns()).isZero();
        assertThat(aiRun.agent().resultTurns()).isPositive();
        assertThat(aiRun.agent().usage().inputTokens()).isEqualTo(100L);
    }

    // ══════════════════════════ 会话继承（fork / inheritAgent） ══════════════════════════

    @Test
    void forkMaterializesUpstreamContextIntoOwnArchive() throws Exception {
        Definition saved = save(
                DefinitionValidatorTest.node("s", "start"),
                DefinitionValidatorTest.node("n1", "ai").agent("base")
                        .systemPrompt("你是基础 agent").input("准备基础上下文"),
                DefinitionValidatorTest.node("n2", "ai").agent("fork1")
                        .inheritAgent("base").input("做分叉任务"),
                DefinitionValidatorTest.edge("e1", "s", "n1"),
                DefinitionValidatorTest.edge("e2", "n1", "n2"));
        factory.script("base", key -> Fakes.Script.echo("基础结论"));
        factory.script("fork1", key -> Fakes.Script.echo("分叉结论"));

        InstanceMeta m = start(saved);
        awaitTerminal(m.id());
        assertThat(meta(m.id()).status()).isEqualTo(InstanceStatus.DONE);

        // 装配观测：fork 线 systemPrompt 随源线根；种子 = 物化的 base 会话（指令轮 + 回复）
        Fakes.FakeAgent forkAgent = factory.built.stream()
                .filter(a -> a.agentId().startsWith("fork1#")).findFirst().orElseThrow();
        assertThat(forkAgent.systemPrompt).isEqualTo("你是基础 agent");
        assertThat(forkAgent.seed).hasSize(2);
        assertThat(forkAgent.seed.get(0).getText()).isEqualTo("准备基础上下文");
        assertThat(forkAgent.seed.get(1).getText()).isEqualTo("基础结论");

        // 档案观测：fork 线 jsonl = 物化段（inherited 标记）在前、本线指令轮在后
        var lines = task.agentLines("fork1#" + m.id());
        var inheritedFirst = lines.stream()
                .filter(l -> l.payload().path("data").path("inherited").asBoolean())
                .toList();
        assertThat(inheritedFirst).hasSize(2); // 只物化一次（fork-once）
        assertThat(inheritedFirst.get(0).event()).isEqualTo("user.message");
        assertThat(inheritedFirst.get(0).payload().path("content").asString())
                .isEqualTo("准备基础上下文");
        assertThat(inheritedFirst.get(1).event()).isEqualTo("message");
        assertThat(inheritedFirst.get(1).payload().path("content").asString()).isEqualTo("基础结论");
        long firstInheritedIdx = lines.indexOf(inheritedFirst.get(1));
        int instructionIdx = -1;
        for (int i = 0; i < lines.size(); i++) {
            if ("user.message".equals(lines.get(i).event())
                    && !lines.get(i).payload().path("data").path("inherited").asBoolean()) {
                instructionIdx = i;
                break;
            }
        }
        assertThat(instructionIdx).isPositive().isGreaterThan((int) firstInheritedIdx);
        assertThat(lines.get(instructionIdx).payload().path("content").asString())
                .isEqualTo("做分叉任务");

        // runs 观测：AgentTrace.inheritedFrom 标注来源线
        RunRecord forkRun = runs(m.id()).stream().filter(r -> "n2".equals(r.nodeId()))
                .findFirst().orElseThrow();
        assertThat(forkRun.agent().inheritedFrom()).isEqualTo("base");
        assertThat(forkRun.agent().seedTurns()).isEqualTo(2);
        // 源线与普通线不受影响：base 无 inheritedFrom
        RunRecord baseRun = runs(m.id()).stream().filter(r -> "n1".equals(r.nodeId()))
                .findFirst().orElseThrow();
        assertThat(baseRun.agent().inheritedFrom()).isNull();
    }

    @Test
    void forkDoesNotRematerializeOnSecondRunOfSameLine() throws Exception {
        // fork-once：同实例内 fork 线第二次运行（自环回指触发，档案非空）→
        // 种子=自己档案，不再物化。第二轮后 n2 额度耗尽 → 实例 failed（无出边接住），
        // fork-once 观测不受终态影响。
        Definition saved = save(
                DefinitionValidatorTest.node("s", "start"),
                DefinitionValidatorTest.node("n1", "ai").agent("base")
                        .systemPrompt("你是基础 agent").input("准备基础上下文"),
                DefinitionValidatorTest.node("n2", "ai").agent("fork1")
                        .inheritAgent("base").input("做分叉任务").maxRuns(2),
                DefinitionValidatorTest.edge("e1", "s", "n1"),
                DefinitionValidatorTest.edge("e2", "n1", "n2"),
                DefinitionValidatorTest.edge("e3", "n2", "n2"));
        factory.script("base", key -> Fakes.Script.echo("基础结论"));
        factory.script("fork1", key -> Fakes.Script.echo("分叉结论"));
        InstanceMeta m = start(saved);
        awaitTerminal(m.id());

        long inheritedCount = task.emitted.stream()
                .filter(e -> e.agentId() != null && e.agentId().startsWith("fork1#"))
                .filter(e -> e.data() instanceof java.util.Map<?, ?> map
                        && Boolean.TRUE.equals(map.get("inherited")))
                .count();
        assertThat(inheritedCount).isEqualTo(2); // 只物化一次（fork-once）

        // 两次运行装配观测：第一次种子=物化的源线会话（2 条）；第二次种子=自己档案
        //（物化段 + 第一轮指令/回复 = 4 条，源线上下文仍在）
        List<Fakes.FakeAgent> forkBuilds = factory.built.stream()
                .filter(a -> a.agentId().startsWith("fork1#")).toList();
        assertThat(forkBuilds).hasSize(2);
        assertThat(forkBuilds.get(0).seed).hasSize(2);
        assertThat(forkBuilds.get(1).seed).hasSize(4);
        assertThat(forkBuilds.get(1).seed.get(1).getText()).isEqualTo("基础结论");
        assertThat(forkBuilds.get(1).seed.get(3).getText()).isEqualTo("分叉结论");
        // 第二次运行的 trace 不带 inheritedFrom（档案非空 → 不再 fork）
        List<RunRecord> forkRuns = runs(m.id()).stream()
                .filter(r -> "n2".equals(r.nodeId())).toList();
        assertThat(forkRuns).hasSize(2);
        assertThat(forkRuns.get(0).agent().inheritedFrom()).isEqualTo("base");
        assertThat(forkRuns.get(1).agent().inheritedFrom()).isNull();
    }

    @Test
    void forkWithEmptySourceDegradesToFreshSession() throws Exception {
        // 源线没跑过(分支未激活:入边条件永不满足)→ 物化零事件、空种子降级(等同全新会话),不抛。
        // base 节点必须真实存在于上游(校验要求),只是本次运行其入边条件不命中。
        Definition saved = save(
                DefinitionValidatorTest.node("s", "start"),
                DefinitionValidatorTest.node("n1", "ai").agent("base")
                        .systemPrompt("你是基础 agent").input("准备基础上下文"),
                DefinitionValidatorTest.node("n2", "ai").agent("fork1")
                        .inheritAgent("base").input("做分叉任务"),
                DefinitionValidatorTest.edge("e1", "s", "n1",
                        new ConditionDef("outputEquals", null, "NEVER", null)),
                DefinitionValidatorTest.edge("e2", "s", "n2"),
                DefinitionValidatorTest.edge("e3", "n1", "n2"));
        factory.script("fork1", key -> Fakes.Script.echo("分叉结论"));
        InstanceMeta m = start(saved);
        awaitTerminal(m.id());
        assertThat(meta(m.id()).status()).isEqualTo(InstanceStatus.DONE);

        Fakes.FakeAgent forkAgent = factory.built.stream()
                .filter(a -> a.agentId().startsWith("fork1#")).findFirst().orElseThrow();
        assertThat(forkAgent.seed).isEmpty();
        RunRecord forkRun = runs(m.id()).stream().filter(r -> "n2".equals(r.nodeId()))
                .findFirst().orElseThrow();
        assertThat(forkRun.agent().inheritedFrom()).isEqualTo("base"); // 配置在,种子空
    }

    @Test
    void aiNodeModelFallsBackToDefinitionAgentConfigId() throws Exception {
        // 模型取值链：节点未配置 → 定义级主 agent 配置（agentConfigId）→ 系统默认（null）
        Definition d = DefinitionValidatorTest.withAgentConfigId(DefinitionValidatorTest.def(
                DefinitionValidatorTest.node("s", "start"),
                DefinitionValidatorTest.node("ai1", "ai").agent("writer1").input("写一"),
                DefinitionValidatorTest.node("ai2", "ai").agent("writer2").modelConfigId("node-model").input("写二"),
                DefinitionValidatorTest.edge("e1", "s", "ai1"),
                DefinitionValidatorTest.edge("e2", "s", "ai2")), "main-model");
        Definition saved = store.saveDefinition("ws_run", d);
        factory.script("writer1", key -> Fakes.Script.echo("完成一"));
        factory.script("writer2", key -> Fakes.Script.echo("完成二"));
        InstanceMeta m = start(saved);
        awaitTerminal(m.id());
        assertThat(meta(m.id()).status()).isEqualTo(InstanceStatus.DONE);
        RunRecord r1 = runs(m.id()).stream().filter(r -> "ai1".equals(r.nodeId())).findFirst().orElseThrow();
        assertThat(r1.agent().modelConfigId()).isEqualTo("main-model");
        RunRecord r2 = runs(m.id()).stream().filter(r -> "ai2".equals(r.nodeId())).findFirst().orElseThrow();
        assertThat(r2.agent().modelConfigId()).isEqualTo("node-model");
    }

    @Test
    void aiNodeModelFollowsDefiningNodeReferencingResidueIgnored() throws Exception {
        // 会话线模型归属定义节点、一次定型全线延用：引用节点残留的 modelConfigId 不生效
        //（旧版「逐节点配模型」存量数据由运行时兜底忽略）；定义节点未配 → 落主 agent 配置。
        // 图：def 新建 writer 线（def-model）→ ref 延续同线但残留 stale-model。
        Definition d = DefinitionValidatorTest.withAgentConfigId(DefinitionValidatorTest.def(
                DefinitionValidatorTest.node("s", "start"),
                DefinitionValidatorTest.node("def", "ai").agent("writer").modelConfigId("def-model").input("定义"),
                DefinitionValidatorTest.node("ref", "ai").agent("writer").modelConfigId("stale-model").input("引用"),
                DefinitionValidatorTest.edge("e1", "s", "def"),
                DefinitionValidatorTest.edge("e2", "def", "ref")), "main-model");
        Definition saved = store.saveDefinition("ws_run", d);
        factory.script("writer", key -> Fakes.Script.echo("完成"));
        InstanceMeta m = start(saved);
        awaitTerminal(m.id());
        assertThat(meta(m.id()).status()).isEqualTo(InstanceStatus.DONE);
        RunRecord rRef = runs(m.id()).stream().filter(r -> "ref".equals(r.nodeId())).findFirst().orElseThrow();
        assertThat(rRef.agent().modelConfigId()).isEqualTo("def-model");

        // 反向：定义节点未配模型 → 引用节点（残留值）同样落主 agent 配置
        Definition d2 = DefinitionValidatorTest.withAgentConfigId(DefinitionValidatorTest.def(
                DefinitionValidatorTest.node("s", "start"),
                DefinitionValidatorTest.node("def", "ai").agent("writer").input("定义"),
                DefinitionValidatorTest.node("ref", "ai").agent("writer").modelConfigId("stale-model").input("引用"),
                DefinitionValidatorTest.edge("e1", "s", "def"),
                DefinitionValidatorTest.edge("e2", "def", "ref")), "main-model");
        Definition saved2 = store.saveDefinition("ws_run", d2);
        InstanceMeta m2 = start(saved2);
        awaitTerminal(m2.id());
        assertThat(meta(m2.id()).status()).isEqualTo(InstanceStatus.DONE);
        RunRecord rRef2 = runs(m2.id()).stream().filter(r -> "ref".equals(r.nodeId())).findFirst().orElseThrow();
        assertThat(rRef2.agent().modelConfigId()).isEqualTo("main-model");
    }

    // ══════════════════════════ 边数据传递（assigns / 边 input） ══════════════════════════

    @Test
    void edgeAssignsFeedDownstreamNodeInput() throws Exception {
        // 命令节点输出经边 assigns 写入运行时变量，下游 AI 节点 input 渲染消费；
        // node.output 事件 payload.vars 携带写入快照（rerun 重放依据）
        factory.script("consumer", key -> Fakes.Script.echo("消费完成"));
        Definition d = save(
                DefinitionValidatorTest.node("s", "start"),
                DefinitionValidatorTest.node("a", "command").command("echo prod-v1"),
                DefinitionValidatorTest.node("b", "ai").agent("consumer").input("收到产物:\n{{aResult}}"),
                DefinitionValidatorTest.edge("e1", "s", "a"),
                new EdgeDef("e2", "a", "b", null,
                        List.of(new EdgeDef.EdgeAssign("aResult", "output")), null));
        InstanceMeta m = start(d);
        awaitTerminal(m.id());
        assertThat(meta(m.id()).status())
                .as(eventNames(m.id()) + "/" + runs(m.id())).isEqualTo(InstanceStatus.DONE);

        RunRecord bRun = runs(m.id()).stream().filter(r -> "b".equals(r.nodeId()))
                .findFirst().orElseThrow();
        assertThat(bRun.input().rendered()).contains("prod-v1");
        // 事件快照：node.output 的 vars 留档（值=全量 conditionOutput）
        var ev = events(m.id()).stream().filter(e -> "node.output".equals(e.event())
                && "a".equals(e.payload().path("nodeId").asString())).findFirst().orElseThrow();
        assertThat(ev.payload().path("vars").path("aResult").asString(null)).contains("prod-v1");
    }

    @Test
    void edgeAssignsCarryFullOutputWithoutTruncation() throws Exception {
        // 变量值不设上限：超过历史 8KB 硬限的输出全量写入运行时变量——
        // 下游 {{var}} 渲染读到完整值；node.output payload.vars 快照同量留档（rerun 重放不丢），
        // 不再出现「…(截断)」静默篡改
        String big = "x".repeat(20_000) + "-tail";
        factory.script("producer", key -> Fakes.Script.echo(big));
        factory.script("consumer", key -> Fakes.Script.echo("消费完成"));
        Definition d = save(
                DefinitionValidatorTest.node("s", "start"),
                DefinitionValidatorTest.node("a", "ai").agent("producer").input("产出"),
                DefinitionValidatorTest.node("b", "ai").agent("consumer").input("收到产物:\n{{aResult}}"),
                DefinitionValidatorTest.edge("e1", "s", "a"),
                new EdgeDef("e2", "a", "b", null,
                        List.of(new EdgeDef.EdgeAssign("aResult", "output")), null));
        InstanceMeta m = start(d);
        awaitTerminal(m.id());
        assertThat(meta(m.id()).status())
                .as(eventNames(m.id()) + "/" + runs(m.id())).isEqualTo(InstanceStatus.DONE);

        // 下游渲染输入=完整输出（含尾部内容，长度原样）
        RunRecord bRun = runs(m.id()).stream().filter(r -> "b".equals(r.nodeId()))
                .findFirst().orElseThrow();
        assertThat(bRun.input().rendered()).isEqualTo("收到产物:\n" + big);

        // 事件快照同样全量（无截断后缀）
        var ev = events(m.id()).stream().filter(e -> "node.output".equals(e.event())
                && "a".equals(e.payload().path("nodeId").asString())).findFirst().orElseThrow();
        assertThat(ev.payload().path("vars").path("aResult").asString(null)).isEqualTo(big);
    }

    @Test
    void validationRetryLoopCarriesReportAndConverges() throws Exception {
        // 校验-回指重试环（本特性的旗舰场景）：a 产出→b 校验→FAIL 沿回指边回传报告
        // （assigns 写 bReport + 边 input 模板注入修复指令）→a 修复→PASS→c 收尾
        AtomicInteger aRound = new AtomicInteger();
        factory.script("worker", key -> Fakes.Script.echo(aRound.getAndIncrement() == 0 ? "draft" : "final"));
        AtomicInteger bRound = new AtomicInteger();
        factory.script("reviewer", key -> Fakes.Script.echo(bRound.getAndIncrement() == 0 ? "FAIL: 问题A" : "PASS"));
        factory.script("finisher", key -> Fakes.Script.echo("归档完成"));
        Definition d = save(
                DefinitionValidatorTest.node("s", "start"),
                DefinitionValidatorTest.node("a", "ai").agent("worker").maxRuns(3).input("{{input}}"),
                DefinitionValidatorTest.node("b", "ai").agent("reviewer").maxRuns(3).input("产物:\n{{aResult}}"),
                DefinitionValidatorTest.node("c", "ai").agent("finisher").input("最终产物:\n{{aResult}}\n结论:\n{{bReport}}"),
                new EdgeDef("e0", "s", "a", null, null,
                        new EdgeDef.EdgeInput(null, "任务:\n请产出完整产物")),
                new EdgeDef("e1", "a", "b", null,
                        List.of(new EdgeDef.EdgeAssign("aResult", "output")),
                        new EdgeDef.EdgeInput(null, "产物:\n{{aResult}}\n请校验")),
                new EdgeDef("e2", "b", "a",
                        new ConditionDef(ConditionDef.OUTPUT_NOT_CONTAINS, null, "PASS", null),
                        List.of(new EdgeDef.EdgeAssign("bReport", "output")),
                        new EdgeDef.EdgeInput(null, "校验报告:\n{{bReport}}\n请逐条修复,完整重写产物")),
                new EdgeDef("e3", "b", "c",
                        new ConditionDef(ConditionDef.OUTPUT_CONTAINS, null, "PASS", null),
                        List.of(new EdgeDef.EdgeAssign("bReport", "output")), null));
        InstanceMeta m = start(d);
        awaitTerminal(m.id());
        assertThat(meta(m.id()).status())
                .as(eventNames(m.id()) + "/" + runs(m.id())).isEqualTo(InstanceStatus.DONE);

        // 环两轮：a/b 各跑 2 次（每轮各消耗一份 maxRuns 预算）；c 一轮收尾
        assertThat(meta(m.id()).nodeStates().get("a").runCount()).isEqualTo(2);
        assertThat(meta(m.id()).nodeStates().get("b").runCount()).isEqualTo(2);
        assertThat(meta(m.id()).nodeStates().get("c").status()).isEqualTo("done");

        // a 首轮=e0 模板（任务指令）；第二轮=e2 模板（报告+修复指令）——路径即指令
        List<RunRecord> aRuns = runs(m.id()).stream().filter(r -> "a".equals(r.nodeId())).toList();
        assertThat(aRuns).hasSize(2);
        assertThat(aRuns.get(0).input().rendered()).isEqualTo("任务:\n请产出完整产物");
        assertThat(aRuns.get(1).input().rendered()).contains("FAIL: 问题A").contains("请逐条修复");
        // b 两轮输入均含 a 的产物（assigns 正向传递；第二轮是修复后的 final）
        List<RunRecord> bRuns = runs(m.id()).stream().filter(r -> "b".equals(r.nodeId())).toList();
        assertThat(bRuns).hasSize(2);
        assertThat(bRuns.get(0).input().rendered()).contains("draft");
        assertThat(bRuns.get(1).input().rendered()).contains("final");
        // c 输入跨两跳引用：最终产物 + PASS 结论
        RunRecord cRun = runs(m.id()).stream().filter(r -> "c".equals(r.nodeId()))
                .findFirst().orElseThrow();
        assertThat(cRun.input().rendered()).contains("final").contains("PASS");
    }

    @Test
    void edgeInputDefaultVarFeedsCommandNode() throws Exception {
        // 边 input 缺省变量名 input：模板渲染写入后，命令节点 command 的 {{input}}
        // 槽位消费（命令与 AI 节点同机制——变量是唯一数据通道）
        Definition base = DefinitionValidatorTest.def(
                DefinitionValidatorTest.node("s", "start"),
                DefinitionValidatorTest.node("cmd", "command").command("echo got:{{input}}"),
                new EdgeDef("e1", "s", "cmd", null, null,
                        new EdgeDef.EdgeInput(null, "材料:{{material}}")));
        Definition withVars = DefinitionValidatorTest.withVariables(base,
                new VariableDef("material", null, true, null, null));
        Definition saved = store.saveDefinition("ws_run", withVars);

        InstanceMeta m = start(saved, Map.of("material", "铜矿"));
        awaitTerminal(m.id());
        assertThat(meta(m.id()).status()).isEqualTo(InstanceStatus.DONE);
        RunRecord cmdRun = runs(m.id()).stream().filter(r -> "cmd".equals(r.nodeId()))
                .findFirst().orElseThrow();
        assertThat(cmdRun.input().rendered()).isEqualTo("echo got:材料:铜矿");
        assertThat(cmdRun.output().stdout()).contains("got:材料:铜矿");
    }

    @Test
    void runtimeVarsAreReplayedOnRerun() throws Exception {
        // rerun：done 节点不重跑、其 assigns 不会再触发——运行时变量从 events.jsonl 的
        // node.output payload.vars 重放恢复，失败节点重跑时输入渲染不丢值
        AtomicInteger rounds = new AtomicInteger();
        factory.script("failer", key -> rounds.incrementAndGet() == 1
                ? Fakes.Script.failing(new IllegalStateException("第一轮炸"))
                : Fakes.Script.echo("修复完成"));
        Definition d = save(
                DefinitionValidatorTest.node("s", "start"),
                DefinitionValidatorTest.node("a", "command").command("echo hello"),
                DefinitionValidatorTest.node("b", "ai").agent("failer").input("材料:{{v}}"),
                DefinitionValidatorTest.edge("e1", "s", "a"),
                new EdgeDef("e2", "a", "b", null,
                        List.of(new EdgeDef.EdgeAssign("v", "output")), null));
        InstanceMeta m = start(d);
        awaitTerminal(m.id());
        assertThat(meta(m.id()).status()).as("事件=" + eventNames(m.id()))
                .isEqualTo(InstanceStatus.FAILED);

        engine.rerun(m.id(), "b", null, task);
        awaitTerminal(m.id());
        assertThat(meta(m.id()).status())
                .as(eventNames(m.id()) + "/" + runs(m.id())).isEqualTo(InstanceStatus.DONE);

        List<RunRecord> bRuns = runs(m.id()).stream().filter(r -> "b".equals(r.nodeId())).toList();
        assertThat(bRuns).hasSize(2);
        // 重放生效：第二轮（重开）输入仍渲染出 v=hello——a 未重跑，值只能来自事件重放
        // （命令 echo 输出带尾随换行，值按 conditionOutput 原样入变量）
        assertThat(bRuns.get(1).input().rendered()).contains("材料:hello");
        assertThat(runs(m.id()).stream().filter(r -> "a".equals(r.nodeId()))).hasSize(1);
    }

    // ══════════════════════════ 八种条件路由 ══════════════════════════

    @Test
    void conditionRoutingAllEightTypes() throws Exception {
        // 每条分支：start → cmd(特定产出) →(条件) sink；sink 起跑与否即路由结果
        Definition ok = route("cmd-ok", "echo hello", "sink-ok");
        Definition bad = route("cmd-bad", "exit 3", "sink-bad");

        // onSuccess / onError / exitCode
        assertActivated(routeCond("cmd-ok", "echo hello", new ConditionDef("onSuccess", null, null, null), "sink"), "sink");
        assertNotActivated(routeCond("cmd-ok", "echo hello", new ConditionDef("onError", null, null, null), "sink"), "sink");
        assertActivated(routeCond("cmd-bad", "exit 3", new ConditionDef("onError", null, null, null), "sink"), "sink");
        assertActivated(routeCond("cmd-bad", "exit 3", new ConditionDef("exitCode", 3L, null, null), "sink"), "sink");
        // BUG-01 语义：失败节点(exit 3)无出边接住(exitCode=0 不匹配) → 实例 failed,不得静默收束 done
        assertFailed(routeCond("cmd-bad", "exit 3", new ConditionDef("exitCode", 0L, null, null), "sink"), "sink");
        // 文本条件
        assertActivated(routeCond("cmd-ok", "echo hello", new ConditionDef("outputContains", null, "hello", null), "sink"), "sink");
        assertNotActivated(routeCond("cmd-ok", "echo hello", new ConditionDef("outputContains", null, "zzz", null), "sink"), "sink");
        assertActivated(routeCond("cmd-ok", "echo hello", new ConditionDef("outputNotContains", null, "zzz", null), "sink"), "sink");
        assertNotActivated(routeCond("cmd-ok", "echo hello", new ConditionDef("outputNotContains", null, "hello", null), "sink"), "sink");
        // outputEquals：真执行 echo 输出带尾随换行/空白——trim 后精确相等才激活
        assertActivated(routeCond("cmd-ok", "echo hello", new ConditionDef("outputEquals", null, "hello", null), "sink"), "sink");
        assertActivated(routeCond("cmd-ok", "echo hello", new ConditionDef("outputEquals", null, " hello ", null), "sink"), "sink");
        assertNotActivated(routeCond("cmd-ok", "echo hello", new ConditionDef("outputEquals", null, "hello world", null), "sink"), "sink");
        assertActivated(routeCond("cmd-ok", "echo hello",
                new ConditionDef("outputMatches", null, null, "(?s).*hello.*"), "sink"), "sink");
        assertNotActivated(routeCond("cmd-ok", "echo hello",
                new ConditionDef("outputMatches", null, null, "(?s)^bye.*"), "sink"), "sink");
        // 未用实例仅防编译告警
        assertThat(ok).isNotNull();
        assertThat(bad).isNotNull();
    }

    private Definition route(String cmdId, String cmd, String sinkId) {
        return routeCond(cmdId, cmd, null, sinkId);
    }

    private Definition routeCond(String cmdId, String cmd, ConditionDef cond, String sinkId) {
        return store.saveDefinition("ws_run", DefinitionValidatorTest.def(
                DefinitionValidatorTest.node("s", "start"),
                DefinitionValidatorTest.node(cmdId, "command").command(cmd).maxRuns(10),
                DefinitionValidatorTest.node(sinkId, "ai").agent(sinkId).maxRuns(10),
                DefinitionValidatorTest.edge("e1", "s", cmdId),
                DefinitionValidatorTest.edge("e2", cmdId, sinkId, cond)));
    }

    private void assertActivated(Definition d, String sinkId) throws InterruptedException {
        InstanceMeta m = start(d);
        awaitTerminal(m.id());
        assertThat(meta(m.id()).status()).as("事件=" + eventNames(m.id())).isEqualTo(InstanceStatus.DONE);
        assertThat(startedNodes(m.id())).contains(sinkId);
    }

    private void assertNotActivated(Definition d, String sinkId) throws InterruptedException {
        InstanceMeta m = start(d);
        awaitTerminal(m.id());
        // 无匹配收束：实例照常 done，sink 不跑（不报错）
        assertThat(meta(m.id()).status()).isEqualTo(InstanceStatus.DONE);
        assertThat(startedNodes(m.id())).doesNotContain(sinkId);
    }

    private void assertFailed(Definition d, String sinkId) throws InterruptedException {
        InstanceMeta m = start(d);
        awaitTerminal(m.id());
        // 失败节点无出边接住：实例 failed（BUG-01：旧实现静默收束为 done 假成功）
        assertThat(meta(m.id()).status()).isEqualTo(InstanceStatus.FAILED);
        assertThat(startedNodes(m.id())).doesNotContain(sinkId);
    }

    private List<String> startedNodes(String instanceId) {
        return events(instanceId).stream()
                .filter(e -> "node.started".equals(e.event()))
                .map(e -> e.payload().path("nodeId").asString())
                .toList();
    }

    @Test
    void multiActivationFansOutAndDeadEndConverges() throws Exception {
        // 一个源节点两条满足条件的出边 → 双扇出
        Definition fanout = store.saveDefinition("ws_run", DefinitionValidatorTest.def(
                DefinitionValidatorTest.node("s", "start"),
                DefinitionValidatorTest.node("c", "command").command("echo hello").maxRuns(10),
                DefinitionValidatorTest.node("t1", "ai").agent("t1").maxRuns(10),
                DefinitionValidatorTest.node("t2", "ai").agent("t2").maxRuns(10),
                DefinitionValidatorTest.node("t3", "ai").agent("t3").maxRuns(10),
                DefinitionValidatorTest.edge("e1", "s", "c"),
                DefinitionValidatorTest.edge("e2", "c", "t1", new ConditionDef("onSuccess", null, null, null)),
                DefinitionValidatorTest.edge("e3", "c", "t2", new ConditionDef("outputContains", null, "hello", null)),
                DefinitionValidatorTest.edge("e4", "c", "t3", new ConditionDef("outputContains", null, "zzz", null))));
        InstanceMeta m = start(fanout);
        awaitTerminal(m.id());
        assertThat(meta(m.id()).status()).isEqualTo(InstanceStatus.DONE);
        assertThat(startedNodes(m.id())).contains("t1", "t2").doesNotContain("t3");
        // node.output 事件的 activatedEdges 记录两条
        var outputEv = events(m.id()).stream().filter(e -> "node.output".equals(e.event())
                && "c".equals(e.payload().path("nodeId").asString())).findFirst().orElseThrow();
        assertThat(outputEv.payload().path("activatedEdges").size()).isEqualTo(2);
        assertThat(outputEv.payload().path("outputPreview").asString()).contains("hello");
    }

    // ══════════════════════════ 禁用节点（enabled=false） ══════════════════════════

    @Test
    void disabledNodeIsSkippedAndDownstreamStillRuns() throws Exception {
        // a 禁用:调度到即跳过(node.skipped 留痕带原因)不执行,出边照常激活贯通下游;
        // 输出缺失由保存期/禁用动作校验拦截,运行时不再校验
        Definition d = save(
                DefinitionValidatorTest.node("n0", "start"),
                DefinitionValidatorTest.node("a", "command").command("echo from-a").enabled(false),
                DefinitionValidatorTest.node("b", "command").command("echo from-b"),
                DefinitionValidatorTest.edge("e1", "n0", "a"),
                DefinitionValidatorTest.edge("e2", "a", "b"));
        InstanceMeta m = start(d);
        awaitTerminal(m.id());
        assertThat(meta(m.id()).status()).as("事件=" + eventNames(m.id())).isEqualTo(InstanceStatus.DONE);
        // a 未执行(无 started/output/runs 记录),b 正常执行
        assertThat(startedNodes(m.id())).doesNotContain("a").contains("b");
        assertThat(runs(m.id())).noneMatch(rec -> "a".equals(rec.nodeId()));
        assertThat(runs(m.id())).anyMatch(rec -> "b".equals(rec.nodeId()));
        // node.skipped 事件留痕:nodeId=a + 原因 message
        var skipped = events(m.id()).stream().filter(e -> "node.skipped".equals(e.event())
                && "a".equals(e.payload().path("nodeId").asString())).findFirst().orElseThrow();
        assertThat(skipped.payload().path("message").asString()).contains("已禁用");
        // 终态投影:skipped 落 nodeStates(done/skipped 保持,不重跑口径一致)
        assertThat(meta(m.id()).nodeStates().get("a").status()).isEqualTo("skipped");
        assertThat(meta(m.id()).nodeStates().get("b").status()).isEqualTo("done");
    }

    @Test
    void rerunRejectsDisabledTargetNode() throws Exception {
        // 失败实例(fail-fast)后续跑禁用节点 → BadParamsException(提示先启用)
        Definition d = save(
                DefinitionValidatorTest.node("n0", "start"),
                DefinitionValidatorTest.node("bad", "command").command("exit 3"),
                DefinitionValidatorTest.node("off", "command").command("echo off").enabled(false),
                DefinitionValidatorTest.edge("e1", "n0", "bad"),
                DefinitionValidatorTest.edge("e2", "n0", "off"));
        InstanceMeta m = start(d);
        awaitTerminal(m.id());
        assertThat(meta(m.id()).status()).isEqualTo(InstanceStatus.FAILED);
        assertThatThrownBy(() -> engine.rerun(m.id(), "off", null, task))
                .isInstanceOf(BadParamsException.class)
                .hasMessageContaining("已禁用");
    }

    @Test
    void startRejectsDisabledStartNodeSnapshot() throws Exception {
        // 兜底守卫:快照含禁用 start(保存期校验已拦,防手改文件/历史数据)→ 拒绝启动
        Definition base = DefinitionValidatorTest.def(
                DefinitionValidatorTest.node("n0", "start").enabled(false),
                DefinitionValidatorTest.node("a", "command").command("echo a"),
                DefinitionValidatorTest.edge("e1", "n0", "a"));
        // 桩定义的工作区是 w_test(不在注册表)——换到 ws_run,让断言命中 start 禁用守卫
        Definition inWs = new Definition(base.schemaVersion(), "wf_off_start", base.name(),
                base.description(), "ws_run", base.createdAt(), base.updatedAt(),
                base.variables(), base.agentConfigId(), base.onError(), base.supervisor(),
                base.nodes(), base.edges());
        InstanceMeta meta = store.createInstance(inWs, Map.of(), "task_x");
        assertThatThrownBy(() -> engine.start(meta))
                .isInstanceOf(BadParamsException.class)
                .hasMessageContaining("start 节点已禁用");
    }

    @Test
    void disabledNodeActivatesOnlyEnabledOutEdge() throws Exception {
        // 禁用节点 a 两条出边(e2 启用→b1、e3 禁用→b2):跳过贯通只走启用出边——
        // b1 执行、b2 不可达(pending 死分支,不阻塞收束)
        Definition d = save(
                DefinitionValidatorTest.node("n0", "start"),
                DefinitionValidatorTest.node("a", "command").command("echo from-a").enabled(false),
                DefinitionValidatorTest.node("b1", "command").command("echo from-b1"),
                DefinitionValidatorTest.node("b2", "command").command("echo from-b2"),
                DefinitionValidatorTest.edge("e1", "n0", "a"),
                DefinitionValidatorTest.edge("e2", "a", "b1"),
                new EdgeDef("e3", "a", "b2", null, null, null, Boolean.FALSE));
        InstanceMeta m = start(d);
        awaitTerminal(m.id());
        assertThat(meta(m.id()).status()).as("事件=" + eventNames(m.id())).isEqualTo(InstanceStatus.DONE);
        assertThat(startedNodes(m.id())).doesNotContain("a").contains("b1").doesNotContain("b2");
        // node.skipped 事件留痕(文案带「贯通出边激活」)
        var skipped = events(m.id()).stream().filter(e -> "node.skipped".equals(e.event())
                && "a".equals(e.payload().path("nodeId").asString())).findFirst().orElseThrow();
        assertThat(skipped.payload().path("message").asString()).contains("已禁用");
        // 终态投影:b1 done、a skipped、b2 dormant(未激活死分支——不计告警)
        assertThat(meta(m.id()).nodeStates().get("b1").status()).isEqualTo("done");
        assertThat(meta(m.id()).nodeStates().get("a").status()).isEqualTo("skipped");
        assertThat(meta(m.id()).nodeStates().get("b2").status()).isEqualTo("dormant");
    }

    @Test
    void disabledOutEdgeNeverActivatesEvenForEnabledNode() throws Exception {
        // 启用节点 c 完成时:禁用出边(e3→b2)不参与条件求值,只有启用出边(e2→b1)激活
        Definition d = save(
                DefinitionValidatorTest.node("n0", "start"),
                DefinitionValidatorTest.node("c", "command").command("echo hello").maxRuns(3),
                DefinitionValidatorTest.node("b1", "command").command("echo from-b1").maxRuns(3),
                DefinitionValidatorTest.node("b2", "command").command("echo from-b2").maxRuns(3),
                DefinitionValidatorTest.edge("e1", "n0", "c"),
                DefinitionValidatorTest.edge("e2", "c", "b1"),
                new EdgeDef("e3", "c", "b2", null, null, null, Boolean.FALSE));
        InstanceMeta m = start(d);
        awaitTerminal(m.id());
        assertThat(meta(m.id()).status()).isEqualTo(InstanceStatus.DONE);
        assertThat(startedNodes(m.id())).contains("b1").doesNotContain("b2");
        // c 的 node.output 事件:activatedEdges 只含 e2
        var outputEv = events(m.id()).stream().filter(e -> "node.output".equals(e.event())
                && "c".equals(e.payload().path("nodeId").asString())).findFirst().orElseThrow();
        assertThat(outputEv.payload().path("activatedEdges").size()).isEqualTo(1);
        assertThat(outputEv.payload().path("activatedEdges").get(0).asString()).isEqualTo("e2");
    }

    @Test
    void disabledInboundEdgeDoesNotBlockJoinAllBarrier() throws Exception {
        // joinMode=all 节点 j 两条入边:e2 启用(c→j)、e3 禁用(x→j)——禁用边从运行图
        // 摘除,等齐集合只含 e2:c 完成即等齐触发,实例正常收束(不等永不激活的 e3)
        Definition d = save(
                DefinitionValidatorTest.node("n0", "start"),
                DefinitionValidatorTest.node("c", "command").command("echo from-c").maxRuns(3),
                DefinitionValidatorTest.node("x", "command").command("echo from-x").maxRuns(3),
                DefinitionValidatorTest.node("j", "command").command("echo from-j").joinMode("all").maxRuns(3),
                DefinitionValidatorTest.edge("e1", "n0", "c"),
                DefinitionValidatorTest.edge("e2", "c", "j"),
                new EdgeDef("e3", "x", "j", null, null, null, Boolean.FALSE));
        InstanceMeta m = start(d);
        awaitTerminal(m.id());
        assertThat(meta(m.id()).status()).as("事件=" + eventNames(m.id())).isEqualTo(InstanceStatus.DONE);
        assertThat(startedNodes(m.id())).contains("c", "j").doesNotContain("x");
        assertThat(meta(m.id()).nodeStates().get("j").status()).isEqualTo("done");
    }

    // ══════════════════════════ 同 agent 互斥 / 并行 ══════════════════════════

    @Test
    void sameAgentNodesSerializeAndLaterRunSeesUpstreamConversation() throws Exception {
        AtomicInteger seq = new AtomicInteger();
        factory.script("writer", key -> Fakes.Script.delayed("产出" + seq.incrementAndGet(), 150));
        Definition d = save(
                DefinitionValidatorTest.node("s", "start"),
                DefinitionValidatorTest.node("a", "ai").agent("writer").input("任务A").maxRuns(10),
                DefinitionValidatorTest.node("b", "ai").agent("writer").input("任务B").maxRuns(10),
                DefinitionValidatorTest.edge("e1", "s", "a"),
                DefinitionValidatorTest.edge("e2", "s", "b"));
        InstanceMeta m = start(d);
        awaitTerminal(m.id());
        assertThat(meta(m.id()).status()).as("事件=" + eventNames(m.id())).isEqualTo(InstanceStatus.DONE);

        List<Fakes.FakeAgent> writers = factory.built.stream()
                .filter(a -> a.agentId().startsWith("writer#")).toList();
        assertThat(writers).hasSize(2);
        // 互斥：两次 run 的时间区间不重叠（fair 锁排队）
        Fakes.FakeAgent first = writers.get(0).runStartedAt <= writers.get(1).runStartedAt
                ? writers.get(0) : writers.get(1);
        Fakes.FakeAgent second = first == writers.get(0) ? writers.get(1) : writers.get(0);
        boolean overlap = first.runStartedAt < second.runEndedAt
                && second.runStartedAt < first.runEndedAt;
        assertThat(overlap).as("同 agent 两次 run 必须串行").isFalse();
        // 后跑者读到上游完整事件流（种子含先跑者的指令轮 + 回复轮——从任务档案重建）
        assertThat(second.seed).hasSize(2);
        assertThat(second.seed.get(0)).isInstanceOf(org.springframework.ai.chat.messages.UserMessage.class);
        assertThat(second.seed.get(1).getText()).isEqualTo(first.lastText);
        // 任务档案：两轮 user.message/message(+usage) 交替、无交错（行数即完整性证据）
        var lines = task.agentLines("writer#" + m.id());
        assertThat(lines).hasSize(6);
        assertThat(lines.stream().map(l -> l.event()).toList())
                .containsExactly("user.message", "message", "usage",
                        "user.message", "message", "usage");
        Path writerFile = task.taskDir.resolve("writer#" + m.id() + ".jsonl");
        assertThat(Files.readAllLines(writerFile)).hasSize(6);
        // 实例目录不再产生 agents/ 写入（会话单写任务域）
        assertThat(instanceAgentsDir(m.id())).doesNotExist();
    }

    @Test
    void differentAgentsRunInParallel() throws Exception {
        factory.script("a1", key -> Fakes.Script.delayed("a1-out", 400));
        factory.script("a2", key -> Fakes.Script.delayed("a2-out", 400));
        Definition d = save(
                DefinitionValidatorTest.node("s", "start"),
                DefinitionValidatorTest.node("n1", "ai").agent("a1").maxRuns(10),
                DefinitionValidatorTest.node("n2", "ai").agent("a2").maxRuns(10),
                DefinitionValidatorTest.edge("e1", "s", "n1"),
                DefinitionValidatorTest.edge("e2", "s", "n2"));
        InstanceMeta m = start(d);
        awaitTerminal(m.id());
        assertThat(meta(m.id()).status()).isEqualTo(InstanceStatus.DONE);

        Fakes.FakeAgent x = agent("a1#");
        Fakes.FakeAgent y = agent("a2#");
        boolean overlap = x.runStartedAt < y.runEndedAt && y.runStartedAt < x.runEndedAt;
        assertThat(overlap).as("不同 agent 应真并行").isTrue();
        // 各自会话线隔离（任务档案按 agentId 分文件）
        assertThat(task.agentLines("a1#" + m.id())).isNotEmpty();
        assertThat(task.agentLines("a2#" + m.id())).isNotEmpty();
    }

    private Fakes.FakeAgent agent(String prefix) {
        return factory.built.stream().filter(a -> a.agentId().startsWith(prefix))
                .reduce((a, b) -> b).orElseThrow();
    }

    // ══════════════════════════ 循环上限 ══════════════════════════

    @Test
    void loopMaxRunsTriggersErrorPolicy() throws Exception {
        Definition d = saveOnError(OnError.FAIL,
                DefinitionValidatorTest.node("s", "start"),
                DefinitionValidatorTest.node("a", "ai").agent("looperA").maxRuns(2),
                DefinitionValidatorTest.node("b", "ai").agent("looperB").maxRuns(10),
                DefinitionValidatorTest.edge("e1", "s", "a"),
                DefinitionValidatorTest.edge("e2", "a", "b"),
                DefinitionValidatorTest.edge("e3", "b", "a"));
        InstanceMeta m = start(d);
        awaitTerminal(m.id());
        assertThat(meta(m.id()).status()).isEqualTo(InstanceStatus.FAILED);
        assertThat(meta(m.id()).error().message()).contains("最大运行次数");
        assertThat(meta(m.id()).error().nodeId()).isEqualTo("a");
        assertThat(eventNames(m.id())).contains("node.error", "wf.status");
        assertThat(meta(m.id()).nodeStates().get("a").runCount()).isEqualTo(2);
        assertThat(runs(m.id()).stream().filter(r -> "a".equals(r.nodeId()))).hasSize(2);
    }

    @Test
    void nodeEventsCarryRunCountAndMaxRunsWatermarks() throws Exception {
        // A3 可观测性：命令节点回指自环跑 2 次（maxRuns=2，第 3 次调度被拒）——
        // 两条 node.started/node.output 事件各带水位：runCount 含本次（1、2，
        // 执行即消耗口径），maxRuns=定义值；started 与 output 同值（同一次运行的收口）。
        // 缺省 maxRuns 节点（s）的事件 maxRuns=1。
        Definition d = saveOnError(OnError.FAIL,
                DefinitionValidatorTest.node("s", "start"),
                DefinitionValidatorTest.node("c", "command").command("echo tick").maxRuns(2),
                DefinitionValidatorTest.edge("e1", "s", "c"),
                DefinitionValidatorTest.edge("e2", "c", "c"));
        InstanceMeta m = start(d);
        awaitTerminal(m.id());
        assertThat(meta(m.id()).status()).isEqualTo(InstanceStatus.FAILED);
        // 第 3 次调度被拒（已消耗 2 次）——实例失败、节点 runCount 终值 2
        assertThat(meta(m.id()).error().nodeId()).isEqualTo("c");
        assertThat(meta(m.id()).error().message()).contains("最大运行次数");
        assertThat(meta(m.id()).nodeStates().get("c").runCount()).isEqualTo(2);

        List<EventLine> starts = events(m.id()).stream()
                .filter(e -> "node.started".equals(e.event())
                        && "c".equals(e.payload().path("nodeId").asString())).toList();
        List<EventLine> outputs = events(m.id()).stream()
                .filter(e -> "node.output".equals(e.event())
                        && "c".equals(e.payload().path("nodeId").asString())).toList();
        assertThat(starts).hasSize(2);
        assertThat(outputs).hasSize(2);
        for (int i = 0; i < 2; i++) {
            assertThat(starts.get(i).payload().path("runCount").asInt()).isEqualTo(i + 1);
            assertThat(starts.get(i).payload().path("maxRuns").asInt()).isEqualTo(2);
            assertThat(outputs.get(i).payload().path("runCount").asInt()).isEqualTo(i + 1);
            assertThat(outputs.get(i).payload().path("maxRuns").asInt()).isEqualTo(2);
            // started 与 output 同值（同一运行的收口——seq 顺序即运行顺序）
            assertThat(outputs.get(i).payload().path("runCount").asInt())
                    .isEqualTo(starts.get(i).payload().path("runCount").asInt());
        }
        // maxRuns 缺省（未配置）：s 节点事件 maxRuns=1、runCount=1
        EventLine sStart = events(m.id()).stream()
                .filter(e -> "node.started".equals(e.event())
                        && "s".equals(e.payload().path("nodeId").asString()))
                .findFirst().orElseThrow();
        assertThat(sStart.payload().path("runCount").asInt()).isEqualTo(1);
        assertThat(sStart.payload().path("maxRuns").asInt()).isEqualTo(1);
    }

    // ══════════════════════════ 错误策略三态 ══════════════════════════

    @Test
    void errorPolicyFailFailsInstance() throws Exception {
        factory.script("writer", key -> Fakes.Script.failing(
                new IllegalStateException("模型调用失败")));
        Definition d = saveOnError(OnError.FAIL,
                DefinitionValidatorTest.node("s", "start"),
                DefinitionValidatorTest.node("n", "ai").agent("writer"),
                DefinitionValidatorTest.edge("e1", "s", "n"));
        InstanceMeta m = start(d);
        awaitTerminal(m.id());
        assertThat(meta(m.id()).status()).isEqualTo(InstanceStatus.FAILED);
        assertThat(meta(m.id()).error().message()).contains("模型调用失败");
        // runs 留档 error + node.error 事件
        RunRecord rec = runs(m.id()).stream().filter(r -> "n".equals(r.nodeId()))
                .findFirst().orElseThrow();
        assertThat(rec.error().message()).contains("模型调用失败");
        assertThat(eventNames(m.id())).contains("node.error");
        // 指令轮已落任务档案（会话线自包含），无 message 事件
        assertThat(task.agentLines("writer#" + m.id()))
                .extracting(l -> l.event()).containsExactly("user.message");
    }

    @Test
    void errorPolicyAskUserParksAndDecideWakes() throws Exception {
        AtomicInteger calls = new AtomicInteger();
        factory.script("writer", key -> calls.incrementAndGet() == 1
                ? Fakes.Script.failing(new RuntimeException("第一次失败"))
                : Fakes.Script.echo("重试成功"));
        Definition d = saveOnError(OnError.ASK_USER,
                DefinitionValidatorTest.node("s", "start"),
                DefinitionValidatorTest.node("n", "ai").agent("writer").maxRuns(10),
                DefinitionValidatorTest.node("t", "ai").agent("tail").maxRuns(10),
                DefinitionValidatorTest.edge("e1", "s", "n"),
                DefinitionValidatorTest.edge("e2", "n", "t"));
        InstanceMeta m = start(d);
        awaitStatus(m.id(), InstanceStatus.WAITING_USER);

        InstanceMeta parked = meta(m.id());
        assertThat(parked.pendingDecision()).isNotNull();
        assertThat(parked.pendingDecision().nodeId()).isEqualTo("n");
        assertThat(parked.pendingDecision().options())
                .containsExactly("retry", "skip", "fail", "retryWithInput");
        assertThat(eventNames(m.id())).contains("wf.askUser");

        // 决策不匹配被拒
        int wrongRunNo = parked.pendingDecision().runNo() + 100;
        assertThatThrownBy(() -> engine.decide(m.id(), wrongRunNo, "retry", null))
                .isInstanceOf(BadParamsException.class);
        assertThatThrownBy(() -> engine.decide(m.id(), parked.pendingDecision().runNo(), "自创", null))
                .isInstanceOf(BadParamsException.class);
        // kind 互斥：answer 不能用于错误决策挂起（错误挂起的 wf.askUser 事件无 kind）
        assertThatThrownBy(() -> engine.decide(m.id(), parked.pendingDecision().runNo(), "answer", "继续"))
                .isInstanceOf(BadParamsException.class);

        engine.decide(m.id(), parked.pendingDecision().runNo(), "retry", null);
        awaitTerminal(m.id());
        assertThat(meta(m.id()).status()).isEqualTo(InstanceStatus.DONE);
        assertThat(meta(m.id()).pendingDecision()).isNull();
        assertThat(runs(m.id()).stream().filter(r -> "n".equals(r.nodeId()))).hasSize(2);
        assertThat(startedNodes(m.id())).contains("t");
        assertThat(eventNames(m.id())).filteredOn("wf.status"::equals).hasSizeGreaterThanOrEqualTo(3);
    }

    @Test
    void onErrorSupervisorBehavesAsFailFast() throws Exception {
        // fail-fast（§7.20）：独立督导已删除，SUPERVISOR（含缺省）语义=FAIL——
        // 不起 supervisor 会话线、无 supervisor.decision 事件，实例直接 failed
        factory.script("writer", key -> Fakes.Script.failing(new RuntimeException("命令性失败")));
        Definition d = saveOnError(OnError.SUPERVISOR,
                DefinitionValidatorTest.node("s", "start"),
                DefinitionValidatorTest.node("n", "ai").agent("writer").maxRuns(10),
                DefinitionValidatorTest.node("t", "ai").agent("tail").maxRuns(10),
                DefinitionValidatorTest.edge("e1", "s", "n"),
                DefinitionValidatorTest.edge("e2", "n", "t"));
        InstanceMeta m = start(d);
        awaitTerminal(m.id());
        assertThat(meta(m.id()).status()).isEqualTo(InstanceStatus.FAILED);
        assertThat(meta(m.id()).error().message()).contains("失败");
        assertThat(meta(m.id()).error().nodeId()).isEqualTo("n");

        // 无督导会话、无决策事件；下游不被调度（fail-fast 收口）
        assertThat(eventNames(m.id())).doesNotContain("supervisor.decision", "node.skipped", "wf.askUser");
        assertThat(task.agentLinesByPrefix("supervisor#")).isEmpty();
        assertThat(startedNodes(m.id())).doesNotContain("t");
        // runs 留档失败（supervisor 介入链恒空）
        RunRecord rec = runs(m.id()).stream().filter(r -> "n".equals(r.nodeId()))
                .findFirst().orElseThrow();
        assertThat(rec.error()).isNotNull();
        assertThat(rec.supervisor()).isNull();
    }

    @Test
    void askUserRetryWithInputReplacesNodeInput() throws Exception {
        // 决策内核保留：retryWithInput 经 askUser 挂起 + decide RPC 落地（rerun 同源语义）
        AtomicInteger calls = new AtomicInteger();
        factory.script("writer", key -> calls.incrementAndGet() == 1
                ? Fakes.Script.failing(new RuntimeException("输入不当"))
                : Fakes.Script.echo("按新输入完成"));
        Definition d = saveOnError(OnError.ASK_USER,
                DefinitionValidatorTest.node("s", "start"),
                DefinitionValidatorTest.node("n", "ai").agent("writer").maxRuns(10).input("原始输入"),
                DefinitionValidatorTest.edge("e1", "s", "n"));
        InstanceMeta m = start(d);
        awaitStatus(m.id(), InstanceStatus.WAITING_USER);

        InstanceMeta parked = meta(m.id());
        engine.decide(m.id(), parked.pendingDecision().runNo(), "retryWithInput", "改用英文重写");
        awaitTerminal(m.id());
        assertThat(meta(m.id()).status()).isEqualTo(InstanceStatus.DONE);

        List<RunRecord> recs = runs(m.id()).stream()
                .filter(r -> "n".equals(r.nodeId())).sorted((x, y) -> x.runNo() - y.runNo()).toList();
        assertThat(recs).hasSize(2);
        assertThat(recs.get(0).input().rendered()).isEqualTo("原始输入");
        assertThat(recs.get(1).input().rendered()).isEqualTo("改用英文重写");
        // 第二次运行实际收到新输入
        List<Fakes.FakeAgent> writers = factory.built.stream()
                .filter(a -> a.agentId().startsWith("writer#")).toList();
        assertThat(writers.get(1).userInput).isEqualTo("改用英文重写");
    }

    // ══════════════════════════ askUser 询问节点 ══════════════════════════

    @Test
    void askNodeParksThenAnswerWritesVarAndRoutes() throws Exception {
        Definition d = save(
                DefinitionValidatorTest.node("s", "start"),
                DefinitionValidatorTest.node("a", "askUser")
                        .input("方向确认:继续吗?").options(List.of("继续", "换方向")).answerVar("choice"),
                DefinitionValidatorTest.node("ok", "command").command("echo ANSWER={{choice}}"),
                DefinitionValidatorTest.node("alt", "command").command("echo ALT"),
                DefinitionValidatorTest.edge("e1", "s", "a"),
                DefinitionValidatorTest.edge("e2", "a", "ok",
                        new ConditionDef(ConditionDef.OUTPUT_EQUALS, null, "继续", null)),
                DefinitionValidatorTest.edge("e3", "a", "alt",
                        new ConditionDef(ConditionDef.OUTPUT_EQUALS, null, "换方向", null)));
        InstanceMeta m = start(d);
        awaitStatus(m.id(), InstanceStatus.WAITING_USER);

        InstanceMeta parked = meta(m.id());
        assertThat(parked.pendingDecision()).isNotNull();
        assertThat(parked.pendingDecision().isAsk()).isTrue();
        assertThat(parked.pendingDecision().question()).isEqualTo("方向确认:继续吗?");
        assertThat(parked.pendingDecision().options()).containsExactly("继续", "换方向");
        // wf.askUser 事件 kind=ask + options/answerVar 自含（前端横幅无需读定义快照）
        EventLine ask = events(m.id()).stream()
                .filter(e -> "wf.askUser".equals(e.event())).findFirst().orElseThrow();
        assertThat(ask.payload().path("kind").asString()).isEqualTo("ask");
        assertThat(ask.payload().path("options").size()).isEqualTo(2);
        assertThat(ask.payload().path("answerVar").asString()).isEqualTo("choice");

        // kind 互斥：错误决策 action / 空白回答在 ask 挂起上被拒
        int runNo = parked.pendingDecision().runNo();
        assertThatThrownBy(() -> engine.decide(m.id(), runNo, "retry", null))
                .isInstanceOf(BadParamsException.class);
        assertThatThrownBy(() -> engine.decide(m.id(), runNo, "skip", null))
                .isInstanceOf(BadParamsException.class);
        assertThatThrownBy(() -> engine.decide(m.id(), runNo, "answer", "  "))
                .isInstanceOf(BadParamsException.class);

        engine.decide(m.id(), runNo, "answer", "继续");
        awaitTerminal(m.id());
        assertThat(meta(m.id()).status()).isEqualTo(InstanceStatus.DONE);
        assertThat(meta(m.id()).pendingDecision()).isNull();
        // 节点输出=回答文本;出边按 outputEquals 路由到 ok 分支（exitCode 恒 0）
        RunRecord rec = runs(m.id()).stream().filter(r -> "a".equals(r.nodeId()))
                .findFirst().orElseThrow();
        assertThat(rec.error()).isNull();
        assertThat(rec.output().text()).isEqualTo("继续");
        assertThat(rec.activatedEdges()).containsExactly("e2");
        // answerVar 写入下游命令渲染（{{choice}} 原样落位）
        RunRecord okRec = runs(m.id()).stream().filter(r -> "ok".equals(r.nodeId()))
                .findFirst().orElseThrow();
        assertThat(okRec.output().stdout()).contains("ANSWER=继续");
        // node.output payload.vars 携带 answerVar 快照（rerun 重放依据）
        EventLine out = events(m.id()).stream()
                .filter(e -> "node.output".equals(e.event())
                        && "a".equals(e.payload().path("nodeId").asString(null)))
                .findFirst().orElseThrow();
        assertThat(out.payload().path("vars").path("choice").asString()).isEqualTo("继续");
    }

    @Test
    void askNodeTimeoutFailsNodeAndWalksErrorPolicy() throws Exception {
        Definition d = saveOnError(OnError.FAIL,
                DefinitionValidatorTest.node("s", "start"),
                DefinitionValidatorTest.node("a", "askUser")
                        .input("等回答").options(List.of("A")).timeoutMs(300L),
                DefinitionValidatorTest.edge("e1", "s", "a"));
        InstanceMeta m = start(d);
        awaitTerminal(m.id());
        // 超时=节点失败走 onError 策略：实例 failed、挂起已作废、错误信息带超时定位
        assertThat(meta(m.id()).status()).isEqualTo(InstanceStatus.FAILED);
        assertThat(meta(m.id()).error().message()).contains("等待用户回答超时");
        assertThat(meta(m.id()).error().nodeId()).isEqualTo("a");
        assertThat(meta(m.id()).pendingDecision()).isNull();
        RunRecord rec = runs(m.id()).stream().filter(r -> "a".equals(r.nodeId()))
                .findFirst().orElseThrow();
        assertThat(rec.error().message()).contains("超时");
        assertThat(eventNames(m.id())).contains("node.error");
    }

    @Test
    void askNodeCancelDuringParkCancelsInstance() throws Exception {
        Definition d = save(
                DefinitionValidatorTest.node("s", "start"),
                DefinitionValidatorTest.node("a", "askUser").input("等回答").options(List.of("A")),
                DefinitionValidatorTest.edge("e1", "s", "a"));
        InstanceMeta m = start(d);
        awaitStatus(m.id(), InstanceStatus.WAITING_USER);
        engine.cancel(m.id(), "user");
        awaitTerminal(m.id());
        assertThat(meta(m.id()).status()).isEqualTo(InstanceStatus.CANCELLED);
        assertThat(meta(m.id()).pendingDecision()).isNull();
        // park 中节点在飞（activeRunNo≠0）→ 收口扫描置 cancelled + node.interrupted 留痕
        assertThat(eventNames(m.id())).contains("node.interrupted");
    }

    @Test
    void askNodeQuestionTemplateRendersVars() throws Exception {
        Definition d = store.saveDefinition("ws_run", withVariables(
                DefinitionValidatorTest.def(
                        DefinitionValidatorTest.node("s", "start"),
                        DefinitionValidatorTest.node("a", "askUser")
                                .input("确认主题:{{topic}}?").options(List.of("OK")),
                        DefinitionValidatorTest.edge("e1", "s", "a")),
                new VariableDef("topic", null, false, null, null)));
        InstanceMeta m = start(d, Map.of("topic", "玄幻三国"));
        awaitStatus(m.id(), InstanceStatus.WAITING_USER);
        // 问题模板 {{var}} 已渲染进挂起 question 与 node.started 的 inputPreview
        assertThat(meta(m.id()).pendingDecision().question()).isEqualTo("确认主题:玄幻三国?");
        engine.decide(m.id(), meta(m.id()).pendingDecision().runNo(), "answer", "OK");
        awaitTerminal(m.id());
        assertThat(meta(m.id()).status()).isEqualTo(InstanceStatus.DONE);
    }

    // ══════════════════════════ 取消 ══════════════════════════

    @Test
    void cancelInterruptsRunningNode() throws Exception {
        factory.script("writer", key -> Fakes.Script.delayed("不该完成", 30_000));
        Definition d = save(
                DefinitionValidatorTest.node("s", "start"),
                DefinitionValidatorTest.node("n", "ai").agent("writer"),
                DefinitionValidatorTest.edge("e1", "s", "n"));
        InstanceMeta m = start(d);
        latest = m.id();
        await(() -> eventNames(m.id()).contains("node.started"), "node.started");

        engine.cancel(m.id(), "tester");
        awaitTerminal(m.id());
        assertThat(meta(m.id()).status()).isEqualTo(InstanceStatus.CANCELLED);
        assertThat(eventNames(m.id())).contains("wf.cancelled");
        var cancelledEv = events(m.id()).stream()
                .filter(e -> "wf.cancelled".equals(e.event())).findFirst().orElseThrow();
        assertThat(cancelledEv.payload().path("by").asString()).isEqualTo("tester");
        // 已终态再取消被拒
        assertThatThrownBy(() -> engine.cancel(m.id(), "again")).isInstanceOf(BadParamsException.class);
        // 被取消节点未完成：无该节点的 node.output（start 节点的照常有）
        assertThat(events(m.id()).stream().filter(e -> "node.output".equals(e.event())
                && "n".equals(e.payload().path("nodeId").asString()))).isEmpty();
        // 收口扫描：在飞节点置 cancelled + node.interrupted 关闭事件——终态投影零 running
        InstanceMeta.NodeState n = meta(m.id()).nodeStates().get("n");
        assertThat(n.status()).isEqualTo("cancelled");
        // 执行即消耗：被中断的尝试已在开跑时计入 runCount（A3 水位口径，rerun 预算相应减一）
        assertThat(n.runCount()).isEqualTo(1);
        assertThat(meta(m.id()).nodeStates().values())
                .noneMatch(st -> "running".equals(st.status()));
        var interruptedEv = events(m.id()).stream()
                .filter(e -> "node.interrupted".equals(e.event())).findFirst().orElseThrow();
        assertThat(interruptedEv.payload().path("nodeId").asString()).isEqualTo("n");
        assertThat(interruptedEv.payload().path("runNo").asInt()).isEqualTo(n.lastRunNo());
        // 中断运行不落 runs 记录（无完整输入输出可记）
        assertThat(runs(m.id()).stream().filter(rec -> "n".equals(rec.nodeId()))).isEmpty();
    }

    @Test
    void failCascadeClosesInFlightNodesAsCancelled() throws Exception {
        // 失败级联中断在飞并行节点（wi_owr3 现场）：fail-fast 收口时慢分支仍在跑——
        // 终态投影不得残留 running（收口扫描置 cancelled + 关闭事件），失败归因仍指向失败节点
        factory.script("slow", key -> Fakes.Script.delayed("不应完成", 30_000));
        factory.script("boom", key -> Fakes.Script.failing(new RuntimeException("爆炸")));
        Definition d = saveOnError(OnError.FAIL,
                DefinitionValidatorTest.node("s", "start"),
                DefinitionValidatorTest.node("a", "ai").agent("slow"),
                DefinitionValidatorTest.node("b", "ai").agent("boom"),
                DefinitionValidatorTest.edge("e1", "s", "a"),
                DefinitionValidatorTest.edge("e2", "s", "b"));
        InstanceMeta m = start(d);
        awaitTerminal(m.id());
        assertThat(meta(m.id()).status()).isEqualTo(InstanceStatus.FAILED);
        assertThat(meta(m.id()).error().nodeId()).isEqualTo("b");
        InstanceMeta.NodeState a = meta(m.id()).nodeStates().get("a");
        assertThat(a.status()).isEqualTo("cancelled");
        // 执行即消耗：中断尝试开跑时已计入（rerun 恢复投影按此口径延续，预算相应减一）
        assertThat(a.runCount()).isEqualTo(1);
        assertThat(meta(m.id()).nodeStates().get("b").status()).isEqualTo("failed");
        assertThat(meta(m.id()).nodeStates().values())
                .noneMatch(st -> "running".equals(st.status()));
        var interruptedEv = events(m.id()).stream()
                .filter(e -> "node.interrupted".equals(e.event())).findFirst().orElseThrow();
        assertThat(interruptedEv.payload().path("nodeId").asString()).isEqualTo("a");
        assertThat(interruptedEv.payload().path("runNo").asInt()).isEqualTo(a.lastRunNo());
        assertThat(interruptedEv.payload().path("message").asString()).contains("failed");
        assertThat(runs(m.id()).stream().filter(rec -> "a".equals(rec.nodeId()))).isEmpty();
    }

    @Test
    void joinRefusalClosesInFlightSlowBranchAsCancelled() throws Exception {
        // wi_owr3 现场（并行汇合语义测试）回归：三条并行分支汇入 j（每完成一条入边激活
        // 一次），fin maxRuns=1 在第二条分支汇入时拒绝调度 → fail-fast 收口，此时最慢
        // 分支 p1 仍在跑——收口扫描置 cancelled，终态投影零 running
        boolean win = System.getProperty("os.name", "").toLowerCase().contains("win");
        // 慢命令：Windows 命令节点默认经 PowerShell——用 PS 内建死循环（无外部子进程，
        // 销毁即净不留孤儿锁 @TempDir——fake 的 nativeExec 只杀直接子进程）；Unix 用 sleep
        NodeDef p1 = new NodeDef("p1", "command", "并行1慢", 0.0, 0.0,
                win ? "for (;;) { }" : "sleep 30", null, null, null, null, null, null, null);
        Definition base = saveOnError(OnError.FAIL,
                DefinitionValidatorTest.node("s", "start"),
                DefinitionValidatorTest.node("p1", "command").command("echo placeholder").maxRuns(1),
                DefinitionValidatorTest.node("p2", "command").command("echo p2").maxRuns(1),
                DefinitionValidatorTest.node("p3", "command").command("echo p3").maxRuns(1),
                DefinitionValidatorTest.node("j", "command").command("echo j").maxRuns(10),
                DefinitionValidatorTest.node("fin", "command").command("echo fin").maxRuns(1),
                DefinitionValidatorTest.edge("g1", "s", "p1"),
                DefinitionValidatorTest.edge("g2", "s", "p2"),
                DefinitionValidatorTest.edge("g3", "s", "p3"),
                DefinitionValidatorTest.edge("g4", "p1", "j"),
                DefinitionValidatorTest.edge("g5", "p2", "j"),
                DefinitionValidatorTest.edge("g6", "p3", "j"),
                DefinitionValidatorTest.edge("g7", "j", "fin"));
        InstanceMeta m = start(withNode(base, p1));
        awaitTerminal(m.id());
        assertThat(meta(m.id()).status()).isEqualTo(InstanceStatus.FAILED);
        // 失败归因：fin 的第 2 次调度被 maxRuns 拒绝（汇合语义=每条入边一次激活）
        assertThat(meta(m.id()).error().nodeId()).isEqualTo("fin");
        assertThat(meta(m.id()).error().message()).contains("最大运行次数");
        // j 至少跑 2 次（p3、p2 各触发一次）；fin 完成 1 次后拒绝第 2 次
        assertThat(meta(m.id()).nodeStates().get("j").runCount()).isGreaterThanOrEqualTo(2);
        assertThat(meta(m.id()).nodeStates().get("fin").status()).isEqualTo("failed");
        assertThat(meta(m.id()).nodeStates().get("fin").runCount()).isEqualTo(1);
        // 最慢分支在飞被收口：cancelled + 关闭事件；执行即消耗——开跑已计入 runCount
        InstanceMeta.NodeState slow = meta(m.id()).nodeStates().get("p1");
        assertThat(slow.status()).isEqualTo("cancelled");
        assertThat(slow.runCount()).isEqualTo(1);
        assertThat(meta(m.id()).nodeStates().values())
                .noneMatch(st -> "running".equals(st.status()));
        var interruptedEv = events(m.id()).stream()
                .filter(e -> "node.interrupted".equals(e.event())).findFirst().orElseThrow();
        assertThat(interruptedEv.payload().path("nodeId").asString()).isEqualTo("p1");
        assertThat(runs(m.id()).stream().filter(rec -> "p1".equals(rec.nodeId()))).isEmpty();
    }

    // ══════════════════════════ 匿名 vs 命名 agent ══════════════════════════

    @Test
    void anonymousAiNodeWritesTaskArchiveOnly() throws Exception {
        Definition base = DefinitionValidatorTest.def(
                DefinitionValidatorTest.node("s", "start"),
                DefinitionValidatorTest.node("anon", "ai").input("匿名一次性"),
                DefinitionValidatorTest.node("named", "ai").agent("writer").input("命名会话"),

                DefinitionValidatorTest.edge("e1", "s", "anon"),

                DefinitionValidatorTest.edge("e2", "s", "named"));
        // 旧结构兼容通道：匿名 AI 节点已过不了保存校验，直构绕过（挂注册工作区）
        Definition d = new Definition(base.schemaVersion(), null, base.name(), base.description(), "ws_run",
                null, null, base.variables(), base.agentConfigId(), OnError.SUPERVISOR, base.supervisor(), base.nodes(), base.edges());
        InstanceMeta m = start(d);
        awaitTerminal(m.id());
        assertThat(meta(m.id()).status()).isEqualTo(InstanceStatus.DONE);

        // 实例目录不再创建 agents/（会话单写任务域）
        assertThat(instanceAgentsDir(m.id())).doesNotExist();
        // 匿名一次性：agentId=<nodeId>.<runNo>，指令轮 + 回复轮落任务档案（任务页可见）
        var anonLines = task.agentLinesByPrefix("anon.");
        assertThat(anonLines).isNotEmpty();
        assertThat(anonLines.stream().map(l -> l.event()).toList())
                .contains("user.message", "message", "usage");
        assertThat(anonLines.get(0).agentId()).startsWith("anon.");
        // 命名会话：agentId=<name>#<wi>
        assertThat(task.agentLines("writer#" + m.id())).isNotEmpty();
        RunRecord anon = runs(m.id()).stream().filter(r -> "anon".equals(r.nodeId()))
                .findFirst().orElseThrow();
        assertThat(anon.agent()).isNull();
        assertThat(anon.output().text()).isEqualTo("ok:anon.2"); // 默认脚本按 agentKey 回声
        RunRecord named = runs(m.id()).stream().filter(r -> "named".equals(r.nodeId()))
                .findFirst().orElseThrow();
        assertThat(named.agent()).isNotNull();
    }

    /** 实例目录下的 agents/ 路径（应永不创建）。 */
    private Path instanceAgentsDir(String instanceId) {
        return home.resolve("workspaces").resolve("ws_run").resolve("workflows")
                .resolve("instances").resolve(instanceId).resolve("agents");
    }

    // ══════════════════════════ 工具剔除 + 事件查询 ══════════════════════════

    @Test
    void aiAgentsGetAgentFamilyAndWorkflowToolsRemoved() throws Exception {
        Definition d = save(
                DefinitionValidatorTest.node("s", "start"),
                DefinitionValidatorTest.node("n", "ai").agent("writer"),
                DefinitionValidatorTest.edge("e1", "s", "n"));
        InstanceMeta m = start(d);
        awaitTerminal(m.id());

        List<Fakes.FakeAgent> writers = factory.built.stream()
                .filter(a -> a.agentId().startsWith("writer#")).toList();
        assertThat(writers).isNotEmpty();
        // 断言在 builder 层：REMOVE 表收到了十五个名字（agent 族四件 + workflow CRUD 五件
        // + 运行/查询五件 + rerun 防递归先占名）
        assertThat(factory.removeTables).isNotEmpty();
        List<String> removed = factory.removeTables.get(factory.removeTables.size() - 1).stream()
                .map(tc -> tc.getToolDefinition().name())
                .toList();
        assertThat(removed).containsExactlyInAnyOrder(
                "run_agent", "list_agents", "wait_agents", "stop_agent",
                "workflow_create", "workflow_get", "workflow_update",
                "workflow_delete", "workflow_list",
                "workflow_run", "workflow_instance_status", "workflow_instance_log",
                "workflow_instance_events", "workflow_instance_cancel", "workflow_rerun");
    }

    @Test
    void queryEventsServesTailWithAfterSeqCursor() throws Exception {
        Definition d = save(
                DefinitionValidatorTest.node("s", "start"),
                DefinitionValidatorTest.node("c", "command").command("echo tail"),
                DefinitionValidatorTest.edge("e1", "s", "c"));
        InstanceMeta m = start(d);
        awaitTerminal(m.id());

        List<EventLine> all = engine.queryEvents(m.id(), 0, 0, 0);
        assertThat(all.size()).isGreaterThanOrEqualTo(5);
        // afterSeq 游标
        long mid = all.get(all.size() - 3).seqValue();
        List<EventLine> tail = engine.queryEvents(m.id(), mid, 0, 0);
        assertThat(tail).hasSize(2);
        assertThat(tail.get(0).seqValue()).isGreaterThan(mid);
        // limit
        List<EventLine> limited = engine.queryEvents(m.id(), 0, 0, 2);
        assertThat(limited).hasSize(2);
        // 终态实例：等待立即返回空（游标之后无事件）
        long last = all.get(all.size() - 1).seqValue();
        assertThat(engine.queryEvents(m.id(), last, 5_000, 0)).isEmpty();
    }

    // ══════════════════════════ 命名会话线续跑（链式） ══════════════════════════

    @Test
    void chainedSameAgentNodesShareConversationLine() throws Exception {
        AtomicInteger round = new AtomicInteger();
        factory.script("writer", key -> Fakes.Script.echo("第" + round.incrementAndGet() + "稿"));
        Definition d = save(
                DefinitionValidatorTest.node("s", "start"),
                DefinitionValidatorTest.node("a", "ai").agent("writer").input("第一段"),
                DefinitionValidatorTest.node("b", "ai").agent("writer").input("第二段"),
                DefinitionValidatorTest.edge("e1", "s", "a"),
                DefinitionValidatorTest.edge("e2", "a", "b"));
        InstanceMeta m = start(d);
        awaitTerminal(m.id());
        assertThat(meta(m.id()).status()).isEqualTo(InstanceStatus.DONE);

        List<Fakes.FakeAgent> writers = factory.built.stream()
                .filter(a -> a.agentId().startsWith("writer#")).toList();
        assertThat(writers).hasSize(2);
        // 第二节点种子 = 第一节点的 指令轮 + 回复轮
        assertThat(writers.get(1).seed).hasSize(2);
        assertThat(writers.get(1).seed.get(1).getText()).isEqualTo(writers.get(0).lastText);
        // 会话线单文件两轮有序（usage 也随事件流落任务档案）
        var lines = task.agentLines("writer#" + m.id());
        assertThat(lines.stream().map(l -> l.event()).toList())
                .containsExactly("user.message", "message", "usage",
                        "user.message", "message", "usage");
        assertThat(lines.get(0).payload().path("content").asString()).isEqualTo("第一段");
        assertThat(lines.get(3).payload().path("content").asString()).isEqualTo("第二段");
    }

    @Test
    void nodeOutputPreviewTruncatedToOneKb() throws Exception {
        Definition d = save(
                DefinitionValidatorTest.node("s", "start"),
                DefinitionValidatorTest.node("c", "command").command("echo " + "A".repeat(2000)),
                DefinitionValidatorTest.edge("e1", "s", "c"));
        InstanceMeta m = start(d);
        awaitTerminal(m.id());
        var ev = events(m.id()).stream().filter(e -> "node.output".equals(e.event())
                && "c".equals(e.payload().path("nodeId").asString())).findFirst().orElseThrow();
        String preview = ev.payload().path("outputPreview").asString();
        assertThat(preview.length()).isLessThanOrEqualTo(1030); // 1024 + 截断后缀
        // stdout 全量入 runs 文件
        RunRecord rec = runs(m.id()).stream().filter(r -> "c".equals(r.nodeId()))
                .findFirst().orElseThrow();
        assertThat(rec.output().stdout().length()).isGreaterThan(1024);
    }

    // ══════════════════════════ 命令节点非零退出码（BUG-01 回归） ══════════════════════════

    /** 跨平台失败命令（指定退出码）——`exit N` 在 cmd / PowerShell / sh 语义一致。 */
    private static String failCmd(int code) {
        return "exit " + code;
    }

    @Test
    void nonZeroExitCodeFailsNodeAndInstanceWithoutAutoRetry() throws Exception {
        // A2 行为变更：exit≠0 首败即分流——无人接住（onSuccess 边不激活）→ 直接实例
        // failed + 上报链路全量；maxRuns=2 不再作失败重试预算（确定性失败重复到耗尽
        // 毫无意义），只跑一次（runCount=1、单次 runs/node.error、无 node.retry）
        Definition d = saveOnError(OnError.FAIL,
                DefinitionValidatorTest.node("s", "start"),
                DefinitionValidatorTest.node("boom", "command").command(failCmd(3)).maxRuns(2),
                DefinitionValidatorTest.node("down", "command").command("echo SHOULD_NOT_RUN"),
                DefinitionValidatorTest.edge("e1", "s", "boom"),
                DefinitionValidatorTest.edge("e2", "boom", "down",
                        new ConditionDef(ConditionDef.ON_SUCCESS, null, null, null)));
        InstanceMeta m = start(d);
        awaitTerminal(m.id());
        assertThat(meta(m.id()).status()).isEqualTo(InstanceStatus.FAILED);
        assertThat(meta(m.id()).error().nodeId()).isEqualTo("boom");
        assertThat(meta(m.id()).error().message()).contains("退出码非零");
        assertThat(meta(m.id()).error().runNo()).isEqualTo(2); // s=1、boom=2（单次运行即失败收口）
        // 节点 failed（非 done 假象）+ 单次执行已计入 runCount（执行即消耗,首败即分流
        // 不再排空预算）；下游保持 pending
        assertThat(meta(m.id()).nodeStates().get("boom").status()).isEqualTo("failed");
        assertThat(meta(m.id()).nodeStates().get("boom").runCount()).isEqualTo(1);
        assertThat(meta(m.id()).nodeStates().get("down").runCount()).isZero();
        assertThat(startedNodes(m.id())).doesNotContain("down");
        // 失败可观测：单次 node.error 带 exitCode；自动重试通道已删（无 node.retry 事件）
        var errEvents = events(m.id()).stream()
                .filter(e -> "node.error".equals(e.event())).toList();
        assertThat(errEvents).hasSize(1);
        assertThat(errEvents.get(0).payload().path("exitCode").asInt()).isEqualTo(3);
        assertThat(eventNames(m.id())).doesNotContain("node.retry");
        assertThat(runs(m.id()).stream().filter(r -> "boom".equals(r.nodeId())))
                .hasSize(1)
                .allSatisfy(r -> assertThat(r.output().exitCode()).isEqualTo(3));
    }

    @Test
    void nonZeroExitCodeTakenOverByOnErrorBranchKeepsNodeFailed() throws Exception {
        // 分支接管：失败沿 onError 边继续,实例可收束 done,但失败节点状态不得=done(BUG-01 期望)。
        // A2 行为变更：init 配 maxRuns=3 仍有充足「重试预算」——首败即走 onError 分支
        // （不自动重试：runCount=1、单次 runs/node.error、无 node.retry 事件）
        Definition d = save(
                DefinitionValidatorTest.node("s", "start"),
                DefinitionValidatorTest.node("init", "command").command(failCmd(3)).maxRuns(3),
                DefinitionValidatorTest.node("rescue", "command").command("echo rescued"),
                DefinitionValidatorTest.node("after", "command").command("echo after"),
                DefinitionValidatorTest.edge("e1", "s", "init"),
                DefinitionValidatorTest.edge("e2", "init", "rescue",
                        new ConditionDef(ConditionDef.ON_ERROR, null, null, null)),
                DefinitionValidatorTest.edge("e3", "rescue", "after"));
        InstanceMeta m = start(d);
        awaitTerminal(m.id());
        assertThat(meta(m.id()).status()).isEqualTo(InstanceStatus.DONE);
        assertThat(meta(m.id()).nodeStates().get("init").status()).isEqualTo("failed");
        assertThat(meta(m.id()).nodeStates().get("init").runCount()).isEqualTo(1);
        assertThat(meta(m.id()).nodeStates().get("rescue").status()).isEqualTo("done");
        assertThat(meta(m.id()).nodeStates().get("after").status()).isEqualTo("done");
        assertThat(eventNames(m.id())).contains("node.error");
        assertThat(eventNames(m.id())).doesNotContain("node.retry");
        assertThat(events(m.id()).stream()
                .filter(e -> "node.error".equals(e.event())).toList()).hasSize(1);
        assertThat(runs(m.id()).stream().filter(r -> "init".equals(r.nodeId()))).hasSize(1);
        assertThat(runs(m.id()).stream().filter(r -> "rescue".equals(r.nodeId()))
                .findFirst().orElseThrow().output().stdout()).contains("rescued");
    }

    @Test
    void nonZeroExitCodeTakenOverByExitCodeBranchOnFirstFailure() throws Exception {
        // exitCode 条件出边匹配：首败即沿 exitCode=3 分支接管（确定性失败按退出码
        // 精确分流——探针/验证节点的典型建模方式），单次执行计入 runCount 后不再自动
        // 排空 maxRuns 预算（首败即分流）
        Definition d = save(
                DefinitionValidatorTest.node("s", "start"),
                DefinitionValidatorTest.node("init", "command").command(failCmd(3)).maxRuns(3),
                DefinitionValidatorTest.node("retry", "command").command("echo redo"),
                DefinitionValidatorTest.node("ok", "command").command("echo wrong-path"),
                DefinitionValidatorTest.edge("e1", "s", "init"),
                DefinitionValidatorTest.edge("e2", "init", "retry",
                        new ConditionDef(ConditionDef.EXIT_CODE, 3L, null, null)),
                DefinitionValidatorTest.edge("e3", "init", "ok",
                        new ConditionDef(ConditionDef.EXIT_CODE, 0L, null, null)));
        InstanceMeta m = start(d);
        awaitTerminal(m.id());
        assertThat(meta(m.id()).status()).isEqualTo(InstanceStatus.DONE);
        assertThat(meta(m.id()).nodeStates().get("init").status()).isEqualTo("failed");
        assertThat(meta(m.id()).nodeStates().get("init").runCount()).isEqualTo(1);
        assertThat(meta(m.id()).nodeStates().get("retry").status()).isEqualTo("done");
        assertThat(startedNodes(m.id())).contains("retry").doesNotContain("ok");
        assertThat(eventNames(m.id())).doesNotContain("node.retry");
        assertThat(runs(m.id()).stream().filter(r -> "init".equals(r.nodeId()))).hasSize(1);
    }

    @Test
    void rescueBranchOwnFailureFailsInstance() throws Exception {
        // BUG-01b：善后分支自身失败且无出边接住 → 二次失败不得被吞,实例 failed
        Definition d = save(
                DefinitionValidatorTest.node("s", "start"),
                DefinitionValidatorTest.node("init", "command").command(failCmd(3)),
                DefinitionValidatorTest.node("rescue", "command").command(failCmd(7)),
                DefinitionValidatorTest.edge("e1", "s", "init"),
                DefinitionValidatorTest.edge("e2", "init", "rescue",
                        new ConditionDef(ConditionDef.ON_ERROR, null, null, null)));
        InstanceMeta m = start(d);
        awaitTerminal(m.id());
        assertThat(meta(m.id()).status()).isEqualTo(InstanceStatus.FAILED);
        assertThat(meta(m.id()).error().nodeId()).isEqualTo("rescue");
        assertThat(meta(m.id()).error().message()).contains("7");
        assertThat(meta(m.id()).nodeStates().get("rescue").status()).isEqualTo("failed");
    }

    @Test
    void nonZeroExitCodeAskUserParksWithDecisionContext() throws Exception {
        // onError=askUser：非零退出码同样走挂起决策（失败判定接入错误策略）
        Definition d = saveOnError(OnError.ASK_USER,
                DefinitionValidatorTest.node("s", "start"),
                DefinitionValidatorTest.node("n", "command").command(failCmd(9)),
                DefinitionValidatorTest.edge("e1", "s", "n"));
        InstanceMeta m = start(d);
        awaitStatus(m.id(), InstanceStatus.WAITING_USER);
        InstanceMeta parked = meta(m.id());
        assertThat(parked.pendingDecision()).isNotNull();
        assertThat(parked.pendingDecision().context()).contains("退出码非零");
    }
}
