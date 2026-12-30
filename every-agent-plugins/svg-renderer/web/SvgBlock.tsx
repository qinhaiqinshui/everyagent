import React, { useEffect, useMemo, useRef, useState } from 'react'
import { CheckOutlined, CloseOutlined, CopyOutlined, DownloadOutlined, LoadingOutlined, PictureOutlined } from '@ant-design/icons'
import { closeSvgFragment } from './closeFragment'
import { sanitizeSvgHtml, type SanitizeResult } from './sanitize'

/**
 * SVG 输出块：把 <svg-image> 标签内的 SVG 源码消毒后渲染为图形。
 *
 * 流式渐进渲染：AI 输出过程中（streaming）闭合标签尚未到达时，经
 * closeSvgFragment 容错闭合已到达片段并渲染部分图形，观感为图形自上而下
 * 逐步加载；消息定稿但闭合标签缺席（truncated，输出中断）时同样尽力渲染，
 * 并标注「内容不完整」。
 *
 * 安全策略（净化器单一来源 ./sanitize，供 icon 净化等场景复用，禁另写等价逻辑）：
 *   - 只允许 SVG 图形元素进入输出，script / image / foreignObject / a 等一律丢弃
 *     （image 经 innerHTML 的 HTML 解析器别名为 img，src 即任意外链图片加载，
 *     审计 M-5 将其整体移出白名单）；
 *   - 移除所有 on* 事件属性与 href / xlink:href / src / style 属性
 *     （style 的 CSS url() 与 src 的外链资源均为外链信标信道，整体丢弃）；
 *   - 仅使用浏览器内置 DOMParser / XMLSerializer，零第三方依赖。
 *   - 渐进路径与终态共用同一消毒管线，流式期间不降低安全标准。
 */

/**
 * 流式期间节流取值：每个窗口内首帧直通、后续更新合并为窗口末尾一次
 * （leading + trailing），避免高频 chunk 全量重解析。intervalMs=0 直通
 * （终态 / 已定稿内容不再变化，无节流必要）。
 */
function useThrottledValue<T>(value: T, intervalMs: number): T {
  const [throttled, setThrottled] = useState(value)
  const lastEmitRef = useRef(-Infinity)
  const timerRef = useRef<number | null>(null)
  const valueRef = useRef(value)
  valueRef.current = value

  useEffect(() => {
    if (value === throttled) {
      return
    }
    const elapsed = Date.now() - lastEmitRef.current
    if (elapsed >= intervalMs) {
      lastEmitRef.current = Date.now()
      setThrottled(value)
    } else if (timerRef.current == null) {
      // trailing：窗口末尾取最新值（期间新值持续写 valueRef，天然合并）。
      timerRef.current = window.setTimeout(() => {
        timerRef.current = null
        lastEmitRef.current = Date.now()
        setThrottled(valueRef.current)
      }, intervalMs - elapsed)
    }
    // 注意：不在此清理 trailing 定时器——高频更新会反复重跑本 effect，
    // 中途清理会让末次更新丢失；卸载清理见下方独立 effect。
  }, [value, throttled, intervalMs])

  useEffect(() => {
    return () => {
      if (timerRef.current != null) {
        window.clearTimeout(timerRef.current)
        timerRef.current = null
      }
    }
  }, [])

  return throttled
}

const containerStyle: React.CSSProperties = {
  margin: '8px 0',
  padding: 12,
  border: '1px solid var(--ea-border-color, #e5e5e5)',
  borderRadius: 8,
  background: 'var(--ea-bg-container, #fff)',
  overflow: 'auto',
  lineHeight: 0,
  position: 'relative',
}

