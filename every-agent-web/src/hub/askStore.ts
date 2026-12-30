/**
 * ask(用户交互请求)前端存储。
 *
 * n 分支的 userInteractionRuntime 是「请求侧」:浏览器内工具发起 ask、挂起 Promise。
 * 本前端是「应答侧」:worker 的 agent 发起 ask(ask.create/ask.state 事件),
 * 用户在 UserInteractionHost 卡片作答,答案经 taskInput 频道 ask.reply 回传。
 *
 * 保持 n 的函数签名(getPendingXxx、submitXxx、cancelXxx),UserInteractionHost 与
 * PendingUserInteractionIndicator 两个组件零改动。
 */
import { domainEventBus, DOMAIN_EVENTS } from '@/events/eventBus'
import { notifyApp, removeAppNotification } from '@/utils/appNotifications'
import type {
  UserInteractionRequest,
  UserInteractionResult,
  UserInteractionOption,
  UserInteractionQuestionAnswer,
} from '@/types'
import {
  USER_INTERACTION_OTHER_OPTION_ID,
} from '@/types'

interface PendingAskEntry {
  taskId: string
  /** worker 侧 agentId(主 agent 事件无 agentId,子 agent ask 必带)。 */
  agentId: string
  request: UserInteractionRequest
  notificationId: string
  /**
   * ask.create 事件的 seq(wire 字符串;雪花 ID 超 2^53 不能转 number 比较)。
   * 终态事件(error/cancelled)按 seq 判定是否连带结算本 ask(见 clearAsksOfTask);
   * 旧数据缺省 null = 不参与 seq 判定,保持「任务终态清全部」原语义。
   */
  seq: string | null
  /**
   * 是否已向外广播过 USER_INTERACTION_REQUESTED(弹窗/悬浮窗)。
   * 历史回放(DataPusher 回扫段,initial=true)的 ask.create 静默注册(emitted=false),
   * 待 debounce flush 时统一 emit;若 flush 前 ask.resolved 已到(已完成任务回放),
   * settleAsk 据此跳过 CLEARED emit,避免悬浮窗闪烁。
   */
  emitted: boolean
}

/** worker ask.create / ask.state 的 payload 形状(架构 §5.4)。 */
export interface WorkerAskPayload {
  askId: string
  /** 保留类型定义但不再用于分支（旧数据兼容）。 */
  kind?: string
  /** 旧字段保留（磁盘回放兼容）。 */
  question?: string
  /** 旧字段保留（磁盘回放兼容）。 */
  options?: string[]
  /** 多问题选择题(ask_user 工具主路径);存在时优先于 question/options 渲染。 */
  questions?: WorkerAskQuestion[]
  status?: string
  agentId?: string
}

/** worker ask 单题形状(含 worker 分配的稳定 id,供答案回传配对)。 */
export interface WorkerAskQuestion {
  id?: string
  prompt?: string
  /** 结构化信息槽(§12「标签 → 值」;老 worker 不带该字段,判空跳过)。 */
  fields?: Record<string, string>
  options?: WorkerAskOption[]
}

/** worker ask 选项形状（新协议：对象数组，含 label/value/type）。 */
export interface WorkerAskOption {
  label: string
  value: string
  type: string  // "radio" | "input"
}

const pendingAsks = new Map<string, PendingAskEntry>()
/** 已落定的 askId(本地作答或 worker 广播 resolved/timeout):迟到的 state 重发不再复活卡片。 */
const settledAskIds = new Set<string>()
/**
 * worker 已确认落定(ask.resolved 事件 / 超时 / 用户作答回执)的 askId。
 * 这些 ask 对迟到的**实时**帧也不复活——防 30s refresher 与作答的竞态尾帧把已答 ask
 * 拉回台面;不在此集合的落定(本地失效清理,如 worker 连接集合变化误清)可由 worker
 * 实时 ask.create/ask.state(pending) 复活(worker 仍在等待即应可见可答,G4)。
 */
