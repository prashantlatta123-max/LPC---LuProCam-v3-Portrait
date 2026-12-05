package com.luminapro.cam.data

import android.content.Context
import com.luminapro.cam.model.AccentTheme
import com.luminapro.cam.model.AppSettings
import com.luminapro.cam.model.GridMode
import com.luminapro.cam.model.HslBand
import com.luminapro.cam.model.MasterPreset
import com.luminapro.cam.model.PeakingColor
import org.json.JSONArray
import org.json.JSONObject

class PresetRepository(context: Context) {

    private val prefs = context.getSharedPreferences("lumina_pro_v2_prefs", Context.MODE_PRIVATE)

    fun getBuiltInPresets(): List<MasterPreset> {
        val iphoneNatural = MasterPreset(
            id = "iphone_natural",
            name = "iPhone Natural",
            isBuiltIn = true,
            warmth = 0.08f,
            tint = 0.02f,
            contrast = 0.12f,
            highlightRoll = 0.30f,
            shadowLift = 0.14f,
            ambiance = 0.06f,
            hslBands = mutableListOf(
                HslBand(0.03f, -0.10f, -0.02f),
                HslBand(0.02f, -0.06f,  0.08f),
                HslBand(0.00f, -0.05f,  0.02f),
                HslBand(-0.08f, -0.15f, -0.04f),
                HslBand(0.00f, -0.04f,  0.00f),
                HslBand(-0.04f, -0.05f, -0.06f),
                HslBand(0.00f, -0.04f,  0.00f),
                HslBand(0.00f, -0.06f,  0.00f)
            )
        )

        val iphoneRich = iphoneNatural.deepCopy("iphone_rich", "iPhone Rich", true).apply {
            contrast = 0.34f
            shadowLift = -0.08f
            highlightRoll = 0.25f
            ambiance = 0.14f
        }

        val iphoneVibrant = iphoneNatural.deepCopy("iphone_vibrant", "iPhone Vibrant", true).apply {
            ambiance = 0.24f
            hslBands[3] = HslBand(-0.05f, 0.10f, 0.02f)
            hslBands[5] = HslBand(-0.03f, 0.18f, -0.04f)
        }

        val iphoneWarm = iphoneNatural.deepCopy("iphone_warm", "iPhone Warm", true).apply {
            warmth = 0.24f
            tint = 0.04f
            splitHiHue = 0.11f
            splitHiSat = 0.18f
        }

        val iphoneCool = iphoneNatural.deepCopy("iphone_cool", "iPhone Cool", true).apply {
            warmth = -0.14f
            tint = 0.00f
            contrast = 0.18f
            splitShHue = 0.58f
            splitShSat = 0.14f
        }

        val iphoneMono = iphoneNatural.deepCopy("iphone_mono", "iPhone Mono", true).apply {
            monoMode = true
            contrast = 0.42f
            ambiance = 0.22f
            grain = 0.18f
            vignette = 0.20f
        }

        return listOf(iphoneNatural, iphoneRich, iphoneVibrant, iphoneWarm, iphoneCool, iphoneMono)
    }

    fun getAllPresets(): List<MasterPreset> = getBuiltInPresets() + getCustomPresets()

    fun getCustomPresets(): List<MasterPreset> {
        val raw = prefs.getString("custom_presets_json", null) ?: return emptyList()
        return try {
            val arr = JSONArray(raw)
            val list = mutableListOf<MasterPreset>()
            for (i in 0 until arr.length()) {
                list.add(fromJson(arr.getJSONObject(i)))
            }
            list
        } catch (_: Exception) {
            emptyList()
        }
    }

    fun saveCustomPreset(preset: MasterPreset) {
        val existing = getCustomPresets().filterNot { it.id == preset.id }.toMutableList()
        existing.add(preset.deepCopy(builtIn = false))
        val arr = JSONArray()
        existing.forEach { arr.put(toJson(it)) }
        prefs.edit().putString("custom_presets_json", arr.toString()).apply()
    }

    fun deleteCustomPreset(id: String) {
        val remaining = getCustomPresets().filterNot { it.id == id }
        val arr = JSONArray()
        remaining.forEach { arr.put(toJson(it)) }
        prefs.edit().putString("custom_presets_json", arr.toString()).apply()
    }

    fun exportAllAsJson(): String {
        val arr = JSONArray()
        getAllPresets().forEach { arr.put(toJson(it)) }
        return arr.toString(2)
    }

    fun loadSettings(): AppSettings {
        return AppSettings(
            accentTheme = runCatching { AccentTheme.valueOf(prefs.getString("accent_theme", AccentTheme.YELLOW.name)!!) }
                .getOrDefault(AccentTheme.YELLOW),
            eisEnabled = prefs.getBoolean("eis_enabled", true),
            gridMode = runCatching { GridMode.valueOf(prefs.getString("grid_mode", GridMode.RULE_OF_THIRDS.name)!!) }
                .getOrDefault(GridMode.RULE_OF_THIRDS),
            horizonLevel = prefs.getBoolean("horizon_level", true),
            shutterSound = prefs.getBoolean("shutter_sound", true),
            mirrorFrontCamera = prefs.getBoolean("mirror_front", true),
            peakingColor = runCatching { PeakingColor.valueOf(prefs.getString("peaking_color", PeakingColor.GREEN.name)!!) }
                .getOrDefault(PeakingColor.GREEN),
            sensorWarmthOffset = prefs.getFloat("sensor_warmth", 0f),
            sensorTintOffset = prefs.getFloat("sensor_tint", 0f)
        )
    }

