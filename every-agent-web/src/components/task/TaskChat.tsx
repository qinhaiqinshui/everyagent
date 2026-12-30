/**
 * 任务聊天页(hub 版,布局/样式照搬 n 分支同位置组件)。
 *
 * 视觉结构与 n 版一致:ChatShell(线程滚动区 + composer dock)+ RichComposer
 * 富输入框 + task-composer-footer(上下文电池 + 模型选择 + 发送/停止)。
 *
 * 消息区 = TaskRoundsPanel 连续线程视图:轮次结构(user/final/折叠标记/耗时)来自
 * taskStream 的 rounds 快照;每轮过程内容由 RoundDetail 按 startSeq/endSeq 从单一
 * items 切片渲染(懒加载:展开/尾轮滚动到占位元素才续拉)。worker 定向推送的流式事件与
 * 懒加载折入的事件共用同一份 items 并按 seq 去重排序。
 * taskStream 同时承担实时信号链:ask 卡片(全局 UserInteractionHost)、
 * agent 列表状态(agentStates)、上下文电池(usage)、taskModel、输入入队
 * (cancel)与重连校准。
 * 输入 = 纯文本(task.run 新建 / 运行中 task.run{taskId} 入队 / 终态 task.run{taskId} 续跑)。
 *
 * 草稿态:taskId 为 DRAFT_TASK_ID 时渲染 TaskDraftComposerPanel(与 n 版
 * 启动台草稿面板同构),首次发送经 task.run 建任务后,把当前草稿标签
 * 替换为真实任务标签。
 */
import React from 'react'
import type { ChatComposerDraftState, ChatComposerToken, LLMConfigProfile } from '@/types'
import ChatShell from './ChatShell'
import TaskRoundsPanel from './TaskRoundsPanel'
import ContextBattery from './ContextBattery'
import AgentListPanel, { type AgentListItem } from './AgentListPanel'
import TaskDraftComposerPanel from '@/components/taskComposer/TaskDraftComposerPanel'
import RichComposer, { applyComposerDraftChange, type ComposerDraftChange } from '@/components/richComposer/RichComposer'
import TaskModelControls from '@/components/taskComposer/TaskModelControls'
import type { InlineComposerHandle } from '@/components/taskComposer/InlineComposer'
import HScrollArea from '@/components/shared/HScrollArea'
import { ArrowDownIcon, ArrowRightIcon, StopIcon } from '../shared/AppGlyphs'
import { Button, InlineSpinner } from '@/components/shared/ui'
import { pluginDispatcher } from '@/plugin/PluginDispatcher'
import type { TaskRunSubmitContribution, TaskRunSubmitContributionProvider, ComposerPanelCtx } from '@/plugin/types'
import { ComposerDraftBridgeContext, type ComposerDraftBridgeValue } from '@/plugin/composerDraftBridge'
import { setComposerBridge } from '@/plugin/pluginRuntimeBridge'
import { useWorkspaceShell } from '@/components/app/WorkspaceShellContext'
import { useResponsiveViewport } from '@/hooks/useResponsiveViewport'
import { parseOpaqueTokenText, replaceComposerTokensForSubmission } from '@/composerToken/composerOpaqueToken'
import { parseTaskScopeTokens, upsertTaskToken, removeTaskToken, applyTaskToken, cancelTaskToken, extractSlashId, listTaskTokens } from '@/slash/taskScopedTokens'
import { slashCommandRegistry } from '@/slash/slashCommandRegistry'
import { createSnowflakeId } from '@/utils/snowflakeId'
import { taskQueryService } from '@/query/taskQueryService'
import { isTaskActive } from '@/task/taskStatusPresentation'
import type { AgentMetaSnapshot } from '@/task/agentLedger'
import type { ThreadItem } from '@/task/threadItem'
import { taskStore } from '@/task/taskStore'
import { taskStreamManager, type TaskStreamHandle } from '@/task/taskStream'
import { workspaceRegistry, type WorkspaceEntry } from '@/hub/workspaceRegistry'
import { modelConfigs, type ModelConfigInfo } from '@/hub/modelConfigs'
import { useHub } from '@/hub/HubProvider'
import { hubSession } from '@/hub/session'
import { DRAFT_TASK_ID, getDraftPreset, subscribeDraftPreset } from './taskChatDraft'
import {
  consumePendingTaskDraftLaunch,
  subscribeTaskDraftLaunch,
  type TaskDraftLaunchInput,
} from '@/components/taskComposer/taskDraftLaunchIntent'
import '@/components/task/chatPanel.css'

/** 草稿任务 ID 再导出(定义见 ./taskChatDraft,常量消费方从那里导入)。 */
export { DRAFT_TASK_ID }

/**
 * 距容器底部多少像素内视为「已贴近底部」：
 * 仅用于「滚动到底部」按钮显隐(超出该距离才显示按钮)，不参与跟随状态判定。
 */
const THREAD_SCROLL_TO_BOTTOM_THRESHOLD = 24

/**
 * Task 聊天页属性。
 */
export interface TaskChatProps {
  /** 当前打开的 taskId。 */
  taskId: string
  /** 可选：外部透传的会话 ID（复用同一任务标签时切换会话视图）。 */
  agentId?: string
  /** 该任务在当前主区是否处于聚焦显示状态。进入任务（从任务列表点开 / 切回已打开的任务）时自动滚动到底部。 */
  isActive?: boolean
}

/**
 * Task 聊天页(hub 版)。
 * 消息区 = TaskRoundsPanel 连续线程视图(rounds 快照 + RoundDetail 从单一 items 按轮切片);
 * taskStream 同时保留实时信号链(agentStates/usage/ask/输入/停止),
 * 任务状态/标题 = taskStore 镜像;界面更新依赖订阅推送。
 *
 * memo(渲染链最外层):props 全为标量(taskId/agentId/isActive)——Layout 对全部
 * 已打开标签 keep-alive 且每次自身渲染都重建各标签元素,memo 让未发生任何状态
 * 变化的标签(尤其后台标签)整体 bail out,不再重执行渲染子树;组件内部的订阅
 * (stream/taskStore)按 isActive 暂停 setState,后台标签既不重渲染也不产生渲染调度。
 */
