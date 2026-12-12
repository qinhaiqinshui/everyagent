// ea: 节点/边维度增量编辑工具测试（免全量校验的渐进构建/局部校验/合并语义/级联删边/图级 warnings/运行期校验仍兜底;桩注入不依赖 worker,§14.9 红线）
package dev.everyagent.plugin.workflow;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import dev.everyagent.contract.json.Json;
import dev.everyagent.plugin.api.exception.BadParamsException;
import dev.everyagent.plugin.api.model.ModelConfig;
import dev.everyagent.plugin.workflow.engine.WorkflowEngine;
import dev.everyagent.plugin.workflow.model.Definition;
import dev.everyagent.plugin.workflow.model.OnError;
import dev.everyagent.plugin.workflow.store.WorkflowStore;
import tools.jackson.databind.JsonNode;

/**
 * 节点/边维度增量编辑七件（workflow_node_add/get/update/delete + workflow_edge_add/
 * update/delete）：编辑中间态合法（悬空边/暂缺 start/骨架节点——全量校验会拒的形态），
 * 只做单节点/单边局部校验；warnings 非阻断回带图级问题与内容缺失；合并语义
 * （未提及保留/显式 null 清空/patch 内 id 忽略）；节点删除级联删边；最终可运行性仍由
 * workflow_run 的全量校验兜底。
 */
class WorkflowNodeEdgeToolsTest {

    @TempDir
    Path home;

    FakeWorkspaces workspaces;
    WorkflowStore store;
    Fakes.FakeAgentFactory factory;
    Fakes.FakeWorkerServices services;
    WorkflowEngine engine;
    WorkflowTools tools;

    @BeforeEach
    void setUp() throws Exception {
        workspaces = new FakeWorkspaces(home);
        Files.createDirectories(home.resolve("proj"));
        workspaces.register(home.resolve("proj"), "ws_edit");
        factory = new Fakes.FakeAgentFactory();
        services = new Fakes.FakeWorkerServices(workspaces, new Fakes.RealNativeExec(), factory,
                List.of(new ModelConfig("gpt5", "openai", "http://localhost", null, "gpt-5", null)));
        store = new WorkflowStore(workspaces);
        engine = new WorkflowEngine(store, services);
        Fakes.FakeTaskExec task = new Fakes.FakeTaskExec(
                home.resolve("workspaces"), "ws_edit", "t_edit_1", factory);
        tools = new WorkflowTools(store, engine,
                new WorkflowRunToolTest.TaskToolContext(task, workspaces));
    }

    /** 全量合法定义（start → command），增量编辑的基线。 */
    private Definition saveBase() {
        return store.saveDefinition("ws_edit", DefinitionValidatorTest.def(
                DefinitionValidatorTest.node("s", "start"),
                DefinitionValidatorTest.node("c", "command").command("echo hi"),
                DefinitionValidatorTest.edge("e1", "s", "c")));
    }

    private static List<String> warningsOf(JsonNode r) {
        List<String> out = new ArrayList<>();
        JsonNode w = r.path("warnings");
        if (w.isArray()) {
            for (JsonNode x : w) {
                out.add(x.asString());
            }
        }
        return out;
    }

    // ══════════════════════ node_add ══════════════════════

    @Test
    void nodeAddAppendsSkeletonNodeWithoutFullValidationAndWarns() {
        Definition d = saveBase();

        // AI 骨架节点（无 agent——全量校验会拒的形态;增量编辑放行,以 warning 提示）
        JsonNode r = Json.parse(tools.workflow_node_add(d.id(),
                "{\"type\":\"ai\",\"name\":\"骨架\"}"));
        assertThat(r.path("error").isMissingNode()).isTrue();
        String aiId = r.path("id").asString();
        assertThat(aiId).startsWith("wn_"); // id 自动分配
        assertThat(warningsOf(r)).anyMatch(w -> w.contains("agent"));

        // 落盘读回：节点带骨架形态（无 agent）
        JsonNode g = Json.parse(tools.workflow_get(d.id()));
        assertThat(g.path("nodes").size()).isEqualTo(3);
        assertThat(g.path("nodes").get(2).path("id").asString()).isEqualTo(aiId);
        assertThat(g.path("nodes").get(2).path("agent").isMissingNode()).isTrue();
    }

