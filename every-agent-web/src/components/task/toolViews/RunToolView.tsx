/**
 * run_tool 桥接工具专用视图。
 *
 * worker 侧常驻桥接工具 run_tool:模型经 `run_tool(tool="真实工具名", arguments={...})`
 * 转发调用 skill 知识包提到但未列入请求工具列表的工具。工具事件层(tool.started /
 * tool.result)的 name 恒为 `run_tool`,真实工具名在 arguments.tool 里。
 *
 * 展示重心放在**真实被调用的工具**上,桥接器只是徽标说明:
 * - 折叠态:扳手图标 + 真实工具名 + 实参展平内联预览(与 DefaultToolView 同款);
 * - 展开态:真实工具名 + 「经 run_tool 桥接」小徽标(复用全局 .ui-badge 药丸样式)
 *   + 实参块 + 结果块(结果规则与 DefaultToolView 完全同口径);
 * - arguments.tool 缺失/非串(老数据/异常流/arguments=null)→ 回退显示 run_tool
 *   原名并正常渲染参数,不渲染徽标(此时没有"被桥接的真实工具"可言)。
 *
 * 防御式解析:事件里的 arguments 始终是模型原始下发,可能是平铺形态(模型把实参
 * 直接写在下发顶层,worker 会宽容转发):
 * - `arguments.arguments` 为 object → 用它作实参对象;
 * - 否则若 arguments 除 tool 外还有其他顶层键 → 用「除 tool 外的顶层键」作实参展示;
 * - 再否则实参为空。
 *
 * 运行中态:status 为 undefined(瞬态 tool.started 已到、tool.result 未到)时,
 * 折叠行 running 图标动效与展开态「（等待结果…）」等待文案经 helpers 现成推导正常呈现。
 */

import { WrenchIcon } from '@/components/shared/AppGlyphs'
import JsonBlock from '@/components/shared/JsonBlock'
import { EntryShell } from '@/components/task/entryViews/EntryShell'
import { ToolStartMeta } from './ToolStartMeta'
import { toolStateClass, toolDurationText, toolDurationTintStyle, truncateInlineText } from './helpers'
import type { AggregatedToolDetail, ToolViewDefinition, ToolViewProps } from './types'

/** 桥接解析结果:展示用工具名 + 是否真的桥接到了真实工具(决定徽标显隐)。 */
interface BridgedToolInfo {
  /** 折叠行/展开头展示的工具名(真实工具名,或回退的 run_tool 原名)。 */
  toolName: string
  /** true = arguments.tool 解析出了非空工具名(渲染「经 run_tool 桥接」徽标)。 */
  bridged: boolean
}

/**
 * 解析真实工具名:arguments.tool 为非空 string 才采用;
 * 缺失/非串/空串(null arguments、老数据、异常流)→ 回退 run_tool 原名。
 */
function resolveBridgedTool(detail: AggregatedToolDetail): BridgedToolInfo {
  const args = detail.arguments
  const tool = args && typeof args === 'object' ? args.tool : undefined
  if (typeof tool === 'string' && tool.trim()) {
    return { toolName: tool.trim(), bridged: true }
  }
  return { toolName: detail.toolName || 'run_tool', bridged: false }
}

/**
 * 解析实参对象(宽容平铺形态):
 * ① arguments.arguments 为 object(含数组,展平渲染均兼容)→ 直接采用;
 * ② 否则取「除 tool 外的顶层键」(模型把实参平铺在下发顶层);
 * ③ 都没有 → null(无参)。
 */
function resolveBridgedArgs(detail: AggregatedToolDetail): Record<string, unknown> | null {
  const args = detail.arguments
  if (!args || typeof args !== 'object') return null
  const nested = args.arguments
  if (nested !== null && typeof nested === 'object') {
    return nested as Record<string, unknown>
  }
  const rest: Record<string, unknown> = {}
  for (const [k, v] of Object.entries(args)) {
    if (k !== 'tool') rest[k] = v
  }
  return Object.keys(rest).length > 0 ? rest : null
}

function formatPrimitive(v: unknown): string {
  if (v === null || v === undefined) return 'null'
  if (typeof v === 'string') return v
  if (typeof v === 'number' || typeof v === 'boolean') return String(v)
  return JSON.stringify(v)
}

/**
 * 把实参展平为 `字段名: 字段值` 文本行(与 DefaultToolView 同款式:嵌套对象点路径、
 * 数组下标,无 JSON 的 {} 与键名引号)。helpers 未导出该函数(视图域逻辑),
 * 与 DefaultToolView 一样保留私有副本,不重复注册公共 API。
 */
