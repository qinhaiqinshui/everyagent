/**
 * 工作流定义编辑器标签页内容（步骤 8 核心 UI）。
 *
 * tab.data 约定（index.ts 打开编辑器时的参数袋）：
 *   { workspaceId: string   稳定工作区 id（workflow.* RPC 的 workspace 参数）
 *     definitionId?: string 定义 id；空/缺省 = 新建（空白定义，保存时后端赋 wf id）
 *     workerId?: string     定向 worker（config.get；缺省经注册表解析）
 *   }
 *
 * 布局三栏：左 = palette（仅节点组件）；中 = WorkflowCanvas(mode=edit)；右 = 属性
 * 面板——顶部页签「节点属性 / 工作流属性」二选一：节点页签下选中节点 →
 * 类型特定字段、选中边 → 八种出边条件 + 边数据传递编辑器〔assigns 输出赋值 /
 * input 模板〕、无选中 → 引导去画布选；工作流页签 → 名称/描述/运行变量/主 agent
 * 配置/onError+supervisor/自动布局等定义级配置（常驻可达）。画布点节点/边自动切
 * 节点页签；空白点按不清选（选中保持高亮）。顶部工具栏：定义 id 标签 / 工作流名
 * （弹性收缩省略，按钮永不挤没）/ dirty ● / 保存（def.save）+ 校验错误列表。
 *
 * 左右两栏显隐由顶部工具栏「组件」「属性」按钮控制（两端通用、各自独立）：桌面 =
 * 常驻栏开关（默认全开，可同收让画布占满富余宽度）；移动端 = 同一组按钮作互斥
 * 抽屉开关。桌面右栏收起时双击图元自动重开（与移动端双击 tap 弹抽屉对称）。
 *
 * 属性表单排版（wf-editor-prop）：经典单列表单——每个字段占一整行，属性名在上
 * （FieldLabel：eyebrow 键帽样式——小字号大写字距标签、弱化色，读作「字段键」），
 * 属性值在下（输入框/下拉/文本域占满整行、亮色 text-primary——面板的视觉主角；
 * placeholder 同弱化色，与已填值区分）；字段间由容器 gap 统一呼吸。面板头部
 * 节点名旁带类型徽标（AI/命令/开始），元信息与可编辑值一眼可分。
 *
 * AI 节点会话线（无 agents 总表）：agent 名候选 = 沿边反向可达的上游 AI 节点已用名
 * （扫描逻辑见 {@link upstreamAgentDefinitions}，与后端运行时解析同语义）；
 * 下拉含「新建会话线」——本节点成为该会话线的定义节点（名 + system prompt 可编辑）；
 * 引用上游名则回显定义节点的 system prompt（只读，要改去定义节点），本节点可另配
 * 模型。引用节点不存 systemPrompt 副本，运行时由后端沿图解析（单一事实源）。
 *
 * 移动端（≤768px，useIsMobile）：左右栏退化为滑入抽屉（遮罩 + 关闭按钮；工具栏
 * 「组件」「属性」按钮与桌面同一组——移动端语义为互斥抽屉开关：组件抽屉仅节点
 * 组件，属性抽屉按选中态显示节点/边属性或工作流属性）；点按（tap，位移 ≤8px）
 * 选中节点/边自动弹属性抽屉
 * （palette 添加节点亦然），拖动/双指平移不弹；画布平移=空白处单指或任意位置双指
 * （见 WorkflowCanvas 头注释）。「运行变量」折叠区默认展开（否则入口太深难发现）。
 * 画布占满全宽。桌面布局不受影响（抽屉样式全部收在 @media 块内）。
 *
 * 往返自测口径（无插件 web 测试基建，人工验证）：见文件底部注释「人工验证清单」。
 */
import React from 'react'
import WorkflowCanvas, {
  type CanvasEdgeView,
  type CanvasNodeView,
  type CanvasSelection,
} from '../canvas/WorkflowCanvas'
import { computeAutoLayout } from '../canvas/autoLayout'
import { getPluginContext, resolveWorkspaceRef } from '../pluginRuntime'
import { useIsMobile } from '../useIsMobile'
import {
  WorkflowValidationError,
  conditionLabel,
  edgeDataLabel,
  localShortId,
  rpcErrorMessage,
  workflowGateway,
  type WorkflowCondition,
  type WorkflowConditionType,
  type WorkflowDefinition,
  type WorkflowEdgeDef,
  type WorkflowNodeDef,
  type WorkflowOnError,
  type WorkflowVariableDef,
} from '../workflowGateway'
import { modelConfigOptionLabel, refreshModelConfigs, type WorkflowModelConfig } from '../modelConfigStore'
import { ResizableTextarea } from '../ResizableTextarea'
import {
  AgentIcon,
  AiNodeIcon,
  AskUserNodeIcon,
  AutoLayoutIcon,
  CloseIcon,
  CommandNodeIcon,
  ConditionIcon,
  DeleteIcon,
  JoinModeIcon,
  PlusIcon,
  SettingsIcon,
  StartNodeIcon,
  SupervisorIcon,
  VariableIcon,
} from '../icons'

// ─── 常量 ─────────────────────────────────────────────────────────────────

/** 八种出边条件（后端 ConditionDef.KNOWN_TYPES 一一对应；hint=求值语义速查）。 */
const CONDITION_TYPES: Array<{ value: WorkflowConditionType; label: string; hint: string }> = [
  { value: 'always', label: 'always · 恒激活', hint: '无论上游成败，该边总激活（缺省）。' },
  { value: 'onSuccess', label: 'onSuccess · 成功', hint: 'exitCode == 0（AI 节点正常完成视为 0）。' },
  { value: 'onError', label: 'onError · 失败', hint: 'exitCode != 0。' },
  { value: 'exitCode', label: 'exitCode · 指定退出码', hint: '退出码等于指定 value 时激活。' },
  { value: 'outputContains', label: 'outputContains · 输出包含', hint: '输出包含指定 text 时激活。' },
  { value: 'outputNotContains', label: 'outputNotContains · 输出不含', hint: '输出不包含指定 text 时激活。' },
  { value: 'outputEquals', label: 'outputEquals · 输出等于', hint: '输出与期望文本各自去首尾空白（trim）后完全一致时激活；命令输出的尾随换行不影响。' },
  { value: 'outputMatches', label: 'outputMatches · 正则匹配', hint: '输出匹配指定 pattern；正则不可编译会在保存时被拒。' },
]

const EDITOR_STYLE_ID = 'wf-editor-styles'

