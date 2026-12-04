package dev.everyagent.plugin.sandbox.codex;

import dev.everyagent.plugin.api.shell.ExecResults;
import dev.everyagent.plugin.api.spi.ToolOutcomeLog;
import dev.everyagent.plugin.api.util.SecretPatterns;
import dev.everyagent.plugin.sandbox.codex.accounts.CapSids;
import dev.everyagent.plugin.sandbox.codex.accounts.SandboxAccounts;
import dev.everyagent.plugin.sandbox.codex.accounts.SandboxAccounts.NetworkIdentity;
import dev.everyagent.plugin.sandbox.codex.accounts.SandboxSecrets;
import dev.everyagent.plugin.sandbox.codex.acl.ProvisioningAcl;
import dev.everyagent.plugin.sandbox.codex.acl.ProvisioningRequest;
import dev.everyagent.plugin.sandbox.codex.acl.RootPolicy;
import dev.everyagent.plugin.sandbox.codex.proxy.ProxyEnv;
import dev.everyagent.plugin.sandbox.codex.proxy.ProxyRegistry;
import dev.everyagent.plugin.sandbox.codex.runner.FrameCodec;
import dev.everyagent.plugin.sandbox.codex.runner.IpcMessage;
import dev.everyagent.plugin.sandbox.codex.runner.IpcMessage.Exit;
import dev.everyagent.plugin.sandbox.codex.runner.IpcMessage.Output;
import dev.everyagent.plugin.sandbox.codex.session.CodexSandboxSession;
import dev.everyagent.plugin.sandbox.codex.session.RunnerClient;
import dev.everyagent.plugin.sandbox.codex.session.RunnerMaterializer;
import dev.everyagent.plugin.sandbox.codex.session.RunnerPools;
import dev.everyagent.plugin.sandbox.codex.setup.SandboxDirs;
import dev.everyagent.plugin.sandbox.codex.setup.SetupMarker;
import dev.everyagent.plugin.sandbox.codex.setup.SetupPayload;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.TimeUnit;

/**
 * codex 沙箱自己的命令执行器（设计文档 §2.8/§5，形态对照 WslUbuntuCommandExecutor）。
 *
 * <p>执行链：readiness（Windows ∧ marker 双闸门，setup 在 {@link CodexSandboxProvider#create}
 * 时已完成）→
 * 会话根计算（{@link CodexSandboxManager} 登记根 + 工作区根，逐根取 capability SID）→
 * preflight 刷写根 ACE（{@link ProvisioningAcl}，真实用户身份持有 WRITE_DAC）→
 * 组 {@link CodexSandboxSession.SessionSpec}（cwd=工作区根、cap_sids=各写根 cap +
 * workspace cap、timeout={@code SandboxConfig.timeoutMs}、env 继承）→
 * {@link CodexSandboxSession#open} 拉起 runner 会话 → 聚合 stdout/stderr（base64 还原
 * 原始字节、每流字节上限截断、整段 {@link ExecResults#decodeConsoleOutput(byte[])}
 * 智能 UTF-8/ANSI 解码）→ Exit 帧 → wsl 同款格式化尾注。
 * 账户·凭据类失败不直接报错（design.md §4.3.1 自愈矩阵）：沙箱账户被删（1317/1332）、
 * 组被删致 SID 解析失败（1332）、密码被外部改动/过期/禁用（1326/1330/1907/1331）、
 * 凭据文件丢失/损坏、marker 被删——统一经 {@link Reprovisioner} 强制完整重 setup 重建后
 * <b>原地重试该命令一次</b>（对齐 codex identity.rs 自愈语义）。
 *
 * <p>Windows 原生调用集中在三个可注入 seam（{@link SessionOpener}/
 * {@link PreflightRefresher}/{@link RunnerConfigFactory}）的生产默认实现里，
 * 纯逻辑（argv/env/聚合/格式化）跨平台可单测。
 */
public final class CodexCommandExecutor {

    /** 父侧看门狗在 SandboxConfig.timeoutMs 之外的收尾宽限（runner 终止 + Exit 帧）。 */
    static final long TEARDOWN_GRACE_MS = 15_000;

    private static final boolean WINDOWS =
            System.getProperty("os.name").toLowerCase(Locale.ROOT).contains("win");
    private static final System.Logger LOG =
            System.getLogger(CodexCommandExecutor.class.getName());

    /** 会话门面（生产适配 {@link CodexSandboxSession}；测试用 fake 帧）。 */
    public interface ExecSession extends AutoCloseable {
        /** 阻塞收下一帧；EOF（runner 退出）返回 null。 */
        FrameCodec.FramedMessage receive();

        /** 限时收下一帧；超时抛 IOException（生产 = PeekNamedPipe 轮询）。 */
        default FrameCodec.FramedMessage receive(long timeoutMs) throws IOException {
            return receive();
        }

        /** 请求终止子进程整树。 */
        void terminate();

        @Override
        void close();
    }

    /** 会话开 seam（生产 = {@link CodexSandboxSession#open}）。 */
    @FunctionalInterface
    public interface SessionOpener {
        ExecSession open(RunnerClient.RunnerConfig cfg, CodexSandboxSession.SessionSpec spec)
                throws IOException;
    }

    /** 写根 ACE preflight seam（生产 = Windows {@link ProvisioningAcl}）。 */
    @FunctionalInterface
    public interface PreflightRefresher {
        void refresh(CodexSandboxOptions options, Map<String, String> capSidsByRoot,
                List<Path> writeRoots, List<Path> readRoots) throws IOException;
    }

    /** runner 启动配置 seam（生产 = 物化 classpath + DPAPI 凭据）。 */
    @FunctionalInterface
    public interface RunnerConfigFactory {
        RunnerClient.RunnerConfig create(CodexSandboxOptions options, String username)
                throws IOException;
    }

    /**
     * 重建 seam（生产 = {@link CodexSetupCoordinator#rotateCredentials}：强制完整重
     * setup——重建被删账户/组、重新生成密码并重写 DPAPI 凭据文件、恢复 marker，未提权时
     * 弹一次 UAC；design.md §4.3.1 自愈矩阵 #1-#4 共用）。
     */
    @FunctionalInterface
    public interface Reprovisioner {
        void reprovision(CodexSandboxManager manager);
    }

    private final CodexSandboxManager manager;
    private final Path workspaceRoot;
    private final boolean nativeGuard;
    private final SessionOpener sessionOpener;
    private final PreflightRefresher preflight;
    private final RunnerConfigFactory runnerConfigFactory;
    private final Reprovisioner reprovisioner;
    /** per-run 工具结果账本（可空）：命令执行后按结构化退出码记账，供 tool.result.status 判定。 */
    private ToolOutcomeLog outcomes;
    /** 探测到的 shell（缓存，进程生命周期内只探测一次）。 */
    private final ShellChoice shell;

    public CodexCommandExecutor(CodexSandboxManager manager, Path workspaceRoot) {
        this(manager, workspaceRoot, true, detectShell(),
                defaultSessionOpener(manager.options()),
                CodexCommandExecutor::refreshWriteRootAces,
                CodexCommandExecutor::createRunnerConfig,
                CodexSetupCoordinator::rotateCredentials);
    }

    /** 生产构造：额外接入 per-run 工具结果账本（{@code ctx.toolOutcomes()}，可空）。 */
    public CodexCommandExecutor(CodexSandboxManager manager, Path workspaceRoot,
            ToolOutcomeLog outcomes) {
        this(manager, workspaceRoot);
        this.outcomes = outcomes;
    }

    /** 测试构造：注入 fake seam；nativeGuard=false 跳过 Windows/marker 闸门。 */
    CodexCommandExecutor(CodexSandboxManager manager, Path workspaceRoot,
            boolean nativeGuard, SessionOpener sessionOpener, PreflightRefresher preflight,
            RunnerConfigFactory runnerConfigFactory) {
        this(manager, workspaceRoot, nativeGuard, ShellChoice.POWERSHELL,
                sessionOpener, preflight, runnerConfigFactory,
                CodexSetupCoordinator::rotateCredentials);
    }

    /** 测试构造：显式指定 shell。 */
    CodexCommandExecutor(CodexSandboxManager manager, Path workspaceRoot,
            boolean nativeGuard, ShellChoice shell, SessionOpener sessionOpener,
            PreflightRefresher preflight, RunnerConfigFactory runnerConfigFactory) {
        this(manager, workspaceRoot, nativeGuard, shell, sessionOpener,
                preflight, runnerConfigFactory,
                CodexSetupCoordinator::rotateCredentials);
    }

