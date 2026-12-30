// ea: workflow_meta_update 工具测试（顶层元信息增量更新:合并语义/显式 null 清空+回落提示/平台字段与图结构不可触碰/meta 变更连带全量校验失败不落盘;桩注入不依赖 worker,§14.9 红线）
package dev.everyagent.plugin.workflow;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.nio.file.Path;
import java.util.List;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import dev.everyagent.contract.json.Json;
import dev.everyagent.plugin.api.exception.BadParamsException;
import dev.everyagent.plugin.api.model.ModelConfig;
import dev.everyagent.plugin.workflow.engine.WorkflowEngine;
import dev.everyagent.plugin.workflow.model.Definition;
import dev.everyagent.plugin.workflow.model.VariableDef;
import dev.everyagent.plugin.workflow.store.WorkflowStore;
import tools.jackson.databind.JsonNode;

/**
 * workflow_meta_update：顶层元信息（name/description/variables/agentConfigId/onError/
 * supervisor）的增量更新——合并语义与节点/边 patch 同族（给出覆盖、未提及保留、显式
 * null 清空、patch 内平台维护键忽略）；patch 携带 nodes/edges 直接报错；meta 变更连带
 * 全量校验（变量改名/删除影响 {{var}} 引用可达性），失败 {error, details} 不落盘。
 */
