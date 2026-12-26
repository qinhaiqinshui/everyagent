/**
 * Git 提交详情标签类型定义（插件版，注册表 key `git-commit`）。
 *
 * 由 GitHistoryPanel 点击提交行打开：独立标签页展示该提交的变更文件清单，
 * 点击文件再开 diff 标签。标签数据（data 参数袋）：workspaceRoot / commit(完整 id) /
 * shortId / message / author / ts(epoch ms 字符串) / focusPath?(单文件历史聚焦文件)。
 *
 * 使用 PluginWorkspaceTab（plugin-api 最小化接口）；pluginTabType 字段不在最小化
 * 接口中，按需强转访问（不回头引用 web 内部 WorkspaceTab 类型）。
 */

import type { ReactNode } from 'react'
import type {
  PluginWorkspaceTab,
  UiWorkspaceTabTypeDefinition,
  WorkspaceTabRenderContext,
} from '@everyagent/plugin-api'
import { GitIcon } from './icons'
import { createLazyRouteComponent } from './lazy'

const LazyGitCommitPanel = createLazyRouteComponent(() => import('./GitCommitPanel'))

function getData(tab: PluginWorkspaceTab, key: string): string {
  if (tab.tabType !== 'plugin') return ''
  return tab.data?.[key] ?? ''
}

export const gitCommitTabType: UiWorkspaceTabTypeDefinition = {
  tabTypeKey: 'git-commit',
  pluginId: 'git',
  renderTab: (tab: PluginWorkspaceTab, _ctx: WorkspaceTabRenderContext): ReactNode => {
    const pluginTab = tab as PluginWorkspaceTab & { pluginTabType?: string }
    if (pluginTab.tabType !== 'plugin' || pluginTab.pluginTabType !== 'git-commit') return null
    return (
      <LazyGitCommitPanel
        workspaceRoot={getData(tab, 'workspaceRoot')}
        commitId={getData(tab, 'commit')}
        shortId={getData(tab, 'shortId')}
        message={getData(tab, 'message')}
        author={getData(tab, 'author')}
        ts={Number(getData(tab, 'ts')) || 0}
        focusPath={getData(tab, 'focusPath') || undefined}
      />
    )
  },
  renderIcon: () => <GitIcon />,
  getLabel: (tab: PluginWorkspaceTab) => (tab.tabType === 'plugin' ? (tab.title ?? '') : ''),
  getTitle: (tab: PluginWorkspaceTab) => getData(tab, 'message') || getData(tab, 'commit'),
  getCloseAriaLabel: (tab: PluginWorkspaceTab) => `关闭提交详情 ${tab.tabType === 'plugin' ? (tab.title ?? '') : ''}`,
  getSidebarActivityId: () => null,
}
