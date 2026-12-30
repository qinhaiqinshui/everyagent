/**
 * 渲染层 tool 域共享模块(「任务线程统一条目与画板纯化」步骤 10)。
 *
 * 工具配对(tool.result 被 message 下发块按 callId 吸收)归渲染层,核心折叠器与
 * 画板切片零知识。配对索引经 {@link buildToolSignalIndex} **每画板每帧构建一次**
 * (ThreadBoardProvider useMemo),各调用行视图按 O(1) 查表消费——历史上每块每帧
 * 全量扫描 items(块数 × 画板大小),流式高频帧下是任务页的主要渲染热点之一。
 *
 * - `resultsFor(toolCalls, index)`:message 视图批壳用——按 callId 查首达 tool.result
 *   载荷(未到 → null,与 toolCalls 对位;同 callId 多条结果首达优先,与旧
 *   buildToolMaps 的 toolResultById 语义一致)。
 * - `absorbedIntoMessage(item, index)`:tool.result 视图用——该 callId 出现在任一
 *   message 下发 toolCalls → true(视图 return null 不重复渲染);孤儿 → false
 *   (独立兜底不丢)。
 * - `detailOfCall/detailOfOrphan`:ThreadItem 载荷 → AggregatedToolDetail
 *   (per-tool 美化视图的唯一输入,参数/结果/状态聚合在一处)。
 * - `interruptedAfterMessage(item, index, mainAgentId)`:批中断的**可见终态信号**判定
 *   (从简,不做订阅):画板内存在 seq 更晚的 `cancelled`(任务级取消)或同 agent 的
 *   `error` → 该 message 之后未完成的调用按中断灰显(已 started「执行中被中断」/
 *   未 started「未执行」)。只看已在画板的信号,不依赖台账订阅。
 */
import type { LLMToolCall } from '@/types'
import type { ThreadItem, ToolResultPayload } from '@/task/threadItem'
import type { AggregatedToolDetail } from '@/components/task/toolViews/types'
import { buildDetailFromCall } from '@/components/task/toolViews/helpers'
import { compareSeq } from '@/task/eventFolder'

/**
 * 画板工具信号索引(由 buildToolSignalIndex 从 items 单遍构建,引用随 items 快照
 * 换新——帧内查表 O(1),帧间换引用不跨帧缓存)。
 */
export interface ToolSignalIndex {
  /** callId → 首达 tool.result 载荷(同 callId 多条首达优先)。 */
  readonly resultByCallId: ReadonlyMap<string, ToolResultPayload>
  /** 已被某 message 下发块吸收的 callId 集合(下发 toolCalls 逐 id 登记)。 */
  readonly absorbedCallIds: ReadonlySet<string>
  /** 最新任务级 cancelled 的 seq(无则 null;多次取消取最大)。 */
  readonly cancelledSeq: string | null
  /** agentKey(归一 mainAgentId)→ 最新同 agent error 的 seq(多次取最大)。 */
  readonly errorSeqByAgent: ReadonlyMap<string, string>
}

/**
 * 单遍扫描 items 构建工具信号索引(O(画板大小);调用方 = ThreadBoardProvider,
 * 每次 items 快照换新时重建一次,各调用行只做查表)。
 */
export function buildToolSignalIndex(items: readonly ThreadItem[], mainAgentId = ''): ToolSignalIndex {
  const resultByCallId = new Map<string, ToolResultPayload>()
  const absorbedCallIds = new Set<string>()
  let cancelledSeq: string | null = null
  const errorSeqByAgent = new Map<string, string>()
  for (const item of items) {
    if (item.kind === 'tool.result') {
      const payload = item.payload as ToolResultPayload | undefined
      const callId = payload?.callId?.trim()
      if (callId && payload && !resultByCallId.has(callId)) {
        resultByCallId.set(callId, payload)
      }
      continue
    }
    if (item.kind === 'message') {
      const toolCalls = (item.payload as { toolCalls?: LLMToolCall[] } | undefined)?.toolCalls
      if (toolCalls) {
        for (const call of toolCalls) {
          if (call.id) absorbedCallIds.add(call.id)
        }
      }
      continue
    }
    if (item.kind === 'cancelled') {
      if (cancelledSeq == null || compareSeq(item.seq, cancelledSeq) > 0) cancelledSeq = item.seq
      continue
    }
    if (item.kind === 'error') {
      const agentKey = item.agentId || mainAgentId
      const prev = errorSeqByAgent.get(agentKey)
      if (prev == null || compareSeq(item.seq, prev) > 0) errorSeqByAgent.set(agentKey, item.seq)
    }
  }
  return { resultByCallId, absorbedCallIds, cancelledSeq, errorSeqByAgent }
}

/**
 * message 视图批壳的按位结果配对:results[i] 与 toolCalls[i] 对位
 * (callId 配对到的 tool.result 载荷;结果未到 → null)。
 */
export function resultsFor(
  toolCalls: readonly LLMToolCall[],
  index: ToolSignalIndex,
): (ToolResultPayload | null)[] {
  return toolCalls.map((call) => index.resultByCallId.get(call.id) ?? null)
}

/**
 * 该 tool.result 线程项是否已被某 message 下发块吸收(按 callId 查吸收集)。
 * true → tool.result 视图 return null(不重复渲染);false → 孤儿独立兜底。
 */
export function absorbedIntoMessage(item: ThreadItem, index: ToolSignalIndex): boolean {
  const callId = (item.payload as ToolResultPayload | undefined)?.callId?.trim()
  if (!callId) return false
  return index.absorbedCallIds.has(callId)
}

/** 批壳调用行的展示详情:下发 call 为锚点 + 配对到的结果载荷(未到 null)。 */
export function detailOfCall(
  call: LLMToolCall,
  result: ToolResultPayload | null,
): AggregatedToolDetail {
  return buildDetailFromCall(call, result)
}

/** 孤儿 tool.result 的展示详情:无下发锚点,参数不可回填,结果/状态/工具名取载荷。 */
export function detailOfOrphan(payload: ToolResultPayload): AggregatedToolDetail {
  return buildDetailFromCall(
    { id: payload.callId, function: { name: payload.toolName?.trim() || '工具', arguments: '' } },
    payload,
  )
}

/**
 * 批中断的可见终态信号:画板内存在 seq 晚于该 message 的 `cancelled`(任务级)
 * 或同 agent(归一 mainAgentId)的 `error`(查索引最大 seq 即等价于存在性判定)。
 * 只影响该批中**无结果**的调用行展示。
 */
export function interruptedAfterMessage(
  item: ThreadItem,
  index: ToolSignalIndex,
  mainAgentId: string,
): boolean {
  if (index.cancelledSeq != null && compareSeq(index.cancelledSeq, item.seq) > 0) return true
  const agentKey = item.agentId || mainAgentId
  const errorSeq = index.errorSeqByAgent.get(agentKey)
  return errorSeq != null && compareSeq(errorSeq, item.seq) > 0
}
