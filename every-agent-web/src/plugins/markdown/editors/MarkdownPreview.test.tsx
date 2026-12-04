// @vitest-environment jsdom
/**
 * MarkdownPreview 表格单元格保存回归测试(内容更新不得重挂整棵预览树):
 *
 * 历史缺陷:sourceText / onTableCellEdit / onLinkClick 都在 components 的 useMemo
 * 依赖里,单元格保存触发内容更新 → 组件映射整体重建 → react-markdown 树的元素
 * 类型全部更换 → 整棵 markdown 树卸载重挂 → 内嵌图片回到加载态、内容高度塌陷,
 * 滚动容器 scrollTop 被浏览器钳回顶部(「保存后页面闪一下并回到顶部」)。
 *
 * 修复后源文本/编辑回调/链接导航经 context 注入,components 引用与内容解耦:
 * - 保存后表格 td 是同一 DOM 节点(原位协调,滚动位置与图片加载状态天然保持);
 * - 保存后标题锚点 id 正确解析(heading 映射经 ref 注入,不随组件映射重建失效);
 * - 无 onContentChange 时单元格只读,双击不弹窗。
 */
import { describe, it, expect, afterEach, beforeAll, vi } from 'vitest'
import React from 'react'
import { createRoot, type Root } from 'react-dom/client'

vi.mock('@/utils/appAntdBridge', () => ({ antdMessage: vi.fn() }))

import { AppUiProvider } from '@/components/app/AppUiContext'
import MarkdownPreview from './MarkdownPreview'

const MD = [
  '# 标题甲',
  '',
  '引导段落。',
  '',
  '| 列一 | 列二 |',
  '| --- | --- |',
  '| alpha | beta |',
].join('\n')

beforeAll(() => {
  (globalThis as { IS_REACT_ACT_ENVIRONMENT?: boolean }).IS_REACT_ACT_ENVIRONMENT = true
  if (typeof globalThis.requestAnimationFrame !== 'function') {
    globalThis.requestAnimationFrame = (callback: FrameRequestCallback): number =>
      window.setTimeout(() => callback(performance.now()), 0) as unknown as number
  }
})

function fire(el: Element, type: string): void {
  el.dispatchEvent(new window.MouseEvent(type, { bubbles: true, cancelable: true, button: 0 }))
}

/** 绕过 React 值追踪设值并派发 input(触发 onChange)。 */
function setNativeValue(el: HTMLTextAreaElement, value: string): void {
  const setter = Object.getOwnPropertyDescriptor(HTMLTextAreaElement.prototype, 'value')!.set!
  setter.call(el, value)
  el.dispatchEvent(new window.Event('input', { bubbles: true }))
}

/** 等 rAF 回调(beginEdit 的聚焦/光标逻辑在 rAF 回调里)执行完。 */
const nextFrame = (): Promise<void> => new Promise((resolve) => { setTimeout(resolve, 30) })

/** content/onContentChange 以 state 闭环(与 MarkdownSplitEditor 的 value/onChange 同构)。 */
function Host({ initial }: { initial: string }) {
  const [content, setContent] = React.useState(initial)
  return <MarkdownPreview content={content} onContentChange={setContent} />
}

const roots: { container: HTMLElement; root: Root }[] = []

async function renderHost(initial: string = MD): Promise<HTMLElement> {
  const container = document.createElement('div')
  document.body.appendChild(container)
  const root = createRoot(container)
  roots.push({ container, root })
  await React.act(async () => {
    root.render(
      <AppUiProvider>
        <Host initial={initial} />
      </AppUiProvider>,
    )
  })
  return container
}

afterEach(async () => {
  while (roots.length) {
    const { container, root } = roots.pop()!
    await React.act(async () => {
      root.unmount()
    })
    container.remove()
  }
})

/** 双击首个 td → 改写草稿 → 点弹窗「保存」(完整复现用户操作链)。 */
async function saveFirstCell(container: HTMLElement, next: string): Promise<void> {
  const td = container.querySelector('td')!
  await React.act(async () => {
    fire(td, 'dblclick')
  })
  await nextFrame()
  const textarea = Array.from(document.querySelectorAll('textarea'))[0]!
  expect(textarea).toBeDefined()
  await React.act(async () => {
    setNativeValue(textarea, next)
  })
  const saveButton = Array.from(document.querySelectorAll('button'))
    .find((button) => button.textContent === '保存')!
  await React.act(async () => {
    saveButton.dispatchEvent(new window.MouseEvent('click', { bubbles: true, cancelable: true }))
  })
}

describe('MarkdownPreview 单元格保存不重挂预览树', () => {
  it('保存后表格 DOM 节点原位复用(同一 td 引用),新内容已渲染', async () => {
    const container = await renderHost()
    const td = container.querySelector('td')!
    expect(td.textContent).toBe('alpha')

    await saveFirstCell(container, 'ALPHA')

    // 原位协调:td 是同一 DOM 节点(旧实现整树 remount,这里会拿到新节点)。
    const tdAfter = container.querySelector('td')!
    expect(tdAfter).toBe(td)
    expect(tdAfter.textContent).toBe('ALPHA')
  })

  it('保存后标题锚点 id 保持正确解析(heading 映射随内容更新)', async () => {
    const container = await renderHost()
    const h1 = container.querySelector('h1')!
    const idBefore = h1.id
    expect(idBefore).not.toBe('')

    await saveFirstCell(container, 'ALPHA')

    expect(container.querySelector('h1')!.id).toBe(idBefore)
  })

  it('无 onContentChange 时单元格只读(双击不弹窗)', async () => {
    const container = document.createElement('div')
    document.body.appendChild(container)
    const root = createRoot(container)
    roots.push({ container, root })
    await React.act(async () => {
      root.render(
        <AppUiProvider>
          <MarkdownPreview content={MD} />
        </AppUiProvider>,
      )
    })
    const td = container.querySelector('td')!
    await React.act(async () => {
      fire(td, 'dblclick')
    })
    await nextFrame()
    expect(document.querySelectorAll('textarea').length).toBe(0)
  })
})
