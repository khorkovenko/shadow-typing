package io.github.khorkovenko.shadowtyping

import com.intellij.diff.comparison.ComparisonManager
import com.intellij.diff.comparison.ComparisonPolicy
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.diagnostic.logger
import com.intellij.openapi.progress.DumbProgressIndicator
import com.intellij.openapi.progress.ProgressManager
import com.intellij.openapi.project.Project
import com.intellij.openapi.util.text.StringUtil
import com.intellij.openapi.vcs.changes.ChangeListManager
import com.intellij.openapi.vcs.changes.ContentRevision
import com.intellij.openapi.vfs.VirtualFile
import java.util.concurrent.ConcurrentHashMap

/**
 * "Changed Files Only": what Git (or any VCS of the project) sees as changed and not committed yet.
 * Only those files are listed, and in their shadow copies only the changed lines are left to type.
 */
object ShadowGit {
    private val LOG = logger<ShadowGit>()

    /** The text of a file in the last commit, by file URL and revision. */
    private val bases = ConcurrentHashMap<String, String>()

    val enabled: Boolean get() = ShadowSettings.getInstance().state.changedOnly

    /** Modified, added or moved, or a new file not added to Git yet. */
    fun isChanged(project: Project, file: VirtualFile): Boolean = try {
        val changes = ChangeListManager.getInstance(project)
        changes.getChange(file) != null || changes.isUnversioned(file)
    } catch (e: Throwable) {
        false
    }

    /**
     * The lines of [target] (the file as it is now) that differ from the last commit. Null when every line counts as
     * changed: a new file, or one whose committed text cannot be read.
     */
    fun changedLines(project: Project, file: VirtualFile, target: String): Set<Int>? = try {
        val changes = ChangeListManager.getInstance(project)
        val change = changes.getChange(file)
        when {
            change == null -> if (changes.isUnversioned(file)) null else emptySet()
            change.beforeRevision == null -> null
            else -> base(project, file, change.beforeRevision!!)?.let { base ->
                val fragments = ComparisonManager.getInstance()
                    .compareLines(base, target, ComparisonPolicy.DEFAULT, DumbProgressIndicator.INSTANCE)
                fragments.flatMapTo(HashSet()) { it.startLine2 until it.endLine2 }
            }
        }
    } catch (e: Throwable) {
        LOG.info("Shadow Typing: cannot read the Git changes of ${file.path}", e)
        null
    }

    /** The committed text, read once per revision. Reading it may run Git, so the UI thread waits with a progress bar. */
    private fun base(project: Project, file: VirtualFile, revision: ContentRevision): String? {
        val key = file.url + "@" + revision.revisionNumber.asString()
        bases[key]?.let { return it }
        val app = ApplicationManager.getApplication()
        val text = if (app.isDispatchThread && !app.isWriteAccessAllowed) {
            ProgressManager.getInstance().runProcessWithProgressSynchronously<String?, Exception>(
                { revision.content }, "Reading Git Changes", true, project,
            )
        } else {
            revision.content
        } ?: return null
        if (bases.size > 500) bases.clear()
        return StringUtil.convertLineSeparators(text).also { bases[key] = it }
    }
}

/** "Changed Files Only": list only files changed since the last commit, and type only their changed lines. */
class ChangedOnlyToggleAction : com.intellij.openapi.project.DumbAwareToggleAction() {
    override fun getActionUpdateThread() = com.intellij.openapi.actionSystem.ActionUpdateThread.BGT
    override fun isSelected(e: com.intellij.openapi.actionSystem.AnActionEvent): Boolean = ShadowGit.enabled
    override fun setSelected(e: com.intellij.openapi.actionSystem.AnActionEvent, state: Boolean) {
        ShadowSettings.getInstance().state.changedOnly = state
        for (project in com.intellij.openapi.project.ProjectManager.getInstance().openProjects) {
            ShadowProject.getInstance(project).viewsChanged()
        }
        // Open copies get their unchanged lines typed, or lose them, right away
        e.project?.let { ShadowFiles.applyOptions(it, changedOnlySwitched = true) }
    }
}