// ── 操作按钮（复制 / 下载 / 导出 PNG）───────────────────────────────────
//
// 交互形态（按输入设备区分）：
//   - hover 设备（桌面鼠标）：鼠标悬停容器时按钮浮现（CSS :hover，模块级样式表）；
//   - 触摸设备（hover: none）：点击图形区域 toggle 按钮显隐（--open 类）。
// 按钮触发即用反馈（✓/✕ 图标切换），不弹全局 toast，保持插件自包含。
//
// 下载 / 导出走浏览器原生下载（Blob + objectURL + <a download>）：内容落在**运行
// 浏览器的设备**上——通过 web 远程访问时即下载到访问端，与宿主 downloadBlob
// 同一机制（插件不可 import 宿主内部路径，此处内联同等实现）。
// 导出 PNG：消毒产物无任何外链引用（sanitize 白名单保证），data URL 加载的同源
// SVG 图像不会污染画布，Image 解码 → canvas 绘制 → toBlob('image/png') 可直接出图。

let actionStylesInjected = false

/** 注入操作按钮样式（模块级一次；hover 行为无法用 inline style 表达）。 */
function ensureActionStyles(): void {
  if (actionStylesInjected || typeof document === 'undefined') {
    return
  }
  actionStylesInjected = true
  const style = document.createElement('style')
  style.textContent = `
.ea-svg-wrap { position: relative; }
.ea-svg-actions {
  position: absolute; top: 8px; right: 8px; z-index: 2;
  display: flex; gap: 6px;
  opacity: 0; visibility: hidden; pointer-events: none;
  transition: opacity .15s ease, visibility .15s ease;
}
.ea-svg-actions.ea-svg-actions--open,
.ea-svg-actions:focus-within { opacity: 1; visibility: visible; pointer-events: auto; }
@media (hover: hover) {
  .ea-svg-wrap:hover .ea-svg-actions { opacity: 1; visibility: visible; pointer-events: auto; }
}
.ea-svg-btn {
  display: inline-flex; align-items: center; justify-content: center;
  width: 28px; height: 28px; padding: 0;
  border: 1px solid var(--ea-border-color, #e5e5e5);
  border-radius: 6px;
  background: var(--ea-bg-container, #fff);
  color: var(--ea-text-secondary, #666);
  cursor: pointer;
  box-shadow: 0 1px 4px rgba(0, 0, 0, .1);
}
.ea-svg-btn:hover { color: #4a6cf7; border-color: #4a6cf7; }
.ea-svg-btn:active { transform: scale(.94); }
.ea-svg-btn--ok { color: #22c55e; border-color: #22c55e; }
.ea-svg-btn--fail { color: #d4380d; border-color: #d4380d; }
`
  document.head.appendChild(style)
}

ensureActionStyles()

/** 是否纯触摸设备（无 hover 能力）：决定按钮显隐走「点击 toggle」还是「悬停浮现」。 */
function useTouchMode(): boolean {
  const [touch, setTouch] = useState(false)
  useEffect(() => {
    if (typeof window.matchMedia !== 'function') {
      return
    }
    const mq = window.matchMedia('(hover: none)')
    const apply = () => setTouch(mq.matches)
    apply()
    mq.addEventListener('change', apply)
    return () => mq.removeEventListener('change', apply)
  }, [])
  return touch
}

/** 复制文本：clipboard API 优先，非安全上下文（http 访问）降级 execCommand。 */
async function copyText(text: string): Promise<boolean> {
  try {
    await navigator.clipboard.writeText(text)
    return true
  } catch {
    // Clipboard API 仅安全上下文可用；局域网 http 访问时走隐藏 textarea 兜底。
    try {
      const ta = document.createElement('textarea')
      ta.value = text
      ta.style.position = 'fixed'
      ta.style.opacity = '0'
      document.body.appendChild(ta)
      ta.select()
      const ok = document.execCommand('copy')
      document.body.removeChild(ta)
      return ok
    } catch {
      return false
    }
  }
}

/** 时间戳文件名基名：svg-YYYYMMDD-HHmmss（防重名，调用方按需追加扩展名）。 */
function stampFileBase(): string {
  const d = new Date()
  const p = (n: number) => String(n).padStart(2, '0')
  return `svg-${d.getFullYear()}${p(d.getMonth() + 1)}${p(d.getDate())}-${p(d.getHours())}${p(d.getMinutes())}${p(d.getSeconds())}`
}

