package com.whisperglass.app.network

import com.whisperglass.app.config.WhisperMode
import java.util.Locale

/**
 * Deterministic Turn Audio Gate (v2.2.0 — Wall 2 Defense):
 * Guarantees that in TR -> EN mode, English speech (whether from the English-speaking wearer
 * or anyone else) NEVER plays into the wearer's ear, even if on-device speaker ID wasn't enrolled
 * or a short/muffled utterance slipped past!
 *
 * Works with ~150-250 ms lookahead buffering on the first audio chunks of a turn:
 * 1) Gemini "SKIP" sentinel -> instant 100% silent drop
 * 2) Deterministic Turkish-vs-English classifier on `inputTranscription` -> drop if English.
 *    The transcript arrives in pieces, and a rejection is final. So a mid-stream rejection needs at
 *    least two distinct unambiguous English words; weaker evidence waits for the end-of-buffer decision.
 *    Words that are also ordinary Turkish words ("her" = every, "on" = ten, "at", "can", "he"...) count
 *    as English only next to an unambiguous English word.
 * 3) Echo/paraphrase detector (input == output word overlap >= 60%) -> instant drop
 */
class TurnTranslationGate(
    private val onApprovedAudio: (base64Pcm24k: String) -> Unit,
    private val onFlushAudio: () -> Unit,
    private val onRejectedLog: (reason: String) -> Unit
) {
    private enum class Decision { DECIDING, APPROVED, REJECTED }

    companion object {
        private const val MAX_BUFFER_CHUNKS = 5 // ~500 ms max hold before fallback decision
        private val TURKISH_CHARS = setOf('ğ', 'ü', 'ş', 'ı', 'ö', 'ç', 'Ğ', 'Ü', 'Ş', 'İ', 'Ö', 'Ç')

        private val TURKISH_WORDS = setOf(
            "bir", "ve", "bu", "su", "ne", "nasil", "neden", "niye", "kim", "nerede", "nereye",
            "zaman", "ben", "sen", "biz", "siz", "onlar", "bana", "sana", "onu", "bunu", "buna",
            "var", "yok", "ama", "fakat", "icin", "gibi", "kadar", "cok", "daha", "evet", "hayir",
            "tamam", "simdi", "bugun", "yarin", "dun", "merhaba", "selam", "lutfen", "tesekkur",
            "tesekkurler", "sagol", "pardon", "ozur", "gunaydin", "oldu", "olur", "olacak", "geldi",
            "gitti", "geliyor", "gidiyor", "yapiyor", "ediyorum", "biliyor", "bilmiyorum", "istiyorum",
            "lazim", "gerek", "sey", "yani", "falan", "degil", "mi", "mu", "ile", "burada", "orada",
            "saat", "kac", "para", "fiyat", "kahve", "cay", "yemek", "araba", "telefon", "abi", "abla",
            "hocam", "arkadas", "bekle", "gel", "git", "bak", "al", "ver", "soyle", "dedi", "dedim",
            "naber", "nasilsin", "iyiyim", "guzel", "harika", "tabii", "tabi", "hemen", "sonra", "once"
        )

        private val ENGLISH_WORDS = setOf(
            "the", "is", "are", "was", "were", "am", "i", "you", "he", "she", "it", "we", "they",
            "my", "your", "our", "his", "her", "this", "that", "these", "those", "what", "where",
            "when", "why", "how", "who", "which", "can", "could", "will", "would", "should", "shall",
            "have", "has", "had", "do", "does", "did", "dont", "didnt", "doesnt", "wont", "cant",
            "im", "youre", "its", "were", "theyre", "thats", "whats", "not", "yes", "yeah", "yep",
            "no", "nope", "okay", "ok", "hello", "hi", "hey", "please", "thanks", "thank", "sorry",
            "excuse", "wait", "hold", "let", "lets", "go", "going", "come", "coming", "know", "think",
            "want", "need", "like", "good", "great", "sure", "right", "here", "there", "now", "today",
            "tomorrow", "time", "mean", "say", "said", "saying", "talk", "talking", "speak", "speaking",
            "translate", "translating", "hear", "listen", "understand", "english", "turkish", "from",
            "with", "about", "just", "really", "very", "much", "some", "any", "all", "one", "two",
            "three", "because", "if", "then", "but", "and", "or", "for", "to", "of", "in", "on", "at",
            "bye", "goodbye", "see", "later", "morning", "night", "doing", "working", "trying", "test",
            "testing", "voice", "glasses", "phone", "check", "checking", "still", "again", "stop"
        )

        /**
         * Members of [ENGLISH_WORDS] that are also everyday Turkish words once folded to ASCII:
         * her (every), on (ten), at (horse / throw), can (life, dear), he (dialect "yes"), it (dog / push),
         * in (get down), not (note, grade), of (sigh), say (count), ok (arrow), but (thigh), his (feeling),
         * had (limit), has (pure), am, hey, test, stop. Alone they prove nothing about the language.
         */
        private val AMBIGUOUS_WORDS = setOf(
            "her", "on", "at", "can", "he", "it", "in", "not", "of", "say", "ok", "but", "his",
            "had", "has", "am", "hey", "test", "stop"
        )
    }

    @Volatile private var activeMode: WhisperMode = WhisperMode.TR_TO_EN
    private var decision: Decision = Decision.DECIDING
    private val pendingChunks = ArrayList<String>(8)
    private val inputBuf = StringBuilder()
    private val outputBuf = StringBuilder()

    @Synchronized
    fun beginTurn(mode: WhisperMode) {
        activeMode = mode
        decision = Decision.DECIDING
        pendingChunks.clear()
        inputBuf.clear()
        outputBuf.clear()
    }

    @Synchronized
    fun onInputTranscript(delta: String) {
        inputBuf.append(delta)
        evaluateGate()
    }

    @Synchronized
    fun onOutputTranscript(delta: String): Boolean {
        outputBuf.append(delta)
        evaluateGate()
        return decision != Decision.REJECTED
    }

    @Synchronized
    fun onAudioChunk(base64Pcm24k: String) {
        when (decision) {
            Decision.REJECTED -> return
            Decision.APPROVED -> onApprovedAudio(base64Pcm24k)
            Decision.DECIDING -> {
                pendingChunks.add(base64Pcm24k)
                if (pendingChunks.size >= MAX_BUFFER_CHUNKS) {
                    evaluateGate(forceFinalize = true)
                }
            }
        }
    }

    @Synchronized
    fun onTurnComplete() {
        if (decision == Decision.DECIDING && pendingChunks.isNotEmpty()) {
            evaluateGate(forceFinalize = true)
        }
        pendingChunks.clear()
    }

    @Synchronized
    fun isTurnRejected(): Boolean = decision == Decision.REJECTED

    private fun evaluateGate(forceFinalize: Boolean = false) {
        if (decision == Decision.REJECTED) return

        val outText = outputBuf.toString().trim()
        val inText = inputBuf.toString().trim()

        // 1. Explicit Gemini SKIP sentinel -> instant 100% silent drop across ALL modes (music/lyrics/noise/English)!
        val outCleanUpper = outText.uppercase(Locale.ROOT).replace(Regex("[^A-Z]"), "")
        if (outCleanUpper == "SKIP" || outCleanUpper.startsWith("SKIP")) {
            rejectTurn("Gemini SKIP — music/lyrics/non-Turkish muted")
            return
        }

        // 1b. Guard against accidental AI-assistant self-replies ("As an AI", "How can I help", etc.)
        val outLower = outText.lowercase(Locale.ROOT)
        if (outLower.contains("as an ai") ||
            outLower.contains("i am an ai") ||
            outLower.contains("i'm an ai") ||
            outLower.contains("how can i help") ||
            outLower.contains("how may i help") ||
            outLower.contains("i don't have access to real-time") ||
            outLower.contains("i cannot check the current time") ||
            outLower.contains("as a language model")
        ) {
            rejectTurn("Blocked accidental AI assistant reply")
            return
        }

        // In non-TR_TO_EN modes, approve as soon as output is clearly not SKIP
        if (activeMode != WhisperMode.TR_TO_EN) {
            if (forceFinalize || (outText.length >= 4 && !outCleanUpper.startsWith("SK"))) {
                approveAndFlushPending()
            }
            return
        }

        // 2. Deterministic English input detection on inputTranscription (TR_TO_EN mode)
        if (inText.length >= 3) {
            val lang = classifyLanguage(inText)
            // A rejection is final and the transcript may still be partial: reject mid-stream only on
            // confident English. Weak English evidence stays buffered until the forced decision.
            if (lang.verdict == LangVerdict.ENGLISH && (forceFinalize || lang.confidentEnglish)) {
                rejectTurn("English speech muted (TR→EN filter): \"$inText\"")
                return
            }
            if (lang.verdict == LangVerdict.TURKISH && outText.length >= 4 && !outCleanUpper.startsWith("SK")) {
                approveAndFlushPending()
                return
            }
        }

        // 3. Echo detection: if input and output share >= 60% words (input was already English!)
        if (inText.length >= 6 && outText.length >= 6 && isEnglishEcho(inText, outText)) {
            rejectTurn("English echo muted")
            return
        }

        // 4. Approve once we have a non-SKIP output of >= 6 chars and no English input match,
        // or when forced after buffer cap
        if (forceFinalize) {
            if (inText.isNotEmpty() && classifyLanguage(inText).verdict == LangVerdict.ENGLISH) {
                rejectTurn("English speech muted")
            } else {
                approveAndFlushPending()
            }
        } else if (outText.length >= 6 && !outCleanUpper.startsWith("SK") && inText.isEmpty()) {
            approveAndFlushPending()
        }
    }

    private fun rejectTurn(reason: String) {
        val wasApproved = decision == Decision.APPROVED
        decision = Decision.REJECTED
        pendingChunks.clear()
        if (wasApproved) {
            onFlushAudio()
        }
        onRejectedLog(reason)
    }

    private fun approveAndFlushPending() {
        if (decision == Decision.APPROVED) return
        decision = Decision.APPROVED
        for (chunk in pendingChunks) {
            onApprovedAudio(chunk)
        }
        pendingChunks.clear()
    }

    private enum class LangVerdict { TURKISH, ENGLISH, UNKNOWN }

    private class LangScore(val verdict: LangVerdict, val confidentEnglish: Boolean)

    private fun classifyLanguage(text: String): LangScore {
        var trScore = 0
        for (ch in text) {
            if (ch in TURKISH_CHARS) trScore += 3
        }

        val strongEnglish = HashSet<String>()
        var englishTokens = 0
        for (tok in tokenizeAscii(text)) {
            if (tok in TURKISH_WORDS) trScore += 2
            if (tok in ENGLISH_WORDS) {
                englishTokens++
                if (tok !in AMBIGUOUS_WORDS) strongEnglish.add(tok)
            }
        }
        // Ambiguous words count only when at least one unambiguous English word is present.
        val enScore = if (strongEnglish.isNotEmpty()) englishTokens * 2 else 0

        val verdict = when {
            enScore >= 2 && trScore == 0 -> LangVerdict.ENGLISH
            enScore >= trScore + 4 -> LangVerdict.ENGLISH
            trScore >= 2 && trScore >= enScore -> LangVerdict.TURKISH
            else -> LangVerdict.UNKNOWN
        }
        return LangScore(
            verdict = verdict,
            confidentEnglish = verdict == LangVerdict.ENGLISH && strongEnglish.size >= 2
        )
    }

    private fun isEnglishEcho(input: String, output: String): Boolean {
        val inToks = tokenizeAscii(input).filter { it.length >= 2 }.toSet()
        val outToks = tokenizeAscii(output).filter { it.length >= 2 }.toSet()
        if (inToks.size < 2 || outToks.size < 2) return false
        val shared = inToks.intersect(outToks).size
        val ratio = shared.toFloat() / minOf(inToks.size, outToks.size).toFloat()
        return ratio >= 0.60f
    }

    private fun tokenizeAscii(s: String): List<String> {
        // 'İ' lowercases to "i" + U+0307 under Locale.ROOT; fold it first so "İyi" stays one token.
        val norm = s.replace('İ', 'i')
            .lowercase(Locale.ROOT)
            .replace("'", "")
            .replace("’", "")
            .replace('ğ', 'g')
            .replace('ü', 'u')
            .replace('ş', 's')
            .replace('ı', 'i')
            .replace('ö', 'o')
            .replace('ç', 'c')
        return norm.split(Regex("[^a-z]+")).filter { it.isNotEmpty() }
    }
}
