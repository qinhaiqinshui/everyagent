package dev.everyagent.plugin.workflow;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;

import org.junit.jupiter.api.Test;

import dev.everyagent.plugin.workflow.model.ConditionDef;
import dev.everyagent.plugin.workflow.model.Definition;
import dev.everyagent.plugin.workflow.model.EdgeDef;
import dev.everyagent.plugin.workflow.model.NodeDef;
import dev.everyagent.plugin.workflow.model.OnError;
import dev.everyagent.plugin.workflow.model.VariableDef;
import dev.everyagent.plugin.workflow.validate.DefinitionValidator;

/** 校验器逐规则测试（错误列表供 BAD_PARAMS 逐项回显）。 */
class DefinitionValidatorTest {

    // ── start 节点 ──

    @Test
    void missingStartIsError() {
        List<String> errors = DefinitionValidator.validate(def(
                node("n1", "command").command("echo hi"),
                edge("e1", "n1", "n1")));
        assertThat(errors).anyMatch(e -> e.contains("start"));
    }

    @Test
    void duplicateStartIsError() {
        List<String> errors = DefinitionValidator.validate(def(
                node("n1", "start"), node("n2", "start")));
        assertThat(errors).anyMatch(e -> e.contains("唯一"));
    }

    // ── 边引用 ──

    @Test
    void edgeToMissingNodeIsError() {
        List<String> errors = DefinitionValidator.validate(def(
                node("n1", "start"),
                edge("e1", "n1", "nX")));
        assertThat(errors).anyMatch(e -> e.contains("不存在(to)"));
    }

    @Test
    void edgeFromMissingNodeIsError() {
        List<String> errors = DefinitionValidator.validate(def(
                node("n1", "start"),
                edge("e1", "nX", "n1")));
        assertThat(errors).anyMatch(e -> e.contains("不存在(from)"));
    }

    // ── maxRuns ──

    @Test
    void maxRunsBoundsAreEnforced() {
        assertThat(DefinitionValidator.validate(def(node("n1", "start").maxRuns(0)))).isNotEmpty();
        assertThat(DefinitionValidator.validate(def(node("n1", "start").maxRuns(11)))).isNotEmpty();
        assertThat(DefinitionValidator.validate(def(node("n1", "start").maxRuns(1)))).isEmpty();
        assertThat(DefinitionValidator.validate(def(node("n1", "start").maxRuns(10)))).isEmpty();
        // 缺省合法（引擎按 1 处理）
        assertThat(DefinitionValidator.validate(def(node("n1", "start")))).isEmpty();
    }

    // ── joinMode 汇合屏障 ──

    @Test
    void joinModeValuesAreValidated() {
        // 未知取值报错（带节点定位）；null/""/none/all 全部合法
        assertThat(DefinitionValidator.validate(def(
                node("n1", "start"),
                node("n2", "command").command("echo hi").joinMode("sometimes"),
                edge("e1", "n1", "n2"))))
                .anyMatch(e -> e.contains("joinMode") && e.contains("n2"));
        for (String ok : new String[]{null, "", "none", "all"}) {
            Definition d = def(
                    node("n1", "start"),
                    node("n2", "command").command("echo hi").joinMode(ok),
                    edge("e1", "n1", "n2"));
            assertThat(DefinitionValidator.validate(d))
                    .as("joinMode=%s 应合法", ok).isEmpty();
        }
    }

    @Test
    void joinModeAllOnStartAndSingleInEdgeIsLenient() {
        // start 节点携带 all 宽松忽略（无入边，引擎等价 none）；入边数≤1 时 all 等价 none，不报错
        assertThat(DefinitionValidator.validate(def(node("n1", "start").joinMode("all"))))
                .isEmpty();
        assertThat(DefinitionValidator.validate(def(
                node("n1", "start"),
                node("n2", "command").command("echo hi").joinMode("all"),
                edge("e1", "n1", "n2"))))
                .isEmpty();
    }

    // ── 变量引用 ──

    @Test
    void varRefsMustBeDeclared() {
        Definition undeclared = def(
                node("n1", "start"),
                node("n2", "command").command("mkdir {{novelName}}"),
                node("n3", "ai").agent("gen").input("写《{{topic}}》"),
                edge("e1", "n1", "n2"), edge("e2", "n2", "n3"));
        List<String> errors = DefinitionValidator.validate(undeclared);
        assertThat(errors).anyMatch(e -> e.contains("{{novelName}}") && e.contains("command"));
        assertThat(errors).anyMatch(e -> e.contains("{{topic}}") && e.contains("input"));

        Definition declared = withVariables(undeclared,
                new VariableDef("novelName", null, true, null, null),
                new VariableDef("topic", null, false, null, null));
        assertThat(DefinitionValidator.validate(declared)).isEmpty();
    }

    @Test
    void unpairedDoubleBracesAreError() {
        // BUG-04a：{{ 缺配对 }} 不得静默按字面量输出——创建期即拒绝
        Definition unpaired = withVariables(def(
                node("n1", "start"),
                node("n2", "command").command("echo published={{topic}> done.txt"),
                node("n3", "ai").agent("gen").input("写 {{topic} 主题"),
                edge("e1", "n1", "n2"), edge("e2", "n2", "n3")),
                new VariableDef("topic", null, true, null, null));
        List<String> errors = DefinitionValidator.validate(unpaired);
        assertThat(errors).anyMatch(e -> e.contains("未配对") && e.contains("command"));
        assertThat(errors).anyMatch(e -> e.contains("未配对") && e.contains("input"));

        // 配对完整、多余单花括号（shell 花括号展开）不报
        Definition ok = withVariables(def(
                node("n1", "start"),
                node("n2", "command").command("echo {{topic}}} && echo {"),
                edge("e1", "n1", "n2")),
                new VariableDef("topic", null, true, null, null));
        assertThat(DefinitionValidator.validate(ok)).isEmpty();
    }

    // ── 命名会话线（agents 总表已删除：agent 名是 AI 节点自带引用） ──

    @Test
    void nodeAgentRefsNeedNoDeclaration() {
        // 会话线名只由 AI 节点引用，无集中声明——引用即可用
        Definition d = def(
                node("n1", "start"),
                node("n2", "ai").agent("writer"),
                node("n3", "ai").agent("reviewer"),
                node("n4", "ai").agent("writer"), // 多节点可复用同一条会话线
                edge("e1", "n1", "n2"), edge("e2", "n2", "n3"), edge("e3", "n3", "n4"));
        assertThat(DefinitionValidator.validate(d)).isEmpty();
    }

    @Test
    void normalizeKeepsNodeCarriedConfigAndFillsDefaults() {
        Definition d = def(
                node("n1", "start"),
                node("n2", "ai").agent("writer").modelConfigId("gpt5").systemPrompt("你是作者"));
        Definition normalized = DefinitionValidator.normalize(d);
        assertThat(normalized.nodesOrEmpty().get(1).systemPrompt()).isEqualTo("你是作者");
        assertThat(normalized.nodesOrEmpty().get(1).modelConfigId()).isEqualTo("gpt5");
        assertThat(normalized.onError()).isEqualTo(OnError.SUPERVISOR);
        assertThat(normalized.schemaVersion()).isEqualTo(1);
        assertThat(normalized.variablesOrEmpty()).isEmpty();
    }

