# WhisperGlass

**Canlı Gözlük / Kulak Arkası Çeviri & "Bana mı Soruldu?" Yönelim Filtreli Prompter Sistemi**

---

## APK İndir (Her Zaman En Son Sürüm)

Yeni sürümler çıktıkça bu depo altındaki `releases/` klasörü ve **GitHub Releases** güncellenir; telefonunuzdan her zaman aynı bağlantıyla en güncel APK'yı indirebilirsiniz:

- **En Güncel APK (Tek Tık İndir):** [WhisperGlass-latest.apk](https://github.com/rucompx/whisperglass/raw/main/releases/WhisperGlass-latest.apk)
- **v1.0.0 APK (Doğrudan İndir):** [WhisperGlass-v1.0.0.apk](https://github.com/rucompx/whisperglass/raw/main/releases/WhisperGlass-v1.0.0.apk)
- **Sürüm Notları & Geçmiş:** [GitHub Releases](https://github.com/rucompx/whisperglass/releases)

> Not: Depo özel (`private`) olduğu için telefon tarayıcınızda GitHub hesabınızla (`rucompx`) oturum açık olmalıdır.

### Telefona Kurulum
1. **WhisperGlass-latest.apk** bağlantısına dokunup APK dosyasını indirin ve kurun (*Bilinmeyen kaynaklara izin ver*).
2. Bluetooth kulaklığınızı bağlayın.
3. Uygulamada en alttan **Pil Optimizasyonunu Kapat (Kesintisiz Arka Plan)** butonuna bir kez dokunun.
4. Google AI Studio'dan aldığınız **Gemini API Anahtarı**nızı ve adınızı kaydedin.
5. **BAŞLAT — SÜREKLİ FISILTI** tuşuna basın. Ekran kapansa bile arka planda dinleyip kulağınıza fısıldamaya devam eder.

---

## Proje Yapısı
- `releases/` — İmzalı, kurulabilir Android APK sürümleri (`WhisperGlass-latest.apk`, `WhisperGlass-v1.0.0.apk`, ...)
- `android/` — Saf Kotlin Android kaynak kodları (`ForegroundService`, 16 kHz / 24 kHz yerel ses motoru, CameraX POV, `GeminiLiveClient`)
- `web/` — Tarayıcı tabanlı canlı prototip + 4 katmanlı yönelim simülatörü
- `ARCHITECTURE.md` — Uçtan uca mimari ve donanım geçiş planı
