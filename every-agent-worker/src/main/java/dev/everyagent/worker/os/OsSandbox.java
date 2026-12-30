package dev.everyagent.worker.os;

import dev.everyagent.worker.config.WorkerProperties;
import dev.everyagent.worker.plugin.registry.SandboxProviderRegistry;
import dev.everyagent.plugin.api.spi.ExecResult;
import dev.everyagent.plugin.api.spi.NativeExec;
import dev.everyagent.plugin.api.spi.SandboxBackend;
import dev.everyagent.plugin.api.spi.SandboxProvider.SandboxConfig;

import jakarta.annotation.PostConstruct;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

/**
 * OS 级进程沙箱门面（瘦身版）。
 *
 * <p>职责：作为 DIRECT 默认沙箱实现 {@link SandboxBackend}（grant/revoke no-op、
 * 翻译恒等），以及提供通用宿主进程执行服务（{@link #spawnNative}）。
 *
 * <p>沙箱后端（codex / wsl-ubuntu）由独立插件通过
 * {@link SandboxProviderRegistry} 注册;本类实现 SPI 接口作为 DIRECT 默认行为,
 * 并在解析到 SPI 后端时把 {@code id()/grant()/revoke()/toSandbox()/toHost()}
 * <strong>转发</strong>给它。
 * 后端解析按注册表代次惰性完成（插件注册晚于本类初始化,见 §7.10）。
 *
 * <p>核心的宿主访问工具（"允许AI访问电脑"开关）直接通过 ProcessBuilder 执行,
 * 不经本类 delegate。
 */
@Component
public final class OsSandbox implements SandboxBackend, NativeExec {

    private static final Logger log = LoggerFactory.getLogger(OsSandbox.class);

    /** 单流输出字符上限(stdout / stderr 各自适用):超出截断,防止超大输出撑爆上下文 / 内存。 */
    private static final int MAX_OUTPUT_CHARS = 1_000_000;

    /** 子进程 stdin 的 null 设备(Windows=NUL 设备,其余=/dev/null,见命令 stdin 契约 §7.10)。 */
    private static final java.io.File NULL_INPUT = new java.io.File(
            System.getProperty("os.name").toLowerCase(java.util.Locale.ROOT).contains("win")
                    ? "NUL" : "/dev/null");

    /** 平台判定（进程树终止策略分流）。 */
    private static final boolean WINDOWS = System.getProperty("os.name")
            .toLowerCase(java.util.Locale.ROOT).contains("win");

    private final WorkerProperties props;
    private final WorkerProperties.Sandbox cfg;
    /** 沙箱命令执行线程:虚拟线程。 */
    private final ExecutorService exec = Executors.newVirtualThreadPerTaskExecutor();
    /** SPI 沙箱提供者注册表。 */
    private final SandboxProviderRegistry sandboxRegistry;
    /** SPI 沙箱后端委托（按注册表代次惰性解析；null = 无可用后端,退化为直接 spawn）。 */
    private volatile SandboxBackend delegate;
    /** 上一次解析对应的 {@link SandboxProviderRegistry#generation()}；-1 = 尚未解析过。 */
    private volatile long delegateGeneration = -1;
    /** 解析互斥锁:并发首次访问只解析一次。 */
    private final Object resolveLock = new Object();

    @jakarta.annotation.PreDestroy
    void shutdown() {
        exec.shutdownNow();
    }

    public OsSandbox(WorkerProperties props,
            SandboxProviderRegistry sandboxRegistry) {
        this.props = props;
        this.cfg = props.getSandbox();
        this.sandboxRegistry = sandboxRegistry;
    }

    /**
     * 启动期日志：<b>只陈述配置与候选,不对生效后端定论</b>。
     *
     * <p>时序红线（架构 §7.10）：全部 {@code SandboxProvider} 都由插件在 {@code PluginLoader}
     * 的 {@code @PostConstruct} 里注册,而 {@code PluginLoader → WorkerServices → OsSandbox}
     * 的构造依赖链决定了本方法必然<b>早于</b>任何注册执行。曾在此一次性 {@code select()} 定论,
     * 结果恒定打出「无可用 SPI 后端」并让 delegate 永远为 null —— 既没有 SPI 命令工具
     * （各后端 {@code ToolProvider.appliesTo} 全不成立）,也没有挂载/清理转发。
     * 生效后端改由 {@link #backend()} 按注册表代次惰性解析。
     */
    @PostConstruct
    void logBackendAtStartup() {
        String type = normalizeBackend(cfg.getType());
        if (!cfg.isEnabled()) {
            log.info("[sandbox] 沙箱未启用,命令直接 spawn(仅超时/输出护栏):type={}", type);
            return;
        }
        log.info("[sandbox] 沙箱已启用 type={} → 归一 {};SPI 候选 = {}"
                + "(插件注册晚于本组件初始化,生效后端将于首次使用时定论)",
                cfg.getType() == null || cfg.getType().isBlank() ? "auto" : cfg.getType().trim(),
                type, providersDesc());
    }

