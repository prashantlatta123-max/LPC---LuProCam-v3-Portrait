package com.luminapro.cam.model

import android.graphics.Color

enum class CaptureMode { PHOTO, PORTRAIT, VIDEO }
enum class LensType { MAIN, ULTRA_WIDE, MACRO }
enum class GridMode { OFF, RULE_OF_THIRDS, GOLDEN_RATIO }

enum class BokehStyle(val label: String, val shortLabel: String) {
    NATURAL("Natural Creamy", "CREAMY"),
    SWIRLY("Swirly (Biotar)", "SWIRLY"),
    CINEMATIC_FLARE("Cinematic Flare", "FLARE"),
    SOAP_BUBBLE("Soap Bubble", "BUBBLE"),
    HEXAGONAL("Hexagonal DSLR", "HEX")
}

enum class AspectMode(val label: String, val ratioW: Int, val ratioH: Int, val constraintRatio: String) {
    RATIO_4_3("4:3", 3, 4, "3:4"),
    RATIO_16_9("16:9", 9, 16, "9:16"),
    RATIO_1_1("1:1", 1, 1, "1:1")
}

enum class BracketingMode(val label: String) {
    OFF("BKT: OFF"),
    EXPOSURE("BKT: HDR±2"),
    FOCUS("BKT: FOCUS")
}

enum class PeakingColor(val r: Float, val g: Float, val b: Float) {
    GREEN(0.18f, 0.85f, 0.35f),
    RED(1.0f, 0.25f, 0.22f),
    YELLOW(1.0f, 0.84f, 0.04f)
}

enum class AccentTheme(val label: String, val colorHex: String) {
    YELLOW("Apple Yellow", "#FFD60A"),
    WHITE("Pure White", "#FFFFFF"),
    LIGHT_GRAY("Titanium Light Gray", "#D1D1D6"),
    GREEN("Emerald Green", "#30D158"),
    ICE_BLUE("Ice Blue", "#64D2FF");

    fun colorInt(): Int = Color.parseColor(colorHex)
}

data class HslBand(
    var hue: Float = 0f,
    var saturation: Float = 0f,
    var luminance: Float = 0f
) {
    fun copyBand() = HslBand(hue, saturation, luminance)
    fun isNeutral(): Boolean = kotlin.math.abs(hue) < 0.005f &&
        kotlin.math.abs(saturation) < 0.005f &&
        kotlin.math.abs(luminance) < 0.005f
}

data class MasterPreset(
    val id: String,
    val name: String,
    val isBuiltIn: Boolean = false,
    var iso: Int? = null,
    var shutterNs: Long? = null,
    var evSteps: Int = 0,
    var wbKelvin: Int = 5500,
    var wbManual: Boolean = false,
    var focusDistance: Float? = null,
    var warmth: Float = 0.08f,
    var tint: Float = 0.02f,
    var contrast: Float = 0.14f,
    var highlightRoll: Float = 0.25f,
    var shadowLift: Float = 0.12f,
    var monoMode: Boolean = false,
    var ambiance: Float = 0f,
    var hslBands: MutableList<HslBand> = MutableList(8) { HslBand() },
    var splitHiHue: Float = 0.10f,
    var splitHiSat: Float = 0f,
    var splitShHue: Float = 0.58f,
    var splitShSat: Float = 0f,
    var grain: Float = 0f,
    var vignette: Float = 0f,
    var lutUri: String? = null,
    var lutIntensity: Float = 0.85f
) {
    fun hasAnyHsl(): Boolean = hslBands.any { !it.isNeutral() }

    fun deepCopy(newId: String = id, newName: String = name, builtIn: Boolean = isBuiltIn): MasterPreset {
        return MasterPreset(
            id = newId,
            name = newName,
            isBuiltIn = builtIn,
            iso = iso,
            shutterNs = shutterNs,
            evSteps = evSteps,
            wbKelvin = wbKelvin,
            wbManual = wbManual,
            focusDistance = focusDistance,
            warmth = warmth,
            tint = tint,
            contrast = contrast,
            highlightRoll = highlightRoll,
            shadowLift = shadowLift,
            monoMode = monoMode,
            ambiance = ambiance,
            hslBands = hslBands.map { it.copyBand() }.toMutableList(),
            splitHiHue = splitHiHue,
            splitHiSat = splitHiSat,
            splitShHue = splitShHue,
            splitShSat = splitShSat,
            grain = grain,
            vignette = vignette,
            lutUri = lutUri,
            lutIntensity = lutIntensity
        )
    }
}

data class AppSettings(
    var accentTheme: AccentTheme = AccentTheme.YELLOW,
    var eisEnabled: Boolean = true,
    var gridMode: GridMode = GridMode.RULE_OF_THIRDS,
    var horizonLevel: Boolean = true,
    var shutterSound: Boolean = true,
    var mirrorFrontCamera: Boolean = true,
    var peakingColor: PeakingColor = PeakingColor.GREEN,
    var sensorWarmthOffset: Float = 0f,
    var sensorTintOffset: Float = 0f
)
