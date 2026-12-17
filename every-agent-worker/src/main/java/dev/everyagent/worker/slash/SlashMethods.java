package dev.everyagent.worker.slash;

import java.io.IOException;
import dev.everyagent.plugin.api.slash.SlashCommandItem;
import dev.everyagent.plugin.api.slash.SlashSelectionResult;
import dev.everyagent.plugin.api.slash.SlashTokenEncoder;
import dev.everyagent.plugin.api.spi.SearchProvider;
import dev.everyagent.plugin.api.spi.SuggestionProvider;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.text.Collator;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.Deque;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import dev.everyagent.contract.json.Json;
import dev.everyagent.contract.rpc.Rpc;
import dev.everyagent.worker.config.WorkerProperties;
import dev.everyagent.worker.modules.Sandbox;
import dev.everyagent.worker.modules.WorkspaceManager;
import dev.everyagent.worker.modules.search.RgSearchEngine;
import dev.everyagent.worker.modules.search.SearchEngineException;
import dev.everyagent.worker.plugin.registry.SearchProviderInvoker;
import dev.everyagent.worker.plugin.registry.SearchProviderRegistry;
import dev.everyagent.worker.proto.RpcMethods;
import dev.everyagent.plugin.api.exception.NotFoundException;
import dev.everyagent.worker.rpc.RpcContext;
import dev.everyagent.worker.rpc.RpcDispatcher;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

/**
 * slash 域 RPC 方法:
 * <ul>
 *   <li>{@code slash.list}:聚合 {@link SlashCommandRegistry},返回全部 `/` 候选项
 *       (含后端构造的 opaque token 作为 insertText,前端零 token 构造逻辑)。</li>
 *   <li>{@code mention.query}:`@` 文件搜索。浏览模式列当前目录顶层;搜索模式 rg --files
 *       全量枚举打分(仓库再大也全覆盖;rg 缺失/失败回退广度优先预算遍历),按匹配质量排序
 *       (文件名连续命中 &gt; 路径连续命中 &gt; 子序列;前缀/词首
 *       加成,子序列按跨度扣分),隐藏规则对齐前端
 *       {@code shouldHideWorkspacePath}(/plugins + 构建产物/依赖/VCS/IDE 目录段),返回最多 10 条
 *       (用户约束,避免传多余数据)。搜索模式在内置四档打分结果之后按 order() 升序
 *       增补聚合插件 {@code SuggestionProvider} 的 {@code suggest} 建议(§8.5 能力
 *       接口扩展,去重键 kind+path、总条数仍截断 10;浏览模式不经 provider)。</li>
 *   <li>{@code slash.select}:按条目 id 触发该条目的 selectHandler(业务 onSelect),循环消费
 *       返回的多个 {@link SlashSelectionResult},把各 result 的 {@code payload.slashId} 注入
 *       返回的 opaque token 后下发(未指定 id 回退父条目 id),响应 {@code { results: [...] }}。</li>
 *   <li>{@code slash.cancel}:用户取消胶囊(底部 ❌ 或内联 ✕)时,有 taskId 先从任务 meta
 *       的 {@code slash-tokens.json} 移除自己的 token,再触发条目 cancelHandler(业务 onCancel)。</li>
 * </ul>
 *
 * <p>路径语义(与前端 pathUtils 一致):{@code path} 为工作区相对路径(空/缺省=根,经
 * workspace 沙箱 jail;交给 AI 的引用形式,无前导 /);{@code fullPath} 为业务绝对路径
 * (前导 /,仅用于前端展示与点击打开,不进入 AI 上下文)。
 */
@Component
public class SlashMethods {

    /** @ 搜索返回条数上限(用户约束:最多 10 个)。 */
    private static final int MENTION_LIMIT = 10;

    /** 建议保底配额:注册了建议 provider 时内置文件至少让出的槽位数(实现细节,非契约)。 */
    private static final int SUGGEST_MIN_RESERVE = 3;

    /** 搜索模式回退路径(rg 不可用时)的递归收集节点上限,防超大目录树卡死(超限即截断)。 */
    private static final int MAX_SEARCH_NODES = 2000;

    private static final Logger log = LoggerFactory.getLogger(SlashMethods.class);