    /** 生效后端 id：有 SPI 后端时是其 id，否则 {@code "direct"}（本类自身即 DIRECT 默认沙箱）。 */
    @Override
    public String id() {
        SandboxBackend d = backend();
        return d != null ? d.id() : "direct";
    }

    /**
     * 授权下发转发：有 SPI 后端则交给它（如 codex 施加 ACE、wsl 建立 drvfs 挂载）,
     * 无后端时按 SPI 默认实现（no-op,即 DIRECT 语义——宿主进程即沙箱世界）。
     */
    @Override
    public void grant(List<SandboxBackend.PathGrant> grants) {
        SandboxBackend d = backend();
        if (d != null) {
            d.grant(grants);
        }
    }

    /** 授权回收转发：有 SPI 后端则交给它（撤 ACE / umount）；无后端 no-op。 */
    @Override
    public void revoke(List<Path> hostPaths) {
        SandboxBackend d = backend();
        if (d != null) {
            d.revoke(hostPaths);
        }
    }

    /** 路径翻译转发：有 SPI 后端则交给它；无后端走默认恒等（DIRECT 语义）。 */
    @Override
    public String toSandbox(Path hostPath) {
        SandboxBackend d = backend();
        return d != null ? d.toSandbox(hostPath) : SandboxBackend.super.toSandbox(hostPath);
    }

    /** 反向翻译转发：有 SPI 后端则交给它；无后端走默认恒等（DIRECT 语义）。 */
    @Override
    public Path toHost(String sandboxPath) {
        SandboxBackend d = backend();
        return d != null ? d.toHost(sandboxPath) : SandboxBackend.super.toHost(sandboxPath);
    }

    /**
     * 按注册表代次惰性解析 SPI 后端委托。
     *
     * <p>代次未变（含解析结果为 null）直接复用缓存,不重复探测；沙箱未启用或无注册表恒为 null。
     */
    public SandboxBackend backend() {
        if (!cfg.isEnabled() || sandboxRegistry == null) {
            return null;
        }
        long gen = sandboxRegistry.generation();
        if (gen == delegateGeneration) {
            return delegate;
        }
        synchronized (resolveLock) {
            if (gen != delegateGeneration) {
                SandboxBackend prev = delegate;
                SandboxBackend sel = sandboxRegistry.select(sandboxSpiConfig());
                delegate = sel;
                delegateGeneration = gen;
                if (sel != null) {
                    log.info("[sandbox] 生效 SPI 后端 = {}(代次 {},候选 {}){}",
                            sel.id(), gen, providersDesc(),
                            prev != null && !prev.id().equals(sel.id())
                                    ? ",由 " + prev.id() + " 切换" : "");
                } else {
                    log.warn("[sandbox] 未解析到可用 SPI 后端(代次 {},候选 {}),使用 DIRECT 默认沙箱(直接 spawn)",
                            gen, providersDesc());
                }
            }
            return delegate;
        }
    }

    /** 把 {@code WorkerProperties.Sandbox} 折算成 SPI 侧 {@code SandboxConfig}。 */
    private SandboxConfig sandboxSpiConfig() {
        return new SandboxConfig(
                normalizeBackend(cfg.getType()), cfg.isEnabled(), cfg.networkDenied(),
                cfg.isAllowPrivilegeEscalation(),
                cfg.getTimeoutMs(), props.resolveSandboxPersistentRoot(), props);
    }

    /** 候选清单（id+priority,不探测可用性）;无注册表时返回占位描述。 */
    private String providersDesc() {
        return sandboxRegistry == null ? "（无注册表）" : sandboxRegistry.describeProviders();
    }

    /**
     * backend 值归一:{@code auto}(默认)| {@code wsl-ubuntu} | {@code none};
     * 旧值 {@code wsl-direct} → {@code wsl-ubuntu}（静默兼容）;
     * 旧值 {@code wsl-bwrap}/{@code bwrap}/{@code wsl} → {@code auto} 并 WARN;
     * 旧值 {@code windows-mic}/{@code acl}/{@code mic}(sandbox-windows-mic 插件已移除)
     * → {@code auto} 并 WARN;
     * 别名 {@code direct}→wsl-ubuntu;
     * 未知/空值 → auto。
     */
    static String normalizeBackend(String raw) {
        String s = raw == null ? "" : raw.trim().toLowerCase(java.util.Locale.ROOT);
        return switch (s) {
            case "wsl-ubuntu", "wsl-direct", "direct" -> "wsl-ubuntu";
            case "wsl-bwrap", "wsl", "bwrap" -> {
                log.warn("[sandbox] 旧后端类型 {} 已废弃,归一为 auto", s);
                yield "auto";
            }
            case "windows-mic", "acl", "mic" -> {
                log.warn("[sandbox] 旧后端类型 {} 已废弃(sandbox-windows-mic 插件已移除),归一为 auto", s);
                yield "auto";
            }
            case "none" -> "none";
            default -> "auto";
        };
    }

