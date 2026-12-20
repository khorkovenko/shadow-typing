package io.github.khorkovenko.shadowtyping

import com.intellij.ide.actions.RevealFileAction
import com.intellij.ide.projectView.PresentationData
import com.intellij.ide.projectView.ProjectViewNode
import com.intellij.ide.projectView.ProjectViewNodeDecorator
import com.intellij.openapi.actionSystem.ActionUpdateThread
import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.actionSystem.CommonDataKeys
import com.intellij.openapi.actionSystem.DefaultActionGroup
import com.intellij.openapi.application.ReadAction
import com.intellij.openapi.options.BoundConfigurable
import com.intellij.openapi.options.ShowSettingsUtil
import com.intellij.openapi.project.DumbAwareAction
import com.intellij.openapi.project.DumbAwareToggleAction
import com.intellij.openapi.project.Project
import com.intellij.openapi.project.ProjectManager
import com.intellij.openapi.startup.ProjectActivity
import com.intellij.openapi.ui.Messages
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.openapi.vfs.VirtualFileManager
import com.intellij.psi.PsiElement
import com.intellij.psi.PsiFile
import com.intellij.ui.JBColor
import com.intellij.ui.SimpleTextAttributes
import com.intellij.ui.dsl.builder.AlignX
import com.intellij.ui.dsl.builder.bindSelected
import com.intellij.ui.dsl.builder.bindText
import com.intellij.ui.dsl.builder.panel

// ---- on / off -----------------------------------------------------------------------------------------------------

/** The on/off button of the Shadow Typing tool window. */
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

/** "Turn Shadow Typing On" in the Project view menu, shown only while it is off. */
class TurnOnShadowTypingAction : DumbAwareAction() {
    override fun getActionUpdateThread(): ActionUpdateThread = ActionUpdateThread.BGT
    override fun update(e: AnActionEvent) {
        e.presentation.isEnabledAndVisible = e.project?.let { !ShadowProject.getInstance(it).enabled } == true
    }

    override fun actionPerformed(e: AnActionEvent) {
        e.project?.let { ShadowProject.getInstance(it).enabled = true }
    }
}

/** "Turn Shadow Typing Off", at the end of the Shadow Typing submenu. */
class TurnOffShadowTypingAction : DumbAwareAction() {
    override fun getActionUpdateThread(): ActionUpdateThread = ActionUpdateThread.BGT
    override fun update(e: AnActionEvent) {
        e.presentation.isEnabledAndVisible = e.project?.let { ShadowProject.getInstance(it).enabled } == true
    }

    override fun actionPerformed(e: AnActionEvent) {
        e.project?.let { ShadowProject.getInstance(it).enabled = false }
    }
}

/** The "Shadow Typing" submenu of the Project view, shown only while it is on. */
class ShadowTypingMenu : DefaultActionGroup() {
    override fun getActionUpdateThread(): ActionUpdateThread = ActionUpdateThread.BGT
    override fun update(e: AnActionEvent) {
        e.presentation.isEnabledAndVisible = e.project?.let { ShadowProject.getInstance(it).enabled } == true
    }
}

// ---- files --------------------------------------------------------------------------------------------------------

/** The selected files and the project's Shadow Typing, when it is on. A shadow tab stands for its original. */
private fun selection(e: AnActionEvent): Pair<ShadowProject, List<VirtualFile>>? {
    val project = e.project ?: return null
    val shadow = ShadowProject.getInstance(project)
    if (!shadow.enabled) return null
    val files = (e.getData(CommonDataKeys.VIRTUAL_FILE_ARRAY)?.toList() ?: listOfNotNull(e.getData(CommonDataKeys.VIRTUAL_FILE)))
        .map { ShadowFiles.originalOf(it) ?: it }
    return if (files.isEmpty()) null else shadow to files
}

