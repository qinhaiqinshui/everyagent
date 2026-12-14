// @vitest-environment jsdom
/**
 * MarkdownSplitEditor 滚动位置迁移回归测试(预览 ↔ 编辑视图互切 + 初始行号定位):
 *
 * 历史缺陷一(生产可复现,经 Edge + 生产构建自动化驱动证实):定位链路
 * scrollEditorToLine 此前经 CodeMirror requestMeasure 的 write 回调 dispatch
 * scrollIntoView,而 write 在 CM 的 Measuring/Updating 阶段执行,此刻 dispatch 必抛
 * 「Calls to EditorView.update are not allowed while an update is in progress」,
 * 且被 CM 的 logException 静默吞掉——滚动从未生效,首次预览切编辑模式跳回第一行。
 * 修复后 dispatch 延迟到宏任务(退出 CM update 循环),由 CM 随后的测量循环以真实
 * 几何应用滚动。
 *
 * 历史缺陷二:readwrite 标签页(任务工具卡片/搜索结果/「打开并编辑」等入口)打开即
 * 预览视图,首次点「编辑」走组件内部 viewMode 切换,此前仅恢复编辑器自身记录的
 * scrollTop——编辑器从未在视,记录恒 0,跳回第一行。修复后单栏互切优先按「对侧
 * 视口顶部源行号」迁移(滚动时 rAF 采样),采样缺失才退回 scrollTop 恢复。
 *
 * 附带防御:initialEditorLine 定位 effect 先置位一次性消费标记再异步执行,若 effect
 * 在执行前被清理(React 18 StrictMode 开发态 double-mount,或 deps 在异步窗口内
 * 变化),cleanup 回滚标记让下一轮 setup 重新消费,避免定位永久丢失。
 *
 * jsdom 无真实布局:markdownScrollSync 以 mock 佐证(行号值经 mock 变量注入),
 * CodeMirrorEditor 以桩件提供非空文档的伪 view,滚动事件直接派发在滚动容器上。
 */
import { describe, it, expect, afterEach, beforeAll, vi } from 'vitest'
import React from 'react'
import { createRoot, type Root } from 'react-dom/client'

// mock 变量须以 mock 前缀命名才可在 vi.mock 工厂内引用。
let mockPreviewTopLine: number | null = null
let mockEditorTopLine: number | null = null

vi.mock('./markdownScrollSync', () => ({
  scrollEditorToLine: vi.fn(),
  scrollPreviewToLine: vi.fn(),
  getPreviewTopSourceLine: vi.fn(() => mockPreviewTopLine),
  getEditorTopLine: vi.fn(() => mockEditorTopLine),
}))

const stubScroller = document.createElement('div')
// jsdom 无布局,scrollHeight/clientHeight 恒 0;实例级覆盖为「可滚动」形态,
// 使编辑器侧顶行号采样守卫(scrollHeight > clientHeight)在测试中成立。
Object.defineProperties(stubScroller, {
  scrollHeight: { value: 5000, configurable: true },
  clientHeight: { value: 500, configurable: true },
})

