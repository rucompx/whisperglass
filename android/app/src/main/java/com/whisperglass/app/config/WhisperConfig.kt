package com.whisperglass.app.config

import android.content.Context

enum class WhisperMode(val id: String, val label: String, val shortLabel: String) {
    TR_TO_EN("tr_to_en", "TR → EN Whisper", "TR → EN"),
    BILINGUAL("bilingual", "Two-Way (TR ↔ EN)", "TR ↔ EN"),
    STRICT_GATE("strict_gate", "Only When Addressed", "STRICT");

    companion object {
        fun fromId(id: String?): WhisperMode = entries.firstOrNull { it.id == id } ?: TR_TO_EN
    }
}

enum class GateSensitivity(val id: String, val label: String) {
    STRICT("strict", "Strict (Direct Address Only)"),
    BALANCED("balanced", "Balanced (Recommended)"),
    OPEN("open", "Sensitive (Catch Nearby Speech)");

    companion object {
        fun fromId(id: String?): GateSensitivity = entries.firstOrNull { it.id == id } ?: BALANCED
    }
}

data class WhisperConfig(
    val apiKey: String = "",
    val model: String = DEFAULT_MODEL,
    val apiVersion: String = "v1beta",
    val voiceName: String = "Kore",
    val mode: WhisperMode = WhisperMode.TR_TO_EN,
    val wearerName: String = "Wearer",
    val wearerAliases: String = "",
    val nativeLang: String = "English",
    val foreignLang: String = "Turkish",
    val replyInForeign: Boolean = true,
    val translateOtherTurkishToEnglish: Boolean = true,
    val voiceIdEnabled: Boolean = true,
    val voiceMatchThreshold: Float = 0.40f,
    val contextNote: String = "",
    val sensitivity: GateSensitivity = GateSensitivity.BALANCED,
    val proactiveAudio: Boolean = false,
    val noiseGateDb: Int = -54,
    val whisperVolume: Float = 0.95f,
    val cameraEnabled: Boolean = false,
    val cameraFps: Float = 0.5f,
    val useBluetoothSco: Boolean = false,
    val musicFilterEnabled: Boolean = true,
    /** Text of the conversations, only on this phone. Off until the wearer turns it on. */
    val keepHistory: Boolean = false
)

/** Translates while people speak. See GeminiLiveClient for why this is not gemini-4-live-translate. */
const val DEFAULT_MODEL = "gemini-3.5-live-translate-preview"

object ConfigStore {
    private const val PREFS = "whisperglass_prefs"
    private const val KEY_LAST_SEEN_VERSION_CODE = "lastSeenVersionCode"
    private const val KEY_NOTICE_ACCEPTED = "noticeAccepted_v28"
    private const val KEY_SETUP_DONE = "setupDone_v28"

    fun getLastSeenVersionCode(context: Context): Int {
        return context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getInt(KEY_LAST_SEEN_VERSION_CODE, 0)
    }

    /** The wearer has read what happens with the sound. Translation does not start before that. */
    fun isNoticeAccepted(context: Context): Boolean =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getBoolean(KEY_NOTICE_ACCEPTED, false)

    fun setNoticeAccepted(context: Context) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putBoolean(KEY_NOTICE_ACCEPTED, true).apply()
    }

    /** The new user has seen the earphone and voice steps. */
    fun isSetupDone(context: Context): Boolean =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getBoolean(KEY_SETUP_DONE, false)

    fun setSetupDone(context: Context) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putBoolean(KEY_SETUP_DONE, true).apply()
    }

    fun setLastSeenVersionCode(context: Context, versionCode: Int) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit()
            .putInt(KEY_LAST_SEEN_VERSION_CODE, versionCode)
            .apply()
    }

    fun load(context: Context): WhisperConfig {
        val p = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val storedMode = p.getString("mode_v12", null)
        val mode = WhisperMode.fromId(storedMode)
        return WhisperConfig(
            apiKey = p.getString("apiKey", "") ?: "",
            model = p.getString("model_v27", DEFAULT_MODEL) ?: DEFAULT_MODEL,
            apiVersion = p.getString("apiVersion", "v1beta") ?: "v1beta",
            voiceName = p.getString("voiceName", "Kore") ?: "Kore",
            mode = mode,
            wearerName = p.getString("wearerName", "Wearer") ?: "Wearer",
            wearerAliases = p.getString("wearerAliases", "") ?: "",
            nativeLang = p.getString("nativeLang", "English") ?: "English",
            foreignLang = p.getString("foreignLang", "Turkish") ?: "Turkish",
            replyInForeign = p.getBoolean("replyInForeign", true),
            translateOtherTurkishToEnglish = p.getBoolean("translateOtherTurkishToEnglish", true),
            voiceIdEnabled = p.getBoolean("voiceIdEnabled", true),
            voiceMatchThreshold = p.getFloat("voiceMatchThreshold_v22", 0.40f).coerceIn(0.25f, 0.60f),
            contextNote = p.getString("contextNote", "") ?: "",
            sensitivity = GateSensitivity.fromId(p.getString("sensitivity", GateSensitivity.BALANCED.id)),
            proactiveAudio = p.getBoolean("proactiveAudio_v12", false),
            noiseGateDb = p.getInt("noiseGateDb_v20", -54).coerceIn(-64, -24),
            whisperVolume = p.getFloat("whisperVolume", 0.95f),
            cameraEnabled = p.getBoolean("cameraEnabled_v12", false),
            cameraFps = p.getFloat("cameraFps", 0.5f),
            useBluetoothSco = p.getBoolean("useBluetoothSco", false),
            musicFilterEnabled = p.getBoolean("musicFilterEnabled_v24", true),
            keepHistory = p.getBoolean("keepHistory", false)
        )
    }

    fun save(context: Context, c: WhisperConfig) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            .putString("apiKey", c.apiKey)
            .putString("model_v27", c.model)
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
            .putFloat("voiceMatchThreshold_v22", c.voiceMatchThreshold)
            .putString("contextNote", c.contextNote)
            .putString("sensitivity", c.sensitivity.id)
            .putBoolean("proactiveAudio_v12", c.proactiveAudio)
            .putInt("noiseGateDb_v20", c.noiseGateDb)
            .putFloat("whisperVolume", c.whisperVolume)
            .putBoolean("cameraEnabled_v12", c.cameraEnabled)
            .putFloat("cameraFps", c.cameraFps)
            .putBoolean("useBluetoothSco", c.useBluetoothSco)
            .putBoolean("musicFilterEnabled_v24", c.musicFilterEnabled)
            .putBoolean("keepHistory", c.keepHistory)
            .apply()
    }
}
