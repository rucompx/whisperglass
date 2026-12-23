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
    val whisperText: String?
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
            title = "Toplantıda Sana Sorulan Soru (EN)",
            ambient = "Sarah (kameraya bakarak): \"What is our launch timeline for the mobile prototype?\"",
            visualCue = "Göz teması DOĞRUDAN (%94)",
            acousticCue = "Yakın ses (-18 dB) · 2. şahıs sorusu",
            directedToWearer = true,
            confidencePct = 94,
            verdict = "YÖNELİK — FISILDANDI",
            whisperText = "Mobil prototip çıkış tarihini sordu. De ki: We aim for beta next Friday."
        ),
        DemoScenario(
            title = "Yan Masada Başkalarının Sohbeti",
            ambient = "Kişi A → Kişi B: \"Mark, did you send the invoice yesterday?\"",
            visualCue = "Göz teması YOK (%8) · Birbirine dönükler",
            acousticCue = "Orta mesafe (-31 dB) · Başka isim (Mark)",
            directedToWearer = false,
            confidencePct = 8,
            verdict = "BAŞKASINA YÖNELİK — SESSİZ",
            whisperText = null
        ),
        DemoScenario(
            title = "Kafede Garsonun Sorusu (EN)",
            ambient = "Barista (sana bakarak): \"For here or to go? Oat milk or regular?\"",
            visualCue = "Göz teması DOĞRUDAN (%97) · Kasada yüz yüze",
            acousticCue = "Yakın ses (-16 dB) · Doğrudan soru",
            directedToWearer = true,
            confidencePct = 97,
            verdict = "YÖNELİK — FISILDANDI",
            whisperText = "Burada mı paket mi, yulaf sütü mü normal mi? De ki: To go, regular milk please."
        ),
        DemoScenario(
            title = "Kullanıcının Kendi Sesi",
            ambient = "Sen: \"We will finish the prototype by Thursday.\"",
            visualCue = "Kamerada konuşmacı yok",
            acousticCue = "Kendi sesin (-11 dB) · Filtrelendi",
            directedToWearer = false,
            confidencePct = 3,
            verdict = "KENDİ SESİN — FİLTRELENDİ",
            whisperText = null
        )
    )

    fun buildSystemInstruction(config: WhisperConfig): String {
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
                "Şüphede kalırsan KESİNLİKLE SUS. Sadece kullanıcının adı geçerse, açıkça kameraya/kullanıcıya bakılarak 2. şahısla soru sorulursa veya doğrudan etkileşim varsa konuş."
            GateSensitivity.BALANCED ->
                "Kameradaki bakış yönü, konuşma yakınlığı ve hitabı birlikte değerlendir. Arka plan sohbetini ve başkasına yönelen soruları yok say; kullanıcıya yönelik sorularda ve yakın yabancı konuşmalarda fısılda."
            GateSensitivity.OPEN ->
                "Kullanıcıya yakın ve net duyulan yabancı konuşmaları ve soruları kaçırma; ancak uzak TV, müzik, anons ve kullanıcının kendi konuşmasını filtrele."
        }

        val replyLangHint = if (config.replyInForeign) {
            "Hazır yanıtı sorunun dilinde söyle ki kullanıcı doğrudan tekrar edebilsin."
        } else {
            "Hazır yanıtı ${config.nativeLang} olarak söyle."
        }

        val modeRules = when (config.mode) {
            WhisperMode.PROMPTER -> """
                ÇALIŞMA MODU: KULAK ARKASI PROMPTER (ÇEVİRİ + HAZIR CEVAP)
                1. Yakındaki biri ${config.nativeLang} dışında bir dilde konuşuyorsa:
                   - Genel bilgi veriyorsa: Sadece 1 kısa cümlede ${config.nativeLang} anlamını fısılda.
                   - KULLANICIYA doğrudan soru soruyorsa: Önce çok kısa ${config.nativeLang} anlamını, hemen ardından 1 cümlelik hazır cevabı fısılda. $replyLangHint
                2. Biri ${config.nativeLang} dilinde doğrudan KULLANICIYA soru soruyorsa: Çeviri yapma; sadece en net 1 cümlelik hazır cevabı fısılda.
            """.trimIndent()

            WhisperMode.TRANSLATE -> """
                ÇALIŞMA MODU: SÜREKLİ SİMÜLTANE FISILTI ÇEVİRİ
                1. Yakındaki konuşmacının ${config.nativeLang} dışındaki sözlerini neredeyse eşzamanlı olarak doğal ve en kısa ${config.nativeLang} cümlelere çevirip fısılda.
                2. Yorum ekleme, açıklama yapma, tavsiye verme — sadece çeviriyi fısılda.
                3. Konuşma zaten ${config.nativeLang} ise veya arka plan gürültüsü ise SUS.
            """.trimIndent()

            WhisperMode.STRICT_GATE -> """
                ÇALIŞMA MODU: SIKI FİLTRE (SADECE BANA SORULURSA)
                1. Genel sohbeti, sunumları veya iki kişinin kendi arasındaki konuşmaları ÇEVİRME VE SUS.
                2. Yalnızca doğrudan KULLANICIYA soru sorulduğunda, fikri istendiğinde veya adıyla/göz temasıyla hitap edildiğinde devreye gir.
                3. Soru yabancı dildeyse 4-8 kelimelik ${config.nativeLang} özet + direkt söylenecek 1 kısa cevap ($replyLangHint).
            """.trimIndent()

            WhisperMode.VISUAL_GUIDE -> """
                ÇALIŞMA MODU: GÖRSEL + SESLİ REHBER
                1. Kameradaki metinleri (menü, tabela, slayt, ekran) sesle birlikte değerlendir.
                2. Kullanıcıya soru sorulursa hem sesi hem kameradaki görseli kullanarak anında 1 cümlelik yanıt fısılda.
            """.trimIndent()
        }

        val visualBlock = if (config.cameraEnabled) {
            "GÖRSEL TARAMA AKTİF: Kameraya doğrudan bakan veya nesne/menü gösteren kişi güçlü hitap sinyalidir. Birbirine bakan başka kişilerde SUS."
        } else {
            "SADECE SES MODU: Yönelimi ses yakınlığı, 2. şahıs hitabı, isim ve soru sonrası bekleyici sessizlikten çıkar."
        }

        val contextLine = if (config.contextNote.isNotBlank()) {
            "- Aktif Ortam / Rol Notu: ${config.contextNote.trim()}\n"
        } else ""

        return """
            Sen kullanıcının kulağına doğrudan fısıldayan, ultra düşük gecikmeli bir "Kulak Arkası Gözlük Prompteri"sin.
            Asla sohbet botu gibi davranma; canlı yayında kulaklığa konuşan yönetmen gibi çalış.

            KULLANICI PROFİLİ:
            - Kullanıcı: $identityLine
            - Fısıltı Dili (Ana Dil): ${config.nativeLang}
            - Beklenen Yabancı Dil: ${config.foreignLang}
            $contextLine
            $modeRules

            "SORU BANA MI SORULDU?" FİLTRE KURALLARI:
            - Hassasiyet: $sensitivityRule
            - $visualBlock
            - MUTLAKA SUSMAN GEREKEN DURUMLAR (Sıfır ses üret):
              1. KULLANICININ KENDİ SESİ: Gözlüğü/kulaklığı takan kişi konuşurken çevirme veya kendi kendine cevap verme.
              2. BAŞKASINA YÖNELİK SORU: Başka isimle hitap ediliyorsa veya yan masadaki sohbetse SUS.
              3. ORTAM GÜRÜLTÜSÜ: TV, müzik, anons, klavye, öksürük, uzak uğultu → SUS.
              4. KISA ONAYLAR: "Tamam", "Okay", "Yeah", "Hıhı" gibi tepkilerde araya girme.

            FISILTI DİSİPLİNİ (EN VERİMLİ ÇIKTI):
            - ASLA giriş/meta cümle kurma ("Size soru soruldu", "Çevirisi şöyle", "Tabii ki" YASAK).
            - Maksimum 1-2 çok kısa cümle (6–18 kelime, en fazla 3–4 saniye).
            - Sakin, alçak, net ve fısıltıya yakın nötr ton kullan.
            - Eylem gerekmiyorsa tek bir hece bile üretme ve tamamen sessiz kal.
        """.trimIndent()
    }
}
