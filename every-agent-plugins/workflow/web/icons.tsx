/**
 * workflow 插件内部图标集——全部内联 SVG + currentColor（跟随宿主主题色）。
 *
 * 纪律：插件不得 `@/` 引宿主源码，图标一律自持（自宿主 components/icon 的
 * AppSvg 构型复制底座）。画布内部用 *Glyph 系列（纯 path 片段，16×16 视口，
 * stroke 继承外层 color），面板/工具栏用 *Icon 系列（独立成形的 Svg 底座）。
 *
 * 节点类型图标走「连接桩 + 节点主体 + 类型符号」节点化模板（NodeStubs/NodeBody
 * 片段复用，见该区块注释）——*Glyph 与 *Icon 两系列共享同一套内芯。
 */
import React from 'react'

export type IconProps = {
  size?: number
  color?: string
  className?: string
  style?: React.CSSProperties
}

const baseSvgStyle: React.CSSProperties = {
  display: 'block',
}

const APP_SVG_OUTER_SIZE = 22
const APP_SVG_DRAWING_VIEWBOX_SIZE = 16
const APP_SVG_CANVAS_LAYOUT_SIZE = 20
const APP_SVG_CANVAS_OFFSET = (APP_SVG_OUTER_SIZE - APP_SVG_CANVAS_LAYOUT_SIZE) / 2
const APP_SVG_STROKE_WIDTH = 1.6

/** 活动栏图标底座（与宿主 AppSvg 同构：22 外框 / 16 视口 / 1.6 描边）。 */
function AppSvg({ size = 22, color, className, children }: React.PropsWithChildren<IconProps>) {
  return (
    <svg
      width={size}
      height={size}
      viewBox={`0 0 ${APP_SVG_OUTER_SIZE} ${APP_SVG_OUTER_SIZE}`}
      aria-hidden="true"
      className={className}
      style={{ ...baseSvgStyle, ...(color ? { color } : null) }}
    >
      <svg
        x={APP_SVG_CANVAS_OFFSET}
        y={APP_SVG_CANVAS_OFFSET}
        width={APP_SVG_CANVAS_LAYOUT_SIZE}
        height={APP_SVG_CANVAS_LAYOUT_SIZE}
        viewBox={`0 0 ${APP_SVG_DRAWING_VIEWBOX_SIZE} ${APP_SVG_DRAWING_VIEWBOX_SIZE}`}
        preserveAspectRatio="xMidYMid meet"
        fill="none"
        stroke="currentColor"
        strokeWidth={APP_SVG_STROKE_WIDTH}
        strokeLinecap="round"
        strokeLinejoin="round"
      >
        {children}
      </svg>
    </svg>
  )
}

const glyphBaseStyle: React.CSSProperties = {
  display: 'block',
  flexShrink: 0,
}

/** 通用 16×16 描边图标底座（工具栏/属性面板/调色板）。 */
function Svg({
  size = 16,
  style,
  className,
  color,
  children,
}: React.PropsWithChildren<IconProps>) {
  return (
    <svg
      width={size}
      height={size}
      viewBox="0 0 16 16"
      aria-hidden="true"
      className={className}
      style={{ ...glyphBaseStyle, ...(color ? { color } : null), ...style }}
      fill="none"
      stroke="currentColor"
      strokeWidth={1.6}
      strokeLinecap="round"
      strokeLinejoin="round"
    >
      {children}
    </svg>
  )
}

// ── 活动栏 ────────────────────────────────────────────────────────────────

/** 工作流图标（活动栏入口）：节点 + 两段连线。 */
export function WorkflowIcon({ size = 22, color, className }: IconProps) {
  return (
    <AppSvg size={size} color={color} className={className}>
      <rect x="2" y="2.2" width="4.4" height="3.4" rx="1" />
      <rect x="9.6" y="2.2" width="4.4" height="3.4" rx="1" />
      <rect x="5.8" y="10.4" width="4.4" height="3.4" rx="1" />
      <path d="M4.2 5.6V8.2H8V10.4" />
      <path d="M11.8 5.6V8.2H8" />
    </AppSvg>
  )
}