    // ── 引用节点不得携带 systemPrompt（B3：定义节点是唯一事实源） ──

    @Test
    void referenceNodeWithSystemPromptIsError() {
        // 上游已有同名会话线（引用节点）携带 systemPrompt → 逐项报错，文案含定义节点定位
        Definition d = def(
                node("s1", "start"),
                node("d1", "ai").agent("writer").systemPrompt("你是作者"),
                node("r1", "ai").agent("writer").systemPrompt("API 直改塞进来的副本"),
                edge("e1", "s1", "d1"), edge("e2", "d1", "r1"));
        List<String> errors = DefinitionValidator.validate(d);
        assertThat(errors).hasSize(1);
        assertThat(errors.get(0)).contains("引用节点");
        assertThat(errors.get(0)).contains("systemPrompt");
        assertThat(errors.get(0)).contains("writer");
        assertThat(errors.get(0)).contains("d1"); // 定义节点定位
        assertThat(errors.get(0)).contains("r1"); // 引用节点定位
    }

    @Test
    void definingNodeWithSystemPromptIsValid() {
        // 定义节点（上游无同名持有者=首次使用）携带 systemPrompt 合法；下游另一条线的定义节点同理
        Definition d = def(
                node("s1", "start"),
                node("d1", "ai").agent("writer").systemPrompt("你是作者"),
                node("r1", "ai").agent("reviewer").systemPrompt("你是评审"),
                edge("e1", "s1", "d1"), edge("e2", "d1", "r1"));
        assertThat(DefinitionValidator.validate(d)).isEmpty();
    }

    @Test
    void blankDefiningPromptWithCleanReferencesIsValid() {
        // 反馈实测形态：定义节点 systemPrompt 为空（=该会话线无系统提示词）+ 全部引用节点不带
        Definition d = def(
                node("s1", "start"),
                node("d1", "ai").agent("reviewer"),
                node("r1", "ai").agent("reviewer"),
                node("r2", "ai").agent("reviewer"),
                edge("e1", "s1", "d1"), edge("e2", "d1", "r1"), edge("e3", "r1", "r2"));
        assertThat(DefinitionValidator.validate(d)).isEmpty();
    }

    @Test
    void referenceNodeBlankPromptIsTreatedAsAbsent() {
        // 空白 systemPrompt 视同未携带（非空非空白才触发）
        Definition d = def(
                node("s1", "start"),
                node("d1", "ai").agent("writer").systemPrompt("你是作者"),
                node("r1", "ai").agent("writer").systemPrompt("   "),
                edge("e1", "s1", "d1"), edge("e2", "d1", "r1"));
        assertThat(DefinitionValidator.validate(d)).isEmpty();
    }

    @Test
    void cycleReferenceNodeWithSystemPromptIsError() {
        // 环：近似拓扑序（visited 截断 + 列表序平局）下 d1 仍是「a」的定义节点，r1 是引用节点
        Definition d = def(
                node("s1", "start"),
                node("d1", "ai").agent("a").maxRuns(3),
                node("r1", "ai").agent("a").systemPrompt("环上引用自带").maxRuns(3),
                edge("e1", "s1", "d1"), edge("e2", "d1", "r1"), edge("e3", "r1", "d1"));
        List<String> errors = DefinitionValidator.validate(d);
        assertThat(errors).hasSize(1);
        assertThat(errors.get(0)).contains("引用节点");
        assertThat(errors.get(0)).contains("d1");
        assertThat(errors.get(0)).contains("r1");
    }

    @Test
    void cycleNodeThatIsItsOwnDefinitionMayCarryPrompt() {
        // 环近似：回边把定义节点自身带回它的上游集合，解析出的定义节点=本节点 → 仍是定义节点，
        // 携带 systemPrompt 合法（不误报、不要求清空）
        Definition d = def(
                node("s1", "start"),
                node("d1", "ai").agent("a").systemPrompt("唯一事实源").maxRuns(3),
                node("r1", "ai").agent("a").maxRuns(3),
                edge("e1", "s1", "d1"), edge("e2", "d1", "r1"), edge("e3", "r1", "d1"));
        assertThat(DefinitionValidator.validate(d)).isEmpty();
    }

    @Test
    void commandNodeSystemPromptIsIgnored() {
        // 现状保持：非 AI 节点携带 systemPrompt 无会话线语义，校验忽略（不改现状）
        Definition d = def(
                node("s1", "start"),
                node("c1", "command").command("echo hi").systemPrompt("被忽略"),
                edge("e1", "s1", "c1"));
        assertThat(DefinitionValidator.validate(d)).isEmpty();
    }

    // ── 循环允许 ──

    @Test
    void cyclesAreAllowed() {
        Definition cycle = def(
                node("n1", "start"),
                node("n2", "ai").agent("a").maxRuns(3),
                node("n3", "ai").agent("a").maxRuns(3),
                edge("e1", "n1", "n2"), edge("e2", "n2", "n3"), edge("e3", "n3", "n2"));
        assertThat(DefinitionValidator.validate(cycle)).isEmpty();
    }

    // ── 正则条件 ──

    @Test
    void outputMatchesPatternMustCompile() {
        Definition bad = def(
                node("n1", "start"),
                edge("e1", "n1", "n1", new ConditionDef("outputMatches", null, null, "[unclosed")));
        assertThat(DefinitionValidator.validate(bad)).anyMatch(e -> e.contains("正则不可编译"));

        Definition good = def(
                node("n1", "start"),
                edge("e1", "n1", "n1", new ConditionDef("outputMatches", null, null, "^ok.*$")));
        assertThat(DefinitionValidator.validate(good)).isEmpty();
    }

    @Test
    void conditionTypeAndParamsAreValidated() {
        // 未知类型
        assertThat(DefinitionValidator.validate(def(node("n1", "start"),
                edge("e1", "n1", "n1", new ConditionDef("sometimes", null, null, null)))))
                .anyMatch(e -> e.contains("condition.type 未知"));
        // exitCode 缺 value
        assertThat(DefinitionValidator.validate(def(node("n1", "start"),
                edge("e1", "n1", "n1", new ConditionDef("exitCode", null, null, null)))))
                .anyMatch(e -> e.contains("缺少 value"));
        // outputContains 缺 text
        assertThat(DefinitionValidator.validate(def(node("n1", "start"),
                edge("e1", "n1", "n1", new ConditionDef("outputContains", null, null, null)))))
                .anyMatch(e -> e.contains("缺少 text"));
        // outputEquals 缺 text
        assertThat(DefinitionValidator.validate(def(node("n1", "start"),
                edge("e1", "n1", "n1", new ConditionDef("outputEquals", null, null, null)))))
                .anyMatch(e -> e.contains("缺少 text"));
        // 合法参数
        assertThat(DefinitionValidator.validate(def(node("n1", "start"),
                edge("e1", "n1", "n1", new ConditionDef("outputContains", null, "成功", null)))))
                .isEmpty();
        assertThat(DefinitionValidator.validate(def(node("n1", "start"),
                edge("e1", "n1", "n1", new ConditionDef("outputEquals", null, "PASS", null)))))
                .isEmpty();
    }

    // ── 保留 agent 名 ──