    @Test
    void nodeAddRejectsDuplicateIdUnknownTypeAndLocalViolations() {
        Definition d = saveBase();
        // id 重复（增量添加不覆盖）
        assertThat(Json.parse(tools.workflow_node_add(d.id(), "{\"id\":\"c\",\"type\":\"command\"}"))
                .path("error").asString()).contains("已存在");
        // type 未知（details 逐项回带,error 主体是固定文案）
        assertThat(Json.parse(tools.workflow_node_add(d.id(), "{\"id\":\"x\",\"type\":\"transform\"}"))
                .path("details").get(0).asString()).contains("type 未知");
        // 局部硬错逐项回带（maxRuns 越界;缺 command 是 warning 级,不进 details）
        JsonNode r = Json.parse(tools.workflow_node_add(d.id(),
                "{\"id\":\"y\",\"type\":\"command\",\"maxRuns\":99}"));
        assertThat(r.path("error").asString()).contains("局部校验失败");
        assertThat(r.path("details").size()).isEqualTo(1);
        assertThat(r.path("details").get(0).asString()).contains("maxRuns");
        // 定义未被污染（失败操作不落盘）
        assertThat(Json.parse(tools.workflow_get(d.id())).path("nodes").size()).isEqualTo(2);
    }

    @Test
    void nodeAddNotfoundAndBlankArgFollowErrorContract() {
        assertThat(Json.parse(tools.workflow_node_add("wf_nope", "{\"type\":\"command\"}"))
                .path("error").asString()).contains("NOT_FOUND");
        assertThat(Json.parse(tools.workflow_node_add(saveBase().id(), " "))
                .path("error").asString()).contains("node 参数不能为空");
        assertThat(Json.parse(tools.workflow_node_add(saveBase().id(), "[1]"))
                .path("error").asString()).contains("JSON 对象");
        // definitionId 缺失 → 与既有工具同约定抛 BadParamsException
        assertThatThrownBy(() -> tools.workflow_node_add(null, "{}"))
                .isInstanceOf(BadParamsException.class);
    }

    // ══════════════════════ node_get ══════════════════════

    @Test
    void nodeGetReturnsNodeWithIncidentEdges() {
        Definition d = saveBase();
        JsonNode r = Json.parse(tools.workflow_node_get(d.id(), "c"));
        assertThat(r.path("node").path("id").asString()).isEqualTo("c");
        assertThat(r.path("node").path("command").asString()).isEqualTo("echo hi");
        assertThat(r.path("incomingEdges").size()).isEqualTo(1);
        assertThat(r.path("incomingEdges").get(0).path("id").asString()).isEqualTo("e1");
        assertThat(r.path("incomingEdges").get(0).path("from").asString()).isEqualTo("s");
        assertThat(r.path("outgoingEdges").size()).isZero();
        assertThat(Json.parse(tools.workflow_node_get(d.id(), "nope"))
                .path("error").asString()).contains("NOT_FOUND");
    }

    // ══════════════════════ node_update ══════════════════════

