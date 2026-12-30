/**
 * Git 提交视图共享工具（历史面板 GitHistoryPanel / 提交详情面板 GitCommitPanel /
 * 侧边栏 GitSidebarPanel 的历史折叠区共用）。
 */

import type { PluginContext } from '@everyagent/plugin-api'
import { normalizeWorkspaceRelativePath } from './pathUtils'

import type { GitCommitFileChange } from './gitGateway'

/** 变更状态徽标(对齐 SCM 面板配色)。 */
export const CHANGE_BADGE: Record<GitCommitFileChange['changeType'], { letter: string; tone: string; label: string }> = {
  created: { letter: 'A', tone: 'var(--accent-green)', label: '新增' },
  updated: { letter: 'M', tone: 'var(--accent-yellow, #d7a000)', label: '修改' },
  deleted: { letter: 'D', tone: 'var(--accent-red)', label: '删除' },
}

/** 提交时间格式化(yyyy-MM-dd HH:mm)。 */
export function formatCommitTime(ts: number): string {
  if (!ts || Number.isNaN(ts)) return ''
  const date = new Date(ts)
  const pad = (num: number) => String(num).padStart(2, '0')
  const year = date.getFullYear()
  const month = pad(date.getMonth() + 1)
  const day = pad(date.getDate())
  const hours = pad(date.getHours())
  const minutes = pad(date.getMinutes())
  return `${year}-${month}-${day} ${hours}:${minutes}`
}

/**
 * 打开提交详情标签页(git-commit):展示该提交的变更文件清单,点击文件再开 diff。
 * 历史面板提交行与侧边栏「Git 历史」折叠区提交行共用此入口。
 * 稳定去重键 = 工作区根 + 提交 id(重复点击同一提交 = 聚焦既有标签,不重复开);
 * focusPath(单文件历史聚焦文件,工作区相对)给出时详情内把该文件置顶高亮。
 */
export function openGitCommitTab(
  ui: PluginContext['ui'],
  workspaceRoot: string,
  commit: { id: string; shortId?: string; author?: string; email?: string; ts: number; message: string },
  focusPath?: string,
): void {
  const shortId = commit.shortId || commit.id.slice(0, 8)
  ui.openTab(
    'git-commit',
    {
      id: `${workspaceRoot}::${commit.id}`,
      workspaceRoot,
      commit: commit.id,
      shortId,
      message: commit.message || '',
      author: commit.author || '',
      ts: String(commit.ts || 0),
      ...(focusPath ? { focusPath: normalizeWorkspaceRelativePath(focusPath) } : {}),
    },
    `Git ${shortId}: ${commit.message || '(无提交说明)'}`,
  )
}