/** 编辑器样式注入（插件 CSS 不经 esbuild 产物耦合，直接 <style>；幂等）。 */
function ensureEditorStyles(): void {
  if (typeof document === 'undefined' || document.getElementById(EDITOR_STYLE_ID)) return
  const style = document.createElement('style')
  style.id = EDITOR_STYLE_ID
  style.textContent = `
.wf-editor-root { display: flex; flex-direction: column; height: 100%; min-height: 0; background: var(--bg-primary, #0b0d12); color: var(--text-primary, #eef1f5); font-size: 13px; }
.wf-editor-toolbar { display: flex; gap: 8px; align-items: center; padding: 8px 12px; border-bottom: 1px solid var(--border, #2a303b); background: var(--bg-secondary, #11141b); flex-wrap: wrap; }
.wf-editor-toolbar input { flex: 0 1 auto; min-width: 120px; }
.wf-editor-body { flex: 1; display: flex; min-height: 0; }
.wf-editor-left { width: 218px; flex: none; border-right: 1px solid var(--border, #2a303b); background: var(--bg-secondary, #11141b); overflow-y: auto; padding: 10px; display: flex; flex-direction: column; gap: 8px; }
.wf-editor-mid { flex: 1; min-width: 0; display: flex; flex-direction: column; }
.wf-editor-right { width: 292px; flex: none; border-left: 1px solid var(--border, #2a303b); background: var(--bg-secondary, #11141b); overflow-y: auto; padding: 0 14px 16px; }
.wf-editor-canvas-wrap { flex: 1; min-height: 0; position: relative; }
.wf-editor-input, .wf-editor-select, .wf-editor-textarea { width: 100%; box-sizing: border-box; background: var(--bg-primary, #0b0d12); border: 1px solid var(--border, #2a303b); border-radius: 6px; color: var(--text-primary, #eef1f5); padding: 7px 10px; font-size: 13px; font-family: inherit; font-weight: 400; font-variant-numeric: tabular-nums; line-height: 1.5; transition: border-color 0.12s ease; }
.wf-editor-input:hover, .wf-editor-select:hover, .wf-editor-textarea:hover { border-color: var(--border-strong, #3b4658); }
.wf-editor-input:focus, .wf-editor-select:focus, .wf-editor-textarea:focus { outline: none; border-color: var(--accent-blue, #61a5ff); }
.wf-editor-input::placeholder, .wf-editor-select::placeholder, .wf-editor-textarea::placeholder { color: var(--text-faint, #525c6a); opacity: 1; }
.wf-editor-textarea { min-height: 72px; resize: vertical; line-height: 1.6; }
.wf-editor-btn { display: inline-flex; align-items: center; gap: 5px; padding: 4px 10px; border: 1px solid var(--border-strong, #3b4658); border-radius: 6px; background: transparent; color: var(--text-secondary, #aab3c2); cursor: pointer; font-size: 12.5px; white-space: nowrap; }
.wf-editor-btn:hover { color: var(--text-primary, #eef1f5); border-color: var(--accent-blue, #61a5ff); }
.wf-editor-btn-primary { background: var(--accent-blue, #61a5ff); border-color: var(--accent-blue, #61a5ff); color: #0b0d12; font-weight: 600; }
.wf-editor-btn-primary:disabled { opacity: 0.55; cursor: not-allowed; }
/* 「组件/属性」面板开关激活态（面板显示中）：淡蓝底 + 蓝边 + 蓝字——轻量状态指示。
   不复用 primary：开关是「状态」不是主操作，且与保存主按钮并排时不抢视觉层级。 */
.wf-editor-btn--on { color: var(--accent-blue, #61a5ff); border-color: rgba(97, 165, 255, 0.55); background: rgba(97, 165, 255, 0.12); }
.wf-editor-btn--on:hover { color: var(--accent-blue, #61a5ff); border-color: var(--accent-blue, #61a5ff); }
.wf-editor-icon-btn { display: inline-flex; align-items: center; justify-content: center; width: 24px; height: 24px; border: none; border-radius: 6px; background: transparent; color: var(--text-muted, #6f7a8b); cursor: pointer; flex: none; }
.wf-editor-icon-btn:hover { color: var(--accent-red, #ff6b6b); background: var(--bg-hover, #202631); }
.wf-editor-palette-btn { display: flex; align-items: center; gap: 8px; width: 100%; padding: 8px 10px; border: 1px dashed var(--border-strong, #3b4658); border-radius: 8px; background: transparent; color: var(--text-secondary, #aab3c2); cursor: pointer; font-size: 13px; text-align: left; }
.wf-editor-palette-btn:hover { border-color: var(--accent-blue, #61a5ff); color: var(--text-primary, #eef1f5); }
.wf-editor-section { border: 1px solid var(--border-light, #1b202a); border-radius: 8px; background: var(--bg-tertiary, #171b24); }
.wf-editor-section-head { display: flex; align-items: center; gap: 6px; width: 100%; padding: 7px 10px; background: transparent; border: none; color: var(--text-secondary, #aab3c2); font-size: 12.5px; cursor: pointer; text-align: left; }
.wf-editor-section-head:hover { color: var(--text-primary, #eef1f5); }
.wf-editor-section-body { padding: 4px 10px 10px; display: flex; flex-direction: column; gap: 8px; }
.wf-editor-card { border: 1px solid var(--border-light, #1b202a); border-radius: 8px; padding: 10px; background: var(--bg-secondary, #11141b); display: flex; flex-direction: column; gap: 10px; }
.wf-editor-card-head { display: flex; align-items: center; gap: 6px; }
.wf-editor-card-title { flex: 1; min-width: 0; font-size: 12px; font-weight: 600; color: var(--text-secondary, #aab3c2); overflow: hidden; text-overflow: ellipsis; white-space: nowrap; }
.wf-editor-check { display: inline-flex; align-items: center; gap: 5px; font-size: 12px; color: var(--text-secondary, #aab3c2); cursor: pointer; }
.wf-editor-check > input { margin: 0; }
/* ── 属性表单：经典单列表单——每行「上=属性名（eyebrow 键帽），下=属性值（亮色控件）」 ── */
.wf-editor-prop { display: flex; flex-direction: column; gap: 14px; }
/* ── 面板头部行：标题区在左、关闭键在右，同一行垂直居中；整行 sticky 吸顶（长表单滚动时始终可见可关） ── */
/* ── 属性面板页签行（节点属性 / 工作流属性）：吸顶，下边线即面板顶部分隔 ── */
.wf-editor-tabs { display: flex; gap: 2px; position: sticky; top: 0; z-index: 6; background: var(--bg-secondary, #11141b); border-bottom: 1px solid var(--border-light, #1b202a); margin: 0 -14px 14px; padding: 4px 14px 0; }
.wf-editor-tab { flex: 1; padding: 7px 4px 8px; border: none; border-bottom: 2px solid transparent; background: transparent; color: var(--text-muted, #6f7a8b); font-size: 12.5px; font-weight: 600; cursor: pointer; text-align: center; white-space: nowrap; }
.wf-editor-tab:hover { color: var(--text-secondary, #aab3c2); }
.wf-editor-tab--active { color: var(--accent-blue, #61a5ff); border-bottom-color: var(--accent-blue, #61a5ff); }
.wf-editor-prop-head { display: flex; align-items: center; justify-content: space-between; gap: 8px; padding: 2px 0 10px; border-bottom: 1px solid var(--border-light, #1b202a); }
.wf-editor-prop-head-main { flex: 1; min-width: 0; display: flex; flex-direction: column; gap: 2px; }
.wf-editor-type-row { display: flex; }
.wf-editor-field { display: flex; flex-direction: column; gap: 7px; min-width: 0; }
.wf-editor-label { display: flex; flex-direction: column; gap: 3px; min-width: 0; }
.wf-editor-label-name { display: inline-flex; align-items: center; gap: 5px; font-size: 11px; font-weight: 600; text-transform: uppercase; letter-spacing: 0.05em; color: var(--text-faint, #525c6a); line-height: 1.4; }
.wf-editor-label-note { font-size: 11px; font-weight: 400; text-transform: none; letter-spacing: normal; color: var(--text-faint, #525c6a); line-height: 1.45; }
.wf-editor-hint { font-size: 11px; color: var(--text-faint, #525c6a); line-height: 1.5; margin: 0; }
.wf-editor-errors { background: var(--accent-red-dim, rgba(255,107,107,0.14)); border: 1px solid var(--accent-red, #ff6b6b); border-radius: 8px; padding: 8px 12px; margin: 8px 12px; color: var(--accent-red, #ff6b6b); font-size: 12.5px; }
.wf-editor-errors ul { margin: 4px 0 0; padding-left: 18px; }
.wf-editor-center { flex: 1; display: flex; align-items: center; justify-content: center; color: var(--text-muted, #6f7a8b); flex-direction: column; gap: 12px; }
.wf-editor-prop-title { font-size: 14px; font-weight: 600; margin: 0; }
.wf-editor-prop-sub { font-size: 11px; color: var(--text-faint, #525c6a); margin: 0; }
.wf-editor-type-badge { flex: none; font-size: 10px; font-weight: 600; letter-spacing: 0.05em; padding: 2px 8px; border-radius: 999px; border: 1px solid transparent; }
.wf-editor-type-badge--ai { color: var(--accent-blue, #61a5ff); border-color: rgba(97, 165, 255, 0.4); background: rgba(97, 165, 255, 0.1); }
.wf-editor-type-badge--command { color: var(--accent-green, #4ade80); border-color: rgba(74, 222, 128, 0.35); background: rgba(74, 222, 128, 0.08); }
.wf-editor-type-badge--askuser { color: var(--accent-amber, #f7bd54); border-color: rgba(247, 189, 84, 0.35); background: rgba(247, 189, 84, 0.08); }
.wf-editor-type-badge--start { color: var(--text-muted, #6f7a8b); border-color: var(--border-strong, #3b4658); background: transparent; }
.wf-editor-divider { border-top: 1px solid var(--border-light, #1b202a); margin: 2px 0; }
.wf-editor-btn-block { justify-content: center; width: 100%; }
.wf-editor-mask { position: absolute; inset: 0; background: rgba(4, 6, 10, 0.5); z-index: 24; }
.wf-editor-drawer-close { display: none; }
.wf-editor-toolbar-label { white-space: nowrap; }
/* 工具栏工作流名：弹性占满富余、空间不足时收缩省略——按钮组永不挤没（flex:none）。
   overflow:hidden + text-overflow:ellipsis 显示「…」省略号本身，而非「截断…」字样。 */
.wf-editor-toolbar-name { flex: 1 1 0; min-width: 0; overflow: hidden; text-overflow: ellipsis; white-space: nowrap; font-size: 13px; font-weight: 600; color: var(--text-primary, #eef1f5); text-align: left; }
/* ── 移动端（≤768px）：左右栏退化滑入抽屉；输入 16px 防 iOS 聚焦自动放大 ── */
@media (max-width: 768px) {
  .wf-editor-input, .wf-editor-select, .wf-editor-textarea { font-size: 16px; }
  .wf-editor-toolbar { padding: 8px 10px; gap: 6px; }
  .wf-editor-toolbar-label { display: none; }
  .wf-editor-toolbar .wf-editor-toolbar-name { flex: 1 1 auto; font-size: 16px; }
  .wf-editor-toolbar .wf-editor-btn { flex: none; }
  .wf-editor-body { position: relative; }
  .wf-editor-left, .wf-editor-right {
    position: absolute; top: 0; bottom: 0; z-index: 30;
    max-width: 88vw; box-shadow: 0 0 24px rgba(0, 0, 0, 0.4);
    transition: transform 0.2s ease;
  }
  .wf-editor-left { left: 0; width: min(304px, 88vw); border-right: 1px solid var(--border, #2a303b); transform: translateX(-102%); }
  .wf-editor-right { right: 0; width: min(336px, 92vw); border-left: 1px solid var(--border, #2a303b); transform: translateX(102%); }
  .wf-editor-left.wf-editor-drawer--open, .wf-editor-right.wf-editor-drawer--open { transform: none; }
  .wf-editor-drawer-close {
    display: inline-flex; align-items: center; justify-content: center;
    width: 32px; height: 32px; margin: 0 0 6px; border: none; border-radius: 8px;
    background: transparent; color: var(--text-muted, #6f7a8b); cursor: pointer; align-self: flex-end;
  }
  .wf-editor-drawer-close:active { color: var(--text-primary, #eef1f5); background: var(--bg-hover, #202631); }
  .wf-editor-icon-btn { width: 32px; height: 32px; }
  .wf-editor-btn { padding: 6px 12px; }
}
`
  document.head.appendChild(style)
}

// ─── 常量（会话线下拉） ────────────────────────────────────────────────────

/** AI 节点会话线下拉的「新建」哨兵值（真实 agent 名不含该前缀）。 */
const NEW_LINE_VALUE = '__new_agent_line__'

/**
 * AI 节点 system prompt 编辑 UI 的可见性开关（2026-12 暂时隐藏）。
 * 隐藏的是纯展示层：数据模型（WorkflowNodeDef.systemPrompt）、保存链路、
 * 引用节点不存副本（agent 引用时写 systemPrompt: null）与后端沿图解析
 * 全部原样保留——已有定义里的 systemPrompt 读写不受影响，重启用改回 true 即可。
 */
const SHOW_NODE_SYSTEM_PROMPT = false

// ─── 纯逻辑（往返自测的最小核：new→mutate→save payload 组装） ─────────────

/** 新建空白定义（一个 start 节点 + 默认 supervisor 策略；主 agent 配置缺省系统默认）。 */
export function blankDefinition(workspaceId: string): WorkflowDefinition {
  return {
    schemaVersion: 1,
    id: '',
    name: '未命名工作流',
    description: '',
    workspaceId,
    variables: [],
    agentConfigId: null,
    onError: 'supervisor',
    supervisor: { modelConfigId: null, systemPrompt: '' },
    nodes: [{ id: localShortId('wn'), type: 'start', name: '开始', x: 120, y: 280 }],
    edges: [],
  }
}

/** 画布节点副标题（类型特定简略信息）。 */
export function nodeSubtitle(n: WorkflowNodeDef): string {
  if (n.type === 'command') {
    const cmd = (n.command ?? '').trim()
    if (!cmd) return '（未配置命令）'
    const first = cmd.split(/\r?\n/)[0] ?? cmd
    return first.length > 18 ? `${first.slice(0, 17)}…` : first
  }
  if (n.type === 'ai') {
    if (!n.agent) return '一次性会话'
    // 继承线（fork）：agent 为本节点新建线名，inheritAgent 标注源线
    return n.inheritAgent ? `agent: ${n.agent} ← ${n.inheritAgent}` : `agent: ${n.agent}`
  }
  return '起点'
}

/** def.nodes 缺 x/y（如 AI 经 workflow_create 建的定义）→ 网格兜底坐标。 */
export function nodePos(n: WorkflowNodeDef, index: number): { x: number; y: number } {
  if (typeof n.x === 'number' && typeof n.y === 'number') return { x: n.x, y: n.y }
  return { x: 60 + (index % 4) * 230, y: 60 + Math.floor(index / 4) * 130 }
}

/** 组装 def.save 的 payload（schemaVersion 归一 + 新建时空 id）。 */
export function buildSavePayload(d: WorkflowDefinition): WorkflowDefinition {
  return { ...d, schemaVersion: 1, id: d.id ?? '' }
}

// ─── 会话线上游扫描（与后端 NodeRunners.upstreamAgentDefinitions 同语义） ───

/**
 * 沿边反向找 {@link nodeId} 的可达祖先 AI 节点，收集它们已填的会话线名 →
 * 定义节点（拓扑序最早的持有者 =「新建那条会话线」的节点）。
 *
 * 规则与后端运行时解析严格一致（NodeRunners.upstreamAgentDefinitions）：
 * - 反向遍历按 visited 截断（工作流允许环，maxRuns 兜底）；
 * - 上游子集内做 Kahn 拓扑排序，同层按 def.nodes 列表序平局；
 *   环内残留按列表序附加（环上「定义节点」取列表序首个，语义近似）；
 * - 每个会话线名取拓扑序最早的持有节点。
 */
export function upstreamAgentDefinitions(
  def: WorkflowDefinition,
  nodeId: string,
): Map<string, WorkflowNodeDef> {
  const nodes = (def.nodes ?? []).filter(n => n && n.id)
  // 禁用边（enabled=false）不连通：与后端 NodeRunners.upstreamNodeIds 同口径——运行图
  // 摘除的边不参与上游闭包（经禁用边「可达」的会话线定义节点运行时实际到不了）
  const edges = (def.edges ?? []).filter(e => e && e.from && e.to && e.enabled !== false)
  const byId = new Map(nodes.map(n => [n.id, n]))
  const result = new Map<string, WorkflowNodeDef>()

  // ① 反向可达（不含自身）
  const incoming = new Map<string, string[]>()
  for (const e of edges) {
    const list = incoming.get(e.to) ?? []
    list.push(e.from)
    incoming.set(e.to, list)
  }
  const seen = new Set<string>()
  const stack = [...(incoming.get(nodeId) ?? [])]
  while (stack.length > 0) {
    const cur = stack.pop() as string
    if (seen.has(cur)) continue
    seen.add(cur)
    for (const prev of incoming.get(cur) ?? []) stack.push(prev)
  }
  if (seen.size === 0) return result

  // ② 上游子集拓扑序（Kahn + 列表序平局；环残留尾部附加）
  const index = new Map<string, number>()
  const subset: WorkflowNodeDef[] = []
  for (const n of nodes) {
    if (seen.has(n.id)) {
      index.set(n.id, subset.length)
      subset.push(n)
    }
  }
  const indegree = new Map<string, number>(subset.map(n => [n.id, 0]))
  for (const e of edges) {
    if (indegree.has(e.from) && indegree.has(e.to)) {
      indegree.set(e.to, (indegree.get(e.to) ?? 0) + 1)
    }
  }
  const ready = subset.filter(n => (indegree.get(n.id) ?? 0) === 0).map(n => n.id)
  const order: WorkflowNodeDef[] = []
  const emitted = new Set<string>()
  while (ready.length > 0) {
    const id = ready.shift() as string
    if (emitted.has(id)) continue
    emitted.add(id)
    const node = byId.get(id)
    if (node) order.push(node)
    for (const e of edges) {
      if (e.from !== id || !indegree.has(e.to)) continue
      const d = (indegree.get(e.to) ?? 0) - 1
      indegree.set(e.to, d)
      if (d === 0) {
        ready.push(e.to)
        ready.sort((a, b) => (index.get(a) ?? 0) - (index.get(b) ?? 0))
      }
    }
  }
  for (const n of subset) {
    if (!emitted.has(n.id)) order.push(n)
  }

  // ③ 拓扑序最早的持有者 = 定义节点
  for (const n of order) {
    if (n.type === 'ai' && n.agent && n.agent.trim() && !result.has(n.agent)) {
      result.set(n.agent, n)
    }
  }
  return result
}