    @Test
    void nodeUpdateMergesKeepsUntouchedAndClearsExplicitNulls() {
        Definition d = saveBase();
        JsonNode add = Json.parse(tools.workflow_node_add(d.id(),
                "{\"id\":\"c2\",\"type\":\"command\",\"name\":\"原\",\"command\":\"echo a\",\"timeoutMs\":60000}"));
        assertThat(add.path("error").isMissingNode()).isTrue();

        // 只 patch command：未提及字段保留
        JsonNode u = Json.parse(tools.workflow_node_update(d.id(), "c2", "{\"command\":\"echo b\"}"));
        assertThat(u.path("id").asString()).isEqualTo("c2");
        assertThat(u.path("node").path("command").asString()).isEqualTo("echo b");
        assertThat(u.path("node").path("timeoutMs").asLong()).isEqualTo(60000);
        assertThat(u.path("node").path("name").asString()).isEqualTo("原");

        // 显式 null 清空（NON_NULL 序列化 → 键消失）;缺 command 转 warning 非阻断
        JsonNode u2 = Json.parse(tools.workflow_node_update(d.id(), "c2", "{\"timeoutMs\":null,\"command\":null}"));
        assertThat(u2.path("node").has("timeoutMs")).isFalse();
        assertThat(u2.path("node").has("command")).isFalse();
        assertThat(warningsOf(u2)).anyMatch(w -> w.contains("缺少 command"));

        // patch 里的 id 被忽略（定位以参数为准）
        JsonNode u3 = Json.parse(tools.workflow_node_update(d.id(), "c2",
                "{\"id\":\"hack\",\"command\":\"echo c\"}"));
        assertThat(u3.path("id").asString()).isEqualTo("c2");
        assertThat(u3.path("node").path("command").asString()).isEqualTo("echo c");
    }

    @Test
    void nodeUpdateRejectsLocalViolationAndMissingNode() {
        Definition d = saveBase();
        assertThat(Json.parse(tools.workflow_node_update(d.id(), "c", "{\"maxRuns\":0}"))
                .path("details").get(0).asString()).contains("maxRuns");
        assertThat(Json.parse(tools.workflow_node_update(d.id(), "nope", "{}"))
                .path("error").asString()).contains("NOT_FOUND");
        // 定义未被污染
        assertThat(Json.parse(tools.workflow_get(d.id())).path("nodes").get(1).path("maxRuns")
                .isMissingNode()).isTrue();
    }

    // ══════════════════════ node_update × 禁用（enabled=false） ══════════════════════

    @Test
    void nodeUpdateDisableIsBlockedWhenEnabledDownstreamConsumesOutputVar() {
        Definition d = saveBase();
        // b 引用 {{v}}（增量编辑免全量校验,{{v}} 未声明是合法中间态）
        assertThat(Json.parse(tools.workflow_node_add(d.id(),
                        "{\"id\":\"b\",\"type\":\"command\",\"command\":\"echo {{v}}\"}"))
                .path("error").isMissingNode()).isTrue();
        assertThat(Json.parse(tools.workflow_edge_add(d.id(),
                        "{\"id\":\"e2\",\"from\":\"c\",\"to\":\"b\",\"assigns\":[{\"var\":\"v\"}]}"))
                .path("error").isMissingNode()).isTrue();
        // 禁用 c：输出变量 v 被启用下游 b 引用 → 阻断并逐项回带（提示先禁用 b）
        JsonNode r = Json.parse(tools.workflow_node_update(d.id(), "c", "{\"enabled\":false}"));
        assertThat(r.path("error").asString()).contains("节点禁用校验失败");
        assertThat(r.path("details").get(0).asString()).contains("先禁用");
        assertThat(r.path("details").get(0).asString()).contains("b");
        assertThat(r.path("details").get(0).asString()).contains("{{v}}");
        // 定义未被污染（c 的 enabled 未落盘）
        assertThat(Json.parse(tools.workflow_get(d.id())).path("nodes").get(1).path("enabled")
                .isMissingNode()).isTrue();
    }

