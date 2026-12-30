# 连续首帧超时的「拆分写入」提示注入（stall-split-hint）

## 目标
模型连续 N 波首帧超时（0 chunk 哑死，如 t_gp21/sub_gp24 一次性生成大文件失败事故）时，在重试的下一波请求 instructions 末尾注入 SystemMessage「拆分写入」提示，打破原样重放的死循环；带有效输出的成功尝试复位计数。经方案讨论已获用户确认：N=2、order=+450、激活落盘一条持久事件、不做工具层参数软上限。

## 已确认的设计决策
- 载体：新插件 `stall-split-hint`（create-everyagent-plugin 脚手架，禁手搓），`StallSplitHintAdvisor` implements StreamAdvisor(+CallAdvisor 对称)，per-run 物化，主/子 agent 共链。
- 检测：只数 `FirstChunkTimeoutException`（新增 marker 子类 extends TimeoutException，放 plugin-api 供插件可见；行为兼容——retry/length-guard 均 instanceof TimeoutException）。严格连续：per-run 计数器，任何带有效 chunk 的成功尝试复位 0；length-guard 收口场景（部分输出后 stall/断流）转出的非 Timeout 异常不计数。
- order：+450（ContextCompression +400 之内、RateLimit +500 之外）——注入直达模型不被压缩改写；计数在 length-guard(+300) 内层见原始异常。
- 注入：SystemMessage 追加到 instructions 末尾（复用 DialogInsertAdvisor 的 request.mutate() 手法），per-call 不进会话内存；计数 ≥N 后每波持续注入直到复位；阈值 N 读 `worker.limits.stall-hint-threshold`（默认 2，0=禁用）。
- 可观测：激活迁移（计数 0→≥N）发一条持久事件 `stall_hint`；后续注入静默。
- 缓存影响：尾部注入不破坏前缀缓存（append-only，共享前缀逐字不变）——已向用户确认。

## 步骤
- [x] 步骤 1：契约与 worker 核心改动
    - 状态：已完成
    - agent：`sub_gp2b`
    - 依赖：无
    - 验收标准：plugin-api 新增 `FirstChunkTimeoutException`（dev.everyagent.plugin.api.exception）与 `WorkerConfig.Limits.stallHintThreshold()`；worker `FirstChunkWatchdogAdvisor` 首帧超时改抛该子类（间隔超时路径不变）；`WorkerProperties.Limits` 实现（默认 2）+ application.yml 注释条目；受影响模块单测全绿；独立提交
    - 产物：提交 `59bc38e686`（feat: 模型流首帧超时独立异常类型与拆分提示阈值配置）；watchdog 单测 5/5、WorkerPropertiesTest 30/30、plugin-api 115/115 全绿（worker 基线既有失败 SkillAdvisorTest.toolHintInjectedByDefault 为仓库漂移，与本改动无关）
- [x] 步骤 2：stall-split-hint 插件
    - 状态：已完成
    - agent：`sub_gp2c`
    - 依赖：步骤 1
    - 验收标准：脚手架创建插件；Advisor 实现（计数/复位/注入/激活事件）+ Provider(order +450)；单测覆盖计数语义、注入时机与内容、阈值边界、length 收口不计数；插件模块构建全绿；独立提交
    - 产物：提交 `f0c573c5`（feat: stall-split-hint 插件）；附带 `8f41a452`（fix: model-length-guard 测试桩补实现 stallHintThreshold，修复步骤1遗留的接口破坏被增量编译掩盖问题）；stall-split-hint 9/9、model-length-guard 8/8、adaptive-max-tokens 12/12 全绿；加载方式：BuiltInPluginScanner 扫描 every-agent-plugins/ 一级子目录（plugin.json + target/classes + jar），重启 worker 生效，不进根 reactor
- [x] 步骤 3：接入、文档与全量验证
    - 状态：已完成
    - agent：`sub_gp2d`
    - 依赖：步骤 2
    - 验收标准：插件按 plugin-guide 完成打包/注册（对齐 model-length-guard 的接入方式）；ARCHITECTURE §7.3 增加一行机制 bullet（N 值/文案不入文档）；全仓 mvn test 通过；文档独立提交
    - 产物：提交 `cd7759f6`（other：ARCHITECTURE §7.3 同步首帧超时异常类型与 stall-split-hint 机制）；ARCHITECTURE 两处（§7.4 异常类型改写 + §7.3 新增 bullet）；插件 target 产物齐备（plugin.json + stall-split-hint-0.1.0.jar）；根 reactor mvn test 除已知基线失败（SkillAdvisorTest.toolHintInjectedByDefault，仓库漂移非本次引入）外零新增失败；插件单独 clean test 9/9 绿

