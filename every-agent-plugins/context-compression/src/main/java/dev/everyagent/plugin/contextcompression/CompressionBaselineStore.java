package dev.everyagent.plugin.contextcompression;

import dev.everyagent.contract.json.Json;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.AssistantMessage.ToolCall;
import org.springframework.ai.chat.messages.Message;
import org.springframework.ai.chat.messages.SystemMessage;
import org.springframework.ai.chat.messages.ToolResponseMessage;
import org.springframework.ai.chat.messages.ToolResponseMessage.ToolResponse;
import org.springframework.ai.chat.messages.UserMessage;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.List;

/**
 * 压缩基线持久化存储(per agent 单文件)。
 *
 * <p><b>修复的缺陷</b>:压缩基线({@code baseline + absorbed})原是压缩 advisor 的
 * per-run 内存态——每条用户消息都触发一次新 run、重建整条 advisor 链,基线随上一个
 * run 销毁。于是手动/自动压缩只在「当前 run 内」生效:下一次发消息,会话经
 * ConversationLoader 从磁盘事件日志全量重建,压缩前功尽弃,上下文用量直接弹回全量
 * (2026-12 t_rpbb 实测:压缩 31.5万→7.5万 token 后,下一条消息立即回到 32万)。
 *
 * <p><b>机制</b>:压缩成功时把改写后的基线视图原子落盘到
 * {@code <dataDir>/compression/<agentId>.json};新 run 首个模型请求前读取恢复。
 * 事件日志对运行中任务 append-only,恢复时按「非 system 前缀条数」校验一致性:
 * {@code absorbed - systemCount > fullSize - leadingSystemCount}(会话被编辑截断)即失效,
 * 清除文件退回全量(与旧行为一致,宁全勿错)。
 *
 * <p><b>头部 system 区不入基线</b>:instructions 头部的 SystemMessage 是 per-run 注入的
 * 动态状态(skill 清单/子 agent system 等,事件日志不持久化、装配时重注入),落盘会把
 * 上个 run 的旧清单冻结进历史。故 save 剥离头部 system 区只存尾部,restore 由 advisor
 * 用本次 run 的最新头部重新拼装(计数不符也能正确衔接)。
 *
 * <p>持久化位置与 grants.json 等任务数据同层({@code ExecContext#dataDir()}),
 * 只改写「发送视图」不动两条事实源(事件日志/conversation,架构 §7.5)。
 * 序列化覆盖压缩视图里实际出现的 4 种消息(system/user/assistant/tool);其余类型
 * 拒绝落盘(保存失败按无基线处理,不影响任务线程)。文件缺失/损坏/失效一律静默降级。
 */
public final class CompressionBaselineStore {

    private static final Logger log = LoggerFactory.getLogger(CompressionBaselineStore.class);

    /** 持久化文件格式版本。 */
    private static final int FORMAT_VERSION = 1;

    /** 存储子目录名(dataDir 下)。 */
    private static final String DIR_NAME = "compression";

    /**
     * 恢复的压缩基线快照(头部 system 区已剥离):
     * {@code absorbed}=落盘时的全量 instructions 条数;
     * {@code systemCount}=落盘时剥离的头部 system 条数;
     * {@code messages}=基线尾部(非 system 前缀部分)。
     */
    public record Snapshot(int absorbed, int systemCount, List<Message> messages) {

        /** 落盘时的「非 system 会话」条数(absorbed − systemCount)。 */
        public int conversationCount() {
            return absorbed - systemCount;
        }
    }

    /** 任务数据目录(<dataDir>/compression 为实际存储处);null = 不落盘(行为同旧版)。 */
    private final Path dir;

    public CompressionBaselineStore(Path dataDir) {
        this.dir = dataDir == null ? null : dataDir.resolve(DIR_NAME);
    }

    /**
     * 读取该 agent 的持久化基线。文件缺失/损坏/反序列化失败返回 null;
     * 会话前缀不再一致(本次全量中的非 system 部分 {@code fullSize - leadingSystemCount}
     * 少于落盘时的 {@code absorbed - systemCount},即被编辑截断)视为失效:清除文件并返回 null。
     */
    public Snapshot load(String agentId, int fullSize, int leadingSystemCount) {
        if (dir == null || agentId == null || agentId.isEmpty()) {
            return null;
        }
        Path f = dir.resolve(agentId + ".json");
        if (!Files.isRegularFile(f)) {
            return null;
        }
        try {
            JsonNode root = Json.parse(Files.readString(f, StandardCharsets.UTF_8));
            int absorbed = root.path("absorbed").asInt(-1);
            int systemCount = root.path("systemCount").asInt(-1);
            if (absorbed < 0 || systemCount < 0 || systemCount > absorbed) {
                clear(agentId);
                return null;
            }
            if (leadingSystemCount < 0 || fullSize < leadingSystemCount
                    || fullSize - leadingSystemCount < absorbed - systemCount) {
                // 会话被截断/重排(编辑重发等),持久基线的前缀假设已破坏 → 失效清除
                log.info("任务压缩基线失效(会话截断): agent={} absorbed={} 落盘system={} "
                                + "当前={}条 当前system={}",
                        agentId, absorbed, systemCount, fullSize, leadingSystemCount);
                clear(agentId);
                return null;
            }
            List<Message> messages = parseMessages(root.path("messages"));
            if (messages == null) {
                clear(agentId);
                return null;
            }
            return new Snapshot(absorbed, systemCount, messages);
        } catch (IOException | RuntimeException e) {
            log.debug("压缩基线读取失败 agent={}", agentId, e);
            return null;
        }
    }

