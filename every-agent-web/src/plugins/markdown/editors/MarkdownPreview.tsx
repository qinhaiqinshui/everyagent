import React from 'react'
import Markdown from "react-markdown"
import remarkGfm from 'remark-gfm'
import { buildMarkdownComponents, MarkdownSourceContext, MarkdownLinkContext } from '@/components/shared/markdown/sharedMarkdownRenderer'
import { remarkFourTildeStrikethrough } from '@/components/shared/markdown/remarkFourTildeStrikethrough'
import { useMarkdownLinkNav } from '@/components/shared/markdown/useMarkdownLinkNav'
import { useAppUi } from '@/components/app/AppUiContext'
import { parseMarkdownHeadings, resolveMarkdownHeadingAnchor, type MarkdownHeading } from './markdownOutline'
import MarkdownImage from './MarkdownImage'
import { rawHtmlRehypePlugins } from './rawHtmlPipeline'
import { replaceMarkdownRange, type MarkdownTableCellEditRequest } from '@/components/shared/markdown/markdownTableEdit'

export type MarkdownPreviewHandle = {
  /** 大纲选中标题时调用；返回该 id 是否存在于当前文档（用于决定是否滚动）。不再有折叠展开逻辑。 */
  revealHeading: (headingId: string) => boolean
}

type MarkdownPreviewProps = {
  content: string
  /** 内容回写通道(表格单元格编辑等预览内编辑);缺省时预览完全只读。 */
  onContentChange?: (next: string) => void
  wrapLines?: boolean
  /** 所属工作区根(用于解析内嵌相对路径图片/文件链接);缺省时内嵌图片仅外部 URL 可渲染。 */
  workspaceRoot?: string
  /** md 文件所在目录(工作区相对路径,空串 = 工作区根);内嵌图片/文件链接相对路径解析基准。 */
  baseDir?: string
}

/**
 * Markdown 文件预览。
 *
 * 基于 react-markdown + remark-gfm 渲染，不再维护标题折叠/分层缩进的 section 树。
 * 大纲跳转通过 react-markdown 传入的 hast 节点 position 行号 → parseMarkdownHeadings 预计算的 id 映射，
 * 与 MarkdownOutlinePanel 列出的标题一一对应。
 *
 * 链接导航(useMarkdownLinkNav，与聊天 MarkdownDisplay 共用)：
 * - `#锚点` → 本文件内滚动到对应标题(锚点 slug 与标题 slug 按同一规则匹配)；
 * - 相对路径(如 `../web/ui-extensions.md`) → 以 md 所在目录解析为工作区路径，
 *   存在性校验后经 openGlobalFileTab 打开文件标签页；
 * - 外部链接(http(s)/mailto/tel) → web 新开浏览器标签页，desktop 交系统默认浏览器。
 *
 * components 稳定性契约(与聊天 MarkdownDisplay 同规):组件映射不依赖内容——标题
 * 映射/源文本/单元格编辑回调/链接导航经 ref 与 context 注入。内容变化时 react-markdown
 * 树原位协调不重挂;一旦映射随内容重建,整棵树卸载重挂会导致滚动位置丢失、内嵌
 * 图片重载(表格单元格保存后「闪一下并回顶」即此根因,见 MarkdownPreview.test.tsx)。
 */
