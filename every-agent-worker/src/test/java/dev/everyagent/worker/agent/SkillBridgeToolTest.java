package dev.everyagent.worker.agent;

import dev.everyagent.contract.json.Json;
import dev.everyagent.plugin.api.execution.ExecContext;
import dev.everyagent.plugin.api.spi.ToolContext;
import dev.everyagent.plugin.api.spi.ToolProvider;
import dev.everyagent.worker.config.WorkerProperties;
import dev.everyagent.worker.plugin.registry.AdvisorProviderRegistry;
import dev.everyagent.worker.plugin.registry.ToolProviderRegistry;
import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.ai.model.tool.ToolCallingManager;
import org.springframework.ai.openai.OpenAiChatOptions;
import org.springframework.ai.tool.ToolCallback;
import org.springframework.ai.tool.definition.ToolDefinition;
import org.springframework.ai.tool.metadata.ToolMetadata;
import reactor.core.publisher.Flux;
import tools.jackson.databind.JsonNode;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * 常驻桥接工具 {@code run_tool}(SkillBridgeTool)单测:
 * <ul>
 *   <li><b>工具定义</b>:名/描述/入参 schema(required 含 tool、properties 形态);</li>
 *   <li><b>转发语义</b>:hidden 池命中转发(参数 JSON 与 ToolContext 透传、结果回传)、
 *       常规池宽容转发、未命中报错附池内清单、漏嵌 arguments 顶层平铺、缺省空参转发、
 *       字符串形态 arguments 二次解析;</li>
 *   <li><b>装配接入</b>:AgentBuilder.build() 后桥接器在 entity.tools 末尾且进请求工具
 *       定义;REMOVE(子 agent 禁递归形态)后桥接快照不含被删工具。</li>
 * </ul>
 */
class SkillBridgeToolTest {

    // ── 测试设施 ──

    /** 记录型最小工具回调桩:记参数 JSON 与 ToolContext,返回固定串。 */
    private static final class RecordingCallback implements ToolCallback {

        final String name;
        final String returns;
        String lastInput;
        org.springframework.ai.chat.model.ToolContext lastContext;
        int calls;

        RecordingCallback(String name, String returns) {
            this.name = name;
            this.returns = returns;
        }

        @Override public ToolDefinition getToolDefinition() {
            return ToolDefinition.builder().name(name).description("test")
                    .inputSchema("{\"type\":\"object\"}").build();
        }

        @Override public ToolMetadata getToolMetadata() {
            return ToolMetadata.builder().build();
        }

        @Override public String call(String toolInput) {
            throw new UnsupportedOperationException();
        }

        @Override public String call(String toolInput,
                org.springframework.ai.chat.model.ToolContext toolContext) {
            calls++;
            lastInput = toolInput;
            lastContext = toolContext;
            return returns;
        }
    }

    /** 一个常规工具 + 两个 hidden 工具的 provider(同 HiddenToolsTest 形态)。 */
    private static final class MixedProvider implements ToolProvider {

        final RecordingCallback regular = new RecordingCallback("fs_read", "R");
        final RecordingCallback hiddenA = new RecordingCallback("run_agent", "A-pool");
        final RecordingCallback hiddenB = new RecordingCallback("list_agents", "B-pool");

        @Override public String pluginId() { return "test"; }

        @Override public List<ToolCallback> createTools(ToolContext ctx) {
            return List.of(regular);
        }

        @Override public List<ToolCallback> createHiddenTools(ToolContext ctx) {
            return List.of(hiddenA, hiddenB);
        }
    }

    private static org.springframework.ai.chat.model.ToolContext toolContext() {
        return new org.springframework.ai.chat.model.ToolContext(Map.of("k1", "v1", "k2", "v2"));
    }

    private static AgentBuilder agentBuilder(ToolProviderRegistry tools, WorkerProperties props) {
        return new AgentBuilder(tools, new AdvisorProviderRegistry(),
                mock(ToolCallingManager.class), props,
                null, null, null, null, null, null, mock(AgentRunner.class));
    }