function TaskChat({ taskId, agentId, isActive = false }: TaskChatProps) {
  const effectiveTaskId = taskId.trim()
  if (!effectiveTaskId) {
    throw new Error('Task 聊天页缺少有效 taskId')
  }
  const isDraft = effectiveTaskId === DRAFT_TASK_ID
  const shell = useWorkspaceShell()
  const { isMobile } = useResponsiveViewport()
  const hub = useHub()

  /**
   * 用户滚动控制标识（本次改造的核心单一语义）：
   * - false（默认）：只要线程内容长高（轮次内容新增/未闭合轮流式输出，经
   *   ResizeObserver 感知）就自动贴底；
   * - true：用户触碰了线程区域（pointerdown：鼠标按下 / 手指触摸），视为在自行浏览，即使内容长高也不滚动；
   * - 恢复只有显式动作：点击「滚动到底部」按钮。scroll 事件绝不翻转本标识
   *   （不置 true 也不置 false）——用户手动滚动、程序自动滚动之间不存在
   *   任何经 scroll 事件互相误触发的路径。
   */
  const userControllRef = React.useRef(false)
  // 用回调 ref 持有滚动容器节点：保证容器真正挂载后才绑定 scroll 监听。
  const threadScrollRefNode = React.useRef<HTMLDivElement | null>(null)
  // 观察线程内容容器尺寸变化：轮次卡片新增、未闭合轮流式输出、轮详情展开等都会
  // 异步撑高内容。用 ResizeObserver 跟随内容真实尺寸,只要自动跟随开启
  // (userControll=false)就立即贴底。另配 MutationObserver 捕获流式文本逐字符增长
  // 等「尺寸未变但 DOM 已变」的场景,双保险确保流式输出时刻滚动到位。
  const threadContentResizeObserverRef = React.useRef<ResizeObserver | null>(null)
  const threadContentMutationObserverRef = React.useRef<MutationObserver | null>(null)
  /**
   * 以输入框为锚点贴底：输入框（composer）固定在滚动容器下方,因此只要把滚动容器
   * 滚到最底（scrollTop = scrollHeight），最新内容就恰好落在输入框上方，
   * 底部流式状态行(轮播文字)也完整可见。
   * 仅在用户未手动接管滚动（userControll=false）时执行；scroll 事件不参与
   * 跟随状态翻转，故程序贴底的落点不引发任何副作用。
   *
   * 单帧合并(rAF 待决标记):三路触发源(ResizeObserver / MutationObserver /
   * items 布局 effect)在同一帧内多次调用只落一次 scrollTop 写——读 scrollHeight
   * 是强制同步布局,线程 DOM 越大越贵,高频帧下去重是流式期间布局抖动的直接解。
   */
  const scrollFollowRafRef = React.useRef(0)
  const scrollToBottomIfFollowing = React.useCallback(() => {
    if (userControllRef.current || scrollFollowRafRef.current) {
      return
    }
    scrollFollowRafRef.current = requestAnimationFrame(() => {
      scrollFollowRafRef.current = 0
      const node = threadScrollRefNode.current
      if (!node || userControllRef.current) {
        return
      }
      node.scrollTop = node.scrollHeight
    })
  }, [])
  // 「滚动到底部」按钮是否可见：用户远离底部时显示，回到底部自动隐藏。
  const [showScrollToBottom, setShowScrollToBottom] = React.useState(false)
  /** 用户触碰线程区域（pointerdown：鼠标按下 / 手指触摸）：立即接管滚动，暂停自动跟随。 */
  const armUserScrollIntent = React.useCallback(() => {
    userControllRef.current = true
  }, [])
  const handleThreadScroll = React.useCallback(() => {
    const node = threadScrollRefNode.current
    if (!node) {
      return
    }
    // 只管「滚动到底部」按钮显隐：距底超过阈值显示、贴近底部隐藏。
    //（相同布尔值 setState 时 React 会 bail out，不产生多余重渲染。）
    // 刻意不在这里碰 userControll：滚动位置(无论用户滚还是程序滚)绝不翻转
    // 跟随状态——恢复跟随只有「滚动到底部」按钮这一个入口，杜绝程序贴底
    // 与用户滚动之间任何互相误触发的路径。
    setShowScrollToBottom(getDistanceFromBottom(node) > THREAD_SCROLL_TO_BOTTOM_THRESHOLD)
  }, [])
  const threadScrollRef = React.useCallback((node: HTMLDivElement | null) => {
    const prev = threadScrollRefNode.current
    if (node === prev) {
      return
    }
    if (prev) {
      prev.removeEventListener('scroll', handleThreadScroll)
      prev.removeEventListener('pointerdown', armUserScrollIntent)
      if (threadContentResizeObserverRef.current) {
        threadContentResizeObserverRef.current.disconnect()
        threadContentResizeObserverRef.current = null
      }
      if (threadContentMutationObserverRef.current) {
        threadContentMutationObserverRef.current.disconnect()
        threadContentMutationObserverRef.current = null
      }
    }
    threadScrollRefNode.current = node
    if (node) {
      node.addEventListener('pointerdown', armUserScrollIntent)
      node.addEventListener('scroll', handleThreadScroll, { passive: true })
      // 首屏滚到底部交给下方 isActive 布局 effect。
      // 观察线程内容容器（滚动容器的唯一子节点 .nagent-thread）的尺寸变化。
      // 该子节点高度随轮次内容新增、未闭合轮流式输出、轮过程展开等异步变化，
      // 每次变高都在自动跟随开启时立即贴底。
      const content = node.firstElementChild as HTMLElement | null
      if (content && typeof ResizeObserver !== 'undefined') {
        const observer = new ResizeObserver(() => {
          scrollToBottomIfFollowing()
        })
        observer.observe(content)
        threadContentResizeObserverRef.current = observer
      }
      // 流式输出时 assistant 正文/思考链逐字符增长，某些节点（如 Markdown 代码块
      // 或富文本）尺寸变化可能滞后，但 DOM 一定在变。MutationObserver 保证任何
      // 内容推进都触发一次贴底,彻底解决「流式输出不滚动」问题。
      if (typeof MutationObserver !== 'undefined') {
        const mutationObserver = new MutationObserver(() => {
          scrollToBottomIfFollowing()
        })
        mutationObserver.observe(node, {
          childList: true,
          characterData: true,
          subtree: true,
        })
        threadContentMutationObserverRef.current = mutationObserver
      }
    }
  }, [armUserScrollIntent, handleThreadScroll, scrollToBottomIfFollowing])
  /** 点击「滚动到底部」：滚到真底并恢复自动跟随（userControll=false，后续流式继续贴底）——恢复跟随的唯一入口。 */
  const handleScrollToBottom = React.useCallback(() => {
    const node = threadScrollRefNode.current
    if (!node) {
      return
    }
    node.scrollTop = node.scrollHeight
    userControllRef.current = false
    setShowScrollToBottom(false)
  }, [])
  React.useEffect(() => {
    return () => {
      // 取消待决的贴底帧,避免卸载后回调触达已失效容器。
      if (scrollFollowRafRef.current) {
        cancelAnimationFrame(scrollFollowRafRef.current)
        scrollFollowRafRef.current = 0
      }
      if (threadContentResizeObserverRef.current) {
        threadContentResizeObserverRef.current.disconnect()
        threadContentResizeObserverRef.current = null
      }
      if (threadContentMutationObserverRef.current) {
        threadContentMutationObserverRef.current.disconnect()
        threadContentMutationObserverRef.current = null
      }
    }
  }, [])

  const [draft, setDraft] = React.useState<ChatComposerDraftState>({
    text: '',
    rawContent: '',
    tokens: [],
  })
  // 任务级底部 token（胶囊）：草稿态本地持有；真实任务从 slash.taskTokens.list
  // 拉取 + apply/cancel RPC 返回值 + slash.tokens.changed stream 事件更新。
  const [scopeTokens, setScopeTokens] = React.useState<ChatComposerToken[]>([])
  // ── ctx.ui.startNewTask 草稿启动（预填 + 自动发送）专用态 ──────────────
  // 模型选择覆盖（空 = 沿用全局记忆的选中配置）：启动预填的模型配置只作用于本次
  // 草稿，不改写用户的全局默认（modelConfigs.selectConfig 是全局 localStorage 偏好）；
  // 用户在下拉里手动选择时清空覆盖（显式选择优先）。
  const [draftModelOverride, setDraftModelOverride] = React.useState('')
  // 任务标题覆盖（空 = 沿用「首条输入原文」派生标题）：启动方（如 workflow「运行
  // 工作流」）指定的任务标题；提交成功后随草稿清理一起复位。
  const [draftTitleOverride, setDraftTitleOverride] = React.useState('')
  // 待自动发送标记：启动预填落盘（state 提交）后由 effect 模拟点发送按钮。
  const [draftLaunchSubmit, setDraftLaunchSubmit] = React.useState(false)
  // 草稿底部 token 默认预置（defaultSelected）是否已收束：启动自动发送须等它收束——
  // 否则 task.run 抢在预置完成前建任务，AI 审议等默认启用的任务级 token 会漏 apply。
  const [scopeSeedSettled, setScopeSeedSettled] = React.useState(false)
  // 队列面板「编辑」的回填不走这里:插件经自己的 ctx.ui.appendComposerText /
  // setComposerRawContent 回填(宿主已实现该 ui 契约,与 task-edit-resend 同一条路)。
  // 曾在此留一个 handleEditQueuedDraft 纯文本回调,但从未接线到 ComposerPanelCtx——
  // 注释让人误以为宿主已代劳,面板于是只删不回填;死代码已随该 bug 修复移除。
  const [submitting, setSubmitting] = React.useState(false)
  const [stopping, setStopping] = React.useState(false)
  const [error, setError] = React.useState('')
  // agent 选中态(点击输入框上方 agent 长条切换):非空时轮次视图按该 agent 过滤
  // (仅过滤已加载内容,不触发拉取,见 TaskRoundsPanel matches 谓词)。
  const [filterAgentId, setFilterAgentId] = React.useState('')

  // 插件提交贡献（如编辑重发的 editSeq metadata）：订阅各 provider 的变化通知，
  // 贡献变化（进入/退出编辑模式等）即重渲染以刷新提交按钮文案/样式。
  const [submitContributionVersion, setSubmitContributionVersion] = React.useState(0)
  React.useEffect(() => {
    const providers = pluginDispatcher.listRegisteredTaskRunSubmitContributionProviders()
    const unsubs = providers.map((provider) => provider.subscribe(() => setSubmitContributionVersion((v) => v + 1)))
    return () => {
      for (const unsub of unsubs) unsub()
    }
  }, [])
  // 提交按钮展示覆盖：取首个声明了 submitLabel/submitDanger 的贡献（核心不感知业务语义）。
  const submitOverride = React.useMemo(() => {
    if (isDraft) return null
    void submitContributionVersion
    for (const provider of pluginDispatcher.listRegisteredTaskRunSubmitContributionProviders()) {
      const contribution = provider.getContribution(effectiveTaskId)
      if (contribution && (contribution.submitLabel || contribution.submitDanger)) {
        return contribution
      }
    }
    return null
  }, [isDraft, effectiveTaskId, submitContributionVersion])

  // 实时信号链:订阅 taskStream(agentStates/contextUsage/taskModel/ask 等状态信号
  // 折叠推进即重渲染)。items 不再驱动线程渲染(旧首拉渲染路径已删除),只用于
  // 派生 agent 列表(子 agent 首次出现顺序与标题)。
  // 非激活(隐藏)标签暂停 UI 重渲染:Layout 对已打开标签 keep-alive(display:none 切换
  // 不卸载),隐藏期间若仍随推送 setState,重任务标签会在后台整树重渲染、拖慢全局。
  // 数据层不受影响(taskStream/folder 照常折叠,事件不丢),切回时激活补拍一次快照。
  const [stream, items] = useTaskStream(isDraft ? null : effectiveTaskId, isActive)
  // 任务状态/标题：订阅 taskStore 镜像(同样按激活态暂停 setState)。
  const entry = useTaskEntry(isDraft ? null : effectiveTaskId, isActive)

  // 单 worker 连接模型:同一时刻只保留一条 worker 数据连接(hubSession 启用某台 worker 时
  // 先断开并禁用其他 worker,见 session.disconnectOtherWorkers),故草稿态没有「选 worker」
  // 这一步——草稿 worker 恒取目录里当前唯一 connected 的那台(在线 presence + 数据连接 open)。
  // 它决定草稿的模型列表/工作区/slash/浏览目录数据源;老任务不参与(按任务归属 worker 定向,
  // 见 ownerWorkerId)。历史遗留配置(多台同时 enabled)下目录可能有多台 connected,取首个。
  const draftWorkerId = hub.directory.find((worker) => worker.connected)?.workerId ?? ''
  const activeWorkerId = isDraft ? draftWorkerId : (entry?.workerId ?? '')
  const ownerWorkerId = !isDraft ? (entry?.workerId ?? taskStore.get(effectiveTaskId)?.workerId ?? '') : ''

  // 任务级底部 token 回显：草稿态清空（草稿只本地持有）；真实任务从
  // slash.taskTokens.list 拉取初始值，apply/cancel RPC 返回值更新，
  // slash.tokens.changed stream 事件实时同步。
  React.useEffect(() => {
    if (isDraft) {
      setScopeTokens([])
      return
    }
    // 优先用 stream 推送的 slashTokens（slash.tokens.changed 事件）；
    // stream 尚未推送时从 listTaskTokens RPC 拉取初始值。
    if (stream?.state.slashTokens) {
      setScopeTokens(parseTaskScopeTokens(stream.state.slashTokens))
      return
    }
    let cancelled = false
    void listTaskTokens(effectiveTaskId).then((tokens) => {
      if (cancelled) return
      // stream 推送可能在此期间到达并已更新，避免覆盖
      if (!stream?.state.slashTokens) {
        setScopeTokens(parseTaskScopeTokens(tokens))
      }
    }).catch((error) => {
      console.warn('[slash] listTaskTokens 失败', error)
    })
    return () => { cancelled = true }
  }, [isDraft, effectiveTaskId, stream?.state.slashTokens])

  /**
   * 新建任务时默认选中的 `/` 项（defaultSelected=true）：草稿进入 / 切换 worker 时
   * 按 slash 候选的该字段预置任务级底部 token（bottom 结果进 scopeTokens，用户仍可 ✕ 取消）。
   * 走与用户点击相同的 item.select(item)（草稿态无 taskId → 不触发业务 onSelect 置位），
   * 提交时随 task.run 建后逐个 apply（slash 层自管存储）。
   *
   * 收束信号 scopeSeedSettled：预置是异步 RPC（list + select），启动自动发送
   * （ctx.ui.startNewTask）须等它收束再提交，否则默认启用的任务级 token
   * （AI 审议等）会因提交抢跑而漏 apply。失败也收束（finally），不阻塞发送。
   */
  React.useEffect(() => {
    if (!isDraft || !draftWorkerId) {
      return
    }
    setScopeSeedSettled(false)
    let cancelled = false
    void (async () => {
      try {
        const items = await slashCommandRegistry.list(draftWorkerId)
        if (cancelled) {
          return
        }
        for (const item of items.filter((it) => it.defaultSelected === true)) {
          const raw = await item.select(item)
          if (cancelled) {
            return
          }
          const results = Array.isArray(raw) ? raw : [raw]
          for (const result of results) {
            if (result.position !== 'bottom') {
              continue
            }
            const scopeToken = buildScopeToken(result.token, result.id ?? item.id)
            if (scopeToken) {
              setScopeTokens((cur) => upsertTaskToken(cur, scopeToken))
            }
          }
        }
      } catch (error) {
        console.warn('[slash] 默认选中项预置失败', error)
      } finally {
        if (!cancelled) {
          setScopeSeedSettled(true)
        }
      }
    })()
    return () => {
      cancelled = true
    }
  }, [isDraft, draftWorkerId])

  /**
   * 内联胶囊 ✕ 删除上报：对含 slashId 的 token 触发 cancelTaskToken（不传 taskId，
   * 内联不持久化）。任务域行为收敛在使用方（RichComposer 本体只透传回调）。
   */
  const handleRemoveInlineToken = React.useCallback((token: ChatComposerToken) => {
    const slashId = extractSlashId(token.opaqueText)
    if (slashId) {
      void cancelTaskToken({ id: slashId, token: token.opaqueText })
    }
  }, [])

  /**
   * 选中 bottom 项 → 底部胶囊（乐观） + applyTaskToken 落盘（草稿仅本地持有）。
   * 返回 applyTaskToken 的 Promise（catch 后不 reject,只 setError）：RichComposer
   * 对联动多胶囊（无人值守 + AI 审议）会逐个 await——先落盘前者再 apply 后者,消除并行
   * RPC 的 meta 写竞态（worker 端 SlashTaskScopeStore 亦按任务串行化,双保险）。
   */
  const handleAddTaskScopeToken = React.useCallback(({ id, token }: { id: string; token: string }) => {
    const scopeToken = buildScopeToken(token, id)
    if (!scopeToken) {
      return
    }
    if (isDraft) {
      setScopeTokens((cur) => upsertTaskToken(cur, scopeToken))
      return
    }
    setScopeTokens((cur) => upsertTaskToken(cur, scopeToken))
    return applyTaskToken({ taskId: effectiveTaskId, id, token }).then((tokens) => {
      // RPC 返回最新 token 列表，直接同步（覆盖乐观更新）
      setScopeTokens(parseTaskScopeTokens(tokens))
    }).catch((applyError) => {
      setError(applyError instanceof Error ? applyError.message : '应用任务级 token 失败')
    })
  }, [isDraft, effectiveTaskId])

  /** 底部 ✕ → 移除胶囊（乐观）+ cancelTaskToken；草稿不传 taskId（仅业务 onCancel）。 */
  const handleRemoveTaskScopeToken = React.useCallback(({ id, token }: { id?: string; token: string }) => {
    setScopeTokens((cur) => removeTaskToken(cur, { id, opaque: token }))
    if (isDraft) {
      void cancelTaskToken({ id, token })
      return
    }
    void cancelTaskToken({ id, token, taskId: effectiveTaskId }).then(({ tokens }) => {
      // RPC 返回最新 token 列表，直接同步（覆盖乐观更新）
      setScopeTokens(parseTaskScopeTokens(tokens))
    })
  }, [isDraft, effectiveTaskId])

  // 模型配置列表(worker config.get 校准 + config.changed 感知;apiKey 恒为掩码)。
  // 多 worker:按 activeWorkerId 定向订阅(草稿=所选 worker,老任务=任务归属 worker)。
  const [modelsVersion, setModelsVersion] = React.useState(0)
  React.useEffect(() => {
    if (!draftWorkerId) return
    return modelConfigs.subscribeFor(draftWorkerId, () => setModelsVersion((v) => v + 1))
  }, [draftWorkerId])
  React.useEffect(() => {
    if (!ownerWorkerId) return
    return modelConfigs.subscribeFor(ownerWorkerId, () => setModelsVersion((v) => v + 1))
  }, [ownerWorkerId])
  void modelsVersion
  const llmProfiles = React.useMemo(
    () => modelConfigs.currentFor(activeWorkerId).map(toModelProfile),
    [modelsVersion, activeWorkerId],
  )
  // 草稿选中模型：启动预填覆盖（ctx.ui.startNewTask 的 modelConfigId，只作用于本次
  // 草稿）> 全局记忆选中。用户手动选择时清空覆盖（见 handleSelectLlmConfig）。
  const selectedLlmConfigId = isDraft
    ? (draftModelOverride || modelConfigs.selectedConfigIdFor(draftWorkerId))
    : ''

  const handleSelectLlmConfig = React.useCallback((configId: string) => {
    // 用户显式选择优先：清空启动预填的草稿级覆盖，回落全局记忆选中（selectConfig 落
    // localStorage，是「新建任务的默认模型」全局偏好，不为一次启动预填而改写）。
    setDraftModelOverride('')
    modelConfigs.selectConfig(configId)
  }, [])

  // 已创建(旧)任务:模型下拉直接取后端下发的「全部可用模型」(modelConfigs.current,
  // 源自 worker config.get),不再用 task 持久化的单一冻结模型当列表——这样旧任务也能
  // 切到其他模型。选中项默认跟随任务冻结的 configId(只要该模型仍在可用列表内);
  // 用户一旦在下拉里切换,即以所选模型用于下一轮续跑。
  const taskModel = stream?.state.taskModel ?? null
  const frozenConfigId = entry?.configId || taskModel?.configId || ''

  // 用户显式切换后的模型;为空代表沿用任务冻结模型。切换任务时清空(回归跟随冻结模型)。
  const [taskModelOverride, setTaskModelOverride] = React.useState('')
  React.useEffect(() => {
    setTaskModelOverride('')
  }, [effectiveTaskId])

  // 下拉实际选中项:用户切换 > 任务冻结模型(仍在列表内) > 列表首个。
  const selectedForTask = React.useMemo(() => {
    if (taskModelOverride) {
      return taskModelOverride
    }
    if (frozenConfigId && llmProfiles.some((p) => p.id === frozenConfigId)) {
      return frozenConfigId
    }
    return llmProfiles[0]?.id ?? ''
  }, [taskModelOverride, frozenConfigId, llmProfiles])

  // 选中模型的思考强度(仅展示用;旧任务不渲染思考强度下拉,见下方 footer 未传 options)。
  const selectedTaskReasoningEffort = React.useMemo(
    () => llmProfiles.find((p) => p.id === selectedForTask)?.reasoningEffort ?? '',
    [selectedForTask, llmProfiles],
  )

  const status = entry?.status ?? 'idle'
  // 主 agent 稳定 Id(taskStore 透传 worker TaskSummary.mainAgentId):agent 列表首项标识、
  // 归一线程内主 agent 消息的映射键(线程内主 agent 消息 agentId 为空串,见 agents 派生)。
  const mainAgentId = entry?.mainAgentId ?? ''
  /**
   * 派生用主 agent id:记住最近一次解析到的非空值。
   *
   * 任务生命周期内主 agent id 恒定(worker meta 里的 stable id),但 taskStore 镜像每次全量
   * 校准(`refresh()` 先 `tasks.clear()` 再回填;worker presence / 工作区注册表变更都会触发)
   * 都可能让 `entry` 瞬间缺失 → mainAgentId 塌成空串。agent 名单与「只看该 agent」的选中键
   * 都以此为锚:一旦塌空,主胶囊连带消失、名单长度跌破 2 → 整行卸载重建,选中描边一闪而逝
   * (2026-10 排查:运行中子 agent 胶囊点不出稳定选中态)。这里只做展示/过滤键的兜底,
   * 不改写镜像。
   */
  const mainAgentIdRef = React.useRef('')
  if (mainAgentId) {
    mainAgentIdRef.current = mainAgentId
  }
  const stableMainAgentId = mainAgentId || mainAgentIdRef.current
  // 当前任务是否处于活动态(running/waiting-user)：决定右下角按钮是「停止」还是「发送」（两者合并为同一按钮位）。
  // 终态任务直接发送即可继续对话(worker 冷启动再运行,状态自动翻回 running)。
  const isTaskRunning = isTaskActive(status)

  // ── 单一真相源消息区 ────────────────────────────────────────────────
  // 线程渲染数据只来自 useTaskStream 返回的 items(store.state.items 实时快照):
  // items = 纯 wire 折叠产物(未闭合尾轮尾段事件、懒加载分页、worker 定向推送的流式事件
  // 全部由 taskStream 折入同一份并按 seq 去重排序);轮骨架(user 气泡/折叠条/final 摘要)
  // 由 TaskRoundsPanel 按 rounds 快照合成渲染,不进 items(画板纯化,§8.3)。

  // 续跑校准:任务状态从非活动态翻回活动态(发送续跑 / 他端续跑)时——
  // 实时信号链重开(stream.resync:重拉 rounds + 重新订阅推送,续喂
  // agentStates/usage/ask 等状态信号,并按 live 续轮询)。消息区只消费
  // useTaskStream 返回的 items 单一真相源,resync 会让 store 重新建齐 items。
  // running ⇄ waiting-user 属于活动态内部翻转(ask 挂起/回答),不触发 resync。
  const prevStatusRef = React.useRef(status)
  React.useEffect(() => {
    if (!isTaskActive(prevStatusRef.current) && isTaskActive(status)) {
      void stream?.resync().catch(() => {
        // 校准失败不打断界面:后续事件驱动刷新会自然收敛。
      })
    }
    prevStatusRef.current = status
  }, [status, stream])

  // 外部透传的会话参数入口：复用同一任务标签（id 不变）时，传入不同 agentId 即选中
  // 该 agent(轮次视图下仅高亮);组件实例不卸载，内部状态（滚动/草稿）保留。
  // agentId 未提供时不强制覆盖用户手动选择的会话。
  React.useEffect(() => {
    if (agentId) {
      setFilterAgentId(agentId)
    }
  }, [agentId])

  // 进入任务 / 切回任务页：
  // - 首次打开该任务标签时贴底并恢复自动跟随（userControll=false），
  //   让用户直接看到最新消息。
  // - 之后切走到其他标签再切回，不动滚动条——原位置保持。
  const hasActivatedRef = React.useRef(false)
  React.useLayoutEffect(() => {
    if (!isActive) {
      return
    }
    if (hasActivatedRef.current) {
      // 已激活过，切回不动滚动。
      return
    }
    hasActivatedRef.current = true
    userControllRef.current = false
    const node = threadScrollRefNode.current
    if (!node) {
      return
    }
    requestAnimationFrame(() => {
      const current = threadScrollRefNode.current
      if (!current || !isActive) {
        return
      }
      current.scrollTo({ top: current.scrollHeight, behavior: 'auto' })
    })
  }, [isActive])

  // 流式数据驱动贴底补帧：每次收到 worker 推送（items 引用变更，含未闭合轮流式
  // delta/thinking 折叠推进）且用户未接管滚动（userControll=false）时立即贴底，
  // 确保最新内容稳定落在输入框上方。与 ResizeObserver / MutationObserver 互为冗余，
  // 三者都只做幂等的 scrollTop=scrollHeight，不会互相干扰。
  React.useLayoutEffect(() => {
    if (userControllRef.current) {
      return
    }
    const node = threadScrollRefNode.current
    if (!node) {
      return
    }
    scrollToBottomIfFollowing()
  }, [items, scrollToBottomIfFollowing])

  /**
   * 草稿内容变化（内联编辑器上报：输入 / 插入 / 移除胶囊）。
   */
  const handleChangeDraft = React.useCallback((next: ComposerDraftChange) => {
    setDraft((current) => applyComposerDraftChange(current, next))
  }, [])

  // 工作区注册表镜像:草稿选择器数据源(多工作区并行,新任务必须挂靠某个目录)。
  const [, setRegistryVersion] = React.useState(0)
  React.useEffect(() => workspaceRegistry.subscribe(() => setRegistryVersion((v) => v + 1)), [])
  // 草稿显式选择的工作区:初始/切换取任务页组"+"落下的预设(草稿标签常驻复用,
  // 点其他组的"+"也能即时切换,草稿文本保留);未选时默认最近活动的工作区。
  const [draftWorkspaceOverride, setDraftWorkspaceOverride] = React.useState(getDraftPreset().workspace)
  React.useEffect(() => subscribeDraftPreset((preset) => {
    if (preset.workspace) setDraftWorkspaceOverride(preset.workspace)
  }), [])
  // 草稿态工作区按当前连接 worker 定向;老任务用任务归属 worker,此处不参与。
  const draftWorkspaces: WorkspaceEntry[] = draftWorkerId ? workspaceRegistry.workspacesOf(draftWorkerId) : []
  // 有效草稿工作区(开始页新建任务的默认落点):显式选择/预设 > 当前连接 worker 最近活动的
  // 工作区(与任务面板/文件管理器「最近活动的在最上面」同口径,见 workspaceRegistry.recentRootOf)
  // > 全局最近活动根(无 worker 时兜底)。
  const effectiveDraftWorkspace = draftWorkspaceOverride
    || (draftWorkerId ? workspaceRegistry.recentRootOf(draftWorkerId) ?? '' : workspaceRegistry.primaryRoot() || '')
  const handleSelectDraftWorkspace = React.useCallback((root: string) => {
    setDraftWorkspaceOverride(root)
  }, [])
  const handlePickDraftWorkspace = React.useCallback((path: string) => {
    // 延迟注册:浏览确认只记待选目录,不上报 workspaces.add(多次浏览不再留空工作区);
    // 真正注册发生在 handleSubmit 的 task.run(worker 端 resolve 即注册并广播)。
    setDraftWorkspaceOverride(path)
  }, [])

  /**
   * 提交当前 Task 的下一轮输入。
   */
  const handleSubmit = React.useCallback(() => {
    if (submitting) {
      return
    }
    // 提交给 AI 前，把内联占位（opaque token，如 `@` 文件引用）替换成可读文本；
    // 展示用的 rawContent 仍保留内联胶囊（opaque 原样），随输入一并持久化，
    // 供 worker 在 user.message 事件/轮次摘要里带回，前端回放据此还原文件胶囊。
    const aiText = replaceComposerTokensForSubmission(draft.rawContent, draft.tokens).trim()
    const rawContent = draft.rawContent
    if (!aiText) {
      return
    }
    if (isDraft && !draftWorkerId) {
      setError('尚未连接 worker:请在设置页连接一台 worker 后再新建任务')
      return
    }
    if (isDraft && !effectiveDraftWorkspace) {
      setError('请先选择工作区:新建任务必须挂靠某个目录')
      return
    }
    if (!isDraft && !stream) {
      setError('任务流不可用，请检查 hub 连接')
      return
    }

    setError('')
    setSubmitting(true)
    // 发送即恢复自动跟随：用户可能此前手动上滚接管了滚动（userControll=true）。
    // 一旦发送新消息，立即置回 false，确保本轮用户消息与后续回复都能自动滚入视图。
    userControllRef.current = false
    // 插件提交贡献（如编辑重发的 editSeq metadata）：提交时实时收集，核心透传不解释。
    const submitContributions = isDraft ? [] : collectTaskRunSubmitContributions(effectiveTaskId)
    const mergedMetadata = Object.assign(
      {},
      ...submitContributions.map(({ contribution }) => contribution.metadata ?? {}),
    ) as Record<string, unknown>
    const contributionMetadata = Object.keys(mergedMetadata).length > 0 ? mergedMetadata : undefined
    void (async () => {
      try {
        if (isDraft) {
          // 草稿首次发送：建任务（worker 立即开跑），替换草稿标签。
          // workspace 必填:草稿选择器的有效值(显式选择/预设 > 最近活动工作区)。
          // 任务级底部 token 在任务创建后通过 slash.taskTokens.apply 逐个写入
          // (slash 层自管 slash-tokens.json,不走 task.run 参数)。
          // 标题：启动预填覆盖（ctx.ui.startNewTask 的 title，如「运行工作流：<名>」）
          // > 首条输入原文。
          const taskTitle = draftTitleOverride || rawContent || aiText
          const newTaskId = await taskQueryService.runTask(aiText, {
            title: taskTitle,
            configId: selectedLlmConfigId || undefined,
            workspace: effectiveDraftWorkspace || undefined,
            workerId: draftWorkerId,
            rawContent,
          })
          // 任务创建后，把草稿态持有的 scope token 逐个 apply 到新任务
          for (const t of scopeTokens) {
            if (t.opaqueText && t.opaqueText.length > 0) {
              try {
                await applyTaskToken({ taskId: newTaskId, id: t.slashId ?? extractSlashId(t.opaqueText) ?? '', token: t.opaqueText })
              } catch (e) {
                console.warn('[slash] 建后 apply 任务级 token 失败', e)
              }
            }
          }
          setDraft({ text: '', rawContent: '', tokens: [], activeTokenId: undefined })
          // 启动预填的草稿级覆盖随提交收束复位（模型/标题只作用于本次任务）。
          setDraftModelOverride('')
          setDraftTitleOverride('')
          // 新任务页回显由其任务页的 listTaskTokens / slash.tokens.changed 负责。
          setScopeTokens([])
          // 先关草稿标签、再打开真实任务标签并激活:顺序不能反——若先 openTaskChatTab,
          // 紧接着 closeWorkspaceTab 关闭草稿时,内部按旧闭包 activeWorkspaceTabId(草稿)
          // 重算 next-active 并覆盖激活,新任务标签刚被激活就被切走。
          shell.closeWorkspaceTab(`task:${DRAFT_TASK_ID}` as const)
          shell.openTaskChatTab({ taskId: newTaskId, title: taskTitle })
          return
        }
        if (isTaskRunning) {
          // 运行中:task.run{taskId} 入队(输入框上方队列面板实时可见,轮次间消费)。
          await taskQueryService.runTask(aiText, {
            taskId: effectiveTaskId,
            configId: selectedForTask || undefined,
            rawContent,
            metadata: contributionMetadata,
          })
        } else {
          // 终态:task.run{taskId} 冷启动续跑(载入历史,状态翻回 running)。
          // 带上当前输入框选定的模型,使旧任务也能切换到其他模型。
          await taskQueryService.runTask(aiText, {
            taskId: effectiveTaskId,
            configId: selectedForTask || undefined,
            rawContent,
            metadata: contributionMetadata,
          })
        }
        // 提交成功：通知各贡献 provider（如编辑重发清除编辑目标）。
        for (const { provider } of submitContributions) {
          provider.onSubmitted?.(effectiveTaskId)
        }
        setDraft({ text: '', rawContent: '', tokens: [], activeTokenId: undefined })
      } catch (submitError) {
        setError(submitError instanceof Error ? submitError.message : 'Task 提交失败')
      } finally {
        setSubmitting(false)
      }
    })()
  }, [draft, isDraft, draftWorkerId, selectedLlmConfigId, draftTitleOverride, submitting, stream, shell, effectiveDraftWorkspace, isTaskRunning, effectiveTaskId, selectedForTask, scopeTokens])

  /**
   * ctx.ui.startNewTask 草稿启动消费（宿主动作方法）：把预填意图原子应用到本草稿
   * ——输入内容（含胶囊原串）、模型选择覆盖、工作区、标题覆盖，随后置自动发送标记。
   * 双通道（pending 槽 + 订阅）见 taskDraftLaunchIntent 模块头注释；本组件是唯一订阅方。
   */
  const applyDraftLaunch = React.useCallback((launch: TaskDraftLaunchInput) => {
    if (launch.rawContent) {
      // 整体替换草稿（与草稿桥 setRawContent 同口径）：既有草稿内容让位于启动预填。
      setDraft({ text: launch.rawContent, rawContent: launch.rawContent, tokens: [], activeTokenId: undefined })
    }
    if (launch.modelConfigId) {
      setDraftModelOverride(launch.modelConfigId)
    }
    if (launch.workspace) {
      setDraftWorkspaceOverride(launch.workspace)
    }
    if (launch.title) {
      setDraftTitleOverride(launch.title)
    }
    setDraftLaunchSubmit(true)
  }, [])

  React.useEffect(() => {
    if (!isDraft) {
      return
    }
    // 首挂消费 pending：startNewTask 先 openTab 再 request，草稿页此前未挂载时
    // 意图留在槽位，React commit 挂载本组件后才在此兑现（读后清空）。
    const pendingLaunch = consumePendingTaskDraftLaunch()
    if (pendingLaunch) {
      applyDraftLaunch(pendingLaunch)
    }
    return subscribeTaskDraftLaunch((launch) => {
      // 订阅即时兑现：草稿页本就挂载（激活或隐藏）时的通知路径；兑现同时清空
      // pending（防草稿页关闭重开后陈旧 pending 二次启动）。
      const consumed = consumePendingTaskDraftLaunch() ?? launch
      applyDraftLaunch(consumed)
    })
  }, [isDraft, applyDraftLaunch])

  /**
   * 启动自动发送：预填落盘（state 提交）后模拟用户点发送按钮——走 handleSubmit
   * 同一入口，任务经原有建立路径创建（task.run + 任务级默认 token apply）。
   * 等待底部 token 默认预置收束（scopeSeedSettled）再发：AI 审议等默认启用的
   * 任务级 token 才不会漏 apply；预填内容为空（异常防御）不发送。
   */
  React.useEffect(() => {
    if (!isDraft || !draftLaunchSubmit || !scopeSeedSettled) {
      return
    }
    setDraftLaunchSubmit(false)
    if (!draft.rawContent.trim()) {
      return
    }
    handleSubmit()
  }, [isDraft, draftLaunchSubmit, scopeSeedSettled, draft.rawContent, handleSubmit])

  /**
   * 停止当前 Task。
   */
  const handleStop = React.useCallback(() => {
    if (!stream || !isTaskRunning || stopping) {
      return
    }
    setError('')
    setStopping(true)
    void stream.cancel()
      .catch((stopError) => {
        setError(stopError instanceof Error ? stopError.message : '停止 Task 失败')
      })
      .finally(() => {
        setStopping(false)
      })
  }, [isTaskRunning, stopping, stream])

  /**
   * 输入框草稿桥接：提供给插件（如编辑重发按钮）回填草稿的通用能力，
   * 核心不感知具体业务。
   */
  const composerEditorHandleRef = React.useRef<InlineComposerHandle | null>(null)
  const composerDraftBridge = React.useMemo<ComposerDraftBridgeValue>(() => ({
    appendText: (text: string) => {
      setError('')
      setDraft((current) => {
        const next = (current.rawContent ?? '') + (text || '')
        return { text: next, rawContent: next, tokens: [], activeTokenId: undefined }
      })
    },
    setRawContent: (rawContent: string) => {
      setError('')
      setDraft({ text: rawContent, rawContent, tokens: [], activeTokenId: undefined })
    },
    // 光标处插入：优先走内联编辑器命令式句柄（真实胶囊 DOM + 保留既有草稿结构，
    // 落位在编辑器当前光标——用户最后停留的输入位置）；编辑器尚未挂载（理论上
    // 桥注入时子组件已完成挂载，此分支仅防御性兜底）退化为 rawContent 末尾追加，
    // 重建 DOM 时由 splitComposerRawContent 从 opaque 串还原胶囊。
    insertAtCaret: (rawContent: string) => {
      setError('')
      const editor = composerEditorHandleRef.current
      if (editor) {
        if (parseOpaqueTokenText(rawContent)) {
          editor.insertOpaqueToken(rawContent)
        } else {
          editor.insertText(rawContent)
        }
        return
      }
      setDraft((current) => {
        const next = (current.rawContent ?? '') + (rawContent || '')
        return { text: next, rawContent: next, tokens: [], activeTokenId: undefined }
      })
    },
  }), [])

  // 插件草稿桥接：把输入框草稿写能力注入非 React 模块 holder，
  // 供插件 ctx.ui.appendComposerText 同步调用（替代 ComposerDraftBridgeContext 直接读取）。
  // 仅在标签页激活时注入：多个任务标签页并存时，composerBridge 是模块级单例，
  // 只有当前激活的 TaskChat 才应持有写权——否则切换标签后 bridge 仍指向旧实例，
  // 编辑重发回填会写入非激活标签的 draft，激活标签的输入框不更新。
  // 无 cleanup：不活跃时不清空 bridge，而是让下一个激活标签的 effect 覆盖写入，
  // 避免「A 清空→B 写入」与「B 写入→A 清空」两种树序下 bridge 结果不一致的竞态。
  React.useEffect(() => {
    if (!isActive) return
    setComposerBridge(composerDraftBridge)
  }, [composerDraftBridge, isActive])

  // 从线程派生 agent 列表:主 agent(mainAgentId,task 层传入的固定 id)恒在首位,
  // 子 agent 按首次出现顺序。折叠器内主 agent 键即 mainAgentId(缺 agentId 的旧形态
  // 事件也已在折叠入口归一),此处 rawKey || stableMainAgentId 是双保险。
  // 除 items 外还并入 agentMeta 的子 agent 键(task.agents 台账 seed):历史任务过程内容
  // 未懒加载、items 尚无子 agent 消息时,胶囊列表也能显示全部子 agent(items 派生优先,
  // meta 补齐追加在后;title 取 resolveAgentTitle 优先,兜底 meta.title)。
  //
  // ── 名单「只增不减」 ──────────────────────────────────────────
  // 上面两个数据源在运行中会**整瞬间塌缩**:任务状态从非活动翻回活动时聊天页会 stream.resync()
  // (= open → folder.reset(),items 全清后重拉——台账 store folder.ledger 不随 reset 清,
  // 但 items 派生名单在重拉回填前仍有空窗),task.agents 台账也是
  // 异步补回。名单一旦塌成只剩主 agent,AgentListPanel 按「≤1 个 agent 不渲染」整行卸载,
  // 胶囊连同刚点上的选中描边一起消失、DOM 节点被拆掉后点击还会落空——这正是「选中效果一闪
  // 而逝」。一个任务的 agent 集合只会新增、不会消失,故此处按 agentId 单调累积名单:
  // **成员与顺序冻结**,标题/状态/用量仍每帧取实时值(见 agentListItems)。
  const agentMeta = stream?.folder.ledger.agentMeta
  const agentRosterRef = React.useRef<Map<string, string>>(new Map())
  const agents = React.useMemo(() => {
    const seen = new Map<string, string>()
    if (stableMainAgentId) {
      seen.set(stableMainAgentId, '主 agent')
    }
    for (const item of items) {
      // ThreadItem.agentId 即归属键(折叠器写入,事件缺 agentId 已在入口归一;
      // 空串 = mainAgentId 未灌入的极早期形态,此处 || stableMainAgentId 双保险)。
      const rawKey = item.agentId
      const agentKey = rawKey || stableMainAgentId
      if (agentKey && !seen.has(agentKey)) {
        seen.set(agentKey, stream?.resolveAgentTitle(rawKey) ?? rawKey)
      }
    }
    if (agentMeta) {
      for (const [agentId, meta] of Object.entries(agentMeta)) {
        // 键语义:主 agent = mainAgentId(已由名单首位占位,跳过);子 = 子 id。
        if (stream?.folder.isMain(agentId) || seen.has(agentId)) {
          continue
        }
        seen.set(agentId, stream?.resolveAgentTitle(agentId) ?? meta.title ?? agentId)
      }
    }
    // 并入既往已见但本轮数据缺席的 agent(resync reset / 台账晚到的空窗期)。
    for (const [agentId, title] of agentRosterRef.current) {
      if (!seen.has(agentId)) {
        seen.set(agentId, title)
      }
    }
    agentRosterRef.current = seen
    return [...seen.entries()].map(([agentId, title]) => ({ agentId, title }))
  }, [items, stream, stableMainAgentId, agentMeta])

  // agent 长条列表项:状态来自台账 store folder.ledger.agentStates(主 agent 键 = mainAgentId,子 agent 键 = 子 id);
  // meta 同源(键:主 = mainAgentId,子 = 子 id)→ 悬停信息卡数据 + 子 agent 胶囊底部上下文用量线
  // (contextRatio = contextUsed / contextWindow,clamp 到 0~1;无数据 undefined)。
  const agentListItems = React.useMemo<AgentListItem[]>(() => {
    const states = stream?.folder.ledger.agentStates ?? {}
    const metas = agentMeta ?? {}
    const entryStatus = entry?.status ?? 'idle'
    // 任务终态判定:completed/stopped/error 时,任务状态是主 agent 的权威状态。
    const entryStatusTerminaled = entryStatus === 'completed' || entryStatus === 'stopped' || entryStatus === 'error'
    return agents.map((agent) => {
      const isMain = agent.agentId === stableMainAgentId
      const meta = isMain ? metas[stableMainAgentId] : metas[agent.agentId]
      const contextUsed = meta?.contextUsed
      const contextWindow = meta?.contextWindow
      const contextRatio = contextUsed != null && contextWindow != null && contextWindow > 0
        ? Math.min(1, Math.max(0, contextUsed / contextWindow))
        : undefined
      return {
        agentId: agent.agentId,
        title: agent.title,
        status: isMain
          // 主 agent:任务终态时,任务状态(entry.status)是权威——流事件台账状态可能被
          // cancelled 等事件设为 stopped 而与实际任务终态(completed)不一致;
          // 非终态时流事件优先(反映 running/waiting-user 实时状态)。
          ? (entryStatusTerminaled
            ? entryStatus
            : (states[stableMainAgentId] ?? (entryStatus ?? 'idle')))
          : (states[agent.agentId] ?? 'idle'),
        isMain,
        meta,
        contextRatio,
      }
    })
  }, [agents, stableMainAgentId, stream, agentMeta, entry?.status])

  // 电池详情卡数据(任务级汇总):任务下全部 agent(主 + 子)聚合——累计 tokens
  // (输入/输出/合计,每 agent 累计值)与上下文占用/窗口(每 agent 最近一轮)逐 agent
  // 累加;创建时间用任务创建时间(entry.createdAt);模型取各 agent 快照去重拼接。
  // 上下文占用优先取 worker 聚合快照(entry.contextUsage,与电池填充同源同值),
  // 缺省(未建流/旧数据)时回退 agentMeta 逐项求和;无任何数据时返回 null,电池内部
  // 由 monitor 快照兜底构造。
  //
  // 该项**不代表任何单个 agent**(isAggregate=true → 卡片标「全部 agent」+ 任务级汇总
  // 徽标、不渲染 agentId 行):此前这里借主 agent 的 agentId/isMain 整形,电池详情卡因此
  // 长得像主 agent 的卡片、把「Σ 全部 agent」读成主 agent 自己的用量(2026-10 修复)。
  // 主 agent 卡片(agentListItems 中的 isMain 项)只显示其自身用量,数据源与子 agent
  // 一致(agentMeta[mainAgentId] ← 台账 + 流内 usage 事件)。
  const batteryItem = React.useMemo<AgentListItem | null>(() => {
    const mainItem = agentListItems.find((item) => item.isMain) ?? null
    const metas = agentListItems
      .map((item) => item.meta)
      .filter((meta): meta is AgentMetaSnapshot => Boolean(meta))
    const usage = entry?.contextUsage
    if (metas.length === 0 && !usage) {
      return null
    }
    const sumMeta = (pick: (meta: AgentMetaSnapshot) => number | undefined): number | undefined => {
      let total = 0
      let hasValue = false
      for (const meta of metas) {
        const value = pick(meta)
        if (value != null) {
          total += value
          hasValue = true
        }
      }
      return hasValue ? total : undefined
    }
    const models: string[] = []
    for (const meta of metas) {
      if (meta.model && !models.includes(meta.model)) {
        models.push(meta.model)
      }
    }
    const contextUsed = usage
      ? (usage.promptTokens ?? usage.totalTokens ?? 0)
      : sumMeta((meta) => meta.contextUsed)
    const contextWindow = usage && usage.maxTokens > 0
      ? usage.maxTokens
      : sumMeta((meta) => meta.contextWindow)
    // 汇总项无 agent 身份:agentId 留空(卡片渲染为「全部 agent」+ 任务级汇总徽标),
    // 状态/创建时间仍取任务口径(主 agent 的权威状态即任务状态、创建时间 = 任务创建时间)。
    return {
      agentId: '',
      title: '全部 agent',
      status: mainItem?.status ?? 'idle',
      isAggregate: true,
      meta: {
        agentId: '',
        createdAt: entry?.createdAt && entry.createdAt > 0 ? entry.createdAt : undefined,
        model: models.length > 0 ? models.join(' / ') : (usage?.model || undefined),
        inputTokens: sumMeta((meta) => meta.inputTokens),
        outputTokens: sumMeta((meta) => meta.outputTokens),
        totalTokens: sumMeta((meta) => meta.totalTokens),
        cacheHitTokens: sumMeta((meta) => meta.cacheHitTokens),
        contextUsed,
        contextWindow,
        updatedAt: usage?.lastUpdatedAt ?? sumMeta((meta) => meta.updatedAt),
      },
      contextRatio: contextUsed != null && contextWindow != null && contextWindow > 0
        ? Math.min(1, Math.max(0, contextUsed / contextWindow))
        : undefined,
    }
  }, [agentListItems, entry])

  /** 点击 agent 长条:切换选中态(再点同一 agent 由面板回传 '' 恢复全部;轮次视图下仅高亮)。 */
  const handleSelectAgent = React.useCallback((agentId: string) => {
    setFilterAgentId(agentId)
  }, [])

  // 插件扩展点版本：注册/注销时递增，驱动插件面板重渲染。
  const pluginExtVersion = React.useSyncExternalStore(
    pluginDispatcher.subscribeExtensionsChanged,
    pluginDispatcher.getExtensionsVersion,
  )
  // 插件注册的输入框上方面板（每个 Component 接收 ComposerPanelCtx）。
  const composerAbovePanels = React.useMemo(
    () => pluginDispatcher.listRegisteredComposerAbovePanels(),
    // pluginExtVersion 变化时重新读取快照（注册/注销后立即出现/消失）。
    // eslint-disable-next-line react-hooks/exhaustive-deps
    [pluginExtVersion],
  )
  // 为插件面板构建 ComposerPanelCtx（每次渲染新建，保持引用最新）。
  // 公共上下文不携带任何插件专有数据（如队列插件的 pendingInputs）——
  // 插件面板自持数据源（经 ctx.rpc 拉取 + subscribeTaskEvents 信号刷新）。
  const composerPanelCtx = React.useMemo<ComposerPanelCtx>(() => ({
    taskId: effectiveTaskId,
    draft: draft as ComposerPanelCtx['draft'],
    isRunning: isTaskActive(entry?.status ?? 'idle'),
    selectAgent: (agentId: string | null) => {
      if (agentId) handleSelectAgent(agentId)
    },
    rpc: (method: string, params: Record<string, unknown>) => {
      const ownerW = ownerWorkerId || taskStore.get(effectiveTaskId)?.workerId || ''
      return hubSession.rpcTo(ownerW, method, params)
    },
    subscribeTaskEvents: (handler) => {
      // taskStore 变更（task.updated 广播：status/usage 及插件附带的扩展字段等）
      const unsubStore = taskStore.subscribe(() => {
        handler('task.updated', null, null)
      })
      // task stream 变更（agent.*、usage 等流式事件）
      const unsubStream = stream?.subscribe(() => {
        handler('task.stream', null, null)
      })
      return () => {
        unsubStore()
        unsubStream?.()
      }
    },
  }), [effectiveTaskId, draft, entry?.status, handleSelectAgent, hubSession, ownerWorkerId, stream])

  const submitDisabled = Boolean(!draft.text.trim() || submitting || (isDraft && !draftWorkerId) || (isDraft && !effectiveDraftWorkspace))

  /**
   * 草稿态「无 worker」提示:单 worker 模型下草稿 worker 自动解析,解析不到只有一个原因——
   * 没有已连接的 worker。数据连接建连中(目录已发现该 worker,还在握手)不提示:那是瞬态,
   * 按钮禁用即可,免得红字一闪而过;真正连不上(未配置/离线/鉴权失败)才引导去设置页。
   */
  const draftWorkerNotice = React.useMemo(() => {
    if (!isDraft || draftWorkerId) return ''
    if (hub.directory.some((worker) => worker.connecting)) return ''
    return '尚未连接 worker:请在设置页连接一台 worker 后再新建任务'
  }, [isDraft, draftWorkerId, hub.directory])

  // 草稿态：渲染与 n 版启动台一致的草稿面板（BrandMark 顶栏 + 空线程 + 输入区）。
  // 模型配置来自 worker(config.get),选中项经 task.create 的 configId 冻结进任务快照。
  // 草稿态同样挂载插件注册的 composer_above_panel（等待任务选择框等 fixed 浮层），
  // 否则在「新任务」标签里插件面板未挂载、浮层无宿主渲染而「弹窗不知道弹到哪里去了」。
  if (isDraft) {
    return (
      <TaskDraftComposerPanel
        isMobile={isMobile}
        selectedLlmConfigId={selectedLlmConfigId}
        llmProfiles={llmProfiles}
        draft={draft}
        workerId={draftWorkerId}
        workspaces={draftWorkspaces}
        selectedWorkspace={effectiveDraftWorkspace}
        onSelectWorkspace={handleSelectDraftWorkspace}
        onPickWorkspace={handlePickDraftWorkspace}
        submitLabel={submitting ? '发送中...' : '发送'}
        submitDisabled={submitDisabled}
        error={error || draftWorkerNotice}
        onChangeDraft={handleChangeDraft}
        onSelectLlmConfig={handleSelectLlmConfig}
        editorHandleRef={composerEditorHandleRef}
        taskScopeTokens={scopeTokens}
        onAddTaskScopeToken={handleAddTaskScopeToken}
        onRemoveTaskScopeToken={handleRemoveTaskScopeToken}
        onSubmitTask={handleSubmit}
        abovePanel={composerAbovePanels.length > 0 ? (
          <div className="nagent-composer__above-stack">
            {composerAbovePanels.map((def) => {
              const Component = def.Component as React.ComponentType<ComposerPanelCtx>
              return <Component key={def.id} {...composerPanelCtx} />
            })}
          </div>
        ) : undefined}
      />
    )
  }

  return (
    <ComposerDraftBridgeContext.Provider value={composerDraftBridge}>
    <>
    <ChatShell
      // 工作区 chip 已迁移至输入框底部(电池图标左侧),顶部不再重复展示。
      header={undefined}
      threadScrollRef={threadScrollRef}
      overlay={showScrollToBottom ? (
        <button
          type="button"
          className="nagent-chat__scroll-to-bottom"
          onClick={handleScrollToBottom}
          title="滚动到底部"
          aria-label="滚动到底部"
        >
          <ArrowDownIcon size={16} />
        </button>
      ) : null}
      thread={(
        <TaskRoundsPanel
          taskId={effectiveTaskId}
          stream={stream}
          items={items}
          isGenerating={isTaskRunning}
          scrollRoot={threadScrollRefNode.current}
          filterAgentId={filterAgentId}
          mainAgentId={stableMainAgentId}
        />
      )}
      composer={(
        <div className="nagent-composer-dock">
          {/* 任务级错误信息已由线程内 error 事件的红色 trace 承载，输入框上方不再重复弹提示条。 */}
          <RichComposer
            draft={draft}
            placeholder="继续输入内容发送给 AI，开启下一轮对话"
            taskId={effectiveTaskId}
            workerId={ownerWorkerId}
            workspace={entry?.workspace}
            isMobile={isMobile}
            editorHandleRef={composerEditorHandleRef}
            abovePanel={(
              <div className="nagent-composer__above-stack">
                <AgentListPanel
                  agents={agentListItems}
                  filterAgentId={filterAgentId}
                  onSelect={handleSelectAgent}
                />
                {composerAbovePanels.map((def) => {
                  const Component = def.Component as React.ComponentType<ComposerPanelCtx>
                  return <Component key={def.id} {...composerPanelCtx} />
                })}
              </div>
            )}
            submitLabel={submitting ? '发送中...' : '发送'}
            submitDisabled={submitDisabled}
            showSendButton={false}
            error={error}
            footerControls={(
              <div className="task-composer-footer">
                <HScrollArea className="task-composer-footer__scroll">
                  <div className="task-composer-footer__left">
                    {/* 任务级底部 token 胶囊（slash 选中后持久化回显）：放在电池左侧，
                        远离右侧发送/停止按钮，避免点 ✕ 关闭胶囊时误触停止按钮。 */}
                    {scopeTokens.map((token) => (
                      <span key={token.id} className="nagent-inline-chip nagent-inline-chip--scope">
                        <span className="nagent-inline-chip__label">{token.label}</span>
                        <span
                          className="nagent-inline-chip__close"
                          contentEditable={false}
                          data-close="1"
                          aria-label="取消"
                          onClick={() => handleRemoveTaskScopeToken({ id: extractSlashId(token.opaqueText), token: token.opaqueText })}
                        >✕</span>
                      </span>
                    ))}
                    {/* 上下文电池统一消费 taskStore 的 TaskSummary.usage(worker usage
                        投影器聚合任务下所有 agent 最近一轮占用,task.updated 每轮实时推送;
                        聊天页与任务列表同源同值,流内不再单独维护)。
                        详情卡数据 = 任务级汇总项(任务下全部 agent 聚合,创建时间用任务
                        创建时间,上下文占用/窗口逐 agent 累加;不是主 agent 自己的用量)。 */}
                    <ContextBattery
                      taskId={effectiveTaskId}
                      monitor={entry?.contextUsage ?? null}
                      agentItem={batteryItem}
                    />
                  </div>
                  <div className="task-composer-footer__controls">
                    <TaskModelControls
                      selectedLlmConfigId={selectedForTask}
                      selectedReasoningEffort={selectedTaskReasoningEffort}
                      llmProfiles={llmProfiles}
                      isMobile={isMobile}
                      onSelectLlmConfig={setTaskModelOverride}
                    />
                  </div>
                </HScrollArea>
                {isTaskRunning && !draft.text.trim() ? (
                  <Button
                    variant="danger"
                    size="sm"
                    onClick={handleStop}
                    disabled={stopping}
                    className="nagent-composer__send task-composer-footer__send"
                  >
                    <StopIcon size={14} />
                    <span className="task-composer-footer__send-label">
                      {stopping ? '停止中...' : '停止'}
                    </span>
                  </Button>
                ) : (
                  <Button
                    variant={submitOverride?.submitDanger ? 'danger' : 'primary'}
                    size="sm"
                    onClick={handleSubmit}
                    disabled={submitDisabled}
                    className="nagent-composer__send task-composer-footer__send"
                  >
                    {submitting ? (
                      <InlineSpinner size={14} color="currentColor" trackColor="transparent" />
                    ) : (
                      <ArrowRightIcon size={14} />
                    )}
                    <span className="task-composer-footer__send-label">
                      {submitting ? (submitOverride?.submittingLabel ?? '发送中...') : (submitOverride?.submitLabel ?? '发送')}
                    </span>
                  </Button>
                )}
              </div>
            )}
            onAddScopeToken={handleAddTaskScopeToken}
            onRemoveInlineToken={handleRemoveInlineToken}
            onChangeDraft={handleChangeDraft}
            onSubmit={handleSubmit}
          />
        </div>
      )}
    />
    </>
    </ComposerDraftBridgeContext.Provider>
  )
}