    /** 全局提权是否默认放行(worker.sandbox.allow-privilege-escalation=true)。 */
    public boolean privilegeAllowedByDefault() {
        return cfg.isAllowPrivilegeEscalation();
    }

    /** 统一沙箱超时毫秒(worker.sandbox.timeout-ms)——命令工具自选执行方式时复用同一护栏。 */
    public long execTimeoutMs() {
        return cfg.getTimeoutMs();
    }

    /**
     * 宿主原生进程 argv 直传(不做 wsl/mic 降权;供 NativeGit 等平台受控操作使用)。
     * 网络放行,超时沿用统一沙箱超时。
     */
    public ExecResult spawnNative(String[] argv, Path cwd, Map<String, String> env) {
        return spawnNative(argv, cwd, env, cfg.getTimeoutMs());
    }

    /**
     * 同上,可自定义超时(clone/pull/push 大仓库可能较慢,走 worker.git.timeout-ms)。
     */
    public ExecResult spawnNative(String[] argv, Path cwd, Map<String, String> env, long timeoutMs) {
        // cwd 护栏(架构 §8.5):插件目录内不得作为子进程工作目录 —— Windows 上进程 CWD
        // 会锁死目录、令 plugin.uninstall 必败(文件可删、目录删不掉,即墓碑自愈要兜的坑)。
        // 既有调用方(git/rg/命令执行器)均以工作区为 cwd,不受影响。
        ExecResult guard = rejectCwdInPluginsDir(cwd,
                argv != null && argv.length > 0 ? argv[0] : "");
        if (guard != null) {
            return guard;
        }
        return runDirectCommand(java.util.List.of(argv), cwd, env, true, timeoutMs);
    }

    /**
     * cwd 插件目录护栏(架构 §8.5,spawnNative 与 spawnPowerShell 共用契约):cwd 落在外部
     * 插件目录内时返回失败 {@code ExecResult}(调用方直接回传),合规返回 null。
     */
    private ExecResult rejectCwdInPluginsDir(Path cwd, String argv0) {
        Path pluginsRoot = props.resolvePluginsDir();
        if (cwd != null && cwd.toAbsolutePath().normalize().startsWith(pluginsRoot)) {
            log.warn("[os-sandbox] 拒绝以插件目录为 cwd 的原生执行(防卸载目录锁死): cwd={} argv0={}",
                    cwd, argv0);
            return new ExecResult("", "cwd 不得位于插件目录(" + pluginsRoot + ")内: "
                    + "长驻进程以插件目录为工作目录会锁死目录、导致插件卸载失败;请改用工作区或临时目录",
                    1, false);
        }
        return null;
    }

