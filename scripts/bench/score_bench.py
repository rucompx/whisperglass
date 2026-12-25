#!/usr/bin/env python3
"""Scores the clips that the pipeline would send to the translator.

Each clip is transcribed ALONE (Whisper large-v3-turbo) and translated ALONE (opus-mt tr-en), then the
pieces are joined in the order the listener would hear them. So a sentence cut into fragments, a clip
in the wrong place and a word lost by the noise filter all cost points.
This is NOT Gemini: use it to compare two versions of the app, not as the quality of the whisper.

Usage: score_bench.py <clips-dir>   (reads results.json, prints Markdown)
"""
import json, os, re, sys
import numpy as np, soundfile as sf
from faster_whisper import WhisperModel
from transformers import MarianMTModel, MarianTokenizer
import jiwer, sacrebleu

DIR = sys.argv[1]
data = json.load(open(os.path.join(DIR, "results.json"), encoding="utf-8"))
if data["items"]:
    asr = WhisperModel("large-v3-turbo", device="cpu", compute_type="int8", cpu_threads=os.cpu_count())
    MT = "Helsinki-NLP/opus-mt-tc-big-tr-en"
    tok, mt = MarianTokenizer.from_pretrained(MT), MarianMTModel.from_pretrained(MT)


def norm(s):
    s = s.replace("İ", "i").replace("I", "ı").lower().replace("’", "").replace("'", "")
    return " ".join(re.sub(r"[^\w\s]", " ", s).split())


def hear(path):
    x, _ = sf.read(path, dtype="float32")
    segs, _ = asr.transcribe(x, language="tr", beam_size=1, condition_on_previous_text=False, without_timestamps=True)
    return " ".join(s.text.strip() for s in segs).strip()


def translate(texts):
    texts = [t for t in texts if t]
    if not texts:
        return ""
    out = mt.generate(**tok(texts, return_tensors="pt", padding=True), num_beams=2, max_new_tokens=160)
    return " ".join(tok.batch_decode(out, skip_special_tokens=True))


print(f"## Speech benchmark: {data['version']}\n")
if data["items"]:
    print("| Scenario | Sentences | Words right | Translation (chrF) | Clips per sentence | Out of order | Wait after speech ends (median / p90) |")
    print("|---|---|---|---|---|---|---|")
detail = []
for sc in ("clean", "pauses", "far_noise", "fast", "dialog"):
    refs, hyps, ens, trs, clips, inv, waits = [], [], [], [], 0, 0, []
    for it in (i for i in data["items"] if i["scenario"] == sc):
        texts = [hear(os.path.join(DIR, c["wav"])) for c in it["clips"]]
        refs.append(norm(" ".join(r["tr"] for r in it["refs"])))
        hyps.append(norm(" ".join(texts)))
        ens.append(" ".join(r["en"] for r in it["refs"]))
        trs.append(translate(texts))
        clips += len(texts)
        inv += it["outOfOrder"]
        waits += it["waitsMs"]
        detail.append((it["file"], [c["durationMs"] for c in it["clips"]], refs[-1], " | ".join(texts), trs[-1]))
    if not refs:
        continue
    n = sum(len(i["refs"]) for i in data["items"] if i["scenario"] == sc)
    wer = jiwer.wer(refs, hyps)
    chrf = sacrebleu.corpus_chrf(trs, [ens]).score
    print(f"| {sc} | {n} | {100 * (1 - wer):.1f}% | {chrf:.1f} | {clips / n:.2f} | {inv} | {f'{np.median(waits):.0f} / {np.percentile(waits, 90):.0f} ms' if waits else 'none: sent while people speak'} |")

s = data.get("speakers")
if s:
    print("\n| Telling 3 people apart | Result |\n|---|---|")
    print(f"| Clip got the number of another person | {s['wrong']}/{s['clips']} |")
    print(f"| Clip holds two people | {s['mixed']}/{s['clips']} |")
    print(f"| Too short to tell | {s['unknown']}/{s['clips']} |")
    print(f"| Numbers used for 3 people | {s['numbers'] / max(1, s['groups']):.1f} |")

v = data.get("voices")
if v:
    print("\n| Own-voice check | Result |\n|---|---|")
    for key, label in (("own", "Own voice that leaked to translation"), ("others", "Other people muted by mistake"), ("reply", "Other person muted when they answer the wearer")):
        t, bad = v[key]["total"], v[key]["wrong"]
        print(f"| {label} | {bad}/{t} ({100 * bad / max(1, t):.1f}%) |")
    lv = v.get("live")
    if lv:
        print(f"| Live stream: own speech replaced by silence | {100 * lv['ownMuted'] / max(1, lv['ownSpeech']):.1f}% |")
        print(f"| Live stream: speech of others replaced by silence | {100 * lv['otherMuted'] / max(1, lv['otherSpeech']):.1f}% |")
    print(f"\nEnrollment failed for {v['enrollFailed']} voice(s).")
    own, oth = np.array(v["own"]["sims"]), np.array(v["others"]["sims"])
    print(f"\nSimilarity: own median {np.median(own):.0f} (p10 {np.percentile(own, 10):.0f}), others median {np.median(oth):.0f} (p90 {np.percentile(oth, 90):.0f}, max {oth.max():.0f}).")
    print("\n| Threshold | Own voice that leaks | Other people muted |\n|---|---|---|")
    for t in (30, 35, 38, 40, 42, 45, 50):
        print(f"| {t} | {100 * np.mean(own < t):.1f}% | {100 * np.mean(oth >= t):.1f}% |")
    best = min(range(15, 75), key=lambda t: np.mean(own < t) + np.mean(oth >= t))
    print(f"Best single threshold: {best} (own missed {100 * np.mean(own < best):.1f}%, others muted {100 * np.mean(oth >= best):.1f}%).")

print("\n<details><summary>Every file</summary>\n")
for f, d, r, h, t in detail:
    print(f"- `{f}` clips {d} ms\n  - said: {r}\n  - heard: {h}\n  - translated: {t}")
print("\n</details>")
