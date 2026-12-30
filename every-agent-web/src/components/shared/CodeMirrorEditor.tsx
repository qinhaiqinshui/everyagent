/**
 * CodeMirror 6 React 封装组件。
 *
 * 统一承担：语法高亮、行号、折行、代码折叠、查找替换（@codemirror/search）、
 * 括号匹配、自动补全、行定位（scrollIntoView）等能力。
 * 只读态与可编辑态共用同一组件，通过 `editable` 切换。
 *
 * 被引用方：UniversalFileEditor、MarkdownSplitEditor。
 */
import React from 'react'
import { EditorState, Compartment } from '@codemirror/state'
import { EditorView, lineNumbers, highlightActiveLineGutter, drawSelection, dropCursor, crosshairCursor, rectangularSelection, highlightSpecialChars, highlightActiveLine } from '@codemirror/view'
import { bracketMatching, indentOnInput, foldGutter, indentUnit } from '@codemirror/language'
import { history } from '@codemirror/commands'
import { closeBrackets, closeBracketsKeymap } from '@codemirror/autocomplete'
import { highlightSelectionMatches, searchKeymap, search, openSearchPanel } from '@codemirror/search'
import { defaultKeymap, historyKeymap } from '@codemirror/commands'
import { completionKeymap } from '@codemirror/autocomplete'
import { foldKeymap } from '@codemirror/language'
import { keymap } from '@codemirror/view'
import { cmTheme } from './codemirrorTheme'

// ── Android Chrome EditContext 兼容规避 ─────────────────────────────────────
// Android Chrome(≥126)上 CodeMirror 默认启用实验性 EditContext API 接管全部
// 输入(@codemirror/view 内部判定:`window.EditContext && browser.android &&
// EDIT_CONTEXT !== false && chrome_version >= 126`,构造 EditorView 时把
// EditContext 挂到 contentDOM,输入法交互不再走 contentEditable 原生路径)。
// 其移动端实现对中文输入法退格的处理有缺陷:词语上屏(commit)后立即按删除键,
// 输入法把退格解释为「撤销整个刚上屏的组合词」,Chrome 以一次覆盖整词范围的
// textupdate 事件传递给 EditContextManager,CM 忠实应用后表现为一次退格删掉
// 整个词语而不是一个字。任务页用户输入框(InlineComposer)是纯 contentEditable,
// 不走 EditContext,同一输入法下退格只删一字,可佐证差异来自输入接管路径而非
// 输入法本身;桌面浏览器不满足 android 条件,本就不启用 EditContext,不受影响。
// 此处置 EDIT_CONTEXT = false,让 Android Chrome 回退到成熟的传统 contentEditable
// 输入路径(beforeinput/deleteContentBackward + DOM diff 逐字删除);全局静态
// 属性只会改变 Android Chrome 的行为,其余平台不受影响。
// 待上游修复 EditContext 的中文退格行为后,可移除本规避。
;(EditorView as unknown as { EDIT_CONTEXT?: boolean }).EDIT_CONTEXT = false

export type CodeMirrorEditorProps = {
  /** 文档内容。 */
  value: string
  /** 内容变更回调（仅可编辑态触发）。 */
  onChange?: (value: string) => void
  /** 是否可编辑（false = 只读）。 */
  editable: boolean
  /** 语法高亮语言扩展；null 表示纯文本。 */
  language?: import('@codemirror/language').LanguageSupport | import('@codemirror/state').Extension | null
  /** 自动换行。 */
  wrapLines?: boolean
  /** 要定位到的目标行号（1-based）。 */
  lineNumber?: number
  /** 行定位请求时间戳；变化时触发滚动到 lineNumber。 */
  lineLocateRequestedAt?: number
  /** 行定位完成后回调。 */
  onLineLocateApplied?: () => void
  /** 外层容器样式。 */
  style?: React.CSSProperties
  /** 外层容器 className。 */
  className?: string
  /** 滚动元素 ref 回调；返回 CodeMirror 内部 .cm-scroller 元素，供 ScrollEdgeToggleFab 等外部组件使用。 */
  scrollRef?: React.MutableRefObject<HTMLElement | null>
  /** EditorView 实例 ref 回调；供外部组件读取文档行号 / 程序化滚动（如 markdown 滚动同步）。 */
  viewRef?: React.MutableRefObject<EditorView | null>
}