    /**
     * 宿主 PowerShell 方言脚本执行({@link NativeExec} 契约方法)——<b>worker 核心 PowerShell
     * 管线唯一实现</b>,会话 powershell 工具({@code CommandExecutor})与工作流命令节点
     * ({@code NodeRunners.CommandNodeRunner})共用,行为完全一致。
     *
     * <p>管线五件套(均收拢在本方法内,调用方只交命令原文):
     * <ol>
     *   <li><b>脚本组装</b>:{@code ExecResults.buildPowerShellScript}——UTF-8 编码偏好 +
     *       非成功流抑制前缀 + {@code &{} | Out-String -Stream} 包裹(PS-003 顶层对象输出
     *       断流 / PS-004 异常终止丢输出修复)+ {@code POWERSHELL_EXIT_TAIL} 退出码传导
     *       (原生子进程退出码转成 PowerShell 进程码);</li>
     *   <li><b>临时 {@code .ps1} + UTF-8 BOM</b>:PS 5.1 读无 BOM 文件按系统 ACP(如 GBK)
     *       解码,中文会被错解;pwsh 7 对 BOM 同样接受。{@code -File} 而非 {@code -Command}
     *       ——脚本经 Java 文件 IO 写入不过命令行,引号在进程边界被改写这一整类问题消失
     *       (PS-002);</li>
     *   <li><b>宿主解析</b>:{@link #resolveWindowsPowerShellExe}——PATH 探测
     *       {@code pwsh.exe}(7+)优先,回退出厂 {@code powershell.exe}(5.1);非 Windows 恒
     *       {@code pwsh}。<b>宿主无法解析 PowerShell 可执行文件时抛
     *       {@link IllegalStateException}</b>(调用方可回退其它 shell,如工作流命令节点回退
     *       {@code cmd.exe /c});</li>
     *   <li><b>stdout/stderr 文件承载</b>:{@link #spawnToFileRedirected}——防 PS 5.1 管道
     *       承载下按 OEM 码页(中文 Windows=936/GBK)转码毁原生子进程 UTF-8 输出;</li>
     *   <li><b>CLIXML/ANSI 还原</b>:stderr 非空即过 {@code ExecResults.decodeClixml}
     *       (PS 5.1 重定向下 error 流序列化成 CLIXML,不还原则真实错误静默丢失;pwsh 7
     *       直出携带 VT 着色,同一出口剥离)。</li>
     * </ol>
     *
     * <p>命令执行失败(非零退出码/超时/中断)以失败 {@code ExecResult} 返回;仅「宿主无法
     * 解析 PowerShell 可执行文件」抛 {@link IllegalStateException}。cwd 禁入外部插件目录
     * 契约与 {@link #spawnNative} 相同。
     */
    @Override
    public ExecResult spawnPowerShell(String command, Path cwd, Map<String, String> env,
            long timeoutMs) {
        ExecResult guard = rejectCwdInPluginsDir(cwd, "powershell");
        if (guard != null) {
            return guard;
        }
        java.nio.file.Path tempScript = null;
        try {
            String script = dev.everyagent.plugin.api.shell.ExecResults
                    .buildPowerShellScript(command);
            tempScript = createScratchFile("ea-ps-", ".ps1", cwd).toPath();
            // UTF-8 BOM: PowerShell 5.1 需要它来正确识别 UTF-8 编码的脚本文件
            byte[] bom = {(byte) 0xEF, (byte) 0xBB, (byte) 0xBF};
            byte[] content = script.getBytes(java.nio.charset.StandardCharsets.UTF_8);
            byte[] full = new byte[bom.length + content.length];
            System.arraycopy(bom, 0, full, 0, bom.length);
            System.arraycopy(content, 0, full, bom.length, content.length);
            java.nio.file.Files.write(tempScript, full);
            String psExe = WINDOWS ? resolveWindowsPowerShellExe() : requireUnixPwsh();
            String[] fullCmd = {psExe, "-NoProfile", "-ExecutionPolicy", "Bypass",
                    "-File", tempScript.toString()};
            return restoreClixml(
                    spawnToFileRedirected(fullCmd, cwd, env, timeoutMs));
        } catch (java.io.IOException e) {
            return new ExecResult("", "execute: 无法创建临时脚本文件 " + e.getMessage(), 1, false);
        } finally {
            if (tempScript != null) {
                try {
                    java.nio.file.Files.deleteIfExists(tempScript);
                } catch (Exception ignored) {
                    // 临时文件清理失败不影响结果
                }
            }
        }
    }

    /**
     * 非 Windows 的 pwsh 解析:PATH 探测 {@code pwsh}(跨平台 PowerShell 常态名),未寻得抛
     * {@link IllegalStateException}——与 Windows 分支「无法解析即抛」同契约。
     */
    private static String requireUnixPwsh() {
        String pwsh = findInPath("pwsh");
        if (pwsh == null) {
            throw new IllegalStateException(
                    "宿主无法解析 PowerShell 可执行文件(PATH 未寻得 pwsh)");
        }
        return pwsh;
    }

    /**
     * Windows 宿主 PowerShell 可执行文件解析:PATH 探测 {@code pwsh.exe}(PowerShell 7+)
     * 优先,未安装回退出厂 {@code powershell.exe}(5.1,任何 Windows 必带)。进程级缓存
     * (volatile 双检锁,全进程只探测一次)——与 codex 后端
     * {@code CodexCommandExecutor#detectShell} 同策略;worker 核心不依赖插件(三层解耦),
     * 此处自带最小实现。
     *
     * <p>回退名 {@code "powershell.exe"} 为裸名(交 ProcessBuilder 按 PATH 解析);调用方若需
     * 判定「宿主确实无 PowerShell」,以 {@link #windowsPowerShellFindable()} 复核(PATH 或
     * System32 出厂安装位置任一命中)。整条执行管线对两种宿主均兼容(见
     * {@code ExecResults#buildPowerShellScript}「两种宿主实测」):UTF-8 BOM 双宿主通用、
     * CLIXML 还原对无 CLIXML 的 pwsh 输出是 no-op、错误流 ANSI 着色统一剥离;pwsh 7 下
     * 5.1 的 OEM 码页类怪癖(GBK 转码/CLIXML 包装)天然消失。
     */
    static String resolveWindowsPowerShellExe() {
        String cached = cachedWinPsExe;
        if (cached != null) {
            return cached;
        }
        synchronized (OsSandbox.class) {
            if (cachedWinPsExe == null) {
                String pwsh = findInPath("pwsh.exe");
                cachedWinPsExe = pwsh != null ? pwsh : "powershell.exe";
                log.info("[os-sandbox] Windows PowerShell 宿主: {}{}",
                        cachedWinPsExe, pwsh != null ? "(pwsh 7+)" : "(未装 pwsh,回退内置 5.1)");
            }
            return cachedWinPsExe;
        }
    }

