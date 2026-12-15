package io.github.khorkovenko.shadowtyping

import com.intellij.icons.AllIcons
import com.intellij.openapi.Disposable
import com.intellij.openapi.actionSystem.ActionManager
import com.intellij.openapi.actionSystem.CommonDataKeys
import com.intellij.openapi.actionSystem.DataSink
import com.intellij.openapi.actionSystem.DefaultActionGroup
import com.intellij.openapi.actionSystem.Separator
import com.intellij.openapi.actionSystem.UiDataProvider
import com.intellij.openapi.project.DumbAware
import com.intellij.openapi.project.Project
import com.intellij.openapi.roots.ProjectFileIndex
import com.intellij.openapi.ui.SimpleToolWindowPanel
import com.intellij.openapi.util.Disposer
import com.intellij.openapi.vfs.VfsUtilCore
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.openapi.vfs.VirtualFileManager
import com.intellij.openapi.wm.ToolWindow
import com.intellij.openapi.wm.ToolWindowFactory
import com.intellij.ui.ColoredTreeCellRenderer
import com.intellij.ui.JBColor
import com.intellij.ui.PopupHandler
import com.intellij.ui.ScrollPaneFactory
import com.intellij.ui.SimpleTextAttributes
import com.intellij.ui.components.JBLabel
import com.intellij.ui.treeStructure.Tree
import com.intellij.util.ui.JBUI
import com.intellij.util.ui.UIUtil
import java.awt.BorderLayout
import java.awt.event.KeyAdapter
import java.awt.event.KeyEvent
import java.awt.event.MouseAdapter
import java.awt.event.MouseEvent
import javax.swing.JPanel
import javax.swing.JTree
import javax.swing.tree.DefaultMutableTreeNode
import javax.swing.tree.DefaultTreeModel
import javax.swing.tree.TreePath
import javax.swing.tree.TreeSelectionModel

private const val TOOLBAR_PLACE = "ShadowTyping.ToolWindow"

/** The Shadow Typing tool window: on/off and the other actions on top, the project's files as a tree below. */
class ShadowToolWindowFactory : ToolWindowFactory, DumbAware {
    override fun createToolWindowContent(project: Project, toolWindow: ToolWindow) {
        val panel = ShadowToolWindowPanel(project, toolWindow)
        val content = toolWindow.contentManager.factory.createContent(panel, "Files", false)
        content.isCloseable = false
        Disposer.register(content, panel)
        toolWindow.contentManager.addContent(content)
    }
}