    private final SlashCommandRegistry registry;
    private final WorkspaceManager workspaces;
    /** slash 任务级 token 公共存储(slash.taskTokens.apply 写入 token 并经它落盘/广播)。 */
    private final SlashTaskScopeStore scopeStore;
    /** SearchProvider 注册表:mention.query 消费其中的 SuggestionProvider 能力接口(§8.5)。 */
    private final SearchProviderRegistry searchProviders;
    /** rg 执行引擎:搜索模式首选 rg --files 全量枚举(缺 rg/失败回退预算遍历)。 */
    private final RgSearchEngine rgEngine;

    /**
     * 当前生效的 provider 超时预算(ms);缺省取 {@code worker.search.provider-timeout-ms}
     * (0 = 不限时,仅异常护栏,与 search/search 同款护栏接缝)。
     */
    private long providerTimeoutMs;

    /**
     * 包级可见:覆盖 provider 超时预算(单测设小值验证预算机制;生产路径由
     * {@code worker.search.provider-timeout-ms} 配置装配进构造)。≤ 0 恢复不限时
     * (同步直调,仅异常护栏)。
     */
    void setProviderTimeoutMs(long providerTimeoutMs) {
        this.providerTimeoutMs = providerTimeoutMs;
    }

    public SlashMethods(RpcDispatcher dispatcher, SlashCommandRegistry registry,
            WorkspaceManager workspaces, SlashTaskScopeStore scopeStore,
            SearchProviderRegistry searchProviders, RgSearchEngine rgEngine, WorkerProperties props) {
        this.registry = registry;
        this.workspaces = workspaces;
        this.scopeStore = scopeStore;
        this.searchProviders = searchProviders;
        this.rgEngine = rgEngine;
        this.providerTimeoutMs = props == null
                ? new WorkerProperties.Search().getProviderTimeoutMs()
                : props.getSearch().getProviderTimeoutMs();

        dispatcher.register(RpcMethods.SLASH_LIST, ctx -> ctx.ok(listItems()));
        dispatcher.register(RpcMethods.SLASH_SELECT, this::selectItem);
        dispatcher.register(RpcMethods.SLASH_TASK_TOKENS_APPLY, this::applyTaskToken);
        dispatcher.register(RpcMethods.SLASH_TASK_TOKENS_LIST, this::listTaskTokens);
        dispatcher.register(RpcMethods.SLASH_CANCEL, this::cancelItem);
        dispatcher.register(RpcMethods.MENTION_QUERY, this::mentionQuery);
    }

    // ---- slash.list ----

    private ObjectNode listItems() {
        ArrayNode items = Json.arr();
        for (SlashCommandItem item : registry.list()) {
            ObjectNode o = Json.obj();
            o.put("id", item.id());
            o.put("title", item.title());
            if (item.subtitle() != null) {
                o.put("subtitle", item.subtitle());
            }
            if (item.icon() != null) {
                o.put("icon", item.icon());
            }
            if (item.group() != null) {
                o.put("group", item.group());
            }
            o.put("insertText", item.insertText());
            o.put("defaultSelected", item.defaultSelected());
            items.add(o);
        }
        return Json.obj().set("items", items);
    }

    // ---- slash.select ----

    /**
     * slash.select:按 id 反查条目并触发 selectHandler;把返回的各 token 里的 opaque 载荷
     * 注入相应 result 的 slashId(未显式指定 id 时回退父条目 id,幂等)再下发,前端据此
     * 建立「胶囊 ↔ 条目」的归属。单次可返回多个结果(如「无人值守」联动返回双胶囊),
     * 响应 {@code { results: [{id?, token, position}, ...] }} 供前端循环 apply。
     */
    private void selectItem(RpcContext ctx) {
        String id = ctx.strParam("id");
        String taskId = ctx.optStrParam("taskId", null); // 可空=草稿态
        SlashCommandItem item = registry.itemById(id);   // 未知 id → NotFoundException → NOT_FOUND
        List<SlashSelectionResult> results = item.selectHandler().onSelect(item, taskId);
        if (results == null) {
            results = List.of();
        }
        // 展开联动条目(chainIds → 额外 bottom 结果)后再统一注入 slashId
        results = expandChains(registry, results);
        ArrayNode out = Json.arr();
        for (SlashSelectionResult result : results) {
            String resultId = (result.id() != null && !result.id().isEmpty()) ? result.id() : id;
            String token = injectSlashId(result.token(), resultId);
            ObjectNode o = Json.obj();
            o.put("id", resultId);
            o.put("token", token);
            o.put("position", result.position().wireName());
            out.add(o);
        }
        ctx.ok(Json.obj().set("results", out));
    }

