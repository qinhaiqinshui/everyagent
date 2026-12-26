/**
 * 任务流管理(单一线程真相源):TaskPacketView(仅订阅 worker 定向推送,不再轮询)×
 * eventFolder(折叠成线程)× askStore(卡片)。
 *
 * 打开任务(open)时建齐数据源(画板 = 纯 wire 折叠产物,rounds 通道只做渲染投影,§8.3):
 * - task.rounds 拉取轮次快照 → 只进渲染投影(轮面板据此合成 user 气泡/折叠条/final 摘要,
 *   并以 startSeq/endSeq 作切片区间元数据),**不折入 items**;
 * - 运行中未闭合尾轮 → task.roundTail 拉「最后一页」(200)与流式增量接上(wire 折叠);
 * - task.agents 拉子 agent 台账灌入独立台账 store folder.ledger(胶囊列表/悬停卡片数据源;
 *   eventFolder 只负责线程折叠,agentLedger.ts);
 * - 之后 worker 定向推送(stream 频道)的流式增量(delta/thinking/message/tool/子 agent 等)
 *   实时折入同一 folder。
 * 线程数据唯一真相源 = folder.state.items(ThreadItem[],五字段,seq 即 id),按 seq 去重/排序,
 * 前端 TaskThread 直接消费,不做本地持久化(对话历史由 worker 落盘)。过程内容一律懒加载:
 * 闭合轮展开 / 终态未闭合尾轮走 loadRoundForward 前向分页;运行中尾轮往上翻历史走
 * loadRoundBackward 后向分页。
 *
 * 轮次开启/闭合由后端推送 round.opened/round.closed 信号事件(不落盘、不折入 items),
 * 收到后仅触发 rounds 快照刷新(重新拉取 task.rounds,更新渲染投影),前端不在本地判开/闭。
 * 插件自定义任务事件(plugin.* 前缀,如 file-change 轮末摘要直推)同样不折入 items,
 * 一律透传到领域事件总线由对应插件 web 端订阅消费(数据直推模型,宿主不感知业务语义,§7.15.2)。
 *
 * 实时信号链:agent 台账镜像(folder.ledger:agentStates 状态/agentMeta 用量快照,
 * agent 胶囊列表与悬停卡片数据源)/
 * 上下文电池(taskStore 消费 worker usage 投影聚合值,不在流内维护)/
 * ask 登记(askStore)/taskModel;输入/控制:cancel(task.cancel)/replyAsk。
 * 重连:hubSession.onReconnect → 对所有活跃句柄只重拉数据校准(rounds+尾段+子 agent 台账);瞬态重连
 * HubClient 实例不变、view 监听器仍有效、desiredSubs 已自动重发,无需重建 view。
 * 渲染节流:折叠推进合并为 50ms 一拍,防止大任务历史回放时逐事件触发重渲染。
 */
import {
  TaskPacketView,
  type TaskStreamEvent,
} from './task-packet-view'
import {
  fetchTaskAgents,
  fetchTaskRounds,
  fetchTaskRoundTail,
  type TaskPollWireEvent,
} from './task-poll'
import {
  emptyThreadState,
  TaskEventFolder,
  type FoldableTaskEvent,
  type TaskThreadState,
} from './eventFolder'
import type { RoundSummary, TaskRoundsResult } from './types'
import { hubSession } from '../hub/session'
import { taskStore } from './taskStore'
import { clearAsksOfTask, settleAsk, upsertPendingAsk, type WorkerAskPayload } from '../hub/askStore'
import { registerAskReplySender } from '../hub/askStore'
import { domainEventBus, DOMAIN_EVENTS } from '@/events/eventBus'

/** 折叠推进 → 重渲染的合并窗口(ms):流式高频事件按拍合并。 */
const NOTIFY_COALESCE_MS = 50

/** token 数据脏信号 → task.agents 定向重取的去抖窗口(ms):多条 usage/agent.done
 * 事件(含历史回放批量折入)合并为一次权威拉取,避免 RPC 放大。 */
const TOKEN_REFRESH_DEBOUNCE_MS = 250

/** 大整数 seq 精确比较(雪花 ID 超 2^53,不可走 Number)。 */
function cmpSeq(a: number | string, b: number | string): number {
  let sa: string
  let sb: string
  try {
    const ba = BigInt(String(a).trim())
    const bb = BigInt(String(b).trim())
    return ba < bb ? -1 : ba > bb ? 1 : 0
  } catch {
    sa = String(a)
    sb = String(b)
  }
  const na = sa[0] === '-'
  const nb = sb[0] === '-'
  if (na !== nb) return na ? -1 : 1
  const da = na ? sa.slice(1) : sa
  const db = nb ? sb.slice(1) : sb
  if (da.length !== db.length) return (da.length - db.length) * (na ? -1 : 1)
  for (let i = 0; i < da.length; i++) {
    if (da[i] !== db[i]) return (da[i] < db[i] ? -1 : 1) * (na ? -1 : 1)
  }
  return 0
}

