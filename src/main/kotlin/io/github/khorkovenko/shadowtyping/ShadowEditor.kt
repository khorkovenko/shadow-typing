package io.github.khorkovenko.shadowtyping

import com.intellij.codeInsight.inline.completion.InlineCompletion
import com.intellij.codeInsight.lookup.LookupManager
import com.intellij.codeInsight.lookup.LookupManagerListener
import com.intellij.lang.LanguageParserDefinitions
import com.intellij.openapi.Disposable
import com.intellij.openapi.editor.ex.EditorEx
import com.intellij.openapi.editor.highlighter.EditorHighlighter
import com.intellij.openapi.editor.highlighter.EditorHighlighterFactory
import com.intellij.openapi.util.TextRange
import com.intellij.psi.tree.IElementType
import java.awt.Color
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.application.ModalityState
import com.intellij.openapi.command.CommandEvent
import com.intellij.openapi.command.CommandListener
import com.intellij.openapi.command.WriteCommandAction
import com.intellij.openapi.command.undo.UndoManager
import com.intellij.openapi.editor.Editor
import com.intellij.openapi.editor.Inlay
import com.intellij.openapi.editor.InlayModel
import com.intellij.openapi.diagnostic.Logger
import com.intellij.openapi.editor.colors.ColorKey
import com.intellij.openapi.editor.colors.EditorColorsListener
import com.intellij.ui.components.JBLabel
import com.intellij.ui.components.JBScrollPane
import com.intellij.util.ui.JBUI
import com.intellij.util.ui.UIUtil
import java.awt.BorderLayout
import javax.swing.JPanel
import javax.swing.Timer
import com.intellij.openapi.editor.colors.EditorColorsManager
import com.intellij.openapi.editor.colors.EditorFontType
import com.intellij.openapi.editor.event.DocumentEvent
import com.intellij.openapi.editor.ScrollType
import com.intellij.openapi.editor.event.EditorFactoryEvent
import com.intellij.openapi.editor.event.EditorFactoryListener
import com.intellij.openapi.editor.event.DocumentListener
import com.intellij.openapi.editor.markup.CustomHighlighterRenderer
import com.intellij.openapi.editor.markup.HighlighterLayer
import com.intellij.openapi.editor.markup.HighlighterTargetArea
import com.intellij.openapi.editor.markup.RangeHighlighter
import com.intellij.openapi.editor.markup.TextAttributes
import com.intellij.openapi.fileEditor.FileDocumentManager
import com.intellij.openapi.fileTypes.PlainTextFileType
import com.intellij.openapi.fileEditor.FileEditorManager
import com.intellij.openapi.fileEditor.TextEditor
import com.intellij.openapi.fileEditor.impl.EditorTabTitleProvider
import com.intellij.openapi.project.DumbAware
import com.intellij.openapi.project.Project
import com.intellij.openapi.util.Disposer
import com.intellij.openapi.util.Key
import com.intellij.openapi.util.text.StringUtil
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.testFramework.LightVirtualFile
import com.intellij.ui.Gray
import com.intellij.ui.JBColor
import com.intellij.util.Alarm
import java.awt.Font
import java.awt.Graphics
import java.awt.Point
import java.nio.file.Files
import java.nio.file.Path

/**
 * Shadow copies as editor tabs. A copy is an in-memory file of the same type as the original and linked to it, so it
 * opens in the IDE's normal editor: highlighting, completion, auto-brackets and shortcuts all work as in the original.
 * What is typed is saved to the copy on disk (outside the project).
 */
object ShadowFiles {
    /** On a shadow copy: the original file it copies. */
    private val ORIGINAL = Key.create<VirtualFile>("ShadowTyping.original")
    private val PATH = Key.create<Path>("ShadowTyping.path")

    fun originalOf(file: VirtualFile?): VirtualFile? = file?.getUserData(ORIGINAL)

    /** Opens the shadow copy of [original], reusing its tab when it is open already. */
    fun open(project: Project, original: VirtualFile, caret: Int? = null) {
        val manager = FileEditorManager.getInstance(project)
        val copy = manager.openFiles.firstOrNull { originalOf(it) == original } ?: create(project, original) ?: return
        manager.openFile(copy, true).filterIsInstance<TextEditor>().forEach {
            attach(project, original, copy, it)
            // "Continue Where I Stopped": the caret goes back to where typing stopped
            if (caret != null) {
                it.editor.caretModel.moveToOffset(caret.coerceIn(0, it.editor.document.textLength))
                it.editor.scrollingModel.scrollToCaret(ScrollType.CENTER)
            }
        }
    }

    /** All open shadow copies of [project], as original to copy. */
    fun openCopies(project: Project): List<Pair<VirtualFile, VirtualFile>> =
        FileEditorManager.getInstance(project).openFiles.mapNotNull { copy -> originalOf(copy)?.let { it to copy } }

    private fun create(project: Project, original: VirtualFile): VirtualFile? {
        val shadow = ShadowProject.getInstance(project)
        val path = shadow.shadowPath(original) ?: return null
        val saved = if (Files.isRegularFile(path)) StringUtil.convertLineSeparators(Files.readString(path)) else null
        // A copy has as many lines as the original, all empty to begin with. At every opening the options are applied
        // to it: imports and comment lines are typed for you when their option is on, and taken out when it is off
        val target = shadow.targetText(original)
        val text = ShadowSession.withOptions(project, original, target, saved ?: "")
        return LightVirtualFile(original.name, original.fileType, text).apply {
            originalFile = original // lets the IDE resolve names and complete code as in the original
            isWritable = true
            putUserData(ORIGINAL, original)
            putUserData(PATH, path)
        }
    }

    /**
     * Gives [editor] of a shadow copy its session as soon as the IDE has put it in a tab. Tried again for a moment while
     * the tab is not there yet; editors outside tabs (none expected) are left alone.
     */
    fun attachLater(project: Project, editor: Editor, tries: Int = 30) {
        ApplicationManager.getApplication().invokeLater({
            if (project.isDisposed || editor.isDisposed || ShadowSession.of(editor) != null) return@invokeLater
            val copy = FileDocumentManager.getInstance().getFile(editor.document) ?: return@invokeLater
            val original = originalOf(copy) ?: return@invokeLater
            val textEditor = FileEditorManager.getInstance(project).allEditors.filterIsInstance<TextEditor>().firstOrNull { it.editor === editor }
            when {
                textEditor != null -> attach(project, original, copy, textEditor)
                tries > 0 -> javax.swing.Timer(100) { attachLater(project, editor, tries - 1) }.apply { isRepeats = false }.start()
            }
        }, ModalityState.any())
    }

    private fun attach(project: Project, original: VirtualFile, copy: VirtualFile, textEditor: TextEditor) {
        val editor = textEditor.editor
        if (ShadowSession.of(editor) != null) return
        val path = copy.getUserData(PATH) ?: return
        val session = ShadowSession(project, original, editor, path)
        editor.putUserData(ShadowSession.KEY, session)
        Disposer.register(textEditor, session)
        session.start()
    }