    /**
     * 展开联动条目(chainIds → 额外 bottom 结果)。
     * 逐个 chainId 从注册表反查条目,取其自身 insertText 作为 token(经 injectSlashId 注入该条目
     * id),生成 bottom 结果追加在结果列表末尾;条目未注册(插件未启用)静默跳过,绝不抛错。
     * 展开出的结果 chainIds 为空,避免递归联动。
     *
     * @param registry slash 条目注册中心(按 id 反查联动条目)。
     * @param results  原始 select 结果(可能含 chainIds 声明;null 视为无结果)。
     * @return 原结果 + 展开出的联动结果(顺序:原结果在前、联动结果按声明序追加)。
     */
    static List<SlashSelectionResult> expandChains(SlashCommandRegistry registry,
            List<SlashSelectionResult> results) {
        if (results == null || results.isEmpty()) {
            return List.of();
        }
        List<SlashSelectionResult> expanded = new ArrayList<>(results);
        for (SlashSelectionResult result : results) {
            List<String> chainIds = result.chainIds();
            if (chainIds == null || chainIds.isEmpty()) {
                continue;
            }
            for (String chainId : chainIds) {
                if (chainId == null || chainId.isEmpty()) {
                    continue;
                }
                SlashCommandItem chainItem;
                try {
                    chainItem = registry.itemById(chainId);
                } catch (NotFoundException e) {
                    // 联动条目未注册(被联动插件未启用)→ 静默降级为单胶囊,绝不让 RPC 失败
                    log.debug("slash 联动条目未注册,跳过 id={}", chainId, e);
                    continue;
                }
                expanded.add(SlashSelectionResult.bottom(
                        injectSlashId(chainItem.insertText(), chainId), chainId, List.of()));
            }
        }
        return expanded;
    }

    /**
     * 把 slashId 注入 opaque token 的 payload(幂等):非 opaque(纯文本/空/null)原样返回,
     * 已含字符串 slashId 原样返回;否则深拷贝 payload 后 put 并重建 token。
     */
    private static String injectSlashId(String token, String slashId) {
        if (token == null || token.isEmpty()) {
            return token;
        }
        SlashTokenEncoder.ParsedToken parsed = SlashTokenEncoder.parseToken(token);
        if (parsed == null) {
            return token;
        }
        if (parsed.payload().has("slashId") && parsed.payload().path("slashId").isTextual()) {
            return token;
        }
        ObjectNode payload = ((ObjectNode) parsed.payload()).deepCopy();
        payload.put("slashId", slashId);
        return SlashTokenEncoder.buildToken(
                parsed.kind(), parsed.label(), parsed.summary(), payload);
    }

    // ---- slash.taskTokens.apply ----

    /**
     * slash.taskTokens.apply:把返回的 bottom token 写入任务级 scope(slash 层公共存储,
     * 字段 slash-tokens.json 仅 slash 层读写),随后调业务 onSelect 让注册方写自己的业务标记
     * (注册方自己实现;异常仅记日志,不阻塞 RPC 应答)。
     * 流程:查条目(未知 id → NotFound)→ 公共存储写入(不存在/无权 → NOT_FOUND)→ 业务 onSelect → ok。
     */
    private void applyTaskToken(RpcContext ctx) {
        String taskId = ctx.strParam("taskId");
        String id = ctx.strParam("id");
        String token = ctx.strParam("token");
        SlashCommandItem item = registry.itemById(id); // 未知 id → NotFoundException → NOT_FOUND
        boolean applied = scopeStore.apply(taskId, ctx.ownerKey(), token);
        if (!applied) {
            ctx.err(Rpc.ERR_NOT_FOUND, "任务不存在或无权操作: " + taskId);
            return;
        }
        // 业务标记写入由注册方自己实现(try/catch 兜底,异常不阻塞 RPC 应答)
        try {
            item.selectHandler().onSelect(item, taskId);
        } catch (RuntimeException e) {
            log.warn("slash 任务 token 业务 onSelect 失败 id={} task={}", id, taskId, e);
        }
        List<String> latestTokens = scopeStore.tokensOf(taskId);
        ctx.ok(Json.obj()
                .put("applied", true)
                .put("taskId", taskId)
                .put("token", token)
                .set("tokens", Json.toJson(latestTokens)));
    }

    // ---- slash.taskTokens.list ----

