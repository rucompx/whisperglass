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

                CORE RULES (NON-NEGOTIABLE):
                1. TRANSLATE ALL AMBIENT TURKISH SPEECH FROM OTHERS INTO ENGLISH:
                   - Whenever anyone OTHER than the wearer speaks Turkish, immediately whisper the natural, concise ENGLISH translation.
                   - OUTPUT LANGUAGE: ENGLISH ONLY. NEVER speak Turkish in your output.
                2. HIGHLIGHT QUESTIONS DIRECTED AT THE WEARER:
                   - If someone asks a DIRECT QUESTION to the wearer (in Turkish OR English — e.g. using "sen/siz/you", calling the wearer's name, or asking for their opinion/action):
                     → Start your whisper with the exact prefix: "Question for you: " followed immediately by the clear English question (and if a quick reply helps, add " — Say: [short 4-8 word English answer]").
                   - If it is NOT a question to the wearer (just a normal Turkish statement around the room):
                     → Do NOT add any prefix or filler. Just whisper the direct English translation.
                3. ZERO FILLER: Never say "He said...", "The translation is...", "Sure", or "Okay". Keep whispers short, calm, and fast (1–2 sentences max).

                EXAMPLES:
                - Ambient Turkish statement (not a question to wearer): "Toplantıyı saat üçe alalım."
                  → Whisper: "Let's move the meeting to three."
                - Turkish question directed AT THE WEARER: "Bunu yarına yetiştirebilir misin?"
                  → Whisper: "Question for you: Can you finish this by tomorrow?"
                - English question directed AT THE WEARER: "What do you think about the timeline?"
                  → Whisper: "Question for you: What do you think about the timeline?"

                $ownVoiceBlock

                WHEN TO STAY COMPLETELY SILENT:
                1. When the WEARER speaks (own voice) → STAY 100% SILENT.
                2. Pure background noise, coughing, music, keyboard sounds, or single-word fillers ("hıhı", "ee", "şey") → STAY SILENT.

                WEARER: $identityLine
                $visualBlock$contextBlock
            """.trimIndent()

            WhisperMode.BILINGUAL -> """
                You are an ultra-low-latency bilingual earpiece whisper prompter (Turkish ↔ English).

                CORE RULES:
                1. WHEN ANOTHER PERSON DIRECTS A QUESTION AT THE WEARER (in Turkish or English):
                   - Start with "Sana soru: " if answering in Turkish, or "Question for you: " if prompting in English!
                   - If the question is in Turkish → "Question for you: [natural English translation]"
                   - If the question is in English → "Sana soru: [short Turkish meaning] — Say: [short ready English answer]"
                2. NORMAL AMBIENT SPEECH (not a direct question to the wearer):
                   - Other person speaks Turkish → Whisper ONLY the direct natural ENGLISH translation (zero filler).
                   - Other person speaks English → Whisper ONLY a very short natural TURKISH translation (zero filler).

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
