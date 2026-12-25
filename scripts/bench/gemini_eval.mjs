#!/usr/bin/env node
// Measures the real Gemini Live Translate models on the public benchmark speech (make_bench.py).
// The setup message and the 100 ms streaming are the same as in GeminiLiveClient.kt / LiveStreamGate.kt.
//
// Usage: GEMINI_API_KEY=... node gemini_eval.mjs <bench-audio> [sentences per scenario]
// The key is only read from the environment and is never printed. Needs Node 22 or later.
//
// Every connection plays two recordings with 4 s of room noise between them, in real time, because some
// models lose the first words after a pause. Connections run at the same time to save time.
import fs from 'node:fs';
import path from 'node:path';

const [dir, count = '6'] = process.argv.slice(2);
const KEY = process.env.GEMINI_API_KEY;
const HOST = process.env.GEMINI_WS ?? 'wss://generativelanguage.googleapis.com';
const MODELS = (process.env.MODELS ?? 'gemini-3.5-live-translate-preview,gemini-4-live-translate').split(',');
const PARALLEL = Number(process.env.PARALLEL ?? 6);
const INSTRUCTION = 'The speakers are people in Turkey in everyday conversation. They talk fast and informally, swallow syllables, and may have a strong regional accent (Black Sea, Aegean, Central, Eastern or Southeastern Anatolian, Thracian, Cypriot). Several people can talk one after another. Translate what they mean into short, natural spoken English. Keep names, numbers, times, prices and negation exactly as spoken.';
if (!dir || !KEY) { console.error('Set GEMINI_API_KEY and give the bench-audio folder.'); process.exit(2); }

const GAP_MS = 4000, TAIL_MS = 6000, CHUNK = 3200;
const sleep = ms => new Promise(r => setTimeout(r, ms));

function pcm(file) {
  const b = fs.readFileSync(path.join(dir, file));
  let at = 12;
  while (b.toString('ascii', at, at + 4) !== 'data') at += 8 + b.readUInt32LE(at + 4);
  return b.subarray(at + 8, at + 8 + b.readUInt32LE(at + 4));
}
const noise = ms => { const b = Buffer.alloc(ms * 32); for (let i = 0; i < b.length; i += 2) b.writeInt16LE(Math.round((Math.random() - 0.5) * 30), i); return b; };

function run(model, items) {
  const audio = [], marks = [];
  let ms = 0;
  for (const it of items) {
    const p = pcm(it.file);
    marks.push({ start: ms + 500, end: ms + it.refs.at(-1).endMs });
    audio.push(p, noise(GAP_MS)); ms += p.length / 32 + GAP_MS;
  }
  audio.push(noise(TAIL_MS));
  const all = Buffer.concat(audio);
  return new Promise(resolve => {
    const r = { model, scenario: items[0].scenario, items, heard: '', said: '', outMs: 0, audible: [], error: null, marks };
    const ws = new WebSocket(`${HOST}/ws/google.ai.generativelanguage.v1beta.GenerativeService.BidiGenerateContent?key=${encodeURIComponent(KEY)}`);
    let done = false, t0 = 0;
    const finish = error => { if (done) return; done = true; r.error = error; try { ws.close(); } catch {} resolve(r); };
    const guard = setTimeout(() => finish('no setupComplete in 15 s'), 15000);
    ws.onopen = () => ws.send(JSON.stringify({ setup: {
      model: `models/${model}`,
      generationConfig: { responseModalities: ['AUDIO'], translationConfig: { targetLanguageCode: 'en', echoTargetLanguage: false },
        speechConfig: { voiceConfig: { prebuiltVoiceConfig: { voiceName: 'Kore' } } } },
      inputAudioTranscription: { languageCodes: ['tr-TR'] }, outputAudioTranscription: {},
      realtimeInputConfig: { activityHandling: 'NO_INTERRUPTION' },
      systemInstruction: { parts: [{ text: INSTRUCTION }] } } }));
    ws.onerror = () => finish('connection error');
    ws.onclose = e => finish(`closed ${e.code} ${String(e.reason).slice(0, 160)}`);
    ws.onmessage = async ev => {
      const m = JSON.parse(typeof ev.data === 'string' ? ev.data : await ev.data.text());
      if (m.setupComplete) { clearTimeout(guard); stream(); return; }
      const sc = m.serverContent; if (!sc) return;
      if (sc.inputTranscription?.text) r.heard += sc.inputTranscription.text;
      if (sc.outputTranscription?.text) r.said += sc.outputTranscription.text;
      for (const part of sc.modelTurn?.parts ?? []) {
        if (!part.inlineData?.data) continue;
        const b = Buffer.from(part.inlineData.data, 'base64');
        let peak = 0; for (let i = 0; i + 1 < b.length; i += 2) peak = Math.max(peak, Math.abs(b.readInt16LE(i)));
        r.outMs += b.length / 48;
        if (peak > 60) r.audible.push(Date.now() - t0);
      }
    };
    async function stream() {
      t0 = Date.now();
      for (let i = 0; i < all.length && !done; i += CHUNK) {
        await sleep(t0 + i / 32 + 100 - Date.now());
        if (!done) ws.send(JSON.stringify({ realtimeInput: { audio: { mimeType: 'audio/pcm;rate=16000', data: all.subarray(i, i + CHUNK).toString('base64') } } }));
      }
      finish(null);
    }
  });
}

