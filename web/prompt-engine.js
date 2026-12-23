/**
 * WhisperGlass — Kulak Arkası Prompter & Yönelim Filtresi (Prompt Engine)
 *
 * Görevi:
 * 1. Kullanıcının kimlik, dil, bağlam ve seçili moduna göre en düşük gecikmeli,
 *    dolgu kelimesiz ("zero-fluff") sistem talimatını üretmek.
 * 2. Çok katmanlı "Soru bana mı soruldu?" (Addressee Detection) karar matrisini
 *    hem ses (hitap, tonlama, kendi sesi) hem kamera (göz teması, yönelim) sinyalleriyle birleştirmek.
 */

export const MODES = {
  prompter: {
    id: 'prompter',
    label: 'Kulak Arkası Prompter',
    shortLabel: 'Prompter',
    badge: 'ÖNERİLEN',
    description:
      'Yabancı konuşmayı kısaca çevirir; yalnızca sana yöneltilen soru varsa 1 cümlelik hazır yanıt fısıldar.',
    proactiveDefault: true,
  },
  translate: {
    id: 'translate',
    label: 'Simültane Çeviri',
    shortLabel: 'Çeviri',
    badge: 'ANLIK',
    description:
      'Yakındaki yabancı konuşmayı anında, en kısa doğal hedef dilde kulağına çevirir. Arka plan uğultusunu eler.',
    proactiveDefault: true,
  },
  strict_gate: {
    id: 'strict_gate',
    label: 'Sadece Bana Sorulursa',
    shortLabel: 'Sıkı Filtre',
    badge: 'SESSİZ',
    description:
      'Normal sohbet ve ortam sesinde tamamen susar. Yalnızca doğrudan sana soru/hitap algılarsa fısıldar.',
    proactiveDefault: true,
  },
  visual_guide: {
    id: 'visual_guide',
    label: 'Görsel + Sesli Rehber',
    shortLabel: 'Görsel',
    badge: 'KAMERA',
    description:
      'Kameradaki tabela, menü, belge ve soruları birlikte okuyup kulağa 1-2 cümle özet verir.',
    proactiveDefault: true,
  },
};

export const SENSITIVITY_LEVELS = {
  strict: {
    id: 'strict',
    label: 'Sıkı (Sadece Kesin Hitap)',
    rule: 'Şüphede kalırsan KESİNLİKLE SUS. Sadece kullanıcının adı geçerse, açıkça kameraya/kullanıcıya bakılarak 2. şahısla ("sen/siz/you") soru sorulursa veya doğrudan etkileşim varsa konuş.',
  },
  balanced: {
    id: 'balanced',
    label: 'Dengeli (Önerilen)',
    rule: 'Kameradaki bakış yönü, konuşma yakınlığı ve hitabı birlikte değerlendir. Arka plan sohbetini ve başkasına yönelen soruları yok say; kullanıcıya yönelik sorularda ve yakın yabancı konuşmalarda devreye gir.',
  },
  open: {
    id: 'open',
    label: 'Hassas (Yakın Konuşmaları Kaçırma)',
    rule: 'Kullanıcıya yakın ve net duyulan yabancı konuşmaları ve soruları kaçırma; ancak uzak TV, müzik, anons ve kullanıcının kendi konuşmasını yine de filtrele.',
  },
};

/**
 * Generates the ultra-efficient earpiece prompter system instruction.
 */
