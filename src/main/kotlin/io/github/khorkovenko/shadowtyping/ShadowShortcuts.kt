package io.github.khorkovenko.shadowtyping

import com.intellij.openapi.actionSystem.ActionGroup
import com.intellij.openapi.actionSystem.ActionManager
import com.intellij.openapi.actionSystem.ActionUpdateThread
import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.actionSystem.CommonDataKeys
import com.intellij.openapi.actionSystem.DefaultActionGroup
import com.intellij.openapi.actionSystem.KeyboardShortcut
import com.intellij.openapi.keymap.KeymapManager
import com.intellij.openapi.keymap.KeymapUtil
import com.intellij.openapi.project.DumbAwareAction
import com.intellij.openapi.ui.DialogWrapper
import com.intellij.openapi.ui.Messages
import com.intellij.psi.impl.source.tree.injected.InjectedLanguageEditorUtil
import com.intellij.ui.components.JBLabel
import com.intellij.ui.components.JBScrollPane
import com.intellij.ui.table.JBTable
import com.intellij.util.ui.JBUI
import java.awt.BorderLayout
import java.awt.Component
import java.awt.FlowLayout
import java.awt.event.KeyAdapter
import java.awt.event.KeyEvent
import java.awt.event.MouseAdapter
import java.awt.event.MouseEvent
import javax.swing.JButton
import javax.swing.JComponent
import javax.swing.JPanel
import javax.swing.JTextField
import javax.swing.KeyStroke
import javax.swing.ListSelectionModel
import javax.swing.table.AbstractTableModel

private fun session(e: AnActionEvent): ShadowSession? =
    e.getData(CommonDataKeys.EDITOR)?.let { ShadowSession.of(InjectedLanguageEditorUtil.getTopLevelEditor(it)) }

/** The "Shadow Typing" submenu of the editor's right-click menu, shown only in shadow copies. */
class ShadowEditorMenu : DefaultActionGroup() {
    override fun getActionUpdateThread(): ActionUpdateThread = ActionUpdateThread.EDT
    override fun update(e: AnActionEvent) {
        e.presentation.isEnabledAndVisible = session(e) != null
    }
}

/** "Clear Lines": removes what is typed on the selected lines (or the caret's line) of a shadow copy. */
class ClearShadowLinesAction : DumbAwareAction() {
    override fun getActionUpdateThread(): ActionUpdateThread = ActionUpdateThread.EDT
    override fun update(e: AnActionEvent) {
        e.presentation.isEnabledAndVisible = session(e) != null
    }

    override fun actionPerformed(e: AnActionEvent) {
        session(e)?.setLines(false)
    }
}

/** "Fill / Clear Lines", for one shortcut: completes the selected lines, or empties them when they are complete. */
class ToggleShadowLinesAction : DumbAwareAction() {
    override fun getActionUpdateThread(): ActionUpdateThread = ActionUpdateThread.EDT
    override fun update(e: AnActionEvent) {
        e.presentation.isEnabled = session(e) != null
    }

    override fun actionPerformed(e: AnActionEvent) {
        session(e)?.setLines(null)
    }
}

/** "Fill Lines": completes the selected lines (or the caret's line) of a shadow copy with the original's text. */
class FillShadowLinesAction : DumbAwareAction() {
    override fun getActionUpdateThread(): ActionUpdateThread = ActionUpdateThread.EDT
    override fun update(e: AnActionEvent) {
        e.presentation.isEnabledAndVisible = session(e) != null
    }

    override fun actionPerformed(e: AnActionEvent) {
        session(e)?.setLines(true)
    }
}

/**
 * The shortcuts of every Shadow Typing action, in the settings page: one row per action, a shortcut is set by pressing
 * it (one key combination, or two in a row such as Ctrl+K, Ctrl+C). Nothing is changed until Apply or OK: then the
 * shortcuts go into the IDE's active keymap, so they also show in Settings | Keymap. A shortcut that another action
 * has already is only taken over after asking.
 */
class ShadowShortcutsPanel : JPanel(BorderLayout()) {

    private val ids: List<String> = ActionManager.getInstance().let { manager ->
        // Actions that are two halves of one switch have one row: the switch
        manager.getActionIdList("ShadowTyping.").filter { manager.getAction(it) !is ActionGroup && it !in PAIRS.keys }.sortedBy { name(it) }
    }

    /** Shortcuts set here and not applied yet; null stands for "no shortcut". Actions not in it are unchanged. */
    private val pending = HashMap<String, KeyboardShortcut?>()

    /** Shortcuts to take away from other actions at Apply, after "Remove and Reassign". */
    private val removals = ArrayList<Pair<String, KeyboardShortcut>>()

