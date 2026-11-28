package dev.aicamera.app

import android.os.Bundle

/** User's sensor controls, separate from the reversible creative color recipe. */
data class ProfessionalSettings(val iso: Int? = null, val exposureNs: Long? = null,
    val focusDiopters: Float? = null, val whiteBalance: Int? = null,
    val afMode: Int?=null,val antibanding: Int?=null,val noiseReduction: Int?=null,val edgeMode: Int?=null) {
    init {
        require((iso == null) == (exposureNs == null))
        require(iso == null || iso > 0)
        require(exposureNs == null || exposureNs > 0)
        require(focusDiopters == null || focusDiopters.isFinite() && focusDiopters >= 0)
    }
    fun bundle() = Bundle().apply {
        iso?.let { putInt("iso", it) };exposureNs?.let { putLong("ns", it) }
        focusDiopters?.let { putFloat("focus", it) };whiteBalance?.let { putInt("wb", it) }
        afMode?.let { putInt("afMode",it) };antibanding?.let { putInt("antibanding",it) }
        noiseReduction?.let { putInt("noiseReduction",it) };edgeMode?.let { putInt("edgeMode",it) }
    }
    companion object {
        fun from(bundle: Bundle?) = runCatching { bundle?.let {
            ProfessionalSettings(if (it.containsKey("iso")) it.getInt("iso") else null,
                if (it.containsKey("ns")) it.getLong("ns") else null,
                if (it.containsKey("focus")) it.getFloat("focus") else null,
                if (it.containsKey("wb")) it.getInt("wb") else null,
                if (it.containsKey("afMode")) it.getInt("afMode") else null,
                if (it.containsKey("antibanding")) it.getInt("antibanding") else null,
                if (it.containsKey("noiseReduction")) it.getInt("noiseReduction") else null,
                if (it.containsKey("edgeMode")) it.getInt("edgeMode") else null)
        } }.getOrNull() ?: ProfessionalSettings()
    }
}