    /**
     * slash.taskTokens.list:返回任务当前的全部 slash 任务级 token(slash 层公共存储,
     * 自管 slash-tokens.json)。参数 taskId 必填,应答 { tokens: [...] }。
     */
    private void listTaskTokens(RpcContext ctx) {
        String taskId = ctx.strParam("taskId");
        List<String> tokens = scopeStore.tokensOf(taskId);
        ctx.ok(Json.obj().set("tokens", Json.toJson(tokens)));
    }

    // ---- slash.cancel ----

    /**
     * slash.cancel:用户取消 slash 胶囊(底部 ❌ 或内联 ✕)时触发。
     * 流程:
     * 1. resolveItem(id, token) 反查条目(仅用于业务 onCancel;解析不到为 null,绝不让 RPC 失败);
     * 2. 有 taskId 时先从 slash-tokens.json 移除自身 token(scopeStore.remove
     *    内部落盘 + 广播 task.updated);任务不存在/非归属 → removed=false 降级应答,不抛错;
     * 3. 无 taskId(草稿取消/内联 ✕)→ 不碰 meta,removed=false;
     * 4. 条目非空才调业务 cancelHandler(onCancel),异常仅记日志,不阻塞应答;
     * 5. 应答 { removed }。缺失条目/非 opaque token 一律安全降级,不抛 500。
     */
    private void cancelItem(RpcContext ctx) {
        String id = ctx.optStrParam("id", null);
        String token = ctx.strParam("token");
        String taskId = ctx.optStrParam("taskId", null);
        SlashCommandItem item = resolveItem(id, token);

        boolean removed = false;
        if (taskId != null && !taskId.isEmpty()) {
            removed = scopeStore.remove(taskId, ctx.ownerKey(), token);
            if (!removed) {
                ctx.ok(Json.obj().put("removed", false));
                return;
            }
        }
        if (item != null) {
            try {
                item.cancelHandler().onCancel(item, token, taskId);
            } catch (RuntimeException e) {
                log.warn("slash cancel 业务回调失败 id={} task={}", id, taskId, e);
            }
        }
        List<String> latestTokens = (taskId != null && !taskId.isEmpty())
                ? scopeStore.tokensOf(taskId) : List.of();
        ctx.ok(Json.obj()
                .put("removed", removed)
                .set("tokens", Json.toJson(latestTokens)));
    }

    /**
     * 反查条目(仅用于业务 onCancel,解析失败一律返回 null 安全降级)。
     * 优先级:
     * a. id 非空 → registry.itemById(id);NotFoundException 视为条目已不存在 → null;
     * b. token 是 opaque 且 payload.slashId 文本非空 → itemById(slashId)(找不到 → null);
     *    否则按 kind 在 registry.list() 里取最后一个 kind 相等者(找不到 → null);
     * c. token 非 opaque(p==null)→ null。
     * 注:条目本身不暴露 kind,kind 取自其 insertText 内嵌 opaque token(见 itemKind)。
     */
    private SlashCommandItem resolveItem(String id, String token) {
        if (id != null && !id.isEmpty()) {
            try {
                return registry.itemById(id);
            } catch (NotFoundException e) {
                return null;
            }
        }
        SlashTokenEncoder.ParsedToken p = SlashTokenEncoder.parseToken(token);
        if (p == null) {
            return null;
        }
        JsonNode slashIdNode = p.payload().path("slashId");
        if (slashIdNode.isTextual() && !slashIdNode.asText().isEmpty()) {
            try {
                return registry.itemById(slashIdNode.asText());
            } catch (NotFoundException e) {
                return null;
            }
        }
        SlashCommandItem last = null;
        for (SlashCommandItem item : registry.list()) {
            if (p.kind().equals(itemKind(item))) {
                last = item;
            }
        }
        return last;
    }

    /** 条目自身不暴露 kind;从其 insertText 内嵌 opaque token 解析,非 opaque/无法解析返回 null。 */
    private static String itemKind(SlashCommandItem item) {
        SlashTokenEncoder.ParsedToken p = SlashTokenEncoder.parseToken(item.insertText());
        return p == null ? null : p.kind();
    }

    // ---- mention.query ----