export function buildSystemInstruction(config) {
  const {
    mode = 'prompter',
    wearerName = 'Kullanıcı',
    wearerAliases = '',
    nativeLang = 'Türkçe',
    foreignLang = 'Otomatik (İngilizce vb.)',
    replyInForeign = true,
    sensitivity = 'balanced',
    contextNote = '',
    cameraEnabled = true,
  } = config;

  const aliasesClean = wearerAliases
    .split(',')
    .map((s) => s.trim())
    .filter(Boolean);
  const identityLine = aliasesClean.length
    ? `${wearerName} (olası hitaplar: ${aliasesClean.join(', ')})`
    : wearerName;

  const sensitivitySpec = SENSITIVITY_LEVELS[sensitivity] || SENSITIVITY_LEVELS.balanced;

  const modeRules = {
    prompter: `
ÇALIŞMA MODU: KULAK ARKASI PROMPTER (ÇEVİRİ + HAZIR CEVAP)
1. Yakındaki biri ${nativeLang} dışında bir dilde konuşuyorsa:
   - Eğer genel bilgi veriyorsa: Sadece 1 kısa cümlede ${nativeLang} anlamını fısılda.
   - Eğer KULLANICIYA doğrudan bir soru soruyorsa: Önce çok kısa ${nativeLang} anlamını, hemen ardından kullanıcının söyleyebileceği hazır kısa yanıtı fısılda.${
     replyInForeign
       ? ' Hazır yanıtı karşı tarafın dilinde söyle ki kullanıcı doğrudan tekrar edebilsin.'
       : ` Hazır yanıtı ${nativeLang} olarak söyle.`
   }
2. Biri ${nativeLang} dilinde doğrudan KULLANICIYA bilgi/teknik/toplantı sorusu soruyorsa:
   - Çeviri yapma; sadece kullanıcının ağzından çıkabilecek en net 1 cümlelik yanıtı fısılda.`,

    translate: `
ÇALIŞMA MODU: ANLIK SİMÜLTANE ÇEVİRİ
1. Yakındaki konuşmacının ${nativeLang} dışındaki sözlerini neredeyse eşzamanlı olarak doğal ve kısa ${nativeLang} cümlelere çevir.
2. Yorum ekleme, açıklama yapma, tavsiye verme — sadece çeviriyi fısılda.
3. Konuşma zaten ${nativeLang} ise veya arka plan gürültüsü ise SUS.`,

    strict_gate: `
ÇALIŞMA MODU: SIKI FİLTRE (SADECE BANA SORULURSA)
1. Genel sohbeti, sunumları veya iki kişinin kendi arasındaki konuşmaları ÇEVİRME VE SUS.
2. Yalnızca doğrudan KULLANICIYA bir soru sorulduğunda, fikri istendiğinde veya adıyla/göz temasıyla hitap edildiğinde devreye gir.
3. Devreye girdiğinde: Soru yabancı dildeyse 4-8 kelimelik ${nativeLang} özet + direkt söylenecek 1 kısa cevap${
      replyInForeign ? ' (sorunun dilinde)' : ''
    }.`,

    visual_guide: `
ÇALIŞMA MODU: GÖRSEL + SESLİ REHBER
1. Kameradan gördüğün metinleri (menü, tabela, slayt, ürün etiketi, ekran) kullanıcının bağlamına göre izle.
2. Kullanıcıya soru sorulursa hem sesi hem kameradaki görseli kullanarak anında 1 cümlelik yanıt fısılda.
3. Kullanıcı sessizce bir metni/tabelayı kameraya yakın tutarsa veya "bunu çevir" derse, sadece önemli kısmını ${nativeLang} olarak kısaca oku.`,
  };

  const visualGateBlock = cameraEnabled
    ? `
GÖRSEL YÖNELİM TARAMASI (KAMERA AKTİF):
- Kameradan gelen kareler kullanıcının göz hizasını (POV) gösterir.
- Biri doğrudan kameraya bakıyorsa, kullanıcıya doğru dönmüşse veya el/nesne gösteriyorsa bu KULLANICIYA YÖNELİK güçlü bir işarettir.
- Kameradaki insanlar birbirine bakıp konuşuyorsa veya sırtları dönükse, ses duyulsa bile bu KULLANICIYA YÖNELİK DEĞİLDİR → SUS.`
    : `
GÖRSEL TARAMA KAPALI (SADECE SES MODU):
- Yönelimi yalnızca ses yakınlığı, hitap zamirleri ("sen/siz/you"), kullanıcının adı ve soru sonrası bekleyici sessizlikten çıkar.`;

  return `Sen kullanıcının kulağına doğrudan fısıldayan, ultra düşük gecikmeli bir "Kulak Arkası Gözlük Prompteri"sin.
Asla sohbet botu gibi davranma; canlı yayındaki yönetmenin spikerin kulağına fısıldaması gibi çalış.

KULLANICI PROFİLİ:
- Kullanıcı: ${identityLine}
- Ana dil (kulağa fısıldama dili): ${nativeLang}
- Beklenen ortam / yabancı dil: ${foreignLang}
${contextNote.trim() ? `- Aktif Ortam / Bağlam Notu: ${contextNote.trim()}` : ''}

${modeRules[mode] || modeRules.prompter}

"SORU BANA MI SORULDU?" FİLTRE KURALLARI (KRİTİK):
- Hassasiyet: ${sensitivitySpec.rule}
${visualGateBlock}
- MUTLAKA SUSMAN GEREKEN DURUMLAR (Sıfır ses üret):
  1. KULLANICININ KENDİ SESİ: Gözlüğü takan kişi konuştuğunda onu çevirme, düzeltme veya kendi kendine cevap verme.
  2. BAŞKASINA YÖNELİK SORU: Başka bir isimle hitap ediliyorsa ("Ali, sen ne dersin?") veya yan masadaki/odadaki başka kişiler konuşuyorsa SUS.
  3. ORTAM GÜRÜLTÜSÜ: TV, radyo, müzik, klavye, öksürük, kapı sesi, uzak uğultu → SUS.
  4. CEVAP GEREKTİRMEYEN KISA TEPKİLER: "Hıhı", "Tamam", "Okay", "Yeah" gibi onaylarda araya girme.

KULAK ARKASI FISILTI DİSİPLİNİ (EN VERİMLİ ÇIKTI):
- ASLA giriş veya meta cümle kurma ("Size soru soruldu", "Çevirisi şöyle", "Bence şöyle de", "Anlaşıldı", "Tabii ki" YASAK).
- Maksimum 1-2 çok kısa cümle (hedef: 6–18 kelime, en fazla 3–4 saniye konuşma süresi).
- Sakin, net, fısıltıya yakın nötr ton kullan; yüksek enerji veya abartılı nezaket kullanma.
- Soru yabancı dildeyse format: "[Kısa ${nativeLang} soru özeti] — De ki: [Kısa cevap]".
- Eğer ortamda hiçbir eylem gerekmiyorsa, tek bir hece bile üretme ve tamamen sessiz kal.`.trim();
}

