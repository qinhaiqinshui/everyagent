/**
 * 轮详情（纯视图）：渲染父层从「单一线程真相源 items」切出的该轮过程切片。
 *
 * 不再自行 fetch / 建 folder / 轮询——切片由父层(TaskRoundsPanel)对 items **单遍**
 * 构建(sliceExpandedRounds,agent 过滤同期完成),本组件只负责渲染与加载指示。
 *
 * 切片口径(父层 sliceExpandedRounds,seq 区间比较 `startSeq < seq <= endSeq`):
 * - 起始端点(seq=startSeq 的 user.message)不包含:外层 TaskRoundsPanel 已渲染 user 气泡。
 * - 终止端点(seq=endSeq 的最终回复)包含:展开态要展示带 thinking/reasoning 的最终回复。
 *
 * 渲染性能:本组件为 memo 化渲染链的一环——切片由折叠器不可变引用纪律保证行级
 * 失效粒度(TaskThread 内 KindViewRow 按 item 引用 bail out),切片重建只重渲染
 * 实际变化的行为。
 */
import React from 'react'
import type { RoundSummary } from '@/task/types'
import type { ThreadItem } from '@/task/threadItem'
import { InlineSpinner } from '@/components/shared/ui'
import TaskThread from './TaskThread'

export interface RoundDetailProps {
  /** 该轮摘要（rounds.jsonl 行;仅 loading 文案取 round.index）。 */
  round: RoundSummary
  /** 该轮过程切片(父层 sliceExpandedRounds 产出;含 agent 过滤结果)。 */
  slice: ThreadItem[]
  /** 任务 ID。 */
  taskId: string
  /** 是否仍在生成（驱动 TaskThread 底部运行状态横幅）。 */
  isGenerating?: boolean
  /** 主 agent 稳定 Id（渲染层消费 agentId 区分子 agent 输入；透传给 TaskThread）。 */
  mainAgentId?: string
  /** 外部正在一次性拉取该轮区间（显示加载提示）。 */
  loading?: boolean
}

/** 加载指示延迟展示阈值(ms):本地 worker / 缓存命中时轮内容几十毫秒内即达,立即渲染
 *  指示块会在内容到达前闪现一帧大空盒再被内容顶掉(首次展开的「闪烁」),短加载不显示指示器。 */
const LOADING_HINT_DELAY_MS = 200

export default function RoundDetail({
  round,
  slice,
  taskId,
  isGenerating = false,
  mainAgentId = '',
  loading = false,
}: RoundDetailProps): React.ReactNode {
  /** 延迟加载指示:loading 持续超过阈值才显示;内容优先——分页续拉(loading 中)已有
   *  内容照常渲染,不再被加载块整体顶掉(旧版滚动续拉也会闪一下,同根因)。 */
  const [showLoading, setShowLoading] = React.useState(false)
  React.useEffect(() => {
    if (!loading) {
      setShowLoading(false)
      return
    }
    const timer = window.setTimeout(() => setShowLoading(true), LOADING_HINT_DELAY_MS)
    return () => window.clearTimeout(timer)
  }, [loading])

  return (
    <div className="nagent-round-detail nagent-round-collapse__process">
      {slice.length > 0 ? (
        <TaskThread taskId={taskId} items={slice} isGenerating={isGenerating} mainAgentId={mainAgentId} />
      ) : showLoading ? (
        <div className="nagent-round-detail__loading" role="status">
          <InlineSpinner size={14} />
          <span>正在加载第 {round.index} 轮过程内容…</span>
        </div>
      ) : null}
    </div>
  )
}