    /** Gives the open copies of [originals] a fresh start (after Clear). */
    fun restart(project: Project, originals: Collection<VirtualFile>) {
        val shadow = ShadowProject.getInstance(project)
        for ((original, copy) in openCopies(project)) {
            if (original !in originals) continue
            val document = FileDocumentManager.getInstance().getDocument(copy) ?: continue
            val text = ShadowSession.withOptions(project, original, shadow.targetText(original), "")
            ShadowSession.replaceText(project, document, text, "Clear Shadow Copy")
        }
    }

    /** Fill In Imports or Fill In Comments was switched: the open copies get, or lose, those lines right away. */
    fun applyOptions(project: Project, changedOnlySwitched: Boolean = false) {
        if (project.isDisposed) return
        for ((original, copy) in openCopies(project)) syncOptions(project, original, copy, changedOnlySwitched)
    }

    /**
     * An option was switched (on the toolbar, by a shortcut or in Settings): the open copies of every open project get,
     * or lose, those lines right away. The options are the same for all projects, so all their tabs follow.
     */
    fun applyOptionsEverywhere(changedOnlySwitched: Boolean = false) {
        ApplicationManager.getApplication().invokeLater({
            for (project in com.intellij.openapi.project.ProjectManager.getInstance().openProjects) applyOptions(project, changedOnlySwitched)
        }, ModalityState.nonModal())
    }

    /** One open copy gets the lines the options ask for. Only lines that differ are replaced; caret and view stay. */
    fun syncOptions(project: Project, original: VirtualFile, copy: VirtualFile, changedOnlySwitched: Boolean = false) {
        if (project.isDisposed || !original.isValid) return
        val document = FileDocumentManager.getInstance().getDocument(copy) ?: return
        val current = document.text
        val text = ShadowSession.withOptions(project, original, ShadowProject.getInstance(project).targetText(original), current, changedOnlySwitched)
        if (text != current) ShadowSession.replaceText(project, document, text, "Shadow Typing Options")
    }

    /** Closes every shadow tab (when Shadow Typing is turned off). */
    fun closeAll(project: Project) {
        val manager = FileEditorManager.getInstance(project)
        openCopies(project).forEach { (_, copy) -> manager.closeFile(copy) }
    }
}

/**
 * Shadow tabs open with nothing folded: the IDE would otherwise fold the import lines that were filled in, by its
 * "fold imports" setting. Runs when the editor is created, before the IDE applies its first folding.
 */
class ShadowFoldingOff : EditorFactoryListener {
    override fun editorCreated(event: EditorFactoryEvent) {
        val editor = event.editor
        val file = FileDocumentManager.getInstance().getFile(editor.document)
        if (ShadowFiles.originalOf(file) == null) return
        editor.settings.isAutoCodeFoldingEnabled = false
        // The IDE makes a new editor for the copy when its tab is dragged (to another place, another split or window):
        // that one gets its shadow typing too, once it sits in its tab
        editor.project?.let { ShadowFiles.attachLater(it, editor) }
    }
}

/** Shadow tabs are titled "Name.kt · shadow", so they can't be mixed up with the original. */
class ShadowTabTitleProvider : EditorTabTitleProvider, DumbAware {
    override fun getEditorTabTitle(project: Project, file: VirtualFile): String? =
        if (ShadowFiles.originalOf(file) != null) "${file.name} · shadow" else null
}

/**
 * One open shadow copy. The editor is the IDE's normal editor and nothing is put into it: the copy has as many lines as
 * the original, all empty to begin with, and any of them can be typed in any order. What is still missing on a line is
 * painted faintly after its text, like inline completion that can't be accepted; it takes no room, so the caret, the
 * mouse and the keys behave as if it wasn't there. Mistakes are marked in red.
 */