/**
 * 订阅任务实时流(折叠推进触发重渲染)。
 *
 * 返回 [stream, items]:stream 是共享句柄(含可变 state,供 taskModel/contextUsage/
 * agent 台账(folder.ledger)/resolveAgentTitle/cancel 等消费);items 是**每次折叠推进都
 * 换引用的线程项副本**——既供 TaskRoundsPanel 消息区,也供派生 agent 列表(agents)。
 *
 * 关键:hub 的 TaskEventFolder.fold 对 state.items 做原地 push / 原地 mutate
 * (可变引用,见 eventFolder.ts),引用永不改变。这里每次 notify 返回 [..items]
 * 新引用,保证下游 memo / effect 的 [items] 依赖能感知折叠推进(新子 agent
 * 出现/标题更新/流式 delta 到达时刷新)。
 *
 * 隐藏标签节流:isActive=false 时订阅保留(数据层照常折叠)但不再 setState——
 * keep-alive 标签隐藏期间不产生任何重渲染;切回(isActive 翻 true)时补拍一版
 * 快照,一次重渲染即收敛到最新 items。跳过首挂(首挂 version=0 已是最新)。
 */
function useTaskStream(taskId: string | null, isActive: boolean): [TaskStreamHandle | null, ThreadItem[]] {
  const [version, setVersion] = React.useState(0)
  // 活跃镜像:订阅回调里读「此刻」的激活态,避免闭包旧值(effect 仅随 stream 重挂)。
  const activeRef = React.useRef(isActive)
  activeRef.current = isActive
  const stream = React.useMemo(
    () => (taskId ? taskStreamManager.get(taskId) : null),
    [taskId],
  )
  React.useEffect(() => {
    if (!stream) return
    const unsubscribe = stream.subscribe(() => {
      if (activeRef.current) setVersion((v) => v + 1)
    })
    return unsubscribe
  }, [stream])
  // 激活补拍:隐藏期间积攒的折叠推进在此重取 items 快照(仅「隐藏 → 激活」翻转触发)。
  const prevActiveRef = React.useRef(isActive)
  React.useEffect(() => {
    if (isActive && !prevActiveRef.current) {
      setVersion((v) => v + 1)
    }
    prevActiveRef.current = isActive
  }, [isActive])
  // 每次 notify(version 变)都产生新的 items 引用,驱动下游 memo / effect 刷新。
  const items = React.useMemo<ThreadItem[]>(
    () => (stream ? [...stream.state.items] : []),
    [stream, version],
  )
  return [stream, items]
}

