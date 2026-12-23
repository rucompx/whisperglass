import { MODES, DEMO_SCENARIOS, buildSystemInstruction } from './prompt-engine.js';
import { AudioEngine } from './audio-engine.js';
import { CameraEngine } from './camera-engine.js';
import { GeminiLiveClient, SUPPORTED_MODELS, PRESET_VOICES } from './live-client.js';

const state = {
  running: false,
  cameraEnabled: true,
  mode: 'prompter',
  wearerName: 'Kullanıcı',
  wearerAliases: '',
  nativeLang: 'Türkçe',
  foreignLang: 'Otomatik (Tüm Diller)',
  replyInForeign: true,
  sensitivity: 'balanced',
  proactiveAudio: true,
  noiseGateDb: -46,
  cameraFps: 1,
  sceneDiff: true,
  voiceName: 'Kore',
  model: 'gemini-live-1',
  apiVersion: 'v1beta',
  contextNote: '',
  wearerSpeaking: false,
  micMuted: false,
  logCount: 0,
  inputDraftEl: null,
  outputDraftEl: null,
  outputDraftText: '',
};

const $ = (id) => document.getElementById(id);

// Elements
const els = {
  statusChip: $('statusChip'),
  statusText: $('statusText'),
  latencyVal: $('latencyVal'),
  dbVal: $('dbVal'),
  camStatVal: $('camStatVal'),
  cameraVideo: $('cameraVideo'),
  viewfinderStandby: $('viewfinderStandby'),
  standbyTitle: $('standbyTitle'),
  standbyDesc: $('standbyDesc'),
  hudModeBadge: $('hudModeBadge'),
  hudGateBadge: $('hudGateBadge'),
  toggleCameraBtn: $('toggleCameraBtn'),
  toggleCameraLabel: $('toggleCameraLabel'),
  flipCameraBtn: $('flipCameraBtn'),
  whisperHud: $('whisperHud'),
  whisperHudLabel: $('whisperHudLabel'),
  whisperHudMeta: $('whisperHudMeta'),
  whisperHudText: $('whisperHudText'),
  meterStateTag: $('meterStateTag'),
  meterFill: $('meterFill'),
  meterGateMarker: $('meterGateMarker'),
  meterDbLabel: $('meterDbLabel'),
  startStopBtn: $('startStopBtn'),
  startStopLabel: $('startStopLabel'),
  wearerSpeakBtn: $('wearerSpeakBtn'),
  wearerSpeakLabel: $('wearerSpeakLabel'),
  snapTranslateBtn: $('snapTranslateBtn'),
  muteMicBtn: $('muteMicBtn'),
  volumeSlider: $('volumeSlider'),
  simScenarioGrid: $('simScenarioGrid'),
  simVoiceToggle: $('simVoiceToggle'),
  gateVerdictBadge: $('gateVerdictBadge'),
  gateConfidenceVal: $('gateConfidenceVal'),
  gateAmbientText: $('gateAmbientText'),
  gateVisualText: $('gateVisualText'),
  gateAcousticText: $('gateAcousticText'),
  transcriptFeed: $('transcriptFeed'),
  tokenUsageStat: $('tokenUsageStat'),
  clearFeedBtn: $('clearFeedBtn'),
  sysLogList: $('sysLogList'),
  logCount: $('logCount'),
  promptPreview: $('promptPreview'),
  copyPromptBtn: $('copyPromptBtn'),
  modeSelector: $('modeSelector'),
  wearerNameInput: $('wearerNameInput'),
  wearerAliasesInput: $('wearerAliasesInput'),
  nativeLangSelect: $('nativeLangSelect'),
  foreignLangSelect: $('foreignLangSelect'),
  contextNoteInput: $('contextNoteInput'),
  replyInForeignToggle: $('replyInForeignToggle'),
  sensitivitySelect: $('sensitivitySelect'),
  proactiveAudioToggle: $('proactiveAudioToggle'),
  noiseGateSlider: $('noiseGateSlider'),
  noiseGateVal: $('noiseGateVal'),
  cameraFpsSelect: $('cameraFpsSelect'),
  voiceSelect: $('voiceSelect'),
  sceneDiffToggle: $('sceneDiffToggle'),
  micDeviceSelect: $('micDeviceSelect'),
  speakerDeviceSelect: $('speakerDeviceSelect'),
  apiKeyInput: $('apiKeyInput'),
  toggleKeyVisBtn: $('toggleKeyVisBtn'),
  modelSelect: $('modelSelect'),
  apiVersionSelect: $('apiVersionSelect'),
  rememberKeyToggle: $('rememberKeyToggle'),
};