export default function CodeMirrorEditor({
  value,
  onChange,
  editable = true,
  language = null,
  wrapLines = true,
  lineNumber,
  lineLocateRequestedAt,
  onLineLocateApplied,
  style,
  className,
  scrollRef,
  viewRef,
}: CodeMirrorEditorProps) {
  const hostRef = React.useRef<HTMLDivElement | null>(null)
  const internalViewRef = React.useRef<EditorView | null>(null)
  // Compartments 允许动态 reconfigure 而不重建 editor。
  const compartmentsRef = React.useRef({
    language: new Compartment(),
    editable: new Compartment(),
    wrapping: new Compartment(),
  })

  // 防止 CM → onChange → setValue → CM 回环。
  const isInternalChange = React.useRef(false)

  // ── 初始化 EditorView ──
  React.useEffect(() => {
    if (!hostRef.current) return

    const { language: langComp, editable: editComp, wrapping: wrapComp } = compartmentsRef.current

    const updateListener = EditorView.updateListener.of((update) => {
      if (update.docChanged && onChange) {
        isInternalChange.current = true
        onChange(update.state.doc.toString())
      }
    })

    const state = EditorState.create({
      doc: value,
      extensions: [
        lineNumbers(),
        highlightActiveLineGutter(),
        highlightSpecialChars(),
        history(),
        foldGutter(),
        drawSelection(),
        dropCursor(),
        EditorState.allowMultipleSelections.of(true),
        indentOnInput(),
        indentUnit.of('  '),
        bracketMatching(),
        closeBrackets(),
        highlightActiveLine(),
        highlightSelectionMatches(),
        rectangularSelection(),
        crosshairCursor(),
        search({ top: true }),
        keymap.of([
          ...defaultKeymap,
          ...closeBracketsKeymap,
          ...historyKeymap,
          ...completionKeymap,
          ...foldKeymap,
          ...searchKeymap,
        ]),
        // Ctrl+F 打开搜索面板
        keymap.of([{
          key: 'Mod-f',
          run: (view) => { openSearchPanel(view); return true },
        }]),
        updateListener,
        langComp.of(language ?? []),
        editComp.of(EditorState.readOnly.of(!editable)),
        wrapComp.of(wrapLines ? EditorView.lineWrapping : []),
        ...cmTheme,
      ],
    })

    const view = new EditorView({ state, parent: hostRef.current })
    internalViewRef.current = view
    if (viewRef) {
      viewRef.current = view
    }
    // 暴露 .cm-scroller 给外部组件（如 ScrollEdgeToggleFab）。
    if (scrollRef) {
      scrollRef.current = view.scrollDOM
    }

    return () => {
      view.destroy()
      internalViewRef.current = null
      if (viewRef) {
        viewRef.current = null
      }
      if (scrollRef) {
        scrollRef.current = null
      }
    }
    // eslint-disable-next-line react-hooks/exhaustive-deps
  }, [])

  // ── 外部 value → CM 同步（仅当非内部变更时） ──
  React.useEffect(() => {
    if (isInternalChange.current) {
      isInternalChange.current = false
      return
    }
    const view = internalViewRef.current
    if (!view) return
    const current = view.state.doc.toString()
    if (current !== value) {
      view.dispatch({
        changes: { from: 0, to: current.length, insert: value || '' },
      })
    }
  }, [value])

  // ── language reconfigure ──
  React.useEffect(() => {
    const view = internalViewRef.current
    if (!view) return
    view.dispatch({
      effects: compartmentsRef.current.language.reconfigure(language ?? []),
    })
  }, [language])

  // ── editable reconfigure ──
  React.useEffect(() => {
    const view = internalViewRef.current
    if (!view) return
    view.dispatch({
      effects: compartmentsRef.current.editable.reconfigure(
        EditorState.readOnly.of(!editable),
      ),
    })
  }, [editable])

  // ── wrapLines reconfigure ──
  React.useEffect(() => {
    const view = internalViewRef.current
    if (!view) return
    view.dispatch({
      effects: compartmentsRef.current.wrapping.reconfigure(
        wrapLines ? EditorView.lineWrapping : [],
      ),
    })
  }, [wrapLines])

  // ── 行定位：lineLocateRequestedAt 变化时滚动到目标行 ──
  // 用双重 requestAnimationFrame 确保浏览器完成 layout 后再滚动：
  // 第一帧让 React 完成 DOM 提交，第二帧让浏览器完成 layout 计算；
  // 随后经宏任务延迟(退出 CM update 循环)dispatch scrollIntoView——不能在
  // requestMeasure 的 write 回调里 dispatch:write 处于 CM 的 Measuring/Updating
  // 阶段,此刻 dispatch 抛「update in progress」且被 CM logException 静默吞掉,
  // 滚动从未生效。scrollIntoView effect 由 CM 在随后的测量循环中以真实几何应用,
  // dispatch 时测量尚未完成也没关系。
  // 文档为空时不执行定位——首次打开文件时可能先以空内容挂载，文件读取完成
  // 后内容才就绪；此时不应消费 lineLocateRequestedAt（否则会清除定位请求，
  // 导致内容就绪后无法再次定位）。
  // 依赖 value：当内容从空变为有值时重新触发定位。
  React.useEffect(() => {
    if (lineLocateRequestedAt == null || lineNumber == null) return
    const view = internalViewRef.current
    if (!view) return
    // 文档为空时跳过——内容尚未就绪，scrollIntoView 无意义且会错误消费定位请求。
    if (view.state.doc.length === 0) return

    let raf1 = 0
    let raf2 = 0
    let timer = 0
    let applied = false

    raf1 = requestAnimationFrame(() => {
      raf2 = requestAnimationFrame(() => {
        const v = internalViewRef.current
        if (!v || !v.dom.isConnected) return
        const doc = v.state.doc
        const line = Math.min(Math.max(1, lineNumber), doc.lines)
        const lineStart = doc.line(line).from
        timer = window.setTimeout(() => {
          // 定时器执行时组件可能已卸载/视图已销毁(dom 断连),跳过。
          const current = internalViewRef.current
          if (!current || !current.dom.isConnected) return
          const currentDoc = current.state.doc
          const safeLine = Math.min(Math.max(1, lineNumber), currentDoc.lines)
          current.dispatch({
            effects: EditorView.scrollIntoView(currentDoc.line(safeLine).from, { y: 'center' }),
          })
          applied = true
          onLineLocateApplied?.()
        }, 0)
      })
    })

    return () => {
      cancelAnimationFrame(raf1)
      cancelAnimationFrame(raf2)
      window.clearTimeout(timer)
      void applied
    }
  }, [lineLocateRequestedAt, lineNumber, onLineLocateApplied, value])

  return (
    <div
      ref={hostRef}
      className={className}
      style={{
        flex: 1,
        minHeight: 0,
        minWidth: 0,
        overflow: 'hidden',
        ...style,
      }}
    />
  )
}