const norm = s => s.toLocaleLowerCase('tr').replace(/[’']/g, '').replace(/[^\p{L}\p{N}\s]/gu, ' ').split(/\s+/).filter(Boolean);
function edits(a, b) {
  let row = b.map((_, j) => j + 1);
  a.forEach((x, i) => { let diag = i, left = i + 1; row = row.map((up, j) => { const v = Math.min(up + 1, left + 1, diag + (x === b[j] ? 0 : 1)); diag = up; left = v; return v; }); });
  return b.length ? row.at(-1) : a.length;
}
function chrf(hyp, ref) {
  const grams = (s, n) => { const m = new Map(); const t = s.toLowerCase().replace(/\s+/g, ''); for (let i = 0; i + n <= t.length; i++) m.set(t.slice(i, i + n), (m.get(t.slice(i, i + n)) ?? 0) + 1); return m; };
  let P = 0, R = 0;
  for (let n = 1; n <= 6; n++) {
    const h = grams(hyp, n), g = grams(ref, n); let hit = 0, ht = 0, gt = 0;
    for (const [k, v] of h) { hit += Math.min(v, g.get(k) ?? 0); ht += v; } for (const v of g.values()) gt += v;
    P += ht ? hit / ht : 0; R += gt ? hit / gt : 0;
  }
  P /= 6; R /= 6; return P + R ? 100 * 5 * P * R / (4 * P + R) : 0;
}
const median = a => a.length ? [...a].sort((x, y) => x - y)[Math.floor(a.length / 2)] : null;

const bench = JSON.parse(fs.readFileSync(path.join(dir, 'bench.json'), 'utf8'));
const jobs = [];
for (const model of MODELS) for (const sc of ['clean', 'pauses', 'far_noise', 'fast', 'dialog']) {
  const list = bench.items.filter(i => i.scenario === sc).slice(0, sc === 'dialog' ? Math.ceil(count / 3) : Number(count));
  for (let i = 0; i < list.length; i += 2) jobs.push([model, list.slice(i, i + 2)]);
}
const results = [];
await Promise.all(Array.from({ length: PARALLEL }, async () => { while (jobs.length) { const j = jobs.shift(); results.push(await run(...j)); } }));

console.log('## Gemini Live Translate on Turkish speech\n');
console.log('| Model | Scenario | Sentences | Words right | Translation (chrF) | First sound after speech starts | Last sound after speech ends | First word lost | Failed |');
console.log('|---|---|---|---|---|---|---|---|---|');
for (const model of MODELS) for (const sc of ['clean', 'pauses', 'far_noise', 'fast', 'dialog']) {
  const all = results.filter(r => r.model === model && r.scenario === sc), ok = all.filter(r => !r.error);
  let err = 0, words = 0, score = 0, lost = 0, n = 0; const first = [], last = [];
  for (const r of ok) {
    const ref = r.items.flatMap(i => i.refs.map(x => norm(x.tr))), heard = norm(r.heard);
    err += edits(ref.flat(), heard); words += ref.flat().length; n += ref.length;
    score += chrf(r.said, r.items.flatMap(i => i.refs.map(x => x.en)).join(' '));
    lost += ref.filter(s => !heard.includes(s[0])).length;
    r.marks.forEach((m, k) => {
      const until = r.marks[k + 1]?.start ?? Infinity;
      const a = r.audible.filter(t => t > m.start + 300 && t < until + 300);
      if (a.length) { first.push(a[0] - m.start); last.push(a.at(-1) - m.end); }
    });
  }
  const pct = words ? `${(100 * (1 - err / words)).toFixed(1)}%` : '-';
  console.log(`| ${model} | ${sc} | ${n} | ${pct} | ${ok.length ? (score / ok.length).toFixed(1) : '-'} | ${median(first) ?? '-'} ms | ${median(last) ?? '-'} ms | ${lost}/${n} | ${all.length - ok.length}/${all.length} |`);
}
const errors = [...new Set(results.filter(r => r.error).map(r => `${r.model}: ${r.error}`))];
if (errors.length) console.log(`\nErrors:\n${errors.map(e => `- ${e}`).join('\n')}`);
console.log('\n<details><summary>Every connection</summary>\n');
for (const r of results) console.log(`- ${r.model} · ${r.items.map(i => i.file).join(' + ')} · ${Math.round(r.outMs / 1000)} s of audio received\n  - said: ${r.items.flatMap(i => i.refs.map(x => x.tr)).join(' | ')}\n  - heard: ${r.heard.trim()}\n  - translated: ${r.said.trim()}`);
console.log('\n</details>');
if (results.every(r => r.error)) process.exit(1);
