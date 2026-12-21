package io.github.zsozso01.platen.route.pjl

import io.github.zsozso01.platen.core.model.CapabilityKey
import io.github.zsozso01.platen.core.model.ColorMode
import io.github.zsozso01.platen.core.model.DocumentFormat
import io.github.zsozso01.platen.core.model.Margins
import io.github.zsozso01.platen.core.model.MediaSize
import io.github.zsozso01.platen.core.model.MediaSource
import io.github.zsozso01.platen.core.model.Orientation
import io.github.zsozso01.platen.core.model.PrinterCapabilities
import io.github.zsozso01.platen.core.model.Provenance
import io.github.zsozso01.platen.core.model.Quality
import io.github.zsozso01.platen.core.model.RasterProfile
import io.github.zsozso01.platen.core.model.Sides
import io.github.zsozso01.platen.protocol.ieee1284.Ieee1284DeviceId
import io.github.zsozso01.platen.protocol.ieee1284.PrinterLanguage
import io.github.zsozso01.platen.protocol.pjl.PjlVariable

/**
 * Builds [PrinterCapabilities] from what a classic printer reveals: the IEEE 1284 Device ID (a hint),
 * and, if PJL answers, `INFO CONFIG` and `INFO VARIABLES`, which list the legal values of each setting.
 * Anything the printer did not say stays unreported.
 */
internal object PjlCapabilityMapper {
    /** Border assumed when the printer does not report one: about 4 mm, typical of laser printers. */
    private val ASSUMED_MARGINS = Margins.uniform(420)