const workerConfirmedAskIds = new Set<string>()

/**
 * seq 比较(雪花 ID 字符串按 BigInt 数值序;任一侧无法解析返回 null 表示不可比)。
 * 不复用 task 域的 compareSeq,保持 hub/askStore 对 task 层零依赖(依赖方向:task → hub)。
 */
function compareAskSeq(a: string, b: string): number | null {
  try {
    const x = BigInt(a)
    const y = BigInt(b)
    return x < y ? -1 : x > y ? 1 : 0
  } catch {
    return null
  }
}

/**
 * 用户作答草稿(实时缓存)。
 *
 * 用户在卡片上边填边把草稿写入这里(key = askId),「稍后再答」或窗口隐藏只收起弹层、
 * 不销毁草稿;重新打开同一 ask 时恢复,直到真正落定(submit/settle)才清除。
 */
export interface UserInteractionDraft {
  /** 每题选中的选项 ID(questionId → optionIds)。 */
  selections: Record<string, string[]>
  /** 每题「其他」输入框内容(questionId → text)。 */
  otherTexts: Record<string, string>
  /** 当前展示的问题下标(多问题逐题展示时恢复)。 */
  currentQuestionIndex: number
}

const askDrafts = new Map<string, UserInteractionDraft>()

/** 读取指定 ask 的作答草稿(不存在返回 null)。 */
export function getAskDraft(askId: string): UserInteractionDraft | null {
  return askDrafts.get(askId) ?? null
}

/** 实时写入指定 ask 的作答草稿(幂等,可反复覆盖)。 */
export function saveAskDraft(askId: string, draft: UserInteractionDraft): void {
  askDrafts.set(askId, draft)
}

function clearAskDraft(askId: string): void {
  askDrafts.delete(askId)
}

type ReplySender = (taskId: string, askId: string, answer: string) => void
let replySender: ReplySender | null = null

/** 由任务流层注册:实际把答案发到任务 input 频道(ask.reply)。 */
export function registerAskReplySender(sender: ReplySender | null): void {
  replySender = sender
}

/** 给旧格式选项列表追加固定的「其他」兜底选项(旧格式兼容：磁盘回放的 string[] options)。 */
function withOtherOption(options: string[]): UserInteractionOption[] {
  const opts = options.map((label) => ({ id: label, label, value: label, type: 'radio' }))
  opts.push({ id: USER_INTERACTION_OTHER_OPTION_ID, label: '其他', value: '', type: 'input' })
  return opts
}

function toInteractionRequest(payload: WorkerAskPayload): UserInteractionRequest {
  // 新格式：questions 数组（每题 options 为对象数组，含 label/value/type）
  if (payload.questions && payload.questions.length > 0) {
    return {
      id: payload.askId,
      prompt: payload.questions.length === 1 ? (payload.questions[0].prompt ?? '') : '',
      questions: payload.questions.map((q, idx) => ({
        id: q.id ?? `${payload.askId}_${idx}`,
        prompt: q.prompt ?? '',
        fields: q.fields,
        options: (q.options ?? []).map((o) => ({
          id: o.label,  // label 即 ID（回传用）
          label: o.label,
          value: o.value,
          type: o.type ?? 'radio',
        })),
      })),
      createdAt: Date.now(),
    }
  }
  // 旧格式兼容（磁盘回放）：question + options(string[])
  if (payload.options && payload.options.length > 0) {
    const options = withOtherOption(payload.options)
    return {
      id: payload.askId,
      prompt: payload.question ?? '',
      questions: [{ id: payload.askId, prompt: payload.question ?? '', options }],
      createdAt: Date.now(),
    }
  }
  // 兜底：自由文本
  return {
    id: payload.askId,
    prompt: payload.question ?? '',
    questions: [{ id: payload.askId, prompt: payload.question ?? '', options: [{ id: USER_INTERACTION_OTHER_OPTION_ID, label: '其他', value: '', type: 'input' }] }],
    createdAt: Date.now(),
  }
}