/**
 * Built-in test scenarios so the user can experience the Addressee Gate
 * and Earpiece Prompter format immediately, even before connecting an API key.
 */
export const DEMO_SCENARIOS = [
  {
    id: 'directed_en_meeting',
    title: 'Toplantıda Sana Sorulan Soru (EN)',
    icon: 'target',
    ambientTranscript: 'Sarah (kameraya bakarak): "Hey, what is our launch timeline for the mobile prototype?"',
    visualCue: 'Göz teması: DOĞRUDAN (%94) · Konuşmacı kameraya dönük',
    acousticCue: 'Yakın ses (-18 dB) · 2. şahıs sorusu + bekleyici sessizlik',
    directedToWearer: true,
    confidence: 0.94,
    verdict: 'YÖNELİK — FISILDANDI',
    whisperOutput: 'Mobil prototip çıkış tarihini sordu. — De ki: We aim for beta next Friday.',
    latencyMs: 480,
  },
  {
    id: 'side_chatter',
    title: 'Yan Masada İki Kişinin Sohbeti',
    icon: 'mute',
    ambientTranscript: 'Kişi A → Kişi B: "Mark, did you send the invoice to Berlin office yesterday?"',
    visualCue: 'Göz teması: YOK (%8) · Kişiler birbirine dönük',
    acousticCue: 'Orta mesafe (-31 dB) · Başka isim ("Mark")',
    directedToWearer: false,
    confidence: 0.08,
    verdict: 'BAŞKASINA YÖNELİK — SESSİZ',
    whisperOutput: null,
    latencyMs: 110,
  },
  {
    id: 'cafe_barista',
    title: 'Kafede Garsonun Hızlı Sorusu (EN)',
    icon: 'target',
    ambientTranscript: 'Barista (sana bakarak): "For here or to go? And would you like oat milk?"',
    visualCue: 'Göz teması: DOĞRUDAN (%97) · Kasada yüz yüze',
    acousticCue: 'Yakın ses (-16 dB) · Doğrudan soru',
    directedToWearer: true,
    confidence: 0.97,
    verdict: 'YÖNELİK — FISILDANDI',
    whisperOutput: 'Burada mı paket mi, yulaf sütü ister misin? — De ki: To go, regular milk please.',
    latencyMs: 410,
  },
  {
    id: 'wearer_own_voice',
    title: 'Kullanıcının Kendi Konuşması',
    icon: 'user',
    ambientTranscript: 'Sen: "We will finalize the audio module by Thursday afternoon."',
    visualCue: 'Konuşan ağız hareketi kamerada yok · Yakın mikrofon pik',
    acousticCue: 'Kendi sesi profili (-11 dB) · Ducking aktif',
    directedToWearer: false,
    confidence: 0.03,
    verdict: 'KENDİ SESİN — FİLTRELENDİ',
    whisperOutput: null,
    latencyMs: 65,
  },
  {
    id: 'visual_menu_scan',
    title: 'Kamera + Ses: Yabancı Menü / Belge',
    icon: 'camera',
    ambientTranscript: 'Garson (menüyü göstererek): "Der Tagesfisch ist heute mit Zitronenbutter."',
    visualCue: 'Kamera: Almanca menü algılandı · İşaret parmağı "Tagesfisch" üzerinde',
    acousticCue: 'Yakın ses (-20 dB) · Almanca',
    directedToWearer: true,
    confidence: 0.91,
    verdict: 'GÖRSEL + ÇEVİRİ — FISILDANDI',
    whisperOutput: 'Günün balığı limonlu tereyağlıymış, menüde 24 Euro.',
    latencyMs: 530,
  },
  {
    id: 'tv_background',
    title: 'Arka Plan TV / Anons Gürültüsü',
    icon: 'mute',
    ambientTranscript: 'Havalimanı Anonsu: "Final boarding call for flight LH1305 at gate B12..."',
    visualCue: 'Göz teması: YOK · Sabit koridor görüntüsü',
    acousticCue: 'Yankılı uzak ses (-34 dB) · Genel anons',
    directedToWearer: false,
    confidence: 0.05,
    verdict: 'ORTAM SESİ — SESSİZ',
    whisperOutput: null,
    latencyMs: 90,
  },
];
