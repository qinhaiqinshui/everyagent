# 运行/续跑/观测六工具参考(含返回语义)

> 本文件是「工作流编排」skill(workflow-tools)的主题文档,位于该 skill 目录 `docs/` 下;工具总览与调用方式见同级 `skill.md`。

## 工具参数
- `workflow_run`:**在当前任务内运行工作流,阻塞至终态**;成功返回结构化摘要,失败返回 `{error,nodeId,runNo,context,hint}`(语义见下文「workflow_run 的返回与字段语义」)。
  - `definitionId`(String,必填):定义 id(`wf_` 前缀)。
  - `variables`(String,可选):运行变量 JSON 文本 `{k:v}`(值须标量;必填变量缺失会在运行前报错)。
  - `workspace`(String,可选):工作区根绝对路径;缺省 = 当前任务工作区。
  - 示例:`run_tool(tool="workflow_run", arguments={"definitionId": "wf_xxx", "variables": "{\"novelName\":\"玄幻三国\"}"})`
- `workflow_rerun`:**从失败实例的中断节点续跑**(阻塞至终态,语义同 run);已完成节点不重跑,runNo 延续(语义与边界见下文)。
  - `instanceId`(String,必填):失败实例 id(`wi_` 前缀,来自 workflow_run 失败返回)。
  - `nodeId`(String,可选):重开节点 id;缺省 = 失败节点,可指定任意节点从头重开该分支。
  - `input`(String,可选):替换该节点输入的文本(retryWithInput 语义;AI 节点支持 `{{var}}` 模板;命令节点的输入=command 本体,传 input 会被拒绝报错)。
  - 示例:`run_tool(tool="workflow_rerun", arguments={"instanceId": "wi_xxx"})`
- `workflow_instance_status`:实例状态摘要(status/nodeStates/error/pendingDecision/变量/耗时;不含定义快照)。
  - `instanceId`(String,必填):实例 id(`wi_` 前缀,来自 workflow_run 返回)。
  - 示例:`run_tool(tool="workflow_instance_status", arguments={"instanceId": "wi_xxx"})`
- `workflow_instance_log`:实例节点运行日志(runs 投影,按 runNo 升序取末尾 `tail` 条、缺省 10;**可选 `nodeId` 只看该节点**;stdout/stderr/text 各截断 4000 字符;每条含 `runNo` 实例级全局序号与 `attemptIndex` 该节点第几次尝试,从 1 起)。
  - `instanceId`(String,必填):实例 id(`wi_` 前缀)。
  - `nodeId`(String,可选):只看该节点。
  - `tail`(Integer,可选):返回末尾条数,缺省 10。
  - 示例:`run_tool(tool="workflow_instance_log", arguments={"instanceId": "wi_xxx", "tail": 20})`
- `workflow_instance_events`:实例事件流直通 `{events:[{seq(字符串),ts,event,payload}],nextSeq}`(`seq` 是雪花 ID 一律按字符串处理,续读传上次 `nextSeq`)。
  - `instanceId`(String,必填):实例 id(`wi_` 前缀)。
  - `afterSeq`(Long,可选):起始 seq 游标,默认 0 从头;续调用传上次 `nextSeq`。
  - `limit`(Integer,可选):条数上限,缺省 50,上限 200。
  - 示例:`run_tool(tool="workflow_instance_events", arguments={"instanceId": "wi_xxx"})`
- `workflow_instance_cancel`:取消运行中的实例(已终态报错)。
  - `instanceId`(String,必填):实例 id(`wi_` 前缀)。
  - 示例:`run_tool(tool="workflow_instance_cancel", arguments={"instanceId": "wi_xxx"})`

