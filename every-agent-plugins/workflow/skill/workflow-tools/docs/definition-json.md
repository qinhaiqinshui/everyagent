# definition JSON 结构与全量校验规则

> 本文件是「工作流编排」skill(workflow-tools)的主题文档,位于该 skill 目录 `docs/` 下;工具总览与调用方式见同级 `skill.md`。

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

示例要点:
- n2 的目录创建写的是**两侧兼容**的 python pathlib 一行——`mkdir -p out/{{novelName}}` 是 POSIX 专有写法(PowerShell 的 `mkdir` 是 `New-Item` 别名,`-p` 只是碰巧缩写命中 `-Path` 才能跑,别依赖);跨平台范式见 `docs/command-nodes.md`。
- n6 演示**多入边汇合**:入边 e4(润色分支)+e5(询问通过分支),`"joinMode": "all"` = 两条入边各激活一次才触发**一次**执行(maxRuns 按「触发执行次数」计=3 次额度,不用按入边数手算);缺省不写 joinMode 时每条激活入边到达各触发一次执行,详见 `docs/join-and-maxruns.md`。
- n5 演示**询问用户节点**:运行到该节点实例挂起并向用户直接弹窗(工作流实例页横幅亦可作答);回答=节点输出(e5/e6 用 outputEquals 按回答路由——「换个方向」回指 n3 重新生成,n3/n5 记得给足 maxRuns),answerVar 把回答写入 `{{userChoice}}` 供下游消费;详见 `docs/ask-user-node.md`。
- n3b 演示**会话分叉(inheritAgent)**:从 writer 线复制起步上下文做一次性评审,不污染 writer 线,详见 `docs/agent-sessions.md`。
- 节点 x/y 只是画布坐标,可省略/置 0(不影响运行);用户可在编辑器工具栏点「自动布局」一键分层重排并写回全部节点坐标。

## 硬约束(校验失败返回逐项 `details`)
- start 节点有且仅有一个(且**不可禁用**);边引用的节点必须存在。
- maxRuns∈[1,10]。
- 节点 `joinMode` ∈ {null, "", "none", "all"}(缺省 none;未知取值报错——语义见 `docs/join-and-maxruns.md`;start/单入边节点带 all 等价缺省,宽松不报错)。
- `{{var}}` 只能出现在 command/input/**边 input 模板**且必须已声明(用户变量 variables ∪ 边写入变量 assigns/input ∪ askUser 的 answerVar——**禁用边(`enabled:false`)的写入变量不算已声明**:启用节点/启用边模板引用它按「未声明」拒;**禁用即摘除的引用豁免**:禁用节点的 command/input 与禁用边的 input 模板运行时不渲染,不做引用检查——否则禁用回指边模板自引用自身 assigns 变量会被误报「未声明」卡死保存;引用边写入变量另加可达性检查:写入边源节点须在引用方上游闭包内,否则报「写入边不在引用方上游」,禁用边同样不参与闭包连通),**花括号必须配对**(`{{topic}` 缺右花括号会被创建期拒绝,不会按字面量静默输出)。
- AI 节点的 `agent` **必填**(不再支持匿名一次性会话)且不可用保留名 meta/events/runs/agents/supervisor。
- **引用节点不允许携带 systemPrompt**——定义节点=该 agent 名上游拓扑序最早持有者(见 `docs/agent-sessions.md`),引用节点带非空白 systemPrompt 会被 create/update 直接拒绝(错误信息带定义节点定位)。
- `inheritAgent`(可选)= 会话分叉来源,须为**图上游**已有会话线名、不得与自身 `agent` 名同名、**继承节点禁配 `systemPrompt`**(强制随源线根)、继承链不得成环(见 `docs/agent-sessions.md` fork 条)。
- askUser 节点 `input`(问题模板)非空、`options` ≥1 且无空白项、`answerVar` 可选但不得与用户变量/边写入变量同名、不得多个询问节点共写。
- **禁用节点(`enabled:false`)的启用出边必须至多一条**(跳过贯通只走一条边,多条时逐项提示先用 workflow_edge_update 置 `enabled:false` 或删除多余出边;存量禁用节点带多条启用出边的旧定义须先按提示收敛出边才能保存——该约束同时防运行时禁用环 skip 贯通互激)。
- **禁用节点的输出变量不得被未禁用下游节点引用**(逐项提示先禁用下游节点,见 `docs/enable-disable.md`)。
- outputMatches 的 pattern 必须是可编译正则。
- 循环允许(靠 maxRuns 兜底:额度耗尽=节点失败→无人接住→实例 failed,`workflow_run` 返回 error 形态)。
- condition.type 取值:always(缺省)/onSuccess/onError/exitCode(带 `value`)/outputContains/outputNotContains(带 `text`)/outputEquals(带 `text`,输出与文本各自 trim 后精确相等——命令尾随换行不影响,适合 `PASS`/`FAIL` 这类标记行整行判定)/outputMatches(带 `pattern`)。
- 边数据传递约束(assign/input 结构、变量命名、跨源限制)见 `docs/edge-data-flow.md`。

以上是**全量校验**口径——只在 `workflow_create`/`workflow_update`/`workflow_run` 三处强制;节点/边维度增量编辑(`workflow_node_*`/`workflow_edge_*`)只做单节点/单边局部校验,图级中间态合法(见 `docs/tools-graph-edit.md`)。
