package io.github.khorkovenko.shadowtyping

import com.intellij.codeInsight.completion.CompletionContributor
import com.intellij.codeInsight.completion.CompletionParameters
import com.intellij.codeInsight.completion.CompletionResultSet
import com.intellij.codeInsight.daemon.ProblemHighlightFilter
import com.intellij.codeInsight.editorActions.TypedHandlerDelegate
import com.intellij.openapi.actionSystem.DataContext
import com.intellij.openapi.editor.Caret
import com.intellij.openapi.editor.Editor
import com.intellij.openapi.editor.EditorModificationUtil
import com.intellij.openapi.fileTypes.FileType
import com.intellij.psi.impl.source.tree.injected.InjectedLanguageEditorUtil
import com.intellij.openapi.editor.actionSystem.EditorActionHandler
import com.intellij.openapi.fileEditor.FileDocumentManager
import com.intellij.openapi.project.Project
import com.intellij.psi.PsiFile

private fun isShadow(editor: Editor): Boolean =
    ShadowFiles.originalOf(FileDocumentManager.getInstance().getFile(InjectedLanguageEditorUtil.getTopLevelEditor(editor).document)) != null

private fun isShadow(file: PsiFile): Boolean =
    ShadowFiles.originalOf(file.viewProvider.virtualFile) != null || ShadowFiles.originalOf(file.originalFile.viewProvider.virtualFile) != null

/**
 * A shadow copy is half-typed code, so the IDE's analysis would underline nearly all of it, and its hints would come
 * and go in the text while typing. It is not run on shadow copies: no underlines, hints, usages or quick-fix bulbs.
 * The colours of what is typed come from the original, see [ShadowSession].
 */
class ShadowNoProblems : ProblemHighlightFilter() {
    override fun shouldHighlight(file: PsiFile): Boolean = !isShadow(file)
}

/** Shadow copies are typed by hand: completion offers nothing there, live templates included. */
class ShadowNoCompletion : CompletionContributor() {
    override fun fillCompletionVariants(parameters: CompletionParameters, result: CompletionResultSet) {
        if (isShadow(parameters.editor) || isShadow(parameters.originalFile)) result.stopHere()
    }
}

/**
 * In a shadow copy a typed character is just that character: no completion popup, no second bracket or quote added,
 * no closing tag, no re-indenting of the line. Everything has to be typed by hand, as in the original.
 */
class ShadowNoAutoPopup : TypedHandlerDelegate() {
    override fun checkAutoPopup(charTyped: Char, project: Project, editor: Editor, file: PsiFile): Result =
        if (isShadow(editor)) Result.STOP else Result.CONTINUE

    override fun beforeCharTyped(c: Char, project: Project, editor: Editor, file: PsiFile, fileType: FileType): Result {
        if (!isShadow(editor)) return Result.CONTINUE
        EditorModificationUtil.insertStringAtCaret(editor, c.toString(), true, true)
        val top = InjectedLanguageEditorUtil.getTopLevelEditor(editor)
        ShadowSession.of(top)?.stroke(top.caretModel.offset - 1, c)
        return Result.STOP
    }
}

/** Live templates don't expand in a shadow copy: Tab after an abbreviation is a plain Tab there. */
class ShadowNoTemplates(private val original: EditorActionHandler) : EditorActionHandler() {
    override fun isEnabledForCaret(editor: Editor, caret: Caret, dataContext: DataContext?): Boolean =
        !isShadow(editor) && original.isEnabled(editor, caret, dataContext)

    override fun doExecute(editor: Editor, caret: Caret?, dataContext: DataContext?) = original.execute(editor, caret, dataContext)
}

/**
 * Line Start, Line End and Next Word on a line of a shadow copy that has nothing typed yet jump to the first shadowed
 * symbol of that line, filling in its indent, so the indent doesn't have to be typed by hand. Everywhere else they do
 * their usual job.
 */
class ShadowJumpToText(private val original: EditorActionHandler) : EditorActionHandler() {
    override fun isEnabledForCaret(editor: Editor, caret: Caret, dataContext: DataContext?): Boolean =
        original.isEnabled(editor, caret, dataContext)

    override fun doExecute(editor: Editor, caret: Caret?, dataContext: DataContext?) {
        if (ShadowSession.of(editor)?.jumpToShadow() == true) return
        original.execute(editor, caret, dataContext)
    }
}

/** Start New Line Before (Ctrl+Alt+Enter) in a shadow copy: up to the previous line, see [ShadowSession.toLine]. */
class ShadowEnterIndent(private val original: EditorActionHandler) : EditorActionHandler() {
    override fun isEnabledForCaret(editor: Editor, caret: Caret, dataContext: DataContext?): Boolean =
        original.isEnabled(editor, caret, dataContext)

    override fun doExecute(editor: Editor, caret: Caret?, dataContext: DataContext?) {
        if (ShadowSession.of(editor)?.toLine(-1) == true) return
        original.execute(editor, caret, dataContext)
    }
}

/** Enter in a shadow copy: on to the next line, no line break, see [ShadowSession.toLine]. */
open class ShadowPlainEnter(private val original: EditorActionHandler) : EditorActionHandler() {
    override fun isEnabledForCaret(editor: Editor, caret: Caret, dataContext: DataContext?): Boolean =
        original.isEnabled(editor, caret, dataContext)

    override fun doExecute(editor: Editor, caret: Caret?, dataContext: DataContext?) {
        if (ShadowSession.of(editor)?.toLine(1) == true) return
        original.execute(editor, caret, dataContext)
    }
}

/** Start New Line (Shift+Enter) in a shadow copy: the same as Enter. */
class ShadowPlainNewLine(original: EditorActionHandler) : ShadowPlainEnter(original)

/** Backspace in a shadow copy: from the start of a line back to the end of the previous one, see [ShadowSession.backToPrevious]. */
class ShadowBackspace(private val original: EditorActionHandler) : EditorActionHandler() {
    override fun isEnabledForCaret(editor: Editor, caret: Caret, dataContext: DataContext?): Boolean =
        original.isEnabled(editor, caret, dataContext)

    override fun doExecute(editor: Editor, caret: Caret?, dataContext: DataContext?) {
        if (ShadowSession.of(editor)?.backToPrevious() == true) return
        original.execute(editor, caret, dataContext)
    }
}
