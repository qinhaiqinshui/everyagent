/**
 * 设置页「工作流」设置段（`ui.settings_sections` 扩展点——宿主 SettingsPanel 在
 * 全部内置段之后按 order 渲染，段壳 <section>/<h3>/目录锚点由宿主统一包，本组件
 * 只渲染段内容；组件无 props，数据经 ctx.storage 自持，见 ../runGuideStore）。
 *
 * 可配置项：运行引导语——「运行工作流」对话框启动任务时预填到新任务草稿输入框
 * 并自动发送的用户消息引导句（panels/RunDialog.tsx buildWorkflowRunSubmission
 * 组装，原为写死常量）。textarea 显示「自定义原串」（未自定义 = 空串 + placeholder
 * 展示内置默认值，语义上分得清「默认」与「自定义」）；「保存」与「恢复默认」都走
 * saveWorkflowRunGuide（空值/与默认同值自动删键回落）。
 *
 * 样式：wf-settings-* 前缀 <style> 幂等注入（Dialog.ensureDialogStyles 同款范式）；
 * 视觉与插件弹窗/面板同一语言——宿主 UI Token（var(--*) 带暗色回退值），按钮复用
 * wf-dlg-btn 的视觉规格；不依赖 antd。
 */
import React from 'react'
import { getPluginContext } from '../pluginRuntime'
import { ResizableTextarea } from '../ResizableTextarea'
import {
  DEFAULT_WORKFLOW_RUN_GUIDE,
  readRawWorkflowRunGuide,
  saveWorkflowRunGuide,
} from '../runGuideStore'

const WORKFLOW_SETTINGS_STYLE_ID = 'wf-settings-styles'

/** 段内样式注入（插件 CSS 直接 <style>，幂等；document 缺席静默）。 */
function ensureWorkflowSettingsStyles(): void {
  if (typeof document === 'undefined' || document.getElementById(WORKFLOW_SETTINGS_STYLE_ID)) return
  const style = document.createElement('style')
  style.id = WORKFLOW_SETTINGS_STYLE_ID
  style.textContent = `
.wf-settings { display: flex; flex-direction: column; gap: 8px; max-width: 620px; }
.wf-settings-desc { margin: 0; font-size: 12.5px; color: var(--text-secondary, #aab3c2); line-height: 1.7; word-break: break-word; }
.wf-settings-input { box-sizing: border-box; width: 100%; min-height: 64px; resize: vertical; background: var(--bg-primary, #0b0d12); border: 1px solid var(--border, #2a303b); border-radius: 8px; color: var(--text-primary, #eef1f5); padding: 8px 10px; font-size: 12.5px; line-height: 1.6; font-family: inherit; }
.wf-settings-input:focus { outline: none; border-color: var(--accent-blue, #61a5ff); }
.wf-settings-input::placeholder { color: var(--text-faint, #525c6a); }
.wf-settings-actions { display: flex; align-items: center; gap: 8px; flex-wrap: wrap; }
/* 按钮视觉规格 = wf-dlg-btn（弹窗层同款），保证插件内一处语言。 */
.wf-settings-btn { display: inline-flex; align-items: center; justify-content: center; gap: 5px; padding: 5px 14px; border: 1px solid var(--border-strong, #3b4658); border-radius: 6px; background: transparent; color: var(--text-secondary, #aab3c2); cursor: pointer; font-size: 12.5px; line-height: 1.4; white-space: nowrap; transition: color 0.15s ease, border-color 0.15s ease, filter 0.15s ease; }
.wf-settings-btn:hover:not(:disabled) { color: var(--text-primary, #eef1f5); border-color: var(--accent-blue, #61a5ff); }
.wf-settings-btn:disabled { opacity: 0.55; cursor: not-allowed; }
.wf-settings-btn--primary { background: var(--accent-green, #41d19c); border-color: var(--accent-green, #41d19c); color: #0b0d12; font-weight: 600; }
.wf-settings-btn--primary:hover:not(:disabled) { color: #0b0d12; border-color: var(--accent-green, #41d19c); filter: brightness(1.05); }
.wf-settings-hint { margin: 0; font-size: 12px; color: var(--text-faint, #525c6a); }
/* ── 移动端（≤768px）：textarea 16px 防 iOS 聚焦自动放大；按钮触控目标加大 ── */
@media (max-width: 768px) {
  .wf-settings-input { font-size: 16px; }
  .wf-settings-btn { min-height: 34px; padding: 6px 16px; font-size: 13px; }
}
`
  document.head.appendChild(style)
}

/** 设置段主体（宿主段壳内渲染；无 props）。 */
export function WorkflowSettingsSection() {
  React.useEffect(() => {
    ensureWorkflowSettingsStyles()
  }, [])

  /** textarea 持有「自定义原串」（非生效值）：空串 = 未自定义，placeholder 展示默认。 */
  const [text, setText] = React.useState<string>(() => {
    try {
      return readRawWorkflowRunGuide()
    } catch {
      // 插件上下文未注入（理论不可达：设置段渲染时插件必已激活）；退化为默认态。
      return ''
    }
  })
  /** 有未保存改动（保存/恢复默认后复位，控制「保存」按钮可用性）。 */
  const [dirty, setDirty] = React.useState(false)

  const save = () => {
    saveWorkflowRunGuide(text)
    setDirty(false)
    try {
      getPluginContext().ui.showToast('工作流运行引导语已保存', 'success')
    } catch {
      // toast 缺席（极旧宿主）不阻塞保存本身。
    }
  }

  const restoreDefault = () => {
    setText('')
    saveWorkflowRunGuide('')
    setDirty(false)
    try {
      getPluginContext().ui.showToast('已恢复默认运行引导语', 'success')
    } catch {
      // toast 缺席（极旧宿主）不阻塞恢复本身。
    }
  }

  return (
    <div className="wf-settings">
      <p className="wf-settings-desc">
        运行工作流时发送到聊天输入框的引导语——与工作流引用胶囊、运行参数一起组成新任务的首条消息。
        留空保存或点「恢复默认」即回到内置默认值。
      </p>
      {/* 触屏端可拖拽调高（原生 resize 手柄在移动端不可用）；下限与 .wf-settings-input 对齐 */}
      <ResizableTextarea
        className="wf-settings-input"
        minHeight={64}
        value={text}
        placeholder={`内置默认：${DEFAULT_WORKFLOW_RUN_GUIDE}`}
        spellCheck={false}
        onChange={e => {
          setText(e.target.value)
          setDirty(true)
        }}
      />
      <div className="wf-settings-actions">
        <button
          type="button"
          className="wf-settings-btn wf-settings-btn--primary"
          disabled={!dirty}
          onClick={save}
        >
          保存
        </button>
        <button
          type="button"
          className="wf-settings-btn"
          disabled={!dirty && text === ''}
          onClick={restoreDefault}
        >
          恢复默认
        </button>
        <span className="wf-settings-hint">保存后立即生效，下次运行工作流时使用。</span>
      </div>
    </div>
  )
}