    private val model = object : AbstractTableModel() {
        override fun getRowCount(): Int = ids.size
        override fun getColumnCount(): Int = 2
        override fun getColumnName(column: Int): String = if (column == 0) "Action" else "Shortcut"
        override fun getValueAt(row: Int, column: Int): Any {
            val id = ids[row]
            return when {
                column == 0 -> name(id)
                id in pending -> pending[id]?.let { KeymapUtil.getShortcutText(it) } ?: ""
                else -> KeymapUtil.getShortcutsText(keymap().getShortcuts(id))
            }
        }
    }
    private val table = JBTable(model)

    init {
        table.setSelectionMode(ListSelectionModel.SINGLE_SELECTION)
        table.setShowGrid(false)
        table.visibleRowCount = minOf(ids.size, 14)
        table.addMouseListener(object : MouseAdapter() {
            override fun mouseClicked(e: MouseEvent) {
                if (e.clickCount == 2) assign()
            }
        })
        add(JBScrollPane(table), BorderLayout.CENTER)
        // Opened to set the shortcut of one action (right-click on the arrows above a shadow copy): that row, at once
        preselect?.let { id ->
            preselect = null
            val row = ids.indexOf(id)
            if (row >= 0) {
                table.selectionModel.setSelectionInterval(row, row)
                table.scrollRectToVisible(table.getCellRect(row, 0, true))
                com.intellij.openapi.application.ApplicationManager.getApplication().invokeLater({ if (table.isShowing) assign() }, com.intellij.openapi.application.ModalityState.any())
            }
        }
        add(JPanel(FlowLayout(FlowLayout.LEFT, JBUI.scale(6), JBUI.scale(4))).apply {
            add(JButton("Set Shortcut...").apply { addActionListener { assign() } })
            add(JButton("Remove Shortcut").apply { addActionListener { remove() } })
            add(JBLabel("Double-click an action to set its shortcut. Saved with Apply or OK.").apply {
                foreground = com.intellij.util.ui.UIUtil.getContextHelpForeground()
            })
        }, BorderLayout.SOUTH)
    }

    fun isModified(): Boolean = pending.isNotEmpty() || removals.isNotEmpty()

    /** Apply or OK: the changes go into the active keymap. */
    fun apply() {
        val keymap = keymap()
        if (keymap.canModify()) {
            for ((id, shortcut) in removals) keymap.removeShortcut(id, shortcut)
            for ((id, shortcut) in pending) {
                keymap.getShortcuts(id).filterIsInstance<KeyboardShortcut>().forEach { keymap.removeShortcut(id, it) }
                if (shortcut != null) keymap.addShortcut(id, shortcut)
            }
        }
        reset()
    }

    /** Cancel or Reset: what was set here and not applied is dropped. */
    fun reset() {
        pending.clear()
        removals.clear()
        changed()
    }

    private fun keymap() = KeymapManager.getInstance().activeKeymap

    private fun selected(): String? = table.selectedRow.takeIf { it >= 0 }?.let { ids[it] }

    private fun changed() {
        val row = table.selectedRow
        model.fireTableDataChanged()
        if (row >= 0 && row < ids.size) table.setRowSelectionInterval(row, row)
    }

    /** True when [other] and [wanted] can't both work: the same keys, or one is the first step of the other. */
    private fun clash(other: KeyboardShortcut, wanted: KeyboardShortcut): Boolean =
        other.firstKeyStroke == wanted.firstKeyStroke &&
            (other.secondKeyStroke == null || wanted.secondKeyStroke == null || other.secondKeyStroke == wanted.secondKeyStroke)

    private fun assign() {
        val id = selected() ?: return
        val keymap = keymap()
        if (!keymap.canModify()) {
            Messages.showInfoMessage(this, "The active keymap '${keymap.presentableName}' is a built-in one and can't be changed. " +
                "Duplicate it in Settings | Keymap first, then set the shortcut here.", "Shortcut")
            return
        }
        val wanted = PressShortcutDialog(this, name(id)).takeIf { it.showAndGet() }?.shortcut ?: return
        // Who has it now: in the keymap (unless that is changed here already), and among what is set here
        val inKeymap = keymap.getActionIds(wanted.firstKeyStroke).filter { it != id && it !in pending }.flatMap { other ->
            keymap.getShortcuts(other).filterIsInstance<KeyboardShortcut>()
                .filter { clash(it, wanted) && (other to it) !in removals }.map { other to it }
        }
        val setHere = pending.filter { (other, shortcut) -> other != id && shortcut != null && clash(shortcut, wanted) }.keys
        if (inKeymap.isNotEmpty() || setHere.isNotEmpty()) {
            val names = (inKeymap.map { it.first } + setHere).distinct().joinToString(", ") { "'" + name(it) + "'" }
            val answer = Messages.showYesNoDialog(
                null as com.intellij.openapi.project.Project?,
                "${KeymapUtil.getShortcutText(wanted)} is already the shortcut of $names.\n" +
                    "Remove it from there and give it to '${name(id)}'?",
                "Shortcut Already in Use", "Remove and Reassign", "Do Not Change", Messages.getWarningIcon(),
            )
            if (answer != Messages.YES) return
            removals += inKeymap
            setHere.forEach { pending[it] = null }
        }
        pending[id] = wanted
        changed()
    }

