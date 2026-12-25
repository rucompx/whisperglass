#!/usr/bin/env python3
"""Builds the speech benchmark from public datasets (nothing is stored in this repository).

Speech:  google/fleurs tr_tr dev (CC BY 4.0), with the parallel English sentence from en_us.
Voices:  LibriSpeech dev-clean (CC BY 4.0), for the own-voice check.

Usage: make_bench.py <output-dir>
The output is deterministic: the same sentences, pauses and noise on every run, so two versions of the
app can be compared.
"""
import csv, io, json, os, sys, tarfile, urllib.request
import numpy as np, soundfile as sf

SR = 16000
OUT = sys.argv[1]
FLEURS = "https://huggingface.co/datasets/google/fleurs/resolve/main/data"
LIBRI = "https://www.openslr.org/resources/12/dev-clean.tar.gz"
N_SENTENCES, N_SPEAKERS = 24, 24
rng = np.random.default_rng(7)
os.makedirs(OUT, exist_ok=True)


def get(url):
    print("download", url, flush=True)
    with urllib.request.urlopen(url) as r:
        return r.read()


def rows(lang, split):
    text = get(f"{FLEURS}/{lang}/{split}.tsv").decode("utf-8")
    return list(csv.reader(io.StringIO(text), delimiter="\t", quoting=csv.QUOTE_NONE))


def level(x, db):
    active = x[np.abs(x) > 0.02 * np.abs(x).max()]
    return x * (10 ** (db / 20) / (np.sqrt(np.mean(active ** 2)) + 1e-9))


def trim(x):
    f = 320
    e = np.array([np.sqrt(np.mean(x[i:i + f] ** 2)) for i in range(0, len(x) - f, f)])
    on = np.where(e > 0.04 * e.max())[0]
    return x[max(0, on[0] * f - 800):min(len(x), (on[-1] + 1) * f + 800)]


def pink(n):
    spec = np.fft.rfft(rng.standard_normal(n))
    y = np.fft.irfft(spec / np.sqrt(np.maximum(np.arange(len(spec)), 1)), n)
    return y / np.sqrt(np.mean(y ** 2))


def faster(x, speed):
    """Same voice and pitch, spoken faster (WSOLA)."""
    size, hop, seek = 640, 320, 160
    win = np.hanning(size + 1)[:size]
    x = np.concatenate([x, np.zeros(size * 2)])
    out = np.zeros(int(len(x) / speed) + size * 2)
    follow, k = 0, 0
    while True:
        at = int(k * hop * speed)
        if at + size + seek + hop >= len(x):
            break
        lo = max(0, at - seek)
        want = x[follow:follow + size]
        best = lo + int(np.argmax([np.dot(want, x[p:p + size]) for p in range(lo, at + seek, 4)])) * 4 if k else at
        out[k * hop:k * hop + size] += win * x[best:best + size]
        follow, k = best + hop, k + 1
    return out[:k * hop]


def quiet_point(x, lo, hi):
    """The quietest 80 ms between two relative positions: a natural place to hesitate."""
    w = 1280
    pos = range(int(len(x) * lo), int(len(x) * hi) - w, 160)
    return min(pos, key=lambda p: np.mean(x[p:p + w] ** 2)) + w // 2


