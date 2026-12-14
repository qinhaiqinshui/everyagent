# 汇合(joinMode)与 maxRuns 记账

> 本文件是「工作流编排」skill(workflow-tools)的主题文档,位于该 skill 目录 `docs/` 下;工具总览与调用方式见同级 `skill.md`。

## 汇合与多入边语义(joinMode)
节点有多条入边时的执行次数由节点级 `joinMode`(String 字段)决定:

- **缺省(null/""/"none")——每条激活入边到达即执行一次**:执行次数=激活入边到达数。并行分支 A→X、B→X(缺省 joinMode)会触发 X 执行两次(A 到达一次、B 到达一次)。
- **"all"——汇合屏障**:等**全部入边各激活一次**才触发**一次**执行:到达记账按边去重(环内同一条边重复到达记一条);触发后记账清零,回指循环每轮重新等齐。并行分支→汇总节点用它——**join 触发 1 次=消耗 1 次 maxRuns**(按触发执行次数计),不用再按入边数手算 maxRuns。
- 互斥条件出边(如 onSuccess/onError 各一条)只会激活一条入边:joinMode=all 的对端等不齐 → 走下条静默 skipped。
- **等不齐的终局——静默 skipped**:整图静默(无 running 节点 + 无挂起决策 + 无非 join 滞留激活)而 join 节点仍未等齐时,该节点置 `skipped` 终态(`node.skipped` 事件留痕),实例按其余分支收束 done。部分分支失败被 onError 边接走、条件不达、回指循环第二轮对端不再重跑——都会走到这里。
- 校验:joinMode ∈ {null, "", "none", "all"};start 节点无入边、单入边节点带 all 均等价缺省(宽松不报错,也无需写)。
- 禁用节点/边的 join 交互(禁用边不计入等齐集合等)见 `docs/enable-disable.md`。

## maxRuns 记账清单
maxRuns 是节点**终身执行额度**(不是失败重试预算——失败已不自动重试,首败即分流)。runCount 在节点**开始执行时**计入(执行即消耗):

- **消耗额度**:正常执行一次;回指循环每轮重跑;多入边节点被多条激活入边分别触发(缺省 joinMode 的「到达即执行」);joinMode=all 的等齐触发;**被中断/实例终态收口打断的在飞尝试**(开跑即计数,中断不返还)。
- **不消耗**:skipped(决策跳过/汇合未等齐静默跳过/禁用节点运行时跳过——不产生执行);额度耗尽后拒绝第 N+1 次调度(未开跑,不计)。
- **上限判定与终局**:调度时 `runCount+1 > maxRuns` 即拒绝并按节点失败处理(错误形如「节点「X」达到最大运行次数上限(maxRuns=N,已完成 N 次)」→ 有条件出边接管或错误策略);额度耗尽=节点失败→无人接住→实例 failed,`workflow_run` 返回 error 形态。
- **rerun**:目标节点重开**绕过上限**(决策级授权),但 runCount 继续累计——重开运行期内的环回/再激活仍受 maxRuns 约束(防无限循环);反复重开由调用方自律。
- **水位观测点**:`node.started` / `node.output` 事件 payload 携带 `runCount`(本次运行开始后已消耗额度,**含本次**)与 `maxRuns`(节点额度,缺省 1)——第几次/还剩几次经 `workflow_instance_events` 运行时可查;同一运行的 started 与 output 携带同值。`workflow_run` 返回与 `workflow_instance_status` 的 `nodes[].runCount` 同口径。
- **预算规划经验**:校验-回指重试环(见 `docs/edge-data-flow.md`)里环上节点每轮各消耗一份,校验节点的 maxRuns 不得小于执行节点的;探针写法见 `docs/command-nodes.md`。