    /** 测试构造：全 seam 注入（重建 = fake，验证自愈路径）。 */
    CodexCommandExecutor(CodexSandboxManager manager, Path workspaceRoot,
            boolean nativeGuard, ShellChoice shell, SessionOpener sessionOpener,
            PreflightRefresher preflight, RunnerConfigFactory runnerConfigFactory,
            Reprovisioner reprovisioner) {
        this.manager = manager;
        this.workspaceRoot = workspaceRoot;
        this.nativeGuard = nativeGuard;
        this.shell = shell;
        this.sessionOpener = sessionOpener;
        this.preflight = preflight;
        this.runnerConfigFactory = runnerConfigFactory;
        this.reprovisioner = reprovisioner;
    }

    /**
     * 执行命令：经 runner 会话在沙箱账户内执行，结果格式化为
     * stdout + [stderr] + 超时/中断/截断 + exit code 尾注（wsl 同款）。
     */
    public String execute(String command, String shell) {
        if (command == null || command.isBlank()) {
            return "execute: command 不能为空";
        }
        CodexSandboxOptions options = manager.options();
        if (nativeGuard) {
            if (!WINDOWS) {
                return "[codex sandbox 仅在 Windows 上可用,当前平台: "
                        + System.getProperty("os.name") + "]";
            }
            if (!SetupMarker.isComplete(options.codexHome(), SetupPayload.SETUP_VERSION)) {
                // marker 被删/损坏 → 不再要求重启 worker：原地触发重 setup 自愈
                //（design.md §4.3.1 #4；marker 缺失使幂等 ensure 走完整 setup）
                String healError = healSetupDamage(options,
                        "marker/凭据双闸门未就绪(setup_marker.json 或 sandbox_users.json 被删/损坏)");
                if (healError != null) {
                    return healError;
                }
            }
        }
        SessionRun run;
        try {
            run = runInSession(command, options);
        } catch (IOException | RuntimeException e) {
            if (needsAccountHealing(e)) {
                return executeAfterAccountHealing(command, shell, options, e);
            }
            return sessionFailure(options, command, e);
        }
        LOG.log(System.Logger.Level.INFO, "[exec] codex rc={0} timedOut={1} cmd={2}",
                new Object[] { run.exitCode(), run.timedOut(),
                        ExecResults.truncate(SecretPatterns.maskSecrets(command), 200) });
        if (outcomes != null) {
            outcomes.recordShellExit(shell, command, run.exitCode(), run.timedOut());
        }
        return format(run);
    }

    /**
     * 账户·凭据自愈（对齐 codex identity.rs「账户/凭据失配 → 重跑 setup 刷新后重试，
     * 而非直接报错」；design.md §4.3.1 自愈矩阵）：触发场景=沙箱账户被删(1317/1332)、
     * 组被删致 SID 解析失败(1332)、密码被外部改动/过期(1326/1330/1907)、账户被禁用
     * (1331)、凭据文件丢失/损坏/版本失配、runner error 帧带回的凭据类码。手段=强制
     * 完整重 setup（重建账户/组、重新生成密码、重写 DPAPI 凭据文件与 marker；未提权时
     * 弹一次 UAC）——成功后<b>原地重试该命令一次</b>（重试经 preflight/runnerConfigFactory
     * 重解析 SID、重读新密码）；重 setup 或重试仍失败才把两层错误都回给模型。
     * 一次 execute 至多自愈一次（防循环）。
     */
    private String executeAfterAccountHealing(String command, String shell,
            CodexSandboxOptions options, Throwable damage) {
        LOG.log(System.Logger.Level.WARNING,
                "[exec] codex 沙箱账户/凭据失配({0}),自动重新 setup 重建后重试一次",
                messageOf(damage));
        // 先作废池中 runner：终止其登录会话才能卸载 profile hive——重 setup 的
        // ProfileDoctor.DeleteProfileW 才不会撞在用（含 HKCU 自愈路径,design.md §4.3.1 #8）
        RunnerPools.invalidateAll(options.codexHome());
        try {
            reprovisioner.reprovision(manager);
        } catch (RuntimeException setupFailure) {
            LOG.log(System.Logger.Level.ERROR,
                    "[exec] 沙箱自愈的重新 setup 失败: {0}", messageOf(setupFailure));
            return "[codex sandbox 账户/凭据失配且自动修复失败] 原始错误: "
                    + messageOf(damage) + "; 自动重新 setup 失败: "
                    + messageOf(setupFailure)
                    + "(未提权时修复需在 UAC 弹窗中同意,拒绝后可重发命令再次触发自愈)";
        }
        // 池中既有 runner 与旧凭据/旧账户代际绑定（其受限令牌自旧登录会话派生）：
        // 上方已提前作废；此处兜底再作废一次（防 reprovision 过程中有新 runner 入池）。
        RunnerPools.invalidateAll(options.codexHome());
        try {
            SessionRun run = runInSession(command, options);
            LOG.log(System.Logger.Level.INFO,
                    "[exec] codex 沙箱自愈成功,重试通过 cmd={0}",
                    ExecResults.truncate(SecretPatterns.maskSecrets(command), 200));
            if (outcomes != null) {
                outcomes.recordShellExit(shell, command, run.exitCode(), run.timedOut());
            }
            return format(run);
        } catch (IOException | RuntimeException retry) {
            LOG.log(System.Logger.Level.WARNING,
                    "[exec] codex 沙箱自愈后重试仍失败 cmd={0}",
                    ExecResults.truncate(SecretPatterns.maskSecrets(command), 200) + " | " + retry);
            // 与通用失败路径同口径：物化缓存可能失真，丢弃后下一条命令重做物化
            RunnerMaterializer.invalidateRunnerClasspath(options.codexHome());
            return "[codex sandbox 执行失败] 账户/凭据自愈后重试仍失败: " + messageOf(retry);
        }
    }

    /**
     * marker 守卫自愈：双闸门未就绪时原地重 setup 一次，成功返回 null（继续执行命令），
     * 失败返回可读错误。包可见以便单测（跨平台——SetupMarker 判定是纯文件读）。
     */
    String healSetupDamage(CodexSandboxOptions options, String reason) {
        LOG.log(System.Logger.Level.WARNING,
                "[exec] codex 沙箱就绪态受损({0}),自动重新 setup...", reason);
        // 先作废池中 runner：终止其登录会话才能卸载 profile hive——重 setup 的
        // ProfileDoctor.DeleteProfileW 才不会撞在用（design.md §4.3.1 #8）
        RunnerPools.invalidateAll(options.codexHome());
        try {
            reprovisioner.reprovision(manager);
        } catch (RuntimeException setupFailure) {
            return "[codex sandbox 未完成 setup 且自动修复失败] 原因: " + reason
                    + "; 自动重新 setup 失败: " + messageOf(setupFailure)
                    + "(未提权时修复需在 UAC 弹窗中同意,拒绝后可重发命令再次触发自愈)";
        }
        if (!SetupMarker.isComplete(options.codexHome(), SetupPayload.SETUP_VERSION)) {
            return "[codex sandbox 未完成 setup;自动修复后双闸门仍未就绪,请检查 UAC 是否被拒绝"
                    + "或重新启动 worker]";
        }
        // 自愈链路配套：重 setup 可能轮换凭据/重建账户，池中 runner 一律作废重建
        //（上方已提前作废；此处兜底再作废一次,防 reprovision 过程中有新 runner 入池）
        RunnerPools.invalidateAll(options.codexHome());
        return null;
    }