/** 订阅任务列表条目(状态/标题变化触发重渲染)。隐藏标签暂停 setState,激活时补拍。 */
function useTaskEntry(taskId: string | null, isActive: boolean) {
  const activeRef = React.useRef(isActive)
  activeRef.current = isActive
  const [entry, setEntry] = React.useState(taskId ? taskStore.get(taskId) : undefined)
  React.useEffect(() => {
    if (!taskId) {
      setEntry(undefined)
      return
    }
    const syncEntry = () => {
      // 隐藏期间不 setState(镜像由激活补拍收敛);store 镜像缺失的定向补齐同样
      // 延后到激活时执行——隐藏标签不需要列表数据。
      if (!activeRef.current) return
      setEntry(taskStore.get(taskId))
      if (!taskStore.get(taskId)) {
        void taskStore.ensureLoaded(taskId)
      }
    }
    syncEntry()
    return taskStore.subscribe(syncEntry)
  }, [taskId])
  // 激活补拍:切回时同步一次最新镜像(隐藏期间积攒的 task.updated 在此收敛)。
  const prevActiveRef = React.useRef(isActive)
  React.useEffect(() => {
    if (isActive && !prevActiveRef.current && taskId) {
      setEntry(taskStore.get(taskId))
      if (!taskStore.get(taskId)) {
        void taskStore.ensureLoaded(taskId)
      }
    }
    prevActiveRef.current = isActive
  }, [isActive, taskId])
  return entry
}

