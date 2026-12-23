package com.whisperglass.app.config

import android.content.Context

enum class WhisperMode(val id: String, val label: String, val shortLabel: String) {
    TR_TO_EN("tr_to_en", "TR → EN Fısıltı", "TR → EN"),
    BILINGUAL("bilingual", "Çift Yönlü (TR ↔ EN)", "TR ↔ EN"),
    STRICT_GATE("strict_gate", "Sadece Bana Sorulursa", "SIKI FİLTRE");

    companion object {
        fun fromId(id: String?): WhisperMode = entries.firstOrNull { it.id == id } ?: TR_TO_EN
    }
}

enum class GateSensitivity(val id: String, val label: String) {
    STRICT("strict", "Sıkı (Sadece Kesin Hitap)"),
    BALANCED("balanced", "Dengeli (Önerilen)"),
    OPEN("open", "Hassas (Yakın Konuşmaları Kaçırma)");

    companion object {
        fun fromId(id: String?): GateSensitivity = entries.firstOrNull { it.id == id } ?: BALANCED
    }
}

data class WhisperConfig(
    val apiKey: String = "",
    val model: String = "gemini-live-1",
    val apiVersion: String = "v1beta",
    val voiceName: String = "Kore",
    val mode: WhisperMode = WhisperMode.TR_TO_EN,
    val wearerName: String = "Kullanıcı",
    val wearerAliases: String = "",
    val nativeLang: String = "Türkçe",
    val foreignLang: String = "İngilizce",
    val replyInForeign: Boolean = true,
    val translateOtherTurkishToEnglish: Boolean = true,
    val voiceIdEnabled: Boolean = true,
    val voiceMatchThreshold: Float = 0.78f,
    val contextNote: String = "",
    val sensitivity: GateSensitivity = GateSensitivity.BALANCED,
    val proactiveAudio: Boolean = false,
    val noiseGateDb: Int = -46,
    val whisperVolume: Float = 0.85f,
    val cameraEnabled: Boolean = false,
    val cameraFps: Float = 0.5f,
    val useBluetoothSco: Boolean = false
)

object ConfigStore {
    private const val PREFS = "whisperglass_prefs"

    fun load(context: Context): WhisperConfig {
        val p = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        // Migrate users upgrading from v1.1.0 smoothly to TR_TO_EN default rule
        val storedMode = p.getString("mode_v12", null)
        val mode = WhisperMode.fromId(storedMode)
        return WhisperConfig(
            apiKey = p.getString("apiKey", "") ?: "",
            model = p.getString("model", "gemini-live-1") ?: "gemini-live-1",
            apiVersion = p.getString("apiVersion", "v1beta") ?: "v1beta",
            voiceName = p.getString("voiceName", "Kore") ?: "Kore",
            mode = mode,
            wearerName = p.getString("wearerName", "Kullanıcı") ?: "Kullanıcı",
            wearerAliases = p.getString("wearerAliases", "") ?: "",
            nativeLang = p.getString("nativeLang", "Türkçe") ?: "Türkçe",
            foreignLang = p.getString("foreignLang", "İngilizce") ?: "İngilizce",
            replyInForeign = p.getBoolean("replyInForeign", true),
            translateOtherTurkishToEnglish = p.getBoolean("translateOtherTurkishToEnglish", true),
            voiceIdEnabled = p.getBoolean("voiceIdEnabled", true),
            voiceMatchThreshold = p.getFloat("voiceMatchThreshold_v12", 0.78f),
            contextNote = p.getString("contextNote", "") ?: "",
            sensitivity = GateSensitivity.fromId(p.getString("sensitivity", GateSensitivity.BALANCED.id)),
            proactiveAudio = p.getBoolean("proactiveAudio_v12", false),
            noiseGateDb = p.getInt("noiseGateDb", -46),
            whisperVolume = p.getFloat("whisperVolume", 0.85f),
            cameraEnabled = p.getBoolean("cameraEnabled_v12", false),
            cameraFps = p.getFloat("cameraFps", 0.5f),
            useBluetoothSco = p.getBoolean("useBluetoothSco", false)
        )
    }

    fun save(context: Context, c: WhisperConfig) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            .putString("apiKey", c.apiKey)
            .putString("model", c.model)
            .putString("apiVersion", c.apiVersion)
            .putString("voiceName", c.voiceName)
            .putString("mode_v12", c.mode.id)
            .putString("wearerName", c.wearerName)
            .putString("wearerAliases", c.wearerAliases)
            .putString("nativeLang", c.nativeLang)
            .putString("foreignLang", c.foreignLang)
            .putBoolean("replyInForeign", c.replyInForeign)
            .putBoolean("translateOtherTurkishToEnglish", c.translateOtherTurkishToEnglish)
            .putBoolean("voiceIdEnabled", c.voiceIdEnabled)
            .putFloat("voiceMatchThreshold_v12", c.voiceMatchThreshold)
            .putString("contextNote", c.contextNote)
            .putString("sensitivity", c.sensitivity.id)
            .putBoolean("proactiveAudio_v12", c.proactiveAudio)
            .putInt("noiseGateDb", c.noiseGateDb)
            .putFloat("whisperVolume", c.whisperVolume)
            .putBoolean("cameraEnabled_v12", c.cameraEnabled)
            .putFloat("cameraFps", c.cameraFps)
            .putBoolean("useBluetoothSco", c.useBluetoothSco)
            .apply()
    }
}
