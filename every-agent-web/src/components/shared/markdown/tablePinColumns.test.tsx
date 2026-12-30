// @vitest-environment jsdom
/**
 * 表格固定列(冻结列)交互测试:
 * - 工具栏「固定列」按钮:普通 → 选择模式 → 应用 → 已固定 → 取消,三态流转;
 * - 选择模式下点击列头选中/取消(可多选、可跨列/不相邻),Shift+点击 连续范围选择;
 * - 应用后:选中列重排到最左(thead/tbody/colgroup 三处同步重排),
 *   固定列 th/td 注入 position:sticky(横向滚动保持可见),末个固定列带分界阴影;
 * - 已固定态再次点击按钮清除固定,恢复原列序;
 * - 选择模式:表格内点击(单元格)不退出;表外点击退出并丢弃草稿;
 *   空草稿确认 = 放弃固定操作。
 */
import { describe, it, expect, afterEach, beforeAll } from 'vitest'
import React from 'react'
import { createRoot, type Root } from 'react-dom/client'
import Markdown from 'react-markdown'
import remarkGfm from 'remark-gfm'
import { buildMarkdownComponents } from './sharedMarkdownRenderer'

const md = [
  '| 名称 | 详细说明 | 金额 |',
  '| --- | --- | --- |',
  '| alpha | beta 内容描述 | 1 |',
  '| one | two | 2 |',
].join('\n')

beforeAll(() => {
  (globalThis as { IS_REACT_ACT_ENVIRONMENT?: boolean }).IS_REACT_ACT_ENVIRONMENT = true
  // jsdom 无 ResizeObserver(几何测量钩子依赖):桩掉,首次测量走 effect 内同步 measure()。
  if (typeof (globalThis as { ResizeObserver?: unknown }).ResizeObserver === 'undefined') {
    ;(globalThis as { ResizeObserver?: unknown }).ResizeObserver = class {
      observe() {}
      unobserve() {}
      disconnect() {}
    }
  }
  // jsdom 无指针捕获 API 且无布局(矩形全零):桩成统一矩形。
  Element.prototype.setPointerCapture = () => {}
  Element.prototype.releasePointerCapture = () => {}
  Element.prototype.hasPointerCapture = () => false
  Element.prototype.getBoundingClientRect = function () {
    return { top: 0, left: 0, right: 100, bottom: 30, width: 100, height: 30, x: 0, y: 0, toJSON: () => ({}) } as DOMRect
  }
})

/** 派发原生鼠标口径事件(React 合成事件与全局 capture 监听均按类型分发)。 */
function fire(el: Element, type: string, init: MouseEventInit = {}): void {
  el.dispatchEvent(new window.MouseEvent(type, { bubbles: true, cancelable: true, button: 0, ...init }))
}

/** 单击列头(pointerdown → click 完整序列;shift 用于范围选择)。 */
async function clickHeader(container: HTMLElement, index = 0, shift = false): Promise<void> {
  const th = container.querySelectorAll('th')[index]!
  await React.act(async () => {
    fire(th, 'pointerdown')
    fire(th, 'click', { shiftKey: shift })
  })
}

/** 单击数据单元格(td)。 */
async function clickCell(container: HTMLElement): Promise<void> {
  const td = container.querySelector('td')!
  await React.act(async () => {
    fire(td, 'pointerdown')
    fire(td, 'click')
  })
}

/** 「固定列」按钮(三态文案:固定列 / 完成·固定 n 列 / 已固定 n 列)。
 *  统一按「固定」匹配——其余工具栏按钮(复制内容/调整表格/自适应列宽)均不含该词。 */
const pinButton = (): HTMLButtonElement | undefined =>
  Array.from(document.querySelectorAll<HTMLButtonElement>('.md-table-toolbar button'))
    .find((el) => (el.textContent ?? '').includes('固定'))

