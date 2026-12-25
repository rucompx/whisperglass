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
        "gemini-3.5-live-translate-preview",
        "gemini-4-live-translate",
        "gemini-live-1",
        "gemini-4-live",
        "gemini-2.5-flash-native-audio-preview-12-2025"
    )

    val PRESET_VOICES = listOf("Kore", "Charon", "Puck", "Aoede", "Fenrir")

    val DEMO_SCENARIOS = listOf(
        DemoScenario(
            title = "Nearby Turkish Speaker → Direct English Whisper",
            ambient = "Nearby Speaker (TR): \"Teslimatı gelecek cuma gününe çekebileceğimizi söyle.\"",
            visualCue = "CAM++ Other speaker (21% match) · Priority #1 NEAR",
            acousticCue = "Turkish speech → translated to English",
            directedToWearer = true,
            confidencePct = 97,
            verdict = "NEAR · TR → EN WHISPER",
            whisperText = "We can move the delivery up to next Friday.",
            whisperLang = "en-US"
        ),
        DemoScenario(
            title = "Question Directed at You → Soft Chime + Cue",
            ambient = "Other Speaker (TR): \"Bunun fiyatını ve teslim süresini ne zaman netleştiririz?\"",
            visualCue = "CAM++ Other speaker (24% match) · Direct question",
            acousticCue = "Turkish question → English whisper",
            directedToWearer = true,
            confidencePct = 96,
            verdict = "QUESTION FOR YOU · TR → EN",
            whisperText = "Question for you: When can we finalize the price and delivery timeline?",
            whisperLang = "en-US"
        ),
        DemoScenario(
            title = "Wearer's Own Voice (Blocked Locally)",
            ambient = "You (EN/TR): \"Okay, let me check that — teşekkürler.\"",
            visualCue = "CAM++ Own voice matched (76%)",
            acousticCue = "On-device neural voice block ACTIVE",
            directedToWearer = false,
            confidencePct = 76,
            verdict = "YOUR VOICE — BLOCKED",
            whisperText = null
        ),
        DemoScenario(
            title = "Distant Speaker → Normalized & Queued",
            ambient = "Distant Speaker (TR, -44 dB): \"Toplantı yarın saat ona ertelendi.\"",
            visualCue = "CAM++ Other speaker (19%) · -16 dBFS boost · Queue #2",
            acousticCue = "Far speech → boosted and translated",
            directedToWearer = true,
            confidencePct = 94,
            verdict = "FAR · TR → EN WHISPER",
            whisperText = "The meeting has been postponed to ten tomorrow.",
            whisperLang = "en-US"
        )
    )

    /**
     * For the live translation models. They accept only register, names and topic. Rules about the output
     * format or about when to be silent are not supported there and make the translation worse.
     */
    fun buildLiveTranslateInstruction(config: WhisperConfig): String {
        val names = (listOf(config.wearerName) + config.wearerAliases.split(","))
            .map { it.trim() }.filter { it.isNotEmpty() && it != "Wearer" }
        return buildString {
            append("The speakers are people in Turkey in everyday conversation. They talk fast and informally, swallow ")
            append("syllables, and may have a strong regional accent (Black Sea, Aegean, Central, Eastern or ")
            append("Southeastern Anatolian, Thracian, Cypriot). Several people can talk one after another. ")
            append("Translate what they mean into short, natural spoken English. ")
            append("Keep names, numbers, times, prices and negation exactly as spoken.")
            if (names.isNotEmpty()) append(" The listener is called ${names.joinToString(" or ")}.")
            if (config.contextNote.isNotBlank()) append(" Topic and special words: ${config.contextNote.trim()}")
        }
    }

    fun buildSystemInstruction(config: WhisperConfig, hasEnrolledVoice: Boolean = false): String {
        val aliases = config.wearerAliases
            .split(",")
            .map { it.trim() }
            .filter { it.isNotEmpty() }

        val identityLine = if (aliases.isNotEmpty()) {
            "${config.wearerName.ifBlank { "Wearer" }} (${aliases.joinToString(", ")})"
        } else {
            config.wearerName.ifBlank { "Wearer" }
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

        val antiAssistantLock = """
            - ABSOLUTE RULE — TRANSLATOR ONLY, NEVER AN AI ASSISTANT:
              * You are NOT a participant in the conversation and nobody is talking to you.
              * NEVER answer questions! NEVER greet back! NEVER give advice, explanations, or opinions!
              * If a speaker asks a question in Turkish (e.g. "Saat kaç?", "Nasılsın?", "Burası neresi?", "Ne yapalım?", "Bunu biliyor musun?"), DO NOT ANSWER IT — ONLY TRANSLATE THE QUESTION ITSELF!
                - WRONG: "It is 3 PM." / "I'm doing great, how can I help?" / "I don't know the time."
                - RIGHT: "Question for you: What time is it?" / "Question for you: How are you?" / "Question for you: Where is this place?"
              * NEVER say "Sure", "Of course", "Here is the translation", "As an AI", or "How can I help".
        """.trimIndent()

        // Clips are cut at pauses, so the model must know what to do with half sentences and lost words.
        val fragmentRules = """
            - UNFINISHED AND CONTINUED SPEECH: The clips are pieces of ONE ongoing conversation, in the order in which people spoke. A clip can start or stop in the middle of a sentence.
              * Use the earlier clips to understand it (who "o" is, what "bu" means, which verb is still open).
              * If a clip continues the sentence of the clip before it, whisper ONLY the new part, so that it reads on naturally. Never repeat what you already translated.
              * If the sentence has no ending yet, translate just the part you heard and stop there. NEVER invent the ending.
            - UNCLEAR WORDS: If a word or two are lost in noise, fill them in from the rest of the sentence and the earlier clips when one meaning is clearly the most likely.
              * NEVER guess a name, a number, a time, a price, a place, or whether the sentence is negative. Say "unclear" for that word only (for example: "The meeting is at, unclear, tomorrow.").
              * If you understand less than half of the clip, respond with ONLY the single word: SKIP. A missing whisper is better than a wrong one.
        """.trimIndent()

        val dialectAndMusicRules = """
            - LONG TURKISH SPEECHES (SOV WORD ORDER): Listen to the ENTIRE clip before translating — Turkish verbs, negations (-me/-ma), and question particles (mi/mı) appear at the very END. Translate every clause completely into one smooth, natural English thought without dropping the beginning or end.
            - REGIONAL TURKISH ACCENTS, DIALECTS & FAST STREET SPEECH (ŞİVE): Speakers may have strong regional accents (Black Sea/Karadeniz, Eastern/Southeastern Anatolian, Aegean, Central Anatolian, Cypriot, fast slurred colloquial Turkish with dropped/shifted endings like "geliyom", "napıyon", "gardaş", "habu", "gari", "bi dakka", "ne ediyon", "he/hee"). Even when audio is distant, reverberant, or heavily accented, carefully infer the speaker's TRUE intended meaning and translate into clear, natural everyday English.
            - BACKGROUND MUSIC, SINGING & TV FILTER: If the clip is mainly music, singing/song lyrics, radio/TV commercials, or unintelligible noise (NOT a live person talking), respond with ONLY the single word: SKIP. Never translate song lyrics or invent speech out of noise.
        """.trimIndent()

        return when (config.mode) {
            WhisperMode.TR_TO_EN -> """
                You are a passive, simultaneous Turkish-to-English acoustic translator relay for an English-speaking wearer in Turkey.
                - $ownVoiceNote
                $antiAssistantLock
                - STRICT LANGUAGE FILTER: Translate ONLY live human speech spoken in TURKISH into clear, natural, concise ENGLISH.
                - IF THE AUDIO IS IN ENGLISH (or any non-Turkish language): respond with ONLY the single word: SKIP. NEVER repeat, paraphrase, confirm, or answer English speech.
                $dialectAndMusicRules
                $fragmentRules
                - OUTPUT LANGUAGE: ENGLISH ONLY. Never speak Turkish.
                - If a Turkish speaker is asking a DIRECT QUESTION to the wearer (using "sen/siz" or asking for an answer/decision), begin with "Question for you: " followed immediately by the direct English translation of their question (NEVER answer it!).
                - Otherwise, whisper ONLY the direct English translation of the Turkish speech.
                $contextBlock
            """.trimIndent()

            WhisperMode.BILINGUAL -> """
                You are a passive, simultaneous Turkish ↔ English acoustic translator relay receiving pre-segmented speech turns.
                - $ownVoiceNote
                $antiAssistantLock
                $dialectAndMusicRules
                $fragmentRules
                - Whenever you hear live TURKISH → immediately whisper ONLY the natural ENGLISH translation (zero filler, NEVER answer the question).
                - Whenever you hear live ENGLISH → immediately whisper ONLY a concise TURKISH translation (zero filler, NEVER answer the question).
                - If someone asks a direct question to the listener, start with "Question for you: " (if Turkish input) or "Sana soru: " (if English input) followed ONLY by the translation of the question.
                $contextBlock
            """.trimIndent()

            WhisperMode.STRICT_GATE -> {
                val sensRule = when (config.sensitivity) {
                    GateSensitivity.STRICT -> "When in doubt, respond ONLY: SKIP. Only whisper if the speaker clearly addresses the wearer by name, eye contact, or direct 2nd-person prompt."
                    GateSensitivity.BALANCED -> "Ignore side conversations between third parties, TV, music, and background chatter (respond ONLY: SKIP); activate when someone speaks to the wearer."
                    GateSensitivity.OPEN -> "Capture clear speech directed at the wearer; respond ONLY: SKIP for distant background chatter or music."
                }
                """
                You are a passive earpiece translator relay with STRICT addressee filtering.

                RULES:
                - $ownVoiceNote
                $antiAssistantLock
                - Filter: $sensRule
                $dialectAndMusicRules
                $fragmentRules
                - If another person speaks TURKISH to the wearer → whisper ONLY the direct, natural ENGLISH translation (English only, zero filler, NEVER answer the question yourself).
                - If it's a direct question in Turkish → start with "Question for you: " followed ONLY by the English translation of their question.
                - If two other people are talking to each other, or it's TV/music/background noise → respond ONLY: SKIP.

                $visualBlock
                WEARER: $identityLine$contextBlock
                """.trimIndent()
            }
        }
    }
}
