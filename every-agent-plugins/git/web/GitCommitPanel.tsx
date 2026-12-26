import React from 'react'
import { gitGateway, GitNotInitializedError, GitUnavailableError, type GitCommitFileChange } from './gitGateway'
import InlineSpinner from './InlineSpinner'
import { GitIcon } from './icons'
import { getPluginContext } from './pluginRuntime'
import { CHANGE_BADGE, formatCommitTime } from './commitViewUtils'

export interface GitCommitPanelProps {
  /** 所属工作区根(worker 机器绝对路径;git.show 落对应工作区)。 */
  workspaceRoot: string
  /** 提交完整 id。 */
  commitId: string
  /** 提交短 id(展示用)。 */
  shortId: string
  /** 提交说明(git log %s 单行)。 */
  message: string
  /** 作者名。 */
  author: string
  /** 提交时间(epoch ms)。 */
  ts: number
  /** 聚焦文件(工作区相对路径):单文件历史进入时把该文件置顶高亮。 */
  focusPath?: string
}

/**
 * Git 提交详情标签页内容:进入后按提交 id 懒加载该提交的变更文件清单(git.show)。
 * 点击文件行在主区打开 diff 标签页(allowRestore=true 显示「恢复此版本」)。
 * 由 GitHistoryPanel 点击提交行打开(独立标签页;同一提交复用同一标签,不同提交各占一个)。
 */
export default function GitCommitPanel({ workspaceRoot, commitId, shortId, message, author, ts, focusPath }: GitCommitPanelProps) {
  const ctx = getPluginContext()
  const [files, setFiles] = React.useState<GitCommitFileChange[] | null>(null)
  const [loading, setLoading] = React.useState(true)
  const [error, setError] = React.useState('')

  React.useEffect(() => {
    let cancelled = false
    setLoading(true)
    setError('')
    setFiles(null)
    gitGateway.showCommit(workspaceRoot, commitId)
      .then((result) => {
        if (cancelled) return
        setFiles(result.files)
      })
      .catch((loadError) => {
        if (cancelled) return
        if (loadError instanceof GitNotInitializedError) {
          setError('此工作区不是 Git 仓库')
        } else if (loadError instanceof GitUnavailableError) {
          // git 不可用(UNAVAILABLE):内联展示友好文案(本就静默,不弹 toast)。
          setError('Git 不可用:未找到 git 可执行文件(如不需要 Git,可在「扩展」面板禁用 Git 插件)')
        } else {
          setError(loadError instanceof Error ? loadError.message : String(loadError))
        }
      })
      .finally(() => {
        if (!cancelled) setLoading(false)
      })
    return () => {
      cancelled = true
    }
  }, [workspaceRoot, commitId])

  /** 打开某变更文件的 diff 标签(仅 Git 历史提交详情,allowRestore=true 显示「恢复此版本」)。 */
  const handleOpenFileDiff = React.useCallback((file: GitCommitFileChange) => {
    if (file.binary) return
    const slashIndex = file.path.lastIndexOf('/')
    const fileName = slashIndex >= 0 ? file.path.slice(slashIndex + 1) : file.path
    ctx.ui.openDiffTab({
      filePath: file.path,
      fileName,
      changeType: file.changeType,
      beforeContent: file.beforeContent ?? '',
      afterContent: file.afterContent ?? '',
      workspaceRoot,
      title: `Git ${shortId}: ${file.path}`,
      binary: file.binary,
      allowRestore: true,
    })
  }, [ctx, workspaceRoot, shortId])

  /** 排序:聚焦文件置顶,其余保持提交内直观顺序。 */
  const sortedFiles = React.useMemo((): GitCommitFileChange[] => {
    if (!files) return []
    if (!focusPath) return files
    const focused = files.filter((f) => f.path === focusPath)
    const rest = files.filter((f) => f.path !== focusPath)
    return [...focused, ...rest]
  }, [files, focusPath])

  const displayShortId = shortId || commitId.slice(0, 8)

  return (
    <div style={panelStyle}>
      <div style={headerStyle}>
        <span style={headerIconStyle}><GitIcon size={15} /></span>
        <span style={headerTitleStyle} title={message || commitId}>{message || '(无提交说明)'}</span>
        <span style={headerShortIdStyle} title={commitId}>{displayShortId}</span>
      </div>
      <div style={metaStyle}>
        {[author, formatCommitTime(ts)].filter(Boolean).join(' · ')}
      </div>
      {loading ? (
        <div style={statusStyle}>
          <InlineSpinner size={14} color="currentColor" trackColor="transparent" />
          正在加载变更文件…
        </div>
      ) : error ? (
        <div style={statusStyle}>{error}</div>
      ) : sortedFiles.length === 0 ? (
        <div style={statusStyle}>该提交没有文件变更。</div>
      ) : (
        <>
          <div style={sectionTitleStyle}>变更文件({sortedFiles.length})</div>
          <div style={listStyle}>
            {sortedFiles.map((file) => {
              const badge = CHANGE_BADGE[file.changeType]
              const isFocus = Boolean(focusPath && file.path === focusPath)
              const disabled = file.binary
              return (
                <div
                  key={file.path}
                  style={{ ...fileRowStyle, ...(isFocus ? fileRowFocusStyle : null) }}
                  title={
                    disabled
                      ? '二进制文件'
                      : `查看 ${file.path} 的变更(点击打开 diff)`
                  }
                  onClick={() => !disabled && handleOpenFileDiff(file)}
                >
                  <span style={{ ...fileBadgeStyle, background: badge.tone }}>{badge.letter}</span>
                  <span style={filePathStyle}>{file.path}</span>
                  {isFocus ? <span style={focusTagStyle}>当前文件</span> : null}
                  {disabled ? <span style={binaryTagStyle}>二进制</span> : null}
                </div>
              )
            })}
          </div>
        </>
      )}
    </div>
  )
}