/**
 * 沿 {@code inheritAgent} 链解析「源线根定义节点」（与后端 NodeRunners.inheritRoot 同
 * 语义）：继承线的 systemPrompt / 模型配置强制随根——编辑器只读回显用。节点无继承
 * 配置返回自身；解析不到上游定义节点或链成环（visited 截断）返回当前节点。
 */
export function inheritRoot(
  def: WorkflowDefinition,
  node: WorkflowNodeDef,
): WorkflowNodeDef {
  let cur = node
  const seen = new Set<string>()
  while (cur.inheritAgent && cur.inheritAgent.trim()) {
    if (seen.has(cur.id)) break
    seen.add(cur.id)
    const next = upstreamAgentDefinitions(def, cur.id).get(cur.inheritAgent.trim())
    if (!next) break
    cur = next
  }
  return cur
}

// ─── 节点启停（enabled=false）：禁用冲突预检（与后端 DefinitionValidator 同口径） ──

/** {{var}} 引用扫描（与后端 VAR_REF 同款正则）。 */
function referencedVars(text?: string | null): Set<string> {
  const refs = new Set<string>()
  if (!text) return refs
  const re = /\{\{\s*([A-Za-z0-9_-]+)\s*\}\}/g
  let m: RegExpExecArray | null
  while ((m = re.exec(text)) !== null) refs.add(m[1])
  return refs
}

/** 节点显示名（错误定位用）：name 缺省回退 id；name 与 id 不同时并注 id。 */
function labelOf(nodes: WorkflowNodeDef[], n?: WorkflowNodeDef | null): string {
  if (!n) return ''
  const name = (n.name ?? '').trim() || n.id
  return name === n.id ? name : `${name}(${n.id})`
}

/**
 * 禁用 {@link nodeId} 的下游引用冲突清单（空 = 可安全禁用）。与后端
 * DefinitionValidator.disabledNodeConflicts 同口径，供启停开关切换前本地预检
 * （保存链路仍由后端全量校验兜底）。
 *
 * 输出变量集（禁用即缺失）：出边 assigns 变量 ∪ askUser 的 answerVar ∪ 出边 input
 * 模板写入的派生变量（模板引用了前两者才级联计入）。豁免：变量存在其他启用写入源
 * （派生的边 input 变量允许跨源）。引用点：未禁用节点的 command/input 及其入边的
 * input 模板——排除 from 即本节点的边（派生级联已计入，不重复报）与节点自身。
 */
export function disabledConflicts(def: WorkflowDefinition, nodeId: string): string[] {
  const nodes = def.nodes ?? []
  const edges = def.edges ?? []
  const target = nodes.find(n => n && n.id === nodeId)
  if (!target) return []
  // ⓪ 贯通出边唯一性（与后端 DefinitionValidator.disabledNodeEdgeConflicts 同口径）：
  // 禁用节点只允许一条启用的出边——多条时先禁用（enabled:false）/删除多余出边
  const enabledOut = edges.filter(e => e && e.from === nodeId && e.enabled !== false)
  if (enabledOut.length > 1) {
    return [
      `禁用节点「${labelOf(nodes, target)}」有 ${enabledOut.length} 条启用的出边`
      + `（${enabledOut.map(e => `${e.id}→${e.to}`).join('、')}）——禁用节点只允许保留一条`
      + `贯通出边，请先禁用或删除多余出边，仅留一条`,
    ]
  }
  // ① 输出变量集（源头 + 派生级联一层）
  const ownOutputs = new Set<string>()
  for (const e of edges) {
    if (!e || e.from !== nodeId || e.enabled === false) continue
    for (const a of e.assigns ?? []) {
      if (a?.var && a.var.trim()) ownOutputs.add(a.var.trim())
    }
  }
  const answerVar = target.type === 'askUser' && target.answerVar?.trim()
    ? target.answerVar.trim()
    : null
  if (answerVar) ownOutputs.add(answerVar)
  const outputVars = new Set(ownOutputs)
  for (const e of edges) {
    if (!e || e.from !== nodeId || e.enabled === false || !e.input?.template) continue
    const refs = referencedVars(e.input.template)
    if ([...refs].some(v => ownOutputs.has(v))) {
      outputVars.add(e.input.var?.trim() || 'input')
    }
  }
  if (outputVars.size === 0) return []
  // ② 全图写入源表（var → 写入源节点集合；assigns/边 input=from,answerVar=节点自身；
  // 禁用边运行时摘除、不作为有效写入源）
  const writeSources = new Map<string, Set<string>>()
  const addSource = (raw: string | null | undefined, src: string) => {
    const key = (raw ?? '').trim()
    if (!key) return
    if (!writeSources.has(key)) writeSources.set(key, new Set())
    writeSources.get(key)!.add(src)
  }
  for (const n of nodes) {
    if (n?.type === 'askUser' && n.answerVar?.trim() && n.id) addSource(n.answerVar, n.id)
  }
  for (const e of edges) {
    if (!e || !e.from || e.enabled === false) continue
    for (const a of e.assigns ?? []) addSource(a?.var, e.from)
    if (e.input) addSource(e.input.var?.trim() || 'input', e.from)
  }
  const isDisabled = (id: string) => nodes.find(n => n?.id === id)?.enabled === false
  const label = (n?: WorkflowNodeDef | null): string => {
    if (!n) return nodeId
    const name = (n.name ?? '').trim() || n.id
    return name === n.id ? name : `${name}(${n.id})`
  }
  const targetLabel = label(target)
  const conflicts: string[] = []
  const check = (n: WorkflowNodeDef, field: string, text?: string | null) => {
    for (const v of referencedVars(text)) {
      if (!outputVars.has(v)) continue
      const sources = writeSources.get(v) ?? new Set<string>()
      const otherEnabled = [...sources].some(s => s !== nodeId && !isDisabled(s))
      if (otherEnabled) continue
      conflicts.push(
        `节点「${label(n)}」的 ${field} 引用了禁用后将缺失的输出变量 {{${v}}}`
        + `——请先禁用该下游节点，或保持「${targetLabel}」启用`,
      )
    }
  }
  for (const n of nodes) {
    if (!n?.id || n.enabled === false || n.id === nodeId) continue
    check(n, 'command', n.command)
    check(n, 'input', n.input)
    for (const e of edges) {
      if (!e || e.to !== n.id || e.from === nodeId || !e.input?.template) continue
      check(n, `入边 ${e.id} 的输入模板`, e.input.template)
    }
  }
  return conflicts
}

// ─── 组件 ─────────────────────────────────────────────────────────────────

export interface DefinitionEditorPanelProps {
  workspaceId: string
  definitionId?: string
  workerId?: string
}