    @Test
    void reservedAgentNamesAreRejected() {
        for (String reserved : new String[]{"supervisor", "meta", "events", "runs", "agents"}) {
            Definition referenced = def(
                    node("n1", "start"), node("n2", "ai").agent(reserved),
                    edge("e1", "n1", "n2"));
            assertThat(DefinitionValidator.validate(referenced))
                    .as("引用保留名 %s 应报错", reserved)
                    .anyMatch(e -> e.contains("保留名"));
        }
    }

    @Test
    void reservedNameCheckIsCaseInsensitiveForWindowsFs() {
        Definition d = def(node("n1", "start"), node("n2", "ai").agent("Supervisor"),
                edge("e1", "n1", "n2"));
        assertThat(DefinitionValidator.validate(d)).anyMatch(e -> e.contains("保留名"));
    }

    @Test
    void unsafeAgentNameIsRejected() {
        Definition d = def(node("n1", "start"), node("n2", "ai").agent("bad/name"),
                edge("e1", "n1", "n2"));
        assertThat(DefinitionValidator.validate(d)).anyMatch(e -> e.contains("agent 名不安全"));
    }

    // ── 结构完整性 ──

    @Test
    void duplicateNodeAndEdgeIdsAndUnknownTypeAreErrors() {
        List<String> errors = DefinitionValidator.validate(def(
                node("n1", "start"), node("n1", "ai"), node("n3", "magic"),
                edge("e1", "n1", "n1"), edge("e1", "n1", "n3")));
        assertThat(errors).anyMatch(e -> e.contains("节点 id 重复"));
        assertThat(errors).anyMatch(e -> e.contains("type 未知"));
        assertThat(errors).anyMatch(e -> e.contains("边 id 重复"));
    }

    @Test
    void commandNodeRequiresCommandText() {
        assertThat(DefinitionValidator.validate(def(node("n1", "command"))))
                .anyMatch(e -> e.contains("缺少 command"));
    }

    @Test
    void duplicateVariableNameIsError() {
        Definition d = withVariables(def(node("n1", "start")),
                new VariableDef("v", null, true, null, null),
                new VariableDef("v", null, false, null, null));
        assertThat(DefinitionValidator.validate(d)).anyMatch(e -> e.contains("变量名重复"));
    }

    @Test
    void blankNameIsError() {
        Definition d = new Definition(null, null, " ", null, null, null, null,
                null, null, null, null, List.of(node("n1", "start").def), null);
        assertThat(DefinitionValidator.validate(d)).anyMatch(e -> e.contains("name 不能为空"));
    }

    // ── 边数据传递（assigns / 边 input 模板）──

    @Test
    void edgeDataLoopDefinitionIsValid() {
        // 旗舰形态：n0→a→b→（回指 a ｜ →c）。e0/e1/e2 不同源边共写缺省 input 变量
        // （边 input=到达即写的路径指令，跨源合法）；aResult/bReport 为 assigns 具名
        // 载体（bReport 由 b 的两条出边写——同源多边，列表序后写覆盖合法）
        Definition d = withVariables(def(
                node("n0", "start"),
                node("a", "ai").agent("worker").maxRuns(3).input("{{input}}"),
                node("b", "ai").agent("reviewer").maxRuns(3).input("{{input}}"),
                node("c", "ai").agent("finisher").input("产物:{{aResult}}\n结论:{{bReport}}"),
                edge("e0", "n0", "a", null, null, new EdgeDef.EdgeInput(null, "任务:{{task}}")),
                edge("e1", "a", "b", null,
                        List.of(new EdgeDef.EdgeAssign("aResult", null)),
                        new EdgeDef.EdgeInput(null, "产物:\n{{aResult}}")),
                edge("e2", "b", "a", new ConditionDef("outputNotContains", null, "PASS", null),
                        List.of(new EdgeDef.EdgeAssign("bReport", null)),
                        new EdgeDef.EdgeInput(null, "报告:\n{{bReport}}\n请修复")),
                edge("e3", "b", "c", new ConditionDef("outputContains", null, "PASS", null),
                        List.of(new EdgeDef.EdgeAssign("bReport", null)), null)),
                new VariableDef("task", null, true, null, null));
        assertThat(DefinitionValidator.validate(d)).isEmpty();
    }

    @Test
    void edgeWrittenVarCollidingWithUserVarIsError() {
        Definition d = withVariables(def(
                node("n0", "start"),
                node("a", "command").command("echo hi"),
                node("b", "command").command("echo {{v}}"),
                edge("e1", "n0", "a"),
                edge("e2", "a", "b", null, List.of(new EdgeDef.EdgeAssign("v", null)), null)),
                new VariableDef("v", null, true, null, null));
        assertThat(DefinitionValidator.validate(d)).anyMatch(e -> e.contains("同名"));
    }

    @Test
    void assignsCrossSourceIsErrorButInputCrossSourceIsAllowed() {
        // assigns 跨源竞写（具名输出=实例级载体，并行无静态时序）→ 报错
        Definition assigns = def(
                node("n0", "start"),
                node("a", "command").command("echo a").maxRuns(3),
                node("b", "command").command("echo b").maxRuns(3),
                node("c", "command").command("echo {{v}}").maxRuns(3),
                edge("e1", "n0", "a"), edge("e2", "n0", "b"),
                edge("e3", "a", "c", null, List.of(new EdgeDef.EdgeAssign("v", null)), null),
                edge("e4", "b", "c", null, List.of(new EdgeDef.EdgeAssign("v", null)), null));
        assertThat(DefinitionValidator.validate(assigns))
                .anyMatch(e -> e.contains("assigns 变量") && e.contains("不同源"));
        // 边 input 跨源共写缺省 input（写入与目标触发耦合）→ 合法
        Definition inputs = def(
                node("n0", "start"),
                node("a", "command").command("echo a").maxRuns(3),
                node("b", "command").command("echo b").maxRuns(3),
                node("c", "command").command("echo {{input}}").maxRuns(3),
                edge("e1", "n0", "a"), edge("e2", "n0", "b"),
                edge("e3", "a", "c", null, null, new EdgeDef.EdgeInput(null, "来自A")),
                edge("e4", "b", "c", null, null, new EdgeDef.EdgeInput(null, "来自B")));
        assertThat(DefinitionValidator.validate(inputs)).isEmpty();
    }

    @Test
    void edgeTemplateRefsMustBeDeclaredAndUnpairedBracesAreError() {
        Definition undeclared = def(
                node("n0", "start"),
                node("a", "command").command("echo hi"),
                edge("e1", "n0", "a", null, null, new EdgeDef.EdgeInput(null, "引用 {{ghost}}")));
        assertThat(DefinitionValidator.validate(undeclared))
                .anyMatch(e -> e.contains("{{ghost}}") && e.contains("边 input 模板"));

        Definition unpaired = def(
                node("n0", "start"),
                node("a", "command").command("echo hi"),
                edge("e1", "n0", "a", null, null, new EdgeDef.EdgeInput(null, "引用 {{v}")));
        assertThat(DefinitionValidator.validate(unpaired))
                .anyMatch(e -> e.contains("未配对") && e.contains("边 input 模板"));
    }

