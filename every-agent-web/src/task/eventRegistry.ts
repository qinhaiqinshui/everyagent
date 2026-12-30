/**
 * 事件注册表：kind → handler 查表分发。
 *
 * 折叠器核心不关心某 kind 该渲染还是该改内存——该进线程还是改状态是注册方自己知道的事。
 * 核心只看事件自带的 kind（是什么），通过查表找到对应 handler 调用。
 * 未注册 kind → defaultHandler 默认 trace 形状展示（内容零丢失）。
 *
 * handler 接口极简：接收 (event, state, folder)，返回是否状态有变化（驱动重渲染）。
 * handler 通过组合调用 folder 上的公共 helper（insertItem/appendRoundText/
 * completeMessage/upsertTraceBySeq/truncateAfterSeq/closeStreamingByAgent
 * 等）完成折叠;agent 台账类 handler 改写组合挂载的台账 store(folder.ledger:
 * mergeAgentMeta/setStatus/setSubTitle,agentLedger.ts)。
 */
import type { FoldableTaskEvent, TaskEventFolder, TaskThreadState } from './eventFolder'
import {
  readNum,
  readStr,
} from './eventFolder'
import {
  mapAgentStatus,
  readUsage,
} from './agentLedger'
import { recordToolStarted } from './toolStartedRuntime'

/** 事件处理器接口。 */
export interface EventHandler {
  handle(event: FoldableTaskEvent, state: TaskThreadState, folder: TaskEventFolder): boolean
}

const registry = new Map<string, EventHandler>()

/** 注册一个 kind 的 handler。重复注册同 kind 会覆盖。 */
export function registerEventKind(kind: string, handler: EventHandler): void {
  registry.set(kind, handler)
}

/** 按 kind 获取 handler。 */
export function getHandler(kind: string): EventHandler | undefined {
  return registry.get(kind)
}

// ---- 工具：从 event 提取公共字段 ----

/**
 * 从 event 中提取 agent 键(主 agent = mainAgentId)。
 * 委托 {@link TaskEventFolder#agentKeyOf}:payload.agentId 缺失(旧 wire 形态主 agent
 * 事件不带 agentId)归一到 mainAgentId——键域统一由 task 层传入的固定 id 决定,
 * 不使用「空串=主」魔法。
 */
function agentKeyOf(event: FoldableTaskEvent, folder: TaskEventFolder): string {
  return folder.agentKeyOf(event)
}

/** 从事件中提取时间戳。 */
function tsOf(event: FoldableTaskEvent): number {
  return event.ts || Date.now()
}

/** 从 payload.data 中提取 kind 专属数据。 */
function dataOf(event: FoldableTaskEvent): Record<string, unknown> | undefined {
  const data = event.payload?.data
  if (data != null && typeof data === 'object' && !Array.isArray(data)) {
    return data as Record<string, unknown>
  }
  return undefined
}

// ---- 工具结果状态 ----

/**
 * 工具结果状态：worker 在 `tool.result` 的 `data.status` 里下发（判定收口在 worker 的单点：
 * shell 退出码 / 超时 / 工具抛异常走结构化记账，见 plugin-api `ToolOutcomeLog`）。
 *
 * 无该字段（本改动之前落盘的历史记录）一律按成功——**不做文案匹配推断**：
 * 那会让「读/grep 到失败文案源码」的命令被自指误判为失败（实测复现过）。
 */
function readToolStatus(rawStatus: unknown): 'success' | 'error' {
  return rawStatus === 'error' ? 'error' : 'success'
}

// ---- 默认 handler（未注册 kind 的降级） ----

/**
 * 默认 handler：未注册 kind 按 trace 形状插入线程项。
 * - title + summary 收起态 / content `<pre>` 展开态 / content 空而 data 非空时 JSON.stringify(data)
 * - 按 seq upsert（同 seq 更新，新 seq 插入）
 * - 效果：未来新增任何 kind → 前端零注册零改动即自动可见、内容零丢失
 */
export function defaultHandler(event: FoldableTaskEvent, state: TaskThreadState, folder: TaskEventFolder): boolean {
  const agentKey = agentKeyOf(event, folder)
  const ts = tsOf(event)
  folder.upsertTraceBySeq(agentKey, event.event, event.payload, ts, event.seq)
  return true
}

// ---- 注册全部现役 kind 的 handler ----

/** user.message → kind:'user.message'(主/子 agent 共用同一事件名与同一路径;payload{content, rawContent})。
 * 渲染层按 agentId 区分样式(子 agent 气泡低调背景色)与扩展点(子 agent 输入不带编辑重发动作)。 */
