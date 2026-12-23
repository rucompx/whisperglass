#!/usr/bin/env bash
# Builds a small synthetic speech corpus for the replay harness with espeak-ng.
#
# It contains no recording of a real person, so CI on this public repository can use it.
# espeak-ng voices are formant synthesis: the corpus checks that speech flows through the chain and
# that the endpointing rules hold. It does NOT measure real-world accuracy. For that, record your
# own corpus and pass it with WG_CORPUS_DIR (see AGENTS.md, "Replay harness").
#
# Usage: scripts/make-synthetic-corpus.sh <output-dir>
set -euo pipefail

out="${1:?usage: make-synthetic-corpus.sh <output-dir>}"
mkdir -p "$out"

say() { # say <voice> <words-per-minute> <file> <text>
  espeak-ng -v "$1" -s "$2" -w "$out/$3" "$4"
}

# The "wearer" is one male voice in English and in Turkish. The others are different voices.
say en-us+m3 155 wearer_enroll.wav "Hello, this is my voice. Do not translate me. I am testing the glasses today, and I will keep talking for a few more seconds."
say en-us+m3 160 wearer_english.wav "Okay, let me check that, and I will tell you in a minute."
say tr+m3    150 wearer_turkish.wav "Merhaba, ben biraz Türkçe konuşmaya çalışıyorum."

say tr+f2    150 other_short.wav "Yarın saat onda toplantı var."
say tr+f2    150 other_question.wav "Her şey yolunda mı, bir şeye ihtiyacın var mı?"
say tr+m7    145 other_male.wav "Bu akşam yemeğe geliyor musun, yoksa işin mi var?"
# One long sentence with the verb at the very end (Turkish SOV): about 8-9 s of continuous speech.
say tr+f2    150 other_long.wav "Dün akşam markete giderken yolda eski bir arkadaşımla karşılaştım ve onunla uzun uzun sohbet ettikten sonra birlikte bir kahve içmeye karar verip sahildeki küçük kafeye kadar yürüdük."

cat > "$out/corpus.json" <<'JSON'
{
  "name": "synthetic-espeak",
  "strict": false,
  "enroll": ["wearer_enroll.wav"],
  "cases": [
    { "file": "other_short.wav",    "speaker": "other",  "minUtterances": 1, "maxUtterances": 1 },
    { "file": "other_question.wav", "speaker": "other",  "minUtterances": 1, "maxUtterances": 2 },
    { "file": "other_male.wav",     "speaker": "other",  "minUtterances": 1, "maxUtterances": 2 },
    { "file": "other_long.wav",     "speaker": "other",  "minUtterances": 1, "maxUtterances": 3 },
    { "file": "wearer_english.wav", "speaker": "wearer" },
    { "file": "wearer_turkish.wav", "speaker": "wearer" }
  ]
}
JSON

echo "Synthetic corpus written to $out"
ls -l "$out"
