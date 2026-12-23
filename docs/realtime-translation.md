# Near real-time translation: measurements and changes

Goal: translated captions that keep up with speech on a phone, fully offline.
All numbers are from the release consumer app on a Galaxy S24 Ultra (SM8650, 12 GB).
Clips were played in a video player and captured through MediaProjection, the way a user runs it.

## How it is measured

The session now times every caption against the voice it came from (`VoiceLatencyTracker`).
It logs one `sentence_latency` line per final caption to `SublyBench`, plus a `latency_summary` at the end of a run.
`benchmark/tools/voice_latency_report.py` turns a logcat dump into a table.

| Column | From | To |
|---|---|---|
| text | speech starts | first source words on screen |
| trans | speech starts | first translated words on screen |
| asr | speech stops | sentence committed |
| xlate | sentence committed | final translation published |
| e2e | speech stops | final translation published |

It also counts how much of a translation is taken back while it is on screen: `erased` words, against the `words` of the final.
A word is taken back when it, or any word before it, changes or disappears.
The report ends with the ratio over the run, `erasure`.
Google [brought it from 2.1 to 0.1](https://research.google/blog/stabilizing-live-speech-translation-in-google-translate/) to steady live translation in Google Translate.

Voice is detected by frame RMS.
On clean read speech (FLEURS) that finds sentence starts and ends well.
On the real-world dialogue, background music keeps it "voiced", so there the start of a sentence reads as the moment the previous one was committed.

```
adb shell setprop log.tag.SublyBench VERBOSE
adb logcat -c
# play something through the overlay
adb logcat -d -s SublyBench | benchmark/tools/voice_latency_report.py
```

## Where the time went (before)

On `zh_dialogue_01` (fast Mandarin dialogue, to Vietnamese) with Qwen3-4B on the GPU:

| ms | p50 | p90 |
|---|---|---|
| speech starts -> first translation | 11,531 | 16,563 |
| commit -> translation | 5,979 | 7,327 |
| speech stops -> translation | 6,086 | 7,533 |

Three causes, in order of size:
1. **The translator was slow.** Qwen3-4B takes 2.2 s to its first token and 5.3 s per sentence on this GPU. Fast dialogue produced lines faster than that, so they queued up and were merged into 50-character generations.
2. **Sentences were committed late.** Nobody in the dialogue pauses for 0.8 s, so the recogniser only finalised at its 10 s run-on cap. A line spoken at second 10 was committed at second 19.
3. **Nothing was translated while a sentence was spoken.** A long read sentence (8-9 s) showed no translation until it ended.

## Changes

### 1. Translator: Gemma 4 E2B instead of Qwen3-4B

Gemma 4 is Apache-2.0, unlike Gemma 3, so it can ship in the SDK.
It runs on the LiteRT-LM 0.16.1 runtime we already use.
`TranslatorModelProbeTest` (`probeSamples=flores`) translates 15 FLEURS sentences in 8 directions.
The FLEURS sentences share ids across languages, so every direction has a human reference (`dataset/parallel/flores_parallel.json`).
`benchmark/tools/translator_probe_report.py` scores them with chrF.

| Model | zh-vi | en-vi | ja-vi | es-vi | vi-en | zh-en | ja-en | en-zh | chrF mean | first token p50 | sentence p50 |
|---|---|---|---|---|---|---|---|---|---|---|---|
| Qwen3-4B (before) | 47.3 | 51.0 | 41.0 | 43.2 | 59.1 | 54.9 | 57.9 | 33.7 | 48.5 | 2,210 ms | 5,271 ms |
| **Gemma 4 E2B** | 47.1 | 56.1 | 45.7 | 46.4 | 59.7 | 55.3 | 60.2 | 29.3 | **50.0** | **380 ms** | **1,641 ms** |
| Hy-MT2-1.8B (int8) | 48.2 | 57.2 | 45.3 | 47.6 | 58.1 | 53.1 | 54.5 | 33.5 | 49.7 | 1,089 ms | 3,802 ms |

Gemma 4 E2B is as good as Qwen3-4B (better in 6 of 8 directions, worse into Chinese) and 3.2 times faster per sentence.
Hy-MT2, Tencent's dedicated translation model, is as accurate but slower on this GPU, because its int8 weights are 1.8 GB against Gemma's mixed 2/4/8-bit.
It stays in the catalog (`LiteRtLmModel.HY_MT2_1_8B`, prompt style `HY_MT`) for re-measurement on faster phones.

Known slip: Gemma translated 千九百六十七年 (1967, in kanji numerals) as "1916".

### 2. Early commit: sentences from partials

`EarlyCommitter` commits a sentence as soon as the partial hypothesis (punctuated by the recogniser or the Chinese punctuator) contains it, with speech after it.
The sentence must stay unchanged for three partials, about 0.4 s.
It then needs at least 3 letters of following speech, or 4 characters in Chinese and Japanese.
The recogniser's final later skips what was committed.
If the recogniser revised that text in between, close matches are dropped and the rest is kept, so a sentence is never lost.

Tightening from 2 to 3 stable partials, and from 2 to 4 following characters for Chinese, brought the dialogue's error rate back from 16.4% to 14.5%.
With the looser rule, early commits had caught partial-only artefacts ("硬硬通货").

### 3. Live preview: translating the sentence being spoken

When the translator has no committed work, `StreamingTranslationStage` translates the sentence still being spoken as a whole and shows that as the live translation (`Subly.Builder.setLivePreview`, on by default).
A preview never delays committed work: it is cancelled the moment a committed sentence needs the translator.
It is redone when the sentence has grown by about a word (4 letters).

Translation drafts (`setTranslationDrafts`) were measured again with Gemma.
They still make things worse: speech stops -> caption p50 rose to 2.9 s from 2.4 s, because draft generations queue in front of finals and stop finals from being merged.
They stay off.

### 4. Other fixes found on the way

- **Kroko leaves out full stops.** Kroko punctuates its own output, so a final without a terminator was cut by a pause, not ended ("…one of the guys, or" / "gals.").
  Such finals are now `endsSentence = false` (`SherpaOnnxModel.punctuates`).
  When the next final starts with a capital, the pooled text is closed as a sentence (`SublyAsr.capitalisesOnlySentenceStarts`); whisper is excluded, since it capitalises every window.
- **ML Kit model downloads can hang forever.** On the S24, downloads for new pairs (ja, es) showed no progress and no error for over 20 minutes; one finished after about 25.
  `HandoverTranslator` now prepares both engines at once and is ready with whichever is ready first. Spanish -> Vietnamese was ready in 8 s on Gemma while ML Kit's download was stuck.
  `MlKitTranslator` gives up after 5 minutes with an error the UI can retry.
- **ReazonSpeech segment cap 8 s -> 6 s**: 17.3% -> 14.7% character error over five FLEURS clips (`AsrProbeTest` with `probeVadMax`).

## Result

Release app, Galaxy S24 Ultra, Gemma 4 E2B, early commit and live preview on:

| Clip | Pair | speech starts -> first translation, p50 / p90 | speech stops -> caption, p50 / p90 | recognition error |
|---|---|---|---|---|
| zh_dialogue_01 | zh -> vi | 2,170 / 4,104 ms (was 11,531 / 16,563) | 1,548 / 2,722 ms (was 6,086 / 7,533) | 14.5% CER |
| fleurs_en_02 | en -> vi | 3,021 ms, 3 sentences (9,985 before live preview) | 2,565 / 2,624 ms | |
| fleurs_es_01 | es -> vi | 1,326 / 1,446 ms | 2,770 / 3,626 ms | 2.2% WER |
| fleurs_ja_02 | ja -> vi | 3,517 / 5,868 ms | 1,995 / 2,682 ms | 11.3% CER |
| fleurs_vi_01 | vi -> en | 3,821 / 4,021 ms | 2,122 / 2,155 ms | 9.7% WER |

Japanese and Vietnamese use offline recognisers, so their source text appears about 2.5 s into a sentence, against about 0.5 s for the streaming ones.
That is the next gap to close on those two languages.

## Steady captions

Live preview (change 3) translates the sentence again each time it grows by about a word, and once more when it is final.
Every one of those generations streamed to the screen from its first word, so the caption shrank to one word and regrew, over and over, while being read.
Now a generation replaces the translation on screen only once it is at least as long, or finished (`StreamingTranslationStage.show`).
The first translation of a sentence still streams from its first word, and finals are published as early as before.

`StreamingLatencyBenchmarkTest` on `zh_dialogue_01`, zh -> vi, Gemma 4 E2B, drafts off, three runs each, alternating.
Run on an Android 14 emulator (12 GB, Apple M4 Max), because no test phone was connected: the before/after difference counts here, the times do not represent a phone.

| | erasure, per run | speech starts -> first translation p50 | speech stops -> caption p50 |
|---|---|---|---|
| before | 2.76, 2.76, 2.76 | 1,514-1,523 ms | 680-729 ms |
| after | 1.84, 1.99, 1.70 | 1,505-1,513 ms | 665-762 ms |

A third less is taken back, at no cost in delay.
What is left is mostly rewording: a longer hypothesis is translated in other words.

### Only words two previews agree on

To choose a rule, every raw generation of one run was recorded (`zh_dialogue_01`, `fleurs_en_02`, `fleurs_es_01`, `fleurs_ja_02`, all to vi; 25 captions), and the candidates were replayed over the recording:

| rule for a preview | erasure | first translation later, p50 / p90 | words settle later, mean |
|---|---|---|---|
| shown once at least as long (above) | 1.33 | - | - |
| the same, whole words only | 1.23 | 36 / 74 ms | 0 ms |
| without its last 3 words | 0.82 | 110 / 1,407 ms | 209 ms |
| without its last 5 words | 0.64 | 142 / 1,598 ms | 390 ms |
| only words the previous preview also had, nothing from the first | 0.07 | 1,345 / 3,758 ms | 583 ms |
| **the same, but the first preview and the final are shown as they stream** | **0.23** | **36 / 74 ms** | **428 ms** |

The last one is what `StreamingTranslationStage.showStreaming` does.
Hiding the last words helps little because Gemma rewords the middle of a sentence, not only its end.
Hiding the first preview as well is steadier still, but the reader waits over a second longer for anything to read.

A finished preview may replace a longer text when two previews in a row contradict it, so a caption cannot stay wrong because it happens to be long.

Measured with the same four clips on the same emulator, three runs each, alternating:

| | erasure, per run | speech starts -> first translation p50 | speech stops -> caption p50 |
|---|---|---|---|
| shown once at least as long | 1.27, 1.21, 1.19 | 1,795-1,820 ms | 771-809 ms |
| two previews agree | 0.23, 0.24, 0.22 | 1,828-1,848 ms | 772-804 ms |

Five times less is taken back, close to the 0.2 Google aims for.
The price is that a new word appears about one preview later than it could.

### Two live sentences

A sentence is still waiting for its final translation when the next one starts.
Captions carried no sentence, so a UI that replaced "the partial" lost the first sentence until its final arrived.
`Caption.sentenceId` tells them apart.

## Not yet measured

- Steady captions on the S24. A phone translates more slowly than the emulator, so it previews a sentence fewer times and `erasure` will differ.
- Gemma 4 E2B on 8 GB phones. Google's card gives about 0.7 GB of GPU memory, so it may replace ML Kit on the Galaxy S10, whose ML Kit downloads share the hang above. The S10 was not connected for this work.

## LiteRT-LM 0.18 and multi-token prediction

The SDK moved to LiteRT-LM 0.18.0 for Gemma 4's multi-token prediction (speculative decoding with the checkpoint's drafter).
`TranslatorModelProbeTest`, FLEURS, 15 sentences x 8 directions, Galaxy S24 Ultra.
The runs alternated on/off/on/off, because the phone heated from thermal status 1 to 2 over the runs.