async function clickPinButton(): Promise<void> {
  const button = pinButton()
  expect(button, '「固定列」按钮应存在').toBeTruthy()
  await React.act(async () => {
    fire(button!, 'pointerdown')
    fire(button!, 'click')
  })
}

/** 唤出工具栏并进入列选择模式。 */
async function enterSelectMode(container: HTMLElement): Promise<void> {
  await clickHeader(container)
  await clickPinButton()
}

const roots: { container: HTMLElement; root: Root }[] = []

afterEach(async () => {
  while (roots.length) {
    const { container, root } = roots.pop()!
    await React.act(async () => {
      root.unmount()
    })
    container.remove()
  }
})

async function renderTable(): Promise<HTMLElement> {
  const container = document.createElement('div')
  document.body.appendChild(container)
  const root = createRoot(container)
  roots.push({ container, root })
  await React.act(async () => {
    root.render(
      <Markdown remarkPlugins={[remarkGfm]} components={buildMarkdownComponents({ variant: 'preview' })}>
        {md}
      </Markdown>,
    )
  })
  return container
}

const headerTexts = (container: HTMLElement): string[] =>
  Array.from(container.querySelectorAll('thead th')).map((th) => th.textContent ?? '')
const firstRowTexts = (container: HTMLElement): string[] =>
  Array.from(container.querySelectorAll('tbody tr:first-child td')).map((td) => td.textContent ?? '')
const colStyles = (container: HTMLElement): (string | null)[] =>
  Array.from(container.querySelectorAll('col')).map((col) => col.getAttribute('style'))

