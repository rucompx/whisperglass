# WhisperGlass — Canlı Gözlük / Kulak Arkası Çeviri & Prompter Sistemi Mimarisi

Bu doküman; **mikrofon + kamera + ortam sesi** girdilerini alıp **Bluetooth kulaklık / akıllı gözlük** üzerinden en düşük gecikmeyle **canlı çeviri** ve **kulak arkası fısıltı (prompter)** sağlayan sistemin uçtan uca teknik mimarisini, "soru bana mı soruldu?" filtreleme katmanlarını ve donanım geçiş yolunu açıklar.

---

## 1. Uçtan Uca Veri Akışı (Ultra Düşük Gecikme)

Geleneksel `STT → LLM → TTS` zinciri 2.5 – 4.5 saniye gecikme yaratır ve kulak arkası kullanımda konuşma ritmini bozar. Bu sistem **tek bağlantılı yerel ses-görüntü (native multimodal) akışı** kullanır:

```
[Telefon / Gözlük Kamerası] ──(0.5–1 FPS, 512px JPEG, sahne farkı filtreli)──┐
                                                                             ├──► [Gemini Live API WebSocket]
[Telefon / Kulaklık Mikrofonu] ──(16kHz PCM + AEC/NS + RMS Gürültü Kapısı)──┘      (gemini-live-1 + Proactive Audio)
                                                                                              │
[Bluetooth Kulaklık] ◄──(24kHz Gapless PCM Fısıltı + Anlık Barge-in Kesme)────────────────────┘
```

### Hedef Gecikme Bütçesi
| Aşama | Hedef Süre | Optimizasyon |
|---|---|---|
| Ses yakalama & paketleme (`AudioWorklet`) | 40 – 80 ms | 1024–2048 örneklemeli küçük PCM blokları (16 kHz) |
| Ağ + Gemini Live ilk ses paketi (TTFA) | 350 – 750 ms | `thinking_level` kapalı/minimal, kısa fısıltı kuralı |
| Kamera bağlamı aktarımı | Asenkron (1 FPS) | Ses akışını bloklamaz, sadece değişiklik varsa kare gönderilir |
| Kulaklık çalma tamponu | 40 – 60 ms | Web Audio `AudioBufferSourceNode` zamanlamalı kesintisiz kuyruk |
| **Toplam Algılanan Gecikme** | **~0.5 – 0.9 sn** | Geleneksel 3'lü boru hattına göre **4× daha hızlı** |

---

## 2. "Soru Bana mı Soruldu?" — 4 Katmanlı Yönelim Filtresi (Addressee Gating)

Bir odada veya sokakta mikrofon her sesi duyar. Sistemin alakasız sohbetlere girip kulağı yormaması için **4 katmanlı filtre** birlikte çalışır:

### Katman 1 — Akustik Ön Filtre (İstemci / Cihaz Üzerinde)
- **WebRTC AEC + Noise Suppression + AGC**: Kulaklıktan sızan fısıltı sesinin mikrofona geri dönmesini (echo loop) keser.
- **RMS dB Gürültü Kapısı (Noise Gate)**: Belirlenen eşik altındaki (ör. `-46 dB`) sabit ortam uğultusunu sessizliğe çekerek hem gereksiz token maliyetini hem yanlış tetiklemeleri engeller.
- **"Ben Konuşuyorum" (Wearer Ducking) Koruması**: Kullanıcı konuşmaya başladığında veya tek tuşa bastığında kulaklıktaki fısıltı anında kesilir (`barge-in`) ve kendi sesi soru olarak yanıtlanmaz.

### Katman 2 — Görsel Dikkat & Bakış Taraması (Kamera Bağlamı)
Kamera (telefonun arka kamerası veya gözlüğün ön kamerası) saniyede 0.5–1 kare gönderir. Multimodal model bu görseli sesle eşzamanlı okuyarak şu sinyalleri kontrol eder:
- **Göz teması / Yüz yönü**: Konuşan kişi doğrudan kameraya (gözlük kullanıcısına) mı bakıyor, yoksa yanındaki başka birine mi?
- **Beden dili**: Kullanıcıya doğru eğilme, el işareti, menü/ekran/belge gösterme.
- **Görsel nesne bağlamı**: *"Bu ne kadar?"* veya *"Şu tabloda ne yazıyor?"* gibi sorularda kameradaki nesneyi doğrudan tanıyıp yanıt üretir.

### Katman 3 — Native Proactive Audio (`proactivity.proactiveAudio: true`)
Gemini Live API'nin yerleşik **Proactive Audio** özelliği aktif edildiğinde model, gelen her sese cevap vermek zorunda kalmaz. Sistem talimatındaki kurallara göre alakasız konuşmalarda **sıfır ses çıkışı üreterek sessiz kalır**.