| Gemma 4 E2B | first token p50 | sentence p50 | decode (output chars/s) | chrF |
|---|---|---|---|---|
| MTP off | 519 ms | 1,987 ms | 65.6 | 49.6 |
| MTP on | 566 ms | 1,615 ms | 82.6 | 49.4 |

MTP is 19% faster per sentence and decodes 26% faster, at the same quality (the chrF difference is inside run-to-run noise).
That is well short of Google's "up to 2.2x", which was measured on a newer phone.
It is on by default (`LiteRtLmModel.speculativeDecoding`).

0.16.1 and 0.18.0 without MTP measured the same, back to back on the same phone: 2,148 against 2,181 ms per sentence.
The GPU is not bit-exact between runs either: two runs with identical settings gave identical output for only 39 of 120 sentences.

To repeat the A/B:

```
./gradlew :benchmark:connectedDebugAndroidTest \
  -Pandroid.injected.androidTest.leaveApksInstalledAfterRun=true \
  -Pandroid.testInstrumentationRunnerArguments.class=com.helios.subly.benchmark.latency.TranslatorModelProbeTest \
  -Pandroid.testInstrumentationRunnerArguments.probeSamples=flores \
  -Pandroid.testInstrumentationRunnerArguments.probeLimit=15 \
  -Pandroid.testInstrumentationRunnerArguments.probeModels=GEMMA4_E2B_IT \
  -Pandroid.testInstrumentationRunnerArguments.probeSpeculative=false   # then =true
benchmark/tools/translator_probe_report.py
```