    @Test
    void unreachableNodeVarReferenceIsError() {
        // a 的 assigns 写 v：y（a 下游）引用合法；x（与 a 并行的 b 下游）引用 → 时序
        // 不定的空值，创建期拒绝
        Definition d = def(
                node("n0", "start"),
                node("a", "command").command("echo a"),
                node("b", "command").command("echo b"),
                node("y", "command").command("echo ok:{{v}}"),
                node("x", "command").command("echo bad:{{v}}"),
                edge("e1", "n0", "a"), edge("e2", "n0", "b"),
                edge("e3", "a", "y", null, List.of(new EdgeDef.EdgeAssign("v", null)), null),
                edge("e4", "b", "x"));
        List<String> errors = DefinitionValidator.validate(d);
        assertThat(errors).hasSize(1);
        assertThat(errors.get(0)).contains("{{v}}").contains("上游");
    }

    @Test
    void unreachableEdgeTemplateVarIsError() {
        // 边模板在 from 完成时渲染：e5(a→x) 模板引用 b 写入的 w——a 完成时 b 未必完成 → 拒
        Definition d = def(
                node("n0", "start"),
                node("a", "command").command("echo a"),
                node("b", "command").command("echo b"),
                node("x", "command").command("echo x"),
                edge("e1", "n0", "a"), edge("e2", "n0", "b"),
                edge("e3", "b", "x", null, List.of(new EdgeDef.EdgeAssign("w", null)), null),
                edge("e4", "a", "x", null, null, new EdgeDef.EdgeInput(null, "用 {{w}}")));
        List<String> errors = DefinitionValidator.validate(d);
        assertThat(errors).hasSize(1);
        assertThat(errors.get(0)).contains("{{w}}").contains("上游");
    }

    @Test
    void edgeInputBlankTemplateAndUnknownAssignFromAreErrors() {
        Definition d = def(
                node("n0", "start"),
                node("a", "command").command("echo hi"),
                edge("e1", "n0", "a", null, List.of(new EdgeDef.EdgeAssign("v", "stdout")), null),
                edge("e2", "n0", "a", null, null, new EdgeDef.EdgeInput(null, "  ")));
        List<String> errors = DefinitionValidator.validate(d);
        assertThat(errors).anyMatch(e -> e.contains("from 未知"));
        assertThat(errors).anyMatch(e -> e.contains("模板不能为空"));
    }

    // ── 局部校验入口（节点/边维度增量编辑） ──

    @Test
    void validateNodeLocalChecksNodeOnlyRulesNotGraphRules() {
        // 结构硬错逐项上报（type 未知/maxRuns 越界/joinMode 未知/timeoutMs≤0/agent 保留名）
        NodeDef bad = new NodeDef("n", "transform", "n", null, null, null, 0L, 99, "supervisor",
                null, null, null, "maybe", null, null);
        List<String> errors = DefinitionValidator.validateNodeLocal(bad);
        assertThat(errors).anyMatch(e -> e.contains("type 未知"));
        assertThat(errors).anyMatch(e -> e.contains("maxRuns"));
        assertThat(errors).anyMatch(e -> e.contains("timeoutMs"));
        assertThat(errors).anyMatch(e -> e.contains("joinMode"));
        assertThat(errors).anyMatch(e -> e.contains("保留名"));
        // 骨架形态（缺 command/agent/问题模板）不是局部硬错——那是 nodeSemanticWarnings
        assertThat(DefinitionValidator.validateNodeLocal(
                DefinitionValidatorTest.node("c", "command").def)).isEmpty();
        assertThat(DefinitionValidator.validateNodeLocal(
                DefinitionValidatorTest.node("a", "ai").def)).isEmpty();
        // 语义缺失单独回报（文案与全量错误一致）
        assertThat(DefinitionValidator.nodeSemanticWarnings(
                DefinitionValidatorTest.node("c", "command").def))
                .anyMatch(w -> w.contains("缺少 command"));
        assertThat(DefinitionValidator.nodeSemanticWarnings(
                DefinitionValidatorTest.node("a", "ai").def))
                .anyMatch(w -> w.contains("agent"));
    }

    @Test
    void validateEdgeLocalChecksEdgeOnlyRulesNotGraphRules() {
        // from/to 指向不存在的节点不是局部错误（先连线后补节点合法）;结构错误照报
        EdgeDef bad = new EdgeDef("e", "ghost", "also-ghost",
                new ConditionDef("outputMatches", null, null, "("),
                List.of(new EdgeDef.EdgeAssign("有 空 格", "unknown")),
                new EdgeDef.EdgeInput("有 空 格", "x"));
        List<String> errors = DefinitionValidator.validateEdgeLocal(bad);
        assertThat(errors).anyMatch(e -> e.contains("正则不可编译"));
        assertThat(errors).anyMatch(e -> e.contains("assigns 变量名"));
        assertThat(errors).anyMatch(e -> e.contains("边 input 变量名"));
        assertThat(errors).noneMatch(e -> e.contains("不存在")); // 引用存在性是图级
        // from 白名单需 var 名先合法（错误链短路:var 不安全时不查 from）——独立构造
        EdgeDef badFrom = new EdgeDef("e3", "x", "y", null,
                List.of(new EdgeDef.EdgeAssign("v", "unknown")), null);
        assertThat(DefinitionValidator.validateEdgeLocal(badFrom))
                .anyMatch(e -> e.contains("assigns 的 from 未知"));
        // 纯路由边（悬空端点）通过
        assertThat(DefinitionValidator.validateEdgeLocal(new EdgeDef("e2", "x", "y", null))).isEmpty();
    }

    // ── askUser 询问节点 ──

    @Test
    void askUserNodeRequiresQuestionAndOptions() {
        List<String> errors = DefinitionValidator.validate(def(
                node("s", "start"),
                node("a", "askUser"),
                edge("e1", "s", "a")));
        assertThat(errors).anyMatch(e -> e.contains("问题模板") && e.contains("a"));
        assertThat(errors).anyMatch(e -> e.contains("候选选项") && e.contains("a"));
        // type 白名单已扩展到 askUser：合法形态零错误
        assertThat(DefinitionValidator.validate(def(
                node("s", "start"),
                node("a", "askUser").input("继续吗?").options(List.of("继续", "换方向")),
                edge("e1", "s", "a")))).isEmpty();
    }

    @Test
    void askUserBlankOptionIsError() {
        assertThat(DefinitionValidator.validate(def(
                node("s", "start"),
                node("a", "askUser").input("Q").options(List.of("A", " ")),
                edge("e1", "s", "a"))))
                .anyMatch(e -> e.contains("空白项"));
    }