// Engines
const audioEngine = new AudioEngine({
  onChunk: (base64, meta) => {
    liveClient.sendAudioPcm16(base64, { speechDetected: meta.gateOpen });
  },
  onMeter: ({ db, gateOpen, muted, wearerSpeaking }) => {
    const rounded = Math.round(db);
    els.dbVal.textContent = `${rounded} dB`;
    els.meterDbLabel.textContent = `${rounded} dB`;

    // Map -72..0 dB to 0..100%
    const pct = Math.max(0, Math.min(100, ((db + 72) / 72) * 100));
    els.meterFill.style.width = `${pct}%`;
    els.meterFill.classList.toggle('open', gateOpen);
    els.meterFill.classList.toggle('speaking', wearerSpeaking);

    if (wearerSpeaking) {
      els.meterStateTag.textContent = 'SEN';
    } else if (muted) {
      els.meterStateTag.textContent = 'MUTE';
    } else {
      els.meterStateTag.textContent = gateOpen ? 'SES' : 'KAPI';
    }
  },
  onPlaybackState: (playing) => {
    els.whisperHud.dataset.active = playing ? 'true' : 'false';
    if (playing) {
      els.whisperHudMeta.textContent = 'Kulaklığa fısıldanıyor...';
    } else if (state.running) {
      els.whisperHudMeta.textContent = 'Canlı · Yönelim taranıyor';
    }
  },
});

const cameraEngine = new CameraEngine({
  videoEl: els.cameraVideo,
  onFrame: (base64Jpeg) => {
    liveClient.sendVideoFrameJpeg(base64Jpeg);
  },
  onStats: ({ sent, skipped, status }) => {
    els.camStatVal.textContent = `${state.cameraFps} FPS (${sent}/${sent + skipped})`;
    if (status === 'snap') {
      addLog('info', 'Anlık net kare yakalandı ve modele gönderildi.');
    }
  },
});

const liveClient = new GeminiLiveClient({
  onStateChange: (status, message) => {
    els.statusChip.dataset.state = status === 'disconnected' ? 'idle' : status;
    els.statusText.textContent =
      status === 'connected'
        ? 'Canlı'
        : status === 'connecting'
        ? 'Bağlanıyor'
        : status === 'error'
        ? 'Hata'
        : 'Hazır';

    if (status === 'connected') {
      els.hudGateBadge.dataset.gate = 'silent';
      els.hudGateBadge.textContent = state.proactiveAudio
        ? 'FİLTRE: PROAKTİF AKTİF'
        : 'FİLTRE: PROMPT AKTİF';
      els.whisperHudMeta.textContent = 'Canlı · Yönelim taranıyor';
      els.whisperHudText.textContent =
        'Ortam dinleniyor. Yabancı konuşma veya size yöneltilen soru algılandığında kulaklığınıza fısıldanacak.';
    } else if (status === 'error') {
      els.whisperHudMeta.textContent = message;
      els.hudGateBadge.dataset.gate = 'ducked';
      els.hudGateBadge.textContent = 'BAĞLANTI HATASI';
      if (state.running) {
        stopLiveSession(false);
      }
    }
  },
  onAudioChunk: (base64Pcm24k) => {
    els.hudGateBadge.dataset.gate = 'addressed';
    els.hudGateBadge.textContent = 'YÖNELİK · FISILDANIYOR';
    audioEngine.playPcm24kBase64(base64Pcm24k);
  },
  onInputTranscript: (chunk) => {
    if (!state.inputDraftEl) {
      state.inputDraftEl = appendFeedItem('ambient', 'ORTAM / DUYULAN', '');
    }
    const body = state.inputDraftEl.querySelector('.feed-item-body');
    body.textContent += chunk;
    scrollFeedBottom();
  },
  onOutputTranscript: (chunk) => {
    if (!state.outputDraftEl) {
      state.outputDraftEl = appendFeedItem('whisper', 'KULAK FISILTISI', '');
      state.outputDraftText = '';
    }
    state.outputDraftText += chunk;
    const body = state.outputDraftEl.querySelector('.feed-item-body');
    body.textContent = state.outputDraftText;
    els.whisperHudText.textContent = state.outputDraftText.trim();
    scrollFeedBottom();
  },
  onInterrupted: () => {
    audioEngine.clearPlayback();
    state.outputDraftEl = null;
    state.outputDraftText = '';
  },
  onTurnComplete: () => {
    state.inputDraftEl = null;
    state.outputDraftEl = null;
    if (state.running) {
      setTimeout(() => {
        if (!audioEngine.isPlaying && state.running) {
          els.hudGateBadge.dataset.gate = 'silent';
          els.hudGateBadge.textContent = 'FİLTRE: DİNLENİYOR';
        }
      }, 900);
    }
  },
  onLatency: (ms) => {
    els.latencyVal.textContent = `${ms} ms`;
  },
  onUsage: (usage) => {
    const total = usage.totalTokenCount || (usage.promptTokenCount || 0) + (usage.responseTokenCount || 0);
    if (total) {
      els.tokenUsageStat.textContent = `Token: ${total.toLocaleString('tr-TR')}`;
    }
  },
  onLog: (level, msg) => addLog(level, msg),
});

