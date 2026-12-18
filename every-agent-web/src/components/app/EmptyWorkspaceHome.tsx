/**
 * 空工作区首页(主界面标签页全关后的空白页)。
 *
 * 从 Layout.tsx 内联组件原样迁出(职责不变:品牌区双击新建任务 + 「开始」区快捷入口),
 * 新增「最近编辑文件」区域(RecentFilesSection):数据来自 workspaceGateway.recentFiles
 * (fs.recent,worker 按修改时间降序扫描,后端已遵守 .gitignore),展示最近活动工作区的
 * 至多 5 个文件;点击行经 WorkspaceShellContext.openGlobalFileTab 打开文件标签页。
 *
 * 工作区落点与侧栏/任务面板同口径:workspaceRegistry 合并视图按最后活动倒序取首个
 * (mostRecentWorkspaceRoot,跳过 missing 条目)。注册表尚未就绪(current 为 null)或
 * 无可用工作区时整个区域不渲染——首页在启动早期(连接建立前)不显示本区域,注册表
 * 到位后经 subscribe 回调自动出现。
 *
 * 刷新策略:工作区根就绪/变化时拉取一次;订阅 fs.changed 领域事件
 * (WORKSPACE_FILE_CHANGED)按工作区过滤后 800ms 防抖后台刷新(不重置骨架,
 * 保持现有内容静默更新);卸载取消订阅与防抖定时器。
 */
import React from 'react'
import { BrandMark } from '@/components/shared/BrandLoadingBlock'
import EmptyWorkspaceQuickStart from '@/components/app/EmptyWorkspaceQuickStart'
import { useWorkspaceShell } from '@/components/app/WorkspaceShellContext'
import { workspaceRegistry, mostRecentWorkspaceRoot } from '@/hub/workspaceRegistry'
import { domainEventBus, DOMAIN_EVENTS } from '@/events/eventBus'
import { workspaceGateway, type RecentFileEntry } from '@/platform/fs/workspaceGateway'
import { toBusinessAbsolutePath } from '@/platform/fs/pathUtils'
import { formatRelativeTime } from '@/utils/formatRelativeTime'

/** 最多展示的文件条数(与 fs.recent 服务端默认一致)。 */
const RECENT_FILES_LIMIT = 5
/** fs.changed 风暴的防抖窗口:编辑器保存、批量写入合并为一次拉取。 */
const RECENT_FILES_REFRESH_DEBOUNCE_MS = 800

/**
 * 空工作区首页。
 * 布局:安全居中列——品牌区(双击新建任务)→「开始」小标题 → 快捷入口卡片 → 最近编辑文件。
 * 外层为滚动容器,内容列 margin:auto 实现安全垂直居中:视口足够时内容居中;
 * 内容超高(含最近编辑文件 5 行)时退化为顶对齐 + 整体可滚动,logo 与列表
 * 永不裁切(传统 justify-content:center 溢出时会向上下双向裁切,且不可滚动)。
 * 纵向 gap/padding 用 clamp 随视口高度收放:矮窗口收紧呼吸感,优先保内容完整。
 */
export default function EmptyWorkspaceHome({ onNewTask }: { onNewTask: () => void }) {
  return (
    <div style={emptyWorkspaceScrollStyle}>
      <div style={homeColumnStyle}>
        <div
          role="button"
          tabIndex={0}
          title="双击新建任务"
          onDoubleClick={onNewTask}
          onKeyDown={(e) => {
            if (e.key === 'Enter') {
              e.preventDefault()
              onNewTask()
            }
          }}
          style={emptyWorkspaceBrandMarkHitStyle}
        >
          <BrandMark size={108} animated={false} />
        </div>
        {/* 「开始」区小标题(VSCode 欢迎页风格):复用 emptyWorkspaceHintStyle,仅清掉默认段落边距。 */}
        <p style={{ ...emptyWorkspaceHintStyle, margin: 0 }}>开始</p>
        {/* 冷启动快捷入口(新建任务/新建工作区/添加模型配置/导入 skill):纯导航,跳到对应页面再操作。 */}
        <EmptyWorkspaceQuickStart />
        {/* 最近编辑文件:最近活动工作区的至多 5 个文件,点击打开文件标签页。 */}
        <RecentFilesSection />
      </div>
    </div>
  )
}

/**
 * 最近编辑文件区域。
 *
 * 渲染条件:workspaceRegistry 就绪且存在可用(非 missing)工作区;否则返回 null
 * (区域整体不出现,首页保持纯「开始」区)。文件条目数据总是相对「当前最近活动
 * 工作区」——注册表变化导致最近活动工作区切换时,本组件随之重新拉取。
 */
