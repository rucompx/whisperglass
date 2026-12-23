# WhisperGlass

**Canlı Gözlük / Kulak Arkası Çeviri & "Bana mı Soruldu?" Yönelim Filtreli Prompter Sistemi**

---

## APK İndir (En Son Sürüm)

Tüm yeni APK sürümleri her zaman GitHub Releases bölümünde yayınlanır:

- **En Güncel Sürüm:** https://github.com/rucompx/whisperglass/releases/latest
- **Tüm Sürümler:** https://github.com/rucompx/whisperglass/releases

### Telefona Kurulum
1. Yukarıdaki **En Güncel Sürüm** bağlantısını telefonunuzdan açıp `.apk` dosyasını indirin ve kurun (*Bilinmeyen kaynaklara izin ver*).
2. Bluetooth kulaklığınızı bağlayın.
3. Uygulamada en alttan **Pil Optimizasyonunu Kapat (Kesintisiz Arka Plan)** butonuna bir kez dokunun.
4. Google AI Studio'dan aldığınız **Gemini API Anahtarı**nızı ve adınızı girin (cihazda kalıcı kaydedilir).
5. **BAŞLAT — SÜREKLİ FISILTI** tuşuna basın. Ekran kilitlense bile arka planda aktif kalır ve kulağınıza fısıldar.

---

## Proje Yapısı
- `android/` — Saf Kotlin Android uygulaması (`ForegroundService`, 16 kHz / 24 kHz yerel ses motoru, CameraX POV, `GeminiLiveClient` WebSocket + otomatik yeniden bağlanma)
- `web/` — Tarayıcı tabanlı canlı prototip + 4 katmanlı yönelim simülatörü
- `ARCHITECTURE.md` — Uçtan uca sistem mimarisi, gecikme bütçesi ve donanım yol haritası
