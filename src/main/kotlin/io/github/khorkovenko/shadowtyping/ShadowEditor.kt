package io.github.khorkovenko.shadowtyping

import com.intellij.codeInsight.hint.HintManager
import com.intellij.openapi.Disposable
import com.intellij.openapi.command.WriteCommandAction
import com.intellij.openapi.command.undo.UndoUtil
import com.intellij.openapi.editor.Editor
import com.intellij.openapi.editor.EditorCustomElementRenderer
import com.intellij.openapi.editor.EditorFactory
import com.intellij.openapi.editor.Inlay
import com.intellij.openapi.editor.ScrollType
import com.intellij.openapi.editor.colors.EditorFontType
import com.intellij.openapi.editor.ex.EditorEx
import com.intellij.openapi.editor.highlighter.EditorHighlighterFactory
import com.intellij.openapi.editor.markup.TextAttributes
import com.intellij.openapi.fileEditor.FileDocumentManager
import com.intellij.openapi.fileEditor.FileEditor
import com.intellij.openapi.fileEditor.FileEditorLocation
import com.intellij.openapi.fileEditor.FileEditorPolicy
import com.intellij.openapi.fileEditor.FileEditorProvider
import com.intellij.openapi.fileEditor.FileEditorState
import com.intellij.openapi.project.DumbAware
import com.intellij.openapi.project.Project
import com.intellij.openapi.util.Disposer
import com.intellij.openapi.util.Key
import com.intellij.openapi.util.UserDataHolderBase
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.ui.Gray
import com.intellij.ui.JBColor
import java.awt.Font
import java.awt.Graphics
import java.awt.Rectangle
import java.beans.PropertyChangeListener
import javax.swing.JComponent

/** While Shadow Typing is on, project files open in a "Shadow" tab first; the usual "Text" tab is beside it. */
class ShadowEditorProvider : FileEditorProvider, DumbAware {
    override fun accept(project: Project, file: VirtualFile): Boolean {
        val shadow = ShadowProject.getInstance(project)
        return shadow.enabled && shadow.eligible(file)
    }

    override fun acceptRequiresReadAction(): Boolean = false

    override fun createEditor(project: Project, file: VirtualFile): FileEditor = ShadowFileEditor(project, file)

    override fun getEditorTypeId(): String = "shadow-typing"

    override fun getPolicy(): FileEditorPolicy = FileEditorPolicy.PLACE_BEFORE_DEFAULT_EDITOR
}

/** The "Shadow" tab of a project file: an editor on its shadow copy, with the rest of the original drawn faintly. */
class ShadowFileEditor(project: Project, private val original: VirtualFile) : UserDataHolderBase(), FileEditor {

    private val shadow = ShadowProject.getInstance(project)
    private val target = shadow.targetText(original)
    private val copy: VirtualFile = shadow.shadowFile(original, target)
        ?: error("No shadow copy can be made for ${original.path}")
    private val editor: EditorEx
    private val session: ShadowSession

    init {
        val document = FileDocumentManager.getInstance().getDocument(copy) ?: error("Cannot read ${copy.path}")
        editor = EditorFactory.getInstance().createEditor(document, project) as EditorEx
        // The typed part is coloured like the original; no completion, intentions or inspections run here
        editor.highlighter = EditorHighlighterFactory.getInstance().createEditorHighlighter(project, original)
        editor.settings.apply {
            isLineNumbersShown = true
            isFoldingOutlineShown = false
            isLineMarkerAreaShown = false
            isAutoCodeFoldingEnabled = false
            isCaretRowShown = true
            additionalLinesCount = 3
        }
        UndoUtil.disableUndoFor(document)
        // Only this plugin writes into the copy: paste, cut, delete and completion can't change it
        document.setReadOnly(true)
        session = ShadowSession(project, shadow, original, target, editor)
        editor.putUserData(ShadowSession.KEY, session)
        Disposer.register(this, session)
        session.start()
    }

    override fun getComponent(): JComponent = editor.component
    override fun getPreferredFocusedComponent(): JComponent = editor.contentComponent
    override fun getName(): String = "Shadow"
    override fun setState(state: FileEditorState) {}
    override fun isModified(): Boolean = false
    override fun isValid(): Boolean = original.isValid && copy.isValid
    override fun addPropertyChangeListener(listener: PropertyChangeListener) {}
    override fun removePropertyChangeListener(listener: PropertyChangeListener) {}
    override fun getCurrentLocation(): FileEditorLocation? = null
    override fun getFile(): VirtualFile = original