class WorkflowMetaUpdateToolTest {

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
        java.nio.file.Files.createDirectories(home.resolve("proj"));
        workspaces.register(home.resolve("proj"), "ws_meta");
        factory = new Fakes.FakeAgentFactory();
        services = new Fakes.FakeWorkerServices(workspaces, new Fakes.RealNativeExec(), factory,
                List.of(new ModelConfig("gpt5", "openai", "http://localhost", null, "gpt-5", null)));
        store = new WorkflowStore(workspaces);
        engine = new WorkflowEngine(store, services);
        Fakes.FakeTaskExec task = new Fakes.FakeTaskExec(
                home.resolve("workspaces"), "ws_meta", "t_meta_1", factory);
        tools = new WorkflowTools(store, engine,
                new WorkflowRunToolTest.TaskToolContext(task, workspaces));
    }

    /** 全量合法定义（start → command 引用 {{who}}），meta 更新的基线。 */
    private Definition saveBase() {
        return store.saveDefinition("ws_meta", DefinitionValidatorTest.withVariables(
                DefinitionValidatorTest.def(
                        DefinitionValidatorTest.node("s", "start"),
                        DefinitionValidatorTest.node("c", "command").command("echo hi-{{who}}"),
                        DefinitionValidatorTest.edge("e1", "s", "c")),
                new VariableDef("who", null, true, null, null)));
    }

    // ══════════════════════ 合并语义 + meta 投影 ══════════════════════

    @Test
    void metaUpdateMergesGivenFieldsKeepsGraphUntouched() {
        Definition d = saveBase();

        JsonNode r = Json.parse(tools.workflow_meta_update(d.id(), "{\"name\":\"发布流水线\","
                + "\"description\":\"每日构建\",\"onError\":\"askUser\",\"agentConfigId\":\"gpt5\"}"));
        assertThat(r.path("error").isMissingNode()).isTrue();
        assertThat(r.path("id").asString()).isEqualTo(d.id());

        // meta 投影：save 后读回（onError 取 patch 值）
        JsonNode meta = r.path("meta");
        assertThat(meta.path("name").asString()).isEqualTo("发布流水线");
        assertThat(meta.path("description").asString()).isEqualTo("每日构建");
        assertThat(meta.path("onError").asString()).isEqualTo("askUser");
        assertThat(meta.path("agentConfigId").asString()).isEqualTo("gpt5");
        assertThat(meta.path("variables").size()).isEqualTo(1); // 未提及 → 保留
        assertThat(meta.path("variables").get(0).path("name").asString()).isEqualTo("who");

        // 图结构未被触碰（nodes/edges 原样），图仍在原工作区
        JsonNode g = Json.parse(tools.workflow_get(d.id()));
        assertThat(g.path("nodes").size()).isEqualTo(2);
        assertThat(g.path("nodes").get(1).path("command").asString()).isEqualTo("echo hi-{{who}}");
        assertThat(g.path("edges").size()).isEqualTo(1);
        assertThat(g.path("workspaceId").asString()).isEqualTo("ws_meta");
        assertThat(g.path("schemaVersion").asInt()).isEqualTo(Definition.SCHEMA_VERSION);
    }

    @Test
    void metaUpdateVariablesReplacedWholesaleAndPlatformKeysIgnored() {
        Definition d = saveBase();

        // variables 数组整体替换（不做逐项合并;{{who}} 引用仍在——替换须保住已声明变量）
        JsonNode r = Json.parse(tools.workflow_meta_update(d.id(),
                "{\"variables\":[{\"name\":\"who\",\"label\":\"称呼\",\"required\":false},"
                        + "{\"name\":\"env\",\"label\":\"环境\",\"required\":false}]}"));
        assertThat(r.path("error").isMissingNode()).isTrue();
        assertThat(r.path("meta").path("variables").size()).isEqualTo(2);
        assertThat(r.path("meta").path("variables").get(1).path("name").asString()).isEqualTo("env");
        // required 已从 true 整体换成 false（非逐项合并的证明）
        assertThat(r.path("meta").path("variables").get(0).path("required").asBoolean()).isFalse();
        // 未提及的 name 保持基线（测试定义）
        assertThat(r.path("meta").path("name").asString()).isEqualTo("测试定义");

        // 平台维护键出现在 patch 里 → 一律忽略（id 定位、workspace/schema/时间戳不动）
        JsonNode r2 = Json.parse(tools.workflow_meta_update(d.id(),
                "{\"id\":\"wf_hack\",\"schemaVersion\":99,\"workspaceId\":\"ws_other\","
                        + "\"createdAt\":1,\"updatedAt\":2,\"name\":\"改名\"}"));
        assertThat(r2.path("id").asString()).isEqualTo(d.id());
        JsonNode g = Json.parse(tools.workflow_get(d.id()));
        assertThat(g.path("name").asString()).isEqualTo("改名");
        assertThat(g.path("workspaceId").asString()).isEqualTo("ws_meta");
        assertThat(g.path("schemaVersion").asInt()).isEqualTo(Definition.SCHEMA_VERSION);
        assertThat(g.path("createdAt").asLong()).isEqualTo(d.createdAt());
    }

    // ══════════════════════ 显式 null 清空 + 回落 warnings ══════════════════════

    @Test
    void metaUpdateExplicitNullClearsAndWarnsAboutFallbacks() {
        Definition d = saveBase();
        assertThat(Json.parse(tools.workflow_meta_update(d.id(),
                        "{\"agentConfigId\":\"gpt5\",\"onError\":\"askUser\","
                                + "\"supervisor\":{\"systemPrompt\":\"自定督导\"}}"))
                .path("error").isMissingNode()).isTrue();

        // 显式 null 清空三个回落型字段 → warnings 逐项提示生效值变化
        JsonNode r = Json.parse(tools.workflow_meta_update(d.id(),
                "{\"agentConfigId\":null,\"onError\":null,\"supervisor\":null}"));
        assertThat(r.path("error").isMissingNode()).isTrue();
        assertThat(r.path("meta").path("agentConfigId").asString()).isEmpty();
        assertThat(r.path("meta").path("onError").asString()).isEqualTo("supervisor"); // normalize 回落
        assertThat(r.path("meta").path("supervisor").size()).isZero();
        assertThat(r.path("warnings").size()).isEqualTo(3);
        assertThat(r.path("warnings").get(0).asString()).contains("supervisor");
        assertThat(r.path("warnings").get(1).asString()).contains("系统默认模型");
        assertThat(r.path("warnings").get(2).asString()).contains("默认模板");

        // 无清空动作的普通更新不带 warnings
        JsonNode r2 = Json.parse(tools.workflow_meta_update(d.id(), "{\"name\":\"发布流水线\"}"));
        assertThat(r2.has("warnings")).isFalse();
    }

    // ══════════════════════ 拒绝面：图结构键 / 非法取值 / 校验失败不落盘 ══════════════════════

    @Test
    void metaUpdateRejectsGraphKeysInvalidValuesAndValidationFailures() {
        Definition d = saveBase();

        // patch 携带 nodes/edges → 直接报错（图结构走增量编辑工具）
        assertThat(Json.parse(tools.workflow_meta_update(d.id(),
                        "{\"nodes\":[],\"name\":\"x\"}"))
                .path("error").asString()).contains("nodes/edges");

        // onError 非法取值 → 转换期报错
        assertThat(Json.parse(tools.workflow_meta_update(d.id(), "{\"onError\":\"bogus\"}"))
                .path("error").asString()).contains("onError");

        // 全量校验失败逐项回带，且不落盘
        JsonNode bad = Json.parse(tools.workflow_meta_update(d.id(), "{\"name\":\" \"}"));
        assertThat(bad.path("error").asString()).contains("校验失败");
        assertThat(bad.path("details").size()).isGreaterThanOrEqualTo(1);
        assertThat(bad.path("details").get(0).asString()).contains("name 不能为空");

        // 变量改名导致 {{who}} 引用悬空 → 全量校验连带拒绝
        JsonNode varRenamed = Json.parse(tools.workflow_meta_update(d.id(),
                "{\"variables\":[{\"name\":\"env\",\"label\":\"环境\"}]}"));
        assertThat(varRenamed.path("error").asString()).contains("校验失败");
        assertThat(varRenamed.path("details").toString()).contains("who");

        // 定义未被污染（失败操作不落盘）
        JsonNode g = Json.parse(tools.workflow_get(d.id()));
        assertThat(g.path("name").asString()).isEqualTo("测试定义");
        assertThat(g.path("variables").size()).isEqualTo(1);
        assertThat(g.path("variables").get(0).path("name").asString()).isEqualTo("who");

        // NOT_FOUND / 空参 / 非对象 patch
        assertThat(Json.parse(tools.workflow_meta_update("wf_nope", "{\"name\":\"x\"}"))
                .path("error").asString()).contains("NOT_FOUND");
        assertThat(Json.parse(tools.workflow_meta_update(d.id(), " "))
                .path("error").asString()).contains("patch 参数不能为空");
        assertThat(Json.parse(tools.workflow_meta_update(d.id(), "[1]"))
                .path("error").asString()).contains("JSON 对象");
        assertThatThrownBy(() -> tools.workflow_meta_update(null, "{}"))
                .isInstanceOf(BadParamsException.class);
    }

    @Test
    void metaUpdateKeepsRunningInstancesUnaffected() {
        // 定义/实例解耦：meta 更新不影响已存实例（实例持快照）——这里只验定义侧语义:
        // 更新前后 definition id 不变、运行仍可用（工具面回归的最小断言）
        Definition d = saveBase();
        assertThat(Json.parse(tools.workflow_meta_update(d.id(), "{\"name\":\"发布流水线\"}"))
                .path("error").isMissingNode()).isTrue();
        assertThat(store.getDefinition("ws_meta", d.id()).orElseThrow().name())
                .isEqualTo("发布流水线");
    }
}
