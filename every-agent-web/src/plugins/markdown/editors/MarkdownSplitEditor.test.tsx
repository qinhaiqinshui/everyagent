// @vitest-environment jsdom
/**
 * MarkdownSplitEditor 初始行号定位回归测试(只读预览 → 编辑模式切换的滚动位置迁移):
 *
 * 历史缺陷(生产可复现,经 Edge + 生产构建自动化驱动证实):定位链路
 * scrollEditorToLine 此前经 CodeMirror requestMeasure 的 write 回调 dispatch
 * scrollIntoView,而 write 在 CM 的 Measuring/Updating 阶段执行,此刻 dispatch 必抛
 * 「Calls to EditorView.update are not allowed while an update is in progress」,
 * 且被 CM 的 logException 静默吞掉——滚动从未生效,首次预览切编辑模式跳回第一行。
 * 修复后 dispatch 延迟到宏任务(退出 CM update 循环),由 CM 随后的测量循环以真实
 * 几何应用滚动。
 *
 * 附带防御:定位 effect 先置位一次性消费标记再异步执行,若 effect 在执行前被清理
 * (React 18 StrictMode 开发态 double-mount 的 setup→cleanup→setup,或 deps 在
 * 异步窗口内变化),cleanup 回滚标记让下一轮 setup 重新消费,避免定位永久丢失。
 *
 * 测试以 React.StrictMode 包裹挂载,断言定位调用确实发生(jsdom 无真实布局,
 * scrollEditorToLine/scrollPreviewToLine 以 mock 佐证,CodeMirrorEditor 以桩件
 * 提供非空文档的伪 view)。
 */
import { describe, it, expect, afterEach, beforeAll, vi } from 'vitest'
import React from 'react'
import { createRoot, type Root } from 'react-dom/client'

vi.mock('./markdownScrollSync', () => ({
  scrollEditorToLine: vi.fn(),
  scrollPreviewToLine: vi.fn(),
  getPreviewTopSourceLine: vi.fn(() => null),
  getEditorTopLine: vi.fn(() => 1),
}))

vi.mock('@/components/shared/CodeMirrorEditor', () => ({
  default: (props: {
    viewRef?: { current: unknown }
    scrollRef?: { current: unknown }
  }) => {
    // 渲染期挂伪 view:非空文档即视为内容就绪(定位 effect 的就绪判据)。
    if (props.viewRef) props.viewRef.current = { state: { doc: { length: 500, lines: 50 } } }
    if (props.scrollRef) props.scrollRef.current = document.createElement('div')
    return null
  },
}))

vi.mock('@/utils/appAntdBridge', () => ({ antdMessage: vi.fn() }))

import { scrollEditorToLine, scrollPreviewToLine } from './markdownScrollSync'
import { AppUiProvider } from '@/components/app/AppUiContext'
import MarkdownSplitEditor from './MarkdownSplitEditor'

const MD = Array.from({ length: 60 }, (_, index) => `第 ${index + 1} 行内容`).join('\n')

beforeAll(() => {
  (globalThis as { IS_REACT_ACT_ENVIRONMENT?: boolean }).IS_REACT_ACT_ENVIRONMENT = true
  if (typeof globalThis.requestAnimationFrame !== 'function') {
    globalThis.requestAnimationFrame = (callback: FrameRequestCallback): number =>
      window.setTimeout(() => callback(performance.now()), 0) as unknown as number
  }
  if (typeof globalThis.cancelAnimationFrame !== 'function') {
    globalThis.cancelAnimationFrame = (handle: number): void => { window.clearTimeout(handle) }
  }
})

const roots: { container: HTMLElement; root: Root }[] = []

async function renderSplitEditor(options: {
  viewMode: 'editor' | 'preview'
  initialEditorLine?: number | null
  strict?: boolean
}): Promise<HTMLElement> {
  const { viewMode, initialEditorLine = null, strict = true } = options
  const container = document.createElement('div')
  document.body.appendChild(container)
  const root = createRoot(container)
  roots.push({ container, root })
  const element = (
    <AppUiProvider>
      <MarkdownSplitEditor
        value={MD}
        onChange={() => {}}
        viewMode={viewMode}
        layout="horizontal"
        wrapLines
        onViewModeChange={() => {}}
        initialEditorLine={initialEditorLine}
      />
    </AppUiProvider>
  )
  await React.act(async () => {
    root.render(strict ? <React.StrictMode>{element}</React.StrictMode> : element)
  })
  // 冲刷挂起的 rAF(setTimeout 兜底实现)定位回调。
  await React.act(async () => {
    await new Promise((resolve) => setTimeout(resolve, 60))
  })
  return container
}

afterEach(async () => {
  vi.clearAllMocks()
  while (roots.length) {
    const { container, root } = roots.pop()!
    await React.act(async () => {
      root.unmount()
    })
    container.remove()
  }
})

describe('MarkdownSplitEditor 初始行号定位(StrictMode double-mount 回归)', () => {
  it('StrictMode 包裹、编辑器视图挂载:initialEditorLine 定位仍被执行', async () => {
    await renderSplitEditor({ viewMode: 'editor', initialEditorLine: 50 })
    expect(scrollEditorToLine).toHaveBeenCalled()
    expect(vi.mocked(scrollEditorToLine).mock.calls[0]?.[1]).toBe(50)
  })

  it('非 StrictMode 下定位执行一次(正常路径不回归)', async () => {
    await renderSplitEditor({ viewMode: 'editor', initialEditorLine: 50, strict: false })
    expect(scrollEditorToLine).toHaveBeenCalledTimes(1)
    expect(vi.mocked(scrollEditorToLine).mock.calls[0]?.[1]).toBe(50)
  })

  it('StrictMode 包裹、挂载即预览视图:pendingInitialPreviewLine 定位仍被执行', async () => {
    await renderSplitEditor({ viewMode: 'preview', initialEditorLine: 30 })
    expect(scrollPreviewToLine).toHaveBeenCalled()
    expect(vi.mocked(scrollPreviewToLine).mock.calls[0]?.[1]).toBe(30)
  })

  it('无 initialEditorLine 时不触发任何定位', async () => {
    await renderSplitEditor({ viewMode: 'editor' })
    expect(scrollEditorToLine).not.toHaveBeenCalled()
    expect(scrollPreviewToLine).not.toHaveBeenCalled()
  })
})