### Katman 4 — Kulak Arkası Karar Matrisi (System Instruction)
Prompt mühendisliği 3 kesin kural üzerine kuruludur:
1. **Hitap ve Bağlam Doğrulaması**:
   - **ETİKET = BANA YÖNELİK**: Kullanıcının adı/takma adı geçiyorsa, doğrudan "sen/siz/you" hitabı varsa, kişi kameraya bakarak soru soruyorsa veya garson/görevli doğrudan kullanıcıyla etkileşimdeyse.
   - **ETİKET = ORTAM / BAŞKASI (SUS)**: Başkasının adıyla hitap ediliyorsa (*"Ahmet değil, Mehmet sence..."*), kameradaki kişiler kendi aralarında konuşuyorsa, TV/anons/müzik sesi ise veya konuşan kişi gözlüğün takıcısıysa → **TAMAMEN SUS**.
2. **Fısıltı Formatı (Zero-Fluff Teleprompter)**:
   - Asla *"Size bir soru soruldu"*, *"Bunun çevirisi şöyle"*, *"Şöyle cevap verebilirsiniz"* gibi giriş cümleleri yok.
   - Çeviri modu: Direkt çeviri.
   - Prompter modu: `[Kısa Türkçe anlamı] → [Söyleyeceğin kısa cevap]` (toplam 8–18 kelime).
3. **Bilişsel Yük Sınırı**:
   - Kulak arkası fısıltı 3–4 saniyeyi geçmemelidir; aksi halde kullanıcı karşısındaki insanı dinlemeyi kaçırır.

---

## 3. Çalışma Modları

| Mod | Ne Zaman Konuşur? | Kulağa Ne Fısıldar? |
|---|---|---|
| **Kulak Arkası Prompter** *(Önerilen)* | Yabancı konuşma olduğunda (çeviri) VE kullanıcıya soru yöneltildiğinde (cevap önerisi) | Kısa çeviri + kullanıcıya soru sorulduysa 1 cümlelik hazır yanıt |
| **Simültane Çeviri** | Yakındaki konuşmacı yabancı dilde konuştuğunda (arka plan uğultusu hariç) | Doğrudan, en kısa doğal Türkçe çeviri |
| **Sadece Bana Sorulursa** *(Strict Gate)* | Yalnızca kullanıcıya doğrudan soru/hitap tespit edildiğinde | Çok kısa çeviri (gerekirse) + direkt söylenecek net cevap |
| **Görsel + Sesli Rehber** | Kullanıcıya soru sorulduğunda veya kamera önemli metin/tabela/menüye odaklandığında | Görseldeki bilginin özeti + soru yanıtı |

---

## 4. Oturum Dayanıklılığı (Kesintisiz Uzun Kullanım)

Gemini Live WebSocket bağlantıları uzun oturumlarda (~10–15 dk) pencere dolumu veya sunucu yenilemesi (`goAway`) yaşayabilir. Prototip bunu otomatik yönetir:
- `contextWindowCompression: { slidingWindow: {} }`: Eski video/ses bağlamını kayan pencereyle sıkıştırarak sınırsız süreli oturuma izin verir.
- `sessionResumption: {}`: Sunucudan gelen `sessionResumptionUpdate.newHandle` anahtarını saklar; `goAway` veya ağ kopmasında bağlamı kaybetmeden otomatik yeniden bağlanır.
- **Sahne Farkı (Frame Diff) Tasarrufu**: Kamera sabit bir duvara veya masaya bakarken görüntü değişmediyse gereksiz kare gönderimini atlar (token maliyetini %40–65 düşürür).

---

## 5. Telefondan Akıllı Gözlüğe Geçiş Yol Haritası

Bu web prototipini bugün **Telefon + Bluetooth Kulaklık** ile test ettikten sonra donanıma taşımak için 3 aşamalı yol:

1. **Aşama 1 (Bugün — Sıfır Maliyetli Donanım)**:
   - Telefon göğüs cebinde / yaka klipsinde (arka kamera dışarı bakar) + tek kulakta Bluetooth kulaklık (şeffaflık/ambient modu açık).
   - Bu proje HTTPS üzerinde (veya yerel sunucuda) doğrudan telefon tarayıcısından çalışır.
2. **Aşama 2 (Mevcut Akıllı Gözlükler)**:
   - **Android XR / Rokid / RayNeo / XREAL**: Aynı web/WebRTC istemcisi doğrudan Android WebView veya native Kotlin/WebRTC ile çalışır.
   - **Meta Ray-Ban**: Resmi SDK erişimi kısıtlı olduğundan canlı yayın köprüsü veya telefon mikrofonu/ses yönlendirmesi üzerinden HFP Bluetooth profiliyle bağlanır.
3. **Aşama 3 (Özel DIY Gözlük — En Hafif Mimari)**:
   - Gözlük çerçevesinde **ESP32-S3-Sense** (mini kamera + I2S MEMS yönlü mikrofon) + **kemik iletimli (bone-conduction) hoparlör**; ağır işleme yok, sadece BLE/Wi-Fi üzerinden telefondaki köprüye ham ses/kare aktarır.

---

## 6. Güvenlik & Üretim Notu

- Prototipte hızlı test için Gemini API anahtarı doğrudan tarayıcıda (`sessionStorage` / bellek içi) kullanılabilir.
- Uygulamayı internete açacağınız üretim aşamasında, API anahtarını tarayıcıya koymak yerine küçük bir backend uç noktasından **geçici oturum belirteci (ephemeral token)** üretmeniz önerilir.