    @Test
    void nodeUpdateDisableSucceedsWhenDownstreamDisabledAndRestoresByNull() {
        Definition d = saveBase();
        Json.parse(tools.workflow_node_add(d.id(),
                "{\"id\":\"b\",\"type\":\"command\",\"command\":\"echo {{v}}\"}"));
        Json.parse(tools.workflow_edge_add(d.id(),
                "{\"id\":\"e2\",\"from\":\"c\",\"to\":\"b\",\"assigns\":[{\"var\":\"v\"}]}"));
        // 先禁用下游引用方 b → 再禁用 c 放行（无未禁用消费者）
        assertThat(Json.parse(tools.workflow_node_update(d.id(), "b", "{\"enabled\":false}"))
                .path("error").isMissingNode()).isTrue();
        assertThat(Json.parse(tools.workflow_node_update(d.id(), "c", "{\"enabled\":false}"))
                .path("error").isMissingNode()).isTrue();
        // 落盘读回 enabled=false
        JsonNode g = Json.parse(tools.workflow_get(d.id()));
        JsonNode c = g.path("nodes").get(1);
        assertThat(c.path("id").asString()).isEqualTo("c");
        assertThat(c.path("enabled").asBoolean()).isFalse();
        // 显式 null 清空 enabled → 恢复启用（NON_NULL 序列化键消失）
        JsonNode back = Json.parse(tools.workflow_node_update(d.id(), "c", "{\"enabled\":null}"));
        assertThat(back.path("node").has("enabled")).isFalse();
        assertThat(Json.parse(tools.workflow_get(d.id())).path("nodes").get(1).path("enabled")
                .isMissingNode()).isTrue();
    }

    @Test
    void edgeAddFeedingDisabledNodeWarnsAboutDownstreamVarConsumer() {
        Definition d = saveBase();
        Json.parse(tools.workflow_node_add(d.id(),
                "{\"id\":\"b\",\"type\":\"command\",\"command\":\"echo {{v}}\"}"));
        // 先禁用 c（此刻无出边 assigns,无冲突可禁）
        assertThat(Json.parse(tools.workflow_node_update(d.id(), "c", "{\"enabled\":false}"))
                .path("error").isMissingNode()).isTrue();
        // 再补 c 的出边 assigns v → 增量编辑放行,但 warnings 非阻断提示下游引用冲突
        JsonNode r = Json.parse(tools.workflow_edge_add(d.id(),
                "{\"id\":\"e2\",\"from\":\"c\",\"to\":\"b\",\"assigns\":[{\"var\":\"v\"}]}"));
        assertThat(r.path("error").isMissingNode()).isTrue();
        assertThat(warningsOf(r)).anyMatch(w -> w.contains("先禁用") && w.contains("{{v}}"));
    }

    // ══════════════════════ 禁用节点的贯通出边唯一性（边 enabled 开关） ══════════════════════

    @Test
    void nodeUpdateDisableRejectedWhenMultipleEnabledOutEdges() {
        Definition d = saveBase();
        Json.parse(tools.workflow_node_add(d.id(),
                "{\"id\":\"b1\",\"type\":\"command\",\"command\":\"echo b1\"}"));
        Json.parse(tools.workflow_node_add(d.id(),
                "{\"id\":\"b2\",\"type\":\"command\",\"command\":\"echo b2\"}"));
        Json.parse(tools.workflow_edge_add(d.id(), "{\"id\":\"e2\",\"from\":\"c\",\"to\":\"b1\"}"));
        Json.parse(tools.workflow_edge_add(d.id(), "{\"id\":\"e3\",\"from\":\"c\",\"to\":\"b2\"}"));
        // c 有 2 条启用出边 → 禁用动作被拒（details 提示先禁用/删除多余出边,仅留一条贯通边）
        JsonNode r = Json.parse(tools.workflow_node_update(d.id(), "c", "{\"enabled\":false}"));
        assertThat(r.path("error").asString()).contains("节点禁用校验失败");
        assertThat(r.path("details").get(0).asString()).contains("2 条启用的出边");
        assertThat(r.path("details").get(0).asString()).contains("e2");
        assertThat(r.path("details").get(0).asString()).contains("e3");
        assertThat(r.path("details").get(0).asString()).contains("贯通");
        // 定义未被污染（c 的 enabled 未落盘）
        assertThat(Json.parse(tools.workflow_get(d.id())).path("nodes").get(1).path("enabled")
                .isMissingNode()).isTrue();
    }