    override fun dispose() {
        FileDocumentManager.getInstance().saveDocument(editor.document)
        EditorFactory.getInstance().releaseEditor(editor)
    }
}

/**
 * The typing rules of one shadow editor. The copy is always the beginning of the original: a key is accepted only when
 * it is the next character of the original, anything else does nothing.
 */
class ShadowSession(
    private val project: Project,
    private val shadow: ShadowProject,
    private val original: VirtualFile,
    private val target: String,
    private val editor: EditorEx,
) : Disposable {

    private val ghosts = ArrayList<Inlay<*>>()
    private val document get() = editor.document
    private val typed: Int get() = document.textLength
    private val settings get() = ShadowSettings.getInstance()

    val done: Boolean get() = typed >= target.length

    fun start() {
        if (typed == 0 && settings.state.prefillImports) append(header(target))
        if (settings.state.autoIndent) skipIndent()
        changed(save = false)
    }

    private fun expected(): Char? = if (typed < target.length) target[typed] else null

    /** A typed character: added when it is the next one of the original, otherwise ignored. */
    fun type(c: Char) {
        if (expected() != c) return
        append(c.toString())
        changed(save = false)
    }

    /** Enter: accepted when the original has a line break here; the next line's indentation follows. */
    fun enter() {
        if (expected() != '\n') return
        append("\n")
        if (settings.state.autoIndent) skipIndent()
        changed(save = true)
    }

    /** Tab: types the spaces or tabs the original has here. */
    fun tab() {
        var end = typed
        while (end < target.length && (target[end] == ' ' || target[end] == '\t')) end++
        if (end == typed) return
        append(target.substring(typed, end))
        changed(save = false)
    }

    /** Backspace: takes back the last character, or a whole indentation that was typed for you. */
    fun backspace() {
        if (typed == 0) return
        val text = document.charsSequence
        var from = typed - 1
        if (settings.state.autoIndent) {
            val lineStart = text.lastIndexOf('\n', typed - 1) + 1
            val indentOnly = (lineStart until typed).all { text[it] == ' ' || text[it] == '\t' }
            // Remove the indentation together with the line break before it
            if (indentOnly && lineStart > 0) from = lineStart - 1
        }
        write { document.deleteString(from, typed) }
        changed(save = false)
    }

    private fun skipIndent() {
        var end = typed
        while (end < target.length && (target[end] == ' ' || target[end] == '\t')) end++
        if (end > typed) append(target.substring(typed, end))
    }

    private fun append(text: String) {
        if (text.isEmpty()) return
        write { document.insertString(document.textLength, text) }
    }

    private fun write(change: () -> Unit) {
        WriteCommandAction.runWriteCommandAction(project, "Shadow Typing", null, {
            document.setReadOnly(false)
            try {
                change()
            } finally {
                document.setReadOnly(true)
            }
        })
    }

    private fun changed(save: Boolean) {
        editor.caretModel.moveToOffset(typed)
        editor.scrollingModel.scrollToCaret(ScrollType.MAKE_VISIBLE)
        drawGhosts()
        val finished = done
        shadow.update(original, shadow.status(typed, target, finished))
        if (save || finished) FileDocumentManager.getInstance().saveDocument(document)
        if (finished && target.isNotEmpty()) {
            HintManager.getInstance().showInformationHint(editor, "Done: ${original.name} is fully retyped")
        }
    }

    // ---- the faint rest of the original ---------------------------------------------------------------------------

    private fun drawGhosts() {
        ghosts.forEach(Disposer::dispose)
        ghosts.clear()
        if (done) return
        val rest = target.substring(typed)
        val lineBreak = rest.indexOf('\n')
        val firstLine = if (lineBreak < 0) rest else rest.substring(0, lineBreak)
        val tabSize = editor.settings.getTabSize(project)
        val inlays = editor.inlayModel
        if (firstLine.isNotEmpty()) {
            inlays.addInlineElement(typed, true, InlineGhost(editor, expandTabs(firstLine, tabSize)))?.let(ghosts::add)
        }
        if (lineBreak >= 0) {
            val lines = rest.substring(lineBreak + 1).split('\n').map { expandTabs(it, tabSize) }
            inlays.addBlockElement(typed, true, false, 0, BlockGhost(editor, lines))?.let(ghosts::add)
        }
    }

    override fun dispose() {
        ghosts.forEach(Disposer::dispose)
        ghosts.clear()
    }

    companion object {
        val KEY = Key.create<ShadowSession>("ShadowTyping.session")

        fun of(editor: Editor): ShadowSession? = editor.getUserData(KEY)

        private fun expandTabs(line: String, tabSize: Int): String =
            if ('\t' !in line) line else buildString {
                for (c in line) if (c == '\t') repeat(tabSize - length % tabSize.coerceAtLeast(1)) { append(' ') } else append(c)
            }

        private val IMPORT_PREFIXES = listOf("package ", "import ", "@file:", "#include", "#import", "using ", "from ", "require ", "use ")
        private val COMMENT_PREFIXES = listOf("//", "/*", "*", "#", "<?php", "'use strict'", "\"use strict\"")

        /**
         * The part typed for you when a copy is started: everything up to the last package or import line at the top of
         * the file (comments and blank lines between them included), and the blank lines after it.
         */
        fun header(text: String): String {
            var end = 0
            var pos = 0
            while (pos < text.length) {
                val lineEnd = text.indexOf('\n', pos).let { if (it < 0) text.length else it + 1 }
                val line = text.substring(pos, lineEnd).trim()
                when {
                    IMPORT_PREFIXES.any { line.startsWith(it) } -> end = lineEnd
                    line.isEmpty() || COMMENT_PREFIXES.any { line.startsWith(it) } -> {}
                    else -> break
                }
                pos = lineEnd
            }
            if (end == 0) return ""
            while (end < text.length && text[end] == '\n') end++
            return text.substring(0, end)
        }
    }
}