// UI Helpers
function addLog(level, msg) {
  state.logCount++;
  els.logCount.textContent = String(state.logCount);
  const line = document.createElement('div');
  line.className = `log-line ${level}`;
  const time = new Date().toLocaleTimeString('tr-TR', { hour12: false });
  line.textContent = `[${time}] ${msg}`;
  els.sysLogList.prepend(line);
}

function appendFeedItem(kind, label, text, rightMeta = '') {
  const empty = els.transcriptFeed.querySelector('.feed-empty');
  if (empty) empty.remove();

  const item = document.createElement('div');
  item.className = `feed-item ${kind}`;
  const time = new Date().toLocaleTimeString('tr-TR', { hour12: false });
  item.innerHTML = `
    <div class="feed-item-meta">
      <span>${label}</span>
      <span>${rightMeta || time}</span>
    </div>
    <p class="feed-item-body"></p>
  `;
  item.querySelector('.feed-item-body').textContent = text;
  els.transcriptFeed.appendChild(item);
  scrollFeedBottom();
  return item;
}

function scrollFeedBottom() {
  els.transcriptFeed.scrollTop = els.transcriptFeed.scrollHeight;
}

function updateNoiseGateMarker() {
  const pct = Math.max(0, Math.min(100, ((state.noiseGateDb + 72) / 72) * 100));
  els.meterGateMarker.style.left = `${pct}%`;
  els.noiseGateVal.textContent = `${state.noiseGateDb} dB`;
  audioEngine.setNoiseGateDb(state.noiseGateDb);
}

function refreshPromptPreview() {
  const prompt = buildSystemInstruction(state);
  els.promptPreview.textContent = prompt;
  const modeInfo = MODES[state.mode];
  els.hudModeBadge.textContent = `MOD: ${(modeInfo?.shortLabel || state.mode).toUpperCase()}`;
}

function renderModes() {
  els.modeSelector.innerHTML = '';
  Object.values(MODES).forEach((m) => {
    const btn = document.createElement('button');
    btn.type = 'button';
    btn.className = 'mode-card';
    btn.setAttribute('role', 'radio');
    btn.setAttribute('aria-checked', String(state.mode === m.id));
    btn.innerHTML = `
      <div class="mode-card-top">
        <span class="mode-name">${m.label}</span>
        <span class="mode-badge">${m.badge}</span>
      </div>
      <span class="mode-desc">${m.description}</span>
    `;
    btn.addEventListener('click', () => {
      state.mode = m.id;
      renderModes();
      refreshPromptPreview();
      if (state.running) {
        addLog('info', `Mod değişti (${m.label}). Yeni talimat için oturumu yenileyebilirsiniz.`);
      }
    });
    els.modeSelector.appendChild(btn);
  });
}

function renderModelsAndVoices() {
  els.modelSelect.innerHTML = '';
  SUPPORTED_MODELS.forEach((m) => {
    const opt = document.createElement('option');
    opt.value = m.id;
    opt.textContent = m.label;
    if (m.id === state.model) opt.selected = true;
    els.modelSelect.appendChild(opt);
  });

  els.voiceSelect.innerHTML = '';
  PRESET_VOICES.forEach((v) => {
    const opt = document.createElement('option');
    opt.value = v.id;
    opt.textContent = v.label;
    if (v.id === state.voiceName) opt.selected = true;
    els.voiceSelect.appendChild(opt);
  });
}