    private static ExecContext exec() {
        ExecContext exec = mock(ExecContext.class);
        when(exec.workspaceRoot()).thenReturn(null); // 跳过沙箱路径注册
        when(exec.agents()).thenReturn(new HashMap<>());
        when(exec.emitter()).thenReturn(e -> 1L);
        return exec;
    }

    private static ChatModel chatModel() {
        ChatModel model = mock(ChatModel.class);
        when(model.getOptions()).thenReturn(OpenAiChatOptions.builder().build());
        return model;
    }

    /** ChatClient 深桩:捕获 prompt 并返回立即完成的流(同 HiddenToolsTest 形态)。 */
    private static ChatClient capturingChatClient(List<Prompt> captured) {
        ChatClient chatClient = mock(ChatClient.class);
        ChatClient.ChatClientRequestSpec spec = mock(ChatClient.ChatClientRequestSpec.class);
        ChatClient.StreamResponseSpec stream = mock(ChatClient.StreamResponseSpec.class);
        when(chatClient.prompt(any(Prompt.class))).thenAnswer(inv -> {
            captured.add(inv.getArgument(0));
            return spec;
        });
        when(spec.stream()).thenReturn(stream);
        when(stream.chatClientResponse()).thenReturn(Flux.empty());
        return chatClient;
    }

    private static List<String> requestToolNames(Prompt prompt) {
        OpenAiChatOptions options = (OpenAiChatOptions) prompt.getOptions();
        return options.getToolCallbacks().stream()
                .map(tc -> tc.getToolDefinition().name()).toList();
    }

    /** 从常规/hidden 池构造桥接器(快照语义与 AgentBuilder.build() 同口径)。 */
    private static SkillBridgeTool bridge(Map<String, ToolCallback> hidden, List<ToolCallback> regular) {
        return SkillBridgeTool.create(hidden, regular);
    }

    // ── ① 工具定义:名/参数 schema ──

    @Test
    void definitionExposesRunToolWithRequiredToolParam() {
        ToolDefinition d = bridge(Map.of(), List.of()).getToolDefinition();
        assertThat(d.name()).isEqualTo("run_tool");
        assertThat(d.description()).isNotBlank();
        JsonNode schema = Json.parse(d.inputSchema());
        assertThat(schema.path("type").asText()).isEqualTo("object");
        assertThat(schema.path("properties").path("tool").path("type").asText()).isEqualTo("string");
        assertThat(schema.path("properties").path("arguments").path("type").asText()).isEqualTo("object");
        assertThat(schema.path("required").toString()).contains("tool");
    }

    // ── ② 正常转发 hidden 池内工具:参数 JSON / ToolContext 透传 / 结果回传 ──

    @Test
    void forwardsToHiddenPoolToolWithPassthroughContext() {
        RecordingCallback target = new RecordingCallback("run_agent", "A-pool");
        SkillBridgeTool bridge = bridge(Map.of("run_agent", target), List.of());

        org.springframework.ai.chat.model.ToolContext ctx = toolContext();
        String out = bridge.call("{\"tool\":\"run_agent\",\"arguments\":{\"input\":\"hi\",\"n\":3}}", ctx);

        assertThat(out).isEqualTo("A-pool"); // 目标结果原样回传
        assertThat(target.calls).isEqualTo(1);
        // 参数 JSON 结构等价(arguments 对象内容透传,顺序无关)
        assertThat(Json.parse(target.lastInput))
                .isEqualTo(Json.parse("{\"input\":\"hi\",\"n\":3}"));
        assertThat(target.lastContext).isSameAs(ctx); // ToolContext 原样透传
    }

    // ── ③ 转发常规集合中的工具(宽容路径) ──

    @Test
    void forwardsToRegularToolTolerantly() {
        RecordingCallback regular = new RecordingCallback("fs_read", "R-out");
        SkillBridgeTool bridge = bridge(Map.of("run_agent", new RecordingCallback("run_agent", "A")),
                List.of(regular));

        String out = bridge.call("{\"tool\":\"fs_read\",\"arguments\":{\"path\":\"/a\"}}", toolContext());

        assertThat(out).isEqualTo("R-out");
        assertThat(regular.calls).isEqualTo(1);
        assertThat(Json.parse(regular.lastInput)).isEqualTo(Json.parse("{\"path\":\"/a\"}"));
    }