    @Test
    void disableEdgeThenNodeDisableSucceeds() {
        Definition d = saveBase();
        Json.parse(tools.workflow_node_add(d.id(),
                "{\"id\":\"b1\",\"type\":\"command\",\"command\":\"echo b1\"}"));
        Json.parse(tools.workflow_node_add(d.id(),
                "{\"id\":\"b2\",\"type\":\"command\",\"command\":\"echo b2\"}"));
        Json.parse(tools.workflow_edge_add(d.id(), "{\"id\":\"e2\",\"from\":\"c\",\"to\":\"b1\"}"));
        Json.parse(tools.workflow_edge_add(d.id(), "{\"id\":\"e3\",\"from\":\"c\",\"to\":\"b2\"}"));
        // 先把 e3 置 enabled:false（收敛贯通出边）→ 再禁用 c 放行
        JsonNode upd = Json.parse(tools.workflow_edge_update(d.id(), "e3", "{\"enabled\":false}"));
        assertThat(upd.path("error").isMissingNode()).isTrue();
        assertThat(upd.path("edge").path("enabled").asBoolean()).isFalse();
        assertThat(Json.parse(tools.workflow_node_update(d.id(), "c", "{\"enabled\":false}"))
                .path("error").isMissingNode()).isTrue();
        // 落盘读回：c.enabled=false + e3.enabled=false
        JsonNode g = Json.parse(tools.workflow_get(d.id()));
        assertThat(g.path("nodes").get(1).path("enabled").asBoolean()).isFalse();
        assertThat(g.path("edges").get(2).path("enabled").asBoolean()).isFalse();
        // e3 显式 null 清空 enabled → 恢复启用（NON_NULL 序列化键消失）+ warnings 回带贯通超限
        JsonNode back = Json.parse(tools.workflow_edge_update(d.id(), "e3", "{\"enabled\":null}"));
        assertThat(back.path("edge").has("enabled")).isFalse();
        assertThat(warningsOf(back)).anyMatch(w -> w.contains("贯通") && w.contains("e2") && w.contains("e3"));
    }

    @Test
    void edgeAddSecondEnabledOutEdgeToDisabledNodeWarns() {
        Definition d = saveBase();
        Json.parse(tools.workflow_node_add(d.id(),
                "{\"id\":\"b1\",\"type\":\"command\",\"command\":\"echo b1\"}"));
        Json.parse(tools.workflow_node_add(d.id(),
                "{\"id\":\"b2\",\"type\":\"command\",\"command\":\"echo b2\"}"));
        Json.parse(tools.workflow_edge_add(d.id(), "{\"id\":\"e2\",\"from\":\"c\",\"to\":\"b1\"}"));
        // 先禁用 c（此刻只有一条启用出边 e2,可禁）
        assertThat(Json.parse(tools.workflow_node_update(d.id(), "c", "{\"enabled\":false}"))
                .path("error").isMissingNode()).isTrue();
        // 再给 c 加第二条启用出边 → 增量编辑放行,warnings 非阻断提示贯通超限
        JsonNode r = Json.parse(tools.workflow_edge_add(d.id(),
                "{\"id\":\"e3\",\"from\":\"c\",\"to\":\"b2\"}"));
        assertThat(r.path("error").isMissingNode()).isTrue();
        assertThat(warningsOf(r)).anyMatch(w -> w.contains("贯通") && w.contains("e2") && w.contains("e3"));
        // 把 e3 置 enabled:false → 启用出边只剩 e2,贯通超限 warning 消失
        JsonNode ok = Json.parse(tools.workflow_edge_update(d.id(), "e3", "{\"enabled\":false}"));
        assertThat(ok.path("error").isMissingNode()).isTrue();
        assertThat(warningsOf(ok)).noneMatch(w -> w.contains("贯通"));
    }

    // ══════════════════════ node_delete ══════════════════════