export function RecentFilesSection() {
  const { openGlobalFileTab } = useWorkspaceShell()
  /** 注册表快照(null = 尚未就绪);订阅模式与 TasksPanel 相同(subscribe 立即回调 + 后续推送)。 */
  const [registry, setRegistry] = React.useState(workspaceRegistry.current)
  const [files, setFiles] = React.useState<RecentFileEntry[] | null>(null)
  const [loading, setLoading] = React.useState(true)
  const [error, setError] = React.useState<string | null>(null)
  /** 失败后手动重试的触发号:bump 触发拉取 effect 重跑。 */
  const [retryToken, setRetryToken] = React.useState(0)

  React.useEffect(() => workspaceRegistry.subscribe(setRegistry), [])

  /** 最近活动工作区根(跳过 missing);注册表未就绪或无可用工作区时为 null。 */
  const workspaceRoot = React.useMemo(
    () => (registry ? mostRecentWorkspaceRoot(registry.workspaces) : null),
    [registry],
  )

  React.useEffect(() => {
    if (!workspaceRoot) return
    let cancelled = false
    let debounceTimer: ReturnType<typeof setTimeout> | null = null
    const load = async () => {
      try {
        const result = await workspaceGateway.recentFiles(workspaceRoot, RECENT_FILES_LIMIT)
        if (cancelled) return
        setFiles(result.files)
        setError(null)
      } catch (loadError) {
        if (cancelled) return
        // 与 fs.* 调用方约定一致:错误由本区域自行提示(文案 + 重试),不上抛。
        setError(loadError instanceof Error ? loadError.message : String(loadError))
      } finally {
        if (!cancelled) setLoading(false)
      }
    }
    // fs.changed 按工作区过滤后防抖:骨架只在首次拉取展示,后台刷新静默替换内容。
    const unsubscribe = domainEventBus.subscribe(DOMAIN_EVENTS.WORKSPACE_FILE_CHANGED, (payload) => {
      if (payload.workspaceRoot !== workspaceRoot) return
      if (debounceTimer) clearTimeout(debounceTimer)
      debounceTimer = setTimeout(() => {
        debounceTimer = null
        void load()
      }, RECENT_FILES_REFRESH_DEBOUNCE_MS)
    })
    void load()
    return () => {
      cancelled = true
      if (debounceTimer) clearTimeout(debounceTimer)
      unsubscribe()
    }
  }, [workspaceRoot, retryToken])

  // 注册表未就绪 / 无可用工作区:整个区域不渲染(友好降级,首页不出现空壳)。
  if (!workspaceRoot) return null

  const handleOpen = (entry: RecentFileEntry) => {
    // 文件标签页/网关的既有口径是业务绝对形态(工作区相对路径带前导 /),与文件树一致。
    openGlobalFileTab({ workspaceRoot, filePath: toBusinessAbsolutePath(entry.path) })
  }

  return (
    <div style={sectionStyle}>
      <p style={sectionTitleStyle}>最近编辑文件</p>
      {loading ? (
        <div style={listStyle} aria-label="正在加载最近编辑的文件">
          {[0, 1, 2].map((index) => (
            <div key={index} style={skeletonRowStyle} />
          ))}
        </div>
      ) : error ? (
        <div style={listStyle}>
          <div style={statusRowStyle}>
            <span style={statusTextStyle}>加载失败:{error}</span>
            <button type="button" style={retryButtonStyle} onClick={() => setRetryToken((token) => token + 1)}>
              重试
            </button>
          </div>
        </div>
      ) : files !== null && files.length === 0 ? (
        <div style={listStyle}>
          <div style={statusRowStyle}>
            <span style={statusTextStyle}>暂无最近编辑的文件</span>
          </div>
        </div>
      ) : files !== null && files.length > 0 ? (
        <div style={listStyle}>
          {files.map((entry) => (
            <RecentFileRow key={entry.path} entry={entry} onOpen={() => handleOpen(entry)} />
          ))}
        </div>
      ) : null}
    </div>
  )
}

/**
 * 单条最近文件行(交互/hover 模式与 QuickStartCard 同源:整行可点,内联样式无
 * :hover,用局部 state 控制 hover/focus 背景)。主文案文件名,次级文案相对路径
 * (过长省略,title 带完整路径),右侧相对更新时间。
 */
function RecentFileRow({ entry, onOpen }: { entry: RecentFileEntry; onOpen: () => void }) {
  const [hovered, setHovered] = React.useState(false)
  const relative = formatRelativeTime(entry.modifiedTs)
  const relativeText = relative ?? new Date(entry.modifiedTs).toLocaleString()
  return (
    <button
      type="button"
      title={entry.path}
      style={{ ...rowStyle, background: hovered ? 'var(--bg-hover)' : 'transparent' }}
      onMouseEnter={() => setHovered(true)}
      onMouseLeave={() => setHovered(false)}
      onFocus={() => setHovered(true)}
      onBlur={() => setHovered(false)}
      onClick={onOpen}
    >
      <span style={rowMainStyle}>
        <span style={rowNameStyle}>{entry.name}</span>
        <span style={rowPathStyle}>{entry.path}</span>
      </span>
      <span style={rowTimeStyle}>{relativeText}</span>
    </button>
  )
}

// ---- 样式(全部走 ui-tokens 令牌;卡片/列表与 EmptyWorkspaceQuickStart 同源) ----