export interface TaskStreamHandle {
  taskId: string
  workerId: string
  /** 当前折叠状态(可变引用,变更经 subscribe 通知重渲染)。 */
  state: TaskThreadState
  /** 事件折叠器(isMain/mainKey 等主 agent 判定入口;mainAgentId = state.mainAgentId,task 层传入)。 */
  folder: TaskEventFolder
  /** 线程变更订阅(折叠推进/缓存回放)。 */
  subscribe(fn: () => void): () => void
  /** 取消任务(task.cancel RPC)。 */
  cancel(): Promise<any>
  /** 手动触发校准:重拉尾段并续轮询。 */
  resync(): Promise<void>
  /** 子 agent 标题解析(线程 more 栏)。 */
  resolveAgentTitle(agentId: string): string | undefined
  /** 是否存在流式中的消息(本轮内容仍在增长,跟随滚动用;详见 TaskEventFolder.hasStreaming)。 */
  hasStreaming(): boolean
  /** 任务轮次索引快照(task.rounds 最近一次应答;null=尚未拉取)。 */
  rounds(): TaskRoundsResult | null
  /** 任务轮次索引最近一次拉取错误(null=无错误)。 */
  roundsError(): string | null
  /** 重新拉取任务轮次索引(重试/校准)。 */
  reloadRounds(): Promise<void>
  /**
   * 懒加载·前向续拉一轮过程(闭合轮展开 / 终态未闭合尾轮):**先查 items 缓存**——该轮区间
   * (afterSeq, endSeq] 已由真实事件完整覆盖则直接返回 fromCache(不 RPC);部分覆盖则自动把
   * afterSeq 提升到已覆盖点从缺口续拉。返回 {lastSeq, hasMore, fromCache} 供 UI 更新游标。
   * lastSeq 为未过滤口径续拉游标(worker nextSeq,缺省回退批尾 wire seq);hasMore 亦为未过滤
   * 口径——整页被出网过滤 ≠ 取完,UI 只据 !hasMore 判 done(fromCache 命中即视为本轮拉全)。
   */
  loadRoundForward(page: {
    startSeq: number | string
    endSeq?: number | string | null
    afterSeq: number | string
    limit?: number
  }): Promise<{ lastSeq: number | string; hasMore: boolean; fromCache: boolean }>
  /**
   * 懒加载·后向续拉(运行中尾轮往上翻历史):**先查 items 缓存**——[startSeq, beforeSeq) 已连到
   * 轮起点则直接返回 fromCache+reachedStart(不 RPC);部分覆盖则从缺口继续向前。返回
   * {firstSeq, reachedStart, fromCache}。firstSeq 为未过滤口径续拉游标(worker nextSeq,缺省回退
   * 批内最早 wire seq)——整页被出网过滤时批为空,仍能向前推进游标(不卡在同一 beforeSeq)。
   */
  loadRoundBackward(page: {
    startSeq: number | string
    beforeSeq: number | string
    limit?: number
  }): Promise<{ firstSeq: number | string; reachedStart: boolean; fromCache: boolean }>
  close(): void
}

class ManagedStream {
  view: TaskPacketView | null = null
  /** view 绑定的 HubClient(仅致命错误替换实例时换新,ensureView 检测后自动重建 view)。 */
  boundClient: import('../sdk/hub-client').HubClient | null = null
  /** view 绑定的归属 worker(与 boundClient 一起构成复用条件:view 内冻结了带 worker 段的 stream 频道名)。 */
  boundWorkerId = ''
  folder: TaskEventFolder
  listeners = new Set<() => void>()
  notifyTimer: ReturnType<typeof setTimeout> | null = null
  /** 当前 open 进行中(防重入)。 */
  opening: Promise<void> | null = null
  /** rounds 索引快照(task.rounds 应答;刷新除重拉外供消费方读)。 */
  rounds: TaskRoundsResult | null = null
  /** rounds 索引最近一次拉取错误(null=无错误)。 */
  roundsError: string | null = null
  /** task.agents 台账本 open 周期内已拉取(open() 进入时复位 → 重连 resync 再次 open 允许重拉)。 */
  agentsSeeded = false
  /** token 数据脏信号合并定时器(usage/agent.done 事件触发;窗口期内多条合并为一次拉取)。 */
  private tokenRefreshTimer: ReturnType<typeof setTimeout> | null = null
  /** task.agents 定向重取在途(单飞;期间新脏信号只续期重取,不并发)。 */
  private tokenRefreshing: Promise<void> | null = null

  constructor(public taskId: string, public workerId: string) {
    this.folder = new TaskEventFolder(emptyThreadState(taskId))
    // 主 agent 固定 id 尽早灌入(任务列表早已同步的 entry 就有):折叠器一切
    // 「主 agent」判定的唯一依据;后续 open/task.agents 拉取各再补灌一次(幂等)。
    this.folder.setMainAgentId(taskStore.get(taskId)?.mainAgentId ?? '')
    // token 数据后端权威化挂接:usage / agent.done 等含 token 数据的事件到达时,
    // eventRegistry handler 只发脏信号(notifyTokenDataDirty),本类去抖合并后定向
    // 重拉 task.agents 台账覆盖 agentMeta——前端 token 数据一律不从事件消费
    // (旧事件回放会把上下文占用覆盖回旧值,agentLedger.ts 文件头)。
    this.folder.ledger.onTokenDataDirty = () => this.scheduleTokenDataRefresh()
  }

  /** 变更通知(50ms 合并):流式 delta 高频到达时按拍重渲染。 */
  notify(): void {
    if (this.notifyTimer) return
    this.notifyTimer = setTimeout(() => {
      this.notifyTimer = null
      for (const fn of this.listeners) fn()
    }, NOTIFY_COALESCE_MS)
  }

  /**
   * 解析任务归属 worker —— **每次 open 都重解析**,不用创建期冻结的旧值。
   *
   * <p>切换启用的 worker 后,taskStore 里可能还留着指向已断开 worker 的陈旧归属;
   * 若继续沿用它取连接,取不到 client 就静默 return,页面既不出数据也不报错
   * (只有刷新页面重建全部单例才好,即 bug1)。
   */
  resolveWorkerId(): string {
    const entry = taskStore.get(this.taskId)
    const resolved = entry?.workerId || this.workerId
    if (resolved && resolved !== this.workerId) {
      // 归属换了 = 连接换了:view/boundClient 需重建,台账也允许重拉。
      this.agentsSeeded = false
    }
    this.workerId = resolved
    return resolved
  }

