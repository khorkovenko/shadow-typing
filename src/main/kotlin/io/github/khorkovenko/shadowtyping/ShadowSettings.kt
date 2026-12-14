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

        /** Type the comment lines for you too (lines that hold nothing but a comment). */
        @JvmField var prefillComments: Boolean = false

        /** "Changed Files Only": list only files changed since the last commit and type only their changed lines. */
        @JvmField var changedOnly: Boolean = false

    }

    private var data = Data()

    override fun getState(): Data = data
    override fun loadState(state: Data) {
        data = state
    }

    val storageRoot: Path
        get() = data.storageDir.trim().takeIf { it.isNotEmpty() }?.let { Path.of(it) } ?: defaultStorage()

    companion object {
        /** Inside the IDE's system (cache) folder: never part of a project, and not synced or backed up with settings. */
        fun defaultStorage(): Path = PathManager.getSystemDir().resolve("shadow-typing")

        fun getInstance(): ShadowSettings = service()
    }
}