    private void mentionQuery(RpcContext ctx) throws IOException {
        Sandbox sb = new Sandbox(workspaces.resolve(ctx.strParam("workspace")));
        String path = ctx.optStrParam("path", ".");
        String query = ctx.optStrParam("query", "").trim();
        Path dir = sb.resolveExisting(path);
        if (!Files.isDirectory(dir)) {
            throw new NotFoundException("不是目录: " + path);
        }

        ArrayNode entries = Json.arr();
        if (query.isEmpty()) {
            // 浏览模式:列当前目录顶层(目录优先,再按名;与 fs.list 排序一致)。
            for (Path c : listChildren(dir)) {
                String rel = sb.display(c);
                if (shouldHide(rel)) {
                    continue;
                }
                entries.add(entry(rel, c.getFileName().toString(), Files.isDirectory(c)));
            }
        } else {
            // 搜索模式:rg --files 全量枚举打分(仓库再大也全覆盖),rg 缺失/失败回退
            // 广度优先预算遍历;命中统一按分排序(分高优先,同分短路径优先)+ 截断 10。
            List<Hit> hits = new ArrayList<>();
            if (!collectWithRg(sb, dir, query.toLowerCase(), hits)) {
                collect(dir, sb, query.toLowerCase(), hits, new int[]{MAX_SEARCH_NODES});
            }
            Collator zh = Collator.getInstance(Locale.CHINA);
            hits.sort(Comparator.comparingInt((Hit h) -> -h.score())
                    .thenComparingInt(h -> h.entry().path("fullPath").asText().length())
                    .thenComparing(h -> h.entry().path("fullPath").asText(), zh));
            // 保底配额:注册了建议 provider 时内置文件最多占 limit-RESERVE 条,给 provider
            // 建议留槽(否则文件命中占满 10 条,工作流/任务引用建议永远不可见);provider
            // 建议不足时由「内置回填」用剩余文件命中补满,配额不浪费槽位。未注册 provider
            // 时零行为变化(内置独占全量)。
            boolean hasSuggestProviders = !searchProviders.getSuggestionProviders().isEmpty();
            int builtinCap = hasSuggestProviders
                    ? Math.max(1, MENTION_LIMIT - SUGGEST_MIN_RESERVE)
                    : MENTION_LIMIT;
            int used = 0;
            for (; used < hits.size() && entries.size() < builtinCap; used++) {
                entries.add(hits.get(used).entry());
            }
            // SuggestionProvider 增补聚合(§8.5):内置打分结果之后并入 provider 建议
            appendProviderSuggestions(entries, searchProviders, new SuggestionProvider.SuggestRequest(
                    workspaces.idOfRoot(sb.root().toString()), sb.root(), query, sb.display(dir)),
                    MENTION_LIMIT, providerTimeoutMs);
            // 内置回填:provider 建议占不满保底槽时,剩余内置命中按分序补满(去重防重复)
            if (used < hits.size() && entries.size() < MENTION_LIMIT) {
                Set<String> seen = new HashSet<>();
                for (JsonNode e : entries) {
                    seen.add(e.path("kind").asString("file") + "\u0000" + e.path("path").asString());
                }
                while (used < hits.size() && entries.size() < MENTION_LIMIT) {
                    JsonNode e = hits.get(used++).entry();
                    if (seen.add(e.path("kind").asString("file") + "\u0000" + e.path("path").asString())) {
                        entries.add(e);
                    }
                }
            }
        }
        ctx.ok(Json.obj().set("entries", entries));
    }

    // ---- SuggestionProvider 增补聚合(§8.5 能力接口) ----

