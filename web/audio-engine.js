/**
 * WhisperGlass — Real-Time Audio Engine
 *
 * - Captures microphone (16kHz 16-bit LE PCM via inline AudioWorklet with fallback)
 * - AEC + Noise Suppression + AGC enabled for earpiece/phone coexistence
 * - Soft RMS dB Noise Gate with hangover tail (keeps server-side VAD clock steady)
 * - Gapless 24kHz PCM Whisper Player with instant barge-in flush & device routing
 */

const WORKLET_CODE = `
class PcmCaptureProcessor extends AudioWorkletProcessor {
  constructor(options) {
    super();
    this.targetRate = (options.processorOptions && options.processorOptions.targetRate) || 16000;
    this.ratio = sampleRate / this.targetRate;
    this.chunkSamples = 1600; // 100ms at 16kHz
    this.buffer = new Float32Array(this.chunkSamples);
    this.writeIdx = 0;
    this.resamplePos = 0;
  }

  process(inputs) {
    const input = inputs[0];
    if (!input || !input[0] || input[0].length === 0) return true;
    const channel = input[0];

    while (this.resamplePos < channel.length) {
      const idx = Math.floor(this.resamplePos);
      const frac = this.resamplePos - idx;
      const s0 = channel[idx];
      const s1 = idx + 1 < channel.length ? channel[idx + 1] : s0;
      this.buffer[this.writeIdx++] = s0 + (s1 - s0) * frac;

      if (this.writeIdx >= this.chunkSamples) {
        const out = new Float32Array(this.buffer);
        this.port.postMessage(out, [out.buffer]);
        this.writeIdx = 0;
      }
      this.resamplePos += this.ratio;
    }
    this.resamplePos -= channel.length;
    return true;
  }
}
registerProcessor('pcm-capture-processor', PcmCaptureProcessor);
`;

export function float32ToInt16Base64(float32) {
  const int16 = new Int16Array(float32.length);
  for (let i = 0; i < float32.length; i++) {
    const clamped = Math.max(-1, Math.min(1, float32[i]));
    int16[i] = clamped < 0 ? clamped * 0x8000 : clamped * 0x7fff;
  }
  const bytes = new Uint8Array(int16.buffer);
  let binary = '';
  const step = 0x8000;
  for (let i = 0; i < bytes.length; i += step) {
    binary += String.fromCharCode.apply(null, bytes.subarray(i, i + step));
  }
  return btoa(binary);
}

export function base64Pcm16ToFloat32(base64) {
  const binary = atob(base64);
  const len = binary.length;
  const bytes = new Uint8Array(len);
  for (let i = 0; i < len; i++) {
    bytes[i] = binary.charCodeAt(i);
  }
  const view = new DataView(bytes.buffer);
  const samples = Math.floor(len / 2);
  const float32 = new Float32Array(samples);
  for (let i = 0; i < samples; i++) {
    float32[i] = view.getInt16(i * 2, true) / 32768;
  }
  return float32;
}

export class AudioEngine {
  constructor({ onChunk, onMeter, onPlaybackState } = {}) {
    this.onChunk = onChunk || (() => {});
    this.onMeter = onMeter || (() => {});
    this.onPlaybackState = onPlaybackState || (() => {});

    this.captureCtx = null;
    this.playCtx = null;
    this.playGain = null;
    this.stream = null;
    this.workletNode = null;
    this.fallbackNode = null;
    this.sourceNode = null;

    this.isCapturing = false;
    this.micMuted = false;
    this.wearerSpeaking = false;
    this.noiseGateDb = -46;
    this.gateHangoverMs = 450;
    this.lastAboveGateAt = 0;
    this.volume = 0.85;

    this.nextPlayTime = 0;
    this.activeSources = new Set();
    this.isPlaying = false;
  }

  async listDevices() {
    if (!navigator.mediaDevices?.enumerateDevices) {
      return { inputs: [], outputs: [] };
    }
    const devices = await navigator.mediaDevices.enumerateDevices();
    return {
      inputs: devices.filter((d) => d.kind === 'audioinput'),
      outputs: devices.filter((d) => d.kind === 'audiooutput'),
    };
  }