  /**
   * 取归属 worker 的可用连接;取不到时把原因**写进可见错误态**并返回 null。
   *
   * <p>这是 bug1 的直接病灶:原实现 `if (!client) return` 什么都不留,UI 便永远停在
   * 「正在加载任务线程…」且重试按钮不出现。失败必须可见可重试(§8.2)。
   */
  private clientOrError(): ReturnType<typeof hubSession.workerClient> {
    const client = hubSession.workerClient(this.workerId)
    if (client) return client
    this.roundsError = this.workerId
      ? `任务所属 worker ${this.workerId} 未连接(当前启用的 worker 可能已切换;重新打开任务或刷新列表可恢复)`
      : '无法确定任务所属 worker(任务数据不可用)'
    this.notify()
    return null
  }

  ensureView(): TaskPacketView {
    const client = hubSession.workerClient(this.workerId)
    if (!client) throw new Error('worker ' + this.workerId + ' 未连接')
    // 复用条件 = 同一条连接 **且** 同一归属 worker:view 里冻结了 stream 频道名
    // (u.<K>.worker.<wid>.task.<tid>.stream),workerId 变了必须重建,否则会订阅到旧 worker 的频道。
    if (this.view && this.boundClient === client && this.boundWorkerId === this.workerId) {
      return this.view
    }
    // 换 view(如 worker 连接重建、切换启用的 worker)前先关旧 view,摘干净它的监听器。
    this.view?.close()
    const view = new TaskPacketView(client, this.workerId, this.taskId)
    view.onEvent((event: TaskStreamEvent) => this.onEvent(event))
    // 推送丢帧自愈(§7.13):creditIndex 跳号检出丢帧 → 区间补拉折叠补齐;不补拉则
    // 丢帧是会话期永久空洞(上滚懒加载只向下覆盖,缓存检查按 items 连续性短路,不回访中段)。
    view.onFramesLost((fromSeq, toSeq) => this.schedulePushReconcile(fromSeq, toSeq))
    this.view = view
    this.boundClient = client
    this.boundWorkerId = this.workerId
    return view
  }

  private onEvent(event: TaskStreamEvent): void {
    // slash.tokens.changed:slash 层自管 token 变更(REPLACE 整体替换)。
    // 不折入线程 items,仅更新 state.slashTokens 并触发重渲染。
    if (event.event === 'slash.tokens.changed') {
      const tokens = event.payload?.data
      this.folder.state.slashTokens = Array.isArray(tokens) ? tokens : null
      this.notify()
      return
    }
    // 插件自定义任务事件(plugin.* 前缀):不折入线程 items,透传到领域事件总线,
    // 由对应插件 web 端订阅消费(数据直推模型,宿主不感知业务语义,§7.15.2)。
    if (event.event.startsWith('plugin.')) {
      domainEventBus.emit(DOMAIN_EVENTS.PLUGIN_TASK_EVENT, {
        taskId: this.taskId,
        workerId: this.workerId,
        event: event.event,
        data: event.payload?.data,
      })
      return
    }
    // round.opened / round.closed 是信号事件,不折入 items;仅触发 rounds 快照刷新(重新拉取 task.rounds,更新渲染投影)。
    if (event.event === 'round.opened' || event.event === 'round.closed') {
      void this.refreshRounds()
      return
    }
    // 主 agent 终态兜底:任务收口后再拉一次 rounds 快照,保证 durationMs/闭合行等最终落盘
    // 数据在前端最终一致——round.closed 触发的拉取可能早于耗时写入(旁路/兜底回填场景),
    // 终态是天然的最终一致校准点;历史回放(initial)时 open 已建齐骨架,跳过以免重复拉取。
    // 同时重新拉取 task.agents 台账:DataPusher 与 finish 驱逐的竞态可能丢失子 agent
    // done/status 事件的流推送,台账(agents.json)是兜底权威,终态时重拉确保子 agent
    // 状态收敛(done → completed 等)。
    if (event.event === 'agent.status' && !event.initial) {
      const agentKey = this.folder.agentKeyOf(event)
      const status = String(event.payload?.status ?? '')
      if (this.folder.isMain(agentKey) && (status === 'done' || status === 'failed' || status === 'stopped')) {
        void this.refreshRounds()
        this.agentsSeeded = false
        void this.loadAgentsIntoFolder()
      }
    }
    // ask 事件单独走卡片,不进线程。
    if (event.event === 'ask.create' || event.event === 'ask.state' || event.event === 'ask.resolved') {
      this.dispatchAskEvent(event)
      this.folder.fold(event) // 非 item 事件幂等处理(ask.* 只更新台账状态,不进线程)
      return
    }
    const changed = this.folder.fold(event)
    if (isTerminalEvent(event.event)) {
      this.folder.finalize()
      // 携带终态事件 seq:只有早于它的 ask 才随之落定;懒加载折入的历史终态事件
      // (旧轮 error/cancelled)不得误清当前挂起 ask(askStore.clearAsksOfTask)。
      clearAsksOfTask(this.taskId, event.seq)
    }
    if (changed) this.notify()
  }

  private dispatchAskEvent(event: { event: string; payload: any; initial?: boolean; seq?: number | string | null }): void {
    const payload = event.payload ?? {}
    // 新 wire 形状：ask 专属数据在 payload.data 中，agentId 在 payload 顶层。
    const data = (payload.data != null && typeof payload.data === 'object' && !Array.isArray(payload.data))
      ? (payload.data as Record<string, unknown>) : {}
    const askId = String(data.askId ?? payload.askId ?? '')
    if (!askId) return
    if (event.event === 'ask.resolved') {
      // worker 已确认落定:迟到实时帧(如 refresher 竞态尾帧)不复活。
      settleAsk(askId, { workerConfirmed: true })
      return
    }
    const askStatus = String(data.status ?? payload.status ?? '')
    if (event.event === 'ask.state' && askStatus !== 'pending') {
      // 旧数据兼容的 ask.state(timeout) 同为 worker 确认落定。
      settleAsk(askId, { workerConfirmed: true })
      return
    }
    // 历史回放(initial=true)的 ask.create 静默注册,由 askStore debounce flush 决定是否弹出:
    // 已完成任务回放时 ask.resolved 紧随其后,flush 前 ask 被 settle → 跳过 emit,悬浮窗不闪;
    // 运行中任务刷新页面时 50ms 内无新帧 → flush 统一 emit,立即弹出弹窗/悬浮窗。
    // 实时(非 initial)ask.create 走完整弹出路径。seq 随事件透传,供终态清理按 seq 判定。
    const askPayload: WorkerAskPayload = {
      askId,
      kind: data.kind as string | undefined,
      question: data.question as string | undefined,
      options: data.options as string[] | undefined,
      questions: data.questions as any,
      status: askStatus || undefined,
      agentId: payload.agentId as string | undefined,
    }
    upsertPendingAsk(this.taskId, askPayload, { initial: event.initial ?? false, seq: event.seq })
  }

