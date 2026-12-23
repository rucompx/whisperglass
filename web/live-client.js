/**
 * WhisperGlass — Gemini Multimodal Live API WebSocket Client (BidiGenerateContent)
 *
 * Implements modern 2026 wire protocol:
 * - realtimeInput.audio & realtimeInput.video (avoids deprecated mediaChunks)
 * - proactivity.proactiveAudio (native ambient silence / addressee filtering)
 * - inputAudioTranscription & outputAudioTranscription
 * - contextWindowCompression.slidingWindow (unlimited session duration)
 * - sessionResumption + GoAway transparent reconnect
 */

export const SUPPORTED_MODELS = [
  {
    id: 'gemini-live-1',
    label: 'Gemini Live 1 (GA — Önerilen)',
    note: '70+ dil, düşük gecikme, ses+video+proactive audio',
    isTranslateOnly: false,
  },
  {
    id: 'gemini-4-live',
    label: 'Gemini 4 Live',
    note: 'Çok dilli ses+video, Proactive Video & Audio',
    isTranslateOnly: false,
  },
  {
    id: 'gemini-4-live-translate',
    label: 'Gemini 4 Live Translate',
    note: 'Sadece anlık konuşma çevirisi (<2 sn)',
    isTranslateOnly: true,
  },
  {
    id: 'gemini-2.5-flash-native-audio-preview-12-2025',
    label: 'Gemini 2.5 Flash Native Audio',
    note: 'Hafif native ses+görüntü modeli',
    isTranslateOnly: false,
  },
];

export const PRESET_VOICES = [
  { id: 'Puck', label: 'Puck (Doğal, Dengeli)' },
  { id: 'Kore', label: 'Kore (Sakin, Net)' },
  { id: 'Charon', label: 'Charon (Derin, Fısıltı Dostu)' },
  { id: 'Aoede', label: 'Aoede (Yumuşak, Akıcı)' },
  { id: 'Fenrir', label: 'Fenrir (Kararlı, Kısa)' },
];

export class GeminiLiveClient {
  constructor(callbacks = {}) {
    this.onStateChange = callbacks.onStateChange || (() => {});
    this.onAudioChunk = callbacks.onAudioChunk || (() => {});
    this.onInputTranscript = callbacks.onInputTranscript || (() => {});
    this.onOutputTranscript = callbacks.onOutputTranscript || (() => {});
    this.onInterrupted = callbacks.onInterrupted || (() => {});
    this.onTurnComplete = callbacks.onTurnComplete || (() => {});
    this.onLatency = callbacks.onLatency || (() => {});
    this.onUsage = callbacks.onUsage || (() => {});
    this.onLog = callbacks.onLog || (() => {});

    this.ws = null;
    this.config = null;
    this.isReady = false;
    this.resumptionHandle = null;
    this.manualClose = false;
    this.retriedWithoutProactivity = false;
    this.lastSpeechSentAt = 0;
    this.awaitingFirstAudio = false;
  }

  connect(config) {
    this.config = { ...config };
    this.manualClose = false;
    this.retriedWithoutProactivity = false;
    this._openSocket();
  }

  _openSocket() {
    if (!this.config?.apiKey) {
      this.onStateChange('error', 'Gemini API anahtarı gerekli.');
      return;
    }

    const version = this.config.apiVersion || 'v1beta';
    const url =
      `wss://generativelanguage.googleapis.com/ws/` +
      `google.ai.generativelanguage.${version}.GenerativeService.BidiGenerateContent` +
      `?key=${encodeURIComponent(this.config.apiKey.trim())}`;

    this.isReady = false;
    this.onStateChange('connecting', `${this.config.model} bağlanıyor...`);
    this.onLog('info', `WebSocket açılıyor (${version} · ${this.config.model})`);

    try {
      this.ws = new WebSocket(url);
    } catch (err) {
      this.onStateChange('error', `WebSocket başlatılamadı: ${err.message}`);
      return;
    }

    this.ws.onopen = () => {
      this.onLog('info', 'Socket açık, oturum kurulumu gönderiliyor...');
      this._sendSetup();
    };

    this.ws.onmessage = async (event) => {
      try {
        const text = event.data instanceof Blob ? await event.data.text() : event.data;
        const msg = JSON.parse(text);
        this._handleServerMessage(msg);
      } catch (err) {
        this.onLog('warn', `Mesaj ayrıştırma hatası: ${err.message}`);
      }
    };

    this.ws.onerror = () => {
      this.onLog('error', 'WebSocket bağlantı hatası oluştu.');
    };

    this.ws.onclose = (event) => {
      const wasReady = this.isReady;
      this.isReady = false;
      const reason = event.reason || `Kod ${event.code}`;
      this.onLog('warn', `Bağlantı kapandı (${event.code}): ${reason}`);

      if (this.manualClose) {
        this.onStateChange('disconnected', 'Bağlantı sonlandırıldı.');
        return;
      }

      // Automatic compatibility fallback if a model rejects proactivity on v1beta
      if (
        !wasReady &&
        !this.retriedWithoutProactivity &&
        this.config.proactiveAudio &&
        (event.code === 1007 || /proactiv/i.test(reason))
      ) {
        this.retriedWithoutProactivity = true;
        this.config.proactiveAudio = false;
        this.onLog('warn', 'Model proactivity alanını reddetti; prompt-tabanlı sessizlik moduyla tekrar bağlanılıyor...');
        setTimeout(() => this._openSocket(), 250);
        return;
      }

      // Seamless resumption if we had a handle and got disconnected mid-session
      if (wasReady && this.resumptionHandle) {
        this.onLog('info', 'Oturum kurtarma anahtarı ile yeniden bağlanılıyor...');
        this.onStateChange('connecting', 'Oturum devam ettiriliyor...');
        setTimeout(() => this._openSocket(), 600);
        return;
      }

      this.onStateChange('error', `Bağlantı kapandı (${event.code}): ${reason}`);
    };
  }