def sil(ms):
    return np.zeros(ms * SR // 1000)


def room(x):
    """A real room is never digitally silent: about -66 dBFS of pink noise."""
    x = np.concatenate([sil(500), x])
    return x + pink(len(x)) * 10 ** (-66 / 20)


def save(name, x):
    sf.write(os.path.join(OUT, name), np.clip(x, -1, 1).astype(np.float32), SR, subtype="PCM_16")


# ---- Turkish sentences -------------------------------------------------------------------------
english = {r[0]: r[2] for split in ("train", "dev", "test") for r in rows("en_us", split)}
chosen, seen = [], set()
for r in rows("tr_tr", "dev"):
    secs = int(r[5]) / SR
    if r[0] in seen or r[0] not in english or not 4 <= secs <= 12 or len(r[3].split()) < 7:
        continue
    seen.add(r[0])
    chosen.append(r)
chosen = chosen[:N_SENTENCES]
wanted = {r[1]: r for r in chosen}
audio = {}
with tarfile.open(fileobj=io.BytesIO(get(f"{FLEURS}/tr_tr/audio/dev.tar.gz"))) as tar:
    for m in tar:
        base = os.path.basename(m.name)
        if base in wanted:
            x, sr = sf.read(io.BytesIO(tar.extractfile(m).read()))
            assert sr == SR
            audio[base] = trim(x)
assert len(audio) == len(chosen), f"{len(audio)} of {len(chosen)} recordings found"

items = []


def add(name, scenario, x, refs):
    save(name, x)
    items.append({"file": name, "scenario": scenario, "refs": refs})


def ref(r, end_samples):
    return {"tr": r[3], "en": english[r[0]], "endMs": int(end_samples * 1000 / SR)}


for i, r in enumerate(chosen):
    x = audio[r[1]]
    lead = 500 * SR // 1000
    add(f"clean_{i:02d}.wav", "clean", room(level(x, -26)), [ref(r, lead + len(x))])

    a = quiet_point(x, 0.30, 0.62)
    parts = [x[:a], sil(800), x[a:]]
    if len(x) > 7 * SR:
        b = quiet_point(x, 0.68, 0.88)
        parts = [x[:a], sil(800), x[a:b], sil(650), x[b:]]
    y = np.concatenate(parts)
    add(f"pauses_{i:02d}.wav", "pauses", room(level(y, -26)), [ref(r, lead + len(y))])

    far = level(x, -40)
    y = np.concatenate([sil(500), far])
    y = y + pink(len(y)) * 10 ** (-50 / 20)
    add(f"far_noise_{i:02d}.wav", "far_noise", y, [ref(r, len(y))])

# Three people in a row, two of them loud and one quiet: the order must stay the order of speech.
for d in range(len(chosen) // 3):
    parts, refs, n = [], [], 500 * SR // 1000
    for k, db in enumerate((-24, -38, -24)):
        r = chosen[d * 3 + k]
        x = level(audio[r[1]], db)
        parts += [x, sil(700)]
        n += len(x)
        refs.append(ref(r, n))
        n += 700 * SR // 1000
    add(f"dialog_{d:02d}.wav", "dialog", room(np.concatenate(parts)), refs)

# Fast street speech: the same sentences at 1.5 x speed.
for i, r in enumerate(chosen):
    x = faster(audio[r[1]], 1.5)
    add(f"fast_{i:02d}.wav", "fast", room(level(x, -26)), [ref(r, 500 * SR // 1000 + len(x))])

# ---- Voices ------------------------------------------------------------------------------------
clips = {}
with tarfile.open(fileobj=io.BytesIO(get(LIBRI)), mode="r:gz") as tar:
    for m in tar:
        if not m.name.endswith(".flac"):
            continue
        spk, chapter = os.path.basename(m.name).split("-")[:2]
        have = clips.setdefault(spk, [])
        if len(have) >= 5:
            continue
        x, _ = sf.read(io.BytesIO(tar.extractfile(m).read()))
        if len(x) >= 5 * SR:
            have.append(trim(x))
names = sorted(s for s, c in clips.items() if len(c) >= 5)[:N_SPEAKERS]
voices = []
for i, s in enumerate(names):
    save(f"v{s}_enroll.wav", room(level(clips[s][0][:6 * SR], -26)))
    for k in range(1, 5):
        # Two long clips and two short answers; one of each in light noise.
        x = clips[s][k][: (4 if k <= 2 else 1) * SR + SR // 4]
        y = room(level(x, -26))
        if k % 2 == 0:
            y = y + pink(len(y)) * 10 ** (-44 / 20)
        save(f"v{s}_{k}.wav", y)
for i, s in enumerate(names):
    others = [names[(i + d) % len(names)] for d in (1, 3, 5, 7, 11, 13)]
    voices.append({
        "id": s, "enroll": f"v{s}_enroll.wav",
        "own": [f"v{s}_{k}.wav" for k in range(1, 5)],
        "others": [f"v{o}_{1 + j % 4}.wav" for j, o in enumerate(others)],
    })

json.dump({"items": items, "voices": voices}, open(os.path.join(OUT, "bench.json"), "w", encoding="utf-8"), ensure_ascii=False, indent=1)
print(f"{len(items)} speech files, {len(voices)} voices")
