package io.github.khorkovenko.shadowtyping

import com.intellij.ide.projectView.ProjectView
import com.intellij.openapi.Disposable
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.application.ModalityState
import com.intellij.openapi.application.ReadAction
import com.intellij.openapi.components.PersistentStateComponent
import com.intellij.openapi.components.Service
import com.intellij.openapi.components.State
import com.intellij.openapi.components.Storage
import com.intellij.openapi.components.StoragePathMacros
import com.intellij.openapi.components.service
import com.intellij.openapi.fileEditor.FileDocumentManager
import com.intellij.openapi.fileEditor.FileEditorManager
import com.intellij.openapi.progress.ProgressIndicator
import com.intellij.openapi.progress.ProgressManager
import com.intellij.openapi.progress.Task
import com.intellij.openapi.project.Project
import com.intellij.openapi.roots.ProjectFileIndex
import com.intellij.openapi.util.text.StringUtil
import com.intellij.openapi.vfs.LocalFileSystem
import com.intellij.openapi.vfs.VfsUtilCore
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.util.Alarm
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.ConcurrentHashMap

/**
 * Shadow Typing for one project: whether it is on, which files are left out or added by hand, and how far each
 * file has been retyped. The shadow copy of a project file is a plain text file in [ShadowSettings.storageRoot],
 * so nothing is ever written into the project.
 */
@Service(Service.Level.PROJECT)
@State(name = "ShadowTypingProject", storages = [Storage(StoragePathMacros.WORKSPACE_FILE)])
class ShadowProject(private val project: Project) : PersistentStateComponent<ShadowProject.Data>, Disposable {

    class Data {
        @JvmField var enabled: Boolean = false

        /** URLs of files and folders excluded from Shadow Typing (a folder covers everything in it). */
        @JvmField var excluded: MutableList<String> = ArrayList()

        /** URLs of files added by hand, even if their extension is not in the list. */
        @JvmField var included: MutableList<String> = ArrayList()
    }

    /** How far a file is retyped; [done] when the shadow copy is exactly the original. */
    data class Status(val percent: Int, val done: Boolean)

    private var data = Data()

    /** File URL → status, filled by [rescan] and kept up to date while typing. */
    val statuses = ConcurrentHashMap<String, Status>()

    private val refreshAlarm = Alarm(Alarm.ThreadToUse.SWING_THREAD, this)

    override fun getState(): Data = data
    override fun loadState(state: Data) {
        data = state
    }

    override fun dispose() {}

    var enabled: Boolean
        get() = data.enabled
        set(value) {
            if (data.enabled == value) return
            data.enabled = value
            rescan()
            reopenEditors()
        }

    // ---- which files take part ------------------------------------------------------------------------------------

    /** The include/exclude rule nearest to [file] (the file itself, then its folders), or null when there is none. */
    private fun rule(file: VirtualFile): Boolean? {
        var f: VirtualFile? = file
        while (f != null) {
            if (f.url in data.included) return true
            if (f.url in data.excluded) return false
            f = f.parent
        }
        return null
    }

    /** True for files of the project itself (not libraries, not excluded folders) that Shadow Typing covers. */
    fun eligible(file: VirtualFile): Boolean {
        if (file.isDirectory || !file.isValid || !file.isInLocalFileSystem) return false
        val inProject = ReadAction.compute<Boolean, RuntimeException> {
            val index = ProjectFileIndex.getInstance(project)
            !project.isDisposed && index.isInContent(file) && !index.isInLibrary(file) && !index.isExcluded(file)
        }
        if (!inProject) return false
        return rule(file) ?: (file.extension?.lowercase() in ShadowSettings.getInstance().extensionSet)
    }

    /** Whether a selected file or folder is currently part of Shadow Typing, for the menu. */
    fun isOn(file: VirtualFile): Boolean = if (file.isDirectory) rule(file) != false else eligible(file)

    fun exclude(files: List<VirtualFile>) {
        for (f in files) {
            val url = f.url
            data.included.removeAll { it == url || it.startsWith("$url/") }
            if (f.isDirectory) data.excluded.removeAll { it.startsWith("$url/") }
            if (url !in data.excluded) data.excluded += url
        }
        changed()
    }

    fun include(files: List<VirtualFile>) {
        for (f in files) {
            val url = f.url
            data.excluded.removeAll { it == url || it.startsWith("$url/") }
            // A folder comes back with its usual files; a file is added even if its extension is not in the list
            if (!f.isDirectory && rule(f) != true && !eligible(f) && url !in data.included) data.included += url
        }
        changed()
    }

    private fun changed() {
        rescan()
        reopenEditors()
    }

    // ---- shadow copies --------------------------------------------------------------------------------------------