function renderSimulator() {
  els.simScenarioGrid.innerHTML = '';
  DEMO_SCENARIOS.forEach((sc) => {
    const btn = document.createElement('button');
    btn.type = 'button';
    btn.className = 'sim-btn';
    btn.dataset.scenarioId = sc.id;
    btn.innerHTML = `
      <div class="sim-btn-top">
        <span class="sim-tag ${sc.directedToWearer ? 'whisper' : 'silent'}">
          ${sc.directedToWearer ? 'FISILDA' : 'SESSİZ KAL'}
        </span>
        <span class="mono" style="font-size:10.5px;color:var(--text-muted)">${sc.latencyMs} ms</span>
      </div>
      <span class="sim-btn-title">${sc.title}</span>
    `;
    btn.addEventListener('click', () => runDemoScenario(sc, btn));
    els.simScenarioGrid.appendChild(btn);
  });
}

function runDemoScenario(sc, activeBtn) {
  els.simScenarioGrid.querySelectorAll('.sim-btn').forEach((b) => b.classList.remove('active'));
  activeBtn.classList.add('active');

  els.gateVerdictBadge.textContent = sc.verdict;
  els.gateVerdictBadge.className = `mono gate-verdict ${sc.directedToWearer ? 'pass' : 'block'}`;
  els.gateConfidenceVal.textContent = `Yönelim Skoru: %${Math.round(sc.confidence * 100)} · ${sc.latencyMs} ms`;
  els.gateAmbientText.textContent = sc.ambientTranscript;
  els.gateVisualText.textContent = sc.visualCue;
  els.gateAcousticText.textContent = sc.acousticCue;
  els.latencyVal.textContent = `${sc.latencyMs} ms`;

  // Mirror result into the Optical HUD Viewfinder
  if (sc.directedToWearer && sc.whisperOutput) {
    els.hudGateBadge.dataset.gate = 'addressed';
    els.hudGateBadge.textContent = `YÖNELİK (%${Math.round(sc.confidence * 100)})`;
    els.whisperHud.dataset.active = 'true';
    els.whisperHudLabel.textContent = 'KULAK FISILTISI (SİMÜLASYON)';
    els.whisperHudMeta.textContent = `${sc.latencyMs} ms · Kulaklığa iletildi`;
    els.whisperHudText.textContent = sc.whisperOutput;

    appendFeedItem('ambient', 'SİMÜLASYON · ORTAM', sc.ambientTranscript);
    appendFeedItem('whisper', 'SİMÜLASYON · KULAK FISILTISI', sc.whisperOutput, `${sc.latencyMs} ms`);

    if (els.simVoiceToggle.checked) {
      audioEngine.speakDemoWhisper(sc.whisperOutput, 'tr-TR');
    }
  } else {
    els.hudGateBadge.dataset.gate = 'silent';
    els.hudGateBadge.textContent = sc.verdict;
    els.whisperHud.dataset.active = 'false';
    els.whisperHudLabel.textContent = 'KULAK FISILTISI (SUSTURULDU)';
    els.whisperHudMeta.textContent = `Skor %${Math.round(sc.confidence * 100)} · Kulağa ses verilmedi`;
    els.whisperHudText.textContent = `[SESSİZ] "${sc.title}" size yönelik olmadığı için elendi.`;

    appendFeedItem('blocked', `FİLTRELENDİ · ${sc.verdict}`, sc.ambientTranscript, `%${Math.round(sc.confidence * 100)}`);
  }
}

async function populateAudioDevices() {
  try {
    const { inputs, outputs } = await audioEngine.listDevices();
    if (inputs.length) {
      const current = els.micDeviceSelect.value;
      els.micDeviceSelect.innerHTML = '<option value="">Varsayılan Mikrofon</option>';
      inputs.forEach((d, idx) => {
        const opt = document.createElement('option');
        opt.value = d.deviceId;
        opt.textContent = d.label || `Mikrofon ${idx + 1}`;
        if (d.deviceId === current) opt.selected = true;
        els.micDeviceSelect.appendChild(opt);
      });
    }
    if (outputs.length) {
      const current = els.speakerDeviceSelect.value;
      els.speakerDeviceSelect.innerHTML = '<option value="">Varsayılan Çıkış (Bluetooth)</option>';
      outputs.forEach((d, idx) => {
        const opt = document.createElement('option');
        opt.value = d.deviceId;
        opt.textContent = d.label || `Hoparlör / Kulaklık ${idx + 1}`;
        if (d.deviceId === current) opt.selected = true;
        els.speakerDeviceSelect.appendChild(opt);
      });
    }
  } catch {
    // Device labels appear after mic permission
  }
}