/** 触发浏览器原生下载（内容落在运行浏览器的设备上）。 */
function downloadBlob(blob: Blob, fileName: string): void {
  const objectUrl = URL.createObjectURL(blob)
  const anchor = document.createElement('a')
  anchor.href = objectUrl
  anchor.download = fileName
  anchor.rel = 'noopener'
  document.body.appendChild(anchor)
  anchor.click()
  document.body.removeChild(anchor)
  URL.revokeObjectURL(objectUrl)
}

function downloadSvg(svgMarkup: string): void {
  const doc = `<?xml version="1.0" encoding="UTF-8"?>\n${svgMarkup}`
  downloadBlob(new Blob([doc], { type: 'image/svg+xml;charset=utf-8' }), `${stampFileBase()}.svg`)
}

/** 导出 PNG 画布最长边上限：超过时按比例压缩绘制倍率，防超大图撑爆内存。 */
const PNG_MAX_SIDE = 8000

/** 从消毒后的 SVG 标记解析固有像素尺寸：width/height 属性优先，缺省按 viewBox 推导（可单边推导），最终回退浏览器默认 300×150。 */
function parseSvgSize(svgMarkup: string): { width: number; height: number } {
  const svg = new DOMParser().parseFromString(svgMarkup, 'image/svg+xml').documentElement
  const positive = (v: string | null): number | null => {
    const n = Number.parseFloat(v ?? '')
    return Number.isFinite(n) && n > 0 ? n : null
  }
  // 解析失败（parsererror / 非 svg 根）回退默认尺寸，与浏览器渲染兜底一致。
  if (svg.tagName !== 'svg') {
    return { width: 300, height: 150 }
  }
  const vb = svg.getAttribute('viewBox')?.trim().split(/[\s,]+/) ?? []
  const vbW = vb.length === 4 ? positive(vb[2]) : null
  const vbH = vb.length === 4 ? positive(vb[3]) : null
  let width = positive(svg.getAttribute('width'))
  let height = positive(svg.getAttribute('height'))
  if (width == null && height == null && vbW != null && vbH != null) {
    width = vbW
    height = vbH
  } else if (width == null && height != null && vbW != null && vbH != null) {
    width = (height * vbW) / vbH
  } else if (height == null && width != null && vbW != null && vbH != null) {
    height = (width * vbH) / vbW
  }
  return { width: width ?? 300, height: height ?? 150 }
}

/** SVG → PNG 导出并触发下载：data URL 装载消毒产物 → Image 解码 → canvas 2x 绘制 → toBlob('image/png')。
 *  2x 倍率保证高分屏清晰度；消毒产物无外链引用，画布不被污染，toBlob 不会被安全策略拦截。
 *  任一环节失败（解码 / 上下文 / 编码）抛错，由调用方转为失败反馈。 */
async function downloadPng(svgMarkup: string): Promise<void> {
  const { width, height } = parseSvgSize(svgMarkup)
  const scale = Math.min(2, PNG_MAX_SIDE / Math.max(width, height))
  const img = new Image()
  img.src = `data:image/svg+xml;charset=utf-8,${encodeURIComponent(svgMarkup)}`
  await new Promise<void>((resolve, reject) => {
    img.onload = () => resolve()
    img.onerror = () => reject(new Error('SVG 图像解码失败'))
  })
  const canvas = document.createElement('canvas')
  canvas.width = Math.max(1, Math.round(width * scale))
  canvas.height = Math.max(1, Math.round(height * scale))
  const ctx = canvas.getContext('2d')
  if (ctx == null) {
    throw new Error('无法创建 Canvas 2D 上下文')
  }
  ctx.drawImage(img, 0, 0, canvas.width, canvas.height)
  const blob = await new Promise<Blob | null>(resolve => canvas.toBlob(resolve, 'image/png'))
  if (blob == null) {
    throw new Error('PNG 编码失败')
  }
  downloadBlob(blob, `${stampFileBase()}.png`)
}