    /**
     * 把插件 {@link SuggestionProvider} 的建议增补聚合进内置 @ 搜索结果(§8.5):实现该
     * 能力接口的 provider 为空或内置结果已达上限({@code limit})时原样返回——零行为
     * 变化;provider 建议按 order() 升序(同 order 保持注册先后)追加在内置四档打分
     * 结果之后(调用方按 provider 各自返回序并入,建议项排序由 provider 自理),按
     * {@code kind}+{@code path} 去重(kind 缺省归一 {@code file};多引擎命中同一路径
     * 只计一条),总条数仍受截断约束(截断即终止 provider 循环——mention.query 应答无
     * truncated 标志,与内置静默截断一致);单个 provider 抛异常/超出超时预算
     * ({@code providerTimeoutMs},0 不限时)仅 WARN 跳过(经 {@link SearchProviderInvoker}
     * 护栏,与 search 增补聚合同款接缝/默认值),不影响其余结果与应答;provider 返回
     * null/空列表(或全部建议被去重)不加项。
     *
     * <p><b>统一模型增补字段(§8.5)</b>:provider 建议条目标记 {@code providerId}
     * (建议项自带则尊重不覆盖,否则填 {@code provider.id()})与 {@code score}(仅
     * provider 提供时携带);kind 由建议项自带(缺省归一 file)。内置四档打分条目不带
     * 增补字段(形态不变)。
     */
    static void appendProviderSuggestions(ArrayNode entries, SearchProviderRegistry registry,
            SuggestionProvider.SuggestRequest req, int limit, long providerTimeoutMs) {
        List<SuggestionProvider> providers = registry.getSuggestionProviders();
        if (providers.isEmpty() || entries.size() >= limit) {
            return;
        }
        Set<String> seen = new HashSet<>();
        for (JsonNode e : entries) {
            seen.add(e.path("kind").asString("file") + "\u0000" + e.path("path").asString());
        }
        // 护栏(§8.5):单个 provider 抛异常/超出超时预算仅 WARN 跳过,不影响其余结果
        SearchProviderInvoker invoker = new SearchProviderInvoker("mention.query", providerTimeoutMs);
        outer:
        for (SuggestionProvider provider : providers) {
            List<SuggestionProvider.Suggestion> suggestions = invoker.invoke(provider,
                    () -> provider.suggest(req));
            if (suggestions == null) {
                continue; // 护栏跳过(异常/超时)或 provider 合法返回 null
            }
            for (SuggestionProvider.Suggestion s : suggestions) {
                if (s == null || s.path() == null || s.path().isBlank()) {
                    continue;
                }
                if (entries.size() >= limit) {
                    break outer; // 总条数仍截断(与内置静默截断一致,无标志位)
                }
                if (!seen.add(s.kind() + "\u0000" + s.path())) {
                    continue;
                }
                entries.add(suggestionEntry(s.path(), s.kind(),
                        SearchProvider.providerIdOr(s.providerId(), provider.id()), s.score(),
                        s.metadata()));
            }
        }
    }

    /**
     * provider 建议的结果条目:形状与内置 {@link #entry} 一致({@code name} 取自 path
     * 末段、{@code fullPath} = {@code /}+path);统一模型(§8.5)增补字段
     * {@code providerId}(聚合方填 provider 声明 id,建议项自带则尊重)与 {@code score}
     * (仅 provider 提供时携带)非空才输出;建议项携带 {@code metadata} 元数据袋时原样
     * 并入条目 {@code meta} 字段(§8.5 增补口径 must-ignore——合成建议〔工作流定义名/
     * 任务名引用〕经它携带展示名与对象 id);不探测磁盘存在性——索引型 provider 可
     * 建议近期/未落盘路径,kind 由建议项自带(缺省 file)。
     */
    private static ObjectNode suggestionEntry(String rel, String kind, String providerId,
            Double score, Map<String, Object> metadata) {
        ObjectNode o = Json.obj();
        o.put("path", rel);
        o.put("name", rel.contains("/") ? rel.substring(rel.lastIndexOf('/') + 1) : rel);
        o.put("kind", kind);
        o.put("fullPath", "/" + rel);
        if (providerId != null && !providerId.isBlank()) {
            o.put("providerId", providerId);
        }
        if (score != null) {
            o.put("score", score);
        }
        if (metadata != null && !metadata.isEmpty()) {
            o.set("meta", Json.toJson(metadata));
        }
        return o;
    }

    /** 单条结果:工作区相对 path + name + kind + 业务绝对 fullPath(前端形态)。 */
    private static ObjectNode entry(String rel, String name, boolean directory) {
        ObjectNode o = Json.obj();
        o.put("path", rel);
        o.put("name", name);
        o.put("kind", directory ? "directory" : "file");
        o.put("fullPath", "/" + rel);
        return o;
    }

    /** 搜索命中条目(匹配分 + 结果节点,排序用)。 */
    private record Hit(int score, ObjectNode entry) {
    }