## The sentence before a pause (Galaxy S10)

On the S10 the translator is ML Kit, at 40-130 ms per sentence, so recognition is about 91% of the time from speech end to caption (en, zh, vi, two FLEURS clips each).
Most of it came from a few sentences: the ones followed by a pause.

`StreamingLatencyBenchmarkTest` hid the worst of it.
It ended the audio stream 2 s after each clip, and the session flushes pooled text at end of stream; a live user never ends the stream.
`latencyTrailingSilenceMs=12000` gives the pipeline 12 s of silence instead, which is what a pause costs in the app.

What happened, on English and Spanish (the Kroko models):
- Kroko leaves the full stop out of most finals and writes it at the start of the next utterance, so those finals arrive with `endsSentence = false` and are pooled.
- When the speaker stopped, the pool waited `CONTINUATION_FLUSH_MS` (7 s, sized for whisper's gaps between finals).
- When the speaker went on, the pooled sentence waited for the next utterance's final: its whole length plus the endpoint. On `fleurs_es_04` that merged two sentences into one 258-character caption, the first committed 17 s after it was spoken.
- `stripLeadingPunctuation` threw away the leading full stop that said the pooled sentence had ended.
- A flush that a partial interrupted while it was translating lost its sentence: the text was already out of the pool.

Changes:
- `AsrResult.Partial/Final.closesPrevious`: `SherpaOnnxTranscriber` reports an utterance that opened with a terminator, and the session commits the pooled sentence on that utterance's first partial.
- `SublyAsr.resumesWithPartials`: streaming recognisers report resumed speech as a partial, which cancels the idle flush, so they get `STREAMING_IDLE_FLUSH_MS` instead of 3 or 7 s.
- The flush emits outside the job a partial cancels.
- `VoiceLatencyTracker` times a pooled sentence from the final it was pooled from, not from the speech that followed it, which had under-reported these sentences.
- `asr_final` and `asr_resume` bench metrics record how long resumed speech takes to show up after a pooled final.

Sizing the timeout: after a pooled final, speech that went on showed up 1.17-1.34 s later (n=10 in English, n=10 in Spanish), whether the pause was inside a sentence or between two.
1.2 s split an English sentence at a comma and would have split most of the Spanish ones, which pause mid-sentence 9 times in five clips.
A new sentence does not depend on the timer, because `closesPrevious` commits it as soon as speech resumes, so the timer only has to outlast pauses inside a sentence: 2.0 s.

Five clips per language, 12 s trailing silence, speech end -> sentence committed:

| | captions / reference sentences | split mid-sentence | p50 | mean | max |
|---|---|---|---|---|---|
| en before | 16 / 17 | 0 | 1,108 ms | 2,990 ms | 8,940 ms |
| en after | 17 / 17 | 0 | 1,360 ms | 1,423 ms | 3,861 ms |
| es before | 20 / 21 | 1 | 1,944 ms | 2,049 ms | 8,680 ms |
| es after | 21 / 21 | 1 | 1,962 ms | 1,831 ms | 3,690 ms |

"Before" under-reports pooled sentences (the tracker fix above), so the real gain is larger than the means show.
The remaining split and the caption counts that differ per clip are the same in both runs; they come from the recogniser.
The last sentence before a pause now takes the endpoint (about 1 s) plus 2 s, against 7.5-8.9 s.
