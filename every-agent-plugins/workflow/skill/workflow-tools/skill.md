---
name: 工作流编排
description: 当用户任务与工作流相关时使用本技能。
tools: [workflow_create, workflow_get, workflow_update, workflow_delete, workflow_list, workflow_meta_update, workflow_node_add, workflow_node_get, workflow_node_update, workflow_node_delete, workflow_edge_add, workflow_edge_update, workflow_edge_delete, workflow_run, workflow_rerun, workflow_instance_status, workflow_instance_log, workflow_instance_events, workflow_instance_cancel]
---

# 工作流编排

工作流 = 可复用的多步骤执行图：开始节点先行，命令节点经系统 shell 执行（Windows 默认=PowerShell〔pwsh 优先/内置 5.1 回退，宿主极端无 PowerShell 才回退 `cmd.exe /c`〕、Unix=`/bin/sh -c`，详见「命令节点执行环境」），AI 节点由命名 agent（持续会话线）执行，**询问用户（askUser）节点挂起等待用户作答**（见「询问用户节点」专节）；边条件决定路由（支持循环，maxRuns 兜限；多入边节点可选 `joinMode:"all"` 汇合屏障，见「汇合与多入边语义」）；**节点可按 `enabled:false` 禁用**（运行时跳过不执行、沿唯一贯通出边继续下游，见「节点启用/禁用」专节）；**边也可按 `enabled:false` 禁用**（运行时不激活——禁用节点收敛贯通路径用，见同专节）；运行变量在 command/input 里以 `{{varName}}` 注入；**边数据传递**（`assigns`/边 `input` 模板）在边激活时写运行时变量——校验-回指重试等场景把节点输出/路径指令传给下游（见「边数据传递」专节）。
本技能的十九个工具不随请求下发工具定义：经桥接工具 `run_tool` 调用（`tool`=工具名、`arguments`=按本文档给出的参数对象），参数形状以本文档为准。

## 适用条件
- 用户要建立可复用、可多次运行的多步骤流程（生成/构建/检查流水线等）。
- 需要 AI 分支路由、循环重试、多 agent 协作编排时。
- 管理已有工作流定义（查看/改/删/列出）时。
- 在当前任务内运行工作流并跟进其过程/结果/故障时。

## 工具参考
以下十九个工具按本文档的名称与参数调用：桥接形态 `run_tool(tool="<工具名>", arguments={...})`（推荐，兼容性最好），也可按工具名直接调用（兜底）。`definition`/`variables`/`node`/`edge`/`patch` 等大参数是 JSON **文本**（整体作为一个字符串参数传入，内部引号转义），不是逐字段传参。

- `workflow_create`：创建定义，返回 `{id}`；校验失败返回 `{error, details[逐项原因]}`。
  - `definition`（String，必填）：完整工作流定义 JSON 文本（结构见下文「definition JSON 结构」）。
  - 示例：`run_tool(tool="workflow_create", arguments={"definition": "{\"name\":\"代码评审\",\"nodes\":[...],\"edges\":[...]}"})`
- `workflow_get`：按 definitionId 读取完整定义 JSON。
  - `definitionId`（String，必填）：定义 id（`wf_` 前缀，来自 workflow_create 返回或 workflow_list）。
  - 示例：`run_tool(tool="workflow_get", arguments={"definitionId": "wf_xxx"})`
- `workflow_update`：全量替换更新（非增量合并，漏传的字段会被覆盖删除，须传完整定义）。`definition`（内联 JSON 文本）与 `definitionFile`（工作区相对路径的 UTF-8 JSON 文件）**二选一**，文件路径限当前任务工作区内（`..` 越界/符号链接逃逸一律拒绝），内容同样过全量校验，失败不落盘。
  - `definitionId`（String，必填）：要更新的定义 id（`wf_` 前缀）。
  - `definition`（String，二选一）：更新后的完整定义 JSON 文本（其 id 以参数 definitionId 为准）。
  - `definitionFile`（String，二选一）：完整定义 JSON 文件的工作区相对路径（UTF-8；越界/不存在/不可读均报错）。
  - 示例：`run_tool(tool="workflow_update", arguments={"definitionId": "wf_xxx", "definition": "<完整定义 JSON 文本>"})` 或 `run_tool(tool="workflow_update", arguments={"definitionId": "wf_xxx", "definitionFile": "flows/release.json"})`
- `workflow_delete`：删除定义（历史运行实例保留，实例持定义快照不受影响）。
  - `definitionId`（String，必填）：要删除的定义 id（`wf_` 前缀）。
  - 示例：`run_tool(tool="workflow_delete", arguments={"definitionId": "wf_xxx"})`
- `workflow_list`：定义摘要列表，按更新时间倒序。
  - `workspace`（String，可选）：工作区根绝对路径，只列该工作区；缺省 = 当前任务工作区。
  - 示例：`run_tool(tool="workflow_list", arguments={})`
- `workflow_meta_update`：**增量更新定义顶层元信息**（不动 nodes/edges 图结构）。patch 可含 `name`/`description`/`variables`/`agentConfigId`/`onError`（fail/supervisor/askUser）/`supervisor` 任意子集，合并语义：给出字段覆盖、未提及保留、显式 `null` 清空；`variables` 数组整体替换不做逐项合并；patch 携带 `nodes`/`edges` 键直接报错（图结构走 `workflow_node_*`/`workflow_edge_*`）；`id`/`schemaVersion`/`workspaceId`/`createdAt`/`updatedAt` 平台维护，出现即忽略。meta 变更连带全量校验（变量改名/删除影响 `{{var}}` 引用可达性等），失败返回 `{error, details[逐项原因]}` 不落盘。返回 `{id, meta:{name,description,variables,agentConfigId,onError,supervisor}, warnings?}`。
  - `definitionId`（String，必填）；`patch`（String，必填）：元信息 patch JSON 文本。
  - 示例：`run_tool(tool="workflow_meta_update", arguments={"definitionId": "wf_xxx", "patch": "{\"name\":\"发布流水线\",\"variables\":[{\"name\":\"env\",\"label\":\"环境\"}],\"onError\":\"askUser\"}"})`
- `workflow_node_add`：**增量添加一个节点**（节点/边维度渐进编辑，不做全量图校验——允许先建节点后连线的中间态；详见下文「节点/边维度增量编辑」）。
  - `definitionId`（String，必填）：定义 id（`wf_` 前缀）。
  - `node`（String，必填）：单节点 JSON 文本（结构同完整定义的 `nodes` 元素；`id` 可省略，自动分配 `wn_` 前缀；`type` 必填 ∈ start/command/ai/askUser）。
  - 返回 `{id, warnings?}`；局部校验失败返回 `{error, details}`。
  - 示例：`run_tool(tool="workflow_node_add", arguments={"definitionId": "wf_xxx", "node": "{\"type\":\"command\",\"name\":\"编译\",\"command\":\"mvn -q compile\"}"})`