/** Opens the selected file's shadow copy in its own tab; only for files that take part. */
class OpenShadowCopyAction : DumbAwareAction() {
    override fun getActionUpdateThread(): ActionUpdateThread = ActionUpdateThread.BGT
    override fun update(e: AnActionEvent) {
        val (shadow, files) = selection(e) ?: return run { e.presentation.isEnabledAndVisible = false }
        e.presentation.isVisible = true
        e.presentation.isEnabled = files.size == 1 && shadow.eligible(files[0])
    }

    override fun actionPerformed(e: AnActionEvent) {
        val (shadow, files) = selection(e) ?: return
        files.singleOrNull()?.takeIf { shadow.eligible(it) }?.let(shadow::openShadow)
    }
}

/** "Exclude from Shadow Typing" / "Add to Shadow Typing": shown for the selected files it would change. */
abstract class ShadowRuleAction(private val include: Boolean) : DumbAwareAction() {
    override fun getActionUpdateThread(): ActionUpdateThread = ActionUpdateThread.BGT

    private fun targets(e: AnActionEvent): Pair<ShadowProject, List<VirtualFile>>? {
        val (shadow, files) = selection(e) ?: return null
        val wanted = files.filter { shadow.isOn(it) != include && (!include || it.isDirectory || !it.fileType.isBinary) }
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

/**
 * "Exclude / Add to Shadow Typing", for one shortcut: selected files that take part are excluded; if none of them does,
 * they are added.
 */
class ToggleShadowRuleAction : DumbAwareAction() {
    override fun getActionUpdateThread(): ActionUpdateThread = ActionUpdateThread.BGT
    override fun update(e: AnActionEvent) {
        e.presentation.isEnabled = selection(e) != null
    }

    override fun actionPerformed(e: AnActionEvent) {
        val (shadow, files) = selection(e) ?: return
        val on = files.filter { shadow.isOn(it) }
        if (on.isNotEmpty()) shadow.exclude(on)
        else shadow.include(files.filter { it.isDirectory || !it.fileType.isBinary })
    }
}

class ExcludeFromShadowAction : ShadowRuleAction(include = false)
class IncludeInShadowAction : ShadowRuleAction(include = true)

/** "Clear Typed Text": removes what was typed in the copies of the selected files or folders, after asking. */
class ClearShadowCopyAction : DumbAwareAction() {
    override fun getActionUpdateThread(): ActionUpdateThread = ActionUpdateThread.BGT

    private fun targets(e: AnActionEvent): Pair<ShadowProject, List<VirtualFile>>? {
        val (shadow, files) = selection(e) ?: return null
        // A folder stands for every file in it that has a mark
        val wanted = files.flatMap { f ->
            if (f.isDirectory) shadow.statuses.keys.filter { it.startsWith(f.url + "/") }
                .mapNotNull { VirtualFileManager.getInstance().findFileByUrl(it) }
            else listOf(f).filter { shadow.eligible(it) }
        }.distinct()
        return if (wanted.isEmpty()) null else shadow to wanted
    }

    override fun update(e: AnActionEvent) {
        e.presentation.isEnabledAndVisible = targets(e) != null
    }

    override fun actionPerformed(e: AnActionEvent) {
        val (shadow, files) = targets(e) ?: return
        val what = if (files.size == 1) "'${files[0].name}'" else "${files.size} files"
        if (Messages.showYesNoDialog(e.project, "Remove everything typed in the shadow copy of $what? The original stays as it is.",
                "Clear Shadow Copy", "Clear", "Cancel", Messages.getQuestionIcon()) != Messages.YES) return
        shadow.clear(files)
    }
}

/** Opens the folder with this project's shadow copies in the system file manager. */
class OpenShadowFolderAction : DumbAwareAction() {
    override fun getActionUpdateThread(): ActionUpdateThread = ActionUpdateThread.BGT
    override fun update(e: AnActionEvent) {
        e.presentation.isEnabledAndVisible = e.project?.let { ShadowProject.getInstance(it).enabled } == true
    }

    override fun actionPerformed(e: AnActionEvent) {
        val project = e.project ?: return
        val folder = ShadowProject.getInstance(project).storageFolder()
        java.nio.file.Files.createDirectories(folder)
        RevealFileAction.openDirectory(folder)
    }
}

/** "Fill In Imports": a new shadow copy starts with the original's package and import lines. */
class FillImportsToggleAction : DumbAwareToggleAction() {
    override fun getActionUpdateThread(): ActionUpdateThread = ActionUpdateThread.BGT
    override fun isSelected(e: AnActionEvent): Boolean = ShadowSettings.getInstance().state.prefillImports
    override fun setSelected(e: AnActionEvent, state: Boolean) {
        ShadowSettings.getInstance().state.prefillImports = state
        // Open copies get their import lines, or lose them, right away (in every open project)
        ShadowFiles.applyOptionsEverywhere()
    }
}

/** "Ignore File Types...": tick the file types Shadow Typing leaves out. */
class IgnoreFileTypesAction : DumbAwareAction() {
    override fun getActionUpdateThread(): ActionUpdateThread = ActionUpdateThread.BGT
    override fun update(e: AnActionEvent) {
        e.presentation.isEnabledAndVisible = e.project?.let { ShadowProject.getInstance(it).enabled } == true
    }

    override fun actionPerformed(e: AnActionEvent) {
        val project = e.project ?: return
        val shadow = ShadowProject.getInstance(project)
        val counts = com.intellij.openapi.progress.ProgressManager.getInstance().runProcessWithProgressSynchronously<Map<String, Int>, RuntimeException>(
            { shadow.typesInProject() }, "Reading File Types", true, project,
        ) ?: return
        val dialog = IgnoreTypesDialog(project, counts, shadow.ignoredTypes)
        if (dialog.showAndGet()) shadow.setIgnoredTypes(dialog.ignored())
    }
}

private class IgnoreTypesDialog(project: Project, private val counts: Map<String, Int>, ignored: Set<String>) :
    com.intellij.openapi.ui.DialogWrapper(project) {

    private val boxes = (counts.keys + ignored).distinct()
        .sortedWith(compareBy({ -(counts[it] ?: 0) }, { it }))
        .associateWith { type ->
            val n = counts[type] ?: 0
            val label = if (type == ShadowProject.NO_EXTENSION) type else ".$type"
            com.intellij.ui.components.JBCheckBox("$label  ($n file${if (n == 1) "" else "s"})", type in ignored)
        }

    init {
        title = "Ignore File Types"
        init()
    }

    fun ignored(): List<String> = boxes.filterValues { it.isSelected }.keys.toList()

    override fun createCenterPanel(): javax.swing.JComponent {
        val list = javax.swing.JPanel(com.intellij.ui.components.panels.VerticalLayout(4)).apply {
            border = com.intellij.util.ui.JBUI.Borders.empty(4)
            boxes.values.forEach { add(it) }
        }
        return javax.swing.JPanel(java.awt.BorderLayout(0, 8)).apply {
            add(com.intellij.ui.components.JBLabel("Ticked file types are left out: no mark, no shadow copy."), java.awt.BorderLayout.NORTH)
            add(com.intellij.ui.components.JBScrollPane(list).apply {
                preferredSize = com.intellij.util.ui.JBUI.size(360, 360)
            }, java.awt.BorderLayout.CENTER)
        }
    }
}

// ---- Project view marks -------------------------------------------------------------------------------------------

/** A red cross or a green tick, and how much is typed, after each file while Shadow Typing is on. */
class ShadowNodeDecorator : ProjectViewNodeDecorator {
    override fun decorate(node: ProjectViewNode<*>, data: PresentationData) {
        val project = node.project ?: return
        if (project.isDisposed) return
        val shadow = ShadowProject.getInstance(project)
        if (!shadow.enabled) return
        val file = fileOf(node) ?: return
        if (file.isDirectory || !shadow.eligible(file)) return
        if (data.coloredText.isEmpty()) data.addText(data.presentableText ?: file.name, SimpleTextAttributes.REGULAR_ATTRIBUTES)
        val status = shadow.statuses[file.url]
        if (status?.done == true) {
            data.addText("  ✓", DONE)
            data.addText(" 100%", SimpleTextAttributes.GRAYED_ATTRIBUTES)
        } else {
            data.addText("  ✗", TODO)
            data.addText(" ${status?.percent ?: 0}%", SimpleTextAttributes.GRAYED_ATTRIBUTES)
        }
    }

    /**
     * The file a node stands for. A file that holds a single class is shown as that class, which has no file of its own;
     * classes listed under an expanded file node are left alone so a file is marked once.
     */
    private fun fileOf(node: ProjectViewNode<*>): VirtualFile? {
        node.virtualFile?.let { return it }
        val element = node.value as? PsiElement ?: return null
        if ((node.parent?.value as? PsiElement) is PsiFile) return null
        return ReadAction.compute<VirtualFile?, RuntimeException> {
            if (!element.isValid || element.parent !is PsiFile) null else element.containingFile?.virtualFile
        }
    }

    private companion object {
        val DONE = SimpleTextAttributes(SimpleTextAttributes.STYLE_BOLD, JBColor(0x2E8B57, 0x5FB865))
        val TODO = SimpleTextAttributes(SimpleTextAttributes.STYLE_BOLD, JBColor(0xD64541, 0xE06C6C))
    }
}

/** Reads the marks again when a project opens with Shadow Typing on, and removes copies that are no longer needed. */
class ShadowStartup : ProjectActivity {
    override suspend fun execute(project: Project) {
        ShadowProject.removeCopiesOfMissingProjects()
        com.intellij.openapi.application.ApplicationManager.getApplication().invokeLater { ShadowShortcutsPanel.joinPairShortcuts() }
        val shadow = ShadowProject.getInstance(project)
        shadow.rememberLocation()
        if (shadow.enabled) shadow.rescan()
    }
}

// ---- settings -----------------------------------------------------------------------------------------------------

/** Settings | Tools | Shadow Typing. */
class ShadowConfigurable : BoundConfigurable("Shadow Typing") {
    private val data get() = ShadowSettings.getInstance().state

    override fun createPanel() = panel {
        row("Folder for shadow copies:") {
            textField().bindText({ data.storageDir }, { data.storageDir = it.trim() }).align(AlignX.FILL)
                .comment("Empty: ${ShadowSettings.defaultStorage()}. Always outside your projects, so version control never " +
                    "sees the copies. Copies of deleted files and of projects no longer on disk are removed automatically.")
        }
        row { checkBox("Start new shadow copies with the package and import lines").bindSelected({ data.prefillImports }, { data.prefillImports = it }) }
        row { checkBox("Start new shadow copies with the comment lines").bindSelected({ data.prefillComments }, { data.prefillComments = it }) }
        group("Shortcuts") {
            row { cell(ShadowShortcutsPanel().also { shortcuts = it }).align(AlignX.FILL) }
        }
    }

    private var shortcuts: ShadowShortcutsPanel? = null

    override fun isModified(): Boolean = super.isModified() || shortcuts?.isModified() == true

    override fun reset() {
        super.reset()
        shortcuts?.reset()
    }

    override fun disposeUIResources() {
        super.disposeUIResources()
        shortcuts = null
    }

    override fun apply() {
        super.apply()
        shortcuts?.apply()
        // The fill options may have changed: open copies follow at once
        ShadowFiles.applyOptionsEverywhere()
        // Another folder: the marks of every open project are read again
        ProjectManager.getInstance().openProjects.forEach { p -> ShadowProject.getInstance(p).takeIf { it.enabled }?.rescan() }
    }
}

/** Opens Settings | Tools | Shadow Typing. */
class ShadowSettingsAction : DumbAwareAction() {
    override fun getActionUpdateThread(): ActionUpdateThread = ActionUpdateThread.BGT
    override fun actionPerformed(e: AnActionEvent) {
        ShowSettingsUtil.getInstance().showSettingsDialog(e.project, ShadowConfigurable::class.java)
    }
}

/** "Continue Where I Stopped": opens the shadow copy last typed in, with the caret where typing stopped. */
class ContinueShadowTypingAction : DumbAwareAction() {
    override fun getActionUpdateThread(): ActionUpdateThread = ActionUpdateThread.BGT
    override fun update(e: AnActionEvent) {
        val shadow = e.project?.let { ShadowProject.getInstance(it) }
        e.presentation.isEnabled = shadow != null && shadow.enabled && shadow.lastPlace() != null
    }

    override fun actionPerformed(e: AnActionEvent) {
        e.project?.let { ShadowProject.getInstance(it).continueTyping() }
    }
}

/** "Delete All Typed Text": removes the shadow copies of every project, after asking. */
class DeleteAllShadowCopiesAction : DumbAwareAction() {
    override fun getActionUpdateThread(): ActionUpdateThread = ActionUpdateThread.BGT

    override fun actionPerformed(e: AnActionEvent) {
        val answer = Messages.showYesNoDialog(
            e.project,
            "Remove everything typed in every shadow copy, in all projects? This can't be undone. The original files stay as they are.",
            "Delete All Typed Text", "Delete All", "Cancel", Messages.getWarningIcon(),
        )
        if (answer == Messages.YES) ShadowProject.deleteAllCopies()
    }
}

/** "Fill In Comments": new shadow copies start with their comment lines typed, as with the imports. */
class FillCommentsToggleAction : DumbAwareToggleAction() {
    override fun getActionUpdateThread(): ActionUpdateThread = ActionUpdateThread.BGT
    override fun isSelected(e: AnActionEvent): Boolean = ShadowSettings.getInstance().state.prefillComments
    override fun setSelected(e: AnActionEvent, state: Boolean) {
        ShadowSettings.getInstance().state.prefillComments = state
        // Open copies get their comment lines, or lose them, right away (in every open project)
        ShadowFiles.applyOptionsEverywhere()
    }
}

/**
 * "Previous Mistake" / "Next Mistake": from the caret to the first mistake of the previous or next line that has one.
 * With no mistakes, to the first or the last place still to type. The arrows on the bar above a shadow copy; they can
 * have shortcuts too. Greyed out only when everything is typed right.
 */
abstract class ShadowMistakeAction(private val forward: Boolean) : DumbAwareAction() {
    override fun getActionUpdateThread(): ActionUpdateThread = ActionUpdateThread.EDT
    override fun update(e: AnActionEvent) {
        val session = ShadowSession.of(e.getData(com.intellij.openapi.actionSystem.CommonDataKeys.EDITOR))
        e.presentation.isVisible = session != null || e.place == ShadowSession.BAR_PLACE
        val mistakes = (session?.mistakeCount ?: 0) > 0
        e.presentation.isEnabled = session != null && (mistakes || !session.complete)
        // With no mistakes the arrows go to the first and the last place still to type
        e.presentation.text = when {
            mistakes || session == null -> if (forward) "Next Mistake" else "Previous Mistake"
            forward -> "Last Place Still to Type"
            else -> "First Place Still to Type"
        }
    }

    override fun actionPerformed(e: AnActionEvent) {
        ShadowSession.of(e.getData(com.intellij.openapi.actionSystem.CommonDataKeys.EDITOR))?.jumpToMistake(forward)
    }
}

class PreviousShadowMistakeAction : ShadowMistakeAction(forward = false)
class NextShadowMistakeAction : ShadowMistakeAction(forward = true)
