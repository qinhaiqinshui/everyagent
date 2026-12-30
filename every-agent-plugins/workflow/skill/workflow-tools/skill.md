---
name: 工作流编排
description: 当用户任务与工作流相关时使用本技能。
tools: [workflow_create, workflow_get, workflow_update, workflow_delete, workflow_list, workflow_meta_update, workflow_node_add, workflow_node_get, workflow_node_update, workflow_node_delete, workflow_edge_add, workflow_edge_update, workflow_edge_delete, workflow_run, workflow_rerun, workflow_instance_status, workflow_instance_log, workflow_instance_events, workflow_instance_cancel]
---

# 工作流编排

工作流 = 可复用的多步骤执行图:开始节点先行 → 命令节点经系统 shell 执行 → AI 节点由命名 agent(持续会话线)执行 → 询问用户(askUser)节点挂起并直接向用户弹窗等作答;边条件决定路由(支持循环回指,maxRuns 兜限);运行变量在 command/input 里以 `{{varName}}` 注入;边激活时可写运行时变量(边数据传递),校验-回指重试等场景靠它把上游产出/路径指令传给下游。

本技能的十九个工具不随请求下发工具定义:经桥接工具 `run_tool` 调用(`tool`=工具名、`arguments`=按文档给出的参数对象,推荐),也可按工具名直接调用(兜底)。**参数唯一真源 = 本知识包文档**。`definition`/`variables`/`node`/`edge`/`patch` 等大参数是 JSON **文本**(整体作为一个字符串参数传入,内部引号转义),不是逐字段传参。

## 适用条件
- 用户要建立可复用、可多次运行的多步骤流程(生成/构建/检查流水线等)。
- 需要 AI 分支路由、循环重试、多 agent 协作编排时。
- 管理已有工作流定义(查看/改/删/列出)时。
- 在当前任务内运行工作流并跟进其过程/结果/故障时。

## 快速上手
最小可用定义(start + 一个 AI 节点;完整结构与校验规则见 `docs/definition-json.md`):

```json
{"name":"问候","nodes":[
  {"id":"n1","type":"start","name":"开始"},
  {"id":"n2","type":"ai","name":"问好","agent":"assistant","input":"用一句话问候用户"}],
 "edges":[{"id":"e1","from":"n1","to":"n2"}]}
```

典型节奏:创建/增量编辑定义(每次编辑即落盘,`warnings` 清零)→ `workflow_run` 阻塞至终态拿结果 → 失败则诊断后 `workflow_rerun` 从中断节点续跑。

## 工具速查(十九个)
| 工具 | 用途 |
| --- | --- |
| `workflow_create` | 创建定义,返回 `{id}`;校验失败返回逐项 `details` |
| `workflow_get` | 按 definitionId 读取完整定义 JSON |
| `workflow_update` | 全量替换更新(`definition` 内联文本 / `definitionFile` 工作区文件二选一) |
| `workflow_delete` | 删除定义(历史实例持快照,不受影响) |
| `workflow_list` | 定义摘要列表(按更新时间倒序) |
| `workflow_meta_update` | 增量更新顶层元信息(name/description/variables/agentConfigId/onError/supervisor),不动图 |
| `workflow_node_add` | 增量添加一个节点(渐进构建,允许中间态) |
| `workflow_node_get` | 读取单节点(含入/出边摘要,便于连线决策) |
| `workflow_node_update` | 增量更新一个节点(patch 合并语义;可置 `enabled:false` 禁用) |
| `workflow_node_delete` | 删除节点(级联删除引用它的边,返回 `removedEdges`) |
| `workflow_edge_add` | 增量添加一条边(连线;可悬空,以 warnings 提示) |
| `workflow_edge_update` | 增量更新一条边(条件/assigns/enabled/from/to) |
| `workflow_edge_delete` | 删除一条边(不动节点) |
| `workflow_run` | 在当前任务内运行工作流,阻塞至终态返回摘要/错误 |
| `workflow_rerun` | 从失败实例的中断节点续跑(已完成节点不重跑) |
| `workflow_instance_status` | 实例状态摘要(status/nodeStates/error/变量/耗时) |
| `workflow_instance_log` | 实例节点运行日志(可选 `nodeId`/`tail`) |
| `workflow_instance_events` | 实例事件流(`seq` 游标续读) |
| `workflow_instance_cancel` | 取消运行中的实例 |