/**
 * 把交互结果折成 ask.reply 的 answer 载荷(JSON 字符串,wire 契约 AskReply)。
 *
 * 前端只回传结构化纯答案(每题 {questionId, value}),不拼接题干等业务文案——
 * worker 侧挂起的 ask 已存 ask.create 下发的 questions 原文,「题干：答案」等
 * 回灌/展示格式由各消费方自行拼装;前端职责止于展示,不做业务拼接。
 * value:radio 选中 → option.value(缺省 label,多选以「、」连接),input 选中 →
 * 用户输入原文;空答案题过滤。
 */
function toReplyPayload(
  result: Omit<UserInteractionResult, 'interactionId' | 'submittedAt'>,
  request: UserInteractionRequest,
): string {
  const answers =
    result.answers && result.answers.length > 0
      ? result.answers
      : legacyAnswers(result, request)
  const items = (answers ?? [])
    .map((answer) => ({
      questionId: answer.questionId,
      value: answer.otherSelected
        ? answer.otherText ?? ''
        : answer.selectedOptions.map((option) => option.value ?? option.label).join('、'),
    }))
    .filter((item) => item.value.trim().length > 0)
  return JSON.stringify({ answers: items })
}

/** 旧兼容:selectedOptionIds 单题路径(内部调用方)折成 answers 形状后统一出载荷。 */
function legacyAnswers(
  result: Omit<UserInteractionResult, 'interactionId' | 'submittedAt'>,
  request: UserInteractionRequest,
): UserInteractionQuestionAnswer[] | null {
  if (!result.selectedOptionIds || result.selectedOptionIds.length === 0) return null
  const question = request.questions?.[0]
  // 选项来源:顶层 options(旧请求形状)优先,缺省回退首题选项(toInteractionRequest
  // 旧格式分支把选项挂在 questions[0].options 上)
  const options = request.options ?? question?.options ?? []
  const selected = options.filter((o) => result.selectedOptionIds!.includes(o.id))
  return [
    {
      questionId: question?.id ?? request.id,
      prompt: request.prompt,
      selectedOptionIds: result.selectedOptionIds,
      selectedOptions: selected.map((o) => ({ id: o.id, label: o.label, value: o.value })),
      otherSelected: false,
    },
  ]
}

function notifyAsk(entry: PendingAskEntry): void {
  removeAppNotification(entry.notificationId)
  notifyApp({
    id: entry.notificationId,
    title: 'AI 等待你的回答',
    message: entry.request.prompt,
    tone: 'warning',
    onClick: () => {
      domainEventBus.emit(DOMAIN_EVENTS.WORKSPACE_OPEN_USER_INTERACTION_REQUESTED, {
        interactionId: entry.request.id,
      })
    },
  })
}

/**
 * 历史回放 debounce flush 延迟(ms):回放中 ask.create 后若 50ms 内 ask.resolved
 * 到达(已完成任务),跳过 emit 避免悬浮窗闪烁;超时仍未 settle(运行中任务)则统一 emit。
 */
const FLUSH_DELAY_MS = 50
let flushTimer: ReturnType<typeof setTimeout> | null = null

/**
 * 延迟 flush:扫描所有 emitted=false 的 pending ask,对仍未被 settle 的统一 emit
 * REQUESTED(弹窗/悬浮窗)。被 settle 的 ask 在 settleAsk 中已从 pendingAsks 移除,
 * 自然跳过——避免已完成任务回放时悬浮窗先弹后隐的闪烁。
 */
function scheduleFlush(): void {
  if (flushTimer) return
  flushTimer = setTimeout(() => {
    flushTimer = null
    for (const entry of pendingAsks.values()) {
      if (entry.emitted) continue
      entry.emitted = true
      notifyAsk(entry)
      domainEventBus.emit(DOMAIN_EVENTS.USER_INTERACTION_REQUESTED, {
        taskId: entry.taskId,
        agentId: entry.agentId,
        request: { ...entry.request },
      })
    }
  }, FLUSH_DELAY_MS)
}