class ShadowSession(
    private val project: Project,
    private val original: VirtualFile,
    private val editor: Editor,
    private val path: Path,
) : Disposable {

    private val shadow = ShadowProject.getInstance(project)
    private val target = shadow.targetText(original)
    private val lines = target.split('\n')

    /** Saves the copy to disk a moment after the last change, off the UI thread. */
    private val saveAlarm = Alarm(Alarm.ThreadToUse.POOLED_THREAD, this)
    private val marks = ArrayList<RangeHighlighter>()
    private var painter: RangeHighlighter? = null
    private var generation = 0

    /** Set when a change added or removed lines; put right at the end of the same command by [keepLines]. */
    private var linesChanged = false
    private var changeEnd = 0
    private var fixing = false

    /** Set while [replaceText] puts many lines in at once: marks and saving wait for the end. */
    private var batching = false

    /**
     * Where the view was just before the last change, and until when it is held there. Typing never moves the view:
     * only when the caret would leave the screen may it scroll, as far as needed.
     */
    private var heldY = -1
    private var holdUntil = 0L
    private var restoring = false

    fun start() {
        // The IDE keeps a line of room around the caret ("vertical scroll offset"), so typing on the top line in view
        // scrolled it; and smooth scrolling made that a visible jump. Neither here
        editor.settings.verticalScrollOffset = 0
        editor.settings.verticalScrollJump = 0
        editor.settings.isAnimatedScrolling = false
        editor.document.addDocumentListener(object : DocumentListener {
            override fun beforeDocumentChange(event: DocumentEvent) {
                if (editor.isDisposed) return
                val now = System.currentTimeMillis()
                // A run of keys keeps the view where it was before the first of them
                if (heldY < 0 || now > holdUntil) heldY = editor.scrollingModel.verticalScrollOffset
                holdUntil = now + HOLD_MILLIS
            }

            override fun documentChanged(event: DocumentEvent) {
                if (batching) return
                if (!fixing) {
                    changeEnd = event.offset + event.newLength
                    if (breaks(event.oldFragment) != breaks(event.newFragment)) linesChanged = true
                }
                scheduleSave()
                // Mark at once, so a typed character never shows unmarked first; and once more after the change is
                // finished, when the editor has settled
                if (!editor.isDisposed) refresh()
                val wanted = ++generation
                ApplicationManager.getApplication().invokeLater({ if (wanted == generation && !editor.isDisposed) refresh() }, ModalityState.any())
            }
        }, this)
        editor.scrollingModel.addVisibleAreaListener({ event -> holdView(event.newRectangle) }, this)
        // Scrolling by hand is never undone
        (editor as? EditorEx)?.scrollPane?.let { pane ->
            val release = java.awt.event.MouseWheelListener { heldY = -1 }
            pane.addMouseWheelListener(release)
            Disposer.register(this) { pane.removeMouseWheelListener(release) }
            val press = object : java.awt.event.MouseAdapter() {
                override fun mousePressed(e: java.awt.event.MouseEvent) {
                    heldY = -1
                }
            }
            pane.verticalScrollBar.addMouseListener(press)
            Disposer.register(this) { pane.verticalScrollBar.removeMouseListener(press) }
        }
        // Inside the command that changed the lines, so that one Undo takes back both
        ApplicationManager.getApplication().messageBus.connect(this).subscribe(CommandListener.TOPIC, object : CommandListener {
            override fun beforeCommandFinished(event: CommandEvent) = keepLines()
        })
        // Whatever opens a suggestion popup in this tab (completion, the IDE's "Commands", postfix templates): it is
        // closed before it shows anything
        ApplicationManager.getApplication().messageBus.connect(this).subscribe(EditorColorsManager.TOPIC, EditorColorsListener {
            ApplicationManager.getApplication().invokeLater({ coloursChanged() }, ModalityState.any())
        })
        project.messageBus.connect(this).subscribe(LookupManagerListener.TOPIC, LookupManagerListener { _, lookup ->
            if (lookup != null && (lookup.topLevelEditor === editor || lookup.editor === editor)) {
                ApplicationManager.getApplication().invokeLater({
                    val manager = LookupManager.getInstance(project)
                    if (!project.isDisposed && manager.activeLookup === lookup) manager.hideActiveLookup()
                }, ModalityState.any())
            }
        })
        // Hints the IDE puts into the text (parameter names, types, usages) are taken out again: nothing but what is
        // typed belongs in this tab
        val inlays = editor.inlayModel
        fun drop(inlay: Inlay<*>) = ApplicationManager.getApplication().invokeLater({ if (inlay.isValid) Disposer.dispose(inlay) }, ModalityState.any())
        inlays.addListener(object : InlayModel.Listener {
            override fun onAdded(inlay: Inlay<*>) = drop(inlay)
        }, this)
        val length = editor.document.textLength
        (inlays.getInlineElementsInRange(0, length) + inlays.getBlockElementsInRange(0, length) + inlays.getAfterLineEndElementsInRange(0, length)).forEach(::drop)
        unfold()
        installStats()
        // No grey full-line (AI) completion here: it would be drawn over the shadow of the original
        try {
            InlineCompletion.remove(editor)
        } catch (_: Throwable) {
            // Not in this IDE version: nothing to turn off
        }
        // Opened: the caret on the first line that is not finished
        val document = editor.document
        val count = document.lineCount.coerceAtLeast(1)
        val first = (0 until minOf(count, lines.size)).firstOrNull {
            document.charsSequence.subSequence(document.getLineStartOffset(it), document.getLineEndOffset(it)).toString() != lines[it]
        }
        if (first != null) {
            editor.caretModel.moveToOffset(document.getLineEndOffset(first))
            editor.scrollingModel.scrollToCaret(ScrollType.MAKE_VISIBLE)
        }
        refresh()
        // The IDE may build its folding a moment later: unfold once more then
        Alarm(Alarm.ThreadToUse.SWING_THREAD, this).addRequest({
            if (!editor.isDisposed) {
                unfold()
                refresh()
            }
        }, 1500)
    }

    /**
     * On a line with nothing typed yet (or only part of its indent): fills in the indent of the original line and puts
     * the caret at the first shadowed symbol. False when the line is not like that, and the key does its usual job.
     */
    fun jumpToShadow(): Boolean {
        val carets = editor.caretModel
        if (carets.caretCount != 1 || editor.selectionModel.hasSelection()) return false
        val document = editor.document
        val line = document.getLineNumber(carets.offset)
        if (line >= lines.size) return false
        val start = document.getLineStartOffset(line)
        val end = document.getLineEndOffset(line)
        val typed = document.charsSequence.subSequence(start, end).toString()
        val wanted = lines[line]
        val indent = wanted.takeWhile { it == ' ' || it == '\t' }
        if (indent.length == wanted.length || indent.length <= typed.length || !indent.startsWith(typed)) return false
        WriteCommandAction.runWriteCommandAction(project, "Jump to Shadow Text", null, {
            document.insertString(end, indent.substring(typed.length))
            carets.moveToOffset(start + indent.length)
        })
        return true
    }

    /**
     * Enter in a shadow copy moves the caret to the next line ([step] 1) or the previous one ([step] -1): no line break
     * is made and no text moves, since every line stays the shadow of its own original line. On a line with nothing
     * typed yet, the indent of the original is filled in and the caret goes to its first shadowed symbol; otherwise to
     * the end of what is typed there.
     */
    fun toLine(step: Int): Boolean {
        val carets = editor.caretModel
        val document = editor.document
        if (carets.caretCount != 1) return false
        val from = document.getLineNumber(carets.offset)
        val line = from + step
        editor.selectionModel.removeSelection()
        // On the first or last line there is nowhere to go: the key does nothing
        if (line < 0 || line >= document.lineCount) return true
        if (step > 0) stroke(carets.offset, '\n')
        placeOnLine(line)
        return true
    }

    /**
     * The caret to where typing goes on [line]: on a line with nothing typed yet the indent of the original is filled in
     * and the caret goes to its first shadowed symbol; otherwise to the end of what is typed there.
     */
    private fun placeOnLine(line: Int) {
        val carets = editor.caretModel
        val document = editor.document
        val start = document.getLineStartOffset(line)
        val end = document.getLineEndOffset(line)
        val typed = document.charsSequence.subSequence(start, end).toString()
        val wanted = lines.getOrNull(line) ?: ""
        val indent = if (wanted.isBlank()) "" else wanted.takeWhile { it == ' ' || it == '\t' }
        if (indent.startsWith(typed) && document.isWritable) {
            if (typed != indent) WriteCommandAction.runWriteCommandAction(project, "Fill In Indent", null, { document.replaceString(start, end, indent) })
            carets.moveToOffset(start + indent.length)
        } else {
            carets.moveToOffset(end)
        }
        revealLine(line)
    }

    /**
     * Brings [line] into view in one move, as the top line right under the bar, when it is not fully in view already
     * (the horizontal scroll bar lies over the last line); otherwise the view stays. The view is then held there for a
     * moment, so nothing scrolls it a second time.
     */
    private fun revealLine(line: Int) {
        val scrolling = editor.scrollingModel
        val area = scrolling.visibleArea
        val y = editor.logicalPositionToXY(com.intellij.openapi.editor.LogicalPosition(line, 0)).y
        val scrollBar = (editor as? EditorEx)?.scrollPane?.horizontalScrollBar?.takeIf { it.isVisible }?.height ?: 0
        if (y >= area.y && y + editor.lineHeight <= area.y + area.height - scrollBar) return
        heldY = y
        holdUntil = System.currentTimeMillis() + HOLD_MILLIS
        restoring = true
        try {
            scrolling.disableAnimation()
            scrolling.scrollVertically(y)
            scrolling.enableAnimation()
        } finally {
            restoring = false
        }
    }

    /**
     * Backspace with nothing but indent before the caret on its line: back to the end of the previous line, the way
     * Enter came, so a mistake at the end of that line can be put right. The indent filled in for this line is taken
     * out again if nothing else is typed there. No lines are joined: every line stays the shadow of its own line.
     * False when there is text before the caret, and Backspace does its usual job.
     */
    fun backToPrevious(): Boolean {
        val carets = editor.caretModel
        if (carets.caretCount != 1 || editor.selectionModel.hasSelection()) return false
        val document = editor.document
        val offset = carets.offset
        val line = document.getLineNumber(offset)
        if (line == 0) return false
        val start = document.getLineStartOffset(line)
        val end = document.getLineEndOffset(line)
        val text = document.charsSequence
        if (!text.subSequence(start, offset).isBlank()) return false
        if (text.subSequence(offset, end).isBlank()) {
            if (start != end && document.isWritable) ApplicationManager.getApplication().runWriteAction { document.deleteString(start, end) }
        } else if (offset != start) {
            // Inside the indent of a line that has text: Backspace takes out a space as usual
            return false
        }
        carets.moveToOffset(document.getLineEndOffset(line - 1))
        editor.scrollingModel.scrollToCaret(ScrollType.MAKE_VISIBLE)
        return true
    }

    // ---- mistakes: count and jumps, on the bar above the text --------------------------------------------------------

    /** Where each line with mistakes has its first one, top to bottom: the places the arrows jump to. */
    private var mistakeStops: List<Int> = emptyList()
    private val mistakesLabel = JBLabel(NO_MISTAKES).apply {
        border = JBUI.Borders.empty(0, 2)
        toolTipText = "Lines with mistakes"
    }
    private var mistakesBar: com.intellij.openapi.actionSystem.ActionToolbar? = null

    val mistakeCount: Int get() = mistakeStops.size

    /** Everything is typed, and typed right: the arrows have nowhere to go. */
    var complete = false
        private set

    private fun updateMistakeStops(mistakes: List<com.intellij.openapi.util.TextRange>) {
        val document = editor.document
        val stops = ArrayList<Int>()
        var lastLine = -1
        for (range in mistakes.sortedBy { it.startOffset }) {
            if (range.endOffset > document.textLength) continue
            val line = document.getLineNumber(range.startOffset)
            if (line != lastLine) {
                stops += range.startOffset
                lastLine = line
            }
        }
        val changed = stops.size != mistakeStops.size
        mistakeStops = stops
        if (changed) {
            mistakesLabel.text = if (stops.isEmpty()) NO_MISTAKES else stops.size.toString()
            mistakesLabel.foreground = if (stops.isEmpty()) editor.colorsScheme.getColor(STATS_COLOR) ?: UIUtil.getContextHelpForeground() else MISTAKE_COUNT
            mistakesBar?.updateActionsAsync()
        }
    }

    /**
     * From the caret to the first mistake of the next line that has one ([forward]), or of the previous one; round to
     * the top or bottom at the end. False when there are no mistakes.
     */
    fun jumpToMistake(forward: Boolean): Boolean {
        val stops = mistakeStops
        if (editor.isDisposed) return false
        if (stops.isEmpty()) return jumpToUntyped(forward)
        val caret = editor.caretModel.offset
        val target = if (forward) stops.firstOrNull { it > caret } ?: stops.first() else stops.lastOrNull { it < caret } ?: stops.last()
        editor.selectionModel.removeSelection()
        val offset = target.coerceIn(0, editor.document.textLength)
        editor.caretModel.moveToOffset(offset)
        revealLine(editor.document.getLineNumber(offset))
        com.intellij.openapi.wm.IdeFocusManager.getInstance(project).requestFocus(editor.contentComponent, true)
        return true
    }

    /**
     * No mistakes: the caret to the first place still to type in the file, or with [forward] to the last one (on a line
     * with nothing typed yet, its indent is filled in). False when everything is typed.
     */
    private fun jumpToUntyped(forward: Boolean): Boolean {
        val document = editor.document
        val text = document.charsSequence
        val count = minOf(document.lineCount, lines.size)
        fun unfinished(line: Int): Boolean {
            if (lines[line].isBlank()) return false
            return text.subSequence(document.getLineStartOffset(line), document.getLineEndOffset(line)).toString() != lines[line]
        }
        val line = (if (forward) (count - 1 downTo 0) else (0 until count)).firstOrNull(::unfinished) ?: return false
        editor.selectionModel.removeSelection()
        placeOnLine(line)
        com.intellij.openapi.wm.IdeFocusManager.getInstance(project).requestFocus(editor.contentComponent, true)
        return true
    }

    /** Up arrow, the number of lines with mistakes, down arrow. */
    private fun mistakesToolbar(): javax.swing.JComponent {
        val manager = com.intellij.openapi.actionSystem.ActionManager.getInstance()
        val count = object : com.intellij.openapi.project.DumbAwareAction(), com.intellij.openapi.actionSystem.ex.CustomComponentAction {
            override fun actionPerformed(e: com.intellij.openapi.actionSystem.AnActionEvent) {}
            override fun getActionUpdateThread() = com.intellij.openapi.actionSystem.ActionUpdateThread.EDT
            override fun createCustomComponent(presentation: com.intellij.openapi.actionSystem.Presentation, place: String) = mistakesLabel
        }
        val group = com.intellij.openapi.actionSystem.DefaultActionGroup().apply {
            manager.getAction("ShadowTyping.PreviousMistake")?.let(::add)
            add(count)
            manager.getAction("ShadowTyping.NextMistake")?.let(::add)
        }
        val toolbar = manager.createActionToolbar(BAR_PLACE, group, true)
        toolbar.targetComponent = editor.contentComponent
        toolbar.setMinimumButtonSize(JBUI.size(20, 20))
        toolbar.component.isOpaque = false
        toolbar.component.border = JBUI.Borders.empty()
        mistakesBar = toolbar
        // Right-click on the arrows: give them shortcuts
        val popup = object : com.intellij.ui.PopupHandler() {
            override fun invokePopup(comp: java.awt.Component, x: Int, y: Int) {
                val menu = com.intellij.openapi.actionSystem.DefaultActionGroup()
                for ((id, name) in listOf("ShadowTyping.PreviousMistake" to "Previous Mistake", "ShadowTyping.NextMistake" to "Next Mistake")) {
                    val shortcut = com.intellij.openapi.keymap.KeymapUtil.getFirstKeyboardShortcutText(id)
                    val text = "Assign Shortcut to $name..." + if (shortcut.isNotEmpty()) "  ($shortcut)" else ""
                    menu.add(object : com.intellij.openapi.project.DumbAwareAction(text) {
                        override fun actionPerformed(e: com.intellij.openapi.actionSystem.AnActionEvent) = ShadowShortcutsPanel.assignIn(project, id)
                    })
                }
                manager.createActionPopupMenu(BAR_PLACE, menu).component.show(comp, x, y)
            }
        }
        toolbar.component.addMouseListener(popup)
        toolbar.component.components.forEach { it.addMouseListener(popup) }
        toolbar.component.addContainerListener(object : java.awt.event.ContainerAdapter() {
            override fun componentAdded(e: java.awt.event.ContainerEvent) = e.child.addMouseListener(popup)
        })
        mistakesLabel.foreground = editor.colorsScheme.getColor(STATS_COLOR) ?: UIUtil.getContextHelpForeground()
        return toolbar.component
    }

    // ---- typing statistics, shown at the top right of the tab --------------------------------------------------------

    private val statsLabel = JBLabel()

    /**
     * Puts the statistics at the top right of the tab, left of the IDE's own status there ("OFF"), in its colour. If
     * that corner can't be used, they go on a thin bar above the text.
     */
    private fun installStats() {
        statsLabel.border = JBUI.Borders.empty(0, 10)
        statsLabel.toolTipText = "Speed (characters per minute, spaces and Enter included)  ·  accuracy  ·  typed / all characters"
        try {
            val manager = FileEditorManager.getInstance(project)
            val fileEditor = manager.allEditors.firstOrNull { (it as? TextEditor)?.editor === editor }
            if (fileEditor != null) {
                // On a thin bar above the text: it takes its own room, so it never covers code
                val bar = object : JPanel(BorderLayout()) {
                    override fun getBackground() = if (editor.isDisposed) super.getBackground() else editor.colorsScheme.defaultBackground
                }
                bar.border = JBUI.Borders.compound(JBUI.Borders.customLineBottom(com.intellij.ui.JBColor.border()), JBUI.Borders.empty(2, 0))
                bar.add(JPanel(BorderLayout()).apply {
                    isOpaque = false
                    add(mistakesToolbar(), BorderLayout.WEST)
                    add(statsLabel, BorderLayout.CENTER)
                }, BorderLayout.EAST)
                manager.addTopComponent(fileEditor, bar)
                Disposer.register(this) {
                    try {
                        if (!project.isDisposed) manager.removeTopComponent(fileEditor, bar)
                    } catch (_: Exception) {
                        // The tab is gone already, and its bar with it
                    }
                }
                // The IDE's "OFF" at the top right of the text (its highlighting level, always off here) would cover
                // code too: not shown in shadow tabs
                (editor as? EditorEx)?.scrollPane?.let { pane ->
                    if (pane is JBScrollPane) {
                        pane.statusComponent = null
                        pane.revalidate()
                        pane.repaint()
                    }
                }
            } else {
                val pane = (editor as? EditorEx)?.scrollPane as? JBScrollPane
                val status = pane?.statusComponent
                if (pane != null) {
                    val both = JPanel(BorderLayout()).apply { isOpaque = false }
                    pane.statusComponent = both
                    both.add(statsLabel, BorderLayout.WEST)
                    status?.let { both.add(it, BorderLayout.CENTER) }
                    pane.revalidate()
                    pane.repaint()
                }
            }
        } catch (e: Exception) {
            LOG.warn("Shadow Typing: no place for the statistics", e)
        }
        val timer = Timer(500) { showStats() }
        timer.start()
        Disposer.register(this) { timer.stop() }
        showStats()
    }

    private fun showStats() {
        if (editor.isDisposed) return
        val text = stats()
        statsLabel.foreground = editor.colorsScheme.getColor(STATS_COLOR) ?: UIUtil.getContextHelpForeground()
        if (statsLabel.text != text) {
            statsLabel.text = text
            statsLabel.parent?.let {
                it.revalidate()
                it.parent?.revalidate()
            }
        }
    }

    /** The typing statistics of this copy: kept on the copy, so they go on when the tab is dragged or split. */
    class Stats {
        var strokes = 0
        var rightStrokes = 0
        var activeMillis = 0L
        var lastStroke = 0L
    }

    private val counts: Stats = FileDocumentManager.getInstance().getFile(editor.document)?.let { copy ->
        copy.getUserData(STATS) ?: Stats().also { copy.putUserData(STATS, it) }
    } ?: Stats()
    private var rightTotal = 0 to 0

    /**
     * One key typed: [c] now stands at [offset]. Counted for the speed (every character, spaces and Enter too) and for
     * the accuracy (was it the character the original has there). Pauses longer than [MAX_PAUSE] don't count as typing.
     */
    fun stroke(offset: Int, c: Char) {
        val now = System.currentTimeMillis()
        if (counts.lastStroke != 0L) counts.activeMillis += (now - counts.lastStroke).coerceAtMost(MAX_PAUSE)
        counts.lastStroke = now
        counts.strokes++
        shadow.rememberPlace(original, editor.caretModel.offset)
        val document = editor.document
        if (offset < 0 || offset >= document.textLength) return
        val line = document.getLineNumber(offset)
        val column = offset - document.getLineStartOffset(line)
        val right = if (c == '\n') line + 1 < lines.size else line < lines.size && column < lines[line].length && lines[line][column] == c
        if (right) counts.rightStrokes++
    }

    /** "312 cpm · 97% · 1240/5318": speed, accuracy, right characters of all there are to type. */
    fun stats(): String {
        val speed = if (counts.activeMillis < 2000) "–" else (counts.strokes * 60000L / counts.activeMillis).toString()
        val accuracy = if (counts.strokes == 0) "–" else (counts.rightStrokes * 100 / counts.strokes).toString() + "%"
        return "$speed cpm  ·  $accuracy  ·  ${rightTotal.first}/${rightTotal.second}"
    }

    /**
     * The selected lines (or the caret's line) are emptied, or with [fill] completed with the text of the original.
     * The number of lines stays as it is. Without [fill] it is a switch: lines that are all complete are emptied,
     * anything else is completed.
     */
    fun setLines(fill: Boolean?) {
        val document = editor.document
        val selection = editor.selectionModel
        val from = if (selection.hasSelection()) selection.selectionStart else editor.caretModel.offset
        val to = if (selection.hasSelection()) selection.selectionEnd else editor.caretModel.offset
        val first = document.getLineNumber(from)
        var last = document.getLineNumber(to)
        // A selection that ends at the very start of a line doesn't take that line
        if (last > first && to == document.getLineStartOffset(last)) last--
        last = minOf(last, lines.size - 1)
        if (first > last || !document.isWritable) return
        val complete = (first..last).all {
            document.charsSequence.subSequence(document.getLineStartOffset(it), document.getLineEndOffset(it)).toString() == lines[it]
        }
        val filling = fill ?: !complete
        val text = (first..last).joinToString("\n") { if (filling) lines[it] else "" }
        WriteCommandAction.runWriteCommandAction(project, if (filling) "Fill Lines" else "Clear Lines", null, {
            document.replaceString(document.getLineStartOffset(first), document.getLineEndOffset(last), text)
        })
    }

    /**
     * The view moved while typing: back to where it was, as long as the caret is still on screen there. Moves needed to
     * keep the caret visible (Enter on the last line in view) are kept.
     */
    private fun holdView(area: java.awt.Rectangle) {
        if (restoring || heldY < 0 || editor.isDisposed) return
        if (System.currentTimeMillis() > holdUntil) {
            heldY = -1
            return
        }
        if (area.y == heldY) return
        val caretY = editor.visualPositionToXY(editor.caretModel.visualPosition).y
        if (caretY < heldY || caretY + editor.lineHeight > heldY + area.height) return
        restoring = true
        try {
            val scrolling = editor.scrollingModel
            scrolling.disableAnimation()
            scrolling.scrollVertically(heldY)
            scrolling.enableAnimation()
        } finally {
            restoring = false
        }
    }

    /** After [replaceText]: marked and saved once for all the lines. */
    private fun batchDone() {
        if (editor.isDisposed) return
        scheduleSave()
        refresh()
    }

    private fun unfold() {
        val folding = editor.foldingModel
        folding.runBatchFoldingOperation { folding.allFoldRegions.forEach { it.isExpanded = true } }
    }

    private fun scheduleSave() {
        // The tab is closing: it saves everything itself then
        if (saveAlarm.isDisposed) return
        val text = editor.document.text
        saveAlarm.cancelAllRequests()
        saveAlarm.addRequest({ write(path, text) }, 400)
    }

    /**
     * Keeps the copy at as many lines as the original, so every line stays the shadow of the same original line. A new
     * line (Enter, a paste) takes the place of the next empty line below; removed lines leave empty lines behind. Text
     * further down never moves.
     */
    private fun keepLines() {
        if (!linesChanged || fixing || editor.isDisposed) return
        linesChanged = false
        // Undo and Redo bring back a state that was right already
        if (UndoManager.getInstance(project).isUndoOrRedoInProgress) return
        val document = editor.document
        val delta = document.lineCount.coerceAtLeast(1) - lines.size
        if (delta == 0 || !document.isWritable) return
        fixing = true
        try {
            ApplicationManager.getApplication().runWriteAction {
                val caret = editor.caretModel.offset
                val changed = document.getLineNumber(changeEnd.coerceIn(0, document.textLength))
                if (delta > 0) {
                    val caretLine = document.getLineNumber(caret)
                    var left = delta
                    var line = changed + 1
                    while (left > 0 && line < document.lineCount) {
                        val start = document.getLineStartOffset(line)
                        val end = document.getLineEndOffset(line)
                        if (line != caretLine && document.charsSequence.subSequence(start, end).isBlank()) {
                            document.deleteString(start - 1, end)
                            left--
                        } else line++
                    }
                } else {
                    document.insertString(document.getLineEndOffset(changed), "\n".repeat(-delta))
                    if (editor.caretModel.offset != caret) editor.caretModel.moveToOffset(caret)
                }
            }
        } finally {
            fixing = false
        }
    }

    /**
     * The tab's own syntax colours are switched off: the IDE colours half-typed code wrongly (below a comment that is
     * not closed yet, everything is a comment). What is typed right is coloured as the original is, see [refresh].
     */
    private var plain: EditorHighlighter? = null

    private fun plainColours() {
        val ex = editor as? EditorEx ?: return
        // The IDE sets its own again a moment after the tab opens, and when the colour scheme changes. Ours is put back
        // as a new one each time: a highlighter can be given to an editor only once
        if (plain != null && ex.highlighter === plain) return
        val wanted = EditorHighlighterFactory.getInstance().createEditorHighlighter(PlainTextFileType.INSTANCE, editor.colorsScheme, project)
        plain = wanted
        ex.highlighter = wanted
    }

    private fun refresh() {
        plainColours()
        val document = editor.document
        val text = document.charsSequence
        val compared = ShadowDiff.compare(text, target)
        val mistakes = compared.mistakes
        if (complete != compared.done) {
            complete = compared.done
            mistakesBar?.updateActionsAsync()
        }
        updateMistakeStops(mistakes)
        val wanted = ArrayList<Triple<Int, Int, Int>>()
        for (range in mistakes) if (range.endOffset <= document.textLength) wanted += Triple(range.startOffset, range.endOffset, MISTAKE_MARK)
        // Green behind what is typed right, line by line: only behind the typed characters, never the rest of a line
        var m = 0
        for (line in 0 until document.lineCount) {
            if (wanted.size >= MAX_MARKS) break
            val start = document.getLineStartOffset(line)
            val end = document.getLineEndOffset(line)
            if (start == end || text.subSequence(start, end).isBlank()) continue
            while (m < mistakes.size && mistakes[m].endOffset <= start) m++
            addOutside(mistakes, m, start, end, TYPED_MARK, wanted)
        }
        // Its colours: those the same place of the original has
        for (part in wanted.filter { it.third == TYPED_MARK }) colourAsOriginal(part.first, part.second, wanted)
        apply(wanted)
        // The faint text is painted by one highlighter over the whole text; replacing the whole text drops it
        if (painter?.isValid != true) {
            painter = editor.markupModel.addRangeHighlighter(0, document.textLength, HighlighterLayer.FIRST, null, HighlighterTargetArea.EXACT_RANGE).apply {
                isGreedyToLeft = true
                isGreedyToRight = true
                customRenderer = CustomHighlighterRenderer { _, _, g -> paintShadows(g) }
            }
            editor.contentComponent.repaint()
        }
        rightTotal = compared.correct.coerceAtMost(compared.total) to compared.total
        shadow.update(original, ShadowProject.Status(compared.percent, compared.done))
    }

    /**
     * [from, to) is typed right, so it is the same text as at the same place of the original: each piece of it gets the
     * colour it has there. A comment gets plain dark text, as the comment colour is too close to the shadow's.
     */
    private fun colourAsOriginal(from: Int, to: Int, wanted: MutableList<Triple<Int, Int, Int>>) {
        val document = editor.document
        val coloured = originalColours()
        var line = document.getLineNumber(from)
        var at = from
        while (at < to) {
            val lineStart = document.getLineStartOffset(line)
            val end = minOf(document.getLineEndOffset(line), to)
            if (line < lines.size && end > at) {
                if (coloured == null) wanted += Triple(at, end, COMMENT_MARK)
                else {
                    // Offsets of the original are offsets here plus [shift]
                    val shift = lineStarts[line] - lineStart
                    val last = minOf(end + shift, lineStarts[line] + lines[line].length)
                    val tokens = coloured.createIterator(at + shift)
                    while (!tokens.atEnd() && tokens.start < last) {
                        val start = maxOf(tokens.start, at + shift) - shift
                        val stop = minOf(tokens.end, last) - shift
                        val kind = if (isComment(tokens.tokenType)) COMMENT_MARK else variant(tokens.textAttributes)
                        if (stop > start && kind >= 0) {
                            val before = wanted.last()
                            // One mark for neighbours of one colour
                            if (before.third == kind && before.second == start) wanted[wanted.size - 1] = Triple(before.first, stop, kind)
                            else wanted += Triple(start, stop, kind)
                        }
                        tokens.advance()
                    }
                }
            }
            line++
            if (line >= document.lineCount) break
            at = document.getLineStartOffset(line)
        }
    }

    /** Where each line of the original starts in it. */
    private val lineStarts: IntArray by lazy {
        val starts = IntArray(lines.size)
        for (i in 1 until lines.size) starts[i] = starts[i - 1] + lines[i - 1].length + 1
        starts
    }

    /** The original's own syntax colours, by its lexer, in the colour scheme of this editor (light or dark). */
    private var originalColours: EditorHighlighter? = null
    private var coloursFailed = false

    private fun originalColours(): EditorHighlighter? {
        if (originalColours == null && !coloursFailed) {
            try {
                originalColours = EditorHighlighterFactory.getInstance().createEditorHighlighter(project, original).apply { setText(target) }
            } catch (e: Exception) {
                coloursFailed = true
                LOG.warn("Shadow Typing: no syntax colours for ${original.name}", e)
            }
        }
        return originalColours
    }

    /** The theme or colour scheme changed: every colour taken from the old one is dropped and worked out again. */
    private fun coloursChanged() {
        if (editor.isDisposed) return
        originalColours = null
        coloursFailed = false
        plain = null
        variants.clear()
        variantKinds.clear()
        marks.forEach { editor.markupModel.removeHighlighter(it) }
        marks.clear()
        refresh()
    }

    /** Colours of code taken from the original, each with its number as a kind of mark. */
    private val variants = ArrayList<TextAttributes>()
    private val variantKinds = HashMap<Pair<Int, Int>, Int>()

    private fun variant(attributes: TextAttributes?): Int {
        val colour = attributes?.foregroundColor ?: editor.colorsScheme.defaultForeground
        val font = attributes?.fontType ?: Font.PLAIN
        // The colour text has anyway: no mark needed
        if (font == Font.PLAIN && colour == editor.colorsScheme.defaultForeground) return -1
        return variantKinds.getOrPut(colour.rgb to font) {
            variants += TextAttributes(colour, null, null, null, font)
            FIRST_VARIANT + variants.size - 1
        }
    }

    /** Adds the parts of [start, end) that are not in [mistakes] (looked at from index [first]) to [wanted]. */
    private fun addOutside(mistakes: List<TextRange>, first: Int, start: Int, end: Int, kind: Int, wanted: MutableList<Triple<Int, Int, Int>>) {
        var from = start
        var k = first
        while (from < end) {
            val next = if (k < mistakes.size && mistakes[k].startOffset < end) mistakes[k] else null
            val to = next?.startOffset?.coerceAtLeast(from) ?: end
            if (to > from) wanted += Triple(from, to, kind)
            if (next == null) break
            from = maxOf(from, next.endOffset)
            k++
        }
    }

    /**
     * Makes the marks in the editor match [wanted], touching only those that differ: marks that are right already
     * stay as they are, so nothing blinks while typing.
     */
    private fun apply(wanted: List<Triple<Int, Int, Int>>) {
        val markup = editor.markupModel
        val old = HashMap<Triple<Int, Int, Int>, RangeHighlighter>()
        for (mark in marks) {
            val kind = mark.getUserData(KIND)
            if (!mark.isValid || kind == null || old.putIfAbsent(Triple(mark.startOffset, mark.endOffset, kind), mark) != null) {
                markup.removeHighlighter(mark)
            }
        }
        marks.clear()
        for (want in wanted) {
            marks += old.remove(want) ?: when (want.third) {
                MISTAKE_MARK -> markup.addRangeHighlighter(want.first, want.second, LAYER, MISTAKE, HighlighterTargetArea.EXACT_RANGE)
                // Grows with what is typed at its end, so a new character is green at once
                TYPED_MARK -> markup.addRangeHighlighter(want.first, want.second, LAYER - 2, TYPED, HighlighterTargetArea.EXACT_RANGE)
                    .apply { isGreedyToRight = true }
                COMMENT_MARK -> markup.addRangeHighlighter(want.first, want.second, LAYER - 1, TYPED_COMMENT, HighlighterTargetArea.EXACT_RANGE)
                else -> markup.addRangeHighlighter(want.first, want.second, LAYER - 1, variants[want.third - FIRST_VARIANT], HighlighterTargetArea.EXACT_RANGE)
            }.apply { putUserData(KIND, want.third) }
        }
        old.values.forEach { markup.removeHighlighter(it) }
    }

    private fun isComment(type: IElementType?): Boolean = commentToken(type)

    /** Paints, after the text of each visible line, the part of the original line that is not typed yet. */
    private fun paintShadows(g: Graphics) {
        val document = editor.document
        val clip = g.clipBounds ?: return
        val count = minOf(document.lineCount.coerceAtLeast(1), lines.size)
        val first = editor.xyToLogicalPosition(Point(0, clip.y)).line
        val last = minOf(editor.xyToLogicalPosition(Point(0, clip.y + clip.height)).line, count - 1)
        if (first > last) return
        val font = editor.colorsScheme.getFont(EditorFontType.ITALIC)
        val metrics = g.getFontMetrics(font)
        val tabSize = editor.settings.getTabSize(project)
        g.font = font
        g.color = SHADOW_COLOR
        for (line in first..last) {
            val wanted = lines[line]
            val end = document.getLineEndOffset(line)
            val typed = end - document.getLineStartOffset(line)
            if (typed >= wanted.length || editor.foldingModel.isOffsetCollapsed(end)) continue
            val at = editor.offsetToXY(end)
            g.drawString(expandTabs(wanted.substring(typed), tabSize), at.x, at.y + (editor.lineHeight - metrics.height) / 2 + metrics.ascent)
        }
    }

    override fun dispose() {
        saveAlarm.cancelAllRequests()
        if (!editor.isDisposed) {
            marks.forEach { editor.markupModel.removeHighlighter(it) }
            painter?.let { editor.markupModel.removeHighlighter(it) }
            write(path, editor.document.text)
        }
    }

    companion object {
        val KEY = Key.create<ShadowSession>("ShadowTyping.session")
        private val STATS = Key.create<Stats>("ShadowTyping.stats")

        /** The place of the arrows on the bar above the text. */
        const val BAR_PLACE = "ShadowTyping.StatsBar"
        private const val NO_MISTAKES = "0"
        private val MISTAKE_COUNT = com.intellij.ui.JBColor(0xC0392B, 0xE06C6C)

        private const val LAYER = HighlighterLayer.SELECTION - 1

        /** Everything typed right: a light, see-through green behind it. */
        private val TYPED = TextAttributes(null, JBColor(Color(76, 175, 80, 50), Color(98, 181, 67, 38)), null, null, Font.PLAIN)

        /** Typed comments: plain dark text, as they would otherwise be grey italic like the shadow. */
        private val TYPED_COMMENT = TextAttributes(JBColor(Color(0x1E1F22), Color(0xDFE1E5)), null, null, null, Font.PLAIN)

        /** Marks are not added past this many, to keep typing quick in huge files. */
        private const val MAX_MARKS = 20000

        private val KIND = Key.create<Int>("ShadowTyping.mark")
        private val LOG = Logger.getInstance(ShadowSession::class.java)

        /** The colour of the IDE's own status text at the top right of an editor. */
        private val STATS_COLOR = ColorKey.createColorKey("ActionButton.iconTextForeground", UIUtil.getContextHelpForeground())

        /** A longer pause between two keys is a break, not slow typing. */
        private const val MAX_PAUSE = 5000L

        private const val MISTAKE_MARK = 0
        private const val TYPED_MARK = 1
        private const val COMMENT_MARK = 2
        private const val FIRST_VARIANT = 3

        private val SHADOW_COLOR = JBColor(Gray._160, Gray._100)

        /** Mistakes: a soft, see-through red background with text in a matching red (dark on light themes, pale on dark). */
        private val MISTAKE = TextAttributes(
            JBColor(Color(0x8C1D18), Color(0xFFC9C4)), JBColor(Color(229, 83, 75, 60), Color(225, 70, 65, 120)), null, null, Font.PLAIN,
        )

        fun of(editor: Editor?): ShadowSession? = editor?.getUserData(KEY)

        /** How long after a change the view is held where it was. */
        private const val HOLD_MILLIS = 600L

        /**
         * Puts [text] into the copy, replacing only the lines that differ (one Undo step), so the caret and the view
         * stay where they are; open shadow tabs of the document mark and save once at the end.
         */
        fun replaceText(project: Project, document: com.intellij.openapi.editor.Document, text: String, command: String) {
            val current = document.text
            if (current == text || !document.isWritable) return
            val sessions = com.intellij.openapi.editor.EditorFactory.getInstance().getEditors(document).mapNotNull { of(it) }
            sessions.forEach { it.batching = true }
            try {
                WriteCommandAction.runWriteCommandAction(project, command, null, {
                    val old = current.split('\n')
                    val new = text.split('\n')
                    if (old.size != new.size || old.size != document.lineCount.coerceAtLeast(1)) {
                        document.setText(text)
                    } else {
                        for (i in old.indices.reversed()) {
                            if (old[i] != new[i]) document.replaceString(document.getLineStartOffset(i), document.getLineEndOffset(i), new[i])
                        }
                    }
                })
            } finally {
                sessions.forEach {
                    it.batching = false
                    it.batchDone()
                }
            }
        }

        private fun write(path: Path, text: String) {
            try {
                Files.createDirectories(path.parent)
                Files.writeString(path, text)
            } catch (_: Exception) {
                // The next change tries again
            }
        }

        private fun expandTabs(line: String, tabSize: Int): String {
            if ('\t' !in line) return line
            val size = tabSize.coerceAtLeast(1)
            return buildString { for (c in line) if (c == '\t') repeat(size - length % size) { append(' ') } else append(c) }
        }

        private fun breaks(text: CharSequence): Int = text.count { it == '\n' }

        private val commentTypes = java.util.concurrent.ConcurrentHashMap<IElementType, Boolean>()

        /** True for the tokens the file's language calls a comment (line, block and documentation comments). */
        fun commentToken(type: IElementType?): Boolean {
            if (type == null) return false
            return commentTypes.getOrPut(type) {
                val name = type.toString().uppercase()
                "COMMENT" in name || "DOC" in name ||
                    LanguageParserDefinitions.INSTANCE.forLanguage(type.language)?.commentTokens?.contains(type) == true
            }
        }

        /**
         * The lines of [target] that hold nothing but a comment, found by the lexer of the file's own language: so it
         * is right for every file type the IDE knows, whatever its comment signs are. A comment after code on the same
         * line doesn't make it a comment line.
         */
        fun commentLines(project: Project, original: VirtualFile, target: String): Set<Int> {
            val result = HashSet<Int>()
            try {
                val highlighter = EditorHighlighterFactory.getInstance().createEditorHighlighter(project, original).apply { setText(target) }
                val comment = BooleanArray(target.length)
                val tokens = highlighter.createIterator(0)
                while (!tokens.atEnd()) {
                    if (commentToken(tokens.tokenType)) for (i in tokens.start until minOf(tokens.end, target.length)) comment[i] = true
                    tokens.advance()
                }
                var start = 0
                for ((number, line) in target.split('\n').withIndex()) {
                    var any = false
                    var all = true
                    for (i in start until start + line.length) {
                        if (target[i].isWhitespace()) continue
                        any = true
                        if (!comment[i]) {
                            all = false
                            break
                        }
                    }
                    if (any && all) result += number
                    start += line.length + 1
                }
            } catch (e: Exception) {
                LOG.warn("Shadow Typing: comments of ${original.name} not found", e)
            }
            return result
        }

        /**
         * [text] of a shadow copy brought in line with the options, and to as many lines as [target] has. With Fill In
         * Imports on, the package and import lines are the original's, complete; with Fill In Comments on, so are the
         * lines that hold only a comment, also those typed half way. With an option off, its lines that are complete
         * are emptied again (they were typed for you, or might have been); lines typed half way are left alone.
         */
        fun withOptions(project: Project, original: VirtualFile, target: String, text: String, changedOnlySwitched: Boolean = false): String {
            val options = ShadowSettings.getInstance().state
            val wanted = target.split('\n')
            val lines = text.split('\n').toMutableList()
            while (lines.size < wanted.size) lines += ""
            val headerLines = breaks(header(target))
            val comments = commentLines(project, original, target)
            // "Changed Files Only": the lines Git does not see as changed are typed for you (null: all lines changed)
            val changedOnly = options.changedOnly
            val changed = if (changedOnly || changedOnlySwitched) ShadowGit.changedLines(project, original, target) else null
            for (i in wanted.indices) {
                if (wanted[i].isBlank()) continue
                val import = i < headerLines
                val comment = i in comments
                val unchanged = changed != null && i !in changed
                when {
                    (import && options.prefillImports) || (comment && options.prefillComments) -> lines[i] = wanted[i]
                    unchanged && changedOnly -> lines[i] = wanted[i]
                    // The option was just turned off: the unchanged lines it typed are emptied again
                    (import || comment || (unchanged && changedOnlySwitched)) && lines[i] == wanted[i] -> lines[i] = ""
                }
            }
            return lines.joinToString("\n")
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