export default function DefinitionEditorPanel({
  workspaceId,
  definitionId,
  workerId,
}: DefinitionEditorPanelProps) {
  ensureEditorStyles()
  const ui = getPluginContext().ui

  const [def, setDef] = React.useState<WorkflowDefinition | null>(null)
  const [loading, setLoading] = React.useState(true)
  const [loadError, setLoadError] = React.useState<string | null>(null)
  const [reloadNonce, setReloadNonce] = React.useState(0)
  const [saving, setSaving] = React.useState(false)
  const [saveError, setSaveError] = React.useState<string[] | null>(null)
  const [dirty, setDirty] = React.useState(false)
  const [selection, setSelection] = React.useState<CanvasSelection>(null)
  const [modelConfigs, setModelConfigs] = React.useState<WorkflowModelConfig[]>([])
  const viewportCenterRef = React.useRef<{ x: number; y: number } | null>(null)
  // ── 移动端抽屉（≤768px）：left=palette/变量/策略，right=属性面板。
  const isMobile = useIsMobile()
  const [mobileDrawer, setMobileDrawer] = React.useState<'none' | 'left' | 'right'>('none')
  // 桌面端左右栏显隐开关（工具栏「组件」「属性」按钮控制、各自独立）：默认全开
  // （与历史常驻布局一致）；全收时画布占满富余宽度。与移动端互斥抽屉状态分开持有，
  // 窗口跨 768px 断点拖动时两端状态互不污染。
  const [desktopPanels, setDesktopPanels] = React.useState({ left: true, right: true })
  // 属性面板页签：node=节点属性 / def=工作流属性。双击图元/palette 加节点/连线
  // 完成时切 node（单击选中不切）；def 页签常驻可达（选不选中都能查看/编辑定义级配置）。
  const [propTab, setPropTab] = React.useState<'node' | 'def'>('def')
  // 自动布局 nonce：自增驱动画布视口滚回原点（重排后新网格从原点铺开）。
  const [viewResetNonce, setViewResetNonce] = React.useState(0)

  // ── 加载：defGet（新建=空白定义）+ config.get 重拉（插件收不到 config.changed，每次打开重拉）。
  React.useEffect(() => {
    let cancelled = false
    const load = async () => {
      if (!workspaceId) {
        setLoadError('缺少 workspaceId（打开编辑器时未携带工作区参数）')
        setLoading(false)
        return
      }
      setLoading(true)
      setLoadError(null)
      try {
        let worker = workerId ?? ''
        if (!worker) {
          const ref = await resolveWorkspaceRef(workspaceId)
          if (ref) worker = ref.workerId
        }
        const [loaded, configs] = await Promise.all([
          definitionId
            ? workflowGateway.defGet(workspaceId, definitionId)
            : Promise.resolve<WorkflowDefinition | null>(null),
          (worker
            ? refreshModelConfigs(worker)
            : Promise.resolve<WorkflowModelConfig[]>([])).catch(() => [] as WorkflowModelConfig[]),
        ])
        if (cancelled) return
        setModelConfigs(configs)
        setDef(loaded ?? blankDefinition(workspaceId))
        setDirty(!loaded)
      } catch (err) {
        if (!cancelled) setLoadError(rpcErrorMessage(err))
      } finally {
        if (!cancelled) setLoading(false)
      }
    }
    void load()
    return () => {
      cancelled = true
    }
  }, [workspaceId, definitionId, workerId, reloadNonce])

  // ── 定义状态更新入口（统一置 dirty）。
  const updateDef = React.useCallback((updater: (d: WorkflowDefinition) => WorkflowDefinition) => {
    setDef(cur => (cur ? updater(cur) : cur))
    setDirty(true)
    setSaveError(null)
  }, [])

  // ── 选中入口（画布点选）：单击<b>只选中</b>（画布高亮）——不切属性页签、不弹
  // 属性面板/移动端抽屉；双击/双击 tap 走 handleOpenItem 打开属性。空白点按不清选
  // （选中保持高亮）；移动端空白 tap 收抽屉，选中保留。移动端与桌面端行为一致。
  const handleSelect = React.useCallback((sel: CanvasSelection) => {
    if (sel !== null) {
      setSelection(sel)
    } else if (isMobile) {
      setMobileDrawer('none') // 空白 tap 收抽屉（桌面无抽屉，无动作）
    }
  }, [isMobile])

  /**
   * 打开入口（画布双击/双击 tap，palette 加节点与连线完成同样走这里——创建后
   * 直接呈现属性便于补内容）：选中 + 切「节点属性」页签；移动端弹右抽屉；桌面端
   * 右栏被收起时自动重开（双击是明确的「看属性」意图，别让用户再找「属性」按钮）。
   */
  const handleOpenItem = React.useCallback((sel: CanvasSelection) => {
    if (sel === null) return
    setSelection(sel)
    setPropTab('node')
    if (isMobile) setMobileDrawer('right')
    else setDesktopPanels(p => (p.right ? p : { ...p, right: true }))
  }, [isMobile])

  const patchNode = React.useCallback((id: string, patch: Partial<WorkflowNodeDef>) => {
    updateDef(d => ({ ...d, nodes: (d.nodes ?? []).map(n => (n.id === id ? { ...n, ...patch } : n)) }))
  }, [updateDef])

  const patchEdge = React.useCallback((id: string, patch: Partial<WorkflowEdgeDef>) => {
    updateDef(d => ({ ...d, edges: (d.edges ?? []).map(e => (e.id === id ? { ...e, ...patch } : e)) }))
  }, [updateDef])

  // ── palette：新节点落画布可视中心 + 少量层叠偏移（id=wn_ 前端本地短 id）。
  const addNode = React.useCallback((type: 'command' | 'ai' | 'askUser') => {
    const center = viewportCenterRef.current ?? { x: 480, y: 340 }
    const id = localShortId('wn')
    updateDef(d => {
      const offset = ((d.nodes ?? []).length % 8) * 26
      const base: WorkflowNodeDef = {
        id,
        type,
        name: type === 'command' ? '新命令节点' : type === 'askUser' ? '新询问节点' : '新 AI 节点',
        x: center.x + offset,
        y: center.y + offset,
      }
      if (type === 'command') {
        base.command = ''
        base.timeoutMs = 60000
        base.maxRuns = 2
      } else {
        base.input = ''
        base.maxRuns = 2
        if (type === 'askUser') {
          base.options = ['选项 A', '选项 B']
        }
      }
      return { ...d, nodes: [...(d.nodes ?? []), base] }
    })
    handleOpenItem({ kind: 'node', id })
  }, [updateDef, handleOpenItem])

  // ── 连线（画布锚点拖出 → 目标节点）：去重/自环由画布命中测试排除，条件缺省 always。
  const createEdge = React.useCallback((from: string, to: string) => {
    const id = localShortId('we')
    updateDef(d => ({
      ...d,
      edges: [...(d.edges ?? []), { id, from, to, condition: { type: 'always' } }],
    }))
    handleOpenItem({ kind: 'edge', id })
  }, [updateDef, handleOpenItem])

  // ── 删除选中（节点连带引用它的边；start 节点禁删——校验器要求唯一 start）。
  const deleteSelection = React.useCallback(() => {
    if (!selection) return
    if (selection.kind === 'node') {
      const node = (def?.nodes ?? []).find(n => n.id === selection.id)
      if (!node) return
      if (node.type === 'start') {
        ui.showToast('开始节点不可删除（每个定义有且仅有一个 start）', 'warning')
        return
      }
      updateDef(d => ({
        ...d,
        nodes: (d.nodes ?? []).filter(n => n.id !== selection.id),
        edges: (d.edges ?? []).filter(e => e.from !== selection.id && e.to !== selection.id),
      }))
    } else {
      updateDef(d => ({ ...d, edges: (d.edges ?? []).filter(e => e.id !== selection.id) }))
    }
    // 显式清选（handleSelect 对 null 不再清选）：选中项已删，面板随之卸载。
    setSelection(null)
    setMobileDrawer('none')
  }, [selection, def, updateDef, ui])

  // Delete 键删除（输入控件聚焦时不拦截）；用 ref 防闭包过期。
  const deleteRef = React.useRef<() => void>(() => {})
  deleteRef.current = deleteSelection
  React.useEffect(() => {
    const onKey = (e: KeyboardEvent) => {
      if (e.key !== 'Delete') return
      const t = e.target as HTMLElement | null
      if (t && (t.tagName === 'INPUT' || t.tagName === 'TEXTAREA' || t.tagName === 'SELECT' || t.isContentEditable)) return
      deleteRef.current()
    }
    window.addEventListener('keydown', onKey)
    return () => window.removeEventListener('keydown', onKey)
  }, [])

  // ── 保存（def.save；校验错误逐项展示——BAD_PARAMS 的「; 」join 拆回列表）。
  const handleSave = React.useCallback(async () => {
    if (!def || !workspaceId || saving) return
    setSaving(true)
    setSaveError(null)
    try {
      const { id } = await workflowGateway.defSave(workspaceId, buildSavePayload(def))
      const isNew = !def.id
      setDef(cur => (cur ? { ...cur, id, workspaceId } : cur))
      setDirty(false)
      ui.showToast(isNew ? `工作流已创建：${id}` : '工作流定义已保存', 'success')
    } catch (err) {
      if (err instanceof WorkflowValidationError) {
        setSaveError(err.items)
      } else {
        setSaveError([rpcErrorMessage(err)])
      }
    } finally {
      setSaving(false)
    }
  }, [def, workspaceId, saving, ui])

  // ── 自动布局（工具栏按钮）：Sugiyama 简化分层（算法见 canvas/autoLayout.ts）。
  //    结果经 updateDef 一次性写回全部节点 x/y——与手工拖拽同一条定义更新链
  //    （dirty/保存语义一致），节点其余字段与定义其它部分不动；视口带回原点。
  const handleAutoLayout = React.useCallback(() => {
    if (!def) return
    const nodeCount = (def.nodes ?? []).length
    if (nodeCount === 0) {
      ui.showToast('定义中没有节点，无需布局', 'info')
      return
    }
    const layout = computeAutoLayout(def)
    updateDef(d => ({
      ...d,
      nodes: (d.nodes ?? []).map(n => {
        const p = layout.positions.get(n.id)
        return p ? { ...n, x: Math.round(p.x), y: Math.round(p.y) } : n
      }),
    }))
    setViewResetNonce(n => n + 1)
    const parts = [`${nodeCount} 个节点排为 ${layout.layerCount} 层`]
    if (layout.backEdgeCount > 0) parts.push(`${layout.backEdgeCount} 条回边留作回线`)
    if (layout.orphanCount > 0) parts.push(`孤立节点 ${layout.orphanCount} 个集中在下方`)
    ui.showToast(`已自动布局：${parts.join('；')}（可继续手工微调，保存后持久化）`, 'success')
  }, [def, ui, updateDef])

  // ── 画布视图模型组装（缺坐标兜底 + 副标题 + 条件短标签）。
  const canvasNodes: CanvasNodeView[] = React.useMemo(() => {
    return (def?.nodes ?? []).map((n, i) => {
      const pos = nodePos(n, i)
      return {
        id: n.id,
        type: n.type,
        name: n.name,
        x: pos.x,
        y: pos.y,
        subtitle: nodeSubtitle(n),
        joinMode: n.joinMode,
        disabled: n.enabled === false,
      }
    })
  }, [def])

  const canvasEdges: CanvasEdgeView[] = React.useMemo(() => {
    return (def?.edges ?? []).map(e => {
      const cl = conditionLabel(e.condition)
      const dl = edgeDataLabel(e)
      return {
        id: e.id,
        from: e.from,
        to: e.to,
        // 条件 + 数据流合并单标签槽：如「不含 PASS → bReport ⇢ input」
        conditionLabel: [cl, dl].filter(s => s !== '').join(' ') || undefined,
        disabled: e.enabled === false,
      }
    })
  }, [def])

  const selectedNode = selection?.kind === 'node' ? (def?.nodes ?? []).find(n => n.id === selection.id) ?? null : null
  const selectedEdge = selection?.kind === 'edge' ? (def?.edges ?? []).find(e => e.id === selection.id) ?? null : null

  // ── 渲染分支：加载/错误态。
  if (loading) {
    return (
      <div className="wf-editor-root">
        <div className="wf-editor-center"><span>正在加载工作流定义…</span></div>
      </div>
    )
  }
  if (loadError) {
    return (
      <div className="wf-editor-root">
        <div className="wf-editor-center">
          <span>加载失败：{loadError}</span>
          <button className="wf-editor-btn" onClick={() => setReloadNonce(n => n + 1)}>重试</button>
        </div>
      </div>
    )
  }
  if (!def) return <div className="wf-editor-root" />

  // 属性面板顶部页签：「节点属性 / 工作流属性」二选一切换（替代原头部行 + ×）。
  // 节点页签无选中时提示先在画布双击节点/边；def 页签常驻可达。边选中时挂「节点
  // 属性」页签下显示边条件编辑（节点/边同属图元属性）。
  const propTabs = (
    <div className="wf-editor-tabs" role="tablist">
      <button
        type="button"
        role="tab"
        aria-selected={propTab === 'node'}
        className={`wf-editor-tab${propTab === 'node' ? ' wf-editor-tab--active' : ''}`}
        onClick={() => setPropTab('node')}
      >
        节点属性
      </button>
      <button
        type="button"
        role="tab"
        aria-selected={propTab === 'def'}
        className={`wf-editor-tab${propTab === 'def' ? ' wf-editor-tab--active' : ''}`}
        onClick={() => setPropTab('def')}
      >
        工作流属性
      </button>
    </div>
  )
  const showNodePane = propTab === 'node' && (selectedNode || selectedEdge)

  // 「组件/属性」工具栏开关激活态 + 左右栏渲染开关（两端通用，桌面/移动各取所需）：
  // 桌面 = desktopPanels（常驻栏显隐）；移动 = 互斥抽屉开合（左栏常挂载——抽屉
  // transform 滑入动画需要元素常在 DOM）。
  const paletteOn = isMobile ? mobileDrawer === 'left' : desktopPanels.left
  const propsOn = isMobile ? mobileDrawer === 'right' : desktopPanels.right
  const showLeftPanel = isMobile || desktopPanels.left
  const showRightPanel = isMobile ? mobileDrawer === 'right' : desktopPanels.right

  return (
    <div className="wf-editor-root">
      {/* ── 顶部工具栏：id 标签 / 工作流名（弹性压缩、不溢出）/ dirty ● / 保存。
          工作流名占位在原「自动布局」位置（属性按钮左侧）；按钮永不挤没——
          名称 min-width:0 + 收缩到 0 + 省略号截断（不显示「截断…」字样）。 ── */}
      <div className="wf-editor-toolbar">
        <span
          className="wf-editor-toolbar-label"
          style={{ color: 'var(--text-faint, #525c6a)', fontSize: 12 }}
        >
          {definitionId ?? '新建定义'}
        </span>
        {dirty ? <span title="有未保存更改" style={{ color: 'var(--accent-amber, #f7bd54)' }}>●</span> : null}
        <span
          className="wf-editor-toolbar-name"
          title={def.name}
        >
          {def.name}
        </span>
        {/* 「组件/属性」面板开关（两端通用）：桌面=常驻左右栏各自显隐（可同收，
            全收时画布占满）；移动=互斥抽屉切换。激活态 wf-editor-btn--on 轻高亮——
            按钮语义是「状态开关」而非主操作，不与 primary 保存按钮抢视觉层级。 */}
        <button
          type="button"
          className={`wf-editor-btn${paletteOn ? ' wf-editor-btn--on' : ''}`}
          aria-pressed={paletteOn}
          title={isMobile ? '节点组件（抽屉）' : '显示/隐藏组件面板（添加节点）'}
          onClick={() => (isMobile
            ? setMobileDrawer(d => (d === 'left' ? 'none' : 'left'))
            : setDesktopPanels(p => ({ ...p, left: !p.left })))}
        >
          组件
        </button>
        <button
          type="button"
          className={`wf-editor-btn${propsOn ? ' wf-editor-btn--on' : ''}`}
          aria-pressed={propsOn}
          title={isMobile ? '属性面板：节点属性 / 工作流属性 两页签切换' : '显示/隐藏属性面板（节点属性 / 工作流属性）'}
          onClick={() => (isMobile
            ? setMobileDrawer(d => (d === 'right' ? 'none' : 'right'))
            : setDesktopPanels(p => ({ ...p, right: !p.right })))}
        >
          属性
        </button>
        <button className="wf-editor-btn wf-editor-btn-primary" onClick={() => void handleSave()} disabled={saving}>
          {saving ? '保存中…' : '保存'}
        </button>
      </div>

      {/* ── 校验错误列表（后端逐项） ── */}
      {saveError && saveError.length > 0 ? (
        <div className="wf-editor-errors">
          <div style={{ fontWeight: 600 }}>保存被拒绝（{saveError.length} 项，修正后重试）：</div>
          <ul>
            {saveError.map((it, i) => (
              <li key={i}>{it}</li>
            ))}
          </ul>
        </div>
      ) : null}

      <div className="wf-editor-body">
        {/* ── 移动端抽屉遮罩 ── */}
        {isMobile && mobileDrawer !== 'none' ? (
          <div className="wf-editor-mask" onClick={() => setMobileDrawer('none')} />
        ) : null}

        {/* ── 左栏：组件面板（仅节点组件；变量/策略在右栏「工作流属性」；移动端=左抽屉）。
            桌面按 desktopPanels.left 显隐（「组件」按钮开关）；移动端保持常挂载
            （抽屉 transform 滑入动画需要元素常在 DOM）。 ── */}
        {showLeftPanel ? (
        <div className={`wf-editor-left${isMobile && mobileDrawer === 'left' ? ' wf-editor-drawer--open' : ''}`}>
          {isMobile ? (
            <button type="button" className="wf-editor-drawer-close" title="收起面板" onClick={() => setMobileDrawer('none')}>
              <CloseIcon size={16} />
            </button>
          ) : null}
          <div style={{ fontSize: 11.5, color: 'var(--text-muted, #6f7a8b)' }}>添加节点</div>
          <button className="wf-editor-palette-btn" onClick={() => addNode('command')} title="添加命令节点">
            <CommandNodeIcon size={15} /> 命令节点
          </button>
          <button className="wf-editor-palette-btn" onClick={() => addNode('ai')} title="添加 AI 节点">
            <AiNodeIcon size={15} /> AI 节点
          </button>
          <button className="wf-editor-palette-btn" onClick={() => addNode('askUser')} title="添加询问用户节点（运行时挂起等用户作答）">
            <AskUserNodeIcon size={15} /> 询问用户
          </button>
          <div className="wf-editor-hint" style={{ display: 'flex', alignItems: 'center', gap: 5 }}>
            <StartNodeIcon size={13} /> 开始节点唯一（新建自带）
          </div>
          <div className="wf-editor-hint">变量与工作流配置在属性面板「工作流属性」页签。</div>
        </div>
        ) : null}

        {/* ── 中栏：画布 ── */}
        <div className="wf-editor-mid">
          <div className="wf-editor-canvas-wrap">
            <WorkflowCanvas
              nodes={canvasNodes}
              edges={canvasEdges}
              mode="edit"
              selection={selection}
              onSelect={handleSelect}
              onOpenItem={handleOpenItem}
              onNodeMove={(id, x, y) => patchNode(id, { x, y })}
              onCreateEdge={createEdge}
              viewportCenterRef={viewportCenterRef}
              resetViewNonce={viewResetNonce}
              style={{ position: 'absolute', inset: 0 }}
            />
          </div>
        </div>

        {/* ── 右栏：属性面板（桌面按 desktopPanels.right 显隐——「属性」按钮开关；
            移动端=右滑抽屉，仅抽屉打开时挂载）。顶部页签二选一：「节点属性」
            （双击节点/边打开→节点字段/边条件编辑；无选中→引导去画布双击）/
            「工作流属性」（名称/描述/运行变量/主 agent 配置/出错策略/自动布局，
            常驻可达）。单击画布图元仅选中不切页签；双击打开（右栏收起时自动重开）；
            空白点按不清选。 ── */}
        {showRightPanel ? (
          <div className={`wf-editor-right${isMobile && mobileDrawer === 'right' ? ' wf-editor-drawer--open' : ''}`}>
            {propTabs}
            {showNodePane ? (
              selectedNode ? (
                <NodePropertySection
                  node={selectedNode}
                  def={def}
                  modelConfigs={modelConfigs}
                  patchNode={patchNode}
                  updateDef={updateDef}
                  onDelete={deleteSelection}
                />
              ) : selectedEdge ? (
                <EdgePropertySection
                  edge={selectedEdge}
                  def={def}
                  patchEdge={patchEdge}
                  onDelete={deleteSelection}
                />
              ) : null
            ) : propTab === 'node' ? (
              <div className="wf-editor-prop">
                <p className="wf-editor-hint">
                  未选中节点/边——在画布<b>双击</b>节点或连线打开其属性（单击仅选中）；或切到「工作流属性」编辑定义级配置。
                </p>
              </div>
            ) : (
              <WorkflowPropertySection
                def={def}
                definitionId={definitionId}
                modelConfigs={modelConfigs}
                updateDef={updateDef}
                onAutoLayout={handleAutoLayout}
              />
            )}
          </div>
        ) : null}
      </div>
    </div>
  )
}