    @Test
    void askUserAnswerVarRules() {
        // 名字不安全
        assertThat(DefinitionValidator.validate(def(
                node("s", "start"),
                node("a", "askUser").input("Q").options(List.of("A")).answerVar("有 空 格"),
                edge("e1", "s", "a"))))
                .anyMatch(e -> e.contains("answerVar"));
        // 合法 + 下游 {{var}} 引用可达（answerVar 注册为运行时写入源）
        assertThat(DefinitionValidator.validate(def(
                node("s", "start"),
                node("a", "askUser").input("Q").options(List.of("A")).answerVar("choice"),
                node("c", "command").command("echo {{choice}}"),
                edge("e1", "s", "a"),
                edge("e2", "a", "c"))))
                .isEmpty();
        // 与用户输入变量同名被拒
        assertThat(DefinitionValidator.validate(withVariables(def(
                node("s", "start"),
                node("a", "askUser").input("Q").options(List.of("A")).answerVar("v"),
                edge("e1", "s", "a")),
                new VariableDef("v", null, true, null, null))))
                .anyMatch(e -> e.contains("同名") && e.contains("v"));
        // 与边写入变量（assigns）同名被拒
        assertThat(DefinitionValidator.validate(def(
                node("s", "start"),
                node("b", "command").command("echo hi"),
                node("a", "askUser").input("Q").options(List.of("A")).answerVar("v"),
                edge("e1", "s", "b"),
                edge("e2", "b", "a", null, List.of(new EdgeDef.EdgeAssign("v", null)), null))))
                .anyMatch(e -> e.contains("answerVar") && e.contains("边写入"));
        // 多个询问节点共写同名 answerVar 被拒
        assertThat(DefinitionValidator.validate(def(
                node("s", "start"),
                node("a1", "askUser").input("Q1").options(List.of("A")).answerVar("v"),
                node("a2", "askUser").input("Q2").options(List.of("B")).answerVar("v"),
                edge("e1", "s", "a1"),
                edge("e2", "s", "a2"))))
                .anyMatch(e -> e.contains("answerVar") && e.contains("多个询问节点"));
    }

    // ── 禁用节点（enabled=false）──

    @Test
    void disabledNodeOutputVarUsedByEnabledDownstreamIsError() {
        // a 禁用，出边 assigns v，启用下游 b 引用 {{v}} → 拒（逐项提示先禁用下游节点）
        Definition d = def(
                node("n0", "start"),
                node("a", "command").command("echo a").enabled(false),
                node("b", "command").command("echo {{v}}"),
                edge("e1", "n0", "a"),
                edge("e2", "a", "b", null, List.of(new EdgeDef.EdgeAssign("v", null)), null));
        List<String> errors = DefinitionValidator.validate(d);
        assertThat(errors).hasSize(1);
        assertThat(errors.get(0)).contains("先禁用");
        assertThat(errors.get(0)).contains("b");
        assertThat(errors.get(0)).contains("{{v}}");
        assertThat(errors.get(0)).contains("a");
    }

    @Test
    void disabledNodeWithDisabledDownstreamIsValid() {
        // 下游引用方同样禁用 → 不存在空值消费,禁用链合法
        Definition d = def(
                node("n0", "start"),
                node("a", "command").command("echo a").enabled(false),
                node("b", "command").command("echo {{v}}").enabled(false),
                edge("e1", "n0", "a"),
                edge("e2", "a", "b", null, List.of(new EdgeDef.EdgeAssign("v", null)), null));
        assertThat(DefinitionValidator.validate(d)).isEmpty();
    }

    @Test
    void disabledNodeWithoutOutputVarsIsValid() {
        // 纯路由禁用节点（无 assigns/answerVar/派生变量）:无输出缺失面,禁用不受限
        Definition d = def(
                node("n0", "start"),
                node("a", "command").command("echo a").enabled(false),
                node("b", "command").command("echo b"),
                edge("e1", "n0", "a"), edge("e2", "a", "b"));
        assertThat(DefinitionValidator.validate(d)).isEmpty();
    }

    @Test
    void derivedEdgeInputVarCountsAsDisabledOutput() {
        // 派生变量级联：禁用节点出边 input 模板引用自身 assigns v 渲染写入 report——
        // 源头 v 缺失模板即渲染空/残缺值,下游引用 {{report}} 同样被拒
        Definition d = def(
                node("n0", "start"),
                node("a", "command").command("echo a").enabled(false),
                node("b", "command").command("echo {{report}}"),
                edge("e1", "n0", "a"),
                edge("e2", "a", "b", null, List.of(new EdgeDef.EdgeAssign("v", null)),
                        new EdgeDef.EdgeInput("report", "报告:{{v}}")));
        List<String> errors = DefinitionValidator.validate(d);
        assertThat(errors).hasSize(1);
        assertThat(errors.get(0)).contains("{{report}}");
        assertThat(errors.get(0)).contains("先禁用");
    }

    @Test
    void derivedVarWithOtherEnabledSourceIsExempt() {
        // 派生变量（边 input）允许跨源：禁用节点 a 的出边模板写缺省 input,启用分支 b
        // 的出边也写 input——input 仍有启用写入源,禁用 a 不构成缺失,不报
        Definition withOtherSource = def(
                node("n0", "start"),
                node("a", "command").command("echo a").enabled(false),
                node("b", "command").command("echo b"),
                node("c", "command").command("echo {{input}}").maxRuns(3),
                edge("e1", "n0", "a"), edge("e2", "n0", "b"),
                edge("e3", "a", "c", null, List.of(new EdgeDef.EdgeAssign("v", null)),
                        new EdgeDef.EdgeInput(null, "来自A:{{v}}")),
                edge("e4", "b", "c", null, null, new EdgeDef.EdgeInput(null, "来自B")));
        assertThat(DefinitionValidator.validate(withOtherSource)).isEmpty();
        // 对照：去掉启用源 e4 → input 只剩禁用源 a → 报 {{input}}
        Definition soleDisabledSource = def(
                node("n0", "start"),
                node("a", "command").command("echo a").enabled(false),
                node("c", "command").command("echo {{input}}"),
                edge("e1", "n0", "a"),
                edge("e3", "a", "c", null, List.of(new EdgeDef.EdgeAssign("v", null)),
                        new EdgeDef.EdgeInput(null, "来自A:{{v}}")));
        assertThat(DefinitionValidator.validate(soleDisabledSource))
                .anyMatch(e -> e.contains("{{input}}") && e.contains("先禁用"));
    }

    @Test
    void askUserAnswerVarOfDisabledNodeIsProtectedOutput() {
        // 禁用的 askUser:answerVar 是其输出,下游启用节点引用 → 拒
        Definition d = def(
                node("n0", "start"),
                node("a", "askUser").input("继续?").options(List.of("A")).answerVar("choice")
                        .enabled(false),
                node("b", "command").command("echo {{choice}}"),
                edge("e1", "n0", "a"), edge("e2", "a", "b"));
        List<String> errors = DefinitionValidator.validate(d);
        assertThat(errors).hasSize(1);
        assertThat(errors.get(0)).contains("{{choice}}");
        assertThat(errors.get(0)).contains("先禁用");
    }

    @Test
    void startNodeCannotBeDisabled() {
        Definition d = def(
                node("n0", "start").enabled(false),
                node("a", "command").command("echo a"),
                edge("e1", "n0", "a"));
        assertThat(DefinitionValidator.validate(d)).anyMatch(e -> e.contains("start 节点不可禁用"));
    }

