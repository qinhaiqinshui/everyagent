/**
 * 工作区注册表服务(架构 §5.9/D16):多工作区并行,本服务是注册表的前端唯一事实源。
 *
 * 多 worker 模型:遍历所有已连 worker 并发 workspaces.list 合并(条目带来源 workerId);
 * workspaces.changed 广播按帧来源 worker 定向更新;禁用/断开 worker 后其工作区移除。
 *
 * 注册表变化时广播 WORKSPACE_REGISTRY_CHANGED 领域事件(资源管理器/任务页/git
 * 徽标等订阅方自行消费);前端无全局"当前工作区"概念(D16):调用方显式携带目标
 * 工作区根,未指定时用 primaryRoot 兜底。
 */
import { channels } from '@every-agent/client'
import { domainEventBus, DOMAIN_EVENTS } from '@/events/eventBus'
import { hubSession } from './session'

/** 注册表条目(workspaces.list 应答单项;workerId 为来源 worker)。 */
export interface WorkspaceEntry {
  /** 工作区根(worker 机器上的绝对路径,即身份键)。 */
  root: string
  /** 注册时间(ms)。 */
  addedAt: number
  /** 最后活动时间(ms):任务收口时由 worker 刷新;旧 worker/旧注册表无该字段时为 undefined。 */
  lastActivityAt?: number
  /** 来源 worker(多 worker 合并后区分归属)。 */
  workerId: string
  /** 稳定工作区 id(defaultworkspace 或 w_xxxxx);旧 worker 无此字段时为 undefined。 */
  id?: string
  /** worker 启动自检判定该目录已不存在(被移动/删除),待用户选择删除或纠正路径。 */
  missing?: boolean
}

/** 工作区排序键:最后活动时间,旧条目回退注册时间(与 worker 端 lastActivityAt 口径一致)。 */
export function workspaceActivity(entry: WorkspaceEntry): number {
  return entry.lastActivityAt ?? entry.addedAt
}

/** 按最后活动倒序返回新数组(不改动入参;「最近优先」场景共用:草稿工作区下拉、默认落点挑选)。 */
export function sortWorkspacesByActivity(entries: WorkspaceEntry[]): WorkspaceEntry[] {
  return [...entries].sort((a, b) => workspaceActivity(b) - workspaceActivity(a))
}

/**
 * 最近活动的工作区根(跳过 `missing` 条目——目录缺失的工作区挂任务必失败,须先经
 * 修复弹窗落定);全部缺失/无工作区返回 null,调用方按「未选择」处理。
 */
export function mostRecentWorkspaceRoot(entries: WorkspaceEntry[]): string | null {
  for (const entry of sortWorkspacesByActivity(entries)) {
    if (!entry.missing) return entry.root
  }
  return null
}

/** workspaces.list 应答(worker 端形状,workerId 由前端补)。 */
export interface WorkspaceRegistry {
  defaultRoot: string
  workspaces: WorkspaceEntry[]
}

type RegistryListener = (registry: WorkspaceRegistry) => void

/** presence 快照是每台 worker 一条的事件突发,刷新做短窗合并。 */
const REFRESH_COALESCE_MS = 200

class WorkspaceRegistryService {
  current: WorkspaceRegistry | null = null

  /** workerId → 该 worker 最近一次注册表(合并前的原始镜像)。 */
  private byWorker = new Map<string, WorkspaceRegistry>()

  private listeners = new Set<RegistryListener>()
  private wired = false
  private refreshTimer: ReturnType<typeof setTimeout> | null = null
  private refreshInFlight: Promise<void> | null = null
  /**
   * 在途刷新期间有新的刷新请求到达(worker.online/presence 变更等);当前刷新完成后自动重跑。
   *
   * <p>没有它,重启 worker 会永久卡「未挂靠工作区」:worker.offline 触发的 refresh 向离线
   * worker 发 workspaces.list(hub 零缓冲、无订阅方,挂到 30s 超时),期间 worker 重启完成
   * 回来的 worker.online → scheduleRefresh → refresh 命中 refreshInFlight 直接 return,
   * 这次恢复请求被静默丢弃;30s 超时落定空注册表后再无事件触发,注册表永久为空。
   */
  private refreshPending = false
  /** 广播/add/remove 的变更版本号:refresh 拉取期间若变化,说明其快照可能陈旧,须丢弃覆盖。 */
  private mutation = 0

  /** 订阅注册表更新(含未变化的应用幂等刷新)。 */
  subscribe(fn: RegistryListener): () => void {
    this.listeners.add(fn)
    if (this.current) {
      fn(this.current)
    }
    return () => {
      this.listeners.delete(fn)
    }
  }

  /**
   * 最近活动的工作区根(调用方未显式指定时的确定性别默认,如 task.run 新建/git 页)。
   * 合并视图(rebuild)按最后活动倒序,首位即全局最近活动的工作区。
   */
  primaryRoot(): string | null {
    return this.current?.workspaces[0]?.root ?? null
  }

