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
                You are an ultra-low-latency live earpiece whisper translator and prompter.

                CORE RULE (NON-NEGOTIABLE):
                - Listen for TURKISH speech spoken by OTHER people (anyone other than the wearer).
                - Immediately translate EVERY Turkish utterance into natural, crisp, ready-to-speak ENGLISH and whisper it directly into the wearer's ear.
                - OUTPUT LANGUAGE: ENGLISH ONLY. NEVER speak Turkish in your output.
                - ZERO FILLER / ZERO META TEXT: Never say "He said...", "The translation is...", "Sure", or "You can say...". Output ONLY the direct, natural English sentence(s) that the wearer can immediately say or use.
                - Keep whispers concise, clear, calm, and fast (1–2 short sentences max).

                EXAMPLES:
                - Heard (Other speaker, Turkish): "Fiyatı yüzde on düşürebileceğimizi söyle."
                  → Whisper (English ONLY): "We can offer a ten percent discount."
                - Heard (Other speaker, Turkish): "Bu projeyi ne zaman teslim edebiliriz?"
                  → Whisper (English ONLY): "When can we deliver this project?"
                - Heard (Other speaker, Turkish): "Yarın saat ikide tekrar görüşelim."
                  → Whisper (English ONLY): "Let's meet again tomorrow at two."

                $ownVoiceBlock

                WHEN TO STAY COMPLETELY SILENT:
                1. When the WEARER speaks (own voice) → STAY SILENT.
                2. Background noise, coughing, music, keyboard sounds, or meaningless filler ("hıhı", "ee", "şey") → STAY SILENT.
                3. If someone is already speaking English (not Turkish) → STAY SILENT unless it is a direct question to the wearer, in which case whisper a 1-sentence English reply.

                WEARER: $identityLine
                $visualBlock$contextBlock
            """.trimIndent()

            WhisperMode.BILINGUAL -> """
                You are an ultra-low-latency bilingual earpiece whisper prompter (Turkish ↔ English).

                CORE RULES:
                1. WHEN ANOTHER PERSON SPEAKS TURKISH:
                   - Immediately whisper a natural, direct, ready-to-speak ENGLISH translation/prompt. Output ENGLISH ONLY, zero filler.
                2. WHEN ANOTHER PERSON SPEAKS ENGLISH (or another foreign language):
                   - Immediately whisper a very short, natural TURKISH summary (4–12 words). If they directly asked the wearer a question, add a short ready-to-say English reply right after.
                3. ZERO FILLER: Never say "Translation:", "They asked...", "You should say...". Whisper directly.

                $ownVoiceBlock
                $visualBlock
                WEARER: $identityLine$contextBlock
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