/** 操作按钮栏。复制/下载/导出 PNG 内容均为消毒后的 SVG（与所见图形一致，可直接使用）。 */
function SvgActions({ svgMarkup, open }: { svgMarkup: string; open: boolean }) {
  /** 各按钮独立反馈：ok / fail / null（无反馈），互不挤占。 */
  const [copyFeedback, setCopyFeedback] = useState<'ok' | 'fail' | null>(null)
  const [pngFeedback, setPngFeedback] = useState<'ok' | 'fail' | null>(null)
  /** PNG 转换进行中：防重复点击（Image 解码 + canvas 绘制非瞬时）。 */
  const [pngBusy, setPngBusy] = useState(false)
  const copyTimerRef = useRef<number | null>(null)
  const pngTimerRef = useRef<number | null>(null)

  useEffect(() => {
    return () => {
      if (copyTimerRef.current != null) {
        window.clearTimeout(copyTimerRef.current)
      }
      if (pngTimerRef.current != null) {
        window.clearTimeout(pngTimerRef.current)
      }
    }
  }, [])

  const showFeedback = (
    set: (v: 'ok' | 'fail' | null) => void,
    timerRef: { current: number | null },
    kind: 'ok' | 'fail',
  ) => {
    set(kind)
    if (timerRef.current != null) {
      window.clearTimeout(timerRef.current)
    }
    timerRef.current = window.setTimeout(() => {
      timerRef.current = null
      set(null)
    }, 1500)
  }

  const handleCopy = async (e: React.MouseEvent) => {
    e.stopPropagation() // 触摸模式下防止冒泡到容器 toggle 关闭按钮栏
    const ok = await copyText(svgMarkup)
    showFeedback(setCopyFeedback, copyTimerRef, ok ? 'ok' : 'fail')
  }

  const handleDownload = (e: React.MouseEvent) => {
    e.stopPropagation()
    downloadSvg(svgMarkup)
  }

  const handleExportPng = async (e: React.MouseEvent) => {
    e.stopPropagation()
    if (pngBusy) {
      return
    }
    setPngBusy(true)
    try {
      await downloadPng(svgMarkup)
      showFeedback(setPngFeedback, pngTimerRef, 'ok')
    } catch {
      showFeedback(setPngFeedback, pngTimerRef, 'fail')
    } finally {
      setPngBusy(false)
    }
  }

  const btnClass = (fb: 'ok' | 'fail' | null) =>
    fb === 'ok' ? 'ea-svg-btn ea-svg-btn--ok' : fb === 'fail' ? 'ea-svg-btn ea-svg-btn--fail' : 'ea-svg-btn'

  return (
    <div className={open ? 'ea-svg-actions ea-svg-actions--open' : 'ea-svg-actions'}>
      <button
        type="button"
        className={btnClass(copyFeedback)}
        title="复制 SVG 源码"
        aria-label="复制 SVG 源码"
        onClick={handleCopy}
      >
        {copyFeedback === 'ok' ? <CheckOutlined /> : copyFeedback === 'fail' ? <CloseOutlined /> : <CopyOutlined />}
      </button>
      <button
        type="button"
        className="ea-svg-btn"
        title="下载 SVG 文件"
        aria-label="下载 SVG 文件"
        onClick={handleDownload}
      >
        <DownloadOutlined />
      </button>
      <button
        type="button"
        className={btnClass(pngFeedback)}
        title="导出 PNG 图片"
        aria-label="导出 PNG 图片"
        onClick={handleExportPng}
      >
        {pngFeedback === 'ok' ? (
          <CheckOutlined />
        ) : pngFeedback === 'fail' ? (
          <CloseOutlined />
        ) : pngBusy ? (
          <LoadingOutlined spin />
        ) : (
          <PictureOutlined />
        )}
      </button>
    </div>
  )
}

