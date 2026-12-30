# 节点/边维度增量编辑(七工具参数 + 语义)

> 本文件是「工作流编排」skill(workflow-tools)的主题文档,位于该 skill 目录 `docs/` 下;工具总览与调用方式见同级 `skill.md`。

## 工具参数
- `workflow_node_add`:**增量添加一个节点**(渐进编辑,不做全量图校验——允许先建节点后连线的中间态)。
  - `definitionId`(String,必填):定义 id(`wf_` 前缀)。
  - `node`(String,必填):单节点 JSON 文本(结构同完整定义的 `nodes` 元素;`id` 可省略,自动分配 `wn_` 前缀;`type` 必填 ∈ start/command/ai/askUser)。
  - 返回 `{id, warnings?}`;局部校验失败返回 `{error, details}`。
  - 示例:`run_tool(tool="workflow_node_add", arguments={"definitionId": "wf_xxx", "node": "{\"type\":\"command\",\"name\":\"编译\",\"command\":\"mvn -q compile\"}"})`
- `workflow_node_get`:读取单个节点(含入边/出边摘要,便于连线决策;禁用边带 `enabled:false` 标记)。
  - `definitionId`(String,必填);`nodeId`(String,必填)。
  - 返回 `{node, incomingEdges:[{id,from,condition?,enabled?}], outgoingEdges:[{id,to,condition?,enabled?}]}`。
  - 示例:`run_tool(tool="workflow_node_get", arguments={"definitionId": "wf_xxx", "nodeId": "n3"})`
- `workflow_node_update`:**增量更新一个节点**(合并语义:patch 给出的字段覆盖旧值,未提及保留,显式 `null` 清空;patch 里的 `id` 字段被忽略,以 nodeId 参数为准;`type` 可改;`enabled` 可置 `false` 禁用节点 / `null` 或 `true` 恢复启用——禁用动作带增量校验,见 `docs/enable-disable.md`)。
  - `definitionId`(String,必填);`nodeId`(String,必填);`patch`(String,必填):节点 patch JSON 文本。
  - 返回 `{id, node(更新后完整节点), warnings?}`;禁用校验失败返回 `{error:"节点禁用校验失败", details[逐项冲突]}` 不落盘。
  - 示例:`run_tool(tool="workflow_node_update", arguments={"definitionId": "wf_xxx", "nodeId": "n3", "patch": "{\"systemPrompt\":\"你是资深小说作者\",\"maxRuns\":4}"})`;禁用节点:`{"patch": "{\"enabled\": false}"}`。
- `workflow_node_delete`:删除一个节点,**级联删除**引用它的全部入边/出边(返回 `removedEdges`)。
  - `definitionId`(String,必填);`nodeId`(String,必填)。
  - 返回 `{ok, removedEdges:[边 id...], warnings?}`。
  - 示例:`run_tool(tool="workflow_node_delete", arguments={"definitionId": "wf_xxx", "nodeId": "n4"})`
- `workflow_edge_add`:**增量添加一条边**(连线;from/to 可指向尚不存在的节点,悬空以 warnings 提示)。
  - `definitionId`(String,必填)。
  - `edge`(String,必填):单边 JSON 文本(`{id?, from, to, condition?, assigns?, input?, enabled?}`;id 可省略自动分配 `we_` 前缀;condition 缺省 always;`enabled:false` 禁用该边——运行时不激活,典型用于给禁用节点收敛贯通路径)。
  - 返回 `{id, warnings?}`;局部校验失败返回 `{error, details}`。
  - 示例:`run_tool(tool="workflow_edge_add", arguments={"definitionId": "wf_xxx", "edge": "{\"from\":\"n2\",\"to\":\"n3\",\"condition\":{\"type\":\"onSuccess\"}}"})`
- `workflow_edge_update`:**增量更新一条边**(合并语义同 node_update;`condition` 对象整体替换,显式 `null` 清空即恒激活 always;`enabled` 置 `false` 禁用该边 / `null` 或 `true` 恢复启用——禁用的边运行时不激活、其 assigns/input 变量不再写入,warnings 会提示禁用节点的贯通出边超限;from/to 可改、可指向尚未存在的节点)。
  - `definitionId`(String,必填);`edgeId`(String,必填);`patch`(String,必填)。
  - 返回 `{id, edge(更新后完整边), warnings?}`。
  - 示例:`run_tool(tool="workflow_edge_update", arguments={"definitionId": "wf_xxx", "edgeId": "e5", "patch": "{\"condition\":{\"type\":\"outputEquals\",\"text\":\"继续\"}}"})`;禁用边:`{"patch": "{\"enabled\": false}"}`。
- `workflow_edge_delete`:删除一条边(按 edgeId;不动节点)。
  - `definitionId`(String,必填);`edgeId`(String,必填)。
  - 返回 `{ok, warnings?}`。
  - 示例:`run_tool(tool="workflow_edge_delete", arguments={"definitionId": "wf_xxx", "edgeId": "e6"})`

## 增量编辑语义
对已有定义做**单节点/单边粒度**的增删改查,**不做全量图校验**——编辑过程中允许中间态:可先建节点后连线、边可指向尚未补上的节点、允许暂缺 start。适用场景:修改已有大定义(不必传完整定义 JSON)、逐步搭建复杂图、按运行反馈调整单个节点/边。

- **局部校验(硬错,返回 `{error, details}`)**:只查「无论何时都错」的单体规则——节点 id 唯一/type 合法/maxRuns∈[1,10]/timeoutMs>0/joinMode 白名单/askUser 选项无空白项/answerVar 与 agent 名安全;边 id 唯一/from 非空/to 非空/condition 类型与参数合法/正则可编译/assigns 与边 input 结构合法。
- **warnings(非阻断,随成功返回回带)**:每次操作后返回**当前全图**的图级问题清单(缺 start、悬空边、禁用节点的贯通出边超限、禁用节点的输出变量下游引用冲突)与被操作节点的内容缺失(command/agent/问题模板/候选选项未填齐)。`warnings` 键缺省 = 当前图无可报问题。修完最后一刀后若 warnings 已空,通常即可直接运行。
- **合并语义(node_update/edge_update)**:patch JSON 只给要改的字段,未提及保留;显式传 `null` 清空该字段(condition 清空 = 恒激活 always);patch 里的 `id` 字段被忽略(定位以 nodeId/edgeId 参数为准)。
- **自动 id**:node/edge 的 id 均可省略(自动分配 `wn_`/`we_` 前缀短 id),返回体带分配结果;显式给 id 则须不与现有重复(重复报错,不覆盖——要改用 update)。
- **节点删除级联**:`workflow_node_delete` 连带删除引用该节点的全部入边/出边并在 `removedEdges` 里回带;`workflow_edge_delete` 只删边不动节点。
- **运行期兜底**:中间态定义可以一直放着,但 `workflow_run` 运行前会做**全量校验**——中间态未修复会返回 `{error:"定义校验失败…", details:[逐项原因]}`,按 details 用增量编辑工具修完再跑即可。全量通过后定义与 `workflow_create` 创建的完全同质。
- **推荐节奏**:`workflow_get` 取全图 → `workflow_node_add` 逐个加节点(warnings 清零缺 start 之外的项)→ `workflow_edge_add` 连线(warnings 清零悬空边)→ `workflow_node_update` 补内容 → `workflow_run`。
- 每次编辑都立即落盘(前端画布实时刷新)。
