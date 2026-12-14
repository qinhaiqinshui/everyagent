# 命令节点(执行环境 / 跨平台命令范式 / 探针写法)

> 本文件是「工作流编排」skill(workflow-tools)的主题文档,位于该 skill 目录 `docs/` 下;工具总览与调用方式见同级 `skill.md`。

## 命令节点执行环境
命令节点由 worker 的 nativeExec 直接 spawn 系统 shell 进程执行(与 git/term 同一通道,不经 PermissionGate、不走本会话的命令工具):
- **Windows:默认经 PowerShell 执行**(worker 共享管线:临时 .ps1〔UTF-8 BOM〕+ PATH 探测 pwsh〔PowerShell 7+〕优先、缺失回退内置 powershell.exe〔5.1〕;宿主极端无 PowerShell 才回退 `cmd.exe /c`)——按 **PowerShell 方言**写命令:`python`(无 `python3` 别名);单引号=字面量、双引号=可插值(`$x` 会展开,要字面量 `$` 用单引号或 `` `$ ``);`exit 3` 直接成为节点退出码;`&&`/`||` 仅 pwsh 7 支持(回退 5.1 会报语法错,跨机器复用别依赖,改 `;` 顺序或拆节点)。跨平台写法见下文「Windows 可移植命令范式」。
- **Linux/macOS:`/bin/sh -c <command>`** —— POSIX sh 语法;`sh` **不是 bash**,`[[ ]]`、数组、`<<<` 等 bash 专有语法不可用。
- cwd 固定为该工作流归属的工作区根;缺省超时 120 秒,节点 `timeoutMs`(毫秒)可覆盖;**超时/中止/取消会级联终止整个进程树**(含 shell 派生的孙进程),实例终态后命令不再有副作用。实例终态(失败/取消)收口时仍在飞的节点会被中断并落终态 `cancelled`(发 `node.interrupted` 关闭事件;不写 runs 记录——但该次在飞尝试**开跑即已计入 runCount**,执行即消耗、中断不返还,额度记账见 `docs/join-and-maxruns.md`)。
- stdout 与 stderr 全量留档到实例 runs;出边条件求值用的 output = stdout+stderr 拼接,exitCode = 进程退出码。
- **非零退出码 = 节点失败**(节点状态 `failed` + `node.error` 事件,不再按成功口径静默收束):**首败即分流,不做自动重试**(`node.retry` 事件已删除——确定性失败重跑到耗尽没有意义,且 maxRuns 是节点**终身执行额度**而非失败重试预算:回指循环的每一轮都消耗额度,把额度烧在必然再败的重试上会让探针形同虚设)。分流两段:①有满足条件的出边(**所有条件类型都算接住**:onError/exitCode/always/outputContains/outputMatches 等按本次完成态 {exitCode, output} 求值)→ 分支接管(节点保持 failed,实例可收束 done,返回体带 failed 计数告警);②无人接住 → 定义级 `onError` 策略(fail=实例失败 / askUser=挂起)。**注意**:失败被条件出边接住时优先分支,fail-fast 仅在无人接住时生效。要重试请**显式建模**:onError/exitCode 出边回指上游、或 askUser 挂起后的 retry 决策(决策即授权,绕 maxRuns 上限)。
- `{{var}}` 替换发生在命令交给 shell **之前**,变量值原样替换、不做 shell 转义——值里含空格/引号等特殊字符时需在 command 里自行加引号(Windows 侧用双引号包裹:`python do.py "{{变量}}"`);**注入面提示**:把用户输入/上游 agent 产出直接接到 command 的用法构成命令注入(值里的 `&`、`|`、`>`、`%` 会改写命令语义),外部值应经 AI 节点消化后再落命令,或由调用方自行转义。
- **Windows 编码注意**:PowerShell 管线下 stdout/stderr 由 worker 共享管线经**文件承载按 UTF-8 解码**——命令产出的中文输出在留档/出边条件匹配里都是正常 UTF-8(旧「cmd 重定向 GBK 毁中文」的坑不再适用;仅当宿主极端无 PowerShell 回退 `cmd.exe /c` 时才需要担心 GBK)。但命令**自己重定向写盘的文件**编码由命令语法决定(PowerShell 5.1 的 `>`/`Out-File` 缺省 UTF-16、pwsh 7 缺省 UTF-8 无 BOM)——产物要给下游脚本按 UTF-8 读时显式 `Out-File -Encoding utf8`(或 `| Set-Content -Encoding UTF8`),或统一交给 AI 节点落盘。

## Windows 可移植命令范式(PowerShell × POSIX 两侧成对)
命令节点在 Windows 走 PowerShell 方言、Unix 走 POSIX sh。要在**同一份定义**里跨平台复用,按成对范式写(或干脆按平台拆成两个节点、用边条件/变量路由):

| 场景 | Windows(PowerShell) | Unix(POSIX sh) |
| --- | --- | --- |
| 建目录(含父级) | `python -c "import pathlib; pathlib.Path('out/{{name}}').mkdir(parents=True, exist_ok=True)"` | `mkdir -p out/{{name}}` |
| 传含中文/空格的变量 | `python do.py "{{name}}"` | `python3 do.py "{{name}}"` |
| 条件判定 | `if (Test-Path out) { python ... }` | `if [ -d out ]; then python3 ...; fi` |
| 文本替换 | 写成 python 脚本(见下) | `sed -i 's/a/b/' file` |

要点:
- **python 而非 python3**:Windows 的官方安装只提供 `python`(`python3` 不存在);Unix 发行版常见 `python3`。两侧都跑的调用要么把逻辑写成脚本、由目标机器各自的命令节点用各自的解释器名调用,要么约定运行环境统一。
- **引号语义**:给命令传含中文/空格的模板变量一律**双引号包裹**(`python do.py "{{变量}}"`——`{{var}}` 替换在 shell 之前原样落位,双引号防分词)。两侧双引号都允许插值(PowerShell 里 `$x`、sh 里 `$x` 都会展开)——变量值可能含 `$` 时,PowerShell 侧用 `` `$ `` 转义或反引号包裹,sh 侧用 `\$`。
- **sed/grep -P/awk/find -print0 等 POSIX 手法在 PowerShell 下不可用**(PowerShell 等价物 `Select-String`/`Get-ChildItem` 语法也不互通)——**复杂逻辑别塞一行命令,写成 python 脚本文件放工作区**(如 `python scripts/merge.py 参数`),脚本内用标准库天然跨平台,命令节点只做薄调用。
- `exit N` 两侧都直接成为节点退出码(PowerShell 方言里 `exit 3` 即退出码 3)。

## 校验/探针类节点推荐写法
「检查类」节点(测试/质检/条件路由探针——判断产物是否达标、决定走重试环还是出口)推荐**恒退 0 + stdout 输出路由标记**,而不是 exit 非零:

- **写法**:命令正常结束(退出码 0),把结论写成 stdout 标记行——如 `PASS` / `FAIL: 缺章节` / `ROUTE=RETRY`(中文标记实测可用,output 求值口径=stdout+stderr);下游出边用 `outputContains` 条件路由:`{"type": "outputContains", "text": "ROUTE=RETRY"}` 回指重试环,另一条 `outputNotContains`/`outputContains "PASS"` 走出口。
- **为什么不用 exit 1 表达探针结论**:非零退出码=节点失败(node.error 事件 + 节点 failed 状态)——错误通道与正常控制流耦合在一起:失败节点会进终态 failed 告警(实例收束 done 也要带 warning),「节点失败」与「探针结论=不通过」两种语义混在一处,诊断时要额外分辨。且 maxRuns 是终身额度——探针进重试环后每一轮触发都消耗额度,把「结论路由」伪装成失败会让预算语义更难算。
- **现状**:首败即分流后,exit 非零 + onError/exitCode 出边**也可用**(分支接管、实例收束 done 带 warning);但输出标记法路由更直观、节点状态干净(探针结论不污染 failed/done 词表),优先采用。
- 探针配合回指循环做重试:把循环内节点的 maxRuns 设为期望轮数(每轮触发执行消耗 1 次);额度耗尽=节点失败→无人接住→实例 failed(`workflow_run` 返回 error 形态,兜底语义见 `docs/join-and-maxruns.md`)。
- 重试环的报告回传(校验不通过把报告带给上游修复)见 `docs/edge-data-flow.md`。
