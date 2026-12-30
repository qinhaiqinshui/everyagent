// ea: dormant（未激活）终态引擎测试——失败兜底分支成功路径落 dormant 而非 pending、
// 失败路径兜底分支真执行、链式不可达整段 dormant、rerun 续跑同样收口 dormant
// （全部走真实引擎,命令节点真执行;§14.9 桩注入不依赖 worker）
package dev.everyagent.plugin.workflow;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import dev.everyagent.plugin.workflow.engine.WorkflowEngine;
import dev.everyagent.plugin.workflow.model.ConditionDef;
import dev.everyagent.plugin.workflow.model.Definition;
import dev.everyagent.plugin.workflow.model.EventLine;
import dev.everyagent.plugin.workflow.model.InstanceMeta;
import dev.everyagent.plugin.workflow.model.InstanceStatus;
import dev.everyagent.plugin.workflow.store.WorkflowStore;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.fail;

/**
 * dormant（未激活）四组核心场景（问题反馈：条件分支未激活被计 pending，成功运行必然
 * 触发告警——误报率 100%）：
 * ①成功路径上失败兜底分支落 dormant（node.dormant 事件留痕），不再是 pending；
 * ②失败路径上兜底分支真执行（dormant 不影响正常失败分流）；
 * ③链式不可达（dormant 节点的下游整段 dormant）；
 * ④rerun 续跑收口同样落 dormant（分支状态随路径走，不粘连第一轮）。
 */
class WorkflowDormantTest {

    private static final ConditionDef ON_SUCCESS =
            new ConditionDef(ConditionDef.ON_SUCCESS, null, null, null);
    private static final ConditionDef ON_ERROR =
            new ConditionDef(ConditionDef.ON_ERROR, null, null, null);

    @TempDir
    Path home;

    FakeWorkspaces workspaces;
    WorkflowStore store;
    Fakes.FakeAgentFactory factory;
    Fakes.FakeWorkerServices services;
    WorkflowEngine engine;

    @BeforeEach
    void setUp() throws Exception {
        workspaces = new FakeWorkspaces(home);
        // 命令节点 cwd=工作区根：目录须真实存在（与 WorkflowEngineTest 同口径）
        Files.createDirectories(home.resolve("proj"));
        workspaces.register(home.resolve("proj"), "ws_run");
        factory = new Fakes.FakeAgentFactory();
        services = new Fakes.FakeWorkerServices(workspaces, new Fakes.RealNativeExec(), factory,
                List.of());
        store = new WorkflowStore(workspaces);
        engine = new WorkflowEngine(store, services);
    }

    // ── 构造工具 ──

    private Definition save(Object... parts) {
        return store.saveDefinition("ws_run", DefinitionValidatorTest.def(parts));
    }

    private InstanceMeta start(Definition d) {
        return engine.start(store.createInstance(d, Map.of()));
    }

    private List<EventLine> events(String instanceId) {
        return store.readEvents("ws_run", instanceId, 0, 0);
    }

    private List<String> eventNames(String instanceId) {
        return events(instanceId).stream().map(EventLine::event).toList();
    }

    private InstanceMeta meta(String instanceId) {
        return store.findInstance(instanceId).orElseThrow();
    }

    private void awaitTerminal(String instanceId) throws InterruptedException {
        if (!engine.awaitTerminal(instanceId, 20_000)) {
            fail("超时等待实例终态;事件=" + eventNames(instanceId));
        }
    }

    /** 《最小失败兜底图》：start→A；A --onSuccess--> B；A --onError--> C（末端汇点,写终止留痕）。 */
    private Definition fallbackDef(String aCommand) {
        return save(
                DefinitionValidatorTest.node("s", "start"),
                DefinitionValidatorTest.node("a", "command").command(aCommand),
                DefinitionValidatorTest.node("b", "command")
                        .command(windows() ? "Write-Output 'ok'" : "echo ok"),
                DefinitionValidatorTest.node("c", "command").command(echo("rescue")),
                DefinitionValidatorTest.edge("e1", "s", "a"),
                DefinitionValidatorTest.edge("e2", "a", "b", ON_SUCCESS),
                DefinitionValidatorTest.edge("e3", "a", "c", ON_ERROR));
    }

    private static boolean windows() {
        return System.getProperty("os.name", "").toLowerCase().contains("win");
    }

    private static String echo(String text) {
        return windows() ? "Write-Output '" + text + "'" : "echo " + text;
    }

    // ══════════════════════════ ① 成功路径：兜底分支 dormant ══════════════════════════

    @Test
    void fallbackBranchIsDormantOnSuccessPath() throws Exception {
        // A 成功：B 走 onSuccess,C（onError 兜底）从未被激活 → dormant 终态（非 pending）
        InstanceMeta m = start(fallbackDef(echo("work")));
        awaitTerminal(m.id());
        assertThat(meta(m.id()).status())
                .as("事件=" + eventNames(m.id())).isEqualTo(InstanceStatus.DONE);
        InstanceMeta.NodeState c = meta(m.id()).nodeStates().get("c");
        assertThat(c.status()).as("兜底分支应落 dormant 而非 pending").isEqualTo("dormant");
        assertThat(c.runCount()).isZero();
        // node.dormant 事件留痕（message 说明「未激活」）
        var dormantEv = events(m.id()).stream()
                .filter(e -> "node.dormant".equals(e.event())
                        && "c".equals(e.payload().path("nodeId").asString()))
                .findFirst().orElseThrow();
        assertThat(dormantEv.payload().path("message").asString()).contains("未激活");
        // 正常路径不受影响：A/B done
        assertThat(meta(m.id()).nodeStates().get("a").status()).isEqualTo("done");
        assertThat(meta(m.id()).nodeStates().get("b").status()).isEqualTo("done");
        // 路径上不存在 pending 节点（真断链候选为零）
        assertThat(meta(m.id()).nodeStates().values())
                .noneMatch(st -> "pending".equals(st.status()));
    }

