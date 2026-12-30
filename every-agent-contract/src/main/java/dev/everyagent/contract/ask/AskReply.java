package dev.everyagent.contract.ask;

import dev.everyagent.contract.json.Json;
import tools.jackson.databind.JsonNode;

import java.util.ArrayList;
import java.util.List;

/**
 * ask.reply 的 answer 载荷编解码(wire 契约)。
 *
 * <p>前端应答侧只回传结构化纯答案,不拼接任何业务文案(题干前缀等):
 * <pre>{@code {"answers":[{"questionId":"ask_x_0","value":"否决超限判定"}]}}</pre>
 * {@code questionId} 与 ask.create 下发的题目 id(askId_i)配对;{@code value} 为纯答案
 * 文本(radio → 选项 value、input → 用户输入原文)。worker 侧挂起的 Ask 已存 questions
 * 原文,「题干：答案」等回灌/展示格式由各消费方自行拼装——前端职责止于展示,不做业务拼接。
 *
 * <p>旧通道兼容:非 JSON 的纯文本 answer(旧前端/实例页横幅等其他直答通道)解析为
 * 单条 {@code questionId=null} 的 verbatim 载荷,消费方原样取用。
 */
public final class AskReply {

    /** 单题答案:questionId 与 ask.create 题目 id 配对(纯文本兼容载荷为 null);value=纯答案。 */
    public record Item(String questionId, String value) {
    }

    private AskReply() {
    }

    /**
     * 解析 ask.reply 的 answer 载荷。
     *
     * <p>新协议:JSON 对象 {@code {"answers":[{"questionId","value"}]}} 逐题展开;
     * 非 JSON 纯文本(旧通道)→ 单条 verbatim(questionId=null);解析失败同样按纯文本
     * 兜底,不抛——作答通道不应因载荷形态差异打断业务。空/null → 空表。
     */
    public static List<Item> parse(String answer) {
        if (answer == null || answer.isBlank()) {
            return List.of();
        }
        String s = answer.trim();
        if (!s.startsWith("{")) {
            return List.of(new Item(null, answer));
        }
        try {
            JsonNode answers = Json.parse(s).path("answers");
            if (!answers.isArray()) {
                return List.of(new Item(null, answer));
            }
            List<Item> items = new ArrayList<>();
            for (JsonNode a : answers) {
                items.add(new Item(a.path("questionId").asString(null),
                        a.path("value").asString("")));
            }
            return items;
        } catch (RuntimeException e) {
            return List.of(new Item(null, answer));
        }
    }

    /**
     * 取首题的纯答案值(授权弹窗/工作流询问等恒单题通道用);空表或值为空白 → null。
     * 多题载荷取首题即可满足单题消费方;旧纯文本 → verbatim 原文。
     */
    public static String firstValue(String answer) {
        List<Item> items = parse(answer);
        if (items.isEmpty()) {
            return null;
        }
        String v = items.get(0).value();
        return v == null || v.isBlank() ? null : v;
    }
}