registerEventKind('user.message', {
  handle(event, state, folder) {
    const seqKey = String(event.seq)
    if (folder.hasSeq(seqKey)) return false
    const content = String(event.payload?.content ?? '')
    const data = dataOf(event)
    const rawContent = typeof data?.rawContent === 'string' && data.rawContent.length
      ? data.rawContent : content
    const agentKey = agentKeyOf(event, folder)
    const ts = tsOf(event)
    folder.insertItem({
      seq: seqKey,
      ts,
      agentId: agentKey,
      kind: 'user.message',
      payload: { content, rawContent },
    })
    return true
  },
})

/** delta → 流式追加 content */
registerEventKind('delta', {
  handle(event, state, folder) {
    folder.appendRoundText('delta', agentKeyOf(event, folder), tsOf(event), event.seq,
      String(event.payload?.content ?? ''))
    return true
  },
})

/** thinking → 流式追加 reasoning */
registerEventKind('thinking', {
  handle(event, state, folder) {
    folder.appendRoundText('thinking', agentKeyOf(event, folder), tsOf(event), event.seq,
      String(event.payload?.content ?? ''))
    return true
  },
})

/** message → 一轮权威终结：完整 content/thinking/toolCalls */
registerEventKind('message', {
  handle(event, state, folder) {
    folder.completeMessage(agentKeyOf(event, folder), event.payload, tsOf(event), event.seq)
    return true
  },
})

/** tool.result → kind:'tool.result'(payload{callId, content, status?, startedAt?, durationMs?, toolName?}) */
registerEventKind('tool.result', {
  handle(event, state, folder) {
    const seqKey = String(event.seq)
    if (folder.hasSeq(seqKey)) return false
    const agentKey = agentKeyOf(event, folder)
    const ts = tsOf(event)
    const data = dataOf(event)
    const callId = String(data?.callId ?? '')
    const content = String(event.payload?.content ?? event.payload?.summary ?? '')
    folder.closeStreamingByAgent(agentKey)
    folder.insertItem({
      seq: seqKey,
      ts,
      agentId: agentKey,
      kind: 'tool.result',
      payload: {
        callId,
        content,
        // 权威状态来自 worker 的 data.status(判定收口在 worker:退出码/超时/抛异常的结构化记账)。
        status: readToolStatus(data?.status),
        // per-call 链计时字段(步骤 4 wire 增补;老事件缺失 → undefined)。
        startedAt: typeof data?.startedAt === 'number' ? data.startedAt : undefined,
        durationMs: typeof data?.durationMs === 'number' ? data.durationMs : undefined,
        // callId → message.toolCalls 注册表回填(迟到/未知 callId 缺失)。
        toolName: folder.getToolName(callId) || undefined,
      },
    })
    return true
  },
})

/** usage → 更新台账镜像 ledger.agentMeta(每 agent 最近一轮快照 + Σ round 累计),**须先过 seq 守卫**;
 * 任务级电池走 taskStore 的 worker 聚合值。
 * 守卫意义:后台标签页补拉/懒加载重放/丢帧补齐会折入旧轮 usage 事件,无条件覆盖会把
 * 新轮的上下文占用回退到旧值(切回标签页看到「token 上下文反而下降」)。acceptTokenEvent
 * 判旧(seq ≤ 已消费游标)则整体跳过;新事件才覆盖快照 + 累加累计。 */
registerEventKind('usage', {
  handle(event, _state, folder) {
    const agentKey = agentKeyOf(event, folder)
    const ts = tsOf(event)
    const data = dataOf(event) ?? {}
    const round = readUsage(data.round)
    if (!agentKey || !round) return false
    // seq 守卫:旧事件(回放/补拉/乱序)整体跳过——快照不回退、累计不双计
    if (!folder.ledger.acceptTokenEvent(agentKey, event.seq)) return false
    const snapshotChanged = folder.ledger.mergeAgentMeta(agentKey, {
      contextUsed: round.inputTokens,
      contextWindow: readNum(data.contextWindowTokens),
      model: readStr(data.model),
      updatedAt: ts,
    })
    // 累计口径 = Σ data.round 增量(守卫已在 acceptTokenEvent 统一做):
    // data.total 只是本次派发内累计(per-run 每轮清零),直接当累计会让「合计 tokens」
    // 随每条新消息触发的新轮次暴跌(2026-12 修复,t_rpb7;与 worker AgentLedger 同款算法)。
    const usageChanged = folder.ledger.addUsageRound(agentKey, round, ts)
    return snapshotChanged || usageChanged
  },
})