// ─── 右栏：工作流属性（未选中节点/边时的默认视图——定义级配置集中地） ──────

/**
 * 定义级配置视图：「工作流属性」页签内容——名称/描述/运行变量/主 agent 配置/
 * 出错策略/自动布局。页签切换由外层 propTabs 驱动（不再依赖选中态顶替）。
 */
function WorkflowPropertySection({
  def,
  definitionId,
  modelConfigs,
  updateDef,
  onAutoLayout,
}: {
  def: WorkflowDefinition
  definitionId?: string
  modelConfigs: WorkflowModelConfig[]
  updateDef: (updater: (d: WorkflowDefinition) => WorkflowDefinition) => void
  onAutoLayout: () => void
}) {
  const onErrorValue: WorkflowOnError = def.onError ?? 'supervisor'
  return (
    <div className="wf-editor-prop">
      <div className="wf-editor-prop-head">
        <div className="wf-editor-prop-head-main">
          <p className="wf-editor-prop-title">工作流属性</p>
          <p className="wf-editor-prop-sub">
            {def.id ? `id: ${def.id}` : definitionId ? `id: ${definitionId}` : '未保存——保存后分配 id'}
          </p>
        </div>
      </div>
      <div className="wf-editor-field">
        <FieldLabel name="名称" />
        <input
          className="wf-editor-input"
          value={def.name}
          placeholder="工作流名称"
          onChange={e => updateDef(d => ({ ...d, name: e.target.value }))}
        />
      </div>
      <div className="wf-editor-field">
        <FieldLabel name="描述" note="可选" />
        <input
          className="wf-editor-input"
          value={def.description ?? ''}
          placeholder="描述（可选）"
          onChange={e => updateDef(d => ({ ...d, description: e.target.value }))}
        />
      </div>
      <VariablesSection def={def} updateDef={updateDef} />
      <AgentConfigSection def={def} modelConfigs={modelConfigs} updateDef={updateDef} />
      <PolicySection def={def} onErrorValue={onErrorValue} modelConfigs={modelConfigs} updateDef={updateDef} />
      {/* 画布排版（原顶部工具栏按钮迁入）：节点坐标属定义级配置的一部分。 */}
      <div className="wf-editor-field">
        <FieldLabel name="画布排版" note="按图结构一键分层排布，重写全部节点坐标" />
        <button type="button" className="wf-editor-btn wf-editor-btn-block" onClick={onAutoLayout} title="回指边留作回线、孤立节点靠右；可继续手工微调">
          <AutoLayoutIcon size={14} /> 自动布局
        </button>
      </div>
    </div>
  )
}

// ─── 属性面板折叠区：运行变量 / 主 agent 配置 / 出错策略（工作流属性视图内） ──

/**
 * 属性表单字段名（经典表单布局）：第一行=属性名（高亮可扫读），第二行=补充说明
 * （可选，弱化色），控件另起一行由调用方紧随其后渲染。
 */
function FieldLabel({ name, note, icon }: { name: React.ReactNode; note?: React.ReactNode; icon?: React.ReactNode }) {
  return (
    <label className="wf-editor-label">
      <span className="wf-editor-label-name">
        {icon}
        {name}
      </span>
      {note ? <span className="wf-editor-label-note">{note}</span> : null}
    </label>
  )
}

function Section({
  icon,
  title,
  count,
  defaultOpen,
  children,
}: React.PropsWithChildren<{ icon: React.ReactNode; title: string; count?: number; defaultOpen?: boolean }>) {
  const [open, setOpen] = React.useState(defaultOpen ?? false)
  return (
    <div className="wf-editor-section">
      <button className="wf-editor-section-head" onClick={() => setOpen(o => !o)}>
        {icon}
        <span style={{ flex: 1 }}>{title}</span>
        {typeof count === 'number' ? (
          <span style={{ color: 'var(--text-faint, #525c6a)' }}>{count}</span>
        ) : null}
        <span style={{ fontSize: 10 }}>{open ? '▾' : '▸'}</span>
      </button>
      {open ? <div className="wf-editor-section-body">{children}</div> : null}
    </div>
  )
}

function VariablesSection({
  def,
  updateDef,
}: {
  def: WorkflowDefinition
  updateDef: (updater: (d: WorkflowDefinition) => WorkflowDefinition) => void
}) {
  const vars = def.variables ?? []
  const patch = (i: number, patch: Partial<WorkflowVariableDef>) => {
    updateDef(d => ({ ...d, variables: (d.variables ?? []).map((v, j) => (j === i ? { ...v, ...patch } : v)) }))
  }
  const add = () => {
    updateDef(d => ({
      ...d,
      variables: [...(d.variables ?? []), { name: '', label: '', required: false, defaultValue: '', description: '' }],
    }))
  }
  const remove = (i: number) => {
    updateDef(d => ({ ...d, variables: (d.variables ?? []).filter((_, j) => j !== i) }))
  }
  return (
    <Section icon={<VariableIcon size={14} />} title="运行变量" count={vars.length} defaultOpen>
      {vars.length === 0 ? <p className="wf-editor-hint">未声明变量。command 与 input 支持 {'{{变量名}}'} 渲染。</p> : null}
      {vars.map((v, i) => (
        <div className="wf-editor-card" key={i}>
          <div className="wf-editor-card-head">
            <span className="wf-editor-card-title">{v.name || `变量 ${i + 1}`}</span>
            <button className="wf-editor-icon-btn" title="删除变量" onClick={() => remove(i)}>
              <DeleteIcon size={13} />
            </button>
          </div>
          <div className="wf-editor-field">
            <FieldLabel name="name" note={'模板里的 {{变量名}}'} />
            <input
              className="wf-editor-input"
              value={v.name ?? ''}
              placeholder="novelName"
              onChange={e => patch(i, { name: e.target.value })}
            />
          </div>
          <div className="wf-editor-field">
            <FieldLabel name="label" note="运行表单显示名" />
            <input
              className="wf-editor-input"
              value={v.label ?? ''}
              placeholder="小说名"
              onChange={e => patch(i, { label: e.target.value })}
            />
          </div>
          <div className="wf-editor-field">
            <FieldLabel name="defaultValue" note="默认值（可留空）" />
            <input
              className="wf-editor-input"
              value={v.defaultValue ?? ''}
              placeholder="默认值"
              onChange={e => patch(i, { defaultValue: e.target.value })}
            />
          </div>
          <div className="wf-editor-field">
            <FieldLabel name="description" note="说明（可留空）" />
            <input
              className="wf-editor-input"
              value={v.description ?? ''}
              placeholder="给填写者的提示"
              onChange={e => patch(i, { description: e.target.value })}
            />
          </div>
          <label className="wf-editor-check">
            <input
              type="checkbox"
              checked={v.required === true}
              onChange={e => patch(i, { required: e.target.checked })}
            />
            必填
          </label>
        </div>
      ))}
      <button className="wf-editor-btn" onClick={add}>
        <PlusIcon size={12} /> 添加变量
      </button>
    </Section>
  )
}

// ─── 属性面板折叠区：主 agent 配置（AI 节点未配置时的统一 fallback） ──────

/** 主 agent 模型配置（定义级 agentConfigId）：AI 节点取值链 节点 → 本配置 → 系统默认。 */
function AgentConfigSection({
  def,
  modelConfigs,
  updateDef,
}: {
  def: WorkflowDefinition
  modelConfigs: WorkflowModelConfig[]
  updateDef: (updater: (d: WorkflowDefinition) => WorkflowDefinition) => void
}) {
  return (
    <Section icon={<AgentIcon size={14} />} title="主 agent 配置">
      <div className="wf-editor-field">
        <FieldLabel name="agentConfigId" note="AI 节点未配置模型时统一使用" />
        <select
          className="wf-editor-select"
          value={def.agentConfigId ?? ''}
          onChange={e => updateDef(d => ({ ...d, agentConfigId: e.target.value || null }))}
        >
          <option value="">（系统默认模型）</option>
          {modelConfigs.map(c => (
            <option key={c.configId} value={c.configId}>{modelConfigOptionLabel(c)}</option>
          ))}
          {def.agentConfigId && !modelConfigs.some(c => c.configId === def.agentConfigId) ? (
            <option value={def.agentConfigId}>{def.agentConfigId}（缺失）</option>
          ) : null}
        </select>
      </div>
      <p className="wf-editor-hint">
        AI 节点模型取值优先级：节点「模型配置」（仅新建会话线时可配）→ 此处 → 系统默认；
        延续会话线的节点不单独配模型，统一走此处。
      </p>
    </Section>
  )
}

// ─── 属性面板折叠区：onError 策略 + supervisor 配置 ───────────────────────