/** 计算滚动容器底部还剩多少距离。
 * 返回值越大，表示离底部越远。
 */
function getDistanceFromBottom(target: HTMLElement): number {
  return Math.max(0, target.scrollHeight - (target.scrollTop + target.clientHeight))
}

/** memo 化导出(渲染链最外层,见组件头注释)。 */
export default React.memo(TaskChat)

/**
 * 收集某任务当前的 task.run 提交贡献（扩展点 `task.submit_contributions`）。
 * 返回 provider 与贡献的配对（提交成功后需按 provider 回调 onSubmitted）。
 */
function collectTaskRunSubmitContributions(taskId: string): Array<{
  provider: TaskRunSubmitContributionProvider
  contribution: TaskRunSubmitContribution
}> {
  const result: Array<{ provider: TaskRunSubmitContributionProvider; contribution: TaskRunSubmitContribution }> = []
  for (const provider of pluginDispatcher.listRegisteredTaskRunSubmitContributionProviders()) {
    const contribution = provider.getContribution(taskId)
    if (contribution) {
      result.push({ provider, contribution })
    }
  }
  return result
}

/**
 * 把 opaque token 串解析为任务级底部 token（ChatComposerToken）。
 * 非法串（非 opaque token）返回 null，由调用方跳过。
 */