  /**
   * rounds 快照刷新(round.opened/round.closed/agent.status 终态触发):重新拉取 task.rounds,
   * **不重置 folder、不拉尾段**——仅刷新快照(渲染投影数据源)。push stream 仍在
   * 实时推送流式事件,reset 会清空 streaming anchors 导致后续 thinking 事件被丢弃(§偶现 bug:
   * 继续提问时思考只吐几字后停止)。失败不阻断(记 warn)。
   */
  private async refreshRounds(): Promise<void> {
    try {
      await this.loadRoundsIntoFolder(true)
    } catch (error) {
      this.roundsError = error instanceof Error ? error.message : String(error)
      this.notify()
      console.warn(`[taskStream] 刷新任务轮次失败(${this.taskId}):`, error)
    }
  }

  /** rounds 快照只读访问。 */
  roundsSnapshot(): TaskRoundsResult | null {
    return this.rounds
  }

  /** rounds 最近一次错误。 */
  roundsErrorText(): string | null {
    return this.roundsError
  }

  /** 重新拉取轮次索引(重试/校准)。 */
  async reloadRounds(): Promise<void> {
    await this.refreshRounds()
  }

  /**
   * 懒加载·前向续拉一轮过程:等 open 完成后,<b>先查 items 缓存</b>(该轮区间已由真实事件
   * 完整覆盖则 fromCache 返回,不 RPC;部分覆盖则提升 afterSeq 从缺口续拉),再经
   * view.loadForwardPage 单页区间拉取折入。返回 {lastSeq, hasMore, fromCache}。
   * lastSeq/hasMore 为未过滤口径(view 内已用 result.nextSeq 推进游标、hasMore 只依赖 worker 判定):
   * 整页被出网过滤(batch 为空)时 hasMore 仍可为 true、游标仍推进,不会误判取完而丢轮详情。
   */
  async loadRoundForward(page: {
    startSeq: number | string
    endSeq?: number | string | null
    afterSeq: number | string
    limit?: number
  }): Promise<{ lastSeq: number | string; hasMore: boolean; fromCache: boolean }> {
    if (this.opening) await this.opening
    const view = this.view
    if (!view) return { lastSeq: page.afterSeq, hasMore: false, fromCache: false }
    const startKey = String(page.startSeq)
    const endKey = page.endSeq == null || String(page.endSeq) === '' ? null : String(page.endSeq)
    // ① 查缓存:该轮 (startSeq, endSeq] 已折入的最大真实 seq。
    const maxReal = this.folder.roundRealFloor(startKey, endKey)
    let afterSeq = page.afterSeq
    if (maxReal != null) {
      // 缓存是否从轮起点连续延伸:maxReal 只能证明「轮尾部」在 items,不能证明整轮已拉完。
      // live 任务打开时 loadRoundsIntoFolder 会预载 task.roundTail 的最后一页(≤200 条)到 items
      // (桥接流式增量),其中含轮终点最终回复(maxReal == endSeq)但前半缺失;该轮闭合后展开,
      // 若仅据 maxReal >= endSeq 判整轮取完,展开轮详情会只渲染尾段、前半永久丢失
      // (t_g656 回归:980 事件的大轮只显示末 200 条,首条为孤立的 tool.result——
      // 对应 tool.call 未载入故无工具名)。
      // 故额外要求 [startSeq, maxReal] 内已含轮起点 user.message(minReal <= startSeq),
      // 才认定缓存从起点连续覆盖到 maxReal。
      const minReal = this.folder.roundRealCeiling(startKey, String(BigInt(String(maxReal)) + 1n))
      const coveredFromStart = minReal != null && cmpSeq(minReal, startKey) <= 0
      // 完整覆盖:从轮起点连续延伸到权威最终回复 → 整轮已拉完,不 RPC。
      if (coveredFromStart && endKey != null && cmpSeq(maxReal, endKey) >= 0) {
        return { lastSeq: maxReal, hasMore: false, fromCache: true }
      }
      // 部分覆盖:仅在缓存从轮起点连续延伸时,才把 afterSeq 提升到已覆盖点从缺口续拉(不整页重拉);
      // 尾段预载(coveredFromStart=false)说明前半缺失,必须从 afterSeq(轮起点)重新前向扫,
      // 折入时按 seq 去重,与已缓存的尾段天然合并不重复。
      if (coveredFromStart && cmpSeq(maxReal, afterSeq) > 0) {
        afterSeq = maxReal
      }
    }
    const { events, lastSeq, hasMore } = await view.loadForwardPage({ ...page, afterSeq })
    for (const item of events) {
      this.foldWireEvent(item)
    }
    this.notify()
    return { lastSeq, hasMore, fromCache: false }
  }

