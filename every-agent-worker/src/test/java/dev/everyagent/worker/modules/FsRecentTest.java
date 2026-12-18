package dev.everyagent.worker.modules;

import dev.everyagent.contract.json.Json;
import dev.everyagent.worker.config.WorkerProperties;
import dev.everyagent.worker.hub.HubLink;
import dev.everyagent.plugin.api.event.Channels;
import dev.everyagent.worker.modules.search.RgSearchEngine;
import dev.everyagent.worker.proto.RpcMethods;
import dev.everyagent.worker.rpc.RpcDispatcher;
import dev.everyagent.worker.tools.RipgrepBinary;
import dev.everyagent.worker.tools.permission.GrantRegistry;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ObjectNode;

import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * fs.recent(工作区内最近编辑文件,架构 §5.5)的契约单元测试(不依赖 Spring/真实 hub):
 * <ul>
 *   <li><b>回退路径</b>(rgSearch=null → walkFileTree):mtime 降序、默认 limit 5、
 *       .git/隐藏目录跳过、limit 钳制 1..50;</li>
 *   <li><b>rg 路径</b>(locateRg 拿到真实内置 rg 才跑):.gitignore 感知(ignored 文件不出现)、
 *       scanMode=rg、hidden 非 ignored 文件入选;</li>
 *   <li><b>安全兜底</b>:指向根外的符号链接两种模式都排除;workspace 缺参 BAD_PARAMS。</li>
 * </ul>
 * 真实 RpcDispatcher 分发 + mock HubLink 捕获出站帧,断言落在 wire 形态上(与 FsBrowseTest 同款)。
 */
class FsRecentTest {

    /** 基准时刻:种子文件显式 setLastModifiedTime,排序断言不受写盘顺序影响。 */
    private static final Instant BASE = Instant.now().truncatedTo(java.time.temporal.ChronoUnit.SECONDS);

    @TempDir
    Path tempDir;

    private RpcDispatcher dispatcher;
    private WorkerProperties props;
    private WorkspaceManager wm;
    private Path ws;

    @BeforeEach
    void setUp() throws Exception {
        dispatcher = new RpcDispatcher(null, new WorkerProperties());
        props = new WorkerProperties();
        props.setHomeDir(tempDir.resolve("home").toString());
        wm = new WorkspaceManager(props, dispatcher, null, null, null);
        wm.init();
        ws = tempDir.resolve("ws");
        Files.createDirectories(ws);
        wm.resolveAndRegister(ws.toString());
    }

    /**
     * 种子工作区(mtime 显式设定,新→旧:ignored.log > .gitignore > util.java > main.java >
     * b.txt > a.txt;.git/HEAD 与 .cache/h.txt 比 .gitignore 更新):
     * <ul>
     *   <li>{@code .git/HEAD}(T+9):任何模式都必须排除;</li>
     *   <li>{@code ignored.log}(T+8,被 .gitignore 忽略):rg 模式排除、fallback 降级包含;</li>
     *   <li>{@code .cache/h.txt}(T+7,隐藏目录):fallback 排除、rg(--hidden)包含;</li>
     *   <li>{@code .gitignore}(T-2)、{@code src/util.java}(T-4)、{@code src/main.java}(T-6)、
     *       {@code b.txt}(T-8)、{@code a.txt}(T-10)。</li>
     * </ul>
     */
    private void seedWorkspace() throws Exception {
        write(ws, ".gitignore", "ignored.log\n", BASE.minus(Duration.ofMinutes(2)));
        write(ws.resolve("src"), "main.java", "m", BASE.minus(Duration.ofMinutes(6)));
        write(ws.resolve("src"), "util.java", "u", BASE.minus(Duration.ofMinutes(4)));
        write(ws, "a.txt", "a", BASE.minus(Duration.ofMinutes(10)));
        write(ws, "b.txt", "bb", BASE.minus(Duration.ofMinutes(8)));
        write(ws.resolve(".git"), "HEAD", "ref: refs/heads/main\n", BASE.plus(Duration.ofMinutes(9)));
        write(ws, "ignored.log", "noise", BASE.plus(Duration.ofMinutes(8)));
        write(ws.resolve(".cache"), "h.txt", "hidden", BASE.plus(Duration.ofMinutes(7)));
    }

    private static Path write(Path dir, String name, String content, Instant mtime) throws IOException {
        Files.createDirectories(dir);
        Path f = dir.resolve(name);
        Files.writeString(f, content);
        Files.setLastModifiedTime(f, FileTime.from(mtime));
        return f;
    }