function PolicySection({
  def,
  onErrorValue,
  modelConfigs,
  updateDef,
}: {
  def: WorkflowDefinition
  onErrorValue: WorkflowOnError
  modelConfigs: WorkflowModelConfig[]
  updateDef: (updater: (d: WorkflowDefinition) => WorkflowDefinition) => void
}) {
  const setSupervisor = (patch: { modelConfigId?: string | null; systemPrompt?: string | null }) => {
    updateDef(d => ({
      ...d,
      supervisor: { ...(d.supervisor ?? {}), ...patch },
    }))
  }
  return (
    <Section icon={<SettingsIcon size={14} />} title="出错策略与督导">
      <div className="wf-editor-field">
        <FieldLabel name="onError" note="出错时的处置策略（默认 supervisor）" />
        <select
          className="wf-editor-select"
          value={onErrorValue}
          onChange={e => updateDef(d => ({ ...d, onError: e.target.value as WorkflowOnError }))}
        >
          <option value="fail">fail · 实例直接失败</option>
          <option value="supervisor">supervisor · 督导 agent 介入</option>
          <option value="askUser">askUser · 挂起等待用户决策</option>
        </select>
      </div>
      {onErrorValue === 'supervisor' ? (
        <>
          <div className="wf-editor-field">
            <FieldLabel name="督导模型配置" icon={<SupervisorIcon size={12} />} />
            <select
              className="wf-editor-select"
              value={def.supervisor?.modelConfigId ?? ''}
              onChange={e => setSupervisor({ modelConfigId: e.target.value || null })}
            >
              <option value="">（系统默认模型）</option>
              {modelConfigs.map(c => (
                <option key={c.configId} value={c.configId}>{modelConfigOptionLabel(c)}</option>
              ))}
              {def.supervisor?.modelConfigId && !modelConfigs.some(c => c.configId === def.supervisor?.modelConfigId) ? (
                <option value={def.supervisor.modelConfigId}>{def.supervisor.modelConfigId}（缺失）</option>
              ) : null}
            </select>
          </div>
          <div className="wf-editor-field">
            <FieldLabel name="督导 system prompt" note="空 = 默认模板" />
            <ResizableTextarea
              className="wf-editor-textarea"
              minHeight={56}
              value={def.supervisor?.systemPrompt ?? ''}
              placeholder="你是工作流督导 agent：只输出 JSON 决策……"
              onChange={e => setSupervisor({ systemPrompt: e.target.value || null })}
            />
          </div>
        </>
      ) : (
        <p className="wf-editor-hint">当前策略不消费督导配置。</p>
      )}
    </Section>
  )
}

// ─── 右栏：节点属性（类型特定字段） ───────────────────────────────────────

function NodePropertySection({
  node,
  def,
  modelConfigs,
  patchNode,
  updateDef,
  onDelete,
}: {
  node: WorkflowNodeDef
  def: WorkflowDefinition
  modelConfigs: WorkflowModelConfig[]
  patchNode: (id: string, patch: Partial<WorkflowNodeDef>) => void
  updateDef: (updater: (d: WorkflowDefinition) => WorkflowDefinition) => void
  onDelete: () => void
}) {
  const ui = getPluginContext().ui

  /** 上游会话线扫描（候选下拉 + 引用回显）：与后端运行时解析同语义。 */
  const upstreamAgents = React.useMemo(
    () => upstreamAgentDefinitions(def, node.id),
    [def, node.id],
  )
  /** 引用模式：agent 名由「上游别的节点」定义（systemPrompt 只读回显，不存本节点）。
   *  环/回指边会把本节点圈进自己的上游集合（upstreamAgentDefinitions 反向可达
   *  含自身）——持有者仍是本节点时不算引用：本节点就是该会话线的定义节点，
   *  走新建/定义分支（模型配置字段照常出现），下拉里也不给它「引用自己」的选项。 */
  const holder = node.agent ? upstreamAgents.get(node.agent) ?? null : null
  const referencing = !!node.agent && !!holder && holder.id !== node.id
  const definingNode = referencing ? holder : null

  /** 条件可见性：仅当节点有出边时提示条件在边上编辑。 */
  const outEdges = (def.edges ?? []).filter(e => e.from === node.id)

  return (
    <div className="wf-editor-prop">
      <div className="wf-editor-field">
        <div className="wf-editor-type-row">
          <span className={`wf-editor-type-badge wf-editor-type-badge--${node.type}`}>
            {node.type === 'ai' ? 'AI' : node.type === 'command' ? '命令' : node.type === 'askUser' ? '询问' : '开始'}
          </span>
        </div>
        <FieldLabel name="节点名称" />
        <input
          className="wf-editor-input"
          value={node.name}
          placeholder="节点名"
          onChange={e => patchNode(node.id, { name: e.target.value })}
        />
      </div>

      {/* ── 运行状态（启停开关；start 不可禁用——流程起点唯一）：
          禁用前本地预检下游引用冲突（与后端 DefinitionValidator 同口径）——输出
          变量被未禁用下游节点引用时阻止切换并逐项提示，保存链路后端仍兜底。 ── */}
      {node.type !== 'start' ? (
        <div className="wf-editor-field">
          <FieldLabel name="运行状态" note="禁用的节点运行时跳过不执行，沿贯通出边继续下游" />
          <label className="wf-editor-check">
            <input
              type="checkbox"
              checked={node.enabled === false}
              onChange={e => {
                if (!e.target.checked) {
                  patchNode(node.id, { enabled: null }) // 恢复启用（NON_NULL 落盘不带该键）
                  return
                }
                const conflicts = disabledConflicts(def, node.id)
                if (conflicts.length > 0) {
                  ui.showToast(
                    conflicts.length === 1
                      ? `无法禁用：${conflicts[0]}`
                      : `无法禁用（${conflicts.length} 项冲突）：${conflicts[0]}`,
                    'warning',
                  )
                  return
                }
                patchNode(node.id, { enabled: false })
              }}
            />
            禁用该节点（画布半透明 + 角标；运行时跳过）
          </label>
          <p className="wf-editor-hint">
            禁用后该节点跳过不执行、仅沿<b>一条贯通出边</b>继续下游（启用的出边必须至多一条，
            多余出边先在边上关闭启用）；输出（出边赋值变量 / 询问节点的答案变量 / 派生的边输入变量）
            不再产生——已被下游引用时须先禁用下游节点。
          </p>
        </div>
      ) : null}

      {/* ── 命令节点 ── */}
      {node.type === 'command' ? (
        <>
          <div className="wf-editor-field">
            <FieldLabel name="command" note={'shell 执行；支持 {{变量}} 渲染'} />
            <ResizableTextarea
              className="wf-editor-textarea"
              value={node.command ?? ''}
              placeholder={'mkdir -p out/{{novelName}}'}
              onChange={e => patchNode(node.id, { command: e.target.value })}
            />
          </div>
          <div className="wf-editor-field">
            <FieldLabel name="timeoutMs" note="超时毫秒（仅命令节点）" />
            <input
              className="wf-editor-input"
              type="number"
              min={1}
              value={node.timeoutMs ?? 60000}
              onChange={e => patchNode(node.id, { timeoutMs: e.target.value ? Number(e.target.value) : null })}
            />
          </div>
          <div className="wf-editor-field">
            <FieldLabel name="maxRuns" note="循环上限 1-10" />
            <input
              className="wf-editor-input"
              type="number"
              min={1}
              max={10}
              value={node.maxRuns ?? 2}
              onChange={e => patchNode(node.id, { maxRuns: e.target.value ? Number(e.target.value) : null })}
            />
          </div>
        </>
      ) : null}

      {/* ── AI 节点 ── */}
      {node.type === 'ai' ? (
        <>
          <div className="wf-editor-field">
            <FieldLabel name="input 输入模板" note={'支持 {{变量}} 渲染'} />
            {/* 简单 textarea：不再经宿主 RichComposer/@ 引用注入胶囊（历史上已存
                opaque token 的模板原样可编辑，运行时渲染语义不变）。 */}
            <ResizableTextarea
              className="wf-editor-textarea"
              value={node.input ?? ''}
              placeholder="AI 节点输入模板……"
              onChange={e => patchNode(node.id, { input: e.target.value })}
            />
          </div>
          <div className="wf-editor-field">
            <FieldLabel name="会话线（agent）" note="延续上游已有会话线，或在本节点新建" />
            <select
              className="wf-editor-select"
              value={referencing ? node.agent ?? '' : NEW_LINE_VALUE}
              onChange={e => {
                if (e.target.value === NEW_LINE_VALUE) {
                  // 切回新建模式：清名（systemPrompt 留给用户重填；引用值不落本节点）；
                  // 继承标记一并清（新建模式下重新选择，避免隐藏字段残留悄悄生效）
                  patchNode(node.id, { agent: '', inheritAgent: null })
                } else {
                  // 引用上游会话线：不存 systemPrompt 副本（定义节点是唯一事实源）；
                  // modelConfigId / inheritAgent 一并清空——引用节点不可另配模型或分叉
                  //（UI 不出现该字段），防止字段隐藏后残留值在运行时悄悄生效
                  patchNode(node.id, { agent: e.target.value, systemPrompt: null, modelConfigId: null, inheritAgent: null })
                }
              }}
            >
              <option value={NEW_LINE_VALUE}>＋ 新建会话线…</option>
              {[...upstreamAgents.entries()]
                // 本节点自己持有的会话线不列为引用候选（它就是定义节点）
                .filter(([name, lineHolder]) => lineHolder.id !== node.id)
                .map(([name, defNode]) => (
                  <option key={name} value={name}>
                    {name} · {defNode.name || defNode.id}
                  </option>
                ))}
            </select>
            {upstreamAgents.size === 0 ? (
              <p className="wf-editor-hint">上游暂无已建立的会话线——在本节点新建一条，下游节点即可延续。</p>
            ) : null}
          </div>
          {referencing ? (
            <>
              {SHOW_NODE_SYSTEM_PROMPT ? (
                <>
                  <div className="wf-editor-field">
                    <FieldLabel name="system prompt" note={`来自定义节点「${definingNode?.name || definingNode?.id || node.agent}」，只读`} />
                    <ResizableTextarea
                      className="wf-editor-textarea"
                      minHeight={56}
                      style={{ opacity: 0.85 }}
                      value={definingNode?.systemPrompt ?? ''}
                      placeholder="（定义节点未填写 system prompt）"
                      readOnly
                    />
                  </div>
                  <p className="wf-editor-hint">
                    要修改系统提示词，请在画布选中上游定义节点「{definingNode?.name || definingNode?.id || node.agent}」。
                  </p>
                </>
              ) : null}
              <p className="wf-editor-hint">
                延续会话线的节点延用定义节点「{definingNode?.name || definingNode?.id || node.agent}」的模型配置（定义节点未配则跟随「主 agent 配置」）；需要不同模型请改用「＋ 新建会话线…」。
              </p>
            </>
          ) : (
            <>
              <div className="wf-editor-field">
                <FieldLabel name="新会话线名" note="本节点成为该会话线的定义节点，下游可延续" />
                <input
                  className="wf-editor-input"
                  value={node.agent ?? ''}
                  placeholder="如 writer"
                  onChange={e => patchNode(node.id, { agent: e.target.value })}
                />
              </div>
              {/* 会话分叉（fork）：继承上游线当前会话（首次运行物化进本线档案，fork-once
                  此后独立增长）。候选=上游已有会话线（排除自身 agent 名）。继承后
                  systemPrompt / 模型配置强制随源线根（保前缀缓存），UI 只读回显。 */}
              {upstreamAgents.size > 0 ? (
                <div className="wf-editor-field">
                  <FieldLabel name="继承会话（fork）" note="可选；首跑复制上游线上下文，此后独立增长" />
                  <select
                    className="wf-editor-select"
                    value={node.inheritAgent ?? ''}
                    onChange={e => {
                      const v = e.target.value || null
                      // 选中继承：清 systemPrompt / 模型（强制随源线根，残留值不生效）
                      patchNode(node.id, {
                        inheritAgent: v,
                        systemPrompt: v ? null : node.systemPrompt,
                        modelConfigId: v ? null : node.modelConfigId,
                      })
                    }}
                  >
                    <option value="">（不继承，全新会话）</option>
                    {[...upstreamAgents.entries()]
                      .filter(([name]) => name !== (node.agent ?? '').trim())
                      .map(([name, lineHolder]) => (
                        <option key={name} value={name}>
                          {name} · {lineHolder.name || lineHolder.id}
                        </option>
                      ))}
                  </select>
                  {node.inheritAgent ? (
                    <p className="wf-editor-hint">
                      首次运行将把「{node.inheritAgent}」的当前会话复制进本线（此后独立增长、互不回流）；
                      system prompt 与模型强制随源线根「{inheritRoot(def, node).name || inheritRoot(def, node).id}」。
                    </p>
                  ) : null}
                </div>
              ) : null}
              {SHOW_NODE_SYSTEM_PROMPT ? (
                node.inheritAgent ? (
                  <>
                    <div className="wf-editor-field">
                      <FieldLabel name="system prompt" note={`继承线随源线根「${inheritRoot(def, node).name || inheritRoot(def, node).id}」，只读`} />
                      <ResizableTextarea
                        className="wf-editor-textarea"
                        minHeight={56}
                        style={{ opacity: 0.85 }}
                        value={inheritRoot(def, node).systemPrompt ?? ''}
                        placeholder="（源线根未填写 system prompt）"
                        readOnly
                      />
                    </div>
                    <p className="wf-editor-hint">
                      继承线不可自带 system prompt（保前缀缓存逐字一致）——本节点的角色/任务指令请写进上方 input 模板。
                    </p>
                  </>
                ) : (
                  <div className="wf-editor-field">
                    <FieldLabel name="system prompt" note="下游引用本会话线的节点只读回显" />
                    <ResizableTextarea
                      className="wf-editor-textarea"
                      minHeight={56}
                      value={node.systemPrompt ?? ''}
                      placeholder="system prompt（可选）"
                      onChange={e => patchNode(node.id, { systemPrompt: e.target.value || null })}
                    />
                  </div>
                )
              ) : null}
              {/* 「模型配置」只在会话线「定义节点」（本节点新建 agent）可配：沿用该线的
                  下游引用节点延用本节点配置（本节点未配则跟随「主 agent 配置」；引用节点
                  残留的 modelConfigId 运行时不生效，UI 亦不出现该字段）。首个空选项即
                  「不指定」空态。继承线强制随源线根，该字段隐藏（下方提示替代）。 */}
              {node.inheritAgent ? (
                <p className="wf-editor-hint">
                  模型配置随源线根「{inheritRoot(def, node).name || inheritRoot(def, node).id}」（缓存按模型隔离，跨模型前缀不命中）。
                </p>
              ) : (
                <div className="wf-editor-field">
                  <FieldLabel name="模型配置" note="仅会话线定义节点可配，下游引用节点延用；空 = 跟随「主 agent 配置」" />
                  <select
                    className="wf-editor-select"
                    value={node.modelConfigId ?? ''}
                    onChange={e => patchNode(node.id, { modelConfigId: e.target.value || null })}
                  >
                    <option value="">（跟随主 agent 配置）</option>
                    {modelConfigs.map(c => (
                      <option key={c.configId} value={c.configId}>{modelConfigOptionLabel(c)}</option>
                    ))}
                    {node.modelConfigId && !modelConfigs.some(c => c.configId === node.modelConfigId) ? (
                      <option value={node.modelConfigId}>{node.modelConfigId}（缺失）</option>
                    ) : null}
                  </select>
                </div>
              )}
            </>
          )}
          <div className="wf-editor-field">
            <FieldLabel name="maxRuns" note="循环上限 1-10" />
            <input
              className="wf-editor-input"
              type="number"
              min={1}
              max={10}
              value={node.maxRuns ?? 2}
              onChange={e => patchNode(node.id, { maxRuns: e.target.value ? Number(e.target.value) : null })}
            />
          </div>
        </>
      ) : null}

      {/* ── 询问用户节点：运行时挂起 waiting-user，用户在实例页点选作答；
          回答=节点输出（出边 outputEquals/outputContains 路由），answerVar 写变量。 ── */}
      {node.type === 'askUser' ? (
        <>
          <div className="wf-editor-field">
            <FieldLabel name="问题（input）" note={'呈现给用户的问题；支持 {{变量}} 渲染'} />
            <ResizableTextarea
              className="wf-editor-textarea"
              value={node.input ?? ''}
              placeholder="如：大纲已生成，是否按此继续？"
              onChange={e => patchNode(node.id, { input: e.target.value })}
            />
          </div>
          <div className="wf-editor-field">
            <FieldLabel name="候选选项（options）" note="每行一个；作答界面自动追加「其他」自由输入" />
            <ResizableTextarea
              className="wf-editor-textarea"
              minHeight={64}
              value={(node.options ?? []).join('\n')}
              placeholder={'继续\n换个方向'}
              onChange={e => patchNode(node.id, {
                options: e.target.value === '' ? [] : e.target.value.split('\n'),
              })}
            />
          </div>
          <div className="wf-editor-field">
            <FieldLabel name="答案变量（answerVar）" note="可选；回答写入该运行时变量，下游 {{变量}} 消费" />
            <input
              className="wf-editor-input"
              value={node.answerVar ?? ''}
              placeholder="如 userChoice（留空=不写变量）"
              onChange={e => patchNode(node.id, { answerVar: e.target.value.trim() || null })}
            />
          </div>
          <div className="wf-editor-field">
            <FieldLabel name="等待超时（timeoutMs）" note="毫秒；留空=无限等待，超时=节点失败走出错策略" />
            <input
              className="wf-editor-input"
              type="number"
              min={1}
              value={node.timeoutMs ?? ''}
              placeholder="（无限等待）"
              onChange={e => patchNode(node.id, { timeoutMs: e.target.value ? Number(e.target.value) : null })}
            />
          </div>
          <div className="wf-editor-field">
            <FieldLabel name="maxRuns" note="循环上限 1-10（回指重问每轮消耗一次）" />
            <input
              className="wf-editor-input"
              type="number"
              min={1}
              max={10}
              value={node.maxRuns ?? 2}
              onChange={e => patchNode(node.id, { maxRuns: e.target.value ? Number(e.target.value) : null })}
            />
          </div>
        </>
      ) : null}

      {/* ── 汇合模式（command/ai 有入边语义；start 无入边不显示）。写回走
          patchNode（与其它字段同一条 dirty/保存链）；选「每次到达即执行」写回
          null——后端 NON_NULL 序列化落盘不带该字段，序列化干净。 ── */}
      {node.type !== 'start' ? (
        <div className="wf-editor-field">
          <FieldLabel name="汇合模式" note="joinMode" icon={<JoinModeIcon size={12} />} />
          <select
            className="wf-editor-select"
            value={node.joinMode === 'all' ? 'all' : 'none'}
            onChange={e => patchNode(node.id, { joinMode: e.target.value === 'all' ? 'all' : null })}
          >
            <option value="none">每次到达即执行（none）</option>
            <option value="all">等齐全部入边（all）</option>
          </select>
          <p className="wf-editor-hint">
            缺省=每条激活入边到达即执行一次；「等齐」=汇合屏障，等齐全部入边各激活一次后才触发一次执行
            （画布上该节点右上角出现「等齐」角标）。
          </p>
        </div>
      ) : null}

      {node.type === 'start' ? (
        <p className="wf-editor-hint">开始节点先行执行，全图唯一；无类型特定字段。</p>
      ) : null}

      {outEdges.length > 0 ? (
        <p className="wf-editor-hint" style={{ display: 'flex', alignItems: 'center', gap: 4 }}>
          <ConditionIcon size={13} /> 该节点有 {outEdges.length} 条出边
          （启用 {outEdges.filter(e => e.enabled !== false).length} 条）——选中边可在右侧编辑出边条件。
          {node.enabled === false && outEdges.filter(e => e.enabled !== false).length > 1
            ? ' 禁用节点只允许一条贯通出边，请先禁用/删除多余出边。'
            : null}
        </p>
      ) : null}

      {node.type !== 'start' ? (
        <>
          <div className="wf-editor-divider" />
          <button className="wf-editor-btn wf-editor-btn-block" onClick={onDelete} style={{ color: 'var(--accent-red, #ff6b6b)' }}>
            <DeleteIcon size={13} /> 删除节点（Delete）
          </button>
        </>
      ) : null}
    </div>
  )
}