    /** 出厂 powershell.exe 是否可寻:PATH 或 System32 默认安装位置任一命中。 */
    static boolean windowsPowerShellFindable() {
        if (findInPath("powershell.exe") != null) {
            return true;
        }
        String sysRoot = System.getenv("SystemRoot");
        return sysRoot != null && java.nio.file.Files.isRegularFile(Path.of(
                sysRoot, "System32", "WindowsPowerShell", "v1.0", "powershell.exe"));
    }

    /**
     * 还原 stderr 里的 PowerShell CLIXML 流记录为真实错误文本（PowerShell 管线统一出口）。
     *
     * <p>PowerShell 5.1 在 stderr 被<b>重定向</b>(管道或文件——它只看是否控制台)时,把
     * error/warning/verbose 等流序列化成 CLIXML({@code #< CLIXML} + {@code <Objs>…</Objs>})。
     * 整段删除会把 {@code rg '(' file} 的「regex parse error」、命令不存在、路径不可读全成
     * 静默——只剩 {@code [exit code: 2]} 甚至什么都没有,AI 把「用错了」误读成「没匹配」。
     * 现委托 {@code ExecResults#decodeClixml}:段内 {@code <S S="Error">} 文本抽出来留在
     * stderr,段外原生命令纯文本原样保留。CLIXML 与承载形态无关(文件承载下实测同样产生),
     * 本方法覆盖共享管线的残余。
     *
     * <p><b>pwsh 7 直通</b>:pwsh 7.x 错误流<b>直出</b>、不产生 CLIXML,但携带
     * {@code ESC[31;1m} 等 ANSI/VT 着色——故 stderr 非空即<b>无条件</b>过
     * {@code decodeClixml}(它是 stderr 解码链统一出口:无 CLIXML 时退化为
     * {@code stripAnsi}),不得因「没有 CLIXML」早退绕过剥离(早退分支在 5.1 下不可达,
     * 在 pwsh 7 下会把着色残留漏给模型)。
     */
    private static ExecResult restoreClixml(ExecResult r) {
        String err = r.stderr();
        if (err == null || err.isEmpty()) {
            return r;
        }
        return new ExecResult(r.stdout(),
                dev.everyagent.plugin.api.shell.ExecResults.decodeClixml(err), r.exitCode(),
                r.aborted(), r.abortReason(), r.durationMs());
    }

    /** PATH 中查找可执行文件;找到返回绝对路径,未找到返回 null(与 codex findInPath 同实现)。 */
    static String findInPath(String name) {
        String pathEnv = System.getenv("Path");
        if (pathEnv == null || pathEnv.isBlank()) {
            pathEnv = System.getenv("PATH");
        }
        if (pathEnv == null || pathEnv.isBlank()) {
            return null;
        }
        for (String dir : pathEnv.split(java.util.regex.Pattern.quote(java.io.File.pathSeparator))) {
            if (dir.isBlank()) {
                continue;
            }
            Path candidate = Path.of(dir, name);
            if (java.nio.file.Files.isRegularFile(candidate)) {
                return candidate.toAbsolutePath().toString();
            }
        }
        return null;
    }

    /** Windows PowerShell 宿主解析缓存(volatile 双检锁;static 全进程只探测一次)。 */
    private static volatile String cachedWinPsExe;