    /**
     * 账户·凭据类可自愈失败判定（cause 链遍历,四类信号任一命中即触发重 setup 自愈,
     * 与 {@link RunnerClient#isHealableAccountFailureCode} 共用同一张码表）：
     * ① spawn 侧 {@link RunnerClient.CredentialMismatchException}（CreateProcessWithLogonW
     *    1317/1332/1326 等），或 runner error 帧带回的凭据类 windows_error_code
     *    （{@link CodexSandboxSession.RunnerStartupException} 二次分类）；
     * ② {@code Win32Exception} 携可愈码——账户/组被删后 {@code LookupAccountName} 失败
     *    （1332/1317，preflight 与 runnerConfigFactory 的 {@code sidString} 处抛出）；
     * ③ {@link SandboxSecrets.CredentialsFileException}——凭据文件态失真
     *    （丢失/损坏/版本失配/DPAPI 解密失败）；
     * ④ runner error 帧 stage=hkcu_profile_check——账户 profile 失真（HKCU 拒读）：
     *    账户重建换 RID 后旧 profile 顶包,新账户读 HKCU 全拒（PS 5.1 启动读 GPO 策略
     *    键即崩）——按 stage 而非错误码判定（5=ACCESS_DENIED 过于通用,不能进全局码表）。
     */
    static boolean needsAccountHealing(Throwable e) {
        int depth = 0;
        for (Throwable t = e; t != null && t != t.getCause() && depth <= 8;
                t = t.getCause(), depth++) {
            if (t instanceof RunnerClient.CredentialMismatchException) {
                return true;
            }
            if (t instanceof CodexSandboxSession.RunnerStartupException startup) {
                if (startup.error().stage()
                        == dev.everyagent.plugin.sandbox.codex.runner.IpcMessage.ErrorStage.HKCU_PROFILE_CHECK) {
                    return true;
                }
                Integer code = startup.error().windowsErrorCode();
                if (code != null && RunnerClient.isHealableAccountFailureCode(code)) {
                    return true;
                }
            }
            if (t instanceof com.sun.jna.platform.win32.Win32Exception win32
                    && RunnerClient.isHealableAccountFailureCode(win32.getErrorCode())) {
                return true;
            }
            if (t instanceof SandboxSecrets.CredentialsFileException) {
                return true;
            }
        }
        return false;
    }

    /** 通用会话失败：日志 + 物化缓存失效 + 可读错误（原 execute 失败路径）。 */
    private String sessionFailure(CodexSandboxOptions options, String command, Exception e) {
        LOG.log(System.Logger.Level.WARNING, "[exec] codex 会话失败 cmd={0}",
                ExecResults.truncate(SecretPatterns.maskSecrets(command), 200) + " | " + e);
        // 物化缓存可能失真（.sandbox-bin 被外部清理/篡改）：丢弃缓存，
        // 下一条命令重做物化自愈（代价仅一次 ~150ms 校验）
        RunnerMaterializer.invalidateRunnerClasspath(options.codexHome());
        return "[codex sandbox 执行失败] " + messageOf(e);
    }

    /** 异常消息（null 安全；与既有「[codex sandbox 执行失败]」格式同口径）。 */
    private static String messageOf(Throwable e) {
        return e.getMessage() == null ? e.toString() : e.getMessage();
    }

    private SessionRun runInSession(String command, CodexSandboxOptions options)
            throws IOException {
        Path home = options.codexHome();
        NetworkIdentity identity = options.networkIdentity(manager.networkDenied());
        List<Path> roots = withSandboxProfileRoot(sessionWriteRoots(), identity);
        Map<String, String> capSids = new LinkedHashMap<>();
        List<RootPolicy.WriteRoot> writeRoots = new ArrayList<>();
        for (Path root : roots) {
            String cap = CapSids.workspaceWriteCapSidForRoot(home, workspaceRoot, root);
            capSids.put(root.toString(), cap);
            writeRoots.add(new RootPolicy.WriteRoot(root, cap));
        }
        RootPolicy policy = new RootPolicy(writeRoots, List.of(), List.of(),
                manager.readRoots()).sanitized(home);
        long tStart = System.nanoTime();
        preflight.refresh(options, capSids, roots, manager.readRoots());
        long tPreflight = System.nanoTime();

        String username = SandboxAccounts.usernameFor(options.accountPrefix(), identity);
        RunnerClient.RunnerConfig cfg = runnerConfigFactory.create(options, username);
        long tConfig = System.nanoTime();

        long timeoutMs = manager.execTimeoutMs();
        // 命令投递(仅 PowerShell 分支):主形态=脚本文件承载(-File,载荷=工作区相对路径,
        // 免引号——引号死亡链见 commandArgvForFile javadoc),PS 报错定位引用
        // 用户命令行而非内部包装前缀;脚本落盘或相对化失败回退
        // -EncodedCommand,行为无回退仅定位质量回退。CMD 分支保持 commandArgv 原样。
        Path cmdScript = null;
        boolean scriptFallback = false; // PS 脚本承载失败回退了 -EncodedCommand(定位质量回退)
        String[] scriptPathForms = null; // 本次脚本的三种路径形态,供输出掩蔽(四.9)
        List<String> argv;
        if (shell.isPowerShell) {
            try {
                cmdScript = writeCommandScript(workspaceRoot, command);
                String fileArg = scriptFileArg(workspaceRoot, cmdScript);
                argv = commandArgvForFile(fileArg);
                // PS ConciseView 报错头打印脚本绝对路径(相对 arg 被解析成绝对),而脚本
                // 会话结束即删——实现细节不进模型输出,三种形态统一掩蔽为 <script>(:行号保留)
                scriptPathForms = new String[] {
                        cmdScript.toAbsolutePath().normalize().toString(), fileArg,
                        cmdScript.getFileName().toString() };
            } catch (IOException | RuntimeException e) {
                if (cmdScript != null) {
                    try {
                        Files.deleteIfExists(cmdScript);
                    } catch (IOException ignored) {
                        // 尽力清理孤儿脚本;.everyagent/tmp 随任务清理兜底
                    }
                }
                cmdScript = null;
                argv = commandArgv(command);
                scriptFallback = true;
                LOG.log(System.Logger.Level.WARNING,
                        "[exec] 命令脚本文件承载失败,回退 -EncodedCommand: {0}", e.toString());
            }
        } else {
            argv = commandArgv(command);
        }
        // 代理 env 注入（阶段二 §6）：仅 online 身份且代理在跑。纯查询（零副作用——
        // 不在命令路径上绑端口,启动在插件 activate）；offline 命令拿不到代理地址,
        // 与断网语义互不渗透。用户显式设置的值不覆盖,旧托管键先剥离再重注
        //（ProxyEnv 类 Javadoc）。
        Map<String, String> env = childEnv(workspaceRoot, sandboxProfileDir(identity));
        if (identity == NetworkIdentity.ONLINE && options.proxyEnabled()) {
            ProxyRegistry.endpointIfRunning(home)
                    .ifPresent(endpoint -> ProxyEnv.injectProxyEnv(env, endpoint.proxyUrl()));
        }
        CodexSandboxSession.SessionSpec spec = new CodexSandboxSession.SessionSpec(
                argv, workspaceRoot.toString(), env,
                timeoutMs > 0 ? timeoutMs : null, policy.writeRoots(), List.of(),
                CapSids.workspaceCapSidForCwd(home, workspaceRoot),
                wireName(identity), false, null);
        try {
            SessionRun run = aggregate(cfg, spec, timeoutMs);
            if (scriptPathForms != null) {
                // 掩蔽本次脚本路径(先掩蔽,再落降级提示——提示文本不含路径,顺序无碍)
                run = new SessionRun(
                        ExecResults.maskScriptPath(run.stdout(), scriptPathForms),
                        ExecResults.maskScriptPath(run.stderr(), scriptPathForms),
                        run.exitCode(), run.timedOut(), run.interrupted(), run.truncated(),
                        run.durationMs());
            }
            if (scriptFallback) {
                // 回退只发生在 PS 分支;行为不变但报错定位质量回退,让模型知情(ISSUES 一.5)
                run = new SessionRun(run.stdout(),
                        ExecResults.appendNote(run.stderr(), ExecResults.SCRIPT_FALLBACK_NOTE),
                        run.exitCode(), run.timedOut(), run.interrupted(), run.truncated(),
                        run.durationMs());
            }
            if (schannelCredentialFailure(run.stdout(), run.stderr())) {
                // Schannel 凭据失败(平台限制)自我说明:模型一误判就是「断网」结论,
                // 实测 5 轮排查才定位(findings §1/§5)——结果尾部直接给规避指引
                run = new SessionRun(run.stdout(),
                        ExecResults.appendNote(run.stderr(), SCHANNEL_HINT_NOTE),
                        run.exitCode(), run.timedOut(), run.interrupted(), run.truncated(),
                        run.durationMs());
            }
            LOG.log(System.Logger.Level.INFO,
                    "[exec] timing preflight={0}ms runnerCfg={1}ms sessionExec={2}ms",
                    new Object[] { (tPreflight - tStart) / 1_000_000L,
                            (tConfig - tPreflight) / 1_000_000L,
                            (System.nanoTime() - tConfig) / 1_000_000L });
            return run;
        } finally {
            if (cmdScript != null) {
                try {
                    Files.deleteIfExists(cmdScript);
                } catch (IOException ignored) {
                    // 尽力清理;.everyagent/tmp 随任务清理兜底
                }
            }
        }
    }

