package dev.everyagent.worker.modules;

import dev.everyagent.contract.json.Json;
import dev.everyagent.contract.rpc.Rpc;
import dev.everyagent.worker.config.WorkerProperties;
import dev.everyagent.worker.hub.HubPool;
import dev.everyagent.worker.os.OsReveal;
import dev.everyagent.plugin.api.event.Channels;
import dev.everyagent.plugin.api.util.AtomicFiles;
import dev.everyagent.worker.proto.RpcMethods;
import dev.everyagent.plugin.api.exception.BadParamsException;
import dev.everyagent.plugin.api.exception.NotFoundException;
import dev.everyagent.worker.rpc.RpcDispatcher;
import dev.everyagent.worker.rpc.RpcContext;
import dev.everyagent.worker.rpc.SandboxViolationException;
import dev.everyagent.worker.tools.EolAgnosticText;
import dev.everyagent.worker.tools.permission.GrantRegistry;
import dev.everyagent.worker.modules.search.RgSearchEngine;
import dev.everyagent.worker.modules.search.SearchEngineException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

import java.io.IOException;
import java.nio.file.AccessDeniedException;
import java.nio.file.DirectoryStream;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Comparator;
import java.util.List;
import java.util.PriorityQueue;

/**
 * 工作区文件模块(架构 §5.4 表):fs.list/tree/read/write/mkdir/move/delete,
 * 全部经 Sandbox jailed;每次调用按 workspace 参数绑定工作区根(多工作区并行);
 * 写操作后广播 fs.changed(带 workspace 字段,前端按当前工作区过滤)。
 *
 * <p>Raw 系列(readRaw/writeRaw/statRaw,机器绝对路径,§5.5):文件标签页用户操作专用,
 * 不携带 workspace 参数,但**同样做合法根校验**(与 fs.* 沙箱同构,§14.6)——词法前缀 +
 * 最近已存在祖先 realpath 双前缀校验,合法根 = 在册工作区根 ∪ 外部授权根 ∪ 技能目录 ∪
 * PermissionGate 在途授权根 ∪ 会话用户放行目录({@link RawRootRegistry});越界抛
 * {@link SandboxViolationException}(wire SANDBOX_DENIED,前端弹确认后经
 * fs.grantRawRoot 放行重试)。fs.browse 保持全盘逐层浏览(仅列名,不返回内容)。
 */
@Component
public class FsService {

    private static final Logger log = LoggerFactory.getLogger(FsService.class);

    /** 单帧内联上限:超过则 rpc.data 分批回传(架构 §5.4);search 分批复用同款阈值(包私有共享)。 */
    public static final int INLINE_MAX = 256 * 1024;
    /** rpc.data 单批大小上限(基础值);search 按文件边界切批,单文件项可超出(不撕裂文件项)。 */
    public static final int CHUNK = 192 * 1024;
    /** 单次写入上限,防协议滥用。 */
    private static final int MAX_WRITE = 16 * 1024 * 1024;

    /** fs.recent 默认返回条数(架构 §5.5:最多 N 个,默认 5)。 */
    private static final int RECENT_DEFAULT_LIMIT = 5;
    /** fs.recent limit 钳制上限(防滥用)。 */
    private static final int RECENT_LIMIT_MAX = 50;
    /** fs.recent stat 数上限:候选超过即终止枚举并置 truncated(防超大工作区拖垮)。 */
    private static final int RECENT_MAX_STATS = 200_000;

    private final WorkspaceManager workspaces;
    private final HubPool pool;
    private final WorkerProperties props;
    /** 系统技能目录只读附加根解析(skills 免授权放行,§7.17;只读操作消费)。 */
    private final SkillsReadonlyRoots skillsReadonlyRoots;
    /** 授权根注册表:只读沙箱并入在途授权根(前端文件页读 AI 本任务经授权读过的文件)。 */
    private final GrantRegistry grants;
    /** Raw 系列会话级用户放行目录(§5.5;fs.grantRawRoot 注册,readRaw/writeRaw/statRaw 校验)。 */
    private final RawRootRegistry rawGrants;
    /** 内置 rg 搜索引擎(fs.recent 的 gitignore 感知文件枚举;null(单测直构)按 rg 缺失走 walkFileTree 回退)。 */
    private final RgSearchEngine rgSearch;

    public FsService(RpcDispatcher dispatcher, WorkspaceManager workspaces, HubPool pool,
            WorkerProperties props, GrantRegistry grants, RawRootRegistry rawGrants,
            RgSearchEngine rgSearch) {
        this.workspaces = workspaces;
        this.pool = pool;
        this.props = props;
        this.skillsReadonlyRoots = new SkillsReadonlyRoots(props);
        this.grants = grants;
        this.rawGrants = rawGrants;
        this.rgSearch = rgSearch;

        dispatcher.register(RpcMethods.FS_LIST, this::list);
        dispatcher.register(RpcMethods.FS_REVEAL, this::reveal);
        dispatcher.register(RpcMethods.FS_REVEAL_IN_OS, this::revealInOs);
        dispatcher.register(RpcMethods.FS_RECENT, this::recent);
        dispatcher.register(RpcMethods.FS_READ, this::read);
        dispatcher.register(RpcMethods.FS_WRITE, this::write);
        dispatcher.register(RpcMethods.FS_MKDIR, this::mkdir);
        dispatcher.register(RpcMethods.FS_MOVE, this::move);
        dispatcher.register(RpcMethods.FS_DELETE, this::delete);
        dispatcher.register(RpcMethods.FS_COPY, this::copy);
        dispatcher.register(RpcMethods.FS_BROWSE, this::browse);
        dispatcher.register(RpcMethods.FS_READ_RAW, this::readRaw);
        dispatcher.register(RpcMethods.FS_WRITE_RAW, this::writeRaw);
        dispatcher.register(RpcMethods.FS_STAT_RAW, this::statRaw);
        dispatcher.register(RpcMethods.FS_GRANT_RAW_ROOT, this::grantRawRoot);
        dispatcher.register(RpcMethods.FS_REPLACE_RAW, this::replaceRaw);
    }