async function startLiveSession() {
  const apiKey = els.apiKeyInput.value.trim();
  if (!apiKey) {
    els.statusChip.dataset.state = 'error';
    els.statusText.textContent = 'API Anahtarı Yok';
    els.whisperHudMeta.textContent = 'Bağlantı için sağ alttan Gemini API anahtarınızı girin';
    els.whisperHudText.textContent =
      'Canlı mod için Gemini API anahtarı gerekli. Anahtar olmadan "Bana mı Soruldu? Simülatör" sekmesini hemen test edebilirsiniz.';
    els.apiKeyInput.focus();
    addLog('warn', 'Canlı oturum başlatılamadı: Gemini API anahtarı boş.');
    return;
  }

  if (els.rememberKeyToggle.checked) {
    sessionStorage.setItem('whisperglass_api_key', apiKey);
  }

  state.running = true;
  els.startStopBtn.dataset.running = 'true';
  els.startStopLabel.textContent = 'Oturumu Durdur';
  els.whisperHudLabel.textContent = 'KULAK FISILTISI (CANLI)';

  try {
    addLog('info', 'Mikrofon ve ses oynatıcı başlatılıyor...');
    await audioEngine.startCapture({
      inputDeviceId: els.micDeviceSelect.value,
      outputDeviceId: els.speakerDeviceSelect.value,
    });
    populateAudioDevices();

    if (state.cameraEnabled) {
      addLog('info', 'Arka/POV kamera başlatılıyor...');
      cameraEngine.setFps(state.cameraFps);
      cameraEngine.setSceneDiff(state.sceneDiff);
      await cameraEngine.start();
      els.cameraVideo.classList.add('active');
      els.viewfinderStandby.classList.add('hidden-video');
      els.camStatVal.textContent = `${state.cameraFps} FPS AKTİF`;
    } else {
      els.camStatVal.textContent = 'SADECE SES';
      els.standbyTitle.textContent = 'Sadece Ses Modu Aktif';
      els.standbyDesc.textContent = 'Kamera kapalı. Yönelim taraması ses ve hitap üzerinden çalışıyor.';
    }

    const systemInstruction = buildSystemInstruction(state);
    liveClient.connect({
      apiKey,
      model: state.model,
      apiVersion: state.apiVersion,
      voiceName: state.voiceName,
      proactiveAudio: state.proactiveAudio,
      systemInstruction,
    });
  } catch (err) {
    addLog('error', `Donanım başlatma hatası: ${err.message}`);
    els.whisperHudMeta.textContent = 'Mikrofon veya kamera izni alınamadı';
    els.whisperHudText.textContent = `İzin/Cihaz Hatası: ${err.message}. Tarayıcı izinlerini ve HTTPS bağlantısını kontrol edin.`;
    stopLiveSession(true);
  }
}

function stopLiveSession(closeSocket = true) {
  state.running = false;
  els.startStopBtn.dataset.running = 'false';
  els.startStopLabel.textContent = 'Canlı Oturumu Başlat';

  if (closeSocket) {
    liveClient.disconnect();
  }
  audioEngine.stopCapture();
  cameraEngine.stop();

  els.cameraVideo.classList.remove('active');
  els.viewfinderStandby.classList.remove('hidden-video');
  els.standbyTitle.textContent = 'Optik Görüş Beklemede';
  els.standbyDesc.textContent =
    'Canlı oturumu başlattığınızda telefonun arka kamerası göz hizası (POV) olarak bağlam ve göz teması tarar.';
  els.camStatVal.textContent = 'KAPALI';
  els.hudGateBadge.dataset.gate = 'idle';
  els.hudGateBadge.textContent = 'FİLTRE: BEKLEMEDE';
  els.whisperHud.dataset.active = 'false';
  els.meterFill.style.width = '0%';
}

