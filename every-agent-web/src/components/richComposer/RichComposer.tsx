import React from 'react'
import type {
  ChatComposerDraftState,
  ChatComposerToken,
} from '@/types'
import { ArrowRightIcon } from '../shared/AppGlyphs'
import {
  listWorkspaceFiles,
  type WorkspaceFileEntry,
} from '@/query/workspaceFileQueryService'
import { buildWorkspaceFileToken } from '@/composerToken/workspaceFileToken'
import { buildWorkflowReferenceToken } from '@/composerToken/workflowReferenceToken'
import { buildTaskReferenceToken } from '@/composerToken/taskReferenceToken'
import { buildExternalFileToken, type ExternalFileEntry } from '@/composerToken/externalFileToken'
import { isOpaqueTokenText } from '@/composerToken/composerOpaqueToken'
import TokenRichText from '@/composerToken/TokenRichText'
import InlineComposer, { type InlineComposerHandle, type InlineComposerChange } from '../taskComposer/InlineComposer'
import ExternalFilePickerModal from '../taskComposer/ExternalFilePickerModal'
import { Button, IconButton } from '@/components/shared/ui'
import { BoltIcon, ChatBubbleIcon, FileIcon, FolderIcon, PlusIcon } from '../shared/AppGlyphs'
import {
  slashCommandRegistry,
  type SlashCommandItem,
} from '@/slash/slashCommandRegistry'
import { sanitizeSlashIcon } from '@/slash/sanitizeSlashIcon'
import { useAppUi } from '@/components/app/AppUiContext'
import { workspaceRegistry } from '@/hub/workspaceRegistry'
import {
  loadComposerSendKey,
  subscribeComposerSendKey,
  type ComposerSendKeyMode,
} from '@/settings/composerSendKey'

/** 当前草稿变更（由内联编辑器上报，与 InlineComposer 同源）。 */
export type ComposerDraftChange = InlineComposerChange

/** 读取 worker 建议元数据袋的字符串值（宽松容错；缺省空串）。 */
function metaStr(meta: Record<string, unknown> | undefined, key: string): string {
  const v = meta?.[key]
  return typeof v === 'string' ? v : ''
}

/**
 * 把内联编辑器上报的变更合并进草稿状态：
 * - `insertedToken` 追加到 token 列表（去重）；
 * - `insertedTokens` 批量追加到 token 列表（粘贴含多个胶囊时，去重）；
 * - `removedTokenId` 从 token 列表删除（点击胶囊 × 时）；
 * - `text` / `rawContent` 直接覆盖（两者同源：rawContent 含内联胶囊，text 为其纯文本视图）。
 */
export function applyComposerDraftChange(
  current: ChatComposerDraftState,
  next: ComposerDraftChange,
): ChatComposerDraftState {
  let tokens = current.tokens
  if (next.removedTokenId) {
    tokens = tokens.filter((token) => token.id !== next.removedTokenId)
  }
  let lastInsertedId: string | undefined
  if (next.insertedTokens && next.insertedTokens.length > 0) {
    const existing = new Set(tokens.map((token) => token.id))
    const appended: ChatComposerToken[] = []
    for (const token of next.insertedTokens) {
      if (!existing.has(token.id)) {
        appended.push(token)
        existing.add(token.id)
        lastInsertedId = token.id
      }
    }
    if (appended.length > 0) {
      tokens = [...tokens, ...appended]
    }
  }
  if (next.insertedToken && !tokens.some((token) => token.id === next.insertedToken!.id)) {
    tokens = [...tokens, next.insertedToken]
    lastInsertedId = next.insertedToken.id
  }
  return {
    ...current,
    text: next.text,
    rawContent: next.rawContent,
    tokens,
    activeTokenId: lastInsertedId ?? current.activeTokenId,
  }
}

/** 字符串受控值（rawContent）→ 草稿态（与 TaskChat 草稿桥 setRawContent 同口径）。 */
function draftFromValue(value: string): ChatComposerDraftState {
  return { text: value, rawContent: value, tokens: [], activeTokenId: undefined }
}

/**
 * 通用富输入区属性（中性，与任务域解耦）。
 *
 * 两种受控模式二选一：
 * - **全量草稿态**（宿主内部，如任务页）：`draft` + `onChangeDraft`——宿主持有
 *   `ChatComposerDraftState`（tokens 列表供胶囊 id 定位 / 去重），变更以
 *   `ComposerDraftChange` 增量上报，由 `applyComposerDraftChange` 合并；
 * - **字符串值**（插件等简单场景，经 `ctx.ui.RichComposer` 注入）：`value` + `onChange`
 *   ——`value` 即 rawContent（可含 opaque token 串），变更回传最新 rawContent，
 *   组件内部自行维护草稿态。胶囊 DOM 由 opaque 串还原，无需宿主维护 token 列表。
 */
