package dev.aicamera.app

import android.content.Context
import org.json.JSONObject

internal class ProfessionalPresetStore(context: Context) {
    private val prefs=context.getSharedPreferences("professional_presets",Context.MODE_PRIVATE)
    fun names(): List<String> = prefs.getStringSet("names",emptySet()).orEmpty().toList().sorted()
    fun save(name: String, settings: ProfessionalSettings) {
        val value=settings.bundle()
        val json=JSONObject().put("iso",if(value.containsKey("iso")) value.getInt("iso") else JSONObject.NULL)
            .put("ns",if(value.containsKey("ns")) value.getLong("ns") else JSONObject.NULL)
            .put("focus",if(value.containsKey("focus")) value.getFloat("focus") else JSONObject.NULL)
            .put("wb",if(value.containsKey("wb")) value.getInt("wb") else JSONObject.NULL)
            .put("afMode",if(value.containsKey("afMode")) value.getInt("afMode") else JSONObject.NULL)
            .put("antibanding",if(value.containsKey("antibanding")) value.getInt("antibanding") else JSONObject.NULL)
            .put("noiseReduction",if(value.containsKey("noiseReduction")) value.getInt("noiseReduction") else JSONObject.NULL)
            .put("edgeMode",if(value.containsKey("edgeMode")) value.getInt("edgeMode") else JSONObject.NULL)
        val names=prefs.getStringSet("names",emptySet()).orEmpty().toMutableSet();names.add(name)
        prefs.edit().putStringSet("names",names).putString(name,json.toString()).apply()
    }
    fun delete(name: String) {
        val names=prefs.getStringSet("names",emptySet()).orEmpty().toMutableSet()
        if (names.remove(name)) prefs.edit().putStringSet("names",names).remove(name).apply()
    }
    fun load(name: String): ProfessionalSettings? = runCatching {
        val value=JSONObject(prefs.getString(name,null) ?: return null)
        ProfessionalSettings(
            value.optInt("iso").takeIf { value.has("iso") && !value.isNull("iso") },
            value.optLong("ns").takeIf { value.has("ns") && !value.isNull("ns") },
            value.optDouble("focus").toFloat().takeIf { value.has("focus") && !value.isNull("focus") },
            value.optInt("wb").takeIf { value.has("wb") && !value.isNull("wb") },
            value.optInt("afMode").takeIf { value.has("afMode") && !value.isNull("afMode") },
            value.optInt("antibanding").takeIf { value.has("antibanding") && !value.isNull("antibanding") },
            value.optInt("noiseReduction").takeIf { value.has("noiseReduction") && !value.isNull("noiseReduction") },
            value.optInt("edgeMode").takeIf { value.has("edgeMode") && !value.isNull("edgeMode") })
    }.getOrNull()
}
