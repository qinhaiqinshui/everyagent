/**
 * 远程工作区网关:n 分支 zenfsWorkspaceGateway 的同形替代(架构 §3.5/§5.9 fs.*)。
 *
 * 同一接口(exists/ensureDir/readTextFile/.../listDir),实现从浏览器 ZenFS
 * 换成经 hub 管道对 worker 的 fs.* RPC——文件树、文件标签页、编辑器、搜索
 * 等上层 UI 无感切换。
 *
 * 多工作区并行(D16):worker 侧 fs.* 必带 `workspace` 参数(机器绝对路径)指定
 * 沙箱根,本网关所有方法的第一参数即 workspace——文件操作落对应工作区。
 *
 * 事件契约:文件变更统一以 DOMAIN_EVENTS.WORKSPACE_FILE_CHANGED 广播
 * (payload.workspaceRoot 标明所属工作区),两个来源:
 * 1. 本网关自身的写操作成功后(RPC 落盘即事实);
 * 2. worker 的 fs.changed 广播(agent 工具写文件、其他前端写文件)。
 */
import { channels } from '@every-agent/client'
import { domainEventBus, DOMAIN_EVENTS } from '@/events/eventBus'
import { hubSession } from '@/hub/session'
import { workspaceRegistry } from '@/hub/workspaceRegistry'
import { withRawAccessAuthorization } from './rawAccess'
import { normalizeWorkspaceRelativePath, isAbsoluteBusinessPath, toBusinessAbsolutePath } from './pathUtils'

/**
 * 把文件标签页的业务路径(workspaceRoot + filePath)还原为机器绝对路径。
 * - Windows 外部(业务形式 `/C:/Users/...`):去前导 / → `C:/Users/...`
 * - Unix 外部(业务形式 `//home/user/...`):去一个 / → `/home/user/...`
 * - 工作区相对(如 `src/main.ts`):拼 workspaceRoot + '/' + rel → 机器绝对路径
 */
function resolveMachinePath(workspaceRoot: string, filePath: string): string {
  const normalized = filePath.replace(/\\/g, '/')
  // Unix 外部路径:业务形式以 // 开头,去一个 / 还原为机器绝对路径
  if (normalized.startsWith('//')) {
    return '/' + normalizeWorkspaceRelativePath(filePath)
  }
  // Windows 外部路径:业务形式 /C:/...,normalizeWorkspaceRelativePath 剥前导 / 即盘符路径
  if (isAbsoluteBusinessPath(filePath)) {
    return normalizeWorkspaceRelativePath(filePath)
  }
  // 工作区相对路径:拼 workspaceRoot
  const rel = normalizeWorkspaceRelativePath(filePath)
  return rel ? `${workspaceRoot.replace(/[\\/]+$/, '')}/${rel}` : workspaceRoot
}

/** 按工作区根反查来源 worker 后定向 RPC(多 worker 并行,fs.* 必带 workspace)。 */
function rpcForWorkspace(workspace: string, method: string, params: Record<string, unknown>, opts?: { timeoutMs?: number; onData?: (batch: any[], hasMore: boolean) => void }): Promise<any> {
  const workerId = workspaceRegistry.workerIdOfRoot(workspace)
  if (workerId) {
    return hubSession.rpcTo(workerId, method, { ...params, workspace }, opts)
  }
  throw new Error('无法确定该工作区所属 worker(工作区未注册或 worker 离线)')
}

/**
 * 注册 Raw 系列会话级用户放行目录(§5.5):仅在前端确认框「允许」后调用,
 * worker 侧放行该路径所在目录(realpath),随后重试原 readRaw/writeRaw 即通过。
 */
function grantRawRoot(workerId: string, path: string): Promise<unknown> {
  return hubSession.rpcTo(workerId, 'fs.grantRawRoot', { path })
}

export interface WorkspaceFileStat {
  path: string
  name: string
  isDirectory: boolean
  size: number
  mtimeMs: number
  /** 创建时间(worker 毫秒;平台不支持时 0,前端按「未知」处理)。 */
  createdTs: number
}

/** fs.read 应答:小文件内联 base64,大文件分批。 */
interface FsReadResult {
  path?: string
  size?: number
  base64?: string
  offset?: number
}