// ── 节点类型图标模板（节点化语言） ──────────────────────────────────────────
//
// 「连接桩 + 节点主体 + 类型符号」三层模板：主体=画布节点卡片缩影（圆角矩形），
// 左右短桩=入边/出边语义；开始（流程源头）省入桩，「结束节点」（未来）可只留
// 入桩。任何新节点类型（审批/延时/HTTP/并行分叉…）套同一模板替换内芯即可，
// 图标体系自动收敛。规格：16×16 视口 · 1.6 描边 · round 端点 · currentColor。

/** 模板片段：连接桩（左右短桩=入边/出边；可单独关闭）。 */
function NodeStubs({ inStub = true, outStub = true }: { inStub?: boolean; outStub?: boolean }) {
  return (
    <>
      {inStub ? <path d="M1.2 8H3.4" /> : null}
      {outStub ? <path d="M12.6 8H14.8" /> : null}
    </>
  )
}

/** 模板片段：节点主体（画布节点卡片缩影，圆角矩形）。 */
function NodeBody() {
  return <rect x="3.4" y="4.4" width="9.2" height="7.2" rx="1.8" />
}

/** 开始节点 glyph：节点主体 + 出桩 + 实心播放三角（流程源头，省入桩）。 */
export function StartNodeGlyph() {
  return (
    <>
      <NodeStubs inStub={false} />
      <NodeBody />
      <path d="M6.8 6.1L10.3 8L6.8 9.9V6.1Z" fill="currentColor" stroke="none" />
    </>
  )
}

/** 命令节点 glyph：双桩 + 节点主体 + 终端提示符 >_（流程里执行命令的节点）。 */
export function CommandNodeGlyph() {
  return (
    <>
      <NodeStubs />
      <NodeBody />
      <path d="M5.7 6.4L7.5 8L5.7 9.6" />
      <path d="M8.7 9.8H10.9" />
    </>
  )
}

/** AI 节点 glyph：双桩 + 节点主体 + 四角星芒（流程里 AI 推理的节点）。 */
export function AiNodeGlyph() {
  return (
    <>
      <NodeStubs />
      <NodeBody />
      <path d="M8 5.2L9.1 6.9L10.8 8L9.1 9.1L8 10.8L6.9 9.1L5.2 8L6.9 6.9Z" />
    </>
  )
}

/** 询问用户节点 glyph：双桩 + 节点主体 + 问号（流程里挂起等用户作答的节点）。 */
export function AskUserNodeGlyph() {
  return (
    <>
      <NodeStubs />
      <NodeBody />
      <path d="M6.6 6.6C6.6 5.7 7.3 5.1 8.1 5.1C8.9 5.1 9.5 5.7 9.5 6.4C9.5 7.2 8.8 7.5 8.4 7.9C8.2 8.1 8.1 8.3 8.1 8.6" />
      <circle cx="8.1" cy="10.3" r="0.8" fill="currentColor" stroke="none" />
    </>
  )
}

/** 按节点类型取 glyph（未知类型回退：同模板内芯换三点）。 */
export function nodeTypeGlyph(type: string): React.ReactNode {
  if (type === 'start') return <StartNodeGlyph />
  if (type === 'command') return <CommandNodeGlyph />
  if (type === 'ai') return <AiNodeGlyph />
  if (type === 'askUser') return <AskUserNodeGlyph />
  return (
    <>
      <NodeStubs />
      <NodeBody />
      <circle cx="5.9" cy="8" r="0.95" fill="currentColor" stroke="none" />
      <circle cx="8" cy="8" r="0.95" fill="currentColor" stroke="none" />
      <circle cx="10.1" cy="8" r="0.95" fill="currentColor" stroke="none" />
    </>
  )
}

// ── 16×16 通用图标 ────────────────────────────────────────────────────────

/** 开始节点（palette / 任务页 trace 折叠行）。 */
export function StartNodeIcon({ size = 16, style, className, color }: IconProps) {
  return (
    <Svg size={size} style={style} className={className} color={color}>
      <NodeStubs inStub={false} />
      <NodeBody />
      <path d="M6.8 6.1L10.3 8L6.8 9.9V6.1Z" fill="currentColor" stroke="none" />
    </Svg>
  )
}

