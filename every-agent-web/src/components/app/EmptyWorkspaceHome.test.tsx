// @vitest-environment jsdom
import { afterEach, beforeEach, beforeAll, describe, expect, it, vi } from 'vitest'

/**
 * 首页「最近编辑文件」区域(RecentFilesSection)交互级测试:
 * - 渲染条件:workspaceRegistry 未就绪/无可用工作区 → 区域不渲染;
 * - 拉取成功 → 文件名/相对路径/相对时间,title 完整路径;
 * - 空列表 → 友好空态;失败 → 文案 + 重试按钮(点击重新拉取);
 * - 点击行 → openGlobalFileTab 以业务绝对形态路径打开(与文件树同口径);
 * - fs.changed → 按工作区过滤后 800ms 防抖刷新;卸载后不再刷新。
 *
 * mock 面收敛:gateway/registry/shell 照 query/taskQueryService.test.ts 的
 * vi.hoisted + vi.mock 方式;QuickStart/BrandMark 静态 stub 掉 import 链;
 * eventBus 用真实单例(emit 驱动防抖用例)。
 */
import React from 'react'
import { createRoot, type Root } from 'react-dom/client'
import { domainEventBus, DOMAIN_EVENTS } from '@/events/eventBus'

// act() 环境声明(与 cellDialogInteraction.test.tsx 先例一致):React 18 要求显式
// 标记测试环境,否则 act 内的 setState 会打 warning。
beforeAll(() => {
  (globalThis as { IS_REACT_ACT_ENVIRONMENT?: boolean }).IS_REACT_ACT_ENVIRONMENT = true
})

const mocks = vi.hoisted(() => ({
  recentFiles: vi.fn(),
  openGlobalFileTab: vi.fn(() => 'file:/a.ts' as const),
  /** workspaceRegistry.current 的测试快照(用例内拨动)。 */
  registryCurrent: null as {
    defaultRoot: string
    workspaces: Array<{ root: string; addedAt: number; workerId: string; lastActivityAt?: number; missing?: boolean }>
  } | null,
}))

/** subscribe 语义照真实实现:注册时若 current 已就绪立即回调一次。 */
const registryListeners = new Set<(registry: NonNullable<typeof mocks.registryCurrent>) => void>()

vi.mock('@/platform/fs/workspaceGateway', () => ({
  workspaceGateway: { recentFiles: mocks.recentFiles },
}))
vi.mock('@/hub/workspaceRegistry', () => ({
  workspaceRegistry: {
    get current() {
      return mocks.registryCurrent
    },
    subscribe: (fn: (registry: NonNullable<typeof mocks.registryCurrent>) => void) => {
      registryListeners.add(fn)
      if (mocks.registryCurrent) fn(mocks.registryCurrent)
      return () => {
        registryListeners.delete(fn)
      }
    },
  },
  mostRecentWorkspaceRoot: (entries: Array<{ root: string; addedAt: number; lastActivityAt?: number; missing?: boolean }>) => {
    const usable = entries.filter((entry) => !entry.missing)
    if (usable.length === 0) return null
    return [...usable].sort(
      (a, b) => (b.lastActivityAt ?? b.addedAt) - (a.lastActivityAt ?? a.addedAt),
    )[0].root
  },
}))
vi.mock('@/components/app/WorkspaceShellContext', () => ({
  useWorkspaceShell: () => ({ openGlobalFileTab: mocks.openGlobalFileTab }),
}))
vi.mock('@/components/app/EmptyWorkspaceQuickStart', () => ({ default: () => null }))
vi.mock('@/components/shared/BrandLoadingBlock', () => ({ BrandMark: () => null }))

import { RecentFilesSection } from './EmptyWorkspaceHome'

const ROOT = 'C:/work/ws'

const WORKSPACE_REGISTRY = {
  defaultRoot: ROOT,
  workspaces: [{ root: ROOT, addedAt: 1, workerId: 'w1', lastActivityAt: 2 }],
}

const FILE_ENTRY = {
  path: 'docs/a.md',
  name: 'a.md',
  dir: false,
  size: 10,
  modifiedTs: Date.now() - 3 * 60_000,
  createdTs: Date.now() - 60_000,
}

/** 等 Promise 链与 queueMicrotask(eventBus 派发)跑完;fake timers 下用 async 推进宏任务。 */
const flush = async () => {
  await vi.advanceTimersByTimeAsync(0)
}

const roots: { container: HTMLElement; root: Root }[] = []

beforeEach(() => {
  vi.useFakeTimers()
  mocks.recentFiles.mockReset()
  mocks.openGlobalFileTab.mockClear()
  mocks.registryCurrent = null
  registryListeners.clear()
})