- `workflow_node_get`：读取单个节点（含入边/出边摘要，便于连线决策；禁用边带 `enabled:false` 标记）。
  - `definitionId`（String，必填）；`nodeId`（String，必填）。
  - 返回 `{node, incomingEdges:[{id,from,condition?,enabled?}], outgoingEdges:[{id,to,condition?,enabled?}]}`。
  - 示例：`run_tool(tool="workflow_node_get", arguments={"definitionId": "wf_xxx", "nodeId": "n3"})`
- `workflow_node_update`：**增量更新一个节点**（合并语义：patch 给出的字段覆盖旧值，未提及保留，显式 `null` 清空；patch 里的 `id` 字段被忽略，以 nodeId 参数为准；`type` 可改；`enabled` 可置 `false` 禁用节点 / `null` 或 `true` 恢复启用——禁用动作带增量校验，见「节点启用/禁用」专节）。
  - `definitionId`（String，必填）；`nodeId`（String，必填）；`patch`（String，必填）：节点 patch JSON 文本。
  - 返回 `{id, node(更新后完整节点), warnings?}`；禁用校验失败返回 `{error:"节点禁用校验失败", details[逐项冲突]}` 不落盘。
  - 示例：`run_tool(tool="workflow_node_update", arguments={"definitionId": "wf_xxx", "nodeId": "n3", "patch": "{\"systemPrompt\":\"你是资深小说作者\",\"maxRuns\":4}"})`；禁用节点：`{"patch": "{\"enabled\": false}"}`。
- `workflow_node_delete`：删除一个节点，**级联删除**引用它的全部入边/出边（返回 `removedEdges`）。
  - `definitionId`（String，必填）；`nodeId`（String，必填）。
  - 返回 `{ok, removedEdges:[边 id...], warnings?}`。
  - 示例：`run_tool(tool="workflow_node_delete", arguments={"definitionId": "wf_xxx", "nodeId": "n4"})`
- `workflow_edge_add`：**增量添加一条边**（连线；from/to 可指向尚不存在的节点，悬空以 warnings 提示）。
  - `definitionId`（String，必填）。
  - `edge`（String，必填）：单边 JSON 文本（`{id?, from, to, condition?, assigns?, input?, enabled?}`；id 可省略自动分配 `we_` 前缀；condition 缺省 always；`enabled:false` 禁用该边——运行时不激活，典型用于给禁用节点收敛贯通路径）。
  - 返回 `{id, warnings?}`；局部校验失败返回 `{error, details}`。
  - 示例：`run_tool(tool="workflow_edge_add", arguments={"definitionId": "wf_xxx", "edge": "{\"from\":\"n2\",\"to\":\"n3\",\"condition\":{\"type\":\"onSuccess\"}}"})`
- `workflow_edge_update`：**增量更新一条边**（合并语义同 node_update；`condition` 对象整体替换，显式 `null` 清空即恒激活 always；`enabled` 置 `false` 禁用该边 / `null` 或 `true` 恢复启用——禁用的边运行时不激活、其 assigns/input 变量不再写入，warnings 会提示禁用节点的贯通出边超限；from/to 可改、可指向尚未存在的节点）。
  - `definitionId`（String，必填）；`edgeId`（String，必填）；`patch`（String，必填）。
  - 返回 `{id, edge(更新后完整边), warnings?}`。
  - 示例：`run_tool(tool="workflow_edge_update", arguments={"definitionId": "wf_xxx", "edgeId": "e5", "patch": "{\"condition\":{\"type\":\"outputEquals\",\"text\":\"继续\"}}"})`；禁用边：`{"patch": "{\"enabled\": false}"}`。
- `workflow_edge_delete`：删除一条边（按 edgeId；不动节点）。
  - `definitionId`（String，必填）；`edgeId`（String，必填）。
  - 返回 `{ok, warnings?}`。
  - 示例：`run_tool(tool="workflow_edge_delete", arguments={"definitionId": "wf_xxx", "edgeId": "e6"})`
- `workflow_run`：**在当前任务内运行工作流，阻塞至终态**；成功返回结构化摘要，失败返回 `{error,nodeId,runNo,context,hint}`（详见下文「workflow_run 的返回与字段语义」）。
  - `definitionId`（String，必填）：定义 id（`wf_` 前缀）。
  - `variables`（String，可选）：运行变量 JSON 文本 `{k:v}`（值须标量；必填变量缺失会在运行前报错）。
  - `workspace`（String，可选）：工作区根绝对路径；缺省 = 当前任务工作区。
  - 示例：`run_tool(tool="workflow_run", arguments={"definitionId": "wf_xxx", "variables": "{\"novelName\":\"玄幻三国\"}"})`
- `workflow_rerun`：**从失败实例的中断节点续跑**（阻塞至终态，语义同 run）；已完成节点不重跑，runNo 延续（详见下文「workflow_rerun 的语义与边界」）。
  - `instanceId`（String，必填）：失败实例 id（`wi_` 前缀，来自 workflow_run 失败返回）。
  - `nodeId`（String，可选）：重开节点 id；缺省 = 失败节点，可指定任意节点从头重开该分支。
  - `input`（String，可选）：替换该节点输入的文本（retryWithInput 语义；AI 节点支持 `{{var}}` 模板；命令节点的输入=command 本体，传 input 会被拒绝报错）。
  - 示例：`run_tool(tool="workflow_rerun", arguments={"instanceId": "wi_xxx"})`
- `workflow_instance_status`：实例状态摘要（status/nodeStates/error/pendingDecision/变量/耗时；不含定义快照）。
  - `instanceId`（String，必填）：实例 id（`wi_` 前缀，来自 workflow_run 返回）。
  - 示例：`run_tool(tool="workflow_instance_status", arguments={"instanceId": "wi_xxx"})`
- `workflow_instance_log`：实例节点运行日志（runs 投影，按 runNo 升序取末尾 `tail` 条、缺省 10；**可选 `nodeId` 只看该节点**；stdout/stderr/text 各截断 4000 字符；每条含 `runNo` 实例级全局序号与 `attemptIndex` 该节点第几次尝试，从 1 起）。
  - `instanceId`（String，必填）：实例 id（`wi_` 前缀）。
  - `nodeId`（String，可选）：只看该节点。
  - `tail`（Integer，可选）：返回末尾条数，缺省 10。
  - 示例：`run_tool(tool="workflow_instance_log", arguments={"instanceId": "wi_xxx", "tail": 20})`