function flatten(obj: unknown, parentKey = '', lines: string[] = []): string[] {
  if (obj === null || obj === undefined) {
    if (parentKey) {
      lines.push(`${parentKey}: null`)
    }
    return lines
  }
  if (Array.isArray(obj)) {
    obj.forEach((item, i) => {
      const key = parentKey ? `${parentKey}[${i}]` : `[${i}]`
      if (item !== null && typeof item === 'object') {
        flatten(item, key, lines)
      } else {
        lines.push(`${key}: ${formatPrimitive(item)}`)
      }
    })
    return lines
  }
  if (typeof obj === 'object') {
    const entries = Object.entries(obj as Record<string, unknown>)
    for (const [k, v] of entries) {
      const key = parentKey ? `${parentKey}.${k}` : k
      if (v !== null && typeof v === 'object') {
        flatten(v, key, lines)
      } else {
        lines.push(`${key}: ${formatPrimitive(v)}`)
      }
    }
    return lines
  }
  lines.push(parentKey ? `${parentKey}: ${formatPrimitive(obj)}` : formatPrimitive(obj))
  return lines
}

/**
 * 桥接徽标(折叠行与展开头共用一处定义)。
 *
 * 用 `.ui-badge--info`(accent-blue-dim 底 + accent-blue 字)而非 `--neutral`:
 * neutral 的 `--bg-tertiary`(#171b24) 与展开详情区/折叠行背景色差过小,实测肉眼
 * 分辨不出胶囊轮廓,徽标退化成一段普通灰字("看不到角标")。info 色板在明暗两套
 * 主题下都有明确胶囊轮廓;间距由 `.nagent-tool__bridge-badge` 单独承担
 * (折叠行 name 槽无 gap、展开头是 gap:6px 的 flex,两处需求不同)。
 */
function BridgeBadge() {
  return <span className="ui-badge ui-badge--info nagent-tool__bridge-badge">经 run_tool 桥接</span>
}

function RunToolEntry({ detail }: { detail: AggregatedToolDetail }) {
  const hasError = detail.status === 'error'
  // status 为空 = 已下发但结果消息尚未到达(live 运行中态)。
  const isRunning = detail.status === undefined

  const { toolName, bridged } = resolveBridgedTool(detail)
  const args = resolveBridgedArgs(detail)
  const argLines = args ? flatten(args) : []
  const inlinePreview = argLines.length ? truncateInlineText(argLines.join('  ·  ')) : ''

  // 结果展示规则与 DefaultToolView 同口径:
  // - 结构化(对象/数组/标量)→ JSON pretty(JsonBlock);普通文本(字符串)→ 原样显示。
  const isText = typeof detail.result === 'string'
  const resultText = detail.result == null
    ? ''
    : isText
      ? (detail.result as string)
      : JSON.stringify(detail.result, null, 2)
  const resultEmpty = resultText.trim().length === 0

  const stateClass = toolStateClass(detail)
  const durationText = toolDurationText(detail)

  return (
    <EntryShell
      className="nagent-tool nagent-tool--call"
      expandable
      icon={<WrenchIcon size={13} className={`nagent-tool__icon${stateClass ? ` ${stateClass}` : ''}`} />}
      duration={durationText || undefined}
      durationStyle={durationText ? toolDurationTintStyle(detail) : undefined}
      name={
        <>
          {toolName}
          {/* 折叠行也带徽标:日常只看折叠行,桥接标识必须在此可见(展开态另有同款)。 */}
          {bridged ? <BridgeBadge /> : null}
        </>
      }
      summary={<span className="nagent-tool__inline-preview">{inlinePreview}</span>}
    >
      <div className="nagent-tool__detail">
        <ToolStartMeta startedAt={detail.startedAt} />
        <div className="nagent-tool__result-item">
          <div className="nagent-tool__result-item-head">
            <WrenchIcon size={12} className={`nagent-tool__icon${stateClass ? ` ${stateClass}` : ''}`} />
            <span className="nagent-tool__name">{toolName}</span>
            {/* 桥接徽标:真实工具名旁标识该调用经桥接器转发(与折叠行同款)。 */}
            {bridged ? <BridgeBadge /> : null}
          </div>
          {argLines.length ? (
            <div className="nagent-tool__result-block">
              <div className="nagent-tool__result-head">
                <span className="nagent-tool__result-title">参数</span>
              </div>
              <pre className="nagent-tool__result-text">{argLines.join('\n')}</pre>
            </div>
          ) : null}
          <div className="nagent-tool__result-block">
            {hasError ? (
              <div className="nagent-tool__result-head">
                <span className="nagent-tool__result-title">错误输出</span>
              </div>
            ) : (
              <div className="nagent-tool__result-head">
                <span className="nagent-tool__result-title">结果</span>
              </div>
            )}
            {isText ? (
              <pre className="nagent-tool__result-text nagent-tool__result-text--raw">
                {resultEmpty ? (isRunning ? '（等待结果…）' : '（无输出）') : resultText}
              </pre>
            ) : (
              resultEmpty ? (
                <pre className="nagent-tool__result-text">{isRunning ? '（等待结果…）' : '（无输出）'}</pre>
              ) : (
                <JsonBlock content={resultText} showToolbar={false} wrapLines={false} />
              )
            )}
          </div>
        </div>
      </div>
    </EntryShell>
  )
}

function RunToolView({ details }: ToolViewProps) {
  return (
    <>
      {details.map((detail, idx) => (
        <RunToolEntry key={detail.toolCallId ?? idx} detail={detail} />
      ))}
    </>
  )
}

export default RunToolView

export const toolView: ToolViewDefinition = {
  toolName: 'run_tool',
  component: RunToolView,
}
