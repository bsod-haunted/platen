package io.github.zsozso01.platen.data

import io.github.zsozso01.platen.core.model.ColorMode
import io.github.zsozso01.platen.core.model.MarginSetting
import io.github.zsozso01.platen.core.model.Margins
import io.github.zsozso01.platen.core.model.MediaSize
import io.github.zsozso01.platen.core.model.MediaSource
import io.github.zsozso01.platen.core.model.MediaType
import io.github.zsozso01.platen.core.model.Orientation
import io.github.zsozso01.platen.core.model.PageSelection
import io.github.zsozso01.platen.core.model.PagesPerSheet
import io.github.zsozso01.platen.core.model.PrintSettings
import io.github.zsozso01.platen.core.model.Quality
import io.github.zsozso01.platen.core.model.Scaling
import io.github.zsozso01.platen.core.model.Sides
import java.io.File
import java.util.UUID
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** Presets survive app restarts and stay editable; a corrupt file is set aside, never fatal. */
class PresetStoreTest {
    private fun newStore(): Pair<PresetStore, File> {
        val dir = File(System.getProperty("java.io.tmpdir"), "platen-presets-${UUID.randomUUID()}").apply { mkdirs() }
        return PresetStore(PlainPrinterListFile(File(dir, "presets.json"))) to dir
    }

    /** Every field set to a distinctive value, so a dropped field cannot hide. */
    private val rich = PrintSettings(
        copies = 3,
        collate = false,
        pages = PageSelection(listOf(IntRange(1, 5), IntRange(8, 9)), PageSelection.Parity.EVEN_ONLY),
        reverseOrder = true,
        orientation = Orientation.LANDSCAPE,
        paper = MediaSize(21590, 27940, "na_letter_8.5x11in"),
        paperType = MediaType("photographic-glossy"),
        tray = MediaSource("tray-2"),
        scaling = Scaling.Custom(617),
        sides = Sides.TWO_SIDED_SHORT_EDGE,
        manualBacksLastToFirst = true,
        color = ColorMode.MONOCHROME,
        quality = Quality.HIGH,
        resolutionDpi = 1200,
        economy = true,
        pagesPerSheet = PagesPerSheet(4, PagesPerSheet.Order.TOP_TO_BOTTOM_THEN_RIGHT, border = true),
        margins = MarginSetting.Custom(Margins(100, 200, 300, 400)),
        booklet = true,
        bookletBinding = io.github.zsozso01.platen.core.model.BookletBinding.RIGHT,
        outputBin = "bin-1",
    )

    @Test
    fun `a saved preset survives a restart`() {
        val (store, dir) = newStore()
        store.save(SavedPreset("booklet", rich))
        val reopened = PresetStore(PlainPrinterListFile(File(dir, "presets.json")))
        assertEquals(listOf(rich), reopened.presets.value.map { it.settings })
        assertEquals("booklet", reopened.presets.value.single().name)
    }

    @Test
    fun `saving a preset of the same name replaces it`() {
        val (store, _) = newStore()
        store.save(SavedPreset("two-up", PrintSettings(copies = 1)))
        store.save(SavedPreset("two-up", PrintSettings(copies = 2)))
        assertEquals(1, store.presets.value.size)
        assertEquals(2, store.presets.value.single().settings.copies)
    }

    @Test
    fun `remove deletes a preset`() {
        val (store, _) = newStore()
        store.save(SavedPreset("a", PrintSettings()))
        store.save(SavedPreset("b", PrintSettings()))
        store.remove("a")
        assertEquals(listOf("b"), store.presets.value.map { it.name })
    }

    @Test
    fun `a corrupt preset file is set aside, not fatal`() {
        val (store, dir) = newStore()
        store.save(SavedPreset("good", PrintSettings()))
        // Simulate corruption: overwrite the file with garbage, then load.
        File(dir, "presets.json").writeText("not json at all")
        val reopened = PresetStore(PlainPrinterListFile(File(dir, "presets.json")))
        assertTrue(reopened.presets.value.isEmpty())
        assertTrue(File(dir, "presets.json.unreadable").exists())
    }
}