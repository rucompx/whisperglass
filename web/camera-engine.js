/**
 * WhisperGlass — Camera & Optical Scene-Diff Engine
 *
 * Captures POV video frames (default rear camera on phone) at 0.5–1 FPS
 * and skips near-identical frames via a lightweight 16x16 luma diff to save tokens.
 */

export class CameraEngine {
  constructor({ videoEl, onFrame, onStats } = {}) {
    this.videoEl = videoEl;
    this.onFrame = onFrame || (() => {});
    this.onStats = onStats || (() => {});

    this.stream = null;
    this.facingMode = 'environment'; // Rear camera = glasses POV
    this.fps = 1;
    this.maxWidth = 512;
    this.quality = 0.65;
    this.sceneDiffEnabled = true;

    this.timer = null;
    this.captureCanvas = document.createElement('canvas');
    this.captureCtx = this.captureCanvas.getContext('2d', { willReadFrequently: true });
    this.diffCanvas = document.createElement('canvas');
    this.diffCanvas.width = 16;
    this.diffCanvas.height = 16;
    this.diffCtx = this.diffCanvas.getContext('2d', { willReadFrequently: true });

    this.prevLuma = null;
    this.lastSentAt = 0;
    this.framesSent = 0;
    this.framesSkipped = 0;
    this.active = false;
  }

  async start(facingMode = this.facingMode) {
    this.stop();
    this.facingMode = facingMode;

    const constraints = {
      video: {
        facingMode: { ideal: this.facingMode },
        width: { ideal: 1280 },
        height: { ideal: 720 },
      },
      audio: false,
    };

    try {
      this.stream = await navigator.mediaDevices.getUserMedia(constraints);
    } catch {
      // Fallback to any available camera
      this.stream = await navigator.mediaDevices.getUserMedia({ video: true, audio: false });
    }

    if (this.videoEl) {
      this.videoEl.srcObject = this.stream;
      await this.videoEl.play().catch(() => {});
    }

    this.active = true;
    this.prevLuma = null;
    this._startLoop();
  }

  async flipCamera() {
    const next = this.facingMode === 'environment' ? 'user' : 'environment';
    if (this.active) {
      await this.start(next);
    } else {
      this.facingMode = next;
    }
    return this.facingMode;
  }

  setFps(fps) {
    this.fps = Math.max(0.25, Math.min(2, Number(fps) || 1));
    if (this.active) {
      this._startLoop();
    }
  }

  setSceneDiff(enabled) {
    this.sceneDiffEnabled = Boolean(enabled);
  }

  _startLoop() {
    if (this.timer) clearInterval(this.timer);
    const intervalMs = Math.round(1000 / this.fps);
    this.timer = setInterval(() => this._tick(false), intervalMs);
  }

  _computeSceneDiff() {
    if (!this.videoEl || this.videoEl.readyState < 2) return 100;
    this.diffCtx.drawImage(this.videoEl, 0, 0, 16, 16);
    const data = this.diffCtx.getImageData(0, 0, 16, 16).data;
    const luma = new Uint8Array(256);
    for (let i = 0, p = 0; i < data.length; i += 4, p++) {
      luma[p] = (data[i] * 77 + data[i + 1] * 150 + data[i + 2] * 29) >> 8;
    }
    if (!this.prevLuma) {
      this.prevLuma = luma;
      return 100;
    }
    let diffSum = 0;
    for (let i = 0; i < 256; i++) {
      diffSum += Math.abs(luma[i] - this.prevLuma[i]);
    }
    const avgDiff = diffSum / 256;
    if (avgDiff >= 4.2) {
      this.prevLuma = luma;
    }
    return avgDiff;
  }

  _tick(force = false) {
    if (!this.active || !this.videoEl || this.videoEl.readyState < 2) return null;

    const now = performance.now();
    const diff = this._computeSceneDiff();
    const stale = now - this.lastSentAt > 4200;

    if (!force && this.sceneDiffEnabled && diff < 4.2 && !stale) {
      this.framesSkipped++;
      this.onStats({
        sent: this.framesSent,
        skipped: this.framesSkipped,
        diff: diff.toFixed(1),
        status: 'static-skip',
      });
      return null;
    }

    const base64 = this.captureFrame(force ? 768 : this.maxWidth, force ? 0.8 : this.quality);
    if (!base64) return null;

    this.lastSentAt = now;
    this.framesSent++;
    this.onFrame(base64, { diff, forced: force });
    this.onStats({
      sent: this.framesSent,
      skipped: this.framesSkipped,
      diff: diff.toFixed(1),
      status: force ? 'snap' : 'sent',
    });
    return base64;
  }

  captureFrame(maxWidth = this.maxWidth, quality = this.quality) {
    if (!this.videoEl || this.videoEl.readyState < 2) return null;
    const vw = this.videoEl.videoWidth;
    const vh = this.videoEl.videoHeight;
    if (!vw || !vh) return null;

    const scale = Math.min(1, maxWidth / vw);
    const w = Math.max(64, Math.round(vw * scale));
    const h = Math.max(64, Math.round(vh * scale));

    this.captureCanvas.width = w;
    this.captureCanvas.height = h;
    this.captureCtx.drawImage(this.videoEl, 0, 0, w, h);

    const dataUrl = this.captureCanvas.toDataURL('image/jpeg', quality);
    return dataUrl.split(',')[1] || null;
  }

  snapNow() {
    return this._tick(true);
  }

  stop() {
    this.active = false;
    if (this.timer) {
      clearInterval(this.timer);
      this.timer = null;
    }
    if (this.stream) {
      this.stream.getTracks().forEach((t) => t.stop());
      this.stream = null;
    }
    if (this.videoEl) {
      this.videoEl.srcObject = null;
    }
  }
}