  /**
   * 懒加载·后向续拉(运行中尾轮往上翻历史):<b>先查 items 缓存</b>([startSeq, beforeSeq) 已连到
   * 轮起点则 fromCache+reachedStart 返回;有更早真实数据则把 beforeSeq 提升到最小已覆盖点
   * 从缺口继续向前),再经 view.loadBackwardPage 单页拉取折入。返回 {firstSeq, reachedStart, fromCache}。
   * firstSeq 为未过滤口径续拉游标(view 内已用 result.nextSeq):整页被出网过滤时仍能向前推进,
   * 不会卡在同一 beforeSeq 反复空拉。
   */
  async loadRoundBackward(page: {
    startSeq: number | string
    beforeSeq: number | string
    limit?: number
  }): Promise<{ firstSeq: number | string; reachedStart: boolean; fromCache: boolean }> {
    if (this.opening) await this.opening
    const view = this.view
    if (!view) return { firstSeq: page.beforeSeq, reachedStart: false, fromCache: false }
    const startKey = String(page.startSeq)
    // ① 查缓存:[startSeq, beforeSeq) 内已折入的最小真实 seq。
    const minReal = this.folder.roundRealCeiling(startKey, String(page.beforeSeq))
    let beforeSeq = page.beforeSeq
    if (minReal != null) {
      // 已连到轮起点:无需再往前拉。
      if (cmpSeq(minReal, startKey) <= 0) {
        return { firstSeq: minReal, reachedStart: true, fromCache: true }
      }
      // items 已有更早真实数据:把 beforeSeq 提升到最小已覆盖点,从缺口继续向前。
      if (cmpSeq(minReal, beforeSeq) < 0) {
        beforeSeq = minReal
      }
    }
    const { events, firstSeq, reachedStart } = await view.loadBackwardPage({ startSeq: page.startSeq, beforeSeq, limit: page.limit })
    for (const item of events) {
      this.foldWireEvent(item)
    }
    this.notify()
    return { firstSeq, reachedStart, fromCache: false }
  }

  /**
   * 建齐「单一线程真相源」数据源:task.rounds 快照只进渲染投影(轮面板据此合成 user 气泡/
   * 折叠条/final 摘要,并以 startSeq/endSeq 作切片区间元数据),**不折入 items**——画板 =
   * 纯 wire 折叠产物(§8.3);items 只由 wire 事件折叠而成:运行中任务拉未闭合尾轮
   * 「最后一页」(task.roundTail limit=200)与流式增量接上,闭合轮过程内容由轮面板展开时
   * 懒加载,终态未闭合尾轮不在此拉、由常开视图懒加载。完成后 50ms 合并通知一次。
   *
   * @param soft 软刷新模式(round.opened/closed 等信号触发):不 reset folder、不拉 live
   *   尾段(push stream 仍在实时推送,reset 会清空 streaming anchors 导致 thinking 丢失),
   *   仅刷新 rounds 快照 + 终态任务 ask.settle 补拉。初始 open/resync 走 full(soft=false):
   *   reset 清空 items(编辑重发后旧轮次 seq 已过期,混排会顺序错乱)并自增 resetEpoch——
   *   轮面板观测到 epoch 变化即失效分页状态促重拉(已展开轮重新走懒加载首页,拉取层先查
   *   items 缓存、缺才 RPC),items 重建来源 = 尾段 wire 回放 + 实时推送 + 懒加载重拉。
   */
  private async loadRoundsIntoFolder(soft = false): Promise<void> {
    const client = this.clientOrError()
    if (!client) return
    const res = await fetchTaskRounds(client, this.workerId, { taskId: this.taskId })
    this.rounds = res
    this.roundsError = null
    if (!soft) {
      // 重置 folder:resync/重连场景下旧 items(编辑前轮次,seq 已过期)必须清除,
      // 否则新旧轮次按 seq 混排会顺序错乱(如编辑轮 3 后旧轮 3 seq 更大排在新轮 3 后面)。
      // 软刷新(soft=true)跳过:push stream 仍在实时推送流式事件,reset 会清空
      // streaming anchors 导致后续 thinking 事件被丢弃。reset 自增 resetEpoch,
      // 渲染层(轮面板)据此失效分页状态促重拉。
      this.folder.reset()
    }
    const lastRound: RoundSummary | undefined = res.rounds[res.rounds.length - 1]
    const tailStartSeq = lastRound?.endSeq === ''
      ? lastRound.startSeq
      : (res.open?.startSeq ?? null)
    if (!soft && tailStartSeq && res.live) {
      // 软刷新跳过 live 尾段拉取:push stream 仍在实时推送流式事件(thinking/delta),
      // 拉尾段会通过 foldWireEvent 二次折入已 push 的同 seq 事件,导致文本重复 +
      // delta 事件误设 reasoningDone=true(折叠按钮提前出现)。
      try {
        const { events } = await fetchTaskRoundTail(client, this.workerId, {
          taskId: this.taskId,
          startSeq: tailStartSeq,
          limit: 200,
        })
        for (const item of events) {
          this.foldWireEvent(item)
        }
      } catch (error) {
        console.warn(`[taskStream] 拉取未闭合尾轮尾部事件失败(${this.taskId}):`, error)
      }
    } else if (!res.live) {
      // 终态任务:hidden 期间 ask_user 超时/作答的 ask.resolved 未推送到前端(DataPusher
      // 已停)。直接清理本任务残留的挂起 ask——任务已终态,一切 pending ask 必已落定。
      // clearAsksOfTask 按 taskId 过滤,不影响其他任务的弹窗。
      // 旧做法拉尾段 200 条事件折入 items 只为找 ask.resolved 分发到 askStore,副作用是
      // 尾段事件污染 items(含轮终点最终回复),展开轮详情时懒加载缓存误判整轮已覆盖。
      clearAsksOfTask(this.taskId)
    }
    this.notify()
  }

  /**
   * task.agents 拉子 agent 台账灌入 folder.ledger(胶囊列表/悬停卡片数据源,独立台账
   * store,agentLedger.ts):loadRoundsIntoFolder 之后顺带拉一次,seedAgents 幂等
   * (字段级合并,应答有值即覆盖);失败 warn 不阻断。
   * agentsSeeded 节流:同一 open 周期内只拉一次(token 数据的后续更新走
   * scheduleTokenDataRefresh 的脏信号重取,不受本节流约束)。
   */
  private async loadAgentsIntoFolder(): Promise<void> {
    if (this.agentsSeeded) return
    const client = this.clientOrError()
    if (!client) return // 不置 agentsSeeded:连接恢复/重开时还应能重拉一次
    // 已确认拿到 client 才置节流位;原实现写在取 client 之前,取不到也"已拉过",
    // 于是本 open 周期内永不重试(子 agent 台账永久缺失)。
    this.agentsSeeded = true
    await this.fetchAndSeedAgents()
  }