    @Test
    void incomingEdgeTemplateOfEnabledNodeConsumingDisabledOutputIsError() {
        // 引用点含入边模板：b 的入边 from=启用节点 x,x 的边 input 模板引用禁用节点 a
        // 的 assigns v——e4 在 x 完成时渲染,v 缺失渲染空 → 按引用方 b 报
        // （from 即禁用节点自身的边不在此列——模板对源头变量的引用已按派生变量级联,
        // 不按入边引用点重复报）
        Definition d = def(
                node("n0", "start"),
                node("a", "command").command("echo a").enabled(false),
                node("x", "command").command("echo x"),
                node("b", "command").command("echo plain"),
                edge("e1", "n0", "a"),
                edge("e2", "n0", "x"),
                edge("e3", "a", "x", null, List.of(new EdgeDef.EdgeAssign("v", null)), null),
                edge("e4", "x", "b", null, null, new EdgeDef.EdgeInput(null, "指令:{{v}}")));
        List<String> errors = DefinitionValidator.validate(d);
        assertThat(errors).anyMatch(e -> e.contains("先禁用") && e.contains("b") && e.contains("{{v}}"));
    }

    @Test
    void disabledNodeSingularFlagDefaultsToEnabled() {
        // enabled 缺省/null/true 均为启用（存量定义零影响）
        assertThat(DefinitionValidator.validate(def(
                node("n0", "start"),
                node("a", "command").command("echo a"),
                edge("e1", "n0", "a")))).isEmpty();
        assertThat(DefinitionValidator.validate(def(
                node("n0", "start"),
                node("a", "command").command("echo a").enabled(null),
                edge("e1", "n0", "a")))).isEmpty();
        assertThat(DefinitionValidator.validate(def(
                node("n0", "start"),
                node("a", "command").command("echo a").enabled(true),
                edge("e1", "n0", "a")))).isEmpty();
    }

    // ── 禁用节点的贯通出边唯一性（边 enabled 开关）──

    @Test
    void disabledNodeWithMultipleEnabledOutEdgesIsError() {
        // 禁用节点 a 有 2 条启用出边 → 拒（提示禁用/删除多余出边,仅留一条贯通边）
        Definition d = def(
                node("n0", "start"),
                node("a", "command").command("echo a").enabled(false),
                node("b1", "command").command("echo b1"),
                node("b2", "command").command("echo b2"),
                edge("e1", "n0", "a"),
                edge("e2", "a", "b1"),
                edge("e3", "a", "b2"));
        List<String> errors = DefinitionValidator.validate(d);
        assertThat(errors).hasSize(1);
        assertThat(errors.get(0)).contains("2 条启用的出边");
        assertThat(errors.get(0)).contains("e2");
        assertThat(errors.get(0)).contains("e3");
        assertThat(errors.get(0)).contains("贯通");
    }

    @Test
    void disabledNodeWithSingleEnabledOutEdgeAmongDisabledIsValid() {
        // 3 条出边中 2 条禁用（enabled:false）→ 只剩一条贯通边,合法
        Definition d = def(
                node("n0", "start"),
                node("a", "command").command("echo a").enabled(false),
                node("b1", "command").command("echo b1"),
                node("b2", "command").command("echo b2"),
                node("b3", "command").command("echo b3"),
                edge("e1", "n0", "a"),
                edge("e2", "a", "b1"),
                new EdgeDef("e3", "a", "b2", null, null, null, Boolean.FALSE),
                new EdgeDef("e4", "a", "b3", null, null, null, Boolean.FALSE));
        assertThat(DefinitionValidator.validate(d)).isEmpty();
    }

    @Test
    void disabledNodeWithZeroEnabledOutEdgesIsValid() {
        // 出边全部禁用 = 分支整体停用（下游不可达是显式建模意图）,不拦
        Definition d = def(
                node("n0", "start"),
                node("a", "command").command("echo a").enabled(false),
                node("b1", "command").command("echo b1"),
                edge("e1", "n0", "a"),
                new EdgeDef("e2", "a", "b1", null, null, null, Boolean.FALSE));
        assertThat(DefinitionValidator.validate(d)).isEmpty();
    }

    @Test
    void enabledNodeWithDisabledOutEdgeIsValid() {
        // 启用节点带禁用出边（纯路由,无变量面）合法;启用节点仍可有多条启用出边
        Definition d = def(
                node("n0", "start"),
                node("a", "command").command("echo a"),
                node("b1", "command").command("echo b1"),
                node("b2", "command").command("echo b2"),
                edge("e1", "n0", "a"),
                edge("e2", "a", "b1"),
                new EdgeDef("e3", "a", "b2", null, null, null, Boolean.FALSE));
        assertThat(DefinitionValidator.validate(d)).isEmpty();
    }

    @Test
    void disabledEdgeWriteVarIsNotDeclaredForConsumers() {
        // 禁用边的 assigns 变量不作为有效写入源：下游启用节点引用 {{v}} → 「未声明」
        // （声明放行会变成运行时静默空串）;对照：该边恢复启用后合法
        Definition d = def(
                node("n0", "start"),
                node("a", "command").command("echo a"),
                node("b", "command").command("echo {{v}}"),
                edge("e1", "n0", "a"),
                new EdgeDef("e2", "a", "b", null, List.of(new EdgeDef.EdgeAssign("v", null)),
                        null, Boolean.FALSE));
        List<String> errors = DefinitionValidator.validate(d);
        assertThat(errors).anyMatch(e -> e.contains("{{v}}") && e.contains("未声明"));
        // 同一图、边恢复启用 → 合法
        Definition enabled = def(
                node("n0", "start"),
                node("a", "command").command("echo a"),
                node("b", "command").command("echo {{v}}"),
                edge("e1", "n0", "a"),
                edge("e2", "a", "b", null, List.of(new EdgeDef.EdgeAssign("v", null)), null));
        assertThat(DefinitionValidator.validate(enabled)).isEmpty();
    }

    @Test
    void disabledNodeOutputVarOnlyOnDisabledEdgeIsNotProtectedOutput() {
        // 禁用节点的输出变量集只统计启用出边：变量只在禁用出边上 assigns 时,
        // 下游引用按「未声明」报（写入源已过滤禁用边）,不再叠加「先禁用下游」双报
        Definition d = def(
                node("n0", "start"),
                node("a", "command").command("echo a").enabled(false),
                node("b", "command").command("echo {{v}}"),
                edge("e1", "n0", "a"),
                new EdgeDef("e2", "a", "b", null, List.of(new EdgeDef.EdgeAssign("v", null)),
                        null, Boolean.FALSE));
        List<String> errors = DefinitionValidator.validate(d);
        assertThat(errors).anyMatch(e -> e.contains("{{v}}") && e.contains("未声明"));
        assertThat(errors).noneMatch(e -> e.contains("先禁用"));
    }

    @Test
    void disabledEdgeSelfReferencingTemplateIsValid() {
        // 用户场景回归（wf_z3y1 禁用 e87 报「{{rewriteRpt}} 引用了未声明的变量」）：
        // 禁用节点链上回指修复边（from→to 均禁用,assigns 捕获探针输出 vRpt、模板
        // 引用 {{vRpt}} 定向修复指令）置 enabled:false → 模板运行时永不渲染,
        // 其内部自引用不按「未声明」报——整图校验通过,可保存
        Definition d = def(
                node("n0", "start"),
                node("snap", "command").command("echo snap"),
                node("rw", "ai").agent("style").input("{{rwIn}}").enabled(false),
                node("c-rw", "command").command("probe").enabled(false),
                node("clean", "command").command("echo clean").enabled(false),
                edge("e1", "n0", "snap"),
                edge("e2", "snap", "rw", null, null, new EdgeDef.EdgeInput("rwIn", "任务指令")),
                edge("e3", "rw", "c-rw"),
                edge("e4", "c-rw", "clean"),
                new EdgeDef("e5", "c-rw", "rw",
                        new ConditionDef("outputContains", null, "ROUTE=RETRY", null),
                        List.of(new EdgeDef.EdgeAssign("rwRpt", null)),
                        new EdgeDef.EdgeInput("rwIn",
                                "校验不通过:\n{{rwRpt}}\n请修复"), Boolean.FALSE));
        assertThat(DefinitionValidator.validate(d)).isEmpty();
    }

