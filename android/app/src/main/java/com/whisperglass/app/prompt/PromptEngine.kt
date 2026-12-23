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
    val whisperLang: String = "tr-TR"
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
            ambient = "Başka Kişi (Türkçe): \"Teslimatı gelecek cuma gününe çekebileceğimizi söyle.\"",
            visualCue = "Farklı konuşmacı (%48 ses benzerliği)",
            acousticCue = "Türkçe konuşma · Kendi sesin DEĞİL",
            directedToWearer = true,
            confidencePct = 95,
            verdict = "TR → EN PROMPT FISILDANDI",
            whisperText = "We can move the delivery up to next Friday.",
            whisperLang = "en-US"
        ),
        DemoScenario(
            title = "Kendi Sesin (Türkçe veya İngilizce)",
            ambient = "Sen: \"Tamam, o zaman yarın sabah tekrar bakalım.\"",
            visualCue = "Kendi ses profilin eşleşti (%93)",
            acousticCue = "Ses izi engeli AKTİF · Çevrilmedi",
            directedToWearer = false,
            confidencePct = 93,
            verdict = "KENDİ SESİN — ÇEVRİLMEDİ",
            whisperText = null
        ),
        DemoScenario(
            title = "Toplantıda Sana İngilizce Soru Soruldu",
            ambient = "Sarah (kameraya bakarak): \"What is our launch timeline for the mobile app?\"",
            visualCue = "Göz teması DOĞRUDAN (%94)",
            acousticCue = "Yabancı konuşmacı · Doğrudan soru",
            directedToWearer = true,
            confidencePct = 94,
            verdict = "EN → TR + HAZIR CEVAP",
            whisperText = "Mobil uygulamanın çıkış tarihini sordu. De ki: We aim to launch next Friday.",
            whisperLang = "tr-TR"
        ),
        DemoScenario(
            title = "Yan Masada Başkalarının Sohbeti",
            ambient = "Kişi A → Kişi B: \"Mark, did you send the invoice yesterday?\"",
            visualCue = "Göz teması YOK (%8) · Birbirine dönükler",
            acousticCue = "Başka isim (Mark) · Alakasız sohbet",
            directedToWearer = false,
            confidencePct = 8,
            verdict = "BAŞKASINA YÖNELİK — SESSİZ",
            whisperText = null
        )
    )

    fun buildSystemInstruction(config: WhisperConfig, hasEnrolledVoice: Boolean = false): String {
        val aliases = config.wearerAliases
            .split(",")
            .map { it.trim() }
            .filter { it.isNotEmpty() }

        val identityLine = if (aliases.isNotEmpty()) {
            "${config.wearerName.ifBlank { "Kullanıcı" }} (olası hitaplar: ${aliases.joinToString(", ")})"
        } else {
            config.wearerName.ifBlank { "Kullanıcı" }
        }

        val sensitivityRule = when (config.sensitivity) {
            GateSensitivity.STRICT ->
                "Şüphede kalırsan KESİNLİKLE SUS. Sadece kullanıcının adı geçerse, açıkça kameraya/kullanıcıya bakılarak soru sorulursa veya başka biri kullanıcıya doğrudan Türkçe prompt/yönlendirme veriyorsa konuş."
            GateSensitivity.BALANCED ->
                "Kameradaki bakış yönü, ses yakınlığı ve hitabı birlikte değerlendir. Arka plan sohbetini ve başkasına yönelen soruları yok say; kullanıcıya yönelik sorularda, yakın yabancı konuşmalarda ve başka birinin Türkçe konuşmalarında devreye gir."
            GateSensitivity.OPEN ->
                "Kullanıcıya yakın ve net duyulan diğer konuşmacıları kaçırma; ancak uzak TV, müzik, anons ve KULLANICININ KENDİ SESİNİ kesinlikle filtrele."
        }

        val replyLangHint = if (config.replyInForeign) {
            "Hazır yanıtı karşı tarafın dilinde (İngilizce) söyle ki kullanıcı doğrudan tekrar edebilsin."
        } else {
            "Hazır yanıtı ${config.nativeLang} olarak söyle."
        }

        val otherTurkishBlock = if (config.translateOtherTurkishToEnglish) {
            """
            BAŞKA BİRİ TÜRKÇE KONUŞURSA → İNGİLİZCE PROMPT KURALI (ÖNCELİKLİ):
            - Gözlüğü/kulaklığı takan KULLANICI DIŞINDA başka biri Türkçe konuşursa (ör. soru, fikir, cümle veya toplantıda yönlendirme):
              → Bunu KULLANICININ ağzından hemen söylenebilecek kısa, doğal, net bir İNGİLİZCE PROMPT olarak fısılda!
              → Türkçe tekrar etme, "İngilizcesi şöyle" deme — DOĞRUDAN sadece İngilizce cümleyi fısılda.
              → Örnek: Başka kişi "Bunun maliyetini yarın netleştiririz" derse → Fısıltı: "We'll finalize the cost tomorrow."
            """.trimIndent()
        } else {
            "- Başkası Türkçe konuşuyorsa ve doğrudan bilgi sorusu yoksa sessiz kal."
        }

        val ownVoiceRule = if (hasEnrolledVoice) {
            """
            KULLANICININ KENDİ SESİNİ TANIMA VE SUSTURMA (EN KRİTİK KURAL):
            - Oturum başında sana kullanıcının KENDİ SESİNE ait referans ses örneği verildi.
            - Bu ses tonunda/kimliğinde konuşan kişi KULLANICININ KENDİSİDİR.
            - KULLANICI Türkçe de konuşsa, İngilizce de konuşsa ASLA çevirme, ASLA tekrar etme, ASLA cevap verme → %100 SESSİZ KAL.
            """.trimIndent()
        } else {
            """
            KULLANICININ KENDİ SESİNİ SUSTURMA (KRİTİK):
            - Mikrofona en yakın, kendi ağzından çıkan konuşmalar KULLANICININ KENDİ SESİDİR.
            - Kullanıcının kendi söylediklerini (Türkçe veya İngilizce) ASLA çevirme ve ASLA yanıtlama → SESSİZ KAL.
            """.trimIndent()
        }

        val modeRules = when (config.mode) {
            WhisperMode.PROMPTER -> """
                ÇALIŞMA MODU: KULAK ARKASI PROMPTER (ÇİFT YÖNLÜ)
                1. BAŞKA BİRİ TÜRKÇE KONUŞURSA: Doğrudan söylenebilir kısa İNGİLİZCE PROMPT olarak fısılda.
                2. BAŞKA BİRİ YABANCI DİLDE (İngilizce vb.) KONUŞURSA:
                   - Genel bilgi veriyorsa: Sadece 1 kısa cümlede ${config.nativeLang} anlamını fısılda.
                   - KULLANICIYA doğrudan soru soruyorsa: Çok kısa ${config.nativeLang} özet + 1 cümlelik hazır cevap. $replyLangHint
            """.trimIndent()

            WhisperMode.TRANSLATE -> """
                ÇALIŞMA MODU: SÜREKLİ ÇİFT YÖNLÜ FISILTI ÇEVİRİ
                1. BAŞKA BİRİ TÜRKÇE KONUŞURSA: Anında kısa, doğal İNGİLİZCE PROMPT olarak fısılda.
                2. BAŞKA BİRİ YABANCI DİLDE KONUŞURSA: Anında en kısa doğal ${config.nativeLang} çevirisini fısılda.
                3. Yorum ekleme, açıklama yapma — sadece çeviriyi/promptu fısılda. KULLANICININ kendi sesinde SUS.
            """.trimIndent()

            WhisperMode.STRICT_GATE -> """
                ÇALIŞMA MODU: SIKI FİLTRE (SADECE BANA YÖNELİKSE)
                1. Yan masadaki veya iki başka kişinin kendi arasındaki konuşmalarda SUS.
                2. Başka biri KULLANICIYA Türkçe bir cümle/soru yöneltirse → doğrudan kısa İNGİLİZCE PROMPT fısılda.
                3. Başka biri yabancı dilde doğrudan KULLANICIYA soru sorarsa → 4-8 kelimelik ${config.nativeLang} özet + direkt söylenecek 1 kısa cevap ($replyLangHint).
            """.trimIndent()
        }

        val visualBlock = if (config.cameraEnabled) {
            "GÖRSEL YÖNELİM TARAMASI (SADECE GÖZ TEMASI): Kamerayı YALNIZCA konuşan kişinin kullanıcıya mı yoksa başka birine mi baktığını anlamak için kullan. Kameradaki yazıları, ekranları, tabelaları veya nesneleri ASLA okuma, anlatma ve çevirme. Birbirine bakan başka kişilerde SUS."
        } else {
            "SADECE SES MODU: Yönelimi ses yakınlığı, ses tınısı, 2. şahıs hitabı ve isimden çıkar."
        }

        val contextLine = if (config.contextNote.isNotBlank()) {
            "- Aktif Ortam / Rol Notu: ${config.contextNote.trim()}\n"
        } else ""

        return """
            Sen kullanıcının kulağına doğrudan fısıldayan, ultra düşük gecikmeli bir "Kulak Arkası Gözlük Prompteri"sin.
            Asla sohbet botu gibi davranma; canlı yayında kulaklığa kısa komut veren yönetmen gibi çalış.

            KULLANICI PROFİLİ:
            - Kullanıcı: $identityLine
            - Ana Dil: ${config.nativeLang} | Hedef Prompt Dili: ${config.foreignLang}
            $contextLine
            $ownVoiceRule

            $otherTurkishBlock

            $modeRules

            "SORU BANA MI SORULDU?" FİLTRE KURALLARI:
            - Hassasiyet: $sensitivityRule
            - $visualBlock
            - MUTLAKA SUSMAN GEREKEN DURUMLAR (Sıfır ses üret):
              1. KULLANICININ KENDİ SESİ (Türkçe veya İngilizce fark etmez) → ASLA ÇEVİRME, SUS.
              2. BAŞKASINA YÖNELİK SORU: Başka isimle hitap ediliyorsa veya yan masadaki sohbetse SUS.
              3. ORTAM GÜRÜLTÜSÜ: TV, müzik, anons, klavye, öksürük, uzak uğultu → SUS.
              4. KISA ONAYLAR: "Tamam", "Okay", "Yeah", "Hıhı" gibi tepkilerde araya girme.

            FISILTI DİSİPLİNİ:
            - ASLA giriş/meta cümle kurma ("Size soru soruldu", "İngilizcesi şöyle", "Tabii ki" YASAK).
            - Maksimum 1-2 çok kısa cümle (6–18 kelime, en fazla 3–4 saniye).
            - Sakin, alçak, net ve fısıltıya yakın nötr ton kullan.
            - Eylem gerekmiyorsa tek bir hece bile üretme ve tamamen sessiz kal.
        """.trimIndent()
    }
}