private class ShadowToolWindowPanel(private val project: Project, private val toolWindow: ToolWindow) :
    SimpleToolWindowPanel(true, true), Disposable, UiDataProvider {

    /** A folder of the tree, with the totals of everything in it. */
    private class Folder(val name: String, val file: VirtualFile?) {
        var files = 0
        var done = 0
        var percentSum = 0L
        val percent: Int get() = if (files == 0) 0 else (percentSum / files).toInt()
    }

    private class FileEntry(val file: VirtualFile, val status: ShadowProject.Status?)

    private val shadow = ShadowProject.getInstance(project)
    private val root = DefaultMutableTreeNode()
    private val model = DefaultTreeModel(root)
    private val tree = Tree(model)
    private val expanded = HashSet<String>()
    private var firstFill = true
    private var filling = false
    private val summary = JBLabel().apply {
        border = JBUI.Borders.empty(4, 8)
        foreground = UIUtil.getContextHelpForeground()
    }

    private val listener: () -> Unit = { reload() }

    /** "Unwrap Directory": every file of the selected folder, as one list in a new tab of this tool window. */
    private val unwrapAction = object : com.intellij.openapi.project.DumbAwareAction(
        "Unwrap Directory", "Show every file of this folder as one list in a new tab", AllIcons.Actions.ShowAsTree,
    ) {
        override fun getActionUpdateThread() = com.intellij.openapi.actionSystem.ActionUpdateThread.EDT
        override fun update(e: com.intellij.openapi.actionSystem.AnActionEvent) {
            // On the toolbar the button stays in place, greyed out until a folder is selected
            val folder = selectedFolder() != null
            e.presentation.isEnabled = folder
            e.presentation.isVisible = folder || e.place == TOOLBAR_PLACE
        }

        override fun actionPerformed(e: com.intellij.openapi.actionSystem.AnActionEvent) {
            val folder = selectedFolder() ?: return
            val list = FlatFilesPanel(project, folder)
            val content = toolWindow.contentManager.factory.createContent(list, folder.name, false)
            content.isCloseable = true
            Disposer.register(content, list)
            toolWindow.contentManager.addContent(content)
            toolWindow.contentManager.setSelectedContent(content, true)
        }
    }

    private val expandAllAction = object : com.intellij.openapi.project.DumbAwareAction(
        "Expand All", "Open every folder of the tree", AllIcons.Actions.Expandall,
    ) {
        override fun actionPerformed(e: com.intellij.openapi.actionSystem.AnActionEvent) {
            var row = 0
            while (row < tree.rowCount) tree.expandRow(row++)
        }
    }

    private val collapseAllAction = object : com.intellij.openapi.project.DumbAwareAction(
        "Collapse All", "Close every folder of the tree", AllIcons.Actions.Collapseall,
    ) {
        override fun actionPerformed(e: com.intellij.openapi.actionSystem.AnActionEvent) {
            for (row in tree.rowCount - 1 downTo 0) tree.collapseRow(row)
        }
    }

    private fun selectedFolder(): VirtualFile? {
        val paths = tree.selectionPaths ?: return null
        if (paths.size != 1) return null
        return ((paths[0].lastPathComponent as? DefaultMutableTreeNode)?.userObject as? Folder)?.file
    }

    init {
        tree.isRootVisible = false
        tree.showsRootHandles = true
        tree.selectionModel.selectionMode = TreeSelectionModel.DISCONTIGUOUS_TREE_SELECTION
        tree.cellRenderer = Renderer()
        tree.toolTipText = "Double-click or Enter on a file: open it on the Shadow tab"
        tree.addTreeExpansionListener(object : javax.swing.event.TreeExpansionListener {
            override fun treeExpanded(event: javax.swing.event.TreeExpansionEvent) {
                if (!filling) expanded += key(event.path)
            }

            override fun treeCollapsed(event: javax.swing.event.TreeExpansionEvent) {
                if (!filling) expanded -= key(event.path)
            }
        })
        tree.addMouseListener(object : MouseAdapter() {
            override fun mouseClicked(e: MouseEvent) {
                if (e.clickCount == 2 && openSelected()) e.consume()
            }
        })
        tree.addKeyListener(object : KeyAdapter() {
            override fun keyPressed(e: KeyEvent) {
                if (e.keyCode == KeyEvent.VK_ENTER && openSelected()) e.consume()
            }
        })

        val manager = ActionManager.getInstance()
        val toolbarActions = DefaultActionGroup().apply {
            add(manager.getAction("ShadowTyping.Toggle"))
            add(manager.getAction("ShadowTyping.Continue"))
            add(Separator.getInstance())
            add(expandAllAction)
            add(collapseAllAction)
            add(unwrapAction)
            add(Separator.getInstance())
            add(manager.getAction("ShadowTyping.Clear"))
            add(manager.getAction("ShadowTyping.DeleteAll"))
            add(manager.getAction("ShadowTyping.IgnoreTypes"))
            add(manager.getAction("ShadowTyping.FillImports"))
            add(manager.getAction("ShadowTyping.FillComments"))
            add(manager.getAction("ShadowTyping.ChangedOnly"))
            add(manager.getAction("ShadowTyping.OpenFolder"))
            add(Separator.getInstance())
            add(manager.getAction("ShadowTyping.Settings"))
        }
        val toolbar = manager.createActionToolbar(TOOLBAR_PLACE, toolbarActions, true)
        toolbar.targetComponent = this
        setToolbar(toolbar.component)
        PopupHandler.installPopupMenu(tree, DefaultActionGroup().apply {
            add(unwrapAction)
            add(manager.getAction("ShadowTyping.Open"))
            add(Separator.getInstance())
            add(manager.getAction("ShadowTyping.Clear"))
            add(manager.getAction("ShadowTyping.Exclude"))
            add(manager.getAction("ShadowTyping.Include"))
        }, "ShadowTyping.ToolWindowPopup")

        setContent(JPanel(BorderLayout()).apply {
            add(ScrollPaneFactory.createScrollPane(tree, true), BorderLayout.CENTER)
            add(summary, BorderLayout.SOUTH)
        })
        shadow.addListener(listener)
        reload()
    }

    override fun dispose() {
        shadow.removeListener(listener)
    }

    /** The selected files and folders, for the actions (Clear, Exclude, Open). */
    override fun uiDataSnapshot(sink: DataSink) {
        val files = tree.selectionPaths.orEmpty().mapNotNull { path ->
            when (val value = (path.lastPathComponent as? DefaultMutableTreeNode)?.userObject) {
                is FileEntry -> value.file
                is Folder -> value.file
                else -> null
            }
        }
        sink[CommonDataKeys.VIRTUAL_FILE_ARRAY] = files.toTypedArray()
        sink[CommonDataKeys.PROJECT] = project
    }

    private fun openSelected(): Boolean {
        val entry = (tree.selectionPath?.lastPathComponent as? DefaultMutableTreeNode)?.userObject as? FileEntry ?: return false
        shadow.openShadow(entry.file)
        return true
    }

    private fun key(path: TreePath): String =
        path.path.drop(1).joinToString("/") {
            when (val value = (it as DefaultMutableTreeNode).userObject) {
                is Folder -> value.name
                is FileEntry -> value.file.name
                else -> ""
            }
        }

    /** Builds the tree from the scan: content roots, their folders and files, keeping what was open. */
    private fun reload() {
        val selected = tree.selectionPaths.orEmpty().map(::key).toSet()
        filling = true
        try {
            root.removeAllChildren()
            if (shadow.enabled) fill()
            model.reload()
            if (firstFill && root.childCount > 0) {
                firstFill = false
                // Start with the content roots and their first folders open
                for (i in 0 until root.childCount) {
                    val top = root.getChildAt(i) as DefaultMutableTreeNode
                    expanded += key(TreePath(top.path))
                }
            }
            restore(root)
            val paths = ArrayList<TreePath>()
            visit(root) { node -> TreePath(node.path).takeIf { key(it) in selected }?.let(paths::add) }
            if (paths.isNotEmpty()) tree.selectionPaths = paths.toTypedArray()
        } finally {
            filling = false
        }
        updateSummary()
    }

    private fun fill() {
        val files = VirtualFileManager.getInstance()
        val index = ProjectFileIndex.getInstance(project)
        val folders = HashMap<String, DefaultMutableTreeNode>()

        fun folderNode(contentRoot: VirtualFile, parts: List<String>): DefaultMutableTreeNode {
            var node: DefaultMutableTreeNode? = null
            var dir: VirtualFile? = contentRoot
            val key = StringBuilder(contentRoot.url)
            for ((i, part) in (listOf(contentRoot.name) + parts).withIndex()) {
                if (i > 0) {
                    key.append('/').append(part)
                    dir = dir?.findChild(part)
                }
                val parent = node ?: root
                node = folders.getOrPut(key.toString()) {
                    DefaultMutableTreeNode(Folder(part, dir)).also { parent.add(it) }
                }
            }
            return node!!
        }

        val changedOnly = ShadowGit.enabled
        val entries = shadow.statuses.mapNotNull { (url, status) -> files.findFileByUrl(url)?.let { it to status } }
            .filter { !changedOnly || ShadowGit.isChanged(project, it.first) }
        if (changedOnly) {
            // Like the Commit window: just the changed files, no folders, with where they are in grey
            for ((file, status) in entries.sortedBy { it.first.name.lowercase() }) root.add(DefaultMutableTreeNode(FileEntry(file, status)))
            return
        }
        for ((file, status) in entries.sortedBy { it.first.path }) {
            // Grouped by the project's own folder, not by the source sets inside it (src/main, src/test)
            val contentRoot = shadow.topRoot(file) ?: continue
            val relative = VfsUtilCore.getRelativePath(file, contentRoot) ?: continue
            val parts = relative.split('/').dropLast(1)
            val folder = folderNode(contentRoot, parts)
            folder.add(DefaultMutableTreeNode(FileEntry(file, status)))
            // Every folder above the file counts it
            var up: DefaultMutableTreeNode? = folder
            while (up != null && up !== root) {
                (up.userObject as? Folder)?.let {
                    it.files++
                    if (status.done) it.done++
                    it.percentSum += status.percent
                }
                up = up.parent as? DefaultMutableTreeNode
            }
        }
        sort(root)
    }

    /** Folders first, then files, each by name. */
    private fun sort(node: DefaultMutableTreeNode) {
        val children = (0 until node.childCount).map { node.getChildAt(it) as DefaultMutableTreeNode }
        val sorted = children.sortedWith(compareBy({ it.userObject !is Folder }, { label(it).lowercase() }))
        node.removeAllChildren()
        sorted.forEach {
            node.add(it)
            sort(it)
        }
    }

    private fun label(node: DefaultMutableTreeNode): String = when (val value = node.userObject) {
        is Folder -> value.name
        is FileEntry -> value.file.name
        else -> ""
    }

    private fun restore(node: DefaultMutableTreeNode) {
        for (i in 0 until node.childCount) {
            val child = node.getChildAt(i) as DefaultMutableTreeNode
            if (child.isLeaf) continue
            val path = TreePath(child.path)
            if (key(path) in expanded) {
                tree.expandPath(path)
                restore(child)
            }
        }
    }

    private fun visit(node: DefaultMutableTreeNode, action: (DefaultMutableTreeNode) -> Unit) {
        for (i in 0 until node.childCount) {
            val child = node.getChildAt(i) as DefaultMutableTreeNode
            action(child)
            visit(child, action)
        }
    }

    private fun updateSummary() {
        tree.emptyText.clear()
        if (!shadow.enabled) {
            summary.text = ""
            tree.emptyText.appendLine("Shadow Typing is off")
            tree.emptyText.appendLine("Turn it on", SimpleTextAttributes.LINK_PLAIN_ATTRIBUTES) { shadow.enabled = true }
            return
        }
        if (ShadowGit.enabled) {
            val files = VirtualFileManager.getInstance()
            val changed = shadow.statuses.filter { (url, _) -> files.findFileByUrl(url)?.let { ShadowGit.isChanged(project, it) } == true }.values
            tree.emptyText.text = if (shadow.statuses.isEmpty()) "Scanning the project..." else "No changed files: nothing differs from the last commit"
            summary.text = "${changed.count { it.done }} of ${changed.size} changed files retyped"
            return
        }
        tree.emptyText.text = "Scanning the project..."
        val all = shadow.statuses.values
        summary.text = "${all.count { it.done }} of ${all.size} files retyped"
    }

    private inner class Renderer : ColoredTreeCellRenderer() {
        override fun customizeCellRenderer(
            tree: JTree, value: Any?, selected: Boolean, expanded: Boolean, leaf: Boolean, row: Int, hasFocus: Boolean,
        ) {
            when (val item = (value as? DefaultMutableTreeNode)?.userObject) {
                is Folder -> {
                    icon = AllIcons.Nodes.Folder
                    append(item.name)
                    if (item.done == item.files) append("  ✓", DONE) else append("  ✗", TODO)
                    append("  ${item.done}/${item.files} files · ${item.percent}%", SimpleTextAttributes.GRAYED_ATTRIBUTES)
                }
                is FileEntry -> {
                    icon = item.file.fileType.icon
                    append(item.file.name)
                    if (item.status?.done == true) {
                        append("  ✓", DONE)
                        append(" 100%", SimpleTextAttributes.GRAYED_ATTRIBUTES)
                    } else {
                        append("  ✗", TODO)
                        append(" ${item.status?.percent ?: 0}%", SimpleTextAttributes.GRAYED_ATTRIBUTES)
                    }
                    if (ShadowGit.enabled) {
                        val top = shadow.topRoot(item.file)
                        val path = top?.let { VfsUtilCore.getRelativePath(item.file.parent ?: item.file, it) }
                        val where = if (path.isNullOrEmpty()) top?.name.orEmpty() else "${top.name}/$path"
                        if (where.isNotEmpty()) append("   $where", SimpleTextAttributes.GRAYED_ATTRIBUTES)
                    }
                }
            }
        }
    }

    private companion object {
        val DONE = SimpleTextAttributes(SimpleTextAttributes.STYLE_BOLD, JBColor(0x2E8B57, 0x5FB865))
        val TODO = SimpleTextAttributes(SimpleTextAttributes.STYLE_BOLD, JBColor(0xD64541, 0xE06C6C))
    }
}