    /**
     * 按机器绝对路径获取文件属性(文件标签页用户操作专用;合法根校验见类注释,§5.5)。
     * 返回与 fs.list 条目同构的字段(name/dir/size/modifiedTs/createdTs)。
     */
    private void statRaw(RpcContext ctx) throws IOException {
        Path file = requireMachineAbsolute(ctx.strParam("path"));
        requireRawAllowed(ctx, file);
        if (!Files.exists(file)) {
            throw new NotFoundException("文件不存在: " + file);
        }
        BasicFileAttributes attrs = statEntry(file);
        ObjectNode o = Json.obj();
        o.put("name", file.getFileName().toString());
        o.put("dir", attrs != null && attrs.isDirectory());
        o.put("size", attrs == null || attrs.isDirectory() ? 0 : attrs.size());
        o.put("modifiedTs", attrs != null ? attrs.lastModifiedTime().toMillis() : 0L);
        o.put("createdTs", attrs != null ? attrs.creationTime().toMillis() : 0L);
        ctx.ok(o);
    }

    // ---- 方法实现 ----

    private void list(RpcContext ctx) throws IOException {
        Sandbox sb = readSandbox(ctx);
        Path dir = sb.resolveExisting(ctx.optStrParam("path", "."));
        if (!Files.isDirectory(dir)) {
            throw new NotFoundException("不是目录: " + ctx.optStrParam("path", "."));
        }
        ArrayNode entries = Json.arr();
        List<Path> children = new ArrayList<>();
        try (DirectoryStream<Path> ds = Files.newDirectoryStream(dir)) {
            ds.forEach(children::add);
        }
        children.sort(Comparator
                .comparing((Path p) -> !Files.isDirectory(p))
                .thenComparing(p -> p.getFileName().toString()));
        for (Path c : children) {
            entries.add(entry(c));
        }
        ctx.ok(Json.obj().set("path", Json.toJson(sb.display(dir))).set("entries", entries));
    }

    /**
     * 浏览目录(方案 B):不经 workspace 沙箱,用于「新建工作区选择目录」前的逐层浏览。
     * - path 缺省/空:返回当前文件系统的所有根/盘符(第一层)。
     * - 否则:列出该绝对路径下的直接子目录(仅目录,不列文件)。
     * - 可选 includeFiles=true:文件与目录一起列出,条目带 kind(file/directory,按文件名混排),
     *   响应加 supportsFiles:true 能力标记(前端探测用);缺省 false 时响应与旧契约逐字节兼容。
     * 依赖运行 worker 进程的文件系统权限;无权限/路径非法时 IO 异常透传为 RPC 错误。
     */
    private void browse(RpcContext ctx) throws IOException {
        String raw = ctx.optStrParam("path", "").trim();
        // RPC 层暂无 optBoolParam,按 optStrParam 既有模式解析;
        // 兼容 JSON 布尔(true/false)与字符串("true"/"false")两种携带方式。
        boolean includeFiles = "true".equalsIgnoreCase(ctx.optStrParam("includeFiles", "false").trim());
        if (raw.isEmpty()) {
            ArrayNode roots = Json.arr();
            for (Path root : java.nio.file.FileSystems.getDefault().getRootDirectories()) {
                ObjectNode e = Json.obj().put("path", root.toString()).put("name", root.toString());
                if (includeFiles) {
                    e.put("kind", "directory"); // 盘符/根必为目录
                }
                roots.add(e);
            }
            ObjectNode res = Json.obj().put("isRoot", true);
            if (includeFiles) {
                res.put("supportsFiles", true);
            }
            ctx.ok(res.set("entries", roots));
            return;
        }
        Path dir = Path.of(raw).toAbsolutePath().normalize();
        if (!Files.isDirectory(dir)) {
            throw new NotFoundException("不是目录: " + dir);
        }
        List<Path> children = new ArrayList<>();
        try (DirectoryStream<Path> ds = Files.newDirectoryStream(dir)) {
            for (Path c : ds) {
                if (includeFiles || Files.isDirectory(c)) {
                    children.add(c);
                }
            }
        }
        children.sort(Comparator.comparing((Path p) -> p.getFileName().toString()));
        ArrayNode entries = Json.arr();
        for (Path c : children) {
            ObjectNode e = Json.obj().put("path", c.toString()).put("name", c.getFileName().toString());
            if (includeFiles) {
                e.put("kind", Files.isDirectory(c) ? "directory" : "file");
            }
            entries.add(e);
        }
        ObjectNode res = Json.obj().put("isRoot", false).put("path", dir.toString());
        if (includeFiles) {
            res.put("supportsFiles", true);
        }
        ctx.ok(res.set("entries", entries));
    }

    /**
     * 按机器绝对路径读取文件(合法根校验见类注释,§5.5)。专供文件标签页的用户操作:
     * 用户点击工具调用里的文件路径 chip 打开文件页,是人工行为而非 AI 工具调用。
     * 应答形态与 fs.read 完全一致(小文件内联 base64、大文件 rpc.data 分批);
     * 大文件**流式分批**读取(INLINE_MAX/CHUNK 同 fs.read),不整读进内存。
     */
    private void readRaw(RpcContext ctx) throws IOException {
        Path file = requireMachineAbsolute(ctx.strParam("path"));
        requireRawAllowed(ctx, file);
        if (!Files.exists(file)) {
            throw new NotFoundException("文件不存在: " + file);
        }
        if (!Files.isRegularFile(file)) {
            throw new NotFoundException("不是文件: " + file);
        }
        long size = Files.size(file);
        if (size <= INLINE_MAX) {
            ctx.ok(Json.obj()
                    .put("path", file.toString())
                    .put("size", size)
                    .put("base64", Base64.getEncoder().encodeToString(Files.readAllBytes(file))));
            return;
        }
        // 大文件:流式按 CHUNK 分批 base64 rpc.data,末帧 ok 汇总(整读会占满堆,曾可被
        // 任意命名空间连接指向超大文件打 OOM;分批语义与 fs.read 逐字节一致)
        Base64.Encoder enc = Base64.getEncoder();
        try (java.io.InputStream in = Files.newInputStream(file)) {
            byte[] buf = new byte[CHUNK];
            long off = 0;
            int n;
            while ((n = in.readNBytes(buf, 0, CHUNK)) > 0) {
                byte[] slice = n == buf.length ? buf : java.util.Arrays.copyOf(buf, n);
                ObjectNode part = Json.obj()
                        .put("offset", off)
                        .put("size", n)
                        .put("base64", enc.encodeToString(slice));
                ctx.data(List.of(part), off + n < size);
                off += n;
            }
        }
        ctx.ok(Json.obj().put("path", file.toString()).put("size", size));
    }

