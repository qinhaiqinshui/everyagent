import { beforeEach, describe, expect, it, vi } from 'vitest'

/**
 * workspaceGateway.recentFiles(fs.recent RPC 封装)特征化测试:
 * - rpcForWorkspace 按 workspace 反查 worker 定向发 RPC 且自动注入 workspace 参数;
 * - limit 透传(缺省不携带,由服务端默认 5 并钳 1..50);
 * - 重 IO 超时约定(120s,对齐 fs.read/fs.copy);
 * - 应答整形的安全回退(缺 files/scanMode/truncated/createdTs 时不炸);
 * - 错误约定与 fs.* 一致:工作区未注册时本地报错不发 RPC,RPC 失败自然上抛。
 *
 * mock 方式照 query/taskQueryService.test.ts 先例:vi.hoisted + vi.mock('@/hub/session'),
 * 不真连网(workspaceRegistry 反查函数按用例拨动)。
 */

const { rpcTo, workerIdOfRoot } = vi.hoisted(() => ({
  rpcTo: vi.fn(),
  workerIdOfRoot: vi.fn<(root: string) => string | null>(() => 'w1'),
}))

vi.mock('@/hub/session', () => ({
  hubSession: {
    rpcTo,
    // wireFsChanged() 幂等接线只需 onFrame 可调用(不喂帧,handler 不触发)。
    onFrame: vi.fn(() => () => {}),
    workerIdOfFrame: vi.fn(() => null),
    workerClients: new Map(),
  },
}))
vi.mock('@/hub/workspaceRegistry', () => ({
  workspaceRegistry: {
    workerIdOfRoot,
    primaryWorkerId: () => null,
  },
}))

import { workspaceGateway } from './workspaceGateway'

const WORKSPACE_ROOT = 'C:/work/ws'

describe('workspaceGateway.recentFiles', () => {
  beforeEach(() => {
    rpcTo.mockReset()
    workerIdOfRoot.mockReset()
    workerIdOfRoot.mockReturnValue('w1')
  })

  it('按 workspace 反查 worker 定向 RPC,workspace 自动注入,limit 透传', async () => {
    rpcTo.mockResolvedValue({
      workspace: WORKSPACE_ROOT,
      scanMode: 'rg',
      truncated: false,
      files: [
        { path: 'src/main.ts', name: 'main.ts', dir: false, size: 123, modifiedTs: 1700, createdTs: 1600 },
      ],
    })

    const result = await workspaceGateway.recentFiles(WORKSPACE_ROOT, 3)

    expect(rpcTo).toHaveBeenCalledWith(
      'w1',
      'fs.recent',
      { limit: 3, workspace: WORKSPACE_ROOT },
      { timeoutMs: 120_000 },
    )
    expect(result).toEqual({
      workspace: WORKSPACE_ROOT,
      scanMode: 'rg',
      truncated: false,
      files: [
        { path: 'src/main.ts', name: 'main.ts', dir: false, size: 123, modifiedTs: 1700, createdTs: 1600 },
      ],
    })
  })

  it('limit 缺省不随行携带(由服务端默认 5 并钳 1..50)', async () => {
    rpcTo.mockResolvedValue({ files: [] })

    await workspaceGateway.recentFiles(WORKSPACE_ROOT)

    expect(rpcTo).toHaveBeenCalledWith(
      'w1',
      'fs.recent',
      { workspace: WORKSPACE_ROOT },
      { timeoutMs: 120_000 },
    )
  })

  it('工作区未注册时本地报错,不发 RPC', async () => {
    workerIdOfRoot.mockReturnValue(null)

    await expect(workspaceGateway.recentFiles('C:/gone')).rejects.toThrow('无法确定该工作区所属 worker')
    expect(rpcTo).not.toHaveBeenCalled()
  })

  it('RPC 失败时错误自然上抛(fs.* 无静默重试,由调用方提示)', async () => {
    rpcTo.mockRejectedValue(new Error('RPC_TIMEOUT'))

    await expect(workspaceGateway.recentFiles(WORKSPACE_ROOT)).rejects.toThrow('RPC_TIMEOUT')
  })

  it('应答缺省字段回退安全值(老 worker 兼容口径与 listDir 一致)', async () => {
    rpcTo.mockResolvedValue({})

    const result = await workspaceGateway.recentFiles(WORKSPACE_ROOT, 5)

    expect(result).toEqual({
      workspace: WORKSPACE_ROOT,
      scanMode: 'rg',
      truncated: false,
      files: [],
    })
  })

  it('条目缺 createdTs 回退 0、scanMode/truncated 按契约收敛', async () => {
    rpcTo.mockResolvedValue({
      scanMode: 'fallback',
      truncated: true,
      files: [
        { path: 'notes/a.md', name: 'a.md', dir: false, size: 1, modifiedTs: 42 },
        { path: 'b.txt', name: 'b.txt', dir: true, size: 2, modifiedTs: 43, createdTs: 40 },
      ],
    })

    const result = await workspaceGateway.recentFiles(WORKSPACE_ROOT, 5)

    expect(result.scanMode).toBe('fallback')
    expect(result.truncated).toBe(true)
    expect(result.files[0]).toEqual({
      path: 'notes/a.md', name: 'a.md', dir: false, size: 1, modifiedTs: 42, createdTs: 0,
    })
    expect(result.files[1]).toEqual({
      path: 'b.txt', name: 'b.txt', dir: true, size: 2, modifiedTs: 43, createdTs: 40,
    })
  })
})