    /** 收帧聚合（父侧看门狗：超时先 terminate 再等 Exit 帧；宽限 TEARDOWN_GRACE_MS）。 */
    private SessionRun aggregate(RunnerClient.RunnerConfig cfg,
            CodexSandboxSession.SessionSpec spec, long timeoutMs) throws IOException {
        java.io.ByteArrayOutputStream stdout = new java.io.ByteArrayOutputStream();
        java.io.ByteArrayOutputStream stderr = new java.io.ByteArrayOutputStream();
        boolean truncated = false;
        boolean timedOut = false;
        boolean interrupted = false;
        int exitCode = 0;
        boolean exited = false;
        // 未知帧（父→runner 方向不会出现；理论上仅协议演进/版本不一致时出现）——
        // 计数而非静默丢弃:若某天输出改用新帧类型承载,旧 worker 必须能发现"输出被丢了"
        int unknownFrames = 0;
        java.util.Map<String, Integer> unknownTypes = new java.util.TreeMap<>();
        long deadline = timeoutMs > 0
                ? System.nanoTime() + (timeoutMs + TEARDOWN_GRACE_MS) * 1_000_000L
                : Long.MAX_VALUE;
        long tOpen = System.nanoTime();
        try (ExecSession session = sessionOpener.open(cfg, spec)) {
            LOG.log(System.Logger.Level.INFO, "[exec] timing sessionOpen={0}ms",
                    (System.nanoTime() - tOpen) / 1_000_000L);
            boolean firstOutputLogged = false;
            while (!exited) {
                FrameCodec.FramedMessage frame;
                if (!timedOut && deadline != Long.MAX_VALUE) {
                    long remainMs = (deadline - System.nanoTime()) / 1_000_000L;
                    if (remainMs <= 0) {
                        timedOut = true;
                        session.terminate();
                        continue;
                    }
                    try {
                        frame = session.receive(remainMs);
                    } catch (IOException waitTimedOut) {
                        timedOut = true;
                        session.terminate();
                        continue;
                    }
                } else {
                    // 超时后（或无超时配置）的收尾：用 TEARDOWN_GRACE_MS 限时等 Exit 帧。
                    // 若 runner 已卡死（TerminateJobObject 失效/管道死锁），
                    // 无限阻塞 receive() 会导致执行线程永远无法返回。
                    try {
                        frame = session.receive(TEARDOWN_GRACE_MS);
                    } catch (IOException teardownTimeout) {
                        // 宽限期内仍无帧：runner 已不可达，当作中断处理
                        interrupted = true;
                        break;
                    }
                }
                if (frame == null) {
                    interrupted = true;
                    break;
                }
                if (frame.message() instanceof Output out) {
                    if (!firstOutputLogged) {
                        firstOutputLogged = true;
                        LOG.log(System.Logger.Level.INFO,
                                "[exec] timing firstOutput={0}ms",
                                (System.nanoTime() - tOpen) / 1_000_000L);
                    }
                    byte[] chunk = IpcMessage.decodeBytes(out.dataBase64());
                    truncated |= out.stream() == IpcMessage.Stream.STDOUT
                            ? appendCapped(stdout, chunk) : appendCapped(stderr, chunk);
                } else if (frame.message() instanceof Exit exit) {
                    exitCode = exit.exitCode();
                    timedOut |= exit.timedOut();
                    exited = true;
                } else {
                    // 容忍协议演进(不崩),但会话尾向结果透出协议告警,绝不静默丢弃(ISSUES 一.4)
                    unknownFrames++;
                    unknownTypes.merge(frame.message().getClass().getSimpleName(), 1, Integer::sum);
                }
            }
        }
        // 全流原始字节一次性智能解码：严格 UTF-8 失败回退系统 ANSI 码页，
        // 解决 PowerShell CLM 下中文按 GBK 编码、外部程序按 UTF-8 输出的混合编码问题（BUG-1）；
        // 整段解码也消除了逐帧解码时多字节字符跨 chunk 被拆导致的替换字符隐患。
        // stderr 再过 decodeClixml：powershell.exe 在 stderr 非控制台时把 error/warning 流
        // 记录序列化成 CLIXML(与文件/管道承载无关),还原成真实错误文本,绝不静默丢弃
        // (2026-10 实测:文件承载下 Write-Error 仍产生 CLIXML;此前只有 worker 核心的
        // DIRECT 路径做了还原,codex 后端漏接)。
        String errText = ExecResults.decodeClixml(
                ExecResults.decodeConsoleOutput(stderr.toByteArray()));
        if (unknownFrames > 0) {
            errText = ExecResults.appendNote(errText, ExecResults.UNKNOWN_FRAME_NOTE_PREFIX
                    + unknownFrames + " 个未知帧 " + unknownTypes.keySet() + "]");
        }
        // 会话实际执行时长:超时尾注「已运行 X」的数据源(从会话开启到收口)
        long durationMs = (System.nanoTime() - tOpen) / 1_000_000L;
        return new SessionRun(
                ExecResults.decodeConsoleOutput(stdout.toByteArray()),
                errText,
                exitCode, timedOut, interrupted, truncated, durationMs);
    }

    /** 会话聚合结果（格式化输入；纯数据）。 */
    record SessionRun(String stdout, String stderr, int exitCode, boolean timedOut,
            boolean interrupted, boolean truncated, long durationMs) {
    }

    // ---- 纯函数（跨平台单测） ----

    /**
     * shell 命令 → 子进程 argv：按探测到的 shell 分派。
     *
     * <p><b>回退形态</b>(PowerShell 分支):脚本文件承载({@link #commandArgvForFile})是主形态,
     * 本方法仅在脚本文件写失败时使用。仍走 <b>cmd-chcp 包装</b>(BUG-1 混排编码的正解,
     * ARCHITECTURE「cmd-chcp 包装」条):CLM 禁 {@code [Console]::OutputEncoding} 的 setter,但 getter
     * 在 PS 进程<b>首次访问时</b>才读 {@code GetConsoleOutputCP()} 并缓存——把
     * {@code chcp.com 65001} 挪到 powershell.exe <b>启动之前</b>(cmd 先建隐藏控制台并设
     * CP=65001,PS 在同一控制台里启动),PS 自身输出与「管道内捕获原生输出」的解码即全部
     * UTF-8,与原生工具的 UTF-8 字节同流同码,严格解码一次通过。脚本经
     * {@code -EncodedCommand}(base64(UTF-16LE),Java getBytes 不带 BOM)投递:载荷是
     * cmd 安全字符集,免疫 {@code &}/{@code |}/引号嵌套解析;{@code /d} 跳过 AutoRun。
     * 实测 git 管道捕获与直出全净,退出码经 cmd→powershell 正确传导。
     */
    List<String> commandArgv(String command) {
        if (shell.isPowerShell) {
            // -ExecutionPolicy Bypass:沙箱账户默认 Restricted 策略会拦截 .ps1 脚本
            // (如 npm.ps1),per-process 旁路不影响系统策略。
            // 脚本本体=ExecResults.buildPowerShellScript(prefix + &{}|Out-String -Stream 包裹 +
            // 退出码尾部):顶层对象输出断流修复(PS-003,断流对管道承载同样成立,实测复现)
            // 与「最后一个原生命令退出码转成 powershell.exe 进程码」(否则 Exit 帧里的退出码
            // 恒 0,模型分不清「无匹配=1」与「用错=2」这类关键退出码差异)都由该方法统一承担。
            String script = ExecResults.buildPowerShellScript(command);
            String encoded = Base64.getEncoder()
                    .encodeToString(script.getBytes(StandardCharsets.UTF_16LE));
            return List.of("cmd.exe", "/d", "/s", "/c",
                    "chcp.com 65001 >nul 2>&1 & " + shell.exe
                            + " -NoProfile -ExecutionPolicy Bypass -EncodedCommand " + encoded);
        }
        return List.of(shell.exe, "/c", "chcp 65001 >nul & " + command);
    }