/**
 * 任务流事件入口:ask.create / ask.state(pending)。幂等,重放安全。
 *
 * @param opts.initial 历史回放(DataPusher 回扫段,ext.initial=true):静默注册
 *  (emitted=false),不立即 emit 事件/弹通知;由 debounce flush 延迟决定——若 50ms 内
 *  ask.resolved 到达(已完成任务回放),settleAsk 先把 ask 移除,flush 跳过,悬浮窗不闪;
 *  若 50ms 后仍 pending(运行中任务刷新页面),flush 统一 emit 触发弹窗/悬浮窗。
 *  实时(非 initial)ask.create 走完整弹出路径。
 */
export function upsertPendingAsk(
  taskId: string,
  payload: WorkerAskPayload,
  opts?: { initial?: boolean; seq?: number | string | null },
): void {
  const initial = Boolean(opts?.initial)
  if (!payload.askId) return
  if (settledAskIds.has(payload.askId)) {
    // 已落定的 ask 默认不复活,两类例外:
    // - 回放帧(initial)不复活:已完成任务回放时 ask.resolved 紧随其后,复活会闪烁;
    // - worker 已确认落定(resolved/timeout/作答回执)不复活:迟到实时帧(如 30s refresher
    //   与作答的竞态尾帧)不能把已答 ask 拉回台面;
    // - 其余落定(本地失效清理,如 worker 连接集合变化误清)由 worker 实时 pending 重发
    //   复活——worker 仍在等待即应可见可答(G4),30s 内自愈恢复入口。
    if (initial || workerConfirmedAskIds.has(payload.askId)) return
    settledAskIds.delete(payload.askId)
  }
  if (pendingAsks.has(payload.askId)) {
    // ask.state 周期重发或实时 ask.create 重复到达:不重建卡片、不再弹通知。
    // 若 ask 在回放期间静默注册(emitted=false)、此时收到实时帧(非 initial)→ 补发。
    const existing = pendingAsks.get(payload.askId)!
    if (!initial && !existing.emitted) {
      existing.emitted = true
      notifyAsk(existing)
      domainEventBus.emit(DOMAIN_EVENTS.USER_INTERACTION_REQUESTED, {
        taskId: existing.taskId,
        agentId: existing.agentId,
        request: { ...existing.request },
      })
    }
    return
  }
  const request = toInteractionRequest(payload)
  const entry: PendingAskEntry = {
    taskId,
    agentId: payload.agentId ?? '',
    request,
    notificationId: `ask-${payload.askId}`,
    seq: opts?.seq != null && String(opts.seq) !== '' ? String(opts.seq) : null,
    emitted: !initial,
  }
  pendingAsks.set(payload.askId, entry)
  if (initial) {
    // 历史回放:静默注册,debounce flush 决定是否弹出(防已完成任务回放闪烁)。
    scheduleFlush()
  } else {
    notifyAsk(entry)
    domainEventBus.emit(DOMAIN_EVENTS.USER_INTERACTION_REQUESTED, {
      taskId,
      agentId: entry.agentId,
      request: { ...request },
    })
  }
}

/**
 * ask.resolved / ask.state(timeout) → 移除卡片。
 *
 * @param opts.workerConfirmed worker 已确认落定(ask.resolved 事件 / 超时 / 用户作答回执):
 *  记入 workerConfirmedAskIds,迟到的实时帧不再复活(防 refresher 竞态尾帧);
 *  本地失效清理(worker 连接集合变化等)不置位——worker 若仍在等待,实时 pending 重发可复活。
 */