describe('表格固定列(冻结列)', () => {
  it('工具栏提供「固定列」按钮;点击进入选择模式(按钮变「完成固定」,提示可见)', async () => {
    const container = await renderTable()
    await clickHeader(container)
    expect(pinButton()?.textContent).toContain('固定列')
    await clickPinButton()
    expect(pinButton()?.textContent).toContain('完成固定')
    const hint = document.querySelector('.md-table-toolbar-hint') as HTMLElement | null
    expect(hint?.style.visibility).toBe('visible')
    // 选择模式下点击列头是选中列,不再是工具栏切换。
    await clickHeader(container, 0)
    expect(pinButton()?.textContent).toContain('固定 1 列')
    // 工具栏在选择模式保持显示(按钮可再次点击确认)。
    const toolbar = document.querySelector('.md-table-toolbar') as HTMLElement
    expect(toolbar.style.visibility).toBe('visible')
  })

  it('确认后选中列重排到最左:thead/tbody/colgroup 同步重排,固定列 th/td sticky + 分界阴影', async () => {
    const container = await renderTable()
    await clickHeader(container)
    await clickPinButton()
    await clickHeader(container, 1) // 选中第 2 列「详细说明」
    expect(pinButton()?.textContent).toContain('固定 1 列')
    const before = colStyles(container)
    expect(headerTexts(container)).toEqual(['名称', '详细说明', '金额'])
    await clickPinButton() // 应用
    expect(headerTexts(container)).toEqual(['详细说明', '名称', '金额'])
    expect(firstRowTexts(container)).toEqual(['beta 内容描述', 'alpha', '1'])
    // colgroup:第 2 列宽度挪到第 1 位
    expect(colStyles(container)[0]).toBe(before[1])
    // 固定列 th sticky(zIndex 高于 td),末个固定列(唯一)带分界阴影
    const ths = container.querySelectorAll('thead th')
    expect((ths[0] as HTMLElement).style.position).toBe('sticky')
    expect((ths[0] as HTMLElement).style.zIndex).toBe('2')
    expect((ths[0] as HTMLElement).style.boxShadow).not.toBe('')
    expect((ths[1] as HTMLElement).style.position).not.toBe('sticky')
    // 固定列 td sticky(不透明底),同样带分界阴影
    const tds = container.querySelectorAll('tbody tr:first-child td')
    expect((tds[0] as HTMLElement).style.position).toBe('sticky')
    expect((tds[0] as HTMLElement).style.zIndex).toBe('1')
    expect((tds[0] as HTMLElement).style.boxShadow).not.toBe('')
    expect((tds[1] as HTMLElement).style.position).not.toBe('sticky')
    // 按钮进入已固定态
    expect(pinButton()?.textContent).toContain('已固定 1 列')
  })

  it('已固定态再次点击按钮清除固定:恢复原列序、移除 sticky', async () => {
    const container = await renderTable()
    await enterSelectMode(container)
    await clickHeader(container, 1)
    await clickPinButton() // 应用
    expect(headerTexts(container)).toEqual(['详细说明', '名称', '金额'])
    await clickPinButton() // 取消固定
    expect(headerTexts(container)).toEqual(['名称', '详细说明', '金额'])
    expect(firstRowTexts(container)).toEqual(['alpha', 'beta 内容描述', '1'])
    const ths = container.querySelectorAll('thead th')
    expect((ths[0] as HTMLElement).style.position).not.toBe('sticky')
    expect(pinButton()?.textContent).toContain('固定列')
  })

  it('Shift+点击范围选择连续多列;跨列(不相邻)点选互不干扰', async () => {
    const container = await renderTable()
    await enterSelectMode(container)
    await clickHeader(container, 0)
    await clickHeader(container, 2, true) // Shift:第 1 → 3 列范围全选
    expect(pinButton()?.textContent).toContain('固定 3 列')
    await clickPinButton() // 应用:全选 = 原序(identity),但全部 sticky
    expect(headerTexts(container)).toEqual(['名称', '详细说明', '金额'])
    const ths = container.querySelectorAll('thead th')
    expect((ths[0] as HTMLElement).style.position).toBe('sticky')
    expect((ths[2] as HTMLElement).style.position).toBe('sticky')
    await clickPinButton() // 取消固定,恢复原序
    expect(headerTexts(container)).toEqual(['名称', '详细说明', '金额'])
    expect((container.querySelector('thead th') as HTMLElement).style.position).not.toBe('sticky')
    // 不相邻多选:第 1、3 列(跨列)→ 应用后中间列被挤到固定区之后
    await clickPinButton() // 重新进入选择
    await clickHeader(container, 0)
    await clickHeader(container, 2)
    expect(pinButton()?.textContent).toContain('固定 2 列')
    await clickPinButton()
    expect(headerTexts(container)).toEqual(['名称', '金额', '详细说明'])
    expect(firstRowTexts(container)).toEqual(['alpha', '1', 'beta 内容描述'])
  })

  it('选择模式:表格内点击(单元格)不退出;表外点击退出并丢弃草稿', async () => {
    const container = await renderTable()
    await enterSelectMode(container)
    await clickHeader(container, 1)
    expect(pinButton()?.textContent).toContain('固定 1 列')
    await clickCell(container)
    // 单元格点击不打断选择(草稿保留)。
    expect(pinButton()?.textContent).toContain('固定 1 列')
    await React.act(async () => {
      fire(document.body, 'pointerdown')
    })
    // 表外点击 = 放弃选择,回到未固定态。
    expect(pinButton()?.textContent).toContain('固定列')
    expect(pinButton()?.textContent).not.toContain('完成固定')
    const hint = document.querySelector('.md-table-toolbar-hint') as HTMLElement | null
    expect(hint?.style.visibility).toBe('hidden')
  })

  it('空草稿确认 = 放弃固定操作(不改变列序,退出选择模式)', async () => {
    const container = await renderTable()
    await enterSelectMode(container)
    await clickHeader(container, 1)
    await clickHeader(container, 1) // 再点取消,草稿清空
    expect(pinButton()?.textContent).toContain('完成固定')
    await clickPinButton()
    expect(headerTexts(container)).toEqual(['名称', '详细说明', '金额'])
    expect(pinButton()?.textContent).toContain('固定列')
  })
})