    /**
     * <b>stdout / stderr 以文件承载</b>执行(§7.10 输出编码契约,PowerShell 中文乱码根治)。
     *
     * <p><b>为什么不能用管道</b>:PowerShell 5.1 的 stdout 被重定向到<b>管道</b>时,
     * {@code [Console]::OutputEncoding} 取系统 OEM 码页(中文 Windows=936/GBK)而非控制台码页,
     * 于是原生子进程(rg/git/npm)写出的 UTF-8 字节先被 PS 按 GBK 解码(非法序列当场变
     * U+FFFD,信息不可逆丢失),再按 GBK 编码送回管道——读取端任何"智能解码"都救不回来
     *（现场:中文仓库里 {@code rg 架构 docs} 返回 {@code 鏋舵瀯.md: 閺嬭埖鐎?},
     * 文件名再回灌 rg 直接 os error 2)。CLM 下改 setter 被策略拒,会话内 {@code chcp}
     * 也不同步到它,只有 ConPTY 或本方法这条路。
     *
     * <p><b>为什么文件就行</b>:stdout 指向文件时,PS 把该文件句柄直接交给原生子进程,
     * 子进程的原始字节<b>不经 PS 转码</b>直达文件;实测 cmdlet 中文输出与原生 UTF-8 输出
     * 在同一文件里<b>同为合法 UTF-8</b>(不再混码),stderr 同理(ps 流记录仍会是 CLIXML,
     * 由读取端 decodeClixml 统一还原——CLIXML 只取决于 stderr 是否控制台,与承载形态无关)。
     * 文件由本(JVM)进程创建并把可继承句柄交给子进程,故<b>不要求</b>沙箱账户对临时目录
     * 有写权限(实测沙箱内 {@code $env:TEMP} 不可写,只能靠句柄继承)。
     *
     * <p>语义与 {@link #spawnNative} 对齐:超时强杀({@code aborted=true} + exitCode=-1)、
     * 凭据 env 剔除、单流字节上限、退出码取进程真实值、临时文件必删。
     *
     * @param argv      命令参数(argv 直传,无 shell 解析)
     * @param cwd       工作目录
     * @param env       额外环境变量
     * @param timeoutMs 超时毫秒;&le;0 表示不设超时
     * @return 执行结果(stdout / stderr 已按 UTF-8 优先智能解码)
     */
    public ExecResult spawnToFileRedirected(String[] argv, Path cwd, Map<String, String> env,
            long timeoutMs) {
        ProcessBuilder pb = new ProcessBuilder(argv);
        pb.directory(cwd.toFile());
        pb.redirectInput(ProcessBuilder.Redirect.from(NULL_INPUT));
        List<String> scrubbed = dev.everyagent.plugin.api.util.SecretPatterns
                .scrubInPlace(pb.environment());
        if (!scrubbed.isEmpty()) {
            if (dev.everyagent.plugin.api.util.SecretPatterns.repeatedScrub("os-sandbox", scrubbed)) {
                log.debug("[os-sandbox] 子进程 env 剔除凭据变量(仅名,同上次): {}", scrubbed);
            } else {
                log.info("[os-sandbox] 子进程 env 剔除凭据变量(仅名): {}", scrubbed);
            }
        }
        pb.environment().putAll(sanitizedEnv(env, true));
        java.io.File outFile = null;
        java.io.File errFile = null;
        Process p = null;
        long t0 = System.nanoTime(); // 计时口径含文件创建/启动开销,catch 内亦可见
        try {
            outFile = createCarryFile("ea-stdout-", cwd);
            errFile = createCarryFile("ea-stderr-", cwd);
            pb.redirectOutput(ProcessBuilder.Redirect.to(outFile));
            pb.redirectError(ProcessBuilder.Redirect.to(errFile));
            p = pb.start();
            boolean aborted;
            if (timeoutMs > 0) {
                aborted = !p.waitFor(timeoutMs, TimeUnit.MILLISECONDS);
            } else {
                p.waitFor();
                aborted = false;
            }
            long durationMs = (System.nanoTime() - t0) / 1_000_000L;
            if (aborted) {
                killProcessTree(p);
                p.waitFor(2, TimeUnit.SECONDS);
            }
            // 句柄随子进程退出关闭,故必须等进程结束/强杀后再读,否则拿到半份输出
            String outText = readCappedUtf8(outFile);
            String errText = readCappedUtf8(errFile);
            if (aborted) {
                errText += (errText.isEmpty() ? "" : "\n") + "[exec 超时中止: 已运行 "
                        + durationMs + "ms, 超过上限 " + timeoutMs + "ms]";
                return new ExecResult(capOutput(outText), capOutput(errText), -1, true,
                        ExecResult.AbortReason.TIMEOUT, durationMs);
            }
            return new ExecResult(capOutput(outText), capOutput(errText), p.exitValue(), false,
                    null, durationMs);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            long durationMs = (System.nanoTime() - t0) / 1_000_000L;
            if (p != null) {
                killProcessTree(p); // 取消路径同样不遗留子进程(与 runDirectCommand 对齐)
            }
            // 归因 CANCELLED:取消不是超时,回灌文案不得误标「沙箱超时中止」
            return new ExecResult("", "exec 被中断", -1, true,
                    ExecResult.AbortReason.CANCELLED, durationMs);
        } catch (IOException e) {
            return new ExecResult("", "exec 启动失败: " + e.getMessage(), 1, false);
        } finally {
            deleteQuietly(outFile);
            deleteQuietly(errFile);
        }
    }

    /**
     * 建一个临时承载/脚本文件:优先 {@code java.io.tmpdir},不可写则退到工作区
     * {@code <root>/.everyagent/tmp}(受限账户下实测系统 TEMP 会被拒写,不退让会让
     * powershell 工具整体瘫痪)。
     *
     * @param prefix         文件名前缀
     * @param suffix         文件名后缀(如 {@code .ps1} / {@code .tmp})
     * @param workspaceRoot  工作区根(兜底落点,可为 null)
     * @return 已创建的空文件
     * @throws IOException 两处都建不出来
     */
    public static java.io.File createScratchFile(String prefix, String suffix,
            Path workspaceRoot) throws IOException {
        try {
            return java.io.File.createTempFile(prefix, suffix);
        } catch (IOException | IllegalArgumentException | SecurityException primary) {
            if (workspaceRoot == null) {
                throw primary;
            }
            Path dir = workspaceRoot.resolve(".everyagent").resolve("tmp");
            java.nio.file.Files.createDirectories(dir);
            return java.nio.file.Files.createTempFile(dir, prefix, suffix).toFile();
        }
    }