    /** 挂载被测 FsService:rg=null 走 walkFileTree 回退,否则走真实 rg(--files)。 */
    private void mount(RgSearchEngine rg) {
        // readSandbox 需要真实 GrantRegistry(allExtraRoots 只读 byTask map,null 依赖安全)
        new FsService(dispatcher, wm, null, props,
                new GrantRegistry(null, props, null, null, null), null, rg);
    }

    /** 发起一次 fs.recent(经真实分发器,虚拟线程异步执行),等到唯一应答后返回 {event, payload}。 */
    private JsonNode call(ObjectNode params) throws Exception {
        CountDownLatch replied = new CountDownLatch(1);
        List<Object[]> out = new ArrayList<>();
        HubLink link = mock(HubLink.class);
        when(link.k()).thenReturn("k");
        when(link.workerId()).thenReturn("w");
        doAnswer(inv -> {
            out.add(inv.getArguments());
            replied.countDown();
            return null;
        }).when(link).pub(any(), any(), any(), any(), any());

        ObjectNode payload = Json.obj().put("reqId", "req-" + System.nanoTime())
                .put("method", RpcMethods.FS_RECENT);
        payload.set("params", params);
        ObjectNode frame = Json.obj()
                .put("channel", Channels.workerCmd("k", "w"))
                .put("event", "rpc");
        frame.set("payload", payload);
        dispatcher.onHubMessage(link, frame);

        assertTrue(replied.await(15, TimeUnit.SECONDS), "fs.recent 未在 15s 内应答");
        Object[] args = out.get(0); // 同一 reqId 至多一次 ok/err(§14.3)
        return Json.obj().put("event", (String) args[1]).set("payload", (JsonNode) args[3]);
    }

    /** 断言应答为 rpc.ok 并取出 result 节点。 */
    private static JsonNode okResult(JsonNode reply) {
        assertEquals("rpc.ok", reply.path("event").asString(), reply.toString());
        return reply.path("payload").path("result");
    }

    /** result.files 的 path 列表(相对根 posix 路径)。 */
    private static List<String> rels(JsonNode result) {
        List<String> ns = new ArrayList<>();
        result.path("files").forEach(e -> ns.add(e.path("path").asString()));
        return ns;
    }

    // ---- 回退路径(rgSearch=null → walkFileTree) ----

    @Test
    void fallbackOrdersByMtimeDescAndSkipsGitAndHiddenDirs() throws Exception {
        seedWorkspace();
        mount(null);
        JsonNode result = okResult(call(Json.obj().put("workspace", ws.toString())));
        assertEquals("fallback", result.path("scanMode").asString(), result.toString());
        assertFalse(result.path("truncated").asBoolean(true), result.toString());
        assertEquals(ws.toAbsolutePath().normalize().toString(), result.path("workspace").asString());
        // 默认 limit=5;.git(最新)与 .cache 隐藏目录被跳过,ignored.log 是 fallback 的 gitignore 降级
        assertEquals(List.of("ignored.log", ".gitignore", "src/util.java", "src/main.java", "b.txt"),
                rels(result), result.toString());
        for (JsonNode e : result.path("files")) {
            assertTrue(e.has("path") && e.has("name") && e.has("dir") && e.has("size")
                    && e.has("modifiedTs") && e.has("createdTs"), "条目应与 fs.list 条目同构: " + e);
            assertFalse(e.path("dir").asBoolean(true), "只返回普通文件: " + e);
            assertFalse(e.path("path").asString().contains("\\"), "相对路径应为正斜杠: " + e);
        }
        // mtime 降序
        var it = result.path("files").iterator();
        long prev = Long.MAX_VALUE;
        while (it.hasNext()) {
            long ts = it.next().path("modifiedTs").asLong();
            assertTrue(ts <= prev, "应按修改时间降序: " + result);
            prev = ts;
        }
    }

    @Test
    void fallbackClampsLimitToRange() throws Exception {
        seedWorkspace();
        mount(null);
        // limit=2:取最新两条
        JsonNode r2 = okResult(call(Json.obj().put("workspace", ws.toString()).put("limit", 2)));
        assertEquals(List.of("ignored.log", ".gitignore"), rels(r2), r2.toString());
        // limit=0 钳到 1
        JsonNode r0 = okResult(call(Json.obj().put("workspace", ws.toString()).put("limit", 0)));
        assertEquals(List.of("ignored.log"), rels(r0), r0.toString());
        // limit=999 钳到 50:全部候选(fallback 6 个普通文件)
        JsonNode r999 = okResult(call(Json.obj().put("workspace", ws.toString()).put("limit", 999)));
        assertEquals(6, r999.path("files").size(), r999.toString());
    }

    @Test
    void missingWorkspaceParamIsBadParams() throws Exception {
        seedWorkspace();
        mount(null);
        JsonNode reply = call(Json.obj().put("limit", 3));
        assertEquals("rpc.err", reply.path("event").asString(), reply.toString());
        assertEquals("BAD_PARAMS", reply.path("payload").path("code").asString());
    }