const MarkdownPreview = React.forwardRef<MarkdownPreviewHandle, MarkdownPreviewProps>(function MarkdownPreview(
  { content, onContentChange, wrapLines = true, workspaceRoot, baseDir },
  ref,
) {
  const { showToast } = useAppUi()
  const rootRef = React.useRef<HTMLDivElement | null>(null)

  const normalized = React.useMemo(() => content.replace(/\r\n?/g, '\n'), [content])

  // 预计算标题(行号→id 映射 + 锚点解析)，供 react-markdown heading 组件按 position 行号回填 id。
  const headings = React.useMemo<MarkdownHeading[]>(() => parseMarkdownHeadings(normalized), [normalized])
  const headingIds = React.useMemo(() => {
    const map = new Map<number, string>()
    headings.forEach((heading: MarkdownHeading) => {
      map.set(heading.line, heading.id)
    })
    return map
  }, [headings])

  const headingIdSet = React.useMemo(() => new Set(headingIds.values()), [headingIds])

  // 最新标题映射经 ref 读取:resolveHeadingId 引用恒定,不进 components 依赖
  // (components 稳定性契约见下方 components memo 注释)。
  const headingIdsRef = React.useRef(headingIds)
  headingIdsRef.current = headingIds

  /** 页内锚点跳转：解析锚点 → 滚动到对应标题(与大纲选中同表现)。 */
  const revealAnchor = React.useCallback((anchor: string) => {
    const headingId = resolveMarkdownHeadingAnchor(headings, anchor)
    if (!headingId) {
      showToast(`未找到锚点对应的标题：#${anchor}`, 'error')
      return
    }
    requestAnimationFrame(() => {
      const headingElement = Array.from(
        rootRef.current?.querySelectorAll<HTMLElement>('[data-markdown-heading-id]') ?? [],
      ).find((element) => element.dataset.markdownHeadingId === headingId)
      headingElement?.scrollIntoView({
        behavior: 'smooth',
        block: 'start',
      })
    })
  }, [headings, showToast])

  /**
   * markdown 链接统一分发(全部接管，避免浏览器把工作区路径当 URL 新开标签页)：
   * `#锚点` → 本文件跳转；外部链接 → 统一外链入口；其余按工作区文件链接处理(见 useMarkdownLinkNav)。
   */
  const handleLinkClick = useMarkdownLinkNav({ workspaceRoot, baseDir, onAnchor: revealAnchor })

  // 最新源文本经 ref 读取:提交回调引用恒定(仅随 onContentChange 变);
  // replaceMarkdownRange 自带源一致性校验,并发修改安全。
  const normalizedRef = React.useRef(normalized)
  normalizedRef.current = normalized

  /** 表格单元格编辑提交:按 offset 区间替换源文本;源已被并发修改时放弃本次提交。 */
  const handleTableCellEdit = React.useCallback((request: MarkdownTableCellEditRequest) => {
    const source = normalizedRef.current
    const next = replaceMarkdownRange(source, request)
    if (next != null && next !== source) onContentChange?.(next)
  }, [onContentChange])

  // 源文本/单元格编辑回调/链接导航均经 context 注入(与聊天 MarkdownDisplay 同模式),
  // components 映射因此与内容解耦。此前三者都进了 components 的 useMemo 依赖,内容
  // 一变(如单元格保存)整个映射重建,react-markdown 树的元素类型全部更换 → 整棵
  // markdown 树卸载重挂:内嵌图片回到加载态、内容高度塌陷,滚动容器 scrollTop 被
  // 浏览器钳回顶部——表格单元格保存后「页面闪一下并回到顶部」的根因。
  const sourceContextValue = React.useMemo(
    () => (onContentChange ? { sourceText: normalized, onTableCellEdit: handleTableCellEdit } : {}),
    [onContentChange, normalized, handleTableCellEdit],
  )
  const linkContextValue = React.useMemo(() => ({ onLinkClick: handleLinkClick }), [handleLinkClick])

  // components 仅依赖稳定项(wrapLines/工作区上下文):内容变化时 react-markdown
  // 树原位协调,DOM 复用,滚动位置与图片加载状态均保持。
  const components = React.useMemo(
    () => buildMarkdownComponents({
      variant: 'preview',
      wrapLines,
      resolveHeadingId: (line) => headingIdsRef.current.get(line),
      renderImage: workspaceRoot
        ? (src, alt) => <MarkdownImage src={src} alt={alt} workspaceRoot={workspaceRoot} baseDir={baseDir} />
        : undefined,
    }),
    [wrapLines, baseDir, workspaceRoot],
  )

  React.useImperativeHandle(ref, () => ({
    revealHeading: (headingId: string) => headingIdSet.has(headingId),
  }), [headingIdSet])

  return (
    <div ref={rootRef} className="md-root" style={rootStyle}>
      <MarkdownSourceContext.Provider value={sourceContextValue}>
        <MarkdownLinkContext.Provider value={linkContextValue}>
          <Markdown
            remarkPlugins={[remarkGfm, remarkFourTildeStrikethrough]}
            rehypePlugins={rawHtmlRehypePlugins}
            components={components}
          >
            {normalized}
          </Markdown>
        </MarkdownLinkContext.Provider>
      </MarkdownSourceContext.Provider>
    </div>
  )
})

export default MarkdownPreview

const rootStyle: React.CSSProperties = {
  width: '100%',
  minWidth: 0,
  background: 'var(--reading-bg)',
  color: 'var(--reading-fg)',
  fontFamily: 'var(--reading-font-family)',
  fontSize: 'var(--editor-font-size)',
}