    /** stdout/stderr 承载文件(工作区兜底)。 */
    private static java.io.File createCarryFile(String prefix, Path cwd) throws IOException {
        return createScratchFile(prefix, ".tmp", cwd);
    }

    /** 读承载文件:上限 {@code MAX_OUTPUT_BYTES} 字节,UTF-8 优先智能解码,超限打截断标记。 */
    private static String readCappedUtf8(java.io.File f) {

        try (java.io.InputStream in = new java.io.FileInputStream(f)) {
            byte[] all = in.readNBytes(dev.everyagent.plugin.api.shell.ExecResults.MAX_OUTPUT_BYTES
                    + 1);
            int cap = dev.everyagent.plugin.api.shell.ExecResults.MAX_OUTPUT_BYTES;
            boolean over = all.length > cap;
            byte[] use = over ? java.util.Arrays.copyOf(all, cap) : all;
            String text = dev.everyagent.plugin.api.shell.ExecResults.decodeConsoleOutput(use);
            return over
                    ? text + "\n[输出已截断至 " + cap + " 字节]"
                    : text;
        } catch (IOException e) {
            return "";
        }
    }

    /** 承载文件清理:尽力删,失败留痕不抛(临时目录自带回收)。 */
    private static void deleteQuietly(java.io.File f) {
        if (f == null) {
            return;
        }
        try {
            java.nio.file.Files.deleteIfExists(f.toPath());
        } catch (IOException ignored) {
            // 删不掉不影响结果
        }
    }