vi.mock('@/components/shared/CodeMirrorEditor', () => ({
  default: (props: {
    viewRef?: { current: unknown }
    scrollRef?: { current: unknown }
  }) => {
    // 渲染期挂伪 view:非空文档即视为内容就绪(定位 effect 的就绪判据)。
    if (props.viewRef) {
      props.viewRef.current = {
        state: { doc: { length: 500, lines: 50 } },
        scrollDOM: stubScroller,
      }
    }
    if (props.scrollRef) props.scrollRef.current = stubScroller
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

/** 滚动容器查询:预览侧滚动 div 是 preview pane section 的直接子元素。 */
function previewScrollerOf(container: HTMLElement): HTMLElement {
  return container.querySelector('.markdown-split-editor__pane--preview')!.firstElementChild as HTMLElement
}

function fireScroll(el: HTMLElement): void {
  el.dispatchEvent(new window.Event('scroll'))
}

/** 冲刷挂起的 rAF(setTimeout 兜底实现)采样/定位回调。 */
const flushFrames = async (): Promise<void> => {
  await React.act(async () => {
    await new Promise((resolve) => setTimeout(resolve, 60))
  })
}

async function mount(options: {
  viewMode: 'editor' | 'preview'
  initialEditorLine?: number | null
  strict?: boolean
}): Promise<{ container: HTMLElement; rerender: (viewMode: 'editor' | 'preview') => Promise<void> }> {
  const { viewMode, initialEditorLine = null, strict = true } = options
  const container = document.createElement('div')
  document.body.appendChild(container)
  const root = createRoot(container)
  roots.push({ container, root })
  const element = (mode: 'editor' | 'preview') => (
    <AppUiProvider>
      <MarkdownSplitEditor
        value={MD}
        onChange={() => {}}
        viewMode={mode}
        layout="horizontal"
        wrapLines
        onViewModeChange={() => {}}
        initialEditorLine={initialEditorLine}
      />
    </AppUiProvider>
  )
  await React.act(async () => {
    root.render(strict ? <React.StrictMode>{element(viewMode)}</React.StrictMode> : element(viewMode))
  })
  const rerender = async (mode: 'editor' | 'preview') => {
    await React.act(async () => {
      root.render(strict ? <React.StrictMode>{element(mode)}</React.StrictMode> : element(mode))
    })
  }
  return { container, rerender }
}

afterEach(async () => {
  mockPreviewTopLine = null
  mockEditorTopLine = null
  vi.clearAllMocks()
  while (roots.length) {
    const { container, root } = roots.pop()!
    await React.act(async () => {
      root.unmount()
    })
    container.remove()
  }
})

describe('单栏互切按行号迁移(readwrite 标签页内部 viewMode 切换回归)', () => {
  it('预览滚动后切编辑:按预览顶行号定位编辑器(此前跳回第一行)', async () => {
    const { container, rerender } = await mount({ viewMode: 'preview' })
    mockPreviewTopLine = 42
    await React.act(async () => {
      fireScroll(previewScrollerOf(container))
    })
    await flushFrames()
    await rerender('editor')
    expect(scrollEditorToLine).toHaveBeenCalled()
    expect(vi.mocked(scrollEditorToLine).mock.calls[0]?.[1]).toBe(42)
  })

  it('编辑器滚动后切预览:按编辑器顶行号定位预览(双向一致)', async () => {
    const { container, rerender } = await mount({ viewMode: 'editor' })
    mockEditorTopLine = 37
    await React.act(async () => {
      fireScroll(stubScroller)
    })
    await flushFrames()
    await rerender('preview')
    expect(scrollPreviewToLine).toHaveBeenCalled()
    expect(vi.mocked(scrollPreviewToLine).mock.calls[0]?.[1]).toBe(37)
  })

  it('预览从未滚动(无采样值)时切编辑:退回 scrollTop 恢复,不误定位', async () => {
    const { rerender } = await mount({ viewMode: 'preview' })
    await rerender('editor')
    expect(scrollEditorToLine).not.toHaveBeenCalled()
  })
})

describe('初始行号定位(跨组件重建迁移 + StrictMode double-mount 防御)', () => {
  it('StrictMode 包裹、编辑器视图挂载:initialEditorLine 定位仍被执行', async () => {
    await mount({ viewMode: 'editor', initialEditorLine: 50 })
    await flushFrames()
    expect(scrollEditorToLine).toHaveBeenCalled()
    expect(vi.mocked(scrollEditorToLine).mock.calls[0]?.[1]).toBe(50)
  })

  it('非 StrictMode 下定位执行一次(正常路径不回归)', async () => {
    await mount({ viewMode: 'editor', initialEditorLine: 50, strict: false })
    await flushFrames()
    expect(scrollEditorToLine).toHaveBeenCalledTimes(1)
    expect(vi.mocked(scrollEditorToLine).mock.calls[0]?.[1]).toBe(50)
  })

  it('StrictMode 包裹、挂载即预览视图:pendingInitialPreviewLine 定位仍被执行', async () => {
    await mount({ viewMode: 'preview', initialEditorLine: 30 })
    await flushFrames()
    expect(scrollPreviewToLine).toHaveBeenCalled()
    expect(vi.mocked(scrollPreviewToLine).mock.calls[0]?.[1]).toBe(30)
  })

  it('无 initialEditorLine 时不触发任何定位', async () => {
    await mount({ viewMode: 'editor' })
    await flushFrames()
    expect(scrollEditorToLine).not.toHaveBeenCalled()
    expect(scrollPreviewToLine).not.toHaveBeenCalled()
  })
})