    fun saveSettings(s: AppSettings) {
        prefs.edit()
            .putString("accent_theme", s.accentTheme.name)
            .putBoolean("eis_enabled", s.eisEnabled)
            .putString("grid_mode", s.gridMode.name)
            .putBoolean("horizon_level", s.horizonLevel)
            .putBoolean("shutter_sound", s.shutterSound)
            .putBoolean("mirror_front", s.mirrorFrontCamera)
            .putString("peaking_color", s.peakingColor.name)
            .putFloat("sensor_warmth", s.sensorWarmthOffset)
            .putFloat("sensor_tint", s.sensorTintOffset)
            .apply()
    }

    private fun toJson(p: MasterPreset): JSONObject {
        val obj = JSONObject()
        obj.put("id", p.id)
        obj.put("name", p.name)
        p.iso?.let { obj.put("iso", it) }
        p.shutterNs?.let { obj.put("shutterNs", it) }
        obj.put("evSteps", p.evSteps)
        obj.put("wbKelvin", p.wbKelvin)
        obj.put("wbManual", p.wbManual)
        p.focusDistance?.let { obj.put("focusDistance", it.toDouble()) }
        obj.put("warmth", p.warmth.toDouble())
        obj.put("tint", p.tint.toDouble())
        obj.put("contrast", p.contrast.toDouble())
        obj.put("highlightRoll", p.highlightRoll.toDouble())
        obj.put("shadowLift", p.shadowLift.toDouble())
        obj.put("monoMode", p.monoMode)
        obj.put("ambiance", p.ambiance.toDouble())
        obj.put("splitHiHue", p.splitHiHue.toDouble())
        obj.put("splitHiSat", p.splitHiSat.toDouble())
        obj.put("splitShHue", p.splitShHue.toDouble())
        obj.put("splitShSat", p.splitShSat.toDouble())
        obj.put("grain", p.grain.toDouble())
        obj.put("vignette", p.vignette.toDouble())
        p.lutUri?.let { obj.put("lutUri", it) }
        obj.put("lutIntensity", p.lutIntensity.toDouble())

        val hslArr = JSONArray()
        p.hslBands.forEach { b ->
            hslArr.put(JSONObject().apply {
                put("h", b.hue.toDouble())
                put("s", b.saturation.toDouble())
                put("l", b.luminance.toDouble())
            })
        }
        obj.put("hsl", hslArr)
        return obj
    }

    private fun fromJson(o: JSONObject): MasterPreset {
        val bands = MutableList(8) { HslBand() }
        val hslArr = o.optJSONArray("hsl")
        if (hslArr != null) {
            for (i in 0 until minOf(8, hslArr.length())) {
                val b = hslArr.getJSONObject(i)
                bands[i] = HslBand(
                    hue = b.optDouble("h", 0.0).toFloat(),
                    saturation = b.optDouble("s", 0.0).toFloat(),
                    luminance = b.optDouble("l", 0.0).toFloat()
                )
            }
        }
        return MasterPreset(
            id = o.optString("id", "custom_${System.currentTimeMillis()}"),
            name = o.optString("name", "Custom"),
            isBuiltIn = false,
            iso = if (o.has("iso")) o.getInt("iso") else null,
            shutterNs = if (o.has("shutterNs")) o.getLong("shutterNs") else null,
            evSteps = o.optInt("evSteps", 0),
            wbKelvin = o.optInt("wbKelvin", 5500),
            wbManual = o.optBoolean("wbManual", false),
            focusDistance = if (o.has("focusDistance")) o.getDouble("focusDistance").toFloat() else null,
            warmth = o.optDouble("warmth", 0.08).toFloat(),
            tint = o.optDouble("tint", 0.02).toFloat(),
            contrast = o.optDouble("contrast", 0.12).toFloat(),
            highlightRoll = o.optDouble("highlightRoll", 0.30).toFloat(),
            shadowLift = o.optDouble("shadowLift", 0.14).toFloat(),
            monoMode = o.optBoolean("monoMode", false),
            ambiance = o.optDouble("ambiance", 0.0).toFloat(),
            hslBands = bands,
            splitHiHue = o.optDouble("splitHiHue", 0.10).toFloat(),
            splitHiSat = o.optDouble("splitHiSat", 0.0).toFloat(),
            splitShHue = o.optDouble("splitShHue", 0.58).toFloat(),
            splitShSat = o.optDouble("splitShSat", 0.0).toFloat(),
            grain = o.optDouble("grain", 0.0).toFloat(),
            vignette = o.optDouble("vignette", 0.0).toFloat(),
            lutUri = o.optString("lutUri", null).takeIf { !it.isNullOrEmpty() },
            lutIntensity = o.optDouble("lutIntensity", 0.85).toFloat()
        )
    }
}