## workflow_run 的返回与字段语义
`workflow_run` 阻塞至终态后返回:
- 成功:`{"instanceId":"wi_...","status":"done","durationMs":1234,"nodes":[{"nodeId":"c","nodeName":"...","status":"done","runCount":1}]}`;若存在**真断链候选**节点——pending(入边激活过却没跑成)或 failed(失败被 onError 分支接住)——附带 `"warning":"... pending=N(id…), failed=M ..."` 与 `pendingNodes`/`failedNodes`(节点 id 数组)——不要忽略该告警,按节点 id 核对 nodes 与 `workflow_instance_log`。**分支未激活**(入边条件未命中/整条路径没走到,如失败兜底分支在成功路径上的落点)的节点引擎已置 `dormant`(未激活)终态,**不进 warning**——done 且无 warning 即干净完成,无需人工核对。
- 节点失败(fail-fast,主 agent 即督导者):`{"error":"节点「X」失败: ...","nodeId":"n2","runNo":3,"message":"...","context":[失败节点历史输出摘要],"hint":"可用 workflow_rerun 从中断节点续跑..."}`——先诊断 context,能修复再按 hint 续跑或全新运行,把结论告诉用户。命令节点非零退出码**首败且无人接住**时同样走此形态(message 形如「命令退出码非零: N」——失败不自动重试,见 `docs/command-nodes.md` 失败语义)。
- 挂起等用户(仅 onError=askUser 错误决策挂起,无 kind):`{"status":"waiting-user","pendingDecision":{...}}`——把 question 呈现给用户,决策在工作流实例页横幅落地(retry/skip/fail/retryWithInput 四选一);decide RPC 只面向前端实例页,主 agent 无代答通道,之后用 `workflow_instance_status` 跟进。**askUser 询问节点(kind="ask")挂起时 `workflow_run` 不返回**:问题已由工作流直接弹窗给用户,工具阻塞至作答、实例续跑到终态才返回,主 agent 全程无需介入(见 `docs/ask-user-node.md`)。
- 运行中实例在任务页实时可见(AI 节点=子 agent 会话条目,命令节点=wf.node 轨迹卡片),无需轮询。
- 节点状态词表(`nodeStates` 与 `nodes[].status` 同构):`pending`(未运行)/`running`(在飞)/`done`/`skipped`(未执行过而被跳过:决策 skip、joinMode=all 汇合未等齐的静默跳过、或节点 `enabled:false` 禁用跳过)/`dormant`(**未激活**:本次运行所有入边均未激活过——条件不匹配或整条路径不可达,如失败兜底分支在成功路径的落点;不计入未收净告警,rerun 路径走到时正常执行)/`failed`(节点自身失败)/`cancelled`(实例终态收口中断的在飞运行——非节点自身失败,rerun 时按未完成重置可重跑)。终态实例的节点不会残留 `running`。
- 字段语义:`runNo` 是**实例级全局序号**(每节点运行递增、跨节点延续,不是节点内尝试次数;节点内尝试次数看 `workflow_instance_log` 的 `attemptIndex`);`durationMs` 是实例累计墙钟(含 rerun 前的人工间隔),rerun 后的返回另有 `resumedDurationMs`=本次续跑段时长。

## workflow_rerun 的语义与边界
`workflow_rerun` 阻塞至终态后返回(形态同 workflow_run):
- 续跑成功:`{"instanceId":"wi_...","status":"done","durationMs":...,"nodes":[...]}`——从中断节点续跑后的完整节点进度。
- 再失败:`{"error":...,"nodeId":...,"runNo":...,"context":[...],"hint":"可用 workflow_rerun 从中断节点续跑..."}`——可诊断后再次调用(幂等链),或换 `nodeId` 重开其它节点。
- 语义要点:仅 `failed` 实例可重开;已完成节点(done/skipped)不重跑,只重跑指定节点及其下游;runNo/runs/events 续号追加;命名 agent 复用同一会话(上下文从任务档案恢复,无需也不能重建);`input` 替换目标节点输入并持久化到实例快照(AI 节点支持 `{{var}}` 模板;**命令节点的输入=command 本体,传 input 会被拒绝报错**——改命令请用 `workflow_update` 修改定义后重跑);**边数据传递的运行时变量从 events 重放恢复**(done 节点不重跑、其 assigns 不会再触发——不重放则下游渲染读空),重开节点的 `{{var}}` 渲染照常可用。
- 边界:实例关联的原任务已结束/删除(或当前任务不是原任务)时报错——会话档案在原任务目录,只能重新 `workflow_run` 全新运行;实例非 failed(含运行中/挂起)报错。
- 失败修复优先 `workflow_rerun`(从中断节点续跑,已完成节点不重跑);只有要换变量/从头执行时才重新 `workflow_run`。目标节点重开视为一次决策级重试(不受 maxRuns 次数限制,但次数会累计入 runCount,额度记账见 `docs/join-and-maxruns.md`)。
