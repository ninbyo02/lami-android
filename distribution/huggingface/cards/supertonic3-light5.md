---
license: openrail
pipeline_tag: text-to-speech
language:
- ja
tags:
- supertonic
- onnx
- sherpa-onnx
- lami
- on-device
base_model: Supertone/supertonic-3
---

# LAMI Supertonic 3 Light5

LAMI向けに学習した話者スタイルと、Supertonic 3のINT8 ONNXランタイム用モデル一式です。日本語、`sid=0`、`steps=5`を使用します。約145.3 MBです。

## このモデルでできること

端末内のチャットや音声アシスタントで、日本語の返答をラミィの声で読み上げるためのモデルです。LAMIの音声試聴と、通常チャット・ライブ会話の読み上げに使用します。

| 項目 | 内容 |
| --- | --- |
| 配布者 | ninbyo02 / LAMI |
| 用途 | 日本語テキストから音声を生成 |
| 音声の調整 | sid0の学習済みLAMI話者スタイル |
| 基本構成 | INT8 ONNX 4ファイル＋設定・文字インデックス・話者データ |
| 合成設定 | 5 steps、sid 0、44.1 kHz |
| 基準ランタイム | sherpa-onnx 1.13.6 |
| 配布状態 | 公開前の候補。取得済みフォルダ／ZIPはアプリの通常設定から取り込み可能。自動ダウンロードは準備中 |

## 変更内容と出所

- ONNX・設定・文字インデックスは、[sherpa-onnx変換版](https://huggingface.co/csukuangfj2/sherpa-onnx-supertonic-3-tts-int8-2026-05-11/tree/cca5a0e6c96e1d2c720986bf7e75fcc81dee3ae4)に由来します。
- 学習対象は`voice.bin`のsid0に対応する話者スタイルです。4つのONNXグラフの重みはこの話者学習では変更していません。
- この候補は2026-11-24に採用した`qwen-clear-high`版です。Qwen3-TTSで生成したLAMI基準音声を参照した学習であり、Supertonicの全体再学習ではありません。
- `voice.bin`のSHA-256は`45caed700f66663368ee21a6ca3f93e98d5d1461a397596004e40930ca9aa159`です。sid0を既成のF1音声として扱わないでください。

## 利用

アップロード後は、Hugging Face CLIの`hf`を使って取得できます。`REVISION`は配布時に案内する40文字のコミットSHAに置き換えてください。非公開の候補には配布先へのアクセス権も必要です。

```bash
hf download ninbyo02/lami-supertonic3-light5 \
  --revision REVISION --local-dir ./lami-supertonic3-light5

cd lami-supertonic3-light5
sha256sum --check SHA256SUMS
```

7ファイルと`manifest.json`を同じディレクトリに配置します。必要なファイル名とハッシュは`release-manifest.json`にあります。

LAMIの**設定 → 音声・補助モデルの取り込み**でLight5（CPU）を選び、この配布フォルダまたはZIPを指定します。保存後、音声試聴欄で「Supertonic 3 Light5」を試聴して「チャットの読み上げに適用」を選びます。現在の音声選択や学習済みの声は自動で変更・上書きしません。アプリ内の自動ダウンロードは準備中です。開発用には`scripts/provision_voice_audition_models.py --supertonic-model-dir DIRECTORY`も利用できます。

## 確認できていること

配布候補の7ファイルは、採用版のサイズとSHA-256に照合しています。話者ファイルは2026-11-24に採用した版を固定しています。既存のNX733J / SM8750でのCPU・NPU合成記録はありますが、今回の配布準備で新しい端末ベンチマークや聴取評価は実施していません。

合成速度や読み上げ開始までの時間は、端末・ランタイム・入力文・他のモデルとの同時実行に依存します。このカードでは未検証の速度や品質スコアを掲載していません。

## 動作条件と限界

- CPU版の基準ランタイムはsherpa-onnx 1.13.6です。LAMIの日本語読み補正や発話分割も品質に影響し、重みだけでLAMIと同じ読み上げにはなりません。
- NPU版には別途、SM8750 HTP v79 / QAIRT **2.44.0.260225**用のコンテキスト2本と対応ランタイムが必要です。CPU用ファイルだけではNPU版になりません。
- 端末内の継続学習による個別補正を収集した配布物ではありません。

## ライセンス

基礎モデルは[BigScience Open RAIL-M](https://huggingface.co/Supertone/supertonic-3/blob/3cadd1ee6394adea1bd021217a0e650ede09a323/LICENSE)です。利用制限と再配布条件は同梱`LICENSE`に従ってください。変換元リポジトリのMITライセンスは`licenses/Supertonic-conversion-MIT.txt`に保持しています。上流の著作権表示と、本配布の変更点は`NOTICE`に記載しています。
