# On-Device Indian English STT Model

This repository packages the best on-device deployment found in the `Autoresearch` workspace:

- base model: `openai/whisper-small`
- fine-tuned adapter: `whisper-small-svarah-lora-final`
- merged Hugging Face checkpoint: `Akshatkasera007/Svarah-Whisper-v1`
- deployment runtime: Sherpa-ONNX Whisper
- deployment format: Android-ready INT8 ONNX
- winning research run: `normalize-strip-punctuation`

It also includes a sample Android app for testing fully offline speech-to-text on device.

## What is in this repo

- `app/`: Android sample app wired to the winning INT8 model
- `app/src/main/assets/svarah-whisper-best-int8/`: encoder, decoder, and tokens
- `app/src/main/assets/post_correction/`: lexicons for Indian names and cities
- `docs/AUTORESEARCH.md`: notes on the fine-tuning pipeline and deployment optimization changes

## Best model scores

These are the recorded results for the winning run on the same 665-sample evaluation split used in `Autoresearch`:

| Stage | WER | WAR |
|---|---:|---:|
| Merged Hugging Face model | 9.47% | 90.53% |
| Sherpa ONNX FP32 | 10.31% | 89.69% |
| Sherpa ONNX INT8 | 10.58% | 89.42% |

This means the exported mobile model stays close to the merged Hugging Face checkpoint while remaining deployable on device.

## How this model was fine-tuned and optimized

The training and deployment flow came from the `Autoresearch` workspace and used two layers of work:

1. Fine-tuning the base Whisper model with LoRA on the AI4Bharat Svarah dataset.
2. Running deployment-focused research trials to minimize the accuracy drop from Hugging Face -> ONNX -> INT8 mobile inference.

### Fine-tuning summary

- base model: `openai/whisper-small`
- dataset source: `ai4bharat/Svarah`
- split strategy: local train/eval/test split created from the dataset
- training style: custom manual PyTorch loop instead of `Trainer` to avoid Windows/Python native crashes
- LoRA target modules: `q_proj`, `v_proj`
- LoRA rank / alpha / dropout: `32 / 64 / 0.05`
- batch size: `8`
- gradient accumulation: `2`
- effective batch size: `16`
- learning rate: `1e-4`
- max steps: `5000`
- precision: BF16 autocast on CUDA

### Autoresearch changes that led to the best mobile model

The winning result was not just "export and quantize". The workspace tried many deployment variants and selected the one with the lowest mobile WER.

Important changes from the research loop:

- systematic comparison of multiple ONNX and quantization variants
- layer-wise decoder quantization experiments
- deployment evaluation at every stage: merged HF, ONNX FP32, ONNX INT8
- winning configuration: `normalize-strip-punctuation`
- fixed decoding target for exported model:
  - language: `en`
  - task: `transcribe`

The biggest gain came from the normalization-focused deployment run, which brought the merged model from the earlier `14.29%` WER range down to `9.47%`, and the INT8 mobile export to `10.58%`.

More detail is in [docs/AUTORESEARCH.md](docs/AUTORESEARCH.md).

## Android sample app

The Android app is a simple offline test harness for this model.

Features:

- local microphone capture
- offline Whisper inference with Sherpa-ONNX
- deterministic post-correction for Indian names and city names
- optional contact-name import into the correction lexicon

### App behavior

1. Tap `Start Recording`
2. Speak a short utterance
3. Tap `Stop Recording`
4. The app transcribes locally and shows:
   - corrected transcript
   - applied corrections
   - raw STT output

If `READ_CONTACTS` is granted, contact display names are added to the runtime name lexicon to improve correction for saved people names.

## Clone and build

This repo stores the ONNX weights with Git LFS.

### Prerequisites

- Android Studio or Android SDK command-line tools
- JDK 17
- Git LFS

### Clone

```bash
git clone https://github.com/Akshatkasera/on-device-indian-english-stt-model.git
cd on-device-indian-english-stt-model
git lfs pull
```

### Build

```bash
./gradlew assembleDebug
```

On Windows:

```powershell
.\gradlew.bat assembleDebug
```

### Install

```bash
adb install -r app/build/outputs/apk/debug/app-debug.apk
```

## Model files

The Android app expects these files in `app/src/main/assets/svarah-whisper-best-int8/`:

- `encoder.onnx`
- `decoder.onnx`
- `tokens.txt`

These files are the INT8 Sherpa export selected by the winning deployment run.

## Repo notes

- large `.onnx` artifacts are tracked with Git LFS
- local Android build outputs are ignored
- this repo is meant for testing and demonstrating the best on-device result from the workspace

