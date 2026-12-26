/**
 * Git 提交视图共享工具（历史面板 GitHistoryPanel 与提交详情面板 GitCommitPanel 共用）。
 */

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