  /**
   * task.agents 定向拉取并灌入台账(seedAgents;无节流,调用方自管并发):
   * 前端 token 数据的唯一写入口——open 建骨架首拉与 usage/agent.done 脏信号重取共用。
   */
  private async fetchAndSeedAgents(): Promise<void> {
    const client = this.clientOrError()
    if (!client) return
    try {
      const res = await fetchTaskAgents(client, this.workerId, { taskId: this.taskId })
      // 主 agent 固定 id 灌入折叠器(原 seedAgents 的内联职责;幂等,空值不覆盖)。
      this.folder.setMainAgentId(res.mainAgentId)
      if (this.folder.ledger.seedAgents(res.agents, res.mainAgentId)) this.notify()
    } catch (error) {
      console.warn(`[taskStream] 拉取子 agent 台账失败(${this.taskId}):`, error)
    }
  }

  /**
   * token 数据脏信号 → 去抖合并的 task.agents 定向重取:窗口期内的多条
   * usage/agent.done 事件(实时或历史回放一口气折入的旧事件)合并为一次拉取;
   * 拉取在途时新脏信号在完成后补一轮(单飞 + 续拉),保证最终收敛到后端最新值。
   * 前端 token 数据不从事件消费,以后端应答为准、永不回退(agentLedger.ts 文件头)。
   */
  private scheduleTokenDataRefresh(): void {
    if (this.tokenRefreshTimer != null) return
    this.tokenRefreshTimer = setTimeout(() => {
      this.tokenRefreshTimer = null
      if (this.tokenRefreshing) {
        // 在途拉取的应答可能已旧于刚折入的事件:完成后续拉一轮(再过一次去抖窗口,
        // 静默期内的重复触发自然合并)。
        void this.tokenRefreshing.then(() => this.scheduleTokenDataRefresh())
        return
      }
      this.tokenRefreshing = this.fetchAndSeedAgents().finally(() => {
        this.tokenRefreshing = null
      })
    }, TOKEN_REFRESH_DEBOUNCE_MS)
  }

  // ---- 推送丢帧补拉(§7.13 降级语义的自愈半边) ----

  /** 待补拉缺口下界(合并多缺口取最小;null=无待处理)。 */
  private reconcileFrom: string | null = null
  /** 待补拉缺口上界(合并多缺口取最大)。 */
  private reconcileTo: string | null = null
  /** 补拉进行中(单飞;期间新到的缺口并入待处理窗口,完成后续拉)。 */
  private reconciling = false

  /**
   * 登记一个推送丢帧缺口(view.onFramesLost 回调):合并进待处理窗口
   * (下界取最小、上界取最大)后触发单飞补拉。合并的意义:丢帧常成簇
   * (出站队列溢出窗口),逐缺口补拉会放大 RPC 次数。
   */
  private schedulePushReconcile(fromSeq: number | string, toSeq: number | string): void {
    const from = String(fromSeq)
    const to = String(toSeq)
    if (cmpSeq(from, to) >= 0) return // 防御:缺口两端 seq 非递增(理论不出现)
    this.reconcileFrom = this.reconcileFrom == null || cmpSeq(from, this.reconcileFrom) < 0
      ? from : this.reconcileFrom
    this.reconcileTo = this.reconcileTo == null || cmpSeq(to, this.reconcileTo) > 0
      ? to : this.reconcileTo
    void this.flushPushReconcile()
  }

  /**
   * 执行缺口补拉:task.poll 区间查询 (from, to) 分页拉全(view.loadForwardPage 无副作用,
   * 不动推送游标),事件经 foldWireEvent 折入(与懒加载同口径,按 seq 去重幂等——已收到
   * 的两端与重复补拉天然吸收)。补回的 message 是权威整轮,直接覆盖缺口处的流式残段。
   * 失败仅 warn:不重排死循环——后续丢帧会再次触发;断连场景由 resync 全量校准兜底。
   */
  private async flushPushReconcile(): Promise<void> {
    if (this.reconciling) return
    const view = this.view
    if (!view) {
      this.reconcileFrom = null
      this.reconcileTo = null
      return
    }
    const from = this.reconcileFrom
    const to = this.reconcileTo
    if (from == null || to == null || cmpSeq(from, to) >= 0) {
      this.reconcileFrom = null
      this.reconcileTo = null
      return
    }
    this.reconciling = true
    this.reconcileFrom = null
    this.reconcileTo = null
    try {
      let after = from
      // hasMore 分页拼全缺口(单页 200;缺口通常远小于一页);游标不推进即退出防自旋。
      for (let page = 0; page < 100; page++) {
        const res = await view.loadForwardPage({ startSeq: from, endSeq: to, afterSeq: after })
        for (const item of res.events) {
          this.foldWireEvent(item)
        }
        if (!res.hasMore) break
        const next = String(res.lastSeq)
        if (cmpSeq(next, after) <= 0) break
        after = next
      }
      console.warn(`[taskStream] 推送丢帧已补齐(${this.taskId}): 区间 (${from}, ${to})`)
    } catch (error) {
      console.warn(`[taskStream] 推送丢帧补拉失败(${this.taskId}) 区间 (${from}, ${to}):`, error)
    } finally {
      this.reconciling = false
      this.notify()
      // 补拉期间又登记了新缺口:立即续拉一轮。
      if (this.reconcileFrom != null && this.reconcileTo != null) {
        void this.flushPushReconcile()
      }
    }
  }