各工具的完整参数形状见三个工具参考文档(下表)。

## 按需取用(主题文档)
子文档位于**本文件所在目录的 `docs/` 下**(绝对路径 = 本文件路径去掉 `skill.md` 再拼接相对路径),用 read_file 按需读取,不要一次全读:

| 主题 | 文档 | 何时读 |
| --- | --- | --- |
| definition JSON 结构与全量校验规则 | `docs/definition-json.md` | **首次创建或全量改写定义前必读**(结构示例+硬约束清单) |
| 定义 CRUD 六工具参数 | `docs/tools-definition-crud.md` | 用 create/get/update/delete/list/meta_update 时 |
| 节点/边增量编辑(七工具参数+语义) | `docs/tools-graph-edit.md` | 修改已有定义、渐进搭建复杂图、按运行反馈微调 |
| 运行/续跑/观测(六工具参数+返回语义) | `docs/tools-run-observe.md` | 运行工作流、跟进实例、失败诊断与续跑 |
| 命令节点(执行环境/跨平台命令范式/探针写法) | `docs/command-nodes.md` | 写 `type:command` 节点(尤其 Windows/Unix 跨平台) |
| 边数据传递(assigns/边 input) | `docs/edge-data-flow.md` | 校验不通过回指重试、跨节点传值 |
| 询问用户节点(askUser) | `docs/ask-user-node.md` | 流程需要人在环作答/确认 |
| 节点/边启用禁用(enabled) | `docs/enable-disable.md` | 临时旁路某步骤调试下游、分阶段启用 |
| 会话线(agent)规则 | `docs/agent-sessions.md` | 配 AI 节点的 agent/systemPrompt/inheritAgent/模型 |
| 汇合(joinMode)与 maxRuns 记账 | `docs/join-and-maxruns.md` | 多入边节点、循环回指的额度预算 |

## 必记硬约束与使用纪律
- **start 节点有且仅有一个**,且不可禁用;AI 节点 `agent` 必填(不支持匿名一次性会话),引用节点(上游已有同名 agent)禁带 systemPrompt。
- **命令节点非零退出码 = 节点失败,首败即分流,不做自动重试**;重试显式建模:onError/exitCode 出边回指上游,或 askUser 挂起后的 retry 决策。
- **maxRuns∈[1,10] 是节点终身执行额度**(非失败重试预算;回指循环每轮都消耗)。
- `{{var}}` 只能出现在 command/input/边 input 模板,必须已声明且花括号配对(缺右花括号创建期即拒)。
- **禁用节点(`enabled:false`)的启用出边必须至多一条**;禁用后输出变量不得被未禁用下游引用。
- **update 是全量替换**(漏传的字段被覆盖删除,须传完整定义);单点修改优先 `workflow_node_update`/`workflow_edge_update`(patch 合并)/`workflow_meta_update`(只动元信息)。
- 增量编辑允许中间态(可先建节点后连线),但 `workflow_run` 运行前做全量校验,`{error, details}` 按项修复再跑。
- 失败修复优先 `workflow_rerun`(从中断节点续跑,命名 agent 上下文经任务档案保留);只有要换变量/从头执行才重新 `workflow_run`。rerun 重开节点视为决策级重试,绕过 maxRuns 上限但 runCount 继续累计。
- 定义 id `wf_` 前缀、实例 id `wi_` 前缀;事件 `seq` 是雪花 ID,**一律按字符串处理**,续读传上次 `nextSeq`。
- 定义与运行缺省归属当前任务工作区;仅用户明确跨工作区时才传 `workspace`(根绝对路径)。
- 运行中实例在任务页实时可见(AI 节点=子 agent 会话条目,命令节点=轨迹卡片),无需轮询;节点/边工具每次编辑立即落盘,前端画布实时刷新。