    /**
     * 搜索模式首选枚举:rg --files 全量列出文件(毫秒级、无预算,仓库再大也全覆盖)后
     * 复用同一套四档打分。旧的「广度优先 + {@link #MAX_SEARCH_NODES} 预算」会把预算外的
     * 大半仓库变成搜索盲区,且预算边缘文件随目录内容增删在「可搜/不可搜」间漂移——
     * 表现为偶现搜不到(如万条目 monorepo 中预算序号 ~1878/2000 的配置文件)。
     * 目录候选从文件路径的祖先链派生(rg 不输出目录;纯空目录不进搜索候选,浏览模式
     * 仍可下钻)。rg glob 只做遍历剪枝,Java 侧 {@link #shouldHide} 兜底过滤保持隐藏
     * 规则单点。rg 缺失/启动失败/异常退出且无结果时返回 false,调用方回退预算遍历。
     */
    private boolean collectWithRg(Sandbox sb, Path searchDir, String lowerQuery, List<Hit> hits) {
        if (!rgEngine.available()) {
            return false;
        }
        Path root = sb.root();
        String searchPath;
        try {
            searchPath = sb.display(searchDir);
        } catch (IOException e) {
            log.warn("mention.query rg 枚举失败,回退目录遍历: {}", e.getMessage());
            return false;
        }
        List<String> args = RgSearchEngine.buildFileArgs(List.of(), rgExcludeGlobs(), searchPath);
        Set<String> seenAncestors = new HashSet<>();
        try {
            RgSearchEngine.StreamOutcome r = rgEngine.exec(root, args, line -> {
                addHitWithAncestors(root, RgSearchEngine.relPath(root, line),
                        lowerQuery, hits, seenAncestors);
                return true; // 全量消费:无预算
            });
            rgEngine.finishTruncated(r, hits.size(), "mention.query");
            return true;
        } catch (IOException | InterruptedException | SearchEngineException e) {
            if (e instanceof InterruptedException) {
                Thread.currentThread().interrupt();
            }
            log.warn("mention.query rg 枚举失败,回退目录遍历: {}", e.getMessage());
            return false;
        }
    }

    /** rg 枚举的遍历剪枝 glob(段级排除任意层级的隐藏目录与工作区内 plugins)。 */
    private static List<String> rgExcludeGlobs() {
        List<String> globs = new ArrayList<>();
        for (String name : HIDDEN_DIR_NAMES) {
            globs.add("**/" + name + "/**");
        }
        globs.add("**/plugins/**");
        return globs;
    }

    /** rg 枚举行 → 打分入列:文件本体 + 祖先目录派生(目录按相对路径去重)。 */
    private static void addHitWithAncestors(Path root, String rel, String lowerQuery,
            List<Hit> hits, Set<String> seenAncestors) {
        if (rel.isEmpty() || rel.equals(".") || shouldHide(rel)) {
            return;
        }
        String name = nameOf(rel);
        int score = scoreMatch(lowerQuery, name.toLowerCase(), ("/" + rel).toLowerCase());
        if (score >= 0) {
            hits.add(new Hit(score, entry(rel, name, false)));
        }
        int slash = rel.lastIndexOf('/');
        String ancestor = slash >= 0 ? rel.substring(0, slash) : null;
        while (ancestor != null && !ancestor.isEmpty() && seenAncestors.add(ancestor)) {
            String dirName = nameOf(ancestor);
            int dirScore = scoreMatch(lowerQuery, dirName.toLowerCase(),
                    ("/" + ancestor).toLowerCase());
            if (dirScore >= 0) {
                hits.add(new Hit(dirScore, entry(ancestor, dirName, true)));
            }
            int p = ancestor.lastIndexOf('/');
            ancestor = p >= 0 ? ancestor.substring(0, p) : null;
        }
    }

    /** posix 相对路径最后一段。 */
    private static String nameOf(String rel) {
        int i = rel.lastIndexOf('/');
        return i >= 0 ? rel.substring(i + 1) : rel;
    }

    /**
     * 广度优先收集命中条目(文件 + 目录都参与匹配,与老项目前端 collectAllEntries 一致)。
     * 预算按层消耗:深度优先会让单个巨型子树(如 vendored 源码树)吃光预算,浅层文件
     * 反而搜不到;广度优先保证浅层先入候选,配合打分排序后浅层强命中不被深树淹没。
     * 仅作 rg 不可用时的回退路径(rg 全量枚举见 {@link #collectWithRg})。
     */
    private static void collect(Path root, Sandbox sb, String lowerQuery,
            List<Hit> hits, int[] budget) throws IOException {
        Deque<Path> pending = new ArrayDeque<>();
        pending.add(root);
        while (!pending.isEmpty() && budget[0] > 0) {
            for (Path c : listChildren(pending.poll())) {
                if (budget[0] <= 0) {
                    return;
                }
                budget[0]--;
                String rel = sb.display(c);
                if (shouldHide(rel)) {
                    continue;
                }
                boolean directory = Files.isDirectory(c);
                if (directory) {
                    pending.add(c);
                }
                int score = scoreMatch(lowerQuery,
                        c.getFileName().toString().toLowerCase(),
                        ("/" + rel).toLowerCase());
                if (score >= 0) {
                    hits.add(new Hit(score,
                            entry(rel, c.getFileName().toString(), directory)));
                }
            }
        }
    }