  /**
   * wire 事件 → 折叠器事件(seq/ts/event/agentId/payload,口径与推送/轮询路径一致)。
   * 转为 FoldableTaskEvent(不含 initial,折叠器不区分来源)。
   */
  private toFoldableEvent(item: TaskPollWireEvent): FoldableTaskEvent {
    return {
      seq: item.seq,
      ts: item.ts ?? Date.now(),
      event: item.event,
      agentId: item.agentId ?? (item.payload?.agentId as string | undefined) ?? null,
      payload: item.payload ?? {},
    }
  }

  /**
   * 折叠一条 wire 事件(历史/懒加载路径):
   * 与实时推送 {@link #onEvent} 同口径处理——ask 事件分发到 askStore(卡片生命周期)、
   * 终态事件清残留 ask;否则 hidden 期间错过的 ask.resolved(如 timeout)不会被 settle,
   * 弹窗残留不关闭。标 initial=true:ask.create 静默注册(防已完成任务回放闪烁),
   * agent.status 终态兜底跳过(历史加载已含 rounds)。终态清理携带事件 seq:上翻分页/
   * 展开旧轮折入的**历史**终态事件(旧 error/cancelled 轮)早于新一轮 ask.create,
   * 不得误清当前挂起 ask(regression:t_tb2g)。
   */
  private foldWireEvent(item: TaskPollWireEvent): void {
    const event = this.toFoldableEvent(item)
    // plugin.* = 瞬态直推专用(不落盘,正常不会出现在历史回放);若出现则跳过不折入,
    // 也不重发领域事件(避免回放风暴)。真相源在插件自持落盘 + 插件 RPC(§7.15.2)。
    if (event.event.startsWith('plugin.')) {
      return
    }
    // slash.tokens.changed:与实时推送 onEvent 同口径——仅更新 state.slashTokens,
    // 不折入线程 items。瞬态事件占号不落盘,但 task.poll/task.roundTail 为磁盘∪内存
    // 读取,新建任务建后 applyToken 的瞬态行会随 RPC 应答带回(TaskPacketView 的
    // loadForwardPage/loadBackwardPage/fetchRoundEvents 为无副作用原始拉取,不经
    // onEvent handler);漏拦会落 defaultHandler 折成 trace,FallbackView 以事件名 +
    // stringify(payload) 原样回显在线程里(新建任务点发送后出现
    // "slash.tokens.changed{...}"实锤)。多条按 REPLACE 语义逐条覆盖,末条即最新。
    if (event.event === 'slash.tokens.changed') {
      const tokens = event.payload?.data
      this.folder.state.slashTokens = Array.isArray(tokens) ? tokens : null
      this.notify()
      return
    }
    if (event.event === 'ask.create' || event.event === 'ask.state' || event.event === 'ask.resolved') {
      this.dispatchAskEvent({ ...event, initial: true })
    }
    const changed = this.folder.fold(event)
    if (isTerminalEvent(event.event)) {
      this.folder.finalize()
      // 携带终态事件 seq:只有早于它的 ask 才随之落定;本路径折入的多为历史事件
      // (上翻分页/展开旧轮),历史终态事件不得误清当前挂起 ask(askStore.clearAsksOfTask)。
      clearAsksOfTask(this.taskId, event.seq)
    }
    if (changed) this.notify()
  }

  async open(): Promise<void> {
    if (this.opening) return this.opening
    const opening = (async () => {
      // open 周期复位:重连 resync 再次 open 时允许重拉 task.agents 校准台账。
      this.agentsSeeded = false
      // 主 agent 固定 id 补灌(构造时 entry 可能尚未同步;幂等,空值不覆盖)。
      this.folder.setMainAgentId(taskStore.get(this.taskId)?.mainAgentId ?? '')
      // 归属每次重解析(不用创建期冻结的旧值):切换 worker 后 taskStore 才是权威来源。
      if (!this.resolveWorkerId()) {
        // 分页窗口外的老任务 / 重连后仍开的旧标签:镜像缺失时定向补齐归属 worker。
        const entry = await taskStore.ensureLoaded(this.taskId)
        if (!entry?.workerId) {
          this.roundsError = '无法确定任务所属 worker(任务数据不可用)'
          this.notify()
          throw new Error('无法确定任务所属 worker(任务数据不可用)')
        }
        this.workerId = entry.workerId
        // ensureLoaded 拿到的完整 entry 必有 mainAgentId——补灌兜底。
        this.folder.setMainAgentId(entry.mainAgentId ?? '')
      }
      if (!hubSession.connected) {
        // 目录连接都没起来时不做无谓 RPC;错误态留给后续 onReconnect 重开时再判。
        return
      }
      // 订阅推送与 rounds 快照建齐都是「尽力而为」:失败记 warn,不阻断打开。
      try {
        await this.ensureView().open()
      } catch (error) {
        // 订阅失败必须可见:view 建不起来 = 收不到任何实时增量。
        console.warn(`[taskStream] 订阅任务流失败(${this.taskId}):`, error)
        this.clientOrError()
      }
      try {
        await this.loadRoundsIntoFolder()
      } catch (error) {
        this.roundsError = error instanceof Error ? error.message : String(error)
        this.notify()
        console.warn(`[taskStream] 加载任务轮次失败(${this.taskId}):`, error)
      }
      // task.agents 拉子 agent 台账灌 folder.ledger(胶囊列表/悬停卡片数据源);失败 warn 不阻断。
      try {
        await this.loadAgentsIntoFolder()
      } catch (error) {
        console.warn(`[taskStream] 拉取子 agent 台账失败(${this.taskId}):`, error)
      }
    })()
    this.opening = opening
    try {
      await opening
    } finally {
      if (this.opening === opening) this.opening = null
    }
  }

  /** 关闭流:停轮询定时器、清缓冲、释放句柄。 */
  close(): void {
    this.view?.close()
    this.view = null
    this.boundClient = null
    if (this.notifyTimer) {
      clearTimeout(this.notifyTimer)
      this.notifyTimer = null
    }
    if (this.tokenRefreshTimer) {
      clearTimeout(this.tokenRefreshTimer)
      this.tokenRefreshTimer = null
    }
  }
}