/** A tab with every file of [folder] (at any depth) as one list, least typed first; double-click opens the shadow copy. */
private class FlatFilesPanel(private val project: Project, private val folder: VirtualFile) :
    SimpleToolWindowPanel(true, true), Disposable, UiDataProvider {

    private class Item(val file: VirtualFile, val path: String, val status: ShadowProject.Status, val order: Int?)

    private val shadow = ShadowProject.getInstance(project)
    private val model = javax.swing.DefaultListModel<Item>()
    private val list = com.intellij.ui.components.JBList(model)
    private val summary = JBLabel().apply {
        border = JBUI.Borders.empty(4, 8)
        foreground = UIUtil.getContextHelpForeground()
    }
    private val listener: () -> Unit = { reload() }

    init {
        list.cellRenderer = object : com.intellij.ui.ColoredListCellRenderer<Item>() {
            override fun customizeCellRenderer(list: javax.swing.JList<out Item>, value: Item?, index: Int, selected: Boolean, hasFocus: Boolean) {
                value ?: return
                icon = value.file.fileType.icon
                value.order?.let { append("$it  ", SimpleTextAttributes.GRAYED_ATTRIBUTES) }
                append(value.file.name)
                if (value.status.done) append("  ✓", DONE) else append("  ✗", TODO)
                append(" ${value.status.percent}%", SimpleTextAttributes.GRAYED_ATTRIBUTES)
                val parent = value.path.substringBeforeLast('/', "")
                if (parent.isNotEmpty()) append("   $parent", SimpleTextAttributes.GRAYED_ATTRIBUTES)
            }
        }
        list.toolTipText = "Double-click or Enter: open the shadow copy"
        list.addMouseListener(object : MouseAdapter() {
            override fun mouseClicked(e: MouseEvent) {
                if (e.clickCount == 2) openSelected()
            }
        })
        list.addKeyListener(object : KeyAdapter() {
            override fun keyPressed(e: KeyEvent) {
                if (e.keyCode == KeyEvent.VK_ENTER) openSelected()
            }
        })
        val manager = ActionManager.getInstance()
        PopupHandler.installPopupMenu(list, DefaultActionGroup().apply {
            add(manager.getAction("ShadowTyping.Open"))
            add(Separator.getInstance())
            add(manager.getAction("ShadowTyping.Clear"))
            add(manager.getAction("ShadowTyping.Exclude"))
        }, "ShadowTyping.FlatListPopup")
        setContent(JPanel(BorderLayout()).apply {
            add(ScrollPaneFactory.createScrollPane(list, true), BorderLayout.CENTER)
            add(summary, BorderLayout.SOUTH)
        })
        shadow.addListener(listener)
        reload()
    }

    override fun dispose() {
        shadow.removeListener(listener)
    }

    override fun uiDataSnapshot(sink: DataSink) {
        sink[CommonDataKeys.VIRTUAL_FILE_ARRAY] = list.selectedValuesList.map { it.file }.toTypedArray()
        sink[CommonDataKeys.PROJECT] = project
    }

    private fun openSelected() {
        list.selectedValue?.let { shadow.openShadow(it.file) }
    }

    private fun reload() {
        val selected = list.selectedValue?.file
        val prefix = folder.url + "/"
        val changedOnly = ShadowGit.enabled
        val files = VirtualFileManager.getInstance()
        val items = shadow.statuses.mapNotNull { (url, status) ->
            if (!url.startsWith(prefix)) return@mapNotNull null
            val file = files.findFileByUrl(url) ?: return@mapNotNull null
            if (changedOnly && !ShadowGit.isChanged(project, file)) return@mapNotNull null
            Item(file, VfsUtilCore.getRelativePath(file, folder) ?: file.name, status, shadow.order(file))
        }
            // Files numbered with a "// file:N" comment first, in that order; the rest after them as before
            .sortedWith(compareBy<Item>({ it.order == null }, { it.order ?: 0 }, { it.status.done }, { -it.status.percent }, { it.path.lowercase() }))
        model.clear()
        items.forEach(model::addElement)
        items.indexOfFirst { it.file == selected }.takeIf { it >= 0 }?.let { list.selectedIndex = it }
        val what = if (changedOnly) "changed files" else "files"
        summary.text = "${items.count { it.status.done }} of ${items.size} $what retyped in ${folder.name}"
        list.emptyText.text = when {
            !shadow.enabled -> "Shadow Typing is off"
            changedOnly -> "No changed files in this folder"
            else -> "No files of this folder take part"
        }
    }

    private companion object {
        val DONE = SimpleTextAttributes(SimpleTextAttributes.STYLE_BOLD, JBColor(0x2E8B57, 0x5FB865))
        val TODO = SimpleTextAttributes(SimpleTextAttributes.STYLE_BOLD, JBColor(0xD64541, 0xE06C6C))
    }
}