    /**
     * 按机器绝对路径写入文件(合法根校验见类注释,§5.5)。专供文件标签页的用户保存操作。
     * 应答形态与 fs.write 一致(返回 path + size);写后广播 fs.changed(workspace 字段
     * 置空,前端文件树按 workspaceRoot 过滤自然忽略,不影响标签页自身)。
     */
    private void writeRaw(RpcContext ctx) throws IOException {
        Path target = requireMachineAbsolute(ctx.strParam("path"));
        requireRawAllowed(ctx, target);
        byte[] content = decode(ctx.optStrParam("contentBase64", ""));
        if (content.length > MAX_WRITE) {
            throw new BadParamsException("单次写入超过上限 " + MAX_WRITE + " 字节");
        }
        if (target.getParent() != null) {
            Files.createDirectories(target.getParent());
        }
        Files.write(target, content);
        ctx.ok(Json.obj().put("path", target.toString()).put("size", content.length));
    }

    /**
     * 注册 Raw 系列会话级用户放行目录(§5.5):前端收到越界 SANDBOX_DENIED、用户在确认框
     * 显式点「允许」后调用;随后重试原 readRaw/writeRaw/statRaw 即放行。
     * 仅此 RPC 能写 {@link RawRootRegistry}(readRaw 族绝不自动放行)。
     */
    private void grantRawRoot(RpcContext ctx) {
        Path root = rawGrants.grant(ctx.ownerKey(), ctx.strParam("path"));
        ctx.ok(Json.obj().put("root", root.toString()));
    }

    /**
     * 按机器绝对路径做「定位-替换」写(合法根校验见类注释,§5.5)。文件差异标签页「回滚」
     * 专用:读全文 → 行尾宽容定位 {@code oldContent} 的<b>唯一</b>出现(与 update_file 工具
     * 同语义:CRLF/LF 互认、未找到/出现多次一律 BAD_PARAMS,绝不盲改)→ 原位替换为按文件
     * 主导行尾转写的 {@code newContent} → {@link AtomicFiles} 原子落盘,替换区间外逐字节保留。
     * 前端语义 = 反向 update_file:oldContent=差异新文本、newContent=差异旧文本,差异生成后
     * 文件被其他修改 → oldContent 不再命中 → 回滚失败。
     * {@code deleteWhenEmpty=true} 且匹配段覆盖全文件、newContent 为空 → 删除文件而非写
     * 空文件(回滚「新建文件」变更),应答携带 {@code deleted:true}。
     */
    private void replaceRaw(RpcContext ctx) throws IOException {
        Path target = requireMachineAbsolute(ctx.strParam("path"));
        requireRawAllowed(ctx, target);
        String oldContent = ctx.strParam("oldContent");
        String newContent = ctx.optStrParam("newContent", "");
        // RPC 层暂无 optBoolParam,按 browse(includeFiles) 既有模式解析 JSON 布尔与字符串
        boolean deleteWhenEmpty = "true".equalsIgnoreCase(ctx.optStrParam("deleteWhenEmpty", "false").trim());
        if (oldContent.length() > MAX_WRITE || newContent.length() > MAX_WRITE) {
            throw new BadParamsException("单次替换内容超过上限 " + MAX_WRITE + " 字符");
        }
        if (!Files.exists(target)) {
            throw new NotFoundException("文件不存在: " + target);
        }
        if (!Files.isRegularFile(target)) {
            throw new NotFoundException("不是文件: " + target);
        }
        String existing = Files.readString(target, java.nio.charset.StandardCharsets.UTF_8);
        if (existing.indexOf('\0') >= 0) {
            throw new BadParamsException("文件疑似二进制(含 NUL 字节),不支持文本替换");
        }
        int[] span;
        try {
            span = EolAgnosticText.findUniqueEolAgnostic(existing, oldContent);
        } catch (IllegalArgumentException e) {
            throw new BadParamsException(e.getMessage());
        }
        if (span == null) {
            throw new BadParamsException("未找到要替换的内容(文件可能已被其他修改,已拒绝回滚)");
        }
        boolean wholeFile = span[0] == 0 && span[1] == existing.length();
        if (deleteWhenEmpty && newContent.isEmpty() && wholeFile) {
            deleteOne(target);
            ctx.ok(Json.obj().put("path", target.toString()).put("deleted", true));
            return;
        }
        String eol = span[2] == 1 ? "\r\n" : "\n";
        String replaced = existing.substring(0, span[0])
                + EolAgnosticText.fromLf(EolAgnosticText.toLf(newContent), eol)
                + existing.substring(span[1]);
        AtomicFiles.writeText(target, replaced);
        ctx.ok(Json.obj().put("path", target.toString()).put("size", replaced.length()).put("deleted", false));
    }

