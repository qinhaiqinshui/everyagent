// @vitest-environment jsdom
/**
 * 工具栏「自适应列宽」交互测试。
 *
 * jsdom 原生零布局(矩形全零、无布局宽):初始列宽走 ch 兜底、「自适应列宽」
 * 走启发式路径——恰好让「点击前后 colgroup 从 ch 声明变为 px 覆盖」可观测
 * (真实浏览器的实测口径由 computeFitContentColumnWidths 纯函数单测覆盖)。
 * - 点击后整表列宽写入内容理想宽 px,行高不动(单元格内容层零变更);
 * - 重复点击幂等(按当前内容重算);
 * - 自适应后单列把手双击仍可重置该列回自动分配,其余列保持自适应宽。
 */
import { describe, it, expect, afterEach, beforeAll } from 'vitest'
import React from 'react'
import { createRoot, type Root } from 'react-dom/client'
import Markdown from 'react-markdown'
import remarkGfm from 'remark-gfm'
import { buildMarkdownComponents } from './sharedMarkdownRenderer'

const md = [
  '| 列一 | 列二 |',
  '| --- | --- |',
  '| alpha | beta |',
  '| gamma | delta |',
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
  // jsdom 无指针捕获 API(拖动路径调用):桩成空实现(把手几何零矩形,
  // 拖动原点回落 MIN_COL_PX=120,move +30 → 150,可预期)。
  Element.prototype.setPointerCapture = () => {}
  Element.prototype.releasePointerCapture = () => {}
  Element.prototype.hasPointerCapture = () => false
})

/** 派发原生鼠标口径事件(React 合成事件与全局 capture 监听均按类型分发)。 */
function fire(el: Element, type: string, init: MouseEventInit = {}): void {
  el.dispatchEvent(new window.MouseEvent(type, { bubbles: true, cancelable: true, button: 0, ...init }))
}

/** 单击表头唤出工具栏。 */
async function clickHeader(container: HTMLElement): Promise<void> {
  const th = container.querySelector('th')!
  await React.act(async () => {
    fire(th, 'pointerdown')
    fire(th, 'click')
  })
}

/** 单击工具栏按钮(按按钮文本定位)。 */
async function clickToolbarButton(label: string): Promise<void> {
  const button = Array.from(document.querySelectorAll<HTMLButtonElement>('.md-table-toolbar button'))
    .find((el) => el.textContent?.includes(label))
  expect(button, `工具栏按钮「${label}」应存在`).toBeTruthy()
  await React.act(async () => {
    fire(button!, 'pointerdown')
    fire(button!, 'click')
  })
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

const colStyles = (container: HTMLElement): string[] =>
  Array.from(container.querySelectorAll('col')).map((col) => (col.getAttribute('style') ?? '').replace(/\s+/g, '').replace(/;$/, ''))

describe('工具栏「自适应列宽」', () => {
  it('点击后整表列宽变为内容理想宽 px(ch 兜底 → px 覆盖),行高不动', async () => {
    const container = await renderTable()
    await clickHeader(container)
    // 点击前:容器宽未测得(jsdom 零布局),colgroup 走 ch 兜底声明。
    expect(colStyles(container)[0]).toContain('min(')
    const tdHtmlBefore = container.querySelector('td')!.innerHTML
    await clickToolbarButton('自适应列宽')
    // 点击后:启发式理想宽('alpha' 5ch+3=8ch × 7px=56 → 64px 下限)整表覆盖。
    expect(colStyles(container)).toEqual(['width:64px', 'width:64px'])
    // 行高不动:单元格内容层零变更(未引入 line-clamp 包裹)。
    expect(container.querySelector('td')!.innerHTML).toBe(tdHtmlBefore)
  })

  it('重复点击幂等(按当前内容重算,列宽稳定)', async () => {
    const container = await renderTable()
    await clickHeader(container)
    await clickToolbarButton('自适应列宽')
    const after = colStyles(container)
    await clickToolbarButton('自适应列宽')
    expect(colStyles(container)).toEqual(after)
  })

  it('自适应后单列把手双击仍重置该列回自动分配(其余列保持自适应宽)', async () => {
    const container = await renderTable()
    await clickHeader(container)
    await clickToolbarButton('调整表格')
    await clickToolbarButton('自适应列宽')
    expect(colStyles(container)).toEqual(['width:64px', 'width:64px'])
    const handle = document.querySelector('[aria-label="调整列宽"]')!
    await React.act(async () => {
      fire(handle, 'pointerdown', { clientX: 100, clientY: 9 })
      fire(handle, 'pointermove', { clientX: 130, clientY: 9 })
      fire(handle, 'pointerup', { clientX: 130, clientY: 9 })
    })
    expect(colStyles(container)[0]).toContain('150px')
    await React.act(async () => {
      fire(handle, 'dblclick')
    })
    // 列0 重置回自动分配(ch 兜底),列1 保持自适应 64px。
    expect(colStyles(container)[0]).toContain('min(')
    expect(colStyles(container)[1]).toBe('width:64px')
  })
})