function setWearerSpeaking(active) {
  state.wearerSpeaking = active;
  audioEngine.setWearerSpeaking(active);
  els.wearerSpeakBtn.setAttribute('aria-pressed', String(active));
  els.wearerSpeakLabel.textContent = active ? 'Konuşuyorsun (Sessiz)' : 'Ben Konuşuyorum';

  if (active) {
    els.hudGateBadge.dataset.gate = 'ducked';
    els.hudGateBadge.textContent = 'KENDİ SESİN · SUSTURULDU';
  } else if (state.running) {
    els.hudGateBadge.dataset.gate = 'silent';
    els.hudGateBadge.textContent = 'FİLTRE: DİNLENİYOR';
  }
}

// Event Bindings
function bindEvents() {
  // Tabs
  document.querySelectorAll('.tab-btn').forEach((btn) => {
    btn.addEventListener('click', () => {
      const target = btn.dataset.tab;
      document.querySelectorAll('.tab-btn').forEach((b) => b.setAttribute('aria-selected', String(b === btn)));
      $('panelSimulator').classList.toggle('hidden', target !== 'simulator');
      $('panelStream').classList.toggle('hidden', target !== 'stream');
      $('panelPrompt').classList.toggle('hidden', target !== 'prompt');
    });
  });

  // Start / Stop Live
  els.startStopBtn.addEventListener('click', () => {
    if (state.running) stopLiveSession(true);
    else startLiveSession();
  });

  // Wearer Speaking toggle (prevents own-voice loop)
  els.wearerSpeakBtn.addEventListener('click', () => {
    setWearerSpeaking(!state.wearerSpeaking);
  });

  // Hold Spacebar shortcut on desktop when not typing in an input
  window.addEventListener('keydown', (e) => {
    if (e.code === 'Space' && !['INPUT', 'TEXTAREA', 'SELECT'].includes(document.activeElement?.tagName)) {
      if (!e.repeat) {
        e.preventDefault();
        setWearerSpeaking(true);
      }
    }
  });
  window.addEventListener('keyup', (e) => {
    if (e.code === 'Space' && !['INPUT', 'TEXTAREA', 'SELECT'].includes(document.activeElement?.tagName)) {
      e.preventDefault();
      setWearerSpeaking(false);
    }
  });

  // Snap & Translate
  els.snapTranslateBtn.addEventListener('click', () => {
    if (!state.running) {
      addLog('warn', 'Anlık tarama için önce canlı oturumu başlatın.');
      els.whisperHudMeta.textContent = 'Önce Canlı Oturumu Başlatın';
      return;
    }
    if (state.cameraEnabled) {
      cameraEngine.snapNow();
    }
    liveClient.sendQuickNudge(
      `Kamerada şu an önümde görünen metni, tabelayı veya nesneyi en fazla 1-2 çok kısa cümleyle ${state.nativeLang} olarak kulağıma özetle.`
    );
    els.whisperHudMeta.textContent = 'Görsel taranıyor...';
  });

  // Mute Mic
  els.muteMicBtn.addEventListener('click', () => {
    state.micMuted = !state.micMuted;
    audioEngine.setMuted(state.micMuted);
    els.muteMicBtn.setAttribute('aria-pressed', String(state.micMuted));
  });

  // Camera Toggle & Flip
  els.toggleCameraBtn.addEventListener('click', async () => {
    state.cameraEnabled = !state.cameraEnabled;
    els.toggleCameraBtn.setAttribute('aria-pressed', String(state.cameraEnabled));
    els.toggleCameraLabel.textContent = state.cameraEnabled ? 'Kamera Açık' : 'Kamera Kapalı';
    refreshPromptPreview();

    if (state.running) {
      if (state.cameraEnabled) {
        await cameraEngine.start();
        els.cameraVideo.classList.add('active');
        els.viewfinderStandby.classList.add('hidden-video');
      } else {
        cameraEngine.stop();
        els.cameraVideo.classList.remove('active');
        els.viewfinderStandby.classList.remove('hidden-video');
        els.camStatVal.textContent = 'SADECE SES';
      }
    }
  });

  els.flipCameraBtn.addEventListener('click', async () => {
    const mode = await cameraEngine.flipCamera();
    addLog('info', `Kamera yönü değişti: ${mode === 'environment' ? 'Arka (POV)' : 'Ön'}`);
  });

  // Volume
  els.volumeSlider.addEventListener('input', () => {
    audioEngine.setVolume(Number(els.volumeSlider.value) / 100);
  });

  // Profile & Settings Inputs
  const syncProfile = () => {
    state.wearerName = els.wearerNameInput.value.trim() || 'Kullanıcı';
    state.wearerAliases = els.wearerAliasesInput.value;
    state.nativeLang = els.nativeLangSelect.value;
    state.foreignLang = els.foreignLangSelect.value;
    state.contextNote = els.contextNoteInput.value;
    state.replyInForeign = els.replyInForeignToggle.checked;
    state.sensitivity = els.sensitivitySelect.value;
    state.proactiveAudio = els.proactiveAudioToggle.checked;
    state.cameraFps = Number(els.cameraFpsSelect.value);
    state.sceneDiff = els.sceneDiffToggle.checked;
    state.voiceName = els.voiceSelect.value;
    state.model = els.modelSelect.value;
    state.apiVersion = els.apiVersionSelect.value;

    cameraEngine.setFps(state.cameraFps);
    cameraEngine.setSceneDiff(state.sceneDiff);
    refreshPromptPreview();
  };

  [
    els.wearerNameInput,
    els.wearerAliasesInput,
    els.nativeLangSelect,
    els.foreignLangSelect,
    els.contextNoteInput,
    els.replyInForeignToggle,
    els.sensitivitySelect,
    els.proactiveAudioToggle,
    els.cameraFpsSelect,
    els.sceneDiffToggle,
    els.voiceSelect,
    els.modelSelect,
    els.apiVersionSelect,
  ].forEach((el) => {
    el.addEventListener('input', syncProfile);
    el.addEventListener('change', syncProfile);
  });

  els.noiseGateSlider.addEventListener('input', () => {
    state.noiseGateDb = Number(els.noiseGateSlider.value);
    updateNoiseGateMarker();
  });

  els.speakerDeviceSelect.addEventListener('change', () => {
    if (els.speakerDeviceSelect.value) {
      audioEngine.setOutputDevice(els.speakerDeviceSelect.value).catch((err) => {
        addLog('warn', `Çıkış cihazı değiştirilemedi: ${err.message}`);
      });
    }
  });

  // API key visibility & session persistence
  els.toggleKeyVisBtn.addEventListener('click', () => {
    const isPass = els.apiKeyInput.type === 'password';
    els.apiKeyInput.type = isPass ? 'text' : 'password';
    els.toggleKeyVisBtn.textContent = isPass ? 'Gizle' : 'Göster';
  });

  els.rememberKeyToggle.addEventListener('change', () => {
    if (els.rememberKeyToggle.checked && els.apiKeyInput.value.trim()) {
      sessionStorage.setItem('whisperglass_api_key', els.apiKeyInput.value.trim());
    } else {
      sessionStorage.removeItem('whisperglass_api_key');
    }
  });

  // Copy Prompt
  els.copyPromptBtn.addEventListener('click', async () => {
    try {
      await navigator.clipboard.writeText(els.promptPreview.textContent);
      els.copyPromptBtn.textContent = 'Kopyalandı';
      setTimeout(() => (els.copyPromptBtn.textContent = 'Promptu Kopyala'), 1600);
    } catch {
      addLog('warn', 'Panoya kopyalanamadı.');
    }
  });

  // Clear Feed
  els.clearFeedBtn.addEventListener('click', () => {
    els.transcriptFeed.innerHTML = '<div class="feed-empty">Akış temizlendi.</div>';
    state.inputDraftEl = null;
    state.outputDraftEl = null;
  });
}

// Init
function init() {
  const savedKey = sessionStorage.getItem('whisperglass_api_key');
  if (savedKey) {
    els.apiKeyInput.value = savedKey;
    els.rememberKeyToggle.checked = true;
  }

  renderModes();
  renderModelsAndVoices();
  renderSimulator();
  updateNoiseGateMarker();
  refreshPromptPreview();
  bindEvents();
  populateAudioDevices();

  // Select first scenario preview (without auto-speaking) so inspector is populated cleanly
  const firstSc = DEMO_SCENARIOS[0];
  els.gateVerdictBadge.textContent = firstSc.verdict;
  els.gateVerdictBadge.className = 'mono gate-verdict pass';
  els.gateConfidenceVal.textContent = `Yönelim Skoru: %${Math.round(firstSc.confidence * 100)} · ${firstSc.latencyMs} ms`;
  els.gateAmbientText.textContent = firstSc.ambientTranscript;
  els.gateVisualText.textContent = firstSc.visualCue;
  els.gateAcousticText.textContent = firstSc.acousticCue;
}

init();
