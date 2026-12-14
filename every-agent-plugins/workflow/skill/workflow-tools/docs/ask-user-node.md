# 询问用户节点(askUser)——实例挂起等用户作答

> 本文件是「工作流编排」skill(workflow-tools)的主题文档,位于该 skill 目录 `docs/` 下;工具总览与调用方式见同级 `skill.md`。

节点结构:`{"type":"askUser","input":"问题模板(支持 {{var}})","options":["选项A","选项B"],"answerVar":"可选答案变量名","timeoutMs":可选等待预算毫秒}`

- **语义**(参考 ask_user 工具的问答形态):运行到该节点实例转 `waiting-user` 挂起,工作流**直接向用户发起弹窗**(与 ask_user 工具同通道,问题＋候选选项按钮＋「其他」自由输入直接呈现在任务页),**主 agent 无需转述、无需介入**,作答后工作流自动续跑;**工作流实例页**的琥珀横幅是并行作答通道(多询问节点并行时按到达序串行呈现)。作答后实例回 running、节点 done:**exitCode 恒 0、输出=回答文本**——出边用 `outputEquals`/`outputContains` 按回答路由(分支/回指重写),`answerVar` 把回答写入运行时变量供下游 command/input `{{var}}` 消费(不配 answerVar 则回答仅经输出/出边传递)。
- **超时**:`timeoutMs` 到点仍无回答 = 节点失败(错误「等待用户回答超时」走定义级 onError 策略/错误分流);**缺省无限等待**(可随时取消实例或作答)。需要人在环兜底的流程建议显式给 timeoutMs,并用 onError 出边/策略建模「无人应答」分支。
- **护栏复用**:maxRuns 是节点终身额度(回指重问每轮消耗 1 次,记账见 `docs/join-and-maxruns.md`);取消实例=作答前挂起中断(节点 cancelled);worker 重启=挂起实例标 failed(同任务语义,无断点续跑);错误决策挂起(onError=askUser)与询问挂起共用单决策槽,串行呈现。
- **作答通道**:任务页弹窗(工作流直发,主通道);工作流实例页横幅(并行通道)。`workflow.instance.decide` RPC 只面向前端实例页——**主 agent 没有代答通道**(run_tool 桥接池无此方法),也不要把问题复述一遍再问用户;错误决策挂起(onError=askUser,无 kind)不接受 answer,询问挂起不接受 retry/skip/fail/retryWithInput——kind 互斥(decide 校验)。
- 校验约束:`input` 问题模板非空、`options` ≥1 且无空白项、`answerVar` 不得与用户变量/边写入变量同名、不得多个询问节点共写同一变量(见 `docs/definition-json.md`)。
- 询问节点挂起期间 `workflow_run` 的行为(工具阻塞至作答)见 `docs/tools-run-observe.md`。
