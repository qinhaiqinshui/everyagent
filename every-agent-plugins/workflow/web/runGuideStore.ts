/**
 * 「运行引导语」配置存取（ctx.storage 本地持久化——宿主 per-plugin localStorage，
 * 按 pluginId 前缀隔离，对标 VSCode globalState）。
 *
 * 「运行工作流」对话框启动任务时，会把一条用户消息预填进新任务草稿输入框并自动
 * 发送：`引导语 + workflow.reference 胶囊 + 参数普通文本`（组装见
 * panels/RunDialog.tsx 的 buildWorkflowRunSubmission）。引导语原写死在 RunDialog
 * 的 workflowRunGuide()，现在可经设置页「工作流」设置段（panels/
 * WorkflowSettingsSection.tsx）自定义。
 *
 * 存储语义：ctx.storage 只存「用户自定义值原串」，本模块收口回退——
 * readWorkflowRunGuide 读「当前生效值」（自定义 → 内置默认），saveWorkflowRunGuide
 * 对空值/与默认同值删键回落（不存等价默认值，避免「看似自定义实为默认」的脏数据）。
 * 运行链路每次现读不缓存：设置改完下次运行即生效。
 */

import { getPluginContext } from './pluginRuntime'

/** 内置默认引导语（未自定义时的回落值；RunDialog.workflowRunGuide 引用同一常量）。 */
export const DEFAULT_WORKFLOW_RUN_GUIDE = '请使用工作流技能中的 workflow_run 工具运行工作流：'

/** ctx.storage 键名（宿主已按 pluginId 前缀隔离，键名无需再带插件 id）。 */
const RUN_GUIDE_STORAGE_KEY = 'runGuide'

/**
 * 读「当前生效」的运行引导语：用户自定义值（trim 后非空）→ 内置默认值。
 * RunDialog 组装任务用户消息时调用（每次运行现读，改完设置立即生效）。
 */
export function readWorkflowRunGuide(): string {
  const raw = getPluginContext().storage.get<string>(RUN_GUIDE_STORAGE_KEY, '')
  const text = typeof raw === 'string' ? raw.trim() : ''
  return text !== '' ? text : DEFAULT_WORKFLOW_RUN_GUIDE
}

/**
 * 读「用户自定义原串」（不 trim，未自定义返回空串）——设置段回显用：
 * 空串 = 未自定义（textarea 显默认值 placeholder），非空 = 自定义值原样回显。
 */
export function readRawWorkflowRunGuide(): string {
  const raw = getPluginContext().storage.get<string>(RUN_GUIDE_STORAGE_KEY, '')
  return typeof raw === 'string' ? raw : ''
}

/**
 * 保存自定义引导语：trim 后为空、或与内置默认值逐字相同 → 删键回落默认；
 * 否则存 trim 后原串。设置段「保存」与「恢复默认」按钮共用本出口。
 */
export function saveWorkflowRunGuide(text: string): void {
  const trimmed = text.trim()
  if (trimmed === '' || trimmed === DEFAULT_WORKFLOW_RUN_GUIDE) {
    getPluginContext().storage.delete(RUN_GUIDE_STORAGE_KEY)
    return
  }
  getPluginContext().storage.set(RUN_GUIDE_STORAGE_KEY, trimmed)
}