- `workflow_instance_events`：实例事件流直通 `{events:[{seq(字符串),ts,event,payload}],nextSeq}`（`seq` 是雪花 ID 一律按字符串处理，续读传上次 `nextSeq`）。
  - `instanceId`（String，必填）：实例 id（`wi_` 前缀）。
  - `afterSeq`（Long，可选）：起始 seq 游标，默认 0 从头；续调用传上次 `nextSeq`。
  - `limit`（Integer，可选）：条数上限，缺省 50，上限 200。
  - 示例：`run_tool(tool="workflow_instance_events", arguments={"instanceId": "wi_xxx"})`
- `workflow_instance_cancel`：取消运行中的实例（已终态报错）。
  - `instanceId`（String，必填）：实例 id（`wi_` 前缀）。
  - 示例：`run_tool(tool="workflow_instance_cancel", arguments={"instanceId": "wi_xxx"})`

### definition JSON 结构
```json
{
  "name": "小说生成", "description": "可选说明",
  "variables": [{"name": "novelName", "label": "小说名", "required": true, "defaultValue": null, "description": "可选"}],
  "agentConfigId": "可选(主 agent 配置:AI 节点未配置 modelConfigId 时的统一回退,null=系统默认模型)",
  "onError": "fail | supervisor | askUser",
  "supervisor": {"modelConfigId": "可选", "systemPrompt": "可选(督导 agent)"},
  "nodes": [
    {"id": "n1", "type": "start",   "name": "开始", "x": 40,  "y": 200},
    {"id": "n2", "type": "command", "name": "初始化", "x": 240, "y": 120, "command": "python -c \"import pathlib; pathlib.Path('out/{{novelName}}').mkdir(parents=True, exist_ok=True)\"", "timeoutMs": 60000, "maxRuns": 2},
    {"id": "n3", "type": "ai",      "name": "生成大纲", "x": 440, "y": 120, "agent": "writer", "modelConfigId": null, "systemPrompt": "你是资深小说作者", "input": "请为《{{novelName}}》拟一份章节大纲", "maxRuns": 2},
    {"id": "n4", "type": "ai",      "name": "润色", "x": 640, "y": 40,  "agent": "writer", "input": "润色上一节点产出"},
    {"id": "n3b", "type": "ai",     "name": "评审视角分析", "x": 640, "y": 120, "agent": "critic", "inheritAgent": "writer", "input": "基于已有大纲与设定,只输出评审关注点清单(一次性任务,不回写 writer 线)"},
    {"id": "n5", "type": "askUser", "name": "确认大纲", "x": 640, "y": 220, "input": "《{{novelName}}》大纲已生成,是否按此继续?", "options": ["继续", "换个方向"], "answerVar": "userChoice", "timeoutMs": 1800000},
    {"id": "n6", "type": "command", "name": "汇总", "x": 840, "y": 120,  "command": "python scripts/merge.py \"out/{{novelName}}\"", "joinMode": "all", "maxRuns": 3}
  ],
  "edges": [
    {"id": "e1", "from": "n1", "to": "n2"},
    {"id": "e2", "from": "n2", "to": "n3", "condition": {"type": "onSuccess"}},
    {"id": "e3", "from": "n3", "to": "n4"},
    {"id": "e4", "from": "n3", "to": "n5"},
    {"id": "e5", "from": "n5", "to": "n6", "condition": {"type": "outputEquals", "text": "继续"}},
    {"id": "e6", "from": "n5", "to": "n3", "condition": {"type": "outputEquals", "text": "换个方向"}}
  ]
}
```
示例要点：
- n2 的目录创建写的是**两侧兼容**的 python pathlib 一行——`mkdir -p out/{{novelName}}` 是 POSIX 专有写法（PowerShell 的 `mkdir` 是 `New-Item` 别名，`-p` 只是碰巧缩写命中 `-Path` 才能跑，别依赖）；跨平台范式见「Windows 可移植命令范式」。
- n6 演示**多入边汇合**：入边 e4（润色分支）+e5（询问通过分支），`"joinMode": "all"` = 两条入边各激活一次才触发**一次**执行（maxRuns 按「触发执行次数」计=3 次额度，不用按入边数手算）；缺省不写 joinMode 时每条激活入边到达各触发一次执行。
- n5 演示**询问用户节点**：运行到该节点实例挂起并向用户直接弹窗（工作流实例页横幅亦可作答）；回答=节点输出（e5/e6 用 outputEquals 按回答路由——「换个方向」回指 n3 重新生成，n3/n5 记得给足 maxRuns），answerVar 把回答写入 `{{userChoice}}` 供下游消费；详见「询问用户节点」专节。
- 节点 x/y 只是画布坐标，可省略/置 0（不影响运行）；用户可在编辑器工具栏点「自动布局」一键分层重排并写回全部节点坐标。