    /**
     * <b>主形态</b>:三段式脚本(prefix/用户命令/exit 尾部各占一行,见 {@link #buildScript})
     * 写入工作区 {@code .everyagent/tmp/ea-cmd-<pid>-<纳秒>.ps1},cmd-chcp 包装不变(码页
     * 必须先于 powershell 启动),载荷经 {@code -File <fileArg>} 投递,fileArg 由
     * {@link #scriptFileArg} 生成——<b>工作区相对路径,零引号零空格</b>。
     *
     * <p><b>-File 载荷为什么绝不能内嵌引号</b>(2026-12 codex 沙箱实测回归,症状=每条命令
     * 必报 {@code Processing -File '"C:\…\ea-cmd-*.ps1"' failed: Illegal characters in
     * path} 且退出码 -196608/0xFFFD0000):本 argv 会经 runner 的
     * {@code ChildProcess.argvToCommandLine}(CommandLineToArgvW/CRT 规则)<b>二次序列化</b>
     * ——载荷元素含空格必被整体加引号,元素内嵌的字面 {@code "} 则被转义成 {@code \"};
     * {@code cmd /d /s /c} 只剥<b>首尾</b>引号,内部的 {@code \"} 原样留在 powershell.exe
     * 的命令行上;PS 按 CRT 规则把 {@code \"} 解析成<b>字面引号</b>,于是 -File 拿到的
     * 路径值两端带 {@code "}——「带引号容忍空格」的旧设计恰好死于引号本身。相对路径的
     * 分量全部自生成({@code .everyagent\tmp\ea-cmd-*.ps1}),不含空格引号,任何一层
     * 序列化都不会碰它;配合 cwd=工作区根(SessionSpec 原样传 CreateProcessAsUserW 的
     * lpCurrentDirectory)解析正确,工作区路径本身含空格也免疫。
     *
     * <p><b>为什么换掉 -EncodedCommand</b>:单行形态下 PS 报错的 PositionMessage 会连内部
     * 包装前缀一起回显——{@code At line:1 char:506 + ...nue'; $DebugPreference=
     * 'SilentlyContinue'; java -version 2>&1; $__EA...}——泄漏实现细节且 char:506 定位
     * 不可读;用户命令独占一行后变为精确引用用户代码(2026-10 实测对照):
     * {@code At <脚本>:2 char:1 + java -version 2>&1}。
     */
    List<String> commandArgvForFile(String fileArg) {
        return List.of("cmd.exe", "/d", "/s", "/c",
                "chcp.com 65001 >nul 2>&1 & " + shell.exe
                        + " -NoProfile -ExecutionPolicy Bypass -File " + fileArg);
    }

    /**
     * -File 载荷生成:脚本路径转<b>工作区相对路径</b>。writeCommandScript 的落盘约定=
     * {@code <workspaceRoot>/.everyagent/tmp/},故恒可相对化;真不可相对化(工作区外)
     * 时抛 IOException 交调用方回退 -EncodedCommand——<b>绝不回退成「绝对路径+手加引号」</b>,
     * 引号死亡链见 {@link #commandArgvForFile} javadoc。
     */
    static String scriptFileArg(Path workspaceRoot, Path script) throws IOException {
        Path rel = workspaceRoot.toAbsolutePath().normalize()
                .relativize(script.toAbsolutePath().normalize());
        if (rel.isAbsolute() || rel.startsWith("..")) {
            throw new IOException("命令脚本不在工作区内,无法生成相对 -File 载荷: " + script);
        }
        return rel.toString();
    }

    /**
     * 脚本内容:委托 {@link ExecResults#buildPowerShellScript}——prefix 行 / {@code & {}
     * 行 / 用户命令行 / {@code } | Out-String -Stream -Width 4096}+exit 尾部行。
     *
     * <p>用户命令独占一行是 {@link #commandArgvForFile} 定位质量的前提(PS PositionMessage
     * 引用整行);{@code & {} | Out-String -Stream} 包裹是 PS-003 顶层对象输出断流修复——PS 5.1
     * {@code -File} + stdout 重定向(管道承载,本后端 runner 形态)下顶层裸对象
     * ({@code Get-Location}/{@code [pscustomobject]} 等)触发格式化引擎后,该输出与其后
     * 全部输出静默丢失(rc=0、stderr 空),实测管道内 Out-String 路径健康,详见其 javadoc。
     * 行首的 {@code ;}(exit 尾部)PS 5.1 接受(实测),保持与常量原样拼接。
     */
    static String buildScript(String command) {
        return ExecResults.buildPowerShellScript(command);
    }

    /**
     * 命令脚本落盘:{@code <workspaceRoot>/.everyagent/tmp/ea-cmd-<pid>-<纳秒>.ps1},
     * UTF-8 BOM(PS 5.1 读无 BOM 文件按系统 ACP 解码,脚本里的中文常量会错)。
     *
     * <p>命名 pid+纳秒、{@code CREATE_NEW} 独占创建,<b>绝不走 {@link Files#createTempFile}</b>
     * (其内部 SecureRandom 首次取数在无 profile 账户下实测恒 ~8s,CryptAcquireContext 超时
     * ——8s 教训,与 runner OutputFiles 同源);扩展名必须 .ps1:{@code powershell -File}
     * 拒绝其它扩展(实测 .tmp 直接报错)。纯 JDK(零 JNA),跨平台可跑。
     */
    static Path writeCommandScript(Path workspaceRoot, String command) throws IOException {
        Path dir = workspaceRoot != null
                ? workspaceRoot.resolve(".everyagent").resolve("tmp")
                : Path.of(System.getProperty("java.io.tmpdir"));
        Files.createDirectories(dir);
        byte[] bom = {(byte) 0xEF, (byte) 0xBB, (byte) 0xBF};
        byte[] body = buildScript(command).getBytes(StandardCharsets.UTF_8);
        long pid = ProcessHandle.current().pid();
        IOException last = null;
        for (int i = 0; i < 4; i++) {
            Path p = dir.resolve("ea-cmd-" + pid + "-" + Long.toHexString(System.nanoTime())
                    + ".ps1");
            try (java.io.OutputStream out = Files.newOutputStream(p,
                    java.nio.file.StandardOpenOption.CREATE_NEW)) {
                out.write(bom);
                out.write(body);
                return p;
            } catch (java.nio.file.FileAlreadyExistsException retry) {
                last = retry;
                // 纳秒撞名,换名重试
            }
        }
        throw new IOException("无法创建命令脚本(名字冲突): " + dir, last);
    }

    /** 探测 shell：pwsh.exe → powershell.exe → cmd.exe（进程级缓存，只探测一次）。 */
    static ShellChoice detectShell() {
        ShellChoice cached = cachedShell;
        if (cached != null) {
            return cached;
        }
        synchronized (CodexCommandExecutor.class) {
            if (cachedShell != null) {
                return cachedShell;
            }
            if (findInPath("pwsh.exe") != null) {
                cachedShell = ShellChoice.PWSH;
            } else if (findInPath("powershell.exe") != null) {
                cachedShell = ShellChoice.POWERSHELL;
            } else {
                cachedShell = ShellChoice.CMD;
            }
            LOG.log(System.Logger.Level.INFO, "[shell] detected: {0}", cachedShell.exe);
            return cachedShell;
        }
    }

    /**
     * 探测 shell 的展示名(名称+版本,进程级缓存)——描述首句用(§7.10 第五批),首句不得
     * 硬编码 "PowerShell"。pwsh/powershell → {@code "PowerShell <major.minor>"}(版本经
     * 一次 spawn 探测 {@code $PSVersionTable},失败降级保守标注 pwsh→7+ / powershell→5.1);
     * cmd → {@code "cmd"}(无版本概念;cmd 兜底是执行器真实分支,isPowerShell=false 走
     * 原生 argv 路径,如实报 cmd 防止模型按 PowerShell 语法写命令)。
     */
    static String shellDisplay() {
        String cached = cachedDisplay;
        if (cached != null) {
            return cached;
        }
        synchronized (CodexCommandExecutor.class) {
            if (cachedDisplay != null) {
                return cachedDisplay;
            }
            ShellChoice choice = detectShell();
            String display;
            if (choice.isPowerShell) {
                String version = probeShellVersion(choice);
                display = "PowerShell " + (version != null ? version
                        : choice == ShellChoice.PWSH ? "7+" : "5.1");
            } else {
                display = "cmd";
            }
            cachedDisplay = display;
            LOG.log(System.Logger.Level.INFO, "[shell] display: {0}", display);
            return display;
        }
    }