    /**
     * 保存压缩基线(原子写:tmp + move)。剥离 {@code systemCount} 条头部 system 后只存尾部;
     * 基线头部与 systemCount 不匹配(结构异常)或含不可序列化类型时放弃本次落盘,不抛出。
     */
    public void save(String agentId, int absorbed, int systemCount, List<Message> baseline) {
        if (dir == null || agentId == null || agentId.isEmpty()
                || baseline == null || systemCount < 0 || systemCount > baseline.size()) {
            return;
        }
        for (int i = 0; i < systemCount; i++) {
            if (!(baseline.get(i) instanceof SystemMessage)) {
                log.debug("压缩基线头部与 systemCount 不符,跳过落盘 agent={}", agentId);
                return;
            }
        }
        List<Message> tail = baseline.subList(systemCount, baseline.size());
        ArrayNode arr = Json.arr();
        for (Message m : tail) {
            ObjectNode node = toJson(m);
            if (node == null) {
                log.debug("压缩基线含不可序列化消息类型 {},跳过落盘 agent={}",
                        m == null ? "null" : m.getClass().getSimpleName(), agentId);
                return;
            }
            arr.add(node);
        }
        ObjectNode root = Json.obj()
                .put("v", FORMAT_VERSION)
                .put("agentId", agentId)
                .put("absorbed", absorbed)
                .put("systemCount", systemCount)
                .put("savedAt", System.currentTimeMillis());
        root.set("messages", arr);
        try {
            Files.createDirectories(dir);
            Path f = dir.resolve(agentId + ".json");
            Path tmp = dir.resolve(agentId + ".json.tmp");
            Files.writeString(tmp, Json.write(root), StandardCharsets.UTF_8);
            try {
                Files.move(tmp, f, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
            } catch (AtomicMoveNotSupportedException e) {
                Files.move(tmp, f, StandardCopyOption.REPLACE_EXISTING);
            }
            log.debug("压缩基线已落盘 agent={} absorbed={} systemCount={} tail={} → {}",
                    agentId, absorbed, systemCount, tail.size(), f);
        } catch (IOException | RuntimeException e) {
            log.warn("压缩基线落盘失败 agent={}(不影响本轮,下次压缩重试)", agentId, e);
        }
    }

    /** 删除该 agent 的持久化基线(缺失时无操作)。 */
    public void clear(String agentId) {
        if (dir == null || agentId == null || agentId.isEmpty()) {
            return;
        }
        try {
            Files.deleteIfExists(dir.resolve(agentId + ".json"));
        } catch (IOException | RuntimeException e) {
            log.debug("压缩基线清除失败 agent={}", agentId, e);
        }
    }

    // ---- 序列化:Message ⇄ JSON ----

    /** 单条消息 → JSON;不支持的类型返回 null(调用方放弃本次落盘,宁缺勿错)。 */
    private static ObjectNode toJson(Message m) {
        if (m == null) {
            return null;
        }
        ObjectNode node = Json.obj();
        if (m instanceof SystemMessage sm) {
            node.put("t", "system").put("text", nullSafe(sm.getText()));
        } else if (m instanceof UserMessage um) {
            node.put("t", "user").put("text", nullSafe(um.getText()));
        } else if (m instanceof AssistantMessage am) {
            node.put("t", "assistant").put("text", nullSafe(am.getText()));
            ArrayNode calls = Json.arr();
            if (am.getToolCalls() != null) {
                for (ToolCall tc : am.getToolCalls()) {
                    if (tc == null) {
                        continue;
                    }
                    calls.add(Json.obj().put("id", nullSafe(tc.id()))
                            .put("name", nullSafe(tc.name()))
                            .put("arguments", nullSafe(tc.arguments())));
                }
            }
            node.set("toolCalls", calls);
        } else if (m instanceof ToolResponseMessage trm) {
            node.put("t", "tool");
            ArrayNode resps = Json.arr();
            if (trm.getResponses() != null) {
                for (ToolResponse r : trm.getResponses()) {
                    if (r == null) {
                        continue;
                    }
                    resps.add(Json.obj().put("id", nullSafe(r.id()))
                            .put("name", nullSafe(r.name()))
                            .put("responseData", nullSafe(r.responseData())));
                }
            }
            node.set("responses", resps);
        } else {
            return null; // 未知类型(Metadata 等)拒绝持久化
        }
        return node;
    }

    /** JSON 消息数组 → Message 列表;任一条目形态非法返回 null(整体放弃)。 */
    private static List<Message> parseMessages(JsonNode arr) {
        if (arr == null || !arr.isArray()) {
            return null;
        }
        List<Message> out = new ArrayList<>(arr.size());
        for (JsonNode n : arr) {
            String t = n.path("t").asString("");
            String text = n.path("text").asString("");
            switch (t) {
                case "system" -> out.add(new SystemMessage(text));
                case "user" -> out.add(new UserMessage(text));
                case "assistant" -> {
                    List<ToolCall> calls = new ArrayList<>();
                    for (JsonNode tc : n.path("toolCalls")) {
                        calls.add(new ToolCall(tc.path("id").asString(""),
                                "function", tc.path("name").asString(""),
                                tc.path("arguments").asString("")));
                    }
                    out.add(AssistantMessage.builder().content(text).toolCalls(calls).build());
                }
                case "tool" -> {
                    List<ToolResponse> resps = new ArrayList<>();
                    for (JsonNode r : n.path("responses")) {
                        resps.add(new ToolResponse(r.path("id").asString(""),
                                r.path("name").asString(""),
                                r.path("responseData").asString("")));
                    }
                    out.add(ToolResponseMessage.builder().responses(resps).build());
                }
                default -> {
                    return null;
                }
            }
        }
        return out;
    }

    private static String nullSafe(String s) {
        return s == null ? "" : s;
    }
}
