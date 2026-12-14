# 边数据传递(assigns / 边 input)——校验-回指重试的报告回传

> 本文件是「工作流编排」skill(workflow-tools)的主题文档,位于该 skill 目录 `docs/` 下;工具总览与调用方式见同级 `skill.md`。

边除路由外可**写运行时变量**(激活时、调度下游之前,先赋值后渲染):`"assigns": [{"var": "bReport", "from": "output"}]` 把**源节点输出**(命令=stdout+stderr、AI=最终回复全文;截断 8KB,全文在 runs 留档)写入具名变量;`"input": {"var": "可选变量名(缺省 input)", "template": "模板"}` 把**模板渲染结果**(可引用用户变量与本批已写变量)写入变量。下游节点(命令与 AI 同机制)在 command/input 里以 `{{var}}` 消费——变量是唯一数据通道。

## 旗舰场景:校验不通过回指重试(执行 A → 校验 B → 不过则带报告回 A)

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

- **路径即指令**:a 的 input 是固定模板 `{{input}}`;首轮经 e0(任务指令)、修复轮经 e2(报告+修复指令)——不同入边携带不同模板,**无需哨兵默认值**。
- **跨跳传值**:c 距 a 两跳,经 `{{aResult}}` 拿到最终产物——具名变量是实例级载体,任意距离可引用。
- **命令节点同样可用**:B 改成跑测试的命令节点(条件换 `onError`/`exitCode`),`assigns` 的 `from:"output"`=stdout+stderr;A 是命令节点时写 `"command": "python fix.py --report \"{{input}}\""` 消费边输入。
- **maxRuns 预算**:环上每轮 A、B **各消耗一份**额度——B 的 maxRuns 不得小于 A 的(否则校验先耗尽);记账细节见 `docs/join-and-maxruns.md`。
- 校验约束:边写入变量(assigns var ∪ 边 input 变量)不得与用户输入变量同名;**assigns 变量禁跨源**(不同源节点写同名变量被拒——并行竞写无静态时序);边 input 变量允许跨源(e0/e1/e2 共写缺省 `input` 合法——写入与目标触发耦合,后写覆盖);引用不可达(写入边不在引用方上游)会被拒。
- 可观测:`node.output`/`node.skipped` 事件 payload 携带 `vars`(本次写入快照,rerun 重放依据);跳过决策(skip)时边 input 模板照常写入、assigns 无输出可写跳过。
- **注入面提醒**:`{{input}}`/`{{bReport}}` 常装载 AI 产出文本,接进 command 时值原样落位(`&`/`|`/`>` 会改写命令语义)——外部文本进命令要引号包裹并警惕注入(同 `docs/command-nodes.md` 注入提示)。