    /**
     * 定位文件/目录(懒加载树的 reveal 模式):输入工作区内路径,
     * 返回从根到目标逐段 stat 的节点链(旁支零查找,不列任何子目录内容)。
     * 目标不存在抛 NotFoundException;路径畸形(中间段为文件)时链上如实标记。
     */
    private void reveal(RpcContext ctx) throws IOException {
        Sandbox sb = readSandbox(ctx);
        String rel = ctx.strParam("path");
        Path target = sb.resolveExisting(rel); // 校验存在 + 沙箱(realpath 形式)
        Path root = sb.root();
        // 用未 realpath 的规范化路径逐段构造,避免根为符号链接时 relativize 跨根抛错。
        Path norm = root.resolve(rel).normalize();
        ArrayNode chain = Json.arr();
        Path cur = root;
        for (Path segment : root.relativize(norm)) {
            cur = cur.resolve(segment);
            chain.add(entry(cur));
        }
        ctx.ok(Json.obj().put("path", sb.display(target)).set("chain", chain));
    }

    /**
     * 在运行 worker 的宿主系统文件管理器中选中目标(架构 §5.5,对标 VSCode
     * Reveal in File Explorer):Windows explorer /select、macOS open -R、
     * Linux FileManager1 → xdg-open 降级,由 OsReveal 承担;路径经沙箱
     * resolveExisting 校验(防越界/符号链接逃逸)。
     * 远程访问场景窗口在 worker 所在电脑上弹出;无桌面环境时 IO 异常转 RPC 错误。
     */
    private void revealInOs(RpcContext ctx) throws IOException {
        Sandbox sb = readSandbox(ctx);
        Path target = sb.resolveExisting(ctx.strParam("path"));
        OsReveal.reveal(target);
        ctx.ok(Json.obj().put("path", sb.display(target)));
    }

    // ---- fs.recent(架构 §5.5:工作区内最近编辑文件) ----

    /**
     * 列出工作区内最近编辑的文件:按文件修改时间降序,默认前 {@link #RECENT_DEFAULT_LIMIT} 个。
     * 只读(readSandbox jail 兜底,不经 PermissionGate 弹窗),不广播 fs.changed、不写任何状态。
     * <ul>
     *   <li><b>参数</b>:workspace 必带(缺失走 strParam 的 BAD_PARAMS);limit 可选,钳制
     *       1..{@link #RECENT_LIMIT_MAX} 防滥用;扫描根 = 工作区根(不引入 path 参数)。</li>
     *   <li><b>gitignore 感知枚举</b>:复用内置 ripgrep({@code rg --files} 原生遵循 .gitignore,
     *       argv 与 FileNameSearchProvider 同源,默认排除 .git)。</li>
     *   <li><b>安全兜底(逐条强制,与 rg 行为无关)</b>:相对路径任何一段等于 {@code .git} 丢弃;
     *       {@code ..} 逃逸/绝对路径丢弃;仅保留 realpath 仍在工作区根内的普通文件(目录、
     *       符号链接指向根外一律排除)。</li>
     *   <li><b>有界 top-N</b>:最小堆只保最新 N 条,不全量排序;stat 数超 {@link #RECENT_MAX_STATS}
     *       终止枚举并置 truncated;单条 stat 失败逐条跳过(与 fs.list 容错风格一致)。</li>
     *   <li><b>回退</b>:rg 缺失/启动失败/异常退出且零候选 → 纯 Java walkFileTree(跳过 .git 与
     *       全部隐藏目录,gitignore 能力降级可接受);应答以 scanMode=rg/fallback 标注便于排查。</li>
     * </ul>
     * 应答形状:{@code {workspace, scanMode, truncated, files:[{path(相对根,正斜杠), name,
     * dir, size, modifiedTs, createdTs}]}}(条目与 {@link #entry} 同构,额外带前端打开文件
     * 所需的相对路径)。
     */
    private void recent(RpcContext ctx) throws IOException {
        Sandbox sb = readSandbox(ctx);
        Path root = sb.root();
        long limitRaw = ctx.optLongParam("limit", RECENT_DEFAULT_LIMIT);
        int limit = (int) Math.min(RECENT_LIMIT_MAX, Math.max(1L, limitRaw));
        Path rootReal = root.toRealPath();
        RecentTopN top = collectByRg(root, rootReal, limit);
        String scanMode;
        if (top != null) {
            scanMode = "rg";
        } else {
            scanMode = "fallback";
            top = new RecentTopN(limit, rootReal);
            walkFallback(root, top);
        }
        ArrayNode files = Json.arr();
        for (RecentFile f : top.newestFirst()) {
            files.add(Json.obj()
                    .put("path", f.rel())
                    .put("name", f.rel().substring(f.rel().lastIndexOf('/') + 1))
                    .put("dir", false) // 仅普通文件入选;字段集与 fs.list 条目(entry)同构
                    .put("size", f.attrs().size())
                    .put("modifiedTs", f.attrs().lastModifiedTime().toMillis())
                    .put("createdTs", f.attrs().creationTime().toMillis()));
        }
        ctx.ok(Json.obj()
                .put("workspace", sb.root().toString())
                .put("scanMode", scanMode)
                .put("truncated", top.truncated())
                .set("files", files));
    }