/** 命令节点（palette / 任务页 trace 折叠行）。 */
export function CommandNodeIcon({ size = 16, style, className, color }: IconProps) {
  return (
    <Svg size={size} style={style} className={className} color={color}>
      <NodeStubs />
      <NodeBody />
      <path d="M5.7 6.4L7.5 8L5.7 9.6" />
      <path d="M8.7 9.8H10.9" />
    </Svg>
  )
}

/** AI 节点（palette / 任务页 trace 折叠行）。 */
export function AiNodeIcon({ size = 16, style, className, color }: IconProps) {
  return (
    <Svg size={size} style={style} className={className} color={color}>
      <NodeStubs />
      <NodeBody />
      <path d="M8 5.2L9.1 6.9L10.8 8L9.1 9.1L8 10.8L6.9 9.1L5.2 8L6.9 6.9Z" />
    </Svg>
  )
}

/** 询问用户节点（palette / 任务页 trace 折叠行）。 */
export function AskUserNodeIcon({ size = 16, style, className, color }: IconProps) {
  return (
    <Svg size={size} style={style} className={className} color={color}>
      <NodeStubs />
      <NodeBody />
      <path d="M6.6 6.6C6.6 5.7 7.3 5.1 8.1 5.1C8.9 5.1 9.5 5.7 9.5 6.4C9.5 7.2 8.8 7.5 8.4 7.9C8.2 8.1 8.1 8.3 8.1 8.6" />
      <circle cx="8.1" cy="10.3" r="0.8" fill="currentColor" stroke="none" />
    </Svg>
  )
}

/** 自动布局（编辑器工具栏）：单源分两支、分层排布的意象。 */
export function AutoLayoutIcon({ size = 16, style, className, color }: IconProps) {
  return (
    <Svg size={size} style={style} className={className} color={color}>
      <rect x="1.6" y="6.6" width="3.6" height="2.8" rx="0.9" />
      <rect x="10.8" y="1.6" width="3.6" height="2.8" rx="0.9" />
      <rect x="10.8" y="11.6" width="3.6" height="2.8" rx="0.9" />
      <path d="M5.2 8H8.1M8.1 8V3H10.8M8.1 8V13H10.8" />
    </Svg>
  )
}

/** 汇合模式（joinMode=all）：两支流汇为一股继续向前——汇合屏障的意象。 */
export function JoinModeIcon({ size = 16, style, className, color }: IconProps) {
  return (
    <Svg size={size} style={style} className={className} color={color}>
      <path d="M2.4 4.4H5.2C7 4.4 7 8 9 8H11.4" />
      <path d="M2.4 11.6H5.2C7 11.6 7 8 9 8H11.4" />
      <path d="M11.4 6.2L13.4 8L11.4 9.8" />
    </Svg>
  )
}

/** 运行（步骤 9 运行对话框用；先备好）。 */
export function RunIcon({ size = 16, style, className, color }: IconProps) {
  return (
    <Svg size={size} style={style} className={className} color={color}>
      <path d="M4 2.8L12.6 8L4 13.2V2.8Z" />
    </Svg>
  )
}

/** 删除（节点/边/变量/agent 行）。 */
export function DeleteIcon({ size = 16, style, className, color }: IconProps) {
  return (
    <Svg size={size} style={style} className={className} color={color}>
      <path d="M3 4.6H13" />
      <path d="M6.4 4.4V3H9.6V4.4" />
      <path d="M4.4 4.6L5 13H11L11.6 4.6" />
      <path d="M6.7 7V10.6M9.3 7V10.6" />
    </Svg>
  )
}

/** 复制（叠页，图形同宿主 CopyIcon）：实例行「复制工作流路径」等剪贴板动作。 */
export function CopyIcon({ size = 16, style, className, color }: IconProps) {
  return (
    <Svg size={size} style={style} className={className} color={color}>
      <rect x="5.3" y="3.5" width="6.2" height="8" rx="1.2" />
      <path d="M4.2 5V11A1.2 1.2 0 0 0 5.4 12.2H10" />
    </Svg>
  )
}

