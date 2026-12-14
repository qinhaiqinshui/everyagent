# 节点/边启用禁用(enabled)

> 本文件是「工作流编排」skill(workflow-tools)的主题文档,位于该 skill 目录 `docs/` 下;工具总览与调用方式见同级 `skill.md`。

节点可选 `enabled` 布尔字段(缺省/null/true=启用,存量定义零影响):`"enabled": false` 即禁用。边同样有 `enabled` 字段(缺省/null/true=启用):`"enabled": false` 的边运行时**从图上摘除**。

## 运行语义
- 禁用的节点**不执行**——调度到即置 `skipped`(`node.skipped` 事件留痕,message 说明「节点已禁用」,实例页状态「已跳过」)并**沿贯通出边继续下游**(与错误决策的 skip 同款:joinMode 等齐与 maxRuns 判定一并绕过;输出缺失 → 边 assigns 跳过写入、边 input 模板照常渲染——模板引用的缺失变量渲染为空串)。禁用节点的 runCount 不消耗。
- 禁用的边不参与出边条件求值与激活、不计入 `joinMode:"all"` 等齐集合、其 assigns/边 input 变量不再写入(**启用**节点/边的模板引用它按「未声明」被拒——声明放行会变成运行时静默空串);**禁用面的模板不做引用检查**(禁用节点的 command/input、禁用边的 input 模板运行时永不渲染——否则回指修复边模板自引用自身 assigns 变量会被误报「未声明」卡死保存;恢复启用后保存/运行重新全量校验,坏引用届时照常拦)。

## 贯通出边必须唯一(硬约束)
禁用节点跳过时只沿**启用的出边**贯通下游——若启用的出边多于一条,会同时贯通多条分支(并行扇出到语义不明的下游组合)。因此**禁用节点的启用出边必须至多一条**:
- `workflow_node_update` 置 `enabled:false` 时增量校验,返回 `{error:"节点禁用校验失败", details:[逐项提示]}` 不落盘——details 列出全部启用出边(`e2(→b1), e3(→b2)`),提示先用 `workflow_edge_update` 把多余出边置 `enabled:false`(或 `workflow_edge_delete` 删除)、仅留一条贯通边;
- `workflow_create`/`workflow_update`/`workflow_run` 全量校验同样拒绝;节点/边维度增量编辑反向操作(给已禁用节点加第二条启用出边、恢复多余出边的启用)以 `warnings` 非阻断提示;
- 启用出边为 **0 条**(出边全禁用/本就无出边)不拦——下游整体不可达是显式建模意图(分支停用),实例正常收束。
- **操作顺序**:多出边节点先禁用多余边(`workflow_edge_update` 置 `enabled:false`)再禁用节点;先禁节点后加边会被 warnings 拦截提示。

## 禁用校验(先禁用下游)
禁用后节点的**输出变量**随之缺失——输出变量 = **启用出边** `assigns` 变量 ∪ askUser 的 `answerVar` ∪ **启用出边** `input` 模板写入的派生变量(模板引用了前两者才级联计入)。若某变量被**未禁用**节点(command/input 模板或其入边的 input 模板)引用且该变量无其他未禁用写入源(派生的边 input 变量允许跨源——其余分支启用时仍会被有效写入,豁免),则**禁用动作被拒**:
- `workflow_node_update` 置 `enabled:false` 时增量校验,返回 `{error:"节点禁用校验失败", details:[逐项提示先禁用下游节点 X]}` 不落盘;
- `workflow_create`/`workflow_update`/`workflow_run` 全量校验同样拒绝;节点/边维度增量编辑(如给禁用节点补出边 assigns)以 `warnings` 非阻断提示;
- **修复路径**:按 details 逐项先禁用下游节点(同款 `workflow_node_update` 置 `enabled:false`),或恢复启用本节点、或改用其他变量名。

## 限制与典型用途
- start 节点不可禁用(流程起点唯一——保存与启动双重拦截);`workflow_rerun` 指定禁用节点重开会报错(先启用)。
- 典型用途:临时旁路某步骤调试下游(禁用生产节点、保留图结构、多条分支时选一条主路径贯通);分阶段启用复杂流程;边级 `enabled:false` 停用单条分支(不用删边,恢复启用即回)。