    fun map(deviceId: Ieee1284DeviceId?, config: List<PjlVariable>, variables: List<PjlVariable>): PrinterCapabilities {
        val provenance = mutableMapOf<CapabilityKey, Provenance>()
        val vars = variables.associateBy { it.name }
        fun allowed(name: String): List<String> = vars[name]?.allowed.orEmpty()

        // Page languages: PJL's own list is better than the Device ID's, which is only a claim.
        val fromConfig = config.firstOrNull { it.name.startsWith("LANGUAGES") }?.allowed.orEmpty().mapNotNull { PrinterLanguage.fromToken(it) }
        val fromId = deviceId?.languages.orEmpty().toList()
        val languages = (fromConfig + fromId).toSet()
        val reported = buildList {
            if (PrinterLanguage.PDF in languages) add(DocumentFormat.PDF)
            if (PrinterLanguage.POSTSCRIPT in languages) add(DocumentFormat.POSTSCRIPT)
            if (PrinterLanguage.PCL5 in languages) add(DocumentFormat.PCL)
            if (PrinterLanguage.PCLXL in languages) add(DocumentFormat.PCLXL)
            if (PrinterLanguage.URF in languages) add(DocumentFormat.URF)
        }
        // Detect, don't assume: a printer that names no language Platen can produce, or names none at all
        // (the Device-ID request STALLs, returns nothing, or carries no command set, and PJL lists none),
        // gets no formats, and planning fails with its clear "accepts none of the formats" message.
        val formats = reported
        when {
            formats.isEmpty() -> Unit
            fromConfig.isNotEmpty() -> provenance[CapabilityKey.FORMATS] = Provenance.REPORTED_PJL
            else -> provenance[CapabilityKey.FORMATS] = Provenance.DEVICE_ID_HINT
        }

        val duplexOn = "ON" in allowed("DUPLEX").map(String::uppercase)
        val bindings = allowed("BINDING").map { it.uppercase() }
        val sides = buildSet {
            add(Sides.ONE_SIDED)
            if (duplexOn) {
                if (bindings.isEmpty() || "LONGEDGE" in bindings) add(Sides.TWO_SIDED_LONG_EDGE)
                if (bindings.isEmpty() || "SHORTEDGE" in bindings) add(Sides.TWO_SIDED_SHORT_EDGE)
            }
        }
        if (vars.containsKey("DUPLEX")) provenance[CapabilityKey.SIDES] = Provenance.REPORTED_PJL

        // INFO VARIABLES lists what PAPER accepts; INFO CONFIG lists what is installed. Use the first that says anything.
        val configPapers = config.firstOrNull { it.name == "PAPERS" || it.name == "PAPER SIZES" }?.allowed.orEmpty()
        val sizes: List<MediaSize> = (allowed("PAPER").ifEmpty { configPapers }).mapNotNull { PjlPaper.toMedia(it) }.distinct()
        val currentPaper = vars["PAPER"]?.current?.let { PjlPaper.toMedia(it) }
        if (sizes.isNotEmpty()) provenance[CapabilityKey.MEDIA] = Provenance.REPORTED_PJL

        val trays = allowed("MEDIASOURCE").map { MediaSource(it) }
        if (trays.isNotEmpty()) provenance[CapabilityKey.TRAYS] = Provenance.REPORTED_PJL

        val copiesRange = (vars["COPIES"] ?: vars["QTY"])?.range
        if (copiesRange != null) provenance[CapabilityKey.COPIES] = Provenance.REPORTED_PJL

        val resolutions = allowed("RESOLUTION").mapNotNull { it.trim().toIntOrNull() }.sorted()
        if (resolutions.isNotEmpty()) provenance[CapabilityKey.RESOLUTION] = Provenance.REPORTED_PJL

        val renderModes = allowed("RENDERMODE").map { it.uppercase() }
        // A Device ID may carry the printer's Apple Raster tokens (`URF:W8,SRGB24,RS600,...`).
        val urfHint = UrfHint.of(deviceId)
        var colors = when {
            "COLOR" in renderModes -> setOf(ColorMode.AUTO, ColorMode.COLOR, ColorMode.MONOCHROME)
            renderModes.isNotEmpty() -> setOf(ColorMode.MONOCHROME)
            else -> setOf(ColorMode.AUTO)
        }
        if (renderModes.isNotEmpty()) provenance[CapabilityKey.COLOR] = Provenance.REPORTED_PJL

        // Apple Raster: what to rasterise to, for a printer that did report URF. Without a raster profile the
        // planner would send 24-bit sRGB at 300 dpi, which a black-and-white printer receives as garbage. When
        // the printer says nothing about colour or resolution, the defaults are grey (W8, the URF baseline every
        // URF printer must take) at 600 dpi, marked ASSUMED; docs/adr/0013 and docs/printers record the evidence.
        // Only when URF is what every raster job goes out as: a printer that also takes PDF is given no
        // black-and-white assumption it never made.
        var raster: RasterProfile? = null
        val urfOnly = DocumentFormat.URF in formats && DocumentFormat.PDF !in formats
        // PCL XL: the same need for a raster profile, for a printer whose raster jobs go out as PCL XL because it
        // takes neither PDF nor Apple Raster. Grey unless PJL says the printer prints colour; resolutions as PJL
        // lists them, else 300 and 600 dpi, which PCL XL lasers commonly take (the image is scaled to the page in
        // any case, so a wrong guess costs sharpness, never the page). Its copies go in the PJL job header.
        val pclXlOnly = DocumentFormat.PCLXL in formats && DocumentFormat.PDF !in formats && DocumentFormat.URF !in formats
        if (pclXlOnly) {
            val colorTypes = if ("COLOR" in renderModes) listOf("sgray_8", "srgb_8") else listOf("sgray_8")
            if (renderModes.isEmpty()) {
                colors = setOf(ColorMode.MONOCHROME)
                provenance[CapabilityKey.COLOR] = Provenance.ASSUMED
            }
            if (resolutions.isEmpty()) provenance[CapabilityKey.RESOLUTION] = Provenance.ASSUMED
            provenance[CapabilityKey.RASTER] = if (renderModes.isNotEmpty() || resolutions.isNotEmpty()) Provenance.REPORTED_PJL else Provenance.ASSUMED
            raster = RasterProfile(colorTypes = colorTypes, resolutionsDpi = resolutions.ifEmpty { ASSUMED_PCLXL_DPI })
        }
        if (urfOnly) {
            val colorReported = renderModes.isNotEmpty() || urfHint.colorTypes.isNotEmpty()
            val colorTypes = when {
                urfHint.colorTypes.isNotEmpty() -> urfHint.colorTypes
                "COLOR" in renderModes -> listOf("sgray_8", "srgb_8")
                else -> listOf("sgray_8")
            }
            when {
                !colorReported -> {
                    colors = setOf(ColorMode.MONOCHROME)
                    provenance[CapabilityKey.COLOR] = Provenance.ASSUMED
                }
                renderModes.isEmpty() -> {
                    colors = if ("srgb_8" in colorTypes) setOf(ColorMode.AUTO, ColorMode.COLOR, ColorMode.MONOCHROME) else setOf(ColorMode.MONOCHROME)
                    provenance[CapabilityKey.COLOR] = Provenance.DEVICE_ID_HINT
                }
            }
            val rasterDpi = when {
                urfHint.resolutionsDpi.isNotEmpty() -> urfHint.resolutionsDpi
                resolutions.isNotEmpty() -> resolutions
                else -> listOf(ASSUMED_URF_DPI)
            }
            when {
                urfHint.resolutionsDpi.isNotEmpty() -> provenance[CapabilityKey.RESOLUTION] = Provenance.DEVICE_ID_HINT
                resolutions.isEmpty() -> provenance[CapabilityKey.RESOLUTION] = Provenance.ASSUMED
            }
            provenance[CapabilityKey.RASTER] = when {
                urfHint.isPresent -> Provenance.DEVICE_ID_HINT
                renderModes.isNotEmpty() || resolutions.isNotEmpty() -> Provenance.REPORTED_PJL
                else -> Provenance.ASSUMED
            }
            raster = RasterProfile(colorTypes = colorTypes, resolutionsDpi = rasterDpi)
        }

        // ECONOMODE is the only quality-like control PJL offers; draft maps onto it.
        val qualities = if (allowed("ECONOMODE").isNotEmpty()) setOf(Quality.NORMAL, Quality.DRAFT) else emptySet()
        if (qualities.isNotEmpty()) provenance[CapabilityKey.QUALITY] = Provenance.REPORTED_PJL

        provenance[CapabilityKey.MARGINS] = Provenance.ASSUMED

        // Copies: a URF job on the classic USB interface goes out with no PJL job header, so nothing tells
        // the printer a copy count and it prints the pages once. With a maximum of one copy the planner has
        // Platen send the pages again for every copy, collated or not; that is correct on any connection.
        val maxCopies = if (urfOnly) 1 else copiesRange?.last

        return PrinterCapabilities(
            formats = formats,
            sides = sides,
            colorModes = colors,
            qualities = qualities,
            resolutionsDpi = resolutions,
            mediaSizes = sizes,
            defaultMedia = currentPaper,
            trays = trays,
            outputBins = allowed("OUTBIN"),
            maxCopies = maxCopies,
            supportsPageRanges = false,
            orientations = setOf(Orientation.PORTRAIT, Orientation.LANDSCAPE),
            unprintableMargins = ASSUMED_MARGINS,
            raster = raster,
            provenance = provenance,
        )
    }