    @Test
    void enabledEdgeSelfReferencingTemplateStillChecked() {
        // 对照：同图回指边未禁用（启用）→ 模板会渲染,引用自身 assigns 变量合法
        // （同边 assigns 先写后渲染,声明与可达性均过）——存量行为不变
        Definition d = def(
                node("n0", "start"),
                node("snap", "command").command("echo snap"),
                node("rw", "ai").agent("style").input("{{rwIn}}"),
                node("c-rw", "command").command("probe"),
                edge("e1", "n0", "snap"),
                edge("e2", "snap", "rw", null, null, new EdgeDef.EdgeInput("rwIn", "任务指令")),
                edge("e3", "rw", "c-rw"),
                edge("e4", "c-rw", "rw",
                        new ConditionDef("outputContains", null, "ROUTE=RETRY", null),
                        List.of(new EdgeDef.EdgeAssign("rwRpt", null)),
                        new EdgeDef.EdgeInput("rwIn", "校验不通过:\n{{rwRpt}}\n请修复")));
        assertThat(DefinitionValidator.validate(d)).isEmpty();
    }

    @Test
    void disabledNodeTemplateNotCheckedButEnabledCounterpartIs() {
        // 禁用即摘除（引用豁免）：禁用节点 input 引用只由禁用边写入的变量——
        // 节点不执行、模板不渲染,不报「未声明」;对照：同图节点启用 → 照常报
        // （运行时会渲染为空,创建期拦截）
        Definition disabled = def(
                node("n0", "start"),
                node("a", "command").command("echo a").enabled(false),
                node("b", "command").command("echo b").enabled(false),
                edge("e1", "n0", "a"),
                new EdgeDef("e2", "a", "b", null, List.of(new EdgeDef.EdgeAssign("v", null)),
                        null, Boolean.FALSE));
        assertThat(DefinitionValidator.validate(disabled)).isEmpty();
        Definition enabled = def(
                node("n0", "start"),
                node("a", "command").command("echo a"),
                node("b", "command").command("echo {{v}}"),
                edge("e1", "n0", "a"),
                new EdgeDef("e2", "a", "b", null, List.of(new EdgeDef.EdgeAssign("v", null)),
                        null, Boolean.FALSE));
        assertThat(DefinitionValidator.validate(enabled))
                .anyMatch(e -> e.contains("{{v}}") && e.contains("未声明"));
    }

    @Test
    void disabledInboundEdgeTemplateIsNotAnOutputConsumer() {
        // 禁用节点的入边若本身已禁用,其模板永不渲染——不作为引用点报「先禁用下游」
        // （对照既有用例 incomingEdgeTemplateOfEnabledNodeConsumingDisabledOutputIsError
        // 的启用入边口径）
        Definition d = def(
                node("n0", "start"),
                node("a", "command").command("echo a").enabled(false),
                node("x", "command").command("echo x"),
                node("b", "command").command("echo plain").enabled(false),
                edge("e1", "n0", "a"),
                edge("e2", "n0", "x"),
                edge("e3", "a", "x", null, List.of(new EdgeDef.EdgeAssign("v", null)), null),
                new EdgeDef("e4", "x", "b", null, null,
                        new EdgeDef.EdgeInput(null, "指令:{{v}}"), Boolean.FALSE));
        assertThat(DefinitionValidator.validate(d)).isEmpty();
    }

    // ── 会话继承（fork / inheritAgent）──

    @Test
    void forkWithUpstreamAgentLineIsValid() {
        Definition d = def(
                node("s", "start"),
                node("a", "ai").agent("base").systemPrompt("你是基础 agent"),
                node("b", "ai").agent("fork1").inheritAgent("base").input("做分叉任务"),
                edge("e1", "s", "a"),
                edge("e2", "a", "b"));
        assertThat(DefinitionValidator.validate(d)).isEmpty();
    }

    @Test
    void forkSourceMustBeUpstreamAgentLine() {
        Definition d = def(
                node("s", "start"),
                node("a", "ai").agent("base"),
                node("b", "ai").agent("fork1").inheritAgent("ghost"),
                edge("e1", "s", "a"),
                edge("e2", "a", "b"));
        assertThat(DefinitionValidator.validate(d))
                .anyMatch(e -> e.contains("不是该节点上游的会话线"));
    }

    @Test
    void forkRejectsOwnAgentNameAndSystemPrompt() {
        // agent 与 inheritAgent 同名：同名即变成「引用上游已有线」，fork 语义无从谈起
        Definition same = def(
                node("s", "start"),
                node("a", "ai").agent("base"),
                node("b", "ai").agent("base").inheritAgent("base"),
                edge("e1", "s", "a"),
                edge("e2", "a", "b"));
        assertThat(DefinitionValidator.validate(same)).anyMatch(e -> e.contains("同名"));
        // 继承节点禁配 systemPrompt（强制随源线根，保前缀缓存）
        Definition sp = def(
                node("s", "start"),
                node("a", "ai").agent("base").systemPrompt("根提示词"),
                node("b", "ai").agent("fork1").inheritAgent("base").systemPrompt("自带提示词"),
                edge("e1", "s", "a"),
                edge("e2", "a", "b"));
        assertThat(DefinitionValidator.validate(sp))
                .anyMatch(e -> e.contains("不允许携带 systemPrompt"));
    }

    @Test
    void forkOnlyOnAiNodesAndNameMustBeSafe() {
        Definition d = def(
                node("s", "start"),
                node("a", "ai").agent("base"),
                node("c", "command").command("echo hi").inheritAgent("base"),
                edge("e1", "s", "a"),
                edge("e2", "a", "c"));
        assertThat(DefinitionValidator.validate(d)).anyMatch(e -> e.contains("仅 AI 节点"));

        Definition unsafe = def(
                node("s", "start"),
                node("a", "ai").agent("base"),
                node("b", "ai").agent("fork1").inheritAgent("不安全 名"),
                edge("e1", "s", "a"),
                edge("e2", "a", "b"));
        assertThat(DefinitionValidator.validate(unsafe)).anyMatch(e -> e.contains("不安全"));
    }

    @Test
    void forkChainLoopIsRejected() {
        // 环图上 a/b 互为上下游（线名互相可达），但继承链 a→b→a 打结即拒
        Definition d = def(
                node("s", "start"),
                node("a", "ai").agent("la").inheritAgent("lb"),
                node("b", "ai").agent("lb").inheritAgent("la"),
                edge("e1", "s", "a"),
                edge("e2", "a", "b"),
                edge("e3", "b", "a"));
        assertThat(DefinitionValidator.validate(d)).anyMatch(e -> e.contains("继承链成环"));
    }