afterEach(async () => {
  vi.useRealTimers()
  while (roots.length) {
    const { container, root } = roots.pop()!
    await React.act(async () => {
      root.unmount()
    })
    container.remove()
  }
})

async function renderSection(): Promise<HTMLElement> {
  const container = document.createElement('div')
  document.body.appendChild(container)
  const root = createRoot(container)
  roots.push({ container, root })
  await React.act(async () => {
    root.render(React.createElement(RecentFilesSection))
  })
  return container
}

/** 推送注册表快照(模拟 workspaces.list 校准/变更广播)。 */
function pushRegistry(registry: typeof mocks.registryCurrent): void {
  mocks.registryCurrent = registry
  for (const listener of registryListeners) {
    React.act(() => {
      listener(registry!)
    })
  }
}

describe('RecentFilesSection 渲染条件', () => {
  it('workspaceRegistry 未就绪时区域不渲染', async () => {
    mocks.registryCurrent = null
    const container = await renderSection()
    await React.act(async () => {
      await flush()
    })
    expect(container.textContent).not.toContain('最近编辑文件')
    expect(mocks.recentFiles).not.toHaveBeenCalled()
  })

  it('注册表就绪但全部工作区 missing 时不渲染、不发 RPC', async () => {
    const container = await renderSection()
    await React.act(async () => {
      pushRegistry({
        defaultRoot: ROOT,
        workspaces: [{ root: 'C:/gone', addedAt: 1, workerId: 'w1', missing: true }],
      })
      await flush()
    })
    expect(container.textContent).not.toContain('最近编辑文件')
    expect(mocks.recentFiles).not.toHaveBeenCalled()
  })

  it('注册表就绪后渲染并拉取最近活动工作区', async () => {
    const container = await renderSection()
    mocks.recentFiles.mockResolvedValue({ files: [FILE_ENTRY] })
    await React.act(async () => {
      pushRegistry(WORKSPACE_REGISTRY)
      await flush()
    })
    expect(container.textContent).toContain('最近编辑文件')
    expect(mocks.recentFiles).toHaveBeenCalledWith(ROOT, 5)
    expect(container.textContent).toContain('a.md')
    expect(container.textContent).toContain('docs/a.md')
    expect(container.textContent).toContain('3 分钟前')
  })
})

describe('RecentFilesSection 数据展示', () => {
  it('行 title 为完整相对路径,点击行经 openGlobalFileTab 以业务绝对形态打开', async () => {
    mocks.registryCurrent = WORKSPACE_REGISTRY
    mocks.recentFiles.mockResolvedValue({ files: [FILE_ENTRY] })
    const container = await renderSection()
    await React.act(async () => {
      await flush()
    })
    const row = container.querySelector('button[title="docs/a.md"]') as HTMLButtonElement
    expect(row).not.toBeNull()
    await React.act(async () => {
      row.dispatchEvent(new window.MouseEvent('click', { bubbles: true }))
      await flush()
    })
    expect(mocks.openGlobalFileTab).toHaveBeenCalledWith({
      workspaceRoot: ROOT,
      filePath: '/docs/a.md',
    })
  })

  it('空列表 → 「暂无最近编辑的文件」', async () => {
    mocks.registryCurrent = WORKSPACE_REGISTRY
    mocks.recentFiles.mockResolvedValue({ files: [] })
    const container = await renderSection()
    await React.act(async () => {
      await flush()
    })
    expect(container.textContent).toContain('暂无最近编辑的文件')
  })

  it('拉取失败 → 错误文案 + 重试按钮,点击重试重新拉取', async () => {
    mocks.registryCurrent = WORKSPACE_REGISTRY
    mocks.recentFiles.mockRejectedValueOnce(new Error('RPC_TIMEOUT'))
    const container = await renderSection()
    await React.act(async () => {
      await flush()
    })
    expect(container.textContent).toContain('加载失败:RPC_TIMEOUT')
    const retry = [...container.querySelectorAll('button')].find((b) => b.textContent === '重试')
    expect(retry).toBeDefined()
    mocks.recentFiles.mockResolvedValue({ files: [FILE_ENTRY] })
    await React.act(async () => {
      retry!.dispatchEvent(new window.MouseEvent('click', { bubbles: true }))
      await flush()
    })
    expect(mocks.recentFiles).toHaveBeenCalledTimes(2)
    expect(container.textContent).toContain('a.md')
    expect(container.textContent).not.toContain('加载失败')
  })

  it('首次拉取期间显示加载占位', async () => {
    mocks.registryCurrent = WORKSPACE_REGISTRY
    let resolveLoad: (value: { files: unknown[] }) => void = () => {}
    mocks.recentFiles.mockReturnValue(new Promise((resolve) => {
      resolveLoad = resolve
    }))
    const container = await renderSection()
    await React.act(async () => {
      await flush()
    })
    expect(container.querySelector('[aria-label="正在加载最近编辑的文件"]')).not.toBeNull()
    await React.act(async () => {
      resolveLoad({ files: [FILE_ENTRY] })
      await flush()
    })
    expect(container.querySelector('[aria-label="正在加载最近编辑的文件"]')).toBeNull()
  })
})