/** fs.browse(includeFiles=true) 应答形态:目录/文件混合条目 + worker 能力标记。 */
export interface BrowseEntriesResult {
  /** true = 文件系统根/盘符列表(absPath 为空请求;条目均为目录)。 */
  isRoot: boolean
  /** 当前目录绝对路径(worker 侧规范化回显;根列表视图无此字段)。 */
  path?: string
  entries: Array<{ path: string; name: string; kind?: 'file' | 'directory' }>
  /** true = worker 支持混合列出文件;缺省(老 worker)时前端按纯目录选择器降级。 */
  supportsFiles?: boolean
}

/** fs.recent 应答单项:最近编辑的一个文件(path 为工作区相对 posix 路径)。 */
export interface RecentFileEntry {
  path: string
  name: string
  /** 恒为 false(fs.recent 只列文件);保留 wire 字段与 worker 契约对齐。 */
  dir: boolean
  size: number
  /** 修改时间(worker 毫秒)。 */
  modifiedTs: number
  /** 创建时间(worker 毫秒;平台不支持时 0,前端按「未知」处理)。 */
  createdTs: number
}

/** fs.recent 应答:worker 全工作区扫描的最近编辑文件清单(按修改时间降序,至多 limit 条)。 */
export interface RecentFilesResult {
  /** 回显的工作区根(worker 侧规范化)。 */
  workspace: string
  /** 扫描方式:rg = ripgrep 主路径;fallback = 无 rg 时的降级遍历。 */
  scanMode: 'rg' | 'fallback'
  /** true = 候选超过 limit,结果被截断。 */
  truncated: boolean
  files: RecentFileEntry[]
}

// ---- base64 与二进制互转(UTF-8 安全) ----

function bytesToBase64(bytes: Uint8Array): string {
  let binary = ''
  const CHUNK = 0x8000
  for (let i = 0; i < bytes.length; i += CHUNK) {
    binary += String.fromCharCode(...bytes.subarray(i, i + CHUNK))
  }
  return btoa(binary)
}

function base64ToBytes(base64: string): Uint8Array {
  const binary = atob(base64)
  const bytes = new Uint8Array(binary.length)
  for (let i = 0; i < binary.length; i += 1) {
    bytes[i] = binary.charCodeAt(i)
  }
  return bytes
}

function textToBytes(text: string): Uint8Array {
  return new TextEncoder().encode(text)
}

function bytesToText(bytes: Uint8Array): string {
  return new TextDecoder('utf-8').decode(bytes)
}

// ---- 路径辅助 ----

function dirname(path: string): string {
  const normalized = normalizeWorkspaceRelativePath(path)
  const index = normalized.lastIndexOf('/')
  return index < 0 ? '' : normalized.slice(0, index)
}

function basename(path: string): string {
  const normalized = normalizeWorkspaceRelativePath(path)
  const index = normalized.lastIndexOf('/')
  return index < 0 ? normalized : normalized.slice(index + 1)
}

/** worker 侧路径以 '.' 表示根;空串归一为 '.'。 */
function toWorkerPath(path: string): string {
  const normalized = normalizeWorkspaceRelativePath(path)
  return normalized || '.'
}

function joinPath(parent: string, name: string): string {
  const normalizedParent = normalizeWorkspaceRelativePath(parent)
  return normalizedParent ? `${normalizedParent}/${name}` : name
}

function emitFileChanged(workspaceRoot: string, path: string, operation: 'create' | 'modify' | 'delete' | 'rename', isDirectory: boolean): void {
  domainEventBus.emit(DOMAIN_EVENTS.WORKSPACE_FILE_CHANGED, {
    filePath: toBusinessAbsolutePath(path),
    workspaceRoot,
    operation,
    isDirectory,
  })
}

// ---- fs.changed 订阅(worker 侧写文件 → 前端树刷新) ----

let fsChangedWired = false

/**
 * 订阅 worker 的 fs.changed 广播(幂等)。网关写操作会自动接线;
 * 应用启动时也调一次,让 agent 工具写文件能即时刷新文件树/编辑器。
 */
export function wireFsChanged(): void {
  if (fsChangedWired) return
  fsChangedWired = true
  hubSession.onFrame((frame) => {
    if (frame.event !== 'fs.changed') return
    const workerId = hubSession.workerIdOfFrame(frame)
    if (!workerId) return
    const client = hubSession.workerClients.get(workerId)
    if (!client || !client.k) return
    if (frame.channel !== channels.workerEvt(client.k, workerId)) return
    const workspaceRoot = String(frame.payload?.workspace ?? '')
    const path = normalizeWorkspaceRelativePath(String(frame.payload?.path ?? ''))
    if (!path || !workspaceRoot) return
    const kind = String(frame.payload?.kind ?? 'write')
    if (kind === 'delete') {
      emitFileChanged(workspaceRoot, path, 'delete', false)
    } else if (kind === 'mkdir') {
      emitFileChanged(workspaceRoot, path, 'create', true)
    } else {
      emitFileChanged(workspaceRoot, path, 'modify', false)
    }
  })
}