    @Test
    void forkChainThroughTwoLevelsIsValid() {
        // 链式继承合法：c fork b、b fork a（c 到手 = a+b 全史物化）
        Definition d = def(
                node("s", "start"),
                node("a", "ai").agent("base").systemPrompt("根"),
                node("b", "ai").agent("mid").inheritAgent("base").input("中段"),
                node("c", "ai").agent("leaf").inheritAgent("mid").input("末段"),
                edge("e1", "s", "a"),
                edge("e2", "a", "b"),
                edge("e3", "b", "c"));
        assertThat(DefinitionValidator.validate(d)).isEmpty();
    }

    // ── 构造工具（可变测试桩，build 前可再补字段）──

        /** NodeDef 的测试用可变包装（record 不可变,链式补字段用）。
         *  <b>全部方法走 canonical 17 参同构重建</b>——兼容构造器会静默清掉
         *  enabled/inheritAgent 槽位,链式调用中途即丢字段（已踩坑:fork 测试全挂）。 */
        static final class N {
        final NodeDef def;

        private N(NodeDef def) {
            this.def = def;
        }

        N command(String c) {
            return new N(new NodeDef(def.id(), def.type(), def.name(), def.x(), def.y(),
                    c, def.timeoutMs(), def.maxRuns(), def.agent(), def.modelConfigId(), def.input(),
                    def.systemPrompt(), def.joinMode(), def.options(), def.answerVar(),
                    def.enabled(), def.inheritAgent()));
        }

        N timeoutMs(Long t) {
            return new N(new NodeDef(def.id(), def.type(), def.name(), def.x(), def.y(),
                    def.command(), t, def.maxRuns(), def.agent(), def.modelConfigId(), def.input(),
                    def.systemPrompt(), def.joinMode(), def.options(), def.answerVar(),
                    def.enabled(), def.inheritAgent()));
        }

        N input(String i) {
            return new N(new NodeDef(def.id(), def.type(), def.name(), def.x(), def.y(),
                    def.command(), def.timeoutMs(), def.maxRuns(), def.agent(), def.modelConfigId(), i,
                    def.systemPrompt(), def.joinMode(), def.options(), def.answerVar(),
                    def.enabled(), def.inheritAgent()));
        }

        N agent(String a) {
            return new N(new NodeDef(def.id(), def.type(), def.name(), def.x(), def.y(),
                    def.command(), def.timeoutMs(), def.maxRuns(), a, def.modelConfigId(), def.input(),
                    def.systemPrompt(), def.joinMode(), def.options(), def.answerVar(),
                    def.enabled(), def.inheritAgent()));
        }

        N modelConfigId(String m) {
            return new N(new NodeDef(def.id(), def.type(), def.name(), def.x(), def.y(),
                    def.command(), def.timeoutMs(), def.maxRuns(), def.agent(), m, def.input(),
                    def.systemPrompt(), def.joinMode(), def.options(), def.answerVar(),
                    def.enabled(), def.inheritAgent()));
        }

        N systemPrompt(String s) {
            return new N(new NodeDef(def.id(), def.type(), def.name(), def.x(), def.y(),
                    def.command(), def.timeoutMs(), def.maxRuns(), def.agent(), def.modelConfigId(),
                    def.input(), s, def.joinMode(), def.options(), def.answerVar(),
                    def.enabled(), def.inheritAgent()));
        }

        N maxRuns(Integer m) {
            return new N(new NodeDef(def.id(), def.type(), def.name(), def.x(), def.y(),
                    def.command(), def.timeoutMs(), m, def.agent(), def.modelConfigId(), def.input(),
                    def.systemPrompt(), def.joinMode(), def.options(), def.answerVar(),
                    def.enabled(), def.inheritAgent()));
        }

        N joinMode(String j) {
            return new N(new NodeDef(def.id(), def.type(), def.name(), def.x(), def.y(),
                    def.command(), def.timeoutMs(), def.maxRuns(), def.agent(), def.modelConfigId(),
                    def.input(), def.systemPrompt(), j, def.options(), def.answerVar(),
                    def.enabled(), def.inheritAgent()));
        }

        N options(java.util.List<String> o) {
            return new N(new NodeDef(def.id(), def.type(), def.name(), def.x(), def.y(),
                    def.command(), def.timeoutMs(), def.maxRuns(), def.agent(), def.modelConfigId(),
                    def.input(), def.systemPrompt(), def.joinMode(), o, def.answerVar(),
                    def.enabled(), def.inheritAgent()));
        }

        N answerVar(String v) {
            return new N(new NodeDef(def.id(), def.type(), def.name(), def.x(), def.y(),
                    def.command(), def.timeoutMs(), def.maxRuns(), def.agent(), def.modelConfigId(),
                    def.input(), def.systemPrompt(), def.joinMode(), def.options(), v,
                    def.enabled(), def.inheritAgent()));
        }

        N enabled(Boolean e) {
            return new N(new NodeDef(def.id(), def.type(), def.name(), def.x(), def.y(),
                    def.command(), def.timeoutMs(), def.maxRuns(), def.agent(), def.modelConfigId(),
                    def.input(), def.systemPrompt(), def.joinMode(), def.options(), def.answerVar(),
                    e, def.inheritAgent()));
        }

        N inheritAgent(String src) {
            return new N(new NodeDef(def.id(), def.type(), def.name(), def.x(), def.y(),
                    def.command(), def.timeoutMs(), def.maxRuns(), def.agent(), def.modelConfigId(),
                    def.input(), def.systemPrompt(), def.joinMode(), def.options(), def.answerVar(),
                    def.enabled(), src));
        }
    }

    static N node(String id, String type) {
        return new N(new NodeDef(id, type, id, 0.0, 0.0, null, null, null, null, null, null, null, null));
    }

    static EdgeDef edge(String id, String from, String to) {
        return new EdgeDef(id, from, to, null);
    }

    static EdgeDef edge(String id, String from, String to, ConditionDef cond) {
        return new EdgeDef(id, from, to, cond);
    }

    static EdgeDef edge(String id, String from, String to, ConditionDef cond,
            List<EdgeDef.EdgeAssign> assigns, EdgeDef.EdgeInput input) {
        return new EdgeDef(id, from, to, cond, assigns, input);
    }

    static Definition def(Object... parts) {
        List<NodeDef> nodes = new java.util.ArrayList<>();
        List<EdgeDef> edges = new java.util.ArrayList<>();
        for (Object p : parts) {
            if (p instanceof N n) {
                nodes.add(n.def);
            } else if (p instanceof EdgeDef e) {
                edges.add(e);
            }
        }
        return new Definition(null, null, "测试定义", null, "w_test", null, null,
                null, null, null, null, nodes, edges);
    }

    static Definition withVariables(Definition d, VariableDef... vars) {
        return new Definition(d.schemaVersion(), d.id(), d.name(), d.description(), d.workspaceId(),
                d.createdAt(), d.updatedAt(), List.of(vars), d.agentConfigId(), d.onError(), d.supervisor(),
                d.nodes(), d.edges());
    }

    static Definition withAgentConfigId(Definition d, String agentConfigId) {
        return new Definition(d.schemaVersion(), d.id(), d.name(), d.description(), d.workspaceId(),
                d.createdAt(), d.updatedAt(), d.variables(), agentConfigId, d.onError(), d.supervisor(),
                d.nodes(), d.edges());
    }
}