    @Test
    void symlinkPointingOutsideRootExcludedInFallback() throws Exception {
        seedWorkspace();
        Path outside = Files.writeString(tempDir.resolve("outside-secret.txt"), "secret");
        try {
            Files.createSymbolicLink(ws.resolve("link.txt"), outside);
        } catch (IOException | UnsupportedOperationException e) {
            Assumptions.assumeTrue(false, "环境不支持创建符号链接,跳过(" + e + ")");
        }
        Files.setLastModifiedTime(ws.resolve("link.txt"),
                FileTime.from(BASE.plus(Duration.ofMinutes(30))));
        mount(null);
        // fallback walkFileTree 不跟随链接:链接 isRegularFile=false,天然排除
        JsonNode result = okResult(call(Json.obj().put("workspace", ws.toString())));
        assertFalse(rels(result).contains("link.txt"), "指向根外的链接不得入选: " + result);
    }

    // ---- rg 路径(locateRg 拿到真实内置 rg 才跑;缺失则跳过,CI 无 rg 不红) ----

    @Test
    void rgModeRespectsGitignoreAndIncludesHidden() throws Exception {
        Path rg = locateRg();
        Assumptions.assumeTrue(rg != null, "环境无内置 rg,跳过 rg 模式用例");
        seedWorkspace();
        WorkerProperties rgProps = new WorkerProperties();
        rgProps.setHomeDir(props.getHomeDir());
        rgProps.getTools().setRgPath(rg.toString());
        mount(new RgSearchEngine(new RipgrepBinary(rgProps), rgProps));
        JsonNode result = okResult(call(Json.obj().put("workspace", ws.toString())));
        assertEquals("rg", result.path("scanMode").asString(), result.toString());
        // .gitignore 生效:ignored.log(最新)不出现;--hidden 使 .cache/h.txt(次新)入选;
        // .git 永远排除;mtime 降序 → 首条 h.txt
        List<String> files = rels(result);
        assertEquals(".cache/h.txt", files.get(0), result.toString());
        assertFalse(files.contains("ignored.log"), ".gitignore 文件不得出现: " + result);
        assertFalse(files.stream().anyMatch(p -> p.contains(".git/")), ".git 树不得出现: " + result);
        assertTrue(files.contains(".gitignore"), result.toString());
    }

    @Test
    void rgModeExcludesSymlinkPointingOutsideRoot() throws Exception {
        Path rg = locateRg();
        Assumptions.assumeTrue(rg != null, "环境无内置 rg,跳过 rg 模式符号链接用例");
        seedWorkspace();
        Path outside = Files.writeString(tempDir.resolve("outside-secret.txt"), "secret");
        try {
            Files.createSymbolicLink(ws.resolve("link.txt"), outside);
        } catch (IOException | UnsupportedOperationException e) {
            Assumptions.assumeTrue(false, "环境不支持创建符号链接,跳过(" + e + ")");
        }
        Files.setLastModifiedTime(ws.resolve("link.txt"),
                FileTime.from(BASE.plus(Duration.ofMinutes(30))));
        WorkerProperties rgProps = new WorkerProperties();
        rgProps.setHomeDir(props.getHomeDir());
        rgProps.getTools().setRgPath(rg.toString());
        mount(new RgSearchEngine(new RipgrepBinary(rgProps), rgProps));
        JsonNode result = okResult(call(Json.obj().put("workspace", ws.toString())));
        assertEquals("rg", result.path("scanMode").asString(), result.toString());
        assertFalse(rels(result).contains("link.txt"), "realpath 越根的链接不得入选: " + result);
    }

    /** 测试环境 rg 定位(与 RgSearchEngineTest.locateRg 同款:程序根 runtime/bin → 模块父目录 → PATH)。 */
    static Path locateRg() {
        boolean win = System.getProperty("os.name").toLowerCase(Locale.ROOT).contains("win");
        String name = win ? "rg.exe" : "rg";
        for (String base : List.of("runtime/bin", "../runtime/bin")) {
            Path p = Path.of(base, name).toAbsolutePath().normalize();
            if (Files.isRegularFile(p) && Files.isExecutable(p)) {
                return p;
            }
        }
        String path = System.getenv("PATH");
        if (path != null) {
            for (String dir : path.split(File.pathSeparator)) {
                if (dir.isBlank()) {
                    continue;
                }
                Path p = Path.of(dir.trim()).resolve(name);
                if (Files.isRegularFile(p) && Files.isExecutable(p)) {
                    return p;
                }
            }
        }
        return null;
    }
}
