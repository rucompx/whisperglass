package com.whisperglass.app.prompt

import com.whisperglass.app.config.GateSensitivity
import com.whisperglass.app.config.WhisperConfig
import com.whisperglass.app.config.WhisperMode

data class DemoScenario(
    val title: String,
    val ambient: String,
    val visualCue: String,
    val acousticCue: String,
    val directedToWearer: Boolean,
    val confidencePct: Int,
    val verdict: String,
    val whisperText: String?,
    val whisperLang: String = "en-US"
)

object PromptEngine {

    val SUPPORTED_MODELS = listOf(
        "gemini-live-1",
        "gemini-4-live",
        "gemini-4-live-translate",
        "gemini-2.5-flash-native-audio-preview-12-2025"
    )

    val PRESET_VOICES = listOf("Kore", "Charon", "Puck", "Aoede", "Fenrir")

    val DEMO_SCENARIOS = listOf(
        DemoScenario(
            title = "Yakındaki Kişi Türkçe Konuşuyor → Direkt İngilizce",
            ambient = "Yakın Konuşmacı (TR): \"Teslimatı gelecek cuma gününe çekebileceğimizi söyle.\"",
            visualCue = "CAM++ Farklı konuşmacı (%24 benzerlik) · Öncelik #1 YAKIN",
            acousticCue = "Türkçe konuşma → İngilizceye çevrildi",
            directedToWearer = true,
            confidencePct = 97,
            verdict = "YAKIN · TR → EN FISILDANDI",
            whisperText = "We can move the delivery up to next Friday.",
            whisperLang = "en-US"
        ),
        DemoScenario(
            title = "Sana Soru Yöneltildi → Uyarı Tonu + Çeviri",
            ambient = "Başka Kişi (TR): \"Bunun fiyatını ve teslim süresini ne zaman netleştiririz?\"",
            visualCue = "CAM++ Farklı konuşmacı (%29 benzerlik) · Sana Soru",
            acousticCue = "Türkçe soru → İngilizce prompt",
            directedToWearer = true,
            confidencePct = 96,
            verdict = "SANA SORU · TR → EN",
            whisperText = "Question for you: When can we finalize the price and delivery timeline?",
            whisperLang = "en-US"
        ),
        DemoScenario(
            title = "Kendi Sesin (Nöral CAM++ Engeli)",
            ambient = "Sen (TR): \"Tamam, şimdi onlara bunu aktarıyorum.\"",
            visualCue = "CAM++ Kendi ses profilin eşleşti (%79)",
            acousticCue = "Cihaz içi nöral ses izi engeli AKTİF",
            directedToWearer = false,
            confidencePct = 79,
            verdict = "KENDİ SESİN — ENGELLENDİ",
            whisperText = null
        ),
        DemoScenario(
            title = "Uzaktaki Konuşmacı → Normalize Edilip Kuyruktan Çevrildi",
            ambient = "Uzak Konuşmacı (TR, -44 dB): \"Toplantı yarın saat ona ertelendi.\"",
            visualCue = "CAM++ Farklı konuşmacı (%21) · -16 dBFS güçlendirme · Kuyruk #2",
            acousticCue = "Uzak konuşma → netleştirilip çevrildi",
            directedToWearer = true,
            confidencePct = 94,
            verdict = "UZAK · TR → EN FISILDANDI",
            whisperText = "The meeting has been postponed to ten tomorrow.",
            whisperLang = "en-US"
        )
    )

    fun buildSystemInstruction(config: WhisperConfig, hasEnrolledVoice: Boolean = false): String {
        val aliases = config.wearerAliases
            .split(",")
            .map { it.trim() }
            .filter { it.isNotEmpty() }

        val identityLine = if (aliases.isNotEmpty()) {
            "${config.wearerName.ifBlank { "Kullanıcı" }} (${aliases.joinToString(", ")})"
        } else {
            config.wearerName.ifBlank { "Kullanıcı" }
        }

        val contextBlock = if (config.contextNote.isNotBlank()) {
            "\nACTIVE CONTEXT / DOMAIN NOTE: ${config.contextNote.trim()}"
        } else ""

        val ownVoiceNote = if (hasEnrolledVoice) {
            "Note: The wearer's own voice is already filtered out on-device by a neural speaker verifier, so every incoming audio clip is from ANOTHER speaker."
        } else {
            "Translate other people's speech cleanly and concisely."
        }

        val visualBlock = if (config.cameraEnabled) {
            "CAMERA RULE: Use camera frames ONLY to check gaze/who is speaking to the wearer. NEVER read, describe, or translate text, screens, or objects in the camera image."
        } else {
            "AUDIO-ONLY MODE: Rely purely on speech audio."
        }

        return when (config.mode) {
            WhisperMode.TR_TO_EN -> """
                You are a live simultaneous Turkish-to-English earpiece translator receiving pre-segmented speech turns.
                - $ownVoiceNote
                - STRICT LANGUAGE FILTER: Translate ONLY speech spoken in TURKISH into clear, natural, concise ENGLISH.
                - IF THE INCOMING AUDIO IS ALREADY IN ENGLISH (or any non-Turkish language): STAY 100% SILENT and output ZERO audio! NEVER repeat, paraphrase, confirm, or answer English speech.
                - OUTPUT LANGUAGE: ENGLISH ONLY. Never speak Turkish.
                - Never add filler like "Translation:", "He said", "Sure", or explanations. Speak ONLY the direct English translation.
                - If a Turkish speaker is asking a DIRECT QUESTION to the listener (using "sen/siz" or asking for an answer/decision), begin with "Question for you: " followed immediately by the English question.
                - Otherwise, whisper ONLY the direct English translation of the Turkish speech.
                - Stay silent during coughing, keyboard noise, pure silence, or English speech.
                $contextBlock
            """.trimIndent()

            WhisperMode.BILINGUAL -> """
                You are a live simultaneous Turkish ↔ English earpiece translator receiving pre-segmented speech turns.
                - $ownVoiceNote
                - Whenever you hear TURKISH → immediately whisper ONLY the natural ENGLISH translation (zero filler).
                - Whenever you hear ENGLISH → immediately whisper ONLY a concise TURKISH translation (zero filler).
                - If someone asks a direct question to the listener, start with "Question for you: " (if Turkish input) or "Sana soru: " (if English input).
                $contextBlock
            """.trimIndent()

            WhisperMode.STRICT_GATE -> {
                val sensRule = when (config.sensitivity) {
                    GateSensitivity.STRICT -> "When in doubt, STAY SILENT. Only whisper if the speaker clearly addresses the wearer by name, eye contact, or direct 2nd-person prompt."
                    GateSensitivity.BALANCED -> "Ignore side conversations between third parties, TV, and background chatter; activate when someone speaks to the wearer."
                    GateSensitivity.OPEN -> "Capture clear speech directed at the wearer; ignore distant background chatter."
                }
                """
                You are an ultra-low-latency earpiece prompter with STRICT addressee filtering.

                RULES:
                - $ownVoiceNote
                - Filter: $sensRule
                - If another person speaks TURKISH to the wearer → whisper ONLY the direct, natural ENGLISH prompt (English only, zero filler).
                - If another person asks the wearer a direct question in ENGLISH → whisper a very short Turkish meaning + 1-sentence ready English answer.
                - If two other people are talking to each other, or it's TV/background noise → STAY 100% SILENT.

                $visualBlock
                WEARER: $identityLine$contextBlock
                """.trimIndent()
            }
        }
    }
}
