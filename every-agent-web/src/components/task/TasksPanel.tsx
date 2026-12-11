import React from 'react'
import { taskQueryService, type TaskListItemSnapshot } from '@/query/taskQueryService'
import { isTaskActive } from '@/task/taskStatusPresentation'
import SidebarScrollArea from '@/components/shared/SidebarScrollArea'
import { getDefaultRuntimeService } from '@/task'
import { taskStore } from '@/task/taskStore'
import { workspaceRegistry, type WorkspaceEntry } from '@/hub/workspaceRegistry'
import { domainEventBus, DOMAIN_EVENTS } from '@/events/eventBus'
import { useWorkspaceShell } from '@/components/app/WorkspaceShellContext'
import ListRowActions, { type ListRowActionsHandle } from '@/components/shared/ui/ListRowActions'
import { useResponsiveViewport } from '@/hooks/useResponsiveViewport'
import { useLongPress } from '@/hooks/useLongPress'
import ContextBattery from '@/components/task/ContextBattery'
import type { AgentListItem } from '@/components/task/AgentListPanel'
import { ChevronDownIcon, CopyIcon, MagnifierCheckIcon, MoreHorizontalIcon, PlusIcon } from '@/components/shared/AppGlyphs'
import { Button, IconButton } from '@/components/shared/ui'
import ActionMenu from '@/components/shared/ui/ActionMenu'
import { useAppUi } from '@/components/app/AppUiContext'
import { copyText, copyTextSync } from '@/utils/clipboard'
import ConfirmDialog from '@/components/shared/ConfirmDialog'
import ManualCopyDialog from '@/components/shared/ManualCopyDialog'
import PropertiesDialog from '@/components/shared/PropertiesDialog'
import { buildWorkspacePropertyItems, getWorkspaceDisplayName } from '@/components/shared/workspacePropertyUtils'
import { Checkbox } from 'antd'
import TokenRichText from '@/composerToken/TokenRichText'
import { stripTokensToLabels } from '@/composerToken/composerOpaqueToken'
import { buildTaskReferenceToken } from '@/composerToken/taskReferenceToken'

const runtimeService = getDefaultRuntimeService()

/** 任务列表组级动作（如"在此工作区新建任务"）。 */
interface TaskListGroupAction {
  id: string
  label: string
  onSelect: () => void
}

/** 任务列表分组（按 workspace 分组，由 TasksPanel 内置分组器产出）。 */
interface TaskListGroup<T> {
  key: string
  label: string
  title?: string
  tasks: T[]
  actions?: TaskListGroupAction[]
  defaultCollapsed?: boolean
}



/**
 * 将时间戳格式化为「年-月-日 时:分:秒」,24 小时制。
 * 使用本地时区组件手动拼接,避免 toLocaleString 的本地化差异(如 12 小时制 AM/PM)。
 */
function formatTaskTime(value: number | string): string {
  const date = new Date(value)
  if (Number.isNaN(date.getTime())) return ''
  const pad = (num: number) => String(num).padStart(2, '0')
  const year = date.getFullYear()
  const month = pad(date.getMonth() + 1)
  const day = pad(date.getDate())
  const hours = pad(date.getHours())
  const minutes = pad(date.getMinutes())
  const seconds = pad(date.getSeconds())
  return `${year}-${month}-${day} ${hours}:${minutes}:${seconds}`
}

/**
 * 相对时间文案:
 * - 1 分钟内 → 刚刚
 * - 1 小时内 → x 分钟前
 * - 24 小时内 → x 小时前
 * - 7 天内(含)→ x 天前
 * - 超过 7 天或无效时间 → 返回 null(调用方回退到绝对时间)。
 * 未来时间(时钟偏差)按「刚刚」处理。
 */