  async initPlayback(outputDeviceId = '') {
    if (!this.playCtx || this.playCtx.state === 'closed') {
      const AudioCtx = window.AudioContext || window.webkitAudioContext;
      this.playCtx = new AudioCtx({ sampleRate: 24000 });
      this.playGain = this.playCtx.createGain();
      this.playGain.gain.value = this.volume;
      this.playGain.connect(this.playCtx.destination);
    }
    if (this.playCtx.state === 'suspended') {
      await this.playCtx.resume();
    }
    if (outputDeviceId && typeof this.playCtx.setSinkId === 'function') {
      try {
        await this.playCtx.setSinkId(outputDeviceId);
      } catch (err) {
        console.warn('setSinkId failed:', err);
      }
    }
  }

  async startCapture({ inputDeviceId = '', outputDeviceId = '' } = {}) {
    await this.initPlayback(outputDeviceId);

    const constraints = {
      audio: {
        deviceId: inputDeviceId ? { exact: inputDeviceId } : undefined,
        channelCount: 1,
        echoCancellation: true,
        noiseSuppression: true,
        autoGainControl: true,
      },
      video: false,
    };

    this.stream = await navigator.mediaDevices.getUserMedia(constraints);
    const AudioCtx = window.AudioContext || window.webkitAudioContext;
    this.captureCtx = new AudioCtx();
    if (this.captureCtx.state === 'suspended') {
      await this.captureCtx.resume();
    }

    this.sourceNode = this.captureCtx.createMediaStreamSource(this.stream);
    const silentSink = this.captureCtx.createGain();
    silentSink.gain.value = 0;
    silentSink.connect(this.captureCtx.destination);

    if (this.captureCtx.audioWorklet && typeof Blob !== 'undefined') {
      try {
        const blob = new Blob([WORKLET_CODE], { type: 'application/javascript' });
        const url = URL.createObjectURL(blob);
        await this.captureCtx.audioWorklet.addModule(url);
        URL.revokeObjectURL(url);

        this.workletNode = new AudioWorkletNode(this.captureCtx, 'pcm-capture-processor', {
          processorOptions: { targetRate: 16000 },
        });
        this.workletNode.port.onmessage = (e) => this._handleFloatChunk(e.data);
        this.sourceNode.connect(this.workletNode);
        this.workletNode.connect(silentSink);
      } catch (err) {
        console.warn('AudioWorklet unavailable, using fallback processor:', err);
        this._setupFallbackProcessor(silentSink);
      }
    } else {
      this._setupFallbackProcessor(silentSink);
    }

    this.isCapturing = true;
  }

  _setupFallbackProcessor(silentSink) {
    const bufferSize = 4096;
    const ratio = this.captureCtx.sampleRate / 16000;
    this.fallbackNode = this.captureCtx.createScriptProcessor(bufferSize, 1, 1);
    this.fallbackNode.onaudioprocess = (event) => {
      const input = event.inputBuffer.getChannelData(0);
      const outLen = Math.floor(input.length / ratio);
      const resampled = new Float32Array(outLen);
      for (let i = 0; i < outLen; i++) {
        resampled[i] = input[Math.min(input.length - 1, Math.floor(i * ratio))];
      }
      this._handleFloatChunk(resampled);
    };
    this.sourceNode.connect(this.fallbackNode);
    this.fallbackNode.connect(silentSink);
  }

  _handleFloatChunk(samples) {
    if (!this.isCapturing) return;

    // Compute RMS dB
    let sumSq = 0;
    for (let i = 0; i < samples.length; i++) {
      sumSq += samples[i] * samples[i];
    }
    const rms = Math.sqrt(sumSq / samples.length);
    const db = rms > 1e-6 ? 20 * Math.log10(rms) : -90;
    const now = performance.now();

    const aboveGate = db >= this.noiseGateDb;
    if (aboveGate) this.lastAboveGateAt = now;
    const gateOpen = aboveGate || now - this.lastAboveGateAt < this.gateHangoverMs;

    this.onMeter({
      db: Math.max(-72, Math.min(0, db)),
      rms,
      gateOpen: gateOpen && !this.micMuted && !this.wearerSpeaking,
      muted: this.micMuted,
      wearerSpeaking: this.wearerSpeaking,
    });

    // When wearer is speaking or mic muted, suppress transmission to avoid self-triggering
    if (this.micMuted || this.wearerSpeaking) {
      return;
    }

    // Soft noise gate: attenuate background hum while preserving continuous 16kHz clock for server VAD
    let outSamples = samples;
    if (!gateOpen) {
      outSamples = new Float32Array(samples.length); // clean silence frames
    }

    const base64 = float32ToInt16Base64(outSamples);
    this.onChunk(base64, { db, gateOpen });
  }

