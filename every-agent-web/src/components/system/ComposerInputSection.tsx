/**
 * 设置页「任务输入」段：任务输入框发送键（Enter 发送 vs Ctrl+Enter 发送）。
 *
 * 设置经 `composerSendKey` 存取（worker preferences 事实源 + localStorage 缓存），
 * `RichComposer` 订阅该设置即时生效——含任务聊天页、新任务面板与插件复用场景。
 */
import React from 'react'
import { Select } from '@/components/shared/ui'
import {
  COMPOSER_SEND_KEY_PRESETS,
  loadComposerSendKey,
  saveComposerSendKey,
  subscribeComposerSendKey,
  type ComposerSendKeyMode,
} from '@/settings/composerSendKey'

export default function ComposerInputSection() {
  const [mode, setMode] = React.useState<ComposerSendKeyMode>(loadComposerSendKey)

  React.useEffect(() => subscribeComposerSendKey(() => setMode(loadComposerSendKey())), [])

  return (
    <>
      <p style={hintStyle}>
        任务输入框的发送方式：Ctrl+Enter 发送时，Enter 直接换行便于多行输入；Enter 发送时，Shift+Enter 换行。
        移动端固定为回车换行、不发送，统一由发送按钮提交。
      </p>
      <div style={fieldStyle}>
        <label style={labelStyle}>发送键</label>
        <Select
          size="sm"
          value={mode}
          options={COMPOSER_SEND_KEY_PRESETS.map((p) => ({ value: p.value, label: p.label }))}
          onChange={(value: string) => {
            if (value === 'enter' || value === 'ctrl-enter') {
              setMode(value)
              void saveComposerSendKey(value)
            }
          }}
        />
      </div>
    </>
  )
}

const hintStyle: React.CSSProperties = {
  margin: 0,
  fontSize: 'var(--text-xs)',
  color: 'var(--text-muted)',
  maxWidth: 640,
  lineHeight: 1.6,
}

const fieldStyle: React.CSSProperties = {
  display: 'flex',
  flexDirection: 'column',
  gap: 4,
  maxWidth: 420,
}

const labelStyle: React.CSSProperties = {
  fontSize: 'var(--text-xs)',
  color: 'var(--text-muted)',
}
