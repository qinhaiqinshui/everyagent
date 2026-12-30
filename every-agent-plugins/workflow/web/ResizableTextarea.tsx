/**
 * ResizableTextarea —— 触屏友好的「可拖拽调高」textarea（workflow 插件自持）。
 *
 * 背景：属性面板（command / AI input 模板 / system prompt / 询问节点问题与选项 /
 * 边输入模板）、实例决策横幅（换输入重试 / 自定义回答）、设置段（运行引导语）等
 * textarea 虽带 CSS `resize: vertical`，但触屏端原生拖拽手柄不可用——iOS Safari
 * 根本不渲染，安卓的手柄过小且与页面滚动手势冲突。内容一多只能在小框里艰难滚动，
 * 移动端体验很差。
 *
 * 本组件在移动端断点（≤768px，与 useIsMobile 同口径）为 textarea 追加一个自绘
 * 拖拽手柄（textarea 下方横条）：
 * - 按住上下拖动即调高——Pointer Events + setPointerCapture（拖出手柄仍跟踪），
 *   touch-action:none 防拖动触发页面滚动，user-select:none 防拖动选中文字；
 * - 双击手柄复位（回到类默认 min-height 形态）；
 * - 键盘可达：手柄可聚焦，↑/↓ 微调（Shift = 大步进），Home/End 最小/最大；
 * - 高度上限默认 min(视口高 60%, 520px)，拖拽时现取（旋转屏/分屏自适应），
 *   可用 maxHeight 收口（决策横幅等固定高度容器内防挤压邻区）。
 * 桌面端（>768px）不渲染 wrapper 与手柄，DOM 与原生 resize 行为和旧版完全一致
 * （零回归）；≤768px 时被包裹的 textarea 关掉原生 resize，由自绘手柄接管，
 * 避免部分安卓浏览器出现「双 handles」。
 *
 * 样式：wf-rta-* 前缀 <style> 幂等注入（与插件其余样式同范式）；视觉走宿主
 * UI Token（var(--*) 带暗色回退值），不依赖 antd。
 */
import React from 'react'
import { useIsMobile } from './useIsMobile'

const RTA_STYLE_ID = 'wf-rta-styles'

/** 手柄样式注入（幂等；document 缺席静默）。挂载即触发，供各面板零配置复用。 */
function ensureResizableTextareaStyles(): void {
  if (typeof document === 'undefined' || document.getElementById(RTA_STYLE_ID)) return
  const style = document.createElement('style')
  style.id = RTA_STYLE_ID
  style.textContent = `
/* ── 可拖拽调高 textarea（移动端自绘手柄；桌面端不渲染 wrapper，本组样式不出现） ── */
.wf-rta { display: flex; flex-direction: column; flex: 1 1 auto; min-height: 0; }
.wf-rta-handle { flex: none; display: flex; align-items: center; justify-content: center; height: 30px; margin: 1px 0 5px; padding: 0; border: none; background: transparent; cursor: ns-resize; touch-action: none; user-select: none; -webkit-user-select: none; -webkit-tap-highlight-color: transparent; }
.wf-rta-handle:focus { outline: none; }
.wf-rta-grip { width: 44px; height: 5px; border-radius: 999px; background: var(--border-strong, #3b4658); transition: background-color 0.12s ease; }
.wf-rta-handle:hover .wf-rta-grip, .wf-rta-handle:focus-visible .wf-rta-grip { background: var(--accent-blue, #61a5ff); }
.wf-rta--dragging .wf-rta-grip { background: var(--accent-blue, #61a5ff); }
/* 触屏端原生 resize 手柄不可用（iOS 不渲染 / 安卓过小），被包裹的 textarea 关掉
   原生 resize，避免与自绘手柄叠成双 handles（≤768px 与 useIsMobile 同口径）。 */
@media (max-width: 768px) {
  .wf-rta textarea { resize: none; }
}
`
  document.head.appendChild(style)
}

export interface ResizableTextareaProps extends React.TextareaHTMLAttributes<HTMLTextAreaElement> {
  /** 拖拽下限（px）。缺省 72（与 .wf-editor-textarea 的 min-height 对齐）。 */
  minHeight?: number
  /** 拖拽上限（px）。缺省 min(视口高 60%, 520px)，拖拽时现取。 */
  maxHeight?: number
  /** 手柄无障碍标签（role=separator 的 aria-label）。 */
  resizeLabel?: string
}

/** 缺省拖拽上限：视口高 60%、封顶 520px（拖拽时现取，旋转屏自适应）。 */
function defaultMaxHeight(): number {
  if (typeof window === 'undefined') return 520
  return Math.round(Math.min(window.innerHeight * 0.6, 520))
}