- [x] 步骤 4：修复零 chunk 静默的定时器竞态（t_1811 复盘发现的真 bug）
    - 状态：已完成
    - agent：`sub_1811`
    - 依赖：步骤 3
    - 验收标准：ModelLengthGuardAdvisor 的 stall 计时改为两参 timeout（first=never，仅首帧之后计时），零 chunk 静默由 FirstChunkWatchdogAdvisor 独占；length-guard 原有职责（输出后 stall→length 收口）不变；测试覆盖（零 chunk 不由本层超时、FirstChunkTimeoutException 穿透不被吞、有输出后 stall 照旧）；application.yml/ARCHITECTURE 语义注释同步；fix: 独立提交
    - 产物：提交 `180f9c6d`；length-guard 11/11、stall-split-hint 回归 9/9、worker 除基线漂移外零新增失败
- [x] 步骤 5：集成测试与桌面包产物准备
    - 状态：已完成（部署执行待用户退出桌面应用后进行）
    - agent：`sub_1812`
    - 依赖：步骤 4
    - 验收标准：新 worker.jar 与 stall-split-hint 插件进入桌面包；PluginLoader 启动日志出现 stall-split-hint 激活记录；可构造场景下验证 FirstChunkTimeoutException 计数与 stall_hint 事件
    - 产物：提交 `b295058d`（跨插件集成测试 11/11：A 自愈路径=2 波 FirstChunkTimeoutException→第 3 波注入提示→成功+恰 1 条 stall_hint；B 耗尽路径=错误为 FirstChunkTimeoutException 中文消息；含 180f9c6d 竞态回归哨兵断言）；worker.jar（118,940,803B，12-15 16:45）与插件 jar 就绪；部署脚本 `.everyagent/deploy-stall-split-hint.ps1`（锁检测/备份/原子改名，不入库）；文档红线修订（§14.9 插件 test scope 依赖例外）；**待办：用户退出桌面应用后执行部署脚本并重启应用，观察 PluginLoader 激活日志**

- [x] 步骤 6：覆盖第二种哑流形态——「有输出后停顿」透传路径的异常类型化与提示注入（服务器复盘）
    - 状态：已完成（含位置修正）
    - agent：`sub_1813` + 主 agent 修正
    - 依赖：步骤 5
    - 验收标准：plugin-api 新增 StallTimeoutException（TimeoutException 子类，语义=首帧后输出停顿未达上限收口）；length-guard stall 未达上限透传分支包装该类型（中文诊断 message + cause 原始保留，达上限收口/零 chunk 语义不变）；hint 插件将其计入同一连续计数器；三模块单测 + 集成回归全绿；文档同步；独立提交
    - 产物：提交 `a65eb8b4`（StallTimeoutException + guard 中文包装 + hint 双形态计数，length-guard 13/13、hint 15/15、worker 零新增失败）＋ `d0ea206a`（关键位置修正：sub_1813 实现时沿用了 +450，而 guard(+300) 产生的 STE 向外传播不经过内侧 hint——集成测试曾以非生产装配掩盖该问题；修正为 order=+250（retry 之内、guard 之外），经 reactor 实证两参 timeout 两阶段消息相同 + ContextCompressor 源码实证尾部注入不被压缩三阶段裁剪；修正后生产镜像链装配下 15/15 全绿）
    - 部署产物刷新：worker.jar（含新 plugin-api，118,941,433B）+ stall-split-hint-0.1.0.jar + model-length-guard-0.1.0.jar（均 12-17 构建）；部署脚本更新为三产物部署（含 guard 插件与旧 jar 防遮蔽清除）
- [x] 步骤 7：服务器部署产物与部署说明
    - 状态：产物与脚本就绪；实际发布由用户按服务器发布流程执行
    - agent：主 agent
    - 依赖：步骤 6
    - 验收标准：按服务端部署流程产出 worker/every-agent-plugins 布局的发布物（对齐 deploy.py/copy-plugins.mjs --out 语义），给出部署与回滚步骤说明
    - 说明：服务器部署需带上三个产物——新 worker.jar（含 FirstChunkTimeoutException/StallTimeoutException 契约）、stall-split-hint 插件目录、model-length-guard 插件目录（旧 jar 会裸透传英文且无提示注入）。产物路径见部署脚本源清单；服务器若走 deploy.py 发布流程，git push 后按其流水线自动构建即可（build-plugins.py 按目录动态发现插件，无需改清单）

## 备注
- 构建环境：JAVA_HOME 指向 JDK 25（Corretto 25），maven 在 PATH；版本由根 pom 锁定，三层不得各自升版本。
- 红线：Advisor-first、一个 advisor 一个功能；文档纪律 §14.10（机制级才入 ARCHITECTURE）。
- 回退：配置 stall-hint-threshold=0 即整体禁用，零行为变更。
- 生效方式：插件不进根 reactor，重启 worker（cwd=仓库根）由 BuiltInPluginScanner 扫描 every-agent-plugins/ 加载；分发可走 create-everyagent-plugin pack 产出 .eap。
- 遗留观察项：SkillAdvisorTest.toolHintInjectedByDefault 为仓库既有漂移（生产文案改为「参数形状以知识包文档为准」，测试仍断言旧文案），与本次无关，待另立修复任务。