    // ══════════════════════════ ② 失败路径：兜底分支真执行 ══════════════════════════

    @Test
    void fallbackBranchExecutesOnFailurePath() throws Exception {
        // A 失败：onError 接住 → C 真执行 done；B（onSuccess 侧）从未激活 → dormant
        InstanceMeta m = start(fallbackDef("exit 1"));
        awaitTerminal(m.id());
        assertThat(meta(m.id()).status())
                .as("事件=" + eventNames(m.id())).isEqualTo(InstanceStatus.DONE);
        assertThat(meta(m.id()).nodeStates().get("a").status()).isEqualTo("failed");
        assertThat(meta(m.id()).nodeStates().get("c").status()).isEqualTo("done");
        assertThat(meta(m.id()).nodeStates().get("b").status()).isEqualTo("dormant");
        // dormant 留痕落事件流;真执行的 C 有 node.output
        assertThat(eventNames(m.id())).contains("node.dormant", "node.output");
    }

    // ══════════════════════════ ③ 链式不可达：整段 dormant ══════════════════════════

    @Test
    void unreachableDownstreamChainIsDormant() throws Exception {
        // 兜底分支带下游（C --onSuccess--> E）,A 成功时 C、E 整段不可达 → 双双 dormant
        // （E 的唯一入边源 C 自身未激活——「整条路径不可达」按 dormant 收束）
        Definition d = save(
                DefinitionValidatorTest.node("s", "start"),
                DefinitionValidatorTest.node("a", "command").command(echo("work")),
                DefinitionValidatorTest.node("b", "command").command(echo("ok")),
                DefinitionValidatorTest.node("c", "command").command(echo("rescue")),
                DefinitionValidatorTest.node("e", "command").command(echo("cleanup")),
                DefinitionValidatorTest.edge("e1", "s", "a"),
                DefinitionValidatorTest.edge("e2", "a", "b", ON_SUCCESS),
                DefinitionValidatorTest.edge("e3", "a", "c", ON_ERROR),
                DefinitionValidatorTest.edge("e4", "c", "e", ON_SUCCESS));
        InstanceMeta m = start(d);
        awaitTerminal(m.id());
        assertThat(meta(m.id()).status()).isEqualTo(InstanceStatus.DONE);
        assertThat(meta(m.id()).nodeStates().get("c").status()).isEqualTo("dormant");
        assertThat(meta(m.id()).nodeStates().get("e").status())
                .as("dormant 节点的下游同段不可达,应链式 dormant").isEqualTo("dormant");
        assertThat(meta(m.id()).nodeStates().get("b").status()).isEqualTo("done");
    }

    // ══════════════════════════ ④ rerun 续跑：同样 dormant 收口 ══════════════════════════

    @Test
    void rerunConvergesUnreachedBranchesToDormant() throws Exception {
        // 首轮:A 失败无人接住 → 实例 failed;此时 B/C/D 全是 pending(失败收口不做
        // dormant 置位——诊断重点是失败本身)。rerun 修复 A(marker 文件门控:首轮
        // 不存在 exit 1,修复后创建)续跑 → A done、B(exit 1)失败被 C 接住、D(B 的
        // onSuccess 下游)从未激活 → dormant(状态随真实路径,不粘连首轮)
        String gate = windows()
                ? "if (Test-Path 'marker.txt') { exit 0 } else { exit 1 }"
                : "test -f marker.txt";
        Definition d = save(
                DefinitionValidatorTest.node("s", "start"),
                DefinitionValidatorTest.node("a", "command").command(gate),
                DefinitionValidatorTest.node("b", "command").command("exit 1"),
                DefinitionValidatorTest.node("c", "command").command(echo("rescue")),
                DefinitionValidatorTest.node("dd", "command").command(echo("after")),
                DefinitionValidatorTest.edge("e1", "s", "a"),
                DefinitionValidatorTest.edge("e2", "a", "b", ON_SUCCESS),
                DefinitionValidatorTest.edge("e3", "b", "c", ON_ERROR),
                DefinitionValidatorTest.edge("e4", "b", "dd", ON_SUCCESS));
        InstanceMeta m = start(d);
        awaitTerminal(m.id());
        assertThat(meta(m.id()).status())
                .as("事件=" + eventNames(m.id())).isEqualTo(InstanceStatus.FAILED);
        assertThat(meta(m.id()).nodeStates().get("b").status())
                .as("失败实例的未达节点保持 pending(非 dormant——失败收口不置位)").isEqualTo("pending");

        // 修复原因(创建 marker)后从中断节点续跑
        Files.writeString(home.resolve("proj").resolve("marker.txt"), "fixed");
        engine.rerun(m.id(), "a", null, null);
        awaitTerminal(m.id());
        assertThat(meta(m.id()).status()).isEqualTo(InstanceStatus.DONE);
        assertThat(meta(m.id()).nodeStates().get("a").status()).isEqualTo("done");
        assertThat(meta(m.id()).nodeStates().get("b").status()).isEqualTo("failed");
        assertThat(meta(m.id()).nodeStates().get("c").status()).isEqualTo("done");
        assertThat(meta(m.id()).nodeStates().get("dd").status())
                .as("续跑中从未激活的分支应 dormant").isEqualTo("dormant");
        assertThat(meta(m.id()).nodeStates().get("dd").runCount()).isZero();
    }
}