    /**
     * rg 模式枚举({@code rg --files},原生遵循 .gitignore):安全兜底过滤 + 容错 stat 后
     * 进有界 top-N。返回 null = rg 不可用/启动失败/异常退出且零候选(引擎按「整体不可用」
     * 语义抛 SearchEngineException),调用方回退 walkFileTree。
     */
    private RecentTopN collectByRg(Path root, Path rootReal, int limit) {
        if (rgSearch == null || !rgSearch.available()) {
            return null; // 单测直构 rgSearch=null 与 rg 二进制缺失同走回退
        }
        RecentTopN top = new RecentTopN(limit, rootReal);
        try {
            // argv 与 FileNameSearchProvider 同源(--hidden --files --no-config --no-messages + 排除 .git);
            // rg 默认仅 git 仓库内应用 .gitignore,工作区非 git 仓库时也必须遵守(§5.5),搜索路径前插入
            // --no-require-git(buildFileArgs 返回可变列表,末位是搜索路径)。
            List<String> args = RgSearchEngine.buildFileArgs(List.of(), List.of(".git/**"), ".");
            args.add(args.size() - 1, "--no-require-git");
            RgSearchEngine.StreamOutcome outcome =
                    rgSearch.exec(root, args, line -> top.fromRgLine(root, line));
            // 收尾语义复用引擎:超时/触顶 → truncated;异常退出且有候选 → 告警 + truncated;
            // 异常退出且零候选 → SearchEngineException → 上层回退 walk
            top.markTruncated(rgSearch.finishTruncated(outcome, top.statted(), "fs-recent"));
            return top;
        } catch (IOException | InterruptedException | SearchEngineException e) {
            if (e instanceof InterruptedException) {
                Thread.currentThread().interrupt();
            }
            log.warn("[fs-recent] rg 枚举失败({}) → 回退 walkFileTree(gitignore 降级)", e.getMessage());
            return null;
        }
    }

    /**
     * fs.recent 回退枚举:纯 Java walkFileTree。不跟随链接(条目物理必在根内,免根内校验;
     * 符号链接 isRegularFile=false 天然排除);跳过 .git 与全部隐藏目录(. 开头,gitignore
     * 能力降级可接受);同样 top-N + stat 触顶(触顶抛 {@link StopWalk} 哨兵终止遍历)。
     */
    private static void walkFallback(Path root, RecentTopN top) throws IOException {
        try {
            Files.walkFileTree(root, new SimpleFileVisitor<>() {
                @Override
                public FileVisitResult preVisitDirectory(Path dir, BasicFileAttributes attrs) {
                    String name = dir.getFileName() == null ? "" : dir.getFileName().toString();
                    if (dir.equals(root) || !(name.equals(".git") || name.startsWith("."))) {
                        return FileVisitResult.CONTINUE; // 根自身不按名字跳过(工作区可命名 .xx)
                    }
                    return FileVisitResult.SKIP_SUBTREE;
                }

                @Override
                public FileVisitResult visitFile(Path file, BasicFileAttributes attrs) {
                    top.fromWalk(root.relativize(file).toString().replace('\\', '/'), attrs);
                    return FileVisitResult.CONTINUE;
                }

                @Override
                public FileVisitResult visitFileFailed(Path file, IOException exc) {
                    return FileVisitResult.CONTINUE; // 不可读条目逐条跳过,不拖垮整棵遍历
                }
            });
        } catch (StopWalk ignored) {
            // stat 触顶哨兵:truncated 已置位,正常收尾
        }
    }

    /** fs.recent 单条候选:相对根 posix 路径 + 修改时间(堆比较键)+ 属性(回包字段)。 */
    private record RecentFile(String rel, long mtime, BasicFileAttributes attrs) {
    }

    /**
     * fs.recent 有界 top-N 收集器:最小堆(堆顶 = 当前第 N 新)只保最新 N 条,触顶淘汰最旧,
     * 不全量排序;stat 数超 {@link #RECENT_MAX_STATS} 置 truncated(rg 模式停消费、fallback
     * 模式终止遍历),防超大工作区拖垮。
     */
    private static final class RecentTopN {
        private final int limit;
        private final Path rootReal;
        private final PriorityQueue<RecentFile> heap =
                new PriorityQueue<>(Comparator.comparingLong(RecentFile::mtime));
        private int statted;
        private boolean truncated;

        RecentTopN(int limit, Path rootReal) {
            this.limit = limit;
            this.rootReal = rootReal;
        }

        int statted() {
            return statted;
        }

        boolean truncated() {
            return truncated;
        }

        void markTruncated(boolean b) {
            truncated |= b;
        }

        /**
         * rg 枚举行:安全兜底过滤 → 容错 stat → top-N 入堆。返回 false = stat 触顶,
         * 令 exec 停止消费并杀 rg(超出的后续行直接跳过)。单行畸形(无法成 Path 等)
         * 只跳过该行,不打垮整个枚举。
         */
        boolean fromRgLine(Path root, String raw) {
            try {
                return processRgLine(root, raw);
            } catch (RuntimeException e) {
                log.debug("[fs-recent] 跳过畸形枚举行 {}: {}", raw, e.toString());
                return true;
            }
        }

        private boolean processRgLine(Path root, String raw) {
            String rel = RgSearchEngine.relPath(root, raw);
            if (disallowed(rel)) {
                return true;
            }
            if (statted >= RECENT_MAX_STATS) {
                truncated = true;
                return false;
            }
            statted++;
            Path p = root.resolve(rel).normalize();
            BasicFileAttributes a = statEntry(p); // 跟随链接读属性;失败返回 null → 逐条跳过
            if (a == null || a.isDirectory()) {
                return true;
            }
            long mtime = a.lastModifiedTime().toMillis();
            if (heap.size() < limit) {
                RecentFile f = verify(p, rel, mtime);
                if (f != null) {
                    heap.add(f);
                }
                return true;
            }
            if (mtime <= heap.peek().mtime()) {
                return true; // 比当前第 N 新还旧:必不入选
            }
            RecentFile f = verify(p, rel, mtime); // 先验后换:验失败保留原 N 条不亏
            if (f != null) {
                heap.poll();
                heap.add(f);
            }
            return true;
        }

        /** fallback 遍历件(walkFileTree 不跟随链接,物理必在根内,免根内校验)。 */
        void fromWalk(String rel, BasicFileAttributes attrs) {
            if (statted >= RECENT_MAX_STATS) {
                truncated = true;
                throw StopWalk.INSTANCE; // visitFile 无停止通道,哨兵异常终止遍历
            }
            statted++;
            if (!attrs.isRegularFile()) {
                return; // 目录/符号链接/其他非常规文件不入选
            }
            long mtime = attrs.lastModifiedTime().toMillis();
            if (heap.size() < limit) {
                heap.add(new RecentFile(rel, mtime, attrs));
            } else if (mtime > heap.peek().mtime()) {
                heap.poll();
                heap.add(new RecentFile(rel, mtime, attrs));
            }
        }