private val GHOST_COLOR = JBColor(Gray._160, Gray._100)

private fun ghostFont(editor: Editor): Font = editor.colorsScheme.getFont(EditorFontType.ITALIC)

/** Baseline of a line of [editor] text drawn in [top]..[top] + line height. */
private fun baseline(editor: Editor, g: Graphics, top: Int): Int {
    val metrics = g.getFontMetrics(ghostFont(editor))
    return top + (editor.lineHeight - metrics.height) / 2 + metrics.ascent
}

/** The rest of the current line, after the caret. */
private class InlineGhost(private val editor: Editor, private val text: String) : EditorCustomElementRenderer {
    override fun calcWidthInPixels(inlay: Inlay<*>): Int =
        editor.contentComponent.getFontMetrics(ghostFont(editor)).stringWidth(text).coerceAtLeast(1)

    override fun paint(inlay: Inlay<*>, g: Graphics, targetRegion: Rectangle, textAttributes: TextAttributes) {
        g.font = ghostFont(editor)
        g.color = GHOST_COLOR
        g.drawString(text, targetRegion.x, baseline(editor, g, targetRegion.y))
    }
}

/** All the lines after the current one; only the visible ones are drawn. */
private class BlockGhost(private val editor: Editor, private val lines: List<String>) : EditorCustomElementRenderer {
    private val width: Int by lazy {
        val metrics = editor.contentComponent.getFontMetrics(ghostFont(editor))
        (lines.maxOfOrNull { it.length } ?: 0) * metrics.charWidth('m') + 1
    }

    override fun calcWidthInPixels(inlay: Inlay<*>): Int = width

    override fun calcHeightInPixels(inlay: Inlay<*>): Int = lines.size * editor.lineHeight

    override fun paint(inlay: Inlay<*>, g: Graphics, targetRegion: Rectangle, textAttributes: TextAttributes) {
        val lineHeight = editor.lineHeight
        val clip = g.clipBounds ?: targetRegion
        val first = ((clip.y - targetRegion.y) / lineHeight).coerceAtLeast(0)
        val last = ((clip.y + clip.height - targetRegion.y) / lineHeight).coerceAtMost(lines.size - 1)
        g.font = ghostFont(editor)
        g.color = GHOST_COLOR
        for (i in first..last) {
            if (lines[i].isNotEmpty()) g.drawString(lines[i], targetRegion.x, baseline(editor, g, targetRegion.y + i * lineHeight))
        }
    }
}
