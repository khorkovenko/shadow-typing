package io.github.khorkovenko.shadowtyping

import com.intellij.ide.projectView.PresentationData
import com.intellij.ide.projectView.ProjectViewNode
import com.intellij.ide.projectView.ProjectViewNodeDecorator
import com.intellij.openapi.actionSystem.ActionUpdateThread
import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.actionSystem.CommonDataKeys
import com.intellij.openapi.actionSystem.DataContext
import com.intellij.openapi.editor.Caret
import com.intellij.openapi.editor.Editor
import com.intellij.openapi.editor.actionSystem.EditorActionHandler
import com.intellij.openapi.editor.actionSystem.TypedActionHandler
import com.intellij.codeInsight.template.impl.editorActions.TypedActionHandlerBase
import com.intellij.openapi.editor.actionSystem.ActionPlan
import com.intellij.openapi.options.BoundConfigurable
import com.intellij.openapi.project.DumbAwareAction
import com.intellij.openapi.project.DumbAwareToggleAction
import com.intellij.openapi.project.Project
import com.intellij.openapi.project.ProjectManager
import com.intellij.openapi.startup.ProjectActivity
import com.intellij.openapi.util.IconLoader
import com.intellij.ui.JBColor
import com.intellij.ui.SimpleTextAttributes
import com.intellij.ui.dsl.builder.AlignX
import com.intellij.ui.dsl.builder.bindSelected
import com.intellij.ui.dsl.builder.bindText
import com.intellij.ui.dsl.builder.panel

object ShadowIcons {
    @JvmField val Toggle = IconLoader.getIcon("/icons/shadowTyping.svg", ShadowIcons::class.java)
}

// ---- keys in a shadow editor ---------------------------------------------------------------------------------------

/** Typed characters in a shadow editor go to its session; everywhere else nothing changes. */
class ShadowTypedHandler(original: TypedActionHandler?) : TypedActionHandlerBase(original) {
    override fun execute(editor: Editor, charTyped: Char, dataContext: DataContext) {
        val session = ShadowSession.of(editor)
        if (session != null) session.type(charTyped) else myOriginalHandler?.execute(editor, charTyped, dataContext)
    }

    // The IDE may draw a typed character ahead of time; in a shadow editor a wrong one must never appear
    override fun beforeExecute(editor: Editor, c: Char, context: DataContext, plan: ActionPlan) {
        if (ShadowSession.of(editor) == null) super.beforeExecute(editor, c, context, plan)
    }
}

/** Base for Enter, Tab and Backspace: in a shadow editor they follow the original, elsewhere they work as usual. */
abstract class ShadowKeyHandler(private val original: EditorActionHandler) : EditorActionHandler() {
    abstract fun run(session: ShadowSession)

    override fun doExecute(editor: Editor, caret: Caret?, dataContext: DataContext?) {
        val session = ShadowSession.of(editor)
        if (session != null) run(session) else original.execute(editor, caret, dataContext)
    }

    override fun isEnabledForCaret(editor: Editor, caret: Caret, dataContext: DataContext?): Boolean =
        ShadowSession.of(editor) != null || original.isEnabled(editor, caret, dataContext)
}

class ShadowEnterHandler(original: EditorActionHandler) : ShadowKeyHandler(original) {
    override fun run(session: ShadowSession) = session.enter()
}

class ShadowTabHandler(original: EditorActionHandler) : ShadowKeyHandler(original) {
    override fun run(session: ShadowSession) = session.tab()
}

class ShadowBackspaceHandler(original: EditorActionHandler) : ShadowKeyHandler(original) {
    override fun run(session: ShadowSession) = session.backspace()
}

// ---- Project view -------------------------------------------------------------------------------------------------

/** The on/off button in the header of the Project tool window. */
class ToggleShadowTypingAction : DumbAwareToggleAction() {
    override fun getActionUpdateThread(): ActionUpdateThread = ActionUpdateThread.BGT

    override fun isSelected(e: AnActionEvent): Boolean = e.project?.let { ShadowProject.getInstance(it).enabled } == true

    override fun setSelected(e: AnActionEvent, state: Boolean) {
        e.project?.let { ShadowProject.getInstance(it).enabled = state }
    }

