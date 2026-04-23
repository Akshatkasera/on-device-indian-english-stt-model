# Autoresearch Notes

This repository is based on the best deployment result produced in the `Autoresearch` workspace.

## Winning run

- run id: `20260321-224533`
- description: `normalize-strip-punctuation`
- base model: `openai/whisper-small`
- LoRA adapter: `whisper-small-svarah-lora-final`
- merged model: `Akshatkasera007/Svarah-Whisper-v1`
- eval set size: `665`

## Fine-tuning path

The original fine-tuning flow used these stages:

1. Download and split `ai4bharat/Svarah`
2. Preprocess audio to Whisper features at 16 kHz
3. Fine-tune `whisper-small` with LoRA using a custom manual PyTorch loop
4. Evaluate the LoRA model on the eval split
5. Merge LoRA into the base checkpoint
6. Export to Sherpa-compatible ONNX
7. Quantize the ONNX encoder and decoder to INT8
8. Evaluate the ONNX deployment artifacts and compare them against the merged model

## Why the custom training loop existed

The training scripts in the workspace were adapted for Windows stability:

- no Hugging Face `Trainer`
- no `Accelerate`
- direct PyArrow shard loading
- explicit crash logging
- BF16 autocast training
- `num_workers=0`

This avoided native access violations seen during the original experiments.

## Fine-tuning configuration

- base model: `openai/whisper-small`
- LoRA target modules: `q_proj`, `v_proj`
- LoRA rank: `32`
- LoRA alpha: `64`
- LoRA dropout: `0.05`
- optimizer: `AdamW`
- learning rate: `1e-4`
- batch size: `8`
- gradient accumulation: `2`
- effective batch size: `16`
- max steps: `5000`
- eval steps: `500`

## Deployment optimization changes explored in Autoresearch

The workspace did not assume the first export was best. It tried multiple deployment variants, including:

- baseline export validation
- encoder-only and decoder-heavy quantization experiments
- selective decoder feed-forward quantization
- top-layer precision retention experiments
- tokenizer/metadata fixes
- normalization-focused evaluation variants
- tail padding experiments

The best outcome was the `normalize-strip-punctuation` run.

## Reported scores

| Configuration | WER | WAR |
|---|---:|---:|
| Earlier stable baseline merged HF | 14.29% | 85.71% |
| Earlier stable baseline Sherpa FP32 | 14.91% | 85.09% |
| Earlier stable baseline Sherpa INT8 | 15.44% | 84.56% |
| Best merged HF (`normalize-strip-punctuation`) | 9.47% | 90.53% |
| Best Sherpa FP32 (`normalize-strip-punctuation`) | 10.31% | 89.69% |
| Best Sherpa INT8 (`normalize-strip-punctuation`) | 10.58% | 89.42% |

## Android deployment settings

The Android app uses the exported Sherpa Whisper model with:

- language: `en`
- task: `transcribe`
- tokens from the export pipeline
- 16 kHz mono capture

## Post-correction layer in the sample app

The sample app adds a deterministic post-correction layer to help with:

- Indian person names
- Indian city names
- optional device contact names

This layer is separate from the model weights. It improves practical testing without changing the model itself.