export interface RichComposerProps {
  /** 顶部可选头部内容。 */
  header?: React.ReactNode
  /** 输入框上方可选内容（如任务队列列表），由父组件 dispatch 扩展点后传入。 */
  abovePanel?: React.ReactNode
  /** 提交按钮上方的可选控制区。 */
  footerControls?: React.ReactNode
  /** 当前是否移动端。移动端固定:Enter 始终换行、不发送(软键盘无 Ctrl,发送走按钮)。 */
  isMobile?: boolean
  /** 当前草稿状态（rawContent 含内联 opaque token，tokens 为胶囊列表）。与 value 二选一。 */
  draft?: ChatComposerDraftState
  /** 草稿内容变化（输入 / 插入 / 删除胶囊；draft 模式）。 */
  onChangeDraft?: (next: ComposerDraftChange) => void
  /** 受控值 = rawContent（可含 opaque token 串；value 模式，与 draft 二选一）。 */
  value?: string
  /** 受控值变化（回传最新 rawContent；value 模式）。 */
  onChange?: (value: string) => void
  /** 输入框占位文案。 */
  placeholder?: string
  /** 当前任务 ID（`@` 文件列举经 resolver 取范围；缺省走 workspace/注册表首选根）。 */
  taskId?: string
  /** `@` 文件引用的工作区根(任务自身工作区/草稿选择值;缺省由查询服务取注册表首选根)。 */
  workspace?: string
  /** 当前 worker(用于 / 命令与浏览定向)。 */
  workerId?: string
  /** 是否启用 `/` 斜杠菜单（默认 true）。关闭后不再检测 `/` 触发、不拉候选。 */
  enableSlash?: boolean
  /** 是否启用 `@` 文件引用（默认 true）。关闭后不再检测 `@` 触发、不弹文件面板。 */
  enableAt?: boolean
  /** 提交按钮文案。 */
  submitLabel?: string
  /** 是否禁用提交。 */
  submitDisabled?: boolean
  /** 输入区提示文案。 */
  hint?: string
  /** 输入区错误文案。 */
  error?: string
  /** 是否渲染内置发送按钮（宿主把按钮与模型选择同行时关闭）。默认 true。 */
  showSendButton?: boolean
  /**
   * 外部接收编辑器当前光标文本偏移（供「插入到光标位置」定位）。可选。
   * 父组件持有该 ref，本组件在每次光标变化时写入最新偏移。
   */
  composerCaretRef?: React.MutableRefObject<number>
  /**
   * 外部捕获内联编辑器命令式句柄（focus / 光标定位 / 光标处插入）。可选。
   * 父组件（如 TaskChat）持有该 ref，经草稿桥把「插入到光标位置」类
   * 宿主动作路由到编辑器；本组件在编辑器挂载/卸载时同步写入。
   */
  editorHandleRef?: React.MutableRefObject<InlineComposerHandle | null>
  /**
   * 选中 position === 'bottom' 的 `/` 项时回调使用方（由其持久化底部 token，如任务的
   * applyTaskToken）。允许返回 Promise：多个 bottom 结果（如「无人值守」联动「AI 审议」）
   * 会**逐个 await**，保证前一个胶囊先落盘（RPC 完成）再 apply 下一个，避免并行 RPC 的
   * meta 写竞态与中间态回显抖动。
   */
  onAddScopeToken?: (payload: { id: string; token: string }) => void | Promise<void>
  /**
   * 内联胶囊 ✕ 删除上报（使用方据此触发外部动作，如任务的 cancelTaskToken——组件本体
   * 不感知取消语义）。可选。
   */
  onRemoveInlineToken?: (token: ChatComposerToken) => void
  /** 提交当前草稿（发送键按设置页「任务输入」偏好；内置发送按钮固定可用）。 */
  onSubmit?: () => void
}

/**
 * 检测当前 caret 位置是否处于一个 `@` 文件引用触发上下文中。
 * 仅支持单 `@`(无 `@@` 全局模式):`@` 前一字符须为空白/开头。
 */
function detectAtTrigger(
  text: string,
  caret: number,
): { atIndex: number; query: string } | null {
  if (caret <= 0 || caret > text.length) {
    return null
  }
  let at = -1
  for (let j = caret - 1; j >= 0; j--) {
    const ch = text[j]
    if (ch === '@') {
      at = j
      break
    }
    if (ch === ' ' || ch === '\n' || ch === '\t' || ch === '　') {
      break
    }
  }
  if (at < 0) {
    return null
  }
  const prev = at - 1
  if (prev >= 0) {
    const pc = text[prev]
    if (!(pc === ' ' || pc === '\n' || pc === '\t' || pc === '　')) {
      return null
    }
  }
  const query = text.slice(at + 1, caret)
  if (/\s/.test(query)) {
    return null
  }
  return { atIndex: at, query }
}

/**
 * 检测当前 caret 位置是否处于一个 `/` 命令触发上下文中。
 */
function detectSlashTrigger(
  text: string,
  caret: number,
): { slashIndex: number; query: string } | null {
  if (caret <= 0 || caret > text.length) {
    return null
  }
  let slash = -1
  for (let j = caret - 1; j >= 0; j--) {
    const ch = text[j]
    if (ch === '/') {
      slash = j
      break
    }
    if (ch === ' ' || ch === '\n' || ch === '\t' || ch === '　') {
      break
    }
  }
  if (slash < 0) {
    return null
  }
  const prev = slash - 1
  if (prev >= 0) {
    const pc = text[prev]
    if (!(pc === ' ' || pc === '\n' || pc === '\t' || pc === '　')) {
      return null
    }
  }
  const query = text.slice(slash + 1, caret)
  if (/\s/.test(query)) {
    return null
  }
  return { slashIndex: slash, query }
}

/**
 * 通用富输入区内容（nagent 面板风格；自任务输入区中性化而来，任务页与插件共用）。
 * 新任务入口与 Task 聊天页都复用同一套输入能力展示结构。
 *
 * 输入区为内联富文本：命令 / 技能 / 文件胶囊渲染在触发位置的光标处，
 * 而不是输入框顶部的独立胶囊条。
 *
 * `/` 菜单内容来自独立注册中心 `slashCommandRegistry`（与 task 解耦），
 * 渲染时按 `group` 动态分组，渲染组件不感知条目是 skill 还是其它内容。
 * 任务域行为（底部 scope token 持久化、内联胶囊取消等）经 `onAddScopeToken` /
 * `onRemoveInlineToken` 回调收敛到使用方，组件本体零任务依赖。
 */