/** agent.started → 更新台账镜像 agentMeta + agentStates（兜底） */
registerEventKind('agent.started', {
  handle(event, state, folder) {
    const seqKey = String(event.seq)
    if (folder.hasSeq(seqKey)) return false
    const agentKey = agentKeyOf(event, folder)
    const ts = tsOf(event)
    const title = String(event.payload?.title ?? '')
    if (agentKey) folder.ledger.setSubTitle(agentKey, title)
    folder.ledger.mergeAgentMeta(agentKey, {
      agentId: agentKey,
      title: title !== '' ? title : undefined,
      createdAt: ts,
    })
    if (agentKey) folder.ledger.setStatus(agentKey, 'running')
    return true
  },
})

/** agent.done → 更新台账镜像 agentStates(状态)+ agentMeta(收口用量兜底,须过 seq 守卫) */
registerEventKind('agent.done', {
  handle(event, state, folder) {
    const seqKey = String(event.seq)
    if (folder.hasSeq(seqKey)) return false
    const agentKey = agentKeyOf(event, folder)
    const ts = tsOf(event)
    folder.closeStreamingByAgent(agentKey)
    folder.ledger.setStatus(agentKey, 'completed')
    const data = dataOf(event)
    const doneUsage = readUsage(data?.usage)
    if (!doneUsage) {
      // 无收口用量(旧格式/模型不回 usage 元数据):不含 token 数据,不碰 token 游标
      folder.ledger.mergeAgentMeta(agentKey, { updatedAt: ts })
      return true
    }
    // 收口用量(data.usage)= 本次派发(per-run)内累计:与 usage 事件共用同一 seq 守卫
    // (事件流 seq 全局单调,done 携带 token 数据同样推进游标)——旧 done 事件回放时
    // 被守卫拒之门外,不会把旧收口值回填台账。兜底写(仅当台账尚无任何累计数据——
    // 模型不回 usage 元数据的 run 无 usage 事件,聊胜于无),绝不覆盖 Σ round 生命周期
    // 累计,否则每轮收口都会把「合计 tokens」打回本轮值(与 usage data.total 同源 bug)。
    if (!folder.ledger.acceptTokenEvent(agentKey, event.seq)) return true // 旧事件:状态已更新,token 数据跳过
    const prev = folder.ledger.agentMeta[agentKey]
    const hasCumulative = prev?.inputTokens != null || prev?.outputTokens != null
      || prev?.totalTokens != null || prev?.cacheHitTokens != null
    folder.ledger.mergeAgentMeta(agentKey, hasCumulative
      ? { updatedAt: ts }
      : {
          inputTokens: doneUsage.inputTokens,
          outputTokens: doneUsage.outputTokens,
          totalTokens: doneUsage.totalTokens,
          cacheHitTokens: doneUsage.cacheHitTokens,
          updatedAt: ts,
        })
    return true
  },
})

/** agent.status → 更新台账镜像 agentStates（权威状态事件） */
registerEventKind('agent.status', {
  handle(event, state, folder) {
    const agentKey = agentKeyOf(event, folder)
    const mapped = mapAgentStatus(String(event.payload?.status ?? ''))
    if (mapped) folder.ledger.setStatus(agentKey, mapped)
    return true
  },
})

/** error → kind:'error'(payload{title, summary, content};title 主/子按 isMain 判定) */
registerEventKind('error', {
  handle(event, state, folder) {
    const seqKey = String(event.seq)
    if (folder.hasSeq(seqKey)) return false
    const agentKey = agentKeyOf(event, folder)
    const ts = tsOf(event)
    const message = String(event.payload?.content ?? event.payload?.message ?? '')
    folder.closeStreamingByAgent(agentKey)
    folder.ledger.setStatus(agentKey, 'error')
    folder.insertItem({
      seq: seqKey,
      ts,
      agentId: agentKey,
      kind: 'error',
      payload: {
        // 主/子判定唯一依据 = isMain(agentKey === mainAgentId):wire 全事件必带真实
        // agentId(主=mainAgentId),不允许用「键是否空串」判主(agentKeyOf 会把缺失
        // 归一到 mainKey,mainAgentId 灌入后键恒非空,空串判据会把主错标成子)。
        title: folder.isMain(agentKey) ? '任务出错' : '子任务出错',
        summary: message,
        content: message,
      },
    })
    return true
  },
})

/** cancelled → kind:'cancelled'(payload{title, summary}) */
registerEventKind('cancelled', {
  handle(event, state, folder) {
    const seqKey = String(event.seq)
    if (folder.hasSeq(seqKey)) return false
    const ts = tsOf(event)
    const data = dataOf(event)
    folder.closeStreamingByAgent(folder.mainKey())
    folder.ledger.setStatus(folder.mainKey(), 'stopped')
    folder.insertItem({
      seq: seqKey,
      ts,
      // 取消恒属任务(主 agent);agentId 空串 = 未归属,消费方归一到 mainAgentId。
      agentId: '',
      kind: 'cancelled',
      payload: {
        title: '任务已取消',
        summary: `由 ${String(data?.by ?? '用户')} 取消`,
      },
    })
    return true
  },
})

