/**
 * 相对时间文案(任务列表/最近编辑文件等列表行的「x 分钟前」次级文案共用):
 * - 1 分钟内 → 刚刚
 * - 1 小时内 → x 分钟前
 * - 24 小时内 → x 小时前
 * - 7 天内(含)→ x 天前
 * - 超过 7 天或无效时间 → 返回 null(调用方回退到绝对时间)。
 * 未来时间(时钟偏差)按「刚刚」处理。
 */
export function formatRelativeTime(value: number | string): string | null {
  const date = new Date(value)
  if (Number.isNaN(date.getTime())) return null
  const diff = Date.now() - date.getTime()
  if (diff < 60_000) return '刚刚'
  const minutes = Math.floor(diff / 60_000)
  if (minutes < 60) return `${minutes} 分钟前`
  const hours = Math.floor(minutes / 60)
  if (hours < 24) return `${hours} 小时前`
  const days = Math.floor(hours / 24)
  if (days <= 7) return `${days} 天前`
  return null
}
