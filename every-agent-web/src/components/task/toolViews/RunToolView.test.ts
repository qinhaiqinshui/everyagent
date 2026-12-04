// @vitest-environment jsdom
/**
 * run_tool 桥接工具视图(RunToolView)的渲染单测。
 *
 * 覆盖(防御式解析 + 折叠/展开两态展示形态):
 * - arguments.tool 为非空串 → 折叠行/展开头显示真实工具名,两态都有「经 run_tool 桥接」
 *   徽标(日常只看折叠行,桥接标识必须在折叠态可见),实参取嵌套 arguments 对象展平;
 * - arguments.tool 缺失/非串/空串、arguments=null → 回退显示 run_tool 原名,无徽标;
 * - 平铺形态(模型把实参写在下发顶层)→ 除 tool 外的顶层键作实参展示;
 * - 运行中(status 缺失)→ 展开态「（等待结果…）」;error → 「错误输出」标题;
 * - 多调用批:details 逐条渲染,每条各带徽标。
 *
 * 展开态内容(徽标/参数块/结果块)在 EntryShell 折叠态不渲染,须点击摘要行展开后断言
 * (jsdom + react-dom/client 真实事件序列,与 tableHandleInteraction.test.tsx 同口径);
 * 注意本文件用 `.ts` 而非 `.tsx`:registry 以 `import.meta.glob('./*.tsx')` 热装载
 * 同目录模块,`.tsx` 测试文件会被生产包误收录(`.ts` 天然排除)。
 */
import { describe, it, expect, beforeAll } from 'vitest'
import React from 'react'
import { renderToString } from 'react-dom/server'
import { createRoot, type Root } from 'react-dom/client'
import RunToolView from './RunToolView'
import type { AggregatedToolDetail } from './types'

beforeAll(() => {
  (globalThis as { IS_REACT_ACT_ENVIRONMENT?: boolean }).IS_REACT_ACT_ENVIRONMENT = true
})

function makeDetail(overrides: Partial<AggregatedToolDetail>): AggregatedToolDetail {
  return {
    type: 'tool_call',
    toolName: 'run_tool',
    toolCallId: 'call-1',
    status: 'success',
    arguments: null,
    result: null,
    ...overrides,
  }
}

/** 渲染为折叠态 HTML(renderToString,只含行骨架:name/内联预览,不含展开内容)。 */
function renderCollapsed(details: AggregatedToolDetail[]): string {
  return renderToString(React.createElement(RunToolView, { details }))
}

/** 渲染并点击摘要行展开 EntryShell,返回展开态容器 HTML(含徽标/参数块/结果块)。 */
async function renderExpanded(details: AggregatedToolDetail[]): Promise<string> {
  const container = document.createElement('div')
  document.body.appendChild(container)
  const root: Root = createRoot(container)
  await React.act(async () => {
    root.render(React.createElement(RunToolView, { details }))
  })
  const summaries = container.querySelectorAll('.nagent-entry__summary')
  if (summaries.length === 0) throw new Error('EntryShell 摘要行未渲染')
  await React.act(async () => {
    // 逐条展开(多调用批每条一个 EntryShell,全部展开才能断言各自展开态内容)。
    summaries.forEach((summary) => {
      summary.dispatchEvent(new window.MouseEvent('click', { bubbles: true, cancelable: true }))
    })
  })
  const html = container.innerHTML
  await React.act(async () => {
    root.unmount()
  })
  container.remove()
  return html
}

describe('RunToolView(桥接工具视图)', () => {
  it('桥接形态:折叠行/展开头显示真实工具名,两态都有「经 run_tool 桥接」徽标 + 嵌套实参展平', async () => {
    const detail = makeDetail({
      arguments: { tool: 'read_file', arguments: { path: '/tmp/a.txt', line_start: 1 } },
      result: 'file body',
    })
    const collapsed = renderCollapsed([detail])
    expect(collapsed).toContain('>read_file<')
    // 折叠行即带徽标(日常视图;此前只在展开态渲染 → 用户实际"看不到角标")。
    expect(collapsed).toContain('经 run_tool 桥接')
    expect(collapsed).toContain('ui-badge--info') // 可见药丸,非低对比度 neutral

    const expanded = await renderExpanded([detail])
    expect(expanded).toContain('经 run_tool 桥接')
    expect(expanded).toContain('path: /tmp/a.txt')
    expect(expanded).toContain('line_start: 1')
    expect(expanded).toContain('file body')
  })

  it('回退形态:arguments=null → 显示 run_tool 原名,无徽标、无参数块', async () => {
    const detail = makeDetail({ arguments: null, result: 'ok' })
    expect(renderCollapsed([detail])).toContain('>run_tool<')

    const expanded = await renderExpanded([detail])
    expect(expanded).not.toContain('经 run_tool 桥接')
    expect(expanded).not.toContain('参数')
    expect(expanded).toContain('ok')
  })

  it('arguments.tool 非串/空串 → 同样回退 run_tool 原名,无徽标', () => {
    for (const badTool of [42, '', null]) {
      const html = renderCollapsed([makeDetail({ arguments: { tool: badTool as unknown, size: 3 } })])
      expect(html).toContain('>run_tool<')
      expect(html).not.toContain('经 run_tool 桥接')
    }
  })

  it('平铺形态:arguments 无嵌套 arguments → 除 tool 外的顶层键作实参展示', async () => {
    const detail = makeDetail({ arguments: { tool: 'grep', pattern: 'foo', path: '/x' } })
    const collapsed = renderCollapsed([detail])
    expect(collapsed).toContain('>grep<')
    expect(collapsed).toContain('pattern: foo') // 内联预览取实参展平

    const expanded = await renderExpanded([detail])
    expect(expanded).toContain('pattern: foo')
    expect(expanded).toContain('path: /x')
    expect(expanded).toContain('经 run_tool 桥接') // 真实工具名有效 → 有徽标
    expect(expanded).not.toContain('tool: grep') // tool 键本身不作参数展示
  })

  it('运行中态(status 缺失)→ 展开「（等待结果…）」;error → 「错误输出」标题', async () => {
    const running = await renderExpanded([
      makeDetail({ status: undefined, arguments: { tool: 'wait_tool', arguments: {} } }),
    ])
    expect(running).toContain('（等待结果…）')

    const errored = await renderExpanded([makeDetail({ status: 'error', result: 'boom' })])
    expect(errored).toContain('错误输出')
    expect(errored).toContain('boom')
    expect(errored).not.toContain('（等待结果…）')
  })

  it('多调用批:details 逐条渲染,各带徽标', async () => {
    const html = await renderExpanded([
      makeDetail({ toolCallId: 'call-a', arguments: { tool: 'ta' } }),
      makeDetail({ toolCallId: 'call-b', arguments: { tool: 'tb' } }),
    ])
    expect(html).toContain('>ta<')
    expect(html).toContain('>tb<')
    // 展开态 HTML 含整棵 EntryShell:每条折叠行 1 个 + 展开头 1 个 = 2 条 × 2。
    expect((html.match(/经 run_tool 桥接/g) ?? []).length).toBe(4)
  })
})