/** 变量声明。 */
export function VariableIcon({ size = 16, style, className, color }: IconProps) {
  return (
    <Svg size={size} style={style} className={className} color={color}>
      <path d="M5.6 3C4 3 3.6 4.2 3.6 5.6V7L2.6 8L3.6 9V10.4C3.6 11.8 4 13 5.6 13" />
      <path d="M10.4 3C12 3 12.4 4.2 12.4 5.6V7L13.4 8L12.4 9V10.4C12.4 11.8 12 13 10.4 13" />
      <path d="M6.8 8H9.2" />
    </Svg>
  )
}

/** 定义设置（工具栏折叠面板）。 */
export function SettingsIcon({ size = 16, style, className, color }: IconProps) {
  return (
    <Svg size={size} style={style} className={className} color={color}>
      <circle cx="8" cy="8" r="2" />
      <path d="M8 1.8V3.4M8 12.6V14.2M1.8 8H3.4M12.6 8H14.2M3.6 3.6L4.7 4.7M11.3 11.3L12.4 12.4M12.4 3.6L11.3 4.7M4.7 11.3L3.6 12.4" />
    </Svg>
  )
}

/** 添加（palette 按钮 / 变量与 agent 行）。 */
export function PlusIcon({ size = 16, style, className, color }: IconProps) {
  return (
    <Svg size={size} style={style} className={className} color={color}>
      <path d="M8 3V13M3 8H13" />
    </Svg>
  )
}

/** 边条件。 */
export function ConditionIcon({ size = 16, style, className, color }: IconProps) {
  return (
    <Svg size={size} style={style} className={className} color={color}>
      <path d="M2.6 8H6.2C6.2 5.6 8 4 8 4H13.4" />
      <path d="M2.6 8H6.2C6.2 10.4 8 12 8 12H13.4" />
      <path d="M11.6 6.4L13.4 8L11.6 9.6" />
    </Svg>
  )
}

/** 命名 agent。 */
export function AgentIcon({ size = 16, style, className, color }: IconProps) {
  return (
    <Svg size={size} style={style} className={className} color={color}>
      <rect x="4" y="6" width="8" height="6.6" rx="1.6" />
      <path d="M8 6V3.8" />
      <circle cx="8" cy="3" r="1" />
      <path d="M6.4 9.2H6.9M9.1 9.2H9.6" />
    </Svg>
  )
}

/** 督导（supervisor）。 */
export function SupervisorIcon({ size = 16, style, className, color }: IconProps) {
  return (
    <Svg size={size} style={style} className={className} color={color}>
      <path d="M3 4.4L8 2.6L13 4.4V7.2C13 10.6 10.9 12.6 8 13.4C5.1 12.6 3 10.6 3 7.2V4.4Z" />
      <path d="M5.8 8L7.4 9.6L10.4 6.6" />
    </Svg>
  )
}

// ── 侧边栏 / 运行对话框（步骤 9） ─────────────────────────────────────────

/** 编辑（定义行入口）。 */
export function EditIcon({ size = 16, style, className, color }: IconProps) {
  return (
    <Svg size={size} style={style} className={className} color={color}>
      <path d="M3.2 12.8L3.8 10.3L10.5 3.6L12.4 5.5L5.7 12.2L3.2 12.8Z" />
      <path d="M9.4 2.6L11.4 4.6L12.6 3.4L10.6 1.4L9.4 2.6Z" />
    </Svg>
  )
}

/** 导出（下载 definition JSON）。 */
export function DownloadIcon({ size = 16, style, className, color }: IconProps) {
  return (
    <Svg size={size} style={style} className={className} color={color}>
      <path d="M8 2.6V10" />
      <path d="M4.8 7.2L8 10.4L11.2 7.2" />
      <path d="M2.8 13.2H13.2" />
    </Svg>
  )
}

/** 导入（上传 definition JSON）。 */
export function UploadIcon({ size = 16, style, className, color }: IconProps) {
  return (
    <Svg size={size} style={style} className={className} color={color}>
      <path d="M8 10.4V3" />
      <path d="M4.8 6.2L8 3L11.2 6.2" />
      <path d="M2.8 13.2H13.2" />
    </Svg>
  )
}