    /** 一次 spawn 探测 PS 版本(major.minor,如 7.5.0→7.5);未找到/超时/失败 → null(降级由 shellDisplay 处理)。 */
    private static String probeShellVersion(ShellChoice choice) {
        String exePath = findInPath(choice.exe);
        if (exePath == null) {
            return null;
        }
        Process p = null;
        try {
            p = new ProcessBuilder(exePath, "-NoProfile", "-NoLogo", "-NonInteractive",
                    "-Command", "$PSVersionTable.PSVersion.ToString()")
                    .redirectErrorStream(true).start();
            if (!p.waitFor(10, TimeUnit.SECONDS) || p.exitValue() != 0) {
                return null;
            }
            String raw = new String(p.getInputStream().readAllBytes(), StandardCharsets.UTF_8).trim();
            String[] parts = raw.split("\\.");
            if (parts.length >= 2 && parts[0].matches("\\d+") && parts[1].matches("\\d+")) {
                return parts[0] + "." + parts[1];
            }
            return null;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return null;
        } catch (Exception e) {
            LOG.log(System.Logger.Level.WARNING, "[shell] 版本探测失败,降级保守标注: {0}", e.toString());
            return null;
        } finally {
            if (p != null && p.isAlive()) {
                p.destroyForcibly();
            }
        }
    }

    /** 探测缓存（volatile 双检锁；static 全进程只探测一次）。 */
    private static volatile ShellChoice cachedShell;

    /** shell 展示名缓存(名称+版本,与 cachedShell 同生命周期)。 */
    private static volatile String cachedDisplay;

    /** PATH 中查找可执行文件；找到返回绝对路径，未找到返回 null。 */
    static String findInPath(String name) {
        String pathEnv = System.getenv("Path");
        if (pathEnv == null || pathEnv.isBlank()) {
            pathEnv = System.getenv("PATH");
        }
        if (pathEnv == null || pathEnv.isBlank()) {
            return null;
        }
        String sep = java.io.File.pathSeparator;
        for (String dir : pathEnv.split(java.util.regex.Pattern.quote(sep))) {
            if (dir.isBlank()) {
                continue;
            }
            java.nio.file.Path candidate = java.nio.file.Path.of(dir, name);
            if (java.nio.file.Files.isRegularFile(candidate)) {
                return candidate.toAbsolutePath().toString();
            }
        }
        return null;
    }

    /** 探测到的 shell 类型。 */
    enum ShellChoice {
        PWSH("pwsh.exe", true),
        POWERSHELL("powershell.exe", true),
        CMD("cmd.exe", false);

        final String exe;
        final boolean isPowerShell;

        ShellChoice(String exe, boolean isPowerShell) {
            this.exe = exe;
            this.isPowerShell = isPowerShell;
        }
    }

    /**
     * 继承当前环境<b>但剔除凭据形态变量</b>（§7.17「真实 key 不进事件日志」的环境侧对应物：
     * 宿主 shell 里散落的 {@code *KEY}/{@code *TOKEN}/值像 {@code sk-ant-…} 的变量不得进入沙箱,
     * 否则沙箱内任意命令 {@code Get-ChildItem Env:} 即可窃取,再随工具输出落盘）；
     * workspaceRoot 非空时 {@code TEMP}/{@code TMP} 显式指到工作区
     * {@code <workspaceRoot>/.everyagent/tmp}——落点必须 <b>capability 覆盖</b>：命令子进程
     * 跑在 {@code WRITE_RESTRICTED} 受限令牌下,写检查要求 restricting SIDs 也授权,
     * 普通组 ACE（如 EACodexSandboxUsers (M)）对其无效——实测 {@code <codexHome>/.sandbox/tmp}
     * 组 ACL 齐全仍被写拒,只有 setup 注入过 capability SID ACE 的工作区树可写。不覆盖则
     * 继承来的宿主 TEMP（真实用户的 %LOCALAPPDATA%\Temp）不可写,mvn/pytest 等用临时目录的
     * 工具全数 Access Denied（命令 env 是整块替换,只修 runner env 会被这里盖回去;该目录由
     * ChildProcess.OutputFiles.scratchDir 每次 spawn 时 createDirectories 保证存在）。
     * <p>profileDir 非空时 {@code USERPROFILE}/{@code HOME}/{@code APPDATA}/
     * {@code LOCALAPPDATA} 指到<b>沙箱账户真 profile</b>（{@code C:\Users\<account>},
     * 由 runner 的 LOGON_WITH_PROFILE 创建/加载）——env 型工具(git/npm/pip)按平台约定
     * 把配置/缓存放用户目录,指宿主目录则只读(写全拒)且宿主 .gitconfig/.npmrc 凭据
     * 泄露;指真 profile 则可写+隔离+账户级持久复用(依赖只冷下载一份)。JVM 系无需
     * 任何 env——user.home 走账户 profile(GetUserProfileDirectory),LOGON_WITH_PROFILE
     * 加载后自然正确。实测依据:仅授账户 Full(无组/无 capability)的目录受限令牌可写
     * (写检查=DACL 授予∩restricting SIDs,账户 user SID 两边都在)。
     */
    static Map<String, String> childEnv(Path workspaceRoot, Path profileDir) {
        Map<String, String> env = new LinkedHashMap<>(inheritEnv());
        if (workspaceRoot != null) {
            String tmp = workspaceRoot.resolve(".everyagent").resolve("tmp").toString();
            env.put("TEMP", tmp);
            env.put("TMP", tmp);
        }
        // JDK 18+(JEP 400)在重定向流上 System.out/stderr 默认按 native.encoding(Windows=ACP,
        // 中文机器=GBK)编码;本链路 PS 侧已统一按 UTF-8 解码(cmd-chcp 包装),JVM 的 GBK 字节
        // 直出时污染整流触发 GBK 回退(PS 字面量中文反向乱码),PS 管道捕获时被按 UTF-8 有损
        // 解成 U+FFFD(不可逆,实测 mvn 中文断言消息全损)。经 env 统一钉住 JVM 流编码;
        // 代价是每次 JVM 启动 stderr 多一行「Picked up JAVA_TOOL_OPTIONS」(可接受),
        // JDK<18 未知属性静默忽略无害;putIfAbsent 不覆盖用户显式配置
        // (ARCHITECTURE「cmd-chcp 包装」①②③之②)。
        env.putIfAbsent("JAVA_TOOL_OPTIONS", "-Dstdout.encoding=UTF-8 -Dstderr.encoding=UTF-8");
        if (profileDir != null) {
            env.put("USERPROFILE", profileDir.toString());
            env.put("HOME", profileDir.toString());
            env.put("APPDATA", profileDir.resolve("AppData").resolve("Roaming").toString());
            env.put("LOCALAPPDATA", profileDir.resolve("AppData").resolve("Local").toString());
            // 老式拼法 %HOMEDRIVE%%HOMEPATH% 与现代变量必须同源:NT 时代登录进程设置的
            // 这对变量仍被少数老工具(unix 移植脚本/Perl/老批处理)拼用来定位 home;沙箱
            // 进程链从宿主继承的值(C: + \Users\<宿主用户>)若不覆盖,则与现代变量重定向
            // 后的沙箱 profile 形成「脑裂」——读侧静默借读宿主 .gitconfig/.npmrc/.ssh
            // (区外只读不报错,泄露面),写侧受限令牌 EPERM。取值对齐真实
            // LOGON_WITH_PROFILE 登录:HOMEDRIVE 带尾分隔符("C:\"),拼接后出现重复
            // 分隔符属原生形态,Windows 容忍。profileDir 无根(非 Windows 单测相对
            // 路径)时跳过——该平台本无此约定。
            Path profileRootDir = profileDir.getRoot();
            if (profileRootDir != null) {
                env.put("HOMEDRIVE", profileRootDir.toString());
                env.put("HOMEPATH", "\\" + profileRootDir.relativize(profileDir));
            }
        }
        if (workspaceRoot != null) {
            injectGitConfig(env, workspaceRoot);
        }
        return env;
    }

    private static final String GIT_IDENTITY_NAME = "EveryAgent";

    private static final String GIT_IDENTITY_EMAIL = "everyagent@localhost";