    private fun remove() {
        val id = selected() ?: return
        if (!keymap().canModify()) return
        pending[id] = null
        changed()
    }

    companion object {
        /** Each half of a pair, and the one action that does both: only that one gets a shortcut. */
        private val PAIRS = mapOf(
            "ShadowTyping.TurnOn" to "ShadowTyping.Toggle",
            "ShadowTyping.TurnOff" to "ShadowTyping.Toggle",
            "ShadowTyping.FillLines" to "ShadowTyping.ToggleLines",
            "ShadowTyping.ClearLines" to "ShadowTyping.ToggleLines",
            "ShadowTyping.Exclude" to "ShadowTyping.ToggleRule",
            "ShadowTyping.Include" to "ShadowTyping.ToggleRule",
        )

        /** The action whose shortcut is to be set when the settings page opens next. */
        private var preselect: String? = null

        /** Opens Settings | Tools | Shadow Typing with the shortcut of [actionId] ready to be pressed. */
        fun assignIn(project: com.intellij.openapi.project.Project?, actionId: String) {
            preselect = actionId
            com.intellij.openapi.options.ShowSettingsUtil.getInstance().showSettingsDialog(project, ShadowConfigurable::class.java)
            preselect = null
        }

        private val NAMES = mapOf("ShadowTyping.Toggle" to "Turn Shadow Typing On / Off")

        private fun name(id: String): String =
            NAMES[id] ?: ActionManager.getInstance().getAction(id)?.templatePresentation?.text?.takeIf { it.isNotBlank() } ?: id

        /**
         * Shortcuts given to one half of a pair (by an earlier version, or in Settings | Keymap) move to the action
         * that does both, so the two halves can't clash.
         */
        fun joinPairShortcuts() {
            val keymap = KeymapManager.getInstance().activeKeymap
            if (!keymap.canModify()) return
            for ((half, both) in PAIRS) {
                for (shortcut in keymap.getShortcuts(half).filterIsInstance<KeyboardShortcut>()) {
                    keymap.removeShortcut(half, shortcut)
                    if (shortcut !in keymap.getShortcuts(both)) keymap.addShortcut(both, shortcut)
                }
            }
        }
    }
}

/**
 * Asks for a shortcut by pressing it: one key combination, or two in a row for a two-step shortcut. A third press
 * starts over. Enter and Escape alone stay OK and Cancel.
 */
private class PressShortcutDialog(parent: Component, private val action: String) : DialogWrapper(parent, false) {
    private var first: KeyStroke? = null
    private var second: KeyStroke? = null
    private val field = JTextField(28)

    val shortcut: KeyboardShortcut? get() = first?.let { KeyboardShortcut(it, second) }

    init {
        title = "Set Shortcut"
        field.isEditable = false
        field.focusTraversalKeysEnabled = false
        field.addKeyListener(object : KeyAdapter() {
            override fun keyPressed(e: KeyEvent) {
                val code = e.keyCode
                if (code in MODIFIERS) return
                if (e.modifiersEx == 0 && (code == KeyEvent.VK_ENTER || code == KeyEvent.VK_ESCAPE)) return
                val stroke = KeyStroke.getKeyStroke(code, e.modifiersEx)
                if (first == null || second != null) {
                    first = stroke
                    second = null
                } else second = stroke
                field.text = shortcut?.let { KeymapUtil.getShortcutText(it) } ?: ""
                isOKActionEnabled = true
                e.consume()
            }

            override fun keyTyped(e: KeyEvent) = e.consume()
            override fun keyReleased(e: KeyEvent) = e.consume()
        })
        init()
        isOKActionEnabled = false
    }

    override fun createCenterPanel(): JComponent = JPanel(BorderLayout(0, JBUI.scale(6))).apply {
        add(JBLabel("Press the shortcut for '$action':"), BorderLayout.NORTH)
        add(field, BorderLayout.CENTER)
        add(JBLabel("For a two-step shortcut (Ctrl+K, Ctrl+C) press the second one right after. A third press starts over.").apply {
            foreground = com.intellij.util.ui.UIUtil.getContextHelpForeground()
        }, BorderLayout.SOUTH)
    }

    override fun getPreferredFocusedComponent(): JComponent = field

    private companion object {
        val MODIFIERS = setOf(KeyEvent.VK_SHIFT, KeyEvent.VK_CONTROL, KeyEvent.VK_ALT, KeyEvent.VK_META, KeyEvent.VK_ALT_GRAPH)
    }
}