/**
 * 触屏可拖拽调高的 textarea。
 *
 * 用法与原生 <textarea> 完全一致（value/onChange/placeholder/readOnly/disabled/
 * className/style 等全部透传），仅追加 minHeight / maxHeight / resizeLabel 三个
 * 可选 props。移动端渲染 wrapper（textarea + 拖拽手柄），桌面端原样渲染 textarea。
 */
export function ResizableTextarea(props: ResizableTextareaProps): React.ReactElement {
  const {
    minHeight = 72,
    maxHeight,
    resizeLabel = '拖动调整输入框高度；双击复位',
    className,
    style,
    ...rest
  } = props
  const isMobile = useIsMobile()
  React.useEffect(ensureResizableTextareaStyles, [])

  const taRef = React.useRef<HTMLTextAreaElement | null>(null)
  /** 拖拽设定的高度（px）；null = 未拖过，回落类默认 min-height 形态。 */
  const [height, setHeight] = React.useState<number | null>(null)
  const [dragging, setDragging] = React.useState(false)
  /** 拖拽会话：起始指针位置 + 起始实测高度（以实测值计算避免状态滞后漂移）。 */
  const drag = React.useRef<{ pointerId: number; startY: number; startH: number } | null>(null)

  const clamp = (h: number): number => Math.min(maxHeight ?? defaultMaxHeight(), Math.max(minHeight, Math.round(h)))

  // ── 桌面端：不包 wrapper、不渲染手柄——DOM/样式与旧版逐字节一致，原生 resize 照旧 ──
  if (!isMobile) {
    return <textarea ref={taRef} className={className} style={style} {...rest} />
  }

  const onPointerDown = (e: React.PointerEvent<HTMLDivElement>) => {
    const ta = taRef.current
    if (!ta || !e.isPrimary) return
    e.preventDefault() // 抑制长按选择/兼容鼠标事件，拖拽手势全程归手柄
    drag.current = { pointerId: e.pointerId, startY: e.clientY, startH: ta.getBoundingClientRect().height }
    e.currentTarget.setPointerCapture(e.pointerId)
    setDragging(true)
  }
  const onPointerMove = (e: React.PointerEvent<HTMLDivElement>) => {
    const st = drag.current
    if (!st || st.pointerId !== e.pointerId) return
    setHeight(clamp(st.startH + (e.clientY - st.startY)))
  }
  const endDrag = (e: React.PointerEvent<HTMLDivElement>) => {
    const st = drag.current
    if (!st || st.pointerId !== e.pointerId) return
    drag.current = null
    setDragging(false)
    try {
      e.currentTarget.releasePointerCapture(e.pointerId)
    } catch {
      // pointerup 后捕获已被浏览器隐式释放；忽略即可
    }
  }
  const onKeyDown = (e: React.KeyboardEvent<HTMLDivElement>) => {
    const current = height ?? taRef.current?.getBoundingClientRect().height ?? minHeight
    const step = e.shiftKey ? 64 : 24
    if (e.key === 'ArrowUp') {
      e.preventDefault()
      setHeight(clamp(current - step))
    } else if (e.key === 'ArrowDown') {
      e.preventDefault()
      setHeight(clamp(current + step))
    } else if (e.key === 'Home') {
      e.preventDefault()
      setHeight(minHeight)
    } else if (e.key === 'End') {
      e.preventDefault()
      setHeight(clamp(Number.MAX_SAFE_INTEGER))
    }
  }

  return (
    <div className={`wf-rta${dragging ? ' wf-rta--dragging' : ''}`}>
      <textarea
        ref={taRef}
        className={className}
        // 已拖过：显式高度说了算（minHeight 归零，避免类 min-height 与拖拽下限
        // 不一致导致手柄位置和实际高度错位）；未拖过：minHeight prop 内联生效，
        // 与桌面端原 style={{ minHeight }} 的初始形态逐像素一致。
        style={height != null ? { ...style, height, minHeight: 0 } : { ...style, minHeight }}
        {...rest}
      />
      <div
        className="wf-rta-handle"
        role="separator"
        aria-orientation="horizontal"
        aria-label={resizeLabel}
        aria-valuenow={height ?? undefined}
        aria-valuemin={minHeight}
        aria-valuemax={maxHeight ?? defaultMaxHeight()}
        tabIndex={0}
        title={resizeLabel}
        onPointerDown={onPointerDown}
        onPointerMove={onPointerMove}
        onPointerUp={endDrag}
        onPointerCancel={endDrag}
        onDoubleClick={() => setHeight(null)}
        onContextMenu={e => e.preventDefault()}
        onKeyDown={onKeyDown}
      >
        <span className="wf-rta-grip" aria-hidden="true" />
      </div>
    </div>
  )
}