    /** The Apple Raster resolution assumed for a URF printer that reports none (docs/adr/0013). */
    private const val ASSUMED_URF_DPI = 600

    /** The resolutions assumed for a PCL XL printer that reports none. */
    private val ASSUMED_PCLXL_DPI = listOf(300, 600)

    /**
     * The `URF:` field some printers put in their Device ID, the same token list IPP calls `urf-supported`.
     * Only the colour types and resolutions are read (`W8`/`SRGB24`, `RS300-600`); the rest is left alone.
     */
    private class UrfHint(val isPresent: Boolean, val colorTypes: List<String>, val resolutionsDpi: List<Int>) {
        companion object {
            fun of(deviceId: Ieee1284DeviceId?): UrfHint {
                val field = deviceId?.fields?.get("URF") ?: return UrfHint(false, emptyList(), emptyList())
                val tokens = field.split(',').map { it.trim().uppercase() }.filter(String::isNotEmpty)
                val colorTypes = buildSet {
                    for (t in tokens) {
                        if (t.matches(Regex("^(DEV)?W\\d.*"))) add("sgray_8")
                        if (t.contains("RGB")) add("srgb_8")
                    }
                }.sorted()
                val dpi = tokens.filter { it.startsWith("RS") }
                    .flatMap { it.removePrefix("RS").split('-') }
                    .mapNotNull { v -> v.trim().toIntOrNull()?.takeIf { it in 1..9600 } }
                    .distinct()
                    .sorted()
                return UrfHint(true, colorTypes, dpi)
            }
        }
    }
}
