/**
 * 任务输入框发送键设置（对标聊天应用常见的「回车发送 / 快捷键发送」二选一）。
 *
 * - `enter`：Enter 直接发送，Shift+Enter 换行，Ctrl/Cmd+Enter 也发送（容错）。
 * - `ctrl-enter`（默认）：Ctrl/Cmd+Enter 发送，Enter 插入换行。
 *
 * 持久化口径与编辑器字体一致：worker 侧 `preferences.json` 为事实源（pref key
 * `composer.sendKey`），localStorage 作首帧缓存；worker 连接就绪后经
 * `syncAppearanceFromWorker`（pref.get）校正，保存时 pref.set 写回并广播 config.changed。
 */
import { hubSession } from '@/hub/session'

const PREF_KEY = 'composer.sendKey'
const LS_KEY = 'ea.web.composerSendKey'

export type ComposerSendKeyMode = 'enter' | 'ctrl-enter'

export const DEFAULT_COMPOSER_SEND_KEY: ComposerSendKeyMode = 'ctrl-enter'

/** 设置页「任务输入」段下拉选项。 */
export const COMPOSER_SEND_KEY_PRESETS: ReadonlyArray<{ label: string; value: ComposerSendKeyMode }> = [
  { label: 'Ctrl+Enter 发送（Enter 换行）', value: 'ctrl-enter' },
  { label: 'Enter 发送（Shift+Enter 换行）', value: 'enter' },
]

const listeners = new Set<() => void>()

export function subscribeComposerSendKey(listener: () => void): () => void {
  listeners.add(listener)
  return () => {
    listeners.delete(listener)
  }
}

function notify(): void {
  for (const listener of [...listeners]) listener()
}

function normalizeMode(value: unknown): ComposerSendKeyMode | null {
  return value === 'enter' || value === 'ctrl-enter' ? value : null
}

/** 首帧用：localStorage 缓存（可能过时，连接 worker 后校正）。 */
export function loadComposerSendKey(): ComposerSendKeyMode {
  return normalizeMode(localStorage.getItem(LS_KEY)) ?? DEFAULT_COMPOSER_SEND_KEY
}

function writeCache(mode: ComposerSendKeyMode): void {
  try {
    localStorage.setItem(LS_KEY, mode)
  } catch {
    // 忽略
  }
  notify()
}

function firstConnectedWorkerId(): string {
  for (const [workerId, client] of hubSession.workerClients) {
    if (client.state === 'open') return workerId
  }
  return ''
}

/** 保存发送键设置：写 worker(事实源) + 更新缓存 + 通知。 */
export async function saveComposerSendKey(mode: ComposerSendKeyMode): Promise<void> {
  writeCache(mode)
  const workerId = firstConnectedWorkerId()
  if (workerId) {
    hubSession.rpcTo(workerId, 'pref.set', { key: PREF_KEY, value: mode }).catch(() => {
      // worker 断开/不支持：本地已生效，下次连接时同步
    })
  }
}

/** 从 worker 偏好校正发送键设置；返回是否发生了变化。 */
export function syncComposerSendKeyFromWorker(prefs: Record<string, unknown>): boolean {
  const mode = normalizeMode(prefs[PREF_KEY])
  if (mode === null) return false
  if (mode === loadComposerSendKey()) return false
  writeCache(mode)
  return true
}
