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
            title = "Başkası Türkçe Konuşuyor → İngilizce Prompt",
            ambient = "Başka Kişi (TR): \"Teslimatı gelecek cuma gününe çekebileceğimizi söyle.\"",
            visualCue = "Farklı konuşmacı (%44 ses benzerliği)",
            acousticCue = "Türkçe konuşma → İngilizceye çevrildi",
            directedToWearer = true,
            confidencePct = 96,
            verdict = "TR → EN FISILDANDI",
            whisperText = "We can move the delivery up to next Friday.",
            whisperLang = "en-US"
        ),
        DemoScenario(
            title = "Başkası Türkçe Soru Soruyor → İngilizce Prompt",
            ambient = "Başka Kişi (TR): \"Bunun fiyatını ve teslim süresini ne zaman netleştiririz?\"",
            visualCue = "Farklı konuşmacı (%49 ses benzerliği)",
            acousticCue = "Türkçe soru → İngilizce prompt",
            directedToWearer = true,
            confidencePct = 95,
            verdict = "TR → EN FISILDANDI",
            whisperText = "When can we finalize the price and delivery timeline?",
            whisperLang = "en-US"
        ),
        DemoScenario(
            title = "Kendi Sesin (Çevrilmez)",
            ambient = "Sen (TR): \"Tamam, şimdi onlara bunu aktarıyorum.\"",
            visualCue = "Kendi ses profilin eşleşti (%89)",
            acousticCue = "Cihaz içi ses izi engeli AKTİF",
            directedToWearer = false,
            confidencePct = 89,
            verdict = "KENDİ SESİN — ÇEVRİLMEDİ",
            whisperText = null
        ),
        DemoScenario(
            title = "Ortam Gürültüsü / Kısa Onay",
            ambient = "Arka plan: \"Hıhı, tamam...\" + klavye sesi",
            visualCue = "Anlamlı cümle yok",
            acousticCue = "Gürültü kapısı / kısa tepki",
            directedToWearer = false,
            confidencePct = 10,
            verdict = "SESSİZ KALDI",
            whisperText = null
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

        val ownVoiceBlock = if (hasEnrolledVoice) {
            """
            WEARER OWN-VOICE EXCLUSION (STRICT):
            - A reference audio sample of the WEARER'S OWN VOICE was provided at session start.
            - NEVER translate, repeat, or reply to anything spoken in the wearer's own voice (whether Turkish or English). Stay 100% silent when the wearer speaks.
            """.trimIndent()
        } else {
            """
            WEARER OWN-VOICE EXCLUSION:
            - Do NOT echo or translate the wearer's own close-mic self-speech; only translate OTHER people speaking.
            """.trimIndent()
        }

        val visualBlock = if (config.cameraEnabled) {
            "CAMERA RULE: Use camera frames ONLY to check gaze/who is speaking to the wearer. NEVER read, describe, or translate text, screens, or objects in the camera image."
        } else {
            "AUDIO-ONLY MODE: Rely purely on speech audio."
        }

        return when (config.mode) {
            WhisperMode.TR_TO_EN -> """
                You are a live simultaneous Turkish-to-English earpiece translator.
                - Translate EVERY Turkish sentence you hear into clear, natural, concise ENGLISH immediately.
                - OUTPUT LANGUAGE: ENGLISH ONLY. Never speak Turkish.
                - Never add filler like "Translation:", "He said", or "Sure". Speak ONLY the direct English translation.
                - If the speaker is asking a DIRECT QUESTION to the listener (using "sen/siz/you" or asking for an answer/decision), start with "Question for you: " followed immediately by the English question.
                - Otherwise, whisper ONLY the direct English translation.
                - Only stay silent during coughing, keyboard noise, or pure silence.
                $contextBlock
            """.trimIndent()

            WhisperMode.BILINGUAL -> """
                You are a live simultaneous Turkish ↔ English earpiece translator.
                - Whenever you hear TURKISH → immediately whisper ONLY the natural ENGLISH translation (zero filler).
                - Whenever you hear ENGLISH → immediately whisper ONLY a concise TURKISH translation (zero filler).
                - If someone asks a direct question to the listener, start with "Question for you: " (if Turkish input) or "Sana soru: " (if English input).
                $contextBlock
            """.trimIndent()

            WhisperMode.STRICT_GATE -> {
                val sensRule = when (config.sensitivity) {
                    GateSensitivity.STRICT -> "When in doubt, STAY SILENT. Only whisper if the speaker clearly addresses the wearer by name, eye contact, or direct 2nd-person prompt."
                    GateSensitivity.BALANCED -> "Ignore side conversations between third parties, TV, and background chatter; activate when someone speaks to the wearer."
                    GateSensitivity.OPEN -> "Capture nearby clear speech directed at the wearer; ignore distant background chatter and wearer's own voice."
                }
                """
                You are an ultra-low-latency earpiece prompter with STRICT addressee filtering.

                RULES:
                - Filter: $sensRule
                - If another person speaks TURKISH to the wearer → whisper ONLY the direct, natural ENGLISH prompt (English only, zero filler).
                - If another person asks the wearer a direct question in ENGLISH → whisper a very short Turkish meaning + 1-sentence ready English answer.
                - If two other people are talking to each other, or it's TV/background noise → STAY 100% SILENT.

                $ownVoiceBlock
                $visualBlock
                WEARER: $identityLine$contextBlock
                """.trimIndent()
            }
        }
    }
}