    /**
     * 匹配打分(越大越优,-1 不命中),四档从高到低:
     * 文件名连续命中 &gt; 路径连续命中 &gt; 文件名子序列 &gt; 路径子序列;
     * 档内再加成/扣分:文件名前缀 +300、词首(分隔符后)+150、短文件名微加成,
     * 路径连续按出现位置扣分,子序列按命中跨度扣分(越紧凑越优)。
     */
    private static int scoreMatch(String q, String name, String full) {
        int idx = name.indexOf(q);
        if (idx >= 0) {
            int s = 1000 - Math.min(name.length(), 200);
            if (idx == 0) {
                s += 300;
            } else if (isWordStart(name, idx)) {
                s += 150;
            }
            return s;
        }
        int pidx = full.indexOf(q);
        if (pidx >= 0) {
            return 500 - Math.min(pidx, 200);
        }
        int span = subsequenceSpan(q, name);
        if (span >= 0) {
            return 200 - Math.min(span, 100);
        }
        span = subsequenceSpan(q, full);
        return span >= 0 ? 50 - Math.min(span, 200) : -1;
    }

    /** idx 是否为词首(串首,或前一字符是 - _ . 空格 / 等分隔符)。 */
    private static boolean isWordStart(String s, int idx) {
        if (idx <= 0) {
            return true;
        }
        char prev = s.charAt(idx - 1);
        return prev == '-' || prev == '_' || prev == '.' || prev == ' ' || prev == '/';
    }

    /**
     * 子序列匹配:query 各字符按顺序出现在 target 中(可不连续)。
     * 返回命中跨度(末个命中下标 - 首个命中下标 + 1,紧凑度惩罚用),不命中返回 -1。
     */
    private static int subsequenceSpan(String query, String target) {
        if (query.isEmpty()) {
            return 0;
        }
        int qi = 0;
        int first = -1;
        int last = -1;
        for (int ti = 0; ti < target.length() && qi < query.length(); ti++) {
            if (target.charAt(ti) == query.charAt(qi)) {
                if (first < 0) {
                    first = ti;
                }
                last = ti;
                qi++;
            }
        }
        return qi == query.length() ? last - first + 1 : -1;
    }

    /** 列目录直接子项(目录优先,再按名;与 fs.list 一致)。 */
    private static List<Path> listChildren(Path dir) throws IOException {
        List<Path> children = new ArrayList<>();
        try (DirectoryStream<Path> ds = Files.newDirectoryStream(dir)) {
            ds.forEach(children::add);
        }
        children.sort(Comparator
                .comparing((Path p) -> !Files.isDirectory(p))
                .thenComparing(p -> p.getFileName().toString()));
        return children;
    }

    /**
     * 默认隐藏的目录段(对齐前端 {@code INTERNAL_DIR_NAMES}):VCS / IDE 元数据 +
     * 构建产物 / 依赖目录。这些目录扇出极大(如 {@code node_modules}),若不隐藏,
     * BFS 收集预算 {@link #MAX_SEARCH_NODES} 会被其整棵子树吃光,浅层源码文件
     * (如 {@code src/main/resources/application-dev.yml})根本轮不到被评估。
     */
    private static final Set<String> HIDDEN_DIR_NAMES = Set.of(
            ".git", ".idea", ".vscode",
            "node_modules", "target", "dist", "build", "release", "out", "bin",
            "__pycache__");

    /** 隐藏规则(对齐前端 shouldHideWorkspacePath):/plugins 前缀 + 隐藏目录段。 */
    private static boolean shouldHide(String rel) {
        if (rel == null || rel.isEmpty()) {
            return false;
        }
        if (rel.equals("plugins") || rel.startsWith("plugins/")) {
            return true;
        }
        for (String seg : rel.split("/")) {
            if (HIDDEN_DIR_NAMES.contains(seg)) {
                return true;
            }
        }
        return false;
    }
}