        /** 最新在前(至多 RECENT_LIMIT_MAX 条,直接排)。 */
        List<RecentFile> newestFirst() {
            List<RecentFile> out = new ArrayList<>(heap);
            out.sort(Comparator.comparingLong(RecentFile::mtime).reversed());
            return out;
        }

        /**
         * 入选校验:realpath 必须仍在工作区根内(防符号链接指向根外),且为普通文件
         * (目录、非常规文件一律排除)。
         */
        private RecentFile verify(Path p, String rel, long mtime) {
            Path real;
            try {
                real = p.toRealPath();
            } catch (IOException e) {
                return null;
            }
            if (!real.startsWith(rootReal)) {
                return null;
            }
            try {
                BasicFileAttributes ra = Files.readAttributes(real, BasicFileAttributes.class,
                        LinkOption.NOFOLLOW_LINKS);
                return ra.isRegularFile() ? new RecentFile(rel, mtime, ra) : null;
            } catch (IOException e) {
                return null;
            }
        }

        /**
         * 安全兜底(逐条强制,与 rg 行为无关):绝对路径、任何一段为 {@code ..} 或
         * {@code .git} 的相对路径一律丢弃。
         */
        private static boolean disallowed(String rel) {
            try {
                if (Path.of(rel).isAbsolute()) {
                    return true;
                }
            } catch (RuntimeException e) {
                return true; // 成不了 Path 的畸形行按丢弃处理
            }
            for (String seg : rel.split("/")) {
                if (seg.equals("..") || seg.equals(".git")) {
                    return true;
                }
            }
            return false;
        }
    }

    /** stat 触顶终止 walkFileTree 的哨兵异常(纯控制流,不填栈,walkFallback 本地捕获)。 */
    private static final class StopWalk extends RuntimeException {
        private static final StopWalk INSTANCE = new StopWalk();

        private StopWalk() {
            super(null, null, false, false);
        }
    }

    private void read(RpcContext ctx) throws IOException {
        Sandbox sb = readSandbox(ctx);
        Path file = sb.resolveExisting(ctx.strParam("path"));
        if (!Files.isRegularFile(file)) {
            throw new NotFoundException("不是文件: " + ctx.strParam("path"));
        }
        byte[] bytes = Files.readAllBytes(file);
        if (bytes.length <= INLINE_MAX) {
            ctx.ok(Json.obj()
                    .put("path", sb.display(file))
                    .put("size", bytes.length)
                    .put("base64", Base64.getEncoder().encodeToString(bytes)));
            return;
        }
        // 大文件:base64 分批 rpc.data,末帧 ok 汇总
        Base64.Encoder enc = Base64.getEncoder();
        for (int off = 0; off < bytes.length; off += CHUNK) {
            int len = Math.min(CHUNK, bytes.length - off);
            ObjectNode part = Json.obj()
                    .put("offset", off)
                    .put("size", len)
                    .put("base64", enc.encodeToString(java.util.Arrays.copyOfRange(bytes, off, off + len)));
            ctx.data(List.of(part), off + len < bytes.length);
        }
        ctx.ok(Json.obj().put("path", sb.display(file)).put("size", bytes.length));
    }

    private void write(RpcContext ctx) throws IOException {
        Sandbox sb = sandbox(ctx);
        Path target = sb.resolveTarget(ctx.strParam("path"));
        // contentBase64 允许空串/缺省 = 写空文件(新建空文件场景),不是参数缺失。
        byte[] content = decode(ctx.optStrParam("contentBase64", ""));
        if (content.length > MAX_WRITE) {
            throw new BadParamsException("单次写入超过上限 " + MAX_WRITE + " 字节");
        }
        Files.createDirectories(target.getParent());
        Files.write(target, content);
        changed(ctx, sb, sb.display(target), "write");
        ctx.ok(Json.obj().put("path", sb.display(target)).put("size", content.length));
    }

    private void mkdir(RpcContext ctx) throws IOException {
        Sandbox sb = sandbox(ctx);
        Path target = sb.resolveTarget(ctx.strParam("path"));
        Files.createDirectories(target);
        changed(ctx, sb, sb.display(target), "mkdir");
        ctx.ok(Json.obj().put("path", sb.display(target)));
    }

    private void move(RpcContext ctx) throws IOException {
        Sandbox sb = sandbox(ctx);
        Path from = sb.resolveExisting(ctx.strParam("from"));
        sb.requireNotRoot(from);
        Path to = sb.resolveTarget(ctx.strParam("to"));
        Files.createDirectories(to.getParent());
        Files.move(from, to);
        String display = sb.display(from);
        changed(ctx, sb, display, "delete");
        changed(ctx, sb, sb.display(to), "write");
        ctx.ok(Json.obj().put("from", display).put("to", sb.display(to)));
    }

    private void delete(RpcContext ctx) throws IOException {
        Sandbox sb = sandbox(ctx);
        Path target = sb.resolveExisting(ctx.strParam("path"));
        sb.requireNotRoot(target);
        deleteRecursively(target);
        changed(ctx, sb, sb.display(target), "delete");
        ctx.ok(Json.obj().put("path", sb.display(target)));
    }