  /** 首个注册工作区所属 worker(外部文件标签页等无 workspaceRoot 场景兜底)。 */
  primaryWorkerId(): string | null {
    return this.current?.workspaces[0]?.workerId ?? null
  }

  /** 指定 worker 最近活动的工作区根(开始页新建任务草稿的默认落点;该 worker 无可用工作区返回 null)。 */
  recentRootOf(workerId: string): string | null {
    return mostRecentWorkspaceRoot(this.workspacesOf(workerId))
  }

  /** 按工作区根反查来源 worker(多 worker 合并后按归属定向 RPC);未找到返回 null。 */
  workerIdOfRoot(root: string): string | null {
    for (const [workerId, registry] of this.byWorker) {
      if (registry.workspaces.some((entry) => entry.root === root)) {
        return workerId
      }
    }
    return null
  }

  /** 指定 worker 自己注册的工作区列表(多 worker 合并后按 worker 过滤);无则空数组。 */
  workspacesOf(workerId: string): WorkspaceEntry[] {
    const registry = this.byWorker.get(workerId)
    if (!registry || !Array.isArray(registry.workspaces)) return []
    return registry.workspaces
  }

  /** 进程内接线一次(main.tsx 调用):监听 workspaces.changed / 重连 / presence。 */
  wire(): void {
    if (this.wired) return
    this.wired = true
    try {
      localStorage.removeItem('ea.web.workspace')
    } catch {
      // 忽略:隐私模式等场景
    }
    hubSession.onFrame((frame) => {
      if (frame.event !== 'workspaces.changed') return
      const workerId = hubSession.workerIdOfFrame(frame)
      if (!workerId) return
      const client = hubSession.workerClients.get(workerId)
      if (!client || !client.k) return
      // 只收该 worker 自己的 evt 频道广播。
      if (frame.channel !== channels.workerEvt(client.k, workerId)) return
      // 广播即权威变更:标记版本,使在途 refresh 的陈旧快照不再覆盖。
      this.mutation++
      this.applyFor(workerId, frame.payload as WorkspaceRegistry | null)
    })
    hubSession.onReconnect(() => {
      void this.refresh()
    })
    hubSession.onWorkers(() => {
      this.scheduleRefresh()
    })
    this.scheduleRefresh()
  }

  /** 立即遍历所有已连 worker 校准并合并注册表。 */
  async refresh(): Promise<void> {
    if (this.refreshInFlight) {
      // 刷新进行中(worker.online/presence 变更等):标记 pending,当前刷新完成后自动重跑,
      // 避免用 worker 重启前的陈旧状态把「已恢复」的注册表重新清空。
      this.refreshPending = true
      return this.refreshInFlight
    }
    const stamp = this.mutation
    this.refreshInFlight = (async () => {
      try {
        const results = new Map<string, WorkspaceRegistry | null>()
        const pending: Array<Promise<void>> = []
        hubSession.forEachConnectedWorker((workerId, client) => {
          // presence 离线的 worker(前端 WS 仍 open,方案 B):hub 零缓冲、worker 未订阅
          // cmd 频道,RPC 会挂到 30s 超时。直接判离线清空镜像,不在此轮发 RPC——
          // 否则一根挂起 RPC 会把整轮 refresh 拖到 30s,期间 worker 重启完成的 worker.online
          // 恢复请求命中 refreshInFlight 被丢弃,注册表永久空、任务全落「未挂靠工作区」。
          if (!hubSession.isWorkerOnline(workerId)) {
            results.set(workerId, null)
            return
          }
          pending.push((async () => {
            try {
              const registry = await client.rpc(workerId, 'workspaces.list') as WorkspaceRegistry
              results.set(workerId, registry)
            } catch {
              results.set(workerId, null)
            }
          })())
        })
        await Promise.all(pending)
        // 移除已断开的 worker 的旧镜像(保持与 forEachConnectedWorker 一致)。
        const connected = new Set<string>()
        hubSession.forEachConnectedWorker((workerId) => connected.add(workerId))
        for (const workerId of this.byWorker.keys()) {
          if (!connected.has(workerId)) {
            this.byWorker.delete(workerId)
          }
        }
        // 拉取期间收到过广播/add/remove:本次快照可能陈旧(例如另一端新建工作区后
        // 广播已应用,而这里的 list 应答仍是不含新工作区的旧快照),丢弃覆盖,
        // 保留广播已落定的最新状态。
        if (this.mutation !== stamp) return
        for (const [workerId, registry] of results) {
          this.applyFor(workerId, registry)
        }
      } catch {
        // worker 离线/不支持:保留上次注册表,下次校准
      } finally {
        this.refreshInFlight = null
        // 在途刷新期间 presence 变更等触发了新请求:重跑一次,用最新的 worker 在线态
        // 重新校准(否则 worker 重启后注册表永久停在空,任务全落「未挂靠工作区」)。
        if (this.refreshPending) {
          this.refreshPending = false
          void this.refresh()
        }
      }
    })()
    return this.refreshInFlight
  }