/**
 * 外层滚动容器:标签页 body 是固定高度的行向 flex,首页内容(logo→快捷卡片→最近
 * 文件 5 行)在矮窗口下会超过视口高度——此容器负责整体纵向滚动,minHeight:0 保证
 * flex item 可收缩触发滚动。padding 放在内层内容列,滚动条贴容器边缘更自然。
 */
const emptyWorkspaceScrollStyle: React.CSSProperties = {
  flex: 1,
  minWidth: 0,
  minHeight: 0,
  overflowY: 'auto',
  display: 'flex',
  flexDirection: 'column',
}

/**
 * 内容列:安全垂直居中(margin:auto 在 flex 主轴吸收剩余空间)——空间足够时内容
 * 居中;内容超高时 auto margin 归零、自动退化为顶对齐,配合外层滚动容器整列可达,
 * logo 与最近文件列表永不裁切。纵向 gap/padding 用 clamp 随视口高度收放(矮窗口
 * 收紧呼吸感、优先保内容完整),水平 padding 恒定。
 */
const homeColumnStyle: React.CSSProperties = {
  margin: 'auto',
  width: '100%',
  maxWidth: '100%',
  boxSizing: 'border-box',
  display: 'flex',
  flexDirection: 'column',
  alignItems: 'center',
  gap: 'clamp(12px, 2.2vh, 18px)',
  padding: 'clamp(16px, 4vh, 28px) 28px',
}

const emptyWorkspaceBrandMarkHitStyle: React.CSSProperties = {
  display: 'inline-flex',
  borderRadius: 28,
  padding: 6,
  cursor: 'pointer',
  userSelect: 'none',
}

const emptyWorkspaceHintStyle: React.CSSProperties = {
  fontSize: 'var(--text-sm)',
  color: 'var(--text-muted)',
  letterSpacing: 0.2,
}

const sectionStyle: React.CSSProperties = {
  display: 'flex',
  flexDirection: 'column',
  gap: 8,
  width: '100%',
  maxWidth: 480,
  minWidth: 0,
}

const sectionTitleStyle: React.CSSProperties = {
  margin: 0,
  fontSize: 'var(--text-sm)',
  color: 'var(--text-muted)',
  letterSpacing: 0.2,
}

/** 列表容器:与 QuickStartCard 列表同源(纵向、同 maxWidth、窄屏可收窄)。 */
const listStyle: React.CSSProperties = {
  display: 'flex',
  flexDirection: 'column',
  gap: 6,
  width: '100%',
  minWidth: 0,
}

const rowStyle: React.CSSProperties = {
  display: 'flex',
  alignItems: 'center',
  gap: 12,
  width: '100%',
  padding: '7px 12px',
  border: '1px solid var(--border)',
  borderRadius: 'var(--radius-md)',
  fontFamily: 'inherit',
  fontSize: 'var(--text-sm)',
  textAlign: 'left',
  cursor: 'pointer',
  transition: 'background 120ms ease',
}

const rowMainStyle: React.CSSProperties = {
  display: 'flex',
  flexDirection: 'column',
  gap: 2,
  flex: 1,
  minWidth: 0,
}

const rowNameStyle: React.CSSProperties = {
  fontSize: 'var(--text-sm)',
  fontWeight: 600,
  color: 'var(--text-primary)',
  lineHeight: 1.4,
  overflow: 'hidden',
  textOverflow: 'ellipsis',
  whiteSpace: 'nowrap',
}

const rowPathStyle: React.CSSProperties = {
  fontSize: 'var(--text-xs)',
  color: 'var(--text-muted)',
  lineHeight: 1.5,
  overflow: 'hidden',
  textOverflow: 'ellipsis',
  whiteSpace: 'nowrap',
}

const rowTimeStyle: React.CSSProperties = {
  fontSize: 'var(--text-xs)',
  color: 'var(--text-muted)',
  flexShrink: 0,
}

const statusRowStyle: React.CSSProperties = {
  display: 'flex',
  alignItems: 'center',
  gap: 10,
  width: '100%',
  padding: '10px 12px',
  border: '1px solid var(--border)',
  borderRadius: 'var(--radius-md)',
}

const statusTextStyle: React.CSSProperties = {
  fontSize: 'var(--text-sm)',
  color: 'var(--text-muted)',
  flex: 1,
  minWidth: 0,
  overflow: 'hidden',
  textOverflow: 'ellipsis',
  whiteSpace: 'nowrap',
}

const retryButtonStyle: React.CSSProperties = {
  flexShrink: 0,
  padding: '4px 12px',
  border: '1px solid var(--border)',
  borderRadius: 'var(--radius-md)',
  background: 'transparent',
  fontFamily: 'inherit',
  fontSize: 'var(--text-sm)',
  color: 'var(--text-primary)',
  cursor: 'pointer',
}

const skeletonRowStyle: React.CSSProperties = {
  width: '100%',
  height: 44,
  border: '1px solid var(--border)',
  borderRadius: 'var(--radius-md)',
  background: 'var(--bg-secondary, transparent)',
}
