/**
 * 画板 context(「任务线程统一条目与画板纯化」步骤 9 基建,纯增量)。
 *
 * 为 kind 视图提供**兄弟行访问**:KindViewProps 保持最小集(item/payload/taskId/
 * mainAgentId),视图需要同画板内其他线程条目(如 tool.result 吸收判定/结果配对/
 * 终态信号)时经 useThreadBoard() 取,而非往 props 塞 items/回调。步骤 10 分发切换
 * 时由线程渲染根挂载 Provider。
 *
 * 工具信号索引(toolIndex):由 Provider 在 items 快照换新时**单遍构建一次**
 * (toolDomain.buildToolSignalIndex),各工具调用行按 O(1) 查表消费——避免流式
 * 高频帧下每块每帧全量扫描画板(块数 × 画板大小)的渲染热点。items 仍随 value
 * 提供(兄弟行遍历语义保留),但工具域视图不应再自行扫描 items。
 *
 * 缺省 Provider 时 hook 返回空画板并 console.warn 一次(模块级 once 标记,
 * 防误用不刷屏)——兄弟行访问将不可用,但不炸渲染。
 */
import React from 'react'
import type { ThreadItem } from '@/task/threadItem'
import { buildToolSignalIndex, type ToolSignalIndex } from './toolDomain'

/** 画板上下文值(items = 当前画板内的全部线程项,按 seq 升序;toolIndex = 工具信号索引)。 */
export interface ThreadBoardValue {
  items: readonly ThreadItem[]
  toolIndex: ToolSignalIndex
}

const EMPTY_TOOL_INDEX = buildToolSignalIndex([])

const EMPTY_BOARD: ThreadBoardValue = { items: [], toolIndex: EMPTY_TOOL_INDEX }

export const ThreadBoardContext = React.createContext<ThreadBoardValue | undefined>(undefined)

let warnedNoProvider = false

/** 提供画板上下文(items 引用稳定时 context value 保持稳定)。 */
export function ThreadBoardProvider({
  items,
  children,
}: {
  items: readonly ThreadItem[]
  children: React.ReactNode
}) {
  const value = React.useMemo<ThreadBoardValue>(
    () => ({ items, toolIndex: buildToolSignalIndex(items) }),
    [items],
  )
  return <ThreadBoardContext.Provider value={value}>{children}</ThreadBoardContext.Provider>
}

/** 读取画板上下文(兄弟行访问)。缺省 Provider 返回空画板并 console.warn 一次。 */
export function useThreadBoard(): ThreadBoardValue {
  const value = React.useContext(ThreadBoardContext)
  if (value === undefined) {
    if (!warnedNoProvider) {
      warnedNoProvider = true
      // eslint-disable-next-line no-console
      console.warn(
        'useThreadBoard() 在没有 ThreadBoardProvider 的渲染树上调用,返回空画板;兄弟行访问(tool.result 吸收判定等)将不可用。',
      )
    }
    return EMPTY_BOARD
  }
  return value
}