    private fun projectFolder(): Path {
        val name = project.name.replace(Regex("[^A-Za-z0-9._-]+"), "_")
        return ShadowSettings.getInstance().storageRoot.resolve("$name-${project.locationHash}")
    }

    /** Where the shadow copy of [file] lives: `<storage>/<project>/<content root>/<path>.shadow.txt`. */
    fun shadowPath(file: VirtualFile): Path? {
        val root = ReadAction.compute<VirtualFile?, RuntimeException> {
            ProjectFileIndex.getInstance(project).getContentRootForFile(file)
        } ?: return null
        val relative = VfsUtilCore.getRelativePath(file, root) ?: return null
        return projectFolder().resolve(root.name).resolve("$relative.shadow.txt")
    }

    /** The text to retype, with `\n` line breaks. */
    fun targetText(file: VirtualFile): String {
        val text = ReadAction.compute<String, RuntimeException> {
            FileDocumentManager.getInstance().getCachedDocument(file)?.text ?: VfsUtilCore.loadText(file)
        }
        return StringUtil.convertLineSeparators(text)
    }

    private fun readShadow(file: VirtualFile): String {
        val path = shadowPath(file) ?: return ""
        return if (Files.isRegularFile(path)) StringUtil.convertLineSeparators(Files.readString(path)) else ""
    }

    /**
     * The shadow copy of [file] as a file the IDE can open, created when missing. When the original changed since,
     * the copy is cut back to the part that still matches.
     */
    fun shadowFile(file: VirtualFile, target: String): VirtualFile? {
        val path = shadowPath(file) ?: return null
        Files.createDirectories(path.parent)
        val typed = if (Files.isRegularFile(path)) StringUtil.convertLineSeparators(Files.readString(path)) else null
        val kept = when {
            typed == null -> ""
            target.startsWith(typed) -> null
            else -> typed.substring(0, StringUtil.commonPrefixLength(typed, target))
        }
        if (kept != null) Files.writeString(path, kept)
        return LocalFileSystem.getInstance().refreshAndFindFileByNioFile(path)
    }

    fun status(typed: Int, target: String, done: Boolean): Status =
        Status(if (target.isEmpty()) 100 else (typed * 100L / target.length).toInt().coerceIn(0, 100), done)

    private fun computeStatus(file: VirtualFile): Status {
        val target = targetText(file)
        val typed = readShadow(file)
        val common = StringUtil.commonPrefixLength(typed, target)
        return status(common, target, typed == target)
    }

    /** Called while typing: updates the mark of [file] in the Project view a moment later. */
    fun update(file: VirtualFile, status: Status) {
        if (statuses.put(file.url, status) != status) scheduleViewRefresh()
    }

    // ---- scanning -------------------------------------------------------------------------------------------------

    /** Reads the state of every file of the project in the background, then redraws the Project view. */
    fun rescan() {
        if (!data.enabled) {
            statuses.clear()
            scheduleViewRefresh()
            return
        }
        ProgressManager.getInstance().run(object : Task.Backgroundable(project, "Shadow Typing: scanning the project", true) {
            override fun run(indicator: ProgressIndicator) {
                val files = ArrayList<VirtualFile>()
                ReadAction.run<RuntimeException> {
                    ProjectFileIndex.getInstance(project).iterateContent { f ->
                        indicator.checkCanceled()
                        if (!f.isDirectory && eligible(f)) files += f
                        true
                    }
                }
                val found = HashMap<String, Status>()
                files.forEachIndexed { i, f ->
                    indicator.checkCanceled()
                    indicator.fraction = i.toDouble() / files.size.coerceAtLeast(1)
                    indicator.text2 = f.name
                    try {
                        found[f.url] = computeStatus(f)
                    } catch (_: Exception) {
                        // An unreadable file just shows as not done
                    }
                }
                statuses.clear()
                statuses.putAll(found)
                scheduleViewRefresh()
            }
        })
    }

    private fun scheduleViewRefresh() {
        refreshAlarm.cancelAllRequests()
        refreshAlarm.addRequest({ if (!project.isDisposed) ProjectView.getInstance(project).refresh() }, 300)
    }

    /** Open files switch between the shadow editor and the usual one when Shadow Typing is turned on or off. */
    private fun reopenEditors() {
        ApplicationManager.getApplication().invokeLater({
            if (project.isDisposed) return@invokeLater
            val manager = FileEditorManager.getInstance(project)
            val files = manager.openFiles.filter { f ->
                val hasShadow = manager.getAllEditors(f).any { it is ShadowFileEditor }
                hasShadow != (data.enabled && eligible(f))
            }
            val selected = manager.selectedFiles.firstOrNull()
            files.forEach { manager.closeFile(it) }
            files.forEach { manager.openFile(it, it == selected) }
        }, ModalityState.nonModal())
    }

    companion object {
        fun getInstance(project: Project): ShadowProject = project.service()
    }
}