  _sendSetup() {
    const modelName = this.config.model.startsWith('models/')
      ? this.config.model
      : `models/${this.config.model}`;

    const isTranslateOnly = this.config.model.includes('translate');

    const setup = {
      model: modelName,
      generationConfig: {
        responseModalities: ['AUDIO'],
        speechConfig: {
          voiceConfig: {
            prebuiltVoiceConfig: {
              voiceName: this.config.voiceName || 'Kore',
            },
          },
        },
      },
      inputAudioTranscription: {},
      outputAudioTranscription: {},
      contextWindowCompression: {
        slidingWindow: {},
      },
      sessionResumption: this.resumptionHandle ? { handle: this.resumptionHandle } : {},
    };

    if (!isTranslateOnly && this.config.systemInstruction) {
      setup.systemInstruction = {
        parts: [{ text: this.config.systemInstruction }],
      };
    }

    // Only include proactivity when enabled (some newer models reject proactiveAudio: false)
    if (!isTranslateOnly && this.config.proactiveAudio) {
      setup.proactivity = { proactiveAudio: true };
    }

    this._send({ setup });
  }

  _handleServerMessage(msg) {
    if (msg.setupComplete) {
      this.isReady = true;
      this.onStateChange('connected', 'Canlı bağlantı hazır');
      this.onLog('ok', `Oturum kuruldu (${this.config.model})`);
      return;
    }

    if (msg.sessionResumptionUpdate?.newHandle) {
      this.resumptionHandle = msg.sessionResumptionUpdate.newHandle;
    }

    if (msg.goAway) {
      this.onLog('warn', `Sunucu yenileme bildirimi (GoAway: ${msg.goAway.timeLeft || 'yakında'}), oturum devredilecek.`);
      if (this.resumptionHandle && this.ws) {
        this.ws.close(1000, 'Proactive resumption');
      }
      return;
    }

    if (msg.usageMetadata) {
      this.onUsage(msg.usageMetadata);
    }

    const sc = msg.serverContent;
    if (!sc) return;

    if (sc.interrupted) {
      this.awaitingFirstAudio = false;
      this.onInterrupted();
      this.onLog('info', 'Barge-in: Önceki fısıltı kesildi.');
    }

    if (sc.inputTranscription?.text) {
      this.onInputTranscript(sc.inputTranscription.text);
    }

    if (sc.outputTranscription?.text) {
      this.onOutputTranscript(sc.outputTranscription.text);
    }

    if (sc.modelTurn?.parts) {
      for (const part of sc.modelTurn.parts) {
        if (part.inlineData?.data && part.inlineData?.mimeType?.startsWith('audio/')) {
          if (this.awaitingFirstAudio && this.lastSpeechSentAt > 0) {
            const latency = Math.round(performance.now() - this.lastSpeechSentAt);
            if (latency > 50 && latency < 15000) {
              this.onLatency(latency);
            }
            this.awaitingFirstAudio = false;
          }
          this.onAudioChunk(part.inlineData.data);
        }
      }
    }

    if (sc.turnComplete) {
      this.awaitingFirstAudio = false;
      this.onTurnComplete();
    }
  }

  sendAudioPcm16(base64Pcm, { speechDetected = false } = {}) {
    if (!this.isReady) return;
    if (speechDetected) {
      this.lastSpeechSentAt = performance.now();
      this.awaitingFirstAudio = true;
    }
    this._send({
      realtimeInput: {
        audio: {
          mimeType: 'audio/pcm;rate=16000',
          data: base64Pcm,
        },
      },
    });
  }

  sendVideoFrameJpeg(base64Jpeg) {
    if (!this.isReady) return;
    this._send({
      realtimeInput: {
        video: {
          mimeType: 'image/jpeg',
          data: base64Jpeg,
        },
      },
    });
  }

  /** Sends a quick visual/context nudge (e.g. "Bunu Çevir" snap button) */
  sendQuickNudge(text) {
    if (!this.isReady) return;
    this.lastSpeechSentAt = performance.now();
    this.awaitingFirstAudio = true;
    this._send({
      clientContent: {
        turns: [
          {
            role: 'user',
            parts: [{ text }],
          },
        ],
        turnComplete: true,
      },
    });
  }

  _send(payload) {
    if (this.ws && this.ws.readyState === WebSocket.OPEN) {
      this.ws.send(JSON.stringify(payload));
    }
  }

  disconnect() {
    this.manualClose = true;
    this.isReady = false;
    this.resumptionHandle = null;
    if (this.ws) {
      try {
        this.ws.close(1000, 'User ended session');
      } catch {}
      this.ws = null;
    }
    this.onStateChange('disconnected', 'Bağlantı kapalı');
  }
}
