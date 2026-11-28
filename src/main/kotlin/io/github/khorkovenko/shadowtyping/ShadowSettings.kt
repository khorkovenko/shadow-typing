package io.github.khorkovenko.shadowtyping

import com.intellij.openapi.application.PathManager
import com.intellij.openapi.components.PersistentStateComponent
import com.intellij.openapi.components.Service
import com.intellij.openapi.components.State
import com.intellij.openapi.components.Storage
import com.intellij.openapi.components.service
import java.nio.file.Path

/** Options for every project: where shadow copies live, which files count, and how much is typed for you. */
@Service(Service.Level.APP)
@State(name = "ShadowTypingSettings", storages = [Storage("shadowTyping.xml")])
class ShadowSettings : PersistentStateComponent<ShadowSettings.Data> {

    class Data {
        /** Folder for the shadow copies; empty means [defaultStorage]. Always outside the projects. */
        @JvmField var storageDir: String = ""

        /** Type the package and import lines for you when a shadow copy is started. */
        @JvmField var prefillImports: Boolean = true

        /** Type the indentation at the start of each line for you. */
        @JvmField var autoIndent: Boolean = true

        /** Extensions of the files that get a shadow copy, comma separated. */
        @JvmField var extensions: String = DEFAULT_EXTENSIONS
    }

    private var data = Data()

    override fun getState(): Data = data
    override fun loadState(state: Data) {
        data = state
    }

    val storageRoot: Path
        get() = data.storageDir.trim().takeIf { it.isNotEmpty() }?.let { Path.of(it) } ?: defaultStorage()

    val extensionSet: Set<String>
        get() = data.extensions.split(',', ';', ' ').map { it.trim().removePrefix(".").lowercase() }.filter { it.isNotEmpty() }.toSet()

    companion object {
        const val DEFAULT_EXTENSIONS =
            "kt, kts, java, groovy, scala, js, jsx, ts, tsx, py, go, rs, c, h, cpp, hpp, cs, swift, php, rb, dart, sql, sh"

        /** Inside the IDE's configuration folder: kept across restarts and cache cleanups, never part of a project. */
        fun defaultStorage(): Path = PathManager.getConfigDir().resolve("shadow-typing")

        fun getInstance(): ShadowSettings = service()
    }
}
