import React from 'react'
import { outputBlockRegistry } from '@/plugin/outputBlockRegistry'
import MarkdownDisplay from '@/components/shared/MarkdownDisplay'
import { useTaskWorkspaceRoot } from './TaskWorkspaceContext'

/**
 * 富文本消息内容属性。
 */
export interface RichMessageContentProps {
  /** 原始消息文本。 */
  content: string
  /** 当前 Task ID（透传给输出块处理器，用于执行类按钮）。 */
  taskId?: string
  /** 当前消息 ID。 */
  messageId?: string
  /** 所属消息是否仍在流式输出（eventFolder payload.streaming；缺省视为已定稿）。 */
  messageStreaming?: boolean
}

interface ContentSegment {
  type: 'text' | 'tag'
  tag?: string
  value: string
  /** 未闭合段且消息仍在流式（AI 正在生成内容）。 */
  streaming?: boolean
  /** 未闭合段且消息已定稿（闭标签永远缺席，内容被截断）。 */
  truncated?: boolean
}

function renderPlainText(value: string, workspaceRoot?: string): React.ReactNode {
  return <MarkdownDisplay content={value} workspaceRoot={workspaceRoot} />
}

/**
 * 把消息内容按 `<tag>…</tag>` 切割成文本段与标签段。
 * 仅识别成对出现的标签；不成对的标签若已注册输出块则按未闭合段处理
 * （流式中 → streaming / 已定稿 → truncated），否则视作普通文本。
 */
function splitByOutputTags(content: string, messageStreaming?: boolean): ContentSegment[] {
  const segments: ContentSegment[] = []
  const tagRegex = /<([a-zA-Z][\w-]*)>/g
  let lastIndex = 0
  let match: RegExpExecArray | null
  while ((match = tagRegex.exec(content)) !== null) {
    const openIndex = match.index
    const tag = match[1].toLowerCase()
    const closeTag = `</${tag}>`
    const closeIndex = content.indexOf(closeTag, openIndex + match[0].length)
    if (closeIndex === -1) {
      // 未闭合：若该标签已注册输出块，按流式段处理（渲染部分已到达内容）。
      // 消息仍在流式 → streaming（生成中）；已定稿 → truncated（内容被截断）。
      if (outputBlockRegistry.get(tag)) {
        if (openIndex > lastIndex) {
          const text = content.slice(lastIndex, openIndex)
          if (text.trim()) {
            segments.push({ type: 'text', value: text })
          }
        }
        const inner = content.slice(openIndex + match[0].length)
        if (messageStreaming) {
          segments.push({ type: 'tag', tag, value: inner, streaming: true })
        } else {
          segments.push({ type: 'tag', tag, value: inner, truncated: true })
        }
        lastIndex = content.length
      }
      break
    }
    if (openIndex > lastIndex) {
      const text = content.slice(lastIndex, openIndex)
      if (text.trim()) {
        segments.push({ type: 'text', value: text })
      }
    }
    const inner = content.slice(openIndex + match[0].length, closeIndex)
    segments.push({ type: 'tag', tag, value: inner })
    lastIndex = closeIndex + closeTag.length
    tagRegex.lastIndex = lastIndex
  }
  if (lastIndex < content.length) {
    const text = content.slice(lastIndex)
    if (text.trim()) {
      segments.push({ type: 'text', value: text })
    }
  }
  return segments
}

/**
 * 富文本消息内容渲染。
 * 解析 assistant / system 消息里的结构化输出标签（如 `<plan>…</plan>`），
 * 命中已注册的输出块处理器则交给插件渲染，未命中则降级为通用代码块。
 * 纯文本消息原样渲染（保留换行）。
 * memo:props 全为标量——内容未变(引用纪律下的历史行/折叠轮 final)时跳过
 * splitByOutputTags 正则切分与整段子树重建(多轮任务高频帧的主要散热点之一)。
 */
const RichMessageContent = React.memo(function RichMessageContent({ content, taskId, messageId, messageStreaming }: RichMessageContentProps): React.ReactNode {
  // 消息内相对路径链接点击打开文件标签页,需要任务挂靠的工作区根(深层组件直达,免多层透传)。
  const workspaceRoot = useTaskWorkspaceRoot()
  if (!content?.trim()) {
    return null
  }
  const segments = splitByOutputTags(content, messageStreaming)
  if (segments.length === 1 && segments[0].type === 'text') {
    return renderPlainText(content, workspaceRoot)
  }
  return (
    <div className="nagent-rich-content">
      {segments.map((segment, index) => {
        if (segment.type === 'text') {
          return <React.Fragment key={index}>{renderPlainText(segment.value, workspaceRoot)}</React.Fragment>
        }
        const handler = segment.tag ? outputBlockRegistry.get(segment.tag) : undefined
        const node = handler
          ? handler(segment.value, {
              taskId,
              messageId,
              streaming: segment.streaming,
              truncated: segment.truncated,
            })
          : null
        if (node) {
          return <React.Fragment key={index}>{node}</React.Fragment>
        }
        return <React.Fragment key={index}>{renderPlainText(`<${segment.tag}>${segment.value}</${segment.tag}>`)}</React.Fragment>
      })}
    </div>
  )
})

export default RichMessageContent