    /**
     * git env 配置注入(safe.directory 对齐 codex 原生 {@code sandbox_utils::inject_git_safe_directory}
     * 逐语义移植;提交身份与 sslBackend 为我们的扩展,§7.10 第四批/findings §5):从
     * workspaceRoot 向上找含 {@code .git} 的树根({@code Files.exists}——worktree/子模块的
     * {@code .git} 是文件),经 git 的 env 配置机制 {@code GIT_CONFIG_COUNT/KEY_n/VALUE_n} 注入:
     * <ul>
     *   <li>{@code safe.directory=<root>} 与 {@code <root>/*}(嵌套仓库一并信任)——仓库属主
     *       是宿主用户而命令跑在沙箱账户下,git ≥2.35.2 的 ownership 保护直接 fatal(实测);
     *       沙箱 profile 切断宿主 {@code .gitconfig} 借读后,宿主的 {@code safe.directory=*}
     *       豁免不再可见(那本就是意外依赖+泄露面)。</li>
     *   <li>{@code user.name}/{@code user.email}=agent 身份——沙箱 profile 下宿主全局配置与
     *       自动猜测(${@code 沙箱账户@主机.(none)})双双落空,裸 commit 会 fatal(实测 exit 128);
     *       注入后模型无需 {@code -c} 携带身份。<b>优先级</b>:env 配置属 command 作用域,
     *       <b>压过仓库本地 user.*</b>(实测)——工作区提交由 agent 操作,署名恒为 agent 属
     *       诚实归因,有意如此。</li>
     *   <li>{@code http.sslBackend=openssl}——受限令牌下 Schannel 栈被 Windows 拒发 SSPI
     *       凭据(SEC_E_NO_CREDENTIALS,findings §2/§5),git 默认 schannel 后端 HTTPS 全灭;
     *       openssl 后端自带 ca-bundle 不走 SSPI,直连或经代理(CONNECT 隧道)均可恢复。
     *       GIT_CONFIG_* 仅 git 读取=「仅 git 命令」语义;既有 env 链已显式配置
     *       http.sslBackend 时不追加(不破坏用户 GIT_CONFIG_* 语义);代理不在跑也注入——
     *       该缺陷与代理无关。</li>
     * </ul>
     * <p>为什么这样而非写 {@code ~/.gitconfig}:env 注入零落盘、每次 spawn 按当时
     * workspaceRoot 重算、且精确到本仓库树——比宿主原来的 {@code *} 更收紧。已存
     * {@code GIT_CONFIG_COUNT} 时在其后追加(codex 同款)。路径用 {@code /}(git 口径)。
     * 无 .git 树根时整体不注入(不碰非 git 语境)。包可见以便单测。
     */
    static void injectGitConfig(Map<String, String> env, Path workspaceRoot) {
        Path cur = workspaceRoot.toAbsolutePath().normalize();
        while (cur != null) {
            if (Files.exists(cur.resolve(".git"))) {
                String root = cur.toString().replace('\\', '/');
                int n = 0;
                boolean countParsed = true;
                try {
                    n = Integer.parseInt(env.getOrDefault("GIT_CONFIG_COUNT", "0"));
                } catch (NumberFormatException ignore) {
                    countParsed = false;
                    // 宿主残留非法值,从 0 起追加(覆盖)
                }
                env.put("GIT_CONFIG_KEY_" + n, "safe.directory");
                env.put("GIT_CONFIG_VALUE_" + n, root);
                env.put("GIT_CONFIG_KEY_" + (n + 1), "safe.directory");
                env.put("GIT_CONFIG_VALUE_" + (n + 1), root + "/*");
                env.put("GIT_CONFIG_KEY_" + (n + 2), "user.name");
                env.put("GIT_CONFIG_VALUE_" + (n + 2), GIT_IDENTITY_NAME);
                env.put("GIT_CONFIG_KEY_" + (n + 3), "user.email");
                env.put("GIT_CONFIG_VALUE_" + (n + 3), GIT_IDENTITY_EMAIL);
                int next = n + 4;
                if (!chainHasSslBackend(env, countParsed ? n : 0)) {
                    env.put("GIT_CONFIG_KEY_" + next, "http.sslBackend");
                    env.put("GIT_CONFIG_VALUE_" + next, "openssl");
                    next++;
                }
                env.put("GIT_CONFIG_COUNT", String.valueOf(next));
                return;
            }
            cur = cur.getParent();
        }
    }

    /** 既有 GIT_CONFIG_KEY_0..count-1 链里是否已显式配置 http.sslBackend（有则不重注）。 */
    private static boolean chainHasSslBackend(Map<String, String> env, int count) {
        for (int i = 0; i < count; i++) {
            if ("http.sslBackend".equals(env.get("GIT_CONFIG_KEY_" + i))) {
                return true;
            }
        }
        return false;
    }

    /**
     * 沙箱账户 profile 目录:{@code %SystemDrive%\Users\<onlineAccount>}（Windows 默认
     * profile 落点;由 runner 侧 LOGON_WITH_PROFILE 首启创建,此处仅推导路径）。
     */
    Path sandboxProfileDir() {
        String prefix = manager.options().accountPrefix();
        String username = SandboxAccounts.onlineUsername(prefix);
        return Path.of(System.getenv().getOrDefault("SystemDrive", "C:"), "Users", username);
    }

    /**
     * 按网络身份推导 profile 目录：env 重定向（USERPROFILE/APPDATA/LOCALAPPDATA）与
     * runner 登录账户必须同源——此前恒取 online 账户,offline 会话里令牌是 Offline
     * 账户而 env 指向 Online 的 profile,受限令牌下用户级缓存（npm/pip/m2/gradle）
     * 写入全拒。本会话 identity 见 {@link #runInSession}。
     */
    Path sandboxProfileDir(NetworkIdentity identity) {
        String prefix = manager.options().accountPrefix();
        String username = SandboxAccounts.usernameFor(prefix, identity);
        return Path.of(System.getenv().getOrDefault("SystemDrive", "C:"), "Users", username);
    }

    /**
     * 沙箱账户 profile 树补为本会话写根。childEnv 已把 USERPROFILE/HOME/APPDATA/
     * LOCALAPPDATA 指向该目录,npm/pip 等包管理器的默认缓存全部落在此树内;而
     * WRITE_RESTRICTED 受限令牌下唯有预配了「组+cap」双主体 ACE 的写根可写——
     * profile 不进写根集合则用户级缓存一律 EPERM（历史上曾靠手工逐目录 grant 打
     * 补丁,残留 cap ACE 为证）。与工作区根同机制（同源 cap、同 preflight 预配）,
     * 仅覆盖沙箱账户自己的 profile,宿主用户目录边界不变。仅在 Windows 附加,按
     * canonical key 去重;profile 目录尚未创建（首启前）时 preflight 落 ACE 为
     * best-effort 失败,不阻塞执行,runner 首启创建后自然生效。
     */
    List<Path> withSandboxProfileRoot(List<Path> roots, NetworkIdentity identity) {
        if (!WINDOWS) {
            return roots; // 非 Windows 单测/探测路径 no-op
        }
        Path profileRoot = sandboxProfileDir(identity);
        String key = CapSids.canonicalPathKey(profileRoot);
        boolean present = roots.stream()
                .anyMatch(r -> CapSids.canonicalPathKey(r).equals(key));
        if (present) {
            return roots;
        }
        List<Path> merged = new ArrayList<>(roots);
        merged.add(profileRoot);
        return merged;
    }

    /** 父环境继承 + 凭据剔除（审计只打变量名，绝不打值；名单变化才 INFO、重复降 DEBUG）；同口径供 runner 复用。 */
    static Map<String, String> inheritEnv() {
        SecretPatterns.EnvScrub scrub = SecretPatterns.scrubEnv(System.getenv());
        if (scrub.cleaned()) {
            if (SecretPatterns.repeatedScrub("exec-codex", scrub.removedNames())) {
                LOG.log(System.Logger.Level.DEBUG, "[exec] 沙箱 env 剔除凭据变量(仅名,同上次): {0}",
                        scrub.removedNames());
            } else {
                LOG.log(System.Logger.Level.INFO, "[exec] 沙箱 env 剔除凭据变量(仅名): {0}",
                        scrub.removedNames());
            }
        }
        return scrub.env();
    }

    /** NetworkIdentity → wire 名（SpawnRequest.network_identity：offline/online）。 */
    static String wireName(NetworkIdentity identity) {
        return identity == NetworkIdentity.OFFLINE ? "offline" : "online";
    }

    /** 追加并执行每流字节上限；返回 true 表示有内容被截掉。 */
    static boolean appendCapped(java.io.ByteArrayOutputStream out, byte[] chunk) {
        if (chunk == null || chunk.length == 0) {
            return false;
        }
        int room = ExecResults.MAX_OUTPUT_CHARS - out.size();
        if (room <= 0) {
            return true;
        }
        int n = Math.min(chunk.length, room);
        out.write(chunk, 0, n);
        return chunk.length > room;
    }

    /** stdout / [stderr] / 超时 / 中断 / 截断 / exit code 尾注（委托 {@link ExecResults}）。 */
    static String format(SessionRun run) {
        return ExecResults.format(run.stdout(), run.stderr(), run.exitCode(),
                run.timedOut(), run.interrupted(), run.truncated(), run.durationMs());
    }