// ─── 右栏：边条件编辑器（八种类型 + 参数按类型显隐） ───────────────────────

function EdgePropertySection({
  edge,
  def,
  patchEdge,
  onDelete,
}: {
  edge: WorkflowEdgeDef
  def: WorkflowDefinition
  patchEdge: (id: string, patch: Partial<WorkflowEdgeDef>) => void
  onDelete: () => void
}) {
  const fromNode = (def.nodes ?? []).find(n => n.id === edge.from)
  const toNode = (def.nodes ?? []).find(n => n.id === edge.to)
  const condition: WorkflowCondition = edge.condition ?? { type: 'always' }
  const current = CONDITION_TYPES.find(t => t.value === (condition.type ?? 'always'))
  const ui = getPluginContext().ui

  /** 切换类型：参数按类型重建（保留同参数字段，其余丢弃防脏数据）。 */
  const changeType = (nextType: WorkflowConditionType) => {
    const base: WorkflowCondition = { type: nextType }
    if (nextType === 'exitCode') base.value = condition.value ?? 0
    if (nextType === 'outputContains' || nextType === 'outputNotContains' || nextType === 'outputEquals') base.text = condition.text ?? ''
    if (nextType === 'outputMatches') base.pattern = condition.pattern ?? ''
    patchEdge(edge.id, { condition: base })
  }

  return (
    <div className="wf-editor-prop">
      {/* ── 边启停（enabled=false）：禁用的边运行时从图上摘除（不激活、不写变量）。
          主要用途：禁用节点有多条出边时收敛贯通路径——仅保留一条启用出边，
          多余的在这里关闭。 ── */}
      <div className="wf-editor-field">
        <FieldLabel name="启用状态" note="禁用的边运行时不激活，画布虚线显示" />
        <label className="wf-editor-check">
          <input
            type="checkbox"
            checked={edge.enabled === false}
            onChange={e => {
              patchEdge(edge.id, { enabled: e.target.checked ? false : null })
              if (e.target.checked && fromNode?.enabled === false) {
                const remaining = (def.edges ?? []).filter(
                  x => x && x.from === edge.from && x.id !== edge.id && x.enabled !== false,
                )
                if (remaining.length === 0) {
                  ui.showToast(
                    '已禁用「' + (fromNode.name || fromNode.id) + '」的最后一条贯通出边——'
                    + '该禁用节点将无贯通路径，下游不可达',
                    'warning',
                  )
                } else if (remaining.length > 1) {
                  ui.showToast(
                    '源节点已禁用但仍有 ' + remaining.length + ' 条启用的出边——'
                    + '禁用节点只允许一条贯通出边，请再禁用/删除多余出边',
                    'warning',
                  )
                }
              }
            }}
          />
          禁用该边（运行时不激活；典型用于收敛禁用节点的贯通出边）
        </label>
        <p className="wf-editor-hint">
          禁用的边不参与条件求值、不计入汇合等齐，其赋值变量/输入模板不再写入；
          禁用节点跳过时仅沿启用的出边贯通下游（启用的出边必须至多一条）。
        </p>
      </div>

      <div className="wf-editor-field">
        <FieldLabel name="条件类型" note="八种，参数按类型显隐" icon={<ConditionIcon size={12} />} />
        <select className="wf-editor-select" value={condition.type ?? 'always'} onChange={e => changeType(e.target.value as WorkflowConditionType)}>
          {CONDITION_TYPES.map(t => (
            <option key={t.value} value={t.value}>{t.label}</option>
          ))}
        </select>
        {current ? <p className="wf-editor-hint">{current.hint}</p> : null}
      </div>

      {/* 参数输入按类型显隐 */}
      {(condition.type ?? 'always') === 'exitCode' ? (
        <div className="wf-editor-field">
          <FieldLabel name="value" note="期望退出码" />
          <input
            className="wf-editor-input"
            type="number"
            value={condition.value ?? 0}
            onChange={e => patchEdge(edge.id, { condition: { ...condition, value: e.target.value ? Number(e.target.value) : 0 } })}
          />
        </div>
      ) : null}

      {condition.type === 'outputContains' || condition.type === 'outputNotContains' ? (
        <div className="wf-editor-field">
          <FieldLabel name="text" note="匹配文本" />
          <input
            className="wf-editor-input"
            value={condition.text ?? ''}
            placeholder="输出中包含/不包含的文本"
            onChange={e => patchEdge(edge.id, { condition: { ...condition, text: e.target.value } })}
          />
        </div>
      ) : null}

      {condition.type === 'outputEquals' ? (
        <div className="wf-editor-field">
          <FieldLabel name="text" note="期望输出；比较时两侧忽略首尾空白" />
          <input
            className="wf-editor-input"
            value={condition.text ?? ''}
            placeholder="输出应精确等于的文本，如 PASS"
            onChange={e => patchEdge(edge.id, { condition: { ...condition, text: e.target.value } })}
          />
          <p className="wf-editor-hint">输出与该文本各自 trim 后完全一致才激活——命令尾随换行、两侧空格均不影响。</p>
        </div>
      ) : null}

      {condition.type === 'outputMatches' ? (
        <div className="wf-editor-field">
          <FieldLabel name="pattern" note="正则" />
          <input
            className="wf-editor-input"
            value={condition.pattern ?? ''}
            placeholder="如 ^OK$（不可编译会在保存时被拒）"
            onChange={e => patchEdge(edge.id, { condition: { ...condition, pattern: e.target.value } })}
          />
        </div>
      ) : null}

      {(condition.type ?? 'always') === 'always' || condition.type === 'onSuccess' || condition.type === 'onError' ? (
        <p className="wf-editor-hint">该类型无需参数。</p>
      ) : null}

      <p className="wf-editor-hint">
        求值语义：源节点完成后所有满足条件的出边全部激活；存在条件出边但无一满足 = 该分支走到尽头（不报错）。
      </p>

      <div className="wf-editor-divider" />

      {/* ── 边数据传递：输出赋值（assigns）——校验-回指重试的报告回传通道 ── */}
      <div className="wf-editor-field">
        <FieldLabel name="输出赋值（assigns）" note="边激活时把源节点输出写入变量" icon={<VariableIcon size={12} />} />
        {(edge.assigns ?? []).map((a, i) => (
          <div key={i} style={{ display: 'flex', gap: 6, alignItems: 'center' }}>
            <input
              className="wf-editor-input"
              value={a.var}
              placeholder="变量名，如 bReport"
              onChange={e => {
                const assigns = [...(edge.assigns ?? [])]
                assigns[i] = { ...a, var: e.target.value }
                patchEdge(edge.id, { assigns })
              }}
            />
            <button
              type="button"
              className="wf-editor-icon-btn"
              title="删除该赋值"
              onClick={() => {
                const assigns = (edge.assigns ?? []).filter((_, j) => j !== i)
                patchEdge(edge.id, { assigns: assigns.length > 0 ? assigns : null })
              }}
            >
              <DeleteIcon size={13} />
            </button>
          </div>
        ))}
        <button
          type="button"
          className="wf-editor-btn"
          onClick={() => patchEdge(edge.id, { assigns: [...(edge.assigns ?? []), { var: '', from: 'output' }] })}
        >
          <PlusIcon size={12} /> 添加赋值
        </button>
        <p className="wf-editor-hint">
          输出 = 命令 stdout+stderr / AI 最终回复全文（截断 8KB，全文在 runs 留档）；下游
          command/input 以 {'{{变量名}}'} 消费。具名输出是实例级载体：不同源节点写同名变量会被保存校验拒绝。
        </p>
      </div>

      {/* ── 边数据传递：边输入模板（input）——「路径即指令」，回指重试无需哨兵默认值 ── */}
      <div className="wf-editor-field">
        <FieldLabel name="边输入（input）" note="边激活时渲染模板写入变量（缺省名 input）" icon={<ConditionIcon size={12} />} />
        {edge.input == null ? (
          <button
            type="button"
            className="wf-editor-btn"
            onClick={() => patchEdge(edge.id, { input: { var: null, template: '' } })}
          >
            <PlusIcon size={12} /> 添加边输入模板
          </button>
        ) : (
          <>
            <div style={{ display: 'flex', gap: 6, alignItems: 'center' }}>
              <input
                className="wf-editor-input"
                value={edge.input.var ?? ''}
                placeholder="变量名（留空 = input）"
                onChange={e => patchEdge(edge.id, {
                  input: { var: e.target.value.trim() || null, template: edge.input?.template ?? '' },
                })}
              />
              <button
                type="button"
                className="wf-editor-icon-btn"
                title="移除边输入"
                onClick={() => patchEdge(edge.id, { input: null })}
              >
                <DeleteIcon size={13} />
              </button>
            </div>
            <ResizableTextarea
              className="wf-editor-textarea"
              minHeight={56}
              value={edge.input.template}
              placeholder={'目标节点本次运行收到的指令，如：\n上一轮校验报告：{{bReport}}\n请逐条修复……'}
              onChange={e => patchEdge(edge.id, {
                input: { var: edge.input?.var ?? null, template: e.target.value },
              })}
            />
            <p className="wf-editor-hint">
              先执行本边的输出赋值、再渲染本模板（可引用刚写入的变量与用户输入变量）；目标节点——
              命令与 AI 均可——用 {'{{变量名}}'} 消费（命令写 {'{{input}}'} 槽位）。不同入边携带不同模板：
              首轮走任务边、回指轮走修复边，无需哨兵默认值。
            </p>
          </>
        )}
      </div>

      <div className="wf-editor-divider" />
      <button className="wf-editor-btn wf-editor-btn-block" onClick={onDelete} style={{ color: 'var(--accent-red, #ff6b6b)' }}>
        <DeleteIcon size={13} /> 删除边（Delete）
      </button>
    </div>
  )
}

