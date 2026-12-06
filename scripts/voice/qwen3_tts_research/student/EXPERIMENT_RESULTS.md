# LAMI conditional Code Predictor student experiment

Historical artifact paths in this report refer to `/mnt/cache/lami-qwen-next-20261116/student`; generated artifacts remain outside this repository. Compact evidence is in `evidence/`. The portable commands in `README.md` use explicit external paths.

Status: an experimental candidate exists and exports to Android ExecuTorch. It is not approved as a replacement for the current LAMI voice. Whole Android TTS performance and perceptual voice quality are separate gates.

## Candidate and contract

`student-tailgru2-corpus/student.pt` is the selected expanded-data candidate, SHA256 `0f7b8c194886b0b3c659cbd2863459b2b7e3f00ef10f06869f12348a24063812`. It has 8,614,208 parameters. The original Talker, speaker conditioning, semantic codebook 0, and original residual book 1 remain. A GRU predicts books 2–15 sequentially, consuming the embedding of the code actually sampled at each previous step. Sampling retains temperature 0.9, top-k 50, and one shared Torch RNG draw per codebook in the host comparison.

`student-tailgru2-corpus/export/manifest.json` describes every PTE hash and fixture. `init.pte` takes three FP32 `[1,1024]` tensors: Talker hidden state, normalized original CP hidden state predicting the last retained code, and the embedding of that sampled code. It returns `[1,256]` state. Fourteen fixed-head `step-N.pte` files take `(state[1,256], previousCodeEmbedding[1,1024])` and return `(logits[1,2048], nextState[1,256])`, in that order. Combined PTE size is 58,083,840 bytes. Export parity uses sequential state feedback, but teacher embeddings: it does not establish free-running audio quality.

The prior small-data checkpoint has the same architecture and was measured independently on the phone: complete init+14 steps with copies and finite checks, median 1.136 ms at four threads. That number belongs to its exact historical hashes, not to the expanded checkpoint or whole TTS. The expanded checkpoint passes host export parity (all argmax equal, maximum logit/state error below 9e-6). Parent-agent device evidence tracks subsequent full integration separately.

## Data and selection

`corpus.json` fixed 24 training, 8 development, and 8 reserved test utterances before synthesis. Texts are task-authored generic Japanese. The user's original three golden texts were excluded from training. The 40 teacher traces contain 1,904 frames; training has 1,168 and development 365. All model selection and the reported closed-loop comparisons use development, never reserved test.

Expanded training adds only the original 445 TRAIN utterances, 24,205 frames, from `../teacher-corpus/train-v1`. The original 445/26/29 source split is preserved. No original validation/test traces were added. These are teacher-forced on original reference codec sequences, which were produced from the earlier reference voice, not samples from the current 0.6B teacher. Their label scope is recorded explicitly. The parallel trace collector was independently checked against the sequential current teacher: 630/630 head argmax matched on one 42-frame training utterance.

The expanded candidate was selected at epoch 15 by development KL against the actual temperature 0.9/top-k 50 teacher distribution. Development KL 2.7549 versus 3.5362 for the small-data GRU. These are teacher-forced diagnostics, not perceptual acceptance. A bounded low-LR adaptation on the 24 on-policy TRAIN utterances improved development KL slightly (2.7549 to 2.7353), but worsened matched closed-loop voice/prosody diagnostics on the first two development texts. It was rejected as the current candidate; no expansion to eight or reserved-test evaluation followed. Its initial expanded checkpoint remained eligible during KL selection.

## Closed-loop quality evidence

All complete saved waves retain original Talker feedback from all 16 generated codes. EOS is observed directly in `evaluate_closed_loop.py`. The independent CPU evaluator reports ECAPA speaker cosine, F0 differences, and Whisper ASR comparisons without clipping, trimming, or time alignment. No human listening has been performed.

| Candidate | Dev utterances | Natural EOS | Mean paired ECAPA | Mean ASR distance to teacher |
|---|---:|---:|---:|---:|
| Independent MLP, keep2 | 8 | 7/8 |0.5977|0.4020|
| Independent MLP, keep4 | 8 | 8/8 |0.7161|0.06155|
| Conditional GRU256 keep2, expanded data | 8 | 8/8 |0.7542|0.05805|

The independent keep2 MLP failed: one utterance reached the token limit and content/voice diagnostics deteriorated. The expanded GRU is substantially better but is not certified to preserve the requested cute voice. A same-original-model seed+1 control on two development texts gives cosine 0.8434 and ASR distance 0.02632. Compare only matching IDs; two controls describe limited natural variation and do not define a universal threshold. Full reports are under `../voice-alternative/cp-gru256-corpus-dev8-eval` and `../voice-alternative/teacher-seed-control2-eval`.

All host teacher/closed-loop work uses the same local 0.6B FP32 PyTorch teacher. Android's quantized Talker and native sampler differ, so host success does not prove Android quality. Host generation wall times include variable ROCm waveform-decoder compilation and must not be presented as phone speed or reliable whole-model benchmarks.

## Reproduction and provenance

- `collect_teacher.py`: current teacher on-policy traces and complete waves.
- `prepare_codes.py`: reconstruct complete16-code arrays from exact original embeddings.
- `student_model.py`: MLP and conditional GRU definitions.
- `train_student.py`: split/hash validation, sampler-aware distillation, dev selection, optional warm-start adaptation.
- `evaluate_closed_loop.py`: unchanged teacher comparison and student feedback through the original Talker.
- `generate_variation_control.py`: unchanged original model with seed+1 on two dev texts.
- `export_student.py`, `export_tail_gru.py`: static ExecuTorch/XNNPACK export and numerical fixtures.
- `provenance.json`: original checkpoint/config hashes and local Apache2.0 model-card provenance.
- `executed/train_student-expanded-v1.py`: exact pre-adaptation trainer snapshot.

Training Python: `/home/sato/.local/share/qwen3-tts-rocm/bin/python` (Torch2.8+ROCm7.1, AMD R9700). Export Python: `/home/sato/.local/share/lami-executorch-1.4/bin/python` (ExecuTorch1.4). Source checkpoint is the local `lami-cute-0.6b-partial-v1-rc1/model`, weights SHA256 `c569a8502034a7aa1c4524f83bd9f0923378a3347e325bccc87ec43f2a4744b9`. No model downloads, external training services, or user conversation data were used.

Example expanded training:

```sh
/home/sato/.local/share/qwen3-tts-rocm/bin/python train_student.py --kind tailgru --keep 2 --epochs 80 --extra-train-root ../teacher-corpus/train-v1 --output fresh-output-name
```

Outputs are deliberately isolated. No application default, device installation, or production promotion is performed by these scripts.

## Rejected on-policy adaptation

`student-tailgru2-onpolicy/student.pt` is retained for reproducibility, not promotion. Starting from the expanded candidate, AdamW at 5e-5 on the 24 fresh TRAIN utterances selected epoch 15 after 5.0s of optimization. On the same two development IDs, mean speaker cosine fell 0.7624 to 0.7500, median F0 error rose 0.925 to 1.650 semitones, and F0 distribution error rose 1.464 to 2.997. The ASR-to-teacher change was only Japanese orthography; ASR-to-text did not improve. See `../voice-alternative/MATCHED_CONTROL_GRU2.json`. This illustrates why teacher-forced KL does not substitute for closed-loop quality.