export function settleAsk(askId: string, opts?: { workerConfirmed?: boolean }): void {
  if (!askId) return
  settledAskIds.add(askId)
  if (opts?.workerConfirmed) {
    workerConfirmedAskIds.add(askId)
  }
  // 真正落定(提交/超时/取消)时清掉作答草稿,避免旧草稿复活。
  clearAskDraft(askId)
  const entry = pendingAsks.get(askId)
  if (!entry) return
  pendingAsks.delete(askId)
  removeAppNotification(entry.notificationId)
  // 回放期间静默注册(emitted=false)的 ask 被 settle:从未向 UI 广播过 REQUESTED,
  // 跳过 CLEARED emit——悬浮窗从未显示,无需隐藏,避免无效闪烁。
  if (!entry.emitted) return
  domainEventBus.emit(DOMAIN_EVENTS.USER_INTERACTION_CLEARED, {
    taskId: entry.taskId,
    agentId: entry.agentId,
    interactionId: askId,
  })
}

/**
 * 任务终态时清掉该任务残留的挂起 ask(任务结束,问答无意义)。
 *
 * @param beforeSeq 触发清理的终态事件 seq(wire 字符串)。提供时**只结算 seq 早于该事件的
 *  ask**:懒加载翻页/展开旧轮会从磁盘折入**历史**终态事件(如任务曾失败后重跑再 ask,
 *  上翻 sentinel 折入旧 error 轮),它们早于新一轮的 ask.create,不得误清当前挂起 ask
 *  (regression:t_tb2g 旧 error 轮把新一轮 pending ask 清掉且 settledAskIds 永久压制,
 *  弹窗消失且无入口重开)。缺省(无 seq 语境,如 worker 连接失效的任务级清理)清全部。
 */
export function clearAsksOfTask(taskId: string, beforeSeq?: number | string | null): void {
  const bound = beforeSeq != null && String(beforeSeq) !== '' ? String(beforeSeq) : null
  for (const askId of Array.from(pendingAsks.keys())) {
    const entry = pendingAsks.get(askId)!
    if (entry.taskId !== taskId) continue
    if (bound != null && entry.seq != null) {
      const cmp = compareAskSeq(entry.seq, bound)
      if (cmp != null && cmp > 0) continue // ask 晚于终态事件:新一轮挂起,仍有效
    }
    settleAsk(askId)
  }
}

// ---- n 组件消费的既有 API(签名不变) ----

export function getPendingRuntimeUserInteraction(interactionId: string): UserInteractionRequest | null {
  return pendingAsks.get(interactionId)?.request ?? null
}

export function getPendingRuntimeUserInteractions(): UserInteractionRequest[] {
  return Array.from(pendingAsks.values())
    .map((entry) => entry.request)
    .sort((left, right) => left.createdAt - right.createdAt)
}

export function submitRuntimeUserInteractionResult(
  interactionId: string,
  result: Omit<UserInteractionResult, 'interactionId' | 'submittedAt'>,
): {
  taskId: string
  agentId: string
  request: UserInteractionRequest
  result: UserInteractionResult
} {
  const entry = pendingAsks.get(interactionId)
  if (!entry) {
    throw new Error('当前交互请求不存在或已结束')
  }
  const resolvedResult: UserInteractionResult = {
    ...result,
    interactionId,
    submittedAt: Date.now(),
  }
  // 用户作答 = worker 已确认落定(ask.resolved 事件随后到达):迟到实时帧不复活。
  settleAsk(interactionId, { workerConfirmed: true })
  replySender?.(entry.taskId, interactionId, toReplyPayload(result, entry.request))
  domainEventBus.emit(DOMAIN_EVENTS.USER_INTERACTION_RESOLVED, {
    taskId: entry.taskId,
    agentId: entry.agentId,
    result: resolvedResult,
  })
  return {
    taskId: entry.taskId,
    agentId: entry.agentId,
    request: entry.request,
    result: resolvedResult,
  }
}

export function cancelRuntimeUserInteraction(interactionId: string, _reason = '用户交互已取消'): void {
  settleAsk(interactionId)
}