// ---- trace 族：按 seq upsert ----

/** retry → upsertBySeq trace */
registerEventKind('retry', {
  handle(event, state, folder) {
    folder.upsertTraceBySeq(agentKeyOf(event, folder), event.event, event.payload, tsOf(event), event.seq)
    return true
  },
})

/** context.compression → upsertBySeq trace */
registerEventKind('context.compression', {
  handle(event, state, folder) {
    folder.upsertTraceBySeq(agentKeyOf(event, folder), event.event, event.payload, tsOf(event), event.seq)
    return true
  },
})

/** model.failover → upsertBySeq trace */
registerEventKind('model.failover', {
  handle(event, state, folder) {
    folder.upsertTraceBySeq(agentKeyOf(event, folder), event.event, event.payload, tsOf(event), event.seq)
    return true
  },
})

/** model.switch → upsertBySeq trace */
registerEventKind('model.switch', {
  handle(event, state, folder) {
    folder.upsertTraceBySeq(agentKeyOf(event, folder), event.event, event.payload, tsOf(event), event.seq)
    return true
  },
})

/** auth.review → upsertBySeq trace */
registerEventKind('auth.review', {
  handle(event, state, folder) {
    folder.upsertTraceBySeq(agentKeyOf(event, folder), event.event, event.payload, tsOf(event), event.seq)
    return true
  },
})

/** system.notice → upsertBySeq trace */
registerEventKind('system.notice', {
  handle(event, state, folder) {
    folder.upsertTraceBySeq(agentKeyOf(event, folder), event.event, event.payload, tsOf(event), event.seq)
    return true
  },
})

// ---- ask 族：不进线程（卡片由 askStore 单独驱动） ----

/** ask.create → 兜底：该 agent 挂起等待用户 */
registerEventKind('ask.create', {
  handle(event, state, folder) {
    folder.ledger.setStatus(agentKeyOf(event, folder), 'waiting-user')
    return true
  },
})

/** ask.resolved → 兜底：该 agent 恢复执行 */
registerEventKind('ask.resolved', {
  handle(event, state, folder) {
    const data = dataOf(event)
    const resolvedStatus = String(data?.status ?? event.payload?.status ?? '')
    if (resolvedStatus !== 'cancelled') {
      folder.ledger.setStatus(agentKeyOf(event, folder), 'running')
    }
    return true
  },
})

/** ask.state → 不进线程（由 askStore 驱动卡片） */
registerEventKind('ask.state', {
  handle() {
    return true
  },
})

// ---- 消息编辑 / 轮次信号 ----

/** message.edited → 截断 seq >= editedSeq 的所有线程项 */
registerEventKind('message.edited', {
  handle(event, state, folder) {
    const data = dataOf(event)
    const editedSeq = String(data?.seq ?? event.payload?.seq ?? event.seq)
    folder.truncateAfterSeq(editedSeq)
    return true
  },
})

/** round.opened → 瞬态，不进线程 */
registerEventKind('round.opened', {
  handle() {
    return true
  },
})

/**
 * tool.started → 瞬态，不进线程（架构 §5.3/§7.14.3）。
 * 单个工具调用开始执行的事实声明（data: callId/name/arguments/startedAt 毫秒），
 * callId 与 message.toolCalls[].id 直配。运行态消费（调用行点亮 running + 读秒
 * now - startedAt，步骤 10 批壳模型）：记入 toolStartedRuntime 模块级瞬态映射
 * （folder.reset 清理），message 视图按 callId 读取——items 零改动。
 * 瞬态不落盘 → 历史回放无此事件，直接展示 tool.result 的 durationMs。
 * 返回 true：点亮 running 行需要即时重渲染（notify）,计时随后由批壳自身 1s tick 驱动。
 */
registerEventKind('tool.started', {
  handle(event, state) {
    const data = dataOf(event)
    const callId = String(data?.callId ?? '')
    if (!callId) return false
    recordToolStarted(state.taskId, {
      callId,
      name: String(data?.name ?? ''),
      arguments: typeof data?.arguments === 'string' ? data.arguments : '',
      startedAt: typeof data?.startedAt === 'number' ? data.startedAt : tsOf(event),
    })
    return true
  },
})

/** round.closed → 瞬态，不进线程 */
registerEventKind('round.closed', {
  handle() {
    return true
  },
})