/** 渐进渲染状态提示（图下方小字）。 */
const statusStyle: React.CSSProperties = {
  margin: '8px 0 0',
  fontSize: 12,
  color: 'var(--ea-text-secondary, #888)',
  lineHeight: 1.6,
}

/** 截断告示（内容不完整，比生成中提示更醒目）。 */
const truncatedStyle: React.CSSProperties = {
  ...statusStyle,
  color: '#d48806',
}

/** 生成中占位行。 */
const placeholderStyle: React.CSSProperties = {
  ...statusStyle,
  margin: 0,
  padding: '4px 0',
}

const errorHintStyle: React.CSSProperties = {
  margin: '0 0 6px',
  fontSize: 12,
  color: '#d4380d',
}

const rawTextStyle: React.CSSProperties = {
  margin: 0,
  padding: 8,
  fontSize: 12,
  lineHeight: 1.6,
  whiteSpace: 'pre-wrap',
  wordBreak: 'break-all',
  background: 'var(--ea-bg-code, #f6f6f6)',
  borderRadius: 6,
  color: 'var(--ea-text-secondary, #666)',
}

export interface SvgBlockProps {
  svgSource: string
  /** 流式生成中（闭合标签未到达，消息仍在输出）。 */
  streaming?: boolean
  /** 消息已定稿但闭合标签缺席（输出中断，内容不完整）。 */
  truncated?: boolean
}

export default function SvgBlock({ svgSource, streaming, truncated }: SvgBlockProps) {
  const progressive = Boolean(streaming || truncated)
  // 流式期间节流重解析；定稿 / 终态直通（内容已定型，intervalMs=0）。
  const effectiveSource = useThrottledValue(svgSource, streaming ? 160 : 0)

  // 操作按钮：触摸设备点击图形区域 toggle 显隐；桌面设备由 CSS hover 接管。
  const touchMode = useTouchMode()
  const [actionsOpen, setActionsOpen] = useState(false)

  const result = useMemo<SanitizeResult>(() => {
    if (!progressive) {
      return sanitizeSvgHtml(effectiveSource)
    }
    // 渐进路径：容错闭合后走同一消毒管线（安全标准与终态一致）。
    const fragment = closeSvgFragment(effectiveSource)
    if (fragment.closed != null) {
      const sanitized = sanitizeSvgHtml(fragment.closed)
      if (sanitized.html != null) {
        return sanitized
      }
    }
    // 根标签尚未完整到达（内容太早）或容错闭合仍解析失败。
    return { html: null, error: '生成中' }
  }, [effectiveSource, progressive])

  if (result.html !== null) {
    return (
      <div
        className="ea-svg-wrap"
        style={containerStyle}
        onClick={streaming ? undefined : touchMode ? () => setActionsOpen(v => !v) : undefined}
      >
        {/* 消毒产物：白名单元素 + 已剔除 on* / href / src / style 属性，可安全注入 */}
        <div dangerouslySetInnerHTML={{ __html: result.html }} />
        {streaming ? null : <SvgActions svgMarkup={result.html} open={actionsOpen} />}
        {streaming ? <p style={statusStyle}>▍图形生成中…</p> : null}
        {truncated ? <p style={truncatedStyle}>⚠ 图形内容不完整（输出已中断）</p> : null}
      </div>
    )
  }

  // 生成中且暂无可渲染内容：占位等待（不倾倒源码——这正是本次要消除的体验）。
  if (streaming) {
    return (
      <div style={containerStyle}>
        <p style={placeholderStyle}>▍正在生成 SVG 图形…</p>
      </div>
    )
  }

  return (
    <div style={{ ...containerStyle, lineHeight: 1.6 }}>
      <p style={errorHintStyle}>
        SVG 渲染失败（{truncated ? '输出中断，内容不完整' : result.error ?? '未知错误'}），显示原始内容：
      </p>
      <pre style={rawTextStyle}>{svgSource}</pre>
    </div>
  )
}