// ---- 网关实现 ----

export const workspaceGateway = {
  normalizePath(path: string): string {
    return normalizeWorkspaceRelativePath(path)
  },

  resolvePath(path: string): string {
    return toBusinessAbsolutePath(path)
  },

  async exists(workspaceRoot: string, path: string): Promise<boolean> {
    const stat = await this.stat(workspaceRoot, path).catch(() => null)
    return stat !== null
  },

  /** exists 的 raw 版本(不经沙箱;用户操作)。 */
  async existsRaw(workspaceRoot: string, path: string): Promise<boolean> {
    const stat = await this.statRaw(workspaceRoot, path).catch(() => null)
    return stat !== null
  },

  async ensureDir(workspaceRoot: string, path: string): Promise<void> {
    wireFsChanged()
    const normalized = normalizeWorkspaceRelativePath(path)
    if (!normalized) return
    const parentStat = await this.stat(workspaceRoot, normalized).catch(() => null)
    if (parentStat?.isDirectory) return
    await rpcForWorkspace(workspaceRoot, 'fs.mkdir', { path: normalized })
    emitFileChanged(workspaceRoot, normalized, 'create', true)
  },

  /** 读文件(自动合并分批 base64),返回字节。 */
  async readBytes(workspaceRoot: string, path: string): Promise<Uint8Array> {
    wireFsChanged()
    const normalized = normalizeWorkspaceRelativePath(path)
    const parts: { offset: number; data: Uint8Array }[] = []
    const result = await rpcForWorkspace(workspaceRoot, 'fs.read', { path: normalized }, {
      timeoutMs: 120_000,
      onData: (batch) => {
        for (const item of batch as FsReadResult[]) {
          if (item.base64 !== undefined) {
            parts.push({ offset: item.offset ?? 0, data: base64ToBytes(item.base64) })
          }
        }
      },
    }) as FsReadResult
    if (result.base64 !== undefined) {
      return base64ToBytes(result.base64)
    }
    if (parts.length === 0) {
      throw new Error(`读取文件失败: ${normalized}`)
    }
    parts.sort((a, b) => a.offset - b.offset)
    const total = parts.reduce((sum, part) => sum + part.data.length, 0)
    const merged = new Uint8Array(total)
    let cursor = 0
    for (const part of parts) {
      merged.set(part.data, cursor)
      cursor += part.data.length
    }
    return merged
  },

  async readTextFile(workspaceRoot: string, path: string): Promise<string> {
    return bytesToText(await this.readBytes(workspaceRoot, path))
  },

  async readBinaryFile(workspaceRoot: string, path: string): Promise<Uint8Array> {
    return this.readBytes(workspaceRoot, path)
  },

  async writeBytes(workspaceRoot: string, path: string, content: Uint8Array): Promise<void> {
    wireFsChanged()
    const normalized = normalizeWorkspaceRelativePath(path)
    await rpcForWorkspace(workspaceRoot, 'fs.write', { path: normalized, contentBase64: bytesToBase64(content) }, {
      timeoutMs: 120_000,
    })
    emitFileChanged(workspaceRoot, normalized, 'modify', false)
  },

  async writeTextFile(workspaceRoot: string, path: string, content: string): Promise<void> {
    await this.writeBytes(workspaceRoot, path, textToBytes(content))
  },

  async writeBinaryFile(workspaceRoot: string, path: string, content: Uint8Array): Promise<void> {
    await this.writeBytes(workspaceRoot, path, content)
  },

  /** worker 无 append 原语:读-改-写。未存在时直接写入。 */
  async appendTextFile(workspaceRoot: string, path: string, content: string): Promise<void> {
    const existing = await this.readTextFile(workspaceRoot, path).catch(() => null)
    await this.writeTextFile(workspaceRoot, path, (existing ?? '') + content)
  },

  async deletePath(workspaceRoot: string, path: string): Promise<void> {
    wireFsChanged()
    const normalized = normalizeWorkspaceRelativePath(path)
    if (!normalized) {
      throw new Error('不能删除工作区根目录')
    }
    const stat = await this.stat(workspaceRoot, normalized).catch(() => null)
    await rpcForWorkspace(workspaceRoot, 'fs.delete', { path: normalized })
    emitFileChanged(workspaceRoot, normalized, 'delete', stat?.isDirectory ?? false)
  },

  /** 复制:worker 无 copy 原语,读+写(v1 可接受,大文件场景后续给 worker 补方法)。 */
  async copyFile(workspaceRoot: string, sourcePath: string, targetPath: string): Promise<void> {
    const content = await this.readBytes(workspaceRoot, sourcePath)
    await this.writeBytes(workspaceRoot, targetPath, content)
  },

  /**
   * 递归复制文件/目录(fs.copy 原语,资源树「复制/粘贴」对标 VSCode explorer):
   * from/to 均为工作区相对路径,to 为完整目标路径(含新名)。目标已存在、目标位于
   * 源子树内 → RPC 错误(前端生成「- 副本」后缀后重试);符号链接按链接自身复制。
   */
  async copy(workspaceRoot: string, from: string, to: string): Promise<void> {
    wireFsChanged()
    const src = normalizeWorkspaceRelativePath(from)
    const dst = normalizeWorkspaceRelativePath(to)
    await rpcForWorkspace(workspaceRoot, 'fs.copy', { from: src, to: dst }, {
      timeoutMs: 120_000,
    })
    emitFileChanged(workspaceRoot, dst, 'modify', false)
  },

  async rename(workspaceRoot: string, oldPath: string, newPath: string): Promise<void> {
    wireFsChanged()
    const from = normalizeWorkspaceRelativePath(oldPath)
    const to = normalizeWorkspaceRelativePath(newPath)
    if (!from || !to) {
      throw new Error('重命名路径不能为空')
    }
    await rpcForWorkspace(workspaceRoot, 'fs.move', { from, to })
    domainEventBus.emit(DOMAIN_EVENTS.WORKSPACE_FILE_CHANGED, {
      filePath: toBusinessAbsolutePath(to),
      workspaceRoot,
      operation: 'rename',
      isDirectory: false,
      oldFilePath: toBusinessAbsolutePath(from),
    })
  },

  /** 经父目录 list 推导 stat(worker 无独立 fs.stat)。 */
  async stat(workspaceRoot: string, path: string): Promise<WorkspaceFileStat> {
    wireFsChanged()
    const normalized = normalizeWorkspaceRelativePath(path)
    if (!normalized) {
      return { path: '/', name: '', isDirectory: true, size: 0, mtimeMs: 0, createdTs: 0 }
    }
    const parent = dirname(normalized)
    const name = basename(normalized)
    const rows = await this.listDir(workspaceRoot, parent)
    const hit = rows.find((row) => row.name === name)
    if (!hit) {
      throw new Error(`路径不存在: ${toBusinessAbsolutePath(normalized)}`)
    }
    return hit
  },

  async listDir(workspaceRoot: string, path = ''): Promise<WorkspaceFileStat[]> {
    wireFsChanged()
    const normalized = normalizeWorkspaceRelativePath(path)
    const result = await rpcForWorkspace(workspaceRoot, 'fs.list', { path: toWorkerPath(normalized) }) as {
      entries?: Array<{ name: string; dir: boolean; size: number; modifiedTs: number; createdTs?: number }>
    }
    const entries = result.entries ?? []
    // 行路径沿 n 约定带前导斜杠(如 /data/novels)——资源树节点、expandAncestors
    // 祖先回写、文件标签 id 都以该形态为键;入参则两种形态都接受。
    return entries.map((entry) => ({
      path: toBusinessAbsolutePath(joinPath(normalized, entry.name)),
      name: entry.name,
      isDirectory: entry.dir,
      size: entry.size,
      mtimeMs: entry.modifiedTs,
      createdTs: entry.createdTs ?? 0,
    }))
  },

  /**
   * 定位文件/目录(懒加载树的 reveal 模式):输入工作区内路径,
   * worker 沿路径逐段 stat 返回节点链(旁支零查找),用于「打开文件定位到目录树」。
   * 返回从根到目标的逐级 stat(不含根本身),最后一项为目标;目标不存在抛 RPC 错误。
   */
  async reveal(workspaceRoot: string, path: string): Promise<WorkspaceFileStat[]> {
    wireFsChanged()
    const normalized = normalizeWorkspaceRelativePath(path)
    const result = await rpcForWorkspace(workspaceRoot, 'fs.reveal', { path: normalized }) as {
      chain?: Array<{ name: string; dir: boolean; size: number; modifiedTs: number; createdTs?: number }>
    }
    const chain = result.chain ?? []
    const segments = normalized.split('/').filter(Boolean)
    return chain.map((entry, index) => ({
      path: toBusinessAbsolutePath(segments.slice(0, index + 1).join('/')),
      name: entry.name,
      isDirectory: entry.dir,
      size: entry.size,
      mtimeMs: entry.modifiedTs,
      createdTs: entry.createdTs ?? 0,
    }))
  },

  /**
   * 最近编辑文件(fs.recent,首页「最近编辑文件」区数据源):worker 按修改时间
   * 降序扫描整个工作区,返回至多 limit 条(limit 缺省 5,服务端钳 1..50,前端透传)。
   * path 为工作区相对 posix 路径;scanMode 标明 rg 主路径或无 rg 时的降级遍历,
   * truncated 标明候选被截断。错误处理与 fs.* 一致:RPC 错误自然上抛,由调用方提示。
   */
  async recentFiles(workspaceRoot: string, limit?: number): Promise<RecentFilesResult> {
    wireFsChanged()
    const result = await rpcForWorkspace(workspaceRoot, 'fs.recent', limit !== undefined ? { limit } : {}, {
      // 全工作区扫描属重 IO(无 rg 时降级为遍历),按本文件重 IO 约定放宽超时(对齐 fs.read/fs.copy)。
      timeoutMs: 120_000,
    }) as {
      workspace?: string
      scanMode?: string
      truncated?: boolean
      files?: Array<{ path: string; name: string; dir: boolean; size: number; modifiedTs: number; createdTs?: number }>
    }
    return {
      workspace: result.workspace ?? workspaceRoot,
      scanMode: result.scanMode === 'fallback' ? 'fallback' : 'rg',
      truncated: result.truncated === true,
      files: (result.files ?? []).map((entry) => ({
        path: entry.path,
        name: entry.name,
        dir: entry.dir === true,
        size: entry.size,
        modifiedTs: entry.modifiedTs,
        createdTs: entry.createdTs ?? 0,
      })),
    }
  },

  /**
   * 在运行 worker 的机器上打开系统文件管理器并选中目标(对标 VSCode
   * Reveal in File Explorer):Windows 资源管理器选中目标本身、macOS Finder
   * 显示定位、Linux 优先 FileManager1 选中、无实现退化打开所在目录。
   * 窗口在 worker 宿主机器上弹出(远程访问场景即 worker 所在电脑);
   * 无桌面环境(worker 无头运行)时抛 RPC 错误。
   */
  async revealInOsFileManager(workspaceRoot: string, path: string): Promise<void> {
    wireFsChanged()
    const normalized = normalizeWorkspaceRelativePath(path)
    await rpcForWorkspace(workspaceRoot, 'fs.revealInOs', { path: toWorkerPath(normalized) })
  },

  /**
   * 浏览目录(方案 B):不经 workspace 沙箱,用于「新建工作区选目录」前的逐层浏览。
   * 第一层(path 缺省)返回文件系统所有根/盘符;否则返回该绝对路径下的直接子目录。
   * 依赖运行 worker 进程的文件系统权限;无权限/路径非法时抛 RPC 错误。
   */
  async browseRoots(workerId: string): Promise<Array<{ path: string; name: string }>> {
    if (!workerId) throw new Error('尚未连接 worker')
    const result = await hubSession.rpcTo(workerId, 'fs.browse', {}) as {
      entries?: Array<{ path: string; name: string }>
    }
    return result.entries ?? []
  },

  /** 浏览某绝对路径下的直接子目录(逐层下钻)。 */
  async browseDir(workerId: string, absPath: string): Promise<Array<{ path: string; name: string }>> {
    const result = await hubSession.rpcTo(workerId, 'fs.browse', { path: absPath }) as {
      entries?: Array<{ path: string; name: string }>
    }
    return result.entries ?? []
  },

  /**
   * 浏览某绝对路径下的直接子项(目录 + 文件):fs.browse 的 `includeFiles: true` 形态,
   * 供「@ 弹窗 → 工作区外文件/文件夹选择框」渲染文件图标与能力降级判定。
   * 与 browseDir 同源(不经 workspace 沙箱,依赖 worker 进程文件系统权限),差异:
   * - 保留响应完整形态(isRoot/path/supportsFiles),不折叠为纯 entries;
   * - absPath 为空时返回文件系统根/盘符列表(isRoot=true,与 browseRoots 同源)。
   * 老 worker 忽略 includeFiles:只返回目录且无 kind/supportsFiles 字段,不报错——
   * 前端据 supportsFiles 缺失降级为纯目录选择器。
   */
  async browseDirEntries(workerId: string, absPath: string): Promise<BrowseEntriesResult> {
    const result = await hubSession.rpcTo(workerId, 'fs.browse', { path: absPath, includeFiles: true }) as {
      isRoot?: boolean
      path?: string
      entries?: Array<{ path: string; name: string; kind?: string }>
      supportsFiles?: boolean
    }
    return {
      isRoot: result.isRoot === true,
      path: typeof result.path === 'string' ? result.path : undefined,
      entries: (result.entries ?? []).map((entry) => ({
        path: entry.path,
        name: entry.name,
        kind: entry.kind === 'file' || entry.kind === 'directory' ? entry.kind : undefined,
      })),
      supportsFiles: result.supportsFiles === true,
    }
  },

  /**
   * 按机器绝对路径读取文件(文件标签页用户操作专用;worker 侧做 Raw 系列合法根校验,§5.5)。
   * 调 worker 的 fs.readRaw,应答形态与 fs.read 一致(小文件内联 base64、大文件分批)。
   * 参数同 readBytes(workspaceRoot + path),内部解析为机器绝对路径后按绝对路径读盘;
   * 越界(SANDBOX_DENIED)时经确认框放行所在目录后自动重试一次(rawAccess)。
   */
  async readBytesRaw(workspaceRoot: string, path: string): Promise<Uint8Array> {
    wireFsChanged()
    const absPath = resolveMachinePath(workspaceRoot, path)
    const workerId = workspaceRegistry.workerIdOfRoot(workspaceRoot) ?? workspaceRegistry.primaryWorkerId()
    if (!workerId) throw new Error('无法确定该文件所属 worker(工作区未注册或 worker 离线)')
    const doRead = async (): Promise<Uint8Array> => {
      // parts 每次调用局部新建:确认放行重试时不与首次失败调用的残余帧混叠
      const parts: { offset: number; data: Uint8Array }[] = []
      const result = await hubSession.rpcTo(workerId, 'fs.readRaw', { path: absPath }, {
        timeoutMs: 120_000,
        onData: (batch) => {
          for (const item of batch as FsReadResult[]) {
            if (item.base64 !== undefined) {
              parts.push({ offset: item.offset ?? 0, data: base64ToBytes(item.base64) })
            }
          }
        },
      }) as FsReadResult
      if (result.base64 !== undefined) {
        return base64ToBytes(result.base64)
      }
      if (parts.length === 0) {
        throw new Error(`读取文件失败: ${absPath}`)
      }
      parts.sort((a, b) => a.offset - b.offset)
      const total = parts.reduce((sum, part) => sum + part.data.length, 0)
      const merged = new Uint8Array(total)
      let cursor = 0
      for (const part of parts) {
        merged.set(part.data, cursor)
        cursor += part.data.length
      }
      return merged
    }
    return withRawAccessAuthorization({ workerId, path: absPath, op: 'read' }, grantRawRoot, doRead)
  },

  /** readBytesRaw 的文本包装(同 readTextFile 与 readBytes 的关系)。 */
  async readTextFileRaw(workspaceRoot: string, path: string): Promise<string> {
    return bytesToText(await this.readBytesRaw(workspaceRoot, path))
  },

  /** writeTextFileRaw 的字节版本(同 writeBytes 与 writeTextFile 的关系;越界时确认放行重试)。 */
  async writeBytesRaw(workspaceRoot: string, path: string, content: Uint8Array): Promise<void> {
    const absPath = resolveMachinePath(workspaceRoot, path)
    const workerId = workspaceRegistry.workerIdOfRoot(workspaceRoot) ?? workspaceRegistry.primaryWorkerId()
    if (!workerId) throw new Error('无法确定该文件所属 worker(工作区未注册或 worker 离线)')
    const doWrite = () => hubSession.rpcTo(workerId, 'fs.writeRaw', {
      path: absPath,
      contentBase64: bytesToBase64(content),
    }, {
      timeoutMs: 120_000,
    })
    await withRawAccessAuthorization({ workerId, path: absPath, op: 'write' }, grantRawRoot, doWrite)
  },

  /**
   * 按机器绝对路径写入文件(不经 workspace 沙箱;文件标签页用户保存专用)。
   * 调 worker 的 fs.writeRaw,应答形态与 fs.write 一致。参数同 writeTextFile。
   */
  async writeTextFileRaw(workspaceRoot: string, path: string, content: string): Promise<void> {
    await this.writeBytesRaw(workspaceRoot, path, textToBytes(content))
  },

  /**
   * 按机器绝对路径做「定位-替换」写(文件差异标签页「回滚」专用;worker fs.replaceRaw,
   * Raw 系列合法根校验 §5.5,越界经确认放行重试同 writeBytesRaw)。
   *
   * 语义 = 反向 update_file:在文件全文中行尾宽容地定位 oldContent 的**唯一**出现,
   * 原位替换为按文件主导行尾转写的 newContent(替换区间外逐字节保留,原子落盘);
   * 未找到(=该处已被其他修改)或出现多次均抛 RPC 错误,绝不按行号盲改。
   *
   * @param opts.deleteWhenEmpty 替换结果为「整个文件被替换为空」时删除文件
   *   (回滚「新建文件」变更),应答 deleted=true。
   * @returns {deleted} 是否以删除文件收尾。
   */
  async replaceTextRaw(
    workspaceRoot: string,
    path: string,
    oldContent: string,
    newContent: string,
    opts?: { deleteWhenEmpty?: boolean },
  ): Promise<{ deleted: boolean }> {
    wireFsChanged()
    const absPath = resolveMachinePath(workspaceRoot, path)
    const workerId = workspaceRegistry.workerIdOfRoot(workspaceRoot) ?? workspaceRegistry.primaryWorkerId()
    if (!workerId) throw new Error('无法确定该文件所属 worker(工作区未注册或 worker 离线)')
    const normalized = normalizeWorkspaceRelativePath(path)
    const doReplace = async (): Promise<{ deleted: boolean }> => {
      const result = await hubSession.rpcTo(workerId, 'fs.replaceRaw', {
        path: absPath,
        oldContent,
        newContent,
        ...(opts?.deleteWhenEmpty ? { deleteWhenEmpty: 'true' } : {}),
      }, {
        timeoutMs: 120_000,
      }) as { deleted?: boolean }
      const deleted = result.deleted === true
      // 回滚成功即磁盘事实变更:发领域事件让打开中的文件标签页/文件树刷新
      emitFileChanged(workspaceRoot, normalized, deleted ? 'delete' : 'modify', false)
      return { deleted }
    }
    return withRawAccessAuthorization({ workerId, path: absPath, op: 'write' }, grantRawRoot, doReplace)
  },

  /**
   * 按机器绝对路径获取文件属性(文件标签页用户操作专用;worker 侧做 Raw 系列合法根
   * 校验,越界返回 SANDBOX_DENIED)。调 worker 的 fs.statRaw,返回与 stat 同构的
   * WorkspaceFileStat。外部文件无工作区根,listDir 推导不可用,需专用 RPC 直接 stat;
   * 越界时**不**自动弹确认(存在性探测等旁路消费不构成用户意图),由读取/保存路径
   * (readBytesRaw/writeBytesRaw)统一触发确认放流。
   */
  async statRaw(workspaceRoot: string, path: string): Promise<WorkspaceFileStat> {
    const absPath = resolveMachinePath(workspaceRoot, path)
    const workerId = workspaceRegistry.workerIdOfRoot(workspaceRoot) ?? workspaceRegistry.primaryWorkerId()
    if (!workerId) throw new Error('无法确定该文件所属 worker(工作区未注册或 worker 离线)')
    const result = await hubSession.rpcTo(workerId, 'fs.statRaw', { path: absPath }) as {
      name?: string
      dir?: boolean
      size?: number
      modifiedTs?: number
      createdTs?: number
    }
    const name = result.name ?? absPath.split(/[\\/]/).pop() ?? ''
    return {
      path,
      name,
      isDirectory: result.dir === true,
      size: result.size ?? 0,
      mtimeMs: result.modifiedTs ?? 0,
      createdTs: result.createdTs ?? 0,
    }
  },
}
