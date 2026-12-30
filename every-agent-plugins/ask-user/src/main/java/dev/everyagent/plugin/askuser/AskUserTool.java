package dev.everyagent.plugin.askuser;

import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.databind.DeserializationContext;
import com.fasterxml.jackson.databind.JsonDeserializer;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.annotation.JsonDeserialize;
import dev.everyagent.contract.ask.AskReply;
import dev.everyagent.plugin.api.execution.ExecContext;
import dev.everyagent.plugin.api.exception.AgentCancelledException;
import dev.everyagent.plugin.api.interaction.AskOption;
import dev.everyagent.plugin.api.interaction.AskQuestion;
import dev.everyagent.plugin.api.interaction.AskResult;
import dev.everyagent.plugin.api.tool.PlainTextToolCallResultConverter;
import org.springframework.ai.tool.annotation.Tool;
import org.springframework.ai.tool.annotation.ToolParam;

import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * ask_user 工具：主/子 agent 均可用。agentId 恒为真实 Id
 * (主 = task.mainAgentId，子 = 子 agent Id)，事件与 jsonl 路由统一用它。
 *
 * <p>一次可问多个问题，每题均为单选题；前端渲染时每题自动追加「其他」选项。
 *
 * <p>等待回答的超时预算 = provider 声明的工具级超时
 * （{@link AskUserToolProvider#ASK_USER_TIMEOUT_MS}，30 分钟），构造时注入，
 * 不读全局 {@code worker.limits.ask-timeout-ms}。
 */
public class AskUserTool {

    /** LLM 传入的单题结构：题干 + 候选选项(只支持选择题)。 */
    public record AskQuestionInput(
            @JsonDeserialize(using = LenientStringDeserializer.class)
            @ToolParam(description = "问题文本") String question,
            @JsonDeserialize(using = LenientStringListDeserializer.class)
            @ToolParam(description = "候选选项,纯文本字符串数组,至少1个", required = true) List<String> options) {
    }

    /**
     * 容错字符串反序列化：LLM 偶尔把 String 字段传成对象(如 {"text": "..."})，
     * 统一收敛为字符串，避免参数格式错误打断任务。
     */
    public static final class LenientStringDeserializer extends JsonDeserializer<String> {
        @Override
        public String deserialize(JsonParser p, DeserializationContext ctxt) throws IOException {
            return LenientCoercing.toString(p.readValueAsTree());
        }
    }

    /**
     * 容错字符串列表反序列化：LLM 常把 options 传成对象数组
     * (如 [{"label":"A"}])或单个字符串，统一收敛为字符串列表。
     */
    public static final class LenientStringListDeserializer extends JsonDeserializer<List<String>> {
        @Override
        public List<String> getNullValue(DeserializationContext ctxt) {
            return List.of();
        }

        @Override
        public List<String> deserialize(JsonParser p, DeserializationContext ctxt) throws IOException {
            JsonNode node = p.readValueAsTree();
            List<String> out = new ArrayList<>();
            if (node == null || node.isNull()) {
                return out;
            }
            if (node.isArray()) {
                for (JsonNode item : node) {
                    out.add(LenientCoercing.toString(item));
                }
            } else {
                out.add(LenientCoercing.toString(node));
            }
            return out;
        }
    }

    /** 通用收敛：把任意 JSON 节点压成字符串。 */
    private static final class LenientCoercing {
        private static final String[] TEXT_KEYS = {"text", "label", "name", "value", "title", "option", "content"};

        static String toString(JsonNode node) {
            if (node == null || node.isNull()) {
                return "";
            }
            if (node.isValueNode()) {
                return node.asText();
            }
            if (node.isObject()) {
                for (String key : TEXT_KEYS) {
                    JsonNode v = node.get(key);
                    if (v != null && v.isValueNode()) {
                        return v.asText();
                    }
                }
            }
            return node.toString();
        }
    }

    private final ExecContext ctx;
    private final String agentId;
    /** 等待回答的超时预算（provider 声明的工具级超时，30 分钟）。 */
    private final long askTimeoutMs;

    public AskUserTool(ExecContext ctx, String agentId, long askTimeoutMs) {
        this.ctx = ctx;
        this.agentId = agentId;
        this.askTimeoutMs = askTimeoutMs;
    }

    @Tool(description = "向用户提出一个或多个单选题并等待回答。适用于信息不足、需要用户抉择时。"
            + "示例:{\"questions\":[{\"question\":\"主角性别?\",\"options\":[\"男\",\"女\"]}]}",
            resultConverter = PlainTextToolCallResultConverter.class)
    public String ask_user(
            @ToolParam(description = "问题列表") List<AskQuestionInput> questions) {
        try {
            if (questions == null || questions.isEmpty()) {
                return "未提供任何问题,跳过提问。";
            }
            // 题目 id 由 InteractionServiceImpl.ask 以真实 askId 派生(askId_i)，此处传占位 id。
            List<AskQuestion> built = new ArrayList<>();
            for (AskQuestionInput q : questions) {
                String prompt = q.question() == null ? "" : q.question();
                List<String> opts = q.options() == null ? List.of() : q.options();
                List<AskOption> askOpts = new ArrayList<>();
                for (String o : opts) {
                    askOpts.add(new AskOption(o, o, AskOption.TYPE_RADIO));
                }
                // 扫描是否已有 type=input 的选项，没有则追加一个「其他」输入框
                boolean hasInput = false;
                for (AskOption o : askOpts) {
                    if (AskOption.TYPE_INPUT.equals(o.type())) { hasInput = true; break; }
                }
                if (!hasInput) {
                    askOpts.add(new AskOption("其他", "", AskOption.TYPE_INPUT));
                }
                built.add(new AskQuestion("", prompt, askOpts));
            }
            AskResult ans = ctx.interaction().ask(built,
                    askTimeoutMs,
                    Map.of("agentId", agentId));
            return switch (ans.status()) {
                case "answered" -> renderAnswers(ans.text(), built);
                case "timeout" -> "用户未在规定时间内回答(已超时)。请基于现有信息继续,并明确告知用户未获得答复。";
                case "cancelled" -> "提问已被取消。";
                default -> "提问异常结束。";
            };
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new AgentCancelledException("task cancelled");
        }
    }

    /**
     * 把作答载荷折成回灌模型上下文的文本(业务侧拼装;载荷 wire 契约见 {@link AskReply})。
     * 新协议 JSON 逐题按 questionId 配对本工具发起的题干,拼「题干：答案」行——前端只回传
     * 纯答案,回灌格式由本业务自行拼装。题目 id 由 InteractionServiceImpl.ask 以真实 askId
     * 派生(askId_i,ask 前占位空串),故按 questionId 尾段序号配对;尾段非序号时按载荷数组序
     * 对齐。旧通道纯文本(verbatim 载荷,questionId=null)原样回灌;空载荷返回空串。
     */
    private static String renderAnswers(String answer, List<AskQuestion> questions) {
        List<AskReply.Item> items = AskReply.parse(answer);
        if (items.isEmpty()) {
            return "";
        }
        if (items.size() == 1 && items.get(0).questionId() == null) {
            return items.get(0).value();
        }
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < items.size(); i++) {
            AskReply.Item item = items.get(i);
            if (item.value() == null || item.value().isBlank()) {
                continue;
            }
            if (sb.length() > 0) {
                sb.append('\n');
            }
            String prompt = promptOf(questions, item.questionId(), i);
            sb.append(prompt == null || prompt.isBlank() ? "" : prompt + "：").append(item.value());
        }
        return sb.toString();
    }

    /** 题干配对：questionId 尾段序号（askId_i 派生规则）优先，失配回退载荷数组序。 */
    private static String promptOf(List<AskQuestion> questions, String questionId, int order) {
        if (questionId != null) {
            int us = questionId.lastIndexOf('_');
            if (us >= 0 && us + 1 < questionId.length()) {
                String tail = questionId.substring(us + 1);
                if (!tail.isEmpty() && tail.chars().allMatch(Character::isDigit)) {
                    int idx = Integer.parseInt(tail);
                    if (idx >= 0 && idx < questions.size()) {
                        return questions.get(idx).prompt();
                    }
                }
            }
        }
        return order < questions.size() ? questions.get(order).prompt() : null;
    }
}