    // ── ④ 未命中报错:失败前缀 + 附 hidden 池可用清单 ──

    @Test
    void missReportsFailurePrefixWithAvailablePoolList() {
        RecordingCallback hiddenA = new RecordingCallback("run_agent", "A-pool");
        RecordingCallback hiddenB = new RecordingCallback("list_agents", "B-pool");
        SkillBridgeTool bridge = bridge(Map.of("run_agent", hiddenA, "list_agents", hiddenB),
                List.of());

        String out = bridge.call("{\"tool\":\"nope\",\"arguments\":{}}", toolContext());

        assertThat(out).startsWith(dev.everyagent.plugin.api.shell.ExecResults.TOOL_FAILURE_PREFIX);
        assertThat(out).contains("nope");
        assertThat(out).contains("run_agent"); // 池内清单帮模型自纠
        assertThat(out).contains("list_agents");
        assertThat(hiddenA.calls).isZero(); // 未执行任何目标
        assertThat(hiddenB.calls).isZero();
    }

    /** 池空(且常规也没有)时同样报错,并明说无可用桥接目标。 */
    @Test
    void emptyPoolReportsNoBridgeTargets() {
        SkillBridgeTool bridge = bridge(Map.of(), List.of());

        String out = bridge.call("{\"tool\":\"run_agent\"}", toolContext());

        assertThat(out).startsWith(dev.everyagent.plugin.api.shell.ExecResults.TOOL_FAILURE_PREFIX);
        assertThat(out).contains("hidden 池为空");
    }

    // ── ⑤ 漏嵌 arguments:顶层平铺宽容转发 ──

    @Test
    void flattensTopLevelKeysWhenArgumentsMissing() {
        RecordingCallback target = new RecordingCallback("run_agent", "A-pool");
        SkillBridgeTool bridge = bridge(Map.of("run_agent", target), List.of());

        bridge.call("{\"tool\":\"run_agent\",\"input\":\"hi\",\"n\":3}", toolContext());

        assertThat(Json.parse(target.lastInput))
                .isEqualTo(Json.parse("{\"input\":\"hi\",\"n\":3}"));
    }

    /** arguments 显式空对象且顶层平铺了参数:同样平铺(规格「缺失/为空」同口径)。 */
    @Test
    void flattensTopLevelKeysWhenArgumentsEmptyObject() {
        RecordingCallback target = new RecordingCallback("run_agent", "A-pool");
        SkillBridgeTool bridge = bridge(Map.of("run_agent", target), List.of());

        bridge.call("{\"tool\":\"run_agent\",\"arguments\":{},\"input\":\"hi\"}", toolContext());

        assertThat(Json.parse(target.lastInput)).isEqualTo(Json.parse("{\"input\":\"hi\"}"));
    }

    // ── ⑥ arguments 缺省且无其他顶层键 → 空参数对象转发 ──

    @Test
    void missingArgumentsAndNoOtherKeysForwardsEmptyObject() {
        RecordingCallback target = new RecordingCallback("list_agents", "B-pool");
        SkillBridgeTool bridge = bridge(Map.of("list_agents", target), List.of());

        bridge.call("{\"tool\":\"list_agents\"}", toolContext());

        assertThat(target.calls).isEqualTo(1);
        assertThat(target.lastInput).isEqualTo("{}");
    }

    // ── ⑦ arguments 字符串形态:宽容二次解析 ──

    @Test
    void stringEncodedArgumentsToleratedBySecondParse() {
        RecordingCallback target = new RecordingCallback("run_agent", "A-pool");
        SkillBridgeTool bridge = bridge(Map.of("run_agent", target), List.of());

        bridge.call("{\"tool\":\"run_agent\",\"arguments\":\"{\\\"input\\\":\\\"hi\\\"}\"}",
                toolContext());

        assertThat(Json.parse(target.lastInput)).isEqualTo(Json.parse("{\"input\":\"hi\"}"));
    }