    @Test
    void nodeDeleteCascadesIncidentEdgesAndWarnsWhenStartGone() {
        Definition d = saveBase();
        JsonNode del = Json.parse(tools.workflow_node_delete(d.id(), "s"));
        assertThat(del.path("ok").asBoolean()).isTrue();
        assertThat(del.path("removedEdges").size()).isEqualTo(1);
        assertThat(del.path("removedEdges").get(0).asString()).isEqualTo("e1");
        assertThat(warningsOf(del)).anyMatch(w -> w.contains("start")); // 删唯一 start 的图级提示

        JsonNode g = Json.parse(tools.workflow_get(d.id()));
        assertThat(g.path("nodes").size()).isEqualTo(1);
        assertThat(g.path("edges").size()).isZero();

        assertThat(Json.parse(tools.workflow_node_delete(d.id(), "s"))
                .path("error").asString()).contains("NOT_FOUND");
    }

    // ══════════════════════ edge_add / edge_update / edge_delete ══════════════════════

    @Test
    void edgeAddAllowsDanglingEndpointsWarnsAndAutoAssignsId() {
        Definition d = saveBase();

        // 悬空边（from 指向不存在的节点——全量校验会拒,增量编辑放行 + warning）
        JsonNode r = Json.parse(tools.workflow_edge_add(d.id(),
                "{\"from\":\"ghost\",\"to\":\"c\",\"condition\":{\"type\":\"onSuccess\"}}"));
        assertThat(r.path("error").isMissingNode()).isTrue();
        assertThat(r.path("id").asString()).startsWith("we_"); // id 自动分配
        assertThat(warningsOf(r)).anyMatch(w -> w.contains("ghost"));

        // 显式 id 落盘读回;warnings 报的是<b>全图</b>当前状态——ghost 悬空边仍未修,继续提示
        JsonNode r2 = Json.parse(tools.workflow_edge_add(d.id(),
                "{\"id\":\"e9\",\"from\":\"s\",\"to\":\"c\"}"));
        assertThat(r2.path("id").asString()).isEqualTo("e9");
        assertThat(warningsOf(r2)).anyMatch(w -> w.contains("ghost"));
        JsonNode g = Json.parse(tools.workflow_get(d.id()));
        assertThat(g.path("edges").size()).isEqualTo(3);
    }

    @Test
    void edgeAddRejectsBadConditionAndDuplicateId() {
        Definition d = saveBase();
        // condition 参数缺失（outputEquals 无 text）
        JsonNode r = Json.parse(tools.workflow_edge_add(d.id(),
                "{\"id\":\"eA\",\"from\":\"s\",\"to\":\"c\",\"condition\":{\"type\":\"outputEquals\"}}"));
        assertThat(r.path("error").asString()).contains("局部校验失败");
        assertThat(r.path("details").get(0).asString()).contains("缺少 text");
        // 正则不可编译
        assertThat(Json.parse(tools.workflow_edge_add(d.id(),
                        "{\"id\":\"eB\",\"from\":\"s\",\"to\":\"c\","
                                + "\"condition\":{\"type\":\"outputMatches\",\"pattern\":\"(\"}}"))
                .path("details").get(0).asString()).contains("正则不可编译");
        // id 重复
        assertThat(Json.parse(tools.workflow_edge_add(d.id(), "{\"id\":\"e1\",\"from\":\"s\",\"to\":\"c\"}"))
                .path("error").asString()).contains("已存在");
        // 空参错误契约
        assertThat(Json.parse(tools.workflow_edge_add(d.id(), " "))
                .path("error").asString()).contains("edge 参数不能为空");
    }

