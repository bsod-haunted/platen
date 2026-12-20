package io.github.zsozso01.platen.data

import io.github.zsozso01.platen.core.model.PrintSettings
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

/**
 * A named bundle of print settings. Presets are global, not per printer: [PrintSettings] is
 * "what the user asked for, independent of any printer", and the planner adapts it to whichever
 * printer is chosen (a tray the printer does not have is ignored, paper is matched by size).
 */
@Serializable
data class SavedPreset(val name: String, val settings: PrintSettings)

@Serializable
private data class PresetFile(val version: Int = 1, val presets: List<SavedPreset> = emptyList())

/**
 * The user's saved presets, kept in one small list — the same storage pattern as [PrinterStore]:
 * atomic writes, and a stored list that cannot be read is set aside rather than deleted. Presets
 * hold no secrets, so the bytes are plain JSON ([PlainPrinterListFile]); the [PrinterListFile]
 * interface is reused because it is exactly this "small list on disk" abstraction.
 */
class PresetStore(private val storage: PrinterListFile) {
    private val json = Json { ignoreUnknownKeys = true; prettyPrint = true; encodeDefaults = true }
    private val state = MutableStateFlow(load())
    val presets: StateFlow<List<SavedPreset>> = state.asStateFlow()

    /** Saves [preset], replacing any preset of the same name. */
    @Synchronized
    fun save(preset: SavedPreset) = update { list -> list.filterNot { it.name == preset.name } + preset }

    @Synchronized
    fun remove(name: String) = update { list -> list.filterNot { it.name == name } }

    private fun update(change: (List<SavedPreset>) -> List<SavedPreset>) {
        val next = change(state.value)
        persist(next)
        state.value = next
    }

    private fun load(): List<SavedPreset> {
        val bytes = storage.read() ?: return emptyList()
        return try {
            json.decodeFromString<PresetFile>(bytes.decodeToString()).presets
        } catch (e: Exception) {
            storage.setAsideUnreadable()
            emptyList()
        }
    }

    private fun persist(list: List<SavedPreset>) {
        storage.write(json.encodeToString(PresetFile.serializer(), PresetFile(presets = list)).toByteArray())
    }
}