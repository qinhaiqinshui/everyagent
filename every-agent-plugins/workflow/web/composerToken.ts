/**
 * workflow 插件 web 侧「工作流引用」胶囊 token 本地工厂（自宿主
 * src/composerToken/{composerOpaqueToken,workflowReferenceToken}.ts 同构精简——
 * 插件不得 `@/` 引宿主源码，clipboard.ts / Menu.tsx 同款自持范式）。
 *
 * 侧边栏实例行 / 管理页定义行的「复制引用」用它产出 opaque 原串复制到剪贴板；
 * 粘贴进聊天输入框时由宿主 InlineComposer 的粘贴分支按 `[[[[…]]]]` 边界解析还原
 * 为胶囊，提交后 worker 侧 WorkflowReferenceSlashResolver 渲染
 * 「[引用工作流] 名 (definitionId)」。
 *
 * 编码与字段序必须与宿主 buildWorkflowReferenceToken（经 buildOpaqueTokenText）
 * 逐字一致：kind=workflow.reference、label=工作流「名」、summary=definitionId、
 * payload={definitionId, definitionName}（base64url 去 = 填充）。本插件只产不析
 * （无嵌套诉求），不实现深度感知切分。
 */

/** opaque token 边界前缀：`[[[[`（4 个 `[`）。 */
const OPAQUE_PREFIX = '[[[['
/** opaque token 边界后缀：`]]]]`（4 个 `]`）。 */
const OPAQUE_SUFFIX = ']]]]'
/** 静态标记→kind：`agent-token::::`（4 个 `:`）。 */
const KIND_MARKER = 'agent-token::::'
/** 顶层字段间分隔符：`||||`（4 个 `|`）。 */
const FIELD_SEP = '||||'
/** 字段内键=值分隔符：`====`（4 个 `=`）。 */
const KEY_SEP = '===='

/** 工作流引用 token 的固定 kind（与宿主 workflowReferenceToken.ts 逐字一致）。 */
export const WORKFLOW_REFERENCE_TOKEN_KIND = 'workflow.reference'

/** base64url 编码（去 `=` 填充）。 */
function toBase64Url(value: string): string {
  const encoded = btoa(unescape(encodeURIComponent(value)))
  return encoded.replace(/\+/g, '-').replace(/\//g, '_').replace(/=+$/g, '')
}

/**
 * 生成单个 opaque token 文本（自宿主 buildOpaqueTokenText 同构：label/summary 在
 * 顶层明文段、payload 在末段 base64url）。
 */
export function buildOpaqueTokenText(
  kind: string,
  opts: { label: string; summary?: string; payload: Record<string, unknown> },
): string {
  const normalizedKind = kind.trim()
  const label = (opts.label ?? '').trim()
  if (!normalizedKind) {
    throw new Error('构造 opaque token 失败：kind 为空')
  }
  if (!label) {
    throw new Error('构造 opaque token 失败：label 为空')
  }
  const payloadText = toBase64Url(JSON.stringify(opts.payload ?? {}))
  let body = KIND_MARKER + normalizedKind + FIELD_SEP + 'label' + KEY_SEP + label
  if (opts.summary) {
    body += FIELD_SEP + 'summary' + KEY_SEP + opts.summary
  }
  body += FIELD_SEP + 'payload' + KEY_SEP + payloadText
  return OPAQUE_PREFIX + body + OPAQUE_SUFFIX
}

/**
 * 构造「工作流『名』」引用胶囊的 opaque 原串（definitionId 必带；definitionName
 * 空时 label 退用 id，payload 原样携带空串——worker 侧经 WorkflowStore 反查补全）。
 */
export function buildWorkflowReferenceTokenText(
  definitionId: string,
  definitionName: string,
): string {
  const name = definitionName && definitionName.trim() !== '' ? definitionName : definitionId
  return buildOpaqueTokenText(WORKFLOW_REFERENCE_TOKEN_KIND, {
    label: `工作流「${name}」`,
    summary: definitionId,
    payload: { definitionId, definitionName },
  })
}