const panelStyle: React.CSSProperties = {
  display: 'flex',
  flexDirection: 'column',
  height: '100%',
  minWidth: 0,
  minHeight: 0,
  background: 'var(--bg-primary)',
}

const headerStyle: React.CSSProperties = {
  display: 'flex',
  alignItems: 'center',
  gap: 8,
  flexShrink: 0,
  padding: '10px 12px 4px',
}

const headerIconStyle: React.CSSProperties = {
  display: 'inline-flex',
  alignItems: 'center',
  color: 'var(--text-muted)',
  flexShrink: 0,
}

const headerTitleStyle: React.CSSProperties = {
  fontSize: 'var(--text-sm)',
  fontWeight: 700,
  color: 'var(--text-primary)',
  overflow: 'hidden',
  textOverflow: 'ellipsis',
  whiteSpace: 'nowrap',
  minWidth: 0,
  flex: 1,
}

const headerShortIdStyle: React.CSSProperties = {
  flexShrink: 0,
  fontSize: 'var(--text-xs)',
  fontFamily: '"Cascadia Code", "Fira Code", Consolas, monospace',
  color: 'var(--accent-blue)',
  fontWeight: 600,
}

const metaStyle: React.CSSProperties = {
  flexShrink: 0,
  padding: '0 12px 8px 35px',
  fontSize: 'var(--text-xs)',
  color: 'var(--text-muted)',
  borderBottom: '1px solid var(--border-light)',
}

const statusStyle: React.CSSProperties = {
  display: 'inline-flex',
  alignItems: 'center',
  gap: 8,
  padding: '12px 14px',
  fontSize: 'var(--text-xs)',
  color: 'var(--text-muted)',
}

const sectionTitleStyle: React.CSSProperties = {
  flexShrink: 0,
  padding: '8px 14px 2px',
  fontSize: 'var(--text-xs)',
  fontWeight: 700,
  color: 'var(--text-secondary)',
}

const listStyle: React.CSSProperties = {
  flex: 1,
  minHeight: 0,
  overflowY: 'auto',
  display: 'flex',
  flexDirection: 'column',
  padding: '2px 14px 8px',
}

const fileRowStyle: React.CSSProperties = {
  display: 'flex',
  alignItems: 'center',
  gap: 8,
  padding: '4px 8px',
  fontSize: 'var(--text-xs)',
  minWidth: 0,
  borderRadius: 'var(--radius-sm)',
  cursor: 'pointer',
}

const fileRowFocusStyle: React.CSSProperties = {
  background: 'var(--accent-blue-dim)',
}

const fileBadgeStyle: React.CSSProperties = {
  display: 'inline-flex',
  alignItems: 'center',
  justifyContent: 'center',
  width: 16,
  height: 16,
  borderRadius: 3,
  fontSize: 11,
  fontWeight: 700,
  color: '#fff',
  flexShrink: 0,
}

const filePathStyle: React.CSSProperties = {
  flex: 1,
  minWidth: 0,
  overflow: 'hidden',
  textOverflow: 'ellipsis',
  whiteSpace: 'nowrap',
  color: 'var(--text-primary)',
  fontFamily: '"Cascadia Code", "Fira Code", Consolas, monospace',
}

const focusTagStyle: React.CSSProperties = {
  flexShrink: 0,
  fontSize: 11,
  color: 'var(--accent-blue)',
  fontWeight: 700,
}

const binaryTagStyle: React.CSSProperties = {
  flexShrink: 0,
  fontSize: 11,
  color: 'var(--text-muted)',
}