    @Test
    void edgeUpdateMergesAndEdgeDeleteRemoves() {
        Definition d = saveBase();
        // 只 patch condition：from/to 保留
        JsonNode u = Json.parse(tools.workflow_edge_update(d.id(), "e1",
                "{\"condition\":{\"type\":\"exitCode\",\"value\":3}}"));
        assertThat(u.path("id").asString()).isEqualTo("e1");
        assertThat(u.path("edge").path("condition").path("type").asString()).isEqualTo("exitCode");
        assertThat(u.path("edge").path("condition").path("value").asLong()).isEqualTo(3);
        assertThat(u.path("edge").path("from").asString()).isEqualTo("s");
        assertThat(u.path("edge").path("to").asString()).isEqualTo("c");

        // condition 显式 null 清空 → 恒激活
        JsonNode u2 = Json.parse(tools.workflow_edge_update(d.id(), "e1", "{\"condition\":null}"));
        assertThat(u2.path("edge").has("condition")).isFalse();

        // 悬空 patch：from 指向不存在节点放行 + warning
        JsonNode u3 = Json.parse(tools.workflow_edge_update(d.id(), "e1", "{\"from\":\"ghost\"}"));
        assertThat(warningsOf(u3)).anyMatch(w -> w.contains("ghost"));

        assertThat(Json.parse(tools.workflow_edge_update(d.id(), "nope", "{}"))
                .path("error").asString()).contains("NOT_FOUND");

        JsonNode del = Json.parse(tools.workflow_edge_delete(d.id(), "e1"));
        assertThat(del.path("ok").asBoolean()).isTrue();
        assertThat(Json.parse(tools.workflow_get(d.id())).path("edges").size()).isZero();
        assertThat(Json.parse(tools.workflow_edge_delete(d.id(), "e1"))
                .path("error").asString()).contains("NOT_FOUND");
    }

    // ══════════════════════ 免全量校验 × 运行期兜底（端到端） ══════════════════════

    @Test
    void storeSavesIntermediateStateUncheckedAndNormalizes() {
        // 无 start 的中间态定义直接落盘（全量校验会拒）;normalize 仍生效（onError 缺省 supervisor）
        Definition draft = DefinitionValidatorTest.def(
                DefinitionValidatorTest.node("c", "command").command("echo"));
        Definition saved = store.saveDefinitionUnchecked("ws_edit", draft);
        assertThat(saved.id()).startsWith("wf_");
        assertThat(saved.onError()).isEqualTo(OnError.SUPERVISOR);
        assertThat(saved.schemaVersion()).isEqualTo(Definition.SCHEMA_VERSION);
        assertThat(store.getDefinition("ws_edit", saved.id())).isPresent();
        // upsert 语义与全量路径一致（updatedAt 维护由 saveDefinition 测试覆盖,此处验证可覆盖保存）
        Definition again = store.saveDefinitionUnchecked("ws_edit", saved.withId(saved.id()));
        assertThat(again.id()).isEqualTo(saved.id());
    }

    @Test
    void runStillRejectsBrokenIntermediateStateUntilFixed() throws Exception {
        Definition d = saveBase();
        // 增量编辑把定义改坏：缺 command 的命令节点 + 连边（编辑期全放行,只有 warning）
        JsonNode add = Json.parse(tools.workflow_node_add(d.id(), "{\"id\":\"bad\",\"type\":\"command\"}"));
        assertThat(warningsOf(add)).anyMatch(w -> w.contains("缺少 command"));
        assertThat(Json.parse(tools.workflow_edge_add(d.id(),
                        "{\"id\":\"e2\",\"from\":\"c\",\"to\":\"bad\"}"))
                .path("error").isMissingNode()).isTrue();

        // 运行入口全量校验兜底：拒绝并逐项回带
        JsonNode run = Json.parse(tools.workflow_run(d.id(), null, null));
        assertThat(run.path("error").asString()).contains("校验失败");
        assertThat(run.path("details").size()).isGreaterThanOrEqualTo(1);
        assertThat(run.path("details").get(0).asString()).contains("缺少 command");

        // 增量修复 → 同一定义直接可运行（done,三节点全执行）
        assertThat(Json.parse(tools.workflow_node_update(d.id(), "bad",
                        "{\"command\":\"echo fixed\"}"))
                .path("error").isMissingNode()).isTrue();
        JsonNode run2 = Json.parse(tools.workflow_run(d.id(), null, null));
        assertThat(run2.path("status").asString()).isEqualTo("done");
        assertThat(run2.path("nodes").size()).isEqualTo(3);
    }
}