    /**
     * 递归复制文件/目录(资源树「复制/粘贴」,对标 VSCode explorer Copy/Paste):
     * from 必须存在且非工作区根;to 为完整目标路径(含新名)——目标已存在时拒绝
     * (FileAlreadyExistsException → BAD_PARAMS,前端负责探测同名并生成「- 副本」后缀);
     * 目标位于源子树内拒绝(否则目录递归复制一边遍历一边在自身之下创建新文件,无限
     * 递归直到路径超长/磁盘爆满);符号链接按链接自身复制(NOFOLLOW——不跟随,链接
     * 指向祖先形成循环时也不会无限下钻,悬空链接同样可复制)。成功后广播 fs.changed
     * (kind=write,前端刷新目标所在目录)。
     */
    private void copy(RpcContext ctx) throws IOException {
        Sandbox sb = sandbox(ctx);
        Path from = sb.resolveExisting(ctx.strParam("from"));
        sb.requireNotRoot(from);
        Path to = sb.resolveTarget(ctx.strParam("to"));
        if (to.startsWith(from)) {
            throw new BadParamsException("复制目标不能位于源目录内: " + sb.display(to));
        }
        if (Files.exists(to)) {
            throw new BadParamsException("目标已存在: " + sb.display(to));
        }
        copyRecursively(from, to);
        changed(ctx, sb, sb.display(to), "write");
        ctx.ok(Json.obj().put("from", sb.display(from)).put("to", sb.display(to)));
    }

    /**
     * 递归复制单棵子树。目录项判型用 NOFOLLOW(符号链接按链接自身属性 → 走文件
     * 分支),链接以 {@link LinkOption#NOFOLLOW_LINKS} 复制链接本身(悬空链接可复制);
     * 属性不可读的条目(Windows LX symlink 等 reparse 点)同样退化为按文件复制,
     * 不拖垮整棵复制。
     */
    private static void copyRecursively(Path from, Path to) throws IOException {
        boolean isDir;
        try {
            isDir = Files.readAttributes(from, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS).isDirectory();
        } catch (IOException e) {
            isDir = false;
        }
        if (isDir) {
            Files.createDirectories(to);
            try (DirectoryStream<Path> ds = Files.newDirectoryStream(from)) {
                for (Path c : ds) {
                    copyRecursively(c, to.resolve(c.getFileName()));
                }
            }
            return;
        }
        if (to.getParent() != null) {
            Files.createDirectories(to.getParent());
        }
        try {
            Files.copy(from, to, LinkOption.NOFOLLOW_LINKS);
        } catch (java.nio.file.FileAlreadyExistsException e) {
            throw new BadParamsException("目标已存在: " + to);
        }
    }

    // ---- 内部 ----

    /**
     * readRaw/writeRaw/statRaw 契约校验:path 必须是机器绝对路径。
     * Windows 上 {@code Path.of("/x")} 是**盘符相对路径**(相对 worker 进程当前盘),
     * {@code toAbsolutePath()} 会静默解析成如 {@code C:\x}——曾把前端误传的
     * {@code /.everyagent/t.txt} 静默变成 {@code C:\.everyagent\t.txt} 报 NOT_FOUND
     * (writeRaw 更有写错盘的隐患),故非绝对路径一律显式拒绝,不靠进程 CWD 兜底。
     */
    private static Path requireMachineAbsolute(String raw) {
        Path path = Path.of(raw);
        if (!path.isAbsolute()) {
            throw new BadParamsException("path 必须是机器绝对路径: " + raw);
        }
        return path.normalize();
    }

    // ---- Raw 系列合法根校验(§5.5/§14.6) ----

    /**
     * Raw 系列合法根并集(realpath 为主、词法形态并存):全部在册工作区根(词法+realpath)
     * ∪ 各工作区外部授权根(§7.17)∪ 系统技能目录(§7.17;Raw 系列读写均放行,设置页
     * skill 编辑走 writeRaw)∪ PermissionGate 在途授权根(全主体并集,任务收口驱逐即失效)
     * ∪ 本会话用户放行目录({@link RawRootRegistry})。依赖可为 null(单测直构场景)按空集退化。
     */
    private List<Path> rawAllowedRoots(RpcContext ctx) {
        List<Path> roots = new ArrayList<>();
        if (workspaces != null) {
            for (WorkspaceManager.Registered r : workspaces.list()) {
                try {
                    WorkspaceManager.Root root = workspaces.resolve(r.root());
                    roots.add(root.path());
                    roots.add(root.realPath());
                } catch (IOException | RuntimeException e) {
                    // 缺失工作区(待纠正路径)跳过:其下路径本就不可达
                }
                for (String ext : r.externalRoots()) {
                    roots.add(Path.of(ext));
                }
            }
        }
        roots.addAll(skillsReadonlyRoots.get());
        if (grants != null) {
            roots.addAll(grants.allExtraRoots());
        }
        if (rawGrants != null) {
            roots.addAll(rawGrants.rootsOf(ctx.ownerKey()));
        }
        return roots;
    }

    /**
     * Raw 系列越界校验:词法前缀(norm.startsWith)与最近已存在祖先 realpath 前缀
     * **双前缀同时命中**任一合法根才放行(与 {@link Sandbox#resolveExisting}/
     * {@code resolveTarget} 的 allowed/allowedReal 双闸同构,防中间符号链接逃逸)。
     * 越界抛 {@link SandboxViolationException}(wire SANDBOX_DENIED,前端弹确认放行)。
     */
    private void requireRawAllowed(RpcContext ctx, Path target) {
        Path norm = target.toAbsolutePath().normalize();
        Path real = realAnchor(norm);
        List<Path> roots = rawAllowedRoots(ctx);
        boolean lexicalOk = false;
        boolean realOk = false;
        for (Path root : roots) {
            if (!lexicalOk && norm.startsWith(root)) {
                lexicalOk = true;
            }
            if (!realOk && real != null && real.startsWith(root)) {
                realOk = true;
            }
        }
        if (real != null && lexicalOk && realOk) {
            return;
        }
        throw new SandboxViolationException("路径越界: " + norm
                + "(fs.*Raw 仅允许工作区/外部授权根/技能目录/本会话已放行目录;"
                + "需前端确认放行后经 fs.grantRawRoot 注册重试)");
    }