  playPcm24kBase64(base64) {
    if (!this.playCtx || this.wearerSpeaking) return;
    if (this.playCtx.state === 'suspended') {
      this.playCtx.resume().catch(() => {});
    }

    const float32 = base64Pcm16ToFloat32(base64);
    if (float32.length === 0) return;

    const audioBuffer = this.playCtx.createBuffer(1, float32.length, 24000);
    audioBuffer.copyToChannel(float32, 0);

    const source = this.playCtx.createBufferSource();
    source.buffer = audioBuffer;
    source.connect(this.playGain);

    const now = this.playCtx.currentTime;
    if (this.nextPlayTime < now + 0.015) {
      this.nextPlayTime = now + 0.025;
    }

    source.start(this.nextPlayTime);
    this.nextPlayTime += audioBuffer.duration;
    this.activeSources.add(source);

    if (!this.isPlaying) {
      this.isPlaying = true;
      this.onPlaybackState(true);
    }

    source.onended = () => {
      this.activeSources.delete(source);
      if (this.activeSources.size === 0) {
        this.isPlaying = false;
        this.onPlaybackState(false);
      }
    };
  }

  /** Instant barge-in flush (<10ms) */
  clearPlayback() {
    for (const src of this.activeSources) {
      try {
        src.stop();
        src.disconnect();
      } catch {
        // already stopped
      }
    }
    this.activeSources.clear();
    if (this.playCtx) {
      this.nextPlayTime = this.playCtx.currentTime;
    }
    if (this.isPlaying) {
      this.isPlaying = false;
      this.onPlaybackState(false);
    }
  }

  setVolume(val) {
    this.volume = Math.max(0, Math.min(1.5, val));
    if (this.playGain && this.playCtx) {
      this.playGain.gain.setTargetAtTime(this.volume, this.playCtx.currentTime, 0.02);
    }
  }

  setNoiseGateDb(db) {
    this.noiseGateDb = db;
  }

  setMuted(muted) {
    this.micMuted = muted;
  }

  setWearerSpeaking(speaking) {
    this.wearerSpeaking = speaking;
    if (speaking) {
      this.clearPlayback();
    }
  }

  async setOutputDevice(deviceId) {
    if (this.playCtx && typeof this.playCtx.setSinkId === 'function') {
      await this.playCtx.setSinkId(deviceId);
    }
  }

  /** Soft TTS fallback for Demo Simulator mode */
  speakDemoWhisper(text, lang = 'tr-TR') {
    if (typeof window === 'undefined' || !window.speechSynthesis || !text) return;
    window.speechSynthesis.cancel();
    const utter = new SpeechSynthesisUtterance(text);
    utter.lang = lang;
    utter.rate = 1.08;
    utter.pitch = 0.96;
    utter.volume = Math.min(1, this.volume);
    utter.onstart = () => this.onPlaybackState(true);
    utter.onend = () => this.onPlaybackState(false);
    utter.onerror = () => this.onPlaybackState(false);
    window.speechSynthesis.speak(utter);
  }

  stopCapture() {
    this.isCapturing = false;
    this.clearPlayback();

    if (this.workletNode) {
      try {
        this.workletNode.disconnect();
      } catch {}
      this.workletNode = null;
    }
    if (this.fallbackNode) {
      try {
        this.fallbackNode.disconnect();
      } catch {}
      this.fallbackNode = null;
    }
    if (this.sourceNode) {
      try {
        this.sourceNode.disconnect();
      } catch {}
      this.sourceNode = null;
    }
    if (this.stream) {
      this.stream.getTracks().forEach((t) => t.stop());
      this.stream = null;
    }
    if (this.captureCtx) {
      this.captureCtx.close().catch(() => {});
      this.captureCtx = null;
    }
  }
}
