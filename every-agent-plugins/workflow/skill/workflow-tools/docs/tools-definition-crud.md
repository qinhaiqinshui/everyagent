# 定义 CRUD 六工具参考

> 本文件是「工作流编排」skill(workflow-tools)的主题文档,位于该 skill 目录 `docs/` 下;工具总览与调用方式见同级 `skill.md`。

`definition`/`patch` 等大参数是 JSON **文本**(整体作为一个字符串参数传入,内部引号转义),不是逐字段传参。

- `workflow_create`:创建定义,返回 `{id}`;校验失败返回 `{error, details[逐项原因]}`。
  - `definition`(String,必填):完整工作流定义 JSON 文本(结构见 `docs/definition-json.md`)。
  - 示例:`run_tool(tool="workflow_create", arguments={"definition": "{\"name\":\"代码评审\",\"nodes\":[...],\"edges\":[...]}"})`
- `workflow_get`:按 definitionId 读取完整定义 JSON。
  - `definitionId`(String,必填):定义 id(`wf_` 前缀,来自 workflow_create 返回或 workflow_list)。
  - 示例:`run_tool(tool="workflow_get", arguments={"definitionId": "wf_xxx"})`
- `workflow_update`:全量替换更新(非增量合并,漏传的字段会被覆盖删除,须传完整定义)。`definition`(内联 JSON 文本)与 `definitionFile`(工作区相对路径的 UTF-8 JSON 文件)**二选一**,文件路径限当前任务工作区内(`..` 越界/符号链接逃逸一律拒绝),内容同样过全量校验,失败不落盘。
  - `definitionId`(String,必填):要更新的定义 id(`wf_` 前缀)。
  - `definition`(String,二选一):更新后的完整定义 JSON 文本(其 id 以参数 definitionId 为准)。
  - `definitionFile`(String,二选一):完整定义 JSON 文件的工作区相对路径(UTF-8;越界/不存在/不可读均报错)。
  - 示例:`run_tool(tool="workflow_update", arguments={"definitionId": "wf_xxx", "definition": "<完整定义 JSON 文本>"})` 或 `run_tool(tool="workflow_update", arguments={"definitionId": "wf_xxx", "definitionFile": "flows/release.json"})`
- `workflow_delete`:删除定义(历史运行实例保留,实例持定义快照不受影响)。
  - `definitionId`(String,必填):要删除的定义 id(`wf_` 前缀)。
  - 示例:`run_tool(tool="workflow_delete", arguments={"definitionId": "wf_xxx"})`
- `workflow_list`:定义摘要列表,按更新时间倒序。
  - `workspace`(String,可选):工作区根绝对路径,只列该工作区;缺省 = 当前任务工作区。
  - 示例:`run_tool(tool="workflow_list", arguments={})`
- `workflow_meta_update`:**增量更新定义顶层元信息**(不动 nodes/edges 图结构)。patch 可含 `name`/`description`/`variables`/`agentConfigId`/`onError`(fail/supervisor/askUser)/`supervisor` 任意子集,合并语义:给出字段覆盖、未提及保留、显式 `null` 清空;`variables` 数组整体替换不做逐项合并;patch 携带 `nodes`/`edges` 键直接报错(图结构走 `workflow_node_*`/`workflow_edge_*`,见 `docs/tools-graph-edit.md`);`id`/`schemaVersion`/`workspaceId`/`createdAt`/`updatedAt` 平台维护,出现即忽略。meta 变更连带全量校验(变量改名/删除影响 `{{var}}` 引用可达性等),失败返回 `{error, details[逐项原因]}` 不落盘。返回 `{id, meta:{name,description,variables,agentConfigId,onError,supervisor}, warnings?}`。
  - `definitionId`(String,必填);`patch`(String,必填):元信息 patch JSON 文本。
  - 示例:`run_tool(tool="workflow_meta_update", arguments={"definitionId": "wf_xxx", "patch": "{\"name\":\"发布流水线\",\"variables\":[{\"name\":\"env\",\"label\":\"环境\"}],\"onError\":\"askUser\"}"})`

## 使用注意
- 创建/修改成功返回 `{"id":"wf_..."}`,记下 id 供后续 get/update/delete;校验失败按 `details` 逐项修正后重试。
- update 是全量替换:必须传完整定义(含未改动的节点/边),漏传即删除。**单点修改优先走节点/边维度增量编辑**(`docs/tools-graph-edit.md`);**只改顶层元信息走 `workflow_meta_update`**(不用传全图)。
- 创建/更新走全量校验(规则见 `docs/definition-json.md`);节点/边维度工具只做局部校验。