    override fun update(e: AnActionEvent) {
        super.update(e)
        e.presentation.isEnabledAndVisible = e.project != null
        e.presentation.text = if (isSelected(e)) "Turn Shadow Typing Off" else "Turn Shadow Typing On"
    }
}

/** "Exclude from Shadow Typing" / "Include in Shadow Typing" in the Project view menu, shown while it is on. */
abstract class ShadowRuleAction(private val include: Boolean) : DumbAwareAction() {
    override fun getActionUpdateThread(): ActionUpdateThread = ActionUpdateThread.BGT

    private fun targets(e: AnActionEvent): Pair<ShadowProject, List<com.intellij.openapi.vfs.VirtualFile>>? {
        val project = e.project ?: return null
        val shadow = ShadowProject.getInstance(project)
        if (!shadow.enabled) return null
        val files = e.getData(CommonDataKeys.VIRTUAL_FILE_ARRAY)?.toList().orEmpty()
        val wanted = files.filter { shadow.isOn(it) != include }
        return if (wanted.isEmpty()) null else shadow to wanted
    }

    override fun update(e: AnActionEvent) {
        e.presentation.isEnabledAndVisible = targets(e) != null
    }

    override fun actionPerformed(e: AnActionEvent) {
        val (shadow, files) = targets(e) ?: return
        if (include) shadow.include(files) else shadow.exclude(files)
    }
}

class ExcludeFromShadowAction : ShadowRuleAction(include = false)
class IncludeInShadowAction : ShadowRuleAction(include = true)

/** A red cross (with how far it is typed) or a green tick after each file while Shadow Typing is on. */
class ShadowNodeDecorator : ProjectViewNodeDecorator {
    override fun decorate(node: ProjectViewNode<*>, data: PresentationData) {
        val project = node.project ?: return
        if (project.isDisposed) return
        val shadow = ShadowProject.getInstance(project)
        if (!shadow.enabled) return
        val file = node.virtualFile ?: return
        if (file.isDirectory || !shadow.eligible(file)) return
        if (data.coloredText.isEmpty()) data.addText(data.presentableText ?: file.name, SimpleTextAttributes.REGULAR_ATTRIBUTES)
        val status = shadow.statuses[file.url]
        if (status?.done == true) {
            data.addText("  ✓", DONE)
        } else {
            data.addText("  ✗", TODO)
            if (status != null && status.percent > 0) data.addText(" ${status.percent}%", SimpleTextAttributes.GRAYED_ATTRIBUTES)
        }
    }

    private companion object {
        val DONE = SimpleTextAttributes(SimpleTextAttributes.STYLE_BOLD, JBColor(0x2E8B57, 0x5FB865))
        val TODO = SimpleTextAttributes(SimpleTextAttributes.STYLE_BOLD, JBColor(0xD64541, 0xE06C6C))
    }
}

/** Reads the marks again when a project opens with Shadow Typing on. */
class ShadowStartup : ProjectActivity {
    override suspend fun execute(project: Project) {
        val shadow = ShadowProject.getInstance(project)
        if (shadow.enabled) shadow.rescan()
    }
}

/** Settings | Tools | Shadow Typing. */
class ShadowConfigurable : BoundConfigurable("Shadow Typing") {
    private val data get() = ShadowSettings.getInstance().state

    override fun createPanel() = panel {
        row("Folder for shadow copies:") {
            textField().bindText({ data.storageDir }, { data.storageDir = it.trim() }).align(AlignX.FILL)
                .comment("Empty: ${ShadowSettings.defaultStorage()}. Always outside your projects.")
        }
        row("File extensions:") {
            textField().bindText({ data.extensions }, { data.extensions = it }).align(AlignX.FILL)
                .comment("Files with these extensions get a shadow copy. Add others with the Project view menu.")
        }
        row { checkBox("Type package and import lines for me").bindSelected({ data.prefillImports }, { data.prefillImports = it }) }
        row { checkBox("Type the indentation of each line for me").bindSelected({ data.autoIndent }, { data.autoIndent = it }) }
    }

    override fun apply() {
        super.apply()
        // Another folder or other extensions: the marks of every open project are read again
        ProjectManager.getInstance().openProjects.forEach { p -> ShadowProject.getInstance(p).takeIf { it.enabled }?.rescan() }
    }
}