    /**
     * 级联终止整棵进程树（超时/中止/取消共用）。
     *
     * <p>只杀直接子进程({@code destroyForcibly})会让孙进程脱离管理继续运行——工作流/AI
     * 命令经 {@code cmd.exe /c} 派生的 powershell、构建脚本等在「已超时/已取消」之后仍
     * 会对工作区产生副作用(rm/push/写盘),中止语义形同虚设。Windows 用
     * {@code taskkill /T /F}(按进程树强杀,任意深度);POSIX 先枚举 {@code descendants()}
     * 再逐个强杀(父先死会令子孙 reparent 到 init,枚举须在杀父之前完成);
     * {@code destroyForcibly} 兜底主进程。枚举瞬间的新 fork 存在理论竞态,由各调用点的
     * 有界等待兜底,不追求绝对原子。
     */
    private static void killProcessTree(Process p) {
        if (WINDOWS) {
            try {
                Process killer = new ProcessBuilder(
                        "taskkill", "/T", "/F", "/PID", Long.toString(p.pid()))
                        .redirectInput(ProcessBuilder.Redirect.from(NULL_INPUT))
                        .redirectOutput(ProcessBuilder.Redirect.DISCARD)
                        .redirectError(ProcessBuilder.Redirect.DISCARD)
                        .start();
                killer.waitFor(10, TimeUnit.SECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            } catch (IOException | RuntimeException e) {
                log.debug("[os-sandbox] taskkill 进程树终止失败(destroyForcibly 兜底): {}",
                        e.getMessage());
            }
        } else {
            try {
                p.toHandle().descendants().forEach(ProcessHandle::destroyForcibly);
            } catch (RuntimeException ignored) {
                // 进程已死等场景:主进程兜底
            }
        }
        p.destroyForcibly();
    }

    /** 直接执行(ProcessBuilder 以 argv 直传,无 shell 解析;带超时 + 每流输出上限 + 网络 env 处理)。 */
    private ExecResult runDirectCommand(java.util.List<String> cmd, Path cwd, Map<String, String> extraEnv,
            boolean allowNetwork, long timeoutMs) {
        ProcessBuilder pb = new ProcessBuilder(cmd);
        pb.directory(cwd.toFile());
        pb.redirectInput(ProcessBuilder.Redirect.from(NULL_INPUT));
        // ProcessBuilder 默认整块继承父进程 env —— 这里就地剔除凭据形态变量,
        // 防沙箱外直跑的子进程(git/rg/npm 等)从 Env 读到宿主 shell 的 API key(§7.17)
        List<String> scrubbed = dev.everyagent.plugin.api.util.SecretPatterns
                .scrubInPlace(pb.environment());
        if (!scrubbed.isEmpty()) {
            if (dev.everyagent.plugin.api.util.SecretPatterns.repeatedScrub("os-sandbox", scrubbed)) {
                log.debug("[os-sandbox] 子进程 env 剔除凭据变量(仅名,同上次): {}", scrubbed);
            } else {
                log.info("[os-sandbox] 子进程 env 剔除凭据变量(仅名): {}", scrubbed);
            }
        }
        pb.environment().putAll(sanitizedEnv(extraEnv, allowNetwork));
        Process started = null;
        long t0 = System.nanoTime();
        try {
            started = pb.start();
            final Process p = started;
            Future<String> out = exec.submit(() -> drain(p.getInputStream()));
            Future<String> err = exec.submit(() -> drain(p.getErrorStream()));
            // 超时判定以「进程退出」为准(而非 stdout 排空):孙进程可能持有管道写端,
            // 令 drain 迟迟不 EOF——按输出流判超时会把正常完成误判成超时
            boolean aborted = !p.waitFor(timeoutMs, TimeUnit.MILLISECONDS);
            long durationMs = (System.nanoTime() - t0) / 1_000_000L;
            if (aborted) {
                killProcessTree(p);
            }
            // 树已死 → 管道写端全关 → drain 即刻 EOF;awaitQuiet 的 5s 上限仅在
            // kill 异常失败时兜底(旧实现固定等满 5s×2,表现为 durationMs ≈ timeout+10s)
            String outText = awaitQuiet(out);
            String errText = awaitQuiet(err);
            if (aborted) {
                errText += "\n[exec 超时中止: 已运行 " + durationMs
                        + "ms, 超过上限 " + timeoutMs + "ms]";
            }
            int code = aborted ? -1 : p.exitValue();
            return new ExecResult(capOutput(outText), capOutput(errText), code, aborted,
                    aborted ? ExecResult.AbortReason.TIMEOUT : null, durationMs);
        } catch (InterruptedException e) {
            // 中断 = 任务取消/级联 stopAll 的 cancel(true):恢复中断标记(供任务层按取消
            // 收口),按 aborted=true + 归因 CANCELLED 报「exec 被中断」——与
            // spawnToFileRedirected 对齐;不得吞进通用异常分支伪装成 rc=1 的普通失败
            //(丢中断标记 + 掩盖取消语义),也不得沿用超时文案误标手动停止
            Thread.currentThread().interrupt();
            long durationMs = (System.nanoTime() - t0) / 1_000_000L;
            if (started != null) {
                killProcessTree(started);
            }
            return new ExecResult("", "exec 被中断", -1, true,
                    ExecResult.AbortReason.CANCELLED, durationMs);
        } catch (IOException e) {
            return new ExecResult("", "exec 启动失败: " + e.getMessage(), 1, false);
        } catch (Exception e) {
            return new ExecResult("", "exec 异常: " + e.getMessage(), 1, false);
        }
    }

    /** 等待读取任务收尾,超时/异常回退空串(进程已死后管道很快 EOF)。 */
    private static String awaitQuiet(Future<String> task) {
        try {
            return task.get(5, TimeUnit.SECONDS);
        } catch (Exception e) {
            return "";
        }
    }

    /** 单流输出截断(stdout / stderr 各自适用)。 */
    private static String capOutput(String s) {
        if (s == null || s.isEmpty()) {
            return "";
        }
        return s.length() > MAX_OUTPUT_CHARS
                ? s.substring(0, MAX_OUTPUT_CHARS) + "\n[输出已截断至 " + MAX_OUTPUT_CHARS + " 字符]"
                : s;
    }

    /** 按网络许可清理环境:allowNetwork=false 时移除代理相关变量,防子进程绕过。 */
    private Map<String, String> sanitizedEnv(Map<String, String> extra, boolean allowNetwork) {
        Map<String, String> env = new java.util.HashMap<>(extra == null ? Map.of() : extra);
        if (!allowNetwork) {
            List<String> proxyKeys = List.of("HTTP_PROXY", "HTTPS_PROXY", "http_proxy", "https_proxy",
                    "ALL_PROXY", "all_proxy", "NO_PROXY", "no_proxy");
            proxyKeys.forEach(env::remove);
        }
        return env;
    }

    private static String drain(java.io.InputStream in) throws IOException {
        try (java.io.ByteArrayOutputStream bos = new java.io.ByteArrayOutputStream()) {
            byte[] buf = new byte[8192];
            int n;
            while ((n = in.read(buf)) != -1) {
                bos.write(buf, 0, n);
            }
            // 智能 UTF-8 → ANSI 码页回退：PowerShell cmdlet 在管道重定向 + CLM 下
            // 仍按系统 ANSI 码页（如 GBK）编码中文，外部程序输出 UTF-8；
            // 严格 UTF-8 失败时回退 ANSI 以正确还原中文（BUG-1 修复）。
            return dev.everyagent.plugin.api.shell.ExecResults.decodeConsoleOutput(bos.toByteArray());
        }
    }
}