    /**
     * 目标(或其最近已存在祖先)的 realpath:写入目标可不存在,对最近已存在祖先做
     * realpath(父目录为符号链接指向工作区外同拒);祖先存在但跟随 realpath 失败
     * (Windows 上不可解析的 reparse 点,如 LX symlink)回退 NOFOLLOW 读链接自身,
     * 仍失败返回 null(按越界处理,交给存在性检查给出可读错误)。
     */
    private static Path realAnchor(Path norm) {
        Path probe = norm;
        while (probe != null && !Files.exists(probe)) {
            probe = probe.getParent();
        }
        if (probe == null) {
            return null;
        }
        try {
            return probe.toRealPath();
        } catch (IOException e) {
            try {
                return probe.toRealPath(LinkOption.NOFOLLOW_LINKS);
            } catch (IOException e2) {
                return null;
            }
        }
    }

    /**
     * 只读操作(read/list/reveal)沙箱:工作区根 + 该工作区外部授权根(externalRoots,
     * 用户显式选择=已授权,§7.17)+ 系统技能目录只读根(skills 免授权放行,§7.17)
     * + PermissionGate 在途授权根(全主体并集;任务收口 gate.evict 驱逐即失效)。
     * 前端「打开文件」标签页读取 AI 已读的 skill/外部授权/本任务经授权读过的文件
     * (如工具调用里的工作区外路径 chip)时经此放行,与 read_file 同源(ARCHITECTURE §7 fs.* 行)。
     */
    private Sandbox readSandbox(RpcContext ctx) throws IOException {
        WorkspaceManager.Root root = workspaces.resolve(ctx.strParam("workspace"));
        List<Path> roots = new ArrayList<>(workspaces.externalRootsOf(root.path().toString()));
        roots.addAll(skillsReadonlyRoots.get());
        roots.addAll(grants.allExtraRoots());
        return new Sandbox(root, roots);
    }

    /**
     * 写操作(write/mkdir/move/delete)沙箱:工作区根 + 外部授权根(externalRoots 语义 =
     * 完全读写,§7.17)+ 系统技能目录(skills 读写放行,§7.17)。
     */
    private Sandbox sandbox(RpcContext ctx) throws IOException {
        WorkspaceManager.Root root = workspaces.resolve(ctx.strParam("workspace"));
        List<Path> roots = new ArrayList<>(workspaces.externalRootsOf(root.path().toString()));
        roots.addAll(skillsReadonlyRoots.get());
        return new Sandbox(root, roots);
    }

    private static byte[] decode(String base64) {
        try {
            return Base64.getDecoder().decode(base64);
        } catch (IllegalArgumentException e) {
            throw new BadParamsException("contentBase64 不是合法 base64");
        }
    }

    private static void deleteRecursively(Path p) throws IOException {
        if (Files.isDirectory(p)) {
            try (DirectoryStream<Path> ds = Files.newDirectoryStream(p)) {
                for (Path c : ds) {
                    deleteRecursively(c);
                }
            }
        }
        deleteOne(p);
    }

    /**
     * 删除单个文件/空目录。Windows 上带只读属性的文件(典型如 git pack 的 .idx/.pack/.rev,
     * git 默认置只读)DeleteFile 会抛 AccessDeniedException,导致整棵含 .git 的目录无法删除;
     * 此处捕获后清掉只读属性重试一次,仍失败则抛回原异常。非 DOS 文件系统无 dos:readonly 视图,
     * 清属性抛 UnsupportedOperationException/IOException 时同样回退抛原异常。
     */
    private static void deleteOne(Path p) throws IOException {
        try {
            Files.deleteIfExists(p);
        } catch (AccessDeniedException e) {
            try {
                Files.setAttribute(p, "dos:readonly", false);
            } catch (UnsupportedOperationException | IOException ignored) {
                throw e;
            }
            Files.deleteIfExists(p);
        }
    }

    /**
     * 目录条目 stat。单条目属性不可读时容错降级,不拖垮整个目录枚举:典型场景是
     * Windows 上不可解析的 reparse 点(如 WSL/npm 生成的 LX symlink,Win32 跟随
     * 链接读属性报 ERROR_CANT_ACCESS_FILE「系统无法访问此文件」,曾把整个 fs.list
     * 打成 INTERNAL 错误、搜索侧边栏文件名搜索整树报错)。跟随读失败先回退
     * NOFOLLOW 读链接自身属性(悬空/坏链接仍有真实的 size/mtime),仍失败按
     * dir=false、时间戳 0 的普通文件条目返回(前端按「未知」展示)。
     */
    private ObjectNode entry(Path p) {
        BasicFileAttributes a = statEntry(p);
        ObjectNode o = Json.obj();
        o.put("name", p.getFileName().toString());
        o.put("dir", a != null && a.isDirectory());
        o.put("size", a == null || a.isDirectory() ? 0 : a.size());
        o.put("modifiedTs", a != null ? a.lastModifiedTime().toMillis() : 0L);
        o.put("createdTs", a != null ? a.creationTime().toMillis() : 0L);
        return o;
    }

    /**
     * 跟随链接读基本属性;失败(悬空链接/不可解析 reparse 点)回退 NOFOLLOW 读
     * 链接自身,仍失败返回 null(调用方按「未知」降级)。部分平台无 birth time 时
     * creationTime 返回纪元 0,同样由前端按「未知」处理。
     */
    private static BasicFileAttributes statEntry(Path p) {
        try {
            return Files.readAttributes(p, BasicFileAttributes.class);
        } catch (IOException e) {
            try {
                return Files.readAttributes(p, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
            } catch (IOException e2) {
                return null;
            }
        }
    }

    /** fs.changed 通知发往操作发起者的全部 hub 连接(按 ownerKey 扇出)。 */
    private void changed(RpcContext ctx, Sandbox sb, String path, String kind) {
        ObjectNode payload = Json.obj().put("path", path).put("kind", kind)
                .put("workspace", sb.root().toString());
        pool.pubForOwner(ctx.ownerKey(),
                Channels.workerEvt(ctx.ownerKey(), props.getWorkerId()),
                "fs.changed", null, payload, null);
    }
}