硬约束（校验失败返回逐项 `details`）：start 节点有且仅有一个（且**不可禁用**）；边引用的节点必须存在；maxRuns∈[1,10]；节点 `joinMode` ∈ {null, "", "none", "all"}（缺省 none；未知取值报错——语义见「汇合与多入边语义」；start/单入边节点带 all 等价缺省，宽松不报错）；`{{var}}` 只能出现在 command/input/**边 input 模板**且必须已声明（用户变量 variables ∪ 边写入变量 assigns/input ∪ askUser 的 answerVar——**禁用边（`enabled:false`）的写入变量不算已声明**：启用节点/启用边模板引用它按「未声明」拒；**禁用即摘除的引用豁免**：禁用节点的 command/input 与禁用边的 input 模板运行时不渲染，不做引用检查——否则禁用回指边模板自引用自身 assigns 变量会被误报「未声明」卡死保存；引用边写入变量另加可达性检查：写入边源节点须在引用方上游闭包内，否则报「写入边不在引用方上游」，禁用边同样不参与闭包连通），**花括号必须配对**（`{{topic}` 缺右花括号会被创建期拒绝，不会按字面量静默输出）；AI 节点的 `agent` **必填**（不再支持匿名一次性会话）且不可用保留名 meta/events/runs/agents/supervisor；**引用节点不允许携带 systemPrompt**——定义节点=该 agent 名上游拓扑序最早持有者（见「会话线（agent）规则」），引用节点带非空白 systemPrompt 会被 create/update 直接拒绝（错误信息带定义节点定位）；`inheritAgent`（可选）= 会话分叉来源，须为**图上游**已有会话线名、不得与自身 `agent` 名同名、**继承节点禁配 `systemPrompt`**（强制随源线根）、继承链不得成环（见「会话线（agent）规则」fork 条）；askUser 节点 `input`（问题模板）非空、`options` ≥1 且无空白项、`answerVar` 可选但不得与用户变量/边写入变量同名、不得多个询问节点共写；**禁用节点（`enabled:false`）的启用出边必须至多一条**（跳过贯通只走一条边，多条时逐项提示先用 workflow_edge_update 置 `enabled:false` 或删除多余出边；存量禁用节点带多条启用出边的旧定义须先按提示收敛出边才能保存——该约束同时防运行时禁用环 skip 贯通互激）；**禁用节点的输出变量不得被未禁用下游节点引用**（逐项提示先禁用下游节点，见「节点启用/禁用」专节）；outputMatches 的 pattern 必须是可编译正则；循环允许（靠 maxRuns 兜底：额度耗尽=节点失败→无人接住→实例 failed，`workflow_run` 返回 error 形态）。condition.type 取值：always（缺省）/onSuccess/onError/exitCode（带 `value`）/outputContains/outputNotContains（带 `text`）/outputEquals（带 `text`，输出与文本各自 trim 后精确相等——命令尾随换行不影响，适合 `PASS`/`FAIL` 这类标记行整行判定）/outputMatches（带 `pattern`）。边数据传递约束见「边数据传递」专节。
以上是**全量校验**口径——只在 `workflow_create`/`workflow_update`/`workflow_run` 三处强制；节点/边维度增量编辑（`workflow_node_*`/`workflow_edge_*`）只做单节点/单边局部校验，图级中间态合法（见下节）。

### 节点/边维度增量编辑（渐进构建）
对已有定义做**单节点/单边粒度**的增删改查（`workflow_node_add/get/update/delete` + `workflow_edge_add/update/delete`），**不做全量图校验**——编辑过程中允许中间态：可先建节点后连线、边可指向尚未补上的节点、允许暂缺 start。适用场景：修改已有大定义（不必传完整定义 JSON）、逐步搭建复杂图、按运行反馈调整单个节点/边。

- **局部校验（硬错，返回 `{error, details}`）**：只查「无论何时都错」的单体规则——节点 id 唯一/type 合法/maxRuns∈[1,10]/timeoutMs>0/joinMode 白名单/askUser 选项无空白项/answerVar 与 agent 名安全；边 id 唯一/from 非空/to 非空/condition 类型与参数合法/正则可编译/assigns 与边 input 结构合法。
- **warnings（非阻断，随成功返回回带）**：每次操作后返回**当前全图**的图级问题清单（缺 start、悬空边、禁用节点的贯通出边超限、禁用节点的输出变量下游引用冲突）与被操作节点的内容缺失（command/agent/问题模板/候选选项未填齐）。`warnings` 键缺省 = 当前图无可报问题。修完最后一刀后若 warnings 已空，通常即可直接运行。
- **合并语义（node_update/edge_update）**：patch JSON 只给要改的字段，未提及保留；显式传 `null` 清空该字段（condition 清空 = 恒激活 always）；patch 里的 `id` 字段被忽略（定位以 nodeId/edgeId 参数为准）。
- **自动 id**：node/edge 的 id 均可省略（自动分配 `wn_`/`we_` 前缀短 id），返回体带分配结果；显式给 id 则须不与现有重复（重复报错，不覆盖——要改用 update）。
- **节点删除级联**：`workflow_node_delete` 连带删除引用该节点的全部入边/出边并在 `removedEdges` 里回带；`workflow_edge_delete` 只删边不动节点。
- **运行期兜底**：中间态定义可以一直放着，但 `workflow_run` 运行前会做**全量校验**——中间态未修复会返回 `{error:"定义校验失败…", details:[逐项原因]}`，按 details 用增量编辑工具修完再跑即可。全量通过后定义与 `workflow_create` 创建的完全同质。
- 推荐节奏：`workflow_get` 取全图 → `workflow_node_add` 逐个加节点（warnings 清零缺 start 之外的项）→ `workflow_edge_add` 连线（warnings 清零悬空边）→ `workflow_node_update` 补内容 → `workflow_run`。

### 命令节点执行环境
命令节点由 worker 的 nativeExec 直接 spawn 系统 shell 进程执行（与 git/term 同一通道，不经 PermissionGate、不走本会话的命令工具）：
- **Windows：默认经 PowerShell 执行**（worker 共享管线：临时 .ps1〔UTF-8 BOM〕+ PATH 探测 pwsh〔PowerShell 7+〕优先、缺失回退内置 powershell.exe〔5.1〕；宿主极端无 PowerShell 才回退 `cmd.exe /c`）——按 **PowerShell 方言**写命令：`python`（无 `python3` 别名）；单引号=字面量、双引号=可插值（`$x` 会展开，要字面量 `$` 用单引号或 `` `$ ``）；`exit 3` 直接成为节点退出码；`&&`/`||` 仅 pwsh 7 支持（回退 5.1 会报语法错，跨机器复用别依赖，改 `;` 顺序或拆节点）。跨平台写法见下文「Windows 可移植命令范式」。
- **Linux/macOS：`/bin/sh -c <command>`** —— POSIX sh 语法；`sh` **不是 bash**，`[[ ]]`、数组、`<<<` 等 bash 专有语法不可用。
- cwd 固定为该工作流归属的工作区根；缺省超时 120 秒，节点 `timeoutMs`（毫秒）可覆盖；**超时/中止/取消会级联终止整个进程树**（含 shell 派生的孙进程），实例终态后命令不再有副作用。实例终态（失败/取消）收口时仍在飞的节点会被中断并落终态 `cancelled`（发 `node.interrupted` 关闭事件；不写 runs 记录——但该次在飞尝试**开跑即已计入 runCount**，执行即消耗、中断不返还，见「maxRuns 记账清单」）。
- stdout 与 stderr 全量留档到实例 runs；出边条件求值用的 output = stdout+stderr 拼接，exitCode = 进程退出码。
- **非零退出码 = 节点失败**（节点状态 `failed` + `node.error` 事件，不再按成功口径静默收束）：**首败即分流，不做自动重试**（`node.retry` 事件已删除——确定性失败重跑到耗尽没有意义，且 maxRuns 是节点**终身执行额度**而非失败重试预算：回指循环的每一轮都消耗额度，把额度烧在必然再败的重试上会让探针形同虚设）。分流两段：①有满足条件的出边（**所有条件类型都算接住**：onError/exitCode/always/outputContains/outputMatches 等按本次完成态 {exitCode, output} 求值）→ 分支接管（节点保持 failed，实例可收束 done，返回体带 failed 计数告警）；②无人接住 → 定义级 `onError` 策略（fail=实例失败 / askUser=挂起）。**注意**：失败被条件出边接住时优先分支，fail-fast 仅在无人接住时生效。要重试请**显式建模**：onError/exitCode 出边回指上游、或 askUser 挂起后的 retry 决策（决策即授权，绕 maxRuns 上限）。
- `{{var}}` 替换发生在命令交给 shell **之前**，变量值原样替换、不做 shell 转义——值里含空格/引号等特殊字符时需在 command 里自行加引号（Windows 侧用双引号包裹：`python do.py "{{变量}}"`）；**注入面提示**：把用户输入/上游 agent 产出直接接到 command 的用法构成命令注入（值里的 `&`、`|`、`>`、`%` 会改写命令语义），外部值应经 AI 节点消化后再落命令，或由调用方自行转义。
- **Windows 编码注意**：PowerShell 管线下 stdout/stderr 由 worker 共享管线经**文件承载按 UTF-8 解码**——命令产出的中文输出在留档/出边条件匹配里都是正常 UTF-8（旧「cmd 重定向 GBK 毁中文」的坑不再适用；仅当宿主极端无 PowerShell 回退 `cmd.exe /c` 时才需要担心 GBK）。但命令**自己重定向写盘的文件**编码由命令语法决定（PowerShell 5.1 的 `>`/`Out-File` 缺省 UTF-16、pwsh 7 缺省 UTF-8 无 BOM）——产物要给下游脚本按 UTF-8 读时显式 `Out-File -Encoding utf8`（或 `| Set-Content -Encoding UTF8`），或统一交给 AI 节点落盘。

### Windows 可移植命令范式（PowerShell × POSIX 两侧成对）
命令节点在 Windows 走 PowerShell 方言、Unix 走 POSIX sh。要在**同一份定义**里跨平台复用，按成对范式写（或干脆按平台拆成两个节点、用边条件/变量路由）：

| 场景 | Windows（PowerShell） | Unix（POSIX sh） |
| --- | --- | --- |
| 建目录（含父级） | `python -c "import pathlib; pathlib.Path('out/{{name}}').mkdir(parents=True, exist_ok=True)"` | `mkdir -p out/{{name}}` |
| 传含中文/空格的变量 | `python do.py "{{name}}"` | `python3 do.py "{{name}}"` |
| 条件判定 | `if (Test-Path out) { python ... }` | `if [ -d out ]; then python3 ...; fi` |
| 文本替换 | 写成 python 脚本（见下） | `sed -i 's/a/b/' file` |

要点：
- **python 而非 python3**：Windows 的官方安装只提供 `python`（`python3` 不存在）；Unix 发行版常见 `python3`。两侧都跑的调用要么把逻辑写成脚本、由目标机器各自的命令节点用各自的解释器名调用，要么约定运行环境统一。
- **引号语义**：给命令传含中文/空格的模板变量一律**双引号包裹**（`python do.py "{{变量}}"`——`{{var}}` 替换在 shell 之前原样落位，双引号防分词）。两侧双引号都允许插值（PowerShell 里 `$x`、sh 里 `$x` 都会展开）——变量值可能含 `$` 时，PowerShell 侧用 `` `$ `` 转义或反引号包裹，sh 侧用 `\$`。
- **sed/grep -P/awk/find -print0 等 POSIX 手法在 PowerShell 下不可用**（PowerShell 等价物 `Select-String`/`Get-ChildItem` 语法也不互通）——**复杂逻辑别塞一行命令，写成 python 脚本文件放工作区**（如 `python scripts/merge.py 参数`），脚本内用标准库天然跨平台，命令节点只做薄调用。
- `exit N` 两侧都直接成为节点退出码（PowerShell 方言里 `exit 3` 即退出码 3）。

### 校验/探针类节点推荐写法
「检查类」节点（测试/质检/条件路由探针——判断产物是否达标、决定走重试环还是出口）推荐**恒退 0 + stdout 输出路由标记**，而不是 exit 非零：

- **写法**：命令正常结束（退出码 0），把结论写成 stdout 标记行——如 `PASS` / `FAIL: 缺章节` / `ROUTE=RETRY`（中文标记实测可用，output 求值口径=stdout+stderr）；下游出边用 `outputContains` 条件路由：`{"type": "outputContains", "text": "ROUTE=RETRY"}` 回指重试环，另一条 `outputNotContains`/`outputContains "PASS"` 走出口。
- **为什么不用 exit 1 表达探针结论**：非零退出码=节点失败（node.error 事件 + 节点 failed 状态）——错误通道与正常控制流耦合在一起：失败节点会进终态 failed 告警（实例收束 done 也要带 warning），「节点失败」与「探针结论=不通过」两种语义混在一处，诊断时要额外分辨。且 maxRuns 是终身额度——探针进重试环后每一轮触发都消耗额度，把「结论路由」伪装成失败会让预算语义更难算。
- **现状**：首败即分流后，exit 非零 + onError/exitCode 出边**也可用**（分支接管、实例收束 done 带 warning）；但输出标记法路由更直观、节点状态干净（探针结论不污染 failed/done 词表），优先采用。
- 探针配合回指循环做重试：把循环内节点的 maxRuns 设为期望轮数（每轮触发执行消耗 1 次）；额度耗尽=节点失败→无人接住→实例 failed（`workflow_run` 返回 error 形态，兜底语义见「maxRuns 记账清单」）。

### 边数据传递（assigns / 边 input）——校验-回指重试的报告回传
边除路由外可**写运行时变量**（激活时、调度下游之前，先赋值后渲染）：`"assigns": [{"var": "bReport", "from": "output"}]` 把**源节点输出**（命令=stdout+stderr、AI=最终回复全文；截断 8KB，全文在 runs 留档）写入具名变量；`"input": {"var": "可选变量名(缺省 input)", "template": "模板"}` 把**模板渲染结果**（可引用用户变量与本批已写变量）写入变量。下游节点（命令与 AI 同机制）在 command/input 里以 `{{var}}` 消费——变量是唯一数据通道。

**旗舰场景：校验不通过回指重试**（执行 A → 校验 B → 不过则带报告回 A）：

```json
{"id": "a", "type": "ai", "agent": "worker", "maxRuns": 4, "input": "{{input}}"},
{"id": "b", "type": "ai", "agent": "reviewer", "maxRuns": 4, "input": "{{input}}",
 "systemPrompt": "你是验收员,首行输出 PASS 或 FAIL,随后逐条列出问题"},
{"id": "c", "type": "ai", "agent": "finisher", "input": "最终产物:\n{{aResult}}\n结论:\n{{bReport}}"},
"edges": [
 {"id": "e0", "from": "start", "to": "a", "input": {"template": "任务:\n{{task}}\n请产出完整产物"}},
 {"id": "e1", "from": "a", "to": "b", "assigns": [{"var": "aResult"}],
  "input": {"template": "产物:\n{{aResult}}\n请校验"}},
 {"id": "e2", "from": "b", "to": "a", "condition": {"type": "outputNotContains", "text": "PASS"},
  "assigns": [{"var": "bReport"}], "input": {"template": "上一轮校验报告:\n{{bReport}}\n请逐条修复"}},
 {"id": "e3", "from": "b", "to": "c", "condition": {"type": "outputContains", "text": "PASS"},
  "assigns": [{"var": "bReport"}]}
]
```

- **路径即指令**：a 的 input 是固定模板 `{{input}}`；首轮经 e0（任务指令）、修复轮经 e2（报告+修复指令）——不同入边携带不同模板，**无需哨兵默认值**。
- **跨跳传值**：c 距 a 两跳，经 `{{aResult}}` 拿到最终产物——具名变量是实例级载体，任意距离可引用。
- **命令节点同样可用**：B 改成跑测试的命令节点（条件换 `onError`/`exitCode`），`assigns` 的 `from:"output"`=stdout+stderr；A 是命令节点时写 `"command": "python fix.py --report \"{{input}}\""` 消费边输入。
- **maxRuns 预算**：环上每轮 A、B **各消耗一份**额度——B 的 maxRuns 不得小于 A 的（否则校验先耗尽）。
- 校验约束：边写入变量（assigns var ∪ 边 input 变量）不得与用户输入变量同名；**assigns 变量禁跨源**（不同源节点写同名变量被拒——并行竞写无静态时序）；边 input 变量允许跨源（e0/e1/e2 共写缺省 `input` 合法——写入与目标触发耦合，后写覆盖）；引用不可达（写入边不在引用方上游）会被拒。
- 可观测：`node.output`/`node.skipped` 事件 payload 携带 `vars`（本次写入快照，rerun 重放依据）；跳过决策（skip）时边 input 模板照常写入、assigns 无输出可写跳过。
- **注入面提醒**：`{{input}}`/`{{bReport}}` 常装载 AI 产出文本，接进 command 时值原样落位（`&`/`|`/`>` 会改写命令语义）——外部文本进命令要引号包裹并警惕注入（同「命令节点执行环境」注入提示）。

### 询问用户节点（askUser）——实例挂起等用户作答
`{"type":"askUser","input":"问题模板(支持 {{var}})","options":["选项A","选项B"],"answerVar":"可选答案变量名","timeoutMs":可选等待预算毫秒}`

- **语义**（参考 ask_user 工具的问答形态）：运行到该节点实例转 `waiting-user` 挂起，工作流**直接向用户发起弹窗**（与 ask_user 工具同通道，问题＋候选选项按钮＋「其他」自由输入直接呈现在任务页），**主 agent 无需转述、无需介入**，作答后工作流自动续跑；**工作流实例页**的琥珀横幅是并行作答通道（多询问节点并行时按到达序串行呈现）。作答后实例回 running、节点 done：**exitCode 恒 0、输出=回答文本**——出边用 `outputEquals`/`outputContains` 按回答路由（分支/回指重写），`answerVar` 把回答写入运行时变量供下游 command/input `{{var}}` 消费（不配 answerVar 则回答仅经输出/出边传递）。
- **超时**：`timeoutMs` 到点仍无回答 = 节点失败（错误「等待用户回答超时」走定义级 onError 策略/错误分流）；**缺省无限等待**（可随时取消实例或作答）。需要人在环兜底的流程建议显式给 timeoutMs，并用 onError 出边/策略建模「无人应答」分支。
- **护栏复用**：maxRuns 是节点终身额度（回指重问每轮消耗 1 次）；取消实例=作答前挂起中断（节点 cancelled）；worker 重启=挂起实例标 failed（同任务语义，无断点续跑）；错误决策挂起（onError=askUser）与询问挂起共用单决策槽，串行呈现。
- **作答通道**：任务页弹窗（工作流直发，主通道）；工作流实例页横幅（并行通道）。`workflow.instance.decide` RPC 只面向前端实例页——**主 agent 没有代答通道**（run_tool 桥接池无此方法），也不要把问题复述一遍再问用户；错误决策挂起（onError=askUser，无 kind）不接受 answer，询问挂起不接受 retry/skip/fail/retryWithInput——kind 互斥（decide 校验）。

### 节点启用/禁用（enabled）
节点可选 `enabled` 布尔字段（缺省/null/true=启用，存量定义零影响）：`"enabled": false` 即禁用。边同样有 `enabled` 字段（缺省/null/true=启用）：`"enabled": false` 的边运行时**从图上摘除**。

- **运行语义**：禁用的节点**不执行**——调度到即置 `skipped`（`node.skipped` 事件留痕，message 说明「节点已禁用」，实例页状态「已跳过」）并**沿贯通出边继续下游**（与错误决策的 skip 同款：joinMode 等齐与 maxRuns 判定一并绕过；输出缺失 → 边 assigns 跳过写入、边 input 模板照常渲染——模板引用的缺失变量渲染为空串）。禁用节点的 runCount 不消耗。禁用的边不参与出边条件求值与激活、不计入 `joinMode:"all"` 等齐集合、其 assigns/边 input 变量不再写入（**启用**节点/边的模板引用它按「未声明」被拒——声明放行会变成运行时静默空串）；**禁用面的模板不做引用检查**（禁用节点的 command/input、禁用边的 input 模板运行时永不渲染——否则回指修复边模板自引用自身 assigns 变量会被误报「未声明」卡死保存；恢复启用后保存/运行重新全量校验，坏引用届时照常拦）。
- **贯通出边必须唯一（硬约束）**：禁用节点跳过时只沿**启用的出边**贯通下游——若启用的出边多于一条，会同时贯通多条分支（并行扇出到语义不明的下游组合）。因此**禁用节点的启用出边必须至多一条**：
  - `workflow_node_update` 置 `enabled:false` 时增量校验，返回 `{error:"节点禁用校验失败", details:[逐项提示]}` 不落盘——details 列出全部启用出边（`e2(→b1), e3(→b2)`），提示先用 `workflow_edge_update` 把多余出边置 `enabled:false`（或 `workflow_edge_delete` 删除）、仅留一条贯通边；
  - `workflow_create`/`workflow_update`/`workflow_run` 全量校验同样拒绝；节点/边维度增量编辑反向操作（给已禁用节点加第二条启用出边、恢复多余出边的启用）以 `warnings` 非阻断提示；
  - 启用出边为 **0 条**（出边全禁用/本就无出边）不拦——下游整体不可达是显式建模意图（分支停用），实例正常收束。
  - **操作顺序**：多出边节点先禁用多余边（`workflow_edge_update` 置 `enabled:false`）再禁用节点；先禁节点后加边会被 warnings 拦截提示。
- **禁用校验（先禁用下游）**：禁用后节点的**输出变量**随之缺失——输出变量 = **启用出边** `assigns` 变量 ∪ askUser 的 `answerVar` ∪ **启用出边** `input` 模板写入的派生变量（模板引用了前两者才级联计入）。若某变量被**未禁用**节点（command/input 模板或其入边的 input 模板）引用且该变量无其他未禁用写入源（派生的边 input 变量允许跨源——其余分支启用时仍会被有效写入，豁免），则**禁用动作被拒**：
  - `workflow_node_update` 置 `enabled:false` 时增量校验，返回 `{error:"节点禁用校验失败", details:[逐项提示先禁用下游节点 X]}` 不落盘；
  - `workflow_create`/`workflow_update`/`workflow_run` 全量校验同样拒绝；节点/边维度增量编辑（如给禁用节点补出边 assigns）以 `warnings` 非阻断提示。
  - **修复路径**：按 details 逐项先禁用下游节点（同款 `workflow_node_update` 置 `enabled:false`），或恢复启用本节点、或改用其他变量名。
- **限制**：start 节点不可禁用（流程起点唯一——保存与启动双重拦截）；`workflow_rerun` 指定禁用节点重开会报错（先启用）。
- **典型用途**：临时旁路某步骤调试下游（禁用生产节点、保留图结构、多条分支时选一条主路径贯通）；分阶段启用复杂流程；边级 `enabled:false` 停用单条分支（不用删边，恢复启用即回）。

### 会话线（agent）规则
- **定义节点** = 该 agent 名在**上游拓扑序最早的持有者**：沿边反向可达的 AI 节点里，拓扑序第一个用这个 agent 名的节点（判定与编辑器下拉候选、运行时 systemPrompt 解析同一实现；回指环上解析到自身=视为定义节点）。定义节点携带 `systemPrompt`（**允许为空**=这条会话线没有系统提示词）与可选 `modelConfigId`，即会话线的定义处。
- **引用节点** = 上游已有同名持有者的下游节点：复用同名 `agent` 即延续同一会话线（跨节点共享上下文）；**不允许携带 systemPrompt**——create/update 校验直接拒绝引用节点带非空白 systemPrompt 的定义（错误信息带定义节点定位），`modelConfigId` 可各自另配。
- **会话分叉（fork，`inheritAgent`）** = 新建线 + 继承上游另一条线的当前会话：节点配 `inheritAgent`（必为**图上游**已有的会话线名）+ 新 `agent` 名——**首次运行时把源线当前会话复制进本线档案**（fork-once），此后本线独立增长、互不回流。与「引用节点」的区别：引用=多节点**共用**一条线（互相看到对方增量）；fork=从源线**复制**一份起步上下文（源线后续增长不再同步，本线的一次性内容不污染源线）。典型用法：基础节点读文件/建上下文 → 多个下游节点各自 fork 它、各做各的一次性任务（既能复用基础上下文又不把一次性内容带进总上下文，且 fork 请求前缀与源线逐字一致可命中缓存）。**约束**（校验拒绝）：仅 AI 节点可配；不得与自身 `agent` 名同名（同名=引用上游线而非分叉）；**继承节点禁配 `systemPrompt`**（强制随源线根定义节点——system 在请求第 0 位，换 system 即前缀缓存全断；角色/任务指令写进 `input`）；模型同样随源线根。**护栏**：源线会话超 2000 条消息/约 32MB 字符时 fork 被拒（节点失败，错误引导拆分基础节点或改用 `{{节点输出}}` 变量传轻量结果）。源线没跑到（分支未激活）→ 空种子降级为全新会话，不报错。链式继承合法（c fork b、b fork a，c 到手=a+b 全史），继承链不得成环。
- **存量迁移口径**：磁盘加载与已存实例运行不受此校验影响（旧定义里引用节点带 systemPrompt 的仍按「节点自带值优先」运行）；但该定义想再 update/create 就必须先清空引用节点上的 systemPrompt，或把值挪到（或改）定义节点——校验只挡保存入口。
- 模型取值优先级：节点 `modelConfigId` → 定义级 `agentConfigId`（主 agent 配置）→ 系统默认模型；**继承线（inheritAgent 非空）恒随源线根定义节点**（节点自带 modelConfigId 不生效）。

### 汇合与多入边语义（joinMode）
节点有多条入边时的执行次数由节点级 `joinMode`（String 字段）决定：

- **缺省（null/""/"none"）——每条激活入边到达即执行一次**：执行次数=激活入边到达数。并行分支 A→X、B→X（缺省 joinMode）会触发 X 执行两次（A 到达一次、B 到达一次）。
- **"all"——汇合屏障**：等**全部入边各激活一次**才触发**一次**执行：到达记账按边去重（环内同一条边重复到达记一条）；触发后记账清零，回指循环每轮重新等齐。并行分支→汇总节点用它——**join 触发 1 次=消耗 1 次 maxRuns**（按触发执行次数计），不用再按入边数手算 maxRuns。
- 互斥条件出边（如 onSuccess/onError 各一条）只会激活一条入边：joinMode=all 的对端等不齐 → 走下条静默 skipped。
- **等不齐的终局——静默 skipped**：整图静默（无 running 节点 + 无挂起决策 + 无非 join 滞留激活）而 join 节点仍未等齐时，该节点置 `skipped` 终态（`node.skipped` 事件留痕），实例按其余分支收束 done。部分分支失败被 onError 边接走、条件不达、回指循环第二轮对端不再重跑——都会走到这里。
- 校验：joinMode ∈ {null, "", "none", "all"}；start 节点无入边、单入边节点带 all 均等价缺省（宽松不报错，也无需写）。

### maxRuns 记账清单
maxRuns 是节点**终身执行额度**（不是失败重试预算——失败已不自动重试，首败即分流）。runCount 在节点**开始执行时**计入（执行即消耗）：

- **消耗额度**：正常执行一次；回指循环每轮重跑；多入边节点被多条激活入边分别触发（缺省 joinMode 的「到达即执行」）；joinMode=all 的等齐触发；**被中断/实例终态收口打断的在飞尝试**（开跑即计数，中断不返还）。
- **不消耗**：skipped（决策跳过/汇合未等齐静默跳过/禁用节点运行时跳过——不产生执行）；额度耗尽后拒绝第 N+1 次调度（未开跑，不计）。
- **上限判定与终局**：调度时 `runCount+1 > maxRuns` 即拒绝并按节点失败处理（错误形如「节点「X」达到最大运行次数上限(maxRuns=N,已完成 N 次)」→ 有条件出边接管或错误策略）；额度耗尽=节点失败→无人接住→实例 failed，`workflow_run` 返回 error 形态。
- **rerun**：目标节点重开**绕过上限**（决策级授权），但 runCount 继续累计——重开运行期内的环回/再激活仍受 maxRuns 约束（防无限循环）；反复重开由调用方自律。
- **水位观测点**：`node.started` / `node.output` 事件 payload 携带 `runCount`（本次运行开始后已消耗额度，**含本次**）与 `maxRuns`（节点额度，缺省 1）——第几次/还剩几次经 `workflow_instance_events` 运行时可查；同一运行的 started 与 output 携带同值。`workflow_run` 返回与 `workflow_instance_status` 的 `nodes[].runCount` 同口径。

### workflow_run 的返回与字段语义
`workflow_run` 阻塞至终态后返回：
- 成功：`{"instanceId":"wi_...","status":"done","durationMs":1234,"nodes":[{"nodeId":"c","nodeName":"...","status":"done","runCount":1}]}`；若存在**真断链候选**节点——pending（入边激活过却没跑成）或 failed（失败被 onError 分支接住）——附带 `"warning":"... pending=N(id…), failed=M ..."` 与 `pendingNodes`/`failedNodes`（节点 id 数组）——不要忽略该告警，按节点 id 核对 nodes 与 `workflow_instance_log`。**分支未激活**（入边条件未命中/整条路径没走到，如失败兜底分支在成功路径上的落点）的节点引擎已置 `dormant`(未激活) 终态，**不进 warning**——done 且无 warning 即干净完成，无需人工核对。
- 节点失败（fail-fast，主 agent 即督导者）：`{"error":"节点「X」失败: ...","nodeId":"n2","runNo":3,"message":"...","context":[失败节点历史输出摘要],"hint":"可用 workflow_rerun 从中断节点续跑..."}`——先诊断 context，能修复再按 hint 续跑或全新运行，把结论告诉用户。命令节点非零退出码**首败且无人接住**时同样走此形态（message 形如「命令退出码非零: N」——失败不自动重试，见「命令节点执行环境」失败语义）。
- 挂起等用户（仅 onError=askUser 错误决策挂起，无 kind）：`{"status":"waiting-user","pendingDecision":{...}}`——把 question 呈现给用户，决策在工作流实例页横幅落地（retry/skip/fail/retryWithInput 四选一）；decide RPC 只面向前端实例页，主 agent 无代答通道，之后用 `workflow_instance_status` 跟进。**askUser 询问节点（kind="ask"）挂起时 `workflow_run` 不返回**：问题已由工作流直接弹窗给用户，工具阻塞至作答、实例续跑到终态才返回，主 agent 全程无需介入。
- 运行中实例在任务页实时可见（AI 节点=子 agent 会话条目，命令节点=wf.node 轨迹卡片），无需轮询。
- 节点状态词表（`nodeStates` 与 `nodes[].status` 同构）：`pending`（未运行）/`running`（在飞）/`done`/`skipped`（未执行过而被跳过：决策 skip、joinMode=all 汇合未等齐的静默跳过、或节点 `enabled:false` 禁用跳过）/`dormant`（**未激活**：本次运行所有入边均未激活过——条件不匹配或整条路径不可达，如失败兜底分支在成功路径的落点；不计入未收净告警，rerun 路径走到时正常执行）/`failed`（节点自身失败）/`cancelled`（实例终态收口中断的在飞运行——非节点自身失败，rerun 时按未完成重置可重跑）。终态实例的节点不会残留 `running`。
- 字段语义：`runNo` 是**实例级全局序号**（每节点运行递增、跨节点延续，不是节点内尝试次数；节点内尝试次数看 `workflow_instance_log` 的 `attemptIndex`）；`durationMs` 是实例累计墙钟（含 rerun 前的人工间隔），rerun 后的返回另有 `resumedDurationMs`=本次续跑段时长。

### workflow_rerun 的语义与边界
`workflow_rerun` 阻塞至终态后返回（形态同 workflow_run）：
- 续跑成功：`{"instanceId":"wi_...","status":"done","durationMs":...,"nodes":[...]}`——从中断节点续跑后的完整节点进度。
- 再失败：`{"error":...,"nodeId":...,"runNo":...,"context":[...],"hint":"可用 workflow_rerun 从中断节点续跑..."}`——可诊断后再次调用（幂等链），或换 `nodeId` 重开其它节点。
- 语义要点：仅 `failed` 实例可重开；已完成节点（done/skipped）不重跑，只重跑指定节点及其下游；runNo/runs/events 续号追加；命名 agent 复用同一会话（上下文从任务档案恢复，无需也不能重建）；`input` 替换目标节点输入并持久化到实例快照（AI 节点支持 `{{var}}` 模板；**命令节点的输入=command 本体，传 input 会被拒绝报错**——改命令请用 `workflow_update` 修改定义后重跑）；**边数据传递的运行时变量从 events 重放恢复**（done 节点不重跑、其 assigns 不会再触发——不重放则下游渲染读空），重开节点的 `{{var}}` 渲染照常可用。
- 边界：实例关联的原任务已结束/删除（或当前任务不是原任务）时报错——会话档案在原任务目录，只能重新 `workflow_run` 全新运行；实例非 failed（含运行中/挂起）报错。

## 边界与注意
- `definition` 参数是 **JSON 字符串**（整体作为一个参数传入，内部引号转义），不是逐字段传参；`node`/`edge`/`patch` 同理。
- update 是全量替换：必须传完整定义（含未改动的节点/边），漏传即删除（`definition` 内联 JSON 与 `definitionFile` 工作区文件二选一）。**单点修改优先走节点/边维度增量编辑**（`workflow_node_update`/`workflow_edge_update`，合并语义不用传全图）；**只改名字/描述/运行变量/模型配置/错误策略等顶层元信息走 `workflow_meta_update`**（不动图，不用传全图）。
- 创建/修改成功返回 `{"id":"wf_..."}`，记下 id 供后续 get/update/delete；校验失败按 `details` 逐项修正后重试。
- 定义与运行缺省归属当前任务的工作区；仅当用户明确要跨工作区时才传 `workspace`（工作区根绝对路径）。
- `variables` 同理是 JSON 文本；必填变量缺失、引用的模型配置不存在会在运行前报错（`{error}`）。
- 实例 id（`wi_` 前缀）来自 workflow_run 返回；事件 `seq` 是雪花 ID，一律按字符串处理，续读传上次 `nextSeq`。
- 运行工作流直接调 `workflow_run`；管理页/侧栏的运行按钮与画布查看是用户侧入口，与工具路径等价。
- 失败修复优先 `workflow_rerun`（从中断节点续跑，已完成节点不重跑，命名 agent 上下文经任务档案保留）；只有要换变量/从头执行时才重新 `workflow_run`。目标节点重开视为一次决策级重试（不受 maxRuns 次数限制，但次数会累计入 runCount）。
- 节点/边维度工具的每次编辑都立即落盘（前端画布实时刷新）；`warnings` 是当前全图的未解问题清单，修完再运行。
