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
import com.intellij.openapi.progress.ProcessCanceledException
import com.intellij.openapi.progress.ProgressIndicator
import com.intellij.openapi.progress.ProgressManager
import com.intellij.openapi.progress.Task
import com.intellij.openapi.project.Project
import com.intellij.openapi.roots.ProjectFileIndex
import com.intellij.openapi.util.text.StringUtil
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

        /** File types left out, as lower-case extensions ("xml", "md"); [NO_EXTENSION] for files without one. */
        @JvmField var ignoredTypes: MutableList<String> = ArrayList()

        /** The file last typed in, and where the caret was in its shadow copy: for "Continue Where I Stopped". */
        @JvmField var lastFile: String = ""
        @JvmField var lastOffset: Int = 0
    }

    /** How far a file is retyped; [done] when the shadow copy is exactly the original. */
    data class Status(val percent: Int, val done: Boolean)

    private var data = Data()

    /** File URL → status, filled by [rescan] and kept up to date while typing. */
    val statuses = ConcurrentHashMap<String, Status>()

    private val refreshAlarm = Alarm(Alarm.ThreadToUse.SWING_THREAD, this)
    private val listeners = java.util.concurrent.CopyOnWriteArrayList<() -> Unit>()

    /** Called on the UI thread when Shadow Typing is turned on or off or the marks change. */
    fun addListener(listener: () -> Unit) {
        listeners += listener
    }

    fun removeListener(listener: () -> Unit) {
        listeners -= listener
    }

    init {
        // Commits, reverts and edits change which files count as changed
        project.messageBus.connect(this).subscribe(com.intellij.openapi.vcs.changes.ChangeListListener.TOPIC,
            object : com.intellij.openapi.vcs.changes.ChangeListListener {
                override fun changeListUpdateDone() {
                    if (ShadowGit.enabled) scheduleViewRefresh()
                }
            })
        project.messageBus.connect(this).subscribe(com.intellij.openapi.fileEditor.FileEditorManagerListener.FILE_EDITOR_MANAGER,
            object : com.intellij.openapi.fileEditor.FileEditorManagerListener {
                override fun selectionChanged(event: com.intellij.openapi.fileEditor.FileEditorManagerEvent) {
                    val copy = event.newFile ?: return
                    val original = ShadowFiles.originalOf(copy) ?: return
                    ApplicationManager.getApplication().invokeLater({ ShadowFiles.syncOptions(project, original, copy) }, ModalityState.nonModal())
                }
            })
    }

    /** The lists of the tool window show again what they should (after "Changed Files Only" is switched). */
    fun viewsChanged() = scheduleViewRefresh()

    override fun getState(): Data = data
    override fun loadState(state: Data) {
        data = state
    }

    /** Set when the project is closed, or the plugin updated or turned off while the project stays open. */
    @Volatile
    private var disposed = false

    override fun dispose() {
        disposed = true
    }

    private val gone: Boolean get() = disposed || project.isDisposed

    var enabled: Boolean
        get() = data.enabled
        set(value) {
            if (data.enabled == value) return
            data.enabled = value
            if (!value) ApplicationManager.getApplication().invokeLater({ if (!project.isDisposed) ShadowFiles.closeAll(project) }, ModalityState.nonModal())
            rescan()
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
        // IDE settings files are not code to learn
        if ("/.idea/" in file.path) return false
        val inProject = ReadAction.compute<Boolean, RuntimeException> {
            val index = ProjectFileIndex.getInstance(project)
            !project.isDisposed && index.isInContent(file) && !index.isInLibrary(file) && !index.isExcluded(file)
        }
        if (!inProject) return false
        val rule = rule(file)
        if (rule == false || (rule == null && typeOf(file) in data.ignoredTypes)) return false
        // Every text file of the project; images, archives and other binary files have nothing to type
        return !file.fileType.isBinary && file.length <= MAX_FILE_SIZE
    }

    /** The type of [file] as the ignore list knows it: its extension, or [NO_EXTENSION]. */
    fun typeOf(file: VirtualFile): String = file.extension?.lowercase()?.takeIf { it.isNotEmpty() } ?: NO_EXTENSION

    val ignoredTypes: Set<String> get() = data.ignoredTypes.toSet()

    fun setIgnoredTypes(types: Collection<String>) {
        data.ignoredTypes = types.sorted().toMutableList()
        rescan()
    }

    /** Every text file type of the project with how many files have it (ignored ones included), for the dialog. */
    fun typesInProject(): Map<String, Int> {
        val counts = HashMap<String, Int>()
        ReadAction.run<RuntimeException> {
            val index = ProjectFileIndex.getInstance(project)
            index.iterateContent { f ->
                if (!f.isDirectory && "/.idea/" !in f.path && !index.isExcluded(f) && !f.fileType.isBinary) {
                    counts.merge(typeOf(f), 1, Int::plus)
                }
                true
            }
        }
        return counts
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
            // A file inside an excluded folder can be added back on its own
            if (!f.isDirectory && !eligible(f) && url !in data.included) data.included += url
        }
        changed()
    }

    private fun changed() {
        rescan()
    }

    // ---- shadow copies --------------------------------------------------------------------------------------------

    /** The folder with this project's shadow copies. */
    fun storageFolder(): Path = projectFolder()

    /** Notes where the project lives, so its copies can be removed once it is no longer on disk. */
    fun rememberLocation() {
        val base = project.basePath ?: return
        try {
            val folder = projectFolder()
            Files.createDirectories(folder)
            Files.writeString(folder.resolve(LOCATION_FILE), base)
        } catch (_: Exception) {
        }
    }

    /** Removes copies whose original file no longer exists (deleted or renamed). */
    private fun removeCopiesOfMissingFiles(roots: List<VirtualFile>) {
        val folder = projectFolder()
        if (!Files.isDirectory(folder)) return
        val byName = roots.groupBy { it.name }
        Files.list(folder).use { tops ->
            for (top in tops.toList()) {
                if (!Files.isDirectory(top)) continue
                val candidates = byName[top.fileName.toString()] ?: continue
                Files.walk(top).use { files ->
                    files.filter { Files.isRegularFile(it) && it.fileName.toString().endsWith(SUFFIX) }.toList().forEach { copy ->
                        val relative = top.relativize(copy).toString().replace('\\', '/').removeSuffix(SUFFIX)
                        val exists = candidates.any { root -> Files.exists(Path.of(root.path).resolve(relative)) }
                        if (!exists) Files.deleteIfExists(copy)
                    }
                }
            }
        }
    }

    private fun projectFolder(): Path {
        val name = project.name.replace(Regex("[^A-Za-z0-9._-]+"), "_")
        return ShadowSettings.getInstance().storageRoot.resolve("$name-${project.locationHash}")
    }

    /**
     * The outermost content root holding [file]: the folder of the whole project (`easy-snippets`), not the folder of a
     * source set inside it (`src/main`), which Gradle projects also register as a content root.
     */
    fun topRoot(file: VirtualFile): VirtualFile? = ReadAction.compute<VirtualFile?, RuntimeException> {
        val index = ProjectFileIndex.getInstance(project)
        var root = index.getContentRootForFile(file) ?: return@compute null
        while (true) {
            val up = root.parent?.let { index.getContentRootForFile(it) } ?: break
            root = up
        }
        root
    }

    /** Where the shadow copy of [file] lives: `<storage>/<project>/<project folder>/<path>.shadow.txt`. */
    fun shadowPath(file: VirtualFile): Path? {
        val root = topRoot(file) ?: return null
        val relative = VfsUtilCore.getRelativePath(file, root) ?: return null
        return projectFolder().resolve(root.name).resolve(relative + SUFFIX)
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

    /** Removes everything typed in the copies of [files]; open shadow tabs start again. */
    fun clear(files: List<VirtualFile>) {
        for (f in files) {
            shadowPath(f)?.let { Files.deleteIfExists(it) }
            statuses.remove(f.url)
        }
        ShadowFiles.restart(project, files)
        rescan()
    }

    private val orders = ConcurrentHashMap<String, Pair<Long, Int?>>()

    /**
     * The place a file asks for in the flat list of a folder: the number of a comment like "// file:3" (or "# file:3",
     * "-- file:3", ...) anywhere in it, or null without one. Read again only when the file has changed.
     */
    fun order(file: VirtualFile): Int? {
        val stamp = FileDocumentManager.getInstance().getCachedDocument(file)?.modificationStamp ?: file.modificationStamp
        orders[file.url]?.let { if (it.first == stamp) return it.second }
        val number = try {
            ORDER_COMMENT.find(targetText(file))?.groupValues?.get(1)?.toIntOrNull()
        } catch (_: Exception) {
            null
        }
        orders[file.url] = stamp to number
        return number
    }

    /** Called at every key typed in a shadow copy. */
    fun rememberPlace(file: VirtualFile, offset: Int) {
        data.lastFile = file.url
        data.lastOffset = offset
    }

    /** The file last typed in and the caret's place in its copy, when that file is still there and still counted. */
    fun lastPlace(): Pair<VirtualFile, Int>? {
        if (data.lastFile.isEmpty()) return null
        val file = com.intellij.openapi.vfs.VirtualFileManager.getInstance().findFileByUrl(data.lastFile) ?: return null
        return if (file.isValid && !file.isDirectory) file to data.lastOffset else null
    }

    /** Opens the shadow copy last typed in, with the caret where typing stopped. False when there is none. */
    fun continueTyping(): Boolean {
        val (file, offset) = lastPlace() ?: return false
        ShadowFiles.open(project, file, offset)
        return true
    }

    /** After every copy on disk was deleted: this project starts from nothing. */
    private fun forgetEverything() {
        data.lastFile = ""
        data.lastOffset = 0
        statuses.clear()
        ShadowFiles.restart(project, ShadowFiles.openCopies(project).map { it.first })
        rememberLocation()
        rescan()
    }

    /** Opens the shadow copy of [file] in its own tab. */
    fun openShadow(file: VirtualFile) = ShadowFiles.open(project, file)

    private fun computeStatus(file: VirtualFile): Status {
        val target = targetText(file)
        val result = ShadowDiff.compare(readShadow(file), target)
        return Status(result.percent, result.done)
    }

    /** Called while typing: updates the mark of [file] in the Project view a moment later. */
    fun update(file: VirtualFile, status: Status) {
        if (statuses.put(file.url, status) != status) scheduleViewRefresh()
    }

    // ---- scanning -------------------------------------------------------------------------------------------------

    /** Reads the state of every file of the project in the background, then redraws the Project view. */
    fun rescan() {
        if (gone) return
        if (!data.enabled) {
            statuses.clear()
            scheduleViewRefresh()
            return
        }
        ProgressManager.getInstance().run(object : Task.Backgroundable(project, "Shadow Typing: scanning the project", true) {
            override fun run(indicator: ProgressIndicator) {
                val files = ArrayList<VirtualFile>()
                val roots = ReadAction.compute<List<VirtualFile>, RuntimeException> {
                    com.intellij.openapi.roots.ProjectRootManager.getInstance(project).contentRoots.mapNotNull { topRoot(it) }.distinct()
                }
                try {
                    removeCopiesOfMissingFiles(roots)
                } catch (e: ProcessCanceledException) {
                    throw e
                } catch (_: Exception) {
                }
                ReadAction.run<RuntimeException> {
                    ProjectFileIndex.getInstance(project).iterateContent { f ->
                        stopIfGone(indicator)
                        if (!f.isDirectory && eligible(f)) files += f
                        true
                    }
                }
                val found = HashMap<String, Status>()
                files.forEachIndexed { i, f ->
                    stopIfGone(indicator)
                    indicator.fraction = i.toDouble() / files.size.coerceAtLeast(1)
                    indicator.text2 = f.name
                    try {
                        found[f.url] = computeStatus(f)
                    } catch (e: ProcessCanceledException) {
                        throw e
                    } catch (_: Exception) {
                        // An unreadable file just shows as not done
                    }
                }
                stopIfGone(indicator)
                statuses.clear()
                statuses.putAll(found)
                scheduleViewRefresh()
            }

            /** The scan ends quietly when it is cancelled, and when what it is for is no longer there. */
            private fun stopIfGone(indicator: ProgressIndicator) {
                indicator.checkCanceled()
                if (gone) throw ProcessCanceledException()
            }
        })
    }

    /**
     * Redraws the marks a moment later. Always arranged on the UI thread, where this service is also disposed: so the
     * project can't be closed between the check and the request (an alarm that is disposed reports an error).
     */
    private fun scheduleViewRefresh() {
        val app = ApplicationManager.getApplication()
        if (!app.isDispatchThread) {
            app.invokeLater({ scheduleViewRefresh() }, ModalityState.nonModal()) { gone }
            return
        }
        if (gone || refreshAlarm.isDisposed) return
        refreshAlarm.cancelAllRequests()
        refreshAlarm.addRequest({
            if (!gone) {
                ProjectView.getInstance(project).refresh()
                listeners.forEach { it() }
            }
        }, 300)
    }

    companion object {
        const val NO_EXTENSION = "(no extension)"
        private const val SUFFIX = ".shadow.txt"
        private const val LOCATION_FILE = "project-location.txt"

        /** Removes the copies of projects that are no longer on disk (their folder was deleted or moved). */
        /**
         * Deletes every shadow copy of every project. Only the plugin's own files are deleted (the storage folder may
         * be one the user chose, with other things in it), then the folders left empty.
         */
        fun deleteAllCopies() {
            val root = ShadowSettings.getInstance().storageRoot
            if (Files.isDirectory(root)) {
                try {
                    val all = Files.walk(root).use { it.sorted(Comparator.reverseOrder()).toList() }
                    for (path in all) {
                        val name = path.fileName?.toString() ?: continue
                        try {
                            if (Files.isDirectory(path)) {
                                if (path != root && Files.list(path).use { !it.findAny().isPresent }) Files.delete(path)
                            } else if (name.endsWith(".shadow.txt") || name == "project-location.txt") Files.delete(path)
                        } catch (_: Exception) {
                            // In use: stays until next time
                        }
                    }
                } catch (_: Exception) {
                }
            }
            for (project in com.intellij.openapi.project.ProjectManager.getInstance().openProjects) {
                if (!project.isDisposed) getInstance(project).forgetEverything()
            }
        }

        /** A comment sign, then "file:" and a number. */
        private val ORDER_COMMENT = Regex("""(?://|#|--|/\*|\*|<!--|;|%)\s*file\s*:\s*(\d+)""", RegexOption.IGNORE_CASE)

        fun removeCopiesOfMissingProjects() {
            val root = ShadowSettings.getInstance().storageRoot
            if (!Files.isDirectory(root)) return
            try {
                Files.list(root).use { folders ->
                    for (folder in folders.toList()) {
                        val location = folder.resolve(LOCATION_FILE)
                        if (!Files.isRegularFile(location)) continue
                        val projectPath = Files.readString(location).trim()
                        if (projectPath.isNotEmpty() && !Files.exists(Path.of(projectPath))) {
                            com.intellij.openapi.util.io.NioFiles.deleteRecursively(folder)
                        }
                    }
                }
            } catch (_: Exception) {
                // Tried again at the next start
            }
        }

        /** Bigger files are left out: retyping them is not the point, and they would slow the scan. */
        const val MAX_FILE_SIZE = 1_000_000L

        fun getInstance(project: Project): ShadowProject = project.service()
    }
}
