/**
 * 「工作流引用」token 构造与插件侧「复制引用」实现的一致性回归。
 *
 * 背景：插件不得 `@/` 引宿主源码，workflow 插件自持一份同构工厂
 * （every-agent-plugins/workflow/web/composerToken.ts），供侧栏实例行/管理页定义行
 * 的「复制引用」产出 workflow.reference opaque 原串。两份实现必须**字节级同输出**
 * ——否则复制出的串粘贴进输入框后，宿主渲染/worker 侧解析的字段会漂移。
 * 本测试跨模块比对（经 @plugins 别名引插件源码），同时用宿主 parseOpaqueTokenText
 * 验证产物可被宿主解析还原为胶囊。
 */
import { describe, expect, it } from 'vitest'
import { buildWorkflowReferenceToken, WORKFLOW_REFERENCE_TOKEN_KIND } from './workflowReferenceToken'
import { parseOpaqueTokenText } from './composerOpaqueToken'
import {
  buildWorkflowReferenceTokenText,
  WORKFLOW_REFERENCE_TOKEN_KIND as PLUGIN_WORKFLOW_REFERENCE_TOKEN_KIND,
} from '@plugins/workflow/web/composerToken'

describe('workflow.reference token 构造', () => {
  it('kind 固定为 workflow.reference（宿主与插件两份实现一致）', () => {
    expect(WORKFLOW_REFERENCE_TOKEN_KIND).toBe('workflow.reference')
    expect(PLUGIN_WORKFLOW_REFERENCE_TOKEN_KIND).toBe(WORKFLOW_REFERENCE_TOKEN_KIND)
  })

  it('宿主与插件两份工厂产出字节级一致（复制出的原串粘贴后可被宿主解析）', () => {
    const cases: Array<[string, string]> = [
      ['wf_demo', '数据迁移'],
      ['wf_empty_name', ''],
      ['wf_blank_name', '   '],
    ]
    for (const [definitionId, definitionName] of cases) {
      const hostText = buildWorkflowReferenceToken(definitionId, definitionName).opaqueText
      const pluginText = buildWorkflowReferenceTokenText(definitionId, definitionName)
      expect(pluginText).toBe(hostText)

      const parsed = parseOpaqueTokenText(pluginText)
      expect(parsed).not.toBeNull()
      expect(parsed!.kind).toBe('workflow.reference')
      expect(parsed!.summary).toBe(definitionId)
      expect(parsed!.payload).toEqual({ definitionId, definitionName })
    }
  })
})