/** 输入框高度拖拽的下限/上限（px）。 */
const COMPOSER_EDITOR_MIN_HEIGHT = 44
const COMPOSER_EDITOR_MAX_HEIGHT = 480

export default function RichComposer({
  header,
  abovePanel,
  footerControls,
  isMobile = false,
  draft,
  onChangeDraft,
  value,
  onChange,
  placeholder = '',
  taskId,
  workspace,
  workerId,
  enableSlash = true,
  enableAt = true,
  submitLabel = '发送',
  submitDisabled = false,
  hint,
  error,
  showSendButton = true,
  composerCaretRef,
  editorHandleRef,
  onAddScopeToken,
  onRemoveInlineToken,
  onSubmit,
}: RichComposerProps) {
  // ── 受控模式归一：draft 模式（宿主全量草稿态）优先；value 模式内部维护草稿态 ──
  const stringMode = draft === undefined
  const [innerDraft, setInnerDraft] = React.useState<ChatComposerDraftState>(() => draftFromValue(value ?? ''))
  // value 模式下外部受控值变化时同步内部草稿（等值时幂等返回原引用，不触发重渲染）。
  React.useEffect(() => {
    if (!stringMode) {
      return
    }
    setInnerDraft((current) => (
      (value ?? '') === current.rawContent ? current : draftFromValue(value ?? '')
    ))
  }, [stringMode, value])
  const effectiveDraft = stringMode ? innerDraft : draft

  const editorRef = React.useRef<InlineComposerHandle | null>(null)
  // 编辑器句柄双写：同一份 InlineComposerHandle 同时喂内部 editorRef（`/` `@` 面板
  // 插入用）与外部 editorHandleRef（TaskChat 经草稿桥做「光标处插入」等宿主动作用）。
  // useCallback 包住保持引用稳定，避免内联函数 ref 每次渲染触发 detach/attach。
  const editorRefCallback = React.useCallback((handle: InlineComposerHandle | null) => {
    editorRef.current = handle
    if (editorHandleRef) {
      editorHandleRef.current = handle
    }
  }, [editorHandleRef])
  const editorTextRef = React.useRef(effectiveDraft.text)
  const editorCaretRef = React.useRef(0)
  const { showToast } = useAppUi()
  /**
   * 粘贴文件落盘用的工作区根：显式传入值优先（任务态=任务自身工作区、
   * 草稿态=草稿选择值），缺省回退注册表首选根（与 `@` 文件列举的兜底口径一致）。
   */
  const effectiveWorkspaceRoot = workspace || workspaceRegistry.primaryRoot() || ''
  /** 粘贴文件失败 → toast（单个失败不阻断其余文件与文本粘贴）。 */
  const handleFilePasteError = React.useCallback((message: string) => {
    showToast(message, 'error')
  }, [showToast])
  /** 用户拖拽设定的高度（px）；null 表示未拖动过，用 CSS 默认高度。 */
  const [editorHeight, setEditorHeight] = React.useState<number | null>(null)
  /** 是否正在拖拽调高度（用于把手高亮态）。 */
  const [resizing, setResizing] = React.useState(false)
  /** 打开「工作区外文件/文件夹」选择框前记录的光标偏移（删除 @query 后的位置）。 */
  const externalInsertOffsetRef = React.useRef(0)
  const [slashOpen, setSlashOpen] = React.useState(false)
  const [slashQuery, setSlashQuery] = React.useState('')
  const [slashActiveIndex, setSlashActiveIndex] = React.useState(0)
  const [slashStart, setSlashStart] = React.useState(-1)
  /** `/` 菜单候选项（来自注册中心）。 */
  const [slashItems, setSlashItems] = React.useState<SlashCommandItem[]>([])
  const [slashLoading, setSlashLoading] = React.useState(false)

  // ── `@` 文件引用面板状态 ───────────────────────────────────────────────
  const [atOpen, setAtOpen] = React.useState(false)
  const [atQuery, setAtQuery] = React.useState('')
  const [atStart, setAtStart] = React.useState(-1)
  const [atActiveIndex, setAtActiveIndex] = React.useState(0)
  const [atBrowse, setAtBrowse] = React.useState<{ relativePath: string } | null>(null)
  const [atResults, setAtResults] = React.useState<WorkspaceFileEntry[]>([])
  const [atLoading, setAtLoading] = React.useState(false)
  const atSearchTimer = React.useRef<number | null>(null)
  /** 「@ 弹窗 → 工作区外文件/文件夹」选择框(经 fs.browse 选工作区外路径)。 */
  const [externalPickerOpen, setExternalPickerOpen] = React.useState(false)

  /** `/` 弹层滚动容器与各选项元素引用（键盘/鼠标切换高亮时把选中项滚进可视区，见下方 useEffect）。 */
  const slashPopRef = React.useRef<HTMLDivElement | null>(null)
  const slashOptionRefs = React.useRef<Array<HTMLButtonElement | null>>([])
  /** `@` 文件引用弹层滚动容器与各选项元素引用（同类滚动跟随）。 */
  const atPopRef = React.useRef<HTMLDivElement | null>(null)
  const atOptionRefs = React.useRef<Array<HTMLButtonElement | null>>([])

  /** 草稿内容变化归一：draft 模式透传增量；value 模式内部合并后回传最新 rawContent。 */
  const handleChangeDraft = React.useCallback((next: ComposerDraftChange) => {
    if (stringMode) {
      setInnerDraft((current) => applyComposerDraftChange(current, next))
      onChange?.(next.rawContent)
    } else {
      onChangeDraft?.(next)
    }
  }, [stringMode, onChange, onChangeDraft])

  /** 根据文本 + caret 重新评估 `/` 触发状态。 */
  const updateSlashTrigger = React.useCallback((text: string, caret: number) => {
    if (!enableSlash) {
      setSlashOpen(false)
      setSlashQuery('')
      setSlashStart(-1)
      return
    }
    const hit = detectSlashTrigger(text, caret)
    if (!hit) {
      setSlashOpen(false)
      setSlashQuery('')
      setSlashStart(-1)
      return
    }
    setAtOpen(false)
    setAtBrowse(null)
    setAtQuery('')
    setSlashOpen(true)
    setSlashStart(hit.slashIndex)
    setSlashQuery(hit.query)
    setSlashActiveIndex((current) => (
      slashOpen && slashStart === hit.slashIndex && slashQuery === hit.query ? current : 0
    ))
  }, [enableSlash, slashOpen, slashQuery, slashStart])

  /** 根据文本 + caret 重新评估 `@` 触发状态。 */
  const updateAtTrigger = React.useCallback((text: string, caret: number) => {
    if (!enableAt) {
      setAtOpen(false)
      setAtBrowse(null)
      setAtQuery('')
      return
    }
    const hit = detectAtTrigger(text, caret)
    if (!hit) {
      setAtOpen(false)
      setAtBrowse(null)
      setAtQuery('')
      return
    }
    setSlashOpen(false)
    setSlashQuery('')
    setSlashStart(-1)
    setAtOpen(true)
    setAtStart(hit.atIndex)
    setAtQuery(hit.query)
    setAtActiveIndex((current) => (
      atOpen && atStart === hit.atIndex && atQuery === hit.query ? current : 0
    ))
  }, [enableAt, atOpen, atQuery, atStart])

  // `/` 菜单候选项：打开时从注册中心加载（与 task 解耦，只取一次）。
  React.useEffect(() => {
    // 无 worker（尚未连接）时不请求：候选来自 worker 的 slash.list，空 workerId 只会抛错
    // （单 worker 模型下草稿 worker 自动解析，未连接时 / 菜单为空即可）。
    if (!slashOpen || !workerId) {
      setSlashItems([])
      setSlashLoading(false)
      return
    }
    let cancelled = false
    setSlashLoading(true)
    slashCommandRegistry.list(workerId)
      .then((items) => {
        if (cancelled) return
        setSlashItems(items)
        setSlashLoading(false)
      })
      .catch((error) => {
        if (cancelled) return
        setSlashLoading(false)
        throw error
      })
    return () => {
      cancelled = true
    }
  }, [slashOpen, workerId])

  React.useEffect(() => {
    if (effectiveDraft.text.length === 0 && slashOpen) {
      setSlashOpen(false)
      setSlashQuery('')
      setSlashStart(-1)
    }
  }, [effectiveDraft.text, slashOpen])

  React.useEffect(() => {
    if (!atOpen) {
      setAtResults([])
      setAtLoading(false)
      return
    }
    const browsing = atBrowse !== null
    const searching = atQuery.trim().length > 0
    if (!browsing && !searching) {
      setAtResults([])
      setAtLoading(false)
      return
    }
    setAtLoading(true)
    if (atSearchTimer.current) {
      window.clearTimeout(atSearchTimer.current)
    }
    const query = atQuery.trim()
    atSearchTimer.current = window.setTimeout(() => {
      listWorkspaceFiles({
        taskId,
        workspace,
        relativePath: atBrowse?.relativePath ?? '',
        query,
      })
        .then((list) => {
          // 排序全部交给 worker(mention.query):浏览模式目录优先+按名,搜索模式按
          // 匹配质量打分;前端不再重排,避免目录优先打乱搜索时的匹配分顺序。
          setAtResults(list)
          setAtLoading(false)
        })
        .catch((error) => {
          setAtLoading(false)
          throw error
        })
    }, 200)
    return () => {
      if (atSearchTimer.current) {
        window.clearTimeout(atSearchTimer.current)
      }
    }
  }, [atOpen, atQuery, atBrowse, taskId, workspace])

  const atActiveList: WorkspaceFileEntry[] = atResults
  const atSafeActiveIndex = Math.min(atActiveIndex, Math.max(0, atActiveList.length - 1))

  // `/` 菜单：按 query 过滤（标题 / id 命中）。
  const slashMatches = React.useMemo<SlashCommandItem[]>(() => {
    if (!slashOpen) {
      return []
    }
    const query = slashQuery.toLowerCase()
    return slashItems.filter((item) => (
      !query
      || item.title.toLowerCase().includes(query)
      || item.id.toLowerCase().includes(query)
    ))
  }, [slashOpen, slashQuery, slashItems])

  // 按 `group` 分组（保持注册/过滤顺序；无 group 的条目归入一个不显示组名的分组）。
  const slashGroups = React.useMemo(() => {
    const groups: Array<{ name: string | null; items: SlashCommandItem[] }> = []
    const indexOf = new Map<string, number>()
    for (const item of slashMatches) {
      const key = item.group ?? ''
      let idx = indexOf.get(key)
      if (idx === undefined) {
        idx = groups.length
        indexOf.set(key, idx)
        groups.push({ name: item.group ?? null, items: [] })
      }
      groups[idx].items.push(item)
    }
    return groups
  }, [slashMatches])

  /**
   * 按「分组展平」后的视觉顺序排列的条目：键盘导航下标必须与渲染高亮用同一套顺序。
   * 不能直接用 `slashMatches`（注册/provider 的扁平顺序）——worker 侧 provider 是
   * ConcurrentHashMap，返回顺序不保证同一 group 连续，扁平顺序可能与分组视觉顺序不一致，
   * 导致方向键"跳过"同组条目（如「AI 审议」被 Skills 组条目在扁平序中隔开）。
   */
  const slashOrdered = React.useMemo<SlashCommandItem[]>(
    () => slashGroups.flatMap((group) => group.items),
    [slashGroups],
  )

  // 键盘/鼠标切换高亮时，把当前高亮项滚动进 `/` 弹层可视区——弹层有
  // max-height:320px + overflow-y:auto，光标一路按到底部时若不滚动，高亮项会停在可视区外。
  // block:'nearest' 只在项超出容器可视范围时才滚动，正常浏览不打扰。
  React.useEffect(() => {
    const el = slashOptionRefs.current[slashActiveIndex]
    el?.scrollIntoView({ block: 'nearest', inline: 'nearest' })
  }, [slashActiveIndex, slashOrdered])

  // `@` 文件引用弹层同样跟随滚动（同类缺陷一并修复）。
  React.useEffect(() => {
    const el = atOptionRefs.current[atSafeActiveIndex]
    el?.scrollIntoView({ block: 'nearest', inline: 'nearest' })
  }, [atSafeActiveIndex, atResults])

  const selectEntryAsToken = React.useCallback((entry: WorkspaceFileEntry) => {
    // 按 kind 分派引用形态：磁盘条目（file/directory）→ 文件引用胶囊（现状）；
    // 合成建议 → 中性引用胶囊（workflow.reference / task.reference，worker 侧提交解析）。
    // meta 为 worker SuggestionProvider 建议携带的定义/任务元数据袋（兜底从合成 path 解析 id）。
    let token: ChatComposerToken
    if (entry.kind === 'workflow-definition') {
      const definitionId = metaStr(entry.meta, 'definitionId')
        || entry.path.replace(/^workflows\//, '')
      token = buildWorkflowReferenceToken(definitionId, metaStr(entry.meta, 'definitionName'))
    } else if (entry.kind === 'task-reference') {
      const taskId = metaStr(entry.meta, 'taskId')
        || entry.path.replace(/^tasks\//, '')
      token = buildTaskReferenceToken(taskId, metaStr(entry.meta, 'title'))
    } else {
      token = buildWorkspaceFileToken(entry)
    }
    // 删除触发用的 `@query` 片段，再在光标处插入引用胶囊。
    editorRef.current?.insertToken(token, atQuery.length + 1)
    setAtOpen(false)
    setAtBrowse(null)
    setAtQuery('')
    setAtActiveIndex(0)
  }, [atQuery])

  const selectFileEntry = React.useCallback((entry: WorkspaceFileEntry) => {
    selectEntryAsToken(entry)
  }, [selectEntryAsToken])

  /**
   * 「文件引用」标题行 + 按钮:删掉输入框中的 `@query` 触发片段(含 @ 本身,
   * deleteBefore 与 selectEntryAsToken 同式),清空 @ 弹窗状态后打开外部文件选择框。
   */
  const openExternalFilePicker = React.useCallback(() => {
    editorRef.current?.insertText('', atQuery.length + 1)
    // 记录删除 @query 后的光标偏移：外部选择框是模态框，打开后输入框会失焦，
    // 回填时 window.getSelection() 不再可靠（重新聚焦可能把光标丢到内容开头），
    // 需用该偏移通过 insertTokenAtOffset 精确定位，避免胶囊跑到所有文字前面。
    externalInsertOffsetRef.current = editorCaretRef.current
    setAtOpen(false)
    setAtBrowse(null)
    setAtQuery('')
    setAtActiveIndex(0)
    setAtStart(-1)
    setExternalPickerOpen(true)
  }, [atQuery])

  /** 选中外部文件/目录:构造外部引用 token 在记录的偏移处插入(不删字符),聚焦编辑器并关闭选择框。 */
  const handleExternalFilePick = React.useCallback((entry: ExternalFileEntry) => {
    const externalToken = buildExternalFileToken(entry)
    editorRef.current?.insertTokenAtOffset(externalToken, externalInsertOffsetRef.current)
    editorRef.current?.focus()
    setExternalPickerOpen(false)
  }, [])

  const applyAtActiveSelection = React.useCallback(() => {
    const item = atActiveList[atSafeActiveIndex]
    if (!item) {
      return
    }
    selectFileEntry(item)
  }, [atActiveList, atSafeActiveIndex, selectFileEntry])

  /** 选中某个 `/` 菜单项：按 select 返回的 position 分流（支持一次返回多个结果）。
   *  - 'bottom' → 清掉 `/query` 触发段（不写内联胶囊），对每个 bottom 结果循环回调使用方新增底部 token
   *    （各自用 result.id 归属条目，如「无人值守」一次返回「无人值守」+「AI 审议」两个胶囊）；
   *  - 'inline'  → 与现状一致：在 `/` 触发位置原地插入 opaque 胶囊或纯文本。
   *  select 第二参透传宿主上下文（taskId/workspace/workerId），供插件类 provider 定向取数；
   *  既有 provider 不消费该参数即零感知。
   *  slash 层只做形态判断（isOpaqueTokenText）与位置分流，不解析 payload、不分支类型。 */
  const applySlashSelection = React.useCallback(async (entry: SlashCommandItem) => {
    setSlashOpen(false)
    setSlashQuery('')
    setSlashActiveIndex(0)
    const deleteBefore = slashStart >= 0 ? slashQuery.length + 1 : 0
    // 在 await 前保存光标偏移：entry.select() 对远程条目是网络 RPC（slash.select），
    // await 期间浏览器可能清除 contentEditable 选区；之后 root.focus() 只会把光标
    // 落到内容开头（offset 0），导致 deleteBackwardChars 从 offset 0 向前删（什么也删不掉），
    // insertChipAtCaret 在 offset 0 插入（胶囊跑到最前面），原始 /query 残留。
    const savedCaret = editorCaretRef.current
    const raw = await entry.select(entry, { taskId, workspace, workerId })
    // 恢复光标到 await 前的位置，确保后续 deleteBackwardChars + insertChipAtCaret
    // 在正确的位置执行。
    // 但若 await 期间用户已开始 IME composition（中文输入法合成），不恢复光标——
    // focus + removeAllRanges 会打断合成、光标被重置到 savedCaret（比当前位置靠左），
    // 表现为输入中文时光标左移几个字。
    editorRef.current?.setCaretAtOffset(savedCaret)
    const results = Array.isArray(raw) ? raw : [raw]
    let slashSegmentConsumed = false
    for (const result of results) {
      const text = result.token
      if (result.position === 'bottom') {
        // 清掉 `/query` 触发段（不写内联胶囊，仅一次）；底部 token 由使用方持久化处理。
        if (!slashSegmentConsumed) {
          editorRef.current?.insertText('', deleteBefore)
          slashSegmentConsumed = true
        }
        if (isOpaqueTokenText(text)) {
          // 逐个 await:联动双胶囊(无人值守 + AI 审议)按顺序落盘,避免并行 RPC 竞态导致丢胶囊。
          // 同样在 await 前后保存/恢复光标：onAddScopeToken 也是异步 RPC，
          // 后续若有 inline 结果需要正确光标位置。
          // composition 进行中不恢复（避免打断 IME 合成导致光标左移）。
          const caretBeforeBottomAwait = editorCaretRef.current
          await onAddScopeToken?.({ id: result.id ?? entry.id, token: text })
          editorRef.current?.setCaretAtOffset(caretBeforeBottomAwait)
        }
        continue
      }
      // inline：保持现状（多 inline 极少见，仍逐个在光标处插入）
      if (isOpaqueTokenText(text)) {
        editorRef.current?.insertOpaqueToken(text, slashSegmentConsumed ? 0 : deleteBefore)
      } else {
        editorRef.current?.insertText(text, slashSegmentConsumed ? 0 : deleteBefore)
      }
      slashSegmentConsumed = true
    }
  }, [slashStart, slashQuery, onAddScopeToken, taskId, workspace, workerId])

  const handleSubmit = React.useCallback(() => {
    onSubmit?.()
  }, [onSubmit])

  // 发送键偏好：设置页「任务输入」段可切换（默认 Ctrl+Enter 发送 / Enter 换行；
  // 可切回 Enter 发送 / Shift+Enter 换行）。订阅变更即时生效，含多端同步校正。
  const [sendKeyMode, setSendKeyMode] = React.useState<ComposerSendKeyMode>(loadComposerSendKey)
  React.useEffect(() => subscribeComposerSendKey(() => setSendKeyMode(loadComposerSendKey())), [])

  const handleCaretChange = React.useCallback((text: string, caret: number) => {
    editorTextRef.current = text
    editorCaretRef.current = caret
    if (composerCaretRef) composerCaretRef.current = caret
    updateAtTrigger(text, caret)
    updateSlashTrigger(text, caret)
  }, [composerCaretRef, updateAtTrigger, updateSlashTrigger])

  const handleKeyDown = React.useCallback((event: React.KeyboardEvent<HTMLDivElement>) => {
    if (atOpen && atActiveList.length > 0) {
      if (event.key === 'ArrowDown') {
        event.preventDefault()
        setAtActiveIndex((index) => Math.min(index + 1, Math.max(0, atActiveList.length - 1)))
        return
      }
      if (event.key === 'ArrowUp') {
        event.preventDefault()
        setAtActiveIndex((index) => Math.max(index - 1, 0))
        return
      }
      if (event.key === 'Enter' && !event.shiftKey && !event.nativeEvent.isComposing) {
        event.preventDefault()
        applyAtActiveSelection()
        return
      }
      if (event.key === 'Escape') {
        event.preventDefault()
        setAtOpen(false)
        setAtBrowse(null)
        setAtQuery('')
        return
      }
    }
    if (slashOpen && slashOrdered.length > 0) {
      if (event.key === 'ArrowDown') {
        event.preventDefault()
        setSlashActiveIndex((index) => Math.min(index + 1, slashOrdered.length - 1))
        return
      }
      if (event.key === 'ArrowUp') {
        event.preventDefault()
        setSlashActiveIndex((index) => Math.max(index - 1, 0))
        return
      }
      if (event.key === 'Enter' && !event.shiftKey && !event.nativeEvent.isComposing) {
        event.preventDefault()
        const chosen = slashOrdered[slashActiveIndex]
        if (chosen) {
          void applySlashSelection(chosen)
        }
        return
      }
      if (event.key === 'Escape') {
        event.preventDefault()
        setSlashOpen(false)
        return
      }
    }
    // 发送键按设置页「任务输入」偏好分流：ctrl-enter（默认）= Ctrl/Cmd+Enter 发送、
    // Enter 换行；enter = Enter 发送（Shift+Enter 换行）、Ctrl/Cmd+Enter 也发送（容错）。
    // 移动端固定：软键盘 Enter 一律换行、绝不发送（软键盘无 Ctrl 键，偏好不适用；
    // 发送统一走底部发送按钮；外接键盘的 Ctrl+Enter 快捷键不受影响）。
    const ctrlEnter = event.key === 'Enter' && (event.ctrlKey || event.metaKey) && !event.shiftKey && !event.nativeEvent.isComposing
    const plainEnter = event.key === 'Enter' && !event.ctrlKey && !event.metaKey && !event.shiftKey && !event.nativeEvent.isComposing
    const shouldSubmit = isMobile ? ctrlEnter : (sendKeyMode === 'enter' ? (plainEnter || ctrlEnter) : ctrlEnter)
    if (shouldSubmit) {
      if (atOpen) {
        setAtOpen(false)
        setAtBrowse(null)
        setAtQuery('')
      }
      if (slashOpen) {
        setSlashOpen(false)
      }
      if (submitDisabled || !onSubmit) {
        return
      }
      event.preventDefault()
      handleSubmit()
      return
    }
    if (plainEnter) {
      if (slashOpen) {
        setSlashOpen(false)
      }
      event.preventDefault()
      editorRef.current?.insertText('\n')
    }
  }, [
    atOpen,
    atActiveList,
    slashOpen,
    slashOrdered,
    slashActiveIndex,
    isMobile,
    sendKeyMode,
    submitDisabled,
    onSubmit,
    applyAtActiveSelection,
    applySlashSelection,
    handleSubmit,
  ])

  const handleBlur = React.useCallback(() => {
    setSlashOpen(false)
    setAtOpen(false)
    setAtBrowse(null)
  }, [])

  /**
   * 右上角把手按下 → 进入高度拖拽：跟踪 pointer 纵向位移，只改高度不改宽度。
   * 起始高度读 DOM 实测值（兼容未拖动过时的 CSS 默认高度）。
   */
  const handleResizePointerDown = React.useCallback((event: React.PointerEvent<HTMLDivElement>) => {
    event.preventDefault()
    const handle = event.currentTarget
    const editor = handle.parentElement?.querySelector('.nagent-inline-editor') as HTMLElement | null
    const startHeight = editor?.getBoundingClientRect().height ?? 66
    const startY = event.clientY
    setResizing(true)
    const onMove = (move: PointerEvent) => {
      // 把手在输入框顶部：往下拖→上边缘下移→变矮；往上拖→上边缘上移→变高。
      const next = Math.min(
        COMPOSER_EDITOR_MAX_HEIGHT,
        Math.max(COMPOSER_EDITOR_MIN_HEIGHT, startHeight - (move.clientY - startY)),
      )
      setEditorHeight(Math.round(next))
    }
    const onEnd = () => {
      window.removeEventListener('pointermove', onMove)
      window.removeEventListener('pointerup', onEnd)
      window.removeEventListener('pointercancel', onEnd)
      setResizing(false)
    }
    window.addEventListener('pointermove', onMove)
    window.addEventListener('pointerup', onEnd)
    window.addEventListener('pointercancel', onEnd)
  }, [])

  return (
    <>
      {abovePanel ? (
        <div className="nagent-composer__above">{abovePanel}</div>
      ) : null}
      <div className="nagent-composer">
        {header ? (
          <div>{header}</div>
        ) : null}
        <div
          className="nagent-composer__input-wrap"
          style={editorHeight !== null
            ? ({ '--composer-editor-height': `${editorHeight}px` } as React.CSSProperties)
            : undefined}
        >
        <div
          className={
            'nagent-composer__resize-handle'
            + (resizing ? ' nagent-composer__resize-handle--dragging' : '')
          }
          role="separator"
          aria-orientation="horizontal"
          aria-label="拖动调整输入框高度"
          title="拖动调整输入框高度"
          onPointerDown={handleResizePointerDown}
        >
          <i />
        </div>
        {slashOpen && (slashMatches.length > 0 || slashLoading) ? (
          <div ref={slashPopRef} className="nagent-composer__slash-pop ui-menu ui-menu--popup" role="listbox">
            {slashLoading && slashMatches.length === 0 ? (
              <div className="nagent-composer__slash-empty">加载中…</div>
            ) : null}
            {slashGroups.map((group) => (
              <div className="nagent-composer__slash-group" key={group.name ?? ''}>
                {group.name ? (
                  <div className="nagent-composer__slash-group-title">{group.name}</div>
                ) : null}
                {group.items.map((entry) => {
                  const index = slashOrdered.indexOf(entry)
                  return (
                    <button
                      key={entry.id}
                      ref={(el) => {
                        slashOptionRefs.current[index] = el
                      }}
                      type="button"
                      role="option"
                      aria-selected={index === slashActiveIndex}
                      onMouseEnter={() => setSlashActiveIndex(index)}
                      onMouseDown={(event) => event.preventDefault()}
                      onClick={() => void applySlashSelection(entry)}
                      className={
                        'ui-menu__item'
                        + (index === slashActiveIndex ? ' is-active' : '')
                      }
                    >
                      {entry.icon ? (
                        <span
                          className="ui-menu__icon"
                          // 审计 M-8：icon 虽来自注册中心，但第三方插件可经 worker 注册
                          // slash provider 返回任意字符串（契约无校验），不视为可信——
                          // 一律先过 SVG 净化器（单一来源 svg-renderer/web/sanitize）；
                          // 非 SVG / 消毒后为空 → null → 注入空串占位，绝不原样注入。
                          dangerouslySetInnerHTML={{ __html: sanitizeSlashIcon(entry.icon) ?? '' }}
                        />
                      ) : null}
                      <span className="ui-menu__label">{entry.title}</span>
                      {entry.subtitle ? (
                        <span className="ui-menu__desc">{entry.subtitle}</span>
                      ) : null}
                    </button>
                  )
                })}
              </div>
            ))}
          </div>
        ) : null}
        {atOpen ? (
          <div ref={atPopRef} className="nagent-composer__at-pop ui-menu ui-menu--popup" role="listbox" aria-label="文件引用选择">
            <div className="nagent-composer__at-header nagent-composer__at-header--actions">
              <div className="nagent-composer__at-title">文件引用</div>
              <div className="nagent-composer__at-hint">
                {atBrowse ? (atBrowse.relativePath || '') : ''}
              </div>
              <IconButton
                className="nagent-composer__at-external"
                icon={<PlusIcon size={14} />}
                aria-label="选择工作区外文件/文件夹"
                title="选择工作区外文件/文件夹"
                variant="ghost"
                size="sm"
                onMouseDown={(event) => event.preventDefault()}
                onClick={openExternalFilePicker}
              />
            </div>
            <>
              {atLoading ? (
                <div className="nagent-composer__slash-empty">搜索中…</div>
              ) : null}
              {!atLoading && atResults.length === 0 ? (
                <div className="nagent-composer__slash-empty nagent-composer__slash-empty--at">
                  {atQuery.trim() ? '无匹配文件' : (atBrowse ? '该目录为空' : '无文件')}
                </div>
              ) : null}
              {atResults.map((entry, index) => {
                // 合成引用建议（工作流定义/任务名）：展示名取 meta 袋（worker suggestionEntry
                // 的 name 由合成 path 末段派生，是 id 而非业务名），desc 用类型文案。
                const synthetic = entry.kind === 'workflow-definition' || entry.kind === 'task-reference'
                const label = synthetic
                  ? (metaStr(entry.meta, 'definitionName') || metaStr(entry.meta, 'title') || entry.name)
                  : entry.name
                const desc = entry.kind === 'workflow-definition'
                  ? '工作流定义'
                  : entry.kind === 'task-reference'
                    ? '任务'
                    : entry.fullPath
                // 展示名含 opaque token 原串（任务标题存 rawContent 原文，首条消息带过
                // @ 引用胶囊时 title 即含 `[[[[agent-token::::…]]]]`）→ 交公共组件
                // TokenRichText 渲染为内联胶囊（与侧栏任务列表标题/用户消息回放同款视觉）：
                // singleLine 对应弹窗窄条场景（nowrap + ellipsis 自截断）；胶囊不可交互
                // （点击语义归列表行=选中插入引用）。纯文本条目维持原路径零开销。
                const labelHasToken = label.includes('[[[[')
                return (
                <button
                  key={entry.fullPath}
                  ref={(el) => {
                    atOptionRefs.current[index] = el
                  }}
                    type="button"
                    role="option"
                    aria-selected={index === atSafeActiveIndex}
                    onMouseEnter={() => setAtActiveIndex(index)}
                    onMouseDown={(event) => event.preventDefault()}
                    onClick={() => selectFileEntry(entry)}
                      className={
                        'ui-menu__item'
                        + (index === atSafeActiveIndex ? ' is-active' : '')
                      }
                    >
                      <span className="ui-menu__icon">
                        {entry.kind === 'directory'
                          ? <FolderIcon size={14} />
                          : entry.kind === 'workflow-definition'
                            ? <BoltIcon size={14} />
                            : entry.kind === 'task-reference'
                              ? <ChatBubbleIcon size={14} />
                              : <FileIcon size={14} />}
                      </span>
                      <span className="ui-menu__label">
                        {labelHasToken
                          ? <TokenRichText text={label} singleLine interactive={false} />
                          : label}
                      </span>
                      <span className="ui-menu__desc">{desc}</span>
                    </button>
                )
              })}
            </>
          </div>
        ) : null}

        <InlineComposer
          ref={editorRefCallback}
          rawContent={effectiveDraft.rawContent}
          tokens={effectiveDraft.tokens}
          placeholder={placeholder}
          onChange={handleChangeDraft}
          onCaretChange={handleCaretChange}
          onKeyDown={handleKeyDown}
          onBlur={handleBlur}
          onRemoveToken={onRemoveInlineToken}
          workspaceRoot={effectiveWorkspaceRoot || undefined}
          onFilePasteError={handleFilePasteError}
        />
      </div>
      {footerControls ? (
        <div>{footerControls}</div>
      ) : null}
      {error ? (
        <div className="nagent-error">
          {error}
        </div>
      ) : null}
      {showSendButton || hint ? (
        <div className="nagent-composer__row">
          {hint ? (
            <span className="nagent-composer__hint">{hint}</span>
          ) : null}
          {showSendButton ? (
            <Button
              variant="primary"
              size="sm"
              onClick={handleSubmit}
              disabled={submitDisabled}
              className="nagent-composer__send"
            >
              <ArrowRightIcon size={14} />
              {submitLabel}
            </Button>
          ) : null}
        </div>
      ) : null}
      <ExternalFilePickerModal
        open={externalPickerOpen}
        onClose={() => setExternalPickerOpen(false)}
        onPick={handleExternalFilePick}
        workspaceRoot={workspace}
        workerId={workerId}
      />
    </div>
    </>
  )
}
