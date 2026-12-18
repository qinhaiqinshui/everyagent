import { describe, expect, it } from 'vitest'

/**
 * formatRelativeTime 相对时间文案(从 TasksPanel 抽出的共享工具;任务列表行与
 * 首页「最近编辑文件」区共用):钉住各档位边界与回退语义。
 * 基准取调用时的真实 Date.now()(函数内部即以当前时钟为基准,固定历史时间戳会
 * 落进「超过 7 天 → null」档)。
 */
import { formatRelativeTime } from './formatRelativeTime'

describe('formatRelativeTime', () => {
  it('1 分钟内 → 刚刚(含未来时间的时钟偏差)', () => {
    const now = Date.now()
    expect(formatRelativeTime(now - 59_000)).toBe('刚刚')
    expect(formatRelativeTime(now)).toBe('刚刚')
    expect(formatRelativeTime(now + 60_000)).toBe('刚刚')
  })

  it('1 小时内 → x 分钟前', () => {
    const now = Date.now()
    expect(formatRelativeTime(now - 60_000)).toBe('1 分钟前')
    expect(formatRelativeTime(now - 3 * 60_000)).toBe('3 分钟前')
    expect(formatRelativeTime(now - 59 * 60_000)).toBe('59 分钟前')
  })

  it('24 小时内 → x 小时前', () => {
    const now = Date.now()
    expect(formatRelativeTime(now - 60 * 60_000)).toBe('1 小时前')
    expect(formatRelativeTime(now - 5 * 60 * 60_000)).toBe('5 小时前')
    expect(formatRelativeTime(now - 23 * 60 * 60_000)).toBe('23 小时前')
  })

  it('7 天内(含)→ x 天前', () => {
    const now = Date.now()
    expect(formatRelativeTime(now - 24 * 60 * 60_000)).toBe('1 天前')
    expect(formatRelativeTime(now - 7 * 24 * 60 * 60_000)).toBe('7 天前')
  })

  it('超过 7 天 → null(调用方回退绝对时间)', () => {
    expect(formatRelativeTime(Date.now() - 8 * 24 * 60 * 60_000)).toBeNull()
  })

  it('无效时间 → null', () => {
    expect(formatRelativeTime('not-a-date')).toBeNull()
    expect(formatRelativeTime(Number.NaN)).toBeNull()
  })
})