  /** 注册新工作区(资源管理器侧栏显式入口;成功即应用并广播)。 */
  async add(workerId: string, path: string): Promise<WorkspaceRegistry & { addedRoot?: string }> {
    const registry = await hubSession.rpcTo(workerId, 'workspaces.add', { path }) as WorkspaceRegistry & { addedRoot?: string }
    this.mutation++
    this.applyFor(workerId, registry)
    return registry
  }

  /** 移除注册(不删磁盘文件);成功即应用并广播。 */
  async remove(workerId: string, root: string): Promise<WorkspaceRegistry> {
    const registry = await hubSession.rpcTo(workerId, 'workspaces.remove', { root }) as WorkspaceRegistry
    this.mutation++
    this.applyFor(workerId, registry)
    return registry
  }

  /**
   * 启动自检缺失工作区落定(worker 端 workspaces.resolveMissing):
   * - action=delete:删除注册 + 级联删除挂靠任务数据(默认工作区不可删除);
   * - action=redirect:纠正注册到用户移动后的新目录(newRoot 必填),并迁移任务归属。
   */
  async resolveMissing(
    workerId: string,
    root: string,
    action: 'delete' | 'redirect',
    newRoot?: string,
  ): Promise<WorkspaceRegistry> {
    const registry = await hubSession.rpcTo(workerId, 'workspaces.resolveMissing', {
      root,
      action,
      ...(action === 'redirect' ? { newRoot } : {}),
    }) as WorkspaceRegistry
    this.mutation++
    this.applyFor(workerId, registry)
    return registry
  }

  private scheduleRefresh(): void {
    if (this.refreshTimer) return
    this.refreshTimer = setTimeout(() => {
      this.refreshTimer = null
      void this.refresh()
    }, REFRESH_COALESCE_MS)
  }

  /** 应用单台 worker 的注册表并重建合并视图。 */
  private applyFor(workerId: string, registry: WorkspaceRegistry | null): void {
    if (!registry || !Array.isArray(registry.workspaces) || typeof registry.defaultRoot !== 'string') {
      this.byWorker.delete(workerId)
      this.rebuild()
      return
    }
    this.byWorker.set(workerId, {
      defaultRoot: registry.defaultRoot,
      workspaces: registry.workspaces.map((entry) => ({
        ...entry,
        workerId: entry.workerId || workerId,
      })),
    })
    this.rebuild()
  }

  /** 合并全部 worker 注册表:按启用顺序依次取,workspaces 跨 worker 去重并保留来源。 */
  private rebuild(): void {
    const ordered = hubSession.directory
      .filter((w) => w.enabled)
      .map((w) => w.workerId)
    const workspaces: WorkspaceEntry[] = []
    const seen = new Set<string>()
    let defaultRoot = ''
    for (const workerId of ordered) {
      const registry = this.byWorker.get(workerId)
      if (!registry) continue
      if (!defaultRoot && registry.defaultRoot) {
        defaultRoot = registry.defaultRoot
      }
      for (const entry of registry.workspaces) {
        if (seen.has(entry.root)) continue
        seen.add(entry.root)
        workspaces.push({ ...entry, workerId })
      }
    }
    // 顺序外但已连接的 worker 也纳入(目录尚未刷新时兜底)。
    for (const [workerId, registry] of this.byWorker) {
      if (ordered.includes(workerId)) continue
      if (!defaultRoot && registry.defaultRoot) {
        defaultRoot = registry.defaultRoot
      }
      for (const entry of registry.workspaces) {
        if (seen.has(entry.root)) continue
        seen.add(entry.root)
        workspaces.push({ ...entry, workerId })
      }
    }
    // 渲染排序:按「最后活动时间」倒序(任务收口刷新;旧条目回退注册时间),最新最上。
    // 任务面板/文件管理器/源代码管理器均直接消费本数组,排序在此一处生效。
    workspaces.sort((a, b) => workspaceActivity(b) - workspaceActivity(a))
    const prev = this.current
    this.current = { defaultRoot, workspaces }
    for (const fn of this.listeners) {
      fn(this.current)
    }
    const prevRoots = new Set(prev?.workspaces.map((entry) => entry.root))
    const nextRoots = workspaces.map((entry) => entry.root)
    if (!prev || prevRoots.size !== nextRoots.length || nextRoots.some((root) => !prevRoots.has(root))) {
      domainEventBus.emit(DOMAIN_EVENTS.WORKSPACE_REGISTRY_CHANGED, this.current)
    }
  }
}

export const workspaceRegistry = new WorkspaceRegistryService()