/** 折叠区展开（chevron 向下）。 */
export function ChevronDownIcon({ size = 16, style, className, color }: IconProps) {
  return (
    <Svg size={size} style={style} className={className} color={color}>
      <path d="M4 6L8 10L12 6" />
    </Svg>
  )
}

/** 折叠区收起（chevron 向右）。 */
export function ChevronRightIcon({ size = 16, style, className, color }: IconProps) {
  return (
    <Svg size={size} style={style} className={className} color={color}>
      <path d="M6 4L10 8L6 12" />
    </Svg>
  )
}

/** 取消实例（停止方块）。 */
export function StopIcon({ size = 16, style, className, color }: IconProps) {
  return (
    <Svg size={size} style={style} className={className} color={color}>
      <rect x="3.6" y="3.6" width="8.8" height="8.8" rx="1.5" />
    </Svg>
  )
}

/** 手动刷新列表。 */
export function RefreshIcon({ size = 16, style, className, color }: IconProps) {
  return (
    <Svg size={size} style={style} className={className} color={color}>
      <path d="M13 8.2A5.1 5.1 0 1 1 11.1 4" />
      <path d="M11.2 1.6L11.3 4.2L13.9 4.1" />
    </Svg>
  )
}

/** 管理列表（侧栏组头「管理」入口：三行清单卡片，末行收短）。 */
export function ManageIcon({ size = 16, style, className, color }: IconProps) {
  return (
    <Svg size={size} style={style} className={className} color={color}>
      <rect x="2.4" y="2.4" width="11.2" height="3.2" rx="1" />
      <rect x="2.4" y="6.4" width="11.2" height="3.2" rx="1" />
      <rect x="2.4" y="10.4" width="7.4" height="3.2" rx="1" />
    </Svg>
  )
}

/** 「更多操作」（⋯，行级菜单触发；与宿主 AppGlyphs 同构）。 */
export function MoreHorizontalIcon({ size = 16, style, className, color }: IconProps) {
  return (
    <Svg size={size} style={style} className={className} color={color}>
      <circle cx="3.2" cy="8" r="1.1" fill="currentColor" />
      <circle cx="8" cy="8" r="1.1" fill="currentColor" />
      <circle cx="12.8" cy="8" r="1.1" fill="currentColor" />
    </Svg>
  )
}

// ── 实例运行页（步骤 10） ─────────────────────────────────────────────────

/** 运行日志/时间线（实例页「运行图 / 运行日志」视图切换）。 */
export function LogIcon({ size = 16, style, className, color }: IconProps) {
  return (
    <Svg size={size} style={style} className={className} color={color}>
      <path d="M2.8 3.6H5M2.8 8H5M2.8 12.4H5" />
      <path d="M7.2 3.6H13.2M7.2 8H13.2M7.2 12.4H10.4" />
    </Svg>
  )
}

/** 重试（waiting-user 决策按钮）。 */
export function RetryIcon({ size = 16, style, className, color }: IconProps) {
  return (
    <Svg size={size} style={style} className={className} color={color}>
      <path d="M3.2 6.2A5.3 5.3 0 1 1 2.9 9.8" />
      <path d="M2.9 3.2L3.2 6.4L6.4 6" />
    </Svg>
  )
}

/** 跳过（waiting-user 决策按钮）。 */
export function SkipIcon({ size = 16, style, className, color }: IconProps) {
  return (
    <Svg size={size} style={style} className={className} color={color}>
      <path d="M3.4 4L7.6 8L3.4 12" />
      <path d="M8.4 4L12.6 8L8.4 12" />
    </Svg>
  )
}

/** 关闭（移动端抽屉/底板的关闭按钮）。 */
export function CloseIcon({ size = 16, style, className, color }: IconProps) {
  return (
    <Svg size={size} style={style} className={className} color={color}>
      <path d="M4 4L12 12" />
      <path d="M12 4L4 12" />
    </Svg>
  )
}