describe('RecentFilesSection 刷新', () => {
  it('fs.changed(同工作区)→ 800ms 防抖后重新拉取,等待期内只合并一次', async () => {
    mocks.registryCurrent = WORKSPACE_REGISTRY
    mocks.recentFiles.mockResolvedValue({ files: [] })
    const container = await renderSection()
    await React.act(async () => {
      await flush()
    })
    expect(mocks.recentFiles).toHaveBeenCalledTimes(1)

    await React.act(async () => {
      domainEventBus.emit(DOMAIN_EVENTS.WORKSPACE_FILE_CHANGED, {
        filePath: '/docs/a.md',
        workspaceRoot: ROOT,
        operation: 'modify',
        isDirectory: false,
      })
      // 防抖窗口内的第二次变更:合并进同一次刷新。
      domainEventBus.emit(DOMAIN_EVENTS.WORKSPACE_FILE_CHANGED, {
        filePath: '/docs/b.md',
        workspaceRoot: ROOT,
        operation: 'modify',
        isDirectory: false,
      })
    })
    await React.act(async () => {
      await flush()
    })
    expect(mocks.recentFiles).toHaveBeenCalledTimes(1)

    await React.act(async () => {
      vi.advanceTimersByTime(800)
      await flush()
    })
    expect(mocks.recentFiles).toHaveBeenCalledTimes(2)
    expect(container.textContent).not.toContain('加载失败')
  })

  it('fs.changed(其他工作区)不触发刷新', async () => {
    mocks.registryCurrent = WORKSPACE_REGISTRY
    mocks.recentFiles.mockResolvedValue({ files: [] })
    await renderSection()
    await React.act(async () => {
      await flush()
    })
    await React.act(async () => {
      domainEventBus.emit(DOMAIN_EVENTS.WORKSPACE_FILE_CHANGED, {
        filePath: '/x.ts',
        workspaceRoot: 'C:/other',
        operation: 'modify',
        isDirectory: false,
      })
      await flush()
    })
    await React.act(async () => {
      vi.advanceTimersByTime(800)
      await flush()
    })
    expect(mocks.recentFiles).toHaveBeenCalledTimes(1)
  })

  it('卸载后防抖定时器被取消,不再发起拉取', async () => {
    mocks.registryCurrent = WORKSPACE_REGISTRY
    mocks.recentFiles.mockResolvedValue({ files: [] })
    const container = await renderSection()
    await React.act(async () => {
      await flush()
    })
    expect(mocks.recentFiles).toHaveBeenCalledTimes(1)
    await React.act(async () => {
      domainEventBus.emit(DOMAIN_EVENTS.WORKSPACE_FILE_CHANGED, {
        filePath: '/docs/a.md',
        workspaceRoot: ROOT,
        operation: 'modify',
        isDirectory: false,
      })
    })
    const mounted = roots.pop()!
    await React.act(async () => {
      mounted.root.unmount()
    })
    mounted.container.remove()
    void container
    await React.act(async () => {
      vi.advanceTimersByTime(800)
      await flush()
    })
    expect(mocks.recentFiles).toHaveBeenCalledTimes(1)
  })

  it('最近活动工作区切换后按新工作区重新拉取', async () => {
    mocks.registryCurrent = WORKSPACE_REGISTRY
    mocks.recentFiles.mockResolvedValue({ files: [] })
    await renderSection()
    await React.act(async () => {
      await flush()
    })
    expect(mocks.recentFiles).toHaveBeenCalledWith(ROOT, 5)
    await React.act(async () => {
      pushRegistry({
        defaultRoot: 'C:/work/ws2',
        workspaces: [
          { root: ROOT, addedAt: 1, workerId: 'w1', lastActivityAt: 2 },
          { root: 'C:/work/ws2', addedAt: 3, workerId: 'w1', lastActivityAt: 100 },
        ],
      })
      await flush()
    })
    expect(mocks.recentFiles).toHaveBeenCalledWith('C:/work/ws2', 5)
    expect(mocks.recentFiles).toHaveBeenCalledTimes(2)
  })
})
