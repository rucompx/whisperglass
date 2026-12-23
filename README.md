# WhisperGlass v2.4.3

**Live Smart-Glasses / Earpiece Translator — Smart-Glasses Idle LED & Battery Saver, Smart Long-Speech Turkish SOV Clause Endpointing, Strict Translator-Only Lock, On-Device Neural Music & Cafe Noise Filter (GTCRN), Distant Voice Clarity, Turkish Dialect (`Şive`) Support, WeSpeaker CAM++ & Silero VAD, 100% English UI, and Sleep Mode Guard**

---

## APK İndir (Giriş Yapmadan Doğrudan)

- **v2.4.3 APK (Anında Güncel — Önerilen):** [WhisperGlass-v2.4.3.apk](https://raw.githubusercontent.com/rucompx/whisperglass/main/releases/WhisperGlass-v2.4.3.apk)
- **Her Zaman En Son Sürüm:** [WhisperGlass-latest.apk](https://raw.githubusercontent.com/rucompx/whisperglass/main/releases/WhisperGlass-latest.apk)
- **Sürüm Notları & Geçmiş:** [GitHub Releases](https://github.com/rucompx/whisperglass/releases)

> GitHub'a giriş yapmadan herhangi bir Android telefondan doğrudan tek tıkla indirebilirsiniz.

---

## v2.0.0 Mimari Yenilikleri

1. **Cihaz İçi Nöral Ses Tanıma (WeSpeaker CAM++ INT8 ONNX)**
   - Gerçek 512 boyutlu konuşmacı gömme (embedding) modeli + Kaldi 80-bant Log-Mel Fbank ile ses yüksekliğinden ve dilden bağımsız çalışır.
   - Kendi sesiniz (~%75–%85 eşleşme) cihaz üzerinde sıfır hatayla elenir; başka konuşmacılar (~%20–%35) hiçbir koşulda yanlış engellenmez.
   - 3 örnekli (1/3 → 3/3) çoklu profil güçlendirme desteği.
2. **Silero VAD v5 + Yakın/Uzak Öncelikli Çeviri Kuyruğu**
   - 85 Hz yüksek geçiren filtre + Silero VAD v5 (<1 ms/kare) ile hem yakın hem de `-54 dB` seviyesindeki uzak konuşmaları eksiksiz yakalar.
   - Uzak sesler `-16 dBFS` yayın kalitesinde normalize edilerek netleştirilir.
   - Yakın konuşmalar **Öncelik #1 (YAKIN)** ile anında öne geçer; uzak konuşmalar **Öncelik #2 (UZAK)** olarak sıraya alınır ve cümle kesilmeden art arda fısıldanır.
3. **Telefon Uyku Modu / Ekran Kapalı Koruması**
   - `ForegroundService` (`microphone|mediaPlayback`) + `PARTIAL_WAKE_LOCK` + `WIFI_MODE_FULL_LOW_LATENCY` + aktif `MediaSession` & `AudioFocus` + `ConnectivityManager.NetworkCallback` (Wi-Fi ↔ 4G/5G geçişinde otomatik kesintisiz yeniden bağlanma).
4. **Varsayılan `TR → EN` Fısıltı + "Sana Soru" Uyarı Tonu**
   - Başkalarının Türkçe konuşmalarını anında doğal İngilizce fısıldar; doğrudan size soru yöneltildiğinde 130 ms yumuşak kulak tonu + 65 ms hafif titreşim + `"Question for you:"` uyarısı verir.

---

## Proje Yapısı
- `releases/` — İmzalı, kurulabilir Android APK sürümleri (`WhisperGlass-v2.0.0.apk`, `WhisperGlass-latest.apk`, ...)
- `android/` — Saf Kotlin Android kaynak kodları (`SileroVadEngine`, `NeuralSpeakerVerifier`, `SpeechSegmentPipeline`, `NativeAudioEngine`, `GeminiLiveClient`, `WhisperForegroundService`)
- `web/` — Tarayıcı tabanlı canlı prototip
- `ARCHITECTURE.md` — Uçtan uca mimari ve donanım geçiş planı