/*
 * ── 人工验证清单（保存 → 重新打开还原往返） ────────────────────────────────
 * 1. 侧边栏「工作流」→ 新建工作流定义 → 画布出现「开始」节点，右下角 dirty ●。
 * 2. palette 添加命令节点 + AI 节点（落画布中心附近，自动选中）。
 * 3. 拖动节点改位置；从「开始」底部锚点拖到命令节点建立边；再连到 AI 节点。
 * 4. 选中边 → 条件类型切 onSuccess，再切 outputEquals 填期望文本（保存重开后画布
 *    边标签显示「等于 …」）；选中命令节点 → 填 command/timeoutMs/maxRuns；
 *    选中 AI 节点 → 会话线下拉选「＋ 新建会话线…」→ 填名「writer」+ system prompt
 *    + 模型 + input 模板（本节点成为该会话线的定义节点）。
 * 4b. 再加一个下游 AI 节点并连线 → 其会话线下拉应出现「writer · <定义节点名>」；
 *    选中后 system prompt 只读回显定义节点的值，且**不出现「模型配置」字段**（引用
 *    节点统一跟随主 agent 配置，仅提示文案）；回到定义节点改 system prompt →
 *    下游引用节点的回显随之变化（不存副本）。
 * 4b+. 定义节点识别（回指/环不误判）：已有定义中选中会话线「定义节点」→ 会话线
 *    下拉显示「＋ 新建会话线…」、下方有「新会话线名 + 模型配置」字段（定义节点
 *    可配模型）；即使图上有回指边/环把该节点圈进自身上游，也不误判为引用节点
 *    （下拉不会出现「引用自己」的选项）。下游引用节点则无「模型配置」字段。
 * 4c. 汇合模式：选中 command/ai 节点 → 「汇合模式」下拉选「等齐全部入边（all）」
 *    → 画布该节点右上角出现 amber「等齐」角标、dirty ● 亮；切回「每次到达即执行
 *    （none）」→ 角标消失；start 节点不显示该控件。保存 → 重开同一定义 → 下拉回显
 *    「等齐全部入边」（无 joinMode 字段/为 none 的旧定义回显「每次到达即执行」）；
 *    实例运行图（readonly）上带角标节点与运行态徽点并排不遮挡。
 * 4d. 边数据传递：选中边 → 「输出赋值」加一条（填 bReport）+ 「边输入」点添加（变量名
 *    留空 = input，模板填「上一轮报告：{{bReport}}，请修复」）→ 画布边标签追加
 *    「→ bReport ⇢ input」、dirty ● 亮；保存重开全部还原。反向校验：目标节点 command/
 *    input 未引用对应变量、或引用了不在上游的写入变量 → 保存被拒并逐项报错
 *    （「写入边不在引用方上游」）；不同源节点的出边写同名 assigns 变量 → 同样被拒。
 * 5. 「工作流属性」页签：改名称/描述、「运行变量」默认展开 → 加一个 required 变量、
 *    「主 agent 配置」选一个非默认模型、「出错策略」确认默认 supervisor + 选督导
 *    模型、底部「自动布局」可一键排布节点（原顶部工具栏按钮迁入）；顶部工具栏
 *    显示 定义 id/dirty ●/工作流名/组件/属性/保存。
 * 5c. 工具栏工作流名：改一个超长名称 → 名称在按钮左侧弹性收缩出现「…」省略号
 *    （不会出现「截断…」文字，也不把 组件/属性/保存 按钮挤出工具栏）；名称短时
 *    完整显示；title 悬浮可见全名。
 * 5a. 页签切换：点中节点/边 → 自动切「节点属性」页签（节点显示类型徽标+节点名称
 *     起始的字段；边显示条件编辑）；点画布空白 → 选中保持高亮不清选；手动点
 *     「工作流属性」页签 → 定义级配置（选中保留，切回节点页签原选中还在）；节点
 *     页签无选中 → 引导文案（去画布选节点/边）。
 * 5b. 主 agent 配置回退链：「模型配置」仅在节点选「＋ 新建会话线…」（新建 agent）
 *     时出现，首项空选项「（跟随主 agent 配置）」= 不指定；引用会话线的节点无该
 *     字段、运行时延用定义节点的模型配置（切到引用时 UI 顺带清掉节点残留
 *     modelConfigId；存量定义的残留值后端运行时兜底忽略）。新建定义节点配置留空 +
 *     定义选了主 agent 配置 → 整条会话线（含下游引用节点）用主 agent 配置（runs
 *     记录 agent.modelConfigId）；定义节点另选模型则全线延用定义节点的值；定义
 *     留空（系统默认模型）则全线走系统默认。重开定义回显一致。
 * 6. 保存 → toast「工作流已创建：wf_…」，dirty ● 消失，标题处显示定义 id。
 * 7. 关闭标签页 → 重新从侧边栏/定义列表打开同一定义 → 节点位置/连线/条件/命令/
 *    会话线/input/变量/名称/描述/主 agent 配置/onError/supervisor 全部还原
 *    （def.get 原样回读；变量与名称/描述在「工作流属性」视图核对）。
 * 8. 反向校验：删掉 command 内容保存 → 出现红色逐项错误列表（后端校验器返回）；
 *    AI 节点清空会话线名保存 → 「AI 节点必须指定 agent 名」逐项报错。
 * 8b. 画布容量：连续添加/拖动节点到 3200×2400 固定画布边界之外（右/下）→ 画布随
 *     内容扩展，滚动能看到每个节点（桌面与移动端同验证）。
 * 8c. 自动布局：搭线性 + 并行分支 + 汇合图，再连一条回指边（如 C→B）与一个孤立
 *     节点 → 工具栏「自动布局」→ 节点按层重排（start 第 0 列，回边右→左弯回，
 *     孤立节点集中最深列右侧独立列，全部无重叠），dirty ● 出现、toast 汇报层数/
 *     回边/孤立数，视口回到原点；微调拖动一两个节点后再点一次自动布局仍正常；
 *     保存 → 重开还原新坐标（其它字段不变）。
 * 8d. 面板开关（桌面 ≥768px）：工具栏「组件」「属性」按钮各自切换左右栏显隐，
 *     显示中按钮淡蓝高亮（wf-editor-btn--on）、收起后褪回普通描边；两栏全收 →
 *     画布占满全宽（无空栏残留）；「属性」收起后双击画布节点/边 → 右栏自动重开
 *     并显示该图元属性（与移动端弹抽屉对称）；「组件」收起后 palette 不可见，
 *     重开即恢复；显隐为会话级 UI 状态——关标签页重开默认全开（不持久化）。
 *     窄窗跨 768px 拖动：桌面开关状态与移动抽屉互不串扰（各自独立 state）。
 *
 * ── 人工验证清单（移动端，视口 ≤768px / 手机或桌面窄窗）──────────────────
 * 9. 窄视口打开编辑器：画布占满全宽；工具栏只剩 工作流名（16px 防 iOS 放大，占富余
 *    宽度）/组件/属性/保存（定义 id 标签隐藏；名称过长时省略，按钮不挤没）。
 * 10. 「组件」→ 左抽屉滑入（仅节点组件 palette，无变量/策略）；点遮罩或 × 收起。
 *     「属性」→ 右抽屉：未选中时显示「工作流属性」（名称/描述/变量/策略，可滚动
 *     编辑），选中节点/边后点按节点自动切换为对应属性；空白 tap 收抽屉，再点
 *     「属性」重开（工作流属性还在）。
 * 11. 触屏拖动节点改位置（不触发页面滚动，**拖完不弹属性抽屉**）；从锚点（扩大命中
 *     区）拖出连线落到目标节点；背景单指拖动平移画布；**任意位置（含节点上）双指
 *     拖动=平移画布**（节点拖拽/连线让位，抬一指后剩余手指接力平移）。
 * 12. **点按**（按下后位移 ≤8px 抬起）节点/边 → 右「属性」抽屉滑入；属性面板
 *     「删除节点/边」按钮可用（触屏无 Delete 键）；点遮罩收起后选中光环仍在，
 *     再点「属性」可重开。
 * 13. 聚焦输入框不触发 iOS 视口自动放大（16px 字号）；保存/校验错误流程同桌面。
 */