function buildScopeToken(opaque: string, slashId?: string): ChatComposerToken | null {
  const parsed = parseOpaqueTokenText(opaque)
  if (!parsed) {
    return null
  }
  return {
    id: createSnowflakeId('composer_token'),
    kind: parsed.kind,
    label: parsed.label ?? '',
    summary: parsed.summary,
    opaqueText: opaque,
    slashId,
  }
}

/**
 * worker ModelConfig → 前端 LLMConfigProfile。
 * 控件只消费 id/provider/model/name/reasoningEffort;apiKey 恒为掩码,仅展示不回传。
 */
function toModelProfile(config: ModelConfigInfo): LLMConfigProfile {
  const params = (config.params ?? {}) as Record<string, unknown>
  return {
    id: config.configId,
    name: config.configId,
    provider: (config.provider || 'custom') as LLMConfigProfile['provider'],
    apiKey: config.apiKey ?? '',
    baseUrl: config.baseUrl ?? undefined,
    model: config.model,
    reasoningEffort: typeof params.reasoningEffort === 'string' ? params.reasoningEffort : undefined,
    temperature: typeof params.temperature === 'number' ? params.temperature : 0,
    contextWindowTokens: typeof params.contextWindowTokens === 'number' ? params.contextWindowTokens : undefined,
    maxTokens: typeof params.maxTokens === 'number' ? params.maxTokens : 0,
    createdAt: 0,
    updatedAt: 0,
  }
}
