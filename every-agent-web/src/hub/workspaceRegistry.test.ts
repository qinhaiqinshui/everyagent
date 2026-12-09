/**
 * 工作区注册表「最近活动」纯函数回归测试。
 *
 * 起因(开始页新建任务优化):草稿工作区默认值原先取 `workspacesOf(worker)[0]`,
 * 即 worker 注册表按注册时间升序的**首个(最老)工作区**——多工作区用户从开始页
 * 新建任务总是落回最早注册的目录,而非最近活动的目录。现默认取「最后活动时间」
 * 最近的工作区(与任务面板/文件管理器排序同口径),此处覆盖挑选与排序纯函数。
 */
import { describe, expect, it, vi } from 'vitest'

// node 测试环境无 localStorage:workspaceRegistry 的导入链(hubSession 单例的
// 类字段初始化)会触达,先 stub 再静态导入(vi.hoisted 先于 import 执行)。
vi.hoisted(() => {
  if (typeof globalThis.localStorage === 'undefined') {
    ;(globalThis as unknown as { localStorage: unknown }).localStorage = {
      getItem: () => null,
      setItem: () => {},
      removeItem: () => {},
    }
  }
})

import {
  mostRecentWorkspaceRoot,
  sortWorkspacesByActivity,
  workspaceActivity,
  type WorkspaceEntry,
} from './workspaceRegistry'

/** 构造注册表条目(缺省 workerId/addedAt,便于按活动时间建模)。 */
function entry(root: string, opts: { addedAt?: number; lastActivityAt?: number; missing?: boolean } = {}): WorkspaceEntry {
  return {
    root,
    addedAt: opts.addedAt ?? 1_000,
    ...(opts.lastActivityAt !== undefined ? { lastActivityAt: opts.lastActivityAt } : {}),
    workerId: 'w1',
    ...(opts.missing ? { missing: true } : {}),
  }
}

describe('workspaceActivity', () => {
  it('有最后活动时间取之,旧条目回退注册时间', () => {
    expect(workspaceActivity(entry('/a', { addedAt: 100, lastActivityAt: 900 }))).toBe(900)
    expect(workspaceActivity(entry('/b', { addedAt: 100 }))).toBe(100)
  })
})

describe('sortWorkspacesByActivity', () => {
  it('按最后活动倒序,旧条目回退注册时间,且不改动入参数组', () => {
    const input = [
      entry('/old-registered', { addedAt: 100, lastActivityAt: 200 }),
      entry('/recent', { addedAt: 300, lastActivityAt: 900 }),
      entry('/mid-added', { addedAt: 500 }), // 无活动时间,回退 500
    ]
    const sorted = sortWorkspacesByActivity(input)
    expect(sorted.map((e) => e.root)).toEqual(['/recent', '/mid-added', '/old-registered'])
    // 纯函数:入参顺序保持原样
    expect(input.map((e) => e.root)).toEqual(['/old-registered', '/recent', '/mid-added'])
  })
})

describe('mostRecentWorkspaceRoot', () => {
  it('默认落点取最近活动的工作区(而非首个注册的)', () => {
    const entries = [
      entry('C:\\work\\old', { addedAt: 100, lastActivityAt: 200 }),
      entry('C:\\work\\new', { addedAt: 300, lastActivityAt: 900 }),
    ]
    expect(mostRecentWorkspaceRoot(entries)).toBe('C:\\work\\new')
  })

  it('跳过缺失(missing)工作区:目录缺失挂任务必失败,不作为默认落点', () => {
    const entries = [
      entry('C:\\work\\ok', { addedAt: 100, lastActivityAt: 500 }),
      entry('C:\\work\\gone', { addedAt: 200, lastActivityAt: 900, missing: true }),
    ]
    expect(mostRecentWorkspaceRoot(entries)).toBe('C:\\work\\ok')
  })

  it('全部缺失/无工作区返回 null,调用方按「未选择」处理', () => {
    expect(mostRecentWorkspaceRoot([entry('/gone', { missing: true })])).toBeNull()
    expect(mostRecentWorkspaceRoot([])).toBeNull()
  })
})