    /** arguments 实在解析不成 object:报错说明期望形状。 */
    @Test
    void unparseableArgumentsReportsExpectedShape() {
        RecordingCallback target = new RecordingCallback("run_agent", "A-pool");
        SkillBridgeTool bridge = bridge(Map.of("run_agent", target), List.of());

        String out = bridge.call("{\"tool\":\"run_agent\",\"arguments\":\"not-json\"}", toolContext());

        assertThat(out).startsWith(dev.everyagent.plugin.api.shell.ExecResults.TOOL_FAILURE_PREFIX);
        assertThat(out).contains("JSON object");
        assertThat(target.calls).isZero();
    }

    // ── ⑧ tool 缺失 / 自桥接 ──

    @Test
    void missingToolParamReportsError() {
        SkillBridgeTool bridge = bridge(Map.of("run_agent", new RecordingCallback("run_agent", "A")),
                List.of());
        assertThat(bridge.call("{}", toolContext()))
                .startsWith(dev.everyagent.plugin.api.shell.ExecResults.TOOL_FAILURE_PREFIX)
                .contains("tool");
    }

    @Test
    void selfBridgeIsRejected() {
        SkillBridgeTool bridge = bridge(Map.of("run_agent", new RecordingCallback("run_agent", "A")),
                List.of());
        assertThat(bridge.call("{\"tool\":\"run_tool\"}", toolContext()))
                .startsWith(dev.everyagent.plugin.api.shell.ExecResults.TOOL_FAILURE_PREFIX)
                .contains("run_agent");
    }

    // ── ⑨ 装配接入:桥接器常驻 entity.tools 末尾且进请求工具定义 ──

    @Test
    void agentBuilderAppendsBridgeIntoToolsAndRequest() throws Exception {
        MixedProvider provider = new MixedProvider();
        ToolProviderRegistry registry = new ToolProviderRegistry();
        registry.register(provider);
        WorkerProperties props = new WorkerProperties();

        AgentEntity entity = agentBuilder(registry, props)
                .create("a_main", chatModel(), OpenAiChatOptions.builder().build(),
                        exec(), "cfg1")
                .build();

        // 常驻:桥接器在聚合产物末尾(常规工具之后)
        assertThat(entity.tools).extracting(tc -> tc.getToolDefinition().name())
                .endsWith("run_tool");

        // 请求组装:桥接器以完整定义进请求 tools 数组(第一轮起,缓存稳定形态)
        List<Prompt> captured = new ArrayList<>();
        entity.chatClient = capturingChatClient(captured);
        new AgentRunner(props).run(entity);

        assertThat(requestToolNames(captured.get(0)))
                .containsExactly("fs_read", "run_tool");
    }

    // ── ⑩ REMOVE 后桥接快照不含被删工具(禁递归形态,闭包捕获 build() 期定型) ──

    @Test
    void bridgeSnapshotExcludesRemovedTools() throws Exception {
        MixedProvider provider = new MixedProvider();
        ToolProviderRegistry registry = new ToolProviderRegistry();
        registry.register(provider);
        WorkerProperties props = new WorkerProperties();

        AgentEntity entity = agentBuilder(registry, props)
                .create("a_sub", chatModel(), OpenAiChatOptions.builder().build(),
                        exec(), "cfg1")
                // 子 agent 禁递归形态:先 REMOVE 再 build,桥接器捕获的是删除后的池
                .tools(List.of(provider.hiddenA), AgentBuilder.ModifyMode.REMOVE)
                .build();

        SkillBridgeTool bridge = entity.tools.stream()
                .filter(tc -> SkillBridgeTool.TOOL_NAME.equals(tc.getToolDefinition().name()))
                .map(tc -> (SkillBridgeTool) tc)
                .findFirst().orElseThrow();

        // 被删工具不可桥接;池内仍存工具照常转发
        assertThat(bridge.call("{\"tool\":\"run_agent\"}", toolContext()))
                .startsWith(dev.everyagent.plugin.api.shell.ExecResults.TOOL_FAILURE_PREFIX)
                .contains("list_agents");
        assertThat(bridge.call("{\"tool\":\"list_agents\"}", toolContext())).isEqualTo("B-pool");
        assertThat(provider.hiddenA.calls).isZero();
    }
}