function isTerminalEvent(eventName: string): boolean {
  return eventName === 'error' || eventName === 'cancelled'
}


class TaskStreamManager {
  private streams = new Map<string, ManagedStream>()
  private reconnectWired = false
  private workerSetWired = false

  constructor() {
    registerAskReplySender((taskId, askId, answer) => {
      const stream = this.streams.get(taskId)
      if (stream?.view) {
        stream.view.replyAsk(askId, answer)
      } else {
        console.warn(`[taskStream] ask 回复失败:任务 ${taskId} 无活跃流`)
      }
    })
  }

  get(taskId: string): TaskStreamHandle {
    this.wireReconnect()
    this.wireWorkerSetChanges()
    let stream = this.streams.get(taskId)
    if (!stream) {
      // workerId 可暂缺:open() 首步经 taskStore.ensureLoaded 定向补齐后再订阅。
      stream = new ManagedStream(taskId, taskStore.get(taskId)?.workerId ?? '')
      this.streams.set(taskId, stream)
      void stream.open().catch((error) => {
        console.warn(`[taskStream] 打开任务流失败(${taskId}):`, error)
      })
      return this.toHandle(stream)
    }
    // 缓存命中也要重解析归属并校准入参:切换 worker 后同一 taskId 可能已改由新 worker 提供,
    // 不重解析就会一直用着指向旧连接的句柄(原实现只在缓存缺失时 open,永不自愈)。
    const before = stream.workerId
    const resolved = stream.resolveWorkerId()
    if (before !== resolved) {
      void stream.open().catch((error) => {
        console.warn(`[taskStream] 重新打开任务流失败(${taskId}):`, error)
      })
    }
    return this.toHandle(stream)
  }

  /** 只读窥探已打开流的折叠状态(不新建流、不发起订阅);任务列表电池等轻量消费。 */
  peekState(taskId: string): TaskThreadState | null {
    return this.streams.get(taskId)?.folder.state ?? null
  }

  private toHandle(stream: ManagedStream): TaskStreamHandle {
    const self = this
    return {
      taskId: stream.taskId,
      get workerId() { return stream.workerId },
      get state() { return stream.folder.state },
      get folder() { return stream.folder },
      subscribe: (fn) => {
        stream.listeners.add(fn)
        return () => stream.listeners.delete(fn)
      },
      cancel: () => stream.ensureView().cancel(),
      resync: () => stream.open(),
      resolveAgentTitle: (agentId) => stream.folder.ledger.resolveAgentTitle(agentId),
      hasStreaming: () => stream.folder.hasStreaming(),
      rounds: () => stream.roundsSnapshot(),
      roundsError: () => stream.roundsErrorText(),
      reloadRounds: () => stream.reloadRounds(),
      loadRoundForward: (page) => stream.loadRoundForward(page),
      loadRoundBackward: (page) => stream.loadRoundBackward(page),
      close: () => {
        stream.close()
        self.streams.delete(stream.taskId)
      },
    }
  }

  /**
   * 关闭任务标签页时调用(由 Layout 在关闭 task:* 标签时触发):
   * 停轮询定时器、清空缓冲并释放句柄资源。
   */
  close(taskId: string): void {
    const stream = this.streams.get(taskId)
    if (!stream) return
    stream.close()
    this.streams.delete(taskId)
  }

  /**
   * 关闭并丢弃归属该 worker 的全部流句柄(worker 断开/被禁用时)。
   *
   * <p>句柄里冻结了 workerId 与 view(订阅/stream 频道绑在旧连接实例上),留着复用
   * 就会继续向已断开的连接取数。丢弃后下次 get() 会按 taskStore 的权威归属重建。
   */
  invalidateWorker(workerId: string): void {
    for (const [taskId, stream] of [...this.streams]) {
      if (stream.workerId !== workerId) continue
      // 挂起中的 ask 随连接一起失效:否则弹窗/悬浮项会一直等一条已断开连接永远不会再来的回复。
      clearAsksOfTask(taskId)
      stream.close()
      this.streams.delete(taskId)
    }
  }

  /**
   * 接线 worker 连接集合变化:掉线的 worker 其流句柄一律丢弃(§8.2)。
   * 与 wireReconnect 分开维护——重连是「同一条连接复活」(只重拉校准),
   * 而连接集合变化是「作用域换了」(必须丢弃陈旧句柄)。
   */
  private wireWorkerSetChanges(): void {
    if (this.workerSetWired) return
    this.workerSetWired = true
    hubSession.onWorkerConnectionsChanged((connectedIds) => {
      for (const [taskId, stream] of [...this.streams]) {
        if (stream.workerId && !connectedIds.has(stream.workerId)) {
          clearAsksOfTask(taskId)
          stream.close()
          this.streams.delete(taskId)
        }
      }
    })
  }

  private wireReconnect(): void {
    if (this.reconnectWired) return
    this.reconnectWired = true
    hubSession.onReconnect(() => {
      // 重连后实例不变,view 监听器仍有效,desiredSubs 已重发;此处只重拉 rounds+尾段
      // 校准断连期间错过的数据(open 幂等:ensureView 复用既有 view,TaskPacketView.open
      // 的 wired 守卫防重复订阅);仅致命错误替换实例时 ensureView 会因
      // boundClient !== client 自动重建 view。
      for (const stream of this.streams.values()) {
        void stream.open().catch((error) => {
          console.warn(`[taskStream] 重连校准失败(${stream.taskId}):`, error)
        })
      }
    })
  }
}

export const taskStreamManager = new TaskStreamManager()

domainEventBus.subscribe(DOMAIN_EVENTS.WORKSPACE_TAB_CLOSED, ({ tabId }) => {
  if (tabId.startsWith('task:')) {
    taskStreamManager.close(tabId.slice('task:'.length))
  }
})