    /**
     * Schannel TLS 凭据失败提示：受限令牌沙箱里 LSA 拒发 SSPI 缓存凭据
     * （SEC_E_NO_CREDENTIALS）,curl.exe/Invoke-WebRequest/WebClient 等凡走
     * Schannel 的客户端一律无法发起 TLS——与网络无关,代理也救不了(失败点在
     * 本地凭据获取,先于握手)。模型不知情时会误判为「断网/https 坏了」,
     * 此提示在结果尾部给出正确归因与替代工具。
     */
    static final String SCHANNEL_HINT_NOTE = "[codex-sandbox] Schannel TLS 凭据失败"
            + "(SEC_E_NO_CREDENTIALS)是 Windows 受限令牌沙箱的平台限制: curl.exe/"
            + "Invoke-WebRequest 等走 Schannel 的客户端无法发起任何 TLS,与网络连通无关"
            + "(不代表断网,代理/直连同样失败)。https 请改用自带 TLS 栈的工具: "
            + "git/node/python/pip/npm/java;连通性排查可用明文 http 目标。";

    /**
     * 输出是否含 Schannel 凭据失败特征（大小写不敏感;覆盖 curl 的
     * {@code schannel: AcquireCredentialsHandle failed: SEC_E_NO_CREDENTIALS (0x8009030e)}
     * 与 .NET 中英文文案「安全包中没有可用的凭证 / No credentials are available
     * in the security package」）。仅追加提示,不改变退出码与判定。
     */
    static boolean schannelCredentialFailure(String stdout, String stderr) {
        String text = ((stdout == null ? "" : stdout) + "\n" + (stderr == null ? "" : stderr))
                .toLowerCase(Locale.ROOT);
        return text.contains("sec_e_no_credentials")
                || text.contains("acquirecredentialshandle")
                || text.contains("8009030e")
                || text.contains("no credentials are available in the security package")
                || text.contains("安全包中没有可用的凭证");
    }

    /** 工作区根不在登记表时补为首根（防御：mount 晚于首次执行）。 */
    List<Path> sessionWriteRoots() {
        List<Path> roots = new ArrayList<>(manager.writeRoots());
        String wsKey = CapSids.canonicalPathKey(workspaceRoot);
        boolean present = roots.stream()
                .anyMatch(r -> CapSids.canonicalPathKey(r).equals(wsKey));
        if (!present) {
            roots.add(0, workspaceRoot);
        }
        return roots;
    }

    // ---- 生产 seam 默认实现（Windows 原生） ----

    /**
     * 生产会话 opener 组装：池化开关分流（默认开）。
     *
     * <p>池化路径经 {@link RunnerPools} 复用常驻 runner（登录会话有界化）；关闭即回到
     * 每命令 spawn 的旧形态（行为与池化前完全一致，回退开关）。
     */
    static SessionOpener defaultSessionOpener(CodexSandboxOptions options) {
        RunnerPools.Settings poolSettings = new RunnerPools.Settings(
                options.runnerPoolEnabled(), options.runnerPoolMaxSize(),
                options.runnerPoolIdleTtlMs(), RunnerPools.Settings.DEFAULT_ACQUIRE_TIMEOUT_MS,
                RunnerPools.Settings.DEFAULT_SWEEP_INTERVAL_MS);
        if (!poolSettings.enabled()) {
            return (cfg, spec) -> adapt(CodexSandboxSession.open(cfg, spec));
        }
        return (cfg, spec) -> openPooledSession(poolSettings, cfg, spec);
    }

    /**
     * 池化会话获取：acquire 独占租约 → 既有通道上 spawn_request/spawn_ready 握手 →
     * 包一层 {@link PooledSession}（跟踪命令是否干净收口：见到 Exit 帧且无 EOF/异常，
     * close 时归还池；否则作废 runner 重建）。握手失败直接作废（fail-closed）。
     */
    private static ExecSession openPooledSession(RunnerPools.Settings poolSettings,
            RunnerClient.RunnerConfig cfg, CodexSandboxSession.SessionSpec spec)
            throws IOException {
        RunnerPools.RunnerLease lease = RunnerPools.acquire(cfg, poolSettings);
        CodexSandboxSession session;
        try {
            session = CodexSandboxSession.openOnChannel(lease.channel(), spec);
        } catch (IOException | RuntimeException e) {
            lease.discard(); // 握手失败:runner 状态不可信,终止并出池
            throw e;
        }
        return new PooledSession(session, lease);
    }

    /**
     * 池化会话包装：转发帧收发/终止，并在 close 时按「命令是否干净收口」决定归还或作废
     * ——正常 Exit 帧 = runner 可复用；EOF/收帧异常/提前关闭 = 状态不可信，绝不回池。
     * 注意不调用 {@link CodexSandboxSession#close()}（那会关管道杀 runner）：归还路径
     * 管道必须保持打开；作废路径由 lease.discard() 终止进程并关句柄。
     */
    static final class PooledSession implements ExecSession {
        private final CodexSandboxSession session;
        private final RunnerPools.RunnerLease lease;
        private boolean exitSeen;
        private boolean broken;

        PooledSession(CodexSandboxSession session, RunnerPools.RunnerLease lease) {
            this.session = session;
            this.lease = lease;
        }

        @Override
        public FrameCodec.FramedMessage receive() {
            FrameCodec.FramedMessage frame = mark(session.receive());
            return frame;
        }

        @Override
        public FrameCodec.FramedMessage receive(long timeoutMs) throws IOException {
            try {
                return mark(session.receive(timeoutMs));
            } catch (IOException e) {
                broken = true; // 等帧超时/管道异常:会话不可复用(由上层决定是否 terminate)
                throw e;
            }
        }

        private FrameCodec.FramedMessage mark(FrameCodec.FramedMessage frame) {
            if (frame == null) {
                broken = true; // EOF:runner 已退出
            } else if (frame.message() instanceof Exit) {
                exitSeen = true; // 命令干净收口:runner 可复用
            }
            return frame;
        }

        @Override
        public void terminate() {
            session.terminate(); // 终止的是子进程树;runner 本体存活可继续复用
        }

        @Override
        public void close() {
            if (exitSeen && !broken) {
                lease.close(); // 归还空闲队列(健康探测不过则池内作废)
            } else {
                lease.discard(); // 作废:terminate + 关管道,下一条命令重建
            }
        }
    }

    private static ExecSession adapt(CodexSandboxSession session) {
        return new ExecSession() {
            @Override
            public FrameCodec.FramedMessage receive() {
                return session.receive();
            }

            @Override
            public FrameCodec.FramedMessage receive(long timeoutMs) throws IOException {
                return session.receive(timeoutMs);
            }

            @Override
            public void terminate() {
                session.terminate();
            }

            @Override
            public void close() {
                session.close();
            }
        };
    }

    /** preflight：真实用户身份对会话写根 ensure allow-write ACE（组 + root cap 双主体）。 */
    static void refreshWriteRootAces(CodexSandboxOptions options,
            Map<String, String> capSidsByRoot, List<Path> writeRoots, List<Path> readRoots)
            throws IOException {
        if (!WINDOWS) {
            return; // 非 Windows 单测/探测路径 no-op
        }
        String groupSid = SandboxAccounts.sidString(
                SandboxAccounts.groupName(options.accountPrefix()));
        ProvisioningRequest.Builder builder = ProvisioningRequest.builder(groupSid,
                SandboxDirs.sandboxDir(options.codexHome()));
        for (Path root : writeRoots) {
            String capSid = capSidsByRoot.get(root.toString());
            if (capSid != null) {
                builder.writeRoot(root.toString(), capSid);
            }
        }
        builder.readRoots(readRoots.stream().map(Path::toString).toList());
        new ProvisioningAcl().applyProvisioning(builder.build());
    }

    /** runner 启动配置：物化 classpath（.sandbox-bin，组 R+X）+ DPAPI 凭据。 */
    static RunnerClient.RunnerConfig createRunnerConfig(CodexSandboxOptions options,
            String username) throws IOException {
        String groupSid = WINDOWS ? SandboxAccounts.sidString(
                SandboxAccounts.groupName(options.accountPrefix())) : null;
        String classpath = RunnerMaterializer.ensureRunnerClasspath(
                options.codexHome(), groupSid);
        String password = RunnerClient.loadPassword(options.codexHome(), username);
        String javaHome = options.javaHome().isBlank()
                ? System.getProperty("java.home") : options.javaHome();
        return new RunnerClient.RunnerConfig(options.codexHome(), username, password,
                classpath, javaHome,
                SandboxDirs.sandboxDir(options.codexHome()).toString());
    }

}