function formatRelativeTime(value: number | string): string | null {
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

/** Task 面板打开动作输入。 */
interface TaskListSelection {
  /** 任务 ID。 */
  taskId: string
  /** 展示标题。 */
  displayTitle: string
}

/**
 * 任务列表行电池详情卡数据:把 TaskListItemSnapshot 整形为**任务级汇总项**
 * (与聊天页电池详情卡同构,卡片信息与样式完全复用 AgentInfoHoverCard)。
 * contextUsage 本就是 worker usage 投影器的任务级聚合(任务下所有 agent 最近一轮
 * 上下文占用/窗口逐 agent 累加),创建时间用任务创建时间;列表行无 agentMeta 台账,
 * 累计 tokens 缺失,由卡片显示「—」(聊天页打开建流后由 agentMeta 求和补齐)。
 * 汇总项不带任何 agent 身份(isAggregate=true,不填主 agent 的 agentId)——电池详情卡
 * 只显示任务级汇总,主 agent 自己的用量只在任务详情的 agent 列表里显示。
 */
function toBatteryAgentItem(task: TaskListItemSnapshot): AgentListItem | null {
  const usage = task.contextUsage
  if (!usage) {
    return null
  }
  const used = usage.promptTokens ?? usage.totalTokens ?? 0
  const windowTokens = usage.maxTokens
  return {
    agentId: '',
    title: '全部 agent',
    status: task.status,
    isAggregate: true,
    meta: {
      agentId: '',
      createdAt: task.createdAt > 0 ? task.createdAt : undefined,
      model: usage.model,
      contextUsed: used,
      contextWindow: windowTokens > 0 ? windowTokens : undefined,
      updatedAt: usage.lastUpdatedAt,
    },
    contextRatio: windowTokens > 0 ? Math.min(1, Math.max(0, used / windowTokens)) : undefined,
  }
}

/**
 * Task 面板。
 * 负责展示全局 Task 列表（按挂靠工作区分组、可折叠，架构 D16），
 * 并把打开动作统一导向 Task 聊天页。
 */
export default function TasksPanel({
  onSelect,
  onCreateNewTask,
  onDeletedTasks,
  embedded = false,
  activeTaskId,
}: {
  onSelect: (task: TaskListSelection) => void
  onCreateNewTask?: (preset?: { workspace?: string }) => void
  onDeletedTasks?: (taskIds: string[]) => void
  embedded?: boolean
  activeTaskId?: string
}) {
  const [tasks, setTasks] = React.useState<TaskListItemSnapshot[]>([])
  const [error, setError] = React.useState('')
  /** 当前处于批量删除模式的工作区组 key；null = 未启用。批量删除只作用于该组任务。 */
  const [batchGroupKey, setBatchGroupKey] = React.useState<string | null>(null)
  const [selectedTaskIds, setSelectedTaskIds] = React.useState<string[]>([])
  const [deleting, setDeleting] = React.useState(false)
  const [confirmOpen, setConfirmOpen] = React.useState(false)
  /** 单任务删除确认弹窗的目标任务；null = 未打开。 */
  const [singleDeleteTarget, setSingleDeleteTarget] = React.useState<TaskListItemSnapshot | null>(null)
  /** 工作区属性弹窗:当前查看属性的工作区条目(复用资源管理器同款弹窗);null = 关闭。 */
  const [workspacePropertiesTarget, setWorkspacePropertiesTarget] = React.useState<WorkspaceEntry | null>(null)

  const reload = React.useCallback(() => {
    try {
      setTasks(taskQueryService.listTaskListItems())
      setError('')
    } catch (reloadError) {
      setTasks([])
      setError(reloadError instanceof Error ? reloadError.message : '任务列表加载失败')
    }
  }, [])

  // 分页:默认只加载最近 INITIAL_PAGE_SIZE 个,组内点击「加载更多」按组的
  // worker×workspace 口径拉下一页(同一 worker 的其他工作区互不影响、不串联)。
  const loadingGroupsRef = React.useRef(new Set<string>())
  const [loadingGroups, setLoadingGroups] = React.useState<ReadonlySet<string>>(new Set())

  /** 组的分页口径:workerId + workspace 过滤(空串=未挂靠工作区组,不过滤)。 */
  const handleGroupLoadMore = React.useCallback((groupKey: string, pages: Array<{ workerId: string; workspace: string }>) => {
    if (loadingGroupsRef.current.has(groupKey)) return
    const targets = pages.filter((page) => taskStore.hasMore(page.workerId, page.workspace))
    if (targets.length === 0) return
    loadingGroupsRef.current.add(groupKey)
    setLoadingGroups((current) => new Set(current).add(groupKey))
    void Promise.all(targets.map((page) => taskStore.loadMore(page.workerId, page.workspace))).finally(() => {
      loadingGroupsRef.current.delete(groupKey)
      setLoadingGroups((current) => {
        const next = new Set(current)
        next.delete(groupKey)
        return next
      })
    })
  }, [])

  // 工作区分组(D16):任务按挂靠工作区分组展示,无"当前工作区"过滤,多工作区任务并陈。
  const [registry, setRegistry] = React.useState(workspaceRegistry.current)
  React.useEffect(() => workspaceRegistry.subscribe(setRegistry), [])

  React.useEffect(() => {
    reload()
  }, [reload])

  React.useEffect(() => {
    /**
     * hub 版:任务列表来自 taskStore 镜像(tasks.list + tasks 频道),
     * store 每次变更推送快照,这里整体重载列表即可。
     */
    taskStore.start()
    return taskStore.subscribe(reload)
  }, [reload])

  React.useEffect(() => {
    setSelectedTaskIds((current) => current.filter((taskId) => {
      const task = tasks.find((item) => item.taskId === taskId)
      return Boolean(task && !isTaskActive(task.status))
    }))
  }, [tasks])

  const [collapsedGroups, setCollapsedGroups] = React.useState<Set<string>>(new Set())

  /**
   * 任务列表分组：按挂靠工作区内置分组（D16，无插件路径）。
   * 组序=注册表顺序（默认工作区在前），只保留有任务的分组，空工作区不展示；
   * registry 未加载返回 null 回退扁平列表（防首帧全部误归尾组）。
   * workspace 为空（旧任务）或已不在注册表（workspaces.remove 不删任务）的
   * 任务合并于尾组「未挂靠工作区」。
   * pages 为组的分页口径(workerId+workspace 过滤;组内「加载更多」按此定向续拉)。
   */
  const groups = React.useMemo<(TaskListGroup<TaskListItemSnapshot> & { pages: Array<{ workerId: string; workspace: string }>; workspace?: WorkspaceEntry })[] | null>(() => {
    if (!registry) return null
    const knownRoots = new Set(registry.workspaces.map((entry) => entry.root))
    const out: Array<TaskListGroup<TaskListItemSnapshot> & { pages: Array<{ workerId: string; workspace: string }>; workspace?: WorkspaceEntry }> = []
    for (const entry of registry.workspaces) {
      const groupTasks = tasks.filter((task) => task.workspace === entry.root)
      if (groupTasks.length === 0) continue
      out.push({
        key: `ws:${entry.root}`,
        label: getWorkspaceDisplayName(entry.root),
        title: entry.root,
        tasks: groupTasks,
        pages: entry.workerId ? [{ workerId: entry.workerId, workspace: entry.root }] : [],
        /** 组对应的工作区条目,供组头「搜索」「属性」使用(注册表条目)。 */
        workspace: entry,
        ...(onCreateNewTask
          ? {
              actions: [{
                id: `new:${entry.root}`,
                label: '在此工作区新建任务',
                onSelect: () => onCreateNewTask({ workspace: entry.root }),
              }],
            }
          : null),
      })
    }
    const unattached = tasks.filter((task) => !task.workspace || !knownRoots.has(task.workspace))
    if (unattached.length > 0) {
      out.push({
        key: 'ws:__none__',
        label: '未挂靠工作区',
        tasks: unattached,
        pages: [...new Set(unattached.map((task) => task.workerId).filter((workerId): workerId is string => Boolean(workerId)))]
          .map((workerId) => ({ workerId, workspace: '' })),
      })
    }
    return out
  }, [tasks, registry, onCreateNewTask])

  const handleToggleGroupCollapse = React.useCallback((groupKey: string) => {
    setCollapsedGroups((current) => {
      const next = new Set(current)
      if (next.has(groupKey)) {
        next.delete(groupKey)
      } else {
        next.add(groupKey)
      }
      return next
    })
  }, [])

  // 当前批量删除作用的工作区组：批量删除只针对该组任务。
  const batchGroup = React.useMemo(
    () => (batchGroupKey ? groups?.find((group) => group.key === batchGroupKey) ?? null : null),
    [batchGroupKey, groups],
  )

  /** 当前批删组内可删除（非 running）的任务。 */
  const batchGroupSelectableTasks = React.useMemo(
    () => batchGroup?.tasks.filter((task) => !isTaskActive(task.status)) ?? [],
    [batchGroup],
  )

  /** 当前批删组内被选中的任务。 */
  const batchGroupSelectedTasks = React.useMemo(
    () => batchGroup?.tasks.filter((task) => selectedTaskIds.includes(task.taskId)) ?? [],
    [batchGroup, selectedTaskIds],
  )

  // 批删组消失或组内无可删除任务时自动退出批量删除模式。
  React.useEffect(() => {
    if (!batchGroupKey) return
    if (!batchGroup || batchGroupSelectableTasks.length === 0) {
      setBatchGroupKey(null)
      setSelectedTaskIds([])
    }
  }, [batchGroupKey, batchGroup, batchGroupSelectableTasks])

  const allSelectableChecked = batchGroupSelectableTasks.length > 0
    && batchGroupSelectableTasks.every((task) => selectedTaskIds.includes(task.taskId))

  const handleToggleSelectAll = React.useCallback(() => {
    const ids = batchGroupSelectableTasks.map((task) => task.taskId)
    setSelectedTaskIds((current) => {
      const allChecked = ids.length > 0 && ids.every((id) => current.includes(id))
      return allChecked
        ? current.filter((id) => !ids.includes(id))
        : [...new Set([...current, ...ids])]
    })
  }, [batchGroupSelectableTasks])

  const handleToggleTask = React.useCallback((task: TaskListItemSnapshot) => {
    if (isTaskActive(task.status)) {
      return
    }
    setSelectedTaskIds((current) => (
      current.includes(task.taskId)
        ? current.filter((taskId) => taskId !== task.taskId)
        : [...current, task.taskId]
    ))
  }, [])

  const handleDeleteSelected = React.useCallback(async () => {
    if (batchGroupSelectedTasks.length === 0 || deleting) {
      return
    }
    setDeleting(true)
    setError('')
    const deletedTaskIds: string[] = []
    try {
      for (const task of batchGroupSelectedTasks) {
        await runtimeService.deleteTask(task.taskId)
        deletedTaskIds.push(task.taskId)
      }
      setBatchGroupKey(null)
      setSelectedTaskIds([])
      onDeletedTasks?.(deletedTaskIds)
      await reload()
    } catch (deleteError) {
      setError(deleteError instanceof Error ? deleteError.message : '删除任务失败')
      setSelectedTaskIds((current) => current.filter((taskId) => !deletedTaskIds.includes(taskId)))
      if (deletedTaskIds.length > 0) {
        onDeletedTasks?.(deletedTaskIds)
      }
      await reload()
    } finally {
      setDeleting(false)
    }
  }, [batchGroupSelectedTasks, deleting, onDeletedTasks, reload])

  const handleDeleteTask = React.useCallback(async (taskId: string) => {
    if (deleting) {
      return
    }
    setDeleting(true)
    setError('')
    try {
      await runtimeService.deleteTask(taskId)
      onDeletedTasks?.([taskId])
      await reload()
    } catch (deleteError) {
      setError(deleteError instanceof Error ? deleteError.message : '删除任务失败')
      await reload()
    } finally {
      setDeleting(false)
    }
  }, [deleting, onDeletedTasks, reload])

  const handleOpenTask = React.useCallback((task: TaskListItemSnapshot) => {
    onSelect({
      taskId: task.taskId,
      displayTitle: stripTokensToLabels(task.displayTitle),
    })
  }, [onSelect])

  const { showToast } = useAppUi()

  /** 复制失败降落伞:文本已拿到但写不进剪贴板时,弹手动复制弹窗(title=动作名,如「复制任务路径」)。 */
  const [manualCopy, setManualCopy] = React.useState<{ title: string; text: string } | null>(null)

  /**
   * 「复制任务路径」:向任务归属 worker 定向拉 task.dataDir(workspaces/<workspaceId>/tasks/
   * <taskId>/ 在 worker 宿主上的完整绝对路径)并复制到剪贴板。
   * 路径必须由 worker 提供——前端(可能远端经 hub)无从拼出 worker 宿主上的数据目录。
   *
   * 复制**必须**在点击手势内完成:非安全上下文(局域网 http)下 `navigator.clipboard`
   * 不存在,只剩同步 execCommand,而它要求手势仍在——因此这里先用菜单打开时预取到的路径
   * 走同步写(见 taskQueryService.prefetchTaskDataDir),预取没命中才退让到「取数后复制」
   * (跨 await 可能丢手势),最终失败则弹手动复制弹窗,绝不只报一句失败。
   */
  const handleCopyTaskPath = React.useCallback(async (task: TaskListItemSnapshot) => {
    const prefetched = taskQueryService.getPrefetchedTaskDataDir(task.taskId)
    if (prefetched && copyTextSync(prefetched)) {
      showToast('已复制任务路径', 'success')
      return
    }
    let path = prefetched
    let failureMessage = '复制任务路径失败'
    try {
      if (!path) {
        path = await taskQueryService.getTaskDataDir(task.taskId)
      }
      await copyText(path)
      showToast('已复制任务路径', 'success')
      return
    } catch (copyError) {
      failureMessage = copyError instanceof Error ? copyError.message : failureMessage
    }
    if (path) {
      // 路径拿到了、只是剪贴板写不进(典型:非安全上下文 + 跨 await 手势失效)。
      setManualCopy({ title: '复制任务路径', text: path })
      return
    }
    showToast(failureMessage, 'error')
  }, [showToast])

  /**
   * 「复制引用」:把任务的中性引用胶囊(task.reference opaque 串)复制到剪贴板——粘贴到
   * 任意聊天输入框即还原为胶囊(InlineComposer 粘贴分支识别 `[[[[…]]]]` 原串),提交后
   * worker 侧 TaskReferenceTokenResolver 解析为「[引用任务] 标题 (taskId=…)」。
   * token 全部由列表数据本地构造(不跨网络 await),点击手势内 copyText 直写;标题经
   * stripTokensToLabels 拍平(与打开任务的标题同一口径);写入失败落手动复制弹窗。
   */
  const handleCopyTaskReference = React.useCallback((task: TaskListItemSnapshot) => {
    const token = buildTaskReferenceToken(task.taskId, stripTokensToLabels(task.displayTitle))
    void copyText(token.opaqueText)
      .then(() => showToast('已复制任务引用', 'success'))
      .catch(() => setManualCopy({ title: '复制任务引用', text: token.opaqueText }))
  }, [showToast])

  const { setActiveSidebarPanel } = useWorkspaceShell()

  /**
   * 工作区组「搜索」:切到搜索侧边栏(壳层统一跳转通道) + 发领域事件预填
   * worker/工作区绑定与「搜索任务内容」目标,搜索面板订阅事件落定并聚焦输入框。
   */
  const handleSearchWorkspace = React.useCallback((workspace: WorkspaceEntry) => {
    setActiveSidebarPanel('search')
    domainEventBus.emit(DOMAIN_EVENTS.WORKSPACE_SEARCH_PANEL_REQUESTED, {
      workerId: workspace.workerId,
      workspaceRoot: workspace.root,
      rootPath: '',
      label: getWorkspaceDisplayName(workspace.root),
      target: 'tasks',
    })
  }, [setActiveSidebarPanel])

  /** 已切换到「显示绝对时间」的任务集合(点击时间触发;再点切回相对时间)。 */
  const [absoluteTimeTaskIds, setAbsoluteTimeTaskIds] = React.useState<Set<string>>(new Set())

  const handleToggleTime = React.useCallback((event: React.MouseEvent, taskId: string) => {
    event.stopPropagation() // 不触发行的打开/选中
    setAbsoluteTimeTaskIds((current) => {
      const next = new Set(current)
      if (next.has(taskId)) {
        next.delete(taskId)
      } else {
        next.add(taskId)
      }
      return next
    })
  }, [])

  const isMobile = useResponsiveViewport().isMobile
  const actionRefs = React.useRef(new Map<string, ListRowActionsHandle | null>())
  const { wasLongPressed, ...longPressHandlers } = useLongPress({
    isMobile,
    delay: 500,
    onLongPress: (node, point) => {
      const taskId = node.getAttribute('data-task-id')
      if (taskId) {
        actionRefs.current.get(taskId)?.openMenu(node, point)
      }
    },
  })

  /**
   * 任务标题胶囊渲染:把 rawContent(含 opaque token 串,嵌套整体成段)交给公共组件
   * TokenRichText 渲染(与用户消息视图/插件弹窗同一套渲染逻辑);标题单行展示、
   * 不省略截断(不出现「…」)——行宽即侧边栏宽度,能显示多少就显示多少,拖宽
   * 侧边栏即可看到更多;胶囊不可交互(点击语义归任务行打开)。
   */
  const renderTaskTitle = (task: TaskListItemSnapshot) => (
    <TokenRichText
      text={task.displayTitle}
      className="nagent-task-title-replay"
      interactive={false}
    />
  )

  const renderTaskCard = (task: TaskListItemSnapshot, groupKey: string) => {
    // 高亮只跟随父级当前任务，避免本地状态滞后造成旧任务残留边框。
    const isHighlighted = task.taskId === activeTaskId
    // 是否处于批量删除模式：仅当任务所属组是当前批删组时显示勾选行。
    const batchActive = batchGroupKey === groupKey
    return (
    <div
      key={task.taskId}
      className="ui-row"
      data-task-id={task.taskId}
      onClick={batchActive ? undefined : () => {
        if (wasLongPressed()) {
          return
        }
        if (isMobile) {
          // 移动端单击即打开（触屏不触发 onDoubleClick）
          handleOpenTask(task)
        }
      }}
      onDoubleClick={batchActive ? undefined : () => handleOpenTask(task)}
      onMouseDown={(e) => {
        // 阻止浏览器「双击选中文字」的默认行为:双击打开任务时,卡片内文字不应被高亮选中。
        // e.detail 为本次按压的连击计数,>1 表示双击/三击的第二次及以后按压;preventDefault 只拦默认选字,不影响 click/dblclick 触发。
        if (e.detail > 1) e.preventDefault()
      }}
      {...longPressHandlers}
      onContextMenu={(event) => {
        // 移动端:沿用手势 hook 的处理(抑制系统原生长按菜单)。虚拟鼠标右键(mobile-keyboard
        // 悬浮球)只派发合成 contextmenu 事件,不会经过长按定时器——这里把 contextmenu 直接
        // 视作「打开更多操作菜单」请求,按事件坐标弹出(与长按同一份 items、同一定位路径);
        // Android 真实长按同样派发 contextmenu,与定时器同点重复打开,无副作用。
        longPressHandlers.onContextMenu(event)
        if (batchActive) {
          return
        }
        if (isMobile) {
          const el = event.currentTarget as HTMLElement
          const taskId = el.getAttribute('data-task-id')
          if (taskId) {
            actionRefs.current.get(taskId)?.openMenu(el, { x: event.clientX, y: event.clientY })
          }
          return
        }
        // 桌面端:右键打开该行「任务更多操作」菜单(与 ⋯ 按钮/移动端长按同一份 items),
        // 按鼠标点定位(ListRowActions 桌面端 anchorPointMode=top-start,左上角对齐鼠标点)。
        event.preventDefault()
        actionRefs.current.get(task.taskId)?.openMenu(
          event.currentTarget as HTMLElement,
          { x: event.clientX, y: event.clientY },
        )
      }}
      style={{
        ...taskCardStyle,
        ...(isHighlighted
          ? activeTaskCardStyle
          : null),
        ...(batchActive ? null : browseTaskCardStyle),
      }}
    >
      {batchActive ? (
        <div style={taskCardSelectionRowStyle}>
          <label
            style={{
              ...taskCheckboxLabelStyle,
              ...(isTaskActive(task.status) ? disabledCheckboxLabelStyle : null),
            }}
          >
            <Checkbox
              checked={selectedTaskIds.includes(task.taskId)}
              disabled={isTaskActive(task.status) || deleting}
              onChange={() => handleToggleTask(task)}
            />
            <span>{isTaskActive(task.status) ? '进行中不可删除' : '选择删除'}</span>
          </label>
          <Button
            variant="ghost"
            size="sm"
            onClick={() => onSelect({
              taskId: task.taskId,
              displayTitle: stripTokensToLabels(task.displayTitle),
            })}
          >
            打开
          </Button>
        </div>
      ) : null}
      <div style={taskCardHeaderStyle}>
        <div style={taskTitleStyle} title={stripTokensToLabels(task.displayTitle)}>
          {renderTaskTitle(task)}
        </div>
        {!batchActive ? (
          <span style={{ marginLeft: 'auto' }}>
            <ListRowActions
              ref={(el) => {
                actionRefs.current.set(task.taskId, el)
              }}
              // 菜单一打开就预取路径:点击「复制任务路径」时路径已就绪,
              // 同步写入剪贴板不跨 await(非安全上下文下 execCommand 才认这个手势)。
              onOpen={() => taskQueryService.prefetchTaskDataDir(task.taskId)}
              items={[
                {
                  key: 'copyDataDir',
                  label: '复制任务路径',
                  icon: <CopyIcon size={13} />,
                  onSelect: () => void handleCopyTaskPath(task),
                },
                {
                  key: 'copyReference',
                  label: '复制引用',
                  icon: <CopyIcon size={13} />,
                  onSelect: () => handleCopyTaskReference(task),
                },
                {
                  key: 'delete',
                  label: '删除',
                  danger: true,
                  disabled: isTaskActive(task.status) || deleting,
                  onSelect: () => setSingleDeleteTarget(task),
                },
              ]}
              title="任务更多操作"
              isMobile={isMobile}
            />
          </span>
        ) : null}
      </div>
      <div style={taskMetaRowStyle}>
        <span style={taskIdStyle} title={task.taskId}>
          {task.taskId}
        </span>
        <span
          style={{ ...taskMetaStyle, cursor: 'help' }}
          title={formatTaskTime(task.updatedAt)}
          onClick={(event) => handleToggleTime(event, task.taskId)}
        >
          {(() => {
            const relative = formatRelativeTime(task.updatedAt)
            // 超过 7 天默认绝对时间;点击切换相对/绝对展示。
            return relative !== null && !absoluteTimeTaskIds.has(task.taskId)
              ? relative
              : formatTaskTime(task.updatedAt)
          })()}
        </span>
        <span
          style={{
            ...statusPillStyle,
            ...(task.statusTone === 'active'
              ? activeStatusPillStyle
              : task.statusTone === 'waiting'
                ? waitingStatusPillStyle
                : task.statusTone === 'completed'
                  ? completedStatusPillStyle
                  : task.statusTone === 'stopped'
                    ? stoppedStatusPillStyle
                    : task.statusTone === 'error'
                      ? errorStatusPillStyle
                      : idleStatusPillStyle),
          }}
        >
          {task.statusLabel}
        </span>
        {task.contextUsage ? (
          <span style={ctxIndicatorStyle}>
            <ContextBattery
              taskId={task.taskId}
              monitor={task.contextUsage}
              agentItem={toBatteryAgentItem(task)}
            />
          </span>
        ) : null}
      </div>
    </div>
  )
  }

  /**
   * 组内「加载更多」:挂在组内任务列表末尾(工作区分组内部底部),
   * 点击仅向该组来源 worker 续拉下一页;无更多或拉取中不渲染/显示加载中。
   */
  const renderGroupLoadMore = (group: { key: string; pages: Array<{ workerId: string; workspace: string }> }) => {
    if (!group.pages.some((page) => taskStore.hasMore(page.workerId, page.workspace))) {
      return null
    }
    if (loadingGroups.has(group.key)) {
      return <div key="load-more" style={loadMoreFooterStyle}>加载中…</div>
    }
    return (
      <a
        key="load-more"
        href="#load-more"
        role="button"
        style={loadMoreLinkStyle}
        onClick={(event) => {
          event.preventDefault()
          handleGroupLoadMore(group.key, group.pages)
        }}
      >
        加载更多
      </a>
    )
  }

  return (
    <div
      style={{
        ...shellStyle,
        ...(embedded ? embeddedShellStyle : standaloneShellStyle),
      }}
    >
      <SidebarScrollArea
        style={listStyle}
      >
        {error ? (
          <div style={errorStyle}>{error}</div>
        ) : null}
        {groups === null
          ? tasks.map((task) => renderTaskCard(task, ''))
          : groups.map((group) => {
            const collapsed = collapsedGroups.has(group.key)
            const groupBatchActive = group.key === batchGroupKey
            return (
              <div key={group.key} style={groupSectionStyle}>
                <div style={groupHeaderStyle}>
                  <span
                    style={groupChevronButtonStyle}
                    title={collapsed ? '展开' : '折叠'}
                    role="button"
                    aria-expanded={!collapsed}
                    onClick={() => handleToggleGroupCollapse(group.key)}
                  >
                    <ChevronDownIcon
                      size={13}
                      style={collapsed ? { ...groupChevronStyle, ...groupChevronCollapsedStyle } : groupChevronStyle}
                    />
                  </span>
                  <span style={groupLabelStyle} title={group.title ?? group.label}>{group.label}</span>
                  {group.actions?.map((action) => (
                    <IconButton
                      key={action.id}
                      variant="ghost"
                      icon={<PlusIcon size={13} />}
                      style={groupAddButtonWrapStyle}
                      title={action.label}
                      aria-label={action.label}
                      onClick={(event) => {
                        event.stopPropagation()
                        action.onSelect()
                      }}
                    />
                  ))}
                  {groupBatchActive ? (
                    <span style={batchControlsStyle}>
                      {batchGroupSelectableTasks.length > 0 ? (
                        <label style={selectAllLabelStyle}>
                          <Checkbox
                            checked={allSelectableChecked}
                            onChange={handleToggleSelectAll}
                          />
                          <span>全选</span>
                        </label>
                      ) : null}
                      <Button
                        variant="danger"
                        size="sm"
                        disabled={batchGroupSelectedTasks.length === 0 || deleting}
                        onClick={() => {
                          setConfirmOpen(true)
                        }}
                      >
                        {deleting ? '删除中...' : `删除${batchGroupSelectedTasks.length > 0 ? ` (${batchGroupSelectedTasks.length})` : ''}`}
                      </Button>
                      <Button
                        variant="ghost"
                        size="sm"
                        disabled={deleting}
                        onClick={() => {
                          setBatchGroupKey(null)
                          setSelectedTaskIds([])
                        }}
                      >
                        取消
                      </Button>
                    </span>
                  ) : null}
                  {group.workspace ? (
                    <ActionMenu
                      ariaLabel="更多操作"
                      align="end"
                      triggerIcon={<MoreHorizontalIcon size={13} />}
                      items={[
                        {
                          key: 'search',
                          label: '搜索',
                          icon: <MagnifierCheckIcon size={13} />,
                          disabled: !group.workspace.workerId,
                          onSelect: () => {
                            if (group.workspace) handleSearchWorkspace(group.workspace)
                          },
                        },
                        {
                          key: 'properties',
                          label: '属性',
                          onSelect: () => {
                            if (group.workspace) setWorkspacePropertiesTarget(group.workspace)
                          },
                        },
                        {
                          key: 'batch-delete',
                          label: '批量删除',
                          danger: true,
                          disabled: group.tasks.every((task) => isTaskActive(task.status))
                            || deleting
                            || batchGroupKey !== null,
                          onSelect: () => {
                            setSelectedTaskIds([])
                            setBatchGroupKey(group.key)
                          },
                        },
                      ]}
                    />
                  ) : null}
                </div>
                {collapsed ? null : (
                  <div style={groupTasksStyle}>
                    {group.tasks.map((task) => renderTaskCard(task, group.key))}
                    {renderGroupLoadMore(group)}
                  </div>
                )}
              </div>
            )
          })}
        {/* 全局空态:无任何任务时不渲染分组,给一行弱提示(registry 未加载时同理)。 */}
        {!error && tasks.length === 0 ? (
          <div style={emptyStyle}>暂无任务</div>
        ) : null}
      </SidebarScrollArea>
      <ConfirmDialog
        open={confirmOpen}
        title="批量删除任务"
        message={`确定要删除选中组内的 ${batchGroupSelectedTasks.length} 个任务吗？操作不可恢复。`}
        confirmLabel={`删除${batchGroupSelectedTasks.length > 0 ? ` (${batchGroupSelectedTasks.length})` : ''}`}
        danger
        onConfirm={async () => {
          setConfirmOpen(false)
          await handleDeleteSelected()
        }}
        onCancel={() => setConfirmOpen(false)}
      />
      <ConfirmDialog
        open={Boolean(singleDeleteTarget)}
        title="删除任务"
        message={`确定要删除任务「${stripTokensToLabels(singleDeleteTarget?.displayTitle ?? '')}」吗？该操作不可恢复。`}
        confirmLabel={deleting ? '删除中...' : '删除'}
        danger
        onConfirm={async () => {
          const target = singleDeleteTarget
          setSingleDeleteTarget(null)
          if (target) {
            await handleDeleteTask(target.taskId)
          }
        }}
        onCancel={() => setSingleDeleteTarget(null)}
      />
      <PropertiesDialog
        open={Boolean(workspacePropertiesTarget)}
        title="工作区属性"
        name={workspacePropertiesTarget ? getWorkspaceDisplayName(workspacePropertiesTarget.root) : undefined}
        items={workspacePropertiesTarget ? buildWorkspacePropertyItems(workspacePropertiesTarget) : []}
        onClose={() => setWorkspacePropertiesTarget(null)}
      />
      <ManualCopyDialog
        open={manualCopy !== null}
        title={manualCopy?.title ?? '手动复制'}
        text={manualCopy?.text ?? ''}
        onClose={() => setManualCopy(null)}
      />
    </div>
  )
}

const shellStyle: React.CSSProperties = {
  display: 'flex',
  flexDirection: 'column',
  gap: 8,
  minHeight: 0,
}

const standaloneShellStyle: React.CSSProperties = {
  border: '1px solid var(--border)',
  borderRadius: 'var(--radius-lg)',
  background: 'var(--bg-secondary)',
  padding: 10,
}

const embeddedShellStyle: React.CSSProperties = {
  height: '100%',
  background: 'var(--bg-secondary)',
}

const batchControlsStyle: React.CSSProperties = {
  display: 'inline-flex',
  alignItems: 'center',
  gap: 6,
  flexShrink: 0,
}

/** 组头「在此工作区新建任务」图标按钮：仅负责推到右侧，视觉与「批量删除更多操作」一致（IconButton text 风格）。 */
const groupAddButtonWrapStyle: React.CSSProperties = {
  marginLeft: 'auto',
  flexShrink: 0,
}

const secondaryButtonStyle: React.CSSProperties = {
  border: '1px solid var(--border-light)',
  borderRadius: 999,
  background: 'var(--bg-primary)',
  color: 'var(--text-primary)',
  padding: '4px 10px',
  fontSize: 'var(--text-xs)',
  fontWeight: 700,
  cursor: 'pointer',
  flexShrink: 0,
}

const deleteButtonStyle: React.CSSProperties = {
  border: '1px solid color-mix(in srgb, var(--accent-red) 30%, var(--border-light))',
  borderRadius: 999,
  background: 'color-mix(in srgb, var(--accent-red-dim) 72%, var(--bg-primary))',
  color: 'var(--accent-red)',
  padding: '4px 10px',
  fontSize: 'var(--text-xs)',
  fontWeight: 700,
  cursor: 'pointer',
  flexShrink: 0,
}

const disabledButtonStyle: React.CSSProperties = {
  opacity: 0.5,
  cursor: 'not-allowed',
}

const selectAllLabelStyle: React.CSSProperties = {
  display: 'inline-flex',
  alignItems: 'center',
  gap: 6,
  fontSize: 'var(--text-xs)',
  color: 'var(--text-muted)',
  userSelect: 'none',
}

const checkboxStyle: React.CSSProperties = {
  margin: 0,
}

const listStyle: React.CSSProperties = {
  display: 'flex',
  flexDirection: 'column',
  gap: 6,
  minHeight: 0,
  // 滚动职责归 SidebarScrollArea 的 viewport;内容层不设 overflowY
  // (单向 auto 会把另一方向 visible 计算为 auto,内容超宽时冒出横向滚动条)。
  paddingRight: 2,
}

const groupSectionStyle: React.CSSProperties = {
  display: 'flex',
  flexDirection: 'column',
  gap: 4,
  padding: '6px 6px',
  borderRadius: 'var(--radius-md)',
  border: '1px solid var(--border-light)',
  background: 'var(--bg-primary)',
}

const groupHeaderStyle: React.CSSProperties = {
  display: 'flex',
  alignItems: 'center',
  gap: 6,
  minWidth: 0,
}

/** 折叠/展开触发图标:仅点击该图标才折叠或展开。 */
const groupChevronButtonStyle: React.CSSProperties = {
  display: 'inline-flex',
  alignItems: 'center',
  justifyContent: 'center',
  flexShrink: 0,
  cursor: 'pointer',
  padding: 2,
  borderRadius: 'var(--radius-sm)',
  color: 'var(--text-muted)',
}

const groupChevronStyle: React.CSSProperties = {
  flexShrink: 0,
  color: 'var(--text-muted)',
  transition: 'transform 0.15s ease',
}

const groupChevronCollapsedStyle: React.CSSProperties = {
  transform: 'rotate(-90deg)',
}

const groupLabelStyle: React.CSSProperties = {
  fontSize: 'var(--text-sm)',
  fontWeight: 700,
  color: 'var(--text-primary)',
  overflow: 'hidden',
  textOverflow: 'ellipsis',
  whiteSpace: 'nowrap',
  minWidth: 0,
  flex: '0 1 auto',
}

const groupTasksStyle: React.CSSProperties = {
  display: 'flex',
  flexDirection: 'column',
  gap: 3,
}

const taskCardStyle: React.CSSProperties = {
  // 默认态不画可见边框，避免已打开但未激活的任务仍然像“被选中”。
  // 用 longhand（borderWidth/borderStyle/borderColor）而非 `border` shorthand，
  // 否则与 activeTaskCardStyle 的 `borderColor` 混用时 React style diff 不彻底：
  // 切回默认态时 `border` 这个 key 没变不会重设，浏览器里 border-width/border-style
  // 残留、border-color 被清空，导致旧任务卡片看起来仍有边框。
  borderWidth: 1,
  borderStyle: 'solid',
  borderColor: 'transparent',
  borderRadius: 'var(--radius-md)',
  background: 'var(--bg-primary)',
  color: 'var(--text-primary)',
  padding: '6px 10px',
  display: 'flex',
  flexDirection: 'column',
  gap: 3,
}

const browseTaskCardStyle: React.CSSProperties = {
  cursor: 'pointer',
}

const activeTaskCardStyle: React.CSSProperties = {
  borderColor: 'var(--accent-blue)',
  background: 'var(--accent-blue-dim)',
}

const taskCardSelectionRowStyle: React.CSSProperties = {
  display: 'flex',
  alignItems: 'center',
  justifyContent: 'space-between',
  gap: 8,
}

const taskCheckboxLabelStyle: React.CSSProperties = {
  display: 'inline-flex',
  alignItems: 'center',
  gap: 6,
  fontSize: 'var(--text-xs)',
  color: 'var(--text-muted)',
  userSelect: 'none',
}

const disabledCheckboxLabelStyle: React.CSSProperties = {
  opacity: 0.7,
}

const openTaskButtonStyle: React.CSSProperties = {
  border: '1px solid var(--border-light)',
  borderRadius: 999,
  background: 'var(--bg-secondary)',
  color: 'var(--text-primary)',
  padding: '2px 10px',
  fontSize: 'var(--text-xs)',
  fontWeight: 700,
  cursor: 'pointer',
  flexShrink: 0,
}

const taskCardHeaderStyle: React.CSSProperties = {
  display: 'flex',
  alignItems: 'flex-start',
  justifyContent: 'space-between',
  gap: 6,
}

const taskTitleStyle: React.CSSProperties = {
  fontSize: 'var(--text-sm)',
  fontWeight: 700,
  minWidth: 0,
  flex: 1,
  // 单行展示、不省略:nowrap + clip(无「…」),行宽即侧边栏宽度,拖宽可见更多;
  // overflow:hidden 把溢出裁在行边界,不外溢到操作按钮/卡片外。
  overflow: 'hidden',
  textOverflow: 'clip',
  whiteSpace: 'nowrap',
}

const taskMetaRowStyle: React.CSSProperties = {
  display: 'flex',
  alignItems: 'center',
  gap: 8,
  flexWrap: 'nowrap',
  minWidth: 0,
}

const taskIdStyle: React.CSSProperties = {
  minWidth: 0,
  flex: '1 1 auto',
  overflow: 'hidden',
  textOverflow: 'ellipsis',
  whiteSpace: 'nowrap',
  fontSize: 'var(--text-xs)',
  color: 'var(--text-muted)',
  fontFamily: 'var(--font-mono, monospace)',
}

const taskMetaStyle: React.CSSProperties = {
  fontSize: 'var(--text-xs)',
  color: 'var(--text-muted)',
  flexShrink: 0,
  whiteSpace: 'nowrap',
}

const statusPillStyle: React.CSSProperties = {
  borderRadius: 999,
  padding: '1px 6px',
  fontSize: 'var(--text-xs)',
  fontWeight: 400,
  flexShrink: 0,
  background: 'transparent',
}

const activeStatusPillStyle: React.CSSProperties = {
  color: 'var(--accent-blue)',
}

const waitingStatusPillStyle: React.CSSProperties = {
  color: 'var(--accent-amber)',
}

const idleStatusPillStyle: React.CSSProperties = {
  color: 'var(--text-muted)',
}

const completedStatusPillStyle: React.CSSProperties = {
  color: 'var(--accent-green)',
}

const stoppedStatusPillStyle: React.CSSProperties = {
  color: 'var(--accent-amber)',
}

const errorStatusPillStyle: React.CSSProperties = {
  color: 'var(--accent-red)',
}

const emptyStyle: React.CSSProperties = {
  fontSize: 'var(--text-xs)',
  color: 'var(--text-muted)',
  padding: '8px 4px',
}

const errorStyle: React.CSSProperties = {
  fontSize: 'var(--text-xs)',
  color: 'var(--accent-red)',
  padding: '8px 4px',
}

/** 组内「加载更多」页脚(加载中文案):弱化显示,不干扰列表主体。 */
const loadMoreFooterStyle: React.CSSProperties = {
  fontSize: 11,
  color: 'var(--text-muted)',
  textAlign: 'center',
  userSelect: 'none',
}

/** 组内「加载更多」链接(a 标签,点击后向该组来源 worker 续拉下一页)。 */
const loadMoreLinkStyle: React.CSSProperties = {
  color: 'var(--accent-blue)',
  cursor: 'pointer',
  textDecoration: 'none',
  fontSize: 11,
  fontWeight: 400,
  userSelect: 'none',
  textAlign: 'center',
  padding: '2px 0',
}

const ctxIndicatorStyle: React.CSSProperties = {
  display: 'inline-flex',
  alignItems: 'center',
  gap: 5,
  flexShrink: 0,
  marginLeft: 'auto',
}
